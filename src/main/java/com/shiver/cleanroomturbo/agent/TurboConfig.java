package com.shiver.cleanroomturbo.agent;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Runtime feature flags and logging helper configured from agent arguments and system properties.
 */
public final class TurboConfig {

    private static volatile boolean debug = Boolean.getBoolean("cleanroomturbo.debug");
    private static volatile boolean classloader = getBoolProp("cleanroomturbo.classloader", true);
    private static volatile boolean classBytesCache = getBoolProp("cleanroomturbo.classBytesCache", true);
    private static volatile boolean cleanmix = getBoolProp("cleanroomturbo.cleanmix", true);
    private static volatile boolean deobf = getBoolProp("cleanroomturbo.deobf", true);
    private static volatile boolean transformers = getBoolProp("cleanroomturbo.transformers", true);
    private static volatile boolean discoverer = getBoolProp("cleanroomturbo.discoverer", true);
    private static volatile boolean discoveryCache = getBoolProp("cleanroomturbo.discoveryCache", true);
    private static volatile boolean transformCache = getBoolProp("cleanroomturbo.transformCache", true);
    private static volatile boolean eventbus = getBoolProp("cleanroomturbo.eventbus", true);
    private static volatile boolean registry = getBoolProp("cleanroomturbo.registry", true);
    private static volatile boolean resources = getBoolProp("cleanroomturbo.resources", true);
    private static volatile String cacheDir = System.getProperty("cleanroomturbo.cacheDir", "cache/cleanroom-turbo");
    private static volatile int discovererThreads = getIntProp("cleanroomturbo.discovererThreads",
            Math.max(2, Math.min(16, Runtime.getRuntime().availableProcessors())));

    private TurboConfig() {
    }

    static void initFromAgentArgs(String agentArgs) {
        if (agentArgs == null || agentArgs.isBlank()) {
            return;
        }
        Map<String, String> parsed = parseArgs(agentArgs);
        if (parsed.containsKey("debug")) {
            debug = Boolean.parseBoolean(parsed.get("debug"));
        }
        if (parsed.containsKey("classloader")) {
            classloader = Boolean.parseBoolean(parsed.get("classloader"));
        }
        if (parsed.containsKey("classBytesCache")) {
            classBytesCache = Boolean.parseBoolean(parsed.get("classBytesCache"));
        }
        if (parsed.containsKey("cleanmix")) {
            cleanmix = Boolean.parseBoolean(parsed.get("cleanmix"));
        }
        if (parsed.containsKey("deobf")) {
            deobf = Boolean.parseBoolean(parsed.get("deobf"));
        }
        if (parsed.containsKey("transformers")) {
            transformers = Boolean.parseBoolean(parsed.get("transformers"));
        }
        if (parsed.containsKey("discoverer")) {
            discoverer = Boolean.parseBoolean(parsed.get("discoverer"));
        }
        if (parsed.containsKey("discoveryCache")) {
            discoveryCache = Boolean.parseBoolean(parsed.get("discoveryCache"));
        }
        if (parsed.containsKey("transformCache")) {
            transformCache = Boolean.parseBoolean(parsed.get("transformCache"));
        }
        if (parsed.containsKey("cacheDir") && !parsed.get("cacheDir").isBlank()) {
            cacheDir = parsed.get("cacheDir");
        }
        if (parsed.containsKey("eventbus")) {
            eventbus = Boolean.parseBoolean(parsed.get("eventbus"));
        }
        if (parsed.containsKey("registry")) {
            registry = Boolean.parseBoolean(parsed.get("registry"));
        }
        if (parsed.containsKey("resources")) {
            resources = Boolean.parseBoolean(parsed.get("resources"));
        }
        if (parsed.containsKey("discovererThreads")) {
            try {
                int v = Integer.parseInt(parsed.get("discovererThreads"));
                if (v >= 1) {
                    discovererThreads = Math.min(32, v);
                }
            } catch (NumberFormatException ignored) {
                warn("Ignoring invalid discovererThreads value: " + parsed.get("discovererThreads"));
            }
        }
    }

    private static Map<String, String> parseArgs(String agentArgs) {
        if (agentArgs.indexOf('=') < 0) {
            return Collections.emptyMap();
        }
        Map<String, String> map = new HashMap<>();
        for (String part : agentArgs.split("[,;]")) {
            int eq = part.indexOf('=');
            if (eq > 0 && eq < part.length() - 1) {
                map.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
            }
        }
        return map;
    }

    private static boolean getBoolProp(String key, boolean defaultValue) {
        String val = System.getProperty(key);
        return val == null ? defaultValue : Boolean.parseBoolean(val);
    }

    private static int getIntProp(String key, int defaultValue) {
        String val = System.getProperty(key);
        if (val == null) {
            return defaultValue;
        }
        try {
            return Math.max(1, Integer.parseInt(val));
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    public static boolean isDebug() {
        return debug;
    }

    public static boolean isClassloaderEnabled() {
        return classloader;
    }

    public static boolean isClassBytesCacheEnabled() {
        return classloader && classBytesCache;
    }

    public static boolean isCleanmixEnabled() {
        return cleanmix;
    }

    public static boolean isDeobfEnabled() {
        return deobf;
    }

    public static boolean isTransformersEnabled() {
        return transformers;
    }

    public static boolean isDiscovererEnabled() {
        return discoverer;
    }

    public static boolean isDiscoveryCacheEnabled() {
        return discoverer && discoveryCache;
    }

    public static boolean isTransformCacheEnabled() {
        return classloader && cleanmix && transformCache;
    }

    public static String getCacheDir() {
        return cacheDir;
    }

    public static boolean isEventBusEnabled() {
        return eventbus;
    }

    public static boolean isRegistryEnabled() {
        return registry;
    }

    public static boolean isResourcesEnabled() {
        return resources;
    }

    public static int getDiscovererThreads() {
        return discovererThreads;
    }

    public static void info(String msg) {
        System.out.println("[CleanroomTurbo] " + msg);
    }

    public static void debugLog(String msg) {
        if (debug) {
            System.out.println("[CleanroomTurbo/DEBUG] " + msg);
        }
    }

    public static void warn(String msg) {
        System.err.println("[CleanroomTurbo/WARN] " + msg);
    }

    public static void warn(String msg, Throwable t) {
        System.err.println("[CleanroomTurbo/WARN] " + msg + ": " + t);
        if (debug) {
            t.printStackTrace(System.err);
        }
    }
}
