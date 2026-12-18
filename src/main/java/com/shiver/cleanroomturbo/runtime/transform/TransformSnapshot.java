package com.shiver.cleanroomturbo.runtime.transform;

import java.util.Arrays;

/** A single successful pure transformation. Owned by the actual transformer, never by the chain. */
public final class TransformSnapshot {
    private final String target;
    private final byte[] input;
    private final byte[] output;

    /** The injected method computes on a private input copy and transfers ownership here. */
    public TransformSnapshot(String target, byte[] detachedInput, byte[] output) {
        this.target = target;
        this.input = detachedInput;
        this.output = output.clone();
    }

    public static byte[] lookup(TransformSnapshot last, String target, byte[] input) {
        return last != null && last.target.equals(target) && Arrays.equals(last.input, input)
                ? last.output.clone()
                : null;
    }

    public static byte[] lookup(
            TransformSnapshot last, Object transformer, String implementation, String target, byte[] input) {
        byte[] output = lookup(last, target, input);
        return output != null
                ? output
                : PersistentTransformCache.lookup(
                        transformer, implementation, target, input, TransformSnapshotCache.NO_RULES);
    }

    public static TransformSnapshot store(
            Object transformer, String implementation, String target, byte[] input, byte[] output) {
        PersistentTransformCache.store(
                transformer,
                implementation,
                target,
                input,
                output,
                TransformSnapshotCache.NO_RULES,
                TransformSnapshotCache.NO_RULES);
        return new TransformSnapshot(target, input, output);
    }

    public static byte[] detach(byte[] input) {
        return input == null ? null : input.clone();
    }
}
