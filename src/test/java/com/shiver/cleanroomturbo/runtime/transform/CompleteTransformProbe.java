package com.shiver.cleanroomturbo.runtime.transform;

import com.shiver.cleanroomturbo.runtime.bytecode.DeobfRuntimeHelper;
import com.shiver.cleanroomturbo.runtime.cache.PersistentCacheProbe;
import com.shiver.cleanroomturbo.runtime.cache.RuntimeDiskCaches;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;
import com.shiver.cleanroomturbo.runtime.classloader.ArchiveResourceIndex;
import com.shiver.cleanroomturbo.runtime.classloader.PreloadFixture;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

/** 在独立 JVM 验证真实缓存入口；fixture 的调用计数仅用于观察是否执行。 */
public final class CompleteTransformProbe implements Opcodes {
    public static void main(String[] args) throws Throwable {
        String phase = args[0];
        Path work = Path.of(args[1]);
        Path libraries = Path.of(args[2]);
        boolean benchmark = phase.equals("benchmark");
        Path fixtures = work.resolve("fixture-transformers.jar");
        if (!Files.exists(fixtures)) {
            createFixtures(fixtures, benchmark ? 148 : 3);
        }
        var urls = new ArrayList<URL>();
        urls.add(fixtures.toUri().toURL());
        for (String relative : List.of(
                "com/cleanroommc/cleanroom/0.6.13-alpha/cleanroom-0.6.13-alpha.jar",
                "top/outlands/foundation/0.19.11/foundation-0.19.11.jar")) {
            urls.add(libraries.resolve(relative).toUri().toURL());
        }
        try (var files = Files.walk(libraries)) {
            for (Path path : files.filter(p -> p.toString().endsWith(".jar")).toList()) {
                urls.add(path.toUri().toURL());
            }
        }
        try (var game = new URLClassLoader(urls.toArray(URL[]::new), CompleteTransformProbe.class.getClassLoader())) {
            RuntimeDiskCaches.chains().awaitReady();
            RuntimeDiskCaches.complete().awaitReady();

            Class<?> api = game.loadClass("net.minecraft.launchwrapper.IClassTransformer");
            List<Object> list = benchmark ? new LinkedList<>() : new NoIndexedList();
            int ordinary = benchmark ? 148 : 3;
            for (int i = 0; i < ordinary; i++) {
                list.add(game.loadClass("fixture.Noop" + i).getConstructor().newInstance());
            }
            Object access = game.loadClass("fixture.StateAccessTransformer")
                    .getConstructor()
                    .newInstance();
            Object deobf = game.loadClass("fixture.StateDeobfuscationTransformer")
                    .getConstructor()
                    .newInstance();
            list.add(1, access);
            list.add(deobf);
            TransformChainCache.awaitPipeline(list);

            boolean speculative = benchmark || Boolean.parseBoolean(args[3]);
            int count = benchmark ? 3000 : 5;
            byte[] raw = type("fixture/Input");
            long started = System.nanoTime();
            for (int i = 0; i < count; i++) {
                TransformChainCache.run(list, "fixture.Input" + i, "fixture.Input" + i, raw.clone());
            }
            long first = System.nanoTime();

            int expected = speculative && phase.equals("warm") ? 0 : count;
            if (!benchmark) {
                for (int i = 0; i < ordinary; i++) {
                    check(calls(list, i == 0 ? 0 : i + 1) == expected, "未知节点执行次数异常");
                }
            }
            check(counter(access) == count && counter(deobf) == count, "有状态节点必须逐次重放");

            for (int i = 0; i < count; i++) {
                TransformChainCache.run(list, "fixture.Input" + i, "fixture.Input" + i, raw.clone());
            }
            long second = System.nanoTime();
            check(counter(access) == count * 2 && counter(deobf) == count * 2, "热命中漏掉状态调用");
            if (!speculative) {
                check(calls(list, 0) == count * 2, "关闭推测缓存后仍跳过了有副作用的未知节点");
            }

            if (!benchmark) {
                verifyAccessAndInput(game, work, phase);
                verifyLiveBoundary(game, raw, phase, speculative);
                if (speculative) {
                    verifyStandaloneDeobfFallback(game, phase);
                    verifyNestedDelegatedLockClear(game, api, raw, phase);
                }
            }

            if (!benchmark && phase.equals("warm")) {
                long hits = CompleteTransformCache.stats().hits();
                byte[] different = raw.clone();
                different[different.length - 1] ^= 1;
                TransformChainCache.run(list, "fixture.Input0", "fixture.Input0", different);
                check(CompleteTransformCache.stats().hits() == hits, "修改输入仍命中旧条目");

                Object[] reordered = list.toArray();
                list.set(0, reordered[1]);
                list.set(1, reordered[0]);
                TransformChainCache.run(list, "fixture.Input1", "fixture.Input1", raw.clone());
                check(CompleteTransformCache.stats().hits() == hits, "同长度重排未失效");

                // 未审计节点原地改写输出应被检测，不能把它判成无变化。
                Object mutator =
                        game.loadClass("fixture.Mutator").getConstructor().newInstance();
                var changing = new NoIndexedList();
                changing.add(mutator);
                TransformChainCache.run(changing, "fixture.Change", "fixture.Change", raw.clone());
                TransformChainCache.run(changing, "fixture.Change", "fixture.Change", raw.clone());
                check(counter(mutator) == 2, "原地改写被误判成可缓存");

                verifyWrappedForge(game, api, raw);
                verifyDeobfReplay(game, api);
            }

            System.out.printf(
                    Locale.ROOT,
                    "COMPLETE %s firstMs=%.3f secondMs=%.3f nodes=%d classes=%d%n",
                    phase,
                    (first - started) / 1e6,
                    (second - first) / 1e6,
                    list.size(),
                    count);
            if (!benchmark) {
                System.out.println(CompleteTransformCache.stats());
            }
            RuntimeDiskCaches.close();
        }
    }

    private static void verifyNestedDelegatedLockClear(ClassLoader game, Class<?> api, byte[] raw, String phase)
            throws Throwable {
        Class<?> legacyApi = game.loadClass("org.spongepowered.asm.service.ILegacyClassTransformer");
        Class<?> handleClass = game.loadClass("org.spongepowered.asm.service.mojang.LegacyTransformerHandle");
        Object innerNoop = game.loadClass("fixture.Noop2").getConstructor().newInstance();
        Object innerHandle = handleClass.getConstructor(api).newInstance(innerNoop);
        List<Object> innerChain = List.of(innerHandle);
        TransformChainCache.awaitDelegatedPipeline(innerChain);

        var lock = new NestedReEntranceLock();
        var provider = new NestedExclusionProvider();
        Object outer = Proxy.newProxyInstance(game, new Class<?>[] {legacyApi}, (proxy, method, args) -> {
            if ("getName".equals(method.getName())) {
                return "Outer";
            }
            if ("transformClassBytes".equals(method.getName())) {
                lock.push().check();
                try {
                    TransformChainCache.runDelegatedLegacy(
                            innerChain, lock, provider, "fixture.DelegatedInner", "fixture.DelegatedInner", raw.clone());
                } finally {
                    lock.pop();
                }
                return args[2];
            }
            throw new AssertionError("Unexpected method: " + method);
        });
        List<Object> outerChain = List.of(outer);

        long hitsBefore = CompleteTransformCache.stats().hits();
        int innerCallsBefore = counter(innerNoop);
        lock.push().check();
        try {
            TransformChainCache.runDelegatedLegacy(
                    outerChain, lock, provider, "fixture.DelegatedOuter", "fixture.DelegatedOuter", raw.clone());
        } finally {
            lock.pop();
        }
        check(provider.excluded.isEmpty(), phase + " 嵌套委托调用误排除了外层转换器: " + provider.excluded);
        check(!lock.isSet(), phase + " 嵌套委托调用后残留重入标记");
        if (phase.equals("warm")) {
            check(CompleteTransformCache.stats().hits() == hitsBefore + 1, "warm 阶段嵌套委托链未命中整链缓存");
            check(counter(innerNoop) == innerCallsBefore, "warm 阶段整链命中仍执行了内层转换器");
        } else {
            check(counter(innerNoop) == innerCallsBefore + 1, "cold 阶段嵌套委托链未执行内层转换器");
            // Same-JVM warm hit right after cold store must also clear the lock cleanly.
            long hitsWarm = CompleteTransformCache.stats().hits();
            lock.push().check();
            try {
                TransformChainCache.runDelegatedLegacy(
                        outerChain, lock, provider, "fixture.DelegatedOuter", "fixture.DelegatedOuter", raw.clone());
            } finally {
                lock.pop();
            }
            check(provider.excluded.isEmpty(), "同进程二次嵌套热命中误排除了外层转换器: " + provider.excluded);
            check(!lock.isSet(), "同进程二次嵌套热命中残留重入标记");
            check(CompleteTransformCache.stats().hits() == hitsWarm + 1, "同进程二次嵌套未命中整链缓存");
            check(counter(innerNoop) == innerCallsBefore + 1, "同进程二次嵌套热命中仍执行了内层转换器");
        }
    }

    public static final class NestedReEntranceLock {
        private int depth;
        private boolean set;

        public NestedReEntranceLock push() {
            depth++;
            return this;
        }

        public NestedReEntranceLock pop() {
            depth--;
            return this;
        }

        public NestedReEntranceLock check() {
            if (depth >= 2) {
                set = true;
            }
            return this;
        }

        public NestedReEntranceLock clear() {
            set = false;
            return this;
        }

        public boolean isSet() {
            return set;
        }
    }

    public static final class NestedExclusionProvider {
        final List<String> excluded = new ArrayList<>();

        public void addTransformerExclusion(String name) {
            excluded.add(name);
        }
    }

    private static void verifyLiveBoundary(ClassLoader game, byte[] raw, String phase, boolean speculative)
            throws Throwable {
        Object prefix = game.loadClass("fixture.Noop0").getConstructor().newInstance();
        Object suffix = game.loadClass("fixture.Noop1").getConstructor().newInstance();
        Object state = game.loadClass("fixture.StateAccessTransformer")
                .getConstructor()
                .newInstance();
        // 缺少规则读取方法的节点必须每次执行，即使推测缓存已开启。
        Object live = game.loadClass("fixture.BoundaryAccessTransformer")
                .getConstructor()
                .newInstance();
        var chain = List.of(prefix, live, state, suffix);
        TransformChainCache.awaitPipeline(chain);
        int before = counter(prefix);
        int after = counter(suffix);
        int replays = counter(state);
        for (int i = 0; i < 4; i++) {
            live.getClass().getField("mask").setInt(null, i & 1);
            byte[] result = TransformChainCache.run(chain, "fixture.Split", "fixture.Split", raw.clone());
            check(result[0] == (byte) (raw[0] ^ (i & 1)), "实时节点的原地改写丢失");
        }
        check(counter(live) == 4 && counter(state) == replays + 4, "分区漏调了实时节点或重放节点");
        if (!speculative) {
            check(counter(prefix) == before + 4 && counter(suffix) == after + 4, "关闭推测缓存后仍跳过了未审计节点");
        } else {
            boolean warm = phase.equals("warm");
            check(counter(prefix) == before + (warm ? 0 : 1), "实时节点阻止了前段复用");
            check(counter(suffix) == after + (warm ? 0 : 2), "后段没有按实际输入复用");
        }
    }

    private static void verifyAccessAndInput(ClassLoader game, Path work, String phase) throws Throwable {
        Class<?> at = game.loadClass("net.minecraftforge.fml.common.asm.transformers.AccessTransformer");
        var ctor = at.getDeclaredConstructor(Class.class);
        ctor.setAccessible(true);
        var source = game.loadClass("com.google.common.io.CharSource");
        var process = at.getDeclaredMethod("processATFile", source);
        process.setAccessible(true);
        String name = "example.AtTarget";
        byte[] raw = PersistentCacheProbe.type("example/AtTarget", "f1", false);
        Path jar = work.resolve("preload.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            write(out, "example/AtTarget", raw);
        }
        for (String access : List.of("public", "protected")) {
            Object transformer = ctor.newInstance(at);
            process.invoke(
                    transformer,
                    source.getMethod("wrap", CharSequence.class).invoke(null, access + " " + name + " f1\n"));
            var chain = List.of(transformer);
            TransformChainCache.awaitPipeline(chain);
            long hits = CompleteTransformCache.stats().hits();
            byte[] output = TransformChainCache.run(chain, "obf.A", name, raw.clone());
            var node = new ClassNode();
            new ClassReader(output).accept(node, 0);
            check(
                    node.fields.getFirst().access == (access.equals("public") ? ACC_PUBLIC : ACC_PROTECTED),
                    "AT 按原名错误命中");
            check(CompleteTransformCache.stats().hits() == hits + (phase.equals("warm") ? 1 : 0), "AT 跨进程命中异常");
            try (var loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, null)) {
                ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs());
                var index = ArchiveResourceIndex.forLoader(loader);
                try {
                    var cache = RuntimeDiskCaches.rawBytes();
                    String key = Sha256.of(jar) + "/example/AtTarget.class";
                    byte[] input = PreloadFixture.preload(index, key, name, raw);
                    for (int i = 0; i < input.length - 1; i++) {
                        if (input[i] == 'f' && input[i + 1] == '1') {
                            input[i + 1] = '2';
                        }
                    }
                    byte[] result = TransformChainCache.run(chain, "obf.A", name, input);
                    var changed = new ClassNode();
                    new ClassReader(result).accept(changed, 0);
                    check(changed.fields.getFirst().name.equals("f2"), "首次使用前改写的预加载数组命中旧结果");
                    check(Arrays.equals(cache.get(key), raw), "预加载污染磁盘");
                    TransformChainCache.run(chain, "obf.A", name, raw.clone());
                } finally {
                    index.close();
                }
            }
        }
    }

    private static int calls(List<Object> list, int i) throws Exception {
        return counter(list.toArray()[i]);
    }

    private static int counter(Object instance) throws Exception {
        return instance.getClass().getField("calls").getInt(null);
    }

    private static final class NoIndexedList extends LinkedList<Object> {
        @Override
        public Object get(int i) {
            throw new AssertionError("不能按索引遍历 LinkedList");
        }
    }

    private static MethodHandle realDeobf;
    private static boolean deobfReturnedInput;
    private static boolean failDeobf;

    public static byte[] observeDeobf(Object transformer, String name, String target, byte[] bytes) throws Throwable {
        if (failDeobf) {
            throw new AssertionError("fixture deobf replay failure");
        }
        byte[] output = (byte[]) realDeobf.invokeExact(transformer, name, target, bytes);
        deobfReturnedInput = output == bytes;
        return output;
    }

    @SuppressWarnings("unchecked")
    private static void verifyDeobfGuards() {
        var writer = new ClassWriter(0);
        writer.visit(V21, ACC_PUBLIC, "proof/Child", null, "proof/Parent", new String[] {"proof/Api"});
        writer.visitField(ACC_PUBLIC, "field", "Lproof/Value;", null, null).visitEnd();
        byte[] input = writer.toByteArray();
        var classes = Map.of("obf/A", "named/A");
        DeobfRuntimeHelper.onSetup(null, classes, Map.of(), Map.of(), Map.of(), Map.of());
        check(DeobfRuntimeHelper.canSkipDeobf("proof.Child", input, false), "plain proof rejected");
        var header = DeobfRuntimeHelper.getCachedSuperHeader("proof/Child");
        check(
                header != null
                        && "proof/Parent".equals(header.superName)
                        && Arrays.equals(header.interfaces, new String[] {"proof/Api"}),
                "missing restored hierarchy");
        check(!DeobfRuntimeHelper.canSkipDeobf("proof.Child", input, true), "environment guard skipped");
        var previous = DeobfRuntimeHelper.enterTransform(input);
        try {
            check(
                    !DeobfRuntimeHelper.canSkipDeobf("proof.Child", input.clone(), false),
                    "upstream rewrite guard skipped");
        } finally {
            DeobfRuntimeHelper.exitTransform(previous);
        }
        DeobfRuntimeHelper.onSetup(
                null, Map.of("proof/Value", "changed/Value"), Map.of(), Map.of(), Map.of(), Map.of());
        check(!DeobfRuntimeHelper.canSkipDeobf("proof.Child", input, false), "stale type mapping proof");
        DeobfRuntimeHelper.onSetup(
                null, classes, Map.of(), Map.of("proof/Child", Map.of("field:I", "renamed")), Map.of(), Map.of());
        check(!DeobfRuntimeHelper.canSkipDeobf("proof.Child", input, false), "stale member mapping proof");
        var fields = new ClassWriter(0);
        fields.visit(V21, ACC_PUBLIC, "proof/Static", null, "java/lang/Object", null);
        fields.newField("net/minecraft/Owner", "field", "Lnet/minecraft/Value;");
        byte[] dynamic = fields.toByteArray();
        for (String desc : List.of("Value", "Changed")) {
            BiFunction<String, String, String> remapper = (owner, field) -> "Lnet/minecraft/" + desc + ";";
            DeobfRuntimeHelper.onSetup(remapper, classes, Map.of(), Map.of(), Map.of(), Map.of());
            check(
                    DeobfRuntimeHelper.canSkipDeobf("proof.Static", dynamic, false) == desc.equals("Value"),
                    "cached dynamic field");
        }
        DeobfRuntimeHelper.onSetup(null, Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
    }

    private static void verifyDeobfReplay(ClassLoader game, Class<?> api) throws Throwable {
        verifyDeobfGuards();
        game.loadClass("net.minecraft.launchwrapper.Launch")
                .getField("blackboard")
                .set(null, new HashMap<>(Map.of("fml.deobfuscatedEnvironment", false)));
        Object transformer = game.loadClass("net.minecraftforge.fml.common.asm.transformers.DeobfuscationTransformer")
                .getConstructor()
                .newInstance();
        Class<?> remapperType =
                game.loadClass("net.minecraftforge.fml.common.asm.transformers.deobf.FMLDeobfuscatingRemapper");
        Object remapper = remapperType.getField("INSTANCE").get(null);
        // 探针没有运行 Forge setup；为真实转换器补齐通常由 setup 创建的空表。
        for (Field field : remapperType.getDeclaredFields()) {
            if (field.getType() == Map.class) {
                field.setAccessible(true);
                if (field.get(remapper) == null) {
                    field.set(remapper, new HashMap<>());
                }
            }
        }
        MethodType invoke = MethodType.methodType(byte[].class, Object.class, String.class, String.class, byte[].class);
        realDeobf = MethodHandles.publicLookup()
                .findVirtual(
                        api, "transform", MethodType.methodType(byte[].class, String.class, String.class, byte[].class))
                .asType(invoke);
        var observer = MethodHandles.lookup().findStatic(CompleteTransformProbe.class, "observeDeobf", invoke);
        var node = new TransformChainCache.Node(
                observer,
                "",
                "",
                null,
                null,
                null,
                "net.minecraftforge.fml.common.asm.transformers.DeobfuscationTransformer",
                true,
                true,
                true);
        var pipeline = new TransformChainCache.Pipeline(
                List.of(transformer),
                new Object[] {transformer},
                new Object[] {transformer},
                new TransformChainCache.Node[] {node},
                "deobf-replay-fixture");
        DeobfRuntimeHelper.onSetup(
                null, Map.of("obf/Changed", "named/Changed"), Map.of(), Map.of(), new HashMap<>(), new HashMap<>());
        byte[] raw = type("fixture/ReplayInput");
        byte[] checkpoint = raw.clone();
        byte[] previous = DeobfRuntimeHelper.enterTransform(raw);
        try {
            check(
                    !DeobfRuntimeHelper.canSkipDeobf("fixture.ReplayInput", checkpoint, false),
                    "正常转换不能跳过前序改写后的 max_stack 修复");
            observeDeobf(transformer, "fixture.ReplayInput", "fixture.ReplayInput", checkpoint);
            check(!deobfReturnedInput, "真实 DeobfuscationTransformer 未执行正常 ASM 路径");
            TransformChainCache.replay(pipeline, 0, "fixture.ReplayInput", "fixture.ReplayInput", checkpoint);
            check(deobfReturnedInput, "缓存重放复制输入导致无映射类重新进入完整 ASM 遍历");
            check(!DeobfRuntimeHelper.canSkipDeobf("fixture.ReplayInput", checkpoint, false), "重放后未恢复外层原始输入上下文");
            var mapped = new ClassWriter(0);
            mapped.visit(V21, ACC_PUBLIC, "fixture/Mapped", null, "java/lang/Object", null);
            mapped.visitField(ACC_PUBLIC, "mapped", "Lobf/Changed;", null, null).visitEnd();
            mapped.visitEnd();
            TransformChainCache.replay(pipeline, 0, "fixture.Mapped", "fixture.Mapped", mapped.toByteArray());
            check(!deobfReturnedInput, "需要映射的字节码仍须执行真实转换器");
            failDeobf = true;
            try {
                TransformChainCache.replay(pipeline, 0, "fixture.ReplayInput", "fixture.ReplayInput", checkpoint);
                throw new AssertionError("应传播重放异常");
            } catch (AssertionError expected) {
                check(expected.getMessage().equals("fixture deobf replay failure"), "重放异常被改变");
            } finally {
                failDeobf = false;
            }
            check(!DeobfRuntimeHelper.canSkipDeobf("fixture.ReplayInput", checkpoint, false), "异常重放未恢复原始输入上下文");
            System.out.println("DEOBF_REPLAY unmapped=fast mapped=live scope=restored");
        } finally {
            DeobfRuntimeHelper.exitTransform(previous);
            DeobfRuntimeHelper.onSetup(null, Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
        }
    }

    private static void verifyStandaloneDeobfFallback(ClassLoader game, String phase) throws Throwable {
        game.loadClass("net.minecraft.launchwrapper.Launch")
                .getField("blackboard")
                .set(null, new HashMap<>(Map.of("fml.deobfuscatedEnvironment", false)));
        Object deobf = game.loadClass("net.minecraftforge.fml.common.asm.transformers.DeobfuscationTransformer")
                .getConstructor()
                .newInstance();
        Object mutator = game.loadClass("fixture.Mutator").getConstructor().newInstance();
        Field mutatorCalls = mutator.getClass().getField("calls");
        int prevCalls = mutatorCalls.getInt(null);
        mutator.getClass().getField("mask").setInt(null, 1);
        Class<?> remapperType =
                game.loadClass("net.minecraftforge.fml.common.asm.transformers.deobf.FMLDeobfuscatingRemapper");
        Object remapper = remapperType.getField("INSTANCE").get(null);
        for (Field field : remapperType.getDeclaredFields()) {
            if (field.getType() == Map.class) {
                field.setAccessible(true);
                if (field.get(remapper) == null) {
                    field.set(remapper, new HashMap<>());
                }
            }
        }
        Field biMapField = remapperType.getDeclaredField("classNameBiMap");
        biMapField.setAccessible(true);
        Object oldBiMap = biMapField.get(remapper);
        Object biMap = game.loadClass("com.google.common.collect.HashBiMap")
                .getMethod("create", Map.class)
                .invoke(null, Map.of("obf/Changed", "named/Changed"));
        biMapField.set(remapper, biMap);
        var chain = List.of(deobf, mutator);
        TransformChainCache.awaitPipeline(chain);
        Object noop = game.loadClass("fixture.Noop0").getConstructor().newInstance();
        Field noopCalls = noop.getClass().getField("calls");
        int prevNoopCalls = noopCalls.getInt(null);
        var wholeChain = List.of(deobf, noop);
        TransformChainCache.awaitPipeline(wholeChain);
        var mapped = new ClassWriter(0);
        mapped.visit(V21, ACC_PUBLIC, "fixture/StandaloneDeobf", null, "java/lang/Object", new String[] {
            "java/io/Serializable"
        });
        mapped.visitField(ACC_PUBLIC, "f", "Lobf/Changed;", null, null).visitEnd();
        mapped.visitEnd();
        byte[] input = mapped.toByteArray();
        DeobfRuntimeHelper.onSetup(
                remapper, Map.of("obf/Changed", "named/Changed"), Map.of(), Map.of(), new HashMap<>(), new HashMap<>());
        try {
            // 1. Whole-chain region containing real DeobfuscationTransformer: must hit on same mapping,
            // and invalidate when mappings change across launches.
            long hitsBeforeWhole = CompleteTransformCache.stats().hits();
            byte[] wholeOut = TransformChainCache.run(
                    wholeChain, "fixture.StandaloneDeobf", "fixture.StandaloneDeobf", input.clone());
            var wholeNode = new ClassNode();
            new ClassReader(wholeOut).accept(wholeNode, 0);
            check(
                    "Lnamed/Changed;".equals(wholeNode.fields.getFirst().desc),
                    "expected whole-chain remapped field descriptor Lnamed/Changed;");
            if (phase.equals("warm")) {
                check(
                        CompleteTransformCache.stats().hits() > hitsBeforeWhole,
                        "warm whole-chain deobf region should hit cache when mappings match");
            }

            // 2. Non-pure region (Mutator flips out[0]): whole region is non-pure so only @deobf fallback caches it.
            long beforeReplays = CompleteTransformCache.fastDeobfReplays();
            byte[] out =
                    TransformChainCache.run(chain, "fixture.StandaloneDeobf", "fixture.StandaloneDeobf", input.clone());
            check(out != null && out[0] == (byte) (input[0] ^ 1), "standalone deobf pipeline output mismatch");
            byte[] unflipped = out.clone();
            unflipped[0] ^= 1;
            var remappedNode = new ClassNode();
            new ClassReader(unflipped).accept(remappedNode, 0);
            check(
                    "Lnamed/Changed;".equals(remappedNode.fields.getFirst().desc),
                    "expected remapped field descriptor Lnamed/Changed;");
            if (phase.equals("warm")) {
                check(
                        CompleteTransformCache.fastDeobfReplays() > beforeReplays,
                        "warm non-pure region should hit standalone @deobf cache");
                var hdr = DeobfRuntimeHelper.getCachedSuperHeader("fixture/StandaloneDeobf");
                check(
                        hdr != null
                                && "java/lang/Object".equals(hdr.superName)
                                && Arrays.equals(hdr.interfaces, new String[] {"java/io/Serializable"}),
                        "standalone @deobf cache failed to replay super header");

                // Swapping the actual class mapping must invalidate BOTH whole-chain and standalone @deobf entries.
                Object swappedBiMap = game.loadClass("com.google.common.collect.HashBiMap")
                        .getMethod("create", Map.class)
                        .invoke(null, Map.of("obf/Changed", "named/WarmSwapped"));
                biMapField.set(remapper, swappedBiMap);
                DeobfRuntimeHelper.onSetup(
                        remapper,
                        Map.of("obf/Changed", "named/WarmSwapped"),
                        Map.of(),
                        Map.of(),
                        new HashMap<>(),
                        new HashMap<>());

                long hitsBeforeWholeSwap = CompleteTransformCache.stats().hits();
                byte[] swappedWholeOut = TransformChainCache.run(
                        wholeChain, "fixture.StandaloneDeobf", "fixture.StandaloneDeobf", input.clone());
                check(
                        CompleteTransformCache.stats().hits() == hitsBeforeWholeSwap,
                        "changed mapping must not hit stale whole-chain cache");
                var swappedWholeNode = new ClassNode();
                new ClassReader(swappedWholeOut).accept(swappedWholeNode, 0);
                check(
                        "Lnamed/WarmSwapped;".equals(swappedWholeNode.fields.getFirst().desc),
                        "expected updated whole-chain mapping Lnamed/WarmSwapped; instead of "
                                + swappedWholeNode.fields.getFirst().desc);

                long replaysBeforeSwap = CompleteTransformCache.fastDeobfReplays();
                byte[] swappedOut = TransformChainCache.run(
                        chain, "fixture.StandaloneDeobf", "fixture.StandaloneDeobf", input.clone());
                check(
                        CompleteTransformCache.fastDeobfReplays() == replaysBeforeSwap,
                        "changed mapping must not hit stale standalone @deobf cache");
                byte[] swappedUnflipped = swappedOut.clone();
                swappedUnflipped[0] ^= 1;
                var swappedNode = new ClassNode();
                new ClassReader(swappedUnflipped).accept(swappedNode, 0);
                check(
                        "Lnamed/WarmSwapped;".equals(swappedNode.fields.getFirst().desc),
                        "expected updated mapping Lnamed/WarmSwapped; instead of "
                                + swappedNode.fields.getFirst().desc);

                // Empty mappingFingerprint (e.g. -Dcleanroomturbo.deobf=false) must bypass whole-chain caching
                // rather than reusing stale cached mappings.
                Object noDeobfBiMap = game.loadClass("com.google.common.collect.HashBiMap")
                        .getMethod("create", Map.class)
                        .invoke(null, Map.of("obf/Changed", "named/NoDeobfFlag"));
                biMapField.set(remapper, noDeobfBiMap);
                DeobfRuntimeHelper.onSetup(null, Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
                long hitsBeforeEmptyFp = CompleteTransformCache.stats().hits();
                byte[] emptyFpOut = TransformChainCache.run(
                        wholeChain, "fixture.StandaloneDeobf", "fixture.StandaloneDeobf", input.clone());
                check(
                        CompleteTransformCache.stats().hits() == hitsBeforeEmptyFp,
                        "empty mappingFingerprint must bypass whole-chain deobf cache");
                var emptyFpNode = new ClassNode();
                new ClassReader(emptyFpOut).accept(emptyFpNode, 0);
                check(
                        "Lnamed/NoDeobfFlag;".equals(emptyFpNode.fields.getFirst().desc),
                        "expected live mapping Lnamed/NoDeobfFlag; when mappingFingerprint is empty, got "
                                + emptyFpNode.fields.getFirst().desc);
            }
        } finally {
            noopCalls.setInt(null, prevNoopCalls);
            mutatorCalls.setInt(null, prevCalls);
            biMapField.set(remapper, oldBiMap);
            DeobfRuntimeHelper.onSetup(null, Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
        }
    }

    private static void createFixtures(Path path, int count) throws Exception {
        try (var out = new JarOutputStream(Files.newOutputStream(path))) {
            for (int i = 0; i < count; i++) {
                write(out, "fixture/Noop" + i, transformer("fixture/Noop" + i, false, false));
            }
            write(out, "fixture/StateAccessTransformer", transformer("fixture/StateAccessTransformer", true, false));
            write(
                    out,
                    "fixture/StateDeobfuscationTransformer",
                    transformer("fixture/StateDeobfuscationTransformer", false, false));
            write(out, "fixture/Mutator", transformer("fixture/Mutator", false, true));
            write(
                    out,
                    "fixture/BoundaryAccessTransformer",
                    transformer("fixture/BoundaryAccessTransformer", false, true));
            write(out, "fixture/WrapperBase", wrapperBase());
            for (String name : List.of("SoundEngineFixTransformer", "EventSubscriberTransformer", "SideTransformer")) {
                String binary = "$wrapper/net/minecraftforge/fml/common/asm/transformers/" + name;
                var type = new ClassWriter(ClassWriter.COMPUTE_MAXS);
                type.visit(V21, ACC_PUBLIC, binary, null, "fixture/WrapperBase", null);
                var m = type.visitMethod(
                        ACC_PUBLIC, "<init>", "(Lnet/minecraft/launchwrapper/IClassTransformer;)V", null, null);
                m.visitCode();
                m.visitVarInsn(ALOAD, 0);
                m.visitVarInsn(ALOAD, 1);
                m.visitMethodInsn(
                        INVOKESPECIAL,
                        "fixture/WrapperBase",
                        "<init>",
                        "(Lnet/minecraft/launchwrapper/IClassTransformer;)V",
                        false);
                m.visitInsn(RETURN);
                m.visitMaxs(0, 0);
                m.visitEnd();
                type.visitEnd();
                write(out, binary, type.toByteArray());
            }
        }
    }

    private static void verifyWrappedForge(ClassLoader game, Class<?> api, byte[] raw) throws Throwable {
        Class<?> side = game.loadClass("net.minecraftforge.fml.relauncher.Side");
        game.loadClass("com.cleanroommc.common.CleanroomEnvironment")
                .getMethod("setSide", side)
                .invoke(null, side.getField("CLIENT").get(null));
        var wrapped = new NoIndexedList();
        for (String shortName : List.of("SoundEngineFixTransformer", "EventSubscriberTransformer", "SideTransformer")) {
            String name = "net.minecraftforge.fml.common.asm.transformers." + shortName;
            Object subject = game.loadClass(name).getConstructor().newInstance();
            wrapped.add(game.loadClass("$wrapper." + name).getConstructor(api).newInstance(subject));
        }
        TransformChainCache.awaitPipeline(wrapped);
        TransformChainCache.run(wrapped, "fixture.Wrapped", "fixture.Wrapped", raw.clone());
        for (Object instance : wrapped) {
            check(
                    TransformChainCache.nodeStatus()
                            .get(instance.getClass().getName())
                            .contains("segment=true"),
                    "包装后的 Forge 节点未识别");
        }
        long before = CompleteTransformCache.stats().hits();
        TransformChainCache.run(wrapped, "fixture.Wrapped", "fixture.Wrapped", raw.clone());
        check(CompleteTransformCache.stats().hits() > before, "包装后的整链未命中");
    }

    private static byte[] wrapperBase() {
        String owner = "fixture/WrapperBase";
        String api = "net/minecraft/launchwrapper/IClassTransformer";
        var type = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.visit(V21, ACC_PUBLIC, owner, null, "java/lang/Object", new String[] {api});
        type.visitField(ACC_PRIVATE | ACC_FINAL, "parent", "L" + api + ";", null, null)
                .visitEnd();
        var m = type.visitMethod(ACC_PUBLIC, "<init>", "(L" + api + ";)V", null, null);
        m.visitCode();
        m.visitVarInsn(ALOAD, 0);
        m.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        m.visitVarInsn(ALOAD, 0);
        m.visitVarInsn(ALOAD, 1);
        m.visitFieldInsn(PUTFIELD, owner, "parent", "L" + api + ";");
        m.visitInsn(RETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        m = type.visitMethod(ACC_PUBLIC, "transform", "(Ljava/lang/String;Ljava/lang/String;[B)[B", null, null);
        m.visitCode();
        m.visitVarInsn(ALOAD, 0);
        m.visitFieldInsn(GETFIELD, owner, "parent", "L" + api + ";");
        for (int i = 1; i <= 3; i++) {
            m.visitVarInsn(ALOAD, i);
        }
        m.visitMethodInsn(INVOKEINTERFACE, api, "transform", "(Ljava/lang/String;Ljava/lang/String;[B)[B", true);
        m.visitInsn(ARETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        type.visitEnd();
        return type.toByteArray();
    }

    private static void write(JarOutputStream out, String name, byte[] bytes) throws Exception {
        var entry = new JarEntry(name + ".class");
        entry.setTime(0);
        out.putNextEntry(entry);
        out.write(bytes);
        out.closeEntry();
    }

    private static byte[] transformer(String name, boolean rules, boolean mutate) {
        var out = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        out.visit(V21, ACC_PUBLIC, name, null, "java/lang/Object", new String[] {
            "net/minecraft/launchwrapper/IClassTransformer"
        });
        out.visitField(ACC_PUBLIC | ACC_STATIC, "calls", "I", null, null).visitEnd();
        var init = out.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(ALOAD, 0);
        init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        var m = out.visitMethod(ACC_PUBLIC, "transform", "(Ljava/lang/String;Ljava/lang/String;[B)[B", null, null);
        m.visitCode();
        m.visitFieldInsn(GETSTATIC, name, "calls", "I");
        m.visitInsn(ICONST_1);
        m.visitInsn(IADD);
        m.visitFieldInsn(PUTSTATIC, name, "calls", "I");
        if (mutate) {
            out.visitField(ACC_PUBLIC | ACC_STATIC, "mask", "I", null, 1).visitEnd();
            m.visitVarInsn(ALOAD, 3);
            m.visitInsn(ICONST_0);
            m.visitInsn(DUP2);
            m.visitInsn(BALOAD);
            m.visitFieldInsn(GETSTATIC, name, "mask", "I");
            m.visitInsn(IXOR);
            m.visitInsn(BASTORE);
        }
        m.visitVarInsn(ALOAD, 3);
        m.visitInsn(ARETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        if (rules) {
            m = out.visitMethod(
                    ACC_PUBLIC,
                    "ct$ruleStates",
                    "(Ljava/lang/String;)[Lcom/shiver/cleanroomturbo/runtime/transform/TransformSnapshotCache$RuleState;",
                    null,
                    null);
            m.visitCode();
            m.visitInsn(ICONST_0);
            m.visitTypeInsn(ANEWARRAY, "com/shiver/cleanroomturbo/runtime/transform/TransformSnapshotCache$RuleState");
            m.visitInsn(ARETURN);
            m.visitMaxs(0, 0);
            m.visitEnd();
        }
        out.visitEnd();
        return out.toByteArray();
    }

    private static byte[] type(String name) {
        var out = new ClassWriter(0);
        out.visit(V21, ACC_PUBLIC, name, null, "java/lang/Object", null);
        for (int i = 0; i < 80; i++) {
            out.visitField(
                            ACC_PUBLIC | ACC_STATIC | ACC_FINAL,
                            "s" + i,
                            "Ljava/lang/String;",
                            null,
                            "sample-" + i + "abcdefghijklmnopqrstuvwxyz0123456789abcdefghijklmnopqrstuvwxyz")
                    .visitEnd();
        }
        out.visitEnd();
        return out.toByteArray();
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
