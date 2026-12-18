package com.shiver.cleanroomturbo.runtime.transform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

class NameGuardProbeTest {
    private static boolean enabled;
    private String lastName;

    // Analyze javac output, without loading any mod code.
    private static NameGuardProbe.Result analyze(String method) throws IOException {
        var node = new ClassNode();
        try (var in = NameGuardProbeTest.class.getResourceAsStream("NameGuardProbeTest.class")) {
            new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        return NameGuardProbe.trace(node.methods.stream()
                .filter(m -> m.name.equals(method))
                .findFirst()
                .orElseThrow());
    }

    byte[] byName(String name, String target, byte[] input) {
        if (input == null) {
            return null;
        }
        if (!"raw".equals(name) && !target.startsWith("app.")) {
            return input;
        }
        if (enabled) {
            input[0]++;
        }
        return input;
    }

    byte[] bySwitch(String name, String target, byte[] input) {
        return switch (target) {
            case "Aa", "other" -> input.clone();
            default -> input;
        };
    }

    byte[] readFirst(String name, String target, byte[] input) {
        if (enabled && target.equals("app.X")) {
            return null;
        }
        return input;
    }

    byte[] writeFirst(String name, String target, byte[] input) {
        input[0] = 1;
        return target.equals("app.X") ? null : input;
    }

    byte[] recordName(String name, String target, byte[] input) {
        lastName = name;
        return target.equals("app.X") ? null : input;
    }

    byte[] writeFlag(String name, String target, byte[] input) {
        enabled = true;
        return target.equals("app.X") ? null : input;
    }

    byte[] unknownCall(String name, String target, byte[] input) {
        System.nanoTime();
        return target.equals("app.X") ? null : input;
    }

    byte[] differentResult(String name, String target, byte[] input) {
        return "app.X".equals(target) ? input : null;
    }

    synchronized byte[] locked(String name, String target, byte[] input) {
        return "app.X".equals(target) ? null : input;
    }

    @Test
    void recognizesOnlyTheProvenPath() throws IOException {
        var r = analyze("byName");
        assertTrue(r.canSkip(new NameGuardProbe.Names("x", "pkg.X"), true));
        assertFalse(r.canSkip(new NameGuardProbe.Names("raw", "pkg.X"), true));
        assertFalse(r.canSkip(new NameGuardProbe.Names("x", "app.X"), true));
        assertFalse(r.canSkip(new NameGuardProbe.Names(null, "pkg.X"), true));
        assertFalse(r.canSkip(new NameGuardProbe.Names("x", "pkg.X"), false));
    }

    @Test
    void keepsStringSwitchTargetsAndHashCollisionsLive() throws IOException {
        var r = analyze("bySwitch");
        assertTrue(r.canSkip(new NameGuardProbe.Names("x", "pkg.X"), true));
        assertEquals("Aa".hashCode(), "BB".hashCode());
        for (String name : new String[] {"Aa", "BB", "other"}) {
            assertFalse(r.canSkip(new NameGuardProbe.Names("x", name), true), name);
        }
    }

    @Test
    void rejectsEffectsAndOtherReturns() throws IOException {
        for (String method : new String[] {"readFirst", "writeFirst", "differentResult", "locked"}) {
            assertFalse(analyze(method).canSkip(new NameGuardProbe.Names("x", "pkg.X"), true), method);
        }
    }

    @Test
    void keepsWritesAndUnknownCallsBeforeTheGuardLive() throws IOException {
        assertTrue(analyze("recordName").reason().startsWith("PUTFIELD "));
        assertTrue(analyze("writeFlag").reason().startsWith("PUTSTATIC "));
        assertEquals(
                "INVOKESTATIC java/lang/System.nanoTime", analyze("unknownCall").reason());
    }
}
