package com.shiver.cleanroomturbo.runtime.mixin;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Aggregated target-class set and package-prefix trie for CleanMix {@code MixinProcessor},
 * replacing O(configs) linear scans in {@code couldTransformClass}.
 */
public final class MixinTargetIndex {

    private static final Map<Object, MixinTargetIndex> PROCESSOR_INDICES = new ConcurrentHashMap<>(4);

    private volatile int cachedEpoch = -1;
    private volatile int cachedConfigCount = -1;
    private volatile Set<String> targets = Set.of();
    private volatile TrieNode packageRoot = null;

    private static volatile Field mixinPackageField;
    private static volatile Field mixinMappingField;
    private static volatile boolean reflectionFailed;

    private static final class TrieNode {
        Map<Character, TrieNode> children;
        boolean terminal;
    }

    private MixinTargetIndex() {}

    public static boolean matchesAnyConfig(Object processor, List<?> configs, int currentEpoch, String className) {
        if (processor == null || configs == null || className == null || reflectionFailed) {
            return false;
        }
        MixinTargetIndex index = PROCESSOR_INDICES.computeIfAbsent(processor, p -> {
            MixinMetadataCleaner.registerProcessor(p, configs);
            return new MixinTargetIndex();
        });
        int size = configs.size();
        if (index.cachedEpoch != currentEpoch || index.cachedConfigCount != size) {
            index.rebuild(configs, currentEpoch, size);
            if (reflectionFailed) {
                return false;
            }
        }
        if (index.targets.contains(className)) {
            return true;
        }
        return matchesPrefixTrie(index.packageRoot, className);
    }

    public static boolean canUseIndex() {
        return !reflectionFailed;
    }

    private synchronized void rebuild(List<?> configs, int epoch, int size) {
        if (this.cachedEpoch == epoch && this.cachedConfigCount == size) {
            return;
        }
        try {
            Set<String> newTargets = new HashSet<>(Math.max(64, size * 4));
            List<String> prefixes = new ArrayList<>(size);
            for (Object cfg : configs) {
                if (cfg == null) {
                    continue;
                }
                ensureFields(cfg.getClass());
                String pkg = (String) mixinPackageField.get(cfg);
                if (pkg != null && !pkg.isEmpty()) {
                    prefixes.add(pkg);
                }
                Map<?, ?> mapping = (Map<?, ?>) mixinMappingField.get(cfg);
                if (mapping != null && !mapping.isEmpty()) {
                    for (Object key : mapping.keySet()) {
                        if (key instanceof String s) {
                            newTargets.add(s);
                        }
                    }
                }
            }
            TrieNode root = prefixes.isEmpty() ? null : buildTrie(prefixes);
            this.targets = newTargets;
            this.packageRoot = root;
            this.cachedConfigCount = size;
            this.cachedEpoch = epoch;
        } catch (Throwable t) {
            reflectionFailed = true;
            TurboConfig.warn("Falling back to vanilla MixinProcessor.couldTransformClass", t);
        }
    }

    private static void ensureFields(Class<?> mixinConfigClass) throws NoSuchFieldException {
        if (mixinPackageField != null && mixinMappingField != null) {
            return;
        }
        Field pkgF = mixinConfigClass.getDeclaredField("mixinPackage");
        pkgF.setAccessible(true);
        Field mapF = mixinConfigClass.getDeclaredField("mixinMapping");
        mapF.setAccessible(true);
        mixinPackageField = pkgF;
        mixinMappingField = mapF;
    }

    private static TrieNode buildTrie(List<String> prefixes) {
        TrieNode root = new TrieNode();
        for (String p : prefixes) {
            TrieNode cur = root;
            for (int i = 0; i < p.length(); i++) {
                if (cur.terminal) {
                    break; // shorter prefix already covers this one
                }
                char c = p.charAt(i);
                if (cur.children == null) {
                    cur.children = new HashMap<>(4);
                }
                cur = cur.children.computeIfAbsent(c, k -> new TrieNode());
            }
            cur.terminal = true;
            cur.children = null;
        }
        return root;
    }

    private static boolean matchesPrefixTrie(TrieNode root, String name) {
        TrieNode cur = root;
        for (int i = 0; cur != null && i < name.length(); i++) {
            if (cur.terminal) {
                return true;
            }
            if (cur.children == null) {
                return false;
            }
            cur = cur.children.get(name.charAt(i));
        }
        return cur != null && cur.terminal;
    }
}
