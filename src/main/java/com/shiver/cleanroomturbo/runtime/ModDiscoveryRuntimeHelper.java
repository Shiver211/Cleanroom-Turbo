package com.shiver.cleanroomturbo.runtime;

import com.shiver.cleanroomturbo.agent.TurboConfig;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;

/**
 * Parallelizes read-only JAR metadata and {@code ASMModParser} parsing during
 * {@code CleanroomModDiscoverer.exploreModCandidates}, then replays container creation
 * and {@code ASMDataTable} population in exact original order on the calling thread.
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

    private static final ConcurrentHashMap<File, PreScannedJar> PRE_SCANNED = new ConcurrentHashMap<>(512);

    private static volatile boolean reflectionReady;
    private static volatile boolean reflectionFailed;
    private static volatile Constructor<?> asmModParserCtor;
    private static volatile Method asmParserValidateMethod;
    private static volatile Method metadataFromMethod;
    private static volatile Method getModContainerMethod;
    private static volatile java.lang.reflect.Field sourceTypeField;
    private static volatile Object jarContainerTypeEnum;

    private ModDiscoveryRuntimeHelper() {
    }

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
            if (c == null) continue;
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

        int threads = TurboConfig.getDiscovererThreads();
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "CleanroomTurbo-Discovery");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<?>> futures = new ArrayList<>(jarFiles.size());
            for (File f : jarFiles) {
                futures.add(pool.submit(() -> {
                    PreScannedJar scanned = scanSingleJar(f);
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
        }
        if (TurboConfig.isDebug()) {
            long ms = (System.nanoTime() - startNs) / 1_000_000L;
            TurboConfig.debugLog("Pre-scanned " + PRE_SCANNED.size() + " mod JARs on " + threads + " threads in " + ms + " ms");
        }
    }

    public static PreScannedJar takePreScanned(File modContainer) {
        return modContainer == null ? null : PRE_SCANNED.remove(modContainer);
    }

    public static void clearPreScanned() {
        PRE_SCANNED.clear();
    }

    private static PreScannedJar scanSingleJar(File file) {
        try (JarFile jar = new JarFile(file)) {
            ZipEntry modInfo = jar.getEntry("mcmod.info");
            Object metadata;
            if (modInfo != null) {
                try (InputStream is = jar.getInputStream(modInfo)) {
                    metadata = metadataFromMethod.invoke(null, is, file.getName());
                }
            } else {
                metadata = metadataFromMethod.invoke(null, null, "");
            }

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
                    parser = asmModParserCtor.newInstance(in);
                }
                asmParserValidateMethod.invoke(parser);
                entries.add(new ParsedEntry(name, parser));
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

        Class<?> parserCls = Class.forName("net.minecraftforge.fml.common.discovery.asm.ASMModParser", true, fmlLoader);
        // Pre-warm nested visitor classes so worker threads never trigger classloading
        Class.forName("net.minecraftforge.fml.common.discovery.asm.ModClassVisitor", true, fmlLoader);
        Class.forName("net.minecraftforge.fml.common.discovery.asm.ModAnnotationVisitor", true, fmlLoader);
        Class.forName("net.minecraftforge.fml.common.discovery.asm.ModAnnotation", true, fmlLoader);
        asmModParserCtor = parserCls.getConstructor(InputStream.class);
        asmParserValidateMethod = parserCls.getMethod("validate");

        Class<?> metaCls = Class.forName("net.minecraftforge.fml.common.MetadataCollection", true, fmlLoader);
        metadataFromMethod = metaCls.getMethod("from", InputStream.class, String.class);

        reflectionReady = true;
    }
}
