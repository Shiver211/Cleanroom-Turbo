package com.shiver.cleanroomturbo.runtime;

import java.util.Arrays;

/** A single successful pure transformation. Owned by the actual transformer, never by the chain. */
public final class TransformSnapshot {
    private final String target;
    private final byte[] input, output;

    /** The injected method computes on a private input copy and transfers ownership here. */
    public TransformSnapshot(String target, byte[] detachedInput, byte[] output) {
        this.target = target;
        this.input = detachedInput;
        this.output = output.clone();
    }

    public static byte[] lookup(TransformSnapshot last, String target, byte[] input) {
        return last != null && last.target.equals(target) && Arrays.equals(last.input, input)
                ? last.output.clone() : null;
    }

    public static byte[] detach(byte[] input) { return input == null ? null : input.clone(); }
}
