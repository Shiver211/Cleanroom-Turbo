package com.shiver.cleanroomturbo.runtime;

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
        if (haystack == null || needle == null || needle.length == 0 || haystack.length < needle.length) {
            return false;
        }
        byte first = needle[0];
        int nLen = needle.length;
        int maxStart = haystack.length - nLen;
        for (int i = 0; i <= maxStart; i++) {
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
