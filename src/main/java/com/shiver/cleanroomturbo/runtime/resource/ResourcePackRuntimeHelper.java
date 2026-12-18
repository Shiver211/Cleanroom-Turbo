package com.shiver.cleanroomturbo.runtime.resource;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Runtime helpers for Minecraft client resource management
 * ({@code FallbackResourceManager}, {@code AbstractResourcePack}, {@code FileResourcePack},
 * {@code FolderResourcePack}).
 */
public final class ResourcePackRuntimeHelper {

    public static final Object PRESENT_SENTINEL = new Object();

    private static final boolean ON_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    private static final int MAX_FOLDER_CACHE_DIRS = 8192;
    private static final long RACY_MTIME_WINDOW_NANOS = 250_000_000L;
    private static final ConcurrentHashMap<String, CachedDirectory> FOLDER_DIR_CACHE = new ConcurrentHashMap<>(512);

    private record CachedDirectory(
            String canonicalSlash,
            Set<String> exactFiles,
            Set<String> lowerFiles,
            boolean hasSpecialChild,
            FileTime lastModified) {}

    private ResourcePackRuntimeHelper() {}

    /**
     * Clears the cached per-directory canonical path snapshots used by {@link #validateFolderPath}.
     * Called when resource packs refresh their resource domains (e.g. startup reloads / F3+T).
     */
    public static void clearFolderPathCache() {
        FOLDER_DIR_CACHE.clear();
    }

    /**
     * Fast, case-exact drop-in replacement for {@code FolderResourcePack.validatePath(File, String)}.
     *
     * <p>Caches the canonical path and exact-case regular-file listing once per parent directory using a
     * single directory enumeration ({@code Files.walkFileTree} with {@code maxDepth = 1}), avoiding
     * per-file {@code WinNTFileSystem.canonicalize0} / {@code GetFinalPathNameByHandleW} syscalls.
     * Any symlink, special reparse point, non-simple relative path, or newly created file falls back
     * directly to {@link File#getCanonicalPath()}.</p>
     */
    public static boolean validateFolderPath(File file, String name) throws IOException {
        if (file == null || name == null || !isSimpleRelativePath(name)) {
            return validatePathSlow(file, name);
        }
        File parent = file.getParentFile();
        if (parent == null) {
            return validatePathSlow(file, name);
        }
        String fileName = file.getName();
        int lastSlash = name.lastIndexOf('/');
        String expectedLeaf = lastSlash < 0 ? name : name.substring(lastSlash + 1);
        if (!fileName.equals(expectedLeaf)) {
            return validatePathSlow(file, name);
        }

        Path parentPath = parent.toPath();
        FileTime currentMtime = readLastModifiedTime(parentPath);
        if (currentMtime == null) {
            return validatePathSlow(file, name);
        }

        String parentKey = parent.getPath();
        CachedDirectory dir = FOLDER_DIR_CACHE.get(parentKey);
        if (dir != null && !currentMtime.equals(dir.lastModified)) {
            FOLDER_DIR_CACHE.remove(parentKey, dir);
            dir = null;
        }
        if (dir == null) {
            if (isRacyMtime(currentMtime)) {
                return validatePathSlow(file, name);
            }
            dir = scanDirectory(parent, parentPath, currentMtime);
            if (dir == null) {
                return validatePathSlow(file, name);
            }
            if (FOLDER_DIR_CACHE.size() >= MAX_FOLDER_CACHE_DIRS) {
                FOLDER_DIR_CACHE.clear();
            }
            CachedDirectory prev = FOLDER_DIR_CACHE.putIfAbsent(parentKey, dir);
            if (prev != null && currentMtime.equals(prev.lastModified)) {
                dir = prev;
            } else if (prev != null) {
                FOLDER_DIR_CACHE.replace(parentKey, prev, dir);
            }
        }

        if (dir.exactFiles.contains(fileName)) {
            if (lastSlash < 0) {
                return true;
            }
            String canonicalDir = dir.canonicalSlash;
            if (canonicalDir.endsWith("/")) {
                return (canonicalDir + fileName).endsWith(name);
            }
            return canonicalDir.length() >= lastSlash
                    && canonicalDir.regionMatches(canonicalDir.length() - lastSlash, name, 0, lastSlash);
        }

        if (ON_WINDOWS && !dir.hasSpecialChild && dir.lowerFiles.contains(fileName.toLowerCase(Locale.ROOT))) {
            return false;
        }

        boolean valid = validatePathSlow(file, name);
        if (valid && !dir.hasSpecialChild) {
            // Directory contents changed after snapshot (e.g. a file was added during startup); refresh on next lookup.
            FOLDER_DIR_CACHE.remove(parentKey, dir);
        }
        return valid;
    }

    private static boolean validatePathSlow(File file, String name) throws IOException {
        String s = file.getCanonicalPath();
        if (ON_WINDOWS) {
            s = s.replace('\\', '/');
        }
        return s.endsWith(name);
    }

    private static boolean isSimpleRelativePath(String name) {
        int len = name.length();
        if (len == 0 || name.charAt(0) == '/' || name.charAt(len - 1) == '/') {
            return false;
        }
        for (int i = 0; i < len; i++) {
            char c = name.charAt(i);
            if (c == '\\') {
                return false;
            }
            if (c == '/' && i + 1 < len && name.charAt(i + 1) == '/') {
                return false;
            }
            if (c == '.') {
                boolean segStart = i == 0 || name.charAt(i - 1) == '/';
                if (segStart) {
                    if (i + 1 == len || name.charAt(i + 1) == '/') {
                        return false;
                    }
                    if (name.charAt(i + 1) == '.' && (i + 2 == len || name.charAt(i + 2) == '/')) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static FileTime readLastModifiedTime(Path dirPath) {
        try {
            return Files.getLastModifiedTime(dirPath);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Avoid caching directories modified within the current OS filesystem timestamp granularity window
     * so rapid create-then-rename sequences (e.g. {@code stone.png -> Stone.png} within one NTFS clock tick)
     * cannot leave a stale snapshot with an identical {@code lastModifiedTime}.
     */
    private static boolean isRacyMtime(FileTime mtime) {
        Instant now = Instant.now();
        Instant mod = mtime.toInstant();
        long diffSeconds = now.getEpochSecond() - mod.getEpochSecond();
        if (diffSeconds < 0) {
            return true;
        }
        if (diffSeconds > 1) {
            return false;
        }
        long diffNanos = diffSeconds * 1_000_000_000L + (now.getNano() - mod.getNano());
        return diffNanos < RACY_MTIME_WINDOW_NANOS;
    }

    private static CachedDirectory scanDirectory(File parent, Path dirPath, FileTime expectedMtime) {
        try {
            String canonical = parent.getCanonicalPath();
            String canonicalSlash = ON_WINDOWS ? canonical.replace('\\', '/') : canonical;
            Set<String> exact = new HashSet<>(32);
            Set<String> lower = ON_WINDOWS ? new HashSet<>(32) : Collections.emptySet();
            boolean[] hasSpecial = {false};
            Files.walkFileTree(dirPath, EnumSet.noneOf(FileVisitOption.class), 1, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path child, BasicFileAttributes attrs) {
                    if (attrs.isSymbolicLink() || attrs.isOther()) {
                        hasSpecial[0] = true;
                    } else if (attrs.isRegularFile()) {
                        Path fn = child.getFileName();
                        if (fn != null) {
                            String s = fn.toString();
                            exact.add(s);
                            if (ON_WINDOWS) {
                                lower.add(s.toLowerCase(Locale.ROOT));
                            }
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path child, IOException exc) {
                    hasSpecial[0] = true;
                    return FileVisitResult.CONTINUE;
                }
            });
            FileTime afterMtime = Files.getLastModifiedTime(dirPath);
            if (!expectedMtime.equals(afterMtime)) {
                return null;
            }
            return new CachedDirectory(canonicalSlash, exact, lower, hasSpecial[0], expectedMtime);
        } catch (IOException | RuntimeException e) {
            return null;
        }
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
