package com.udarmolota.syxdroid.fragments;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.method.ScrollingMovementMethod;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.udarmolota.syxdroid.CloudSyncState;
import com.udarmolota.syxdroid.DownloadKeepAliveService;
import com.udarmolota.syxdroid.R;
import com.udarmolota.syxdroid.SteamCloudSaves;
import com.udarmolota.syxdroid.SteamLogin;
import com.udarmolota.syxdroid.game.GameInstance;
import com.udarmolota.syxdroid.game.GameInstanceManager;

import java.io.File;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Steam Cloud saves (ported from RimDroid, 2026-12-21): move saves between an instance and the copy
 * Steam keeps in sync with a PC. The sign-in is the remembered one, or login and password with
 * "Remember".
 *
 * No per-file picking: getting saves fetches everything that differs in one connection into a
 * scratch folder and then hangs up; only afterwards, offline, are the files moved into the saves
 * folder, asking only where one exists already. Sending mirrors that: new files go up silently,
 * replacements are asked about once. Choosing files up front would hold the Steam session open while
 * the player thinks (the connection dies when the app goes to the background).
 */
public class CloudSavesFragment extends Fragment {

    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextInputEditText etUser, etPass;
    private CheckBox cbRemember;
    private Spinner spInstance;
    private Button btnGo;
    private TextView goNote, log;
    private ProgressBar progress;

    private List<GameInstance> instances;
    private boolean pullDirection = true;   // true = from the cloud, false = to the cloud

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_cloud_saves, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        etUser = view.findViewById(R.id.et_cloud_user);
        etPass = view.findViewById(R.id.et_cloud_pass);
        cbRemember = view.findViewById(R.id.cb_cloud_remember);
        spInstance = view.findViewById(R.id.sp_cloud_instance);
        btnGo = view.findViewById(R.id.btn_cloud_go);
        goNote = view.findViewById(R.id.tv_cloud_go_note);
        progress = view.findViewById(R.id.pb_cloud);
        log = view.findViewById(R.id.tv_cloud_log);
        log.setMovementMethod(new ScrollingMovementMethod());

        // Position 0 is a prompt, never a real instance: a preselected one invites moving saves in or
        // out of the wrong game without ever looking at the spinner.
        instances = GameInstanceManager.requireSingleton().getInstances();
        List<String> names = new ArrayList<>();
        names.add(getString(instances.isEmpty() ? R.string.cloud_saves_no_instances : R.string.cloud_saves_choose_instance));
        for (GameInstance gi : instances) names.add(gi.getName());
        spInstance.setAdapter(new ArrayAdapter<>(requireContext(), android.R.layout.simple_spinner_dropdown_item, names));

        MaterialButtonToggleGroup toggle = view.findViewById(R.id.toggle_cloud_dir);
        toggle.check(R.id.btn_dir_pull);
        toggle.addOnButtonCheckedListener((g, checkedId, isChecked) -> {
            if (!isChecked) return;
            pullDirection = checkedId == R.id.btn_dir_pull;
            btnGo.setText(pullDirection ? R.string.cloud_saves_pull : R.string.cloud_saves_push);
            goNote.setText(pullDirection ? R.string.cloud_saves_pull_note : R.string.cloud_saves_push_note);
        });
        btnGo.setOnClickListener(v -> onGo());
    }

    @Override
    public void onResume() {
        super.onResume();
        refreshLogin();
    }

    /** The sign-in fields, or the remembered account in their place. */
    private void refreshLogin() {
        View v = getView();
        if (v == null) return;
        SteamLogin saved = SteamLogin.saved(requireContext().getApplicationContext());
        int fields = saved == null ? View.VISIBLE : View.GONE;
        v.findViewById(R.id.til_cloud_user).setVisibility(fields);
        v.findViewById(R.id.til_cloud_pass).setVisibility(fields);
        cbRemember.setVisibility(fields);
        v.findViewById(R.id.row_cloud_saved).setVisibility(saved == null ? View.GONE : View.VISIBLE);
        ((TextView) v.findViewById(R.id.tv_cloud_saved_account)).setText(saved == null ? "" : saved.accountName());
    }

    private GameInstance chosenInstance() {
        int pos = spInstance.getSelectedItemPosition();
        return (pos >= 1 && pos <= instances.size()) ? instances.get(pos - 1) : null;
    }

    /** Songs of Syx's saves folder, the one Steam Cloud syncs (songsofsyx/saves/, recursive). */
    private static File savesDirOf(GameInstance gi) {
        return new File(gi.getHomePath(), ".local/share/songsofsyx/saves");
    }

    /** Where the cloud copy lands before anything touches the real saves. */
    private File pullTempDir(GameInstance gi) {
        return new File(requireContext().getCacheDir(), "cloud_pull/" + gi.getName());
    }

    private void onGo() {
        GameInstance gi = chosenInstance();
        if (gi == null) {
            Toast.makeText(requireContext(), R.string.cloud_saves_choose_instance_first, Toast.LENGTH_SHORT).show();
            return;
        }
        Context app = requireContext().getApplicationContext();
        SteamLogin login = SteamLogin.saved(app);
        if (login == null) {
            String u = text(etUser), p = etPass.getText() == null ? "" : etPass.getText().toString();
            if (u.isEmpty() || p.isEmpty()) {
                Toast.makeText(requireContext(), R.string.cloud_saves_need_login, Toast.LENGTH_SHORT).show();
                return;
            }
            login = SteamLogin.credentials(app, u, p, cbRemember.isChecked());
            etPass.setText("");   // handed over once; nothing keeps it on this page
        }
        busy(true);
        log.setText("");
        File saves = savesDirOf(gi);
        if (pullDirection) {
            final File temp = pullTempDir(gi);
            new Thread(SteamCloudSaves.forPull(login, saves, temp, new Callbacks() {
                @Override public void onDone(String message, boolean ok) {
                    ui.post(() -> {
                        appendLog("— " + message);
                        refreshLogin();
                        // The connection is closed by now: place the files at leisure.
                        placeAll(temp, saves, CloudSyncState.load(new File(gi.getHomePath())));
                    });
                }
            }), "syx-cloud-pull").start();
        } else {
            new Thread(SteamCloudSaves.forPush(login, saves, new File(gi.getHomePath()), new Callbacks()),
                    "syx-cloud-push").start();
        }
    }

    // ===== placing: offline, after the Steam session is gone =====

    /** Move every downloaded file into the saves folder, asking only where it exists already. */
    private void placeAll(File temp, File savesDir, CloudSyncState state) {
        List<String> pending = new ArrayList<>();
        listTree(temp, "", pending);
        if (pending.isEmpty()) { busy(false); return; }
        placeNext(temp, pending, 0, savesDir, state, new int[]{0, 0});   // {copied, kept}
    }

    /** One file at a time: a clash needs an answer before the next one is touched. */
    private void placeNext(File temp, List<String> pending, int i, File savesDir, CloudSyncState state, int[] tally) {
        if (!isAdded()) return;
        if (i >= pending.size()) {
            state.save();   // what now matches the cloud
            SteamCloudSavesHelper.deleteTree(temp);
            appendLog(getString(R.string.cloud_saves_place_done, tally[0], tally[1]));
            busy(false);
            return;
        }
        String name = pending.get(i);
        File src = new File(temp, name);
        File dest = new File(savesDir, name);
        if (!dest.exists()) {
            copyInto(src, dest, name, tally, state);
            placeNext(temp, pending, i + 1, savesDir, state, tally);
            return;
        }
        // The same file on both sides: both dates, and the player decides, as Steam asks. No "keep
        // both": Songs of Syx finds its saves by their file names, a renamed copy would be lost.
        boolean cloudNewer = src.lastModified() > dest.lastModified();
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(getString(R.string.cloud_saves_clash_title, name))
                .setMessage(getString(R.string.cloud_saves_clash_msg,
                        fmtDate(dest.lastModified()), fmtDate(src.lastModified()),
                        getString(cloudNewer ? R.string.cloud_saves_clash_cloud_newer : R.string.cloud_saves_clash_local_newer)))
                .setCancelable(false)
                .setPositiveButton(R.string.cloud_saves_clash_replace, (d, w) -> {
                    copyInto(src, dest, name, tally, state);
                    placeNext(temp, pending, i + 1, savesDir, state, tally);
                })
                .setNegativeButton(R.string.cloud_saves_clash_keep, (d, w) -> {
                    // Left different on purpose: no record, so it is never taken later for "deleted
                    // here" and removed from the cloud.
                    state.forget(name);
                    appendLog(getString(R.string.cloud_saves_log_kept, name));
                    tally[1]++;
                    placeNext(temp, pending, i + 1, savesDir, state, tally);
                })
                .show();
    }

    /** One downloaded file into place; the record says this name now holds exactly the cloud copy. */
    private void copyInto(File src, File dest, String name, int[] tally, CloudSyncState state) {
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            appendLog("FAILED " + name + ": cannot create " + parent);
            return;
        }
        try (java.io.FileInputStream in = new java.io.FileInputStream(src);
             java.io.FileOutputStream out = new java.io.FileOutputStream(dest)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        } catch (Throwable t) {
            appendLog("FAILED " + name + ": " + t);
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        dest.setLastModified(src.lastModified());   // the cloud's date, for later comparisons
        tally[0]++;
        appendLog(getString(R.string.cloud_saves_log_placed, name));
        state.remember(name, SteamCloudSaves.sha1Hex(dest));
    }

    private static void listTree(File dir, String prefix, List<String> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) listTree(k, prefix + k.getName() + "/", out);
            else if (k.isFile()) out.add(prefix + k.getName());
        }
    }

    // ===== Steam =====

    private class Callbacks implements SteamCloudSaves.Listener {
        /** Sending would replace these on the PC: ask once, with both dates. */
        @Override
        public CompletableFuture<Integer> resolvePushConflicts(List<SteamCloudSaves.CloudFile> clashes) {
            final CompletableFuture<Integer> fut = new CompletableFuture<>();
            ui.post(() -> {
                if (!isAdded()) { fut.complete(SteamCloudSaves.PUSH_CANCEL); return; }
                GameInstance gi = chosenInstance();
                File saves = gi == null ? null : savesDirOf(gi);
                StringBuilder sb = new StringBuilder();
                for (SteamCloudSaves.CloudFile cf : clashes) {
                    File local = saves == null ? null : new File(saves, cf.name);
                    sb.append("\n• ").append(cf.name)
                      .append("\n   ").append(getString(R.string.cloud_saves_clash_in_cloud, fmtDate(cf.timestampMs)));
                    if (local != null && local.isFile())
                        sb.append("\n   ").append(getString(R.string.cloud_saves_clash_on_phone, fmtDate(local.lastModified())));
                }
                new MaterialAlertDialogBuilder(requireContext())
                        .setTitle(R.string.cloud_saves_push_confirm_title)
                        .setMessage(getString(R.string.cloud_saves_push_confirm_replace, sb.toString()))
                        .setCancelable(false)
                        .setPositiveButton(R.string.cloud_saves_push_replace, (d, w) -> fut.complete(SteamCloudSaves.PUSH_REPLACE))
                        .setNeutralButton(R.string.cloud_saves_push_only_new, (d, w) -> fut.complete(SteamCloudSaves.PUSH_ONLY_NEW))
                        .setNegativeButton(android.R.string.cancel, (d, w) -> fut.complete(SteamCloudSaves.PUSH_CANCEL))
                        .show();
            });
            return fut;
        }

        @Override
        public CompletableFuture<String> requestSteamGuardCode(boolean prevWrong, String email) {
            final CompletableFuture<String> fut = new CompletableFuture<>();
            ui.post(() -> {
                if (!isAdded()) { fut.complete(""); return; }
                final android.widget.EditText et = new android.widget.EditText(requireContext());
                et.setHint(email != null ? getString(R.string.steam_guard_email, email) : getString(R.string.steam_guard_app));
                et.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
                new MaterialAlertDialogBuilder(requireContext())
                        .setTitle(prevWrong ? R.string.steam_guard_wrong : R.string.steam_guard_title)
                        .setView(et)
                        .setCancelable(false)
                        .setPositiveButton(android.R.string.ok, (d, w) -> fut.complete(et.getText().toString().trim()))
                        .show();
            });
            return fut;
        }

        @Override public void onProgress(String message) { ui.post(() -> appendLog(message)); }

        @Override public void onDone(String message, boolean ok) {
            ui.post(() -> {
                appendLog("— " + message);
                refreshLogin();
                busy(false);
            });
        }
    }

    private void busy(boolean b) {
        if (!isAdded()) return;
        progress.setVisibility(b ? View.VISIBLE : View.GONE);
        btnGo.setEnabled(!b);
        // Foreground-service priority for the whole transfer: Android freezes an app in the background
        // and its Steam connection with it, and signing in sends the player to Steam Mobile.
        Context app = requireContext().getApplicationContext();
        try {
            if (b) DownloadKeepAliveService.start(app, getString(R.string.cloud_saves_keepalive));
            else DownloadKeepAliveService.stop(app);
        } catch (Throwable ignored) {}
    }

    private static String text(TextInputEditText e) {
        return e.getText() == null ? "" : e.getText().toString().trim();
    }

    private static String fmtDate(long ms) {
        if (ms <= 0) return "?";
        return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(ms));
    }

    /** One more line, kept scrolled to the bottom so it never looks frozen. */
    private void appendLog(String line) {
        if (!isAdded() || log == null) return;
        log.append(line + "\n");
        final int scroll = log.getLayout() == null ? 0 : log.getLayout().getLineTop(log.getLineCount()) - log.getHeight();
        if (scroll > 0) log.scrollTo(0, scroll);
    }

    /** Access to the package-private cleanup helper. */
    private static final class SteamCloudSavesHelper {
        static void deleteTree(File f) {
            if (f == null || !f.exists()) return;
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }
}
