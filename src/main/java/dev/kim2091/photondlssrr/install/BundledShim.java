package dev.kim2091.photondlssrr.install;

import dev.kim2091.photondlssrr.core.RrLog;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The shim (rr_shim.dll on Windows, librr_shim.so on Linux) travels inside the mod jar, together with its
 * binary terms. On start the one for the running system is copied into the mod's folder when it is missing
 * there or differs from the bundled one. A shim the player keeps in their own DLL folder is used as it is,
 * and so is the one in the mod's folder when the player turned "useBundledShim" off.
 */
public final class BundledShim {
    /** Folder of the bundled natives inside the jar. */
    public static final String RESOURCE_DIR = "phaserr/natives/";
    public static final String TERMS_NAME = "rr_shim-binary-terms.txt";

    /** What a run did, in one plain sentence for the log and the status screen. */
    public record Result(boolean changed, String message) {
    }

    /** Opens a bundled file by its name, or returns null when the jar has none. */
    @FunctionalInterface
    public interface Bundle {
        InputStream open(String name) throws IOException;
    }

    private BundledShim() {
    }

    /** The bundle of this jar. */
    public static Bundle jar() {
        return name -> BundledShim.class.getClassLoader().getResourceAsStream(RESOURCE_DIR + name);
    }

    /**
     * Makes sure the mod's folder holds the bundled shim.
     *
     * @param shimName  the shim's file name on this system
     * @param modDir    the mod's own folder (config/phaserr)
     * @param ownDir    the player's DLL folder setting when it names another folder, else null
     * @param useBundled false when the player keeps their own shim in the mod's folder
     */
    public static Result ensure(Bundle bundle, String shimName, Path modDir, Path ownDir, boolean useBundled) {
        if (ownDir != null && Files.isRegularFile(ownDir.resolve(shimName))) {
            return log(new Result(false, "Using your own " + shimName + " in " + ownDir
                + " (your DLL folder setting); the bundled shim is not copied."));
        }
        Path target = modDir.resolve(shimName);
        try {
            byte[] bundled;
            try (InputStream in = bundle.open(shimName)) {
                if (in == null) {
                    return log(new Result(false, "This PhaseRR jar carries no " + shimName
                        + (Files.isRegularFile(target) ? "; using the one in " + modDir : "; put one in " + modDir
                        + " by hand") + "."));
                }
                bundled = in.readAllBytes();
            }
            String bundledHash = sha256(bundled);
            if (Files.isRegularFile(target)) {
                String onDisk = sha256(Files.readAllBytes(target));
                if (onDisk.equals(bundledHash)) {
                    copyTerms(bundle, modDir);
                    return log(new Result(false, "The shim in " + modDir + " is the bundled one ("
                        + shimName + ", SHA-256 " + bundledHash.substring(0, 8) + ")."));
                }
                if (!useBundled) {
                    return log(new Result(false, "Keeping your own " + shimName + " in " + modDir + " (SHA-256 "
                        + onDisk.substring(0, 8) + ") because \"useBundledShim\" is off; the bundled one is "
                        + bundledHash.substring(0, 8) + "."));
                }
                write(target, bundled);
                copyTerms(bundle, modDir);
                return log(new Result(true, "Replaced " + shimName + " in " + modDir + " with the bundled one (old "
                    + "SHA-256 " + onDisk.substring(0, 8) + ", new " + bundledHash.substring(0, 8) + ")."));
            }
            Files.createDirectories(modDir);
            write(target, bundled);
            copyTerms(bundle, modDir);
            return log(new Result(true, "Copied the bundled " + shimName + " into " + modDir + " (SHA-256 "
                + bundledHash.substring(0, 8) + ")."));
        } catch (IOException | RuntimeException e) {
            return log(new Result(false, "Could not copy the bundled " + shimName + " into " + modDir + ": " + e
                + ". DLSS stays off until a shim is there."));
        }
    }

    private static void copyTerms(Bundle bundle, Path modDir) throws IOException {
        try (InputStream in = bundle.open(TERMS_NAME)) {
            if (in == null) {
                return;
            }
            byte[] terms = in.readAllBytes();
            Path target = modDir.resolve(TERMS_NAME);
            if (!Files.isRegularFile(target) || !sha256(Files.readAllBytes(target)).equals(sha256(terms))) {
                write(target, terms);
            }
        }
    }

    /** Writes next to target under a temporary name, then moves it in place. */
    static void write(Path target, byte[] data) throws IOException {
        Path tmp = target.resolveSibling(".phaserr-tmp-" + target.getFileName());
        try (OutputStream out = Files.newOutputStream(tmp)) {
            out.write(data);
        }
        move(tmp, target);
    }

    static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(from);
        }
    }

    static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Result log(Result r) {
        RrLog.info(r.message());
        return r;
    }
}
