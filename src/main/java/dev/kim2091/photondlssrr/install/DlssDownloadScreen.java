package dev.kim2091.photondlssrr.install;

import dev.kim2091.photondlssrr.config.RrConfigScreen;
import dev.kim2091.photondlssrr.core.RrLog;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Offers to download NVIDIA's DLSS files from NVIDIA's GitHub. Nothing touches the network before the
 * player clicks "Download from NVIDIA". The download runs on its own thread; this screen shows its progress,
 * the SHA-256 check and the exact error. Declining leaves the game as it is, with RR off.
 */
public final class DlssDownloadScreen extends Screen {
    private enum State { ASK, DOWNLOADING, DONE, FAILED }

    private static final int BUTTON_W = 200;
    private static final int GAP = 4;

    private final Screen parent;
    private final boolean fromSettings;
    private final Path folder;
    private final List<DlssFiles.NvidiaFile> missing;
    private final DlssFiles.NvidiaFile rrFile;
    private final DlssFiles.NvidiaFile fgFile;
    private boolean withFg = true;

    private volatile State state = State.ASK;
    private volatile String progress = "";
    private volatile String error = "";
    private DlssDownloader downloader;
    private boolean afterDownloadRan;

    private MultiLineTextWidget status;

    /** fromSettings: opened from Mod Menu, so a button leads on to the settings. */
    public DlssDownloadScreen(Screen parent, boolean fromSettings) {
        super(Component.translatable("phaserr.download.title"));
        this.parent = parent;
        this.fromSettings = fromSettings;
        this.folder = DlssPrompt.folder();
        this.missing = DlssPrompt.missing();
        this.rrFile = DlssFiles.byRole(missing, DlssFiles.Role.RAY_RECONSTRUCTION);
        this.fgFile = DlssFiles.byRole(missing, DlssFiles.Role.FRAME_GENERATION);
    }

    private List<DlssFiles.NvidiaFile> chosen() {
        List<DlssFiles.NvidiaFile> out = new ArrayList<>();
        if (rrFile != null) {
            out.add(rrFile);
        }
        if (fgFile != null && (withFg || rrFile == null)) {
            out.add(fgFile);
        }
        return out;
    }

    @Override
    protected void init() {
        int maxW = Math.min(width - 40, 380);
        int x = (width - maxW) / 2;
        int y = 10;
        addRenderableWidget(new StringWidget((width - font.width(title)) / 2, y, font.width(title), 9, title, font));
        y += 16;

        MultiLineTextWidget body = new MultiLineTextWidget(x, y, bodyText(), font).setMaxWidth(maxW);
        addRenderableWidget(body);
        y += body.getHeight() + 8;

        if (rrFile != null && fgFile != null && state == State.ASK) {
            Checkbox fg = Checkbox.builder(Component.translatable("phaserr.download.with_fg", fgFile.fileName(),
                    DlssDownloader.mb(fgFile.size())), font)
                .pos(x, y)
                .maxWidth(maxW)
                .selected(withFg)
                .onValueChange((box, value) -> withFg = value)
                .build();
            addRenderableWidget(fg);
            y += fg.getHeight() + 6;
        }

        status = new MultiLineTextWidget(x, y, statusText(), font).setMaxWidth(maxW).setMaxRows(4);
        addRenderableWidget(status);

        List<Button> rows = new ArrayList<>();
        switch (state) {
            case ASK, FAILED -> {
                rows.add(Button.builder(Component.translatable(state == State.FAILED
                    ? "phaserr.download.retry" : "phaserr.download.download"), b -> start()).build());
                rows.add(Button.builder(Component.translatable("phaserr.download.not_now"), b -> decline()).build());
                rows.add(Button.builder(Component.translatable("phaserr.download.manual"),
                    b -> minecraft.gui.setScreen(new DlssManualScreen(this, folder, missing))).build());
                rows.add(Button.builder(Component.translatable("phaserr.download.licence"),
                    b -> ConfirmLinkScreen.confirmLinkNow(this, URI.create(DlssFiles.LICENSE_URL))).build());
            }
            case DOWNLOADING -> rows.add(Button.builder(Component.translatable("phaserr.download.cancel"),
                b -> cancel()).build());
            case DONE -> rows.add(Button.builder(Component.translatable("phaserr.download.continue"),
                b -> leave()).build());
        }
        if (fromSettings && state != State.DOWNLOADING && FabricLoader.getInstance().isModLoaded("cloth-config")) {
            rows.add(Button.builder(Component.translatable("phaserr.download.settings"),
                b -> minecraft.gui.setScreen(RrConfigScreen.create(parent))).build());
        }
        // Two buttons a row, from the bottom of the screen up.
        int perRow = width >= 2 * BUTTON_W + 3 * GAP ? 2 : 1;
        int lines = (rows.size() + perRow - 1) / perRow;
        int by = height - 8 - lines * (20 + GAP);
        for (int i = 0; i < rows.size(); i++) {
            int col = i % perRow;
            int row = i / perRow;
            int inRow = Math.min(perRow, rows.size() - row * perRow);
            int rowW = inRow * BUTTON_W + (inRow - 1) * GAP;
            Button b = rows.get(i);
            b.setX((width - rowW) / 2 + col * (BUTTON_W + GAP));
            b.setY(by + row * (20 + GAP));
            b.setWidth(BUTTON_W);
            addRenderableWidget(b);
        }
    }

    private Component bodyText() {
        if (rrFile == null && fgFile == null) {
            return Component.translatable("phaserr.download.body.none", folder.toString());
        }
        DlssFiles.NvidiaFile main = rrFile != null ? rrFile : fgFile;
        String key = rrFile != null ? "phaserr.download.body" : "phaserr.download.body.fg";
        return Component.translatable(key, main.fileName(), DlssFiles.VERSION, DlssDownloader.mb(main.size()),
            folder.toString());
    }

    private Component statusText() {
        return switch (state) {
            case ASK -> Component.empty();
            case DOWNLOADING -> Component.literal(progress);
            case DONE -> Component.translatable("phaserr.download.done", folder.toString());
            case FAILED -> Component.translatable("phaserr.download.failed", error);
        };
    }

    private void start() {
        List<DlssFiles.NvidiaFile> files = chosen();
        if (files.isEmpty()) {
            return;
        }
        RrLog.info("The player clicked Download; fetching " + files.size() + " file(s) from NVIDIA's GitHub into "
            + folder);
        DlssDownloader d = new DlssDownloader();
        downloader = d;
        progress = "";
        error = "";
        state = State.DOWNLOADING;
        Thread t = new Thread(() -> {
            try {
                d.download(files, folder, (f, done, total) -> progress = Component.translatable(
                    "phaserr.download.progress", f.fileName(), DlssDownloader.mb(done), DlssDownloader.mb(total),
                    String.format(Locale.ROOT, "%d", total == 0 ? 0 : done * 100 / total)).getString());
                state = State.DONE;
            } catch (Throwable e) {
                error = e instanceof DlssDownloader.DownloadException ? e.getMessage() : String.valueOf(e);
                RrLog.warn("DLSS download failed: " + error);
                state = State.FAILED;
            }
        }, "PhaseRR DLSS download");
        t.setDaemon(true);
        t.start();
        rebuildWidgets();
    }

    private void cancel() {
        if (downloader != null) {
            downloader.cancel();
        }
    }

    private void decline() {
        RrLog.info("The player chose not to download NVIDIA's DLSS files now; DLSS Ray Reconstruction stays off "
            + "until " + (rrFile != null ? rrFile.fileName() : "the file") + " is in " + folder);
        leave();
    }

    private void leave() {
        minecraft.gui.setScreen(parent);
    }

    private State shownState = State.ASK;

    @Override
    public void tick() {
        State s = state;
        if (s != shownState) {
            shownState = s;
            if (s == State.DONE && !afterDownloadRan) {
                afterDownloadRan = true;
                DlssPrompt.afterDownload();
            }
            rebuildWidgets();
        } else if (s == State.DOWNLOADING && status != null) {
            status.setMessage(Component.literal(progress));
        }
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return state != State.DOWNLOADING;
    }

    @Override
    public void onClose() {
        cancel();
        leave();
    }
}
