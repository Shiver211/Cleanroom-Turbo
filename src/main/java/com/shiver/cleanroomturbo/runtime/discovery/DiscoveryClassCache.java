package com.shiver.cleanroomturbo.runtime.discovery;

import static com.shiver.cleanroomturbo.runtime.discovery.ModDiscoveryRuntimeHelper.ParsedEntry;

import com.shiver.cleanroomturbo.runtime.cache.ArchiveFingerprints;
import com.shiver.cleanroomturbo.runtime.cache.PersistentByteCache;
import com.shiver.cleanroomturbo.runtime.cache.Sha256;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** The game loader still constructs and validates every parser, including nested annotations. */
public final class DiscoveryClassCache {
    public record Store(PersistentByteCache cache, ArchiveFingerprints fingerprints) {
        String key(Path path) throws IOException {
            String hash = fingerprints.ready(path);
            return hash == null ? null : "headers/1/" + hash;
        }
    }

    private static final Map<String, String> AUDITED = Map.of(
            "ASMModParser", "5d8e2cddc7c992593f490d1a8bf9c1d52ad2000c904581334eab37d0be1303e7",
            "ModClassVisitor", "d32e7627561f877a68809db79350baae3050266b720312c4a1c47969acf8e3a6",
            "ModFieldVisitor", "4daac1f76526c7cf68da25e8a6a7ffd1b9ced584a4e0c759c0221959c5a07ad6",
            "ModMethodVisitor", "f56b6352a4e77e4fd9fcb743efc6e3400ac4bd97a8534d951036a4cfca29f3ae");

    static boolean supports(ForgeDiscoveryReader reader) {
        Class<?> parser = reader.parser().getDeclaringClass();
        for (var entry : AUDITED.entrySet()) {
            try (var in = parser.getResourceAsStream(entry.getKey() + ".class")) {
                if (in == null || !entry.getValue().equals(Sha256.of(in))) {
                    return false;
                }
            } catch (IOException | RuntimeException e) {
                return false;
            }
        }
        return true;
    }

    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream(8192);
    private final DataOutputStream out = new DataOutputStream(bytes);

    void add(String name, byte[] input, int length) throws IOException {
        var visitor = new DiscoveryVisitor();
        new ClassReader(input, 0, length)
                .accept(visitor, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        byte[] header = visitor.writer.toByteArray();
        out.writeUTF(name);
        out.writeInt(header.length);
        out.write(header);
    }

    byte[] finish() {
        return bytes.toByteArray();
    }

    static List<ParsedEntry> restore(byte[] bytes, ForgeDiscoveryReader reader)
            throws IOException, ReflectiveOperationException {
        var entries = new ArrayList<ParsedEntry>();
        var in = new DataInputStream(new ByteArrayInputStream(bytes));
        while (in.available() > 0) {
            String name = in.readUTF();
            int length = in.readInt();
            if (length < 16 || length > in.available()) {
                throw new IOException("Invalid discovery class length");
            }
            var input = new ByteArrayInputStream(bytes, bytes.length - in.available(), length);
            entries.add(new ParsedEntry(name, reader.parse(input)));
            in.skipNBytes(length);
        }
        return entries;
    }

    // These are parser inputs only. Never define them or pass them to a transformer.
    private static final class DiscoveryVisitor extends ClassVisitor {
        final ClassWriter writer = new ClassWriter(0);

        DiscoveryVisitor() {
            super(Opcodes.ASM9);
        }

        @Override
        public void visit(int version, int access, String name, String signature, String parent, String[] interfaces) {
            writer.visit(version, access, name, null, parent, interfaces);
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            return writer.visitAnnotation(descriptor, visible);
        }

        @Override
        public FieldVisitor visitField(int access, String name, String desc, String signature, Object value) {
            return new FieldVisitor(api) {
                @Override
                public AnnotationVisitor visitAnnotation(String type, boolean visible) {
                    if (fv == null) {
                        fv = writer.visitField(access, name, desc, null, null);
                    }
                    return fv.visitAnnotation(type, visible);
                }
            };
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions) {
            return new MethodVisitor(api) {
                @Override
                public AnnotationVisitor visitAnnotation(String type, boolean visible) {
                    if (mv == null) {
                        mv = writer.visitMethod(access, name, desc, null, null);
                    }
                    return mv.visitAnnotation(type, visible);
                }
            };
        }
    }
}
