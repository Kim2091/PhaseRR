package dev.kim2091.photondlssrr.boot;

import dev.kim2091.photondlssrr.iris.IrisPresence;

import java.util.List;
import java.util.Set;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Picks the mixins for the loaded Iris build, so one jar loads on Iris 1.11.7 (OpenGL only) and on Iris
 * 1.12 (OpenGL or Vulkan). The main config's mixins that read Iris 1.11.7's internal layout apply only
 * without Iris 1.12; the Iris 1.12 config applies only with it, on both backends, and its hooks pick the
 * backend at run time.
 */
public final class MixinGate implements IMixinConfigPlugin {
    /** Mixins of the main config that read Iris 1.11.7's internal layout. */
    private static final Set<String> IRIS_1_11_ONLY = Set.of(
        "CompositeRendererMixin",
        "IrisRenderingPipelineAccessor",
        "IrisRenderingPipelineMixin",
        "ShaderStorageBufferHolderAccessor",
        "ShaderCreatorMixin");

    /**
     * Mixins of the main config whose Iris targets have the same layout in Iris 1.11.7 and 1.12 (the
     * shadow-pass flag, the ENTITY vertex format, the Sodium entity serializer). They apply with either
     * build and only when Iris is loaded.
     */
    private static final Set<String> IRIS_ANY = Set.of(
        "ItemFrameRendererShadowMixin",
        "MapRendererShadowMixin",
        "EntityRenderDispatcherShadowMixin",
        "IrisVertexFormatsMixin",
        "ModelToEntityVertexSerializerMixin");

    private boolean iris112Config;

    @Override
    public void onLoad(String mixinPackage) {
        iris112Config = mixinPackage.contains(".irisvk.");
        String state = !IrisPresence.LOADED ? "Iris is not loaded"
            : IrisPresence.IRIS_1_12 ? "Iris " + IrisPresence.version() + " is the 1.12 build (OpenGL or Vulkan)"
            : "Iris " + IrisPresence.version() + " is OpenGL only";
        System.out.println("[PhaseRR] Mixin config " + mixinPackage + ": " + state + "; "
            + (iris112Config ? (IrisPresence.IRIS_1_12 ? "applying the Iris 1.12 mixins"
                : "skipping the Iris 1.12 mixins")
            : (IrisPresence.IRIS_1_12 ? "skipping the Iris 1.11.7-only mixins" : "applying all mixins")));
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (iris112Config) {
            return IrisPresence.IRIS_1_12;
        }
        String simple = mixinClassName.substring(mixinClassName.lastIndexOf('.') + 1);
        if (IRIS_ANY.contains(simple)) {
            return IrisPresence.LOADED;
        }
        return !(IrisPresence.IRIS_1_12 && IRIS_1_11_ONLY.contains(simple));
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }
}
