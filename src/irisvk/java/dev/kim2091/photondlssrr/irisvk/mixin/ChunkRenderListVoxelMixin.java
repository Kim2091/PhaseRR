package dev.kim2091.photondlssrr.irisvk.mixin;

import dev.kim2091.photondlssrr.irisvk.ModVoxels;

import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Sodium: the section flags a render list reads when a visible section joins it. During Iris's shadow
 * pass the voxel bookkeeping clears the geometry flag of sections whose voxels the pack keeps from
 * earlier frames, so their terrain does not draw; their block entities and entities still do.
 * Iris's shadow pass rebuilds its render lists every frame (renderOutOfGraph), so this sees every
 * visible section of every shadow pass.
 */
@Mixin(value = ChunkRenderList.class, remap = false)
public abstract class ChunkRenderListVoxelMixin {
    @Shadow
    @Final
    private RenderRegion region;

    @Redirect(method = "add", at = @At(value = "INVOKE",
        target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/region/RenderRegion;getSectionFlags(I)I"),
        require = 0)
    private int photonDlssRr$shadowFlags(RenderRegion r, int localSectionIndex) {
        int flags = r.getSectionFlags(localSectionIndex);
        // LocalSectionIndex: x in bits 5-7, z in bits 2-4, y in bits 0-1.
        return ModVoxels.get().shadowFlags(region.getChunkX() + ((localSectionIndex >>> 5) & 7),
            region.getChunkY() + (localSectionIndex & 3), region.getChunkZ() + ((localSectionIndex >>> 2) & 7), flags);
    }
}
