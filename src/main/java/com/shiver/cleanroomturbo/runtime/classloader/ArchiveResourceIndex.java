package com.shiver.cleanroomturbo.runtime.classloader;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.runtime.bytecode.ClassFileScanner;
import com.shiver.cleanroomturbo.runtime.cache.PersistentByteCache;
import com.shiver.cleanroomturbo.runtime.cache.RawClassDiskCache;
import com.shiver.cleanroomturbo.runtime.cache.RuntimeDiskCaches;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;
import java.net.JarURLConnection;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringTokenizer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Thread-safe, per-directory indexed archive resource lookup attached to {@code ActualClassLoader}.
 *
 * <p>Replaces linear scans over ~600 {@code URLClassPath$JarLoader} instances with an O(1) directory-bucketed
 * index preserving exact classpath URL ordering, caches {@link Manifest} and sealing flags per JAR,
 * and avoids double resource resolution during {@code ActualClassLoader.findClass}.</p>
 */
public final class ArchiveResourceIndex {

    private static final boolean DISABLE_CP_URL_CHECK = isClassPathUrlCheckDisabled();

    private static boolean isClassPathUrlCheckDisabled() {
        String prop = System.getProperty("jdk.net.URLClassPath.disableClassPathURLCheck");
        return prop != null && ("true".equals(prop) || prop.isEmpty());
    }

    private static final String[] WINDOWS_RESERVED_NAMES = {
        "con", "prn", "aux", "nul", "com0", "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
        "lpt0", "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9"
    };

    private static final Map<ClassLoader, ArchiveResourceIndex> INSTANCES = new ConcurrentHashMap<>(4);
    private static volatile LoaderIndexCache lastCache;

    private record LoaderIndexCache(ClassLoader loader, ArchiveResourceIndex index) {}

    private final WeakReference<ClassLoader> ownerRef;
    private final ConcurrentLinkedQueue<URL> pendingUrls = new ConcurrentLinkedQueue<>();
    private final Set<String> seenUrlKeys = new HashSet<>(1024);
    private final Object indexLock = new Object();
    private int nextAssignedOrder;
    private volatile boolean hasPendingUrls;

    private final ConcurrentHashMap<String, JarSource[]> dirToSources = new ConcurrentHashMap<>(4096);
    private final ConcurrentHashMap<String, Boolean> knownPackages = new ConcurrentHashMap<>(4096);
    private volatile DirSource[] fallbackDirs = new DirSource[0];
    private volatile FallbackSource[] fallbackSources = new FallbackSource[0];

    private static final long CLASS_BYTES_LIMIT = 128L * 1024 * 1024;
    private final AtomicLong retainedClassBytes = new AtomicLong();
    private final LongAdder classReads = new LongAdder();
    private final LongAdder classByteHits = new LongAdder();
    private final LongAdder entryHits = new LongAdder();
    private final LongAdder headerHits = new LongAdder();
    private final LongAdder cachedClasses = new LongAdder();
    private volatile Map<String, byte[]> preloadResourceCache;
    private final Map<String, byte[]> preloadOwned = new ConcurrentHashMap<>();
    private final Set<String> preloadArchives = new HashSet<>();
    private Map<String, byte[]> preloadTarget;
    private long preloadLimit;
    private final AtomicLong preloadedBytes = new AtomicLong();
    private final LongAdder preloadedClasses = new LongAdder();
    private final LongAdder preloadMillis = new LongAdder();
    private final LongAdder preloadPasses = new LongAdder();
    private final Set<JarSource> preVerifiedSignedJars = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<CachedClass> preVerifiedEntries = new ConcurrentLinkedQueue<>();
    private final AtomicLong preVerifiedSignedBytes = new AtomicLong();
    private volatile boolean signedPreloadCancelled;
    private volatile boolean startupCachesReleased;

    public record PreloadStats(long classes, long bytes, long millis, long passes) {}

    public static PreloadStats preloadStats() {
        long classes = 0;
        long bytes = 0;
        long millis = 0;
        long passes = 0;
        for (ArchiveResourceIndex index : INSTANCES.values()) {
            classes += index.preloadedClasses.sum();
            bytes += index.preloadedBytes.get() + index.preVerifiedSignedBytes.get();
            millis += index.preloadMillis.sum();
            passes += index.preloadPasses.sum();
        }
        return new PreloadStats(classes, bytes, millis, passes);
    }

    public static void releasePreloadedClasses() {
        for (ArchiveResourceIndex index : INSTANCES.values()) {
            index.signedPreloadCancelled = true;
            Map<String, byte[]> resourceCache = index.preloadResourceCache;
            index.preloadResourceCache = null;
            if (resourceCache != null) {
                index.preloadOwned.forEach((name, value) -> resourceCache.remove(name, value));
            }
            index.preloadOwned.clear();
            index.preloadArchives.clear();
            index.preloadTarget = null;
            index.releasePreVerifiedSignedClasses();
        }
    }

    /**
     * Releases post-startup class entry caches, duplicate unverified ZipFile handles, and strong
     * Manifest references while keeping the O(1) directory index and JarFile handles live for rare
     * lazy classloading after startup.
     */
    public static void releaseStartupCaches() {
        releasePreloadedClasses();
        int clearedEntries = 0;
        int softenedManifests = 0;
        int closedUnverified = 0;
        long freedRetainedBytes = 0;
        for (ArchiveResourceIndex index : INSTANCES.values()) {
            Set<JarSource> uniqueSources = Collections.newSetFromMap(new IdentityHashMap<>());
            synchronized (index.indexLock) {
                index.startupCachesReleased = true;
                freedRetainedBytes += index.retainedClassBytes.getAndSet(0);
                for (JarSource[] arr : index.dirToSources.values()) {
                    for (JarSource s : arr) {
                        uniqueSources.add(s);
                    }
                }
                for (JarSource s : uniqueSources) {
                    s.startupReleased = true;
                    s.diskCache = null;
                }
            }
            for (JarSource s : uniqueSources) {
                clearedEntries += s.classEntries.size();
                s.classEntries.clear();
                if (s.closeUnverifiedQuietly()) {
                    closedUnverified++;
                }
                if (s.demoteManifestToSoft()) {
                    softenedManifests++;
                }
            }
        }
        if (clearedEntries > 0 || softenedManifests > 0 || closedUnverified > 0 || freedRetainedBytes > 0) {
            TurboConfig.info("ArchiveResourceIndex post-startup cleanup: clearedEntries=" + clearedEntries
                    + ", softenedManifests=" + softenedManifests
                    + ", closedUnverifiedZips=" + closedUnverified
                    + ", freedRetainedBytes=" + freedRetainedBytes);
        }
    }

    private void releasePreVerifiedSignedClasses() {
        CachedClass entry;
        while ((entry = preVerifiedEntries.poll()) != null) {
            entry.clearPreVerified();
        }
        preVerifiedSignedJars.clear();
        preVerifiedSignedBytes.set(0);
    }

    public record ClassCacheStats(
            long reads, long byteHits, long entryHits, long headerHits, long cachedClasses, long retainedBytes) {}

    public ClassCacheStats classCacheStats() {
        return new ClassCacheStats(
                classReads.sum(),
                classByteHits.sum(),
                entryHits.sum(),
                headerHits.sum(),
                cachedClasses.sum(),
                retainedClassBytes.get());
    }

    public static void logClassCacheStats() {
        for (ArchiveResourceIndex index : INSTANCES.values()) {
            if (index.classReads.sum() > 0) {
                TurboConfig.info("Foundation class cache: " + index.classCacheStats());
            }
        }
    }

    private boolean retainClassBytes(int size) {
        if (startupCachesReleased) {
            return false;
        }
        long total = retainedClassBytes.addAndGet(size);
        if (total > CLASS_BYTES_LIMIT) {
            retainedClassBytes.addAndGet(-size);
            return false;
        }
        cachedClasses.increment();
        return true;
    }

    private ArchiveResourceIndex(ClassLoader owner) {
        this.ownerRef = new WeakReference<>(owner);
    }

    public static final class JarSource {
        public final int order;
        public final File file;
        public final JarFile jarFile;
        public final URL jarFileUrl;
        public final URL jarRootUrl;
        public final String jarUrlPrefix;
        public final String jarSpecPrefix;
        public final boolean isSigned;

        private volatile boolean manifestLoaded;
        private volatile Manifest cachedManifest;
        private volatile SoftReference<Manifest> softManifest;
        private volatile boolean manifestSoftened;
        private volatile boolean manifestAbsent;
        private volatile boolean hasAnySealedEntries;
        private volatile boolean startupReleased;
        private volatile ZipFile unverifiedZip;
        private int unverifiedUsers;
        private boolean unverifiedClosePending;
        private final ConcurrentHashMap<String, CachedClass> classEntries = new ConcurrentHashMap<>();
        private volatile RawClassDiskCache.Archive diskCache;

        private RawClassDiskCache.Archive diskCache() {
            if (startupReleased) {
                return null;
            }
            if (diskCache == null && !isSigned) {
                diskCache = RuntimeDiskCaches.rawArchive(file.toPath(), false);
            }
            return diskCache;
        }

        private CachedClass classEntry(String path, ArchiveResourceIndex index) {
            if (!TurboConfig.isClassBytesCacheEnabled() || index.startupCachesReleased || startupReleased) {
                JarEntry entry = jarFile.getJarEntry(path);
                return entry == null ? CachedClass.MISSING : new CachedClass(entry);
            }
            CachedClass cached = classEntries.get(path);
            if (cached != null) {
                index.entryHits.increment();
                return cached;
            }
            JarEntry entry = jarFile.getJarEntry(path);
            CachedClass created = entry == null ? CachedClass.MISSING : new CachedClass(entry);
            CachedClass previous = classEntries.putIfAbsent(path, created);
            if (previous == null && (index.startupCachesReleased || startupReleased)) {
                classEntries.remove(path, created);
            }
            return previous != null ? previous : created;
        }

        JarSource(int order, File file, JarFile jarFile, URL jarFileUrl, boolean isSigned) {
            this.order = order;
            this.file = file;
            this.jarFile = jarFile;
            this.jarFileUrl = jarFileUrl;
            this.jarSpecPrefix = jarFileUrl.toExternalForm() + "!/";
            this.jarUrlPrefix = "jar:" + this.jarSpecPrefix;
            URL rootUrl;
            try {
                rootUrl = new URL("jar", "", -1, this.jarSpecPrefix);
            } catch (MalformedURLException ignored) {
                rootUrl = jarFileUrl;
            }
            this.jarRootUrl = rootUrl;
            this.isSigned = isSigned;
        }

        JarSource(int order, File file, JarFile jarFile, URL jarFileUrl, boolean isSigned, Manifest preloaded) {
            this(order, file, jarFile, jarFileUrl, isSigned);
            this.cachedManifest = preloaded;
            this.manifestAbsent = preloaded == null;
            this.hasAnySealedEntries = detectSealed(preloaded);
            this.manifestLoaded = true;
        }

        public Manifest getManifestCached() {
            Manifest mf = this.cachedManifest;
            if (mf != null) {
                return mf;
            }
            if (this.manifestAbsent) {
                return null;
            }
            SoftReference<Manifest> ref = this.softManifest;
            mf = ref != null ? ref.get() : null;
            if (mf != null) {
                return mf;
            }
            synchronized (this) {
                mf = this.cachedManifest;
                if (mf != null) {
                    return mf;
                }
                if (this.manifestAbsent) {
                    return null;
                }
                ref = this.softManifest;
                mf = ref != null ? ref.get() : null;
                if (mf != null) {
                    return mf;
                }
                try {
                    mf = jarFile.getManifest();
                } catch (IOException ignored) {
                    mf = null;
                }
                this.manifestAbsent = mf == null;
                this.hasAnySealedEntries = detectSealed(mf);
                if (mf != null) {
                    if (this.manifestSoftened) {
                        this.softManifest = new SoftReference<>(mf);
                    } else {
                        this.cachedManifest = mf;
                    }
                } else {
                    this.cachedManifest = null;
                    this.softManifest = null;
                }
                this.manifestLoaded = true;
                return mf;
            }
        }

        boolean demoteManifestToSoft() {
            synchronized (this) {
                manifestSoftened = true;
                Manifest strong = this.cachedManifest;
                if (strong != null) {
                    this.softManifest = new SoftReference<>(strong);
                    this.cachedManifest = null;
                    return true;
                }
                return false;
            }
        }

        public boolean hasAnySealed() {
            if (!manifestLoaded) {
                getManifestCached();
            }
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
            return new URL("jar", "", -1, jarSpecPrefix + encodeJarPath(cleanEntryPath));
        }

        /**
         * Reads an entry without running {@code JarVerifier} signature hashing.
         * Uses ref-counted borrowing on {@code unverifiedZip} so {@link #closeUnverifiedQuietly()}
         * never closes a {@link ZipFile} underneath an in-flight reader.
         */
        byte[] readUnverifiedBytes(JarEntry entry) throws IOException {
            ZipFile zf = acquireUnverifiedZip();
            if (zf == null) {
                return readFromJarOrTempUnverified(entry);
            }
            try {
                ZipEntry ze = zf.getEntry(entry.getRealName());
                if (ze != null) {
                    try (InputStream in = zf.getInputStream(ze)) {
                        return readStreamFully(in, ze.getSize());
                    }
                }
            } finally {
                releaseUnverifiedZip();
            }
            return readFromJarOrTempUnverified(entry);
        }

        private byte[] readFromJarOrTempUnverified(JarEntry entry) throws IOException {
            try (InputStream in = jarFile.getInputStream(entry)) {
                return readStreamFully(in, entry.getSize());
            } catch (SecurityException e) {
                if (!isSigned) {
                    throw e;
                }
                try (ZipFile temp = new ZipFile(this.file)) {
                    ZipEntry ze = temp.getEntry(entry.getRealName());
                    if (ze == null) {
                        throw e;
                    }
                    try (InputStream in = temp.getInputStream(ze)) {
                        return readStreamFully(in, ze.getSize());
                    }
                }
            }
        }

        private ZipFile acquireUnverifiedZip() throws IOException {
            if (!isSigned || startupReleased) {
                return null;
            }
            synchronized (this) {
                if (startupReleased || unverifiedClosePending) {
                    return null;
                }
                ZipFile zf = this.unverifiedZip;
                if (zf == null) {
                    zf = new ZipFile(this.file);
                    this.unverifiedZip = zf;
                }
                this.unverifiedUsers++;
                return zf;
            }
        }

        private void releaseUnverifiedZip() {
            ZipFile toClose = null;
            synchronized (this) {
                if (this.unverifiedUsers > 0) {
                    this.unverifiedUsers--;
                }
                if (this.unverifiedUsers == 0 && this.unverifiedClosePending) {
                    toClose = this.unverifiedZip;
                    this.unverifiedZip = null;
                    this.unverifiedClosePending = false;
                }
            }
            if (toClose != null) {
                try {
                    toClose.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
        }

        boolean closeUnverifiedQuietly() {
            ZipFile toClose = null;
            boolean hadZip;
            synchronized (this) {
                hadZip = this.unverifiedZip != null;
                if (!hadZip) {
                    this.unverifiedClosePending = false;
                    return false;
                }
                if (this.unverifiedUsers == 0) {
                    toClose = this.unverifiedZip;
                    this.unverifiedZip = null;
                    this.unverifiedClosePending = false;
                } else {
                    this.unverifiedClosePending = true;
                }
            }
            if (toClose != null) {
                try {
                    toClose.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
            return hadZip;
        }
    }

    private record VerifiedBytesSnapshot(byte[] bytes, CodeSigner[] signers) {}

    private static final class CachedClass {
        static final CachedClass MISSING = new CachedClass(null);
        final JarEntry entry;
        private URL entryUrl;
        private byte[] rawBytes;
        private boolean verified;
        private boolean preVerified;
        private CodeSigner[] signers;
        private boolean headerParsed;
        private ClassFileScanner.SuperHeader header;

        CachedClass(JarEntry entry) {
            this.entry = entry;
        }

        synchronized boolean isVerified() {
            return verified && rawBytes != null;
        }

        synchronized boolean publishPreVerified(byte[] bytes, CodeSigner[] verifiedSigners) {
            if (verified && rawBytes != null) {
                return false;
            }
            this.rawBytes = bytes;
            this.signers = verifiedSigners;
            this.verified = true;
            this.preVerified = true;
            return true;
        }

        synchronized void clearPreVerified() {
            if (preVerified) {
                this.rawBytes = null;
                this.signers = null;
                this.verified = false;
                this.preVerified = false;
            }
        }

        synchronized URL entryUrl(JarSource source) throws MalformedURLException {
            if (entryUrl == null) {
                entryUrl = source.createEntryUrl(entry.getRealName());
            }
            return entryUrl;
        }

        synchronized byte[] rawBytes(ArchiveResourceIndex index, JarSource source, boolean verify, boolean retain)
                throws IOException {
            if (rawBytes != null && (!verify || verified)) {
                index.classByteHits.increment();
                return rawBytes;
            }
            byte[] bytes;
            RawClassDiskCache.Archive disk = source.diskCache();
            bytes = disk == null ? null : disk.get(entry.getRealName());
            if (bytes != null) {
                index.classByteHits.increment();
            } else {
                index.classReads.increment();
                if (verify) {
                    try (InputStream in = source.jarFile.getInputStream(entry)) {
                        bytes = readStreamFully(in, entry.getSize());
                    }
                } else {
                    bytes = source.readUnverifiedBytes(entry);
                }
                if (disk != null) {
                    disk.record(entry.getRealName(), bytes);
                }
            }
            if (verify) {
                signers = entry.getCodeSigners();
                verified = true;
                preVerified = false;
            }
            if (TurboConfig.isClassBytesCacheEnabled()
                    && (rawBytes != null || (retain && index.retainClassBytes(bytes.length)))) {
                rawBytes = bytes;
            }
            return bytes;
        }

        synchronized byte[] bytesCopy(ArchiveResourceIndex index, JarSource source, boolean verify, boolean retain)
                throws IOException {
            byte[] bytes = rawBytes(index, source, verify, retain);
            return bytes == rawBytes ? bytes.clone() : bytes;
        }

        synchronized VerifiedBytesSnapshot bytesAndSignersCopy(
                ArchiveResourceIndex index, JarSource source, boolean verify, boolean retain, boolean includeSigners)
                throws IOException {
            byte[] bytes = rawBytes(index, source, verify, retain);
            byte[] copy = bytes == rawBytes ? bytes.clone() : bytes;
            CodeSigner[] signerCopy = includeSigners && signers != null ? signers.clone() : null;
            return new VerifiedBytesSnapshot(copy, signerCopy);
        }

        synchronized ClassFileScanner.SuperHeader headerCopy(ArchiveResourceIndex index, JarSource source)
                throws IOException {
            if (!headerParsed) {
                header = ClassFileScanner.readSuperAndInterfaces(rawBytes(index, source, false, true));
                headerParsed = true;
            } else {
                index.headerHits.increment();
            }
            return header == null
                    ? null
                    : new ClassFileScanner.SuperHeader(
                            header.superName,
                            header.interfaces.length == 0
                                    ? ClassFileScanner.EMPTY_INTERFACES
                                    : header.interfaces.clone());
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

    private static final class FallbackSource {
        final int order;
        final URL url;
        final boolean nullFastCheck;
        final URLClassLoader probe;

        FallbackSource(int order, URL url) {
            this.order = order;
            this.url = url;
            String proto = url.getProtocol();
            String file = url.getFile();
            // Custom non-HTTP/jar slash URLs such as FML asmgen:/ return null from openConnection() on miss;
            // checking openConnection() directly avoids throwing/catching NPE inside URLClassPath$Loader.
            this.nullFastCheck = file != null
                    && file.endsWith("/")
                    && !"file".equalsIgnoreCase(proto)
                    && !"jar".equalsIgnoreCase(proto)
                    && !"http".equalsIgnoreCase(proto)
                    && !"https".equalsIgnoreCase(proto)
                    && !"ftp".equalsIgnoreCase(proto);
            this.probe = this.nullFastCheck ? null : new URLClassLoader(new URL[] {url}, null);
        }

        URL findResource(String cleanPath) {
            if (nullFastCheck) {
                try {
                    URL candidate = new URL(url, encodeJarPath(cleanPath));
                    URLConnection conn = candidate.openConnection();
                    if (conn == null) {
                        return null;
                    }
                    conn.setUseCaches(false);
                    try (InputStream ignored = conn.getInputStream()) {
                        return candidate;
                    }
                } catch (Exception ignored) {
                    return null;
                }
            }
            return probe.findResource(cleanPath);
        }

        void closeQuietly() {
            if (probe != null) {
                try {
                    probe.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
        }
    }

    private record IndexedLookup(
            JarSource jar, JarEntry jarEntry, DirSource dir, URL fallbackHit, CachedClass classEntry) {
        boolean fallbackWon() {
            return fallbackHit != null;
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

        ResolvedClassBytes(
                byte[] bytes,
                URL codeSourceUrl,
                URL jarFileUrl,
                Manifest manifest,
                boolean jarHasSealed,
                String jarName,
                CodeSigner[] signers) {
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

    public static URLConnection wrapUrlConnection(ResolvedClassBytes resolved) {
        if (resolved == null || resolved.codeSourceUrl == null) {
            return null;
        }
        return new StubURLConnection(resolved.codeSourceUrl);
    }

    /**
     * Canonicalizes a class {@link CodeSource} location URL to its enclosing JAR root URL
     * ({@code jar:<jarFileURL>!/}) instead of a per-class {@code jar:<jarFileURL>!/pkg/Foo.class}
     * entry URL. Preserving the {@code jar:} protocol and {@code file:...!/} path keeps Forge's
     * {@code FMLSanityChecker} and similar callers working while letting {@code SecureClassLoader}
     * reuse one {@code ProtectionDomain} per JAR instead of one per class.
     */
    public static URL codeSourceUrl(URLConnection connection) {
        if (connection == null) {
            return null;
        }
        if (connection instanceof JarURLConnection jarConn) {
            URL jarUrl = jarConn.getJarFileURL();
            if (jarUrl != null) {
                try {
                    return new URL("jar", "", -1, jarUrl.toExternalForm() + "!/");
                } catch (MalformedURLException ignored) {
                    return connection.getURL();
                }
            }
        }
        return connection.getURL();
    }

    private static final class StubURLConnection extends URLConnection {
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
        LoaderIndexCache cached = lastCache;
        if (cached != null && loader == cached.loader) {
            return cached.index;
        }
        ArchiveResourceIndex idx = INSTANCES.computeIfAbsent(loader, ArchiveResourceIndex::new);
        lastCache = new LoaderIndexCache(loader, idx);
        return idx;
    }

    public static void registerInitialUrls(ClassLoader loader, URL[] urls) {
        ArchiveResourceIndex index = forLoader(loader);
        if (index == null || urls == null) {
            return;
        }
        index.enqueueUrls(urls);
        TurboConfig.debugLog("Registered " + urls.length + " initial URLs for "
                + loader.getClass().getSimpleName());
    }

    public static void registerInitialUrls(ClassLoader loader, URL[] urls, Map<String, byte[]> resourceCache) {
        registerInitialUrls(loader, urls);
        ArchiveResourceIndex index = forLoader(loader);
        if (index != null && TurboConfig.isClassBytesPreloadEnabled()) {
            index.preloadResourceCache = resourceCache;
            RuntimeDiskCaches.requestPreload(index);
        }
    }

    void preloadRawClasses() throws Exception {
        PersistentByteCache cache = RuntimeDiskCaches.rawBytes();
        if (cache == null || preloadResourceCache == null) {
            return;
        }
        cache.awaitReady();
        ensureIndexed();
        var sources = new HashSet<JarSource>();
        for (JarSource[] group : dirToSources.values()) {
            Collections.addAll(sources, group);
        }
        for (JarSource source : sources) {
            if (!source.isSigned) {
                RuntimeDiskCaches.primeArchiveHash(source.file.toPath());
            }
        }
        preloadFrom(
                cache,
                RuntimeDiskCaches::archiveHash,
                preloadResourceCache,
                TurboConfig.getRawPreloadMiB() * 1024L * 1024);
        long signedLimit = Math.min(96L * 1024 * 1024, TurboConfig.getRawPreloadMiB() * 1024L * 1024);
        preloadSignedArchives(signedLimit);
    }

    /**
     * Live-verifies signed JAR {@code .class} entries on background workers using independent
     * {@link JarFile} handles (no monitor contention with main-thread classloading) and publishes
     * verified bytes + {@link CodeSigner} arrays into {@link CachedClass}. Any tampered archive fails
     * verification, rolls back its published entries, and falls back to live {@code resolveForFindClass}.
     */
    void preloadSignedArchives(long limit) {
        if (signedPreloadCancelled || limit <= 0 || !TurboConfig.isClassBytesCacheEnabled()) {
            return;
        }
        ensureIndexed();
        if (preVerifiedSignedBytes.get() >= limit) {
            return;
        }
        List<JarSource> signedToWarm = new ArrayList<>();
        Set<JarSource> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (JarSource[] group : dirToSources.values()) {
            for (JarSource source : group) {
                if (source.isSigned && source.file != null && seen.add(source) && preVerifiedSignedJars.add(source)) {
                    signedToWarm.add(source);
                }
            }
        }
        if (signedToWarm.isEmpty()) {
            return;
        }
        long started = System.nanoTime();
        if (signedToWarm.size() > 1) {
            record SizedJar(JarSource source, long size) {}
            SizedJar[] sized = new SizedJar[signedToWarm.size()];
            for (int i = 0; i < sized.length; i++) {
                JarSource s = signedToWarm.get(i);
                sized[i] = new SizedJar(s, s.file.length());
            }
            Arrays.sort(sized, (a, b) -> Long.compare(b.size, a.size));
            signedToWarm.clear();
            for (SizedJar sj : sized) {
                signedToWarm.add(sj.source);
            }
        }
        int threads = Math.min(
                signedToWarm.size(),
                Math.min(4, Math.max(1, Runtime.getRuntime().availableProcessors() / 4)));
        if (threads <= 1) {
            for (JarSource source : signedToWarm) {
                if (signedPreloadCancelled || preVerifiedSignedBytes.get() >= limit) {
                    break;
                }
                preloadSingleSignedJar(source, limit);
            }
        } else {
            ExecutorService pool = Executors.newFixedThreadPool(
                    threads,
                    Thread.ofPlatform()
                            .daemon()
                            .name("CleanroomTurbo-signed-preload-", 0)
                            .factory());
            try {
                List<Future<?>> futures = new ArrayList<>(signedToWarm.size());
                for (JarSource source : signedToWarm) {
                    futures.add(pool.submit(() -> preloadSingleSignedJar(source, limit)));
                }
                for (Future<?> f : futures) {
                    try {
                        f.get();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    } catch (Throwable ignored) {
                        // Individual signed JAR errors leave entries unverified for live handling.
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        }
        preloadMillis.add((System.nanoTime() - started) / 1_000_000);
    }

    private void preloadSingleSignedJar(JarSource source, long limit) {
        if (signedPreloadCancelled || preVerifiedSignedBytes.get() >= limit || !source.file.isFile()) {
            return;
        }
        List<CachedClass> publishedHere = new ArrayList<>();
        long bytesHere = 0;
        try (JarFile verifyJar = new JarFile(source.file, true, ZipFile.OPEN_READ, JarFile.runtimeVersion())) {
            Enumeration<JarEntry> entries = verifyJar.entries();
            while (entries.hasMoreElements()) {
                if (signedPreloadCancelled || preVerifiedSignedBytes.get() >= limit) {
                    return;
                }
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String entryName = entry.getName();
                if (entryName == null || !entryName.endsWith(".class")) {
                    continue;
                }
                String logical = entryName;
                if (entryName.startsWith("META-INF/versions/")) {
                    int versionEnd = entryName.indexOf('/', "META-INF/versions/".length());
                    if (versionEnd < 0) {
                        continue;
                    }
                    logical = entryName.substring(versionEnd + 1);
                } else if (entryName.startsWith("META-INF/")) {
                    continue;
                }
                long size = entry.getSize();
                if (size > 16 * 1024 * 1024) {
                    continue;
                }
                CachedClass cached = source.classEntry(logical, this);
                if (cached.entry == null || !cached.entry.getRealName().equals(entryName) || cached.isVerified()) {
                    continue;
                }
                byte[] bytes;
                try (InputStream in = verifyJar.getInputStream(entry)) {
                    bytes = readStreamFully(in, size);
                }
                if (signedPreloadCancelled) {
                    return;
                }
                CodeSigner[] signers = entry.getCodeSigners();
                long total = preVerifiedSignedBytes.addAndGet(bytes.length);
                if (total > limit) {
                    preVerifiedSignedBytes.addAndGet(-bytes.length);
                    return;
                }
                if (cached.publishPreVerified(bytes, signers)) {
                    publishedHere.add(cached);
                    preVerifiedEntries.add(cached);
                    bytesHere += bytes.length;
                    preloadedClasses.increment();
                } else {
                    preVerifiedSignedBytes.addAndGet(-bytes.length);
                }
            }
        } catch (SecurityException tampered) {
            // Roll back any entries published from a tampered signed JAR so live findClass owns rejection.
            for (CachedClass entry : publishedHere) {
                entry.clearPreVerified();
            }
            if (bytesHere > 0) {
                preVerifiedSignedBytes.addAndGet(-bytesHere);
            }
        } catch (IOException | RuntimeException ignored) {
            // Leave remaining entries unverified for standard live path.
        }
    }

    void preloadFrom(
            PersistentByteCache cache,
            Function<Path, String> fingerprint,
            Map<String, byte[]> resourceCache,
            long limit)
            throws IOException {
        long started = System.nanoTime();
        if (preloadTarget != resourceCache || preloadLimit != limit) {
            preloadArchives.clear();
            preloadTarget = resourceCache;
            preloadLimit = limit;
        }
        ensureIndexed();
        var hashes = new HashMap<JarSource, String>();
        for (JarSource[] sources : dirToSources.values()) {
            for (JarSource source : sources) {
                if (!source.isSigned && !hashes.containsKey(source)) {
                    hashes.put(source, fingerprint.apply(source.file.toPath()));
                }
            }
        }
        var newHashes = new HashSet<>(hashes.values());
        newHashes.remove(null);
        newHashes.removeAll(preloadArchives);
        if (newHashes.isEmpty()) {
            return;
        }
        var selectedNames = new HashMap<String, String>();
        cache.visitArchives(
                newHashes,
                key -> {
                    int split = key.indexOf('/');
                    if (split != 64 || !key.endsWith(".class") || preloadedBytes.get() >= limit) {
                        return false;
                    }
                    if (!newHashes.contains(key.substring(0, split))) {
                        return false;
                    }
                    String entry = key.substring(split + 1);
                    String logical = entry;
                    if (entry.startsWith("META-INF/versions/")) {
                        int versionEnd = entry.indexOf('/', "META-INF/versions/".length());
                        if (versionEnd < 0) {
                            return false;
                        }
                        logical = entry.substring(versionEnd + 1);
                    } else if (entry.startsWith("META-INF/")) {
                        return false;
                    }
                    String name = logical.substring(0, logical.length() - 6).replace('/', '.');
                    if (resourceCache.containsKey(name)) {
                        return false;
                    }
                    JarSource[] sources = candidatesForResource(logical);
                    if (sources == null) {
                        return false;
                    }
                    for (JarSource source : sources) {
                        CachedClass actual = source.classEntry(logical, this);
                        if (actual.entry == null) {
                            continue;
                        }
                        if (source.isSigned
                                || !actual.entry.getRealName().equals(entry)
                                || !key.substring(0, split).equals(hashes.get(source))) {
                            return false;
                        }
                        if (fallbackDirs.length > 0 && fallbackDirs[0].order < source.order) {
                            return false;
                        }
                        if (fallbackSources.length > 0 && fallbackSources[0].order < source.order) {
                            return false;
                        }
                        selectedNames.put(key, name);
                        return true;
                    }
                    return false;
                },
                (key, value) -> {
                    String name = selectedNames.remove(key);
                    if (preloadedBytes.get() + value.length <= limit
                            && resourceCache.putIfAbsent(name, value) == null) {
                        preloadOwned.put(name, value);
                        cache.evictPublished(key);
                        preloadedBytes.addAndGet(value.length);
                        preloadedClasses.increment();
                    }
                });
        preloadArchives.addAll(newHashes);
        preloadPasses.increment();
        preloadMillis.add((System.nanoTime() - started) / 1_000_000);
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
        if (url == null) {
            return;
        }
        synchronized (indexLock) {
            pendingUrls.add(url);
            hasPendingUrls = true;
        }
        if (preloadResourceCache != null) {
            RuntimeDiskCaches.requestPreload(this);
        }
    }

    private void enqueueUrls(URL[] urls) {
        synchronized (indexLock) {
            boolean added = false;
            for (URL u : urls) {
                if (u != null) {
                    pendingUrls.add(u);
                    added = true;
                }
            }
            if (added) {
                hasPendingUrls = true;
            }
        }
    }

    public boolean hasFallbackUrls() {
        ensureIndexed();
        return fallbackSources.length > 0;
    }

    /**
     * Checks whether any indexed JAR or directory contains the package corresponding to {@code className}.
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
        IndexedLookup hit = lookupEarliest(path);
        return hit.fallbackWon() || hit.dir != null || hit.jar != null;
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
            TurboConfig.warn(
                    "ActualClassLoader.findClass failed for " + className + " [thread="
                            + Thread.currentThread().getName() + "]",
                    throwable);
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
        IndexedLookup hit = lookupEarliest(name);
        if (hit.fallbackWon()) {
            return hit.fallbackHit;
        }
        if (hit.dir != null) {
            try {
                return hit.dir.createEntryUrl(name);
            } catch (MalformedURLException ignored) {
                // continue checking JAR match
            }
        }
        if (hit.jar != null) {
            try {
                return hit.classEntry != null
                        ? hit.classEntry.entryUrl(hit.jar)
                        : hit.jar.createEntryUrl(hit.jarEntry.getRealName());
            } catch (MalformedURLException ignored) {
                JarSource[] candidates = candidatesForResource(name);
                if (candidates != null) {
                    for (JarSource src : candidates) {
                        JarEntry entry = src.jarFile.getJarEntry(name);
                        if (src != hit.jar && entry != null) {
                            try {
                                return src.createEntryUrl(entry.getRealName());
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
        if (fallbackSources.length > 0) {
            return Collections.emptyList();
        }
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
                JarEntry entry = src.jarFile.getJarEntry(name);
                if (entry != null) {
                    try {
                        urls.add(src.createEntryUrl(entry.getRealName()));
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

    public static final byte[] NOT_FOUND_BYTES = new byte[0];
    public static final ResolvedClassBytes NOT_FOUND_RESOLVED =
            new ResolvedClassBytes(null, null, null, null, false, null, null);

    private static byte[] readUrlBytes(URL url) {
        if (url == null) {
            return null;
        }
        try {
            URLConnection conn = url.openConnection();
            if (conn == null) {
                return null;
            }
            conn.setUseCaches(false);
            try (InputStream in = conn.getInputStream()) {
                return readStreamFully(in, -1);
            }
        } catch (Exception ignored) {
            return null;
        }
    }

    public static ResolvedClassBytes resolveForFindClassOrNotFound(
            ClassLoader loader,
            String fileName,
            String untransformedName,
            boolean needMetadata,
            Map<String, byte[]> resourceCache)
            throws IOException {
        ArchiveResourceIndex index = forLoader(loader);
        if (index == null) {
            return null;
        }
        index.ensureIndexed();
        String cleanPath = normalizeResourceName(fileName);
        if (cleanPath == null) {
            return NOT_FOUND_RESOLVED;
        }
        IndexedLookup hit = index.lookupEarliest(cleanPath);
        if (hit.fallbackWon()) {
            return null;
        }
        if (hit.dir != null || hit.jar != null) {
            return resolveHitForFindClass(index, hit, cleanPath, untransformedName, needMetadata, resourceCache);
        }
        return NOT_FOUND_RESOLVED;
    }

    public static ResolvedClassBytes resolveForFindClass(
            ClassLoader loader,
            String fileName,
            String untransformedName,
            boolean needMetadata,
            Map<String, byte[]> resourceCache)
            throws IOException {
        ResolvedClassBytes res =
                resolveForFindClassOrNotFound(loader, fileName, untransformedName, needMetadata, resourceCache);
        return res == NOT_FOUND_RESOLVED ? null : res;
    }

    private static ResolvedClassBytes resolveHitForFindClass(
            ArchiveResourceIndex index,
            IndexedLookup hit,
            String cleanPath,
            String untransformedName,
            boolean needMetadata,
            Map<String, byte[]> resourceCache)
            throws IOException {
        if (hit.dir != null) {
            File f = new File(hit.dir.dir, cleanPath);
            byte[] cached = resourceCache != null ? resourceCache.get(untransformedName) : null;
            byte[] bytes = cached != null ? cached : Files.readAllBytes(f.toPath());
            if (cached == null && resourceCache != null && bytes != null) {
                resourceCache.putIfAbsent(untransformedName, bytes);
            }
            return new ResolvedClassBytes(bytes, hit.dir.dirUrl, hit.dir.dirUrl, null, false, hit.dir.dir.getName(), null);
        }
        if (hit.jar != null) {
            JarSource bestJar = hit.jar;
            JarEntry bestEntry = hit.jarEntry;
            byte[] cached = resourceCache != null ? resourceCache.get(untransformedName) : null;
            byte[] bytes;
            CodeSigner[] signers = null;
            if (cached != null && (!needMetadata || !bestJar.isSigned)) {
                bytes = cached;
            } else {
                boolean wantSigners = needMetadata && bestJar.isSigned;
                if (hit.classEntry != null) {
                    VerifiedBytesSnapshot snapshot = hit.classEntry.bytesAndSignersCopy(
                            index, bestJar, bestJar.isSigned, resourceCache == null && !index.startupCachesReleased, wantSigners);
                    bytes = snapshot.bytes();
                    signers = snapshot.signers();
                } else {
                    try (InputStream in = bestJar.jarFile.getInputStream(bestEntry)) {
                        bytes = readStreamFully(in, bestEntry.getSize());
                    }
                    if (wantSigners) {
                        signers = bestEntry.getCodeSigners();
                    }
                }
                if (resourceCache != null && bytes != null) {
                    resourceCache.putIfAbsent(untransformedName, bytes);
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
                    bestJar.jarRootUrl,
                    bestJar.jarFileUrl,
                    manifest,
                    hasSealed,
                    bestJar.jarFile.getName(),
                    signers);
        }
        return null;
    }

    /**
     * Reads raw classfile bytes directly from indexed JAR or directory entries when no earlier fallback URL
     * shadows them.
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
        IndexedLookup hit = index.lookupEarliest(resourcePath);
        if (hit.fallbackWon()) {
            return null;
        }
        if (hit.dir != null) {
            try {
                return Files.readAllBytes(new File(hit.dir.dir, resourcePath).toPath());
            } catch (IOException ignored) {
                return null;
            }
        }
        if (hit.jar != null) {
            try {
                return hit.classEntry.bytesCopy(index, hit.jar, false, true);
            } catch (IOException | SecurityException ignored) {
                return null;
            }
        }
        return null;
    }

    public static ClassFileScanner.SuperHeader getRawClassHeaderQuiet(ClassLoader loader, String internalName) {
        if (loader == null || internalName == null || internalName.isEmpty()) {
            return null;
        }
        ArchiveResourceIndex index = forLoader(loader);
        index.ensureIndexed();
        IndexedLookup hit = index.lookupEarliest(internalName + ".class");
        if (hit.fallbackWon()) {
            return null;
        }
        try {
            if (hit.dir != null) {
                return ClassFileScanner.readSuperAndInterfaces(
                        Files.readAllBytes(new File(hit.dir.dir, internalName + ".class").toPath()));
            }
            return hit.jar == null ? null : hit.classEntry.headerCopy(index, hit.jar);
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    /**
     * Fast {@code getClassBytes} implementation for indexed JARs. Probes earlier fallback URLs individually so
     * JARs added after virtual/custom URLs (such as FML {@code asmgen:/}) still resolve from the O(1) index,
     * and only records misses in {@code negativeResourceCache} when no fallback URLs exist.
     */
    public static byte[] getClassBytesFromIndex(
            ClassLoader loader, String className, Map<String, byte[]> resourceCache, Set<String> negativeResourceCache)
            throws IOException {
        byte[] result = getClassBytesInternal(loader, className, resourceCache, negativeResourceCache, true, false);
        return result == NOT_FOUND_BYTES ? null : result;
    }

    /**
     * Variant of {@link #getClassBytesFromIndex} that distinguishes a definite current-lookup miss across all
     * indexed JARs, directories and fallback URLs ({@link #NOT_FOUND_BYTES}) from an unindexed loader ({@code null}),
     * avoiding redundant {@code URLClassLoader.findResource} linear scans and {@code URLClassPath$Loader} NPEs.
     */
    public static byte[] getClassBytesOrNotFound(
            ClassLoader loader, String className, Map<String, byte[]> resourceCache, Set<String> negativeResourceCache)
            throws IOException {
        return getClassBytesInternal(loader, className, resourceCache, negativeResourceCache, true, true);
    }

    private static byte[] getClassBytesInternal(
            ClassLoader loader,
            String className,
            Map<String, byte[]> resourceCache,
            Set<String> negativeResourceCache,
            boolean allowReservedFallback,
            boolean readFallbackDirectly)
            throws IOException {
        if (negativeResourceCache != null && negativeResourceCache.contains(className)) {
            return NOT_FOUND_BYTES;
        }
        if (resourceCache != null) {
            byte[] cached = resourceCache.get(className);
            if (cached != null) {
                return cached;
            }
        }
        if (allowReservedFallback && isWindowsReservedSimpleName(className)) {
            byte[] suffixed = getClassBytesInternal(
                    loader, className + "_", resourceCache, negativeResourceCache, false, readFallbackDirectly);
            if (suffixed != null && suffixed != NOT_FOUND_BYTES) {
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
        IndexedLookup hit = index.lookupEarliest(resourcePath);
        if (hit.fallbackWon()) {
            if (!readFallbackDirectly) {
                return null;
            }
            byte[] data = readUrlBytes(hit.fallbackHit);
            if (data != null) {
                if (resourceCache != null) {
                    resourceCache.put(className, data);
                }
                return data;
            }
            return null;
        }
        if (hit.dir != null) {
            byte[] data = Files.readAllBytes(new File(hit.dir.dir, resourcePath).toPath());
            if (resourceCache != null && data != null) {
                resourceCache.put(className, data);
            }
            return data;
        }
        if (hit.jar != null) {
            byte[] data = hit.classEntry.bytesCopy(index, hit.jar, false, true);
            if (resourceCache != null && data != null) {
                resourceCache.put(className, data);
            }
            return data;
        }
        if (index.fallbackSources.length == 0 && negativeResourceCache != null) {
            negativeResourceCache.add(className);
        }
        return NOT_FOUND_BYTES;
    }

    private IndexedLookup lookupEarliest(String cleanPath) {
        JarSource bestJar = null;
        JarEntry bestEntry = null;
        CachedClass bestClass = null;
        JarSource[] candidates = candidatesForResource(cleanPath);
        if (candidates != null) {
            for (JarSource src : candidates) {
                CachedClass classEntry = cleanPath.endsWith(".class") ? src.classEntry(cleanPath, this) : null;
                JarEntry entry = classEntry != null ? classEntry.entry : src.jarFile.getJarEntry(cleanPath);
                if (entry != null) {
                    bestJar = src;
                    bestEntry = entry;
                    bestClass = classEntry;
                    break;
                }
            }
        }
        DirSource bestDir = null;
        int dirLimit = bestJar != null ? bestJar.order : Integer.MAX_VALUE;
        for (DirSource ds : fallbackDirs) {
            if (ds.order >= dirLimit) {
                break;
            }
            if (new File(ds.dir, cleanPath).isFile()) {
                bestDir = ds;
                break;
            }
        }
        int indexedOrder = bestDir != null ? bestDir.order : (bestJar != null ? bestJar.order : Integer.MAX_VALUE);
        URL fbHit = findFallbackHitBefore(cleanPath, indexedOrder);
        return new IndexedLookup(bestJar, bestEntry, bestDir, fbHit, bestClass);
    }

    private URL findFallbackHitBefore(String cleanPath, int limitOrder) {
        FallbackSource[] fallbacks = fallbackSources;
        for (FallbackSource fb : fallbacks) {
            if (fb.order >= limitOrder) {
                break;
            }
            URL hit = fb.findResource(cleanPath);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    private static boolean isWindowsReservedSimpleName(String name) {
        if (name == null
                || name.isEmpty()
                || name.endsWith("_")
                || name.indexOf('.') >= 0
                || name.indexOf('/') >= 0
                || name.indexOf('\\') >= 0) {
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
        signedPreloadCancelled = true;
        synchronized (indexLock) {
            releasePreVerifiedSignedClasses();
            Set<JarFile> unique = Collections.newSetFromMap(new IdentityHashMap<>());
            for (JarSource[] arr : dirToSources.values()) {
                for (JarSource s : arr) {
                    unique.add(s.jarFile);
                    s.closeUnverifiedQuietly();
                    s.classEntries.clear();
                }
            }
            for (JarFile jf : unique) {
                closeQuietly(jf);
            }
            for (FallbackSource fb : fallbackSources) {
                fb.closeQuietly();
            }
            pendingUrls.clear();
            seenUrlKeys.clear();
            dirToSources.clear();
            knownPackages.clear();
            retainedClassBytes.set(0);
            fallbackDirs = new DirSource[0];
            fallbackSources = new FallbackSource[0];
            nextAssignedOrder = 0;
            hasPendingUrls = false;
        }
        ClassLoader owner = ownerRef.get();
        if (owner != null) {
            INSTANCES.remove(owner, this);
            LoaderIndexCache cached = lastCache;
            if (cached != null && cached.loader == owner) {
                lastCache = null;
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
            List<URL> batch = new ArrayList<>();
            URL u;
            while ((u = pendingUrls.poll()) != null) {
                batch.add(u);
            }
            if (batch.isEmpty()) {
                hasPendingUrls = false;
                return;
            }
            long startNs = TurboConfig.isDebug() ? System.nanoTime() : 0L;
            List<IndexedJarBatch> expanded = indexAndExpandBatch(batch);
            mergeBatches(expanded);
            hasPendingUrls = false;
            if (TurboConfig.isDebug()) {
                long ms = (System.nanoTime() - startNs) / 1_000_000L;
                TurboConfig.debugLog("Indexed " + batch.size() + " URLs (" + dirToSources.size()
                        + " dir buckets, fallbacks=" + fallbackSources.length + ") in " + ms + " ms");
            }
        }
    }

    private enum UrlKind {
        JAR,
        DIR,
        MISSING,
        FALLBACK
    }

    private static final class ParsedUrl {
        final String key;
        final UrlKind kind;
        final File file;
        final URL canonicalUrl;
        final JarFile jarFile;
        final boolean signed;
        final Set<String> dirs;
        final Manifest manifest;
        final String classPath;
        boolean consumed;
        boolean failed;

        ParsedUrl(
                String key,
                UrlKind kind,
                File file,
                URL canonicalUrl,
                JarFile jarFile,
                boolean signed,
                Set<String> dirs,
                Manifest manifest,
                String classPath) {
            this.key = key;
            this.kind = kind;
            this.file = file;
            this.canonicalUrl = canonicalUrl;
            this.jarFile = jarFile;
            this.signed = signed;
            this.dirs = dirs;
            this.manifest = manifest;
            this.classPath = classPath;
        }
    }

    private static final class IndexedJarBatch {
        final JarSource source;
        final DirSource dirSource;
        final FallbackSource fallbackSource;
        final Set<String> dirs;

        IndexedJarBatch(JarSource source, Set<String> dirs) {
            this.source = source;
            this.dirSource = null;
            this.fallbackSource = null;
            this.dirs = dirs;
        }

        IndexedJarBatch(DirSource dirSource) {
            this.source = null;
            this.dirSource = dirSource;
            this.fallbackSource = null;
            this.dirs = Collections.emptySet();
        }

        IndexedJarBatch(FallbackSource fallbackSource) {
            this.source = null;
            this.dirSource = null;
            this.fallbackSource = fallbackSource;
            this.dirs = Collections.emptySet();
        }
    }

    private List<IndexedJarBatch> indexAndExpandBatch(List<URL> batch) {
        Map<String, URL> uniqueUrls = new LinkedHashMap<>(Math.max(16, batch.size()));
        for (URL url : batch) {
            String key = urlToKey(url);
            if (!seenUrlKeys.contains(key)) {
                uniqueUrls.putIfAbsent(key, url);
            }
        }
        if (uniqueUrls.isEmpty()) {
            return Collections.emptyList();
        }

        Map<String, ParsedUrl> parsedByKey;
        if (uniqueUrls.size() < 16) {
            parsedByKey = new HashMap<>(uniqueUrls.size() * 2);
            for (Map.Entry<String, URL> e : uniqueUrls.entrySet()) {
                parsedByKey.put(e.getKey(), parseSingleUrl(e.getKey(), e.getValue()));
            }
        } else {
            Map<String, ParsedUrl> concurrent = new ConcurrentHashMap<>(uniqueUrls.size() * 2);
            uniqueUrls.entrySet().parallelStream()
                    .forEach(e -> concurrent.put(e.getKey(), parseSingleUrl(e.getKey(), e.getValue())));
            parsedByKey = concurrent;
        }

        List<IndexedJarBatch> out = new ArrayList<>(uniqueUrls.size());
        try {
            for (String rootKey : uniqueUrls.keySet()) {
                expandDfs(parsedByKey.get(rootKey), parsedByKey, out);
            }
        } finally {
            for (ParsedUrl parsed : parsedByKey.values()) {
                if (!parsed.consumed && parsed.jarFile != null) {
                    closeQuietly(parsed.jarFile);
                }
            }
        }
        return out;
    }

    private void expandDfs(ParsedUrl slot, Map<String, ParsedUrl> preParsed, List<IndexedJarBatch> out) {
        if (slot == null || slot.failed || seenUrlKeys.contains(slot.key)) {
            return;
        }
        switch (slot.kind) {
            case MISSING -> {
                // Non-existent classpath/Class-Path targets and non-slash directory entries match URLClassPath.
            }
            case FALLBACK -> {
                seenUrlKeys.add(slot.key);
                slot.consumed = true;
                int ord = nextAssignedOrder++;
                out.add(new IndexedJarBatch(new FallbackSource(ord, slot.canonicalUrl)));
            }
            case DIR -> {
                seenUrlKeys.add(slot.key);
                slot.consumed = true;
                int ord = nextAssignedOrder++;
                out.add(new IndexedJarBatch(new DirSource(ord, slot.file, slot.canonicalUrl)));
            }
            case JAR -> {
                List<URL> depUrls = Collections.emptyList();
                if (slot.classPath != null && !slot.classPath.isBlank()) {
                    try {
                        depUrls = parseClassPathUrls(slot.canonicalUrl, slot.classPath);
                    } catch (MalformedURLException e) {
                        // URLClassPath.getLoader(int) catches MalformedURLException from JarLoader.getClassPath(),
                        // closes and discards this JAR before adding it to loaders/lmap or pushing dependencies.
                        slot.failed = true;
                        slot.consumed = true;
                        closeQuietly(slot.jarFile);
                        return;
                    }
                }
                seenUrlKeys.add(slot.key);
                slot.consumed = true;
                int ord = nextAssignedOrder++;
                JarSource src =
                        new JarSource(ord, slot.file, slot.jarFile, slot.canonicalUrl, slot.signed, slot.manifest);
                if (this.startupCachesReleased) {
                    src.startupReleased = true;
                    src.demoteManifestToSoft();
                }
                out.add(new IndexedJarBatch(src, slot.dirs));
                for (URL depUrl : depUrls) {
                    String depKey = urlToKey(depUrl);
                    if (seenUrlKeys.contains(depKey)) {
                        continue;
                    }
                    ParsedUrl dep = preParsed.get(depKey);
                    if (dep == null) {
                        dep = parseSingleUrl(depKey, depUrl);
                    }
                    try {
                        expandDfs(dep, preParsed, out);
                    } finally {
                        if (!dep.consumed && dep.jarFile != null) {
                            closeQuietly(dep.jarFile);
                        }
                    }
                }
            }
        }
    }

    private static List<URL> parseClassPathUrls(URL baseUrl, String classPath) throws MalformedURLException {
        StringTokenizer st = new StringTokenizer(classPath);
        List<URL> resolved = new ArrayList<>(st.countTokens());
        while (st.hasMoreTokens()) {
            String token = st.nextToken();
            URL depUrl = new URL(baseUrl, token);
            if (!DISABLE_CP_URL_CHECK
                    && "file".equalsIgnoreCase(baseUrl.getProtocol())
                    && token.indexOf(':') >= 0
                    && !"file".equalsIgnoreCase(depUrl.getProtocol())) {
                // Match URLClassPath$JarLoader.tryResolveFile: ignore non-file Class-Path entries.
                continue;
            }
            resolved.add(depUrl);
        }
        return resolved;
    }

    private static ParsedUrl parseSingleUrl(String key, URL url) {
        if (!"file".equalsIgnoreCase(url.getProtocol())) {
            return new ParsedUrl(key, UrlKind.FALLBACK, null, url, null, false, null, null, null);
        }
        String urlFile = url.getFile();
        File file = urlToFile(url);
        if (urlFile != null && urlFile.endsWith("/")) {
            if (file.isDirectory()) {
                try {
                    return new ParsedUrl(key, UrlKind.DIR, file, file.toURI().toURL(), null, false, null, null, null);
                } catch (MalformedURLException e) {
                    return new ParsedUrl(key, UrlKind.FALLBACK, null, url, null, false, null, null, null);
                }
            }
            return new ParsedUrl(key, UrlKind.MISSING, null, url, null, false, null, null, null);
        }
        if (!file.isFile()) {
            return new ParsedUrl(key, UrlKind.MISSING, null, url, null, false, null, null, null);
        }
        JarFile jarFile = null;
        try {
            jarFile = new JarFile(file, true, ZipFile.OPEN_READ, JarFile.runtimeVersion());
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
                    String trimmed =
                            effective.endsWith("/") ? effective.substring(0, effective.length() - 1) : effective;
                    if (!trimmed.isEmpty()) {
                        dirs.add(trimmed);
                    }
                }
            }
            Manifest manifest = jarFile.getManifest();
            String classPath =
                    manifest == null ? null : manifest.getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
            return new ParsedUrl(key, UrlKind.JAR, file, canonicalFileUrl, jarFile, signed, dirs, manifest, classPath);
        } catch (IOException e) {
            closeQuietly(jarFile);
            return new ParsedUrl(key, UrlKind.FALLBACK, null, url, null, false, null, null, null);
        }
    }

    private static File urlToFile(URL url) {
        try {
            URI uri = url.toURI();
            return Paths.get(uri).toFile();
        } catch (Exception e) {
            return new File(url.getPath());
        }
    }

    private static String urlToKey(URL url) {
        if (!"file".equalsIgnoreCase(url.getProtocol())) {
            return url.toExternalForm();
        }
        String urlFile = url.getFile();
        boolean trailingSlash = urlFile != null && urlFile.endsWith("/");
        String norm = urlToFile(url).toPath().toAbsolutePath().normalize().toString();
        if (File.separatorChar == '\\') {
            norm = norm.toLowerCase(Locale.ROOT);
        }
        return trailingSlash ? norm + "/" : norm;
    }

    private static void closeQuietly(JarFile jf) {
        if (jf != null) {
            try {
                jf.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    private void mergeBatches(List<IndexedJarBatch> batches) {
        Map<String, List<JarSource>> temp = new HashMap<>(Math.max(256, batches.size() * 8));
        List<DirSource> addedDirs = null;
        List<FallbackSource> addedFallbacks = null;
        for (IndexedJarBatch batch : batches) {
            if (batch.fallbackSource != null) {
                if (addedFallbacks == null) {
                    addedFallbacks = new ArrayList<>(4);
                }
                addedFallbacks.add(batch.fallbackSource);
                continue;
            }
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
        if (addedFallbacks != null) {
            FallbackSource[] existingFallbacks = fallbackSources;
            FallbackSource[] mergedFallbacks = new FallbackSource[existingFallbacks.length + addedFallbacks.size()];
            System.arraycopy(existingFallbacks, 0, mergedFallbacks, 0, existingFallbacks.length);
            for (int i = 0; i < addedFallbacks.size(); i++) {
                mergedFallbacks[existingFallbacks.length + i] = addedFallbacks.get(i);
            }
            Arrays.sort(mergedFallbacks, (a, b) -> Integer.compare(a.order, b.order));
            fallbackSources = mergedFallbacks;
        }
        if (addedDirs != null) {
            DirSource[] existingDirs = fallbackDirs;
            DirSource[] mergedDirs = new DirSource[existingDirs.length + addedDirs.size()];
            System.arraycopy(existingDirs, 0, mergedDirs, 0, existingDirs.length);
            for (int i = 0; i < addedDirs.size(); i++) {
                mergedDirs[existingDirs.length + i] = addedDirs.get(i);
            }
            Arrays.sort(mergedDirs, (a, b) -> Integer.compare(a.order, b.order));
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
