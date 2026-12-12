package com.shiver.cleanroomturbo.runtime.classloader;

import com.shiver.cleanroomturbo.runtime.cache.CacheFixtures;
import com.shiver.cleanroomturbo.runtime.cache.RuntimeDiskCaches;

import java.util.HashMap;

public final class PreloadFixture {
    private PreloadFixture() {}

    public static byte[] preload(ArchiveResourceIndex index, String key, String name, byte[] raw) throws Exception {
        var cache = RuntimeDiskCaches.rawBytes();
        CacheFixtures.put(cache, key, raw);
        CacheFixtures.flush(cache);
        var resources = new HashMap<String, byte[]>();
        index.preloadFrom(cache, RuntimeDiskCaches::archiveHash, resources, 1024 * 1024);
        return resources.get(name);
    }
}
