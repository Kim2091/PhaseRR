package dev.kim2091.photondlssrr.install;

import dev.kim2091.photondlssrr.core.RrLog;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * Downloads the pinned NVIDIA files into a folder, one after the other. Each file is streamed into a
 * temporary file in the same folder (a name the mod never loads), its size and SHA-256 are checked, and
 * only then is it moved to its real name. A file that fails the check is deleted, so nothing unchecked is
 * ever left under a name the mod loads. Runs on its own thread; never call it without the player's click.
 */
public final class DlssDownloader {
    /** Progress of a running download, for the screen. */
    public interface Listener {
        void progress(DlssFiles.NvidiaFile file, long done, long total);
    }

    /** A download that did not finish, with a message the player can read. */
    public static final class DownloadException extends IOException {
        public DownloadException(String message) {
            super(message);
        }
    }

    private static final String USER_AGENT = "PhaseRR (Minecraft mod; downloads NVIDIA DLSS from NVIDIA's GitHub)";

    private volatile boolean cancelled;
    private volatile InputStream current;

    /** Stops a running download; the temporary file is deleted. */
    public void cancel() {
        cancelled = true;
        InputStream in = current;
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** Downloads files into dir. Throws with a plain message on the first file that fails. */
    public void download(List<DlssFiles.NvidiaFile> files, Path dir, Listener listener) throws IOException {
        Files.createDirectories(dir);
        HttpClient client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20))
            .proxy(ProxySelector.getDefault())
            .build();
        for (DlssFiles.NvidiaFile f : files) {
            fetch(client, f, dir, listener);
        }
    }

    private void fetch(HttpClient client, DlssFiles.NvidiaFile f, Path dir, Listener listener) throws IOException {
        Path target = dir.resolve(f.fileName());
        Path tmp = dir.resolve(".phaserr-download-" + f.fileName() + ".tmp");
        RrLog.info("Downloading " + f.fileName() + " (" + mb(f.size()) + ") from " + f.url());
        boolean ok = false;
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(f.url()))
                .header("User-Agent", USER_AGENT)
                .timeout(Duration.ofSeconds(60))
                .GET()
                .build();
            HttpResponse<InputStream> resp;
            try {
                resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DownloadException("the download was interrupted");
            } catch (IOException e) {
                throw new DownloadException("could not reach " + URI.create(f.url()).getHost() + " (" + describe(e)
                    + "). Check your internet connection.");
            }
            if (resp.statusCode() != 200) {
                resp.body().close();
                throw new DownloadException(f.fileName() + ": NVIDIA's server answered HTTP " + resp.statusCode()
                    + " for " + f.url());
            }
            MessageDigest sha = sha256();
            long done = 0;
            try (InputStream in = resp.body(); OutputStream out = Files.newOutputStream(tmp)) {
                current = in;
                byte[] buf = new byte[1 << 16];
                int n;
                listener.progress(f, 0, f.size());
                while ((n = in.read(buf)) >= 0) {
                    if (cancelled) {
                        throw new DownloadException("the download was cancelled");
                    }
                    out.write(buf, 0, n);
                    sha.update(buf, 0, n);
                    done += n;
                    if (done > f.size()) {
                        throw new DownloadException(f.fileName() + " is larger than expected (" + f.size()
                            + " bytes); it is not used");
                    }
                    listener.progress(f, done, f.size());
                }
            } catch (DownloadException e) {
                throw e;
            } catch (IOException e) {
                if (cancelled) {
                    throw new DownloadException("the download was cancelled");
                }
                throw new DownloadException(f.fileName() + ": the download broke off after " + mb(done) + " ("
                    + describe(e) + ")");
            } finally {
                current = null;
            }
            if (done != f.size()) {
                throw new DownloadException(f.fileName() + ": got " + done + " bytes, expected " + f.size()
                    + "; it is not used");
            }
            String got = HexFormat.of().formatHex(sha.digest());
            if (!got.equals(f.sha256())) {
                throw new DownloadException(f.fileName() + " failed the SHA-256 check (got " + got + ", expected "
                    + f.sha256() + "); it is not used");
            }
            BundledShim.move(tmp, target);
            ok = true;
            RrLog.info("Saved " + target + " (SHA-256 " + got + " matches)");
        } finally {
            if (!ok) {
                Files.deleteIfExists(tmp);
            }
        }
    }

    private static String describe(IOException e) {
        String m = e.getMessage();
        return e.getClass().getSimpleName() + (m == null || m.isBlank() ? "" : ": " + m);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Bytes as megabytes with one decimal, for the player. */
    public static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1_000_000.0);
    }
}
