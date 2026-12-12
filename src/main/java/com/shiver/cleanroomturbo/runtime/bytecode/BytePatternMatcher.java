package com.shiver.cleanroomturbo.runtime.bytecode;

import java.nio.charset.StandardCharsets;

/**
 * Zero-allocation ASCII byte-array search utilities for bytecode pre-filtering.
 */
public final class BytePatternMatcher {

    private BytePatternMatcher() {
    }

    public static byte[] asciiBytes(String literal) {
        return literal.getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * Returns true if {@code haystack} contains the non-empty byte sequence {@code needle}.
     */
    public static boolean containsBytes(byte[] haystack, byte[] needle) {
        if (haystack == null) {
            return false;
        }
        return containsBytes(haystack, 0, haystack.length, needle);
    }

    /**
     * Returns true if {@code haystack[fromIndex..toIndex)} contains the non-empty byte sequence {@code needle}.
     */
    public static boolean containsBytes(byte[] haystack, int fromIndex, int toIndex, byte[] needle) {
        if (haystack == null || needle == null || needle.length == 0) {
            return false;
        }
        int start = Math.max(0, fromIndex);
        int end = Math.min(haystack.length, toIndex);
        int nLen = needle.length;
        if (end - start < nLen) {
            return false;
        }
        byte first = needle[0];
        int maxStart = end - nLen;
        for (int i = start; i <= maxStart; i++) {
            if (haystack[i] != first) {
                while (++i <= maxStart && haystack[i] != first) {
                    // scan forward to next candidate start byte
                }
            }
            if (i <= maxStart) {
                int j = 1;
                while (j < nLen && haystack[i + j] == needle[j]) {
                    j++;
                }
                if (j == nLen) {
                    return true;
                }
            }
        }
        return false;
    }
}
