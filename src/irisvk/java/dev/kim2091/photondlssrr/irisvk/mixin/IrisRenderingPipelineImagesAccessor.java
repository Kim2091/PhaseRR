package dev.kim2091.photondlssrr.irisvk.mixin;

import java.util.Set;

import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.CustomImage;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Iris 1.12: the pack's custom images, where the voxel handshake finds the pack's voxel volume. */
@Mixin(value = IrisRenderingPipeline.class, remap = false)
public interface IrisRenderingPipelineImagesAccessor {
    @Accessor("customImages")
    Set<CustomImage> photonDlssRr$getCustomImages();
}
