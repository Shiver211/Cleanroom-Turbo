package com.shiver.cleanroomturbo.runtime.transform;

import java.util.concurrent.atomic.LongAdder;

public final class PersistentBooleanCache {
    private static final LongAdder hits = new LongAdder();
    private static final LongAdder misses = new LongAdder();

    public record Stats(long hits, long misses) {}

    private PersistentBooleanCache() {}

    public static int lookup(Object owner, String implementation, byte[] input) {
        byte[] result = PersistentTransformCache.lookup(
                owner, implementation, "@analysis/constant-pool", input, TransformSnapshotCache.NO_RULES, false);
        if (result != null && result.length == 1 && result[0] >= 0 && result[0] <= 1) {
            hits.increment();
            return result[0];
        }
        misses.increment();
        return -1;
    }

    public static void store(Object owner, String implementation, byte[] input, boolean result) {
        PersistentTransformCache.store(
                owner,
                implementation,
                "@analysis/constant-pool",
                input,
                new byte[] {(byte) (result ? 1 : 0)},
                TransformSnapshotCache.NO_RULES,
                TransformSnapshotCache.NO_RULES,
                false);
    }

    public static Stats stats() {
        return new Stats(hits.sum(), misses.sum());
    }
}
