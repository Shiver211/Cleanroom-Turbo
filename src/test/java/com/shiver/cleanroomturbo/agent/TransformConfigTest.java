package com.shiver.cleanroomturbo.agent;

import com.shiver.cleanroomturbo.patch.DeobfuscationPatcher;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TransformConfigTest {
    @Test void disablingDeobfDoesNotInstallHooksForTheTransformCache() {
        boolean previous = TurboConfig.isDeobfEnabled();
        try {
            TurboConfig.initFromAgentArgs("deobf=false");
            assertTrue(TurboConfig.isTransformCacheEnabled());
            assertFalse(new DeobfuscationPatcher.TransformerPatcher().isEnabled());
            assertFalse(new DeobfuscationPatcher.RemapperPatcher().isEnabled());
        } finally {
            TurboConfig.initFromAgentArgs("deobf=" + previous);
        }
    }
}
