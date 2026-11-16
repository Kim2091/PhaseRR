package dev.kim2091.photondlssrr.irisvk.mixin;

import com.mojang.renderpearl.api.vertex.VertexFormat;

import dev.kim2091.photondlssrr.irisvk.PrevPosCheck;

import java.util.List;

import net.irisshaders.iris.backend.PipelineState;
import net.irisshaders.iris.pipeline.transform.WorldShaderTransformer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Iris 1.12, both backends: checks where Iris bound the pack's {@code at_prevPos} input once it has
 * matched a program's vertex inputs to its vertex formats.
 */
@Mixin(value = WorldShaderTransformer.class, remap = false)
public abstract class WorldShaderTransformerMixin {
    @Inject(method = "attributes", at = @At("RETURN"), require = 0)
    private static void photonDlssRr$checkPrevPos(String source, List<VertexFormat> formats,
                                                  CallbackInfoReturnable<List<PipelineState.Attribute>> cir) {
        PrevPosCheck.afterAttributes(formats, cir.getReturnValue());
    }
}
