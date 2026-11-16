package dev.kim2091.photondlssrr.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.vertex.VertexFormat;

import dev.kim2091.photondlssrr.motion.AttributeCheck;

import net.irisshaders.iris.pipeline.programs.PartialShader;
import net.irisshaders.iris.pipeline.programs.ShaderCreator;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Checks, right after Iris links a pack program, where the program has {@code at_prevPos}. */
@Mixin(value = ShaderCreator.class, remap = false)
public abstract class ShaderCreatorMixin {
    @Inject(method = "link", at = @At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/backend/opengl/GlStateManager;glLinkProgram(I)V", shift = At.Shift.AFTER),
        require = 0)
    private static void photonDlssRr$checkAttribute(String name, String vertex, String geometry, String tessControl,
                                                    String tessEval, String fragment, VertexFormat format,
                                                    boolean isFallback, CallbackInfoReturnable<PartialShader> cir,
                                                    @Local(ordinal = 0) int program) {
        AttributeCheck.afterLink(name, vertex, format, program);
    }
}
