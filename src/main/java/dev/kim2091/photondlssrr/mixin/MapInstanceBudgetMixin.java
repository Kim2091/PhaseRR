package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.map.MapPixels;
import dev.kim2091.photondlssrr.map.MapTextureBudget;

import java.util.Arrays;

import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Runs a map texture's pending update through {@link MapTextureBudget}. Every map data packet marks its map
 * due, also one that only moves a marker or resends the same colours; an update whose colours equal the
 * last uploaded ones ends at once, with no conversion, upload or budget. A map over budget keeps its last
 * texture and stays due, so it updates on a later frame. An admitted update writes the pixels with
 * {@link MapPixels} and uploads them. Images the fast path does not take, and everything with the budget
 * off, run the vanilla method.
 */
@Mixin(targets = "net.minecraft.client.resources.MapTextureManager$MapInstance", remap = false)
public abstract class MapInstanceBudgetMixin {
    @Shadow
    private MapItemSavedData data;

    @Shadow
    @Final
    private DynamicTexture texture;

    @Shadow
    private boolean requiresUpload;

    /** True once the texture has been uploaded, so the GPU texture holds the image's pixels. */
    @Unique
    private boolean photonDlssRr$uploaded;

    /** The colours of the last upload, or null when the texture may hold other pixels. */
    @Unique
    private byte[] photonDlssRr$uploadedColors;

    @Inject(method = "updateTextureIfNeeded", at = @At("HEAD"), cancellable = true, require = 1)
    private void photonDlssRr$budgetUpdate(CallbackInfo ci) {
        if (!requiresUpload) {
            return;
        }
        if (!MapTextureBudget.active()) {
            photonDlssRr$uploaded = true;
            photonDlssRr$uploadedColors = null;
            return;
        }
        byte[] colors = data.colors;
        if (photonDlssRr$uploaded && Arrays.equals(photonDlssRr$uploadedColors, colors)) {
            requiresUpload = false;
            MapTextureBudget.countUnchanged();
            ci.cancel();
            return;
        }
        if (!MapTextureBudget.admit(this, !photonDlssRr$uploaded)) {
            ci.cancel();
            return;
        }
        photonDlssRr$uploaded = true;
        photonDlssRr$remember(colors);
        if (!MapPixels.write(texture.getPixels(), colors)) {
            return;
        }
        texture.upload();
        requiresUpload = false;
        ci.cancel();
    }

    @Unique
    private void photonDlssRr$remember(byte[] colors) {
        if (colors == null) {
            photonDlssRr$uploadedColors = null;
            return;
        }
        byte[] copy = photonDlssRr$uploadedColors;
        if (copy == null || copy.length != colors.length) {
            copy = new byte[colors.length];
            photonDlssRr$uploadedColors = copy;
        }
        System.arraycopy(colors, 0, copy, 0, colors.length);
    }
}
