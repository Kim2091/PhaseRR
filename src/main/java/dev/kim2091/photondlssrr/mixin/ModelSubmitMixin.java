package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.motion.EntityMotion;
import dev.kim2091.photondlssrr.motion.MotionSubmit;

import net.minecraft.client.renderer.feature.ModelFeatureRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Model submits carry the motion key; their parts are told apart by identity at build time. */
@Mixin(value = ModelFeatureRenderer.Submit.class, remap = false)
public abstract class ModelSubmitMixin implements MotionSubmit {
    @Unique
    private long photonDlssRr$key;

    @Unique
    private int photonDlssRr$ordinal;

    @Inject(method = "<init>", at = @At("RETURN"), require = 1)
    private void photonDlssRr$capture(CallbackInfo ci) {
        photonDlssRr$key = EntityMotion.submitKey();
        photonDlssRr$ordinal = -1;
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
