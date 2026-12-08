package dev.kim2091.photondlssrr.fg;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.mixin.DebugScreenEntriesAccessor;

import net.minecraft.client.gui.components.debug.DebugScreenDisplayer;
import net.minecraft.client.gui.components.debug.DebugScreenEntry;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * The F3 screen's "phaserr:frame_generation" entry: frame generation's presented and real rate, the
 * estimated input-to-present latency and whether Reflex or the frame cap runs. Off until enabled in the
 * debug options screen (F3 + F6), like every entry Minecraft does not list in its profiles.
 */
public final class FgDebugEntry implements DebugScreenEntry {
    public static final Identifier ID = Identifier.fromNamespaceAndPath("phaserr", "frame_generation");

    private FgDebugEntry() {
    }

    /** Registers the entry; a failure only costs the F3 line. */
    public static void register() {
        try {
            DebugScreenEntriesAccessor.photonDlssRr$register(ID, new FgDebugEntry());
        } catch (Throwable t) {
            RrLog.warn("Frame generation: could not add the F3 entry " + ID + ": " + t);
        }
    }

    @Override
    public void display(DebugScreenDisplayer displayer, Level level, LevelChunk clientChunk, LevelChunk serverChunk) {
        displayer.addLine("[PhaseRR] FG: " + FgHooks.debugLine());
    }
}
