package com.shiver.cleanroomturbo.runtime.transform;

import java.lang.ref.SoftReference;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Objects;

/** Per-transformer LRU bounded by both entry count and retained input/output bytes. */
public final class TransformSnapshotCache {
    private static final long MAX_SINGLE_ENTRY_BYTES = 4L * 1024 * 1024;
    public static final RuleState[] NO_RULES = {};

    public static RuleState[] stringRules(String[] values) {
        var rules = new RuleState[values.length];
        for (int i = 0; i < values.length; i++) {
            rules[i] = new RuleState(values[i], "", 0, false, false, false, 0, 0);
        }
        return rules;
    }

    public static RuleState[] stringRules(Collection<String> values) {
        return stringRules(values.toArray(String[]::new));
    }

    /** Stock AT writes oldAccess/newAccess as it applies each rule. A hit must leave those fields correct too. */
    public record RuleState(
            String name,
            String desc,
            int targetAccess,
            boolean changeFinal,
            boolean markFinal,
            boolean modifyClassVisibility,
            int oldAccess,
            int newAccess) {
        boolean sameInputs(RuleState other) {
            return targetAccess == other.targetAccess
                    && changeFinal == other.changeFinal
                    && markFinal == other.markFinal
                    && modifyClassVisibility == other.modifyClassVisibility
                    && Objects.equals(name, other.name)
                    && Objects.equals(desc, other.desc);
        }
    }

    private record Entry(byte[] input, byte[] output, RuleState[] before, RuleState[] after) {}

    private static final class SoftEntry extends SoftReference<Entry> {
        final long bytes;

        SoftEntry(Entry entry) {
            super(entry);
            bytes = (long) entry.input.length + entry.output.length;
        }
    }

    private final int maxEntries;
    private final long maxBytes;
    private final LinkedHashMap<String, SoftEntry> entries = new LinkedHashMap<>(64, 0.75f, true);
    private long trackedBytes;

    public TransformSnapshotCache() {
        this(1024, 24L * 1024 * 1024);
    }

    TransformSnapshotCache(int maxEntries, long maxBytes) {
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
    }

    public static byte[] lookup(TransformSnapshotCache cache, String target, byte[] input, RuleState[] rules) {
        return cache == null ? null : cache.get(target, input, rules);
    }

    public static byte[] lookup(
            TransformSnapshotCache cache,
            Object transformer,
            String implementation,
            String target,
            byte[] input,
            RuleState[] rules) {
        byte[] output = lookup(cache, target, input, rules);
        return output != null
                ? output
                : PersistentTransformCache.lookup(transformer, implementation, target, input, rules);
    }

    /** The patched ClassReader consumed detachedInput; no-op returns and exceptions never reach this call. */
    public static TransformSnapshotCache store(
            TransformSnapshotCache cache,
            String target,
            byte[] detachedInput,
            byte[] output,
            RuleState[] before,
            RuleState[] after) {
        if ((long) detachedInput.length + output.length > MAX_SINGLE_ENTRY_BYTES || before.length != after.length) {
            return cache;
        }
        for (int i = 0; i < before.length; i++) {
            if (!before[i].sameInputs(after[i])) {
                return cache;
            }
        }
        if (cache == null) {
            cache = new TransformSnapshotCache();
        }
        cache.put(target, detachedInput, output, before, after);
        return cache;
    }

    public static TransformSnapshotCache store(
            TransformSnapshotCache cache,
            Object transformer,
            String implementation,
            String target,
            byte[] input,
            byte[] output,
            RuleState[] before,
            RuleState[] after) {
        TransformSnapshotCache next = store(cache, target, input, output, before, after);
        PersistentTransformCache.store(transformer, implementation, target, input, output, before, after);
        return next;
    }

    private synchronized byte[] get(String target, byte[] input, RuleState[] rules) {
        var ref = entries.get(target);
        if (ref == null) {
            return null;
        }
        Entry entry = ref.get();
        if (entry == null) {
            entries.remove(target);
            trackedBytes -= ref.bytes;
            return null;
        }
        if ((!Arrays.equals(entry.before, rules) && !Arrays.equals(entry.after, rules))
                || !Arrays.equals(entry.input, input)) {
            return null;
        }
        System.arraycopy(entry.after, 0, rules, 0, entry.after.length);
        return entry.output.clone();
    }

    private synchronized void put(
            String target, byte[] detachedInput, byte[] output, RuleState[] before, RuleState[] after) {
        if ((long) detachedInput.length + output.length > maxBytes) {
            return;
        }
        var next = new SoftEntry(new Entry(detachedInput, output.clone(), before.clone(), after.clone()));
        var previous = entries.put(target, next);
        trackedBytes += next.bytes - (previous == null ? 0 : previous.bytes);
        if (entries.size() <= maxEntries && trackedBytes <= maxBytes) {
            return;
        }
        var oldest = entries.values().iterator();
        while (entries.size() > maxEntries || trackedBytes > maxBytes) {
            trackedBytes -= oldest.next().bytes;
            oldest.remove();
        }
    }
}
