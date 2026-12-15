package dev.kim2091.photondlssrr.config;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;

import dev.kim2091.photondlssrr.install.DlssDownloadScreen;
import dev.kim2091.photondlssrr.install.DlssPrompt;

import net.fabricmc.loader.api.FabricLoader;

/**
 * Mod Menu entry. While NVIDIA's DLSS file is missing it opens the download screen first (it has a button on
 * to the settings). The settings screen needs Cloth Config; without it only the download screen is offered.
 */
public final class ModMenuIntegration implements ModMenuApi {
    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        boolean cloth = FabricLoader.getInstance().isModLoaded("cloth-config");
        return parent -> {
            if (DlssPrompt.offerFromModMenu()) {
                return new DlssDownloadScreen(parent, true);
            }
            return cloth ? RrConfigScreen.create(parent) : null;
        };
    }
}
