package com.udarmolota.syxdroid;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;

import com.udarmolota.syxdroid.game.GameInstance;

import java.io.File;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import in.dragonbra.javasteam.depotdownloader.DepotDownloader;
import in.dragonbra.javasteam.depotdownloader.IDownloadListener;
import in.dragonbra.javasteam.depotdownloader.data.AppItem;
import in.dragonbra.javasteam.depotdownloader.data.DownloadItem;
import in.dragonbra.javasteam.depotdownloader.data.UgcItem;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.handlers.steamapps.License;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.LicenseListCallback;
import in.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;

/**
 * Downloads the player's own Songs of Syx from Steam to a zip in Download/SyxDroid, on the phone,
 * with no PC; instances are then made from that zip like from any other ("+").
 * A trimmed port of RimDroid's SteamDownloadSpike (JavaSteam + its DepotDownloader).
 *
 * <p>Sign-in ({@link SteamLogin}): a remembered sign-in logs on straight away; otherwise the player's
 * login and password, approved in the Steam Mobile app (a push) or with a Steam Guard code, which
 * {@link Listener} asks the player for. The password is used for that one sign-in and never kept;
 * with "Remember" the token Steam gives is saved encrypted (SteamSessionStore). A dropped
 * connection reconnects with the token, without a second approval.
 *
 * <p>Download: the Linux depot of app 1162750 on the public branch, newest build. The jar and the
 * data are the same on every platform; Linux is the depot SyxDroid was developed against. The
 * depot also carries a desktop JRE (~150 MB) that this DepotDownloader version cannot skip, so it
 * is downloaded too but left out of the zip: only SongsOfSyx.jar and base/ go in.
 * The work folder sits in the app's own storage and is kept between attempts, so a download that
 * stops resumes where it was instead of starting again; it is deleted once the zip is written.
 */
public class SteamGameDownloader implements Runnable, IDownloadListener {

    private static final String TAG = "SyxDroid/SteamDL";

    public static final int SOS_APP_ID = 1162750;
    /** Songs of Syx's Linux depot (the one with the native Linux launcher; the jar is shared). */
    public static final int SOS_LINUX_DEPOT = 1162755;
    private static final String BRANCH = "public";

    /**
     * "Latest version tested with SyxDroid" (as in Zomdroid): the Linux manifest known to work, read
     * at download time from this repository so a newly tested build reaches every launcher without a
     * release; the built-in one when GitHub cannot be reached. A new game version can change what
     * SyxDroid adapts (0.71.95 changed the GPU probe and crashed at start, 2026-12-20).
     */
    private static final String KNOWN_GOOD_URL =
            "https://raw.githubusercontent.com/udarmolota/syxdroid/main/downloads/known_good.json";
    /**
     * 0.71.96 on the public branch: Linux depot manifest from 2026-12-21 (SteamDB), tested on the
     * phone the same day. Before it 0.71.44, manifest 5390719181865005537 (2026-07-01).
     */
    private static final long KNOWN_GOOD_MANIFEST = 7074820973281092284L;
    private static final String KNOWN_GOOD_VERSION = "0.71.96";

    private static final int MAX_DOWNLOAD_ATTEMPTS = 3;
    /** Re-tries of the first sign-in if the connection drops while the player approves it. */
    private static final int MAX_AUTH_ATTEMPTS = 3;
    private static final int DL_MAX_DOWNLOADS = 4;   // concurrent chunk downloads
    private static final int DL_MAX_DECOMPRESS = 2;  // concurrent chunk decompressions (memory)

    public interface Listener {
        /** Steam Guard code (only when the account is not approved through the Steam Mobile push). */
        CompletableFuture<String> requestSteamGuardCode(boolean previousWrong, String email);
        /** A line for the on-screen log. */
        void onProgress(String message);
        /** Overall progress 0..100. */
        void onPercent(int percent);
        /** The finished zip in Download/SyxDroid, just before onDone. */
        void onGameZip(android.net.Uri zip, String name, long size);
        /** Terminal message, success or error; exactly once. */
        void onDone(String message, boolean ok);
    }

    private final Context appContext;
    private final SteamLogin login;
    private final Listener listener;

    private SteamClient steamClient;
    private CallbackManager manager;
    private SteamUser steamUser;
    private List<License> licenseList;

    private volatile boolean running;
    private volatile boolean cancelled;
    private volatile boolean doneEmitted;
    private volatile Thread workerThread;
    private int authAttempts;
    private int downloadAttempts;
    private volatile boolean downloadStarted;
    private volatile boolean downloadInProgress;
    private volatile boolean downloadCompleted;
    private volatile Throwable lastError;

    public SteamGameDownloader(Context context, SteamLogin login, Listener listener) {
        this(context, login, listener, null, null, null);
    }

    /**
     * Workshop mode: instead of the game, these Workshop items are downloaded into the
     * mods folder of the instance named. Songs of Syx's Workshop files are not given to anonymous
     * accounts, so the player's sign-in is needed, as for the game.
     */
    public SteamGameDownloader(Context context, SteamLogin login, Listener listener,
                               long[] modIds, String[] modTitles, String modInstance) {
        this.appContext = context.getApplicationContext();
        this.login = login;
        this.listener = listener;
        this.modIds = modIds;
        this.modTitles = modTitles;
        this.modInstance = modInstance;
    }

    private final long[] modIds;
    private final String[] modTitles;
    private final String modInstance;
    /** Game download: the build known to work in SyxDroid instead of Steam's newest. */
    private boolean knownGood;
    /** The manifest this download takes (0: the branch's newest, unknown); names the zip. */
    private volatile long targetManifest;

    /** The manifest the public branch serves now (app info, PICS), 0 when it cannot be read. */
    private long manifestOnBranch() {
        try {
            in.dragonbra.javasteam.steam.handlers.steamapps.SteamApps apps =
                    steamClient.getHandler(in.dragonbra.javasteam.steam.handlers.steamapps.SteamApps.class);
            long token = 0L;
            try {
                in.dragonbra.javasteam.steam.handlers.steamapps.callback.PICSTokensCallback tk =
                        apps.picsGetAccessTokens(List.of(SOS_APP_ID), List.of())
                                .toFuture().get(30, java.util.concurrent.TimeUnit.SECONDS);
                Long t = tk.getAppTokens().get(SOS_APP_ID);
                if (t != null) token = t;
            } catch (Throwable ignored) { /* try without a token */ }
            in.dragonbra.javasteam.types.AsyncJobMultiple.ResultSet<
                    in.dragonbra.javasteam.steam.handlers.steamapps.callback.PICSProductInfoCallback> rs =
                    apps.picsGetProductInfo(
                            List.of(new in.dragonbra.javasteam.steam.handlers.steamapps.PICSRequest(SOS_APP_ID, token)),
                            List.of()).toFuture().get(60, java.util.concurrent.TimeUnit.SECONDS);
            for (in.dragonbra.javasteam.steam.handlers.steamapps.callback.PICSProductInfoCallback cb : rs.getResults()) {
                in.dragonbra.javasteam.steam.handlers.steamapps.PICSProductInfo app = cb.getApps().get(SOS_APP_ID);
                if (app == null) continue;
                in.dragonbra.javasteam.types.KeyValue m = app.getKeyValues().get("depots")
                        .get(String.valueOf(SOS_LINUX_DEPOT)).get("manifests").get(BRANCH);
                String gid = m.get("gid").asString();             // manifests/<branch>/gid
                if (gid == null || gid.isEmpty()) gid = m.asString();   // older layout: manifests/<branch> = gid
                if (gid != null && !gid.isEmpty()) {
                    long value = Long.parseUnsignedLong(gid.trim());
                    progress("Steam's newest build: manifest " + Long.toUnsignedString(value));
                    return value;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "PICS manifest lookup failed", t);
        }
        return 0L;
    }

    public SteamGameDownloader knownGoodBuild(boolean knownGood) {
        this.knownGood = knownGood;
        return this;
    }

    /** The Linux manifest known to work in SyxDroid: from GitHub, else built in. */
    private long knownGoodManifest() {
        java.net.HttpURLConnection conn = null;
        try {
            conn = (java.net.HttpURLConnection) new java.net.URL(KNOWN_GOOD_URL).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setUseCaches(false);
            if (conn.getResponseCode() == java.net.HttpURLConnection.HTTP_OK) {
                StringBuilder sb = new StringBuilder();
                try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                        conn.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                    for (String line; (line = r.readLine()) != null; ) sb.append(line).append('\n');
                }
                org.json.JSONObject o = new org.json.JSONObject(sb.toString()).getJSONObject("linux");
                long gid = Long.parseUnsignedLong(o.getString("manifest"));
                if (gid != 0L) {
                    progress("Latest version tested with SyxDroid: " + o.optString("version", "?")
                            + " (manifest " + Long.toUnsignedString(gid) + ")");
                    return gid;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "known-good list not fetched, using the built-in one", e);
        } finally {
            if (conn != null) conn.disconnect();
        }
        progress("Latest version tested with SyxDroid: " + KNOWN_GOOD_VERSION + " (manifest "
                + Long.toUnsignedString(KNOWN_GOOD_MANIFEST) + ", built in)");
        return KNOWN_GOOD_MANIFEST;
    }
    /** Workshop mode: the item being downloaded, for the overall percentage. */
    private volatile int modIndex;

    private boolean modsMode() { return modIds != null && modIds.length > 0; }

    /** The resumable work folder: in the app's storage, next to the instances. */
    static File workDir() {
        return new File(AppStorage.requireSingleton().getHomePath(), "steam_download");
    }

    private void progress(String m) {
        Log.i(TAG, m);
        listener.onProgress(m);
    }

    private void done(String m, boolean ok) {
        if (doneEmitted) return;
        doneEmitted = true;
        Log.i(TAG, "DONE (" + ok + "): " + m);
        listener.onDone(m, ok);
    }

    /** Stops the download: breaks the blocking wait and the connection loop. */
    public void cancel() {
        cancelled = true;
        running = false;
        downloadCompleted = true;            // no reconnect/retry from the disconnect handler
        Thread w = workerThread;
        if (w != null) w.interrupt();
        try { if (steamClient != null) steamClient.disconnect(); } catch (Throwable ignored) {}
        done(appContext.getString(R.string.steam_cancelled), false);
    }

    private static boolean fullBouncyCastleInstalled;

    private static boolean javaSteamLogInstalled;
    /**
     * The last error JavaSteam's DepotDownloader logged. It logs some refusals (such as conflicting
     * options) and then stops without completing or failing its download, so a wait on the
     * completion alone would never end; {@link #awaitDownload} watches this too.
     */
    private static volatile String lastDepotDownloaderError;

    /**
     * JavaSteam's own log into logcat under "SyxDroid/JavaSteam": errors always (and remembered for
     * {@link #awaitDownload}), everything else in debug builds only, where it shows which Steam
     * request a download waits on. Release builds keep the chatty part off.
     */
    private static synchronized void installJavaSteamLog() {
        if (javaSteamLogInstalled) return;
        javaSteamLogInstalled = true;
        in.dragonbra.javasteam.util.log.LogManager.addListener(new in.dragonbra.javasteam.util.log.LogListener() {
            @Override public void onLog(Class<?> clazz, String message, Throwable throwable) {
                if (BuildConfig.DEBUG)
                    Log.i("SyxDroid/JavaSteam", (clazz != null ? clazz.getSimpleName() + ": " : "") + message, throwable);
            }
            @Override public void onError(Class<?> clazz, String message, Throwable throwable) {
                Log.e("SyxDroid/JavaSteam", (clazz != null ? clazz.getSimpleName() + ": " : "") + message, throwable);
                if (clazz == DepotDownloader.class) lastDepotDownloaderError = message;
            }
        });
    }

    /**
     * Waits for the download to complete, but gives up when DepotDownloader logged an error or the
     * player cancelled: some of its refusals never complete the download (see above).
     */
    private void awaitDownload(DepotDownloader dd) throws Exception {
        while (true) {
            try {
                dd.getCompletion().get(1, java.util.concurrent.TimeUnit.SECONDS);
                return;
            } catch (java.util.concurrent.TimeoutException e) {
                String err = lastDepotDownloaderError;
                if (err != null) throw new java.io.IOException(err);
                if (cancelled) throw new InterruptedException("cancelled");
            }
        }
    }

    /**
     * JavaSteam saves depot manifests with {@code MessageDigest.getInstance("SHA-1", "BC")}. Android's
     * own provider named "BC" is a trimmed BouncyCastle without SHA-1, and adding the full one
     * (bcprov) under the same name is ignored while that one exists. So the system "BC" is removed
     * and the full one appended (as in RimDroid). Appended, it has the lowest priority: it answers
     * only code that asks for "BC" by name, never default lookups (Conscrypt keeps doing HTTPS).
     */
    private static synchronized void installFullBouncyCastle() {
        if (fullBouncyCastleInstalled) return;
        try {
            java.security.Security.removeProvider("BC");
            java.security.Security.addProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());
            fullBouncyCastleInstalled = true;
            Log.i(TAG, "Installed the full BouncyCastle as provider BC");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to install the full BouncyCastle provider", t);
        }
    }

    @Override
    public void run() {
        try {
            installFullBouncyCastle();
            installJavaSteamLog();
            steamClient = new SteamClient();
            manager = new CallbackManager(steamClient);
            steamUser = steamClient.getHandler(SteamUser.class);

            manager.subscribe(ConnectedCallback.class, this::onConnected);
            manager.subscribe(DisconnectedCallback.class, this::onDisconnected);
            manager.subscribe(LoggedOnCallback.class, this::onLoggedOn);
            manager.subscribe(LicenseListCallback.class, this::onLicenseList);

            running = true;
            progress(appContext.getString(R.string.steam_tip_network));
            progress("Connecting to Steam…");
            steamClient.connect();
            while (running) {
                manager.runWaitCallbacks(1000L);
            }
            // The import runs on the worker thread and can outlast the Steam connection.
            Thread w = workerThread;
            if (w != null && w != Thread.currentThread()) w.join();
            if (!doneEmitted) done(appContext.getString(R.string.steam_stopped), false);
        } catch (Throwable t) {
            Log.e(TAG, "SteamGameDownloader crashed", t);
            done("crash: " + describe(t), false);
        } finally {
            // Always tear the connection down: an orphaned SteamClient's reader thread throws an
            // uncaught exception when the network changes later, which takes the whole app down.
            try { if (steamClient != null) steamClient.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private void onConnected(ConnectedCallback cb) {
        try {
            // A remembered sign-in, or the token this download already got (a reconnect), logs on
            // straight away; otherwise the password sign-in, approved in Steam Mobile.
            if (login.hasToken()) {
                progress("Connected. Logging in as '" + login.accountName() + "'…");
            } else {
                progress("Connected. Signing in as '" + login.accountName() + "'…");
                authAttempts++;
            }
            LogOnDetails lod = login.logOnDetails(steamClient, new SteamLogin.Prompt() {
                @Override
                public CompletableFuture<String> requestSteamGuardCode(boolean wrong, String email) {
                    return listener.requestSteamGuardCode(wrong, email);
                }
                @Override
                public void onApprove() {
                    progress(appContext.getString(R.string.steam_approve_in_app));
                }
            }, 149);
            if (!running) return;
            progress("Logging in…");
            steamUser.logOn(lod);
        } catch (Throwable t) {
            Log.e(TAG, "Auth failed", t);
            // A CancellationException is the connection dropping while the player approved the
            // sign-in in the Steam app, not a real failure: reconnect and ask again.
            boolean connectionDropped =
                    (t instanceof java.util.concurrent.CancellationException)
                            || (t.getCause() instanceof java.util.concurrent.CancellationException);
            if (connectionDropped && !cancelled && authAttempts < MAX_AUTH_ATTEMPTS) {
                progress("Sign-in interrupted by a connection drop, reconnecting (attempt "
                        + authAttempts + "/" + MAX_AUTH_ATTEMPTS + ")…");
            } else {
                done(appContext.getString(R.string.steam_auth_failed, SteamLogin.authError(t)), false);
                running = false;
            }
        }
    }

    private void onDisconnected(DisconnectedCallback cb) {
        Log.i(TAG, "Disconnected (userInitiated=" + cb.isUserInitiated() + ")");
        if (cb.isUserInitiated() || downloadCompleted || downloadAttempts >= MAX_DOWNLOAD_ATTEMPTS
                || (!login.hasToken() && authAttempts >= MAX_AUTH_ATTEMPTS)) {
            running = false;
            if (!downloadCompleted && !cb.isUserInitiated()) {
                done(appContext.getString(R.string.steam_connection_lost,
                        lastError != null ? describe(lastError) : ""), false);
            }
            return;
        }
        progress("Connection lost, reconnecting (attempt " + (downloadAttempts + 1) + ")…");
        downloadStarted = false;
        try { Thread.sleep(2000L); } catch (InterruptedException ignored) {}
        if (!running) return;
        steamClient.connect();   // onConnected reuses the token: no second approval
    }

    private void onLoggedOn(LoggedOnCallback cb) {
        if (cb.getResult() != EResult.OK) {
            // A remembered sign-in Steam no longer takes is forgotten (SteamLogin.logonRejected).
            done(login.logonRejected(cb.getResult()), false);
            running = false;
            return;
        }
        String saved = login.logonSucceeded();   // "Remember": the sign-in saved, or why not
        if (saved != null) progress(saved);
        progress("Logged on. Checking your games…");
    }

    private void onLicenseList(LicenseListCallback cb) {
        if (cb.getResult() != EResult.OK) {
            done("license list failed: " + cb.getResult(), false);
            running = false;
            return;
        }
        licenseList = cb.getLicenseList();
        if (downloadStarted || downloadInProgress || downloadCompleted) return;
        downloadStarted = true;
        Thread t = new Thread(this::download, "syx-depot-dl");
        workerThread = t;
        t.start();
    }

    private void download() {
        if (modsMode()) {
            downloadMods();
            return;
        }
        downloadInProgress = true;
        downloadAttempts++;
        lastError = null;
        File work = workDir();
        if (downloadAttempts == 1 && new File(work, ".DepotDownloader").exists())
            progress(appContext.getString(R.string.steam_resuming));
        progress("[attempt " + downloadAttempts + "] app " + SOS_APP_ID + ", depot " + SOS_LINUX_DEPOT
                + ", branch " + BRANCH);
        // Which build, named before a byte is fetched (as in RimDroid): the tested one, or the one
        // the public branch serves now. Its zip carries the manifest in its name, so a build already
        // in Download/SyxDroid is caught here instead of being downloaded again.
        long gid = knownGood ? knownGoodManifest() : manifestOnBranch();
        targetManifest = gid;
        if (gid != 0L && downloadAttempts == 1) {
            android.net.Uri have = DownloadsZip.find(appContext, "_" + Long.toUnsignedString(gid) + ".zip");
            if (have != null) {
                String haveName = DownloadsZip.displayName(appContext, have);
                long haveSize = DownloadsZip.size(appContext, have);
                listener.onGameZip(have, haveName, haveSize);
                finish(appContext.getString(R.string.steam_already_downloaded,
                        DownloadsZip.FOLDER + "/" + haveName), true);
                return;
            }
        }
        List<Long> manifests = gid != 0L ? List.of(gid) : List.of();
        try (DepotDownloader dd = new DepotDownloader(steamClient, licenseList, /* debug */ BuildConfig.DEBUG,
                /* useLanCache */ false, DL_MAX_DOWNLOADS, DL_MAX_DECOMPRESS)) {
            dd.addListener(this);
            AppItem item = new AppItem(
                    /* appId */ SOS_APP_ID,
                    /* installToGameNameDirectory */ false,
                    /* installDirectory */ work.getAbsolutePath(),   // absolute: required on Android
                    /* branch */ BRANCH,
                    /* branchPassword */ "",
                    /* downloadAllPlatforms */ false,
                    /* os */ "linux",
                    /* downloadAllArchs */ false,
                    /* osArch */ "64",
                    /* downloadAllLanguages */ false,
                    /* language */ "english",
                    /* lowViolence */ false,
                    /* depot */ List.of(SOS_LINUX_DEPOT),
                    /* manifest */ manifests);
            dd.add(item);
            dd.finishAdding();
            // getCompletion().get(), not awaitCompletion(): the latter ignores the interrupt cancel()
            // sends, and the library's threads kept downloading after a cancel (RimDroid).
            dd.getCompletion().get();
            dd.removeListener(this);

            if (lastError == null) {
                downloadCompleted = true;
                importDownloaded(work);
            } else {
                progress("attempt " + downloadAttempts + " failed: " + describe(lastError));
                if (downloadAttempts >= MAX_DOWNLOAD_ATTEMPTS) {
                    done(appContext.getString(R.string.steam_download_failed, describe(lastError)), false);
                    running = false;
                    try { steamUser.logOff(); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Download attempt crashed", t);
            lastError = t;
            if (cancelled) return;
            if (downloadAttempts >= MAX_DOWNLOAD_ATTEMPTS) {
                done(appContext.getString(R.string.steam_download_failed, describe(t)), false);
                running = false;
                try { steamUser.logOff(); } catch (Throwable ignored) {}
            }
        } finally {
            downloadInProgress = false;
        }
    }

    /**
     * The finished depot becomes a zip in Download/SyxDroid, like every launcher of the series:
     * SongsOfSyx.jar and base/ only (the desktop JRE and launchers are left out). The player makes
     * instances from that zip, now (the button at the end of the download) or any time later with
     * "+". The work folder in the app's storage is deleted once the zip is complete.
     */
    private void importDownloaded(File work) {
        try {
            if (!new File(work, GAME_JAR).isFile()) {
                // Most often: the account does not own Songs of Syx, so there was nothing to fetch.
                finish(appContext.getString(R.string.steam_no_game_files), false);
                return;
            }
            progress(appContext.getString(R.string.steam_packing));
            // "SongsOfSyx_0.71.96_<manifest>.zip": the game version for the player, the manifest for
            // the already-downloaded check above.
            com.udarmolota.syxdroid.game.SyxGameVersion version =
                    com.udarmolota.syxdroid.game.SyxGameVersion.ofJar(new File(work, GAME_JAR));
            String name = "SongsOfSyx_" + (version != null ? version.toString() : "unknown")
                    + (targetManifest != 0L ? "_" + Long.toUnsignedString(targetManifest)
                    : "_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmm", java.util.Locale.US)
                            .format(new java.util.Date())) + ".zip";
            android.net.Uri zip = DownloadsZip.write(appContext, name, work, new String[]{GAME_JAR, BASE_DIR},
                    (done, total) -> listener.onPercent(total > 0 ? (int) (done * 100 / total) : 0));
            long size = DownloadsZip.size(appContext, zip);
            FileUtils.deleteDirectory(work);
            listener.onGameZip(zip, name, size);
            finish(appContext.getString(R.string.steam_done, DownloadsZip.FOLDER + "/" + name, size >> 20), true);
        } catch (Throwable t) {
            Log.e(TAG, "Packing the download failed", t);
            finish(appContext.getString(R.string.steam_download_failed, describe(t)), false);
        }
    }

    /**
     * Workshop mode: each item into its own work folder, then moved into the instance's mods folder,
     * named by its Workshop id (stable when the mod is downloaded again to update it; the mods screen
     * shows the name from its _Info.txt). A failed item does not stop the others.
     */
    private void downloadMods() {
        downloadInProgress = true;
        com.udarmolota.syxdroid.game.GameInstance gi =
                com.udarmolota.syxdroid.game.GameInstanceManager.requireSingleton().getInstanceByName(modInstance);
        if (gi == null) {
            finish(appContext.getString(R.string.steam_download_failed, "instance " + modInstance + " not found"), false);
            return;
        }
        File work = new File(workDir(), "workshop");
        int done = 0;
        java.util.List<String> failedNames = new java.util.ArrayList<>();
        for (int i = 0; i < modIds.length && !cancelled; i++) {
            modIndex = i;
            long id = modIds[i];
            String title = modTitles != null && i < modTitles.length && modTitles[i] != null ? modTitles[i] : String.valueOf(id);
            progress(appContext.getString(R.string.steam_mods_downloading, title, i + 1, modIds.length));
            listener.onPercent(i * 100 / modIds.length);
            File dir = new File(work, String.valueOf(id));
            FileUtils.deleteDirectory(dir);
            lastError = null;
            try (DepotDownloader dd = new DepotDownloader(steamClient, licenseList, /* debug */ BuildConfig.DEBUG,
                    /* useLanCache */ false, DL_MAX_DOWNLOADS, DL_MAX_DECOMPRESS)) {
                dd.addListener(this);
                // How the item gets here (2026-11-16):
                //  - PubFileItem: JavaSteam's look-up of the item (PublishedFile service) never
                //    answered on Songs of Syx items, and the download sat at 0 %;
                //  - AppItem with the Workshop depot (= app id) and the item's manifest: refused,
                //    "Depot 1162750 not listed for app 1162750" — the app's info lists no such depot;
                //  - so UgcItem: the item's content handle (hcontent_file, from Steam's public Web
                //    API) is looked up through Steam Cloud, and the download is marked as Workshop
                //    content, which skips that depot check.
                long ugc = workshopManifest(id);
                lastDepotDownloaderError = null;
                dd.add(new UgcItem(SOS_APP_ID, ugc, /* installToGameNameDirectory */ false,
                        dir.getAbsolutePath()));                        // absolute: required on Android
                dd.finishAdding();
                awaitDownload(dd);
                dd.removeListener(this);
                if (lastError != null) throw new java.io.IOException(describe(lastError));
                String folder = com.udarmolota.syxdroid.game.SyxModImporter.installFolder(dir, gi, String.valueOf(id));
                java.nio.file.Files.write(new File(new File(com.udarmolota.syxdroid.game.SyxMods.modsDir(gi), folder),
                                com.udarmolota.syxdroid.game.SyxMods.WORKSHOP_ID_FILE).toPath(),
                        String.valueOf(id).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                done++;
                progress("✓ " + title);
            } catch (Throwable t) {
                if (cancelled) return;
                Log.e(TAG, "Workshop item " + id + " failed", t);
                failedNames.add(title);
                progress("✗ " + title + ": " + describe(t));
            } finally {
                FileUtils.deleteDirectory(dir);
            }
        }
        FileUtils.deleteDirectory(work);
        if (cancelled) return;
        String message = appContext.getString(R.string.steam_mods_done, gi.getName(), done);
        if (!failedNames.isEmpty())
            message += "\n\n" + appContext.getString(R.string.steam_mods_some_failed, String.join(", ", failedNames));
        finish(message, done > 0);
    }

    /**
     * The content manifest (hcontent_file) of a Workshop item, from Steam's public Web API
     * (ISteamRemoteStorage/GetPublishedFileDetails, no key needed). Fails for an item that is
     * missing, hidden, or not a Songs of Syx item.
     */
    private static long workshopManifest(long id) throws java.io.IOException {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(
                "https://api.steampowered.com/ISteamRemoteStorage/GetPublishedFileDetails/v1/").openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(15000);
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        try (java.io.OutputStream os = c.getOutputStream()) {
            os.write(("itemcount=1&publishedfileids%5B0%5D=" + id).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        StringBuilder sb = new StringBuilder();
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                c.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
        } finally {
            c.disconnect();
        }
        try {
            org.json.JSONObject d = new org.json.JSONObject(sb.toString()).getJSONObject("response")
                    .getJSONArray("publishedfiledetails").getJSONObject(0);
            if (d.optInt("result", 0) != 1) throw new java.io.IOException("item " + id + " is not available (result " + d.optInt("result") + ")");
            if (d.optInt("consumer_app_id", SOS_APP_ID) != SOS_APP_ID) throw new java.io.IOException("item " + id + " is not a Songs of Syx item");
            long manifest = Long.parseLong(d.optString("hcontent_file", "0"));
            if (manifest == 0) throw new java.io.IOException("item " + id + " has no content");
            return manifest;
        } catch (org.json.JSONException | NumberFormatException e) {
            throw new java.io.IOException("could not read the details of item " + id + ": " + e.getMessage());
        }
    }

    private static final String GAME_JAR = "SongsOfSyx.jar";
    private static final String BASE_DIR = "base";

    private void finish(String message, boolean ok) {
        downloadInProgress = false;
        downloadCompleted = true;
        done(message, ok);
        running = false;
        try { steamUser.logOff(); } catch (Throwable ignored) {}
    }

    // ---- IDownloadListener ----
    @Override public void onItemAdded(@NonNull DownloadItem item) { Log.i(TAG, "queued app " + item.getAppId()); }
    @Override public void onDownloadStarted(@NonNull DownloadItem item) { progress(appContext.getString(R.string.steam_downloading)); }
    @Override public void onDownloadCompleted(@NonNull DownloadItem item) { progress("Download completed."); }
    @Override public void onDownloadFailed(@NonNull DownloadItem item, @NonNull Throwable error) {
        Log.e(TAG, "download failed app " + item.getAppId(), error);
        lastError = error;
        progress("FAILED: " + describe(error));
    }
    @Override public void onStatusUpdate(@NonNull String message) { Log.i(TAG, message); }
    @Override public void onFileCompleted(int depotId, @NonNull String fileName, float depotPercentComplete) {
        Log.i(TAG, String.format("depot %d: %.1f%% (%s)", depotId, depotPercentComplete * 100f, fileName));
    }
    @Override public void onChunkCompleted(int depotId, float depotPercentComplete, long compressedBytes, long uncompressedBytes) {
        if (modsMode()) {
            listener.onPercent(Math.round((modIndex + depotPercentComplete) * 100f / modIds.length));
        } else {
            listener.onPercent(Math.round(depotPercentComplete * 100f));
        }
    }
    @Override public void onDepotCompleted(int depotId, long compressedBytes, long uncompressedBytes) {
        progress("Depot done: " + (uncompressedBytes >> 20) + " MB");
    }

    /** Exception class + message + first cause: getMessage() alone is often null. */
    static String describe(Throwable t) {
        if (t == null) return "null";
        StringBuilder sb = new StringBuilder(t.getClass().getSimpleName());
        if (t.getMessage() != null) sb.append(": ").append(t.getMessage());
        Throwable c = t.getCause();
        if (c != null && c != t) {
            sb.append(" <- ").append(c.getClass().getSimpleName());
            if (c.getMessage() != null) sb.append(": ").append(c.getMessage());
        }
        return sb.toString();
    }
}
