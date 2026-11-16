package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.motion.EntityMotion;
import dev.kim2091.photondlssrr.motion.MotionSubmit;

import net.minecraft.client.renderer.feature.ItemFeatureRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Item submits carry the motion key and their number among the key's item and custom submits. */
@Mixin(value = ItemFeatureRenderer.Submit.class, remap = false)
public abstract class ItemSubmitMixin implements MotionSubmit {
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
