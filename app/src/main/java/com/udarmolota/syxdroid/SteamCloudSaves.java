package com.udarmolota.syxdroid;

import android.util.Log;

import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.handlers.steamcloud.AppFileChangeList;
import in.dragonbra.javasteam.steam.handlers.steamcloud.AppFileInfo;
import in.dragonbra.javasteam.steam.handlers.steamcloud.FileDownloadInfo;
import in.dragonbra.javasteam.steam.handlers.steamcloud.FileUploadInfo;
import in.dragonbra.javasteam.steam.handlers.steamcloud.HttpHeaders;
import in.dragonbra.javasteam.steam.handlers.steamcloud.SteamCloud;
import in.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Steam Cloud saves for Songs of Syx: move saves between an instance and the copy Steam keeps in
 * sync with a PC. Ported from RimDroid's SteamCloudSpike (2026-12-21), with our Steam sign-in
 * ({@link SteamLogin}, remembered or not).
 *
 * <p>Songs of Syx's cloud (app info "ufs", read 2026-12-21) is the whole folder songsofsyx/saves/
 * with its subfolders (root gameinstall; on Linux ~/.local/share/songsofsyx/saves/, which is
 * exactly an instance's .local/share/songsofsyx/saves). So files are named by their path inside
 * that folder ("saves/AutoSave-….save", "profile/Titles2.txt"), and a cloud path is the part up to
 * and including "songsofsyx/saves/" plus that name.
 *
 * <p>Pull: every cloud file that differs from the instance's copy (SHA-1) is downloaded into a
 * scratch folder, then the session ends; placing them, and asking about the ones that exist here
 * already, happens afterwards, offline. Push: the instance's files the cloud does not hold as they
 * are go up in one batch; ones that would replace a cloud copy are asked about once; files this
 * instance synced before and has since deleted are deleted in the cloud too (CloudSyncState).
 * Each cloud file is a ZIP with a single entry, both ways; a SHA-1 mismatch is never written.
 *
 * <p>Blocking: run on a background thread.
 */
public class SteamCloudSaves implements Runnable {

    private static final String TAG = "SyxDroid/SteamCloud";
    private static final int APP_ID = SteamGameDownloader.SOS_APP_ID;
    private static final int MAX_AUTH_ATTEMPTS = 3;
    /** Where the saves folder starts in a cloud path. */
    private static final String MARKER = "songsofsyx/saves/";
    /** The cloud path of the saves folder when the cloud holds nothing yet to learn it from. */
    private static final String DEFAULT_BASE = "%GameInstall%songsofsyx/saves/";

    /** One cloud file, in plain terms for the screen. */
    public static final class CloudFile {
        public final String name;          // path inside the saves folder
        public final long timestampMs;     // when the cloud copy was written
        CloudFile(String name, long timestampMs) {
            this.name = name;
            this.timestampMs = timestampMs;
        }
    }

    /** The answer when sending would replace files the cloud already holds. */
    public static final int PUSH_CANCEL = 0, PUSH_REPLACE = 1, PUSH_ONLY_NEW = 2;

    public interface Listener {
        CompletableFuture<String> requestSteamGuardCode(boolean previousWrong, String email);
        void onProgress(String message);
        /** Exactly once; ok is false when nothing could be done. */
        void onDone(String message, boolean ok);
        /** Sending would replace these cloud files (the PC loads ours next). Worker thread. */
        default CompletableFuture<Integer> resolvePushConflicts(List<CloudFile> clashes) {
            return CompletableFuture.completedFuture(PUSH_CANCEL);
        }
    }

    private final SteamLogin login;
    private final boolean upload;
    private final File savesDir;        // the instance's .local/share/songsofsyx/saves
    private final File pullDir;         // pull: scratch folder, never the saves folder itself
    private final File instanceHome;    // push: where the sync record lives
    private final Listener listener;

    private SteamClient steamClient;
    private CallbackManager manager;
    private SteamUser steamUser;

    private volatile boolean running;
    private volatile boolean cancelled;
    private volatile boolean doneEmitted;
    private volatile boolean workStarted;
    private volatile boolean workCompleted;
    private int authAttempts;

    private SteamCloudSaves(SteamLogin login, boolean upload, File savesDir, File pullDir,
                            File instanceHome, Listener listener) {
        this.login = login;
        this.upload = upload;
        this.savesDir = savesDir;
        this.pullDir = pullDir;
        this.instanceHome = instanceHome;
        this.listener = listener;
    }

    /** Download what differs into {@code tempDir}, then hang up; the screen places the files. */
    public static SteamCloudSaves forPull(SteamLogin login, File savesDir, File tempDir, Listener l) {
        return new SteamCloudSaves(login, false, savesDir, tempDir, null, l);
    }

    /** Send the instance's saves up: new ones silently, replacements asked about once. */
    public static SteamCloudSaves forPush(SteamLogin login, File savesDir, File instanceHome, Listener l) {
        return new SteamCloudSaves(login, true, savesDir, null, instanceHome, l);
    }

    private void progress(String m) {
        Log.i(TAG, m);
        listener.onProgress(m);
    }

    private void done(String m, boolean ok) {
        if (doneEmitted) return;
        doneEmitted = true;
        Log.i(TAG, "DONE: " + m);
        listener.onDone(m, ok);
    }

    public void cancel() {
        cancelled = true;
        running = false;
        workCompleted = true;   // no reconnect
        try { if (steamClient != null) steamClient.disconnect(); } catch (Throwable ignored) {}
        done("Cancelled.", false);
    }

    @Override
    public void run() {
        try {
            steamClient = new SteamClient();
            manager = new CallbackManager(steamClient);
            steamUser = steamClient.getHandler(SteamUser.class);
            manager.subscribe(ConnectedCallback.class, this::onConnected);
            manager.subscribe(DisconnectedCallback.class, this::onDisconnected);
            manager.subscribe(LoggedOnCallback.class, this::onLoggedOn);
            running = true;
            progress("Connecting to Steam…");
            steamClient.connect();
            while (running) manager.runWaitCallbacks(1000L);
            if (!doneEmitted) done("Stopped before finishing — please try again.", false);
        } catch (Throwable t) {
            Log.e(TAG, "cloud saves crashed", t);
            done("error: " + t, false);
        } finally {
            // Never leave an orphaned SteamClient behind: its network thread dies uncaught on a later
            // network change and takes the whole app with it (the downloader's lesson).
            try { if (steamClient != null) steamClient.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private void onConnected(ConnectedCallback cb) {
        try {
            if (!login.hasToken()) authAttempts++;
            progress(login.hasToken() ? "Connected. Logging in as '" + login.accountName() + "'…"
                    : "Connected. Signing in as '" + login.accountName() + "'…");
            LogOnDetails lod = login.logOnDetails(steamClient, new SteamLogin.Prompt() {
                @Override
                public CompletableFuture<String> requestSteamGuardCode(boolean wrong, String email) {
                    return listener.requestSteamGuardCode(wrong, email);
                }
                @Override
                public void onApprove() {
                    progress("Approve the sign-in in your Steam Mobile app…");
                }
            }, 151);   // apart from the downloader's 149 and the play time's 153
            if (!running) return;
            steamUser.logOn(lod);
        } catch (Throwable t) {
            Log.e(TAG, "Auth failed", t);
            boolean connectionDropped = (t instanceof java.util.concurrent.CancellationException)
                    || (t.getCause() instanceof java.util.concurrent.CancellationException);
            if (connectionDropped && !cancelled && authAttempts < MAX_AUTH_ATTEMPTS) {
                progress("Sign-in interrupted by a connection drop — reconnecting, approve again (attempt "
                        + authAttempts + "/" + MAX_AUTH_ATTEMPTS + ")…");
            } else {
                done("Steam sign-in failed: " + SteamLogin.authError(t), false);
                running = false;
            }
        }
    }

    private void onDisconnected(DisconnectedCallback cb) {
        Log.i(TAG, "Disconnected (userInitiated=" + cb.isUserInitiated() + ")");
        if (cb.isUserInitiated() || workCompleted
                || (!login.hasToken() && authAttempts >= MAX_AUTH_ATTEMPTS)) {
            running = false;
            if (!workCompleted && !cb.isUserInitiated()) done("Connection to Steam lost.", false);
            return;
        }
        progress("Connection lost — reconnecting…");
        workStarted = false;
        try { Thread.sleep(2000L); } catch (InterruptedException ignored) {}
        if (!running) return;
        steamClient.connect();
    }

    private void onLoggedOn(LoggedOnCallback cb) {
        if (cb.getResult() != EResult.OK) {
            done(login.logonRejected(cb.getResult()), false);
            running = false;
            return;
        }
        String saved = login.logonSucceeded();   // "Remember": saved, or why not
        if (saved != null) progress(saved);
        // Exactly once: onLoggedOn fires again on every reconnect, and two runs at once would write
        // the same files twice (RimDroid).
        synchronized (this) {
            if (workStarted || workCompleted) return;
            workStarted = true;
        }
        new Thread(this::work, "syx-cloud").start();
    }

    /** A cloud file with its full path and its name inside the saves folder. */
    private static final class Entry {
        final AppFileInfo info;
        final String path, name;
        Entry(AppFileInfo info, String path, String name) {
            this.info = info;
            this.path = path;
            this.name = name;
        }
    }

    private void work() {
        try {
            progress("Logged on. Reading the cloud file list…");
            SteamCloud cloud = steamClient.getHandler(SteamCloud.class);
            AppFileChangeList list = cloud.getAppFileListChange(APP_ID, 0L, ioScope()).get(60, TimeUnit.SECONDS);
            List<String> prefixes = list.getPathPrefixes();
            Map<String, Entry> inCloud = new HashMap<>();
            String base = null;
            int foreign = 0;
            for (AppFileInfo f : list.getFiles()) {
                int pi = f.getPathPrefixIndex();
                String full = ((pi >= 0 && pi < prefixes.size()) ? prefixes.get(pi) : "") + f.getFilename();
                int at = full.toLowerCase(Locale.ROOT).indexOf(MARKER);
                String name = at < 0 ? null : safeName(full.substring(at + MARKER.length()));
                if (name == null) { foreign++; Log.i(TAG, "not a save, left alone: " + full); continue; }
                if (base == null) base = full.substring(0, at + MARKER.length());
                inCloud.put(name, new Entry(f, full, name));
            }
            progress("The cloud holds " + inCloud.size() + " file(s)" + (foreign > 0 ? " (+" + foreign + " other)" : "")
                    + (base != null ? " under " + base : "") + ".");
            if (upload) {
                uploadAll(cloud, base != null ? base : DEFAULT_BASE, inCloud);
            } else {
                pullAll(cloud, inCloud);
            }
        } catch (Throwable t) {
            Log.e(TAG, "cloud transfer failed", t);
            done("Steam Cloud failed: " + t, false);
        } finally {
            workCompleted = true;
            running = false;
        }
    }

    private void pullAll(SteamCloud cloud, Map<String, Entry> inCloud) {
        if (inCloud.isEmpty()) {
            done("Nothing in the cloud for Songs of Syx.", true);
            return;
        }
        deleteTree(pullDir);
        if (!pullDir.mkdirs()) {
            done("Cannot create the temporary folder: " + pullDir, false);
            return;
        }
        int ok = 0, failed = 0, same = 0;
        for (Entry e : inCloud.values()) {
            if (!running) break;
            // Identical here already? The list carries the cloud's SHA-1: no download, and no question
            // later about a file that is the same on both sides.
            if (sameContent(new File(savesDir, e.name), e.info.getShaFile())) { same++; continue; }
            byte[] raw = fetchAndDecode(cloud, e.path, e.info.getRawFileSize(), e.info.getShaFile());
            if (raw == null) { failed++; continue; }
            File dest = new File(pullDir, e.name);
            File parent = dest.getParentFile();
            try {
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new java.io.IOException("cannot create " + parent);
                try (java.io.FileOutputStream os = new java.io.FileOutputStream(dest)) { os.write(raw); }
                // The cloud's own date, so placing can say which copy is newer without asking Steam.
                if (e.info.getTimestamp() != null) dest.setLastModified(e.info.getTimestamp().getTime());
                ok++;
                progress("Downloaded: " + e.name);
            } catch (Throwable t) {
                Log.w(TAG, "write failed for " + dest + ": " + t);
                failed++;
            }
        }
        done("Downloaded " + ok + " file(s)" + (same > 0 ? ", " + same + " already the same here" : "")
                + (failed > 0 ? ", " + failed + " failed" : "") + ". Disconnected from Steam.", failed == 0);
    }

    private void uploadAll(SteamCloud cloud, String base, Map<String, Entry> inCloud) {
        CloudSyncState state = CloudSyncState.load(instanceHome);
        List<String> local = new ArrayList<>();
        listTree(savesDir, "", local);
        List<String> picked = new ArrayList<>();
        int unchanged = 0;
        for (String name : local) {
            Entry e = inCloud.get(name);
            // The same bytes up there already: sending again moves the cloud date and asks about
            // replacing a file with itself (right after a pull, say).
            if (e != null && sameContent(new File(savesDir, name), e.info.getShaFile())) { unchanged++; continue; }
            picked.add(name);
        }
        // Deletions travel too, but ONLY for names this instance synced before: a cloud file we never
        // had belongs to the PC or to another instance, and "not here" does not mean "deleted".
        Set<String> localNames = new HashSet<>(local);
        List<String> toDelete = new ArrayList<>();
        for (String known : state.knownNames()) {
            Entry e = inCloud.get(known);
            if (!localNames.contains(known) && e != null) toDelete.add(e.path);
        }
        if (picked.isEmpty() && toDelete.isEmpty()) {
            done(unchanged > 0 ? "Nothing to send: all " + unchanged + " file(s) already match the cloud."
                    : "Nothing to send: there are no saves in " + savesDir, true);
            return;
        }
        if (unchanged > 0) progress(unchanged + " file(s) already match the cloud, skipping those.");
        if (!toDelete.isEmpty()) progress("Removing " + toDelete.size() + " file(s) from the cloud (deleted here since the last sync).");

        // Names the cloud holds would replace what the PC loads next: ask once. New names need no question.
        List<CloudFile> clashes = new ArrayList<>();
        for (String name : picked) {
            Entry e = inCloud.get(name);
            if (e != null) clashes.add(new CloudFile(name, e.info.getTimestamp() == null ? 0L : e.info.getTimestamp().getTime()));
        }
        if (!clashes.isEmpty()) {
            int answer;
            try {
                answer = listener.resolvePushConflicts(clashes).get(10, TimeUnit.MINUTES);
            } catch (Throwable t) {
                answer = PUSH_CANCEL;
            }
            if (answer == PUSH_CANCEL) {
                done("Cancelled: nothing was sent.", false);
                return;
            }
            if (answer == PUSH_ONLY_NEW) {
                List<String> onlyNew = new ArrayList<>();
                for (String name : picked) if (!inCloud.containsKey(name)) onlyNew.add(name);
                picked = onlyNew;
                if (picked.isEmpty() && toDelete.isEmpty()) {
                    done("Nothing new to send: every save is in the cloud already.", true);
                    return;
                }
            }
        }

        long batchId = 0;
        int ok = 0, failed = 0;
        try {
            List<String> paths = new ArrayList<>();
            for (String name : picked) paths.add(base + name);
            progress("Opening an upload batch for " + picked.size() + " file(s)…");
            batchId = cloud.beginAppUploadBatch(APP_ID, "SyxDroid", paths, toDelete,
                            steamClient.getSteamID().convertToUInt64(),   // clientId: the SteamID works as one
                            0L,                                           // appBuildId: not tracked
                            ioScope())
                    .get(60, TimeUnit.SECONDS).getBatchID();
            for (String name : picked) {
                if (!running) break;
                File f = new File(savesDir, name);
                try {
                    byte[] raw = readFile(f);
                    byte[] zip = zipSingleEntry(raw);
                    byte[] sha = java.security.MessageDigest.getInstance("SHA-1").digest(raw);
                    String path = base + name;
                    progress((inCloud.containsKey(name) ? "Replacing " : "Creating ") + name + "…");
                    // Mobile transfers drop mid-flight; the block URLs are one-shot, so each attempt
                    // asks for a fresh set. Commit only once every block is through.
                    boolean sent = false;
                    for (int attempt = 1; attempt <= 4 && !sent && running; attempt++) {
                        if (attempt > 1) {
                            progress("Retrying " + name + " (" + attempt + "/4)…");
                            try { Thread.sleep(1500L); } catch (InterruptedException ignored) {}
                        }
                        FileUploadInfo up = cloud.beginFileUpload(APP_ID, zip.length, raw.length, sha,
                                        new java.util.Date(f.lastModified()), path,
                                        -1,                                   // platformsToSync: all
                                        steamClient.getCellID() == null ? 0 : steamClient.getCellID(),
                                        false, false, null, batchId, ioScope())
                                .get(60, TimeUnit.SECONDS);
                        sent = putBlocks(up, zip);
                    }
                    boolean committed = cloud.commitFileUpload(sent, APP_ID, sha, path, ioScope()).get(60, TimeUnit.SECONDS);
                    if (sent && committed) {
                        ok++;
                        state.remember(name, hex(sha));   // both sides hold this exact content now
                        progress("Sent: " + name);
                    } else {
                        failed++;
                        progress("FAILED " + name + " (sent=" + sent + ", committed=" + committed + ")");
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "upload failed for " + f, t);
                    progress("FAILED " + name + ": " + t);
                    failed++;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "upload batch failed", t);
            progress("Upload batch error: " + t);
            failed = picked.size() - ok;
        } finally {
            if (batchId != 0) {
                try { cloud.completeAppUploadBatch(APP_ID, batchId, EResult.OK, ioScope()).get(60, TimeUnit.SECONDS); }
                catch (Throwable t) { Log.w(TAG, "completeAppUploadBatch: " + t); }
                for (String p : toDelete) {
                    int at = p.toLowerCase(Locale.ROOT).indexOf(MARKER);
                    if (at >= 0) state.forget(p.substring(at + MARKER.length()));
                }
            }
            state.save();
            done("Sent " + ok + " file(s)" + (toDelete.isEmpty() ? "" : ", removed " + toDelete.size() + " from the cloud")
                    + (failed > 0 ? ", " + failed + " failed" : "") + "."
                    + (ok > 0 ? " Your PC picks them up the next time Steam syncs Songs of Syx." : ""), failed == 0);
        }
    }

    /** PUT every block Steam asked for; false on the first one that does not take. */
    private boolean putBlocks(FileUploadInfo up, byte[] payload) {
        List<in.dragonbra.javasteam.steam.handlers.steamcloud.FileUploadBlockDetails> blocks = up.getBlockRequests();
        if (blocks == null || blocks.isEmpty()) {
            Log.w(TAG, "no upload blocks returned");
            return false;
        }
        for (int i = 0; i < blocks.size(); i++) {
            in.dragonbra.javasteam.steam.handlers.steamcloud.FileUploadBlockDetails b = blocks.get(i);
            String url = (b.getUseHttps() ? "https://" : "http://") + b.getUrlHost() + b.getUrlPath();
            byte[] body = (b.getExplicitBodyData() != null && b.getExplicitBodyData().length > 0)
                    ? b.getExplicitBodyData()
                    : java.util.Arrays.copyOfRange(payload, (int) b.getBlockOffset(),
                            Math.min(payload.length, (int) b.getBlockOffset() + b.getBlockLength()));
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                c.setRequestMethod(httpMethodName(b.getHttpMethod()));
                c.setDoOutput(true);
                c.setConnectTimeout(30000);
                c.setReadTimeout(120000);
                c.setFixedLengthStreamingMode(body.length);
                if (b.getRequestHeaders() != null)
                    for (HttpHeaders h : b.getRequestHeaders()) c.setRequestProperty(h.getName(), h.getValue());
                try (java.io.OutputStream os = c.getOutputStream()) { os.write(body); }
                int code = c.getResponseCode();
                c.disconnect();
                if (code / 100 != 2) return false;
            } catch (Throwable t) {
                Log.e(TAG, "block " + (i + 1) + " failed", t);
                return false;
            }
        }
        return true;
    }

    /** EHTTPMethod (SteamKit order) to the verb HttpURLConnection needs. */
    private static String httpMethodName(int m) {
        switch (m) {
            case 1: return "GET";
            case 2: return "HEAD";
            case 3: return "POST";
            case 5: return "DELETE";
            case 6: return "OPTIONS";
            default: return "PUT";
        }
    }

    /**
     * One cloud file, unwrapped (Steam keeps each in a ZIP with one entry) and checked against the
     * cloud's SHA-1; null on any failure. A fresh download URL each try: the signed URL is short-lived,
     * and mobile networks drop mid-transfer.
     */
    private byte[] fetchAndDecode(SteamCloud cloud, String cloudPath, int rawFileSize, byte[] expectSha) {
        try {
            byte[] wire = null;
            FileDownloadInfo info = null;
            for (int attempt = 1; attempt <= 4 && wire == null; attempt++) {
                try {
                    info = cloud.clientFileDownload(APP_ID, cloudPath,
                            in.dragonbra.javasteam.enums.ESteamRealm.SteamGlobal, false, ioScope())
                            .get(60, TimeUnit.SECONDS);
                    String url = (info.getUseHttps() ? "https://" : "http://") + info.getUrlHost() + info.getUrlPath();
                    java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                    conn.setConnectTimeout(30000);
                    conn.setReadTimeout(60000);
                    if (info.getRequestHeaders() != null)
                        for (HttpHeaders h : info.getRequestHeaders()) conn.setRequestProperty(h.getName(), h.getValue());
                    if (conn.getResponseCode() != 200) {
                        Log.w(TAG, "attempt " + attempt + ": HTTP " + conn.getResponseCode());
                        conn.disconnect();
                        Thread.sleep(1500L);
                        continue;
                    }
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(Math.max(1024, info.getFileSize()));
                    try (java.io.InputStream in = conn.getInputStream()) {
                        byte[] buf = new byte[1 << 16];
                        int n;
                        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
                    } finally {
                        conn.disconnect();
                    }
                    byte[] got = bos.toByteArray();
                    if (info.getFileSize() > 0 && got.length < info.getFileSize()) {   // cut off: try again
                        Thread.sleep(1500L);
                        continue;
                    }
                    wire = got;
                } catch (Throwable t) {
                    Log.w(TAG, "attempt " + attempt + " failed: " + t);
                    if (attempt < 4) { try { Thread.sleep(1500L); } catch (InterruptedException ignored) {} }
                }
            }
            if (wire == null) {
                progress("FAILED " + cloudPath + ": network aborts after 4 attempts.");
                return null;
            }
            if (info.getEncrypted()) {
                progress("FAILED " + cloudPath + ": encrypted, skipping.");
                return null;
            }
            byte[] raw = null;
            boolean isZip = wire.length >= 4 && wire[0] == 0x50 && wire[1] == 0x4b && wire[2] == 0x03 && wire[3] == 0x04;
            if (wire.length == rawFileSize && !isZip) {
                raw = wire;
            } else if (isZip) {
                try (java.util.zip.ZipInputStream zin = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(wire))) {
                    if (zin.getNextEntry() != null) {
                        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(Math.max(1024, rawFileSize));
                        byte[] buf = new byte[1 << 16];
                        int m;
                        while ((m = zin.read(buf)) != -1) out.write(buf, 0, m);
                        raw = out.toByteArray();
                    }
                }
            } else if (wire.length == rawFileSize) {
                raw = wire;
            }
            if (raw == null) {
                progress("FAILED " + cloudPath + ": cannot be unpacked.");
                return null;
            }
            // A SHA-1 mismatch is corruption: never written into an instance.
            String expect = expectSha == null ? null : hex(expectSha);
            if (expect != null && !expect.equalsIgnoreCase(hex(java.security.MessageDigest.getInstance("SHA-1").digest(raw)))) {
                progress("FAILED " + cloudPath + ": SHA-1 mismatch.");
                return null;
            }
            return raw;
        } catch (Throwable t) {
            Log.e(TAG, "fetch failed for " + cloudPath, t);
            progress("FAILED " + cloudPath + ": " + t);
            return null;
        }
    }

    /** A cloud name made safe to use as a path under the saves folder, or null. */
    private static String safeName(String name) {
        String n = name.replace('\\', '/');
        while (n.startsWith("/")) n = n.substring(1);
        if (n.isEmpty() || n.endsWith("/") || n.equals("..") || n.startsWith("../") || n.contains("/../")) return null;
        return n;
    }

    /** Every file under dir, as paths relative to the saves folder. */
    private static void listTree(File dir, String prefix, List<String> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) listTree(k, prefix + k.getName() + "/", out);
            else if (k.isFile()) out.add(prefix + k.getName());
        }
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /** Byte-for-byte what the cloud holds? Unreadable or no hash: treated as different. */
    private static boolean sameContent(File local, byte[] cloudSha1) {
        if (local == null || !local.isFile() || cloudSha1 == null || cloudSha1.length == 0) return false;
        String sha = sha1Hex(local);
        return sha != null && sha.equalsIgnoreCase(hex(cloudSha1));
    }

    /** SHA-1 of a file as hex, or null when it cannot be read. */
    public static String sha1Hex(File f) {
        if (f == null || !f.isFile()) return null;
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
            return hex(md.digest());
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] zipSingleEntry(byte[] raw) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(raw.length / 8 + 1024);
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(bos)) {
            zos.setLevel(9);
            zos.putNextEntry(new java.util.zip.ZipEntry("z"));
            zos.write(raw);
            zos.closeEntry();
        }
        return bos.toByteArray();
    }

    private static byte[] readFile(File f) throws java.io.IOException {
        byte[] out = new byte[(int) f.length()];
        try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(f))) {
            in.readFully(out);
        }
        return out;
    }

    private static kotlinx.coroutines.CoroutineScope ioScope() {
        return kotlinx.coroutines.CoroutineScopeKt.CoroutineScope(kotlinx.coroutines.Dispatchers.getIO());
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }
}
