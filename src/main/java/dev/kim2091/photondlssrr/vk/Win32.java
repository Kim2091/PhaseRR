package dev.kim2091.photondlssrr.vk;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/** The one kernel32 call the interop needs. */
final class Win32 {
    private static MethodHandle closeHandle;

    private Win32() {
    }

    static void closeHandle(long handle) {
        if (handle == 0) {
            return;
        }
        try {
            if (closeHandle == null) {
                Linker linker = Linker.nativeLinker();
                SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", java.lang.foreign.Arena.global());
                closeHandle = linker.downcallHandle(kernel32.find("CloseHandle").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
            }
            int ok = (int) closeHandle.invokeExact(java.lang.foreign.MemorySegment.ofAddress(handle));
            if (ok == 0) {
                throw new IllegalStateException("CloseHandle failed");
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("CloseHandle failed", t);
        }
    }
}
