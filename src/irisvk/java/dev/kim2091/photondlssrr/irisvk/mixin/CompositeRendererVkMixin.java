package dev.kim2091.photondlssrr.irisvk.mixin;

import com.google.common.collect.ImmutableList;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.irisvk.VkIrisHook;

import java.util.Iterator;

import net.irisshaders.iris.pipeline.CompositePass;
import net.irisshaders.iris.pipeline.CompositeRenderer;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Iris 1.12, on the OpenGL and the Vulkan backend: runs DLSS-RR at the start of each composite pass, as
 * soon as renderAll takes the pass from its list and before the pass's computes and draw. The first
 * Iterator.next in renderAll is the one over the passes (read from the 1.12 jar with javap -c).
 */
@Mixin(value = CompositeRenderer.class, remap = false)
public abstract class CompositeRendererVkMixin {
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
    private IrisRenderingPipeline pipeline;

    @Unique
    private static boolean photonDlssRr$hookFailed;

    @WrapOperation(method = "renderAll", at = @At(value = "INVOKE", target = "Ljava/util/Iterator;next()Ljava/lang/Object;",
        ordinal = 0), require = 0)
    private Object photonDlssRr$beforePassVk(Iterator<?> iterator, Operation<Object> original) {
        Object pass = original.call(iterator);
        try {
            VkIrisHook.beforePass(this, compositePass, passes, renderTargets, pipeline, pass);
        } catch (Throwable t) {
            if (!photonDlssRr$hookFailed) {
                photonDlssRr$hookFailed = true;
                RrLog.error("Iris 1.12 composite hook failed; DLSS-RR stays off", t);
            }
        }
        return pass;
    }
}
