package com.shiver.cleanroomturbo.runtime.forge;

import java.util.Arrays;
import java.util.BitSet;
import java.util.Iterator;
import java.util.Map;

/**
 * Runtime acceleration helpers for {@code net.minecraftforge.registries.ForgeRegistry}.
 * <p>
 * Replaces {@code ForgeRegistry$1}'s per-step {@code BitSet.nextSetBit} + boxed {@code Integer} +
 * Guava {@code HashBiMap.get} iteration with a cached flat array snapshot, and serves frozen
 * {@code getID}/{@code getIDRaw}/{@code getValue(int)}/{@code getRaw(int)} queries from a
 * zero-boxing dense array and open-addressed hash table.
 */
public final class ForgeRegistryRuntimeHelper {

    public static final Object FALLBACK_SENTINEL = new Object();
    private static final Object[] EMPTY_OBJECTS = new Object[0];
    private static final int MAX_DENSE_ARRAY_SIZE = 262_144;

    private ForgeRegistryRuntimeHelper() {
    }

    public static Object[] buildValuesSnapshot(Map<Integer, ?> ids, BitSet availabilityMap) {
        if (ids == null || ids.isEmpty() || availabilityMap == null) {
            return EMPTY_OBJECTS;
        }
        int capacity = Math.min(availabilityMap.cardinality(), ids.size());
        if (capacity <= 0) {
            return EMPTY_OBJECTS;
        }
        Object[] tmp = new Object[capacity];
        int out = 0;
        for (int cur = availabilityMap.nextSetBit(0); cur >= 0; cur = availabilityMap.nextSetBit(cur + 1)) {
            Object val = ids.get(cur);
            if (val != null) {
                if (out == tmp.length) {
                    tmp = Arrays.copyOf(tmp, tmp.length + Math.max(16, tmp.length >> 1));
                }
                tmp[out++] = val;
            }
        }
        if (out == 0) {
            return EMPTY_OBJECTS;
        }
        return out == tmp.length ? tmp : Arrays.copyOf(tmp, out);
    }

    public static Snapshot buildFrozenSnapshot(Map<Integer, ?> ids, BitSet availabilityMap) {
        if (ids == null || ids.isEmpty() || availabilityMap == null) {
            return Snapshot.EMPTY;
        }
        int expected = ids.size();
        Object[] tmpVals = new Object[expected];
        int[] tmpIds = new int[expected];
        int out = 0;
        int maxId = -1;

        for (int cur = availabilityMap.nextSetBit(0); cur >= 0; cur = availabilityMap.nextSetBit(cur + 1)) {
            Object val = ids.get(cur);
            if (val != null) {
                if (out == tmpVals.length) {
                    int newLen = tmpVals.length + Math.max(16, tmpVals.length >> 1);
                    tmpVals = Arrays.copyOf(tmpVals, newLen);
                    tmpIds = Arrays.copyOf(tmpIds, newLen);
                }
                tmpVals[out] = val;
                tmpIds[out] = cur;
                out++;
                if (cur > maxId) {
                    maxId = cur;
                }
            }
        }

        Object[] values = out == 0 ? EMPTY_OBJECTS : (out == tmpVals.length ? tmpVals : Arrays.copyOf(tmpVals, out));

        // Defensive check: if any entry in `ids` was somehow not marked in `availabilityMap`,
        // build lookup tables from `ids.entrySet()` directly while keeping `values` in BitSet order.
        if (out != expected) {
            return buildFromEntrySet(values, ids);
        }

        Object[] byId = null;
        if (maxId >= 0 && maxId < MAX_DENSE_ARRAY_SIZE && maxId <= (out * 8L + 1024L)) {
            byId = new Object[maxId + 1];
            for (int i = 0; i < out; i++) {
                byId[tmpIds[i]] = values[i];
            }
        }

        int tableSize = tableSizeFor(out);
        int mask = tableSize - 1;
        Object[] keyTable = new Object[tableSize];
        int[] idTable = new int[tableSize];
        for (int i = 0; i < out; i++) {
            Object key = values[i];
            int slot = smear(key.hashCode()) & mask;
            while (keyTable[slot] != null) {
                slot = (slot + 1) & mask;
            }
            keyTable[slot] = key;
            idTable[slot] = tmpIds[i];
        }

        return new Snapshot(values, byId, keyTable, idTable, mask);
    }

    private static Snapshot buildFromEntrySet(Object[] values, Map<Integer, ?> ids) {
        int size = ids.size();
        int maxId = -1;
        boolean hasNegative = false;
        for (Integer k : ids.keySet()) {
            if (k != null) {
                int id = k;
                if (id < 0) {
                    hasNegative = true;
                } else if (id > maxId) {
                    maxId = id;
                }
            }
        }
        Object[] byId = null;
        if (!hasNegative && maxId >= 0 && maxId < MAX_DENSE_ARRAY_SIZE && maxId <= (size * 8L + 1024L)) {
            byId = new Object[maxId + 1];
        }
        int tableSize = tableSizeFor(size);
        int mask = tableSize - 1;
        Object[] keyTable = new Object[tableSize];
        int[] idTable = new int[tableSize];
        for (Map.Entry<Integer, ?> entry : ids.entrySet()) {
            Integer k = entry.getKey();
            Object val = entry.getValue();
            if (k == null || val == null) {
                continue;
            }
            int id = k;
            if (byId != null && id >= 0 && id < byId.length) {
                byId[id] = val;
            }
            int slot = smear(val.hashCode()) & mask;
            while (keyTable[slot] != null) {
                slot = (slot + 1) & mask;
            }
            keyTable[slot] = val;
            idTable[slot] = id;
        }
        return new Snapshot(values, byId, keyTable, idTable, mask);
    }

    private static int tableSizeFor(int count) {
        int min = Math.max(4, count * 2);
        int highest = Integer.highestOneBit(min - 1);
        int cap = highest << 1;
        return cap > 0 ? cap : (1 << 30);
    }

    private static int smear(int hashCode) {
        return hashCode ^ (hashCode >>> 16);
    }

    @SuppressWarnings("unchecked")
    public static <V> Iterator<V> arrayIterator(Object[] values) {
        if (values == null || values.length == 0) {
            return (Iterator<V>) EmptyIterator.INSTANCE;
        }
        return new ArrayIterator<>(values);
    }

    public static final class Snapshot {
        static final Snapshot EMPTY = new Snapshot(EMPTY_OBJECTS, EMPTY_OBJECTS, EMPTY_OBJECTS, new int[0], 0);

        public final Object[] values;
        private final Object[] byId;
        private final Object[] keyTable;
        private final int[] idTable;
        private final int mask;

        Snapshot(Object[] values, Object[] byId, Object[] keyTable, int[] idTable, int mask) {
            this.values = values;
            this.byId = byId;
            this.keyTable = keyTable;
            this.idTable = idTable;
            this.mask = mask;
        }

        public int getId(Object value) {
            if (value == null || keyTable.length == 0) {
                return -1;
            }
            int m = this.mask;
            Object[] keys = this.keyTable;
            int slot = smear(value.hashCode()) & m;
            while (true) {
                Object k = keys[slot];
                if (k == null) {
                    return -1;
                }
                if (k == value || k.equals(value)) {
                    return idTable[slot];
                }
                slot = (slot + 1) & m;
            }
        }

        public Object getByIdOrFallback(int id) {
            Object[] dense = this.byId;
            if (dense == null) {
                return FALLBACK_SENTINEL;
            }
            if (id < 0 || id >= dense.length) {
                return null;
            }
            return dense[id];
        }
    }

    private static final class ArrayIterator<V> implements Iterator<V> {
        private final Object[] values;
        private int index;

        ArrayIterator(Object[] values) {
            this.values = values;
        }

        @Override
        public boolean hasNext() {
            return index < values.length;
        }

        @Override
        @SuppressWarnings("unchecked")
        public V next() {
            int i = index;
            if (i >= values.length) {
                return null;
            }
            index = i + 1;
            return (V) values[i];
        }
    }

    private static final class EmptyIterator implements Iterator<Object> {
        static final EmptyIterator INSTANCE = new EmptyIterator();

        @Override
        public boolean hasNext() {
            return false;
        }

        @Override
        public Object next() {
            return null;
        }
    }
}
