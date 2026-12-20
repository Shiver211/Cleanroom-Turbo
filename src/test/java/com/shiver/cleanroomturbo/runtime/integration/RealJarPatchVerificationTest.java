package com.shiver.cleanroomturbo.runtime.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.shiver.cleanroomturbo.agent.TurboClassFileTransformer;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Spliterators;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.util.CheckClassAdapter;

public class RealJarPatchVerificationTest {

    private static final Path PRISM_LIBS = Path.of(System.getenv()
            .getOrDefault(
                    "CLEANROOM_TURBO_TEST_LIBS",
                    Path.of(System.getProperty("user.home"), "AppData", "Roaming", "PrismLauncher", "libraries")
                            .toString()));
    private static final Path FOUNDATION_JAR =
            PRISM_LIBS.resolve("top/outlands/foundation/0.19.11/foundation-0.19.11.jar");
    private static final Path CLEANROOM_JAR =
            PRISM_LIBS.resolve("com/cleanroommc/cleanroom/0.6.13-alpha/cleanroom-0.6.13-alpha.jar");
    private static final Path CLEANMIX_JAR = PRISM_LIBS.resolve("com/cleanroommc/cleanmix/0.7.2/cleanmix-0.7.2.jar");

    @Test
    void verifyAllTargetPatchesAgainstRealCleanroomJars() throws Exception {
        TurboClassFileTransformer transformer = new TurboClassFileTransformer();
        try (URLClassLoader verifyLoader = gameLibraries()) {
            verifyTarget(transformer, verifyLoader, FOUNDATION_JAR, "top/outlands/foundation/boot/ActualClassLoader");
            verifyTarget(transformer, verifyLoader, FOUNDATION_JAR, "top/outlands/foundation/TransformerDelegate");
            verifyTarget(transformer, verifyLoader, CLEANROOM_JAR, "net/minecraftforge/common/config/Configuration");
            verifyTarget(transformer, verifyLoader, CLEANMIX_JAR, "org/spongepowered/asm/mixin/CleanroomUtil");
            verifyTarget(
                    transformer, verifyLoader, CLEANMIX_JAR, "org/spongepowered/asm/mixin/transformer/MixinProcessor");
            verifyTarget(
                    transformer, verifyLoader, CLEANMIX_JAR, "org/spongepowered/asm/mixin/refmap/ReferenceMapper");
            verifyTarget(
                    transformer,
                    verifyLoader,
                    CLEANMIX_JAR,
                    "org/spongepowered/asm/mixin/transformer/MixinInfo$State");
            verifyTarget(
                    transformer,
                    verifyLoader,
                    CLEANMIX_JAR,
                    "org/spongepowered/asm/mixin/transformer/ClassInfo");
            verifyTarget(
                    transformer,
                    verifyLoader,
                    CLEANROOM_JAR,
                    "com/cleanroommc/cleanmix/service/FoundationBytecodeProvider");
            verifyTarget(
                    transformer,
                    verifyLoader,
                    CLEANROOM_JAR,
                    "net/minecraftforge/fml/common/asm/transformers/DeobfuscationTransformer");
            verifyTarget(
                    transformer,
                    verifyLoader,
                    CLEANROOM_JAR,
                    "net/minecraftforge/fml/common/asm/transformers/deobf/FMLDeobfuscatingRemapper");
            verifyTarget(
                    transformer,
                    verifyLoader,
                    CLEANROOM_JAR,
                    "net/minecraftforge/fml/common/asm/transformers/SoundEngineFixTransformer");
            verifyTarget(
                    transformer,
                    verifyLoader,
                    CLEANROOM_JAR,
                    "net/minecraftforge/fml/common/asm/transformers/AccessTransformer");
            verifyTarget(
                    transformer,
                    verifyLoader,
                    CLEANROOM_JAR,
                    "net/minecraftforge/fml/common/asm/transformers/EventSubscriberTransformer");
            verifyTarget(
                    transformer,
                    verifyLoader,
                    CLEANROOM_JAR,
                    "net/minecraftforge/fml/common/asm/transformers/SideTransformer");
            verifyTarget(
                    transformer,
                    verifyLoader,
                    CLEANROOM_JAR,
                    "net/minecraftforge/fml/common/asm/transformers/EventSubscriptionTransformer");
            verifyTarget(transformer, verifyLoader, CLEANROOM_JAR, "com/cleanroommc/discovery/CleanroomModDiscoverer");
            verifyTarget(
                    transformer, verifyLoader, CLEANROOM_JAR, "net/minecraftforge/fml/common/discovery/JarDiscoverer");
            verifyTarget(
                    transformer, verifyLoader, CLEANROOM_JAR, "net/minecraftforge/fml/common/eventhandler/EventBus");
            verifyTarget(transformer, verifyLoader, CLEANROOM_JAR, "net/minecraftforge/fml/common/LoadController");
            verifyTarget(transformer, verifyLoader, CLEANROOM_JAR, "net/minecraftforge/fml/common/Loader");
            verifyTarget(
                    transformer,
                    verifyLoader,
                    CLEANROOM_JAR,
                    "net/minecraftforge/fml/common/discovery/ASMDataTable");
            verifyTarget(
                    transformer,
                    verifyLoader,
                    CLEANROOM_JAR,
                    "net/minecraftforge/fml/common/eventhandler/EventBus$ContextSetterEventListener");
            verifyTarget(transformer, verifyLoader, CLEANROOM_JAR, "net/minecraftforge/registries/ForgeRegistry");
            verifyGroovyScriptWovenForgeRegistry(transformer, verifyLoader);
        }
    }

    public static URLClassLoader gameLibraries() throws IOException {
        Assumptions.assumeTrue(Files.isRegularFile(FOUNDATION_JAR));
        Assumptions.assumeTrue(Files.isRegularFile(CLEANROOM_JAR));
        Assumptions.assumeTrue(Files.isRegularFile(CLEANMIX_JAR));

        List<URL> urls = new ArrayList<>();
        for (Path target : List.of(FOUNDATION_JAR, CLEANROOM_JAR, CLEANMIX_JAR)) {
            urls.add(target.toUri().toURL());
        }
        try (var stream = Files.walk(PRISM_LIBS)) {
            stream.filter(p ->
                            Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar"))
                    .forEach(p -> {
                        try {
                            urls.add(p.toUri().toURL());
                        } catch (Exception ignored) {
                        }
                    });
        }
        return new URLClassLoader(urls.toArray(new URL[0]), RealJarPatchVerificationTest.class.getClassLoader());
    }

    private static void verifyGroovyScriptWovenForgeRegistry(
            TurboClassFileTransformer transformer, ClassLoader verifyLoader) throws IOException {
        Path groovyJar =
                Path.of("D:/PrismLauncher/instances/GreedyCraft2-2.8.6-test2/minecraft/mods/groovyscript-1.5.0.jar");
        if (!Files.isRegularFile(groovyJar)) {
            return;
        }
        byte[] origReg = readEntry(CLEANROOM_JAR, "net/minecraftforge/registries/ForgeRegistry.class");
        byte[] mixinBytes = readEntry(groovyJar, "com/cleanroommc/groovyscript/core/mixin/ForgeRegistryMixin.class");
        assertNotNull(origReg);
        assertNotNull(mixinBytes);

        // Simulate CleanMix weaving GroovyScript's ForgeRegistryMixin methods into ForgeRegistry
        ClassNode regNode = new ClassNode();
        new ClassReader(origReg).accept(regNode, 0);

        ClassNode mixinNode = new ClassNode();
        new ClassReader(mixinBytes).accept(mixinNode, 0);

        Set<String> existingFields = new HashSet<>();
        for (var fn : regNode.fields) {
            existingFields.add(fn.name);
        }
        for (var fn : mixinNode.fields) {
            if (existingFields.add(fn.name)) {
                regNode.fields.add(fn);
            }
        }

        List<String> groovyMutators = List.of(
                "groovyScript$putDummy",
                "groovyScript$forceAdd",
                "groovyScript$removeDummy",
                "groovyScript$removeEntry",
                "groovyScript$onReload");
        for (MethodNode mn : mixinNode.methods) {
            if (!groovyMutators.contains(mn.name)) {
                continue;
            }
            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof FieldInsnNode fin
                        && "com/cleanroommc/groovyscript/core/mixin/ForgeRegistryMixin".equals(fin.owner)) {
                    fin.owner = "net/minecraftforge/registries/ForgeRegistry";
                } else if (insn instanceof MethodInsnNode min
                        && "com/cleanroommc/groovyscript/core/mixin/ForgeRegistryMixin".equals(min.owner)) {
                    min.owner = "net/minecraftforge/registries/ForgeRegistry";
                }
            }
            regNode.methods.add(mn);
        }

        ClassWriter cw = new ClassWriter(0);
        regNode.accept(cw);
        byte[] woven = cw.toByteArray();

        byte[] patched =
                transformer.transform(verifyLoader, "net/minecraftforge/registries/ForgeRegistry", null, null, woven);
        assertNotNull(patched, "ForgeRegistryPatcher must patch GroovyScript-woven ForgeRegistry");

        ClassNode patchedNode = new ClassNode();
        new ClassReader(patched).accept(patchedNode, 0);
        for (String methodName : groovyMutators) {
            List<MethodNode> matching = patchedNode.methods.stream()
                    .filter(m -> methodName.equals(m.name))
                    .toList();
            assertFalse(matching.isEmpty(), "Missing woven method " + methodName);
            boolean anyInvalidated = matching.stream()
                    .anyMatch(m -> StreamSupport.stream(
                                    Spliterators.spliteratorUnknownSize(m.instructions.iterator(), 0), false)
                            .anyMatch(insn ->
                                    insn instanceof MethodInsnNode min && "ct$invalidateCache".equals(min.name)));
            assertTrue(anyInvalidated, "Expected ct$invalidateCache in GroovyScript method " + methodName);
        }
    }

    private static long calls(ClassNode cn, String method, String owner, String name) {
        return cn.methods.stream()
                .filter(m -> method.equals(m.name))
                .flatMap(m -> Arrays.stream(m.instructions.toArray()))
                .filter(i -> i instanceof MethodInsnNode call
                        && name.equals(call.name)
                        && (owner == null || owner.equals(call.owner)))
                .count();
    }

    private static void verifyTarget(
            TurboClassFileTransformer transformer, ClassLoader loader, Path jarPath, String internalName)
            throws IOException {
        byte[] orig = readEntry(jarPath, internalName + ".class");
        assertNotNull(orig, "Missing " + internalName + " in " + jarPath);
        byte[] patched = transformer.transform(loader, internalName, null, null, orig);
        assertNotNull(patched, "Transformer returned null for " + internalName);

        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        CheckClassAdapter.verify(new ClassReader(patched), loader, false, pw);
        String out = sw.toString();
        assertTrue(out.isEmpty() || !out.contains("Error"), "Verification failure in " + internalName + ":\n" + out);

        ClassNode cn = new ClassNode();
        new ClassReader(patched).accept(cn, 0);
        boolean foundCheckEventSuperFast = false;
        boolean foundLockedHelper = false;
        boolean foundBumpEpochInPrepareBatch = false;
        for (MethodNode mn : cn.methods) {
            if ("ct$loadLocalLocked".equals(mn.name)) {
                foundLockedHelper = true;
            }
            for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() == Opcodes.NOP
                        && insn.getNext() != null
                        && insn.getNext().getOpcode() == Opcodes.ATHROW) {
                    fail("Detected dead NOP+ATHROW block in " + internalName + "." + mn.name);
                }
                if (insn instanceof MethodInsnNode min && "checkEventSuperFast".equals(min.name)) {
                    foundCheckEventSuperFast = true;
                }
                if (insn instanceof FieldInsnNode fin
                        && "ct$configEpoch".equals(fin.name)
                        && fin.getOpcode() == Opcodes.PUTFIELD) {
                    if ("MixinProcessor".equals(internalName.substring(internalName.lastIndexOf('/') + 1))) {
                        assertEquals(
                                "prepareBatch",
                                mn.name,
                                "ct$configEpoch must only be bumped in MixinProcessor.prepareBatch, not " + mn.name);
                        foundBumpEpochInPrepareBatch = true;
                    }
                }
            }
        }
        if (internalName.endsWith("EventSubscriptionTransformer")) {
            assertTrue(
                    foundCheckEventSuperFast, "Expected live checkEventSuperFast call in EventSubscriptionTransformer");
            boolean foundCheckEventBytesFast = cn.methods.stream()
                    .filter(m -> "transform".equals(m.name))
                    .flatMap(m -> StreamSupport.stream(
                            Spliterators.spliteratorUnknownSize(m.instructions.iterator(), 0), false))
                    .anyMatch(insn -> insn instanceof MethodInsnNode min && "checkEventBytesFast".equals(min.name));
            assertTrue(
                    foundCheckEventBytesFast,
                    "Expected early checkEventBytesFast call before ClassReader in EventSubscriptionTransformer");
        }
        if (internalName.endsWith("ActualClassLoader")) {
            assertTrue(foundLockedHelper, "Expected ct$loadLocalLocked helper in ActualClassLoader");
            assertFalse(
                    cn.methods.stream()
                            .anyMatch(m -> "findResource".equals(m.name)
                                    && "(Ljava/lang/String;)Ljava/net/URL;".equals(m.desc)),
                    "ActualClassLoader must keep URLClassLoader.findResource declaring class for StellarCore"
                            + " ClasspathAssetIndex");
            assertTrue(
                    cn.methods.stream()
                            .anyMatch(m -> "findResources".equals(m.name)
                                    && "(Ljava/lang/String;)Ljava/util/Enumeration;".equals(m.desc)),
                    "Expected findResources override on ActualClassLoader");
            boolean foundEnterTransform = cn.methods.stream()
                    .filter(m -> "runTransformers".equals(m.name))
                    .flatMap(m -> StreamSupport.stream(
                            Spliterators.spliteratorUnknownSize(m.instructions.iterator(), 0), false))
                    .anyMatch(insn -> insn instanceof MethodInsnNode min && "enterTransform".equals(min.name));
            assertTrue(
                    foundEnterTransform,
                    "Expected DeobfRuntimeHelper.enterTransform guard in ActualClassLoader.runTransformers");
            assertEquals(
                    1, calls(cn, "runTransformers", "top/outlands/foundation/function/TransformerFunction", "apply"));
            assertEquals(0, calls(cn, "runTransformers", null, "tryReplay"));
        }
        if (internalName.endsWith("FoundationBytecodeProvider")) {
            assertEquals(1, calls(cn, "applyTransformers", null, "enterTransform"));
            assertEquals(1, calls(cn, "applyTransformers", null, "runDelegatedLegacy"));
            assertEquals(0, calls(cn, "applyTransformers", null, "applyForMixin"));
        }
        if (internalName.endsWith("Configuration")) {
            assertEquals(1, calls(cn, "save", null, "openSaveStream"));
        }
        if (internalName.endsWith("SoundEngineFixTransformer")) {
            assertEquals(
                    3,
                    calls(cn, "transform", "com/shiver/cleanroomturbo/runtime/transform/TransformSnapshot", "lookup"));
        }
        if (internalName.endsWith("AccessTransformer") || internalName.endsWith("EventSubscriberTransformer")) {
            assertEquals(
                    1,
                    calls(
                            cn,
                            "transform",
                            "com/shiver/cleanroomturbo/runtime/transform/TransformSnapshotCache",
                            "lookup"));
            assertEquals(
                    1,
                    calls(
                            cn,
                            "transform",
                            "com/shiver/cleanroomturbo/runtime/transform/TransformSnapshotCache",
                            "store"));
        }
        if (internalName.endsWith("DeobfuscationTransformer")) {
            assertEquals(
                    1,
                    calls(
                            cn,
                            "transform",
                            "com/shiver/cleanroomturbo/runtime/bytecode/DeobfRuntimeHelper",
                            "canSkipDeobf"));
            assertEquals(
                    0,
                    calls(
                            cn,
                            "transform",
                            "com/shiver/cleanroomturbo/runtime/transform/TransformSnapshotCache",
                            "lookup"));
        }
        if (internalName.endsWith("EventSubscriberTransformer")) {
            assertEquals(
                    1,
                    calls(
                            cn,
                            "transform",
                            "com/shiver/cleanroomturbo/runtime/bytecode/TransformerRuntimeHelper",
                            "containsSubscribeEvent"));
        }
        if (internalName.endsWith("CleanroomModDiscoverer")) {
            assertTrue(
                    cn.methods.stream().anyMatch(m -> "ct$applyEarlyScanned".equals(m.name)),
                    "Expected ct$applyEarlyScanned helper in CleanroomModDiscoverer");
            boolean foundEarlyPreScan = cn.methods.stream()
                    .filter(m -> "discover".equals(m.name))
                    .flatMap(m -> StreamSupport.stream(
                            Spliterators.spliteratorUnknownSize(m.instructions.iterator(), 0), false))
                    .anyMatch(insn -> insn instanceof MethodInsnNode min && "preScanEarlyDiscovery".equals(min.name));
            assertTrue(foundEarlyPreScan, "Expected preScanEarlyDiscovery in CleanroomModDiscoverer.discover");
            boolean foundTakeEarly = cn.methods.stream()
                    .filter(m -> "scan".equals(m.name))
                    .flatMap(m -> StreamSupport.stream(
                            Spliterators.spliteratorUnknownSize(m.instructions.iterator(), 0), false))
                    .anyMatch(insn -> insn instanceof MethodInsnNode min && "takeEarlyScanned".equals(min.name));
            assertTrue(foundTakeEarly, "Expected takeEarlyScanned in CleanroomModDiscoverer.scan");
        }
        if (internalName.endsWith("MixinProcessor")) {
            assertTrue(
                    foundBumpEpochInPrepareBatch, "Expected ct$configEpoch increment in MixinProcessor.prepareBatch");
        }
        if (internalName.endsWith("ReferenceMapper")) {
            assertEquals(1, calls(cn, "read", "com/shiver/cleanroomturbo/runtime/mixin/RefmapCache", "get"));
            assertTrue(
                    calls(cn, "read", "com/shiver/cleanroomturbo/runtime/mixin/RefmapCache", "compactAndStore") >= 1,
                    "Expected RefmapCache.compactAndStore in ReferenceMapper.read");
            assertEquals(
                    1,
                    calls(
                            cn,
                            "addMapping",
                            "com/shiver/cleanroomturbo/runtime/mixin/RefmapCache",
                            "ensureMutableMappings"));
            assertEquals(
                    1,
                    calls(cn, "addMapping", "com/shiver/cleanroomturbo/runtime/mixin/RefmapCache", "ensureMutableData"));
        }
        if (internalName.endsWith("MixinInfo$State")) {
            assertTrue(
                    cn.methods.stream().anyMatch(m -> "ct$ensureClassNode".equals(m.name)),
                    "Expected ct$ensureClassNode helper on MixinInfo$State");
            assertEquals(
                    1,
                    calls(
                            cn,
                            "ct$ensureClassNode",
                            "com/shiver/cleanroomturbo/runtime/mixin/MixinMetadataCleaner",
                            "reloadClassNode"));
            assertEquals(1, calls(cn, "getClassNode", internalName, "ct$ensureClassNode"));
            assertEquals(1, calls(cn, "createClassNode", internalName, "ct$ensureClassNode"));
        }
        if (internalName.endsWith("FMLDeobfuscatingRemapper")) {
            assertTrue(
                    cn.interfaces.contains("java/util/function/Consumer"),
                    "Expected FMLDeobfuscatingRemapper to implement Consumer");
            assertTrue(
                    cn.methods.stream()
                            .anyMatch(m -> "accept".equals(m.name) && "(Ljava/lang/Object;)V".equals(m.desc)),
                    "Expected Consumer.accept bridge on FMLDeobfuscatingRemapper");
            assertTrue(
                    cn.interfaces.contains("java/util/function/BiFunction"),
                    "Expected FMLDeobfuscatingRemapper to implement BiFunction");
            assertTrue(
                    cn.methods.stream()
                            .anyMatch(m -> "apply".equals(m.name)
                                    && "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;".equals(m.desc)),
                    "Expected BiFunction.apply bridge on FMLDeobfuscatingRemapper");
        }
        if (internalName.endsWith("EventBus")) {
            boolean foundFindSubscribe = cn.methods.stream()
                    .filter(m -> "register".equals(m.name) && "(Ljava/lang/Object;)V".equals(m.desc))
                    .flatMap(m -> StreamSupport.stream(
                            Spliterators.spliteratorUnknownSize(m.instructions.iterator(), 0), false))
                    .anyMatch(insn -> insn instanceof MethodInsnNode min && "findSubscribeMethods".equals(min.name));
            assertTrue(
                    foundFindSubscribe,
                    "Expected EventBusRuntimeHelper.findSubscribeMethods call in EventBus.register");
            boolean stillForcesDummyMethod = cn.methods.stream()
                    .filter(m -> "register".equals(m.name) && "(Ljava/lang/Object;)V".equals(m.desc))
                    .flatMap(m -> StreamSupport.stream(
                            Spliterators.spliteratorUnknownSize(m.instructions.iterator(), 0), false))
                    .anyMatch(insn ->
                            insn instanceof LdcInsnNode ldc && "forceClassLoadingForDeclaredMethods".equals(ldc.cst));
            assertFalse(
                    stillForcesDummyMethod,
                    "forceClassLoadingForDeclaredMethods probe must be removed from EventBus.register");
        }
        if (internalName.endsWith("ForgeRegistry")) {
            assertTrue(
                    cn.methods.stream().anyMatch(m -> "ct$getFrozenSnapshot".equals(m.name)),
                    "Expected ct$getFrozenSnapshot helper on ForgeRegistry");
            boolean foundArrayIter = cn.methods.stream()
                    .filter(m -> "iterator".equals(m.name) && "()Ljava/util/Iterator;".equals(m.desc))
                    .flatMap(m -> StreamSupport.stream(
                            Spliterators.spliteratorUnknownSize(m.instructions.iterator(), 0), false))
                    .anyMatch(insn -> insn instanceof MethodInsnNode min && "arrayIterator".equals(min.name));
            assertTrue(foundArrayIter, "Expected arrayIterator call in ForgeRegistry.iterator");
            boolean foundHoistedOwner = cn.methods.stream()
                    .filter(m -> "sync".equals(m.name))
                    .flatMap(m -> StreamSupport.stream(
                            Spliterators.spliteratorUnknownSize(m.instructions.iterator(), 0), false))
                    .anyMatch(insn -> insn instanceof MethodInsnNode min && "ct$resolveActiveOwner".equals(min.name));
            assertTrue(foundHoistedOwner, "Expected hoisted ct$resolveActiveOwner call in ForgeRegistry.sync");
        }
        if (internalName.endsWith("/LoadController")) {
            assertTrue(
                    cn.methods.stream().anyMatch(m -> "ct$rawActiveContainer".equals(m.name)),
                    "Expected ct$rawActiveContainer on LoadController");
        }
        if (internalName.endsWith("/Loader")) {
            assertTrue(
                    cn.methods.stream().anyMatch(m -> "ct$rawActiveModContainer".equals(m.name)),
                    "Expected ct$rawActiveModContainer on Loader");
        }
        if (internalName.endsWith("EventBus$ContextSetterEventListener")) {
            boolean usesRaw = cn.methods.stream()
                    .filter(m -> "invoke".equals(m.name))
                    .flatMap(m -> StreamSupport.stream(
                            Spliterators.spliteratorUnknownSize(m.instructions.iterator(), 0), false))
                    .anyMatch(
                            insn -> insn instanceof MethodInsnNode min && "ct$rawActiveModContainer".equals(min.name));
            assertTrue(usesRaw, "Expected ct$rawActiveModContainer call in ContextSetterEventListener.invoke");
        }
    }

    private static byte[] readEntry(Path jarPath, String entryName) throws IOException {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            JarEntry e = jar.getJarEntry(entryName);
            if (e == null) {
                return null;
            }
            try (InputStream in = jar.getInputStream(e)) {
                return in.readAllBytes();
            }
        }
    }
}
