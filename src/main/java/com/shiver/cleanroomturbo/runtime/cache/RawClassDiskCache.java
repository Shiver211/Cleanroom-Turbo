package com.shiver.cleanroomturbo.runtime.cache;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

/** Cache raw input by physical archive content and actual entry, after normal source selection. */
public final class RawClassDiskCache {
    private static final long MAX_HASH_PENDING = 32L * 1024 * 1024;
    private final PersistentByteCache bytes;
    private final ArchiveFingerprints fingerprints;
    private final AtomicLong pendingBytes = new AtomicLong();

    RawClassDiskCache(PersistentByteCache bytes, ArchiveFingerprints fingerprints) {
        this.bytes = bytes;
        this.fingerprints = fingerprints;
    }

    Archive forArchive(Path archive) {
        return new Archive(fingerprints.hash(archive));
    }

    public final class Archive {
        private final CompletableFuture<String> hash;

        private Archive(CompletableFuture<String> hash) {
            this.hash = hash;
        }

        public byte[] get(String entry) {
            if (bytes.isClosed()) {
                return null;
            }
            String digest = hash.getNow(null);
            return digest == null ? null : bytes.get(digest + "/" + entry);
        }

        public void record(String entry, byte[] raw) {
            if (bytes.isClosed()) {
                return;
            }
            if (raw.length > 16 * 1024 * 1024) {
                return;
            }
            String ready = hash.getNow(null);
            if (ready != null && bytes.contains(ready + "/" + entry)) {
                return;
            }
            long retained = pendingBytes.addAndGet(raw.length);
            if (retained > MAX_HASH_PENDING) {
                pendingBytes.addAndGet(-raw.length);
                return;
            }
            byte[] owned = raw.clone(); // Transformers can modify Foundation's public array in place.
            hash.thenAccept(digest -> {
                try {
                    if (digest != null) {
                        String key = digest + "/" + entry;
                        if (!bytes.contains(key)) {
                            bytes.putOwned(key, owned);
                        }
                    }
                } finally {
                    pendingBytes.addAndGet(-owned.length);
                }
            });
        }
    }
}
