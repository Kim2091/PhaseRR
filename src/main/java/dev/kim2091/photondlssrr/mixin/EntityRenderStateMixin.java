package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.motion.MotionKeyHolder;

import net.minecraft.client.renderer.entity.state.EntityRenderState;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Gives every entity render state the motion key of its entity; 0 means none. */
@Mixin(value = EntityRenderState.class, remap = false)
public abstract class EntityRenderStateMixin implements MotionKeyHolder {
    @Unique
    private long photonDlssRr$key;

    @Override
    public long photonDlssRr$key() {
        return photonDlssRr$key;
    }

    @Override
    public void photonDlssRr$setKey(long key) {
        photonDlssRr$key = key;
    }
}
