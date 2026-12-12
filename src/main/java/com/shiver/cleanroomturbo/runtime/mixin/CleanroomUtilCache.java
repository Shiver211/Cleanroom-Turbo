package com.shiver.cleanroomturbo.runtime.mixin;

import java.net.URL;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Caches {@code CleanroomUtil.findCompatibilityResource(IMixinConfigSource)} and resolved
 * compatibility maps per {@code IMixinConfigSource} instance to eliminate repeated
 * {@code Files.isDirectory} syscalls on every Mixin applicator check.
 */
public final class CleanroomUtilCache {

    private static final Object NULL_URL_SENTINEL = new Object();
    private static final Map<Object, Object> SOURCE_TO_URL = new ConcurrentHashMap<>(256);
    private static final Map<Object, Map<String, Integer>> SOURCE_TO_COMPAT = new ConcurrentHashMap<>(256);

    private CleanroomUtilCache() {
    }

    public static Map<String, Integer> getCachedCompatBySource(Object source) {
        return source == null ? null : SOURCE_TO_COMPAT.get(source);
    }

    public static void putCompatBySource(Object source, Map<String, Integer> map) {
        if (source != null && map != null) {
            SOURCE_TO_COMPAT.putIfAbsent(source, map);
        }
    }

    /**
     * Returns cached lookup wrapper: {@code null} means cache miss (not queried yet),
     * {@link #NULL_URL_SENTINEL} means queried and found nothing, otherwise a {@link URL}.
     */
    public static Object getCachedUrlLookup(Object source) {
        return source == null ? NULL_URL_SENTINEL : SOURCE_TO_URL.get(source);
    }

    public static void putUrlLookup(Object source, URL url) {
        if (source != null) {
            SOURCE_TO_URL.putIfAbsent(source, url == null ? NULL_URL_SENTINEL : url);
        }
    }

    public static boolean isNullSentinel(Object cached) {
        return cached == NULL_URL_SENTINEL;
    }
}
