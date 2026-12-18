package com.shiver.cleanroomturbo.runtime.bytecode;

import com.shiver.cleanroomturbo.runtime.classloader.ArchiveResourceIndex;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runtime helpers for FML bytecode transformers ({@code EventSubscriberTransformer},
 * {@code SideTransformer}, {@code EventSubscriptionTransformer}).
 */
public final class TransformerRuntimeHelper {

    private static final String EVENT_INTERNAL = "net/minecraftforge/fml/common/eventhandler/Event";
    private static final byte[] SUBSCRIBE_EVENT_BYTES =
            BytePatternMatcher.asciiBytes("Lnet/minecraftforge/fml/common/eventhandler/SubscribeEvent;");
    private static final byte[] SIDE_ONLY_BYTES =
            BytePatternMatcher.asciiBytes("Lnet/minecraftforge/fml/relauncher/SideOnly;");
    private static final byte[] SIDE_SERVER_BYTES = BytePatternMatcher.asciiBytes("SERVER");
    private static final byte[] SIDE_CLIENT_BYTES = BytePatternMatcher.asciiBytes("CLIENT");

    private static final ConcurrentHashMap<String, Boolean> KNOWN_EVENT_SUPER = new ConcurrentHashMap<>(512);
    private static final ThreadLocal<LastBytesScan> LAST_SCAN = ThreadLocal.withInitial(LastBytesScan::new);

    private static final class LastBytesScan {
        byte[] prefix = new byte[0];
        int prefixLength;
        boolean wholeInput;
        int scanStart;
        int scanEnd;
        int checkedPatterns;
        int matchingPatterns;
        boolean headerParsed;
        ClassFileScanner.SuperHeader header;

        boolean matches(byte[] bytes) {
            return prefixLength > 0
                    && bytes.length >= prefixLength
                    && (!wholeInput || bytes.length == prefixLength)
                    && Arrays.equals(prefix, 0, prefixLength, bytes, 0, prefixLength);
        }

        boolean contains(byte[] bytes, byte[] pattern, int bit) {
            if ((checkedPatterns & bit) == 0) {
                if (BytePatternMatcher.containsBytes(bytes, scanStart, scanEnd, pattern)) {
                    matchingPatterns |= bit;
                }
                checkedPatterns |= bit;
            }
            return (matchingPatterns & bit) != 0;
        }
    }

    static {
        KNOWN_EVENT_SUPER.put("java/lang/Object", Boolean.FALSE);
        KNOWN_EVENT_SUPER.put("java/lang/Enum", Boolean.FALSE);
        KNOWN_EVENT_SUPER.put("java/lang/Record", Boolean.FALSE);
        KNOWN_EVENT_SUPER.put("java/lang/Throwable", Boolean.FALSE);
        KNOWN_EVENT_SUPER.put("java/lang/Exception", Boolean.FALSE);
        KNOWN_EVENT_SUPER.put("java/lang/RuntimeException", Boolean.FALSE);
        KNOWN_EVENT_SUPER.put(EVENT_INTERNAL, Boolean.TRUE);
    }

    private TransformerRuntimeHelper() {}

    private static LastBytesScan scanBounds(byte[] bytes) {
        LastBytesScan last = LAST_SCAN.get();
        return last.matches(bytes) ? last : refreshBounds(last, bytes);
    }

    private static LastBytesScan refreshBounds(LastBytesScan last, byte[] bytes) {
        int cpEnd = ClassFileScanner.findConstantPoolEnd(bytes);
        int prefixLength = bytes.length;
        last.wholeInput = true;
        if (cpEnd > 10) {
            last.scanStart = 10;
            last.scanEnd = cpEnd;
            if (cpEnd + 8 <= bytes.length) {
                int interfaces = ((bytes[cpEnd + 6] & 255) << 8) | (bytes[cpEnd + 7] & 255);
                int headerEnd = cpEnd + 8 + interfaces * 2;
                if (headerEnd <= bytes.length) {
                    prefixLength = headerEnd;
                    last.wholeInput = false;
                }
            }
        } else {
            last.scanStart = 0;
            last.scanEnd = bytes.length;
        }
        // 只保存常量池和继承头部；按内容校验，兼容上游原地修改同一数组。
        if (last.prefix.length < prefixLength) {
            last.prefix = new byte[Math.max(prefixLength, last.prefix.length * 2)];
        }
        System.arraycopy(bytes, 0, last.prefix, 0, prefixLength);
        last.prefixLength = prefixLength;
        last.checkedPatterns = last.matchingPatterns = 0;
        last.headerParsed = false;
        last.header = null;
        return last;
    }

    public static boolean containsSubscribeEvent(byte[] bytes) {
        if (bytes == null || bytes.length < SUBSCRIBE_EVENT_BYTES.length) {
            return false;
        }
        LastBytesScan bounds = scanBounds(bytes);
        return bounds.contains(bytes, SUBSCRIBE_EVENT_BYTES, 1);
    }

    public static boolean containsSideOnly(byte[] bytes) {
        if (bytes == null || bytes.length < SIDE_ONLY_BYTES.length) {
            return false;
        }
        LastBytesScan bounds = scanBounds(bytes);
        return bounds.contains(bytes, SIDE_ONLY_BYTES, 2);
    }

    /**
     * On {@code CLIENT}, {@code SideTransformer} can only remove elements annotated with
     * {@code @SideOnly(Side.SERVER)} (and vice versa), so classes lacking the opposite side enum
     * constant cannot be modified even if they have {@code @SideOnly(Side.CLIENT)}.
     */
    public static boolean containsOtherSideOnly(byte[] bytes, String currentSide) {
        if (bytes == null || bytes.length < SIDE_ONLY_BYTES.length) {
            return false;
        }
        LastBytesScan bounds = scanBounds(bytes);
        if (!bounds.contains(bytes, SIDE_ONLY_BYTES, 2)) {
            return false;
        }
        if ("CLIENT".equals(currentSide)) {
            return bounds.contains(bytes, SIDE_SERVER_BYTES, 4);
        }
        if ("SERVER".equals(currentSide)) {
            return bounds.contains(bytes, SIDE_CLIENT_BYTES, 8);
        }
        return true;
    }

    /**
     * Early check for {@code EventSubscriptionTransformer.transform} before constructing
     * {@code new ClassReader(basicClass)}.
     *
     * @return {@code 0} if definitely not an {@code Event} subclass (safe to return {@code basicClass} immediately),
     *         {@code 1} if confirmed {@code Event} subclass, {@code -1} if unknown
     */
    public static int checkEventBytesFast(ClassLoader loader, byte[] bytes) {
        if (bytes == null || bytes.length < 16) {
            return 0;
        }
        LastBytesScan last = scanBounds(bytes);
        ClassFileScanner.SuperHeader header;
        if (last.headerParsed) {
            header = last.header;
        } else {
            header = ClassFileScanner.readSuperAndInterfaces(bytes);
            last.header = header;
            last.headerParsed = true;
        }
        if (header == null || header.superName == null) {
            return 0;
        }
        return checkEventSuperFast(loader, header.superName);
    }

    /**
     * Checks quickly if {@code superName} (internal name like {@code java/lang/Object})
     * is guaranteed NOT to inherit from Forge {@code Event}.
     */
    public static boolean isDefinitelyNotEventSuper(String superName) {
        if (superName == null || superName.isEmpty()) {
            return true;
        }
        if (superName.startsWith("java/")
                || superName.startsWith("javax/")
                || superName.startsWith("jdk/")
                || superName.startsWith("sun/")
                || superName.startsWith("net/minecraft/")) {
            return true;
        }
        Boolean cached = KNOWN_EVENT_SUPER.get(superName);
        return cached != null && !cached;
    }

    /**
     * Determines whether {@code superName} extends Forge {@code Event} by reading raw classfile
     * headers via {@link ArchiveResourceIndex} + {@link ClassFileScanner}, avoiding recursive
     * {@code ClassLoader.loadClass} / bytecode transformation / {@code defineClass}.
     *
     * @return {@code 1} if {@code Event} subclass, {@code 0} if not, {@code -1} if bytes unavailable
     */
    public static int checkEventSuperFast(ClassLoader loader, String superName) {
        if (isDefinitelyNotEventSuper(superName)) {
            return 0;
        }
        Boolean exact = KNOWN_EVENT_SUPER.get(superName);
        if (exact != null) {
            return exact ? 1 : 0;
        }
        if (loader == null) {
            return -1;
        }

        List<String> chain = null;
        String cur = superName;
        for (int depth = 0; depth < 64; depth++) {
            if (isDefinitelyNotEventSuper(cur)) {
                recordChain(chain, false);
                return 0;
            }
            Boolean cached = KNOWN_EVENT_SUPER.get(cur);
            if (cached != null) {
                recordChain(chain, cached);
                return cached ? 1 : 0;
            }
            if (chain == null) {
                chain = new ArrayList<>(6);
            } else if (chain.contains(cur)) {
                return -1;
            }
            chain.add(cur);

            ClassFileScanner.SuperHeader header = DeobfRuntimeHelper.getCachedSuperHeader(cur);
            if (header == null) {
                header = ArchiveResourceIndex.getRawClassHeaderQuiet(loader, cur);
                if (header == null) {
                    byte[] bytes = readRawClassBytes(loader, cur);
                    if (bytes == null) {
                        return -1;
                    }
                    header = ClassFileScanner.readSuperAndInterfaces(bytes);
                }
                if (header != null) {
                    DeobfRuntimeHelper.recordSuperHeader(cur, header);
                }
            }
            if (header == null || header.superName == null) {
                return -1;
            }
            cur = header.superName;
        }
        return -1;
    }

    private static void recordChain(List<String> chain, boolean isEvent) {
        if (chain != null) {
            Boolean val = isEvent ? Boolean.TRUE : Boolean.FALSE;
            for (int i = 0; i < chain.size(); i++) {
                KNOWN_EVENT_SUPER.putIfAbsent(chain.get(i), val);
            }
        }
    }

    private static byte[] readRawClassBytes(ClassLoader loader, String internalName) {
        byte[] fast = ArchiveResourceIndex.getRawClassBytesQuiet(loader, internalName);
        if (fast != null) {
            return fast;
        }
        try (InputStream in = loader.getResourceAsStream(internalName + ".class")) {
            if (in == null) {
                return null;
            }
            return in.readAllBytes();
        } catch (IOException ignored) {
            return null;
        }
    }

    public static void recordEventSuper(String superName, boolean isEvent) {
        if (superName != null && !superName.isEmpty()) {
            KNOWN_EVENT_SUPER.putIfAbsent(superName, isEvent ? Boolean.TRUE : Boolean.FALSE);
        }
    }
}
