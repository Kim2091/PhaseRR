package dev.kim2091.photondlssrr.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.device.GpuSurface;

import dev.kim2091.photondlssrr.fg.FgHooks;

import net.minecraft.client.Minecraft;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Starts each frame generation frame before Minecraft renders, so the wait for a free image set comes first.
 * On the Vulkan backend it also skips the swapchain acquire while frame generation presents (Minecraft then
 * skips its blit and present, which check GpuSurface.isAcquired), and hands the finished frame over around
 * CommandEncoder.submit. renderFrame calls acquireNextTexture and submit once each (read from the 26.3 jar
 * with javap -c). The low latency hooks sit before run's input poll and before GameRenderer.render.
 */
@Mixin(value = Minecraft.class, remap = false)
public abstract class MinecraftFgMixin {
    @Inject(method = "renderFrame", at = @At("HEAD"), require = 0)
    private void photonDlssRr$fgBeginFrame(boolean advanceGameTime, CallbackInfo ci) {
        FgHooks.beginFrame();
    }

    /**
     * The game loop polls input (RenderSystem.pollEvents) and then runs runTick, which applies the mouse
     * movement and renders the frame: the low latency wait goes just before the poll, so the frame starts
     * from input read after it.
     */
    @Inject(method = "run", at = @At(value = "INVOKE",
        target = "Lcom/mojang/blaze3d/systems/RenderSystem;pollEvents(Lcom/mojang/blaze3d/platform/SDLEventHandler;)V"),
        require = 0)
    private void photonDlssRr$fgFrameStart(CallbackInfo ci) {
        FgHooks.frameStart();
    }

    @Inject(method = "renderFrame", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/GameRenderer;render()V"), require = 0)
    private void photonDlssRr$fgBeforeRender(boolean advanceGameTime, CallbackInfo ci) {
        FgHooks.beforeRender();
    }

    @WrapOperation(method = "renderFrame", at = @At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/api/device/GpuSurface;acquireNextTexture()V"), require = 0)
    private void photonDlssRr$fgAcquire(GpuSurface surface, Operation<Void> original) {
        if (!FgHooks.skipAcquire()) {
            original.call(surface);
        }
    }

    @Inject(method = "renderFrame", at = @At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V"), require = 0)
    private void photonDlssRr$fgBeforeSubmit(boolean advanceGameTime, CallbackInfo ci) {
        FgHooks.beforeSubmit();
    }

    @Inject(method = "renderFrame", at = @At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V", shift = At.Shift.AFTER), require = 0)
    private void photonDlssRr$fgAfterSubmit(boolean advanceGameTime, CallbackInfo ci) {
        FgHooks.afterSubmit();
    }
}
