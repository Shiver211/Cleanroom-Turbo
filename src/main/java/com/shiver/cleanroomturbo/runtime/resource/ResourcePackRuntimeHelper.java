package com.shiver.cleanroomturbo.runtime.resource;

import java.io.FileNotFoundException;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Runtime helpers for Minecraft client resource management
 * ({@code FallbackResourceManager}, {@code AbstractResourcePack}, {@code FileResourcePack}).
 */
public final class ResourcePackRuntimeHelper {

    public static final Object PRESENT_SENTINEL = new Object();

    private ResourcePackRuntimeHelper() {
    }

    /**
     * Constructs a stackless {@link FileNotFoundException} for expected missing-resource
     * control-flow probes inside {@code FallbackResourceManager}.
     */
    public static FileNotFoundException missingResource(String message) {
        return new FastFileNotFoundException(message);
    }

    /**
     * Direct replacement for {@code String.format("%s/%s/%s", "assets", namespace, path)}.
     */
    public static String locationToName(String namespace, String path) {
        return "assets/" + namespace + "/" + path;
    }

    /**
     * Builds an immutable-after-publication entry name set for a {@link ZipFile}, preserving
     * {@link ZipFile#getEntry(String)} matching semantics including directory names without a trailing slash.
     */
    public static Set<String> buildEntrySet(ZipFile zipFile) {
        if (zipFile == null) {
            return null;
        }
        try {
            int approxSize = Math.max(16, zipFile.size());
            HashSet<String> set = new HashSet<>((int) (approxSize / 0.75f) + 4);
            Enumeration<? extends ZipEntry> entries = zipFile.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name == null) {
                    continue;
                }
                set.add(name);
                if (name.length() > 1 && name.charAt(name.length() - 1) == '/') {
                    set.add(name.substring(0, name.length() - 1));
                }
            }
            return set;
        } catch (IllegalStateException ignored) {
            return null;
        }
    }

    /**
     * Checks entry presence against {@code index} if available, falling back to {@link ZipFile#getEntry(String)}.
     * Returns a non-null sentinel if present, or {@code null} if absent.
     */
    public static Object probeEntry(Set<String> index, ZipFile zipFile, String name) {
        if (name == null) {
            throw new NullPointerException("name");
        }
        if (index != null) {
            return index.contains(name) ? PRESENT_SENTINEL : null;
        }
        return zipFile.getEntry(name);
    }

    /**
     * Fast-rejects missing entries via {@code index} before acquiring {@link ZipFile#getEntry(String)}'s monitor lock.
     */
    public static ZipEntry getEntryFast(Set<String> index, ZipFile zipFile, String name) {
        if (name == null) {
            throw new NullPointerException("name");
        }
        if (index != null && !index.contains(name)) {
            return null;
        }
        return zipFile.getEntry(name);
    }

    private static final class FastFileNotFoundException extends FileNotFoundException {
        FastFileNotFoundException(String message) {
            super(message);
        }

        @Override
        public Throwable fillInStackTrace() {
            return this;
        }
    }
}
