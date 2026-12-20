package com.shiver.cleanroomturbo.runtime.cache;

import com.shiver.cleanroomturbo.runtime.classloader.ArchiveResourceIndex;
import com.shiver.cleanroomturbo.runtime.transform.PersistentAnalysisProbe;
import com.shiver.cleanroomturbo.runtime.transform.PersistentTransformCache;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

/** Executed in fresh JVMs with the built, relocated javaagent and real Cleanroom libraries. */
public final class PersistentCacheProbe implements Opcodes {
    public static void main(String[] args) throws Exception {
        String phase = args[0];
        Path work = Path.of(args[1]);
        Path libraries = Path.of(args[2]);
        boolean warm = !phase.equals("cold");
        boolean changed = phase.equals("changed");
        boolean disabled = phase.equals("disabled");
        var urls = new ArrayList<URL>();
        for (String relative : new String[] {
            "com/cleanroommc/cleanroom/0.6.13-alpha/cleanroom-0.6.13-alpha.jar",
            "top/outlands/foundation/0.19.11/foundation-0.19.11.jar",
            "com/cleanroommc/cleanmix/0.7.2/cleanmix-0.7.2.jar"
        }) {
            urls.add(libraries.resolve(relative).toUri().toURL());
        }
        try (var paths = Files.walk(libraries)) {
            paths.filter(p -> p.toString().endsWith(".jar")).forEach(p -> {
                try {
                    urls.add(p.toUri().toURL());
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }
        urls.add(work.resolve("sample.jar").toUri().toURL());
        boolean foundation = args.length > 3 && args[3].equals("foundation");
        try (var bootstrap = new URLClassLoader(urls.toArray(URL[]::new), PersistentCacheProbe.class.getClassLoader());
                var game = foundation
                        ? (URLClassLoader) bootstrap
                                .loadClass("top.outlands.foundation.boot.ActualClassLoader")
                                .getConstructor(URL[].class, ClassLoader.class)
                                .newInstance(urls.toArray(URL[]::new), bootstrap)
                        : new URLClassLoader(urls.toArray(URL[]::new), PersistentCacheProbe.class.getClassLoader())) {
            if (foundation) {
                Class<?> owner =
                        game.loadClass("net.minecraftforge.fml.common.asm.transformers.SoundEngineFixTransformer");
                check(owner.getClassLoader() == game, "Transformer did not use Foundation loader");
                URL codeSourceLoc = owner.getProtectionDomain().getCodeSource().getLocation();
                check(
                        codeSourceLoc != null
                                && "jar".equals(codeSourceLoc.getProtocol())
                                && codeSourceLoc.getPath().endsWith(".jar!/"),
                        "Foundation must expose canonical per-JAR jar: CodeSource location: " + codeSourceLoc);
                var index = ArchiveResourceIndex.forLoader(game);
                RuntimeDiskCaches.awaitPreload(index);
                var cacheField = game.getClass().getDeclaredField("resourceCache");
                cacheField.setAccessible(true);
                var publicBytes = (Map<?, ?>) cacheField.get(game);
                check(
                        publicBytes.containsKey("example.Raw") == phase.equals("warm"),
                        "Raw preload did not validate the current archive");
                if (phase.equals("warm")) {
                    long reads = index.classCacheStats().reads();
                    check(game.loadClass("example.Raw").getClassLoader() == game, "Raw class did not use Foundation");
                    check(
                            index.classCacheStats().reads() == reads,
                            "Warm Foundation class definition inflated the JAR");
                }
            }
            if (!disabled) {
                RuntimeDiskCaches.transforms().awaitReady();
                PersistentAnalysisProbe.awaitEnvironment(
                        game.loadClass("net.minecraftforge.fml.common.asm.transformers.SoundEngineFixTransformer"));
            }
            long hits = PersistentTransformCache.hits();
            Class<?> side = game.loadClass("net.minecraftforge.fml.relauncher.Side");
            game.loadClass("com.cleanroommc.common.CleanroomEnvironment")
                    .getMethod("setSide", side)
                    .invoke(null, side.getField("CLIENT").get(null));

            byte[] sound = invoke(
                    game,
                    "SoundEngineFixTransformer",
                    "paulscode.sound.Source",
                    type("paulscode/sound/Source", "first", false));
            compare(work, "sound", sound, warm);
            byte[] subscriber = invoke(game, "EventSubscriberTransformer", "example.SubTarget", subscriber());
            compare(work, "subscriber", subscriber, warm);
            byte[] sided = invoke(
                    game, "SideTransformer", "example.SideTarget", type("example/SideTarget", "serverField", true));
            check(read(sided).fields.isEmpty(), "SideTransformer must remove server fields");
            compare(work, "side", sided, warm);

            for (String[] redirect : new String[][] {
                {"ItemStackTransformer", "net.minecraft.item.ItemStack", "net/minecraft/item/Item", "getItemRaw"},
                {"ItemBlockTransformer", "net.minecraft.item.ItemBlock", "net/minecraft/block/Block", "getBlockRaw"},
                {
                    "ItemBlockSpecialTransformer",
                    "net.minecraft.item.ItemBlockSpecial",
                    "net/minecraft/block/Block",
                    "getBlockRaw"
                },
                {
                    "PotionEffectTransformer",
                    "net.minecraft.potion.PotionEffect",
                    "net/minecraft/potion/Potion",
                    "getPotionRaw"
                }
            }) {
                byte[] redirected =
                        invoke(game, redirect[0], redirect[1], redirect(redirect[1], redirect[2], redirect[3]));
                compare(work, redirect[0], redirected, warm);
            }
            Class<?> markerClass = game.loadClass("net.minecraftforge.fml.common.asm.transformers.MarkerTransformer");
            Path markerRules = work.resolve("markers.txt");
            Files.writeString(markerRules, "");
            var markerCtor = markerClass.getDeclaredConstructor(String.class);
            markerCtor.setAccessible(true);
            Object marker = markerCtor.newInstance(markerRules.toString());
            Field markerField = markerClass.getDeclaredField("markers");
            markerField.setAccessible(true);
            game.loadClass("com.google.common.collect.Multimap")
                    .getMethod("put", Object.class, Object.class)
                    .invoke(
                            markerField.get(marker),
                            "example.MarkerOriginal",
                            changed ? "java/lang/Cloneable" : "java/io/Serializable");
            byte[] marked = (byte[]) markerClass
                    .getMethod("transform", String.class, String.class, byte[].class)
                    .invoke(
                            marker,
                            "example.MarkerOriginal",
                            "example.MarkerRenamed",
                            type("example/MarkerRenamed", "value", false));
            check(
                    read(marked).interfaces.getFirst().equals(changed ? "java/lang/Cloneable" : "java/io/Serializable"),
                    "Marker rule mismatch");
            if (!changed) {
                compare(work, "marker", marked, warm);
            }

            Class<?> at = game.loadClass("net.minecraftforge.fml.common.asm.transformers.AccessTransformer");
            var ctor = at.getDeclaredConstructor(Class.class);
            ctor.setAccessible(true);
            Object transformer = ctor.newInstance(at);
            var process = at.getDeclaredMethod("processATFile", game.loadClass("com.google.common.io.CharSource"));
            process.setAccessible(true);
            String access = changed ? "protected" : "public";
            Object rules = game.loadClass("com.google.common.io.CharSource")
                    .getMethod("wrap", CharSequence.class)
                    .invoke(null, access + " example.AtTarget f1\n");
            process.invoke(transformer, rules);
            byte[] raw = type("example/AtTarget", "f1", false);
            byte[] output = (byte[]) at.getMethod("transform", String.class, String.class, byte[].class)
                    .invoke(transformer, "example.AtTarget", "example.AtTarget", raw);
            check(
                    read(output).fields.getFirst().access == (changed ? ACC_PROTECTED : ACC_PUBLIC),
                    "AT access mismatch");
            var getModifiers = at.getDeclaredMethod("getModifiers");
            getModifiers.setAccessible(true);
            var multimap = game.loadClass("com.google.common.collect.Multimap");
            var actualRules = (List<?>) multimap.getMethod("get", Object.class)
                    .invoke(getModifiers.invoke(transformer), "example.AtTarget");
            Object rule = actualRules.getFirst();
            check(intField(rule, "oldAccess") == ACC_PRIVATE, "AT hit lost oldAccess");
            check(intField(rule, "newAccess") == (changed ? ACC_PROTECTED : ACC_PUBLIC), "AT hit lost newAccess");
            if (!changed) {
                compare(work, "at", output, warm);
            }

            long transformHits = PersistentTransformCache.hits() - hits;
            if (phase.equals("warm")) {
                var stats = PersistentTransformCache.stats();
                check(stats.equals(new PersistentTransformCache.Stats(9, 0, 0, 0)), stats.toString());
            }
            check(
                    transformHits == (phase.equals("cold") || disabled ? 0 : changed ? 7 : 9),
                    "Unexpected transform hit count " + transformHits);
            Path archive = work.resolve("sample.jar");
            RuntimeDiskCaches.archiveHash(
                    archive); // Await content validation, rather than relying on wall-clock sleeps.
            try (var loader = new URLClassLoader(new URL[] {archive.toUri().toURL()}, null)) {
                ArchiveResourceIndex.registerInitialUrls(loader, loader.getURLs());
                var index = ArchiveResourceIndex.forLoader(loader);
                try {
                    byte[] original = ArchiveResourceIndex.getRawClassBytesQuiet(loader, "example/Raw");
                    check(read(original).fields.getFirst().name.equals(changed ? "new" : "old"), "Stale raw bytes");
                    Arrays.fill(original, (byte) 0);
                    check(
                            read(ArchiveResourceIndex.getRawClassBytesQuiet(loader, "example/Raw"))
                                            .fields
                                            .size()
                                    == 1,
                            "Raw input ownership lost");
                    long reads = index.classCacheStats().reads();
                    check(reads == (phase.equals("warm") ? 0 : 1), "Unexpected ZIP read count " + reads);
                    System.out.println("PROBE " + phase + " transformHits=" + transformHits + " rawReads=" + reads);
                } finally {
                    index.close();
                }
            }
        }
    }

    private static byte[] invoke(ClassLoader game, String transformer, String target, byte[] input) throws Exception {
        Class<?> cls = game.loadClass("net.minecraftforge.fml.common.asm.transformers." + transformer);
        return (byte[]) cls.getMethod("transform", String.class, String.class, byte[].class)
                .invoke(cls.getConstructor().newInstance(), target, target, input);
    }

    private static void compare(Path work, String name, byte[] value, boolean warm) throws Exception {
        Path result = work.resolve(name + ".expected");
        if (warm) {
            check(Arrays.equals(Files.readAllBytes(result), value), name + " output differs across launches");
        } else {
            Files.write(result, value);
        }
    }

    public static byte[] type(String name, String field, boolean server) {
        var out = new ClassWriter(0);
        out.visit(V1_8, ACC_PUBLIC, name, null, "java/lang/Object", null);
        var f = out.visitField(ACC_PRIVATE, field, "B", null, null);
        if (server) {
            var annotation = f.visitAnnotation("Lnet/minecraftforge/fml/relauncher/SideOnly;", true);
            annotation.visitEnum("value", "Lnet/minecraftforge/fml/relauncher/Side;", "SERVER");
            annotation.visitEnd();
        }
        f.visitEnd();
        out.visitEnd();
        return out.toByteArray();
    }

    private static byte[] subscriber() {
        var out = new ClassWriter(0);
        out.visit(V1_8, ACC_PUBLIC, "example/SubTarget", null, "java/lang/Object", null);
        var method = out.visitMethod(ACC_PROTECTED, "onEvent", "()V", null, null);
        method.visitAnnotation("Lnet/minecraftforge/fml/common/eventhandler/SubscribeEvent;", true)
                .visitEnd();
        method.visitCode();
        method.visitInsn(RETURN);
        method.visitMaxs(0, 1);
        method.visitEnd();
        out.visitEnd();
        return out.toByteArray();
    }

    private static byte[] redirect(String name, String fieldType, String bypass) {
        String owner = name.replace('.', '/');
        String descriptor = "L" + fieldType + ";";
        var out = new ClassWriter(0);
        out.visit(V1_8, ACC_PUBLIC, owner, null, "java/lang/Object", null);
        out.visitField(ACC_PRIVATE, "value", descriptor, null, null).visitEnd();
        var getter = out.visitMethod(ACC_PUBLIC, "getter", "()" + descriptor, null, null);
        getter.visitCode();
        getter.visitInsn(ACONST_NULL);
        getter.visitInsn(ARETURN);
        getter.visitMaxs(1, 1);
        getter.visitEnd();
        for (String methodName : new String[] {bypass, "read"}) {
            var method = out.visitMethod(
                    ACC_PUBLIC, methodName, (methodName.equals(bypass) ? "()" : "(I)") + descriptor, null, null);
            method.visitCode();
            method.visitVarInsn(ALOAD, 0);
            method.visitFieldInsn(GETFIELD, owner, "value", descriptor);
            method.visitInsn(ARETURN);
            method.visitMaxs(1, 2);
            method.visitEnd();
        }
        out.visitEnd();
        return out.toByteArray();
    }

    private static ClassNode read(byte[] value) {
        var node = new ClassNode();
        new ClassReader(value).accept(node, 0);
        return node;
    }

    private static int intField(Object owner, String name) throws Exception {
        Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.getInt(owner);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
