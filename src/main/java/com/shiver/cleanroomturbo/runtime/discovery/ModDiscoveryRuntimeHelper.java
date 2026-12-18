package com.shiver.cleanroomturbo.runtime.discovery;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.runtime.bytecode.BytePatternMatcher;
import com.shiver.cleanroomturbo.runtime.cache.RuntimeDiskCaches;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

/**
 * Parallelizes and caches mod JAR discovery across both stages of {@code CleanroomModDiscoverer}:
 * <ol>
 *   <li>Early discovery ({@code CleanroomModDiscoverer.discover()}): parallelizes JAR metadata +
 *       annotation scanning using a byte prefilter followed by Forge's own parser, with a
 *       content-validated disk cache for unsigned archives.</li>
 *   <li>Candidate exploration ({@code CleanroomModDiscoverer.exploreModCandidates}): parallelizes
 *       read-only {@code ASMModParser} parsing and replays container creation in exact order.</li>
 * </ol>
 */
public final class ModDiscoveryRuntimeHelper {

    public static final class ParsedEntry {
        public final String entryName;
        public final Object parser; // ASMModParser

        ParsedEntry(String entryName, Object parser) {
            this.entryName = entryName;
            this.parser = parser;
        }
    }

    public static final class PreScannedJar {
        public final Object metadataCollection;
        public final List<ParsedEntry> entries;

        PreScannedJar(Object metadataCollection, List<ParsedEntry> entries) {
            this.metadataCollection = metadataCollection;
            this.entries = entries;
        }
    }

    public static final class EarlyScannedJar {
        public final Attributes manifestAttrs;
        public final List<String> modIds;
        public final String modType;
        public final boolean hasMixins;
        public final boolean forceLoadAsMod;
        public final boolean containsFmlMod;
        public final String corePlugin;
        public final String tweakClass;

        public EarlyScannedJar(
                Attributes manifestAttrs,
                List<String> modIds,
                String modType,
                boolean hasMixins,
                boolean forceLoadAsMod,
                boolean containsFmlMod,
                String corePlugin,
                String tweakClass) {
            this.manifestAttrs = manifestAttrs;
            this.modIds = modIds;
            this.modType = modType;
            this.hasMixins = hasMixins;
            this.forceLoadAsMod = forceLoadAsMod;
            this.containsFmlMod = containsFmlMod;
            this.corePlugin = corePlugin;
            this.tweakClass = tweakClass;
        }
    }

    private static final ConcurrentHashMap<File, PreScannedJar> PRE_SCANNED = new ConcurrentHashMap<>(512);
    private static final ConcurrentHashMap<File, EarlyScannedJar> EARLY_SCANNED = new ConcurrentHashMap<>(512);
    private static final ThreadLocal<byte[]> READ_BUFFER = ThreadLocal.withInitial(() -> new byte[16384]);

    private static volatile boolean reflectionReady;
    private static volatile boolean reflectionFailed;
    private static ForgeDiscoveryReader candidateReader;
    private static volatile Method getModContainerMethod;
    private static volatile Field sourceTypeField;
    private static volatile Object jarContainerTypeEnum;

    private ModDiscoveryRuntimeHelper() {}

    /**
     * Allocation-free exact match equivalent to {@code ^[^\s$]+(\$\S+)?\.class$}.
     */
    public static boolean isClassFileEntry(String name) {
        if (name == null) {
            return false;
        }
        int len = name.length();
        if (len <= 6 || !name.endsWith(".class")) {
            return false;
        }
        int end = len - 6;
        int dollar = name.indexOf('$');
        if (dollar == 0 || dollar == end - 1) {
            return false;
        }
        if (dollar < 0) {
            for (int i = 0; i < end; i++) {
                if (Character.isWhitespace(name.charAt(i))) {
                    return false;
                }
            }
            return true;
        }
        for (int i = 0; i < dollar; i++) {
            char c = name.charAt(i);
            if (c == '$' || Character.isWhitespace(c)) {
                return false;
            }
        }
        for (int i = dollar + 1; i < end; i++) {
            if (Character.isWhitespace(name.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Stage 1: CleanroomModDiscoverer.discover() parallelization + disk cache
    // -------------------------------------------------------------------------

    public static void preScanEarlyDiscovery(
            List<?> candidates,
            URL[] classpathUrls,
            boolean disableExternalManifest,
            Map<?, ?> modTypes,
            ClassLoader fmlLoader) {
        EARLY_SCANNED.clear();
        List<File> files = collectUniqueArchives(candidates, classpathUrls);
        if (files.isEmpty()) {
            return;
        }
        Set<String> descriptors = new TreeSet<>();
        // Forge keys are ASM Type objects from the game loader; Type.toString() is the JVM descriptor.
        for (Object type : modTypes.keySet()) {
            descriptors.add(type.toString());
        }
        preScanArchives(files, disableExternalManifest, descriptors, fmlLoader, cacheFile());
    }

    private static Path cacheFile() {
        if (!TurboConfig.isDiskCacheEnabled() || !TurboConfig.isDiscoveryCacheEnabled()) {
            return null;
        }
        try {
            return Path.of(TurboConfig.getCacheDir()).resolve(DiscoveryDiskCache.FILE_NAME);
        } catch (InvalidPathException e) {
            TurboConfig.warn("Ignoring invalid discovery cache directory", e);
            return null;
        }
    }

    static void preScanArchives(
            List<File> files, boolean disableMeta, Set<String> descriptors, ClassLoader fmlLoader, Path cacheFile) {
        long start = System.nanoTime();
        String fingerprint = String.join("|", new TreeSet<>(descriptors));
        var old = DiscoveryDiskCache.load(cacheFile, fingerprint);
        var scanner = new EarlyScanner(descriptorPatterns(descriptors), disableMeta, cacheFile != null, old);
        List<File> orderedFiles = sortBySizeDescending(files);
        List<Scanned> results = new ArrayList<>(orderedFiles.size());
        int threads = Math.min(orderedFiles.size(), TurboConfig.getDiscovererThreads());
        if (threads <= 1) {
            for (File f : orderedFiles) {
                results.add(scanner.scan(f));
            }
        } else {
            try (var pool = Executors.newFixedThreadPool(
                    threads,
                    Thread.ofPlatform()
                            .daemon()
                            .name("CleanroomTurbo-EarlyDiscovery-", 0)
                            .factory())) {
                List<Future<Scanned>> futures = new ArrayList<>(orderedFiles.size());
                for (File f : orderedFiles) {
                    futures.add(pool.submit(() -> scanner.scan(f)));
                }
                for (var future : futures) {
                    results.add(future.get());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (ExecutionException e) {
                TurboConfig.warn("Early pre-scan failed; using original discovery", e.getCause());
                return;
            }
        }
        // discover() can run in CleanroomModDiscoverer.<clinit>. Only file I/O and the byte
        // prefilter run on workers; never make the initializing thread wait on game code.
        ForgeDiscoveryReader reader = null;
        Map<String, DiscoveryDiskCache.Entry> next = new HashMap<>();
        int hits = 0;
        for (Scanned result : results) {
            if (result == null) {
                continue;
            }
            DiscoveryDiskCache.Entry record = result.hit;
            EarlyScannedJar data;
            if (record != null) {
                data = record.data();
                hits++;
            } else {
                if (reader == null && result.input.needsForge()) {
                    try {
                        reader = ForgeDiscoveryReader.bind(fmlLoader);
                    } catch (ReflectiveOperationException | LinkageError e) {
                        EARLY_SCANNED.clear();
                        TurboConfig.warn("Forge discovery parser unavailable; using original discovery", e);
                        return;
                    }
                }
                try {
                    data = result.input.resolve(result.file, reader, descriptors);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    continue;
                } // original Forge error handling
                if (cacheFile != null && result.jarHash != null) {
                    record = new DiscoveryDiskCache.Entry(result.jarHash, result.metaHash, data);
                }
            }
            EARLY_SCANNED.put(result.file, data);
            if (record != null) {
                next.put(result.file.getPath(), record);
            }
        }
        if (cacheFile != null && !next.equals(old)) {
            DiscoveryDiskCache.save(cacheFile, fingerprint, next);
        }
        TurboConfig.debugLog("Early discovery: " + hits + " cached / " + files.size() + " archives in "
                + (System.nanoTime() - start) / 1_000_000 + " ms");
    }

    public static EarlyScannedJar takeEarlyScanned(File absFile) {
        return absFile == null ? null : EARLY_SCANNED.remove(absFile);
    }

    public static void clearEarlyScanned() {
        EARLY_SCANNED.clear();
    }

    private record Scanned(File file, String jarHash, String metaHash, DiscoveryDiskCache.Entry hit, JarInput input) {}

    private record JarInput(Attributes attrs, String knownId, byte[] metadata, List<byte[]> candidates) {
        boolean needsForge() {
            return metadata != null || !candidates.isEmpty();
        }

        EarlyScannedJar resolve(File file, ForgeDiscoveryReader reader, Set<String> descriptors)
                throws ReflectiveOperationException {
            var ids = new LinkedHashSet<String>();
            if (knownId != null) {
                ids.add(knownId);
            }
            if (metadata != null) {
                reader.collectMetadataIds(new ByteArrayInputStream(metadata), file.getName(), ids);
            }
            for (byte[] bytes : candidates) {
                reader.collectModIds(new ByteArrayInputStream(bytes), descriptors, ids);
            }
            String type = attr(attrs, "ModType");
            String tweak = attr(attrs, "TweakClass");
            return new EarlyScannedJar(
                    attrs,
                    List.copyOf(ids),
                    type == null || type.isEmpty() ? "FML" : type,
                    attr(attrs, "MixinConfigs") != null || attr(attrs, "MixinConnector") != null,
                    "true".equalsIgnoreCase(attr(attrs, "ForceLoadAsMod"))
                            && "org.spongepowered.asm.launch.MixinTweaker".equals(tweak),
                    attr(attrs, "FMLCorePluginContainsFMLMod") != null,
                    attr(attrs, "FMLCorePlugin"),
                    tweak);
        }
    }

    private static String attr(Attributes attrs, String name) {
        return attrs == null ? null : attrs.getValue(name);
    }

    private static String manifestModId(Attributes attrs) {
        String tweak = attr(attrs, "TweakClass");
        if ("optifine.OptiFineForgeTweaker".equals(tweak)) {
            return "optifine";
        }
        if ("net.jan.moddirector.launchwrapper.ModDirectorTweaker".equals(tweak)) {
            return "moddirector";
        }
        if ("git.jbredwards.jsonpaintings.mod.asm.ASMHandler".equals(attr(attrs, "FMLCorePlugin"))) {
            return "jsonpaintings";
        }
        return null;
    }

    private record EarlyScanner(
            byte[][] patterns, boolean disableMeta, boolean cache, Map<String, DiscoveryDiskCache.Entry> old) {
        Scanned scan(File file) {
            Path path = file.toPath();
            try {
                byte[] meta;
                String hash;
                // Pin the hash input before opening the JarFile, but never cache signed archives on disk:
                // signed archives are live-verified on worker threads via JarFile(file, true) on every launch.
                try (InputStream raw = cache ? Files.newInputStream(path) : null;
                        JarFile jar = new JarFile(file)) {
                    Path metaFile = Path.of(file.getPath() + ".meta");
                    meta = !disableMeta && Files.isRegularFile(metaFile) ? Files.readAllBytes(metaFile) : null;
                    if (hasSignatureMetadata(jar)) {
                        return new Scanned(file, null, "", null, read(jar, meta));
                    }
                    if (raw == null) {
                        return new Scanned(file, null, "", null, read(jar, meta));
                    }
                    hash = RuntimeDiskCaches.discoveryHash(path, raw);
                }
                String metaHash = meta == null ? "" : Sha256.of(meta);
                var hit = old.get(file.getPath());
                if (hit != null
                        && hit.archiveHash().equals(hash)
                        && hit.metaHash().equals(metaHash)) {
                    return new Scanned(file, hash, metaHash, hit, null);
                }
                // The file may have changed since the signature check. Open the cold-scan JarFile between the two
                // hashes.
                try (JarFile jar = new JarFile(file)) {
                    if (hasSignatureMetadata(jar)) {
                        return new Scanned(file, null, "", null, read(jar, meta));
                    }
                    JarInput input = read(jar, meta);
                    if (!hash.equals(Sha256.of(path))) {
                        return null;
                    }
                    return new Scanned(file, hash, metaHash, null, input);
                }
            } catch (IOException | RuntimeException e) {
                return null; // original scan owns error handling/logging for this JAR
            }
        }

        private JarInput read(JarFile jar, byte[] meta) throws IOException {
            Manifest manifest = meta == null ? jar.getManifest() : new Manifest(new ByteArrayInputStream(meta));
            Attributes attrs = manifest == null ? null : manifest.getMainAttributes();
            String known = manifestModId(attrs);
            if (known != null) {
                return new JarInput(attrs, known, null, List.of());
            }
            byte[] metadata = null;
            ZipEntry info = jar.getEntry("mcmod.info");
            if (info != null) {
                try (var in = jar.getInputStream(info)) {
                    metadata = in.readAllBytes();
                }
            }
            List<byte[]> candidates = new ArrayList<>();
            if (patterns.length != 0) {
                var entries = jar.entries();
                while (entries.hasMoreElements()) {
                    var entry = entries.nextElement();
                    if (entry.isDirectory() || !entry.getName().endsWith(".class")) {
                        continue;
                    }
                    try (var in = jar.getInputStream(entry)) {
                        int len = readEntryIntoThreadBuffer(in, entry.getSize());
                        byte[] buf = READ_BUFFER.get();
                        if (matchesAnyPattern(buf, len, patterns)) {
                            candidates.add(Arrays.copyOf(buf, len));
                        }
                    }
                }
            }
            return new JarInput(attrs, null, metadata, candidates);
        }
    }

    private static boolean hasSignatureMetadata(JarFile jar) {
        var entries = jar.entries();
        while (entries.hasMoreElements()) {
            String name = entries.nextElement().getName();
            if (!name.regionMatches(true, 0, "META-INF/", 0, 9) || name.indexOf('/', 9) >= 0) {
                continue;
            }
            String leaf = name.substring(9).toUpperCase(Locale.ROOT);
            if (leaf.startsWith("SIG-")
                    || leaf.endsWith(".SF")
                    || leaf.endsWith(".RSA")
                    || leaf.endsWith(".DSA")
                    || leaf.endsWith(".EC")) {
                return true;
            }
        }
        return false;
    }

    private static byte[][] descriptorPatterns(Set<String> descriptors) {
        // CONSTANT_Utf8 stores a u2 length followed by modified UTF-8, not StandardCharsets.UTF_8.
        byte[][] patterns = new byte[descriptors.size()][];
        int i = 0;
        for (String descriptor : descriptors) {
            var bytes = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(bytes)) {
                out.writeUTF(descriptor);
            } catch (IOException impossible) {
                throw new IllegalArgumentException(descriptor, impossible);
            }
            patterns[i++] = bytes.toByteArray();
        }
        return patterns;
    }

    private static boolean matchesAnyPattern(byte[] buf, int len, byte[][] patterns) {
        for (byte[] p : patterns) {
            if (BytePatternMatcher.containsBytes(buf, 0, len, p)) {
                return true;
            }
        }
        return false;
    }

    private static int readEntryIntoThreadBuffer(InputStream is, long sizeHint) throws IOException {
        byte[] buf = READ_BUFFER.get();
        if (sizeHint > 0 && sizeHint <= 16 * 1024 * 1024 && sizeHint > buf.length) {
            buf = new byte[(int) sizeHint];
            READ_BUFFER.set(buf);
        }
        int offset = 0;
        while (true) {
            if (offset == buf.length) {
                int newLen = buf.length << 1;
                if (newLen < 0) {
                    throw new IOException("Class entry too large");
                }
                byte[] grown = new byte[newLen];
                System.arraycopy(buf, 0, grown, 0, offset);
                buf = grown;
                READ_BUFFER.set(buf);
            }
            int read = is.read(buf, offset, buf.length - offset);
            if (read < 0) {
                break;
            }
            offset += read;
        }
        return offset;
    }

    private static List<File> collectUniqueArchives(List<?> candidates, URL[] classpathUrls) {
        LinkedHashSet<File> files = new LinkedHashSet<>(512);
        if (candidates != null) {
            for (Object o : candidates) {
                if (o instanceof File f) {
                    File abs = f.getAbsoluteFile();
                    if (isArchiveFile(abs)) {
                        files.add(abs);
                    }
                }
            }
        }
        if (classpathUrls != null) {
            for (URL url : classpathUrls) {
                if (url == null) {
                    continue;
                }
                try {
                    URI uri = url.toURI();
                    if (!"file".equalsIgnoreCase(uri.getScheme())) {
                        continue;
                    }
                    File abs = new File(uri).getAbsoluteFile();
                    if (isArchiveFile(abs)) {
                        files.add(abs);
                    }
                } catch (Throwable ignored) {
                    // ignore malformed / non-file URIs
                }
            }
        }
        return new ArrayList<>(files);
    }

    private record SizedFile(File file, long size) {}

    private static List<File> sortBySizeDescending(List<File> files) {
        int n = files.size();
        if (n <= 1) {
            return new ArrayList<>(files);
        }
        SizedFile[] sized = new SizedFile[n];
        for (int i = 0; i < n; i++) {
            File f = files.get(i);
            sized[i] = new SizedFile(f, f.length());
        }
        Arrays.sort(sized, (a, b) -> Long.compare(b.size, a.size));
        List<File> ordered = new ArrayList<>(n);
        for (SizedFile sf : sized) {
            ordered.add(sf.file);
        }
        return ordered;
    }

    private static boolean isArchiveFile(File file) {
        if (file == null || !file.isFile()) {
            return false;
        }
        String name = file.getName();
        return name.endsWith(".jar") || name.endsWith(".zip");
    }

    // -------------------------------------------------------------------------
    // Stage 2: CleanroomModDiscoverer.exploreModCandidates parallel ASMModParser
    // -------------------------------------------------------------------------

    public static void preScanCandidates(List<?> candidates, Object asmDataTable) {
        if (candidates == null || candidates.size() < 16 || reflectionFailed) {
            return;
        }
        if (Boolean.parseBoolean(System.getProperty("fml.enableJsonAnnotations", "false"))) {
            // Let standard JSON annotation cache path run unmodified when enabled
            return;
        }
        long startNs = System.nanoTime();
        try {
            ensureReflection(candidates.get(0), asmDataTable);
        } catch (Throwable t) {
            reflectionFailed = true;
            TurboConfig.warn("Disabling parallel JAR pre-scan", t);
            return;
        }

        List<File> jarFiles = new ArrayList<>(candidates.size());
        for (Object c : candidates) {
            if (c == null) {
                continue;
            }
            try {
                if (sourceTypeField.get(c) == jarContainerTypeEnum) {
                    File f = (File) getModContainerMethod.invoke(c);
                    if (f != null && f.isFile()) {
                        jarFiles.add(f);
                    }
                }
            } catch (Throwable ignored) {
                // ignore individual candidate
            }
        }
        if (jarFiles.isEmpty()) {
            return;
        }
        jarFiles = sortBySizeDescending(jarFiles);

        var store = RuntimeDiskCaches.discovery();
        var cache = store != null && DiscoveryClassCache.supports(candidateReader) ? store : null;
        int threads = Math.min(jarFiles.size(), TurboConfig.getDiscovererThreads());
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "CleanroomTurbo-Discovery");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<?>> futures = new ArrayList<>(jarFiles.size());
            for (File f : jarFiles) {
                futures.add(pool.submit(() -> {
                    PreScannedJar scanned = scanSingleJar(f, candidateReader, cache);
                    if (scanned != null) {
                        PRE_SCANNED.put(f, scanned);
                    }
                }));
            }
            for (Future<?> fut : futures) {
                fut.get();
            }
        } catch (Throwable t) {
            PRE_SCANNED.clear();
            TurboConfig.warn("Parallel JAR discovery failed; falling back to sequential", t);
        } finally {
            pool.shutdownNow();
            if (store != null) {
                store.cache().clearResidentBytes();
            }
        }
        if (TurboConfig.isDebug()) {
            long ms = (System.nanoTime() - startNs) / 1_000_000L;
            TurboConfig.debugLog(
                    "Pre-scanned " + PRE_SCANNED.size() + " mod JARs on " + threads + " threads in " + ms + " ms");
        }
    }

    public static PreScannedJar takePreScanned(File modContainer) {
        return modContainer == null ? null : PRE_SCANNED.remove(modContainer);
    }

    public static void clearPreScanned() {
        PRE_SCANNED.clear();
    }

    static PreScannedJar scanSingleJar(File file, ForgeDiscoveryReader reader) {
        return scanSingleJar(file, reader, null);
    }

    static PreScannedJar scanSingleJar(File file, ForgeDiscoveryReader reader, DiscoveryClassCache.Store store) {
        try (JarFile jar = new JarFile(file)) {
            boolean signed = hasSignatureMetadata(jar);
            ZipEntry modInfo = jar.getEntry("mcmod.info");
            Object metadata;
            if (modInfo != null) {
                try (InputStream is = jar.getInputStream(modInfo)) {
                    metadata = reader.metadata(is, file.getName());
                }
            } else {
                metadata = reader.metadata(null, "");
            }

            // Signed JARs are live-verified on worker threads via JarFile(file, true) and never read from/written to
            // disk cache.
            String key = signed || store == null ? null : store.key(file.toPath());
            if (key != null) {
                byte[] saved = store.cache().getForScan(key);
                if (saved != null) {
                    try {
                        return new PreScannedJar(metadata, DiscoveryClassCache.restore(saved, reader));
                    } catch (IOException | ReflectiveOperationException | RuntimeException ignored) {
                        // Rebuild the entire JAR in its original enumeration order.
                    }
                }
            }
            var headers = key == null ? null : new DiscoveryClassCache();
            List<ParsedEntry> entries = new ArrayList<>(64);
            Enumeration<JarEntry> en = jar.entries();
            while (en.hasMoreElements()) {
                JarEntry entry = en.nextElement();
                String name = entry.getName();
                if (name == null || name.startsWith("__MACOSX") || !isClassFileEntry(name)) {
                    continue;
                }
                Object parser;
                try (InputStream in = jar.getInputStream(entry)) {
                    int len = readEntryIntoThreadBuffer(in, entry.getSize());
                    byte[] buf = READ_BUFFER.get();
                    parser = reader.parse(new ByteArrayInputStream(buf, 0, len));
                    if (headers != null) {
                        try {
                            headers.add(name, buf, len);
                        } catch (IOException | RuntimeException unsupported) {
                            headers = null;
                        }
                    }
                }
                entries.add(new ParsedEntry(name, parser));
            }
            if (headers != null && key.equals(store.key(file.toPath()))) {
                store.cache().putOwned(key, headers.finish());
            }
            return new PreScannedJar(metadata, entries);
        } catch (Throwable t) {
            // Fall back to standard sequential JarDiscoverer error handling for this JAR
            return null;
        }
    }

    private static synchronized void ensureReflection(Object sampleCandidate, Object sampleTable) throws Throwable {
        if (reflectionReady) {
            return;
        }
        ClassLoader fmlLoader = sampleCandidate.getClass().getClassLoader();
        Class<?> modCandidateCls = sampleCandidate.getClass();
        getModContainerMethod = modCandidateCls.getMethod("getModContainer");
        Field stField = modCandidateCls.getDeclaredField("sourceType");
        stField.setAccessible(true);
        Class<?> containerTypeCls = stField.getType();
        @SuppressWarnings({"unchecked", "rawtypes"})
        Object jarEnum = Enum.valueOf((Class) containerTypeCls, "JAR");
        sourceTypeField = stField;
        jarContainerTypeEnum = jarEnum;

        candidateReader = ForgeDiscoveryReader.bind(fmlLoader);
        reflectionReady = true;
    }
}
