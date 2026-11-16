package dev.kim2091.photondlssrr.mixin;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.vertex.VertexFormat;

import dev.kim2091.photondlssrr.motion.EntityMotion;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Writes {@link EntityMotion#ATTRIBUTE} for every vertex begun through {@code addVertex(FFF)} in a buffer
 * whose format has it. Item quads, vanilla model parts and bulk quads all begin their vertices there.
 */
@Mixin(value = BufferBuilder.class, remap = false)
public abstract class BufferBuilderMixin {
    @Shadow
    private long vertexPointer;

    @Shadow
    @Final
    private VertexFormat format;

    @Unique
    private int photonDlssRr$prevPosOffset = -1;

    @Inject(method = "<init>", at = @At("TAIL"), require = 1)
    private void photonDlssRr$cacheOffset(CallbackInfo ci) {
        photonDlssRr$prevPosOffset = format.contains(EntityMotion.ATTRIBUTE)
            ? format.getElement(EntityMotion.ATTRIBUTE).offset() : -1;
    }

    @Inject(method = "addVertex(FFF)Lcom/mojang/blaze3d/vertex/VertexConsumer;", at = @At("RETURN"), require = 1)
    private void photonDlssRr$writePrev(float x, float y, float z, CallbackInfoReturnable<VertexConsumer> cir) {
        if (photonDlssRr$prevPosOffset >= 0) {
            EntityMotion.writePrev(vertexPointer + photonDlssRr$prevPosOffset, x, y, z);
        }
    }
}
