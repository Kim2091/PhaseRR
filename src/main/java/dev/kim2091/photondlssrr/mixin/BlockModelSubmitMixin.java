package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.motion.EntityMotion;
import dev.kim2091.photondlssrr.motion.MotionSubmit;

import net.minecraft.client.renderer.feature.BlockModelFeatureRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Block model submits (a minecart's or TNT minecart's block, primed TNT, the block an enderman holds)
 * carry the motion key and their number among the key's item, block model and custom submits.
 */
@Mixin(value = BlockModelFeatureRenderer.Submit.class, remap = false)
public abstract class BlockModelSubmitMixin implements MotionSubmit {
    @Unique
    private long photonDlssRr$key;

    @Unique
    private int photonDlssRr$ordinal;

    @Inject(method = "<init>", at = @At("RETURN"), require = 1)
    private void photonDlssRr$capture(CallbackInfo ci) {
        photonDlssRr$key = EntityMotion.submitKey();
        photonDlssRr$ordinal = EntityMotion.nextOrdinal();
    }

    @Override
    public long photonDlssRr$key() {
        return photonDlssRr$key;
    }

    @Override
    public int photonDlssRr$ordinal() {
        return photonDlssRr$ordinal;
    }
}
