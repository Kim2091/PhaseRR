package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.motion.EntityMotion;

import net.irisshaders.iris.vertices.sodium.ModelToEntityVertexSerializer;

import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Writes {@link EntityMotion#ATTRIBUTE} for the vertices Sodium's entity cuboid writer pushes into an Iris
 * ENTITY buffer, after Iris's serializer has converted them. The serializer writes whole quads, four
 * vertices of Iris's ENTITY stride each.
 */
@Mixin(value = ModelToEntityVertexSerializer.class, remap = false)
public abstract class ModelToEntityVertexSerializerMixin {
    @Inject(method = "serialize", at = @At("TAIL"), require = 0)
    private void photonDlssRr$writePrev(long src, long dst, int count, CallbackInfo ci) {
        int stride = EntityMotion.entityStride();
        int offset = EntityMotion.entityOffset();
        if (offset < 0) {
            return;
        }
        int written = (count >> 2) << 2;
        long vertex = dst;
        for (int i = 0; i < written; i++) {
            EntityMotion.writePrev(vertex + offset, MemoryUtil.memGetFloat(vertex), MemoryUtil.memGetFloat(vertex + 4),
                MemoryUtil.memGetFloat(vertex + 8));
            vertex += stride;
        }
    }
}
