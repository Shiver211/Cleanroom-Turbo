package com.shiver.cleanroomturbo.runtime.transform;

import com.shiver.cleanroomturbo.runtime.bytecode.DeobfRuntimeHelper;
import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.runtime.cache.PersistentByteCache;
import com.shiver.cleanroomturbo.runtime.cache.RuntimeDiskCaches;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;

import java.io.*;
import java.lang.invoke.*;
import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;

/** 有状态节点每次执行，纯节点之间缓存整段，包含无变化标记。 */
public final class TransformChainCache {
    private static final String FORGE = "net.minecraftforge.fml.common.asm.transformers.";
    private static final String ANGELICA = "com.gtnewhorizons.angelica.loading.fml.transformers.AngelicaRedirectorTransformer";
    private static final String COLOR = "com.isgk.colorblock.core.transformer.ColorBlockTransformer";
    private static final String MIXIN = "org.spongepowered.asm.mixin.transformer.Proxy";
    private static final boolean SPECULATIVE = Boolean.parseBoolean(System.getProperty("cleanroomturbo.speculativeTransforms", "true"));
    private static final Map<String,String> GUARDED = Map.of(
            FORGE + "AccessTransformer", "e343b4cb8ea8b33909b7c60947ffa62e094946637ff81ac250196478700ed331",
            FORGE + "ModAccessTransformer", "cb9b4145a0902d24eaa892f7590089cc3e6fa82f4cef4c84a6483dc0abf6d8e7",
            FORGE + "DeobfuscationTransformer", "6429827ce9ec51c477bda8eb5e73c938a90bed963c1eeeedabebb05767fb0190",
            MIXIN, "f98512c1186198aee2e62a84426db3c4e1ff46d6a180f333817568c108bf788b");
    private static final Map<String, String> PURE = Map.ofEntries(
            Map.entry(FORGE + "SoundEngineFixTransformer", "ff18fbee6467f83b9e875fb57d61211c1086c337912cf7f227652c3cde8db821"),
            Map.entry(FORGE + "EventSubscriberTransformer", "fe33fc2eef25c1529ee8f7d29e297dc0e4de202e93199c7b97a6bb75c36e1f43"),
            Map.entry(FORGE + "SideTransformer", "53e75fc567f9164987ced375780427b48ea0e2bba2c8d82f067e2fd7e1972a72"),
            Map.entry(FORGE + "MarkerTransformer", "4e6cfcb07fc52cb7ad5e79c49a5e2f53b18afba64b8be1eec67b23a6f779a163"),
            Map.entry(FORGE + "ItemBlockSpecialTransformer", "1b75fd57191217b56b531b65c1fdecbd6470b541f33cd319f7997506fbcd359f"),
            Map.entry(FORGE + "ItemBlockTransformer", "c4ccbe41f8f92a3429b3cfc2482a441a59a73137162679039aefb73764adc306"),
            Map.entry(FORGE + "ItemStackTransformer", "3e9034cfaa146ee5b4e22e9110208029c983a7ca70fafe3600935ea8354ba05c"),
            Map.entry(FORGE + "PotionEffectTransformer", "05940cb2e0535dddd5a6f4d131800062207131f7bf2db343edf9f1f34d6bd37a"),
            Map.entry(FORGE + "TerminalTransformer", "5e1384350db74dceffa7d468f96f6a9dd111de2bd472d9363ee5f76ab1967f19"),
            Map.entry(COLOR, "357cc9fd8c5707572e923b45c39c51760d7f7292f1a6d4627a84391f99600135"),
            Map.entry(ANGELICA, "80354ade743a1f9cae56d91f7a794ed2f1916724052f14525205fb79d2920f9e"));
    private static final LongAdder hits = new LongAdder(), unchangedHits = new LongAdder(), misses = new LongAdder(),
            stores = new LongAdder(), skippedNodes = new LongAdder(), liveNodes = new LongAdder(), calls = new LongAdder(), cachedCalls = new LongAdder();
    public record Stats(long hits, long unchangedHits, long misses, long stores, long skippedNodes, long liveNodes, long calls, long cachedCalls) {}
    @FunctionalInterface interface Context { String read(Object transformer) throws ReflectiveOperationException; }
    record Node(MethodHandle invoke, String implementation, String environment, Method rules, Context context,
                Field delegate, String logicalName, boolean eligible, boolean replay, boolean allowedChanges) {
        // Only direct, fingerprint-checked Forge implementations read their checkpoint without retaining it.
        boolean readOnlyReplay() {
            return eligible && replay && delegate == null && (logicalName.equals(FORGE + "AccessTransformer")
                    || logicalName.equals(FORGE + "ModAccessTransformer")
                    || logicalName.equals(FORGE + "DeobfuscationTransformer"));
        }

        TransformSnapshotCache.RuleState[] readRules(Object owner, String name, String target) throws ReflectiveOperationException {
            // Marker uses the original name. AT reads modifiers.get(transformedName).
            String key = logicalName.equals(FORGE + "MarkerTransformer") ? name : target;
            return (TransformSnapshotCache.RuleState[]) rules.invoke(owner, key);
        }
    }
    // 每个连续的可缓存区间独立校验；下标均为原链的位置，重放时不需要换算。
    record Region(int start, int end, int[] contextual, int[] mixins) {}
    record Plan(Region[] regions, int[] ends) {
        static Plan compile(Node[] nodes) {
            int[] contexts = new int[nodes.length], mixins = new int[nodes.length], ends = new int[nodes.length];
            Region[] regions = new Region[nodes.length];
            for (int i = 0; i < nodes.length;) {
                if (!nodes[i].eligible) { i++; continue; }
                int start = i, c = 0, m = 0;
                while (i < nodes.length && nodes[i].eligible) {
                    Node node = nodes[i];
                    if (node.context != null || node.rules != null) contexts[c++] = i;
                    if (node.logicalName.equals(MIXIN)) mixins[m++] = i;
                    i++;
                }
                regions[start] = new Region(start, i, Arrays.copyOf(contexts, c), Arrays.copyOf(mixins, m));
            }
            for (int i = nodes.length - 1; i >= 0; i--)
                ends[i] = !nodes[i].eligible || nodes[i].environment.isEmpty() ? i : i + 1 == nodes.length ? i + 1 : ends[i + 1];
            return new Plan(regions, ends);
        }
    }
    record Pipeline(List<?> source, Object[] instances, Object[] subjects, Node[] nodes, String signature, Plan plan) {
        Pipeline(List<?> source, Object[] instances, Object[] subjects, Node[] nodes, String signature) {
            this(source,instances,subjects,nodes,signature,Plan.compile(nodes));
        }
    }
    private static final Map<String, String> nodeStatus = new ConcurrentHashMap<>();
    public static Map<String, String> nodeStatus() { return new TreeMap<>(nodeStatus); }
    private record Pending(List<?> source, Object[] instances, CompletableFuture<Pipeline> ready) {}
    private static volatile Pending previous;
    private static final ThreadLocal<Boolean> buildingPipeline = ThreadLocal.withInitial(() -> false);
    private static final MethodType INVOKE = MethodType.methodType(byte[].class, Object.class, String.class, String.class, byte[].class);
    private static final ClassValue<MethodHandle> INVOKERS = new ClassValue<>() {
        @Override protected MethodHandle computeValue(Class<?> type) {
            try {
                Class<?> api = Class.forName("net.minecraft.launchwrapper.IClassTransformer", false, type.getClassLoader());
                return MethodHandles.publicLookup().findVirtual(api, "transform",
                        MethodType.methodType(byte[].class, String.class, String.class, byte[].class)).asType(INVOKE);
            } catch (ReflectiveOperationException e) { throw new IllegalStateException("Cannot invoke transformer " + type.getName(), e); }
        }
    };
    private static final ClassValue<CompletableFuture<Node>> NODES = new ClassValue<>() {
        @Override protected CompletableFuture<Node> computeValue(Class<?> type) {
            MethodHandle invoke = INVOKERS.get(type);
            Field delegate = null;
            Class<?> subject = type;
            if (type.getName().startsWith("$wrapper.")) {
                try {
                    delegate = field(type.getSuperclass(), "parent");
                    subject = Class.forName(type.getName().substring(9), false, type.getClassLoader());
                } catch (ReflectiveOperationException | LinkageError e) { return live(type, invoke, e); }
            }
            String logicalName = subject.getName();
            boolean replay = logicalName.endsWith("AccessTransformer") || logicalName.endsWith("DeobfuscationTransformer")
                    || logicalName.equals("pl.asie.foamfix.coremod.FoamFixTransformer") || logicalName.equals("pl.asie.foamfix.coremod.FoamFixAT");
            try {
                String expected = PURE.get(logicalName);
                boolean guarded = GUARDED.containsKey(logicalName);
                if (expected == null && !guarded && !SPECULATIVE) return live(type, invoke, "not audited");
                if (guarded && !GUARDED.get(logicalName).equals(resourceHash(subject))) return live(type, invoke, "guard mismatch");
                if (logicalName.equals(FORGE + "ModAccessTransformer") &&
                        !GUARDED.get(FORGE + "AccessTransformer").equals(resourceHash(subject.getSuperclass())))
                    return live(type, invoke, "AT mismatch");
                var implementation = PersistentTransformCache.classSourceHash(subject);
                CompletableFuture<String> environment = CompletableFuture.completedFuture("");
                Method rules = null;
                Context context = null;
                if (expected != null && expected.equals(resourceHash(subject)) &&
                        (!subject.getSuperclass().getName().equals(FORGE + "FieldRedirectTransformer") ||
                                resourceHash(subject.getSuperclass()).equals("870b5d635fda6b9ed3b9187fa50f3f3e40aa2e865a9b3e58fd60a48b46cbeda0"))) {
                    environment = PersistentTransformCache.environment(subject);
                    String ruleMethod = logicalName.endsWith("SideTransformer") ? "ct$sideRuleStates"
                            : logicalName.endsWith("MarkerTransformer") || subject.getSuperclass().getName().equals(FORGE + "FieldRedirectTransformer")
                            ? "ct$pureRuleStates" : null;
                    if (ruleMethod != null) {
                        rules = ruleMethod(subject, ruleMethod);
                        if (rules == null) return live(type, invoke, "missing rules");
                    }
                    if (logicalName.equals(COLOR)) {
                        Field debug = field(Class.forName("com.isgk.colorblock.core.ColorBlockCore", false, type.getClassLoader()), "debug");
                        context = transformer -> debug.getBoolean(null) ? null : "false";
                    } else if (logicalName.equals(ANGELICA)) {
                        ClassLoader loader = type.getClassLoader();
                        Class<?> core = Class.forName("com.gtnewhorizons.angelica.glsm.redirect.GLSMRedirector", false, loader);
                        if (!resourceHash(core).equals("5bef8e212a18254bc9dafe9c13bdbdd4ad5e8cb2371ed9cca933b08d9c6b3fa7")) return live(type, invoke, "redirector mismatch");
                        else {
                            Class<?> parser = Class.forName("com.gtnewhorizon.gtnhlib.asm.ClassConstantPoolParser", false, loader);
                            String parserHash = resourceHash(parser);
                            if (parserHash.isEmpty()) return live(type, invoke, "missing parser");
                            environment = environment.thenApply(hash -> hash.isEmpty() ? "" : hash + '/' + parserHash);
                            Field debug = field(subject, "DEBUG"), spam = field(core, "LOG_SPAM"), assertion = field(core, "ASSERT_MAIN_THREAD"), exclusions = field(subject, "exclusions");
                            Field dump = field(Class.forName("com.gtnewhorizons.angelica.loading.shared.AngelicaClassDump", true, loader), "DUMP_CLASS");
                            Method detection = Class.forName("com.gtnewhorizons.angelica.glsm.redirect.RedirectorDebugOptions", false, loader).getMethod("enableDebug");
                            context = transformer -> debug.getBoolean(null) || spam.getBoolean(null) || dump.getBoolean(null) || (boolean) detection.invoke(null)
                                    ? null : assertion.getBoolean(null) + "/" + Arrays.toString((String[]) exclusions.get(transformer));
                        }
                    }
                } else if (expected != null) return live(type, invoke, "implementation mismatch");
                if (replay && (logicalName.endsWith("AccessTransformer") || logicalName.equals("pl.asie.foamfix.coremod.FoamFixAT"))) {
                    rules = ruleMethod(subject, "ct$ruleStates");
                    if (rules == null) return live(type, invoke, "missing AT rules");
                }
                Method ruleReader = rules;
                Context reader = context;
                Field parent = delegate;
                return implementation.thenCombine(environment, (digest, env) -> {
                    boolean eligible = digest != null && (expected == null || !env.isEmpty());
                    nodeStatus.put(type.getName(), "subject=" + logicalName + ", segment=" + !env.isEmpty() + ", stable=" + eligible + ", replay=" + replay);
                    return new Node(invoke, digest, eligible ? env : "", ruleReader, reader, parent, logicalName,
                            eligible, replay, expected != null);
                });
            } catch (Exception | LinkageError e) {
                return live(type, invoke, e);
            }
        }
    };

    private TransformChainCache() {}

    private static Method ruleMethod(Class<?> owner, String name) {
        while (owner != null) {
            try { Method method = owner.getDeclaredMethod(name, String.class); method.setAccessible(true); return method; }
            catch (NoSuchMethodException e) { owner = owner.getSuperclass(); }
        }
        return null;
    }

    private static CompletableFuture<Node> live(Class<?> type, MethodHandle invoke, Object reason) {
        nodeStatus.put(type.getName(), "live: " + reason);
        if (TurboConfig.isDebug()) TurboConfig.debugLog("Live transform boundary: " + type.getName() + " (" + reason + ")");
        return CompletableFuture.completedFuture(new Node(invoke, "opaque", "", null, null, null, type.getName(), false, false, false));
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field field = owner.getDeclaredField(name); field.setAccessible(true); return field;
    }

    private static String resourceHash(Class<?> type) {
        try (InputStream in = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            return in == null ? "" : Sha256.of(in.readAllBytes());
        } catch (IOException e) { return ""; }
    }

    private static Pipeline pipeline(List<?> list) {
        Pending old = previous;
        boolean same = old != null && old.source == list && old.instances.length == list.size();
        if (same) {
            int i = 0;
            for (Object instance : list) if (old.instances[i++] != instance) { same = false; break; }
        }
        if (same) return old.ready.getNow(null);
        // 元数据会加载转换器 helper；其嵌套转换必须先走原链，不能递归构建同一 ClassValue。
        buildingPipeline.set(true);
        try {
            Object[] instances = list.toArray();
            var metadata = new ArrayList<CompletableFuture<Node>>(instances.length);
            for (Object instance : instances) metadata.add(NODES.get(instance.getClass()));
            var ready = CompletableFuture.allOf(metadata.toArray(CompletableFuture[]::new))
                    .thenCombine(RuntimeDiskCaches.agentHash(), (ignored, hash) -> hash == null ? null : assemble(list, instances, metadata, hash));
            if (RuntimeDiskCaches.chains() != null) previous = new Pending(list, instances, ready);
            return ready.getNow(null);
        } finally { buildingPipeline.remove(); }
    }

    private static Pipeline assemble(List<?> list, Object[] instances, List<CompletableFuture<Node>> metadata, String agent) {
        Object[] subjects = new Object[instances.length];
        Node[] nodes = new Node[instances.length];
        StringBuilder identity = new StringBuilder("chain-v3/").append(Runtime.version()).append('/').append(agent).append('/').append(SPECULATIVE);
        for (int i = 0; i < instances.length; i++) {
            nodes[i] = metadata.get(i).getNow(null);
            try { subjects[i] = nodes[i].delegate == null ? instances[i] : nodes[i].delegate.get(instances[i]); }
            catch (IllegalAccessException e) { return null; }
            if (subjects[i] == null || !subjects[i].getClass().getName().equals(nodes[i].logicalName)) return null;
            identity.append('/').append(instances[i].getClass().getName()).append('/').append(nodes[i].implementation)
                    .append('/').append(nodes[i].environment);
        }
        return new Pipeline(list, instances, subjects, nodes, Sha256.of(identity.toString().getBytes(StandardCharsets.UTF_8)));
    }

    static void awaitPipeline(List<?> transformers) throws Exception {
        pipeline(transformers);
        previous.ready.get(30, java.util.concurrent.TimeUnit.SECONDS);
    }

    public static byte[] run(List<?> transformers, String name, String target, byte[] bytes) throws Throwable {
        PersistentByteCache cache = RuntimeDiskCaches.chains();
        Pipeline pipeline = cache == null || buildingPipeline.get() ? null : pipeline(transformers);
        if (pipeline == null) {
            if (cache != null) CompleteTransformCache.recordBypass();
            for (Object transformer : transformers) {
                bytes = (byte[]) INVOKERS.get(transformer.getClass()).invokeExact(transformer, name, target, bytes);
            }
            return bytes;
        }
        calls.increment();
        boolean cached = false;
        int live = 0;
        for (int start = 0; start < pipeline.nodes.length;) {
            Region region = pipeline.plan.regions[start];
            if (region == null) {
                bytes = invoke(pipeline, start++, name, target, bytes, null);
                live++;
                continue;
            }
            var complete = CompleteTransformCache.prepare(pipeline, region, name, target, bytes);
            if (complete != null && complete.hit()) {
                hits.increment();
                if (complete.unchanged()) unchangedHits.increment();
                skippedNodes.add(region.end - start - complete.replayCount());
                bytes = complete.restore(name, target, bytes);
                cached = true;
                start = region.end;
                continue;
            }
            while (start < region.end) {
                int end = pipeline.plan.ends[start];
                if (end == start) {
                    bytes = invoke(pipeline, start++, name, target, bytes, complete);
                    live++;
                    continue;
                }
                // 仅首段与区间入口共享同一次快照；后续节点可能原地改写输入。
                var initial = start == region.start ? complete : null;
                String key = bytes == null ? null : key(pipeline, start, end, name, target, bytes, initial);
                byte[] saved = key == null ? null : cache.getShared(key);
                if (saved != null && saved.length > 0 && saved[0] >= 0 && saved[0] <= 2) {
                    hits.increment();
                    cached = true;
                    skippedNodes.add(end - start);
                    if (saved[0] == 0) unchangedHits.increment();
                    else bytes = saved[0] == 2 ? null : Arrays.copyOfRange(saved, 1, saved.length);
                } else {
                    byte[] before = key == null ? null : initial == null ? bytes.clone() : initial.original();
                    if (key != null) misses.increment();
                    for (int i = start; i < end; i++) bytes = invoke(pipeline, i, name, target, bytes, complete);
                    live += end - start;
                    if (key != null) {
                        cache.putOwned(key, segmentResult(before, bytes));
                        stores.increment();
                    }
                }
                start = end;
            }
            if (complete != null) complete.store(bytes);
        }
        if (live != 0) liveNodes.add(live);
        if (cached) cachedCalls.increment();
        return bytes;
    }

    private static byte[] segmentResult(byte[] before, byte[] bytes) {
        if (bytes == null) return new byte[]{2};
        if (Arrays.equals(before, bytes)) return new byte[]{0};
        byte[] result = new byte[bytes.length + 1];
        result[0] = 1;
        System.arraycopy(bytes, 0, result, 1, bytes.length);
        return result;
    }

    private static byte[] invoke(Pipeline pipeline, int index, String name, String target, byte[] bytes,
                                 CompleteTransformCache.Candidate complete) throws Throwable {
        long before = complete == null ? 0 : complete.before(index, bytes);
        byte[] result = (byte[]) pipeline.nodes[index].invoke.invokeExact(pipeline.instances[index], name, target, bytes);
        if (complete != null) complete.after(index, before, result);
        return result;
    }

    static void replay(Pipeline pipeline, int index, String name, String target, byte[] bytes) throws Throwable {
        liveNodes.increment();
        Node node = pipeline.nodes[index];
        if (!node.readOnlyReplay()) bytes = bytes.clone();
        boolean deobf = node.logicalName.equals(FORGE + "DeobfuscationTransformer");
        // 完整命中已有修复过 max_stack 的最终输出；此调用只重放状态。
        // 以当前检查点为基准，避免 canSkipDeobf 把它误判为前序改写。
        // 仍执行原转换器及其无映射证明，真正需要映射的类不会跳过。
        byte[] previousRaw=deobf?DeobfRuntimeHelper.enterTransform(bytes):null;
        try {
            byte[] ignored = (byte[]) node.invoke.invokeExact(pipeline.instances[index], name, target, bytes);
        } finally {
            if(deobf) DeobfRuntimeHelper.exitTransform(previousRaw);
        }
    }

    private static String key(Pipeline pipeline, int start, int end, String name, String target, byte[] bytes,
                              CompleteTransformCache.Candidate initial) {
        String environment = RuntimeDiskCaches.chainEnvironment();
        if (environment.isEmpty()) return null;
        try {
            var data = new ByteArrayOutputStream();
            var out = new DataOutputStream(data);
            PersistentTransformCache.writeString(out, name);
            PersistentTransformCache.writeString(out, target);
            out.writeUTF(initial == null ? Sha256.of(bytes) : initial.hash());
            for (int i = start; i < end; i++) {
                Context context = pipeline.nodes[i].context;
                if (context != null) {
                    String current = context.read(pipeline.subjects[i]);
                    if (current == null) return null;
                    out.writeInt(i); out.writeUTF(current);
                }
                Method method = pipeline.nodes[i].rules;
                if (method == null) continue;
                var rules = pipeline.nodes[i].readRules(pipeline.subjects[i], name, target);
                if (rules == null) return null; // Side 的 DEBUG 模式需要执行日志。
                out.writeInt(i);
                out.writeInt(rules.length);
                for (var rule : rules) PersistentTransformCache.writeRule(out, rule, false);
            }
            return environment + '/' + pipeline.signature + '/' + start + '-' + end + '/' + Sha256.of(data.toByteArray());
        } catch (ReflectiveOperationException | IOException e) { return null; }
    }

    public static Stats stats() { return new Stats(hits.sum(), unchangedHits.sum(), misses.sum(), stores.sum(), skippedNodes.sum(), liveNodes.sum(), calls.sum(), cachedCalls.sum()); }
    public static void release() { previous = null; }
}
