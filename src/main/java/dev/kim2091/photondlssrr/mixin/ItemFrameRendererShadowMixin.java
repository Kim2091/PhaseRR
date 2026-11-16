package dev.kim2091.photondlssrr.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import dev.kim2091.photondlssrr.iris.ShadowMapFrames;

import net.minecraft.client.renderer.MapRenderer;
import net.minecraft.client.renderer.entity.ItemFrameRenderer;
import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.state.MapRenderState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * In Iris's shadow pass, an item frame holding a map keeps its frame model and map id but gets no map
 * render state (so no map texture preparation or upload) and no item model for the map item. The frame's
 * renderer draws a map frame from the map id alone, and Iris cancels the map draw in that pass.
 */
@Mixin(value = ItemFrameRenderer.class, remap = false)
public abstract class ItemFrameRendererShadowMixin {
    private static final String EXTRACT = "extractRenderState(Lnet/minecraft/world/entity/decoration/ItemFrame;"
        + "Lnet/minecraft/client/renderer/entity/state/ItemFrameRenderState;F)V";

    @WrapOperation(method = EXTRACT, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/item/ItemModelResolver;updateForNonLiving("
            + "Lnet/minecraft/client/renderer/item/ItemStackRenderState;Lnet/minecraft/world/item/ItemStack;"
            + "Lnet/minecraft/world/item/ItemDisplayContext;Lnet/minecraft/world/entity/Entity;)V"), require = 1)
    private void photonDlssRr$skipMapItemModel(ItemModelResolver resolver, ItemStackRenderState state, ItemStack stack,
                                               ItemDisplayContext context, Entity owner, Operation<Void> original) {
        if (ShadowMapFrames.skipMapWork() && owner instanceof ItemFrame frame
            && ShadowMapFrames.holdsDrawnMap(frame, stack)) {
            return;
        }
        original.call(resolver, state, stack, context, owner);
    }

    @WrapOperation(method = EXTRACT, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/MapRenderer;extractRenderState("
            + "Lnet/minecraft/world/level/saveddata/maps/MapId;"
            + "Lnet/minecraft/world/level/saveddata/maps/MapItemSavedData;"
            + "Lnet/minecraft/client/renderer/state/MapRenderState;)V"), require = 1)
    private void photonDlssRr$skipMapState(MapRenderer renderer, MapId id, MapItemSavedData data, MapRenderState state,
                                           Operation<Void> original) {
        if (ShadowMapFrames.skipMapWork()) {
            return;
        }
        original.call(renderer, id, data, state);
    }
}
