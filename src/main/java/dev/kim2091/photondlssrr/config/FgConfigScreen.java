package dev.kim2091.photondlssrr.config;

import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.fg.FgDebug;
import dev.kim2091.photondlssrr.fg.FgLowLatency;
import dev.kim2091.photondlssrr.fg.FgMode;

import me.shedaniel.clothconfig2.api.ConfigBuilder;
import me.shedaniel.clothconfig2.api.ConfigCategory;
import me.shedaniel.clothconfig2.api.ConfigEntryBuilder;
import net.minecraft.network.chat.Component;

/** The "Frame Generation" category of the config screen. */
final class FgConfigScreen {
    enum SwapchainWindow { AUTO, CHILD, GAME }

    private FgConfigScreen() {
    }

    static void addCategory(ConfigBuilder builder, ConfigEntryBuilder eb, RrConfig cfg) {
        RrConfig.FrameGeneration fg = cfg.frameGeneration;
        ConfigCategory cat = builder.getOrCreateCategory(Component.translatable("phaserr.config.fg"));
        cat.addEntry(eb.startEnumSelector(Component.translatable("phaserr.config.fg.mode"), FgMode.class,
                FgMode.parse(fg.mode))
            .setDefaultValue(FgMode.OFF)
            .setEnumNameProvider(e -> Component.translatable("phaserr.config.fg.mode." + e.name().toLowerCase()))
            .setTooltip(Component.translatable("phaserr.config.fg.mode.tooltip",
                orNone(RrStatus.get("Frame generation support"))))
            .setSaveConsumer(v -> fg.mode = v.name())
            .build());
        cat.addEntry(eb.startEnumSelector(Component.translatable("phaserr.config.fg.low_latency"), FgLowLatency.class,
                FgLowLatency.parse(fg.lowLatency))
            .setDefaultValue(FgLowLatency.ON)
            .setEnumNameProvider(e -> Component.translatable("phaserr.config.fg.low_latency."
                + e.name().toLowerCase()))
            .setTooltip(Component.translatable("phaserr.config.fg.low_latency.tooltip"))
            .setSaveConsumer(v -> fg.lowLatency = v.name())
            .build());
        cat.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.fg.ui"), fg.uiRecomposition)
            .setDefaultValue(true)
            .setTooltip(Component.translatable("phaserr.config.fg.ui.tooltip"))
            .setSaveConsumer(v -> fg.uiRecomposition = v)
            .build());
        cat.addEntry(eb.startEnumSelector(Component.translatable("phaserr.config.fg.window"),
                SwapchainWindow.class, SwapchainWindow.values()[Math.max(0, Math.min(2, fg.swapchainWindow))])
            .setDefaultValue(SwapchainWindow.AUTO)
            .setEnumNameProvider(e -> Component.translatable("phaserr.config.fg.window." + e.name().toLowerCase()))
            .setTooltip(Component.translatable("phaserr.config.fg.window.tooltip"))
            .setSaveConsumer(v -> fg.swapchainWindow = v.ordinal())
            .build());
        cat.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.fg.invert_motion_x"),
                fg.invertMotionX)
            .setDefaultValue(false)
            .setTooltip(Component.translatable("phaserr.config.fg.invert_motion.tooltip"))
            .setSaveConsumer(v -> fg.invertMotionX = v)
            .build());
        cat.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.fg.invert_motion_y"),
                fg.invertMotionY)
            .setDefaultValue(false)
            .setTooltip(Component.translatable("phaserr.config.fg.invert_motion.tooltip"))
            .setSaveConsumer(v -> fg.invertMotionY = v)
            .build());
        cat.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.fg.flip_clip_y"),
                fg.flipClipY)
            .setDefaultValue(false)
            .setTooltip(Component.translatable("phaserr.config.fg.flip_clip_y.tooltip"))
            .setSaveConsumer(v -> fg.flipClipY = v)
            .build());
        cat.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.fg.send_jitter"),
                fg.sendJitter)
            .setDefaultValue(true)
            .setTooltip(Component.translatable("phaserr.config.fg.send_jitter.tooltip"))
            .setSaveConsumer(v -> fg.sendJitter = v)
            .build());
        cat.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.fg.normalized_motion"),
                fg.normalizedMotionScale)
            .setDefaultValue(false)
            .setTooltip(Component.translatable("phaserr.config.fg.normalized_motion.tooltip"))
            .setSaveConsumer(v -> fg.normalizedMotionScale = v)
            .build());
        cat.addEntry(eb.startEnumSelector(Component.translatable("phaserr.config.fg.debug_view"), FgDebug.View.class,
                FgDebug.View.parse(fg.debugView))
            .setDefaultValue(FgDebug.View.OFF)
            .setEnumNameProvider(e -> Component.translatable("phaserr.config.fg.debug_view."
                + e.name().toLowerCase()))
            .setTooltip(Component.translatable("phaserr.config.fg.debug_view.tooltip"))
            .setSaveConsumer(v -> fg.debugView = v.name())
            .build());
        cat.addEntry(eb.startBooleanToggle(Component.translatable("phaserr.config.fg.check_inputs"),
                fg.checkInputs)
            .setDefaultValue(false)
            .setTooltip(Component.translatable("phaserr.config.fg.check_inputs.tooltip"))
            .setSaveConsumer(v -> fg.checkInputs = v)
            .build());
        cat.addEntry(eb.startTextDescription(Component.literal("Inputs: "
            + orNone(RrStatus.get("Frame generation inputs")))).build());
        cat.addEntry(eb.startTextDescription(Component.literal(orNone(RrStatus.get("Frame generation")))).build());
        cat.addEntry(eb.startTextDescription(Component.literal("Latency: "
            + orNone(RrStatus.get("Frame generation latency")))).build());
    }

    private static String orNone(String s) {
        return s == null ? "not detected yet" : s;
    }
}
