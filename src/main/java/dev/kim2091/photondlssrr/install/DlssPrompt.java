package dev.kim2091.photondlssrr.install;

import dev.kim2091.photondlssrr.config.RrConfig;
import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.fg.FgMode;
import dev.kim2091.photondlssrr.fg.FgRuntime;

import java.nio.file.Path;
import java.util.List;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * When to offer the NVIDIA download: once, on the first title screen, while the Ray Reconstruction file is
 * missing (on every start when Mod Menu is not installed, since then there is no other way to reach the
 * screen), and from Mod Menu. A player who declines gets one chat line per session in a world, and the game
 * runs on with RR off.
 */
public final class DlssPrompt {
    private static boolean checkedThisSession;
    private static boolean noticeShown;

    private DlssPrompt() {
    }

    /** The folder the files are looked for and saved in: the DLL folder setting, by default config/phaserr. */
    public static Path folder() {
        return RrConfig.get().resolvedDllDir();
    }

    /** The files for this system that are missing from {@link #folder()}. */
    public static List<DlssFiles.NvidiaFile> missing() {
        return DlssFiles.missing(DlssFiles.forThisSystem(), folder());
    }

    /** Whether the Ray Reconstruction file is missing on a system PhaseRR has a download for. */
    public static boolean rrMissing() {
        return DlssFiles.byRole(missing(), DlssFiles.Role.RAY_RECONSTRUCTION) != null;
    }

    /** Whether Mod Menu should open the download screen before the settings. */
    public static boolean offerFromModMenu() {
        List<DlssFiles.NvidiaFile> m = missing();
        if (DlssFiles.byRole(m, DlssFiles.Role.RAY_RECONSTRUCTION) != null) {
            return true;
        }
        RrConfig c = RrConfig.get();
        boolean fgWanted = c.frameGeneration != null && FgMode.parse(c.frameGeneration.mode) != FgMode.OFF;
        return fgWanted && DlssFiles.byRole(m, DlssFiles.Role.FRAME_GENERATION) != null;
    }

    /** TitleScreen.tick: opens the download screen the first time, when the RR file is missing. */
    public static void onTitleTick(Screen title) {
        if (checkedThisSession) {
            return;
        }
        checkedThisSession = true;
        try {
            RrConfig c = RrConfig.get();
            boolean modMenu = FabricLoader.getInstance().isModLoaded("modmenu");
            if (!c.enabled || !rrMissing() || (c.dlssDownloadOffered && modMenu)) {
                return;
            }
            c.dlssDownloadOffered = true;
            RrConfig.save();
            RrLog.info("NVIDIA's DLSS file is missing from " + folder() + "; offering the download");
            Minecraft.getInstance().gui.setScreen(new DlssDownloadScreen(title, false));
        } catch (Throwable t) {
            RrLog.warn("Could not show the DLSS download screen: " + t);
        }
    }

    /**
     * Once a frame on the render thread; inGame when a level is shown without a menu. Tells a player who
     * has no RR file once per session why RR is off.
     */
    public static void frame(boolean inGame) {
        if (noticeShown || !inGame) {
            return;
        }
        noticeShown = true;
        try {
            if (!RrConfig.get().enabled || !rrMissing()) {
                return;
            }
            DlssFiles.NvidiaFile rr = DlssFiles.byRole(DlssFiles.forThisSystem(), DlssFiles.Role.RAY_RECONSTRUCTION);
            String where = FabricLoader.getInstance().isModLoaded("modmenu")
                ? "phaserr.download.notice.modmenu" : "phaserr.download.notice.restart";
            RrLog.warn("DLSS Ray Reconstruction is off: " + rr.fileName() + " is missing from " + folder());
            Minecraft.getInstance().gui.chatListener().handleSystemMessage(
                Component.translatable(where, rr.fileName()), false);
        } catch (Throwable t) {
            RrLog.warn("Could not show the missing-DLSS notice: " + t);
        }
    }

    /**
     * After a download, on the render thread: frame generation retries (a missing DLSS-G file stops it until
     * the settings change). Ray Reconstruction needs nothing: while its file was missing NGX was never
     * started, so the next frame starts it fresh with the new file, without a teardown.
     */
    public static void afterDownload() {
        FgRuntime.get().configure(FgRuntime.get().settings());
    }
}
