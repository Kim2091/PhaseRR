package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.iris.ShadowMapFrames;

import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** In Iris's shadow pass, invisible item frames that hold only a map are not extracted at all. */
@Mixin(value = EntityRenderDispatcher.class, remap = false)
public abstract class EntityRenderDispatcherShadowMixin {
    @Inject(method = "shouldRender", at = @At("HEAD"), cancellable = true, require = 1)
    private void photonDlssRr$skipInvisibleMapFrame(Entity entity, Frustum frustum, double camX, double camY,
                                                    double camZ, float partialTick,
                                                    CallbackInfoReturnable<Boolean> cir) {
        if (entity instanceof ItemFrame frame && ShadowMapFrames.skipMapWork()
            && ShadowMapFrames.skipWholeFrame(frame)) {
            cir.setReturnValue(false);
        }
    }
}
