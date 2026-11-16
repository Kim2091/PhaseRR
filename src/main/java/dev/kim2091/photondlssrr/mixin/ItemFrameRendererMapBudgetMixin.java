package dev.kim2091.photondlssrr.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import dev.kim2091.photondlssrr.map.MapTextureBudget;

import net.minecraft.client.renderer.MapRenderer;
import net.minecraft.client.renderer.entity.ItemFrameRenderer;
import net.minecraft.client.renderer.state.MapRenderState;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Lets the map texture budget hold back the first upload of a framed map. A map whose texture has never
 * uploaded and is held back gets no texture in its render state, so the frame draws without it until its
 * turn instead of drawing an unwritten texture.
 */
@Mixin(value = ItemFrameRenderer.class, remap = false)
public abstract class ItemFrameRendererMapBudgetMixin {
    @WrapOperation(method = "extractRenderState(Lnet/minecraft/world/entity/decoration/ItemFrame;"
        + "Lnet/minecraft/client/renderer/entity/state/ItemFrameRenderState;F)V",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/MapRenderer;extractRenderState("
            + "Lnet/minecraft/world/level/saveddata/maps/MapId;"
            + "Lnet/minecraft/world/level/saveddata/maps/MapItemSavedData;"
            + "Lnet/minecraft/client/renderer/state/MapRenderState;)V"), require = 1)
    private void photonDlssRr$budgetFirstUpload(MapRenderer renderer, MapId id, MapItemSavedData data,
                                                MapRenderState state, Operation<Void> original) {
        MapTextureBudget.enterItemFrame();
        boolean hide;
        try {
            original.call(renderer, id, data, state);
        } finally {
            hide = MapTextureBudget.exitItemFrame();
        }
        if (hide) {
            state.texture = null;
        }
    }
}
