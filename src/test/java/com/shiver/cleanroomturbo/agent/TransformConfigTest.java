package com.shiver.cleanroomturbo.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.shiver.cleanroomturbo.patch.transform.DeobfuscationPatcher;
import com.shiver.cleanroomturbo.patch.transform.TransformChainPatcher;
import org.junit.jupiter.api.Test;

class TransformConfigTest {
    @Test
    void diskSwitchesLeaveTheExistingInMemoryCacheEnabled() {
        boolean disk = TurboConfig.isDiskCacheEnabled();
        boolean raw = TurboConfig.isClassBytesDiskCacheEnabled();
        boolean transforms = TurboConfig.isTransformDiskCacheEnabled();
        try {
            TurboConfig.initFromAgentArgs("diskCache=false");
            assertFalse(TurboConfig.isClassBytesDiskCacheEnabled());
            assertFalse(TurboConfig.isTransformDiskCacheEnabled());
            assertFalse(new TransformChainPatcher().isEnabled());
            assertTrue(TurboConfig.isTransformCacheEnabled());
            TurboConfig.initFromAgentArgs("diskCache=true,classBytesDiskCache=false,transformDiskCache=true");
            assertFalse(TurboConfig.isClassBytesDiskCacheEnabled());
            assertTrue(TurboConfig.isTransformDiskCacheEnabled());
            TurboConfig.initFromAgentArgs("classBytesDiskCache=true,transformDiskCache=false");
            assertTrue(TurboConfig.isClassBytesDiskCacheEnabled());
            assertFalse(TurboConfig.isTransformDiskCacheEnabled());
        } finally {
            TurboConfig.initFromAgentArgs(
                    "diskCache=" + disk + ",classBytesDiskCache=" + raw + ",transformDiskCache=" + transforms);
        }
    }

    @Test
    void disablingDeobfDoesNotInstallHooksForTheTransformCache() {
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
