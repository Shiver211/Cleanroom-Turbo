package com.shiver.cleanroomturbo.runtime.cache;

import java.util.List;

/** 独立进程的工作目录就是整合包目录，验证真实 agent 环境指纹。 */
public final class StartupEnvironmentProbe {
    public static void main(String[] args) throws Exception {
        for (var cache : List.of(RuntimeDiskCaches.chains(), RuntimeDiskCaches.complete())) {
            cache.awaitReady();
            if (!cache.isReady()) {
                throw new AssertionError("Chain cache unavailable");
            }
            if (args.length > 0) {
                boolean hit = cache.getShared("fixture") != null;
                if (hit != args[0].equals("hit")) {
                    throw new AssertionError("Expected " + args[0] + ": " + cache.stats());
                }
                if (!hit) {
                    cache.putOwned("fixture", new byte[128]);
                }
            }
        }
        String environment = RuntimeDiskCaches.chainEnvironment();
        if (environment.isEmpty()) {
            throw new AssertionError("Environment fingerprint unavailable");
        }
        System.out.println("ENV " + environment);
        RuntimeDiskCaches.close();
    }
}
