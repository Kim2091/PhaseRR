package dev.kim2091.photondlssrr.install;

import dev.kim2091.photondlssrr.core.Platform;
import dev.kim2091.photondlssrr.ngx.Ngx;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The NVIDIA DLSS libraries PhaseRR can download for the player, pinned to one commit of NVIDIA's official
 * repository (https://github.com/NVIDIA/DLSS, tag v310.9.16). The files are fetched from NVIDIA's GitHub
 * only after the player clicks Download; PhaseRR never ships or hosts them. Every file is checked against
 * the size and SHA-256 below before it is saved.
 */
public final class DlssFiles {
    /** The DLSS SDK release the pinned files come from. */
    public static final String VERSION = "310.9.16";
    /** The commit of tag v310.9.16 in NVIDIA/DLSS. */
    public static final String COMMIT = "9981c6350dc58c0ce21f024fd65e31e851c31689";
    private static final String RAW = "https://raw.githubusercontent.com/NVIDIA/DLSS/" + COMMIT + "/";
    /** NVIDIA's licence for the files, at the same commit. */
    public static final String LICENSE_URL = "https://github.com/NVIDIA/DLSS/blob/" + COMMIT + "/LICENSE.txt";
    /** The folder with the files on NVIDIA's GitHub, for the manual way. */
    public static final String WINDOWS_PAGE = "https://github.com/NVIDIA/DLSS/tree/v" + VERSION
        + "/lib/Windows_x86_64/rel";
    public static final String LINUX_PAGE = "https://github.com/NVIDIA/DLSS/tree/v" + VERSION
        + "/lib/Linux_x86_64/rel";

    /** What a file is for. */
    public enum Role { RAY_RECONSTRUCTION, FRAME_GENERATION }

    /**
     * One file: the name it is saved under, the name pattern the mod looks for (a Linux .so.* prefix matches
     * any version), where it comes from, its size in bytes and its SHA-256 in lower-case hex.
     */
    public record NvidiaFile(Role role, String fileName, String lookupName, String url, long size, String sha256) {
        /** Whether a file this pattern accepts is in dir (any version on Linux, as the mod loads it). */
        public boolean presentIn(Path dir) {
            return Ngx.findNvidiaLibrary(dir, lookupName) != null;
        }
    }

    public static final List<NvidiaFile> WINDOWS = List.of(
        new NvidiaFile(Role.RAY_RECONSTRUCTION, "nvngx_dlssd.dll", "nvngx_dlssd.dll",
            RAW + "lib/Windows_x86_64/rel/nvngx_dlssd.dll", 48_343_664L,
            "b49435ae346f227feafe7bbe937d88277ea0ee7323975ec06488f377fdb46cee"),
        new NvidiaFile(Role.FRAME_GENERATION, "nvngx_dlssg.dll", "nvngx_dlssg.dll",
            RAW + "lib/Windows_x86_64/rel/nvngx_dlssg.dll", 7_506_544L,
            "8d59d49b36410dd6b62fef2503a5871d347415bd85d943fa0848563a95dd50c7"));

    public static final List<NvidiaFile> LINUX = List.of(
        new NvidiaFile(Role.RAY_RECONSTRUCTION, "libnvidia-ngx-dlssd.so." + VERSION, "libnvidia-ngx-dlssd.so.*",
            RAW + "lib/Linux_x86_64/rel/libnvidia-ngx-dlssd.so." + VERSION, 48_238_232L,
            "a5d59de18841f15779039dda567a15dd723ba737915f489271fdb5f109fbfb96"),
        new NvidiaFile(Role.FRAME_GENERATION, "libnvidia-ngx-dlssg.so." + VERSION, "libnvidia-ngx-dlssg.so.*",
            RAW + "lib/Linux_x86_64/rel/libnvidia-ngx-dlssg.so." + VERSION, 7_391_232L,
            "574839cae01c835de4d5845c36ca9cf75361f8160bd52397142c36a24e29e6f7"));

    private DlssFiles() {
    }

    /** The files for this operating system; empty where PhaseRR has none (not Windows or Linux on x86-64). */
    public static List<NvidiaFile> forThisSystem() {
        String arch = System.getProperty("os.arch", "").toLowerCase(java.util.Locale.ROOT);
        boolean x64 = arch.equals("amd64") || arch.equals("x86_64");
        if (!x64) {
            return List.of();
        }
        return Platform.WINDOWS ? WINDOWS : Platform.LINUX ? LINUX : List.of();
    }

    /** The file of this role in files, or null. */
    public static NvidiaFile byRole(List<NvidiaFile> files, Role role) {
        for (NvidiaFile f : files) {
            if (f.role() == role) {
                return f;
            }
        }
        return null;
    }

    /** The files of files that are not in dir. */
    public static List<NvidiaFile> missing(List<NvidiaFile> files, Path dir) {
        List<NvidiaFile> out = new ArrayList<>();
        for (NvidiaFile f : files) {
            if (!f.presentIn(dir)) {
                out.add(f);
            }
        }
        return out;
    }

    /** The NVIDIA page with the files for this system, for the manual way. */
    public static String manualPage() {
        return Platform.LINUX ? LINUX_PAGE : WINDOWS_PAGE;
    }
}
