package dev.kim2091.photondlssrr.core;

import java.util.Locale;

/** The operating system the game runs on, for the few places where native names and handles differ. */
public final class Platform {
    private static final String OS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);

    public static final boolean WINDOWS = OS.startsWith("windows");
    public static final boolean LINUX = OS.startsWith("linux");

    private Platform() {
    }

    /** True for a Windows absolute path such as C:\ or C:/, which means nothing on Linux. */
    public static boolean looksLikeWindowsPath(String path) {
        return path != null && path.length() >= 3 && Character.isLetter(path.charAt(0)) && path.charAt(1) == ':'
            && (path.charAt(2) == '\\' || path.charAt(2) == '/');
    }
}
