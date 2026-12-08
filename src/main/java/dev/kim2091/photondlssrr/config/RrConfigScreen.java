package dev.kim2091.photondlssrr.config;

import dev.kim2091.photondlssrr.PhaseRr;
import dev.kim2091.photondlssrr.core.RrMode;
import dev.kim2091.photondlssrr.core.RrPreset;
import dev.kim2091.photondlssrr.core.RrSettings;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.map.MapTextureBudget;
import dev.kim2091.photondlssrr.rr.PresetChoice;
import dev.kim2091.photondlssrr.rr.RrRuntime;

import java.util.List;
import java.util.Optional;

import me.shedaniel.clothconfig2.api.ConfigBuilder;
import me.shedaniel.clothconfig2.api.ConfigCategory;
import me.shedaniel.clothconfig2.api.ConfigEntryBuilder;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Cloth Config screen; every option applies on Save without a restart. */
public final class RrConfigScreen {
    public enum DebugAction { NONE, RESET_HISTORY, INTEROP_SELF_TEST, RR_TEST_FRAME, CLEAR_OVERLAY }

    /** Characters of a status line shown on a toggle; the tooltip has the whole line. */
    private static final int STATE_CHARS = 40;

    private RrConfigScreen() {
    }

    public static Screen create(Screen parent) {
        RrConfig cfg = RrConfig.get();
        ConfigBuilder builder = ConfigBuilder.create()
            .setParentScreen(parent)
            .setTitle(Component.translatable("phaserr.config.title"));
        ConfigEntryBuilder eb = builder.entryBuilder();
        DebugAction[] chosen = {DebugAction.NONE};

        ConfigCategory general = builder.getOrCreateCategory(Component.translatable("phaserr.config.general"));
        general.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.enabled"), cfg.enabled)
            .setDefaultValue(true)
            .setYesNoTextSupplier(v -> state(v, v == cfg.enabled, "RR"))
            .setTooltipSupplier(v -> live("phaserr.config.enabled.tooltip", "RR"))
            .setSaveConsumer(v -> cfg.enabled = v)
            .build());
        general.addEntry(eb.startEnumSelector(Component.translatable("phaserr.config.rr_mode"), RrMode.class,
                RrMode.parse(cfg.rrMode))
            .setDefaultValue(RrMode.AUTO)
            .setEnumNameProvider(e -> Component.translatable("phaserr.config.rr_mode." + e.name().toLowerCase()))
            .setTooltip(Component.translatable("phaserr.config.rr_mode.tooltip",
                orNone(RrStatus.get("RR pack scale"))))
            .setSaveConsumer(v -> cfg.rrMode = v.name())
            .build());
        general.addEntry(eb.startEnumSelector(Component.translatable("phaserr.config.rr_preset"), RrPreset.class,
                RrPreset.parse(cfg.rrPreset))
            .setDefaultValue(RrPreset.DEFAULT)
            .setEnumNameProvider(e -> Component.translatable("phaserr.config.rr_preset." + e.name().toLowerCase()))
            .setTooltip(Component.translatable("phaserr.config.rr_preset.tooltip",
                orNone(RrStatus.get(PresetChoice.STATUS))))
            .setSaveConsumer(v -> cfg.rrPreset = v.name())
            .build());
        general.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.bypass"), cfg.bypass)
            .setDefaultValue(false)
            .setTooltip(Component.translatable("phaserr.config.bypass.tooltip"))
            .setSaveConsumer(v -> cfg.bypass = v)
            .build());
        general.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.entity_motion"),
                cfg.entityMotion)
            .setDefaultValue(true)
            .setYesNoTextSupplier(v -> state(v, v == cfg.entityMotion, "Entity motion"))
            .setTooltipSupplier(v -> live("phaserr.config.entity_motion.tooltip", "Entity motion"))
            .setSaveConsumer(v -> cfg.entityMotion = v)
            .build());
        general.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.change_mask"),
                cfg.changeMask)
            .setDefaultValue(true)
            .setYesNoTextSupplier(v -> state(v, v == cfg.changeMask, "Changed-surface mask"))
            .setTooltipSupplier(v -> live("phaserr.config.change_mask.tooltip", "Changed-surface mask"))
            .setSaveConsumer(v -> cfg.changeMask = v)
            .build());
        general.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.full_window_depth"),
                cfg.fullWindowDepth)
            .setDefaultValue(true)
            .setYesNoTextSupplier(v -> state(v, v == cfg.fullWindowDepth, "Full-window depth"))
            .setTooltipSupplier(v -> live("phaserr.config.full_window_depth.tooltip", "Full-window depth"))
            .setSaveConsumer(v -> cfg.fullWindowDepth = v)
            .build());
        general.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.mod_voxels"),
                cfg.modVoxels)
            .setDefaultValue(true)
            .setYesNoTextSupplier(v -> state(v, v == cfg.modVoxels, "Voxels"))
            .setTooltipSupplier(v -> live("phaserr.config.mod_voxels.tooltip", "Voxels"))
            .setSaveConsumer(v -> cfg.modVoxels = v)
            .build());
        general.addEntry(eb.startFloatField(Component.translatable("phaserr.config.voxel_budget"),
                cfg.voxelBudgetMs)
            .setDefaultValue(2.0f)
            .setMin(0.25f)
            .setMax(20.0f)
            .setTooltip(Component.translatable("phaserr.config.voxel_budget.tooltip"))
            .setSaveConsumer(v -> cfg.voxelBudgetMs = v)
            .build());
        general.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.shadow_map_frames"),
                cfg.shadowMapFrames)
            .setDefaultValue(true)
            .setTooltip(Component.translatable("phaserr.config.shadow_map_frames.tooltip",
                orNone(RrStatus.get("Shadow map frames"))))
            .setSaveConsumer(v -> cfg.shadowMapFrames = v)
            .build());
        general.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.map_texture_budget"),
                cfg.mapTextureBudget)
            .setDefaultValue(true)
            .setTooltip(Component.translatable("phaserr.config.map_texture_budget.tooltip",
                orNone(RrStatus.get("Map texture budget"))))
            .setSaveConsumer(v -> cfg.mapTextureBudget = v)
            .build());
        general.addEntry(eb.startIntField(Component.translatable("phaserr.config.map_updates_per_frame"),
                cfg.mapUpdatesPerFrame)
            .setDefaultValue(MapTextureBudget.DEFAULT_PER_FRAME)
            .setMin(0)
            .setMax(MapTextureBudget.MAX_PER_FRAME)
            .setTooltip(Component.translatable("phaserr.config.map_updates_per_frame.tooltip"))
            .setSaveConsumer(v -> cfg.mapUpdatesPerFrame = v)
            .build());
        general.addEntry(eb.startStrField(Component.translatable("phaserr.config.dll_dir"), cfg.dllDir)
            .setDefaultValue("")
            .setTooltip(Component.translatable("phaserr.config.dll_dir.tooltip",
                RrConfig.defaultDllDir().toString()))
            .setSaveConsumer(v -> cfg.dllDir = v)
            .build());

        FgConfigScreen.addCategory(builder, eb, cfg);

        ConfigCategory debug = builder.getOrCreateCategory(Component.translatable("phaserr.config.debug"));
        debug.addEntry(eb.startEnumSelector(Component.translatable("phaserr.config.action"), DebugAction.class,
                DebugAction.NONE)
            .setDefaultValue(DebugAction.NONE)
            .setEnumNameProvider(e -> Component.translatable("phaserr.config.action." + e.name().toLowerCase()))
            .setTooltip(Component.translatable("phaserr.config.action.tooltip"))
            .setSaveConsumer(v -> chosen[0] = v)
            .build());
        debug.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.invert_jitter_x"),
                cfg.invertJitterX)
            .setDefaultValue(false)
            .setTooltip(Component.translatable("phaserr.config.invert_jitter.tooltip"))
            .setSaveConsumer(v -> cfg.invertJitterX = v)
            .build());
        debug.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.invert_jitter_y"),
                cfg.invertJitterY)
            .setDefaultValue(false)
            .setTooltip(Component.translatable("phaserr.config.invert_jitter.tooltip"))
            .setSaveConsumer(v -> cfg.invertJitterY = v)
            .build());
        debug.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.specular_hit_distance"),
                cfg.specularHitDistance)
            .setDefaultValue(true)
            .setTooltip(Component.translatable("phaserr.config.specular_hit_distance.tooltip",
                orNone(RrStatus.get("Hit distance"))))
            .setSaveConsumer(v -> cfg.specularHitDistance = v)
            .build());
        debug.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.flip_clip_y"),
                cfg.flipClipY)
            .setDefaultValue(true)
            .setTooltip(Component.translatable("phaserr.config.flip_clip_y.tooltip"))
            .setSaveConsumer(v -> cfg.flipClipY = v)
            .build());
        debug.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.transpose_matrices"),
                cfg.transposeMatrices)
            .setDefaultValue(false)
            .setTooltip(Component.translatable("phaserr.config.transpose_matrices.tooltip"))
            .setSaveConsumer(v -> cfg.transposeMatrices = v)
            .build());
        debug.addEntry(eb.startIntSlider(Component.translatable("phaserr.config.overlay_seconds"),
                cfg.overlaySeconds, 5, 120)
            .setDefaultValue(20)
            .setSaveConsumer(v -> cfg.overlaySeconds = v)
            .build());
        debug.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.validation"),
                cfg.vulkanValidation)
            .setDefaultValue(false)
            .setTooltip(Component.translatable("phaserr.config.validation.tooltip"))
            .setSaveConsumer(v -> cfg.vulkanValidation = v)
            .build());
        debug.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.ngx_verbose"),
                cfg.ngxVerboseLog)
            .setDefaultValue(false)
            .setSaveConsumer(v -> cfg.ngxVerboseLog = v)
            .build());
        debug.addEntry(eb.startStrField(Component.translatable("phaserr.config.hook_pass"), cfg.hookPass)
            .setDefaultValue(RrSettings.DEFAULT_HOOK_PASS)
            .setTooltip(Component.translatable("phaserr.config.hook_pass.tooltip"))
            .setSaveConsumer(v -> cfg.hookPass = v)
            .build());
        debug.addEntry(eb.startStrField(Component.translatable("phaserr.config.guide_pass"), cfg.guidePass)
            .setDefaultValue(RrSettings.DEFAULT_GUIDE_PASS)
            .setTooltip(Component.translatable("phaserr.config.guide_pass.tooltip"))
            .setSaveConsumer(v -> cfg.guidePass = v)
            .build());

        ConfigCategory status = builder.getOrCreateCategory(Component.translatable("phaserr.config.status"));
        List<String> lines = RrStatus.lines();
        if (lines.isEmpty()) {
            status.addEntry(eb.startTextDescription(Component.translatable("phaserr.config.status.empty")).build());
        }
        for (String line : lines) {
            status.addEntry(eb.startTextDescription(Component.literal(line)).build());
        }

        ConfigCategory about = builder.getOrCreateCategory(Component.translatable("phaserr.config.about"));
        about.addEntry(eb.startTextDescription(
            Component.translatable("phaserr.config.about.version", PhaseRr.version())).build());
        for (String key : List.of("pack", "author", "nvidia", "trademarks", "endorsement", "licence", "shim_licence", "dlls")) {
            about.addEntry(eb.startTextDescription(Component.translatable("phaserr.config.about." + key)).build());
        }

        builder.setSavingRunnable(() -> {
            RrConfig.save();
            RrConfig.apply();
            switch (chosen[0]) {
                case RESET_HISTORY -> RrRuntime.get().request(RrRuntime.Action.RESET_HISTORY);
                case INTEROP_SELF_TEST -> RrRuntime.get().request(RrRuntime.Action.INTEROP_SELF_TEST);
                case RR_TEST_FRAME -> RrRuntime.get().request(RrRuntime.Action.RR_TEST_FRAME);
                case CLEAR_OVERLAY -> RrRuntime.get().request(RrRuntime.Action.CLEAR_OVERLAY);
                case NONE -> {
                }
            }
        });
        return builder.build();
    }

    /**
     * A toggle's label, read every frame: "Off", or "On" with the feature's live status line, so a feature
     * that is on but not running says why. A value not saved yet says so instead.
     */
    private static Component state(boolean value, boolean saved, String statusKey) {
        if (!value) {
            return Component.translatable("phaserr.config.state.off");
        }
        if (!saved) {
            return Component.translatable("phaserr.config.state.unsaved");
        }
        String status = RrStatus.get(statusKey);
        return Component.translatable("phaserr.config.state.on",
            status == null ? Component.translatable("phaserr.config.state.waiting") : shorten(status));
    }

    /** A tooltip whose last argument is the feature's live status line. */
    private static Optional<Component[]> live(String key, String statusKey) {
        return Optional.of(new Component[] {Component.translatable(key, orNone(RrStatus.get(statusKey)))});
    }

    private static String shorten(String s) {
        return s.length() <= STATE_CHARS ? s : s.substring(0, STATE_CHARS - 1).stripTrailing() + "\u2026";
    }

    private static String orNone(String s) {
        return s == null ? "not detected yet" : s;
    }
}
