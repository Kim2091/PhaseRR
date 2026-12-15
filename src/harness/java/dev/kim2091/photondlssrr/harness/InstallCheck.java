package dev.kim2091.photondlssrr.harness;

import com.sun.net.httpserver.HttpServer;

import dev.kim2091.photondlssrr.install.BundledShim;
import dev.kim2091.photondlssrr.install.DlssDownloader;
import dev.kim2091.photondlssrr.install.DlssFiles;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Checks the one-step install without a game or GPU: the copy of the bundled shim into config/phaserr and
 * the download of NVIDIA's files, against a local HTTP server with placeholder bytes (no NVIDIA material).
 * With --real it also downloads the pinned files for Linux from NVIDIA's GitHub into a temporary folder,
 * checks them and deletes them.
 */
public final class InstallCheck {
    private InstallCheck() {
    }

    public static void main(String[] args) throws Exception {
        boolean real = Arrays.asList(args).contains("--real");
        List<String> wrong = new ArrayList<>();
        Path root = Files.createTempDirectory("phaserr-install");
        try {
            pinned(wrong);
            shim(root.resolve("shim"), wrong);
            download(root.resolve("dl"), wrong);
            if (real) {
                real(root.resolve("real"), wrong);
            }
        } finally {
            delete(root);
        }
        System.out.println("Install check: " + (wrong.isEmpty() ? "ok" + (real ? " (with the real NVIDIA download)" : "")
            : "WRONG: " + String.join("; ", wrong)));
        System.exit(wrong.isEmpty() ? 0 : 1);
    }

    private static void pinned(List<String> wrong) {
        for (List<DlssFiles.NvidiaFile> list : List.of(DlssFiles.WINDOWS, DlssFiles.LINUX)) {
            if (DlssFiles.byRole(list, DlssFiles.Role.RAY_RECONSTRUCTION) == null
                || DlssFiles.byRole(list, DlssFiles.Role.FRAME_GENERATION) == null) {
                wrong.add("a pinned list lacks the RR or the FG file");
            }
            for (DlssFiles.NvidiaFile f : list) {
                if (!f.url().startsWith("https://raw.githubusercontent.com/NVIDIA/DLSS/" + DlssFiles.COMMIT + "/lib/")) {
                    wrong.add(f.fileName() + " is not pinned to NVIDIA/DLSS at " + DlssFiles.COMMIT);
                }
                if (!f.sha256().matches("[0-9a-f]{64}") || f.size() <= 0) {
                    wrong.add(f.fileName() + " has no valid size or SHA-256");
                }
                if (!f.url().endsWith("/" + f.fileName())) {
                    wrong.add(f.fileName() + " is saved under another name than NVIDIA's");
                }
            }
        }
    }

    private static void shim(Path root, List<String> wrong) throws IOException {
        byte[] shim = "placeholder shim v2".getBytes(StandardCharsets.UTF_8);
        byte[] terms = "placeholder terms".getBytes(StandardCharsets.UTF_8);
        BundledShim.Bundle bundle = name -> switch (name) {
            case "librr_shim.so" -> new ByteArrayInputStream(shim);
            case BundledShim.TERMS_NAME -> new ByteArrayInputStream(terms);
            default -> null;
        };
        Path mod = root.resolve("config/phaserr");

        BundledShim.Result r = BundledShim.ensure(bundle, "librr_shim.so", mod, null, true);
        expect(wrong, "fresh copy", r.changed() && Arrays.equals(read(mod.resolve("librr_shim.so")), shim)
            && Arrays.equals(read(mod.resolve(BundledShim.TERMS_NAME)), terms));

        r = BundledShim.ensure(bundle, "librr_shim.so", mod, null, true);
        expect(wrong, "second run changes nothing", !r.changed());

        Files.writeString(mod.resolve("librr_shim.so"), "old shim v1");
        r = BundledShim.ensure(bundle, "librr_shim.so", mod, null, false);
        expect(wrong, "useBundledShim off keeps the own shim", !r.changed()
            && Files.readString(mod.resolve("librr_shim.so")).equals("old shim v1"));

        r = BundledShim.ensure(bundle, "librr_shim.so", mod, null, true);
        expect(wrong, "an older shim is replaced", r.changed() && Arrays.equals(read(mod.resolve("librr_shim.so")), shim));

        Path own = root.resolve("own");
        Files.createDirectories(own);
        Files.writeString(own.resolve("librr_shim.so"), "own build");
        Path mod2 = root.resolve("config2/phaserr");
        r = BundledShim.ensure(bundle, "librr_shim.so", mod2, own, true);
        expect(wrong, "a shim in the player's own DLL folder is respected", !r.changed()
            && !Files.exists(mod2.resolve("librr_shim.so"))
            && Files.readString(own.resolve("librr_shim.so")).equals("own build"));

        Path mod3 = root.resolve("config3/phaserr");
        r = BundledShim.ensure(bundle, "rr_shim.dll", mod3, null, true);
        expect(wrong, "a jar without the shim copies nothing", !r.changed() && !Files.exists(mod3.resolve("rr_shim.dll")));

        try (Stream<Path> s = Files.list(mod)) {
            expect(wrong, "no temporary files are left", s.noneMatch(p -> p.getFileName().toString().startsWith(".phaserr")));
        }
    }

    private static void download(Path root, List<String> wrong) throws Exception {
        byte[] good = new byte[300_000];
        for (int i = 0; i < good.length; i++) {
            good[i] = (byte) (i * 31 + 7);
        }
        byte[] bad = good.clone();
        bad[1000] ^= 1;
        Map<String, byte[]> served = Map.of(
            "/good/libnvidia-ngx-dlssd.so.310.9.16", good,
            "/good/libnvidia-ngx-dlssg.so.310.9.16", Arrays.copyOf(good, 1000),
            "/bad/libnvidia-ngx-dlssd.so.310.9.16", bad,
            "/short/libnvidia-ngx-dlssd.so.310.9.16", Arrays.copyOf(good, 1000));
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            byte[] body = served.get(ex.getRequestURI().getPath());
            if (body == null) {
                ex.sendResponseHeaders(404, -1);
            } else {
                ex.sendResponseHeaders(200, body.length);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(body);
                }
            }
            ex.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            DlssFiles.NvidiaFile rr = DlssFiles.LINUX.get(0);
            DlssFiles.NvidiaFile fg = DlssFiles.LINUX.get(1);
            Path dir = root.resolve("ok");
            List<DlssFiles.NvidiaFile> ok = List.of(
                file(rr, base + "/good/" + rr.fileName(), good),
                file(fg, base + "/good/" + fg.fileName(), Arrays.copyOf(good, 1000)));
            expect(wrong, "both files missing before", DlssFiles.missing(ok, dir).size() == 2);
            long[] last = {-1};
            new DlssDownloader().download(ok, dir, (f, done, total) -> last[0] = done);
            expect(wrong, "download saved and checked", Arrays.equals(read(dir.resolve(rr.fileName())), good)
                && DlssFiles.missing(ok, dir).isEmpty() && last[0] == 1000);
            expect(wrong, "no temporary files after a download", noTemp(dir));

            fails(wrong, "a wrong SHA-256", List.of(file(rr, base + "/bad/" + rr.fileName(), good)), root.resolve("bad"),
                "SHA-256");
            fails(wrong, "a short file", List.of(file(rr, base + "/short/" + rr.fileName(), good)), root.resolve("short"),
                "expected");
            fails(wrong, "HTTP 404", List.of(file(rr, base + "/none/" + rr.fileName(), good)), root.resolve("404"),
                "HTTP 404");
            fails(wrong, "no server", List.of(file(rr, "http://127.0.0.1:1/" + rr.fileName(), good)),
                root.resolve("down"), "could not reach");

            Path other = root.resolve("other");
            Files.createDirectories(other);
            Files.writeString(other.resolve("libnvidia-ngx-dlssd.so.310.9.1"), "x");
            expect(wrong, "another Linux version counts as present", DlssFiles.missing(List.of(rr), other).isEmpty());
        } finally {
            server.stop(0);
        }
    }

    private static void fails(List<String> wrong, String what, List<DlssFiles.NvidiaFile> files, Path dir, String text) {
        try {
            new DlssDownloader().download(files, dir, (f, d, t) -> { });
            wrong.add(what + " was accepted");
        } catch (IOException e) {
            System.out.println("  " + what + " -> " + e.getMessage());
            boolean clean;
            try (Stream<Path> s = Files.list(dir)) {
                clean = s.findAny().isEmpty();
            } catch (IOException io) {
                clean = false;
            }
            expect(wrong, what + " leaves nothing behind and says why", clean && e.getMessage().contains(text));
        }
    }

    private static void real(Path dir, List<String> wrong) {
        try {
            new DlssDownloader().download(DlssFiles.LINUX, dir, (f, d, t) -> { });
            for (DlssFiles.NvidiaFile f : DlssFiles.LINUX) {
                String got = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(Files.readAllBytes(dir.resolve(f.fileName()))));
                expect(wrong, "real " + f.fileName(), got.equals(f.sha256()));
                System.out.println("  real " + f.fileName() + " " + Files.size(dir.resolve(f.fileName())) + " bytes, "
                    + got);
            }
        } catch (Exception e) {
            wrong.add("real download: " + e.getMessage());
        }
    }

    private static DlssFiles.NvidiaFile file(DlssFiles.NvidiaFile like, String url, byte[] content) throws Exception {
        return new DlssFiles.NvidiaFile(like.role(), like.fileName(), like.lookupName(), url, content.length,
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)));
    }

    private static boolean noTemp(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.noneMatch(p -> p.getFileName().toString().startsWith(".phaserr"));
        }
    }

    private static byte[] read(Path p) throws IOException {
        return Files.isRegularFile(p) ? Files.readAllBytes(p) : null;
    }

    private static void expect(List<String> wrong, String what, boolean ok) {
        System.out.println("  " + (ok ? "ok    " : "WRONG ") + what);
        if (!ok) {
            wrong.add(what);
        }
    }

    private static void delete(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
