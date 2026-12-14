package dev.kim2091.photondlssrr.install;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** The manual way: which files to take from NVIDIA's GitHub page and where to put them. */
public final class DlssManualScreen extends Screen {
    private final Screen parent;
    private final Path folder;
    private final List<DlssFiles.NvidiaFile> missing;

    public DlssManualScreen(Screen parent, Path folder, List<DlssFiles.NvidiaFile> missing) {
        super(Component.translatable("phaserr.download.manual.title"));
        this.parent = parent;
        this.folder = folder;
        this.missing = missing;
    }

    @Override
    protected void init() {
        int maxW = Math.min(width - 40, 380);
        int x = (width - maxW) / 2;
        int y = 10;
        addRenderableWidget(new StringWidget((width - font.width(title)) / 2, y, font.width(title), 9, title, font));
        y += 16;
        List<String> names = new ArrayList<>();
        for (DlssFiles.NvidiaFile f : missing.isEmpty() ? DlssFiles.forThisSystem() : missing) {
            names.add(f.fileName() + (f.role() == DlssFiles.Role.FRAME_GENERATION ? " (frame generation)" : ""));
        }
        MultiLineTextWidget body = new MultiLineTextWidget(x, y, Component.translatable("phaserr.download.manual.body",
            String.join(", ", names), DlssFiles.VERSION, folder.toString()), font).setMaxWidth(maxW);
        addRenderableWidget(body);

        int by = height - 32;
        int bw = 200;
        boolean two = width >= 2 * bw + 12;
        Button open = Button.builder(Component.translatable("phaserr.download.manual.open"),
            b -> ConfirmLinkScreen.confirmLinkNow(this, URI.create(DlssFiles.manualPage()))).build();
        Button back = Button.builder(Component.translatable("phaserr.download.manual.back"),
            b -> minecraft.gui.setScreen(parent)).build();
        open.setWidth(bw);
        back.setWidth(bw);
        if (two) {
            open.setX(width / 2 - bw - 2);
            back.setX(width / 2 + 2);
            open.setY(by);
            back.setY(by);
        } else {
            open.setX((width - bw) / 2);
            back.setX((width - bw) / 2);
            open.setY(by - 24);
            back.setY(by);
        }
        addRenderableWidget(open);
        addRenderableWidget(back);
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }
}
