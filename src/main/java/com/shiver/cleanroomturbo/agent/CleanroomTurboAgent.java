package com.shiver.cleanroomturbo.agent;

import com.shiver.cleanroomturbo.runtime.cache.RuntimeDiskCaches;
import com.shiver.cleanroomturbo.runtime.classloader.ArchiveResourceIndex;
import java.lang.instrument.Instrumentation;

/**
 * JVM {@code premain} entrypoint for Cleanroom-Turbo.
 */
public final class CleanroomTurboAgent {

    private CleanroomTurboAgent() {}

    public static void premain(String agentArgs, Instrumentation instrumentation) {
        TurboConfig.initFromAgentArgs(agentArgs);
        RuntimeDiskCaches.start();
        instrumentation.addTransformer(new TurboClassFileTransformer(instrumentation), false);
        if (TurboConfig.isDiskCacheEnabled()) {
            Runtime.getRuntime().addShutdownHook(new Thread(RuntimeDiskCaches::close, "CleanroomTurbo-disk-cache"));
        }
        if (TurboConfig.isClassloaderEnabled()) {
            Runtime.getRuntime()
                    .addShutdownHook(
                            new Thread(ArchiveResourceIndex::logClassCacheStats, "CleanroomTurbo-cache-stats"));
        }
        TurboConfig.info("Initialized v" + getVersion()
                + " [classloader=" + TurboConfig.isClassloaderEnabled()
                + ", classBytesCache=" + TurboConfig.isClassBytesCacheEnabled()
                + ", diskCache=" + TurboConfig.isDiskCacheEnabled()
                + ", cleanmix=" + TurboConfig.isCleanmixEnabled()
                + ", deobf=" + TurboConfig.isDeobfEnabled()
                + ", transformers=" + TurboConfig.isTransformersEnabled()
                + ", discoverer=" + TurboConfig.isDiscovererEnabled()
                + ", eventbus=" + TurboConfig.isEventBusEnabled()
                + ", registry=" + TurboConfig.isRegistryEnabled()
                + ", resources=" + TurboConfig.isResourcesEnabled()
                + ", speculativeTransforms=" + TurboConfig.isSpeculativeTransformsEnabled()
                + "]");
        if (!TurboConfig.getLiveTransformerRules().isEmpty()) {
            TurboConfig.info("Live transformer exclusions: " + TurboConfig.getLiveTransformerRules());
        }
    }

    private static String getVersion() {
        Package pkg = CleanroomTurboAgent.class.getPackage();
        String ver = pkg == null ? null : pkg.getImplementationVersion();
        return ver == null ? "dev" : ver;
    }
}
