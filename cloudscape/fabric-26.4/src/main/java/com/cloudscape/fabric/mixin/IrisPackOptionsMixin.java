package com.cloudscape.fabric.mixin;

import com.cloudscape.fabric.ShaderPackCloudBlocker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/** Suppresses Iris shader pack cloud options when PixlSky renders under shaders. */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.shaderpack.ShaderPack", remap = false)
public abstract class IrisPackOptionsMixin {
    @Inject(
            method = "<init>(Ljava/nio/file/Path;Ljava/util/Map;Lcom/google/common/collect/ImmutableList;Z)V",
            at = @At("HEAD"),
            require = 0
    )
    private static void pixlsky$capturePackRoot(
            Path root,
            Map<String, String> overrides,
            @Coerce Object envDefines,
            boolean isZip,
            CallbackInfo ci) {
        ShaderPackCloudBlocker.pushPackRoot(root);
    }

    @Inject(
            method = "<init>(Ljava/nio/file/Path;Ljava/util/Map;Lcom/google/common/collect/ImmutableList;Z)V",
            at = @At("RETURN"),
            require = 0
    )
    private static void pixlsky$releasePackRoot(CallbackInfo ci) {
        ShaderPackCloudBlocker.popPackRoot();
    }

    @Coerce
    @Redirect(
            method = "<init>(Ljava/nio/file/Path;Ljava/util/Map;Lcom/google/common/collect/ImmutableList;Z)V",
            at = @At(
                    value = "NEW",
                    target = "(Lnet/irisshaders/iris/shaderpack/include/IncludeGraph;Ljava/util/Map;Ljava/util/Properties;Ljava/lang/String;)Lnet/irisshaders/iris/shaderpack/option/ShaderPackOptions;"
            ),
            require = 0
    )
    private static Object pixlsky$overridePackCloudOptions(
            @Coerce Object includes,
            Map<String, String> overrides,
            Properties realtimeProperties,
            String shaderPropertiesSource) throws ReflectiveOperationException {
        return ShaderPackCloudBlocker.createOptionsWithCloudsOff(includes, overrides, realtimeProperties, shaderPropertiesSource);
    }
}
