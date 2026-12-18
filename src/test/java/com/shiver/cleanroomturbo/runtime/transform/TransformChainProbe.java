package com.shiver.cleanroomturbo.runtime.transform;

import com.shiver.cleanroomturbo.runtime.cache.PersistentCacheProbe;
import com.shiver.cleanroomturbo.runtime.cache.RuntimeDiskCaches;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

/** 新 JVM 中运行真实 Foundation dispatcher，不启动游戏。 */
public final class TransformChainProbe {
    public static void main(String[] args) throws Throwable {
        String phase = args[0];
        Path work = Path.of(args[1]);
        Path libraries = Path.of(args[2]);
        var urls = new ArrayList<URL>();
        for (String path : List.of(
                "com/cleanroommc/cleanroom/0.6.13-alpha/cleanroom-0.6.13-alpha.jar",
                "top/outlands/foundation/0.19.11/foundation-0.19.11.jar",
                "com/cleanroommc/cleanmix/0.7.2/cleanmix-0.7.2.jar")) {
            urls.add(libraries.resolve(path).toUri().toURL());
        }
        try (var files = Files.walk(libraries)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".jar")).toList()) {
                urls.add(file.toUri().toURL());
            }
        }
        try (var game = new URLClassLoader(urls.toArray(URL[]::new), TransformChainProbe.class.getClassLoader())) {
            RuntimeDiskCaches.chains().awaitReady();
            Class<?> side = game.loadClass("net.minecraftforge.fml.relauncher.Side");
            game.loadClass("com.cleanroommc.common.CleanroomEnvironment")
                    .getMethod("setSide", side)
                    .invoke(null, side.getField("CLIENT").get(null));
            Class<?> api = game.loadClass("net.minecraft.launchwrapper.IClassTransformer");
            AtomicInteger calls = new AtomicInteger();
            Object live = Proxy.newProxyInstance(game, new Class<?>[] {api}, (proxy, method, values) -> {
                if (!method.getName().equals("transform")) {
                    return null;
                }
                calls.incrementAndGet();
                byte[] bytes = (byte[]) values[2];
                // 返回同一数组并原地修改有效类名，验证后段不能复用修改前的键。
                for (int i = 0; i + 5 <= bytes.length; i++) {
                    if (bytes[i] == 'v'
                            && bytes[i + 1] == 'a'
                            && bytes[i + 2] == 'l'
                            && bytes[i + 3] == 'u'
                            && bytes[i + 4] == 'e') {
                        bytes[i] = 'V';
                    }
                }
                return bytes;
            });
            Object sound = create(game, "SoundEngineFixTransformer");
            Object subscriber = create(game, "EventSubscriberTransformer");
            Class<?> markerType = game.loadClass("net.minecraftforge.fml.common.asm.transformers.MarkerTransformer");
            var ctor = markerType.getDeclaredConstructor(String.class);
            ctor.setAccessible(true);
            Path markerFile = work.resolve("markers.txt");
            Files.writeString(markerFile, "");
            Object marker = ctor.newInstance(markerFile.toString());
            var list = new ArrayList<>(List.of(sound, subscriber, live, create(game, "SideTransformer"), marker));
            Class<?> holder = game.loadClass("top.outlands.foundation.boot.TransformerHolder");
            holder.getField("transformers").set(null, list);
            TransformChainCache.awaitPipeline(list);
            Class<?> delegate = game.loadClass("top.outlands.foundation.TransformerDelegate");
            Method dispatch = delegate.getDeclaredMethod(
                    "lambda$fillTransformerHolder$1", String.class, String.class, byte[].class);
            dispatch.setAccessible(true);
            long before = TransformChainCache.stats().hits();
            for (String target : List.of("example.Chain", "paulscode.sound.Source")) {
                byte[] raw = PersistentCacheProbe.type(target.replace('.', '/'), "value", false);
                byte[] output = call(dispatch, target, raw);
                check(calls.get() > 0, "State node was skipped");
                check(read(output).fields.getFirst().name.equals("Value"), "In-place result lost");
                Path expected = work.resolve(target + ".expected");
                if (phase.equals("cold")) {
                    Files.write(expected, output);
                } else {
                    check(Arrays.equals(Files.readAllBytes(expected), output), "Warm output mismatch");
                }
                output[0] = 0; // 调用方修改不能污染缓存。
            }
            long initialHits = TransformChainCache.stats().hits() - before;
            check(initialHits == (phase.equals("cold") ? 0 : 4), "Initial hits=" + initialHits);
            check(calls.get() == 2, "State node must run once per class");
            long noops = TransformChainCache.stats().unchangedHits();
            if (phase.equals("warm")) {
                check(noops >= 3, "No-change records were not restored");
            }

            // 相同长度的重排必须失效。
            String reorderTarget = "example.Reorder" + phase;
            call(dispatch, reorderTarget, PersistentCacheProbe.type(reorderTarget.replace('.', '/'), "value", false));
            Collections.swap(list, 0, 1);
            long hits = TransformChainCache.stats().hits();
            call(dispatch, reorderTarget, PersistentCacheProbe.type(reorderTarget.replace('.', '/'), "value", false));
            check(TransformChainCache.stats().hits() == hits, "Reordered pipeline hit old cache");
            Collections.swap(list, 0, 1);

            // 同一个 Marker 实例更新规则，后段必须重新计算。
            Field rules = markerType.getDeclaredField("markers");
            rules.setAccessible(true);
            game.loadClass("com.google.common.collect.Multimap")
                    .getMethod("put", Object.class, Object.class)
                    .invoke(rules.get(marker), "example.Chain", "java/io/Serializable");
            byte[] marked = call(dispatch, "example.Chain", PersistentCacheProbe.type("example/Chain", "value", false));
            check(read(marked).interfaces.contains("java/io/Serializable"), "Changed marker rules reused old output");

            // 未知转换器的异常原样传播且只执行一次。
            RuntimeException failure = new RuntimeException("expected");
            AtomicInteger failures = new AtomicInteger();
            Object throwing = Proxy.newProxyInstance(game, new Class<?>[] {api}, (proxy, method, values) -> {
                failures.incrementAndGet();
                throw failure;
            });
            list.set(2, throwing);
            try {
                call(dispatch, "example.Failure", PersistentCacheProbe.type("example/Failure", "value", false));
                throw new AssertionError("Exception lost");
            } catch (RuntimeException actual) {
                check(actual == failure && failures.get() == 1, "Dispatcher retried or wrapped exception");
            }
            check(RuntimeDiskCaches.chains().stats().diskHits() == 0, "Unexpected on-demand segment read");
            RuntimeDiskCaches.close();
            System.out.println("CHAIN " + phase + " hits=" + initialHits + " liveCalls=" + calls.get());
        }
    }

    private static Object create(ClassLoader game, String name) throws Exception {
        return game.loadClass("net.minecraftforge.fml.common.asm.transformers." + name)
                .getConstructor()
                .newInstance();
    }

    private static byte[] call(Method dispatch, String name, byte[] input) throws Throwable {
        try {
            return (byte[]) dispatch.invoke(null, name, name, input);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static ClassNode read(byte[] input) {
        var node = new ClassNode();
        new ClassReader(input).accept(node, 0);
        return node;
    }

    private static void check(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}
