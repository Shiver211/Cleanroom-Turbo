package com.shiver.cleanroomturbo.runtime.transform;

import com.shiver.cleanroomturbo.runtime.cache.RuntimeDiskCaches;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

public final class PersistentAnalysisProbe implements Opcodes {
    public static void awaitEnvironment(Class<?> type) throws Exception {
        PersistentTransformCache.environment(type).get(15, TimeUnit.SECONDS);
    }

    public static void main(String[] args) throws Exception {
        String phase = args[0];
        Path libraries = Path.of(args[1]);
        var urls = new ArrayList<URL>();
        urls.add(Path.of(args[2]).toUri().toURL());
        boolean reentrant = args.length > 3 && args[3].equals("reentrant");
        boolean chain = reentrant || args.length > 3 && args[3].equals("chain");
        for (String relative : new String[] {
            "top/outlands/foundation/0.19.11/foundation-0.19.11.jar",
            "com/cleanroommc/cleanroom/0.6.13-alpha/cleanroom-0.6.13-alpha.jar",
            "com/cleanroommc/cleanmix/0.7.2/cleanmix-0.7.2.jar"
        }) {
            urls.add(libraries.resolve(relative).toUri().toURL());
        }
        try (var files = Files.walk(libraries)) {
            files.filter(p -> p.toString().endsWith(".jar")).forEach(p -> {
                try {
                    urls.add(p.toUri().toURL());
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }
        // 真正的 Foundation 加载器暴露 jar-entry CodeSource。
        try (var bootstrap =
                        new URLClassLoader(urls.toArray(URL[]::new), PersistentAnalysisProbe.class.getClassLoader());
                var game = (URLClassLoader) bootstrap
                        .loadClass("top.outlands.foundation.boot.ActualClassLoader")
                        .getConstructor(URL[].class, ClassLoader.class)
                        .newInstance(urls.toArray(URL[]::new), bootstrap)) {
            RuntimeDiskCaches.transforms().awaitReady();
            if (chain) {
                RuntimeDiskCaches.chains().awaitReady();
                Object redirector = game.loadClass(
                                "com.gtnewhorizons.angelica.loading.fml.transformers.AngelicaRedirectorTransformer")
                        .getConstructor()
                        .newInstance();
                var pipeline = List.of(redirector);
                var dumpLoads = new AtomicInteger();
                if (reentrant) {
                    // 真实 Foundation 在读取 helper 类时再次调用相同的转换链。
                    Object holder =
                            game.getClass().getMethod("getTransformerHolder").invoke(null);
                    var field = holder.getClass().getField("runTransformersFunction");
                    Object dispatcher = Proxy.newProxyInstance(
                            field.getType().getClassLoader(),
                            new Class<?>[] {field.getType()},
                            (proxy, method, values) -> {
                                if ("com.gtnewhorizons.angelica.loading.shared.AngelicaClassDump".equals(values[1])) {
                                    dumpLoads.incrementAndGet();
                                }
                                return TransformChainCache.run(
                                        pipeline, (String) values[0], (String) values[1], (byte[]) values[2]);
                            });
                    field.set(holder, dispatcher);
                }
                byte[] input = classBytes("org/lwjgl/opengl/GL11");
                byte[] output;
                RuntimeDiskCaches.complete().awaitReady();
                TransformChainCache.awaitPipeline(pipeline);
                long before = CompleteTransformCache.stats().hits();
                try {
                    output = TransformChainCache.run(pipeline, "example.Scan", "example.Scan", input);
                } catch (Throwable e) {
                    throw new AssertionError(e);
                }
                var node = new ClassNode();
                new ClassReader(output).accept(node, 0);
                var method = node.methods.getFirst();
                boolean redirected = false;
                for (var instruction : method.instructions) {
                    if (instruction instanceof MethodInsnNode call) {
                        redirected |= call.owner.equals("com/gtnewhorizons/angelica/glsm/GLStateManager");
                    }
                }
                if (!redirected) {
                    throw new AssertionError("完整重定向没有生效");
                }
                long expected = phase.equals("warm") ? 1 : 0;
                if (reentrant) {
                    if (dumpLoads.get() == 0) {
                        throw new AssertionError("未经过真实 helper 嵌套加载");
                    }
                    if (CompleteTransformCache.stats().hits() - before != expected) {
                        throw new AssertionError(
                                CompleteTransformCache.stats() + " " + TransformChainCache.nodeStatus());
                    }
                    if (!TransformChainCache.nodeStatus()
                            .get(redirector.getClass().getName())
                            .contains("stable=true")) {
                        throw new AssertionError(TransformChainCache.nodeStatus());
                    }
                } else if (TransformChainCache.stats().hits() != expected) {
                    throw new AssertionError(TransformChainCache.stats());
                }
                System.out.println("REDIRECT " + phase + " " + TransformChainCache.stats());
                return;
            }
            Class<?> type = game.loadClass("com.gtnewhorizons.angelica.glsm.redirect.GLSMRedirector");
            awaitEnvironment(type);
            Object transformer = type.getConstructor().newInstance();
            var scan = type.getMethod("shouldTransform", byte[].class);
            boolean plain = (boolean) scan.invoke(transformer, classBytes("java/lang/Object"));
            boolean gl = (boolean) scan.invoke(
                    transformer,
                    classBytes(phase.equals("changed") ? "org/lwjgl/opengl/GL20" : "org/lwjgl/opengl/GL11"));
            if (plain || !gl) {
                throw new AssertionError("常量池扫描结果改变: plain=" + plain + ", gl=" + gl);
            }
            long expected = phase.equals("warm") ? 2 : phase.equals("changed") ? 1 : 0;
            if (PersistentBooleanCache.stats().hits() != expected) {
                throw new AssertionError(PersistentBooleanCache.stats());
            }
            var transforms = PersistentTransformCache.stats();
            if (!transforms.equals(new PersistentTransformCache.Stats(0, 0, 0, 0))) {
                throw new AssertionError(transforms);
            }
            System.out.println("ANALYSIS " + phase + " " + PersistentBooleanCache.stats());
        }
    }

    private static byte[] classBytes(String reference) {
        var out = new ClassWriter(0);
        out.visit(V1_8, ACC_PUBLIC, "example/Scan", null, "java/lang/Object", null);
        out.visitField(ACC_PUBLIC, "reference", "L" + reference + ";", null, null)
                .visitEnd();
        var call = out.visitMethod(ACC_PUBLIC | ACC_STATIC, "call", "()V", null, null);
        call.visitCode();
        call.visitInsn(ICONST_0);
        call.visitMethodInsn(INVOKESTATIC, reference, "glBegin", "(I)V", false);
        call.visitInsn(RETURN);
        call.visitMaxs(1, 0);
        call.visitEnd();
        out.visitEnd();
        return out.toByteArray();
    }
}
