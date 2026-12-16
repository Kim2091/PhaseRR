package dev.kim2091.photondlssrr.ngx;

import static java.lang.foreign.ValueLayout.*;

import dev.kim2091.photondlssrr.core.Platform;
import dev.kim2091.photondlssrr.core.RrLog;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * FFM bindings to the native shim (rr_shim.dll on Windows, librr_shim.so on Linux). It is built locally and
 * loaded from the configured folder.
 */
public final class Ngx {
    public static final String SHIM_NAME = Platform.WINDOWS ? "rr_shim.dll" : "librr_shim.so";
    /** NVIDIA's RR library as NGX looks for it; on Linux it carries a version suffix (.so.310.x.y). */
    public static final String RR_DLL_NAME = Platform.WINDOWS ? "nvngx_dlssd.dll" : "libnvidia-ngx-dlssd.so.*";
    /** NGX takes wchar_t paths: UTF-16 on Windows, UTF-32 on Linux. */
    private static final Charset WCHAR = Platform.WINDOWS ? StandardCharsets.UTF_16LE : Charset.forName("UTF-32LE");
    private static final int WCHAR_SIZE = Platform.WINDOWS ? 2 : 4;
    /**
     * The shim ABI this jar writes. ABI 3 shims (PhaseRR 0.9.0 and older) still load: their rr_inputs
     * ends before the bias-current-colour mask, which then stays unbound.
     */
    public static final int ABI_VERSION = 4;
    public static final int MIN_ABI_VERSION = 3;

    public static final int MODE_DLAA = 0;
    public static final int MODE_QUALITY = 1;
    public static final int MODE_BALANCED = 2;
    public static final int MODE_PERFORMANCE = 3;
    public static final int MODE_ULTRA_PERFORMANCE = 4;
    public static final int PRESET_DEFAULT = 0;

    private static final int RR_IMAGE_SIZE = 32;
    private static final int RR_SCALARS_SIZE = 32;
    private static final int RR_HIT_DISTANCE_OFFSET = 8 * RR_IMAGE_SIZE + RR_SCALARS_SIZE;
    private static final int RR_MATRICES_OFFSET = RR_HIT_DISTANCE_OFFSET + RR_IMAGE_SIZE;
    private static final int RR_INPUTS_SIZE_V3 = RR_MATRICES_OFFSET + 2 * 16 * 4;
    private static final int RR_BIAS_MASK_OFFSET = RR_INPUTS_SIZE_V3;
    private static final int RR_INPUTS_SIZE = RR_BIAS_MASK_OFFSET + RR_IMAGE_SIZE;

    private final Arena arena = Arena.ofShared();
    /** The loaded shim's ABI version; set by {@link #load}. */
    private int abi = ABI_VERSION;
    private final MethodHandle abiVersion;
    private final MethodHandle instanceExtensions;
    private final MethodHandle deviceExtensions;
    private final MethodHandle featureRequirements;
    private final MethodHandle init;
    private final MethodHandle query;
    private final MethodHandle optimal;
    private final MethodHandle optimalRange;
    private final MethodHandle create;
    private final MethodHandle evaluate;
    private final MethodHandle vramBytes;
    private final MethodHandle release;
    private final MethodHandle shutdown;
    private final MethodHandle lastError;
    private final MethodHandle pollLog;
    public final Path shimPath;
    private volatile boolean verboseLog;
    private static final java.util.regex.Pattern NOTABLE =
        java.util.regex.Pattern.compile("(?i)error|fail|warn|denied|unsupported|invalid|not found|version");

    private Ngx(Path shimPath) {
        this.shimPath = shimPath;
        Linker linker = Linker.nativeLinker();
        SymbolLookup lib = SymbolLookup.libraryLookup(shimPath, arena);
        abiVersion = bind(linker, lib, "rr_abi_version", FunctionDescriptor.of(JAVA_INT));
        instanceExtensions = bind(linker, lib, "rr_instance_extensions", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
        deviceExtensions = bind(linker, lib, "rr_device_extensions",
            FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, ADDRESS, JAVA_INT));
        featureRequirements = bind(linker, lib, "rr_feature_requirements",
            FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, ADDRESS, ADDRESS));
        init = bind(linker, lib, "rr_init", FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_LONG,
            JAVA_LONG, JAVA_LONG, ADDRESS, ADDRESS, JAVA_INT));
        query = bind(linker, lib, "rr_query", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        optimal = bind(linker, lib, "rr_optimal", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS));
        optimalRange = bind(linker, lib, "rr_optimal_range", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
            ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        create = bind(linker, lib, "rr_create", FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT,
            JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT));
        evaluate = bind(linker, lib, "rr_evaluate", FunctionDescriptor.of(JAVA_INT, JAVA_LONG, ADDRESS));
        vramBytes = bind(linker, lib, "rr_vram_bytes", FunctionDescriptor.of(JAVA_LONG));
        release = bind(linker, lib, "rr_release", FunctionDescriptor.ofVoid());
        shutdown = bind(linker, lib, "rr_shutdown", FunctionDescriptor.ofVoid());
        lastError = bind(linker, lib, "rr_last_error", FunctionDescriptor.of(ADDRESS));
        pollLog = bind(linker, lib, "rr_poll_log", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
    }

    private static MethodHandle bind(Linker linker, SymbolLookup lib, String name, FunctionDescriptor fd) {
        MemorySegment sym = lib.find(name).orElseThrow(() -> new IllegalStateException(SHIM_NAME + " has no " + name));
        return linker.downcallHandle(sym, fd);
    }

    /**
     * The NVIDIA library named by name (an exact file name, or a prefix ending in ".*" for Linux's
     * versioned .so names) in dir, or null when there is none.
     */
    public static Path findNvidiaLibrary(Path dir, String name) {
        if (!name.endsWith("*")) {
            Path p = dir.resolve(name);
            return Files.isRegularFile(p) ? p : null;
        }
        String prefix = name.substring(0, name.length() - 1);
        if (!Files.isDirectory(dir)) {
            return null;
        }
        Path best = null;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, prefix + "*")) {
            for (Path p : files) {
                if (Files.isRegularFile(p) && (best == null || p.getFileName().toString()
                    .compareTo(best.getFileName().toString()) > 0)) {
                    best = p;
                }
            }
        } catch (IOException e) {
            return null;
        }
        return best;
    }

    /** The RR library in dir, or null. */
    public static Path findRrLibrary(Path dir) {
        return findNvidiaLibrary(dir, RR_DLL_NAME);
    }

    private static MemorySegment wideString(Arena a, String s) {
        byte[] bytes = s.getBytes(WCHAR);
        MemorySegment seg = a.allocate(bytes.length + WCHAR_SIZE, WCHAR_SIZE);
        MemorySegment.copy(bytes, 0, seg, JAVA_BYTE, 0, bytes.length);
        return seg;
    }

    /** Loads the shim from dir, or returns null with the reason in reasonOut. */
    public static Ngx load(Path dir, StringBuilder reasonOut) {
        Path shim = dir.resolve(SHIM_NAME);
        if (!Files.isRegularFile(shim)) {
            reasonOut.append(SHIM_NAME).append(" not found in ").append(dir.toAbsolutePath());
            return null;
        }
        try {
            Ngx ngx = new Ngx(shim.toAbsolutePath());
            int abi = ngx.abiVersion();
            if (abi < MIN_ABI_VERSION || abi > ABI_VERSION) {
                reasonOut.append(SHIM_NAME).append(" ABI ").append(abi).append(", expected ").append(MIN_ABI_VERSION)
                    .append(" to ").append(ABI_VERSION);
                return null;
            }
            ngx.abi = abi;
            return ngx;
        } catch (Throwable t) {
            reasonOut.append("could not load ").append(shim.toAbsolutePath()).append(": ").append(t);
            return null;
        }
    }

    /** Whether the loaded shim passes the bias-current-colour mask to NGX (ABI 4 and later). */
    public boolean supportsChangeMask() {
        return abi >= 4;
    }

    public int abiVersion() {
        try {
            return (int) abiVersion.invokeExact();
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    public List<String> instanceExtensions() {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment buf = a.allocate(8192);
            int n = (int) instanceExtensions.invokeExact(buf, 8192);
            drainLog();
            if (n < 0) {
                throw new IllegalStateException(lastError());
            }
            return split(buf.getString(0));
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    public List<String> deviceExtensions(long instance, long physicalDevice) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment buf = a.allocate(8192);
            int n = (int) deviceExtensions.invokeExact(instance, physicalDevice, buf, 8192);
            drainLog();
            if (n < 0) {
                throw new IllegalStateException(lastError());
            }
            return split(buf.getString(0));
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    /** Returns {supportedBits, minHwArch}; supportedBits 0 means RR is supported. */
    public int[] featureRequirements(long instance, long physicalDevice) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment bits = a.allocate(JAVA_INT);
            MemorySegment arch = a.allocate(JAVA_INT);
            int ok = (int) featureRequirements.invokeExact(instance, physicalDevice, bits, arch);
            drainLog();
            if (ok == 0) {
                throw new IllegalStateException(lastError());
            }
            return new int[] {bits.get(JAVA_INT, 0), arch.get(JAVA_INT, 0)};
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    public void init(long instance, long physicalDevice, long device, long gipa, long gdpa, Path dllDir, Path logDir,
                     boolean verbose) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment dll = wideString(a, dllDir.toAbsolutePath().toString());
            MemorySegment log = wideString(a, logDir.toAbsolutePath().toString());
            verboseLog = verbose;
            int ok = (int) init.invokeExact(instance, physicalDevice, device, gipa, gdpa, dll, log, verbose ? 1 : 0);
            drainLog();
            if (ok == 0) {
                throw new IllegalStateException(lastError());
            }
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    public record Capability(boolean available, boolean needsUpdatedDriver, int minDriverMajor, int minDriverMinor,
                             int featureInitResult) {
    }

    public Capability query() {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment p = a.allocate(JAVA_INT, 5);
            int ok = (int) query.invokeExact(p.asSlice(0), p.asSlice(4), p.asSlice(8), p.asSlice(12), p.asSlice(16));
            if (ok == 0) {
                throw new IllegalStateException(lastError());
            }
            return new Capability(p.get(JAVA_INT, 0) != 0, p.get(JAVA_INT, 4) != 0, p.get(JAVA_INT, 8),
                p.get(JAVA_INT, 12), p.get(JAVA_INT, 16));
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    public int[] optimal(int mode, int outW, int outH) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment w = a.allocate(JAVA_INT);
            MemorySegment h = a.allocate(JAVA_INT);
            int ok = (int) optimal.invokeExact(mode, outW, outH, w, h);
            drainLog();
            if (ok == 0) {
                throw new IllegalStateException(lastError());
            }
            return new int[] {w.get(JAVA_INT, 0), h.get(JAVA_INT, 0)};
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    /** Returns {optimalW, optimalH, minW, minH, maxW, maxH} for a mode and output size. */
    public int[] optimalRange(int mode, int outW, int outH) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment p = a.allocate(JAVA_INT, 6);
            int ok = (int) optimalRange.invokeExact(mode, outW, outH, p.asSlice(0), p.asSlice(4), p.asSlice(8),
                p.asSlice(12), p.asSlice(16), p.asSlice(20));
            drainLog();
            if (ok == 0) {
                throw new IllegalStateException(lastError());
            }
            int[] out = new int[6];
            for (int i = 0; i < 6; i++) {
                out[i] = p.get(JAVA_INT, 4L * i);
            }
            return out;
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    public void create(long commandBuffer, int renderW, int renderH, int outW, int outH, int mode, int preset,
                       boolean roughnessPacked, boolean depthHw) {
        try {
            int ok = (int) create.invokeExact(commandBuffer, renderW, renderH, outW, outH, mode, preset,
                roughnessPacked ? 1 : 0, depthHw ? 1 : 0);
            drainLog();
            if (ok == 0) {
                throw new IllegalStateException(lastError());
            }
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    /** A Vulkan image and view as NGX gets them. */
    public interface Image {
        long vkImage();

        long vkView();

        int vkFormat();

        int imageWidth();

        int imageHeight();
    }

    /** Per-frame inputs, mirroring rr_inputs in rr_shim.h. A null image leaves that input unbound. */
    public static final class Inputs {
        public Image color, diffuseAlbedo, specularAlbedo, normals, roughness, depth, motion, output;
        public float jitterX, jitterY, mvScaleX = 1.0f, mvScaleY = 1.0f;
        public int renderWidth, renderHeight;
        public boolean reset;
        public float frameTimeMs;
        /** Specular hit distance; null leaves it and both matrices unbound. */
        public Image specularHitDistance;
        /** Row-major matrices for left multiplication, 16 floats each; used only with the hit distance. */
        public float[] worldToView, viewToClip;
        /**
         * The bias-current-colour mask (one channel, 0 to 1: 1 drops RR's history at that pixel); null leaves
         * it unbound. Ignored by an ABI 3 shim.
         */
        public Image biasCurrentColorMask;
    }

    public void evaluate(long commandBuffer, Inputs in) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment s = a.allocate(abi >= 4 ? RR_INPUTS_SIZE : RR_INPUTS_SIZE_V3, 8);
            Image[] images = {in.color, in.diffuseAlbedo, in.specularAlbedo, in.normals, in.roughness, in.depth,
                in.motion, in.output};
            for (int i = 0; i < images.length; i++) {
                putImage(s, (long) i * RR_IMAGE_SIZE, images[i]);
            }
            long o = 8L * RR_IMAGE_SIZE;
            s.set(JAVA_FLOAT, o, in.jitterX);
            s.set(JAVA_FLOAT, o + 4, in.jitterY);
            s.set(JAVA_FLOAT, o + 8, in.mvScaleX);
            s.set(JAVA_FLOAT, o + 12, in.mvScaleY);
            s.set(JAVA_INT, o + 16, in.renderWidth);
            s.set(JAVA_INT, o + 20, in.renderHeight);
            s.set(JAVA_INT, o + 24, in.reset ? 1 : 0);
            s.set(JAVA_FLOAT, o + 28, in.frameTimeMs);
            if (in.specularHitDistance != null) {
                if (in.worldToView == null || in.worldToView.length != 16 || in.viewToClip == null
                    || in.viewToClip.length != 16) {
                    throw new IllegalArgumentException("the hit distance needs both 4x4 matrices");
                }
                putImage(s, RR_HIT_DISTANCE_OFFSET, in.specularHitDistance);
                for (int i = 0; i < 16; i++) {
                    s.set(JAVA_FLOAT, RR_MATRICES_OFFSET + 4L * i, in.worldToView[i]);
                    s.set(JAVA_FLOAT, RR_MATRICES_OFFSET + 64L + 4L * i, in.viewToClip[i]);
                }
            }
            if (abi >= 4) {
                putImage(s, RR_BIAS_MASK_OFFSET, in.biasCurrentColorMask);
            }
            int ok = (int) evaluate.invokeExact(commandBuffer, s);
            drainLog();
            if (ok == 0) {
                throw new IllegalStateException(lastError());
            }
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    private static void putImage(MemorySegment s, long base, Image img) {
        if (img != null) {
            s.set(JAVA_LONG, base, img.vkImage());
            s.set(JAVA_LONG, base + 8, img.vkView());
            s.set(JAVA_INT, base + 16, img.vkFormat());
            s.set(JAVA_INT, base + 20, img.imageWidth());
            s.set(JAVA_INT, base + 24, img.imageHeight());
        }
    }

    public long vramBytes() {
        try {
            return (long) vramBytes.invokeExact();
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    public void release() {
        try {
            release.invokeExact();
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    public void shutdown() {
        try {
            shutdown.invokeExact();
            drainLog();
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    public String lastError() {
        try {
            MemorySegment p = (MemorySegment) lastError.invokeExact();
            return p.reinterpret(4096).getString(0);
        } catch (Throwable t) {
            return "rr_last_error failed: " + t;
        }
    }

    /** Forwards queued NGX log lines to the mod log: all of them when verbose, else only notable ones. */
    public void drainLog() {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment buf = a.allocate(4096);
            for (int i = 0; i < 512; i++) {
                int n = (int) pollLog.invokeExact(buf, 4096);
                if (n <= 0) {
                    break;
                }
                String line = buf.getString(0);
                if (verboseLog || NOTABLE.matcher(line).find()) {
                    RrLog.info("[NGX] " + line);
                }
            }
        } catch (Throwable t) {
            RrLog.warn("rr_poll_log failed: " + t);
        }
    }

    private static List<String> split(String joined) {
        List<String> out = new ArrayList<>();
        for (String s : joined.split("\n")) {
            if (!s.isBlank()) {
                out.add(s.trim());
            }
        }
        return out;
    }

    private static RuntimeException wrap(Throwable t) {
        return t instanceof RuntimeException r ? r : new IllegalStateException(t);
    }
}
