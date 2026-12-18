package com.shiver.cleanroomturbo.runtime.transform;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.runtime.cache.PersistentByteCache;
import com.shiver.cleanroomturbo.runtime.cache.RuntimeDiskCaches;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;
import com.shiver.cleanroomturbo.runtime.transform.TransformSnapshotCache.RuleState;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.LongAdder;

/** Only called from fingerprinted stock implementations at their own transformation sites. */
public final class PersistentTransformCache {
    private static final int VERSION = 1;
    private static final LongAdder hits = new LongAdder();
    private static final LongAdder misses = new LongAdder();
    private static final LongAdder stores = new LongAdder();
    private static final LongAdder bypasses = new LongAdder();

    public record Stats(long hits, long misses, long stores, long bypasses) {}

    private static final ClassValue<CompletableFuture<String>> ENVIRONMENT = new ClassValue<>() {
        @Override
        protected CompletableFuture<String> computeValue(Class<?> owner) {
            try {
                var hashes = new ArrayList<CompletableFuture<String>>(4);
                hashes.add(classSourceHash(owner));
                for (String name : new String[] {"ClassReader", "ClassWriter", "tree.ClassNode"}) {
                    String binary = String.join(".", "org", "objectweb", "asm") + "." + name;
                    Class<?> asm = Class.forName(binary, false, owner.getClassLoader());
                    hashes.add(classSourceHash(asm));
                }
                return CompletableFuture.allOf(hashes.toArray(CompletableFuture[]::new))
                        .thenApply(ignored -> {
                            StringBuilder context =
                                    new StringBuilder(Runtime.version().toString());
                            for (var future : hashes) {
                                String digest = future.getNow(null);
                                if (digest == null) {
                                    return "";
                                }
                                context.append('/').append(digest);
                            }
                            return Sha256.of(context.toString().getBytes(StandardCharsets.UTF_8));
                        });
            } catch (Exception | LinkageError e) {
                TurboConfig.warn("Persistent transform cache disabled for " + owner.getName() + ": " + e);
                return CompletableFuture.completedFuture("");
            }
        }
    };

    private PersistentTransformCache() {}

    static CompletableFuture<String> environment(Class<?> type) {
        return ENVIRONMENT.get(type);
    }

    static CompletableFuture<String> classSourceHash(Class<?> type) throws Exception {
        return RuntimeDiskCaches.libraryHash(classSourcePath(type));
    }

    public static Path classSourcePath(Class<?> type) throws Exception {
        var source = type.getProtectionDomain().getCodeSource();
        URL location = source == null ? null : source.getLocation();
        if (location != null && "jar".equals(location.getProtocol())) {
            // Foundation uses the class entry URL as CodeSource, rather than the containing JAR.
            // Hash the whole physical archive so transformer and ASM helper changes invalidate it too.
            location = ((JarURLConnection) location.openConnection()).getJarFileURL();
        }
        if (location != null && "file".equals(location.getProtocol())) {
            Path path = Path.of(location.toURI());
            if (Files.isRegularFile(path)) {
                return path;
            }
        }
        // Dynamic/directory transformer definitions cannot establish the complete implementation.
        throw new IOException(
                "Transformer/ASM is not backed by a stable archive: " + type.getName() + " at " + location);
    }

    private static String key(
            Object transformer, String implementation, String target, byte[] input, RuleState[] rules) {
        if (transformer == null || input == null || target == null || rules == null) {
            return null;
        }
        String environment = environment(transformer.getClass()).getNow("");
        if (environment.isEmpty()) {
            return null;
        }
        try {
            var data = new ByteArrayOutputStream();
            var out = new DataOutputStream(data);
            out.writeUTF(target);
            out.writeUTF(Sha256.of(input));
            out.writeInt(rules.length);
            for (RuleState rule : rules) {
                writeRule(out, rule, false);
            }
            return implementation + "/" + environment + "/" + Sha256.of(data.toByteArray());
        } catch (IOException e) {
            return null;
        }
    }

    public static byte[] lookup(
            Object transformer, String implementation, String target, byte[] input, RuleState[] rules) {
        return lookup(transformer, implementation, target, input, rules, true);
    }

    static byte[] lookup(
            Object transformer, String implementation, String target, byte[] input, RuleState[] rules, boolean count) {
        PersistentByteCache cache = RuntimeDiskCaches.transforms();
        if (cache == null) {
            return null;
        }
        String key = key(transformer, implementation, target, input, rules);
        if (key == null) {
            if (count) {
                bypasses.increment();
            }
            return null;
        }
        byte[] data = cache.get(key);
        if (data != null) {
            byte[] output = decode(data, rules);
            if (output != null) {
                if (count) {
                    hits.increment();
                }
                return output;
            }
        }
        if (count) {
            misses.increment();
        }
        return null;
    }

    private static byte[] decode(byte[] data, RuleState[] rules) {
        try (var in = new DataInputStream(new ByteArrayInputStream(data))) {
            if (in.readInt() != VERSION) {
                return null;
            }
            RuleState[] before = readRules(in);
            RuleState[] after = readRules(in);
            // AT rules not reached by this class retain their previous diagnostic state.
            if ((!Arrays.equals(before, rules) && !Arrays.equals(after, rules)) || after.length != rules.length) {
                return null;
            }
            int length = in.readInt();
            if (length < 0 || length != in.available()) {
                return null;
            }
            byte[] output = in.readNBytes(length);
            System.arraycopy(after, 0, rules, 0, after.length);
            return output;
        } catch (IOException | RuntimeException e) {
            TurboConfig.debugLog("Ignoring malformed persistent transform: " + e);
            return null;
        }
    }

    public static void store(
            Object transformer,
            String implementation,
            String target,
            byte[] input,
            byte[] output,
            RuleState[] before,
            RuleState[] after) {
        store(transformer, implementation, target, input, output, before, after, true);
    }

    static void store(
            Object transformer,
            String implementation,
            String target,
            byte[] input,
            byte[] output,
            RuleState[] before,
            RuleState[] after,
            boolean count) {
        PersistentByteCache cache = RuntimeDiskCaches.transforms();
        if (cache == null || output == null || input == null || before.length != after.length) {
            return;
        }
        for (int i = 0; i < before.length; i++) {
            if (!before[i].sameInputs(after[i])) {
                return;
            }
        }
        String key = key(transformer, implementation, target, input, before);
        if (key == null) {
            return;
        }
        try {
            var data = new ByteArrayOutputStream();
            var out = new DataOutputStream(data);
            out.writeInt(VERSION);
            writeRules(out, before);
            writeRules(out, after);
            out.writeInt(output.length);
            out.write(output);
            cache.putOwned(key, data.toByteArray());
            if (count) {
                stores.increment();
            }
        } catch (IOException e) {
            TurboConfig.debugLog("Could not encode persistent transform: " + e);
        }
    }

    public static long hits() {
        return hits.sum();
    }

    public static Stats stats() {
        return new Stats(hits.sum(), misses.sum(), stores.sum(), bypasses.sum());
    }

    private static void writeRules(DataOutputStream out, RuleState[] rules) throws IOException {
        out.writeInt(rules.length);
        for (RuleState rule : rules) {
            writeRule(out, rule, true);
        }
    }

    private static RuleState[] readRules(DataInputStream in) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > 100_000) {
            throw new IOException("Invalid rule count");
        }
        var rules = new RuleState[count];
        for (int i = 0; i < count; i++) {
            rules[i] = new RuleState(
                    readString(in),
                    readString(in),
                    in.readInt(),
                    in.readBoolean(),
                    in.readBoolean(),
                    in.readBoolean(),
                    in.readInt(),
                    in.readInt());
        }
        return rules;
    }

    static void writeRule(DataOutputStream out, RuleState rule, boolean diagnostics) throws IOException {
        writeString(out, rule.name());
        writeString(out, rule.desc());
        out.writeInt(rule.targetAccess());
        out.writeBoolean(rule.changeFinal());
        out.writeBoolean(rule.markFinal());
        out.writeBoolean(rule.modifyClassVisibility());
        if (diagnostics) {
            out.writeInt(rule.oldAccess());
            out.writeInt(rule.newAccess());
        }
    }

    static void writeString(DataOutputStream out, String value) throws IOException {
        out.writeBoolean(value != null);
        if (value != null) {
            out.writeUTF(value);
        }
    }

    private static String readString(DataInputStream in) throws IOException {
        return in.readBoolean() ? in.readUTF() : null;
    }
}
