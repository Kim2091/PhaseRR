package dev.kim2091.photondlssrr.mixin;

import com.google.common.collect.ImmutableList;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import dev.kim2091.photondlssrr.iris.IrisHook;

import net.irisshaders.iris.pipeline.CompositePass;
import net.irisshaders.iris.pipeline.CompositeRenderer;
import net.irisshaders.iris.pipeline.WorldRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Runs DLSS-RR at the start of each composite pass, after Iris opens the pass's debug group and before
 * the pass's computes and draw.
 */
@Mixin(value = CompositeRenderer.class, remap = false)
public abstract class CompositeRendererMixin {
    @Shadow
    @Final
    private CompositePass compositePass;

    @Shadow
    @Final
    private ImmutableList<?> passes;

    @Shadow
    @Final
    private RenderTargets renderTargets;

    @Shadow
    @Final
    private WorldRenderingPipeline pipeline;

    @WrapOperation(method = "renderAll", at = @At(value = "INVOKE",
        target = "Lnet/irisshaders/iris/gl/GLDebug;pushGroup(ILjava/lang/String;)V", ordinal = 1), require = 0)
    private void photonDlssRr$beforePass(int id, String name, Operation<Void> original) {
        original.call(id, name);
        IrisHook.beforePass(this, compositePass, passes, renderTargets, pipeline, name);
    }
}
