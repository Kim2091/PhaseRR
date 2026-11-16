package dev.kim2091.photondlssrr.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.vertex.VertexFormat;

import dev.kim2091.photondlssrr.motion.EntityMotion;

import net.irisshaders.iris.vertices.IrisVertexFormats;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Appends {@link EntityMotion#ATTRIBUTE} (RGBA32_FLOAT) to Iris's ENTITY vertex format as it is built, so
 * every Iris constant derived from that format (vertex size, element offsets) includes it.
 */
@Mixin(value = IrisVertexFormats.class, remap = false)
public abstract class IrisVertexFormatsMixin {
    @WrapOperation(method = "<clinit>", at = @At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/api/vertex/VertexFormat$Builder;build()Lcom/mojang/renderpearl/api/vertex/VertexFormat;",
        ordinal = 1), require = 0)
    private static VertexFormat photonDlssRr$addPrevPos(VertexFormat.Builder builder, Operation<VertexFormat> original) {
        builder.addAttribute(EntityMotion.ATTRIBUTE, GpuFormat.RGBA32_FLOAT);
        VertexFormat format = original.call(builder);
        EntityMotion.onEntityFormat(format);
        return format;
    }
}
