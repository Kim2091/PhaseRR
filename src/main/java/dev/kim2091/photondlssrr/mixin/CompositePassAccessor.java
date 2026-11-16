package dev.kim2091.photondlssrr.mixin;

import com.google.common.collect.ImmutableSet;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Reads Iris's private CompositeRenderer.Pass (and ComputeOnlyPass, which extends it). */
@Mixin(targets = "net.irisshaders.iris.pipeline.CompositeRenderer$Pass", remap = false)
public interface CompositePassAccessor {
    @Accessor("name")
    String photonDlssRr$getName();

    @Accessor("stageReadsFromAlt")
    ImmutableSet<Integer> photonDlssRr$getStageReadsFromAlt();
}
