package com.shiver.cleanroomturbo.runtime;

import com.shiver.cleanroomturbo.agent.TurboConfig;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.ZipFile;

/**
 * Thread-safe, per-directory indexed archive resource lookup attached to {@code ActualClassLoader}.
 *
 * <p>Replaces linear scans over ~600 {@code URLClassPath$JarLoader} instances with an O(1) directory-bucketed
 * index preserving exact classpath URL ordering, caches {@link Manifest} and sealing flags per JAR,
 * and avoids double resource resolution during {@code ActualClassLoader.findClass}.</p>
 */
public final class ArchiveResourceIndex {

    private static final String[] WINDOWS_RESERVED_NAMES = {
            "con", "prn", "aux", "nul",
            "com0", "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt0", "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9"
    };

    private static final Map<ClassLoader, ArchiveResourceIndex> INSTANCES = new ConcurrentHashMap<>(4);
    private static volatile ClassLoader lastLoader;
    private static volatile ArchiveResourceIndex lastIndex;

    private final WeakReference<ClassLoader> ownerRef;
    private final ConcurrentLinkedQueue<QueuedUrl> pendingUrls = new ConcurrentLinkedQueue<>();
    private final AtomicInteger nextOrder = new AtomicInteger();
    private final Object indexLock = new Object();
    private volatile boolean hasPendingUrls;

    private final ConcurrentHashMap<String, JarSource[]> dirToSources = new ConcurrentHashMap<>(4096);
    private final ConcurrentHashMap<String, Boolean> knownPackages = new ConcurrentHashMap<>(4096);
    private volatile DirSource[] fallbackDirs = new DirSource[0];
    private volatile boolean hasFallbackUrls;

    private ArchiveResourceIndex(ClassLoader owner) {
        this.ownerRef = new WeakReference<>(owner);
    }

    private static final class QueuedUrl {
        final URL url;
        final int order;

        QueuedUrl(URL url, int order) {
            this.url = url;
            this.order = order;
        }
    }

    public static final class JarSource {
        public final int order;
        public final File file;
        public final JarFile jarFile;
        public final URL jarFileUrl;
        public final String jarUrlPrefix;
        public final boolean isSigned;

        private final AtomicBoolean manifestLoaded = new AtomicBoolean(false);
        private volatile Manifest cachedManifest;
        private volatile boolean hasAnySealedEntries;

        JarSource(int order, File file, JarFile jarFile, URL jarFileUrl, boolean isSigned) {
            this.order = order;
            this.file = file;
            this.jarFile = jarFile;
            this.jarFileUrl = jarFileUrl;
            this.jarUrlPrefix = "jar:" + jarFileUrl.toExternalForm() + "!/";
            this.isSigned = isSigned;
        }

        public Manifest getManifestCached() {
            if (!manifestLoaded.get()) {
                synchronized (this) {
                    if (!manifestLoaded.get()) {
                        try {
                            Manifest mf = jarFile.getManifest();
                            this.cachedManifest = mf;
                            this.hasAnySealedEntries = detectSealed(mf);
                        } catch (IOException ignored) {
                            this.cachedManifest = null;
                            this.hasAnySealedEntries = false;
                        } finally {
                            manifestLoaded.set(true);
                        }
                    }
                }
            }
            return cachedManifest;
        }

        public boolean hasAnySealed() {
            getManifestCached();
            return hasAnySealedEntries;
        }

        private static boolean detectSealed(Manifest mf) {
            if (mf == null) {
                return false;
            }
            Attributes main = mf.getMainAttributes();
            if (main != null && "true".equalsIgnoreCase(main.getValue(Attributes.Name.SEALED))) {
                return true;
            }
            for (Attributes attrs : mf.getEntries().values()) {
                if (attrs != null && "true".equalsIgnoreCase(attrs.getValue(Attributes.Name.SEALED))) {
                    return true;
                }
            }
            return false;
        }

        public URL createEntryUrl(String cleanEntryPath) throws MalformedURLException {
            return new URL(jarUrlPrefix + encodeJarPath(cleanEntryPath));
        }
    }

    private static final class DirSource {
        final int order;
        final File dir;
        final URL dirUrl;

        DirSource(int order, File dir, URL dirUrl) {
            this.order = order;
            this.dir = dir;
            this.dirUrl = dirUrl;
        }

        URL createEntryUrl(String cleanEntryPath) throws MalformedURLException {
            return new URL(dirUrl, encodeJarPath(cleanEntryPath));
        }
    }

    public static final class ResolvedClassBytes {
        public final byte[] bytes;
        public final URL codeSourceUrl;
        public final URL jarFileUrl;
        public final Manifest manifest;
        public final boolean jarHasSealed;
        public final String jarName;
        public final CodeSigner[] signers;

        ResolvedClassBytes(byte[] bytes, URL codeSourceUrl, URL jarFileUrl, Manifest manifest,
                           boolean jarHasSealed, String jarName, CodeSigner[] signers) {
            this.bytes = bytes;
            this.codeSourceUrl = codeSourceUrl;
            this.jarFileUrl = jarFileUrl;
            this.manifest = manifest;
            this.jarHasSealed = jarHasSealed;
            this.jarName = jarName;
            this.signers = signers;
        }

        public CodeSource toCodeSource() {
            return codeSourceUrl == null ? null : new CodeSource(codeSourceUrl, signers);
        }
    }

    public static java.net.URLConnection wrapUrlConnection(ResolvedClassBytes resolved) {
        if (resolved == null || resolved.codeSourceUrl == null) {
            return null;
        }
        return new StubURLConnection(resolved.codeSourceUrl);
    }

    private static final class StubURLConnection extends java.net.URLConnection {
        StubURLConnection(URL url) {
            super(url);
        }

        @Override
        public void connect() {
            // URL already resolved from JarSource
        }
    }

    public static ArchiveResourceIndex forLoader(ClassLoader loader) {
        if (loader == null) {
            return null;
        }
        if (loader == lastLoader) {
            ArchiveResourceIndex cached = lastIndex;
            if (cached != null) {
                return cached;
            }
        }
        ArchiveResourceIndex idx = INSTANCES.computeIfAbsent(loader, ArchiveResourceIndex::new);
        lastIndex = idx;
        lastLoader = loader;
        return idx;
    }

    public static void registerInitialUrls(ClassLoader loader, URL[] urls) {
        ArchiveResourceIndex index = forLoader(loader);
        if (index == null || urls == null) {
            return;
        }
        for (URL u : urls) {
            if (u != null) {
                index.enqueueUrl(u);
            }
        }
        TurboConfig.debugLog("Registered " + urls.length + " initial URLs for " + loader.getClass().getSimpleName());
    }

    public static void onAddUrl(ClassLoader loader, URL url) {
        if (loader == null || url == null) {
            return;
        }
        ArchiveResourceIndex index = forLoader(loader);
        if (index != null) {
            index.enqueueUrl(url);
        }
    }

    public void enqueueUrl(URL url) {
        pendingUrls.add(new QueuedUrl(url, nextOrder.getAndIncrement()));
        hasPendingUrls = true;
    }

    public boolean hasFallbackUrls() {
        ensureIndexed();
        return hasFallbackUrls;
    }

    /**
     * Checks whether any indexed JAR contains the directory corresponding to {@code className}.
     */
    public boolean mayContainClass(String className) {
        if (className == null || className.isEmpty()) {
            return false;
        }
        ensureIndexed();
        int dot = className.lastIndexOf('.');
        String dir = dot <= 0 ? "" : className.substring(0, dot).replace('.', '/');
        if (knownPackages.containsKey(dir)) {
            return true;
        }
        DirSource[] dirs = fallbackDirs;
        for (DirSource ds : dirs) {
            if (new File(ds.dir, dir).isDirectory()) {
                return true;
            }
        }
        return false;
    }

    public boolean hasClassResource(String className) {
        if (className == null || className.isEmpty()) {
            return false;
        }
        ensureIndexed();
        String path = className.replace('.', '/') + ".class";
        JarSource[] candidates = candidatesForResource(path);
        if (candidates == null) {
            return false;
        }
        for (JarSource src : candidates) {
            if (src.jarFile.getJarEntry(path) != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reports unexpected failures inside {@code ActualClassLoader.findClass} before they are wrapped
     * into {@link ClassNotFoundException} or masked by background class-initializer errors.
     */
    public static void onFindClassThrowable(ClassLoader loader, String className, Throwable throwable) {
        if (throwable == null) {
            return;
        }
        boolean unexpected = !(throwable instanceof ClassNotFoundException) || throwable.getCause() != null;
        if (!unexpected && loader != null && className != null) {
            ArchiveResourceIndex index = forLoader(loader);
            if (index != null && index.hasClassResource(className)) {
                unexpected = true;
            }
        }
        if (unexpected) {
            TurboConfig.warn("ActualClassLoader.findClass failed for " + className
                    + " [thread=" + Thread.currentThread().getName() + "]", throwable);
            if (!TurboConfig.isDebug()) {
                throwable.printStackTrace(System.err);
            }
        }
    }

    /**
     * Used by {@code ActualClassLoader.loadClass} to skip parent delegation when {@code className}
     * cannot exist in boot/application classloaders and its package is indexed in mod JARs.
     */
    public static boolean shouldBypassParent(ClassLoader loader, String className) {
        ArchiveResourceIndex index = forLoader(loader);
        if (index == null) {
            return false;
        }
        if (ParentPackageIndex.mayExistInParent(className)) {
            return false;
        }
        return index.mayContainClass(className);
    }

    public static URL findResource(ClassLoader loader, String rawName) {
        ArchiveResourceIndex index = forLoader(loader);
        if (index == null || rawName == null) {
            return null;
        }
        return index.findResourceUrl(rawName);
    }

    public static List<URL> findResourcesList(ClassLoader loader, String rawName) {
        ArchiveResourceIndex index = forLoader(loader);
        if (index == null || rawName == null) {
            return Collections.emptyList();
        }
        return index.findAllResourceUrls(rawName);
    }

    public URL findResourceUrl(String rawName) {
        ensureIndexed();
        String name = normalizeResourceName(rawName);
        if (name == null) {
            return null;
        }
        JarSource bestJar = null;
        JarSource[] candidates = candidatesForResource(name);
        if (candidates != null) {
            for (JarSource src : candidates) {
                if (src.jarFile.getJarEntry(name) != null) {
                    bestJar = src;
                    break;
                }
            }
        }
        int bestOrder = bestJar != null ? bestJar.order : Integer.MAX_VALUE;
        for (DirSource ds : fallbackDirs) {
            if (ds.order >= bestOrder) {
                break;
            }
            if (new File(ds.dir, name).isFile()) {
                try {
                    return ds.createEntryUrl(name);
                } catch (MalformedURLException ignored) {
                    // continue checking
                }
            }
        }
        if (bestJar != null) {
            try {
                return bestJar.createEntryUrl(name);
            } catch (MalformedURLException ignored) {
                // fallback to scan remaining candidates if malformed
                if (candidates != null) {
                    for (JarSource src : candidates) {
                        if (src != bestJar && src.jarFile.getJarEntry(name) != null) {
                            try {
                                return src.createEntryUrl(name);
                            } catch (MalformedURLException ignored2) {
                                // continue
                            }
                        }
                    }
                }
            }
        }
        return null;
    }

    public List<URL> findAllResourceUrls(String rawName) {
        ensureIndexed();
        String name = normalizeResourceName(rawName);
        if (name == null) {
            return Collections.emptyList();
        }
        JarSource[] candidates = candidatesForResource(name);
        DirSource[] dirs = fallbackDirs;
        if ((candidates == null || candidates.length == 0) && dirs.length == 0) {
            return Collections.emptyList();
        }
        List<URL> urls = new ArrayList<>((candidates == null ? 0 : candidates.length) + dirs.length);
        int ci = 0;
        int di = 0;
        int clen = candidates == null ? 0 : candidates.length;
        int dlen = dirs.length;
        while (ci < clen || di < dlen) {
            boolean pickJar = di >= dlen || (ci < clen && candidates[ci].order < dirs[di].order);
            if (pickJar) {
                JarSource src = candidates[ci++];
                if (src.jarFile.getJarEntry(name) != null) {
                    try {
                        urls.add(src.createEntryUrl(name));
                    } catch (MalformedURLException ignored) {
                        // ignore malformed
                    }
                }
            } else {
                DirSource ds = dirs[di++];
                if (new File(ds.dir, name).isFile()) {
                    try {
                        urls.add(ds.createEntryUrl(name));
                    } catch (MalformedURLException ignored) {
                        // ignore malformed
                    }
                }
            }
        }
        return urls;
    }

    /**
     * Resolves class bytes directly from the indexed JAR when possible, reading only once and
     * reusing cached Manifest and CodeSigner status. Returns null if the class only exists in
     * fallback URLs or does not exist at all (check {@link #hasFallbackUrls()}).
     */
    public static ResolvedClassBytes resolveForFindClass(
            ClassLoader loader,
            String fileName,
            String untransformedName,
            boolean needMetadata,
            Map<String, byte[]> resourceCache
    ) throws IOException {
        ArchiveResourceIndex index = forLoader(loader);
        if (index == null) {
            return null;
        }
        index.ensureIndexed();
        String cleanPath = normalizeResourceName(fileName);
        JarSource bestJar = null;
        JarEntry bestEntry = null;
        JarSource[] candidates = cleanPath == null ? null : index.candidatesForResource(cleanPath);
        if (candidates != null) {
            for (JarSource src : candidates) {
                JarEntry entry = src.jarFile.getJarEntry(cleanPath);
                if (entry != null) {
                    bestJar = src;
                    bestEntry = entry;
                    break;
                }
            }
        }
        if (cleanPath != null) {
            int bestOrder = bestJar != null ? bestJar.order : Integer.MAX_VALUE;
            for (DirSource ds : index.fallbackDirs) {
                if (ds.order >= bestOrder) {
                    break;
                }
                File f = new File(ds.dir, cleanPath);
                if (f.isFile()) {
                    byte[] cached = resourceCache != null ? resourceCache.get(untransformedName) : null;
                    byte[] bytes = cached != null ? cached : Files.readAllBytes(f.toPath());
                    if (cached == null && resourceCache != null && bytes != null) {
                        resourceCache.putIfAbsent(untransformedName, bytes);
                    }
                    URL entryUrl = ds.createEntryUrl(cleanPath);
                    return new ResolvedClassBytes(bytes, entryUrl, ds.dirUrl, null, false, ds.dir.getName(), null);
                }
            }
        }
        if (bestJar != null) {
            byte[] cached = resourceCache != null ? resourceCache.get(untransformedName) : null;
            byte[] bytes;
            CodeSigner[] signers = null;
            if (cached != null && (!needMetadata || !bestJar.isSigned)) {
                bytes = cached;
            } else {
                try (InputStream in = bestJar.jarFile.getInputStream(bestEntry)) {
                    bytes = readStreamFully(in, bestEntry.getSize());
                }
                if (resourceCache != null && bytes != null) {
                    resourceCache.putIfAbsent(untransformedName, bytes);
                }
                if (needMetadata && bestJar.isSigned) {
                    signers = bestEntry.getCodeSigners();
                }
            }
            Manifest manifest = null;
            boolean hasSealed = false;
            if (needMetadata) {
                manifest = bestJar.getManifestCached();
                hasSealed = bestJar.hasAnySealed();
            }
            return new ResolvedClassBytes(
                    bytes,
                    bestJar.createEntryUrl(cleanPath),
                    bestJar.jarFileUrl,
                    manifest,
                    hasSealed,
                    bestJar.jarFile.getName(),
                    signers
            );
        }
        return null;
    }

    /**
     * Reads raw classfile bytes directly from the indexed JAR or directory without running any bytecode
     * transformers or triggering {@code defineClass}. Used by transformer hierarchy checks.
     */
    public static byte[] getRawClassBytesQuiet(ClassLoader loader, String internalName) {
        if (loader == null || internalName == null || internalName.isEmpty()) {
            return null;
        }
        ArchiveResourceIndex index = forLoader(loader);
        if (index == null) {
            return null;
        }
        index.ensureIndexed();
        String resourcePath = internalName + ".class";
        JarSource bestJar = null;
        JarEntry bestEntry = null;
        JarSource[] candidates = index.candidatesForResource(resourcePath);
        if (candidates != null) {
            for (JarSource src : candidates) {
                JarEntry entry = src.jarFile.getJarEntry(resourcePath);
                if (entry != null) {
                    bestJar = src;
                    bestEntry = entry;
                    break;
                }
            }
        }
        int bestOrder = bestJar != null ? bestJar.order : Integer.MAX_VALUE;
        for (DirSource ds : index.fallbackDirs) {
            if (ds.order >= bestOrder) {
                break;
            }
            File f = new File(ds.dir, resourcePath);
            if (f.isFile()) {
                try {
                    return Files.readAllBytes(f.toPath());
                } catch (IOException ignored) {
                    return null;
                }
            }
        }
        if (bestJar != null) {
            try (InputStream in = bestJar.jarFile.getInputStream(bestEntry)) {
                return readStreamFully(in, bestEntry.getSize());
            } catch (IOException ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * Fast {@code getClassBytes} implementation for indexed JARs. Returns a sentinel miss only when
     * {@link #hasFallbackUrls()} is false; otherwise returns null so caller can try fallback URLs.
     */
    public static byte[] getClassBytesFromIndex(
            ClassLoader loader,
            String className,
            Map<String, byte[]> resourceCache,
            Set<String> negativeResourceCache
    ) throws IOException {
        return getClassBytesFromIndex(loader, className, resourceCache, negativeResourceCache, true);
    }

    private static byte[] getClassBytesFromIndex(
            ClassLoader loader,
            String className,
            Map<String, byte[]> resourceCache,
            Set<String> negativeResourceCache,
            boolean allowReservedFallback
    ) throws IOException {
        if (negativeResourceCache != null && negativeResourceCache.contains(className)) {
            return null;
        }
        if (resourceCache != null) {
            byte[] cached = resourceCache.get(className);
            if (cached != null) {
                return cached;
            }
        }
        if (allowReservedFallback && isWindowsReservedSimpleName(className)) {
            byte[] suffixed = getClassBytesFromIndex(loader, className + "_", resourceCache, negativeResourceCache, false);
            if (suffixed != null) {
                if (resourceCache != null) {
                    resourceCache.put(className, suffixed);
                }
                return suffixed;
            }
        }
        ArchiveResourceIndex index = forLoader(loader);
        if (index == null) {
            return null;
        }
        index.ensureIndexed();
        String resourcePath = className.replace('.', '/') + ".class";
        JarSource bestJar = null;
        JarEntry bestEntry = null;
        JarSource[] candidates = index.candidatesForResource(resourcePath);
        if (candidates != null) {
            for (JarSource src : candidates) {
                JarEntry entry = src.jarFile.getJarEntry(resourcePath);
                if (entry != null) {
                    bestJar = src;
                    bestEntry = entry;
                    break;
                }
            }
        }
        int bestOrder = bestJar != null ? bestJar.order : Integer.MAX_VALUE;
        for (DirSource ds : index.fallbackDirs) {
            if (ds.order >= bestOrder) {
                break;
            }
            File f = new File(ds.dir, resourcePath);
            if (f.isFile()) {
                byte[] data = Files.readAllBytes(f.toPath());
                if (resourceCache != null && data != null) {
                    resourceCache.put(className, data);
                }
                return data;
            }
        }
        if (bestJar != null) {
            byte[] data;
            try (InputStream in = bestJar.jarFile.getInputStream(bestEntry)) {
                data = readStreamFully(in, bestEntry.getSize());
            }
            if (resourceCache != null && data != null) {
                resourceCache.put(className, data);
            }
            return data;
        }
        if (!index.hasFallbackUrls && negativeResourceCache != null) {
            negativeResourceCache.add(className);
        }
        return null;
    }

    private static boolean isWindowsReservedSimpleName(String name) {
        if (name == null || name.isEmpty() || name.endsWith("_")
                || name.indexOf('.') >= 0 || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ENGLISH);
        for (String reserved : WINDOWS_RESERVED_NAMES) {
            if (lower.startsWith(reserved)) {
                return true;
            }
        }
        return false;
    }

    private JarSource[] candidatesForResource(String cleanPath) {
        int slash = cleanPath.lastIndexOf('/');
        String dir = slash <= 0 ? "" : cleanPath.substring(0, slash);
        JarSource[] direct = dirToSources.get(dir);
        if (direct != null) {
            return direct;
        }
        // Directory entry queries like "assets/modid" or "assets/modid/" might look under parent or self
        if (cleanPath.endsWith("/")) {
            String trimmed = cleanPath.substring(0, cleanPath.length() - 1);
            JarSource[] d2 = dirToSources.get(trimmed);
            if (d2 != null) {
                return d2;
            }
        }
        return dirToSources.get(cleanPath);
    }

    /**
     * Closes open {@link JarFile} instances tracked by this index and detaches it from its loader.
     * Intended primarily for clean test teardown.
     */
    public void close() {
        synchronized (indexLock) {
            Set<JarFile> unique = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (JarSource[] arr : dirToSources.values()) {
                for (JarSource s : arr) {
                    unique.add(s.jarFile);
                }
            }
            for (JarFile jf : unique) {
                try {
                    jf.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
            dirToSources.clear();
            knownPackages.clear();
            fallbackDirs = new DirSource[0];
        }
        ClassLoader owner = ownerRef.get();
        if (owner != null) {
            INSTANCES.remove(owner, this);
            if (lastLoader == owner) {
                lastLoader = null;
                lastIndex = null;
            }
        }
    }

    private void ensureIndexed() {
        if (!hasPendingUrls) {
            return;
        }
        synchronized (indexLock) {
            if (!hasPendingUrls) {
                return;
            }
            hasPendingUrls = false;
            List<QueuedUrl> batch = new ArrayList<>();
            QueuedUrl q;
            while ((q = pendingUrls.poll()) != null) {
                batch.add(q);
            }
            if (!pendingUrls.isEmpty()) {
                hasPendingUrls = true;
            }
            if (batch.isEmpty()) {
                return;
            }
            long startNs = TurboConfig.isDebug() ? System.nanoTime() : 0L;
            List<IndexedJarBatch> parsed = indexBatch(batch);
            mergeBatches(parsed);
            if (TurboConfig.isDebug()) {
                long ms = (System.nanoTime() - startNs) / 1_000_000L;
                TurboConfig.debugLog("Indexed " + batch.size() + " URLs (" + dirToSources.size()
                        + " dir buckets) in " + ms + " ms");
            }
        }
    }

    private static final class IndexedJarBatch {
        final int order;
        final JarSource source;
        final DirSource dirSource;
        final Set<String> dirs;

        IndexedJarBatch(JarSource source, Set<String> dirs) {
            this.order = source.order;
            this.source = source;
            this.dirSource = null;
            this.dirs = dirs;
        }

        IndexedJarBatch(DirSource dirSource) {
            this.order = dirSource.order;
            this.source = null;
            this.dirSource = dirSource;
            this.dirs = Collections.emptySet();
        }
    }

    private List<IndexedJarBatch> indexBatch(List<QueuedUrl> batch) {
        if (batch.size() < 16) {
            List<IndexedJarBatch> out = new ArrayList<>(batch.size());
            for (QueuedUrl item : batch) {
                IndexedJarBatch res = indexSingleUrl(item);
                if (res != null) {
                    out.add(res);
                }
            }
            return out;
        }
        List<IndexedJarBatch> out = Collections.synchronizedList(new ArrayList<>(batch.size()));
        batch.parallelStream().forEach(item -> {
            IndexedJarBatch res = indexSingleUrl(item);
            if (res != null) {
                out.add(res);
            }
        });
        // Restore deterministic addURL order
        out.sort((a, b) -> Integer.compare(a.order, b.order));
        return out;
    }

    private IndexedJarBatch indexSingleUrl(QueuedUrl item) {
        URL url = item.url;
        if (!"file".equalsIgnoreCase(url.getProtocol())) {
            hasFallbackUrls = true;
            return null;
        }
        File file;
        try {
            URI uri = url.toURI();
            file = Paths.get(uri).toFile();
        } catch (Exception e) {
            file = new File(url.getPath());
        }
        if (file.isDirectory()) {
            try {
                return new IndexedJarBatch(new DirSource(item.order, file, file.toURI().toURL()));
            } catch (MalformedURLException e) {
                hasFallbackUrls = true;
                return null;
            }
        }
        if (!file.isFile()) {
            // Non-existent path on classpath (nothing can resolve from it either)
            return null;
        }
        try {
            JarFile jarFile = new JarFile(file, true, ZipFile.OPEN_READ, JarFile.runtimeVersion());
            URL canonicalFileUrl = file.toURI().toURL();
            boolean signed = false;
            Set<String> dirs = new LinkedHashSet<>(32);
            String lastDir = null;

            Enumeration<JarEntry> en = jarFile.entries();
            while (en.hasMoreElements()) {
                JarEntry entry = en.nextElement();
                String raw = entry.getName();
                if (raw == null || raw.isEmpty()) {
                    continue;
                }
                if (!signed && raw.startsWith("META-INF/") && isSignatureFile(raw)) {
                    signed = true;
                }
                String effective = raw;
                if (effective.startsWith("/")) {
                    effective = effective.substring(1);
                }
                if (effective.startsWith("META-INF/versions/")) {
                    String stripped = stripMultiReleasePrefix(effective);
                    if (stripped != null) {
                        addDirAndAncestors(stripped, dirs, lastDir);
                    }
                }
                int slash = effective.lastIndexOf('/');
                String dir = slash <= 0 ? "" : effective.substring(0, slash);
                if (!dir.equals(lastDir)) {
                    lastDir = dir;
                    dirs.add(dir);
                }
                if (entry.isDirectory()) {
                    String trimmed = effective.endsWith("/") ? effective.substring(0, effective.length() - 1) : effective;
                    if (!trimmed.isEmpty()) {
                        dirs.add(trimmed);
                    }
                }
            }
            JarSource src = new JarSource(item.order, file, jarFile, canonicalFileUrl, signed);
            return new IndexedJarBatch(src, dirs);
        } catch (IOException e) {
            hasFallbackUrls = true;
            return null;
        }
    }

    private void mergeBatches(List<IndexedJarBatch> batches) {
        Map<String, List<JarSource>> temp = new HashMap<>(Math.max(256, batches.size() * 8));
        List<DirSource> addedDirs = null;
        for (IndexedJarBatch batch : batches) {
            if (batch.dirSource != null) {
                if (addedDirs == null) {
                    addedDirs = new ArrayList<>(4);
                }
                addedDirs.add(batch.dirSource);
                continue;
            }
            for (String dir : batch.dirs) {
                temp.computeIfAbsent(dir, k -> new ArrayList<>(2)).add(batch.source);
            }
        }
        if (addedDirs != null) {
            DirSource[] existingDirs = fallbackDirs;
            DirSource[] mergedDirs = new DirSource[existingDirs.length + addedDirs.size()];
            System.arraycopy(existingDirs, 0, mergedDirs, 0, existingDirs.length);
            for (int i = 0; i < addedDirs.size(); i++) {
                mergedDirs[existingDirs.length + i] = addedDirs.get(i);
            }
            java.util.Arrays.sort(mergedDirs, (a, b) -> Integer.compare(a.order, b.order));
            fallbackDirs = mergedDirs;
        }
        for (Map.Entry<String, List<JarSource>> e : temp.entrySet()) {
            String dir = e.getKey();
            knownPackages.putIfAbsent(dir, Boolean.TRUE);
            List<JarSource> added = e.getValue();
            dirToSources.compute(dir, (k, existing) -> {
                if (existing == null) {
                    return added.toArray(new JarSource[0]);
                }
                JarSource[] merged = new JarSource[existing.length + added.size()];
                System.arraycopy(existing, 0, merged, 0, existing.length);
                for (int i = 0; i < added.size(); i++) {
                    merged[existing.length + i] = added.get(i);
                }
                return merged;
            });
        }
    }

    private static void addDirAndAncestors(String stripped, Set<String> dirs, String lastDir) {
        int slash = stripped.lastIndexOf('/');
        String dir = slash <= 0 ? "" : stripped.substring(0, slash);
        dirs.add(dir);
    }

    private static String stripMultiReleasePrefix(String name) {
        // META-INF/versions/<N>/rest
        int prefixLen = "META-INF/versions/".length();
        int nextSlash = name.indexOf('/', prefixLen);
        if (nextSlash <= prefixLen || nextSlash + 1 >= name.length()) {
            return null;
        }
        return name.substring(nextSlash + 1);
    }

    private static boolean isSignatureFile(String name) {
        int len = name.length();
        if (len < 12 || name.indexOf('/', 9) >= 0) {
            return false; // signature files sit directly inside META-INF/
        }
        String upper = name.toUpperCase(Locale.ROOT);
        return upper.endsWith(".SF") || upper.endsWith(".DSA") || upper.endsWith(".RSA") || upper.endsWith(".EC");
    }

    private static String normalizeResourceName(String rawName) {
        if (rawName == null || rawName.isEmpty()) {
            return null;
        }
        return rawName.charAt(0) == '/' ? rawName.substring(1) : rawName;
    }

    static byte[] readStreamFully(InputStream in, long knownSize) throws IOException {
        if (knownSize >= 0 && knownSize <= 16 * 1024 * 1024) {
            int expected = (int) knownSize;
            byte[] buf = new byte[expected];
            int pos = 0;
            while (pos < expected) {
                int r = in.read(buf, pos, expected - pos);
                if (r < 0) {
                    break;
                }
                pos += r;
            }
            if (pos == expected) {
                // Verify EOF directly via read(); never discard buf when available() > 0.
                int extra = in.read();
                if (extra < 0) {
                    return buf;
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream(expected + 64);
                out.write(buf, 0, pos);
                out.write(extra);
                transferRemainder(in, out);
                return out.toByteArray();
            }
            byte[] exact = new byte[pos];
            System.arraycopy(buf, 0, exact, 0, pos);
            return exact;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        transferRemainder(in, out);
        return out.toByteArray();
    }

    private static void transferRemainder(InputStream in, ByteArrayOutputStream out) throws IOException {
        byte[] buf = new byte[4096];
        int r;
        while ((r = in.read(buf)) >= 0) {
            out.write(buf, 0, r);
        }
    }

    static String encodeJarPath(String path) {
        boolean needsEncode = false;
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '%' || c == '#' || c == '?' || c == ' ' || c > 0x7E) {
                needsEncode = true;
                break;
            }
        }
        if (!needsEncode) {
            return path;
        }
        StringBuilder sb = new StringBuilder(path.length() + 8);
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            switch (c) {
                case '%' -> sb.append("%25");
                case '#' -> sb.append("%23");
                case '?' -> sb.append("%3F");
                case ' ' -> sb.append("%20");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }
}
