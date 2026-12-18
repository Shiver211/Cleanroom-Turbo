package com.shiver.cleanroomturbo.runtime.cache;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.zip.CRC32;

/** Buffered append log: immutable values, bounded heap, positional reads after eviction. */
public final class PersistentByteCache implements AutoCloseable {
    private static final int MAGIC = 0x43544243;
    private static final byte[] STANDARD_HEADER =
            ByteBuffer.allocate(8).putInt(MAGIC).putInt(1).array();
    private static final int MAX_ENTRY = 16 * 1024 * 1024;
    private static final long MAX_PENDING = 32L * 1024 * 1024;

    private record Record(long offset, int length, int crc, int recordBytes) {}

    public record Stats(
            long memoryHits,
            long diskHits,
            long misses,
            long writes,
            long failures,
            int entries,
            long memoryBytes,
            long pendingBytes,
            long sequentialReads,
            long indexedPasses) {}

    private final Path file;
    private byte[] header = STANDARD_HEADER;
    private final long maxMemory;
    private final long maxDisk;
    private BufferedOutputStream appendBuffer;
    private final boolean memoryOnly;
    private final boolean preloadIndexed;
    private final ConcurrentHashMap<String, Set<String>> preloadKeys = new ConcurrentHashMap<>();
    private final ExecutorService worker;
    private final ConcurrentHashMap<String, Record> records = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, byte[]> directMemory;
    private final LinkedHashMap<String, byte[]> memory = new LinkedHashMap<>(256, .75f, true);
    private final LinkedHashMap<String, byte[]> pending = new LinkedHashMap<>();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final LongAdder memoryHits = new LongAdder();
    private final LongAdder diskHits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final LongAdder writes = new LongAdder();
    private final LongAdder failures = new LongAdder();
    private final LongAdder sequentialReads = new LongAdder();
    private final LongAdder indexedPasses = new LongAdder();
    private final AtomicLong directMemoryBytes = new AtomicLong();
    private long memoryBytes;
    private long pendingBytes;
    private volatile FileChannel channel;
    private FileChannel guard;
    private FileLock lock;
    private volatile boolean writable;
    private volatile boolean closed;
    private volatile boolean ready;

    PersistentByteCache(Path file, long maxMemory, long maxDisk) {
        this(file, maxMemory, maxDisk, false);
    }

    PersistentByteCache(Path file, long maxMemory, long maxDisk, boolean memoryOnly) {
        this(file, maxMemory, maxDisk, memoryOnly, false);
    }

    PersistentByteCache(Path file, long maxMemory, long maxDisk, boolean memoryOnly, boolean preloadIndexed) {
        this(file, maxMemory, maxDisk, memoryOnly, preloadIndexed, null);
    }

    static PersistentByteCache forTransformChain(
            Path file, long maxDisk, CompletableFuture<String> agentHash, CompletableFuture<String> environment) {
        var chainHeader = agentHash.thenCombine(environment, (agent, env) -> {
            if (agent == null || agent.length() != 64 || env == null || env.length() != 64) {
                return null;
            }
            var hex = HexFormat.of();
            return ByteBuffer.allocate(72)
                    .putInt(MAGIC)
                    .putInt(3)
                    .put(hex.parseHex(agent))
                    .put(hex.parseHex(env))
                    .array();
        });
        return new PersistentByteCache(file, 0, maxDisk, true, false, chainHeader);
    }

    private PersistentByteCache(
            Path file,
            long maxMemory,
            long maxDisk,
            boolean memoryOnly,
            boolean preloadIndexed,
            CompletableFuture<byte[]> chainHeader) {
        this.file = file.toAbsolutePath();
        this.maxMemory = memoryOnly ? maxDisk * 2 : maxMemory;
        this.maxDisk = maxDisk;
        this.memoryOnly = memoryOnly;
        this.preloadIndexed = preloadIndexed;
        this.directMemory = memoryOnly ? new ConcurrentHashMap<>(4096) : null;
        worker = Executors.newSingleThreadExecutor(r -> {
            var t = new Thread(r, "CleanroomTurbo-" + file.getFileName());
            t.setDaemon(true);
            return t;
        });
        worker.execute(() -> load(chainHeader));
    }

    private void load(CompletableFuture<byte[]> chainHeader) {
        try {
            if (chainHeader != null) {
                byte[] expected = chainHeader.join();
                if (expected == null) {
                    return;
                }
                header = expected;
            }
            Files.createDirectories(file.getParent());
            guard = FileChannel.open(
                    file.resolveSibling(file.getFileName() + ".lock"),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE);
            lock = guard.tryLock();
            if (lock == null) {
                return;
            } // Another JVM owns this cache; normal loading remains available.
            channel = FileChannel.open(
                    file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            writable = true;
            if (channel.size() < header.length) {
                resetFile();
                return;
            }
            long validEnd = header.length;
            sequentialReads.increment();
            try (var counter =
                            new CountingInputStream(new BufferedInputStream(Files.newInputStream(file), 1024 * 1024));
                    var in = new DataInputStream(counter)) {
                if (!Arrays.equals(in.readNBytes(header.length), header)) {
                    resetFile();
                    return;
                }
                // Only this worker can append, and load runs before the first drain.
                long end = channel.size();
                while (counter.count < end) {
                    long start = counter.count;
                    String key = in.readUTF();
                    int length = in.readInt();
                    int checksum = in.readInt();
                    if (length < 0 || length > MAX_ENTRY) {
                        throw new IOException("Invalid bytecode length");
                    }
                    long offset = counter.count;
                    if (length > end - offset) {
                        throw new EOFException();
                    }
                    byte[] data = new byte[length];
                    in.readFully(data);
                    if (crc(key, data) != checksum) {
                        throw new IOException("Corrupt record");
                    }
                    records.put(key, new Record(offset, length, checksum, Math.toIntExact(counter.count - start)));
                    synchronized (pending) {
                        if (!pending.containsKey(key)) {
                            remember(key, data);
                        }
                    }
                    validEnd = counter.count;
                }
            } catch (IOException e) {
                failures.increment();
                TurboConfig.debugLog("Discarding incomplete cache tail " + file + ": " + e);
            }
            channel.truncate(validEnd);
        } catch (IOException | RuntimeException e) {
            writable = false;
            failures.increment();
            TurboConfig.debugLog("Bytecode cache unavailable " + file + ": " + e);
        } finally {
            ready = writable;
        }
    }

    public boolean isReady() {
        return ready && !closed;
    }

    private void resetFile() throws IOException {
        channel.truncate(0);
        channel.position(0);
        ByteBuffer buffer = ByteBuffer.wrap(header);
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    public byte[] get(String key) {
        byte[] value = lookup(key, true);
        return value == null ? null : value.clone();
    }

    public byte[] getForScan(String key) {
        return lookup(key, false);
    }

    private byte[] lookup(String key, boolean promote) {
        if (directMemory != null) {
            byte[] value = directMemory.get(key);
            if (value != null) {
                memoryHits.increment();
                return value;
            }
            misses.increment();
            return null;
        }
        synchronized (memory) {
            byte[] value = memory.get(key);
            if (value != null) {
                memoryHits.increment();
                return value;
            }
        }
        Record record = records.get(key);
        FileChannel source = channel;
        if (!memoryOnly && record != null && source != null && source.isOpen()) {
            try {
                byte[] value = read(source, key, record);
                if (promote) {
                    remember(key, value);
                }
                diskHits.increment();
                return value;
            } catch (IOException e) {
                records.remove(key, record);
                failures.increment();
                TurboConfig.debugLog("Ignoring bad bytecode cache entry " + key + ": " + e);
            }
        }
        misses.increment();
        return null;
    }

    public byte[] getShared(String key) {
        if (directMemory != null) {
            byte[] value = directMemory.get(key);
            if (value != null) {
                memoryHits.increment();
            } else {
                misses.increment();
            }
            return value;
        }
        synchronized (memory) {
            byte[] value = memory.get(key);
            if (value != null) {
                memoryHits.increment();
            } else {
                misses.increment();
            }
            return value;
        }
    }

    public void visitArchives(Set<String> archives, Predicate<String> selected, BiConsumer<String, byte[]> consumer)
            throws IOException {
        if (!preloadIndexed) {
            visit(
                    key -> archives.contains(key.substring(0, Math.min(64, key.length()))) && selected.test(key),
                    consumer);
            return;
        }
        indexedPasses.increment();
        var missing = new ArrayList<Map.Entry<String, Record>>();
        for (String archive : archives) {
            Set<String> keys = preloadKeys.get(archive);
            if (keys == null) {
                continue;
            }
            for (String key : keys) {
                if (!selected.test(key)) {
                    continue;
                }
                byte[] value;
                synchronized (memory) {
                    value = memory.get(key);
                }
                if (value != null) {
                    consumer.accept(key, value.clone());
                } else {
                    Record record = records.get(key);
                    if (record != null) {
                        missing.add(Map.entry(key, record));
                    }
                }
            }
        }
        if (missing.isEmpty()) {
            return;
        }
        if (missing.size() < 64) {
            for (var entry : missing) {
                consumer.accept(entry.getKey(), read(channel, entry.getKey(), entry.getValue()));
            }
        } else {
            missing.sort(Comparator.comparingLong(entry -> entry.getValue().offset));
            sequentialReads.increment();
            try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 256 * 1024))) {
                long position = 0;
                for (var entry : missing) {
                    Record record = entry.getValue();
                    in.skipNBytes(record.offset - position);
                    byte[] data = new byte[record.length];
                    in.readFully(data);
                    if (crc(entry.getKey(), data) != record.crc) {
                        throw new IOException("Invalid preload record");
                    }
                    consumer.accept(entry.getKey(), data);
                    position = record.offset + record.length;
                }
            }
        }
        diskHits.add(missing.size());
    }

    // The loader has a detached copy. Later consumers can still read the immutable disk record.
    public void evictPublished(String key) {
        if (!preloadIndexed || !records.containsKey(key)) {
            return;
        }
        synchronized (memory) {
            byte[] removed = memory.remove(key);
            if (removed != null) {
                memoryBytes -= removed.length;
            }
        }
    }

    boolean contains(String key) {
        if (records.containsKey(key)) {
            return true;
        }
        synchronized (pending) {
            return pending.containsKey(key);
        }
    }

    boolean isClosed() {
        return closed;
    }

    void visit(Predicate<String> selected, BiConsumer<String, byte[]> consumer) throws IOException {
        var snapshot = new HashMap<>(records);
        long end = snapshot.values().stream()
                .mapToLong(r -> r.offset + r.length)
                .max()
                .orElse(header.length);
        if (end <= header.length) {
            return;
        }
        sequentialReads.increment();
        try (var counter = new CountingInputStream(new BufferedInputStream(Files.newInputStream(file), 1024 * 1024));
                var in = new DataInputStream(counter)) {
            if (!Arrays.equals(in.readNBytes(header.length), header)) {
                return;
            }
            while (counter.count < end) {
                String key = in.readUTF();
                int length = in.readInt();
                int checksum = in.readInt();
                if (length < 0 || length > MAX_ENTRY || counter.count + length > end) {
                    return;
                }
                Record latest = snapshot.get(key);
                if (latest != null && latest.offset == counter.count && selected.test(key)) {
                    byte[] data = in.readNBytes(length);
                    if (data.length != length || crc(key, data) != checksum) {
                        throw new IOException("Invalid preload record");
                    }
                    consumer.accept(key, data);
                } else {
                    in.skipNBytes(length);
                    counter.count += length;
                }
            }
        }
    }

    void put(String key, byte[] value) {
        putOwned(key, value.clone());
    }

    /** The caller transfers an immutable array; none of the cache's arrays escape through get(). */
    public void putOwned(String key, byte[] value) {
        if (closed || value.length > MAX_ENTRY) {
            return;
        }
        synchronized (pending) {
            byte[] previous = pending.get(key);
            if (previous != null && Arrays.equals(previous, value)) {
                return;
            }
            long next = pendingBytes + value.length - (previous == null ? 0 : previous.length);
            if (next > MAX_PENDING) {
                return;
            }
            pendingBytes = next;
            pending.put(key, value);
            remember(key, value);
        }
        schedule();
    }

    private void remember(String key, byte[] value) {
        if (value.length > maxMemory) {
            return;
        }
        if (directMemory != null) {
            if (directMemoryBytes.get() + value.length <= maxMemory || directMemory.containsKey(key)) {
                byte[] previous = directMemory.put(key, value);
                directMemoryBytes.addAndGet(value.length - (previous == null ? 0 : previous.length));
            }
            return;
        }
        synchronized (memory) {
            byte[] previous = memory.put(key, value);
            if (preloadIndexed && key.length() > 64 && key.charAt(64) == '/') {
                preloadKeys
                        .computeIfAbsent(key.substring(0, 64), ignored -> ConcurrentHashMap.newKeySet())
                        .add(key);
            }
            memoryBytes += value.length - (previous == null ? 0 : previous.length);
            var oldest = memory.values().iterator();
            while (memoryBytes > maxMemory) {
                memoryBytes -= oldest.next().length;
                oldest.remove();
            }
        }
    }

    private void schedule() {
        if (!closed && scheduled.compareAndSet(false, true)) {
            worker.execute(this::drain);
        }
    }

    private void drain() {
        try {
            while (true) {
                Map<String, byte[]> batch;
                synchronized (pending) {
                    if (pending.isEmpty()) {
                        break;
                    }
                    batch = new LinkedHashMap<>(pending);
                    pending.clear();
                }
                try {
                    if (!writable || channel.size() >= maxDisk * 2) {
                        continue;
                    }
                    long position = channel.size();
                    channel.position(position);
                    Map<String, Record> appended = new LinkedHashMap<>();
                    if (appendBuffer == null) {
                        appendBuffer = new BufferedOutputStream(Channels.newOutputStream(channel), 1024 * 1024);
                    }
                    var out = appendBuffer;
                    for (var entry : batch.entrySet()) {
                        byte[] data = entry.getValue();
                        int checksum = crc(entry.getKey(), data);
                        byte[] header = recordHeader(entry.getKey(), data.length, checksum);
                        if (position + header.length + data.length > maxDisk * 2) {
                            continue;
                        }
                        out.write(header);
                        out.write(data);
                        appended.put(
                                entry.getKey(),
                                new Record(
                                        position + header.length, data.length, checksum, header.length + data.length));
                        position += header.length + data.length;
                    }
                    out.flush(); // Publish offsets only after the buffered bytes are readable.
                    records.putAll(appended);
                    writes.add(appended.size());
                } catch (IOException e) {
                    writable = false;
                    failures.increment();
                    TurboConfig.debugLog("Could not append bytecode cache " + file + ": " + e);
                } finally {
                    synchronized (pending) {
                        for (byte[] value : batch.values()) {
                            pendingBytes -= value.length;
                        }
                    }
                }
            }
        } finally {
            scheduled.set(false);
            synchronized (pending) {
                if (!pending.isEmpty()) {
                    schedule();
                }
            }
        }
    }

    public void awaitReady() throws Exception {
        worker.submit(() -> {}).get(30, TimeUnit.SECONDS);
    }

    void flush() throws Exception {
        worker.submit(() -> {
                    drain();
                    if (writable) {
                        channel.force(false);
                    }
                    return null;
                })
                .get(30, TimeUnit.SECONDS);
    }

    public Stats stats() {
        synchronized (pending) {
            if (directMemory != null) {
                return new Stats(
                        memoryHits.sum(),
                        diskHits.sum(),
                        misses.sum(),
                        writes.sum(),
                        failures.sum(),
                        records.size(),
                        directMemoryBytes.get(),
                        pendingBytes,
                        sequentialReads.sum(),
                        indexedPasses.sum());
            }
            synchronized (memory) {
                return new Stats(
                        memoryHits.sum(),
                        diskHits.sum(),
                        misses.sum(),
                        writes.sum(),
                        failures.sum(),
                        records.size(),
                        memoryBytes,
                        pendingBytes,
                        sequentialReads.sum(),
                        indexedPasses.sum());
            }
        }
    }

    public void clearResidentBytes() {
        if (directMemory != null) {
            directMemory.clear();
            directMemoryBytes.set(0);
            return;
        }
        synchronized (memory) {
            memory.clear();
            memoryBytes = 0;
        }
    }

    void releaseMemory() {
        clearResidentBytes();
        records.clear();
        preloadKeys.clear();
    }

    /** Keep the latest complete records and atomically replace an oversized/duplicated log. */
    private void compact() throws IOException {
        if (!writable) {
            return;
        }
        long liveBytes =
                records.values().stream().mapToLong(Record::recordBytes).sum() + header.length;
        if (channel.size() <= maxDisk && channel.size() <= Math.max(1024 * 1024, liveBytes * 3 / 2)) {
            return;
        }
        var selected = new ArrayList<>(records.entrySet());
        selected.sort(Comparator.comparingLong((Map.Entry<String, Record> e) -> e.getValue().offset)
                .reversed());
        long retained = header.length;
        var keep = new ArrayList<Map.Entry<String, Record>>();
        for (var entry : selected) {
            if (retained + entry.getValue().recordBytes > maxDisk) {
                continue;
            }
            retained += entry.getValue().recordBytes;
            keep.add(entry);
        }
        keep.sort(Comparator.comparingLong(e -> e.getValue().offset));
        Path temp = Files.createTempFile(file.getParent(), file.getFileName() + ".", ".tmp");
        try {
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp), 1024 * 1024))) {
                out.write(header);
                for (var entry : keep) {
                    byte[] value = read(channel, entry.getKey(), entry.getValue());
                    out.write(recordHeader(entry.getKey(), value.length, crc(entry.getKey(), value)));
                    out.write(value);
                }
            }
            channel.close();
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            flush();
            worker.submit(() -> {
                        compact();
                        return null;
                    })
                    .get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            failures.increment();
            TurboConfig.debugLog("Could not finish bytecode cache " + file + ": " + e);
        } finally {
            worker.shutdown();
            appendBuffer = null;
            try {
                if (channel != null) {
                    channel.close();
                }
                if (lock != null) {
                    lock.release();
                }
                if (guard != null) {
                    guard.close();
                }
            } catch (IOException e) {
                TurboConfig.debugLog("Could not close bytecode cache: " + e);
            }
        }
    }

    private static byte[] read(FileChannel source, String key, Record record) throws IOException {
        byte[] value = new byte[record.length];
        ByteBuffer buffer = ByteBuffer.wrap(value);
        while (buffer.hasRemaining()) {
            int n = source.read(buffer, record.offset + buffer.position());
            if (n < 0) {
                throw new EOFException();
            }
        }
        if (crc(key, value) != record.crc) {
            throw new IOException("Bytecode CRC mismatch");
        }
        return value;
    }

    private static byte[] recordHeader(String key, int length, int checksum) throws IOException {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeUTF(key);
        out.writeInt(length);
        out.writeInt(checksum);
        return bytes.toByteArray();
    }

    private static int crc(String key, byte[] value) {
        var crc = new CRC32();
        crc.update(key.getBytes(StandardCharsets.UTF_8));
        crc.update(value);
        return (int) crc.getValue();
    }

    private static final class CountingInputStream extends FilterInputStream {
        long count;

        CountingInputStream(InputStream source) {
            super(source);
        }

        @Override
        public int read() throws IOException {
            int n = in.read();
            if (n >= 0) {
                count++;
            }
            return n;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n > 0) {
                count += n;
            }
            return n;
        }
    }
}
