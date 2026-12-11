package com.shiver.cleanroomturbo.agent;

import java.lang.instrument.Instrumentation;

/**
 * JVM {@code premain} entrypoint for Cleanroom-Turbo.
 */
public final class CleanroomTurboAgent {

    private CleanroomTurboAgent() {
    }

    public static void premain(String agentArgs, Instrumentation instrumentation) {
        TurboConfig.initFromAgentArgs(agentArgs);
        instrumentation.addTransformer(new TurboClassFileTransformer(instrumentation), false);
        if (TurboConfig.isClassloaderEnabled()) Runtime.getRuntime().addShutdownHook(new Thread(
                com.shiver.cleanroomturbo.runtime.ArchiveResourceIndex::logClassCacheStats,
                "CleanroomTurbo-cache-stats"));
        TurboConfig.info("Initialized v" + getVersion()
                + " [classloader=" + TurboConfig.isClassloaderEnabled()
                + ", classBytesCache=" + TurboConfig.isClassBytesCacheEnabled()
                + ", cleanmix=" + TurboConfig.isCleanmixEnabled()
                + ", deobf=" + TurboConfig.isDeobfEnabled()
                + ", transformers=" + TurboConfig.isTransformersEnabled()
                + ", discoverer=" + TurboConfig.isDiscovererEnabled()
                + ", eventbus=" + TurboConfig.isEventBusEnabled()
                + ", registry=" + TurboConfig.isRegistryEnabled()
                + ", resources=" + TurboConfig.isResourcesEnabled()
                + "]");
    }

    private static String getVersion() {
        Package pkg = CleanroomTurboAgent.class.getPackage();
        String ver = pkg == null ? null : pkg.getImplementationVersion();
        return ver == null ? "dev" : ver;
    }
}
