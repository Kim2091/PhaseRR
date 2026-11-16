package dev.kim2091.photondlssrr.mixin;

import java.util.Set;

import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.gl.image.GlImage;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = IrisRenderingPipeline.class, remap = false)
public interface IrisRenderingPipelineAccessor {
    @Accessor("shaderStorageBufferHolder")
    ShaderStorageBufferHolder photonDlssRr$getShaderStorageBufferHolder();

    @Accessor("customImages")
    Set<GlImage> photonDlssRr$getCustomImages();
}
