package com.shiver.cleanroomturbo.runtime.transform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MixinCacheGuardTest {
    @Test
    void unrelatedConfigurationProgressDoesNotInvalidateOrdinaryClasses(@TempDir Path work) throws Exception {
        Path environment = work.resolve("org/spongepowered/asm/mixin/MixinEnvironment.java");
        Path proxy = work.resolve("org/spongepowered/asm/mixin/transformer/Proxy.java");
        Files.createDirectories(proxy.getParent());
        Files.writeString(environment, """
            package org.spongepowered.asm.mixin;
            public class MixinEnvironment {
                public static final MixinEnvironment current=new MixinEnvironment();
                public String phase="DEFAULT";
                public static MixinEnvironment getCurrentEnvironment() { return current; }
                public String getPhase() { return phase; }
            }
            """);
        Files.writeString(proxy, """
            package org.spongepowered.asm.mixin.transformer;
            import java.util.*;
            import org.spongepowered.asm.mixin.MixinEnvironment;
            public class Proxy {
                public static final Transformer transformer=new Transformer();
                public static class Transformer {
                    public final Registry syntheticClassRegistry=new Registry();
                    public final Nests nestHostCoprocessor=new Nests();
                    public final Processor processor=new Processor();
                    public boolean couldTransformClass(MixinEnvironment environment,String target) {
                        return processor.target.equals(target);
                    }
                }
                public static class Registry { public final Map<String,Object> classes=new HashMap<>(); }
                public static class Nests { public final Map<String,Object> nestHosts=new HashMap<>(); }
                public static class Processor {
                    public int ct$configEpoch;
                    public String target="fixture.Target";
                    public final List<Config> configs=new ArrayList<>();
                }
                public static class Config {
                    public String mixinPackage="unrelated.mixin.";
                    public final Map<String,List<Object>> mixinMapping=new HashMap<>();
                    public String getName() { return "unrelated.json"; }
                }
            }
            """);
        assertEquals(
                0,
                ToolProvider.getSystemJavaCompiler()
                        .run(null, null, null, "-d", work.toString(), environment.toString(), proxy.toString()));
        try (var loader =
                new URLClassLoader(new URL[] {work.toUri().toURL()}, getClass().getClassLoader())) {
            Class<?> proxyType = loader.loadClass("org.spongepowered.asm.mixin.transformer.Proxy");
            Object instance = proxyType.getConstructor().newInstance();
            var node = new TransformChainCache.Node(
                    null, "", "", null, null, null, proxyType.getName(), true, false, false);
            var pipeline = new TransformChainCache.Pipeline(
                    List.of(instance),
                    new Object[] {instance},
                    new Object[] {instance},
                    new TransformChainCache.Node[] {node},
                    "fixture");
            Object transformer = proxyType.getField("transformer").get(null);
            Object processor = transformer.getClass().getField("processor").get(transformer);
            int[] indices = pipeline.plan().regions()[0].mixins();
            var first = MixinCacheGuard.inspect(pipeline, "fixture.Ordinary", indices);
            assertNotNull(first);
            assertTrue(first.unchanged());
            processor.getClass().getField("ct$configEpoch").setInt(processor, 7);
            var configs =
                    (List<Object>) processor.getClass().getField("configs").get(processor);
            configs.add(loader.loadClass(proxyType.getName() + "$Config")
                    .getConstructor()
                    .newInstance());
            var second = MixinCacheGuard.inspect(pipeline, "fixture.Ordinary", indices);
            assertEquals(first.context(), second.context(), "无关配置批次不能改变普通类的持久化键");
            assertFalse(first.unchanged(), "执行期间新增配置仍须阻止保存");
            assertNull(MixinCacheGuard.inspect(pipeline, "fixture.Target", indices), "真实 Mixin 目标须实时执行");
            Object registry =
                    transformer.getClass().getField("syntheticClassRegistry").get(transformer);
            var synthetic = (Map<String, Object>)
                    registry.getClass().getField("classes").get(registry);
            synthetic.put("fixture/Generated", new Object());
            assertNull(MixinCacheGuard.inspect(pipeline, "fixture.Generated", indices));
            assertFalse(second.unchanged(), "执行期间生成类仍须阻止保存");
            Object nests =
                    transformer.getClass().getField("nestHostCoprocessor").get(transformer);
            var hosts =
                    (Map<String, Object>) nests.getClass().getField("nestHosts").get(nests);
            hosts.put("fixture/Host", new Object());
            assertNull(MixinCacheGuard.inspect(pipeline, "fixture.Host", indices));
            Class<?> environmentType = loader.loadClass("org.spongepowered.asm.mixin.MixinEnvironment");
            environmentType
                    .getField("phase")
                    .set(environmentType.getField("current").get(null), "INIT");
            assertNotEquals(
                    first.context(),
                    MixinCacheGuard.inspect(pipeline, "fixture.Ordinary", indices)
                            .context(),
                    "Mixin phase 仍须隔离");
        } finally {
            MixinCacheGuard.release();
        }
    }

    @Test
    void configurationIdentityUsesContentsAndPreservesApplicationOrder() throws Exception {
        var first = new Config("first.json", "fixture.mixin.");
        first.mixinMapping.put("fixture.B", List.of(new Mixin("fixture.mixin.B")));
        first.mixinMapping.put("fixture.A", List.of(new Mixin("fixture.mixin.A")));
        var equivalent = new Config("first.json", "fixture.mixin.");
        equivalent.mixinMapping.put("fixture.A", List.of(new Mixin("fixture.mixin.A")));
        equivalent.mixinMapping.put("fixture.B", List.of(new Mixin("fixture.mixin.B")));
        String identity = MixinCacheGuard.configurationFingerprint(List.of(first));
        assertEquals(identity, MixinCacheGuard.configurationFingerprint(List.of(equivalent)));
        equivalent.mixinMapping.put("fixture.C", List.of(new Mixin("fixture.mixin.C")));
        assertNotEquals(identity, MixinCacheGuard.configurationFingerprint(List.of(equivalent)));
        equivalent.mixinMapping.remove("fixture.C");
        equivalent.mixinMapping.put("fixture.B", List.of(new Mixin("fixture.mixin.Changed")));
        assertNotEquals(identity, MixinCacheGuard.configurationFingerprint(List.of(equivalent)));
        var second = new Config("second.json", "second.mixin.");
        assertNotEquals(
                MixinCacheGuard.configurationFingerprint(List.of(first, second)),
                MixinCacheGuard.configurationFingerprint(List.of(second, first)));
    }

    private static final class Config {
        final String name;
        final String mixinPackage;
        final Map<String, List<Mixin>> mixinMapping = new LinkedHashMap<>();

        Config(String name, String mixinPackage) {
            this.name = name;
            this.mixinPackage = mixinPackage;
        }

        public String getName() {
            return name;
        }
    }

    private record Mixin(String className) {
        public String getClassName() {
            return className;
        }
    }
}
