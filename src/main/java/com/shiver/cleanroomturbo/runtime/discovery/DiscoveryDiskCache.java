package com.shiver.cleanroomturbo.runtime.discovery;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.runtime.discovery.ModDiscoveryRuntimeHelper.EarlyScannedJar;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;

/** Only unsigned archives with content fingerprints are eligible for this format. */
final class DiscoveryDiskCache {
    static final String FILE_NAME = "early-discovery.cache";
    private static final int MAGIC = 0x43544431;
    private static final int VERSION = 2;

    record Entry(String archiveHash, String metaHash, EarlyScannedJar data) {}

    private DiscoveryDiskCache() {}

    static Map<String, Entry> load(Path file, String descriptors) {
        if (file == null || !Files.isRegularFile(file)) {
            return Map.of();
        }
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION || !descriptors.equals(in.readUTF())) {
                return Map.of();
            }
            Map<String, Entry> records = new HashMap<>();
            for (int i = count(in); i > 0; i--) {
                String path = in.readUTF();
                String archiveHash = in.readUTF();
                String metaHash = in.readUTF();
                Attributes attrs = null;
                if (in.readBoolean()) {
                    attrs = new Attributes();
                    for (int n = count(in); n > 0; n--) {
                        attrs.putValue(in.readUTF(), in.readUTF());
                    }
                }
                List<String> ids = new ArrayList<>();
                for (int n = count(in); n > 0; n--) {
                    ids.add(in.readUTF());
                }
                var data = new EarlyScannedJar(
                        attrs,
                        List.copyOf(ids),
                        in.readUTF(),
                        in.readBoolean(),
                        in.readBoolean(),
                        in.readBoolean(),
                        readNullable(in),
                        readNullable(in));
                records.put(path, new Entry(archiveHash, metaHash, data));
            }
            return records;
        } catch (IOException | IllegalArgumentException e) {
            TurboConfig.debugLog("Ignoring discovery cache " + file + ": " + e);
            return Map.of();
        }
    }

    static void save(Path file, String descriptors, Map<String, Entry> records) {
        try {
            Path parent = Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = Files.createTempFile(parent, FILE_NAME + ".", ".tmp");
            try {
                try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                    out.writeInt(MAGIC);
                    out.writeInt(VERSION);
                    out.writeUTF(descriptors);
                    out.writeInt(records.size());
                    for (var kv : records.entrySet()) {
                        Entry entry = kv.getValue();
                        EarlyScannedJar data = entry.data;
                        out.writeUTF(kv.getKey());
                        out.writeUTF(entry.archiveHash);
                        out.writeUTF(entry.metaHash);
                        out.writeBoolean(data.manifestAttrs != null);
                        if (data.manifestAttrs != null) {
                            out.writeInt(data.manifestAttrs.size());
                            for (var attr : data.manifestAttrs.entrySet()) {
                                out.writeUTF(attr.getKey().toString());
                                out.writeUTF((String) attr.getValue());
                            }
                        }
                        out.writeInt(data.modIds.size());
                        for (String id : data.modIds) {
                            out.writeUTF(id);
                        }
                        out.writeUTF(data.modType);
                        out.writeBoolean(data.hasMixins);
                        out.writeBoolean(data.forceLoadAsMod);
                        out.writeBoolean(data.containsFmlMod);
                        writeNullable(out, data.corePlugin);
                        writeNullable(out, data.tweakClass);
                    }
                }
                // If atomic replacement is unsupported, leave the previous complete cache alone.
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            TurboConfig.debugLog("Could not publish discovery cache " + file + ": " + e);
        }
    }

    private static int count(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > 100_000) {
            throw new IOException("Invalid discovery cache count: " + n);
        }
        return n;
    }

    private static String readNullable(DataInputStream in) throws IOException {
        return in.readBoolean() ? in.readUTF() : null;
    }

    private static void writeNullable(DataOutputStream out, String s) throws IOException {
        out.writeBoolean(s != null);
        if (s != null) {
            out.writeUTF(s);
        }
    }
}
