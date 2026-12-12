package com.shiver.cleanroomturbo.runtime.transform;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;

import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** 保留原 JAR 的合成类/宿主隔离；实际 Mixin 目标继续执行，以保留插件和扩展回调。 */
public final class MixinCacheGuard {
    private static final Map<Class<?>, State> states = new ConcurrentHashMap<>();
    private record State(Object transformer, Object processor, Map<?, ?> synthetic, Map<?, ?> nests,
                         Method environment, Method couldTransform, Method phase, Field epoch, Field proxyPointer,
                         Field configs, Map<String, String> signatures) {}
    private static final Guard EMPTY = new Guard("", new State[0], new int[0]);
    record Guard(String context, State[] processors, int[] snapshot) {
        boolean unchanged() {
            try {
                for (int i=0; i<processors.length; i++) {
                    State state=processors[i];
                    if (state.epoch.getInt(state.processor)!=snapshot[3*i] || state.synthetic.size()!=snapshot[3*i+1]
                            || state.nests.size()!=snapshot[3*i+2] || state.proxyPointer.get(null)!=state.transformer) return false;
                }
            } catch (ReflectiveOperationException e) { return false; }
            return true;
        }
    }
    static Guard inspect(TransformChainCache.Pipeline pipeline, String target) throws ReflectiveOperationException {
        int[] indices=pipeline.plan().mixins();
        if (indices.length==0) return EMPTY;
        var context = new StringBuilder();
        State[] processors = new State[indices.length];
        int[] snapshot = new int[indices.length*3];
        String internal=target.replace('.','/');
        for (int i=0;i<indices.length;i++) {
            int index=indices[i];
            Class<?> proxy=pipeline.subjects()[index].getClass();
            State state=states.get(proxy);
            if (state!=null&&state.proxyPointer.get(null)!=state.transformer) { states.remove(proxy,state); state=null; }
            if (state==null) {
                Field proxyPointer=field(proxy,"transformer");
                Object transformer=proxyPointer.get(null);
                if (transformer==null) return null;
                Class<?> type=transformer.getClass(), loaderType=Class.forName("org.spongepowered.asm.mixin.MixinEnvironment",false,type.getClassLoader());
                Object registry=field(type,"syntheticClassRegistry").get(transformer), nest=field(type,"nestHostCoprocessor").get(transformer);
                Object processor=field(type,"processor").get(transformer);
                Field epoch;
                try { epoch=field(processor.getClass(),"ct$configEpoch"); } catch (NoSuchFieldException e) { return null; }
                state=new State(transformer,processor,(Map<?,?>)field(registry.getClass(),"classes").get(registry),
                        (Map<?,?>)field(nest.getClass(),"nestHosts").get(nest),loaderType.getMethod("getCurrentEnvironment"),
                        type.getMethod("couldTransformClass",loaderType,String.class),loaderType.getMethod("getPhase"),epoch,proxyPointer,
                        field(processor.getClass(),"configs"),new ConcurrentHashMap<>());
                states.put(proxy,state);
            }
            Object environment=state.environment.invoke(null);
            if (Boolean.TRUE.equals(state.couldTransform.invoke(state.transformer,environment,target))) return null;
            if (state.synthetic.containsKey(target)||state.synthetic.containsKey(internal)||state.nests.containsKey(target)||state.nests.containsKey(internal)) return null;
            String phase=state.phase.invoke(environment).toString();
            int epoch=state.epoch.getInt(state.processor);
            if (TurboConfig.isDebug()) {
                String local=phase+'/'+epoch;
                if (!state.signatures.containsKey(local)) {
                    var configs=(List<?>)state.configs.get(state.processor);
                    String signature=configurationFingerprint(configs);
                    state.signatures.put(local,signature);
                    TurboConfig.debugLog("Mixin context " + local + '/' + signature + ", configs=" + configs.size());
                }
            }
            // couldTransformClass 已准备当前配置并排除了目标、Mixin 包和 coprocessor。
            // 此类没有适用的 Mixin；其他类的配置准备顺序不能使它的记录失效。
            // 模组/配置变化由启动环境及 pipeline 指纹隔离，epoch 仍检查本次执行期间的变化。
            context.append(phase).append("/no-applicable-mixin-v1;");
            processors[i]=state;
            snapshot[3*i]=epoch;
            snapshot[3*i+1]=state.synthetic.size();
            snapshot[3*i+2]=state.nests.size();
        }
        return new Guard(context.toString(),processors,snapshot);
    }

    static String configurationFingerprint(List<?> configs) throws ReflectiveOperationException {
        var value=new StringBuilder("mixin-configs-v1\n");
        for (Object config:configs) {
            Method name=config.getClass().getMethod("getName"); name.setAccessible(true);
            value.append(name.invoke(config)).append('\0').append(field(config.getClass(),"mixinPackage").get(config)).append('\n');
            var mapping=(Map<?,?>)field(config.getClass(),"mixinMapping").get(config);
            for (String target:mapping.keySet().stream().map(Object::toString).sorted().toList()) {
                value.append(target).append('\0');
                for (Object mixin:(List<?>)mapping.get(target)) {
                    Method className=mixin.getClass().getMethod("getClassName"); className.setAccessible(true);
                    value.append(className.invoke(mixin)).append('\0');
                }
                value.append('\n');
            }
        }
        return Sha256.of(value.toString().getBytes(StandardCharsets.UTF_8));
    }
    private static Field field(Class<?> owner,String name) throws NoSuchFieldException {
        Field field=owner.getDeclaredField(name); field.setAccessible(true); return field;
    }
    static void release() { states.clear(); }
}
