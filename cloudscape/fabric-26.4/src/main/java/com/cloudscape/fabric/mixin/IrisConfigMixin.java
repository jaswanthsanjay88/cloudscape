package com.cloudscape.fabric.mixin;

import com.cloudscape.fabric.ShaderPackCloudBlocker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.file.Path;
import java.util.Properties;

/** Restores user cloud option values on save and handles reload fallback if needed. */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.Iris", remap = false)
public abstract class IrisConfigMixin {
    @Inject(
            method = "tryUpdateConfigPropertiesFile(Ljava/nio/file/Path;Ljava/util/Properties;)V",
            at = @At("HEAD"),
            require = 0
    )
    private static void pixlsky$restoreUserCloudOptions(Path propertiesPath, Properties properties, CallbackInfo ci) {
        ShaderPackCloudBlocker.restoreUserValues(properties);
    }

    @Inject(
            method = "loadExternalShaderpack(Ljava/lang/String;)Z",
            at = @At("RETURN"),
            require = 0
    )
    private static void pixlsky$checkPackLoadResult(String name, CallbackInfoReturnable<Boolean> cir) {
        ShaderPackCloudBlocker.onPackLoadResult(Boolean.TRUE.equals(cir.getReturnValue()));
    }
}
