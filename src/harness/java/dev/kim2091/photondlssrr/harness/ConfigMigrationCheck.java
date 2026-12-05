package dev.kim2091.photondlssrr.harness;

import dev.kim2091.photondlssrr.config.ConfigMigration;
import dev.kim2091.photondlssrr.core.RrStatus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Checks the config migration from the former name in a temporary folder with placeholder files (plain
 * text, no NVIDIA material). The old file and folder must stay byte for byte, the new ones must hold the
 * same files without the log subfolder, a second run must change nothing, and existing new files must
 * never be replaced. It also checks how the DLL folder setting is rewritten.
 */
public final class ConfigMigrationCheck {
    private ConfigMigrationCheck() {
    }

    public static void main(String[] args) {
        boolean pass = run();
        for (String line : RrStatus.lines()) {
            System.out.println(line);
        }
        System.exit(pass ? 0 : 1);
    }

    static boolean run() {
        List<String> wrong = new ArrayList<>();
        Path root = null;
        try {
            root = Files.createTempDirectory("phaserr-migration");
            fresh(root.resolve("fresh"), wrong);
            keepsExisting(root.resolve("existing"), wrong);
            nothingOld(root.resolve("none"), wrong);
            dllDirRewrite(root, wrong);
        } catch (IOException e) {
            wrong.add("I/O: " + e);
        } finally {
            if (root != null) {
                delete(root);
            }
        }
        String result = wrong.isEmpty() ? "ok (fresh copy, second run, existing files kept, nothing to migrate, "
            + "DLL folder rewrite)" : "WRONG: " + String.join("; ", wrong);
        RrStatus.set("Config migration", result);
        System.out.println("Config migration: " + result);
        return wrong.isEmpty();
    }

    private static void fresh(Path config, List<String> wrong) throws IOException {
        Path oldFile = config.resolve(ConfigMigration.OLD_FILE);
        Path oldDir = config.resolve(ConfigMigration.OLD_DIR);
        Files.createDirectories(oldDir.resolve("ngx-logs"));
        Files.writeString(oldFile, "{\"dllDir\": \"\"}", StandardCharsets.UTF_8);
        Files.writeString(oldDir.resolve("rr_shim.dll"), "placeholder shim", StandardCharsets.UTF_8);
        Files.writeString(oldDir.resolve("nvngx_dlssd.dll"), "placeholder rr", StandardCharsets.UTF_8);
        Files.writeString(oldDir.resolve("ngx-logs").resolve("ngx.log"), "log", StandardCharsets.UTF_8);
        Path newFile = config.resolve("phaserr.json");
        Path newDir = config.resolve("phaserr");

        ConfigMigration.Result r = ConfigMigration.run(config, newFile, newDir);
        expect(r.configCopied() && r.dirCopied() && r.failures().isEmpty(), "fresh run copied " + r, wrong);
        expect(same(oldFile, newFile), "settings copy differs", wrong);
        expect(same(oldDir.resolve("rr_shim.dll"), newDir.resolve("rr_shim.dll"))
            && same(oldDir.resolve("nvngx_dlssd.dll"), newDir.resolve("nvngx_dlssd.dll")), "DLL copies differ", wrong);
        expect(!Files.exists(newDir.resolve("ngx-logs")), "log subfolder was copied", wrong);
        expect(!Files.exists(newDir.resolveSibling("phaserr.migrating")), "staging folder left behind", wrong);
        expect(Files.isRegularFile(oldFile) && Files.isRegularFile(oldDir.resolve("rr_shim.dll"))
            && Files.isRegularFile(oldDir.resolve("nvngx_dlssd.dll"))
            && Files.isRegularFile(oldDir.resolve("ngx-logs").resolve("ngx.log")), "old files were touched", wrong);

        Files.writeString(newFile, "{\"dllDir\": \"edited\"}", StandardCharsets.UTF_8);
        ConfigMigration.Result again = ConfigMigration.run(config, newFile, newDir);
        expect(!again.configCopied() && !again.dirCopied() && again.copiedFiles().isEmpty(),
            "second run copied " + again, wrong);
        expect(Files.readString(newFile, StandardCharsets.UTF_8).contains("edited"), "second run replaced settings",
            wrong);
    }

    private static void keepsExisting(Path config, List<String> wrong) throws IOException {
        Path oldDir = config.resolve(ConfigMigration.OLD_DIR);
        Files.createDirectories(oldDir);
        Files.writeString(config.resolve(ConfigMigration.OLD_FILE), "old", StandardCharsets.UTF_8);
        Files.writeString(oldDir.resolve("rr_shim.dll"), "old shim", StandardCharsets.UTF_8);
        Path newFile = config.resolve("phaserr.json");
        Path newDir = config.resolve("phaserr");
        Files.createDirectories(newDir);
        Files.writeString(newFile, "new", StandardCharsets.UTF_8);
        Files.writeString(newDir.resolve("rr_shim.dll"), "new shim", StandardCharsets.UTF_8);

        ConfigMigration.Result r = ConfigMigration.run(config, newFile, newDir);
        expect(!r.configCopied() && !r.dirCopied(), "existing new files: copied " + r, wrong);
        expect(Files.readString(newFile, StandardCharsets.UTF_8).equals("new")
            && Files.readString(newDir.resolve("rr_shim.dll"), StandardCharsets.UTF_8).equals("new shim"),
            "existing new files were replaced", wrong);
    }

    private static void nothingOld(Path config, List<String> wrong) throws IOException {
        Files.createDirectories(config);
        Path newFile = config.resolve("phaserr.json");
        Path newDir = config.resolve("phaserr");
        ConfigMigration.Result r = ConfigMigration.run(config, newFile, newDir);
        expect(!r.configCopied() && !r.dirCopied() && !Files.exists(newFile) && !Files.exists(newDir),
            "nothing to migrate: " + r, wrong);
    }

    private static void dllDirRewrite(Path root, List<String> wrong) {
        Path oldDir = root.resolve("cfg").resolve(ConfigMigration.OLD_DIR);
        Path newDir = root.resolve("cfg").resolve("phaserr");
        String abs = ConfigMigration.migratedDllDir(oldDir.toString(), oldDir, newDir);
        expect(newDir.toString().equals(abs), "absolute old folder gave " + abs, wrong);
        String slash = ConfigMigration.migratedDllDir(oldDir + java.io.File.separator + " ", oldDir, newDir);
        expect(newDir.toString().equals(slash), "old folder with a trailing separator gave " + slash, wrong);
        Path relOld = Path.of("config", ConfigMigration.OLD_DIR);
        String rel = ConfigMigration.migratedDllDir(relOld.toString(), relOld, Path.of("config", "phaserr"));
        expect(Path.of("config", "phaserr").toString().equals(rel), "relative old folder gave " + rel, wrong);
        expect(ConfigMigration.migratedDllDir("", oldDir, newDir) == null, "empty setting was rewritten", wrong);
        expect(ConfigMigration.migratedDllDir(root.resolve("sdk").toString(), oldDir, newDir) == null,
            "another folder was rewritten", wrong);
    }

    private static void expect(boolean ok, String what, List<String> wrong) {
        if (!ok) {
            wrong.add(what);
        }
    }

    private static boolean same(Path a, Path b) throws IOException {
        return Files.isRegularFile(b) && Files.mismatch(a, b) == -1;
    }

    private static void delete(Path root) {
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException ignored) {
                    // The temporary folder is left for the OS to clear.
                }
            });
        } catch (IOException ignored) {
            // The temporary folder is left for the OS to clear.
        }
    }
}
