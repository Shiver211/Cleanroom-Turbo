package com.shiver.cleanroomturbo.runtime.bytecode;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.runtime.cache.FastHash;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Runtime acceleration helpers for {@code FMLDeobfuscatingRemapper} and {@code DeobfuscationTransformer}.
 */
public final class DeobfRuntimeHelper {

    private static final String UNKNOWN_FIELD_DESC = "";

    private static volatile boolean initialized;
    private static volatile Set<String> obfClassNames = Set.of();
    private static volatile ClassFileScanner.Utf8ByteSet changedClassSet = ClassFileScanner.Utf8ByteSet.EMPTY;
    private static volatile ClassFileScanner.Utf8ByteSet changedMemberSet = ClassFileScanner.Utf8ByteSet.EMPTY;
    private static volatile Map<?, ?> rawMethodMaps;
    private static volatile Map<?, ?> rawFieldMaps;
    private static volatile Map<String, Map<String, String>> methodNameMaps;
    private static volatile Map<String, Map<String, String>> fieldNameMaps;
    private static volatile Consumer<String> findAndMergeConsumer;
    private static volatile BiFunction<String, String, String> getFieldTypeFn;
    private static volatile MethodHandle mergeSuperMapsHandle;

    private static final ConcurrentHashMap<String, Boolean> HAS_MAPPING_CACHE = new ConcurrentHashMap<>(4096);
    private static final ConcurrentHashMap<String, ConcurrentHashMap<String, String>> STATIC_FIELD_DESC_CACHE =
            new ConcurrentHashMap<>(128);
    private static final ConcurrentHashMap<String, ClassFileScanner.SuperHeader> SUPER_HEADER_CACHE =
            new ConcurrentHashMap<>(8192);
    private static final ThreadLocal<byte[]> CURRENT_RAW_INPUT = new ThreadLocal<>();
    private static final ThreadLocal<DeobfTrace> ACTIVE_DEOBF_TRACE = new ThreadLocal<>();
    private static volatile String mappingFingerprint = "";

    public static String mappingFingerprint() {
        return mappingFingerprint;
    }

    public static final class DeobfTrace {
        public boolean merged;
        public String internalName;
        public String superName;
        public String[] interfaces;
    }

    public static DeobfTrace beginDeobfTrace() {
        DeobfTrace prev = ACTIVE_DEOBF_TRACE.get();
        ACTIVE_DEOBF_TRACE.set(new DeobfTrace());
        return prev;
    }

    public static DeobfTrace endDeobfTrace(DeobfTrace prev) {
        DeobfTrace current = ACTIVE_DEOBF_TRACE.get();
        if (prev == null) {
            ACTIVE_DEOBF_TRACE.remove();
        } else {
            ACTIVE_DEOBF_TRACE.set(prev);
        }
        return current;
    }

    public static boolean canFastReplayDeobf() {
        return initialized && mergeSuperMapsHandle != null;
    }

    public static void replayCachedDeobf(boolean merged, String internalName, String superName, String[] interfaces)
            throws Throwable {
        if (internalName == null || internalName.isEmpty()) {
            return;
        }
        if (superName != null) {
            recordSuperHeader(internalName, new ClassFileScanner.SuperHeader(superName, interfaces));
        }
        if (!merged) {
            return;
        }
        Map<String, Map<String, String>> mm = methodNameMaps;
        if (mm != null && mm.containsKey(internalName)) {
            return;
        }
        MethodHandle merge = mergeSuperMapsHandle;
        if (merge != null && superName != null) {
            String[] ifaces = interfaces != null ? interfaces : new String[0];
            merge.invokeExact(internalName, superName, ifaces);
        }
    }

    public static boolean upstreamRewritten(byte[] bytes) {
        byte[] raw = CURRENT_RAW_INPUT.get();
        return raw != null && raw != bytes;
    }

    public static byte[] enterTransform(byte[] rawBytes) {
        byte[] prev = CURRENT_RAW_INPUT.get();
        CURRENT_RAW_INPUT.set(rawBytes);
        return prev;
    }

    public static void exitTransform(byte[] prev) {
        if (prev == null) {
            CURRENT_RAW_INPUT.remove();
        } else {
            CURRENT_RAW_INPUT.set(prev);
        }
    }

    private DeobfRuntimeHelper() {}

    @SuppressWarnings("unchecked")
    public static void onSetup(
            Object remapper,
            Map<String, String> classNameBiMap,
            Map<?, ?> rawMethods,
            Map<?, ?> rawFields,
            Map<String, Map<String, String>> mergedMethods,
            Map<String, Map<String, String>> mergedFields) {
        initialized = false;
        mappingFingerprint = "";
        HAS_MAPPING_CACHE.clear();
        STATIC_FIELD_DESC_CACHE.clear();
        SUPER_HEADER_CACHE.clear();
        if (classNameBiMap == null || classNameBiMap.isEmpty()) {
            obfClassNames = Set.of();
            changedClassSet = changedMemberSet = ClassFileScanner.Utf8ByteSet.EMPTY;
            rawMethodMaps = rawFieldMaps = null;
            methodNameMaps = fieldNameMaps = null;
            findAndMergeConsumer = null;
            getFieldTypeFn = null;
            mergeSuperMapsHandle = null;
            return;
        }
        Set<String> keys = new HashSet<>(Math.max(16, (int) (classNameBiMap.size() / 0.75f) + 1));
        keys.addAll(classNameBiMap.keySet());
        obfClassNames = keys;

        Set<String> changedClasses = new HashSet<>(Math.max(16, (int) (classNameBiMap.size() / 0.75f) + 1));
        for (Map.Entry<String, String> e : classNameBiMap.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if (k != null && (v == null || !v.equals(k))) {
                changedClasses.add(k);
            }
        }
        changedClassSet = ClassFileScanner.Utf8ByteSet.fromStrings(changedClasses);

        Set<String> changedMembers = new HashSet<>(2048);
        collectChangedMemberNames(rawFields, ':', changedMembers);
        collectChangedMemberNames(rawMethods, '(', changedMembers);
        changedMemberSet = ClassFileScanner.Utf8ByteSet.fromStrings(changedMembers);
        mappingFingerprint = computeMappingFingerprint(classNameBiMap, rawFields, rawMethods);

        rawMethodMaps = rawMethods;
        rawFieldMaps = rawFields;
        methodNameMaps = mergedMethods;
        fieldNameMaps = mergedFields;
        for (String obf : keys) {
            HAS_MAPPING_CACHE.put(obf, Boolean.TRUE);
        }
        if (remapper instanceof Consumer<?> consumer) {
            @SuppressWarnings("unchecked")
            Consumer<String> typed = (Consumer<String>) consumer;
            findAndMergeConsumer = typed;
        } else if (remapper != null) {
            try {
                Method m = remapper.getClass().getDeclaredMethod("findAndMergeSuperMaps", String.class);
                m.setAccessible(true);
                MethodHandle bound = MethodHandles.lookup()
                        .unreflect(m)
                        .bindTo(remapper)
                        .asType(MethodType.methodType(void.class, String.class));
                findAndMergeConsumer = name -> {
                    try {
                        bound.invokeExact(name);
                    } catch (Throwable t) {
                        throw new RuntimeException(t);
                    }
                };
            } catch (Throwable t) {
                TurboConfig.warn("Could not bind FMLDeobfuscatingRemapper.findAndMergeSuperMaps; conservative mode", t);
                findAndMergeConsumer = null;
            }
        } else {
            findAndMergeConsumer = null;
        }
        if (remapper instanceof BiFunction<?, ?, ?> bf) {
            @SuppressWarnings("unchecked")
            BiFunction<String, String, String> typedBf = (BiFunction<String, String, String>) bf;
            getFieldTypeFn = typedBf;
        } else {
            getFieldTypeFn = null;
        }
        if (remapper != null) {
            try {
                Method mergeMethod = remapper.getClass()
                        .getDeclaredMethod("mergeSuperMaps", String.class, String.class, String[].class);
                mergeMethod.setAccessible(true);
                mergeSuperMapsHandle = MethodHandles.lookup()
                        .unreflect(mergeMethod)
                        .bindTo(remapper)
                        .asType(MethodType.methodType(void.class, String.class, String.class, String[].class));
            } catch (Throwable ignored) {
                mergeSuperMapsHandle = null;
            }
        } else {
            mergeSuperMapsHandle = null;
        }
        initialized = true;
        TurboConfig.debugLog("DeobfRuntimeHelper initialized with " + keys.size() + " class keys ("
                + changedClasses.size() + " changed classes, " + changedMembers.size() + " changed member names)");
    }

    @SuppressWarnings("unchecked")
    private static void collectChangedMemberNames(Map<?, ?> rawMaps, char sep, Set<String> out) {
        if (rawMaps == null || rawMaps.isEmpty()) {
            return;
        }
        for (Object innerObj : rawMaps.values()) {
            if (!(innerObj instanceof Map<?, ?> inner)) {
                continue;
            }
            for (Map.Entry<?, ?> e : inner.entrySet()) {
                if (!(e.getKey() instanceof String k)) {
                    continue;
                }
                int idx = k.indexOf(sep);
                String obfName = idx > 0 ? k.substring(0, idx) : k;
                Object valObj = e.getValue();
                if (!obfName.isEmpty() && (valObj == null || !obfName.equals(valObj))) {
                    out.add(obfName);
                }
            }
        }
    }

    /**
     * Computes a deterministic, iteration-order-independent fingerprint over the active class, field,
     * and method mappings so persistent {@code @deobf} cache entries invalidate whenever mappings change
     * across launches or re-initializations.
     */
    private static String computeMappingFingerprint(
            Map<String, String> classNameBiMap, Map<?, ?> rawFields, Map<?, ?> rawMethods) {
        MappingAccumulator acc = new MappingAccumulator();
        long classCount = 0L;
        for (Map.Entry<String, String> e : classNameBiMap.entrySet()) {
            acc.add((byte) 'C', "", e.getKey(), e.getValue());
            classCount++;
        }
        long fieldCount = accumulateMemberMap(acc, (byte) 'F', rawFields);
        long methodCount = accumulateMemberMap(acc, (byte) 'M', rawMethods);
        return acc.finish(classCount, fieldCount, methodCount);
    }

    private static long accumulateMemberMap(MappingAccumulator acc, byte tag, Map<?, ?> rawMaps) {
        if (rawMaps == null || rawMaps.isEmpty()) {
            return 0L;
        }
        long count = 0L;
        for (Map.Entry<?, ?> ownerEntry : rawMaps.entrySet()) {
            if (!(ownerEntry.getValue() instanceof Map<?, ?> inner)) {
                continue;
            }
            String owner =
                    ownerEntry.getKey() == null ? "" : ownerEntry.getKey().toString();
            for (Map.Entry<?, ?> memberEntry : inner.entrySet()) {
                String key =
                        memberEntry.getKey() == null ? "" : memberEntry.getKey().toString();
                String val = memberEntry.getValue() == null
                        ? ""
                        : memberEntry.getValue().toString();
                acc.add(tag, owner, key, val);
                count++;
            }
        }
        return count;
    }

    private static final class MappingAccumulator {
        private long sumHi;
        private long sumLo;
        private long xorHi;
        private long xorLo;

        void add(byte tag, String owner, String key, String value) {
            String o = owner == null ? "" : owner;
            String k = key == null ? "" : key;
            String v = value == null ? "" : value;
            byte[] ob = o.getBytes(StandardCharsets.UTF_8);
            byte[] kb = k.getBytes(StandardCharsets.UTF_8);
            byte[] vb = v.getBytes(StandardCharsets.UTF_8);
            byte[] buf = new byte[1 + 12 + ob.length + kb.length + vb.length];
            ByteBuffer bb = ByteBuffer.wrap(buf);
            bb.put(tag);
            bb.putInt(ob.length);
            bb.put(ob);
            bb.putInt(kb.length);
            bb.put(kb);
            bb.putInt(vb.length);
            bb.put(vb);
            long hi = FastHash.hashHi(buf);
            long lo = FastHash.hashLo(buf);
            sumHi += hi;
            sumLo += lo;
            xorHi ^= hi;
            xorLo ^= lo;
        }

        String finish(long classCount, long fieldCount, long methodCount) {
            byte[] summary = ByteBuffer.allocate(7 * Long.BYTES)
                    .putLong(sumHi)
                    .putLong(sumLo)
                    .putLong(xorHi)
                    .putLong(xorLo)
                    .putLong(classCount)
                    .putLong(fieldCount)
                    .putLong(methodCount)
                    .array();
            return Sha256.of(summary).substring(0, 32);
        }
    }

    public static boolean isBootOrJdkInternalName(String internalName) {
        if (internalName == null || internalName.isEmpty()) {
            return true;
        }
        return internalName.startsWith("java/")
                || internalName.startsWith("javax/")
                || internalName.startsWith("jdk/")
                || internalName.startsWith("sun/")
                || internalName.startsWith("com/sun/")
                || internalName.startsWith("org/w3c/")
                || internalName.startsWith("org/xml/")
                || internalName.startsWith("org/ietf/")
                || internalName.startsWith("org/omg/");
    }

    public static ClassFileScanner.SuperHeader getCachedSuperHeader(String internalName) {
        if (internalName == null || internalName.isEmpty()) {
            return null;
        }
        return SUPER_HEADER_CACHE.get(internalName);
    }

    public static void recordSuperHeader(String internalName, ClassFileScanner.SuperHeader header) {
        if (internalName != null && !internalName.isEmpty() && header != null) {
            SUPER_HEADER_CACHE.putIfAbsent(internalName, header);
            DeobfTrace trace = ACTIVE_DEOBF_TRACE.get();
            if (trace != null && trace.internalName == null) {
                trace.internalName = internalName;
                trace.superName = header.superName;
                trace.interfaces = header.interfaces;
            }
        }
    }

    public static void recordSuperHeader(String internalName, String superName, String[] interfaces) {
        if (internalName != null && !internalName.isEmpty() && superName != null) {
            DeobfTrace trace = ACTIVE_DEOBF_TRACE.get();
            if (trace != null && !trace.merged) {
                trace.merged = true;
                trace.internalName = internalName;
                trace.superName = superName;
                trace.interfaces = interfaces;
            }
            if (!SUPER_HEADER_CACHE.containsKey(internalName)) {
                SUPER_HEADER_CACHE.putIfAbsent(internalName, new ClassFileScanner.SuperHeader(superName, interfaces));
            }
        }
    }

    public static ClassFileScanner.SuperHeader readSuperAndInterfaces(byte[] bytes) {
        return ClassFileScanner.readSuperAndInterfaces(bytes);
    }

    public static ClassFileScanner.SuperHeader readAndCacheSuperHeader(String internalName, byte[] bytes) {
        ClassFileScanner.SuperHeader header = ClassFileScanner.readSuperAndInterfaces(bytes);
        if (header != null && internalName != null && !internalName.isEmpty()) {
            SUPER_HEADER_CACHE.putIfAbsent(internalName, header);
        }
        return header;
    }

    /**
     * Records whether a merged type ended up having any actual method or field remapping entries,
     * allowing callers to skip empty copies and share {@link Collections#emptyMap()}.
     */
    public static void recordMergedType(String type, boolean hasAnyMappings) {
        if (type != null) {
            HAS_MAPPING_CACHE.put(type, hasAnyMappings ? Boolean.TRUE : Boolean.FALSE);
        }
    }

    /**
     * Conservative, 100%-sound fast skip predicate for {@code DeobfuscationTransformer.transform}
     * in obfuscated production environments.
     */
    public static boolean canSkipDeobf(String className, byte[] bytes, boolean deobfuscatedEnvironment) {
        if (deobfuscatedEnvironment || !initialized || bytes == null || bytes.length < 16) {
            return false;
        }
        // If an upstream transformer inside runTransformers already rewrote the classfile, keep
        // DeobfuscationTransformer's ClassWriter(COMPUTE_MAXS) pass so stale max_stack values get repaired.
        if (upstreamRewritten(bytes)) {
            return false;
        }
        if (className != null
                && (isBootOrJdkInternalName(className)
                        || className.startsWith("java.")
                        || className.startsWith("javax.")
                        || className.startsWith("jdk.")
                        || className.startsWith("sun.")
                        || className.startsWith("com.sun.")
                        || className.startsWith("org.w3c.")
                        || className.startsWith("org.xml.")
                        || className.startsWith("org.ietf.")
                        || className.startsWith("org.omg."))) {
            return true;
        }
        ClassFileScanner.StaticFieldDescriptorMatcher matcher =
                getFieldTypeFn != null ? DeobfRuntimeHelper::matchesStaticFieldDescriptor : null;
        return ClassFileScanner.canProveUnmapped(bytes, changedClassSet, changedMemberSet, matcher, MEMBER_OWNER_CHECK);
    }

    private static boolean typeHasMappings(String internalName) {
        if (internalName == null || internalName.isEmpty() || isBootOrJdkInternalName(internalName)) {
            return false;
        }
        // Array descriptors like "[Ljava/lang/String;" or "[[I"
        if (internalName.charAt(0) == '[') {
            int i = 0;
            int len = internalName.length();
            while (i < len && internalName.charAt(i) == '[') {
                i++;
            }
            if (i >= len || internalName.charAt(i) != 'L' || internalName.charAt(len - 1) != ';') {
                return false;
            }
            internalName = internalName.substring(i + 1, len - 1);
            if (isBootOrJdkInternalName(internalName)) {
                return false;
            }
        }
        Boolean cached = HAS_MAPPING_CACHE.get(internalName);
        if (cached != null) {
            return cached;
        }
        if (ClassFileScanner.isMappedType(internalName, obfClassNames)) {
            HAS_MAPPING_CACHE.put(internalName, Boolean.TRUE);
            return true;
        }
        Map<?, ?> rawM = rawMethodMaps;
        Map<?, ?> rawF = rawFieldMaps;
        if ((rawM != null && rawM.containsKey(internalName)) || (rawF != null && rawF.containsKey(internalName))) {
            HAS_MAPPING_CACHE.put(internalName, Boolean.TRUE);
            return true;
        }
        Map<String, Map<String, String>> mm = methodNameMaps;
        Map<String, Map<String, String>> fm = fieldNameMaps;
        Map<String, String> mergedMethods = mm != null ? mm.get(internalName) : null;
        if (mergedMethods != null || (mm != null && mm.containsKey(internalName))) {
            Map<String, String> m = mergedMethods;
            Map<String, String> f = fm != null ? fm.get(internalName) : null;
            boolean nonEmpty = (m != null && !m.isEmpty()) || (f != null && !f.isEmpty());
            HAS_MAPPING_CACHE.put(internalName, nonEmpty);
            return nonEmpty;
        }
        Consumer<String> findAndMerge = findAndMergeConsumer;
        if (findAndMerge != null) {
            try {
                findAndMerge.accept(internalName);
                Map<String, String> m = mm != null ? mm.get(internalName) : null;
                Map<String, String> f = fm != null ? fm.get(internalName) : null;
                boolean nonEmpty = (m != null && !m.isEmpty()) || (f != null && !f.isEmpty());
                HAS_MAPPING_CACHE.put(internalName, nonEmpty);
                return nonEmpty;
            } catch (Throwable t) {
                return true;
            }
        }
        // Without merge callback, cannot prove unknown non-JDK class lacks vanilla superclass mappings
        return true;
    }

    private static final ClassFileScanner.MemberOwnerMappingCheck MEMBER_OWNER_CHECK =
            new ClassFileScanner.MemberOwnerMappingCheck() {
                @Override
                public boolean ownerHasMappings(String ownerInternalName) {
                    if (ownerInternalName == null
                            || ownerInternalName.isEmpty()
                            || ownerInternalName.charAt(0) == '[') {
                        // Array types inherit only from java/lang/Object and never carry mapped MC members
                        return false;
                    }
                    return typeHasMappings(ownerInternalName);
                }

                @Override
                public boolean classHasMappings(String thisName, String superName, String[] interfaces) {
                    if (thisName == null || isBootOrJdkInternalName(thisName)) {
                        return false;
                    }
                    Boolean cached = HAS_MAPPING_CACHE.get(thisName);
                    if (cached != null) {
                        return cached;
                    }
                    if (ClassFileScanner.isMappedType(thisName, obfClassNames)) {
                        HAS_MAPPING_CACHE.put(thisName, Boolean.TRUE);
                        return true;
                    }
                    Map<?, ?> rawM = rawMethodMaps;
                    Map<?, ?> rawF = rawFieldMaps;
                    if ((rawM != null && rawM.containsKey(thisName)) || (rawF != null && rawF.containsKey(thisName))) {
                        HAS_MAPPING_CACHE.put(thisName, Boolean.TRUE);
                        return true;
                    }
                    if (typeHasMappings(superName)) {
                        return true;
                    }
                    if (interfaces != null) {
                        for (String iface : interfaces) {
                            if (typeHasMappings(iface)) {
                                return true;
                            }
                        }
                    }
                    return false;
                }
            };

    private static boolean matchesStaticFieldDescriptor(String owner, String fieldName, String descriptor) {
        BiFunction<String, String, String> fn = getFieldTypeFn;
        if (fn == null) {
            return false;
        }
        ConcurrentHashMap<String, String> byField =
                STATIC_FIELD_DESC_CACHE.computeIfAbsent(owner, k -> new ConcurrentHashMap<>(64));
        String actual = byField.get(fieldName);
        if (actual == null) {
            try {
                actual = fn.apply(owner, fieldName);
            } catch (Throwable t) {
                return false;
            }
            String toCache = actual != null ? actual : UNKNOWN_FIELD_DESC;
            String prev = byField.putIfAbsent(fieldName, toCache);
            actual = prev != null ? prev : toCache;
        }
        // StaticFixingMethodVisitor only rewrites desc when getStaticFieldType returns non-null
        if (UNKNOWN_FIELD_DESC.equals(actual)) {
            return true;
        }
        return descriptor.equals(actual);
    }
}
