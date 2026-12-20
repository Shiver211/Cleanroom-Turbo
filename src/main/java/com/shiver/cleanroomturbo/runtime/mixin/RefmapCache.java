package com.shiver.cleanroomturbo.runtime.mixin;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import java.io.Serializable;
import java.lang.ref.WeakReference;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Deduplicates and compacts CleanMix {@code ReferenceMapper} JSON payloads across multiple
 * {@code MixinConfig} instances sharing the same refmap resource within the same classloader.
 *
 * <p>Each {@code ReferenceMapper} keeps its own lightweight shell instance (so {@code context}
 * remains isolated per config), while sharing compacted, order-preserving, null-safe, serializable
 * backing maps. If {@code addMapping} is ever invoked, copy-on-write restores mutable
 * {@link LinkedHashMap}s on that shell without affecting any sibling config.
 */
public final class RefmapCache {

    private static final CopyOnWriteArrayList<WeakReference<ConcurrentHashMap<String, CachedRefmap>>> LIVE_BUCKETS =
            new CopyOnWriteArrayList<>();

    private static final ClassValue<ConcurrentHashMap<String, CachedRefmap>> SCOPED_CACHE = new ClassValue<>() {
        @Override
        protected ConcurrentHashMap<String, CachedRefmap> computeValue(Class<?> type) {
            ConcurrentHashMap<String, CachedRefmap> bucket = new ConcurrentHashMap<>(32);
            LIVE_BUCKETS.removeIf(ref -> ref.get() == null);
            LIVE_BUCKETS.add(new WeakReference<>(bucket));
            return bucket;
        }
    };

    private static final CompactMap<String, String> EMPTY_LEAF = new CompactMap<>(new Object[0], false, null);
    private static final CompactMap<String, Map<String, String>> EMPTY_MAPPINGS =
            new CompactMap<>(new Object[0], false, null);
    private static final CompactMap<String, Map<String, Map<String, String>>> EMPTY_DATA =
            new CompactMap<>(new Object[0], false, null);

    private static final AtomicLong CACHE_HITS = new AtomicLong();
    private static final AtomicLong CACHE_MISSES = new AtomicLong();
    private static final AtomicInteger SHARED_ENV_MAPS = new AtomicInteger();

    private record CachedRefmap(
            Map<String, Map<String, String>> mappings,
            Map<String, Map<String, Map<String, String>>> data) {}

    private RefmapCache() {}

    public static Object get(String resourcePath) {
        return get(RefmapCache.class, resourcePath);
    }

    public static Object get(Class<?> ownerClass, String resourcePath) {
        if (resourcePath == null) {
            return null;
        }
        CachedRefmap cached = SCOPED_CACHE.get(ownerClass != null ? ownerClass : RefmapCache.class).get(resourcePath);
        if (cached != null) {
            CACHE_HITS.incrementAndGet();
        }
        return cached;
    }

    public static Object compactAndStore(String resourcePath, Map<?, ?> rawMappings, Map<?, ?> rawData) {
        return compactAndStore(RefmapCache.class, resourcePath, rawMappings, rawData);
    }

    @SuppressWarnings("unchecked")
    public static Object compactAndStore(
            Class<?> ownerClass, String resourcePath, Map<?, ?> rawMappings, Map<?, ?> rawData) {
        Map<OrderedMapKey, CompactMap<String, String>> leafDedup = new HashMap<>(64);
        CompactMap<String, Map<String, String>> compactMappings =
                compactOuter((Map<String, Map<String, String>>) rawMappings, leafDedup);
        CompactMap<String, Map<String, Map<String, String>>> compactData =
                compactData((Map<String, Map<String, Map<String, String>>>) rawData, compactMappings, leafDedup);

        CachedRefmap candidate = new CachedRefmap(compactMappings, compactData);
        if (resourcePath == null) {
            return candidate;
        }
        ConcurrentHashMap<String, CachedRefmap> bucket =
                SCOPED_CACHE.get(ownerClass != null ? ownerClass : RefmapCache.class);
        CachedRefmap raced = bucket.putIfAbsent(resourcePath, candidate);
        if (raced != null) {
            CACHE_HITS.incrementAndGet();
            return raced;
        }
        CACHE_MISSES.incrementAndGet();
        return candidate;
    }

    public static Map<String, Map<String, String>> mappingsOf(Object entry) {
        return ((CachedRefmap) entry).mappings();
    }

    public static Map<String, Map<String, Map<String, String>>> dataOf(Object entry) {
        return ((CachedRefmap) entry).data();
    }

    public static boolean isCompact(Map<?, ?> map) {
        return map instanceof CompactMap<?, ?>;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Map<String, String>> ensureMutableMappings(Map<?, ?> current) {
        if (current != null && !(current instanceof CompactMap<?, ?>)) {
            return (Map<String, Map<String, String>>) current;
        }
        int outerCap = current == null ? 4 : Math.max(4, (int) (current.size() / 0.75f) + 1);
        LinkedHashMap<String, Map<String, String>> copy = new LinkedHashMap<>(outerCap);
        if (current != null) {
            for (Map.Entry<?, ?> e : current.entrySet()) {
                Object rawKey = e.getKey();
                Object rawVal = e.getValue();
                if ((rawKey == null || rawKey instanceof String) && rawVal instanceof Map<?, ?> inner) {
                    int innerCap = Math.max(4, (int) (inner.size() / 0.75f) + 1);
                    LinkedHashMap<String, String> innerCopy = new LinkedHashMap<>(innerCap);
                    for (Map.Entry<?, ?> ie : inner.entrySet()) {
                        Object ik = ie.getKey();
                        Object iv = ie.getValue();
                        if ((ik == null || ik instanceof String) && (iv == null || iv instanceof String)) {
                            innerCopy.put((String) ik, (String) iv);
                        }
                    }
                    copy.put((String) rawKey, innerCopy);
                }
            }
        }
        return copy;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Map<String, Map<String, String>>> ensureMutableData(Map<?, ?> current) {
        if (current != null && !(current instanceof CompactMap<?, ?>)) {
            return (Map<String, Map<String, Map<String, String>>>) current;
        }
        int cap = current == null ? 4 : Math.max(4, (int) (current.size() / 0.75f) + 1);
        LinkedHashMap<String, Map<String, Map<String, String>>> copy = new LinkedHashMap<>(cap);
        if (current != null) {
            for (Map.Entry<?, ?> e : current.entrySet()) {
                Object rawKey = e.getKey();
                Object rawVal = e.getValue();
                if (rawKey == null || rawKey instanceof String) {
                    if (rawVal == null) {
                        copy.put((String) rawKey, null);
                    } else if (rawVal instanceof Map<?, ?> outer) {
                        copy.put((String) rawKey, ensureMutableMappings(outer));
                    }
                }
            }
        }
        return copy;
    }

    public static void clearCache() {
        int unique = clearAllBuckets();
        long hits = CACHE_HITS.get();
        long misses = CACHE_MISSES.get();
        int sharedEnvs = SHARED_ENV_MAPS.get();
        if (hits > 0 || misses > 0) {
            TurboConfig.info("Refmap cache cleared: unique=" + unique
                    + ", hits=" + hits
                    + ", misses=" + misses
                    + ", sharedEnvMaps=" + sharedEnvs);
        }
    }

    public static void resetForTest() {
        clearAllBuckets();
        CACHE_HITS.set(0);
        CACHE_MISSES.set(0);
        SHARED_ENV_MAPS.set(0);
    }

    public static String stats() {
        int unique = 0;
        for (WeakReference<ConcurrentHashMap<String, CachedRefmap>> ref : LIVE_BUCKETS) {
            ConcurrentHashMap<String, CachedRefmap> bucket = ref.get();
            if (bucket != null) {
                unique += bucket.size();
            }
        }
        return "unique=" + unique
                + ", hits=" + CACHE_HITS.get()
                + ", misses=" + CACHE_MISSES.get()
                + ", sharedEnvMaps=" + SHARED_ENV_MAPS.get();
    }

    private static int clearAllBuckets() {
        int unique = 0;
        for (WeakReference<ConcurrentHashMap<String, CachedRefmap>> ref : LIVE_BUCKETS) {
            ConcurrentHashMap<String, CachedRefmap> bucket = ref.get();
            if (bucket == null) {
                LIVE_BUCKETS.remove(ref);
            } else {
                unique += bucket.size();
                bucket.clear();
            }
        }
        return unique;
    }

    private static CompactMap<String, Map<String, String>> compactOuter(
            Map<String, Map<String, String>> raw, Map<OrderedMapKey, CompactMap<String, String>> leafDedup) {
        if (raw == null || raw.isEmpty()) {
            return EMPTY_MAPPINGS;
        }
        LinkedHashMap<String, Map<String, String>> built =
                new LinkedHashMap<>(Math.max(4, (int) (raw.size() / 0.75f) + 1));
        for (Map.Entry<String, Map<String, String>> e : raw.entrySet()) {
            CompactMap<String, String> leaf = compactLeaf(e.getValue());
            CompactMap<String, String> existingLeaf = leafDedup.putIfAbsent(new OrderedMapKey(leaf), leaf);
            built.put(e.getKey(), existingLeaf != null ? existingLeaf : leaf);
        }
        return built.isEmpty() ? EMPTY_MAPPINGS : CompactMap.copyOfOrdered(built);
    }

    private static CompactMap<String, Map<String, Map<String, String>>> compactData(
            Map<String, Map<String, Map<String, String>>> raw,
            CompactMap<String, Map<String, String>> compactMappings,
            Map<OrderedMapKey, CompactMap<String, String>> leafDedup) {
        if (raw == null || raw.isEmpty()) {
            return EMPTY_DATA;
        }
        LinkedHashMap<String, Map<String, Map<String, String>>> built =
                new LinkedHashMap<>(Math.max(4, (int) (raw.size() / 0.75f) + 1));
        Map<OrderedMapKey, CompactMap<String, Map<String, String>>> outerDedup = new HashMap<>(4);
        if (!compactMappings.isEmpty()) {
            outerDedup.put(new OrderedMapKey(compactMappings), compactMappings);
        }
        for (Map.Entry<String, Map<String, Map<String, String>>> e : raw.entrySet()) {
            Map<String, Map<String, String>> envMappings = e.getValue();
            if (envMappings == null) {
                built.put(e.getKey(), null);
                continue;
            }
            CompactMap<String, Map<String, String>> compacted = compactOuter(envMappings, leafDedup);
            CompactMap<String, Map<String, String>> existing =
                    outerDedup.putIfAbsent(new OrderedMapKey(compacted), compacted);
            if (existing != null) {
                compacted = existing;
                SHARED_ENV_MAPS.incrementAndGet();
            }
            built.put(e.getKey(), compacted);
        }
        return built.isEmpty() ? EMPTY_DATA : CompactMap.copyOfOrdered(built);
    }

    private static CompactMap<String, String> compactLeaf(Map<String, String> raw) {
        return raw == null || raw.isEmpty() ? EMPTY_LEAF : CompactMap.copyOfOrdered(raw);
    }

    /**
     * Order-sensitive deduplication key for {@link CompactMap} instances so two maps with the same
     * entries in different iteration orders are never merged.
     */
    private static final class OrderedMapKey {
        private final CompactMap<?, ?> map;
        private final int hash;

        OrderedMapKey(CompactMap<?, ?> map) {
            this.map = map;
            this.hash = map.orderedHashCode();
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            return this == obj
                    || (obj instanceof OrderedMapKey other
                            && this.hash == other.hash
                            && this.map.sameOrderAndEntries(other.map));
        }
    }

    /**
     * Compact, immutable, insertion-order-preserving, null-safe, {@link Serializable} map backed by
     * a flat interleaved key/value array (with an open-addressed index table for larger maps).
     */
    static final class CompactMap<K, V> extends AbstractMap<K, V> implements Serializable {
        private static final long serialVersionUID = 1L;
        private static final int HASH_THRESHOLD = 8;

        private final Object[] entries;
        private final boolean hasNullKey;
        private final transient int[] indexTable;
        private transient int orderedHash;

        CompactMap(Object[] entries, boolean hasNullKey, int[] indexTable) {
            this.entries = entries;
            this.hasNullKey = hasNullKey;
            this.indexTable = indexTable;
        }

        static <K, V> CompactMap<K, V> copyOfOrdered(Map<K, V> source) {
            int size = source.size();
            if (size == 0) {
                return new CompactMap<>(new Object[0], false, null);
            }
            Object[] entries = new Object[size << 1];
            boolean hasNullKey = false;
            int offset = 0;
            for (Map.Entry<K, V> e : source.entrySet()) {
                K k = e.getKey();
                if (k == null) {
                    hasNullKey = true;
                }
                entries[offset++] = k;
                entries[offset++] = e.getValue();
            }
            int[] table = size > HASH_THRESHOLD ? buildIndexTable(entries, size) : null;
            return new CompactMap<>(entries, hasNullKey, table);
        }

        private static int[] buildIndexTable(Object[] entries, int size) {
            int minCap = Math.max(16, size << 1);
            int cap = Integer.highestOneBit(minCap - 1) << 1;
            int mask = cap - 1;
            int[] table = new int[cap];
            for (int pair = 0; pair < size; pair++) {
                Object key = entries[pair << 1];
                if (key == null) {
                    continue;
                }
                int slot = smear(key.hashCode()) & mask;
                while (table[slot] != 0) {
                    slot = (slot + 1) & mask;
                }
                table[slot] = pair + 1;
            }
            return table;
        }

        private static int smear(int h) {
            return h ^ (h >>> 16);
        }

        private int findKeyOffset(Object key) {
            int len = entries.length;
            if (len == 0) {
                return -1;
            }
            if (key == null) {
                if (!hasNullKey) {
                    return -1;
                }
                for (int i = 0; i < len; i += 2) {
                    if (entries[i] == null) {
                        return i;
                    }
                }
                return -1;
            }
            if (indexTable == null) {
                for (int i = 0; i < len; i += 2) {
                    Object k = entries[i];
                    if (k == key || (k != null && k.equals(key))) {
                        return i;
                    }
                }
                return -1;
            }
            int mask = indexTable.length - 1;
            int slot = smear(key.hashCode()) & mask;
            while (true) {
                int encoded = indexTable[slot];
                if (encoded == 0) {
                    return -1;
                }
                int offset = (encoded - 1) << 1;
                Object k = entries[offset];
                if (k == key || k.equals(key)) {
                    return offset;
                }
                slot = (slot + 1) & mask;
            }
        }

        @Override
        @SuppressWarnings("unchecked")
        public V get(Object key) {
            int offset = findKeyOffset(key);
            return offset < 0 ? null : (V) entries[offset + 1];
        }

        @Override
        public boolean containsKey(Object key) {
            return findKeyOffset(key) >= 0;
        }

        @Override
        public int size() {
            return entries.length >>> 1;
        }

        @Override
        public boolean isEmpty() {
            return entries.length == 0;
        }

        @Override
        public Set<Entry<K, V>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public Iterator<Entry<K, V>> iterator() {
                    return new Iterator<>() {
                        private int cursor = 0;

                        @Override
                        public boolean hasNext() {
                            return cursor < entries.length;
                        }

                        @Override
                        @SuppressWarnings("unchecked")
                        public Entry<K, V> next() {
                            if (cursor >= entries.length) {
                                throw new NoSuchElementException();
                            }
                            K key = (K) entries[cursor];
                            V val = (V) entries[cursor + 1];
                            cursor += 2;
                            return new SimpleImmutableEntry<>(key, val);
                        }
                    };
                }

                @Override
                public int size() {
                    return CompactMap.this.size();
                }

                @Override
                public boolean contains(Object o) {
                    if (!(o instanceof Entry<?, ?> e)) {
                        return false;
                    }
                    int offset = findKeyOffset(e.getKey());
                    return offset >= 0 && Objects.equals(entries[offset + 1], e.getValue());
                }
            };
        }

        int orderedHashCode() {
            int h = orderedHash;
            if (h == 0 && entries.length > 0) {
                h = 1;
                for (Object elem : entries) {
                    int elemHash = elem instanceof CompactMap<?, ?> nested
                            ? nested.orderedHashCode()
                            : Objects.hashCode(elem);
                    h = 31 * h + elemHash;
                }
                orderedHash = h;
            }
            return h;
        }

        boolean sameOrderAndEntries(CompactMap<?, ?> other) {
            if (this == other) {
                return true;
            }
            if (this.entries.length != other.entries.length) {
                return false;
            }
            for (int i = 0; i < entries.length; i++) {
                Object a = this.entries[i];
                Object b = other.entries[i];
                if (a == b) {
                    continue;
                }
                if (a instanceof CompactMap<?, ?> ca && b instanceof CompactMap<?, ?> cb) {
                    if (!ca.sameOrderAndEntries(cb)) {
                        return false;
                    }
                } else if (!Objects.equals(a, b)) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Serializes as a standard {@link LinkedHashMap} so serialized {@code ReferenceMapper}
         * payloads remain portable, order-preserving, and null-safe across JVMs.
         */
        private Object writeReplace() {
            LinkedHashMap<K, V> out = new LinkedHashMap<>(Math.max(4, (int) (size() / 0.75f) + 1));
            for (int i = 0; i < entries.length; i += 2) {
                @SuppressWarnings("unchecked")
                K k = (K) entries[i];
                @SuppressWarnings("unchecked")
                V v = (V) entries[i + 1];
                out.put(k, v);
            }
            return out;
        }
    }
}
