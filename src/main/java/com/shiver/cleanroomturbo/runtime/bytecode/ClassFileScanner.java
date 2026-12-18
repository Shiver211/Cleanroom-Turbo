package com.shiver.cleanroomturbo.runtime.bytecode;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.Set;

/**
 * Lightweight JVM classfile header and constant-pool scanner that inspects superclasses,
 * interfaces, class references, and descriptors without constructing an ASM visitor graph.
 */
public final class ClassFileScanner {

    private static final int MAGIC = 0xCAFEBABE;

    private static final int TAG_UTF8 = 1;
    private static final int TAG_INTEGER = 3;
    private static final int TAG_FLOAT = 4;
    private static final int TAG_LONG = 5;
    private static final int TAG_DOUBLE = 6;
    private static final int TAG_CLASS = 7;
    private static final int TAG_STRING = 8;
    private static final int TAG_FIELDREF = 9;
    private static final int TAG_METHODREF = 10;
    private static final int TAG_INTERFACE_METHODREF = 11;
    private static final int TAG_NAME_AND_TYPE = 12;
    private static final int TAG_METHOD_HANDLE = 15;
    private static final int TAG_METHOD_TYPE = 16;
    private static final int TAG_DYNAMIC = 17;
    private static final int TAG_INVOKE_DYNAMIC = 18;
    private static final int TAG_MODULE = 19;
    private static final int TAG_PACKAGE = 20;

    private static final byte[] NET_MINECRAFT_BYTES = "net/minecraft/".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] LNET_MINECRAFT_BYTES = "Lnet/minecraft/".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ENCLOSING_METHOD_BYTES = "EnclosingMethod".getBytes(StandardCharsets.US_ASCII);

    private static final ThreadLocal<ScanWorkspace> WORKSPACE = ThreadLocal.withInitial(ScanWorkspace::new);
    private static final ThreadLocal<byte[]> SIGNATURE_BUFFER = ThreadLocal.withInitial(() -> new byte[256]);

    private static final class ScanWorkspace {
        int[] utf8Offsets = new int[0];
        int[] classNameIndices = new int[0];
        String[] resolvedClassNames = new String[0];
        int[] natName;
        int[] natDesc;
        int[] classList;
        int[] natList;
        int[] memberRefClass;
        int[] memberRefNat;
        int[] dynamicNat;
        byte[] natState;
        byte[] poolPrefix = new byte[0];
        int poolEnd = -1;
        int classCount;
        int natCount;
        int memberRefCount;
        int dynamicCount;
        Utf8ByteSet utf8HazardClasses;
        boolean hasUtf8Hazard;
        boolean busy;
        ScanWorkspace nested;

        void prepare(int count) {
            if (utf8Offsets.length < count) {
                int capacity = Math.max(count, Math.max(256, utf8Offsets.length * 2));
                utf8Offsets = new int[capacity];
                classNameIndices = new int[capacity];
                resolvedClassNames = new String[capacity];
            } else {
                Arrays.fill(utf8Offsets, 0, count, 0);
                Arrays.fill(classNameIndices, 0, count, 0);
                Arrays.fill(resolvedClassNames, 0, count, null);
            }
            if (natName == null || natName.length < count) {
                int capacity = utf8Offsets.length;
                natName = new int[capacity];
                natDesc = new int[capacity];
                classList = new int[capacity];
                natList = new int[capacity];
                memberRefClass = new int[capacity];
                memberRefNat = new int[capacity];
                dynamicNat = new int[capacity];
                natState = new byte[capacity];
            } else {
                Arrays.fill(natName, 0, count, 0);
                Arrays.fill(natDesc, 0, count, 0);
            }
        }

        boolean matchesPool(byte[] bytes) {
            return poolEnd > 10 && bytes.length >= poolEnd && Arrays.equals(poolPrefix, 0, poolEnd, bytes, 0, poolEnd);
        }

        void rememberPool(byte[] bytes, int end) {
            if (poolPrefix.length < end) {
                poolPrefix = new byte[Math.max(end, poolPrefix.length * 2)];
            }
            System.arraycopy(bytes, 0, poolPrefix, 0, end);
            poolEnd = end;
        }
    }

    private static ScanWorkspace acquireWorkspace() {
        ScanWorkspace workspace = WORKSPACE.get();
        while (workspace.busy) {
            if (workspace.nested == null) {
                workspace.nested = new ScanWorkspace();
            }
            workspace = workspace.nested;
        }
        workspace.busy = true;
        return workspace;
    }

    private static byte[] signatureBuffer(int size) {
        byte[] buffer = SIGNATURE_BUFFER.get();
        if (buffer.length < size) {
            buffer = new byte[Math.max(size, buffer.length * 2)];
            SIGNATURE_BUFFER.set(buffer);
        }
        return buffer;
    }

    /**
     * Compact, allocation-free UTF-8 byte-slice hash set for hot constant-pool checks.
     */
    public static final class Utf8ByteSet {
        public static final Utf8ByteSet EMPTY = new Utf8ByteSet(new byte[0][], 0, 0);

        private final byte[][] table;
        private final int mask;
        private final int maxLen;

        private Utf8ByteSet(byte[][] table, int mask, int maxLen) {
            this.table = table;
            this.mask = mask;
            this.maxLen = maxLen;
        }

        public static Utf8ByteSet fromStrings(Collection<String> strings) {
            if (strings == null || strings.isEmpty()) {
                return EMPTY;
            }
            int size = 16;
            int minCap = strings.size() * 2;
            while (size < minCap) {
                size <<= 1;
            }
            byte[][] table = new byte[size][];
            int mask = size - 1;
            int maxLen = 0;
            for (String s : strings) {
                if (s == null || s.isEmpty()) {
                    continue;
                }
                byte[] bytes = encodeModifiedUtf8(s);
                if (bytes.length > maxLen) {
                    maxLen = bytes.length;
                }
                int slot = hashSlice(bytes, 0, bytes.length) & mask;
                while (table[slot] != null) {
                    if (Arrays.equals(table[slot], bytes)) {
                        break;
                    }
                    slot = (slot + 1) & mask;
                }
                table[slot] = bytes;
            }
            return maxLen == 0 ? EMPTY : new Utf8ByteSet(table, mask, maxLen);
        }

        public boolean isEmpty() {
            return maxLen == 0;
        }

        public boolean containsSlice(byte[] buf, int off, int len) {
            if (len <= 0 || len > maxLen || maxLen == 0) {
                return false;
            }
            int slot = hashSlice(buf, off, len) & mask;
            while (true) {
                byte[] cand = table[slot];
                if (cand == null) {
                    return false;
                }
                if (cand.length == len && Arrays.equals(buf, off, off + len, cand, 0, len)) {
                    return true;
                }
                slot = (slot + 1) & mask;
            }
        }

        public boolean containsTypeOrOuterPrefix(byte[] buf, int off, int len) {
            if (len <= 0 || maxLen == 0) {
                return false;
            }
            if (len <= maxLen && containsSlice(buf, off, len)) {
                return true;
            }
            int limit = Math.min(off + len, off + maxLen + 1);
            for (int i = off + 1; i < limit; i++) {
                if (buf[i] == '$' && containsSlice(buf, off, i - off)) {
                    return true;
                }
            }
            return false;
        }

        public boolean containsInternalOrArrayType(byte[] buf, int off, int len) {
            if (len <= 0 || maxLen == 0) {
                return false;
            }
            if (buf[off] == '[') {
                int p = off + 1;
                int end = off + len;
                while (p < end && buf[p] == '[') {
                    p++;
                }
                if (p >= end || buf[p] != 'L' || buf[end - 1] != ';') {
                    return false;
                }
                int innerLen = end - 1 - (p + 1);
                return innerLen > 0 && containsTypeOrOuterPrefix(buf, p + 1, innerLen);
            }
            return containsTypeOrOuterPrefix(buf, off, len);
        }

        private static int hashSlice(byte[] b, int off, int len) {
            int h = 0x811c9dc5;
            for (int i = 0; i < len; i++) {
                h ^= (b[off + i] & 0xFF);
                h *= 0x01000193;
            }
            h ^= (h >>> 16);
            return h;
        }
    }

    @FunctionalInterface
    public interface StaticFieldDescriptorMatcher {
        boolean matchesDeclaredDescriptor(String owner, String fieldName, String descriptor);
    }

    /**
     * Resolves whether a type or declared class hierarchy carries any field or method remappings.
     */
    public interface MemberOwnerMappingCheck {
        boolean ownerHasMappings(String ownerInternalName);

        boolean classHasMappings(String thisName, String superName, String[] interfaces);
    }

    /**
     * Conservative proof that {@code FMLRemappingAdapter} + {@code StaticFixingMethodVisitor}
     * cannot modify any type, field name, method name, signature, or static field descriptor in {@code bytes}.
     */
    public static boolean canProveUnmapped(byte[] bytes, Utf8ByteSet changedClasses, Utf8ByteSet changedMembers) {
        return canProveUnmapped(bytes, changedClasses, changedMembers, null, null);
    }

    public static boolean canProveUnmapped(
            byte[] bytes,
            Utf8ByteSet changedClasses,
            Utf8ByteSet changedMembers,
            StaticFieldDescriptorMatcher staticFieldMatcher) {
        return canProveUnmapped(bytes, changedClasses, changedMembers, staticFieldMatcher, null);
    }

    public static boolean canProveUnmapped(
            byte[] bytes,
            Utf8ByteSet changedClasses,
            Utf8ByteSet changedMembers,
            StaticFieldDescriptorMatcher staticFieldMatcher,
            MemberOwnerMappingCheck memberOwnerCheck) {
        if (bytes == null || bytes.length < 16 || readInt(bytes, 0) != MAGIC) {
            return false;
        }
        int cpCount = readUnsignedShort(bytes, 8);
        if (cpCount <= 1) {
            return false;
        }
        ScanWorkspace workspace = acquireWorkspace();
        try {
            if (!scanConstantPool(bytes, cpCount, workspace, changedClasses)) {
                return false;
            }
            if (workspace.utf8HazardClasses != changedClasses) {
                workspace.hasUtf8Hazard = false;
                for (int i = 1; i < cpCount; i++) {
                    int off = workspace.utf8Offsets[i];
                    if (off > 0
                            && scanUtf8ForDeobfHazard(bytes, off, readUnsignedShort(bytes, off - 2), changedClasses)) {
                        workspace.hasUtf8Hazard = true;
                        break;
                    }
                }
                workspace.utf8HazardClasses = changedClasses;
            }
            if (workspace.hasUtf8Hazard) {
                return false;
            }
            return canProveUnmapped(
                    bytes, changedClasses, changedMembers, staticFieldMatcher, memberOwnerCheck, cpCount, workspace);
        } finally {
            workspace.busy = false;
        }
    }

    private static boolean scanConstantPool(
            byte[] bytes, int cpCount, ScanWorkspace workspace, Utf8ByteSet changedClasses) {
        if (workspace.matchesPool(bytes)) {
            return true;
        }
        workspace.poolEnd = -1;
        workspace.prepare(cpCount);
        int[] utf8Offsets = workspace.utf8Offsets;
        int[] classNameIndices = workspace.classNameIndices;
        int[] natName = workspace.natName;
        int[] natDesc = workspace.natDesc;
        int[] classList = workspace.classList;
        int[] natList = workspace.natList;
        int[] memberRefClass = workspace.memberRefClass;
        int[] memberRefNat = workspace.memberRefNat;
        int classCount = 0;
        int natCount = 0;
        int memberRefCount = 0;
        int dynamicCount = 0;

        int pos = 10;
        for (int i = 1; i < cpCount; i++) {
            if (pos >= bytes.length) {
                return false;
            }
            int tag = bytes[pos++] & 0xFF;
            switch (tag) {
                case TAG_UTF8 -> {
                    if (pos + 2 > bytes.length) {
                        return false;
                    }
                    int len = readUnsignedShort(bytes, pos);
                    pos += 2;
                    if (pos + len > bytes.length) {
                        return false;
                    }
                    utf8Offsets[i] = pos;
                    if (changedClasses != null && scanUtf8ForDeobfHazard(bytes, pos, len, changedClasses)) {
                        return false;
                    }
                    pos += len;
                }
                case TAG_FIELDREF, TAG_METHODREF, TAG_INTERFACE_METHODREF -> {
                    if (pos + 4 > bytes.length) {
                        return false;
                    }
                    memberRefClass[memberRefCount] =
                            readUnsignedShort(bytes, pos) | (tag == TAG_FIELDREF ? 0x10000 : 0);
                    memberRefNat[memberRefCount++] = readUnsignedShort(bytes, pos + 2);
                    pos += 4;
                }
                case TAG_DYNAMIC, TAG_INVOKE_DYNAMIC -> {
                    if (pos + 4 > bytes.length) {
                        return false;
                    }
                    workspace.dynamicNat[dynamicCount++] = readUnsignedShort(bytes, pos + 2);
                    pos += 4;
                }
                case TAG_INTEGER, TAG_FLOAT -> {
                    if (pos + 4 > bytes.length) {
                        return false;
                    }
                    pos += 4;
                }
                case TAG_LONG, TAG_DOUBLE -> {
                    if (pos + 8 > bytes.length) {
                        return false;
                    }
                    pos += 8;
                    i++;
                }
                case TAG_CLASS -> {
                    if (pos + 2 > bytes.length) {
                        return false;
                    }
                    classNameIndices[i] = readUnsignedShort(bytes, pos);
                    classList[classCount++] = i;
                    pos += 2;
                }
                case TAG_STRING, TAG_MODULE, TAG_PACKAGE -> {
                    if (pos + 2 > bytes.length) {
                        return false;
                    }
                    pos += 2;
                }
                case TAG_NAME_AND_TYPE -> {
                    if (pos + 4 > bytes.length) {
                        return false;
                    }
                    natName[i] = readUnsignedShort(bytes, pos);
                    natDesc[i] = readUnsignedShort(bytes, pos + 2);
                    natList[natCount++] = i;
                    pos += 4;
                }
                case TAG_METHOD_HANDLE -> {
                    if (pos + 3 > bytes.length) {
                        return false;
                    }
                    pos += 3;
                }
                case TAG_METHOD_TYPE -> {
                    if (pos + 2 > bytes.length) {
                        return false;
                    }
                    pos += 2;
                }
                default -> {
                    return false;
                }
            }
        }

        workspace.classCount = classCount;
        workspace.natCount = natCount;
        workspace.memberRefCount = memberRefCount;
        workspace.dynamicCount = dynamicCount;
        workspace.utf8HazardClasses = changedClasses;
        workspace.hasUtf8Hazard = false;
        workspace.rememberPool(bytes, pos);
        return true;
    }

    private static boolean canProveUnmapped(
            byte[] bytes,
            Utf8ByteSet changedClasses,
            Utf8ByteSet changedMembers,
            StaticFieldDescriptorMatcher staticFieldMatcher,
            MemberOwnerMappingCheck memberOwnerCheck,
            int cpCount,
            ScanWorkspace workspace) {
        int[] utf8Offsets = workspace.utf8Offsets;
        int[] classNameIndices = workspace.classNameIndices;
        int[] natName = workspace.natName;
        int[] natDesc = workspace.natDesc;
        int[] classList = workspace.classList;
        int[] natList = workspace.natList;
        int classCount = workspace.classCount;
        int natCount = workspace.natCount;
        int pos = workspace.poolEnd;

        if (!changedClasses.isEmpty()) {
            for (int i = 0; i < classCount; i++) {
                int utfIdx = classNameIndices[classList[i]];
                if (utfIdx <= 0 || utfIdx >= cpCount) {
                    continue;
                }
                int off = utf8Offsets[utfIdx];
                if (off <= 0) {
                    continue;
                }
                int len = readUnsignedShort(bytes, off - 2);
                if (changedClasses.containsInternalOrArrayType(bytes, off, len)) {
                    return false;
                }
            }
        }

        boolean anyNatMemberHit = false;
        if (!changedMembers.isEmpty()) {
            for (int i = 0; i < natCount; i++) {
                int utfIdx = natName[natList[i]];
                if (utfIdx <= 0 || utfIdx >= cpCount) {
                    continue;
                }
                int off = utf8Offsets[utfIdx];
                if (off <= 0) {
                    continue;
                }
                int len = readUnsignedShort(bytes, off - 2);
                if (changedMembers.containsSlice(bytes, off, len)) {
                    if (memberOwnerCheck == null) {
                        return false;
                    }
                    anyNatMemberHit = true;
                    break;
                }
            }
        }

        // Guard StaticFixingMethodVisitor.visitFieldInsn (GETSTATIC net/minecraft/* returning Lnet/minecraft/*)
        for (int i = 0; i < workspace.memberRefCount; i++) {
            int encodedClass = workspace.memberRefClass[i];
            if ((encodedClass & 0x10000) == 0) {
                continue;
            }
            int clsIdx = encodedClass & 0xFFFF;
            int natIdx = workspace.memberRefNat[i];
            if (clsIdx <= 0 || clsIdx >= cpCount || natIdx <= 0 || natIdx >= cpCount) {
                continue;
            }
            int ownerUtfIdx = classNameIndices[clsIdx];
            int descUtfIdx = natDesc[natIdx];
            if (ownerUtfIdx <= 0 || ownerUtfIdx >= cpCount || descUtfIdx <= 0 || descUtfIdx >= cpCount) {
                continue;
            }
            int ownerOff = utf8Offsets[ownerUtfIdx];
            int descOff = utf8Offsets[descUtfIdx];
            if (ownerOff <= 0 || descOff <= 0) {
                continue;
            }
            int ownerLen = readUnsignedShort(bytes, ownerOff - 2);
            if (startsWithAscii(bytes, ownerOff, ownerLen, NET_MINECRAFT_BYTES)) {
                int descLen = readUnsignedShort(bytes, descOff - 2);
                if (startsWithAscii(bytes, descOff, descLen, LNET_MINECRAFT_BYTES)) {
                    if (staticFieldMatcher == null) {
                        return false;
                    }
                    int nameIdx = natName[natIdx];
                    if (nameIdx <= 0 || nameIdx >= cpCount) {
                        return false;
                    }
                    int nameOff = utf8Offsets[nameIdx];
                    if (nameOff <= 0) {
                        return false;
                    }
                    int nameLen = readUnsignedShort(bytes, nameOff - 2);
                    String owner = decodeModifiedUtf8(bytes, ownerOff, ownerLen);
                    String fieldName = decodeModifiedUtf8(bytes, nameOff, nameLen);
                    String desc = decodeModifiedUtf8(bytes, descOff, descLen);
                    if (!staticFieldMatcher.matchesDeclaredDescriptor(owner, fieldName, desc)) {
                        return false;
                    }
                }
            }
        }

        // Check declared fields_info & methods_info names + validate Code attributes aren't missing visitMaxs
        if (pos + 8 > bytes.length) {
            return false;
        }
        int classHeaderPos = pos;
        int ifaceCount = readUnsignedShort(bytes, pos + 6);
        pos += 8 + ifaceCount * 2;
        if (pos + 2 > bytes.length) {
            return false;
        }
        int fieldsCount = readUnsignedShort(bytes, pos);
        pos += 2;
        boolean checkMem = !changedMembers.isEmpty();
        boolean anyDeclMemberHit = false;
        for (int f = 0; f < fieldsCount; f++) {
            if (pos + 8 > bytes.length) {
                return false;
            }
            if (checkMem && !anyDeclMemberHit) {
                int nameIdx = readUnsignedShort(bytes, pos + 2);
                if (isUtf8InSet(bytes, cpCount, utf8Offsets, nameIdx, changedMembers)) {
                    if (memberOwnerCheck == null) {
                        return false;
                    }
                    anyDeclMemberHit = true;
                }
            }
            int attrsCount = readUnsignedShort(bytes, pos + 6);
            pos = skipAttributes(bytes, pos + 8, attrsCount);
            if (pos < 0) {
                return false;
            }
        }
        if (pos + 2 > bytes.length) {
            return false;
        }
        int methodsCount = readUnsignedShort(bytes, pos);
        pos += 2;
        for (int m = 0; m < methodsCount; m++) {
            if (pos + 8 > bytes.length) {
                return false;
            }
            if (checkMem && !anyDeclMemberHit) {
                int nameIdx = readUnsignedShort(bytes, pos + 2);
                if (isUtf8InSet(bytes, cpCount, utf8Offsets, nameIdx, changedMembers)) {
                    if (memberOwnerCheck == null) {
                        return false;
                    }
                    anyDeclMemberHit = true;
                }
            }
            int attrsCount = readUnsignedShort(bytes, pos + 6);
            pos = inspectAndSkipMethodAttributes(bytes, cpCount, utf8Offsets, pos + 8, attrsCount);
            if (pos < 0) {
                return false;
            }
        }
        if (!anyNatMemberHit && !anyDeclMemberHit) {
            recordHeaderFromHeaderPos(bytes, cpCount, workspace, classHeaderPos);
            return true;
        }
        return verifyChangedMembersUnmapped(
                bytes,
                cpCount,
                utf8Offsets,
                classNameIndices,
                natName,
                natList,
                natCount,
                classHeaderPos,
                pos,
                changedMembers,
                memberOwnerCheck,
                anyNatMemberHit,
                anyDeclMemberHit,
                workspace);
    }

    private static void recordHeaderFromHeaderPos(
            byte[] bytes, int cpCount, ScanWorkspace workspace, int classHeaderPos) {
        if (classHeaderPos + 8 > bytes.length) {
            return;
        }
        int thisIdx = readUnsignedShort(bytes, classHeaderPos + 2);
        String thisName = resolveClassName(bytes, cpCount, workspace, thisIdx);
        if (thisName == null || DeobfRuntimeHelper.getCachedSuperHeader(thisName) != null) {
            return;
        }
        int superIdx = readUnsignedShort(bytes, classHeaderPos + 4);
        int ifaceCount = readUnsignedShort(bytes, classHeaderPos + 6);
        int ifacePos = classHeaderPos + 8;
        if (ifacePos + ifaceCount * 2 > bytes.length) {
            return;
        }
        String superName = resolveClassName(bytes, cpCount, workspace, superIdx);
        String[] interfaces = ifaceCount == 0 ? EMPTY_INTERFACES : new String[ifaceCount];
        for (int i = 0; i < ifaceCount; i++) {
            interfaces[i] = resolveClassName(bytes, cpCount, workspace, readUnsignedShort(bytes, ifacePos + i * 2));
        }
        DeobfRuntimeHelper.recordSuperHeader(thisName, new SuperHeader(superName, interfaces));
    }

    /**
     * Slow-path verification run only when a class mentions a member name that collides with an obfuscated member.
     * Proves every such reference targets an unmapped owner class and any declared colliding member is on an
     * unmapped class.
     */
    private static boolean verifyChangedMembersUnmapped(
            byte[] bytes,
            int cpCount,
            int[] utf8Offsets,
            int[] classNameIndices,
            int[] natName,
            int[] natList,
            int natCount,
            int classHeaderPos,
            int classAttrsPos,
            Utf8ByteSet changedMembers,
            MemberOwnerMappingCheck memberOwnerCheck,
            boolean anyNatMemberHit,
            boolean anyDeclMemberHit,
            ScanWorkspace workspace) {
        if (memberOwnerCheck == null) {
            return false;
        }
        if (anyDeclMemberHit) {
            int thisIdx = readUnsignedShort(bytes, classHeaderPos + 2);
            int superIdx = readUnsignedShort(bytes, classHeaderPos + 4);
            int ifaceCount = readUnsignedShort(bytes, classHeaderPos + 6);
            int ifacePos = classHeaderPos + 8;
            if (ifacePos + ifaceCount * 2 > bytes.length) {
                return false;
            }
            String thisName = resolveClassName(bytes, cpCount, workspace, thisIdx);
            if (thisName == null) {
                return false;
            }
            String superName = resolveClassName(bytes, cpCount, workspace, superIdx);
            String[] interfaces = ifaceCount == 0 ? EMPTY_INTERFACES : new String[ifaceCount];
            for (int i = 0; i < ifaceCount; i++) {
                interfaces[i] = resolveClassName(bytes, cpCount, workspace, readUnsignedShort(bytes, ifacePos + i * 2));
            }
            DeobfRuntimeHelper.recordSuperHeader(thisName, new SuperHeader(superName, interfaces));
            if (memberOwnerCheck.classHasMappings(thisName, superName, interfaces)) {
                return false;
            }
            if (!anyNatMemberHit) {
                return true;
            }
            return verifyNatMembersUnmapped(
                    bytes,
                    cpCount,
                    utf8Offsets,
                    classNameIndices,
                    natName,
                    natList,
                    natCount,
                    classHeaderPos,
                    classAttrsPos,
                    changedMembers,
                    memberOwnerCheck,
                    thisName,
                    Boolean.FALSE,
                    workspace);
        }
        if (!anyNatMemberHit) {
            return true;
        }
        int thisIdx = readUnsignedShort(bytes, classHeaderPos + 2);
        String thisName = resolveClassName(bytes, cpCount, workspace, thisIdx);
        return verifyNatMembersUnmapped(
                bytes,
                cpCount,
                utf8Offsets,
                classNameIndices,
                natName,
                natList,
                natCount,
                classHeaderPos,
                classAttrsPos,
                changedMembers,
                memberOwnerCheck,
                thisName,
                null,
                workspace);
    }

    private static boolean verifyNatMembersUnmapped(
            byte[] bytes,
            int cpCount,
            int[] utf8Offsets,
            int[] classNameIndices,
            int[] natName,
            int[] natList,
            int natCount,
            int classHeaderPos,
            int classAttrsPos,
            Utf8ByteSet changedMembers,
            MemberOwnerMappingCheck memberOwnerCheck,
            String thisName,
            Boolean thisHasMappingsCache,
            ScanWorkspace workspace) {
        Boolean thisMapped = thisHasMappingsCache;
        byte[] natState = workspace.natState;
        Arrays.fill(natState, 0, cpCount, (byte) 0);
        for (int i = 0; i < natCount; i++) {
            int natIdx = natList[i];
            if (isUtf8InSet(bytes, cpCount, utf8Offsets, natName[natIdx], changedMembers)) {
                natState[natIdx] = 1;
            }
        }

        for (int i = 0; i < workspace.memberRefCount; i++) {
            int clsIdx = workspace.memberRefClass[i] & 0xFFFF;
            int natIdx = workspace.memberRefNat[i];
            if (natIdx <= 0 || natIdx >= cpCount || (natState[natIdx] & 1) == 0) {
                continue;
            }
            String owner = resolveClassName(bytes, cpCount, workspace, clsIdx);
            if (owner == null) {
                return false;
            }
            if (owner.equals(thisName)) {
                if (thisMapped == null) {
                    int superIdx = readUnsignedShort(bytes, classHeaderPos + 4);
                    int ifaceCount = readUnsignedShort(bytes, classHeaderPos + 6);
                    int ifacePos = classHeaderPos + 8;
                    if (ifacePos + ifaceCount * 2 > bytes.length) {
                        return false;
                    }
                    String superName = resolveClassName(bytes, cpCount, workspace, superIdx);
                    String[] interfaces = ifaceCount == 0 ? EMPTY_INTERFACES : new String[ifaceCount];
                    for (int k = 0; k < ifaceCount; k++) {
                        interfaces[k] =
                                resolveClassName(bytes, cpCount, workspace, readUnsignedShort(bytes, ifacePos + k * 2));
                    }
                    thisMapped = memberOwnerCheck.classHasMappings(thisName, superName, interfaces);
                }
                if (thisMapped) {
                    return false;
                }
            } else if (memberOwnerCheck.ownerHasMappings(owner)) {
                return false;
            }
            natState[natIdx] |= 2;
        }
        for (int i = 0; i < workspace.dynamicCount; i++) {
            int natIdx = workspace.dynamicNat[i];
            if (natIdx > 0 && natIdx < cpCount && (natState[natIdx] & 1) != 0) {
                return false;
            }
        }

        if (classAttrsPos + 2 > bytes.length) {
            return false;
        }
        int attrCount = readUnsignedShort(bytes, classAttrsPos);
        int attrPos = classAttrsPos + 2;
        for (int a = 0; a < attrCount; a++) {
            if (attrPos + 6 > bytes.length) {
                return false;
            }
            int nameIdx = readUnsignedShort(bytes, attrPos);
            int attrLen = readInt(bytes, attrPos + 2);
            if (attrLen < 0 || attrPos + 6L + attrLen > bytes.length) {
                return false;
            }
            if (attrLen >= 4 && nameIdx > 0 && nameIdx < cpCount) {
                int nameOff = utf8Offsets[nameIdx];
                if (nameOff > 0
                        && readUnsignedShort(bytes, nameOff - 2) == ENCLOSING_METHOD_BYTES.length
                        && startsWithAscii(bytes, nameOff, ENCLOSING_METHOD_BYTES.length, ENCLOSING_METHOD_BYTES)) {
                    int encCls = readUnsignedShort(bytes, attrPos + 6);
                    int encNat = readUnsignedShort(bytes, attrPos + 8);
                    if (encNat > 0 && encNat < cpCount && (natState[encNat] & 1) != 0) {
                        String encOwner = resolveClassName(bytes, cpCount, workspace, encCls);
                        if (encOwner == null || memberOwnerCheck.ownerHasMappings(encOwner)) {
                            return false;
                        }
                        natState[encNat] |= 2;
                    }
                }
            }
            attrPos += 6 + attrLen;
        }

        for (int i = 0; i < natCount; i++) {
            int natIdx = natList[i];
            if (natState[natIdx] == 1) {
                return false;
            }
        }
        return true;
    }

    private static int inspectAndSkipMethodAttributes(
            byte[] bytes, int cpCount, int[] utf8Offsets, int pos, int attrCount) {
        for (int a = 0; a < attrCount; a++) {
            if (pos + 6 > bytes.length) {
                return -1;
            }
            int attrNameIdx = readUnsignedShort(bytes, pos);
            int attrLen = readInt(bytes, pos + 2);
            if (attrLen < 0 || pos + 6L + attrLen > bytes.length) {
                return -1;
            }
            if (attrLen >= 8 && attrNameIdx > 0 && attrNameIdx < cpCount) {
                int nameOff = utf8Offsets[attrNameIdx];
                if (nameOff > 0
                        && readUnsignedShort(bytes, nameOff - 2) == 4
                        && bytes[nameOff] == 'C'
                        && bytes[nameOff + 1] == 'o'
                        && bytes[nameOff + 2] == 'd'
                        && bytes[nameOff + 3] == 'e') {
                    int maxStack = readUnsignedShort(bytes, pos + 6);
                    int codeLen = readInt(bytes, pos + 10);
                    // Detect ASM generators that omitted visitMaxs(0, 0), leaving max_stack = 0 on non-trivial code
                    if (maxStack == 0
                            && codeLen > 0
                            && (pos + 15 > bytes.length || codeLen > 1 || (bytes[pos + 14] & 0xFF) != 0xB1)) {
                        return -1;
                    }
                }
            }
            pos += 6 + attrLen;
        }
        return pos;
    }

    private static final int TYPE = 1;
    private static final int SEMI = 2;
    private static final int DOT = 4;
    private static final int BANG = 8;
    private static final byte[] SIGNATURE_MARKERS = new byte[256];

    static {
        SIGNATURE_MARKERS['L'] = TYPE;
        SIGNATURE_MARKERS[';'] = SEMI;
        SIGNATURE_MARKERS['.'] = DOT;
        SIGNATURE_MARKERS['!'] = BANG;
    }

    private static boolean scanUtf8ForDeobfHazard(byte[] buf, int off, int len, Utf8ByteSet changedClasses) {
        if (len < 2) {
            return false;
        }
        int end = off + len;
        int flags = 0;
        for (int i = off; i < end; i++) {
            flags |= SIGNATURE_MARKERS[buf[i] & 0xff];
        }
        if ((flags & BANG) != 0) {
            for (int i = off; i + 1 < end; i++) {
                if (buf[i] == '!' && buf[i + 1] == '*') {
                    return true;
                }
            }
        }
        if ((flags & (TYPE | SEMI)) != (TYPE | SEMI) || changedClasses.isEmpty()) {
            return false;
        }
        if ((flags & DOT) != 0) {
            return scanDotSignatureHazard(buf, off, end, changedClasses);
        }
        int i = off;
        while (i < end) {
            if (buf[i] == 'L') {
                int start = i + 1;
                int semi = start;
                int firstLt = -1;
                while (semi < end && buf[semi] != ';') {
                    byte ch = buf[semi];
                    if ((ch & 0xFF) < 33) {
                        semi = -1;
                        break;
                    }
                    if (ch == '<' && firstLt < 0) {
                        firstLt = semi;
                    }
                    semi++;
                }
                if (semi > start && semi < end) {
                    if (firstLt > start) {
                        if (changedClasses.containsTypeOrOuterPrefix(buf, start, firstLt - start)) {
                            return true;
                        }
                        i = firstLt + 1;
                        continue;
                    }
                    if (changedClasses.containsTypeOrOuterPrefix(buf, start, semi - start)) {
                        return true;
                    }
                    i = semi + 1;
                    continue;
                }
            }
            i++;
        }
        return false;
    }

    /**
     * Exact zero-false-skip check for UTF-8 entries containing {@code L}, {@code .}, and {@code ;}.
     * Parses JVMS ClassTypeSignature tokens ({@code Lpkg/Outer<...>.Inner;}) tracking {@code <...>} depth
     * and checks compound {@code $}-joined inner names against {@code changedClasses}.
     */
    private static boolean scanDotSignatureHazard(byte[] buf, int off, int end, Utf8ByteSet changedClasses) {
        byte[] compound = null;
        int i = off;
        while (i < end) {
            if (buf[i] != 'L') {
                i++;
                continue;
            }
            int start = i + 1;
            int p = start;
            int depth = 0;
            int segStart = start;
            int firstAngle = -1;
            int compLen = 0;
            boolean seenDot = false;
            boolean valid = false;

            while (p < end) {
                byte ch = buf[p];
                if ((ch & 0xFF) < 33) {
                    break;
                }
                if (depth > 0) {
                    if (ch == '<') {
                        depth++;
                    } else if (ch == '>') {
                        depth--;
                    }
                    p++;
                    continue;
                }
                if (ch == '<' || ch == '.' || ch == ';') {
                    if (ch == '<' && segStart < 0) {
                        break;
                    }
                    if (segStart >= 0) {
                        if (p == segStart) {
                            break;
                        }
                        int segLen = p - segStart;
                        if (!seenDot) {
                            if (changedClasses.containsTypeOrOuterPrefix(buf, segStart, segLen)) {
                                return true;
                            }
                            if (ch != ';') {
                                if (compound == null || segLen > compound.length) {
                                    compound = signatureBuffer(end - start);
                                }
                                System.arraycopy(buf, segStart, compound, 0, segLen);
                                compLen = segLen;
                            }
                        } else {
                            int need = compLen + 1 + segLen;
                            if (compound == null) {
                                compound = signatureBuffer(end - start);
                            } else if (need > compound.length) {
                                byte[] larger = signatureBuffer(need);
                                System.arraycopy(compound, 0, larger, 0, compLen);
                                compound = larger;
                            }
                            compound[compLen++] = '$';
                            System.arraycopy(buf, segStart, compound, compLen, segLen);
                            compLen += segLen;
                            if (changedClasses.containsTypeOrOuterPrefix(compound, 0, compLen)) {
                                return true;
                            }
                        }
                    }
                    if (ch == '<') {
                        if (firstAngle < 0) {
                            firstAngle = p;
                        }
                        segStart = -1;
                        depth = 1;
                    } else if (ch == '.') {
                        seenDot = true;
                        segStart = p + 1;
                    } else {
                        valid = true;
                        break;
                    }
                } else if (segStart < 0) {
                    break;
                }
                p++;
            }

            i = valid ? (firstAngle >= 0 ? firstAngle : p) + 1 : i + 1;
        }
        return false;
    }

    private static boolean isUtf8InSet(byte[] bytes, int cpCount, int[] utf8Offsets, int utfIdx, Utf8ByteSet set) {
        if (utfIdx <= 0 || utfIdx >= cpCount) {
            return false;
        }
        int off = utf8Offsets[utfIdx];
        if (off <= 0) {
            return false;
        }
        int len = readUnsignedShort(bytes, off - 2);
        return set.containsSlice(bytes, off, len);
    }

    private static int skipAttributes(byte[] bytes, int pos, int attrCount) {
        for (int a = 0; a < attrCount; a++) {
            if (pos + 6 > bytes.length) {
                return -1;
            }
            int attrLen = readInt(bytes, pos + 2);
            if (attrLen < 0 || pos + 6L + attrLen > bytes.length) {
                return -1;
            }
            pos += 6 + attrLen;
        }
        return pos;
    }

    private static boolean startsWithAscii(byte[] bytes, int off, int len, byte[] prefix) {
        int pLen = prefix.length;
        if (len < pLen) {
            return false;
        }
        for (int i = 0; i < pLen; i++) {
            if (bytes[off + i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static byte[] encodeModifiedUtf8(String s) {
        int len = s.length();
        boolean allAscii = true;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c == 0 || c >= 0x80) {
                allAscii = false;
                break;
            }
        }
        if (allAscii) {
            byte[] out = new byte[len];
            for (int i = 0; i < len; i++) {
                out[i] = (byte) s.charAt(i);
            }
            return out;
        }
        byte[] tmp = new byte[len * 3];
        int p = 0;
        for (int i = 0; i < len; i++) {
            int c = s.charAt(i);
            if (c >= 0x0001 && c <= 0x007F) {
                tmp[p++] = (byte) c;
            } else if (c > 0x07FF) {
                tmp[p++] = (byte) (0xE0 | ((c >> 12) & 0x0F));
                tmp[p++] = (byte) (0x80 | ((c >> 6) & 0x3F));
                tmp[p++] = (byte) (0x80 | (c & 0x3F));
            } else {
                tmp[p++] = (byte) (0xC0 | ((c >> 6) & 0x1F));
                tmp[p++] = (byte) (0x80 | (c & 0x3F));
            }
        }
        return Arrays.copyOf(tmp, p);
    }

    private ClassFileScanner() {}

    public static final String[] EMPTY_INTERFACES = new String[0];

    public static final class SuperHeader {
        public final String superName;
        public final String[] interfaces;

        public SuperHeader(String superName, String[] interfaces) {
            this.superName = superName;
            this.interfaces = interfaces != null ? interfaces : EMPTY_INTERFACES;
        }
    }

    /**
     * Zero-allocation scan that returns the byte offset immediately following the constant pool,
     * or {@code -1} if {@code bytes} is not a valid classfile header.
     */
    public static int findConstantPoolEnd(byte[] bytes) {
        if (bytes == null || bytes.length < 16 || readInt(bytes, 0) != MAGIC) {
            return -1;
        }
        int cpCount = readUnsignedShort(bytes, 8);
        if (cpCount <= 1) {
            return -1;
        }
        ScanWorkspace cached = WORKSPACE.get();
        while (cached != null) {
            if (!cached.busy && cached.matchesPool(bytes)) {
                return cached.poolEnd;
            }
            cached = cached.nested;
        }
        int pos = 10;
        for (int i = 1; i < cpCount; i++) {
            if (pos >= bytes.length) {
                return -1;
            }
            int tag = bytes[pos++] & 0xFF;
            switch (tag) {
                case TAG_UTF8 -> {
                    if (pos + 2 > bytes.length) {
                        return -1;
                    }
                    int len = readUnsignedShort(bytes, pos);
                    pos += 2 + len;
                    if (pos > bytes.length) {
                        return -1;
                    }
                }
                case TAG_INTEGER,
                        TAG_FLOAT,
                        TAG_FIELDREF,
                        TAG_METHODREF,
                        TAG_INTERFACE_METHODREF,
                        TAG_NAME_AND_TYPE,
                        TAG_DYNAMIC,
                        TAG_INVOKE_DYNAMIC -> {
                    pos += 4;
                    if (pos > bytes.length) {
                        return -1;
                    }
                }
                case TAG_LONG, TAG_DOUBLE -> {
                    pos += 8;
                    if (pos > bytes.length) {
                        return -1;
                    }
                    i++;
                }
                case TAG_CLASS, TAG_STRING, TAG_METHOD_TYPE, TAG_MODULE, TAG_PACKAGE -> {
                    pos += 2;
                    if (pos > bytes.length) {
                        return -1;
                    }
                }
                case TAG_METHOD_HANDLE -> {
                    pos += 3;
                    if (pos > bytes.length) {
                        return -1;
                    }
                }
                default -> {
                    return -1;
                }
            }
        }
        return pos;
    }

    public static final class DeobfScanResult {
        public final boolean validClassFile;
        public final String thisName;
        public final String superName;
        public final String[] interfaces;
        public final String[] classRefs;
        public final boolean containsMinecraftPrefix;
        public final boolean mentionsObfuscatedType;

        DeobfScanResult(
                boolean validClassFile,
                String thisName,
                String superName,
                String[] interfaces,
                String[] classRefs,
                boolean containsMinecraftPrefix,
                boolean mentionsObfuscatedType) {
            this.validClassFile = validClassFile;
            this.thisName = thisName;
            this.superName = superName;
            this.interfaces = interfaces;
            this.classRefs = classRefs;
            this.containsMinecraftPrefix = containsMinecraftPrefix;
            this.mentionsObfuscatedType = mentionsObfuscatedType;
        }
    }

    /**
     * Reads only {@code superName} and {@code interfaces[]} from raw class bytes.
     * Returns null if {@code bytes} is not a valid classfile header.
     */
    public static SuperHeader readSuperAndInterfaces(byte[] bytes) {
        if (bytes == null || bytes.length < 16 || readInt(bytes, 0) != MAGIC) {
            return null;
        }
        int cpCount = readUnsignedShort(bytes, 8);
        if (cpCount <= 1) {
            return null;
        }
        ScanWorkspace workspace = acquireWorkspace();
        try {
            if (!scanConstantPool(bytes, cpCount, workspace, null)) {
                return null;
            }
            return readSuperAndInterfaces(bytes, cpCount, workspace);
        } finally {
            workspace.busy = false;
        }
    }

    private static SuperHeader readSuperAndInterfaces(byte[] bytes, int cpCount, ScanWorkspace workspace) {
        int pos = workspace.poolEnd;
        if (pos < 0 || pos + 8 > bytes.length) {
            return null;
        }
        // pos: access_flags(2), this_class(2), super_class(2), interfaces_count(2)
        int superIdx = readUnsignedShort(bytes, pos + 4);
        int ifaceCount = readUnsignedShort(bytes, pos + 6);
        int ifacePos = pos + 8;
        if (ifacePos + ifaceCount * 2 > bytes.length) {
            return null;
        }
        String superName = resolveClassName(bytes, cpCount, workspace, superIdx);
        String[] interfaces = ifaceCount == 0 ? EMPTY_INTERFACES : new String[ifaceCount];
        for (int i = 0; i < ifaceCount; i++) {
            int idx = readUnsignedShort(bytes, ifacePos + i * 2);
            interfaces[i] = resolveClassName(bytes, cpCount, workspace, idx);
        }
        return new SuperHeader(superName, interfaces);
    }

    /**
     * Scans header + constant pool for any reference to {@code net/minecraft/} or obfuscated classes.
     */
    public static DeobfScanResult scanForDeobf(byte[] bytes, Set<String> obfClassNames) {
        if (bytes == null || bytes.length < 16 || readInt(bytes, 0) != MAGIC) {
            return new DeobfScanResult(false, null, null, new String[0], new String[0], true, true);
        }
        int cpCount = readUnsignedShort(bytes, 8);
        if (cpCount <= 1) {
            return new DeobfScanResult(false, null, null, new String[0], new String[0], true, true);
        }
        int[] utf8Offsets = new int[cpCount];
        int[] classNameIndices = new int[cpCount];
        int[] descriptorIndices = new int[cpCount];
        int[] classList = new int[cpCount];
        int[] counts = new int[2]; // [0]=classCount, [1]=descCount

        int pos = skipConstantPool(
                bytes, 10, cpCount, utf8Offsets, classNameIndices, descriptorIndices, classList, counts);
        if (pos < 0 || pos + 8 > bytes.length) {
            return new DeobfScanResult(false, null, null, new String[0], new String[0], true, true);
        }

        boolean hasMinecraftPrefix = false;
        for (int i = 1; i < cpCount; i++) {
            int off = utf8Offsets[i];
            if (off > 0) {
                int len = readUnsignedShort(bytes, off - 2);
                if (len >= NET_MINECRAFT_BYTES.length && containsAscii(bytes, off, len, NET_MINECRAFT_BYTES)) {
                    hasMinecraftPrefix = true;
                    break;
                }
            }
        }

        int thisIdx = readUnsignedShort(bytes, pos + 2);
        int superIdx = readUnsignedShort(bytes, pos + 4);
        int ifaceCount = readUnsignedShort(bytes, pos + 6);
        int ifacePos = pos + 8;
        if (ifacePos + ifaceCount * 2 > bytes.length) {
            return new DeobfScanResult(false, null, null, new String[0], new String[0], true, true);
        }

        String thisName = resolveClassName(bytes, cpCount, utf8Offsets, classNameIndices, thisIdx);
        String superName = resolveClassName(bytes, cpCount, utf8Offsets, classNameIndices, superIdx);
        String[] interfaces = new String[ifaceCount];
        for (int i = 0; i < ifaceCount; i++) {
            interfaces[i] = resolveClassName(
                    bytes, cpCount, utf8Offsets, classNameIndices, readUnsignedShort(bytes, ifacePos + i * 2));
        }

        int classCount = counts[0];
        String[] classRefs = new String[classCount];
        boolean mentionsObf = isMappedType(thisName, obfClassNames) || isMappedType(superName, obfClassNames);
        for (int i = 0; i < classCount; i++) {
            String cname = resolveClassName(bytes, cpCount, utf8Offsets, classNameIndices, classList[i]);
            classRefs[i] = cname;
            if (!mentionsObf && isMappedType(cname, obfClassNames)) {
                mentionsObf = true;
            }
        }

        if (!mentionsObf) {
            int descCount = counts[1];
            for (int i = 0; i < descCount; i++) {
                int utfIdx = descriptorIndices[i];
                if (utfIdx > 0 && utfIdx < cpCount) {
                    int off = utf8Offsets[utfIdx];
                    if (off > 0) {
                        int len = readUnsignedShort(bytes, off - 2);
                        if (descriptorContainsObfType(bytes, off, len, obfClassNames)) {
                            mentionsObf = true;
                            break;
                        }
                    }
                }
            }
        }

        // Also check generic/signature UTF8s just in case (any UTF8 containing 'L' and ';' or '<')
        if (!mentionsObf) {
            for (int i = 1; i < cpCount; i++) {
                int off = utf8Offsets[i];
                if (off > 0) {
                    int len = readUnsignedShort(bytes, off - 2);
                    if (len >= 3
                            && hasClassTokenMarker(bytes, off, len)
                            && descriptorContainsObfType(bytes, off, len, obfClassNames)) {
                        mentionsObf = true;
                        break;
                    }
                }
            }
        }

        return new DeobfScanResult(true, thisName, superName, interfaces, classRefs, hasMinecraftPrefix, mentionsObf);
    }

    private static int skipConstantPool(
            byte[] bytes,
            int pos,
            int cpCount,
            int[] utf8Offsets,
            int[] classNameIndices,
            int[] descriptorIndices,
            int[] classList,
            int[] counts) {
        int classIdx = 0;
        int descIdx = 0;
        for (int i = 1; i < cpCount; i++) {
            if (pos >= bytes.length) {
                return -1;
            }
            int tag = bytes[pos++] & 0xFF;
            switch (tag) {
                case TAG_UTF8 -> {
                    if (pos + 2 > bytes.length) {
                        return -1;
                    }
                    int len = readUnsignedShort(bytes, pos);
                    pos += 2;
                    if (pos + len > bytes.length) {
                        return -1;
                    }
                    utf8Offsets[i] = pos;
                    pos += len;
                }
                case TAG_INTEGER,
                        TAG_FLOAT,
                        TAG_FIELDREF,
                        TAG_METHODREF,
                        TAG_INTERFACE_METHODREF,
                        TAG_DYNAMIC,
                        TAG_INVOKE_DYNAMIC -> {
                    if (pos + 4 > bytes.length) {
                        return -1;
                    }
                    pos += 4;
                }
                case TAG_LONG, TAG_DOUBLE -> {
                    if (pos + 8 > bytes.length) {
                        return -1;
                    }
                    pos += 8;
                    i++; // takes two constant pool entries
                }
                case TAG_CLASS -> {
                    if (pos + 2 > bytes.length) {
                        return -1;
                    }
                    classNameIndices[i] = readUnsignedShort(bytes, pos);
                    if (classList != null) {
                        classList[classIdx++] = i;
                    }
                    pos += 2;
                }
                case TAG_STRING, TAG_MODULE, TAG_PACKAGE -> {
                    if (pos + 2 > bytes.length) {
                        return -1;
                    }
                    pos += 2;
                }
                case TAG_NAME_AND_TYPE -> {
                    if (pos + 4 > bytes.length) {
                        return -1;
                    }
                    if (descriptorIndices != null) {
                        descriptorIndices[descIdx++] = readUnsignedShort(bytes, pos + 2);
                    }
                    pos += 4;
                }
                case TAG_METHOD_HANDLE -> {
                    if (pos + 3 > bytes.length) {
                        return -1;
                    }
                    pos += 3;
                }
                case TAG_METHOD_TYPE -> {
                    if (pos + 2 > bytes.length) {
                        return -1;
                    }
                    if (descriptorIndices != null) {
                        descriptorIndices[descIdx++] = readUnsignedShort(bytes, pos);
                    }
                    pos += 2;
                }
                default -> {
                    return -1;
                }
            }
        }
        if (counts != null) {
            counts[0] = classIdx;
            counts[1] = descIdx;
        }
        return pos;
    }

    private static String resolveClassName(byte[] bytes, int cpCount, ScanWorkspace workspace, int cpIdx) {
        if (cpIdx <= 0 || cpIdx >= cpCount) {
            return null;
        }
        String name = workspace.resolvedClassNames[cpIdx];
        if (name == null) {
            name = resolveClassName(bytes, cpCount, workspace.utf8Offsets, workspace.classNameIndices, cpIdx);
            workspace.resolvedClassNames[cpIdx] = name;
        }
        return name;
    }

    private static String resolveClassName(
            byte[] bytes, int cpCount, int[] utf8Offsets, int[] classNameIndices, int cpIdx) {
        if (cpIdx <= 0 || cpIdx >= cpCount) {
            return null;
        }
        int utfIdx = classNameIndices[cpIdx];
        if (utfIdx <= 0 || utfIdx >= cpCount) {
            return null;
        }
        int off = utf8Offsets[utfIdx];
        if (off <= 0) {
            return null;
        }
        int len = readUnsignedShort(bytes, off - 2);
        return decodeModifiedUtf8(bytes, off, len);
    }

    static boolean isMappedType(String internalName, Set<String> obfClassNames) {
        if (internalName == null || internalName.isEmpty() || obfClassNames == null || obfClassNames.isEmpty()) {
            return false;
        }
        // Unwrap array types like "[La;" or "[[I"
        int i = 0;
        int len = internalName.length();
        while (i < len && internalName.charAt(i) == '[') {
            i++;
        }
        String clean;
        if (i > 0) {
            if (i >= len || internalName.charAt(i) != 'L' || internalName.charAt(len - 1) != ';') {
                return false;
            }
            clean = internalName.substring(i + 1, len - 1);
        } else {
            clean = internalName;
        }
        if (obfClassNames.contains(clean)) {
            return true;
        }
        int dollar = clean.lastIndexOf('$');
        while (dollar > 0) {
            clean = clean.substring(0, dollar);
            if (obfClassNames.contains(clean)) {
                return true;
            }
            dollar = clean.lastIndexOf('$');
        }
        return false;
    }

    private static boolean hasClassTokenMarker(byte[] bytes, int off, int len) {
        boolean hasL = false;
        boolean hasSemi = false;
        int end = off + len;
        for (int i = off; i < end; i++) {
            byte b = bytes[i];
            if (b == 'L') {
                hasL = true;
            } else if (b == ';') {
                hasSemi = true;
            }
        }
        return hasL && hasSemi;
    }

    private static boolean descriptorContainsObfType(byte[] bytes, int off, int len, Set<String> obfClassNames) {
        if (obfClassNames == null || obfClassNames.isEmpty()) {
            return false;
        }
        int end = off + len;
        int i = off;
        while (i < end) {
            if (bytes[i] == 'L') {
                int start = i + 1;
                int semi = start;
                while (semi < end && bytes[semi] != ';') {
                    // Reject spaces or invalid descriptor chars before ';'
                    if ((bytes[semi] & 0xFF) < 33) {
                        semi = -1;
                        break;
                    }
                    semi++;
                }
                if (semi > start && semi < end) {
                    String token = new String(bytes, start, semi - start, StandardCharsets.UTF_8);
                    // Handle generics like Ljava/util/List<La;>; cleanly by cutting at '<'
                    int gen = token.indexOf('<');
                    if (gen >= 0) {
                        if (isMappedType(token.substring(0, gen), obfClassNames)) {
                            return true;
                        }
                        // Advance only to '<' so inner 'La;' gets scanned too
                        i = start + gen;
                        continue;
                    }
                    if (isMappedType(token, obfClassNames)) {
                        return true;
                    }
                    i = semi + 1;
                    continue;
                }
            }
            i++;
        }
        return false;
    }

    private static boolean containsAscii(byte[] haystack, int off, int len, byte[] needle) {
        int nLen = needle.length;
        int max = off + len - nLen;
        byte first = needle[0];
        for (int i = off; i <= max; i++) {
            if (haystack[i] == first) {
                int j = 1;
                while (j < nLen && haystack[i + j] == needle[j]) {
                    j++;
                }
                if (j == nLen) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int readUnsignedShort(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static String decodeModifiedUtf8(byte[] bytes, int off, int len) {
        for (int i = off, end = off + len; i < end; i++) {
            if ((bytes[i] & 0x80) != 0) {
                char[] out = new char[len];
                int charIdx = 0;
                i = off;
                while (i < end) {
                    int c = bytes[i] & 0xFF;
                    if (c < 128) {
                        out[charIdx++] = (char) c;
                        i++;
                    } else if ((c >> 5) == 0x6 && i + 1 < end) {
                        int c2 = bytes[i + 1] & 0x3F;
                        out[charIdx++] = (char) (((c & 0x1F) << 6) | c2);
                        i += 2;
                    } else if ((c >> 4) == 0xE && i + 2 < end) {
                        int c2 = bytes[i + 1] & 0x3F;
                        int c3 = bytes[i + 2] & 0x3F;
                        out[charIdx++] = (char) (((c & 0x0F) << 12) | (c2 << 6) | c3);
                        i += 3;
                    } else {
                        return new String(bytes, off, len, StandardCharsets.UTF_8);
                    }
                }
                return new String(out, 0, charIdx);
            }
        }
        return new String(bytes, off, len, StandardCharsets.US_ASCII);
    }
}
