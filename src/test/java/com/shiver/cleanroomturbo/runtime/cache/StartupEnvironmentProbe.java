package com.shiver.cleanroomturbo.runtime.cache;

/** 独立进程的工作目录就是整合包目录，验证真实 agent 环境指纹。 */
public final class StartupEnvironmentProbe {
    public static void main(String[] args) throws Exception {
        for (int i = 0; i < 100; i++) {
            String environment = RuntimeDiskCaches.chainEnvironment();
            if (!environment.isEmpty()) { System.out.println("ENV " + environment); return; }
            Thread.sleep(50);
        }
        throw new AssertionError("Environment fingerprint unavailable");
    }
}
