package dev.kim2091.photondlssrr.mixin;

import net.minecraft.client.gui.components.debug.DebugScreenEntries;
import net.minecraft.client.gui.components.debug.DebugScreenEntry;
import net.minecraft.resources.Identifier;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** DebugScreenEntries' private register, for the mod's F3 entry ({@link dev.kim2091.photondlssrr.fg.FgDebugEntry}). */
@Mixin(value = DebugScreenEntries.class, remap = false)
public interface DebugScreenEntriesAccessor {
    @Invoker("register")
    static Identifier photonDlssRr$register(Identifier id, DebugScreenEntry entry) {
        throw new AssertionError();
    }
}
