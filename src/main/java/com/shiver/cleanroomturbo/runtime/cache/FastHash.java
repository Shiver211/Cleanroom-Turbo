package com.shiver.cleanroomturbo.runtime.cache;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.zip.CRC32;
import java.util.zip.CRC32C;

/**
 * Fast, allocation-minimal 128-bit content fingerprint for hot-path bytecode cache verification.
 * Combines hardware-accelerated CRC32C, CRC32, and a 64-bit avalanche mixer (XXH64-inspired).
 */
public final class FastHash {
    private static final long P1 = 0x9E3779B185EBCA87L;
    private static final long P2 = 0xC2B2AE3D27D4EB4FL;
    private static final long P3 = 0x165667B19E3779F9L;
    private static final long P4 = 0x85EBCA77C2B2AE63L;
    private static final long P5 = 0x27D4EB2F165667C5L;
    private static final VarHandle LONG_LE = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT_LE = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private static final class Scratch {
        final CRC32 crc32 = new CRC32();
        final CRC32C crc32c = new CRC32C();
    }

    private FastHash() {}

    /**
     * Computes the high 64 bits: (CRC32 << 32) | CRC32C (hardware-accelerated via JVM intrinsics).
     */
    public static long hashHi(byte[] data) {
        Scratch s = SCRATCH.get();
        s.crc32.reset();
        s.crc32.update(data);
        s.crc32c.reset();
        s.crc32c.update(data);
        return (s.crc32.getValue() << 32) | (s.crc32c.getValue() & 0xFFFFFFFFL);
    }

    /**
     * Computes an independent 64-bit XXH64-style hash over the full byte array.
     */
    public static long hashLo(byte[] data) {
        int len = data.length;
        int i = 0;
        long h;
        if (len >= 32) {
            long v1 = P1 + P2;
            long v2 = P2;
            long v3 = 0L;
            long v4 = -P1;
            int limit = len - 32;
            while (i <= limit) {
                v1 = round(v1, getLongLE(data, i));
                v2 = round(v2, getLongLE(data, i + 8));
                v3 = round(v3, getLongLE(data, i + 16));
                v4 = round(v4, getLongLE(data, i + 24));
                i += 32;
            }
            h = Long.rotateLeft(v1, 1) + Long.rotateLeft(v2, 7)
                    + Long.rotateLeft(v3, 12) + Long.rotateLeft(v4, 18);
            h = mergeRound(h, v1);
            h = mergeRound(h, v2);
            h = mergeRound(h, v3);
            h = mergeRound(h, v4);
        } else {
            h = P5;
        }
        h += len;
        while (i + 8 <= len) {
            long k1 = round(0L, getLongLE(data, i));
            h ^= k1;
            h = Long.rotateLeft(h, 27) * P1 + P4;
            i += 8;
        }
        if (i + 4 <= len) {
            h ^= (getIntLE(data, i) & 0xFFFFFFFFL) * P1;
            h = Long.rotateLeft(h, 23) * P2 + P3;
            i += 4;
        }
        while (i < len) {
            h ^= (data[i] & 0xFFL) * P5;
            h = Long.rotateLeft(h, 11) * P1;
            i++;
        }
        h ^= h >>> 33;
        h *= P2;
        h ^= h >>> 29;
        h *= P3;
        h ^= h >>> 32;
        return h;
    }

    public static String toHex128(long hi, long lo) {
        char[] out = new char[32];
        writeHexLong(out, 0, hi);
        writeHexLong(out, 16, lo);
        return new String(out);
    }

    public static String hex128(byte[] data) {
        return toHex128(hashHi(data), hashLo(data));
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static void writeHexLong(char[] dst, int offset, long v) {
        for (int i = 15; i >= 0; i--) {
            dst[offset + i] = HEX[(int) (v & 0xFL)];
            v >>>= 4;
        }
    }

    private static long round(long acc, long input) {
        acc += input * P2;
        acc = Long.rotateLeft(acc, 31);
        acc *= P1;
        return acc;
    }

    private static long mergeRound(long acc, long val) {
        val = round(0L, val);
        acc ^= val;
        return acc * P1 + P4;
    }

    private static long getLongLE(byte[] b, int off) {
        return (long) LONG_LE.get(b, off);
    }

    private static int getIntLE(byte[] b, int off) {
        return (int) INT_LE.get(b, off);
    }
}
