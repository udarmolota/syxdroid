package com.udarmolota.syxdroid;

import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.text.Html;
import android.text.SpannableString;
import android.text.method.LinkMovementMethod;
import android.text.util.Linkify;
import android.util.Log;
import android.view.View;
import android.view.WindowInsets;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import androidx.core.text.HtmlCompat;
import androidx.navigation.NavController;
import androidx.navigation.Navigation;
import androidx.navigation.ui.AppBarConfiguration;
import androidx.navigation.ui.NavigationUI;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.udarmolota.syxdroid.databinding.ActivityLauncherBinding;
import com.udarmolota.syxdroid.game.GameInstance;
import com.udarmolota.syxdroid.game.GameInstanceManager;
import com.udarmolota.syxdroid.input.AbstractControlElement;
import com.udarmolota.syxdroid.input.ControlElementDescription;
import com.udarmolota.syxdroid.input.GamepadManager;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class LauncherActivity extends AppCompatActivity {
    private static final String LOG_TAG = LauncherActivity.class.getName();
    ActivityLauncherBinding binding;
    private NavController navController;
    private AppBarConfiguration appBarConfiguration;
    private boolean inited = false;

    /**
     * New instance, as in RimDroid: "+" opens the file picker, the player picks the game zip, done.
     * The instance gets the next free name (SyxGame.createInstanceFromZip) and the import shows its
     * progress on the home page.
     */
    private final androidx.activity.result.ActivityResultLauncher<String[]> pickGameZip =
            registerForActivityResult(new androidx.activity.result.contract.ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null) return;
                createInstanceFromZip(uri);
            });

    /** Opens the file picker for a zip of the game; the pick becomes a new instance. */
    public void pickGameZip() {
        // Some file managers label zips application/x-zip-compressed.
        pickGameZip.launch(new String[]{"application/zip", "application/x-zip-compressed", "application/x-zip"});
    }

    /** A new instance from this zip; back to the home page, where the import's progress shows. */
    public void createInstanceFromZip(@NonNull Uri zip) {
        if (SyxGame.createInstanceFromZip(this, zip) == null) return;
        if (navController != null) navController.popBackStack(R.id.launcher_fragment, false);
    }
    /** The bottom bar's pages (menu_bottom_nav.xml): top level, and the only screens showing the bar. */
    private static final int[] BOTTOM_NAV_DESTINATIONS = {
            R.id.launcher_fragment, R.id.download_fragment, R.id.workshop_fragment,
            R.id.transfer_fragment, R.id.projects_fragment};

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        EdgeToEdge.enable(this);

        super.onCreate(savedInstanceState);

        binding = ActivityLauncherBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        // >>> ensure custom mapping is loaded at app start <<<
        GamepadManager.loadCustomMapping(this);

        binding.appbarLayout.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @NonNull
            @Override
            public WindowInsets onApplyWindowInsets(@NonNull View v, @NonNull WindowInsets windowInsets) {
                Insets insets = windowInsets.getInsets(WindowInsets.Type.systemBars());
                // With the bottom bar shown, the bar itself takes the navigation-bar inset
                // (paddingBottomSystemWindowInsets), so its colour runs under the system buttons.
                boolean barShown = binding.bottomNav.getVisibility() == View.VISIBLE;
                v.setPadding(
                        v.getPaddingLeft(),
                        insets.top,
                        v.getPaddingRight(),
                        barShown ? 0 : insets.bottom
                );

                return windowInsets;
            }
        });

        // Pad the drawer's bottom by the system bar height so the bottom icon row + line aren't
        // hidden behind the navigation bar / gesture area.
        binding.drawerContainer.setOnApplyWindowInsetsListener((v, windowInsets) -> {
            Insets insets = windowInsets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(), insets.bottom);
            return windowInsets;
        });

        setSupportActionBar(binding.appbar);

        // The launcher is SyxDroid's front door (the app icon opens it, like RimDroid), so the
        // drawer is open for business: the openable layout gives the hamburger on the home screen.
        // Deephall had it locked shut; its entries are still Zomdroid's and get redone later.
        // The bottom bar's pages are all top level: the hamburger on each, no back arrow.
        appBarConfiguration = new AppBarConfiguration.Builder(BOTTOM_NAV_DESTINATIONS)
                .setOpenableLayout(binding.drawerLayout)
                .build();
        binding.drawerLayout.setDrawerLockMode(androidx.drawerlayout.widget.DrawerLayout.LOCK_MODE_UNLOCKED);

        navController = Navigation.findNavController(this, R.id.nav_host_fragment);
        NavigationUI.setupActionBarWithNavController(this, navController, appBarConfiguration);
        NavigationUI.setupWithNavController(binding.launcherNv, navController);
        NavigationUI.setupWithNavController(binding.bottomNav, navController);
        // The bottom bar only on its own pages (as in RimDroid): elsewhere it would eat height.
        navController.addOnDestinationChangedListener((c, dest, args) -> {
            boolean main = false;
            for (int d : BOTTOM_NAV_DESTINATIONS) if (d == dest.getId()) main = true;
            if ((binding.bottomNav.getVisibility() == View.VISIBLE) != main) {
                binding.bottomNav.setVisibility(main ? View.VISIBLE : View.GONE);
                binding.appbarLayout.requestApplyInsets();   // move the bottom inset to the bar or back
            }
        });

        binding.launcherNv.setNavigationItemSelectedListener(item -> {
            if (item.getItemId() == R.id.action_new_instance) {
                binding.drawerLayout.close();
                pickGameZip();
                return true;
            } else if (item.getItemId() == R.id.action_mods) {
                binding.drawerLayout.close();
                navController.navigate(R.id.action_open_mods);
                return true;
            } else if (item.getItemId() == R.id.action_open_gog) {
                binding.drawerLayout.close();
                navController.navigate(R.id.action_open_gog);
                return true;
            } else if (item.getItemId() == R.id.action_open_cloud_saves) {
                binding.drawerLayout.close();
                navController.navigate(R.id.action_open_cloud_saves);
                return true;
            } else if (item.getItemId() == R.id.action_open_steam_account) {
                binding.drawerLayout.close();
                navController.navigate(R.id.action_open_steam_account);
                return true;
            } else if (item.getItemId() == R.id.action_open_controls_editor) {
                binding.drawerLayout.close();
                openControlsEditor();
                return true;
            } else if (item.getItemId() == R.id.action_open_gamepad_mapper) {
                // Navigate to gamepad mapper using NavController
                binding.drawerLayout.close();
                navController.navigate(R.id.action_open_gamepad_mapper);
                return true;
            } else if (item.getItemId() == R.id.action_install_controls) {
                binding.drawerLayout.close();
                navController.navigate(R.id.action_install_controls);
                return true;
            } else if (item.getItemId() == R.id.action_bug_report) {
                // One screen with both ways to send: by email or saved to a file (BugReportFragment)
                binding.drawerLayout.close();
                navController.navigate(R.id.action_open_bug_report);
                return true;
        }

        binding.drawerLayout.close();

            return NavigationUI.onNavDestinationSelected(item, navController)
                    || super.onOptionsItemSelected(item);
        });

        // Bottom icon row (Wiki / Donate / Reddit / Version) — icons only, pinned to drawer bottom.
        binding.navBottomWiki.setOnClickListener(v -> {
            binding.drawerLayout.close();
            navController.navigate(R.id.action_open_wiki_fragment);
        });
        binding.navBottomDonate.setOnClickListener(v -> showDonateDialog());
        binding.navBottomReddit.setOnClickListener(v -> showRedditDialog());
        binding.navBottomVersion.setOnClickListener(v -> checkForUpdate());
        binding.navBottomRimdroid.setOnClickListener(v -> showRimDroidDialog());

        // The daily update check (maybeDailyUpdateCheck) is off in Deephall: it compares this
        // build with Zomdroid's releases, and its badge sits in the hidden drawer.

        // Only on a fresh start: a recreated launcher is already where the shortcut took it.
        if (savedInstanceState == null) handleShortcutAction(getIntent());
    }

    // ---- App icon shortcuts -----------------------------------------------------

    // The standalone Deephall app hides this launcher; these are its ways back in, from the app
    // icon's long-press menu (res/xml/shortcuts.xml in the debug source set).
    public static final String ACTION_OPEN_SETTINGS = "com.udarmolota.syxdroid.action.OPEN_SETTINGS";
    public static final String ACTION_SEND_BUG_REPORT = "com.udarmolota.syxdroid.action.SEND_BUG_REPORT";
    public static final String ACTION_OPEN_TRANSFER = "com.udarmolota.syxdroid.action.OPEN_TRANSFER";

    private void handleShortcutAction(Intent intent) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_OPEN_SETTINGS.equals(action)) {
            // The settings of the first instance - renderer, resolution, JVM arguments. With no
            // instance yet there are none: the launcher's home screen offers New instance instead.
            java.util.List<com.udarmolota.syxdroid.game.GameInstance> all =
                    GameInstanceManager.requireSingleton().getInstances();
            if (all.isEmpty()) return;
            String first = all.get(0).getName();
            // Posted: the navigation graph is attached once the host fragment is created.
            binding.getRoot().post(() -> {
                Bundle args = new Bundle();
                args.putString(com.udarmolota.syxdroid.fragments.SettingsFragment.ARG_INSTANCE, first);
                navController.navigate(R.id.action_open_instance_settings, args);
            });
        } else if (ACTION_SEND_BUG_REPORT.equals(action)) {
            // The Report a bug screen: by email or saved to a file
            binding.getRoot().post(() -> navController.navigate(R.id.action_open_bug_report));
        } else if (ACTION_OPEN_TRANSFER.equals(action)) {
            // Saves, settings, controls and mods import / export. Picked as the bottom bar's tab,
            // not navigated to over Home: the bar restores each tab's own stack, and a page pushed
            // over Home came back with it on every tap of Home, so the bar seemed dead.
            binding.getRoot().post(() -> binding.bottomNav.setSelectedItemId(R.id.transfer_fragment));
        }
    }

    private void showDonateDialog() {
        final SpannableString s = new SpannableString(getString(R.string.donate_message));
        Linkify.addLinks(s, Linkify.WEB_URLS);
        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialog_title_donate)
                .setMessage(s)
                .setPositiveButton(getString(R.string.dialog_button_ok), null)
                .create();
        dialog.show();
        TextView messageView = dialog.findViewById(android.R.id.message);
        if (messageView != null) messageView.setMovementMethod(LinkMovementMethod.getInstance());
    }

    /** Same shape as the Reddit and Support dialogs: a sentence and a tappable link, no browser jump. */
    private void showRimDroidDialog() {
        final SpannableString s = new SpannableString(getString(R.string.rimdroid_dialog_message));
        Linkify.addLinks(s, Linkify.WEB_URLS);
        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.rimdroid_dialog_title)
                .setMessage(s)
                .setPositiveButton(getString(R.string.dialog_button_ok), null)
                .create();
        dialog.show();
        TextView messageView = dialog.findViewById(android.R.id.message);
        if (messageView != null) messageView.setMovementMethod(LinkMovementMethod.getInstance());
    }

    private void showRedditDialog() {
        final SpannableString s = new SpannableString(getString(R.string.reddit_message));
        Linkify.addLinks(s, Linkify.WEB_URLS);
        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.reddit_dialog_title)
                .setMessage(s)
                .setPositiveButton(getString(R.string.dialog_button_ok), null)
                .create();
        dialog.show();
        TextView messageView = dialog.findViewById(android.R.id.message);
        if (messageView != null) messageView.setMovementMethod(LinkMovementMethod.getInstance());
    }

    @Override
    public boolean onSupportNavigateUp() {
        return NavigationUI.navigateUp(navController, appBarConfiguration)
                || super.onSupportNavigateUp();
    }

    private void checkForUpdate() {
        new Thread(() -> {
            try {
                JSONObject json = fetchLatestRelease();
                String latestTag = json.getString("tag_name"); // "v1.4.1"
                String releaseUrl = json.getString("html_url");
                String latest = latestTag.startsWith("v") ? latestTag.substring(1) : latestTag;
                String current = BuildConfig.VERSION_NAME;

                // Keep the daily-check badge state in sync with whatever the manual check just saw.
                LauncherPreferences.requireSingleton().setLatestSeenTag(latestTag);

                runOnUiThread(() -> { showVersionDialog(current, latest, releaseUrl); refreshUpdateBadge(); });

            } catch (Exception e) {
                runOnUiThread(() -> showVersionDialog(BuildConfig.VERSION_NAME, null, null));
            }
        }).start();
    }

    private static JSONObject fetchLatestRelease() throws Exception {
        URL url = new URL("https://api.github.com/repos/udarmolota/syxdroid/releases/latest");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);

        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) sb.append(line);
        }
        return new JSONObject(sb.toString());
    }

    // ---- Update badge (GitHub icon), checked at most once a day --------------

    /** True only if the seen GitHub tag is STRICTLY NEWER than the installed version. A plain
     *  "differs" check would falsely badge dev builds that run ahead of the public release. */
    private boolean updateAvailable() {
        String tag = LauncherPreferences.requireSingleton().getLatestSeenTag();
        if (tag == null || tag.trim().isEmpty()) return false;
        return compareVersions(tag.replaceFirst("^[vV]", ""), BuildConfig.VERSION_NAME) > 0;
    }

    /** Compare dotted version strings numerically ("1.4.10" > "1.4.3"). >0 if a is newer than b. */
    private static int compareVersions(String a, String b) {
        String[] pa = a.split("[.\\-+ ]"), pb = b.split("[.\\-+ ]");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int x = i < pa.length ? parseIntSafe(pa[i]) : 0;
            int y = i < pb.length ? parseIntSafe(pb[i]) : 0;
            if (x != y) return Integer.compare(x, y);
        }
        return 0;
    }

    /**
     * Leading digits of a version component, ignoring any suffix: "7v5" -> 7, "8-rc1" -> 8, "" -> 0.
     *
     * Test builds are named with a suffix ("1.4.7v4", "1.4.7v5"). A strict parseInt threw on the
     * last component, the exception was swallowed as 0, and the whole build compared as 1.4.0 —
     * older than any published release. That is why every tester build showed the update badge
     * against the v1.4.7 tag regardless of its number, and why lowering 1.4.8 to 1.4.7v5 did not
     * help: the suffix, not the number, was the problem.
     */
    private static int parseIntSafe(String s) {
        if (s == null) return 0;
        String t = s.trim();
        int end = 0;
        while (end < t.length() && Character.isDigit(t.charAt(end))) end++;
        if (end == 0) return 0;
        try { return Integer.parseInt(t.substring(0, end)); } catch (Exception e) { return 0; }
    }

    private void refreshUpdateBadge() {
        View dot = findViewById(R.id.update_badge);
        if (dot != null) dot.setVisibility(updateAvailable() ? View.VISIBLE : View.GONE);
    }

    /**
     * Once per day, on launcher start, ask GitHub for the latest release and remember it so the
     * drawer can badge the GitHub icon. The attempt DAY is recorded before the network call, so a
     * phone with no internet still tries at most once a day. The stored tag is compared against the
     * live installed version in {@link #updateAvailable()}, so the badge clears itself after an update.
     */
    private void maybeDailyUpdateCheck() {
        refreshUpdateBadge(); // reflect whatever we already know, every start
        LauncherPreferences lp = LauncherPreferences.requireSingleton();
        String today = new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
                .format(new java.util.Date());
        if (today.equals(lp.getUpdateCheckDay())) return; // already tried today
        lp.setUpdateCheckDay(today);                       // count the attempt now (even if it fails)

        new Thread(() -> {
            try {
                String tag = fetchLatestRelease().getString("tag_name");
                lp.setLatestSeenTag(tag);
                runOnUiThread(this::refreshUpdateBadge);
            } catch (Exception ignored) {
                // offline/failed — try again tomorrow
            }
        }, "zd-daily-update-check").start();
    }

    // ---- Bug report -------------------------------------------------------------

    /**
     * Opens the controls editor straight away, as in RimDroid: one instance is taken as is, several
     * are offered in a dialog. No intermediate screen.
     */
    /** A picture saved earlier as the editor's background (the old editor start screen saved it). */
    private static final String EDITOR_BACKGROUND_FILENAME = "editor_background.jpg";

    public void openControlsEditor() {
        java.util.List<GameInstance> instances =
                new java.util.ArrayList<>(GameInstanceManager.requireSingleton().getInstances());
        if (instances.isEmpty()) {
            Toast.makeText(this, R.string.no_instances, Toast.LENGTH_SHORT).show();
            return;
        }
        if (instances.size() == 1) {
            openControlsEditor(instances.get(0));
            return;
        }
        String[] names = new String[instances.size()];
        for (int i = 0; i < instances.size(); i++) names[i] = instances.get(i).getName();
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.controls_editor_pick_instance)
                .setItems(names, (d, which) -> openControlsEditor(instances.get(which)))
                .setNegativeButton(R.string.dialog_button_cancel, null)
                .show();
    }

    /** Opens the editor for this instance, over the background picture saved earlier if there is one. */
    public void openControlsEditor(GameInstance instance) {
        Intent intent = new Intent(this, ControlsEditorActivity.class);
        intent.putExtra(ControlsEditorActivity.EXTRA_INSTANCE_NAME, instance.getName());
        File bg = new File(instance.getHomePath(),
                "game/controls/" + EDITOR_BACKGROUND_FILENAME);
        if (bg.isFile()) intent.putExtra(ControlsEditorActivity.EXTRA_BACKGROUND_PATH, bg.getAbsolutePath());
        startActivity(intent);
    }

    /**
     * Open the user's email app pre-filled with a bug report — with the same log bundle that
     * "Export logs" produces attached, so a report arrives diagnosable. Building the zip can touch
     * multi-MB console.txt/native.log, so it runs off the UI thread; the email intent fires once
     * it's ready. If there's no instance (nothing to log) it falls back to a text-only mailto.
     */
    private void sendBugReport() {
        final java.util.Date now = new java.util.Date();
        final String date = new java.text.SimpleDateFormat("ddMMyyyy", java.util.Locale.US).format(now);
        final String device = "Device: " + Build.MANUFACTURER + " " + Build.MODEL
                + "\nAndroid: " + Build.VERSION.RELEASE
                + "\nZomdroid: " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")";

        java.util.List<GameInstance> instances = GameInstanceManager.requireSingleton().getInstances();
        // No instance is the hottest report, not the empty one: it is the user whose install is
        // failing. The launcher-level logcat capture exists without any instance and is exactly
        // where that failure landed, so the zip is still built - from whatever there is.
        if (instances.isEmpty()) { buildAndSendBugReport(date, device, null); return; }

        // More than one instance: ask which game the report is about. This used to take
        // instances.get(0) silently, so a player reporting a Build 42 bug shipped Build 41 logs -
        // and neither he nor we could tell until the mismatch surfaced mid-investigation. The
        // reporter is the one person who knows which game just misbehaved; one tap collects it.
        if (instances.size() > 1) {
            String[] names = new String[instances.size()];
            for (int i = 0; i < instances.size(); i++) names[i] = instances.get(i).getName();
            new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.bug_report_pick_instance)
                    .setItems(names, (d, which) ->
                            buildAndSendBugReport(date, device, instances.get(which)))
                    .setNegativeButton(R.string.dialog_button_cancel, null)
                    .show();
            return;
        }
        buildAndSendBugReport(date, device, instances.get(0));
    }

    private void buildAndSendBugReport(String date, String device, GameInstance instance) {
        // Distinct timestamp for the zip name (adds time-of-day) so a tester sending several
        // reports in one sitting doesn't overwrite the same report zip attachment.
        final String timestamp = new java.text.SimpleDateFormat("ddMMyyyy_HHmm", java.util.Locale.US).format(new java.util.Date());
        Toast.makeText(this, R.string.bug_report_preparing, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            Uri attach = null;
            try {
                File dir = new File(getCacheDir(), "reports");
                if (dir.isDirectory() || dir.mkdirs()) {
                    File zip = new File(dir, "deephall_report_" + timestamp + ".zip");
                    try (OutputStream out = new FileOutputStream(zip)) {
                        InstallerService.writeLogReportZip(instance, out);
                    }
                    if (zip.length() > 0)
                        attach = androidx.core.content.FileProvider.getUriForFile(
                                this, BuildConfig.APPLICATION_ID + ".fileprovider", zip);
                }
            } catch (Throwable t) { attach = null; } // no logs → still send the text report
            final Uri fAttach = attach;
            runOnUiThread(() -> startBugReportEmail(date, device, fAttach));
        }).start();
    }

    private void startBugReportEmail(String date, String device, Uri attachment) {
        String[] to = { getString(R.string.bug_report_email) };
        String subject = getString(R.string.bug_report_subject, date);
        String body = getString(R.string.bug_report_body, device);
        Intent i;
        if (attachment != null) {
            // ACTION_SEND carries an attachment (mailto/SENDTO can't). A chooser lets the user pick
            // their mail app; to/subject/body/zip are all prefilled.
            i = new Intent(Intent.ACTION_SEND);
            i.setType("application/zip");
            i.putExtra(Intent.EXTRA_EMAIL, to);
            i.putExtra(Intent.EXTRA_SUBJECT, subject);
            i.putExtra(Intent.EXTRA_TEXT, body);
            i.putExtra(Intent.EXTRA_STREAM, attachment);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try { startActivity(Intent.createChooser(i, getString(R.string.nav_bug_report))); return; }
            catch (android.content.ActivityNotFoundException ignored) { /* fall through to mailto */ }
        }
        // No attachment (or no app took the SEND) → plain mailto, text only.
        i = new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"));
        i.putExtra(Intent.EXTRA_EMAIL, to);
        i.putExtra(Intent.EXTRA_SUBJECT, subject);
        i.putExtra(Intent.EXTRA_TEXT, body);
        try {
            startActivity(i);
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(this, R.string.bug_report_no_mail, Toast.LENGTH_LONG).show();
        }
    }

    private void showVersionDialog(String current, String latest, String releaseUrl) {
        String message;
        if (latest == null) {
            message = getString(R.string.version_check_error, current);
        } else {
            // Numeric compare, not equals(): a dev build that runs ahead of the published release
            // differs from it but is not behind it, and telling the user to "update" to an older
            // release is worse than saying nothing. Same comparison the badge uses, so the dialog
            // and the badge can no longer contradict each other.
            int cmp = compareVersions(latest, current);
            if (cmp > 0) {
                message = getString(R.string.version_check_update_available, current, latest, releaseUrl);
            } else if (cmp == 0) {
                message = getString(R.string.version_check_up_to_date, current);
            } else {
                message = getString(R.string.version_check_ahead_of_release, current, latest);
            }
        }

        // Attribution for third-party artwork lives here rather than in the legal notice: that one
        // is shown once, on first launch, and never again, while a CC BY credit has to stay
        // reachable. This dialog is the app's de facto About screen - it sits behind the GitHub
        // icon and can be opened any time.
        message += "\n\n" + getString(R.string.credits_third_party);

        SpannableString s = new SpannableString(message);
        Linkify.addLinks(s, Linkify.WEB_URLS);
        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.version_check_title)
                .setMessage(s)
                .setPositiveButton(R.string.dialog_button_ok, null)
                .create();
        dialog.show();
        TextView messageView = dialog.findViewById(android.R.id.message);
        if (messageView != null) {
            messageView.setMovementMethod(LinkMovementMethod.getInstance());
        }
    }
}
