package com.shiver.cleanroomturbo.runtime;

import java.lang.ref.SoftReference;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Objects;

/** Per-transformer LRU bounded by both entry count and retained input/output bytes. */
public final class TransformSnapshotCache {
    private static final long MAX_SINGLE_ENTRY_BYTES = 4L * 1024 * 1024;
    public static final RuleState[] NO_RULES = {};

    /** Stock AT writes oldAccess/newAccess as it applies each rule. A hit must leave those fields correct too. */
    public record RuleState(String name, String desc, int targetAccess, boolean changeFinal, boolean markFinal,
                            boolean modifyClassVisibility, int oldAccess, int newAccess) {
        private boolean sameInputs(RuleState other) {
            return targetAccess == other.targetAccess && changeFinal == other.changeFinal && markFinal == other.markFinal
                    && modifyClassVisibility == other.modifyClassVisibility && Objects.equals(name, other.name)
                    && Objects.equals(desc, other.desc);
        }
    }

    private record Entry(byte[] input, byte[] output, RuleState[] rules) {}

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

    public TransformSnapshotCache() { this(1024, 24L * 1024 * 1024); }

    TransformSnapshotCache(int maxEntries, long maxBytes) {
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
    }

    public static byte[] lookup(TransformSnapshotCache cache, String target, byte[] input, RuleState[] rules) {
        return cache == null ? null : cache.get(target, input, rules);
    }

    /** The patched ClassReader consumed detachedInput; no-op returns and exceptions never reach this call. */
    public static TransformSnapshotCache store(TransformSnapshotCache cache, String target, byte[] detachedInput,
                                              byte[] output, RuleState[] before, RuleState[] after) {
        if ((long) detachedInput.length + output.length > MAX_SINGLE_ENTRY_BYTES || before.length != after.length) return cache;
        for (int i = 0; i < before.length; i++) {
            if (!before[i].sameInputs(after[i])) return cache;
        }
        if (cache == null) cache = new TransformSnapshotCache();
        cache.put(target, detachedInput, output, after);
        return cache;
    }

    private synchronized byte[] get(String target, byte[] input, RuleState[] rules) {
        var ref = entries.get(target);
        if (ref == null) return null;
        Entry entry = ref.get();
        if (entry == null) {
            entries.remove(target);
            trackedBytes -= ref.bytes;
            return null;
        }
        return Arrays.equals(entry.rules, rules) && Arrays.equals(entry.input, input) ? entry.output.clone() : null;
    }

    private synchronized void put(String target, byte[] detachedInput, byte[] output, RuleState[] rules) {
        if ((long) detachedInput.length + output.length > maxBytes) return;
        var next = new SoftEntry(new Entry(detachedInput, output.clone(), rules));
        var previous = entries.put(target, next);
        trackedBytes += next.bytes - (previous == null ? 0 : previous.bytes);
        if (entries.size() <= maxEntries && trackedBytes <= maxBytes) return;
        var oldest = entries.values().iterator();
        while (entries.size() > maxEntries || trackedBytes > maxBytes) {
            trackedBytes -= oldest.next().bytes;
            oldest.remove();
        }
    }
}
