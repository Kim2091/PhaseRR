package dev.kim2091.photondlssrr.config;

import dev.kim2091.photondlssrr.core.RrLog;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Copies the settings file and the DLL folder of the mod's former name (Photon DLSS-RR) to the current
 * ones. It only ever copies: the old file and folder stay as they are, and nothing outside the user's
 * config folder is read or written.
 */
public final class ConfigMigration {
    public static final String OLD_FILE = "photon-dlss-rr.json";
    public static final String OLD_DIR = "photon-dlss-rr";

    /** What one run did. {@code dirCopied} is true only when every file of the old folder was copied. */
    public record Result(boolean configCopied, boolean dirCopied, List<String> copiedFiles, List<String> failures) {
    }

    private ConfigMigration() {
    }

    /**
     * Copies {@link #OLD_FILE} to {@code newFile} when {@code newFile} does not exist, and the files at the
     * top of {@link #OLD_DIR} to {@code newDir} when {@code newDir} does not exist. The folder is filled under
     * a staging name and renamed once every file is in, so a failed copy is tried again on the next start.
     * Subfolders, such as the NGX logs, are not copied.
     */
    public static Result run(Path configDir, Path newFile, Path newDir) {
        List<String> copied = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        boolean configCopied = false;
        Path oldFile = configDir.resolve(OLD_FILE);
        if (!Files.exists(newFile) && Files.isRegularFile(oldFile)) {
            try {
                Files.copy(oldFile, newFile, StandardCopyOption.COPY_ATTRIBUTES);
                configCopied = true;
                RrLog.info("Copied the settings of the former name from " + oldFile + " to " + newFile
                    + "; the old file is left in place");
            } catch (IOException e) {
                failures.add(oldFile + ": " + e);
                RrLog.warn("Could not copy " + oldFile + " to " + newFile + ": " + e);
            }
        }

        boolean dirCopied = false;
        Path oldDir = configDir.resolve(OLD_DIR);
        if (!Files.exists(newDir) && Files.isDirectory(oldDir)) {
            Path staging = newDir.resolveSibling(newDir.getFileName() + ".migrating");
            int failed = failures.size();
            try {
                Files.createDirectories(staging);
                try (DirectoryStream<Path> files = Files.newDirectoryStream(oldDir)) {
                    for (Path f : files) {
                        if (!Files.isRegularFile(f)) {
                            continue;
                        }
                        try {
                            Files.copy(f, staging.resolve(f.getFileName().toString()),
                                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                            copied.add(f.getFileName().toString());
                        } catch (IOException e) {
                            failures.add(f + ": " + e);
                        }
                    }
                }
                if (failures.size() == failed) {
                    Files.move(staging, newDir);
                    dirCopied = true;
                    RrLog.info("Copied " + copied.size() + " file(s) of the former name's folder from " + oldDir
                        + " to " + newDir + " (" + String.join(", ", copied) + "); the old folder is left in place");
                }
            } catch (IOException e) {
                failures.add(oldDir + ": " + e);
            }
            if (!dirCopied) {
                RrLog.warn("Could not copy " + oldDir + " to " + newDir + " (" + String.join("; ",
                    failures.subList(failed, failures.size())) + "). It is tried again on the next start; until then "
                    + "copy the files by hand or point the DLL folder setting at " + oldDir);
            }
        }
        return new Result(configCopied, dirCopied, List.copyOf(copied), List.copyOf(failures));
    }

    /**
     * The DLL folder setting pointed at {@code newDir} when it names {@code oldDir}, in the same relative or
     * absolute form; null when it names another folder or is empty.
     */
    public static String migratedDllDir(String dllDir, Path oldDir, Path newDir) {
        if (dllDir == null || dllDir.isBlank()) {
            return null;
        }
        try {
            Path set = Path.of(dllDir.trim());
            if (!set.toAbsolutePath().normalize().equals(oldDir.toAbsolutePath().normalize())) {
                return null;
            }
            return set.normalize().resolveSibling(newDir.getFileName().toString()).toString();
        } catch (InvalidPathException e) {
            return null;
        }
    }
}
