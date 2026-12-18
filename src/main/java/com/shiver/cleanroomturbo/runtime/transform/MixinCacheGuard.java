package com.shiver.cleanroomturbo.runtime.transform;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class MixinCacheGuard {
    private static final Map<Class<?>, State> states = new ConcurrentHashMap<>();
    private static final MethodType GET_OBJ_STATIC = MethodType.methodType(Object.class);
    private static final MethodType GET_OBJ = MethodType.methodType(Object.class, Object.class);
    private static final MethodType GET_INT = MethodType.methodType(int.class, Object.class);
    private static final MethodType GET_BOOL = MethodType.methodType(boolean.class, Object.class);
    private static final MethodType COULD_TRANSFORM =
            MethodType.methodType(boolean.class, Object.class, Object.class, String.class);

    private static final ClassValue<MethodHandle> IS_ACTIVE_GETTER = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> type) {
            try {
                Field f = field(type, "isActive");
                if (f.getType() == boolean.class) {
                    return MethodHandles.lookup().unreflectGetter(f).asType(GET_BOOL);
                }
            } catch (Throwable ignored) {
                // Unknown or mocked Proxy without isActive field: conservatively treat as active.
            }
            return null;
        }
    };

    /**
     * Checks whether a Mixin {@code Proxy} instance is still active.
     * In Sponge/CleanMix {@code Proxy.<init>()}, older proxy instances have {@code isActive} set to
     * {@code false} monotonically and become permanent no-ops.
     */
    static boolean isActiveProxy(Object proxySubject) {
        if (proxySubject == null) {
            return true;
        }
        MethodHandle getter = IS_ACTIVE_GETTER.get(proxySubject.getClass());
        if (getter == null) {
            return true;
        }
        try {
            return (boolean) getter.invokeExact(proxySubject);
        } catch (Throwable ignored) {
            return true;
        }
    }

    private record State(
            Object transformer,
            Object processor,
            Map<?, ?> synthetic,
            Map<?, ?> nests,
            MethodHandle environment,
            MethodHandle couldTransform,
            MethodHandle phase,
            MethodHandle epoch,
            MethodHandle proxyPointer,
            Field configs,
            Map<String, String> signatures,
            Map<Object, String> phaseContexts) {}

    private static final Guard EMPTY = new Guard("", new State[0], new int[0]);

    record Guard(String context, State[] processors, int[] snapshot) {
        boolean unchanged() {
            if (processors.length == 0) {
                return true;
            }
            try {
                for (int i = 0; i < processors.length; i++) {
                    State state = processors[i];
                    if ((int) state.epoch.invokeExact(state.processor) != snapshot[3 * i]
                            || state.synthetic.size() != snapshot[3 * i + 1]
                            || state.nests.size() != snapshot[3 * i + 2]
                            || state.proxyPointer.invokeExact() != state.transformer) {
                        return false;
                    }
                }
            } catch (Throwable e) {
                return false;
            }
            return true;
        }
    }

    static Guard inspect(TransformChainCache.Pipeline pipeline, String target, int[] indices)
            throws ReflectiveOperationException {
        if (indices.length == 0) {
            return EMPTY;
        }
        try {
            if (indices.length == 1) {
                return inspectSingle(pipeline, target, indices[0]);
            }
            var context = new StringBuilder();
            State[] processors = new State[indices.length];
            int[] snapshot = new int[indices.length * 3];
            int count = 0;
            String internal = null;
            for (int i = 0; i < indices.length; i++) {
                State state = resolveState(pipeline.subjects()[indices[i]].getClass());
                if (state == null) {
                    return null;
                }
                boolean duplicate = false;
                for (int prev = 0; prev < count; prev++) {
                    if (processors[prev].transformer == state.transformer) {
                        duplicate = true;
                        break;
                    }
                }
                if (duplicate) {
                    continue;
                }
                Object environment = state.environment.invokeExact();
                if ((boolean) state.couldTransform.invokeExact(state.transformer, environment, target)) {
                    return null;
                }
                if (!state.synthetic.isEmpty() || !state.nests.isEmpty()) {
                    if (internal == null) {
                        internal = target.replace('.', '/');
                    }
                    if (state.synthetic.containsKey(target)
                            || state.synthetic.containsKey(internal)
                            || state.nests.containsKey(target)
                            || state.nests.containsKey(internal)) {
                        return null;
                    }
                }
                Object phaseObj = state.phase.invokeExact(environment);
                String phaseCtx = phaseContext(state, phaseObj);
                int epoch = (int) state.epoch.invokeExact(state.processor);
                if (TurboConfig.isDebug()) {
                    logDebugSignature(state, phaseObj.toString(), epoch);
                }
                context.append(phaseCtx);
                processors[count] = state;
                snapshot[3 * count] = epoch;
                snapshot[3 * count + 1] = state.synthetic.size();
                snapshot[3 * count + 2] = state.nests.size();
                count++;
            }
            if (count == 0) {
                return EMPTY;
            }
            if (count < indices.length) {
                processors = Arrays.copyOf(processors, count);
                snapshot = Arrays.copyOf(snapshot, count * 3);
            }
            return new Guard(context.toString(), processors, snapshot);
        } catch (ReflectiveOperationException e) {
            throw e;
        } catch (Throwable t) {
            if (t instanceof Error err) {
                throw err;
            }
            if (t instanceof RuntimeException re) {
                throw re;
            }
            return null;
        }
    }

    private static Guard inspectSingle(TransformChainCache.Pipeline pipeline, String target, int index)
            throws Throwable {
        State state = resolveState(pipeline.subjects()[index].getClass());
        if (state == null) {
            return null;
        }
        Object environment = state.environment.invokeExact();
        if ((boolean) state.couldTransform.invokeExact(state.transformer, environment, target)) {
            return null;
        }
        if (!state.synthetic.isEmpty() || !state.nests.isEmpty()) {
            String internal = target.replace('.', '/');
            if (state.synthetic.containsKey(target)
                    || state.synthetic.containsKey(internal)
                    || state.nests.containsKey(target)
                    || state.nests.containsKey(internal)) {
                return null;
            }
        }
        Object phaseObj = state.phase.invokeExact(environment);
        String phaseCtx = phaseContext(state, phaseObj);
        int epoch = (int) state.epoch.invokeExact(state.processor);
        if (TurboConfig.isDebug()) {
            logDebugSignature(state, phaseObj.toString(), epoch);
        }
        return new Guard(phaseCtx, new State[] {state}, new int[] {epoch, state.synthetic.size(), state.nests.size()});
    }

    private static String phaseContext(State state, Object phaseObj) {
        String cached = state.phaseContexts.get(phaseObj);
        if (cached != null) {
            return cached;
        }
        // couldTransformClass 已准备当前配置并排除了目标、Mixin 包和 coprocessor。
        // 此类没有适用的 Mixin；其他类的配置准备顺序不能使它的记录失效。
        // 模组/配置变化由启动环境及 pipeline 指纹隔离，epoch 仍检查本次执行期间的变化。
        String created = phaseObj + "/no-applicable-mixin-v1;";
        state.phaseContexts.put(phaseObj, created);
        return created;
    }

    private static void logDebugSignature(State state, String phase, int epoch) throws ReflectiveOperationException {
        String local = phase + '/' + epoch;
        if (!state.signatures.containsKey(local)) {
            var configs = (List<?>) state.configs.get(state.processor);
            String signature = configurationFingerprint(configs);
            state.signatures.put(local, signature);
            TurboConfig.debugLog("Mixin context " + local + '/' + signature + ", configs=" + configs.size());
        }
    }

    private static State resolveState(Class<?> proxy) throws Throwable {
        State state = states.get(proxy);
        if (state != null) {
            if (state.proxyPointer.invokeExact() == state.transformer) {
                return state;
            }
            states.remove(proxy, state);
        }
        var lookup = MethodHandles.lookup();
        Field proxyPointerField = field(proxy, "transformer");
        MethodHandle proxyPointer = lookup.unreflectGetter(proxyPointerField).asType(GET_OBJ_STATIC);
        Object transformer = proxyPointer.invokeExact();
        if (transformer == null) {
            return null;
        }
        Class<?> type = transformer.getClass();
        Class<?> loaderType =
                Class.forName("org.spongepowered.asm.mixin.MixinEnvironment", false, type.getClassLoader());
        Object registry = field(type, "syntheticClassRegistry").get(transformer);
        Object nest = field(type, "nestHostCoprocessor").get(transformer);
        Object processor = field(type, "processor").get(transformer);
        Field epochField;
        try {
            epochField = field(processor.getClass(), "ct$configEpoch");
        } catch (NoSuchFieldException e) {
            return null;
        }

        Method envM = loaderType.getMethod("getCurrentEnvironment");
        envM.setAccessible(true);
        Method couldM = type.getMethod("couldTransformClass", loaderType, String.class);
        couldM.setAccessible(true);
        Method phaseM = loaderType.getMethod("getPhase");
        phaseM.setAccessible(true);

        state = new State(
                transformer,
                processor,
                (Map<?, ?>) field(registry.getClass(), "classes").get(registry),
                (Map<?, ?>) field(nest.getClass(), "nestHosts").get(nest),
                lookup.unreflect(envM).asType(GET_OBJ_STATIC),
                lookup.unreflect(couldM).asType(COULD_TRANSFORM),
                lookup.unreflect(phaseM).asType(GET_OBJ),
                lookup.unreflectGetter(epochField).asType(GET_INT),
                proxyPointer,
                field(processor.getClass(), "configs"),
                new ConcurrentHashMap<>(),
                new ConcurrentHashMap<>());
        states.put(proxy, state);
        return state;
    }

    static String configurationFingerprint(List<?> configs) throws ReflectiveOperationException {
        var value = new StringBuilder("mixin-configs-v1\n");
        for (Object config : configs) {
            Method name = config.getClass().getMethod("getName");
            name.setAccessible(true);
            value.append(name.invoke(config))
                    .append('\0')
                    .append(field(config.getClass(), "mixinPackage").get(config))
                    .append('\n');
            var mapping = (Map<?, ?>) field(config.getClass(), "mixinMapping").get(config);
            for (String target :
                    mapping.keySet().stream().map(Object::toString).sorted().toList()) {
                value.append(target).append('\0');
                for (Object mixin : (List<?>) mapping.get(target)) {
                    Method className = mixin.getClass().getMethod("getClassName");
                    className.setAccessible(true);
                    value.append(className.invoke(mixin)).append('\0');
                }
                value.append('\n');
            }
        }
        return Sha256.of(value.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    static void release() {
        states.clear();
    }
}
