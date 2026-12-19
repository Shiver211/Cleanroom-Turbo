package com.shiver.cleanroomturbo.runtime.transform;

import com.shiver.cleanroomturbo.runtime.bytecode.BytePatternMatcher;
import com.shiver.cleanroomturbo.runtime.bytecode.DeobfRuntimeHelper;
import com.shiver.cleanroomturbo.runtime.cache.FastHash;
import com.shiver.cleanroomturbo.runtime.cache.PersistentByteCache;
import com.shiver.cleanroomturbo.runtime.cache.RuntimeDiskCaches;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;

public final class CompleteTransformCache {
    private static final String[] EMPTY_STRINGS = new String[0];
    private static final LongAdder hits = new LongAdder();
    private static final LongAdder unchanged = new LongAdder();
    private static final LongAdder misses = new LongAdder();
    private static final LongAdder stores = new LongAdder();
    private static final LongAdder bypasses = new LongAdder();
    private static final LongAdder nonPure = new LongAdder();
    private static final LongAdder skipped = new LongAdder();
    private static final LongAdder replayed = new LongAdder();
    private static final LongAdder fastDeobfReplays = new LongAdder();

    public record Stats(
            long hits,
            long unchangedHits,
            long misses,
            long stores,
            long bypasses,
            long nonPure,
            long skippedNodes,
            long replayedNodes) {}

    record Checkpoint(int node, byte[] input) {}

    record DeobfReplay(boolean merged, String internalName, String superName, String[] interfaces) {}

    record Entry(
            String rawHash,
            long rawHashHi,
            long rawHashLo,
            int rawLength,
            byte[] output,
            List<Checkpoint> replay,
            DeobfReplay deobf) {
        Entry(String rawHash, int rawLength, byte[] output, List<Checkpoint> replay) {
            this(rawHash, 0L, 0L, rawLength, output, replay, null);
        }
    }

    public static Stats stats() {
        return new Stats(
                hits.sum(),
                unchanged.sum(),
                misses.sum(),
                stores.sum(),
                bypasses.sum(),
                nonPure.sum(),
                skipped.sum(),
                replayed.sum());
    }

    public static long fastDeobfReplays() {
        return fastDeobfReplays.sum();
    }

    static void recordBypass() {
        bypasses.increment();
    }

    private static Candidate bypass() {
        recordBypass();
        return null;
    }

    static Candidate prepare(
            TransformChainCache.Pipeline pipeline,
            TransformChainCache.Region region,
            String name,
            String target,
            byte[] input) {
        return prepareInternal(pipeline, region, name, target, input, true);
    }

    static Candidate preparePreMixin(
            TransformChainCache.Pipeline pipeline,
            TransformChainCache.Region preMixin,
            String name,
            String target,
            byte[] input) {
        return prepareInternal(pipeline, preMixin, name, target, input, false);
    }

    private static Candidate prepareInternal(
            TransformChainCache.Pipeline pipeline,
            TransformChainCache.Region region,
            String name,
            String target,
            byte[] input,
            boolean recordBypassOnMiss) {
        PersistentByteCache cache = RuntimeDiskCaches.complete();
        if (cache == null || !cache.isReady() || input == null || name == null || target == null) {
            return null;
        }
        if (isExcludedGeneratedTarget(target)) {
            return recordBypassOnMiss ? bypass() : null;
        }
        try {
            MixinCacheGuard.Guard guard = MixinCacheGuard.inspect(pipeline, target, region.mixins());
            if (guard == null) {
                return recordBypassOnMiss ? bypass() : null;
            }
            String context = contextKey(pipeline, region, guard, name, target);
            if (context == null) {
                return recordBypassOnMiss ? bypass() : null;
            }
            long hashHi = FastHash.hashHi(input);
            long hashLo = FastHash.hashLo(input);
            String key = buildKey(pipeline, region, name, target, input, hashHi, hashLo, context);
            byte[] data = cache.getShared(key);
            Entry entry = data == null ? null : decode(data);
            if (entry != null && entry.rawLength == input.length && matchesHash(entry, hashHi, hashLo)) {
                hits.increment();
                if (entry.output == null) {
                    unchanged.increment();
                }
                skipped.add(region.end() - region.start() - entry.replay.size());
                return new Candidate(pipeline, cache, key, hashHi, hashLo, input, guard, entry);
            }
            misses.increment();
            return new Candidate(pipeline, cache, key, hashHi, hashLo, input, guard, null);
        } catch (Throwable e) {
            if (e instanceof Error err && !(e instanceof LinkageError)) {
                throw err;
            }
            return recordBypassOnMiss ? bypass() : null;
        }
    }

    record DeobfHit(byte[] bytes, DeobfReplay replay) {}

    record PendingDeobf(
            int nodeIndex,
            String mappingFingerprint,
            long hashHi,
            long hashLo,
            int rawLength,
            byte[] output,
            boolean merged,
            String internalName,
            String superName,
            String[] interfaces) {}

    static DeobfHit tryRestoreDeobf(
            TransformChainCache.Pipeline pipeline, int nodeIndex, String name, String target, byte[] input)
            throws Throwable {
        PersistentByteCache cache = RuntimeDiskCaches.complete();
        if (cache == null || !cache.isReady() || input == null || name == null || target == null) {
            return null;
        }
        if (isExcludedGeneratedTarget(target) || !DeobfRuntimeHelper.canFastReplayDeobf()) {
            return null;
        }
        String mappingFingerprint = DeobfRuntimeHelper.mappingFingerprint();
        if (mappingFingerprint == null || mappingFingerprint.isEmpty()) {
            return null;
        }
        long hashHi = FastHash.hashHi(input);
        long hashLo = FastHash.hashLo(input);
        String key = buildDeobfKey(pipeline, nodeIndex, mappingFingerprint, name, target, hashHi, hashLo);
        byte[] data = cache.getShared(key);
        if (data == null) {
            return null;
        }
        Entry entry;
        try {
            entry = decode(data);
        } catch (IOException e) {
            return null;
        }
        if (entry.rawLength != input.length || !matchesHash(entry, hashHi, hashLo) || entry.deobf == null) {
            return null;
        }
        DeobfRuntimeHelper.replayCachedDeobf(
                entry.deobf.merged, entry.deobf.internalName, entry.deobf.superName, entry.deobf.interfaces);
        fastDeobfReplays.increment();
        hits.increment();
        if (entry.output == null) {
            unchanged.increment();
        }
        skipped.increment();
        return new DeobfHit(entry.output == null ? input : entry.output, entry.deobf);
    }

    static void storeDeobf(TransformChainCache.Pipeline pipeline, PendingDeobf pending, String name, String target) {
        PersistentByteCache cache = RuntimeDiskCaches.complete();
        if (cache == null || !cache.isReady() || pending == null) {
            return;
        }
        if (pending.output != null && generated(pending.output)) {
            return;
        }
        if (name == null || target == null || isExcludedGeneratedTarget(target)) {
            return;
        }
        if (pending.mappingFingerprint == null || pending.mappingFingerprint.isEmpty()) {
            return;
        }
        String key = buildDeobfKey(
                pipeline, pending.nodeIndex, pending.mappingFingerprint, name, target, pending.hashHi, pending.hashLo);
        var replay = new DeobfReplay(
                pending.merged,
                pending.internalName,
                pending.superName,
                pending.interfaces == null ? EMPTY_STRINGS : pending.interfaces);
        Entry saved =
                new Entry(null, pending.hashHi, pending.hashLo, pending.rawLength, pending.output, List.of(), replay);
        try {
            cache.putOwned(key, encode(saved));
            stores.increment();
        } catch (IOException e) {
            recordBypass();
        }
    }

    private static String buildDeobfKey(
            TransformChainCache.Pipeline pipeline,
            int nodeIndex,
            String mappingFingerprint,
            String name,
            String target,
            long hashHi,
            long hashLo) {
        StringBuilder sb = new StringBuilder(
                pipeline.signature().length() + mappingFingerprint.length() + name.length() + target.length() + 56);
        sb.append(pipeline.signature())
                .append("/@deobf/")
                .append(nodeIndex)
                .append("/m")
                .append(mappingFingerprint)
                .append('/')
                .append(FastHash.toHex128(hashHi, hashLo))
                .append('/');
        if (name.equals(target)) {
            sb.append(target);
        } else {
            sb.append(name).append('>').append(target);
        }
        return sb.toString();
    }

    private static boolean isExcludedGeneratedTarget(String target) {
        return target.startsWith("$wrapper.")
                || target.contains(".mixin.")
                || target.contains(".mixins.")
                || target.contains("$md$")
                || target.contains("$Anonymous$");
    }

    private static boolean matchesHash(Entry entry, long hashHi, long hashLo) {
        if (entry.rawHash == null) {
            return entry.rawHashHi == hashHi && entry.rawHashLo == hashLo;
        }
        return entry.rawHash.equals(FastHash.toHex128(hashHi, hashLo));
    }

    private static String buildKey(
            TransformChainCache.Pipeline pipeline,
            TransformChainCache.Region region,
            String name,
            String target,
            byte[] input,
            long hashHi,
            long hashLo,
            String context) {
        boolean partial = region.start() != 0 || region.end() != pipeline.nodes().length;
        StringBuilder sb = new StringBuilder(
                pipeline.signature().length() + target.length() + context.length() + (partial ? 56 : 8));
        sb.append(pipeline.signature()).append('/');
        if (partial) {
            // 实时节点的输出可随调用改变：未改写(raw)按实际输入分桶；已改写(new)去掉易变的每次启动哈希，
            // 由 Entry 内的 rawLength/rawHashHi/rawHashLo 严格校验，避免每次启动累积孤立键导致缓存无限增长。
            sb.append('@')
                    .append(region.start())
                    .append('-')
                    .append(region.end())
                    .append('/');
            if (region.start() != 0) {
                if (DeobfRuntimeHelper.upstreamRewritten(input)) {
                    sb.append("new/");
                } else {
                    sb.append("raw/").append(FastHash.toHex128(hashHi, hashLo)).append('/');
                }
            }
        }
        if (name.equals(target)) {
            sb.append(target);
        } else {
            sb.append(name).append('>').append(target);
        }
        sb.append(context);
        return sb.toString();
    }

    private static String contextKey(
            TransformChainCache.Pipeline pipeline,
            TransformChainCache.Region region,
            MixinCacheGuard.Guard guard,
            String name,
            String target)
            throws Throwable {
        String guardCtx = guard.context();
        int[] contextual = region.contextual();
        if (guardCtx.isEmpty() && contextual.length == 0) {
            return "";
        }

        // Fast path: check if any contextual node has non-empty rules; ~99% of classes have 0 matching rules
        // and share the exact same static context digest across tens of thousands of lookups.
        TransformSnapshotCache.RuleState[][] matchedRules = null;
        String[] contextValues = null;
        boolean hasContext = false;
        for (int idx = 0; idx < contextual.length; idx++) {
            int i = contextual[idx];
            var node = pipeline.nodes()[i];
            if (node.context() != null) {
                String current = node.context().read(pipeline.subjects()[i]);
                if (current == null) {
                    return null;
                }
                if (contextValues == null) {
                    contextValues = new String[contextual.length];
                }
                contextValues[idx] = current;
                hasContext = true;
            }
            if (node.rules() != null) {
                var rules = node.readRules(pipeline.subjects()[i], name, target);
                if (rules == null) {
                    return null;
                }
                if (rules.length > 0) {
                    if (matchedRules == null) {
                        matchedRules = new TransformSnapshotCache.RuleState[contextual.length][];
                    }
                    matchedRules[idx] = rules;
                }
            }
        }

        if (matchedRules == null) {
            if (guardCtx.isEmpty() && !hasContext) {
                return "";
            }
            String cacheKey = buildStaticContextKey(guardCtx, contextual, contextValues);
            String cached = region.staticContextCache().get(cacheKey);
            if (cached != null) {
                return cached;
            }
            String computed = hashStaticContext(guardCtx, contextual, contextValues);
            if (region.staticContextCache().size() < 64) {
                region.staticContextCache().putIfAbsent(cacheKey, computed);
            }
            return computed;
        }

        var contextBytes = new ByteArrayOutputStream(128);
        var out = new DataOutputStream(contextBytes);
        if (!guardCtx.isEmpty()) {
            out.writeUTF(guardCtx);
        }
        for (int idx = 0; idx < contextual.length; idx++) {
            int i = contextual[idx];
            if (contextValues != null && contextValues[idx] != null) {
                out.writeInt(i);
                out.writeUTF(contextValues[idx]);
            }
            if (matchedRules[idx] != null) {
                var rules = matchedRules[idx];
                out.writeInt(i);
                out.writeInt(rules.length);
                for (var rule : rules) {
                    PersistentTransformCache.writeRule(out, rule, false);
                }
            }
        }
        return contextBytes.size() == 0 ? "" : "/" + Sha256.of(contextBytes.toByteArray());
    }

    private static String buildStaticContextKey(String guardCtx, int[] contextual, String[] contextValues) {
        if (contextValues == null) {
            return guardCtx;
        }
        StringBuilder sb = new StringBuilder(guardCtx.length() + 48);
        sb.append(guardCtx);
        for (int idx = 0; idx < contextual.length; idx++) {
            if (contextValues[idx] != null) {
                sb.append('|').append(contextual[idx]).append('=').append(contextValues[idx]);
            }
        }
        return sb.toString();
    }

    private static String hashStaticContext(String guardCtx, int[] contextual, String[] contextValues)
            throws IOException {
        var contextBytes = new ByteArrayOutputStream(96);
        var out = new DataOutputStream(contextBytes);
        if (!guardCtx.isEmpty()) {
            out.writeUTF(guardCtx);
        }
        if (contextValues != null) {
            for (int idx = 0; idx < contextual.length; idx++) {
                if (contextValues[idx] != null) {
                    out.writeInt(contextual[idx]);
                    out.writeUTF(contextValues[idx]);
                }
            }
        }
        return contextBytes.size() == 0 ? "" : "/" + Sha256.of(contextBytes.toByteArray());
    }

    static final class Candidate {
        private final TransformChainCache.Pipeline pipeline;
        private final PersistentByteCache cache;
        private final String key;
        private final long hashHi;
        private final long hashLo;
        private String lazyHash;
        private final byte[] original;
        private final MixinCacheGuard.Guard guard;
        private final Entry entry;
        private final List<Checkpoint> checkpoints;
        private DeobfReplay deobfReplay;
        private boolean pure = true;
        private byte[] lastInput;
        private long lastFingerprint;
        private boolean lastValid;
        private byte[] pendingFoamFixInput;

        Candidate(
                TransformChainCache.Pipeline pipeline,
                PersistentByteCache cache,
                String key,
                long hashHi,
                long hashLo,
                byte[] input,
                MixinCacheGuard.Guard guard,
                Entry entry) {
            this.pipeline = pipeline;
            this.cache = cache;
            this.key = key;
            this.hashHi = hashHi;
            this.hashLo = hashLo;
            this.guard = guard;
            this.entry = entry;
            this.original = entry == null ? input.clone() : null;
            this.checkpoints = entry == null ? new ArrayList<>(2) : null;
        }

        // Retained for direct unit tests constructing Candidate with a String hash.
        Candidate(
                TransformChainCache.Pipeline pipeline,
                PersistentByteCache cache,
                String key,
                String hash,
                byte[] input,
                MixinCacheGuard.Guard guard,
                Entry entry) {
            this(pipeline, cache, key, 0L, 0L, input, guard, entry);
            this.lazyHash = hash;
        }

        boolean hit() {
            return entry != null;
        }

        String hash() {
            String h = lazyHash;
            if (h == null) {
                h = FastHash.toHex128(hashHi, hashLo);
                lazyHash = h;
            }
            return h;
        }

        byte[] original() {
            return original;
        }

        boolean unchanged() {
            return entry.output == null;
        }

        int replayCount() {
            return entry.replay.size();
        }

        byte[] restore(String name, String target, byte[] input) throws Throwable {
            return restore(name, target, input, null);
        }

        byte[] restore(String name, String target, byte[] input, TransformChainCache.DelegatedLock delegated)
                throws Throwable {
            if (entry.deobf != null) {
                DeobfRuntimeHelper.replayCachedDeobf(
                        entry.deobf.merged, entry.deobf.internalName, entry.deobf.superName, entry.deobf.interfaces);
                fastDeobfReplays.increment();
            }
            for (var checkpoint : entry.replay) {
                byte[] bytes = checkpoint.input == null ? input : checkpoint.input;
                TransformChainCache.replay(pipeline, checkpoint.node, name, target, bytes, delegated);
                replayed.increment();
            }
            // Decoded output can alias a checkpoint; replay isolates any potential writer.
            return entry.output == null ? input : entry.output;
        }

        void recordDeobf(boolean merged, String internalName, String superName, String[] interfaces) {
            if (internalName != null && !internalName.isEmpty()) {
                this.deobfReplay = new DeobfReplay(
                        merged, internalName, superName, interfaces == null ? EMPTY_STRINGS : interfaces);
            }
        }

        long before(int node, String name, String target, byte[] input) {
            if (!pure || input == null) {
                pure = false;
                return 0;
            }
            var metadata = pipeline.nodes()[node];
            if (metadata.replay()) {
                if (metadata.isFastDeobf() && DeobfRuntimeHelper.canFastReplayDeobf()) {
                    // Handled via lightweight DeobfTrace + DeobfReplay instead of full-bytecode replay.
                    return 0;
                }
                if (metadata.isVerifiedAt()) {
                    try {
                        var rules = metadata.readRules(pipeline.subjects()[node], name, target);
                        if (rules != null && rules.length == 0) {
                            // Zero AT rules for this class => AT.transform is a guaranteed no-op.
                            return 0;
                        }
                    } catch (Throwable ignored) {
                        // Fall through to conservative checkpoint capture.
                    }
                }
                if (metadata.isFoamFix() && !isBlockPosClass(name, target)) {
                    // Only skip FoamFix replay if it leaves this class completely unchanged; if it modifies
                    // the class, after() records the checkpoint conservatively.
                    pendingFoamFixInput = Arrays.equals(original, input) ? null : input.clone();
                    return FastHash.hashHi(input);
                }
                checkpoints.add(new Checkpoint(node, Arrays.equals(original, input) ? null : input.clone()));
                return 0;
            }
            return metadata.allowedChanges()
                    ? 0
                    : (lastValid && lastInput == input ? lastFingerprint : FastHash.hashHi(input));
        }

        void after(int node, long before, byte[] output) {
            if (!pure) {
                pendingFoamFixInput = null;
                return;
            }
            var metadata = pipeline.nodes()[node];
            if (metadata.replay()) {
                if (metadata.isFoamFix()) {
                    byte[] savedInput = pendingFoamFixInput;
                    pendingFoamFixInput = null;
                    if (before != 0 && (output == null || FastHash.hashHi(output) != before)) {
                        checkpoints.add(new Checkpoint(node, savedInput));
                    }
                }
                lastValid = false;
                return;
            }
            if (!metadata.allowedChanges()) {
                if (output == null) {
                    pure = false;
                    return;
                }
                long after = FastHash.hashHi(output);
                if (before != after) {
                    pure = false;
                }
                lastInput = output;
                lastFingerprint = after;
                lastValid = true;
            } else {
                lastValid = false;
            }
        }

        boolean store(byte[] output) {
            if (!pure || output == null || !guard.unchanged() || generated(output)) {
                nonPure.increment();
                return false;
            }
            byte[] storedOutput = Arrays.equals(original, output) ? null : output;
            Entry saved = new Entry(null, hashHi, hashLo, original.length, storedOutput, checkpoints, deobfReplay);
            try {
                cache.putOwned(key, encode(saved));
                stores.increment();
                return true;
            } catch (IOException e) {
                recordBypass();
                return false;
            }
        }
    }

    private static boolean isBlockPosClass(String name, String target) {
        return target.startsWith("net.minecraft.util.math.BlockPos") || name.equals("et") || name.startsWith("et$");
    }

    private static final byte[] MD = BytePatternMatcher.asciiBytes("$md$");
    private static final byte[] ANON = BytePatternMatcher.asciiBytes("$Anonymous$");

    private static boolean generated(byte[] bytes) {
        for (int i = 0; i <= bytes.length - MD.length; i++) {
            if (bytes[i] != '$') {
                continue;
            }
            byte[] pattern = bytes[i + 1] == 'm' ? MD : ANON;
            if (i + pattern.length <= bytes.length
                    && Arrays.equals(bytes, i, i + pattern.length, pattern, 0, pattern.length)) {
                return true;
            }
        }
        return false;
    }

    static byte[] encode(Entry entry) throws IOException {
        boolean v2Compat =
                entry.rawHash != null && entry.rawHashHi == 0L && entry.rawHashLo == 0L && entry.deobf == null;
        int estimated = 64 + (entry.output == null ? 0 : entry.output.length) + entry.replay.size() * 16;
        var bytes = new ByteArrayOutputStream(estimated);
        var out = new DataOutputStream(bytes);
        if (v2Compat) {
            out.writeInt(2);
            out.writeUTF(entry.rawHash);
        } else {
            out.writeInt(3);
            out.writeLong(entry.rawHashHi);
            out.writeLong(entry.rawHashLo);
        }
        out.writeInt(entry.rawLength);
        writeBytes(out, entry.output);
        out.writeInt(entry.replay.size());
        for (int i = 0; i < entry.replay.size(); i++) {
            var checkpoint = entry.replay.get(i);
            out.writeInt(checkpoint.node);
            if (checkpoint.input != null && Arrays.equals(checkpoint.input, entry.output)) {
                out.writeInt(-2);
            } else {
                int previous = -1;
                if (checkpoint.input != null) {
                    for (int j = 0; j < i; j++) {
                        if (Arrays.equals(checkpoint.input, entry.replay.get(j).input)) {
                            previous = j;
                            break;
                        }
                    }
                }
                if (previous >= 0) {
                    out.writeInt(-3 - previous);
                } else {
                    writeBytes(out, checkpoint.input);
                }
            }
        }
        if (!v2Compat) {
            if (entry.deobf == null || entry.deobf.internalName == null) {
                out.writeByte(0);
            } else {
                out.writeByte(entry.deobf.merged ? 2 : 1);
                writeUtf8(out, entry.deobf.internalName);
                writeUtf8(out, entry.deobf.superName);
                String[] ifaces = entry.deobf.interfaces;
                int len = ifaces == null ? 0 : ifaces.length;
                out.writeInt(len);
                for (int i = 0; i < len; i++) {
                    writeUtf8(out, ifaces[i]);
                }
            }
        }
        return bytes.toByteArray();
    }

    static Entry decode(byte[] bytes) throws IOException {
        if (bytes.length < 4) {
            throw new IOException("truncated complete cache");
        }
        int version = readInt(bytes, 0);
        if (version == 3) {
            return decodeV3(bytes);
        }
        if (version != 1 && version != 2) {
            throw new IOException("unsupported complete cache");
        }
        var in = new DataInputStream(new ByteArrayInputStream(bytes, 4, bytes.length - 4));
        String hash = in.readUTF();
        int length = in.readInt();
        byte[] output = readBytes(in);
        int n = in.readInt();
        if (n < 0 || n > 4096) {
            throw new IOException("invalid checkpoint count");
        }
        var replay = n == 0 ? List.<Checkpoint>of() : new ArrayList<Checkpoint>(n);
        for (int i = 0; i < n; i++) {
            int node = in.readInt();
            int size = in.readInt();
            byte[] input;
            if (version == 2 && size == -2) {
                if (output == null) {
                    throw new IOException("missing output checkpoint");
                }
                input = output;
            } else if (version == 2 && size < -2) {
                int previous = -3 - size;
                if (previous < 0 || previous >= replay.size() || replay.get(previous).input == null) {
                    throw new IOException("invalid checkpoint reference");
                }
                input = replay.get(previous).input;
            } else {
                input = readBytes(in, size);
            }
            replay.add(new Checkpoint(node, input));
        }
        if (in.available() != 0) {
            throw new IOException("trailing complete cache data");
        }
        return new Entry(hash, 0L, 0L, length, output, replay, null);
    }

    private static Entry decodeV3(byte[] b) throws IOException {
        int len = b.length;
        int pos = 4;
        if (pos + 28 > len) {
            throw new IOException("truncated v3 header");
        }
        long hashHi = readLong(b, pos);
        pos += 8;
        long hashLo = readLong(b, pos);
        pos += 8;
        int rawLength = readInt(b, pos);
        pos += 4;
        int outLen = readInt(b, pos);
        pos += 4;
        byte[] output;
        if (outLen == -1) {
            output = null;
        } else {
            if (outLen < 0 || pos + outLen > len) {
                throw new IOException("invalid v3 output length");
            }
            output = Arrays.copyOfRange(b, pos, pos + outLen);
            pos += outLen;
        }
        if (pos + 4 > len) {
            throw new IOException("truncated v3 replay count");
        }
        int n = readInt(b, pos);
        pos += 4;
        if (n < 0 || n > 4096) {
            throw new IOException("invalid v3 checkpoint count");
        }
        List<Checkpoint> replay = n == 0 ? List.of() : new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            if (pos + 8 > len) {
                throw new IOException("truncated v3 checkpoint");
            }
            int node = readInt(b, pos);
            pos += 4;
            int size = readInt(b, pos);
            pos += 4;
            byte[] input;
            if (size == -1) {
                input = null;
            } else if (size == -2) {
                if (output == null) {
                    throw new IOException("missing output checkpoint");
                }
                input = output;
            } else if (size < -2) {
                int previous = -3 - size;
                if (previous < 0 || previous >= replay.size() || replay.get(previous).input == null) {
                    throw new IOException("invalid checkpoint reference");
                }
                input = replay.get(previous).input;
            } else {
                if (pos + size > len) {
                    throw new IOException("invalid v3 checkpoint length");
                }
                input = Arrays.copyOfRange(b, pos, pos + size);
                pos += size;
            }
            replay.add(new Checkpoint(node, input));
        }
        if (pos >= len) {
            throw new IOException("truncated v3 deobf flag");
        }
        int deobfFlag = b[pos++] & 0xFF;
        DeobfReplay deobf = null;
        if (deobfFlag == 1 || deobfFlag == 2) {
            int[] cursor = {pos};
            String internalName = readUtf8(b, cursor);
            String superName = readUtf8(b, cursor);
            pos = cursor[0];
            if (pos + 4 > len) {
                throw new IOException("truncated v3 interfaces count");
            }
            int ifaceLen = readInt(b, pos);
            pos += 4;
            if (ifaceLen < 0 || ifaceLen > 4096) {
                throw new IOException("invalid v3 interfaces count");
            }
            String[] ifaces = ifaceLen == 0 ? EMPTY_STRINGS : new String[ifaceLen];
            cursor[0] = pos;
            for (int i = 0; i < ifaceLen; i++) {
                ifaces[i] = readUtf8(b, cursor);
            }
            pos = cursor[0];
            deobf = new DeobfReplay(deobfFlag == 2, internalName, superName, ifaces);
        } else if (deobfFlag != 0) {
            throw new IOException("invalid v3 deobf flag");
        }
        if (pos != len) {
            throw new IOException("trailing complete cache v3 data");
        }
        return new Entry(null, hashHi, hashLo, rawLength, output, replay, deobf);
    }

    private static void writeUtf8(DataOutputStream out, String value) throws IOException {
        if (value == null) {
            out.writeInt(-1);
        } else {
            byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
            out.writeInt(encoded.length);
            out.write(encoded);
        }
    }

    private static String readUtf8(byte[] b, int[] cursor) throws IOException {
        int pos = cursor[0];
        if (pos + 4 > b.length) {
            throw new IOException("truncated v3 string length");
        }
        int slen = readInt(b, pos);
        pos += 4;
        if (slen == -1) {
            cursor[0] = pos;
            return null;
        }
        if (slen < 0 || pos + slen > b.length) {
            throw new IOException("invalid v3 string length");
        }
        String s = new String(b, pos, slen, StandardCharsets.UTF_8);
        cursor[0] = pos + slen;
        return s;
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static long readLong(byte[] b, int off) {
        return ((long) readInt(b, off) << 32) | (readInt(b, off + 4) & 0xFFFFFFFFL);
    }

    private static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
        out.writeInt(bytes == null ? -1 : bytes.length);
        if (bytes != null) {
            out.write(bytes);
        }
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        return readBytes(in, in.readInt());
    }

    private static byte[] readBytes(DataInputStream in, int n) throws IOException {
        if (n == -1) {
            return null;
        }
        if (n < 0 || n > in.available()) {
            throw new IOException("invalid complete cache length");
        }
        byte[] result = new byte[n];
        in.readFully(result);
        return result;
    }

    public static void release() {
        MixinCacheGuard.release();
    }
}
