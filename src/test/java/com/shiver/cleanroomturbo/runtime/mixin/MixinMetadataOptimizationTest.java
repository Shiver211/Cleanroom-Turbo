package com.shiver.cleanroomturbo.runtime.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.shiver.cleanroomturbo.patch.forge.AsmDataTablePatcher;
import com.shiver.cleanroomturbo.patch.mixin.ClassInfoPatcher;
import com.shiver.cleanroomturbo.patch.mixin.MixinInfoStatePatcher;
import com.shiver.cleanroomturbo.patch.mixin.ReferenceMapperPatcher;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.AbstractList;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

class MixinMetadataOptimizationTest implements Opcodes {

    @AfterEach
    void tearDown() {
        RefmapCache.resetForTest();
        MixinMetadataCleaner.resetForTest();
        SyntheticRefmapReader.reset();
        ConcurrentReloadProbe.reset();
    }

    @Test
    void refmapCacheCompactsDeduplicatesEnvMapsAndSupportsNullQueries() {
        Map<String, String> cls1 = new LinkedHashMap<>();
        cls1.put("foo()V", "func_1234_a()V");
        cls1.put("bar()I", "func_5678_b()I");
        Map<String, Map<String, String>> rawMappings = new LinkedHashMap<>();
        rawMappings.put("com/example/MixinA", cls1);

        Map<String, String> cls1Dup = new LinkedHashMap<>(cls1);
        Map<String, Map<String, String>> rawSearge = new LinkedHashMap<>();
        rawSearge.put("com/example/MixinA", cls1Dup);
        Map<String, Map<String, Map<String, String>>> rawData = new LinkedHashMap<>();
        rawData.put("searge", rawSearge);

        Object entry = RefmapCache.compactAndStore("mixins.example.refmap.json", rawMappings, rawData);
        assertSame(entry, RefmapCache.get("mixins.example.refmap.json"));

        Map<String, Map<String, String>> mappings = RefmapCache.mappingsOf(entry);
        Map<String, Map<String, Map<String, String>>> data = RefmapCache.dataOf(entry);
        assertTrue(RefmapCache.isCompact(mappings));
        assertTrue(RefmapCache.isCompact(data));
        // data["searge"] 与 mappings 内容和顺序完全相同时应共享同一个外层 Map 引用
        assertSame(mappings, data.get("searge"));
        assertEquals("func_1234_a()V", mappings.get("com/example/MixinA").get("foo()V"));

        // 空键查询不抛 NPE
        assertNull(mappings.get(null));
        assertFalse(mappings.containsKey(null));
        assertNull(mappings.get("com/example/MixinA").get(null));
        assertFalse(mappings.get("com/example/MixinA").containsKey(null));

        // Copy-on-Write 独立可变副本使用 LinkedHashMap，支持空键查询且不污染共享只读表
        Map<String, Map<String, String>> mutable = RefmapCache.ensureMutableMappings(mappings);
        assertNotSame(mappings, mutable);
        assertTrue(mutable instanceof LinkedHashMap<?, ?>);
        assertNull(mutable.get(null));
        assertFalse(mutable.containsKey(null));
        mutable.get("com/example/MixinA").put("extra()V", "func_9999_c()V");
        assertNull(mappings.get("com/example/MixinA").get("extra()V"));

        RefmapCache.clearCache();
        assertNull(RefmapCache.get("mixins.example.refmap.json"));
    }

    @Test
    void refmapCachePreservesInsertionOrderAndDoesNotMergeDifferentOrders() {
        // 超过 HASH_THRESHOLD (8) 个条目，同时覆盖线性扫描与开放寻址哈希表两条路径
        Map<String, Map<String, String>> rawMappings = new LinkedHashMap<>();
        rawMappings.put("com/example/First", new LinkedHashMap<>(Map.of("sharedRef", "a/b")));
        rawMappings.put("com/example/Second", new LinkedHashMap<>(Map.of("sharedRef", "b/b")));
        for (int i = 0; i < 12; i++) {
            rawMappings.put("com/example/Extra" + i, new LinkedHashMap<>(Map.of("k" + i, "v" + i)));
        }

        // searge 环境拥有完全相同的键值对，但 First/Second 顺序颠倒
        Map<String, Map<String, String>> rawSearge = new LinkedHashMap<>();
        rawSearge.put("com/example/Second", new LinkedHashMap<>(Map.of("sharedRef", "b/b")));
        rawSearge.put("com/example/First", new LinkedHashMap<>(Map.of("sharedRef", "a/b")));
        for (int i = 0; i < 12; i++) {
            rawSearge.put("com/example/Extra" + i, new LinkedHashMap<>(Map.of("k" + i, "v" + i)));
        }

        Map<String, Map<String, Map<String, String>>> rawData = new LinkedHashMap<>();
        rawData.put("searge", rawSearge);

        Object entry = RefmapCache.compactAndStore("mixins.order.refmap.json", rawMappings, rawData);
        Map<String, Map<String, String>> mappings = RefmapCache.mappingsOf(entry);
        Map<String, Map<String, String>> searge = RefmapCache.dataOf(entry).get("searge");

        // 顺序不同绝不能合并为同一实例
        assertNotSame(mappings, searge);
        assertEquals(new ArrayList<>(rawMappings.keySet()), new ArrayList<>(mappings.keySet()));
        assertEquals(new ArrayList<>(rawSearge.keySet()), new ArrayList<>(searge.keySet()));

        // 模拟 CleanMix remap(null, "sharedRef")：按 values() 遍历顺序返回首个匹配项
        assertEquals("a/b", firstMatchingValue(mappings, "sharedRef"));
        assertEquals("b/b", firstMatchingValue(searge, "sharedRef"));
        assertEquals("v9", mappings.get("com/example/Extra9").get("k9"));
        assertNull(mappings.get(null));
    }

    @Test
    void refmapCachePreservesNullEnvironmentMappingForDefaultFallback() {
        Map<String, Map<String, String>> rawMappings = new LinkedHashMap<>();
        rawMappings.put("com/example/MixinA", new LinkedHashMap<>(Map.of("name", "a")));
        Map<String, Map<String, Map<String, String>>> rawData = new LinkedHashMap<>();
        rawData.put("searge", null);

        Object entry = RefmapCache.compactAndStore("mixins.nullenv.refmap.json", rawMappings, rawData);
        Map<String, Map<String, String>> mappings = RefmapCache.mappingsOf(entry);
        Map<String, Map<String, Map<String, String>>> data = RefmapCache.dataOf(entry);

        // data["searge"] 必须保持为 null，才能让 ReferenceMapper.remapWithContext 回退到默认 mappings
        assertTrue(data.containsKey("searge"));
        assertNull(data.get("searge"));
        Map<String, Map<String, String>> resolved = data.get("searge") != null ? data.get("searge") : mappings;
        assertEquals("a", resolved.get("com/example/MixinA").get("name"));

        // Copy-on-Write 后同样保留 null 环境条目
        Map<String, Map<String, Map<String, String>>> mutableData = RefmapCache.ensureMutableData(data);
        assertTrue(mutableData.containsKey("searge"));
        assertNull(mutableData.get("searge"));
    }

    @Test
    void compactMapAndPatchedReferenceMapperRemainSerializableAndNullSafeAfterCopyOnWrite() throws Exception {
        byte[] syntheticRefmap = buildSyntheticReferenceMapperClass();
        ReferenceMapperPatcher patcher = new ReferenceMapperPatcher();
        byte[] patched = patcher.patch(getClass().getClassLoader(), syntheticRefmap);
        assertNotNull(patched);

        SingleClassLoader loader = new SingleClassLoader(
                "org.spongepowered.asm.mixin.refmap.ReferenceMapper", patched, getClass().getClassLoader());
        Class<?> cls = loader.loadClass("org.spongepowered.asm.mixin.refmap.ReferenceMapper");
        Method read = cls.getMethod("read", String.class);
        Method remap = cls.getMethod("remap", String.class, String.class);
        Method addMapping = cls.getMethod("addMapping", String.class, String.class, String.class, String.class);

        Object m1 = read.invoke(null, "mixins.serial.refmap.json");

        // 序列化与反序列化不应抛出 NotSerializableException
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(baos)) {
            oos.writeObject(m1);
        }
        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(baos.toByteArray())) {
            @Override
            protected Class<?> resolveClass(java.io.ObjectStreamClass desc)
                    throws java.io.IOException, ClassNotFoundException {
                if ("org.spongepowered.asm.mixin.refmap.ReferenceMapper".equals(desc.getName())) {
                    return cls;
                }
                return super.resolveClass(desc);
            }
        }) {
            Object restored = ois.readObject();
            assertEquals("func_1_a", remap.invoke(restored, "com/demo/Mixin1", "target"));
            assertEquals("missing", remap.invoke(restored, null, "missing"));
        }

        // addMapping 触发 Copy-on-Write 后，remap(null, "missing") 应返回 "missing" 而非 NPE
        addMapping.invoke(m1, null, "com/demo/Mixin1", "added", "func_2_b");
        assertEquals("func_2_b", remap.invoke(m1, "com/demo/Mixin1", "added"));
        assertEquals("missing", remap.invoke(m1, null, "missing"));
    }

    @Test
    void refmapCacheIsolatesDifferentClassLoaders() throws Exception {
        byte[] syntheticRefmap = buildSyntheticReferenceMapperClass();
        ReferenceMapperPatcher patcher = new ReferenceMapperPatcher();
        byte[] patched = patcher.patch(getClass().getClassLoader(), syntheticRefmap);
        assertNotNull(patched);

        SingleClassLoader loaderA = new SingleClassLoader(
                "org.spongepowered.asm.mixin.refmap.ReferenceMapper", patched, getClass().getClassLoader());
        SingleClassLoader loaderB = new SingleClassLoader(
                "org.spongepowered.asm.mixin.refmap.ReferenceMapper", patched, getClass().getClassLoader());

        Class<?> clsA = loaderA.loadClass("org.spongepowered.asm.mixin.refmap.ReferenceMapper");
        Class<?> clsB = loaderB.loadClass("org.spongepowered.asm.mixin.refmap.ReferenceMapper");

        SyntheticRefmapReader.nextTargetValue = "from_loader_A";
        Object mA = clsA.getMethod("read", String.class).invoke(null, "mixins.same.refmap.json");
        assertEquals("from_loader_A", clsA.getMethod("remap", String.class, String.class)
                .invoke(mA, "com/demo/Mixin1", "target"));

        // 第二个独立类加载器读取同名但内容不同的 refmap，不应复用 loaderA 的缓存
        SyntheticRefmapReader.nextTargetValue = "from_loader_B";
        Object mB = clsB.getMethod("read", String.class).invoke(null, "mixins.same.refmap.json");
        assertEquals("from_loader_B", clsB.getMethod("remap", String.class, String.class)
                .invoke(mB, "com/demo/Mixin1", "target"));
        assertEquals(2, SyntheticRefmapReader.parseCount.get());
    }

    @Test
    void patchedReferenceMapperSharesMapsIsolatesContextAndCopyOnWritesAddMapping() throws Exception {
        byte[] syntheticRefmap = buildSyntheticReferenceMapperClass();
        ReferenceMapperPatcher patcher = new ReferenceMapperPatcher();
        byte[] patched = patcher.patch(getClass().getClassLoader(), syntheticRefmap);
        assertNotNull(patched);

        SingleClassLoader loader = new SingleClassLoader(
                "org.spongepowered.asm.mixin.refmap.ReferenceMapper", patched, getClass().getClassLoader());
        Class<?> cls = loader.loadClass("org.spongepowered.asm.mixin.refmap.ReferenceMapper");
        Method read = cls.getMethod("read", String.class);
        Method setContext = cls.getMethod("setContext", String.class);
        Method getContext = cls.getMethod("getContext");
        Method remap = cls.getMethod("remap", String.class, String.class);
        Method addMapping = cls.getMethod("addMapping", String.class, String.class, String.class, String.class);
        Field mappingsField = cls.getDeclaredField("mappings");
        Field dataField = cls.getDeclaredField("data");
        mappingsField.setAccessible(true);
        dataField.setAccessible(true);

        Object m1 = read.invoke(null, "mixins.demo.refmap.json");
        Object m2 = read.invoke(null, "mixins.demo.refmap.json");
        assertNotSame(m1, m2);
        assertSame(mappingsField.get(m1), mappingsField.get(m2));
        assertSame(dataField.get(m1), dataField.get(m2));
        assertEquals(1, SyntheticRefmapReader.parseCount.get());

        // context 互相独立
        setContext.invoke(m1, "searge");
        setContext.invoke(m2, (Object) null);
        assertEquals("searge", getContext.invoke(m1));
        assertNull(getContext.invoke(m2));
        assertEquals("func_1_a", remap.invoke(m1, "com/demo/Mixin1", "target"));

        // addMapping(context == null) 仅对 m1 的 mappings 触发 Copy-on-Write，保留 data 共享且不污染 m2
        addMapping.invoke(m1, null, "com/demo/Mixin1", "added", "func_2_b");
        assertNotSame(mappingsField.get(m1), mappingsField.get(m2));
        assertSame(dataField.get(m1), dataField.get(m2));
        assertEquals("func_2_b", remap.invoke(m1, "com/demo/Mixin1", "added"));
        assertEquals("added", remap.invoke(m2, "com/demo/Mixin1", "added"));
    }

    @Test
    void mixinMetadataCleanerEvictsOnlyAppliedMixinsAndLazilyReloadsOnDemand() throws Exception {
        byte[] syntheticMixinInfo = buildSyntheticMixinInfoClass(false);
        byte[] syntheticState = buildSyntheticMixinInfoStateClass();
        byte[] syntheticReloaded = buildSyntheticReloadedStateClass();
        byte[] syntheticConfig = buildSyntheticMixinConfigClass();

        MixinInfoStatePatcher patcher = new MixinInfoStatePatcher();
        byte[] patchedState = patcher.patch(getClass().getClassLoader(), syntheticState);
        assertNotNull(patchedState);

        MultiClassLoader loader = new MultiClassLoader(getClass().getClassLoader());
        loader.define("org.spongepowered.asm.mixin.transformer.MixinInfo", syntheticMixinInfo);
        loader.define(
                "org.spongepowered.asm.mixin.transformer.MixinInfo$MixinClassNode", buildSyntheticMixinClassNode());
        loader.define("org.spongepowered.asm.mixin.transformer.MixinInfo$State", patchedState);
        loader.define("org.spongepowered.asm.mixin.transformer.MixinInfo$Reloaded", syntheticReloaded);
        loader.define("org.spongepowered.asm.mixin.transformer.MixinConfig", syntheticConfig);

        Class<?> infoCls = loader.loadClass("org.spongepowered.asm.mixin.transformer.MixinInfo");
        Class<?> stateCls = loader.loadClass("org.spongepowered.asm.mixin.transformer.MixinInfo$State");
        Class<?> reloadedCls = loader.loadClass("org.spongepowered.asm.mixin.transformer.MixinInfo$Reloaded");
        Class<?> configCls = loader.loadClass("org.spongepowered.asm.mixin.transformer.MixinConfig");

        // 1. 已全部应用的 Mixin -> 应释放 classNode
        Object appliedInfo = infoCls.getConstructor(String.class, List.class)
                .newInstance("com.demo.AppliedMixin", List.of("net/minecraft/client/Minecraft"));
        Object appliedState = stateCls.getConstructor(infoCls, ClassNode.class)
                .newInstance(appliedInfo, new ClassNode());
        setField(appliedInfo, "state", appliedState);

        // 2. 仍有未加载目标的 Mixin -> 必须保留 classNode
        Object pendingTargetInfo = infoCls.getConstructor(String.class, List.class)
                .newInstance("com.demo.PendingMixin", List.of("com/mod/UnloadedGui"));
        Object pendingTargetState = stateCls.getConstructor(infoCls, ClassNode.class)
                .newInstance(pendingTargetInfo, new ClassNode());
        setField(pendingTargetInfo, "state", pendingTargetState);

        // 3. Reloaded 热重载子类 -> 必须跳过
        Object reloadedInfo = infoCls.getConstructor(String.class, List.class)
                .newInstance("com.demo.ReloadedMixin", List.of("net/minecraft/client/Minecraft"));
        Object reloadedState = reloadedCls.getConstructor(infoCls, ClassNode.class)
                .newInstance(reloadedInfo, new ClassNode());
        setField(reloadedInfo, "state", reloadedState);

        Object cfg = configCls.getConstructor(Set.class, List.class)
                .newInstance(
                        new HashSet<>(Set.of("com.mod.UnloadedGui")),
                        new ArrayList<>(List.of(appliedInfo, pendingTargetInfo, reloadedInfo)));
        List<Object> configs = new ArrayList<>(List.of(cfg));
        MixinMetadataCleaner.registerProcessor(new Object(), configs);

        MixinMetadataCleaner.CleanupStats stats = MixinMetadataCleaner.cleanupNow();
        assertEquals(1, stats.evicted());
        assertEquals(3, stats.totalScanned());
        assertEquals(1, stats.pendingKept());
        assertEquals(1, stats.skippedReloaded());

        Field cnField = stateCls.getDeclaredField("classNode");
        cnField.setAccessible(true);
        assertNull(cnField.get(appliedState));
        assertNotNull(cnField.get(pendingTargetState));
        assertNotNull(cnField.get(reloadedState));

        // 再次调用 getClassNode() 时应透明按需重载
        Method getClassNode = stateCls.getDeclaredMethod("getClassNode");
        getClassNode.setAccessible(true);
        Object reloadedNode = getClassNode.invoke(appliedState);
        assertNotNull(reloadedNode);
        assertSame(reloadedNode, cnField.get(appliedState));
        assertEquals(1L, MixinMetadataCleaner.reloadCount());

        // 清空后再调用 createClassNode(int) 也应透明按需重载
        cnField.set(appliedState, null);
        Method createClassNode = stateCls.getDeclaredMethod("createClassNode", int.class);
        createClassNode.setAccessible(true);
        createClassNode.invoke(appliedState, 0);
        assertNotNull(cnField.get(appliedState));
        assertEquals(2L, MixinMetadataCleaner.reloadCount());
    }

    @Test
    void mixinMetadataCleanerSkipsEvictionWhenStateWasNotPatched() throws Exception {
        // 使用未打补丁的原版 MixinInfo$State 字节码（无 ct$ensureClassNode，classNode 仍为 final）
        MultiClassLoader loader = new MultiClassLoader(getClass().getClassLoader());
        loader.define("org.spongepowered.asm.mixin.transformer.MixinInfo", buildSyntheticMixinInfoClass(false));
        loader.define(
                "org.spongepowered.asm.mixin.transformer.MixinInfo$MixinClassNode", buildSyntheticMixinClassNode());
        loader.define("org.spongepowered.asm.mixin.transformer.MixinInfo$State", buildSyntheticMixinInfoStateClass());
        loader.define("org.spongepowered.asm.mixin.transformer.MixinConfig", buildSyntheticMixinConfigClass());

        Class<?> infoCls = loader.loadClass("org.spongepowered.asm.mixin.transformer.MixinInfo");
        Class<?> stateCls = loader.loadClass("org.spongepowered.asm.mixin.transformer.MixinInfo$State");
        Class<?> configCls = loader.loadClass("org.spongepowered.asm.mixin.transformer.MixinConfig");

        Object info = infoCls.getConstructor(String.class, List.class)
                .newInstance("com.demo.UnpatchedMixin", List.of("net/minecraft/client/Minecraft"));
        ClassNode originalNode = new ClassNode();
        Object state = stateCls.getConstructor(infoCls, ClassNode.class).newInstance(info, originalNode);
        setField(info, "state", state);

        Object cfg = configCls.getConstructor(Set.class, List.class)
                .newInstance(new HashSet<>(), new ArrayList<>(List.of(info)));
        MixinMetadataCleaner.registerProcessor(new Object(), new ArrayList<>(List.of(cfg)));

        MixinMetadataCleaner.CleanupStats stats = MixinMetadataCleaner.cleanupNow();
        assertEquals(0, stats.evicted());
        Method getClassNode = stateCls.getDeclaredMethod("getClassNode");
        getClassNode.setAccessible(true);
        assertSame(originalNode, getClassNode.invoke(state));
    }

    @Test
    void mixinMetadataCleanerSkipsConfigWhenSnapshotFailsWithConcurrentModification() throws Exception {
        MixinInfoStatePatcher patcher = new MixinInfoStatePatcher();
        byte[] patchedState = patcher.patch(getClass().getClassLoader(), buildSyntheticMixinInfoStateClass());
        assertNotNull(patchedState);

        MultiClassLoader loader = new MultiClassLoader(getClass().getClassLoader());
        loader.define("org.spongepowered.asm.mixin.transformer.MixinInfo", buildSyntheticMixinInfoClass(false));
        loader.define(
                "org.spongepowered.asm.mixin.transformer.MixinInfo$MixinClassNode", buildSyntheticMixinClassNode());
        loader.define("org.spongepowered.asm.mixin.transformer.MixinInfo$State", patchedState);
        loader.define("org.spongepowered.asm.mixin.transformer.MixinConfig", buildSyntheticMixinConfigClass());

        Class<?> infoCls = loader.loadClass("org.spongepowered.asm.mixin.transformer.MixinInfo");
        Class<?> stateCls = loader.loadClass("org.spongepowered.asm.mixin.transformer.MixinInfo$State");
        Class<?> configCls = loader.loadClass("org.spongepowered.asm.mixin.transformer.MixinConfig");

        // 1. unhandledTargets 连续抛出 ConcurrentModificationException -> 整个 config 必须跳过，不能误清
        Object info1 = infoCls.getConstructor(String.class, List.class)
                .newInstance("com.demo.CmeUnhandledMixin", List.of("com/mod/TargetA"));
        ClassNode node1 = new ClassNode();
        Object state1 = stateCls.getConstructor(infoCls, ClassNode.class).newInstance(info1, node1);
        setField(info1, "state", state1);

        Set<String> failingUnhandled = new AbstractSet<>() {
            @Override
            public Iterator<String> iterator() {
                throw new ConcurrentModificationException("simulated concurrent target load");
            }

            @Override
            public int size() {
                return 1;
            }
        };
        Object cfg1 = configCls.getConstructor(Set.class, List.class)
                .newInstance(failingUnhandled, new ArrayList<>(List.of(info1)));

        // 2. targetClassNames 连续抛出 ConcurrentModificationException -> 保守视为仍有未处理目标
        List<String> failingTargets = new AbstractList<>() {
            @Override
            public String get(int index) {
                throw new ConcurrentModificationException("simulated concurrent target list");
            }

            @Override
            public int size() {
                return 1;
            }

            @Override
            public Object[] toArray() {
                throw new ConcurrentModificationException("simulated concurrent target list");
            }
        };
        Object info2 = infoCls.getConstructor(String.class, List.class)
                .newInstance("com.demo.CmeTargetsMixin", failingTargets);
        ClassNode node2 = new ClassNode();
        Object state2 = stateCls.getConstructor(infoCls, ClassNode.class).newInstance(info2, node2);
        setField(info2, "state", state2);
        Object cfg2 = configCls.getConstructor(Set.class, List.class)
                .newInstance(new HashSet<>(Set.of("com.mod.Pending")), new ArrayList<>(List.of(info2)));

        MixinMetadataCleaner.registerProcessor(new Object(), new ArrayList<>(List.of(cfg1, cfg2)));
        MixinMetadataCleaner.CleanupStats stats = MixinMetadataCleaner.cleanupNow();
        assertEquals(0, stats.evicted());

        Field cnField = stateCls.getDeclaredField("classNode");
        cnField.setAccessible(true);
        assertSame(node1, cnField.get(state1));
        assertSame(node2, cnField.get(state2));
    }

    @Test
    void concurrentLazyReloadExecutesOnlyOnceAndReturnsSameInstance() throws Exception {
        MixinInfoStatePatcher patcher = new MixinInfoStatePatcher();
        byte[] patchedState = patcher.patch(getClass().getClassLoader(), buildSyntheticMixinInfoStateClass());
        assertNotNull(patchedState);

        MultiClassLoader loader = new MultiClassLoader(getClass().getClassLoader());
        loader.define("org.spongepowered.asm.mixin.transformer.MixinInfo", buildSyntheticMixinInfoClass(true));
        loader.define(
                "org.spongepowered.asm.mixin.transformer.MixinInfo$MixinClassNode", buildSyntheticMixinClassNode());
        loader.define("org.spongepowered.asm.mixin.transformer.MixinInfo$State", patchedState);

        Class<?> infoCls = loader.loadClass("org.spongepowered.asm.mixin.transformer.MixinInfo");
        Class<?> stateCls = loader.loadClass("org.spongepowered.asm.mixin.transformer.MixinInfo$State");

        Object info = infoCls.getConstructor(String.class, List.class)
                .newInstance("com.demo.ConcurrentMixin", List.of("net/minecraft/client/Minecraft"));
        Object state = stateCls.getConstructor(infoCls, ClassNode.class).newInstance(info, (Object) null);
        setField(info, "state", state);

        Method getClassNode = stateCls.getDeclaredMethod("getClassNode");
        getClassNode.setAccessible(true);

        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Object> f1 = pool.submit(() -> {
                startGate.await();
                return getClassNode.invoke(state);
            });
            Future<Object> f2 = pool.submit(() -> {
                startGate.await();
                return getClassNode.invoke(state);
            });
            startGate.countDown();
            Object r1 = f1.get(5, TimeUnit.SECONDS);
            Object r2 = f2.get(5, TimeUnit.SECONDS);
            assertNotNull(r1);
            assertSame(r1, r2);
            assertEquals(1, ConcurrentReloadProbe.invocations.get());
            assertEquals(1L, MixinMetadataCleaner.reloadCount());
        } finally {
            pool.shutdownNow();
        }
    }

    private static String firstMatchingValue(Map<String, Map<String, String>> outer, String ref) {
        for (Map<String, String> inner : outer.values()) {
            if (inner.containsKey(ref)) {
                return inner.get(ref);
            }
        }
        return ref;
    }

    private static byte[] buildSyntheticMixinClassNode() {
        String owner = "org/spongepowered/asm/mixin/transformer/MixinInfo$MixinClassNode";
        String cnInternal = String.join("/", "org", "objectweb", "asm", "tree", "ClassNode");
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V17, ACC_PUBLIC, owner, null, cnInternal, null);
        var ctor = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitMethodInsn(INVOKESPECIAL, cnInternal, "<init>", "()V", false);
        ctor.visitInsn(RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    public static final class ConcurrentReloadProbe {
        static final AtomicInteger invocations = new AtomicInteger();

        static void reset() {
            invocations.set(0);
        }

        public static ClassNode slowLoad() {
            invocations.incrementAndGet();
            try {
                Thread.sleep(60);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ClassNode();
        }
    }

    public static final class SyntheticRefmapReader {
        static final AtomicInteger parseCount = new AtomicInteger();
        static volatile String nextTargetValue = "func_1_a";

        static void reset() {
            parseCount.set(0);
            nextTargetValue = "func_1_a";
        }

        public static InputStream open(String path) {
            parseCount.incrementAndGet();
            return new ByteArrayInputStream(path.getBytes(StandardCharsets.UTF_8));
        }

        public static Map<String, Map<String, String>> buildMappings() {
            Map<String, String> inner = new LinkedHashMap<>();
            inner.put("target", nextTargetValue);
            Map<String, Map<String, String>> outer = new LinkedHashMap<>();
            outer.put("com/demo/Mixin1", inner);
            return outer;
        }

        public static Map<String, Map<String, Map<String, String>>> buildData() {
            Map<String, Map<String, Map<String, String>>> data = new LinkedHashMap<>();
            data.put("searge", buildMappings());
            return data;
        }
    }

    private static byte[] buildSyntheticReferenceMapperClass() {
        SyntheticRefmapReader.reset();
        String owner = "org/spongepowered/asm/mixin/refmap/ReferenceMapper";
        String ownerDesc = "L" + owner + ";";
        String readerHelper = SyntheticRefmapReader.class.getName().replace('.', '/');

        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V17, ACC_PUBLIC | ACC_FINAL, owner, null, "java/lang/Object", new String[] {"java/io/Serializable"});
        cw.visitField(ACC_PUBLIC | ACC_STATIC | ACC_FINAL, "DEFAULT_MAPPER", ownerDesc, null, null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "mappings", "Ljava/util/Map;", null, null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "data", "Ljava/util/Map;", null, null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL | ACC_TRANSIENT, "readOnly", "Z", null, null);
        cw.visitField(ACC_PRIVATE | ACC_TRANSIENT, "context", "Ljava/lang/String;", null, null);
        cw.visitField(ACC_PRIVATE | ACC_TRANSIENT, "resource", "Ljava/lang/String;", null, null);

        // static {}
        var clinit = cw.visitMethod(ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.visitCode();
        clinit.visitTypeInsn(NEW, owner);
        clinit.visitInsn(DUP);
        clinit.visitInsn(ICONST_1);
        clinit.visitLdcInsn("invalid");
        clinit.visitMethodInsn(INVOKESPECIAL, owner, "<init>", "(ZLjava/lang/String;)V", false);
        clinit.visitFieldInsn(PUTSTATIC, owner, "DEFAULT_MAPPER", ownerDesc);
        clinit.visitInsn(RETURN);
        clinit.visitMaxs(0, 0);
        clinit.visitEnd();

        // private ReferenceMapper(boolean readOnly, String resource)
        var ctor = cw.visitMethod(ACC_PRIVATE, "<init>", "(ZLjava/lang/String;)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitTypeInsn(NEW, "java/util/LinkedHashMap");
        ctor.visitInsn(DUP);
        ctor.visitMethodInsn(INVOKESPECIAL, "java/util/LinkedHashMap", "<init>", "()V", false);
        ctor.visitFieldInsn(PUTFIELD, owner, "mappings", "Ljava/util/Map;");
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitTypeInsn(NEW, "java/util/LinkedHashMap");
        ctor.visitInsn(DUP);
        ctor.visitMethodInsn(INVOKESPECIAL, "java/util/LinkedHashMap", "<init>", "()V", false);
        ctor.visitFieldInsn(PUTFIELD, owner, "data", "Ljava/util/Map;");
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ILOAD, 1);
        ctor.visitFieldInsn(PUTFIELD, owner, "readOnly", "Z");
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 2);
        ctor.visitFieldInsn(PUTFIELD, owner, "resource", "Ljava/lang/String;");
        ctor.visitInsn(RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();

        // public static ReferenceMapper read(String resourcePath)
        var read = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, "read", "(Ljava/lang/String;)" + ownerDesc, null, null);
        read.visitCode();
        read.visitVarInsn(ALOAD, 0);
        read.visitMethodInsn(INVOKESTATIC, readerHelper, "open", "(Ljava/lang/String;)Ljava/io/InputStream;", false);
        read.visitInsn(POP);
        read.visitTypeInsn(NEW, owner);
        read.visitInsn(DUP);
        read.visitInsn(ICONST_0);
        read.visitVarInsn(ALOAD, 0);
        read.visitMethodInsn(INVOKESPECIAL, owner, "<init>", "(ZLjava/lang/String;)V", false);
        read.visitVarInsn(ASTORE, 1);
        read.visitVarInsn(ALOAD, 1);
        read.visitFieldInsn(GETFIELD, owner, "mappings", "Ljava/util/Map;");
        read.visitMethodInsn(INVOKESTATIC, readerHelper, "buildMappings", "()Ljava/util/Map;", false);
        read.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "putAll", "(Ljava/util/Map;)V", true);
        read.visitVarInsn(ALOAD, 1);
        read.visitFieldInsn(GETFIELD, owner, "data", "Ljava/util/Map;");
        read.visitMethodInsn(INVOKESTATIC, readerHelper, "buildData", "()Ljava/util/Map;", false);
        read.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "putAll", "(Ljava/util/Map;)V", true);
        read.visitVarInsn(ALOAD, 1);
        read.visitInsn(ARETURN);
        read.visitMaxs(0, 0);
        read.visitEnd();

        // public void setContext(String) / public String getContext()
        var setCtx = cw.visitMethod(ACC_PUBLIC, "setContext", "(Ljava/lang/String;)V", null, null);
        setCtx.visitCode();
        setCtx.visitVarInsn(ALOAD, 0);
        setCtx.visitVarInsn(ALOAD, 1);
        setCtx.visitFieldInsn(PUTFIELD, owner, "context", "Ljava/lang/String;");
        setCtx.visitInsn(RETURN);
        setCtx.visitMaxs(0, 0);
        setCtx.visitEnd();

        var getCtx = cw.visitMethod(ACC_PUBLIC, "getContext", "()Ljava/lang/String;", null, null);
        getCtx.visitCode();
        getCtx.visitVarInsn(ALOAD, 0);
        getCtx.visitFieldInsn(GETFIELD, owner, "context", "Ljava/lang/String;");
        getCtx.visitInsn(ARETURN);
        getCtx.visitMaxs(0, 0);
        getCtx.visitEnd();

        // public String remap(String className, String reference) — matches real CleanMix fallthrough on null className
        var remap = cw.visitMethod(
                ACC_PUBLIC, "remap", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", null, null);
        remap.visitCode();
        var directLookup = new org.objectweb.asm.Label();
        var loopStart = new org.objectweb.asm.Label();
        var retOrig = new org.objectweb.asm.Label();
        remap.visitVarInsn(ALOAD, 1);
        remap.visitJumpInsn(IFNONNULL, directLookup);
        remap.visitVarInsn(ALOAD, 0);
        remap.visitFieldInsn(GETFIELD, owner, "mappings", "Ljava/util/Map;");
        remap.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "values", "()Ljava/util/Collection;", true);
        remap.visitMethodInsn(INVOKEINTERFACE, "java/util/Collection", "iterator", "()Ljava/util/Iterator;", true);
        remap.visitVarInsn(ASTORE, 3);
        remap.visitLabel(loopStart);
        remap.visitVarInsn(ALOAD, 3);
        remap.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true);
        remap.visitJumpInsn(IFEQ, directLookup);
        remap.visitVarInsn(ALOAD, 3);
        remap.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true);
        remap.visitTypeInsn(CHECKCAST, "java/util/Map");
        remap.visitVarInsn(ASTORE, 4);
        remap.visitVarInsn(ALOAD, 4);
        remap.visitVarInsn(ALOAD, 2);
        remap.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "containsKey", "(Ljava/lang/Object;)Z", true);
        remap.visitJumpInsn(IFEQ, loopStart);
        remap.visitVarInsn(ALOAD, 4);
        remap.visitVarInsn(ALOAD, 2);
        remap.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
        remap.visitTypeInsn(CHECKCAST, "java/lang/String");
        remap.visitInsn(ARETURN);

        remap.visitLabel(directLookup);
        remap.visitVarInsn(ALOAD, 0);
        remap.visitFieldInsn(GETFIELD, owner, "mappings", "Ljava/util/Map;");
        remap.visitVarInsn(ALOAD, 1);
        remap.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
        remap.visitTypeInsn(CHECKCAST, "java/util/Map");
        remap.visitVarInsn(ASTORE, 3);
        remap.visitVarInsn(ALOAD, 3);
        remap.visitJumpInsn(IFNULL, retOrig);
        remap.visitVarInsn(ALOAD, 3);
        remap.visitVarInsn(ALOAD, 2);
        remap.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
        remap.visitTypeInsn(CHECKCAST, "java/lang/String");
        remap.visitVarInsn(ASTORE, 4);
        remap.visitVarInsn(ALOAD, 4);
        remap.visitJumpInsn(IFNULL, retOrig);
        remap.visitVarInsn(ALOAD, 4);
        remap.visitInsn(ARETURN);
        remap.visitLabel(retOrig);
        remap.visitVarInsn(ALOAD, 2);
        remap.visitInsn(ARETURN);
        remap.visitMaxs(0, 0);
        remap.visitEnd();

        // public String addMapping(String context, String className, String reference, String newReference)
        var add = cw.visitMethod(
                ACC_PUBLIC,
                "addMapping",
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                null,
                null);
        add.visitCode();
        add.visitVarInsn(ALOAD, 0);
        add.visitFieldInsn(GETFIELD, owner, "mappings", "Ljava/util/Map;");
        add.visitVarInsn(ALOAD, 2);
        add.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
        add.visitTypeInsn(CHECKCAST, "java/util/Map");
        add.visitVarInsn(ASTORE, 5);
        add.visitVarInsn(ALOAD, 5);
        add.visitVarInsn(ALOAD, 3);
        add.visitVarInsn(ALOAD, 4);
        add.visitMethodInsn(
                INVOKEINTERFACE,
                "java/util/Map",
                "put",
                "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                true);
        add.visitTypeInsn(CHECKCAST, "java/lang/String");
        add.visitInsn(ARETURN);
        add.visitMaxs(0, 0);
        add.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildSyntheticMixinInfoClass(boolean slowReload) {
        String owner = "org/spongepowered/asm/mixin/transformer/MixinInfo";
        String stateDesc = "Lorg/spongepowered/asm/mixin/transformer/MixinInfo$State;";
        String cnInternal = String.join("/", "org", "objectweb", "asm", "tree", "ClassNode");
        String cnDesc = "L" + cnInternal + ";";
        String probeInternal = ConcurrentReloadProbe.class.getName().replace('.', '/');

        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V17, ACC_PUBLIC, owner, null, "java/lang/Object", null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "className", "Ljava/lang/String;", null, null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "targetClassNames", "Ljava/util/List;", null, null);
        cw.visitField(ACC_PRIVATE, "pendingState", stateDesc, null, null);
        cw.visitField(ACC_PRIVATE, "state", stateDesc, null, null);

        var ctor = cw.visitMethod(ACC_PUBLIC, "<init>", "(Ljava/lang/String;Ljava/util/List;)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 1);
        ctor.visitFieldInsn(PUTFIELD, owner, "className", "Ljava/lang/String;");
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 2);
        ctor.visitFieldInsn(PUTFIELD, owner, "targetClassNames", "Ljava/util/List;");
        ctor.visitInsn(RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();

        var getName = cw.visitMethod(ACC_PUBLIC, "getClassName", "()Ljava/lang/String;", null, null);
        getName.visitCode();
        getName.visitVarInsn(ALOAD, 0);
        getName.visitFieldInsn(GETFIELD, owner, "className", "Ljava/lang/String;");
        getName.visitInsn(ARETURN);
        getName.visitMaxs(0, 0);
        getName.visitEnd();

        var load = cw.visitMethod(ACC_PRIVATE, "loadMixinClass", "(Ljava/lang/String;)" + cnDesc, null, null);
        load.visitCode();
        if (slowReload) {
            load.visitMethodInsn(INVOKESTATIC, probeInternal, "slowLoad", "()" + cnDesc, false);
        } else {
            load.visitTypeInsn(NEW, cnInternal);
            load.visitInsn(DUP);
            load.visitMethodInsn(INVOKESPECIAL, cnInternal, "<init>", "()V", false);
        }
        load.visitInsn(ARETURN);
        load.visitMaxs(0, 0);
        load.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildSyntheticMixinInfoStateClass() {
        String owner = "org/spongepowered/asm/mixin/transformer/MixinInfo$State";
        String outerDesc = "Lorg/spongepowered/asm/mixin/transformer/MixinInfo;";
        String cnInternal = String.join("/", "org", "objectweb", "asm", "tree", "ClassNode");
        String cnDesc = "L" + cnInternal + ";";
        String mcnDesc = "Lorg/spongepowered/asm/mixin/transformer/MixinInfo$MixinClassNode;";

        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V17, ACC_PUBLIC, owner, null, "java/lang/Object", null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "classNode", cnDesc, null, null);
        cw.visitField(ACC_FINAL, "this$0", outerDesc, null, null);

        var ctor = cw.visitMethod(ACC_PUBLIC, "<init>", "(" + outerDesc + cnDesc + ")V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 1);
        ctor.visitFieldInsn(PUTFIELD, owner, "this$0", outerDesc);
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 2);
        ctor.visitFieldInsn(PUTFIELD, owner, "classNode", cnDesc);
        ctor.visitInsn(RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();

        var getCn = cw.visitMethod(0, "getClassNode", "()" + cnDesc, null, null);
        getCn.visitCode();
        getCn.visitVarInsn(ALOAD, 0);
        getCn.visitFieldInsn(GETFIELD, owner, "classNode", cnDesc);
        getCn.visitInsn(ARETURN);
        getCn.visitMaxs(0, 0);
        getCn.visitEnd();

        var createCn = cw.visitMethod(0, "createClassNode", "(I)" + mcnDesc, null, null);
        createCn.visitCode();
        createCn.visitVarInsn(ALOAD, 0);
        createCn.visitFieldInsn(GETFIELD, owner, "classNode", cnDesc);
        createCn.visitInsn(POP);
        createCn.visitInsn(ACONST_NULL);
        createCn.visitInsn(ARETURN);
        createCn.visitMaxs(0, 0);
        createCn.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildSyntheticReloadedStateClass() {
        String owner = "org/spongepowered/asm/mixin/transformer/MixinInfo$Reloaded";
        String superName = "org/spongepowered/asm/mixin/transformer/MixinInfo$State";
        String outerDesc = "Lorg/spongepowered/asm/mixin/transformer/MixinInfo;";
        String cnDesc = "L" + String.join("/", "org", "objectweb", "asm", "tree", "ClassNode") + ";";

        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V17, ACC_PUBLIC, owner, null, superName, null);
        var ctor = cw.visitMethod(ACC_PUBLIC, "<init>", "(" + outerDesc + cnDesc + ")V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 1);
        ctor.visitVarInsn(ALOAD, 2);
        ctor.visitMethodInsn(INVOKESPECIAL, superName, "<init>", "(" + outerDesc + cnDesc + ")V", false);
        ctor.visitInsn(RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildSyntheticMixinConfigClass() {
        String owner = "org/spongepowered/asm/mixin/transformer/MixinConfig";
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V17, ACC_PUBLIC, owner, null, "java/lang/Object", null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "unhandledTargets", "Ljava/util/Set;", null, null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "mixins", "Ljava/util/List;", null, null);

        var ctor = cw.visitMethod(ACC_PUBLIC, "<init>", "(Ljava/util/Set;Ljava/util/List;)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 1);
        ctor.visitFieldInsn(PUTFIELD, owner, "unhandledTargets", "Ljava/util/Set;");
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 2);
        ctor.visitFieldInsn(PUTFIELD, owner, "mixins", "Ljava/util/List;");
        ctor.visitInsn(RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    void classInfoPatcherSynchronizesCacheAndCleanerEvictsHelpersAndTrimsAppliedFrames() throws Exception {
        ClassInfoPatcher patcher = new ClassInfoPatcher();
        byte[] patchedClassInfo = patcher.patch(getClass().getClassLoader(), buildSyntheticClassInfoClass());
        assertNotNull(patchedClassInfo);

        MultiClassLoader loader = new MultiClassLoader(getClass().getClassLoader());
        loader.define("org.spongepowered.asm.mixin.transformer.ClassInfo$Method", buildSyntheticClassInfoMethodClass());
        loader.define(
                "org.spongepowered.asm.mixin.transformer.ClassInfo$InterfaceMethod",
                buildSyntheticClassInfoInterfaceMethodClass());
        loader.define("org.spongepowered.asm.mixin.transformer.ClassInfo", patchedClassInfo);

        Class<?> classInfoCls = loader.loadClass("org.spongepowered.asm.mixin.transformer.ClassInfo");
        Class<?> methodCls = loader.loadClass("org.spongepowered.asm.mixin.transformer.ClassInfo$Method");
        Class<?> ifaceMethodCls = loader.loadClass("org.spongepowered.asm.mixin.transformer.ClassInfo$InterfaceMethod");

        Field cacheField = classInfoCls.getDeclaredField("cache");
        cacheField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> cache = (Map<String, Object>) cacheField.get(null);
        assertTrue(cache.getClass().getName().contains("Synchronized"), "cache should be synchronized");

        var ciCtor = classInfoCls.getConstructor(boolean.class, Set.class, Set.class, Set.class);
        var mCtor = methodCls.getConstructor(List.class);
        var imCtor = ifaceMethodCls.getConstructor(List.class);

        Object helper = ciCtor.newInstance(false, new HashSet<>(), null, new HashSet<>());
        // In CleanMix 0.7.2, MixinInfo.postApply() records appliedMixins on the Mixin's own ClassInfo
        // (not on the target ClassInfo). Target ClassInfo only populates `mixins` and leaves `appliedMixins` null.
        ArrayList<Object> mixinFrames = new ArrayList<>(List.of("frame-mixin"));
        Object appliedMixinInfo = ciCtor.newInstance(
                true,
                new HashSet<>(),
                new HashSet<>(List.of("M1")),
                new HashSet<>(List.of(mCtor.newInstance(mixinFrames))));
        Object unappliedMixinInfo = ciCtor.newInstance(true, new HashSet<>(), null, new HashSet<>());

        // Use InterfaceMethod (subclass without declared frames field) as the first method in appliedTarget.
        // Target's own appliedMixins is null, matching real CleanMix runtime state.
        ArrayList<Object> appliedFrames = new ArrayList<>(List.of("f1", "f2"));
        Object appliedTarget = ciCtor.newInstance(
                false,
                new HashSet<>(List.of("M1")),
                null,
                new HashSet<>(List.of(imCtor.newInstance(appliedFrames))));
        // Prepared-but-unapplied target (even if missing from unhandledInternalNames) must keep frames!
        ArrayList<Object> preparedOnlyFrames = new ArrayList<>(List.of("p1"));
        Object preparedOnlyTarget = ciCtor.newInstance(
                false,
                new HashSet<>(List.of("M3")),
                null,
                new HashSet<>(List.of(mCtor.newInstance(preparedOnlyFrames))));
        // Multi-target mixin M1 already applied to AppliedTarget, still pending on UnhandledTarget: must keep frames!
        ArrayList<Object> unhandledFrames = new ArrayList<>(List.of("u1"));
        Object unhandledTarget = ciCtor.newInstance(
                false,
                new HashSet<>(List.of("M1")),
                null,
                new HashSet<>(List.of(mCtor.newInstance(unhandledFrames))));

        cache.put("java/util/Helper", helper);
        cache.put("com/missing/NegativeEntry", null);
        cache.put("com/demo/MyMixin", appliedMixinInfo);
        cache.put("com/demo/UnappliedMixin", unappliedMixinInfo);
        cache.put("com/demo/AppliedTarget", appliedTarget);
        cache.put("com/demo/PreparedOnlyTarget", preparedOnlyTarget);
        cache.put("com/demo/UnhandledTarget", unhandledTarget);

        var stats = MixinMetadataCleaner.cleanupClassInfoCache(loader, Set.of("com/demo/UnhandledTarget"));
        assertEquals(1, stats.evictedEntries());
        assertEquals(1, stats.evictedNulls());
        assertEquals(2, stats.clearedFrames());
        assertFalse(cache.containsKey("java/util/Helper"));
        assertFalse(cache.containsKey("com/missing/NegativeEntry"));
        assertTrue(cache.containsKey("java/lang/Object"));
        assertTrue(cache.containsKey("com/demo/MyMixin"));
        assertTrue(cache.containsKey("com/demo/UnappliedMixin"));
        assertTrue(cache.containsKey("com/demo/AppliedTarget"));
        assertTrue(cache.containsKey("com/demo/PreparedOnlyTarget"));
        assertTrue(cache.containsKey("com/demo/UnhandledTarget"));
        assertEquals(1, mixinFrames.size(), "Mixin ClassInfo FrameData must remain intact");
        assertTrue(appliedFrames.isEmpty(), "Applied target InterfaceMethod FrameData should be trimmed");
        assertEquals(1, preparedOnlyFrames.size(), "Prepared-only unapplied target FrameData must remain intact");
        assertEquals(1, unhandledFrames.size(), "Unhandled target FrameData must remain intact");
    }

    @Test
    void asmDataTableCleanerRequiresVolatilePatchAndClearsSafely() throws Exception {
        class UnpatchedAsmDataTable {
            Map<Object, Object> containerAnnotationData = new HashMap<>(Map.of("modA", "data"));
        }
        UnpatchedAsmDataTable unpatched = new UnpatchedAsmDataTable();
        assertFalse(
                MixinMetadataCleaner.clearAsmDataTableContainerCache(unpatched),
                "Must fail closed when containerAnnotationData is not volatile and StellarCore ref is absent");
        assertNotNull(unpatched.containerAnnotationData);

        // StellarCore active: containerAnnotationData remains non-volatile alongside stellar_core$atomicRef;
        // cleaner must skip without mutating either field or falsely reporting memory freed.
        class StellarCoreAsmDataTable {
            Map<Object, Object> containerAnnotationData = new HashMap<>(Map.of("modA", "shared"));
            java.util.concurrent.atomic.AtomicReference<Object> stellar_core$atomicRef =
                    new java.util.concurrent.atomic.AtomicReference<>(containerAnnotationData);
        }
        StellarCoreAsmDataTable stellar = new StellarCoreAsmDataTable();
        assertFalse(
                MixinMetadataCleaner.clearAsmDataTableContainerCache(stellar),
                "Must skip cleanly when StellarCore MixinASMDataTable retains non-volatile containerAnnotationData");
        assertNotNull(stellar.containerAnnotationData);
        assertSame(stellar.containerAnnotationData, stellar.stellar_core$atomicRef.get());

        // Real AsmDataTablePatcher bytecode test: patch -> build -> clear -> rebuild
        AsmDataTablePatcher patcher = new AsmDataTablePatcher();
        assertNull(
                patcher.patch(getClass().getClassLoader(), buildSyntheticAsmDataTableClass(true)),
                "AsmDataTablePatcher should skip cleanly when StellarCore atomicRef field is present");

        byte[] patchedBytes = patcher.patch(getClass().getClassLoader(), buildSyntheticAsmDataTableClass(false));
        assertNotNull(patchedBytes);

        MultiClassLoader loader = new MultiClassLoader(getClass().getClassLoader());
        loader.define("net.minecraftforge.fml.common.ModContainer", buildEmptyInterface("net/minecraftforge/fml/common/ModContainer"));
        loader.define("com.google.common.collect.SetMultimap", buildEmptyInterface("com/google/common/collect/SetMultimap"));
        loader.define("net.minecraftforge.fml.common.discovery.ASMDataTable", patchedBytes);

        Class<?> modContainerCls = loader.loadClass("net.minecraftforge.fml.common.ModContainer");
        Class<?> tableCls = loader.loadClass("net.minecraftforge.fml.common.discovery.ASMDataTable");
        Field containerField = tableCls.getDeclaredField("containerAnnotationData");
        containerField.setAccessible(true);
        assertTrue(Modifier.isVolatile(containerField.getModifiers()), "containerAnnotationData must be volatile");

        Field buildsField = tableCls.getDeclaredField("builds");
        buildsField.setAccessible(true);
        Method getAnnotationsFor = tableCls.getMethod("getAnnotationsFor", modContainerCls);

        Object table = tableCls.getDeclaredConstructor().newInstance();
        getAnnotationsFor.invoke(table, new Object[] {null});
        assertEquals(1, buildsField.getInt(table));
        assertNotNull(containerField.get(table));

        // Second call uses cached map
        getAnnotationsFor.invoke(table, new Object[] {null});
        assertEquals(1, buildsField.getInt(table));

        // Clear cache and verify next call transparently rebuilds it
        assertTrue(MixinMetadataCleaner.clearAsmDataTableContainerCache(table));
        assertNull(containerField.get(table));
        assertFalse(MixinMetadataCleaner.clearAsmDataTableContainerCache(table));

        getAnnotationsFor.invoke(table, new Object[] {null});
        assertEquals(2, buildsField.getInt(table));
        assertNotNull(containerField.get(table));
    }

    private static byte[] buildEmptyInterface(String internalName) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(V17, ACC_PUBLIC | ACC_INTERFACE | ACC_ABSTRACT, internalName, null, "java/lang/Object", null);
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildSyntheticAsmDataTableClass(boolean withStellarAtomicRef) {
        String owner = "net/minecraftforge/fml/common/discovery/ASMDataTable";
        String modContainer = "net/minecraftforge/fml/common/ModContainer";
        String setMultimap = "com/google/common/collect/SetMultimap";
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V17, ACC_PUBLIC, owner, null, "java/lang/Object", null);
        cw.visitField(ACC_PRIVATE, "containerAnnotationData", "Ljava/util/Map;", null, null);
        cw.visitField(ACC_PUBLIC, "builds", "I", null, null);
        if (withStellarAtomicRef) {
            cw.visitField(
                    ACC_PRIVATE | ACC_FINAL,
                    "stellar_core$atomicRef",
                    "Ljava/util/concurrent/atomic/AtomicReference;",
                    null,
                    null);
        }

        var ctor = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();

        var m = cw.visitMethod(
                ACC_PUBLIC, "getAnnotationsFor", "(L" + modContainer + ";)L" + setMultimap + ";", null, null);
        m.visitCode();
        Label alreadyBuilt = new Label();
        m.visitVarInsn(ALOAD, 0);
        m.visitFieldInsn(GETFIELD, owner, "containerAnnotationData", "Ljava/util/Map;");
        m.visitJumpInsn(IFNONNULL, alreadyBuilt);
        m.visitVarInsn(ALOAD, 0);
        m.visitInsn(DUP);
        m.visitFieldInsn(GETFIELD, owner, "builds", "I");
        m.visitInsn(ICONST_1);
        m.visitInsn(IADD);
        m.visitFieldInsn(PUTFIELD, owner, "builds", "I");
        m.visitVarInsn(ALOAD, 0);
        m.visitTypeInsn(NEW, "java/util/HashMap");
        m.visitInsn(DUP);
        m.visitMethodInsn(INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false);
        m.visitFieldInsn(PUTFIELD, owner, "containerAnnotationData", "Ljava/util/Map;");
        m.visitLabel(alreadyBuilt);
        m.visitVarInsn(ALOAD, 0);
        m.visitFieldInsn(GETFIELD, owner, "containerAnnotationData", "Ljava/util/Map;");
        m.visitVarInsn(ALOAD, 1);
        m.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true);
        m.visitTypeInsn(CHECKCAST, setMultimap);
        m.visitInsn(ARETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildSyntheticClassInfoInterfaceMethodClass() {
        String superOwner = "org/spongepowered/asm/mixin/transformer/ClassInfo$Method";
        String owner = "org/spongepowered/asm/mixin/transformer/ClassInfo$InterfaceMethod";
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V17, ACC_PUBLIC, owner, null, superOwner, null);
        var ctor = cw.visitMethod(ACC_PUBLIC, "<init>", "(Ljava/util/List;)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 1);
        ctor.visitMethodInsn(INVOKESPECIAL, superOwner, "<init>", "(Ljava/util/List;)V", false);
        ctor.visitInsn(RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildSyntheticClassInfoMethodClass() {
        String owner = "org/spongepowered/asm/mixin/transformer/ClassInfo$Method";
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V17, ACC_PUBLIC, owner, null, "java/lang/Object", null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "frames", "Ljava/util/List;", null, null);
        var ctor = cw.visitMethod(ACC_PUBLIC, "<init>", "(Ljava/util/List;)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 1);
        ctor.visitFieldInsn(PUTFIELD, owner, "frames", "Ljava/util/List;");
        ctor.visitInsn(RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildSyntheticClassInfoClass() {
        String owner = "org/spongepowered/asm/mixin/transformer/ClassInfo";
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(V17, ACC_PUBLIC | ACC_FINAL, owner, null, "java/lang/Object", null);
        cw.visitField(ACC_PRIVATE | ACC_STATIC | ACC_FINAL, "cache", "Ljava/util/Map;", null, null);
        cw.visitField(ACC_PRIVATE | ACC_STATIC | ACC_FINAL, "OBJECT", "L" + owner + ";", null, null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "isMixin", "Z", null, null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "mixins", "Ljava/util/Set;", null, null);
        cw.visitField(ACC_PRIVATE, "appliedMixins", "Ljava/util/Set;", null, null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "methods", "Ljava/util/Set;", null, null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "initialisers", "Ljava/util/Set;", null, null);

        var ctor = cw.visitMethod(
                ACC_PUBLIC, "<init>", "(ZLjava/util/Set;Ljava/util/Set;Ljava/util/Set;)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ILOAD, 1);
        ctor.visitFieldInsn(PUTFIELD, owner, "isMixin", "Z");
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 2);
        ctor.visitFieldInsn(PUTFIELD, owner, "mixins", "Ljava/util/Set;");
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 3);
        ctor.visitFieldInsn(PUTFIELD, owner, "appliedMixins", "Ljava/util/Set;");
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 4);
        ctor.visitFieldInsn(PUTFIELD, owner, "methods", "Ljava/util/Set;");
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitMethodInsn(INVOKESTATIC, "java/util/Collections", "emptySet", "()Ljava/util/Set;", false);
        ctor.visitFieldInsn(PUTFIELD, owner, "initialisers", "Ljava/util/Set;");
        ctor.visitInsn(RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();

        var inv = cw.visitMethod(
                ACC_PRIVATE | ACC_STATIC, "invalidateReferences", "(L" + owner + ";Ljava/lang/String;)V", null, null);
        inv.visitCode();
        inv.visitInsn(RETURN);
        inv.visitMaxs(0, 0);
        inv.visitEnd();

        var clinit = cw.visitMethod(ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.visitCode();
        clinit.visitTypeInsn(NEW, "java/util/HashMap");
        clinit.visitInsn(DUP);
        clinit.visitMethodInsn(INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false);
        clinit.visitFieldInsn(PUTSTATIC, owner, "cache", "Ljava/util/Map;");
        clinit.visitTypeInsn(NEW, owner);
        clinit.visitInsn(DUP);
        clinit.visitInsn(ICONST_0);
        clinit.visitMethodInsn(INVOKESTATIC, "java/util/Collections", "emptySet", "()Ljava/util/Set;", false);
        clinit.visitInsn(ACONST_NULL);
        clinit.visitMethodInsn(INVOKESTATIC, "java/util/Collections", "emptySet", "()Ljava/util/Set;", false);
        clinit.visitMethodInsn(
                INVOKESPECIAL, owner, "<init>", "(ZLjava/util/Set;Ljava/util/Set;Ljava/util/Set;)V", false);
        clinit.visitFieldInsn(PUTSTATIC, owner, "OBJECT", "L" + owner + ";");
        clinit.visitFieldInsn(GETSTATIC, owner, "cache", "Ljava/util/Map;");
        clinit.visitLdcInsn("java/lang/Object");
        clinit.visitFieldInsn(GETSTATIC, owner, "OBJECT", "L" + owner + ";");
        clinit.visitMethodInsn(
                INVOKEINTERFACE, "java/util/Map", "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true);
        clinit.visitInsn(POP);
        clinit.visitInsn(RETURN);
        clinit.visitMaxs(0, 0);
        clinit.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static final class SingleClassLoader extends ClassLoader {
        private final String targetName;
        private final byte[] bytes;

        SingleClassLoader(String targetName, byte[] bytes, ClassLoader parent) {
            super(parent);
            this.targetName = targetName;
            this.bytes = bytes;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (targetName.equals(name)) {
                Class<?> existing = findLoadedClass(name);
                if (existing == null) {
                    existing = defineClass(name, bytes, 0, bytes.length);
                }
                if (resolve) {
                    resolveClass(existing);
                }
                return existing;
            }
            return super.loadClass(name, resolve);
        }
    }

    private static final class MultiClassLoader extends ClassLoader {
        private final Map<String, byte[]> defs = new HashMap<>();

        MultiClassLoader(ClassLoader parent) {
            super(parent);
        }

        void define(String name, byte[] bytes) {
            defs.put(name, bytes);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            byte[] bytes = defs.get(name);
            if (bytes != null) {
                Class<?> existing = findLoadedClass(name);
                if (existing == null) {
                    existing = defineClass(name, bytes, 0, bytes.length);
                }
                if (resolve) {
                    resolveClass(existing);
                }
                return existing;
            }
            return super.loadClass(name, resolve);
        }
    }
}
