package com.udarmolota.syxdroid;

import android.util.Log;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * What this instance last had in sync with Steam Cloud: one small json per instance (ported from
 * RimDroid, 2026-12-21).
 *
 * A save that is in the cloud but not in this instance can mean two opposite things: the player
 * deleted it here (the deletion should travel to the cloud, as Steam does it), or it was never here
 * (it belongs to the PC or another instance and must be left alone). Only names recorded here are
 * ever considered for deletion, and only while they are missing locally. Losing this file is
 * harmless: the sync becomes additive-only, it never deletes more.
 *
 * Names are paths relative to the saves folder ("saves/AutoSave-….save", "profile/Titles2.txt").
 */
public final class CloudSyncState {

    private static final String TAG = "SyxDroid/CloudSync";
    private static final String FILE = "syx_cloud_sync.json";

    /** relative path -> SHA-1 (hex) of the copy both sides agreed on at the last sync. */
    private final Map<String, String> synced;
    private final File file;

    private CloudSyncState(File file, Map<String, String> synced) {
        this.file = file;
        this.synced = synced;
    }

    /** The record of an instance (an empty one when there is none yet, or it is unreadable). */
    public static CloudSyncState load(File instanceHome) {
        File f = new File(instanceHome, FILE);
        Map<String, String> m = new HashMap<>();
        if (f.isFile()) {
            try (java.io.Reader r = new java.io.InputStreamReader(
                    new java.io.FileInputStream(f), java.nio.charset.StandardCharsets.UTF_8)) {
                java.lang.reflect.Type t =
                        new com.google.gson.reflect.TypeToken<HashMap<String, String>>() {}.getType();
                Map<String, String> parsed = new com.google.gson.Gson().fromJson(r, t);
                if (parsed != null) m.putAll(parsed);
            } catch (Throwable t) {
                // A corrupt record never blocks a sync: "we know nothing" means nothing is deleted.
                Log.w(TAG, "unreadable sync state, starting fresh: " + t);
            }
        }
        return new CloudSyncState(f, m);
    }

    /** Names this instance is known to have had in sync with the cloud. */
    public Set<String> knownNames() { return synced.keySet(); }

    public void remember(String name, String sha1Hex) {
        if (name != null && sha1Hex != null) synced.put(name, sha1Hex);
    }

    public void forget(String name) { synced.remove(name); }

    public void save() {
        try (java.io.Writer w = new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(file), java.nio.charset.StandardCharsets.UTF_8)) {
            new com.google.gson.Gson().toJson(synced, w);
        } catch (Throwable t) {
            // Best effort: a record we failed to write just makes the next sync additive-only.
            Log.w(TAG, "could not write sync state: " + t);
        }
    }
}
