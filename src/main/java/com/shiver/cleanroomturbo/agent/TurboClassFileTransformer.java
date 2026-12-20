package com.shiver.cleanroomturbo.agent;

import com.shiver.cleanroomturbo.patch.ClassPatcher;
import com.shiver.cleanroomturbo.patch.classloader.ActualClassLoaderPatcher;
import com.shiver.cleanroomturbo.patch.classloader.FoundationBytecodeProviderPatcher;
import com.shiver.cleanroomturbo.patch.discovery.ModDiscoveryPatcher;
import com.shiver.cleanroomturbo.patch.forge.AsmDataTablePatcher;
import com.shiver.cleanroomturbo.patch.forge.ConfigurationPatcher;
import com.shiver.cleanroomturbo.patch.forge.EventBusPatcher;
import com.shiver.cleanroomturbo.patch.forge.ForgeRegistryPatcher;
import com.shiver.cleanroomturbo.patch.forge.LoadContextPatcher;
import com.shiver.cleanroomturbo.patch.mixin.ClassInfoPatcher;
import com.shiver.cleanroomturbo.patch.mixin.CleanroomUtilPatcher;
import com.shiver.cleanroomturbo.patch.mixin.MixinInfoStatePatcher;
import com.shiver.cleanroomturbo.patch.mixin.MixinProcessorPatcher;
import com.shiver.cleanroomturbo.patch.mixin.ReferenceMapperPatcher;
import com.shiver.cleanroomturbo.patch.resource.ResourcePackPatcher;
import com.shiver.cleanroomturbo.patch.transform.AccessTransformerPatcher;
import com.shiver.cleanroomturbo.patch.transform.AdditionalTransformPatcher;
import com.shiver.cleanroomturbo.patch.transform.ConstantPoolAnalysisPatcher;
import com.shiver.cleanroomturbo.patch.transform.DeobfuscationPatcher;
import com.shiver.cleanroomturbo.patch.transform.FmlTransformerPatcher;
import com.shiver.cleanroomturbo.patch.transform.LoliDeobfMapPatcher;
import com.shiver.cleanroomturbo.patch.transform.SoundTransformerPatcher;
import com.shiver.cleanroomturbo.patch.transform.TransformChainPatcher;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link ClassFileTransformer} routing only whitelisted Cleanroom/Foundation/CleanMix target
 * classes to their corresponding {@link ClassPatcher} implementations, detaching itself once
 * all enabled targets have been seen.
 */
public final class TurboClassFileTransformer implements ClassFileTransformer {

    private final Instrumentation instrumentation;
    private final Map<String, ClassPatcher> patchers;
    private final Set<String> pendingTargets;
    private final AtomicBoolean detached = new AtomicBoolean(false);

    public TurboClassFileTransformer() {
        this(null);
    }

    public TurboClassFileTransformer(Instrumentation instrumentation) {
        this.instrumentation = instrumentation;
        ClassPatcher[] all = new ClassPatcher[] {
            new ActualClassLoaderPatcher(),
            new TransformChainPatcher(),
            new CleanroomUtilPatcher(),
            new MixinProcessorPatcher(),
            new ReferenceMapperPatcher(),
            new MixinInfoStatePatcher(),
            new ClassInfoPatcher(),
            new FoundationBytecodeProviderPatcher(),
            new SoundTransformerPatcher(),
            new AccessTransformerPatcher(),
            new AdditionalTransformPatcher(AdditionalTransformPatcher.FIELD),
            new AdditionalTransformPatcher(AdditionalTransformPatcher.MARKER),
            new ConstantPoolAnalysisPatcher(),
            new DeobfuscationPatcher.TransformerPatcher(),
            new DeobfuscationPatcher.RemapperPatcher(),
            new LoliDeobfMapPatcher(),
            new FmlTransformerPatcher.SubscriberPatcher(),
            new FmlTransformerPatcher.SidePatcher(),
            new FmlTransformerPatcher.SubscriptionPatcher(),
            new ModDiscoveryPatcher.CleanroomDiscovererPatcher(),
            new ModDiscoveryPatcher.JarDiscovererPatcher(),
            new ConfigurationPatcher(),
            new EventBusPatcher(),
            new LoadContextPatcher.LoadControllerPatcher(),
            new LoadContextPatcher.LoaderPatcher(),
            new LoadContextPatcher.ContextSetterListenerPatcher(),
            new AsmDataTablePatcher(),
            new ForgeRegistryPatcher(),
            new ResourcePackPatcher.FallbackResourceManagerPatcher(),
            new ResourcePackPatcher.AbstractResourcePackPatcher(),
            new ResourcePackPatcher.FileResourcePackPatcher(),
            new ResourcePackPatcher.FolderResourcePackPatcher()
        };
        Map.Entry<String, ClassPatcher>[] entries = new Map.Entry[all.length];
        Set<String> pending = ConcurrentHashMap.newKeySet(all.length);
        for (int i = 0; i < all.length; i++) {
            entries[i] = Map.entry(all[i].targetInternalName(), all[i]);
            if (all[i].isEnabled() && !all[i].isOptional()) {
                pending.add(all[i].targetInternalName());
            }
        }
        this.patchers = Map.ofEntries(entries);
        this.pendingTargets = pending;
    }

    @Override
    public byte[] transform(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (className == null || classfileBuffer == null) {
            return null;
        }
        ClassPatcher patcher = patchers.get(className);
        if (patcher == null || !patcher.isEnabled()) {
            return null;
        }
        try {
            byte[] transformed = patcher.patch(loader, classfileBuffer);
            return transformed == null ? null : transformed;
        } catch (Throwable t) {
            TurboConfig.warn("Failed to patch " + className + "; falling back to original bytecode", t);
            return null;
        } finally {
            markTargetHandled(className);
        }
    }

    private void markTargetHandled(String className) {
        if (instrumentation == null || detached.get()) {
            return;
        }
        if (pendingTargets.remove(className) && pendingTargets.isEmpty() && detached.compareAndSet(false, true)) {
            Thread.ofPlatform().daemon(true).name("CleanroomTurbo-Detach").start(() -> {
                try {
                    instrumentation.removeTransformer(this);
                    TurboConfig.debugLog("All enabled targets patched; detached ClassFileTransformer");
                } catch (Throwable ignored) {
                    // ignore if agent instrumentation is unavailable
                }
            });
        }
    }
}
