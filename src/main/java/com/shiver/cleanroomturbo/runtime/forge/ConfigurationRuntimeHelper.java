package com.shiver.cleanroomturbo.runtime.forge;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.concurrent.atomic.LongAdder;

/**
 * In-memory change-detection helper for Forge {@code Configuration.save()}.
 *
 * <p>Captures serialized config bytes in memory and skips disk writes when the target file already
 * exists with identical contents, avoiding unnecessary Windows NTFS write/truncate overhead without
 * keeping any extra disk cache files or heap byte copies.</p>
 */
public final class ConfigurationRuntimeHelper {

    private static final Object[] PATH_LOCKS = createPathLocks(64);
    private static final LongAdder skipped = new LongAdder();
    private static final LongAdder written = new LongAdder();

    public record Stats(long skipped, long written) {}

    private ConfigurationRuntimeHelper() {}

    private static Object[] createPathLocks(int count) {
        Object[] locks = new Object[count];
        for (int i = 0; i < count; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private static Object lockFor(Path normalizedPath) {
        return PATH_LOCKS[Math.floorMod(normalizedPath.hashCode(), PATH_LOCKS.length)];
    }

    public static OutputStream openSaveStream(File file) {
        if (file == null) {
            return null;
        }
        return new DeferredConfigOutputStream(file);
    }

    public static Stats stats() {
        return new Stats(skipped.sum(), written.sum());
    }

    static void writeIfChanged(File file, byte[] newBytes) throws IOException {
        Path normalizedPath = file.toPath().toAbsolutePath().normalize();
        synchronized (lockFor(normalizedPath)) {
            BasicFileAttributes attrs = readRegularFileAttributes(normalizedPath);
            if (attrs != null && attrs.size() == newBytes.length && matchesFile(normalizedPath, newBytes)) {
                skipped.increment();
                return;
            }
            if (!file.exists()) {
                File parent = file.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                if (!file.createNewFile()) {
                    return;
                }
            }
            if (!file.canWrite()) {
                return;
            }

            try (FileOutputStream fos = new FileOutputStream(file)) {
                fos.write(newBytes);
            }
            written.increment();
        }
    }

    private static boolean matchesFile(Path path, byte[] expected) {
        try (var in = Files.newInputStream(path)) {
            byte[] buffer = new byte[Math.min(8192, Math.max(1, expected.length))];
            for (int offset = 0; offset < expected.length; ) {
                int count = in.read(buffer, 0, Math.min(buffer.length, expected.length - offset));
                if (count < 0 || !Arrays.equals(buffer, 0, count, expected, offset, offset + count)) {
                    return false;
                }
                offset += count;
            }
            return in.read() == -1;
        } catch (IOException | SecurityException ignored) {
            return false;
        }
    }

    private static BasicFileAttributes readRegularFileAttributes(Path path) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
            return attrs.isRegularFile() ? attrs : null;
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    private static final class DeferredConfigOutputStream extends ByteArrayOutputStream {
        private final File file;
        private boolean closed;

        DeferredConfigOutputStream(File file) {
            super(2048);
            this.file = file;
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            writeIfChanged(file, toByteArray());
        }
    }
}
