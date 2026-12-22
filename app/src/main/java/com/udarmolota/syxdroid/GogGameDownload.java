package com.udarmolota.syxdroid;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.Nullable;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * Songs of Syx from the player's GOG account into Download/SyxDroid, as a ZIP an instance is made
 * from (like the Steam download). GOG sells it with a Linux build (product 2000476666, checked
 * 2026-12-22), and the Linux installer is a Makeself shell archive with the game appended as a ZIP
 * under data/noarch/game/ (PriDroid's GogInstallerExtractor): only SongsOfSyx.jar and base/ are taken.
 *
 * <p>The installer lands in the app's cache, resumable (GogDownloader), and is deleted once the ZIP
 * is written. A version already downloaded ("SongsOfSyx_gog_&lt;version&gt;.zip" in Download/SyxDroid)
 * is not downloaded again. Process-wide, like the other downloads: leaving the screen does not stop
 * it, and the keep-alive notification holds the process meanwhile.
 */
public final class GogGameDownload {
    private static final String TAG = "SyxDroid/GOG";
    /** Songs of Syx on GOG. */
    public static final long PRODUCT_ID = 2000476666L;
    private static final String GAME_JAR = "SongsOfSyx.jar";
    private static final String BASE_DIR = "base";
    private static final String GAME_MARKER = "/game/";

    private static final GogGameDownload INSTANCE = new GogGameDownload();
    public static GogGameDownload get() { return INSTANCE; }
    private GogGameDownload() {}

    /** The screen, while it is open. Main thread. */
    public interface Listener {
        void onGogStatus(String line, int percent, boolean running);
        /** The finished (or already downloaded) game ZIP. */
        default void onGogZip(Uri zip, String name) {}
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Listener listener;
    private volatile boolean running;
    private volatile String status = "";
    private volatile int percent = -1;
    private volatile GogDownloader downloader;

    public boolean isRunning() { return running; }

    public void setListener(@Nullable Listener l) {
        listener = l;
        if (l != null) l.onGogStatus(status, percent, running);
    }

    public void clearListener(Listener l) { if (listener == l) listener = null; }

    public void cancel() {
        GogDownloader d = downloader;
        if (d != null) d.cancel();
    }

    public synchronized void start(Context context) {
        if (running) return;
        running = true;
        Context app = context.getApplicationContext();
        GogLibrary.app = app;
        try {
            DownloadKeepAliveService.start(app, app.getString(R.string.gog_notification));
        } catch (RuntimeException e) {
            Log.w(TAG, "no foreground service; downloading anyway", e);
        }
        new Thread(() -> run(app), "syx-gog").start();
    }

    private void run(Context app) {
        try {
            post(app.getString(R.string.gog_reading_library), -1);
            GogLibrary.Product p = GogLibrary.details(PRODUCT_ID);
            List<GogLibrary.File> installers = p == null ? new ArrayList<>() : oneLanguage(p.linuxInstallers());
            if (installers.isEmpty()) {
                finish(app, app.getString(R.string.gog_not_owned), null, null);
                return;
            }
            GogLibrary.File f = installers.get(0);
            String version = f.version == null || f.version.trim().isEmpty() ? "unknown"
                    : f.version.trim().replaceAll("[^A-Za-z0-9._-]+", "_");
            String zipName = "SongsOfSyx_gog_" + version + ".zip";
            Uri have = DownloadsZip.find(app, "_gog_" + version + ".zip");
            if (have != null) {
                String name = DownloadsZip.displayName(app, have);
                finish(app, app.getString(R.string.steam_already_downloaded, DownloadsZip.FOLDER + "/" + name), have, name);
                return;
            }

            File cache = new File(app.getCacheDir(), "gog");
            GogDownloader d = new GogDownloader();
            downloader = d;
            post(app.getString(R.string.gog_downloading_installer, f.name, f.size), 0);
            File sh = d.download(f, cache, new GogDownloader.Listener() {
                @Override public void onProgress(long done, long total, int pct) {
                    post(app.getString(R.string.gog_downloading_installer, f.name, f.size), pct);
                    DownloadKeepAliveService.update(app, app.getString(R.string.gog_notification), pct);
                }
                @Override public void onLog(String message) { Log.i(TAG, message); }
            });

            post(app.getString(R.string.gog_unpacking), -1);
            File work = new File(cache, "game");
            deleteTree(work);
            extractGame(sh, work);
            if (!new File(work, GAME_JAR).isFile()) throw new IOException("no " + GAME_JAR + " in the GOG installer");

            post(app.getString(R.string.steam_packing), 0);
            Uri zip = DownloadsZip.write(app, zipName, work, new String[]{GAME_JAR, BASE_DIR},
                    (done, total) -> post(app.getString(R.string.steam_packing), total > 0 ? (int) (done * 100 / total) : -1));
            String name = DownloadsZip.displayName(app, zip);
            long size = DownloadsZip.size(app, zip);
            deleteTree(work);
            //noinspection ResultOfMethodCallIgnored
            sh.delete();
            finish(app, app.getString(R.string.steam_done, DownloadsZip.FOLDER + "/" + name, size >> 20), zip, name);
        } catch (Throwable t) {
            Log.e(TAG, "GOG download failed", t);
            finish(app, app.getString(R.string.gog_failed, String.valueOf(t.getMessage())), null, null);
        }
    }

    /** data/noarch/game/SongsOfSyx.jar and data/noarch/game/base/ out of the installer. */
    private static void extractGame(File installer, File out) throws IOException {
        String canonBase = out.getCanonicalPath() + File.separator;
        try (ZipFile zf = new ZipFile(installer)) {   // reads past the shell header to the ZIP
            String prefix = null;
            for (Enumeration<ZipArchiveEntry> en = zf.getEntries(); en.hasMoreElements(); ) {
                String n = en.nextElement().getName();
                int i = n.indexOf(GAME_MARKER);
                if (i >= 0) { prefix = n.substring(0, i + GAME_MARKER.length()); break; }
            }
            if (prefix == null) throw new IOException("no game files in the GOG installer");
            byte[] buf = new byte[1 << 16];
            for (Enumeration<ZipArchiveEntry> en = zf.getEntries(); en.hasMoreElements(); ) {
                ZipArchiveEntry e = en.nextElement();
                if (!e.getName().startsWith(prefix)) continue;
                String rel = e.getName().substring(prefix.length());
                if (!(rel.equals(GAME_JAR) || rel.startsWith(BASE_DIR + "/"))) continue;
                File f = new File(out, rel);
                if (!(f.getCanonicalPath() + (e.isDirectory() ? File.separator : "")).startsWith(canonBase))
                    throw new IOException("path outside the game folder: " + e.getName());
                if (e.isDirectory()) { f.mkdirs(); continue; }
                File parent = f.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("cannot create " + parent);
                try (InputStream is = zf.getInputStream(e); OutputStream os = new FileOutputStream(f)) {
                    int n;
                    while ((n = is.read(buf)) != -1) os.write(buf, 0, n);
                }
            }
        }
    }

    /** GOG lists an installer once per language: English, else the first. */
    private static List<GogLibrary.File> oneLanguage(List<GogLibrary.File> installers) {
        String want = null;
        for (GogLibrary.File f : installers)
            if ("English".equalsIgnoreCase(f.language)) { want = f.language; break; }
        if (want == null && !installers.isEmpty()) want = installers.get(0).language;
        List<GogLibrary.File> out = new ArrayList<>();
        for (GogLibrary.File f : installers) if (want == null || want.equals(f.language)) out.add(f);
        return out;
    }

    private void post(String line, int pct) {
        status = line;
        percent = pct;
        main.post(() -> {
            Listener l = listener;
            if (l != null) l.onGogStatus(line, pct, true);
        });
    }

    private void finish(Context app, String line, @Nullable Uri zip, @Nullable String name) {
        running = false;
        downloader = null;
        status = line;
        percent = -1;
        try { DownloadKeepAliveService.stop(app); } catch (Throwable ignored) {}
        main.post(() -> {
            Listener l = listener;
            if (l != null) {
                l.onGogStatus(line, -1, false);
                if (zip != null) l.onGogZip(zip, name);
            }
        });
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
