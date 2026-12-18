package com.shiver.cleanroomturbo.runtime.transform;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;

/** 只读解析缓存，避免以旧格式打开文件时触发重建。 */
public final class CompleteCacheCodecBenchmark {
    public static void main(String[] args) throws Exception {
        Map<String, byte[]> latest = new HashMap<>();
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(Path.of(args[0]))))) {
            if (in.readInt() != 0x43544243) {
                throw new IOException("Invalid byte cache");
            }
            int version = in.readInt();
            if (version == 3) {
                in.skipNBytes(64);
            } else if (version == 2) {
                in.skipNBytes(32);
            } else if (version != 1) {
                throw new IOException("Unknown cache header: " + version);
            }
            while (in.available() > 0) {
                String key = in.readUTF();
                int size = in.readInt();
                int checksum = in.readInt();
                if (size < 0 || size > 16 * 1024 * 1024) {
                    throw new IOException("Invalid record length");
                }
                byte[] value = new byte[size];
                in.readFully(value);
                var crc = new CRC32();
                crc.update(key.getBytes(StandardCharsets.UTF_8));
                crc.update(value);
                if ((int) crc.getValue() != checksum) {
                    throw new IOException("Corrupt record");
                }
                latest.put(key, value);
            }
        }
        long original = 0;
        long compact = 0;
        long replayBytes = 0;
        long checkpoints = 0;
        var counts = new TreeMap<Integer, Integer>();
        for (byte[] value : latest.values()) {
            var entry = CompleteTransformCache.decode(value);
            original += value.length;
            compact += CompleteTransformCache.encode(entry).length;
            counts.merge(entry.replay().size(), 1, Integer::sum);
            for (var checkpoint : entry.replay()) {
                checkpoints++;
                replayBytes += checkpoint.input() == null ? entry.rawLength() : checkpoint.input().length;
            }
        }
        System.out.printf(
                "CODEC entries=%d originalBytes=%d compactBytes=%d checkpoints=%d replayBytes=%d counts=%s%n",
                latest.size(), original, compact, checkpoints, replayBytes, counts);
    }
}
