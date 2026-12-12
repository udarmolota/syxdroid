/*
 * SPDX-License-Identifier: MIT
 *
 * Anonymous Steam Workshop mod downloader — original mechanism by udarmolota for OxyDroid.
 * Copyright (c) 2026 udarmolota
 *
 * NOTE: The author reuses this mechanism across her own projects (OxyDroid, SyxDroid, Zomdroid),
 * and others are welcome to reuse it too — the only condition is that this copyright and
 * permission notice is preserved. SyxDroid as a whole is MIT-licensed as well (see LICENSE).
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software
 * and associated documentation files (the "Software"), to deal in the Software without restriction,
 * including without limitation the rights to use, copy, modify, merge, publish, distribute,
 * sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following condition: the above copyright notice and this
 * permission notice shall be included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT
 * NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
 * DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package com.udarmolota.syxdroid;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import in.dragonbra.javasteam.enums.EDepotFileFlag;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.cdn.Client;
import in.dragonbra.javasteam.steam.cdn.Server;
import in.dragonbra.javasteam.steam.handlers.steamapps.PICSProductInfo;
import in.dragonbra.javasteam.steam.handlers.steamapps.PICSRequest;
import in.dragonbra.javasteam.steam.handlers.steamapps.SteamApps;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.DepotKeyCallback;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.PICSProductInfoCallback;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.PICSTokensCallback;
import in.dragonbra.javasteam.steam.handlers.steamcontent.SteamContent;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;
import in.dragonbra.javasteam.types.AsyncJobMultiple;
import in.dragonbra.javasteam.types.ChunkData;
import in.dragonbra.javasteam.types.DepotManifest;
import in.dragonbra.javasteam.types.FileData;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import kotlinx.coroutines.Deferred;
import kotlinx.coroutines.GlobalScope;

/**
 * Downloads one Songs of Syx Steam Workshop mod with no Steam sign-in, and saves it as a ZIP into
 * Download/SyxDroid (the player installs it in Mods), like a mod from mod.io. Ported from
 * OxyDroid's SteamAnonModDownloader (2026-11-24).
 *
 * <p>An anonymous Steam account gets the Workshop depot's key for Songs of Syx (tested 2026-11-24:
 * depot 1162750, key OK), so the item is fetched by hand over SteamPipe: the item's content manifest
 * from the public Web API (GetPublishedFileDetails), the Workshop depot from PICS, the depot key,
 * the manifest, then every chunk, decrypted and unpacked by JavaSteam's CDN client. JavaSteam's own
 * DepotDownloader is not used: it skips every normal mod ("unsupported file type First"), which is
 * why our first Workshop downloads never got anywhere.
 *
 * <p>Blocking: call it on a background thread.
 */
public final class SteamWorkshopAnon {
    private static final String TAG = "SyxDroid/WorkshopAnon";
    /** Songs of Syx's Steam app. */
    public static final int APP_ID = 1162750;

    private SteamWorkshopAnon() {}

    public interface Progress {
        /** 0..100, or -1 while connecting and reading the manifest. */
        void onProgress(int percent);
    }

    /** What the public Web API says about an item. */
    static final class PubInfo {
        boolean ok;
        int consumerAppId;
        long hcontentFile;
        String title;
    }

    /**
     * Downloads Workshop item {@code id} and saves "&lt;title&gt;.zip" into Download/SyxDroid. The
     * ZIP holds one folder named after the mod, with the item's files (_Info.txt, V folders) in it.
     * Returns the saved file's name.
     */
    @NonNull
    public static String download(@NonNull Context context, long id, @NonNull Progress progress) throws Exception {
        PubInfo info = resolvePublishedFile(id);
        if (!info.ok || info.hcontentFile == 0) throw new IOException("Workshop item " + id + " not found");
        if (info.consumerAppId != APP_ID) throw new IOException("not a Songs of Syx mod");
        String folder = safeName(info.title);

        File work = new File(context.getCacheDir(), "workshop_" + id);
        deleteRecursive(work);
        File zip = new File(context.getCacheDir(), "workshop_" + id + ".zip");
        try {
            fetch(id, info, new File(work, folder), progress);
            zipDir(work, zip);
            Uri uri;
            try (InputStream in = new FileInputStream(zip)) {
                uri = DownloadsZip.save(context, folder + ".zip", in, zip.length(), (d, t) -> {});
            }
            String name = DownloadsZip.displayName(context, uri);
            return name != null ? name : folder + ".zip";
        } finally {
            deleteRecursive(work);
            //noinspection ResultOfMethodCallIgnored
            zip.delete();
        }
    }

    /** Signs in anonymously and fetches the item's files into {@code out}. */
    private static void fetch(long id, PubInfo info, File out, Progress progress) throws Exception {
        progress.onProgress(-1);
        SteamClient client = new SteamClient();
        CallbackManager manager = new CallbackManager(client);
        SteamUser user = client.getHandler(SteamUser.class);
        AtomicReference<CountDownLatch> logon = new AtomicReference<>(new CountDownLatch(1));
        AtomicReference<EResult> result = new AtomicReference<>();
        manager.subscribe(ConnectedCallback.class, cb -> user.logOnAnonymous());
        manager.subscribe(LoggedOnCallback.class, cb -> { result.set(cb.getResult()); logon.get().countDown(); });
        manager.subscribe(DisconnectedCallback.class, cb -> logon.get().countDown());
        AtomicBoolean pumping = new AtomicBoolean(true);
        Thread pump = new Thread(() -> {
            while (pumping.get()) {
                try { manager.runWaitCallbacks(500L); } catch (Throwable t) { Log.w(TAG, "callbacks", t); }
            }
        }, "syx-steam-anon");
        pump.start();
        try {
            // Steam often drops the first connection before the logon: a few tries.
            for (int attempt = 1; attempt <= 4 && result.get() != EResult.OK; attempt++) {
                logon.set(new CountDownLatch(1));
                result.set(null);
                client.connect();
                if (!logon.get().await(30, TimeUnit.SECONDS)) Log.w(TAG, "logon timed out, try " + attempt);
                if (result.get() != EResult.OK) Thread.sleep(1500);
            }
            if (result.get() != EResult.OK) throw new IOException("Steam did not answer (anonymous logon: " + result.get() + ")");
            download(client, id, info, out, progress);
        } finally {
            pumping.set(false);
            try { user.logOff(); } catch (Throwable ignored) {}
            try { client.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private static void download(SteamClient client, long id, PubInfo info, File out, Progress progress) throws Exception {
        int appId = info.consumerAppId;
        SteamApps apps = client.getHandler(SteamApps.class);
        int depot = workshopDepot(apps, appId);
        if (depot <= 0) throw new IOException("no Workshop depot for app " + appId);
        DepotKeyCallback dk = apps.getDepotDecryptionKey(depot, appId).toFuture().get(30, TimeUnit.SECONDS);
        byte[] key = dk.getDepotKey();
        if (dk.getResult() != EResult.OK || key == null || key.length != 32) {
            throw new IOException("Steam gave no key for this mod (" + dk.getResult() + ")");
        }

        SteamContent content = client.getHandler(SteamContent.class);
        List<Server> servers = await(content.getServersForSteamPipe(null, null, GlobalScope.INSTANCE), 30000);
        if (servers == null || servers.isEmpty()) throw new IOException("no Steam download servers");
        long requestCode = await(content.getManifestRequestCode(depot, appId, info.hcontentFile, "public", null,
                GlobalScope.INSTANCE), 30000);

        Client cdn = new Client(client);
        DepotManifest manifest = null;
        Exception lastError = null;
        int server = 0;
        for (int i = 0; i < servers.size() && manifest == null; i++) {
            try {
                manifest = cdn.downloadManifestFuture(depot, info.hcontentFile, requestCode, servers.get(i), key, null, null)
                        .get(90, TimeUnit.SECONDS);
                server = i;
            } catch (Exception e) {
                lastError = e;
                Log.w(TAG, "manifest via " + servers.get(i).getHost() + ": " + e);
            }
        }
        if (manifest == null) throw new IOException("could not read the mod's file list: " + lastError);

        long total = 0;
        for (FileData f : manifest.getFiles()) {
            if (!f.getFlags().contains(EDepotFileFlag.Directory)) total += f.getTotalSize();
        }
        long done = 0;
        int lastPct = -1;
        for (FileData f : manifest.getFiles()) {
            String rel = safeRelative(f.getFileName());
            if (rel == null) continue;
            File file = new File(out, rel);
            if (f.getFlags().contains(EDepotFileFlag.Directory)) {
                //noinspection ResultOfMethodCallIgnored
                file.mkdirs();
                continue;
            }
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("cannot create " + parent);
            try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
                raf.setLength(f.getTotalSize());
                for (ChunkData chunk : f.getChunks()) {
                    byte[] dest = new byte[Math.max(chunk.getCompressedLength(), chunk.getUncompressedLength())];
                    int written = -1;
                    Exception chunkError = null;
                    int tries = Math.min(Math.max(servers.size(), 4), 8);
                    // Steam's edge servers time out now and then: the next server gets the chunk.
                    for (int t = 0; t < tries && written < 0; t++) {
                        Server s = servers.get(server % servers.size());
                        try {
                            written = cdn.downloadDepotChunkFuture(depot, chunk, s, dest, key, null, null)
                                    .get(120, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            chunkError = e;
                            Log.w(TAG, "chunk via " + s.getHost() + " (try " + (t + 1) + "): " + e);
                            server++;
                            Thread.sleep(400);
                        }
                    }
                    if (written < 0) throw chunkError != null ? chunkError : new IOException("chunk download failed");
                    raf.seek(chunk.getOffset());
                    raf.write(dest, 0, written);
                    done += written;
                    int pct = total > 0 ? (int) (done * 100 / total) : 0;
                    if (pct != lastPct) { lastPct = pct; progress.onProgress(pct); }
                }
            }
        }
        if (!new File(out, "_Info.txt").exists()) Log.w(TAG, "item " + id + " has no _Info.txt at its top");
    }

    /** depots.workshopdepot of the app, from PICS (readable anonymously). */
    private static int workshopDepot(SteamApps apps, int appId) throws Exception {
        long token = 0;
        try {
            PICSTokensCallback tk = apps.picsGetAccessTokens(Collections.singletonList(appId),
                    Collections.<Integer>emptyList()).toFuture().get(30, TimeUnit.SECONDS);
            Long t = tk.getAppTokens().get(appId);
            if (t != null) token = t;
        } catch (Exception e) {
            Log.w(TAG, "no PICS token", e);
        }
        AsyncJobMultiple.ResultSet<PICSProductInfoCallback> rs = apps.picsGetProductInfo(
                Collections.singletonList(new PICSRequest(appId, token)), Collections.<PICSRequest>emptyList())
                .toFuture().get(60, TimeUnit.SECONDS);
        for (PICSProductInfoCallback cb : rs.getResults()) {
            PICSProductInfo app = cb.getApps().get(appId);
            if (app != null) return app.getKeyValues().get("depots").get("workshopdepot").asInteger(-1);
        }
        return -1;
    }

    /** The item's app, title and content manifest, from Steam's public Web API (no key, no logon). */
    static PubInfo resolvePublishedFile(long id) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://api.steampowered.com/ISteamRemoteStorage/GetPublishedFileDetails/v1/").openConnection();
        try {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(20000);
            c.setReadTimeout(20000);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            try (OutputStream os = c.getOutputStream()) {
                os.write(("itemcount=1&publishedfileids%5B0%5D=" + id).getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            if (code / 100 != 2) throw new IOException("Steam Web API: HTTP " + code);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            PubInfo pf = new PubInfo();
            JSONObject resp = new JSONObject(sb.toString()).optJSONObject("response");
            JSONArray arr = resp != null ? resp.optJSONArray("publishedfiledetails") : null;
            if (arr == null || arr.length() == 0) return pf;
            JSONObject d = arr.getJSONObject(0);
            pf.ok = d.optInt("result", 0) == 1;
            pf.consumerAppId = (int) d.optLong("consumer_app_id", 0L);
            pf.title = d.optString("title", "");
            if (pf.title.isEmpty()) pf.title = "workshop_" + id;
            String h = d.optString("hcontent_file", "");
            if (!h.isEmpty()) {
                try { pf.hcontentFile = Long.parseUnsignedLong(h); } catch (NumberFormatException ignored) {}
            }
            return pf;
        } catch (org.json.JSONException e) {
            throw new IOException("Steam Web API: " + e.getMessage(), e);
        } finally {
            c.disconnect();
        }
    }

    /** Waits for a Kotlin Deferred from Java: polls until it completes. */
    @SuppressWarnings("unchecked")
    private static <T> T await(Deferred<T> d, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!d.isCompleted()) {
            if (System.currentTimeMillis() > deadline) throw new TimeoutException("Steam did not answer in time");
            Thread.sleep(40);
        }
        return (T) d.getCompleted();
    }

    private static void zipDir(File root, File zip) throws IOException {
        try (ZipOutputStream z = new ZipOutputStream(new java.io.BufferedOutputStream(new FileOutputStream(zip), 1 << 16))) {
            byte[] buf = new byte[1 << 16];
            File[] kids = root.listFiles();
            if (kids != null) for (File k : kids) addTree(z, k, k.getName(), buf);
        }
    }

    private static void addTree(ZipOutputStream z, File f, String path, byte[] buf) throws IOException {
        if (f.isDirectory()) {
            z.putNextEntry(new ZipEntry(path + "/"));
            z.closeEntry();
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) addTree(z, k, path + "/" + k.getName(), buf);
        } else {
            z.putNextEntry(new ZipEntry(path));
            try (InputStream in = new FileInputStream(f)) {
                int n;
                while ((n = in.read(buf)) > 0) z.write(buf, 0, n);
            }
            z.closeEntry();
        }
    }

    /** A manifest path made relative, with backslashes turned round; null for one that escapes. */
    @Nullable
    private static String safeRelative(String name) {
        if (name == null) return null;
        String rel = name.replace('\\', '/');
        while (rel.startsWith("/")) rel = rel.substring(1);
        if (rel.isEmpty() || rel.equals("..") || rel.startsWith("../") || rel.contains("/../")) return null;
        return rel;
    }

    /** A folder and file name from the mod's title. */
    static String safeName(String title) {
        String s = title == null ? "" : title.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
        if (s.length() > 60) s = s.substring(0, 60).trim();
        return s.isEmpty() ? "workshop" : s;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursive(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
