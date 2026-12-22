package com.udarmolota.syxdroid.fragments;

import android.annotation.SuppressLint;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.udarmolota.syxdroid.GogAuth;
import com.udarmolota.syxdroid.GogGameDownload;
import com.udarmolota.syxdroid.GogLibrary;
import com.udarmolota.syxdroid.LauncherActivity;
import com.udarmolota.syxdroid.R;

/**
 * Songs of Syx from GOG (ported from PriDroid's GOG screen, 2026-12-22): GOG's own login page in a
 * WebView (it handles the password, CAPTCHA and two-step checks; we only take the authorisation
 * code from the redirect, see {@link GogAuth}), then one button that downloads the game into
 * Download/SyxDroid ({@link GogGameDownload}), and an offer to make an instance from it.
 */
public class GogFragment extends Fragment implements GogGameDownload.Listener {
    private static final String TAG = "SyxDroid/GOG";

    private WebView web;
    private View signedInBlock;
    private Button btnDownload, btnCancel;
    private LinearProgressIndicator progress;
    private TextView status;
    /** The redirect fires for the page and its sub-resources: act on the first one only. */
    private boolean codeTaken;
    /** Loading www.gog.com once, so GOG gives us a www session cookie too (PriDroid). */
    private boolean establishingSession;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_gog, container, false);
    }

    @Override
    @SuppressLint("SetJavaScriptEnabled")   // GOG's login page does not work without it
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(v, savedInstanceState);
        GogLibrary.app = requireContext().getApplicationContext();
        web = v.findViewById(R.id.web_gog);
        signedInBlock = v.findViewById(R.id.block_gog_signed_in);
        btnDownload = v.findViewById(R.id.btn_gog_download);
        btnCancel = v.findViewById(R.id.btn_gog_cancel);
        progress = v.findViewById(R.id.pb_gog);
        status = v.findViewById(R.id.tv_gog_status);

        // Disclaimer card: collapsed; the header opens and closes it, the arrow follows (PriDroid).
        final TextView discHeader = v.findViewById(R.id.tv_gog_disclaimer_header);
        final View discText = v.findViewById(R.id.tv_gog_disclaimer_text);
        discHeader.setOnClickListener(x -> {
            boolean show = discText.getVisibility() != View.VISIBLE;
            discText.setVisibility(show ? View.VISIBLE : View.GONE);
            discHeader.setCompoundDrawablesWithIntrinsicBounds(0, 0,
                    show ? android.R.drawable.arrow_up_float : android.R.drawable.arrow_down_float, 0);
        });

        btnDownload.setOnClickListener(x -> GogGameDownload.get().start(requireContext()));
        btnCancel.setOnClickListener(x -> GogGameDownload.get().cancel());
        v.findViewById(R.id.btn_gog_sign_out).setOnClickListener(x -> {
            if (GogGameDownload.get().isRunning()) return;
            GogAuth.signOut();
            status.setText("");
            showSignedIn(false);
            codeTaken = false;
            web.loadUrl(GogAuth.authUrl());
        });

        if (GogAuth.isSignedIn()) {
            showSignedIn(true);
            return;
        }
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handle(request.getUrl().toString());
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                handle(url);   // the redirect may come as a plain navigation; handle() is idempotent
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (establishingSession && url != null && url.contains("gog.com")) finishSignIn();
            }
        });
        web.loadUrl(GogAuth.authUrl());
    }

    @Override
    public void onStart() {
        super.onStart();
        GogGameDownload.get().setListener(this);
    }

    @Override
    public void onStop() {
        GogGameDownload.get().clearListener(this);
        super.onStop();
    }

    private void showSignedIn(boolean signedIn) {
        signedInBlock.setVisibility(signedIn ? View.VISIBLE : View.GONE);
        web.setVisibility(signedIn ? View.GONE : View.VISIBLE);
    }

    /** True when the URL was the login callback and we took it. */
    private boolean handle(String url) {
        String code = GogAuth.codeFrom(url);
        if (code == null || codeTaken) return false;
        codeTaken = true;
        web.setVisibility(View.GONE);
        status.setText(R.string.gog_login_finishing);
        new Thread(() -> {
            String error = null;
            try {
                CookieManager.getInstance().flush();   // the tokens are useless without the cookies
                GogAuth.signInWithCode(code);
            } catch (Exception e) {
                Log.e(TAG, "sign-in failed", e);
                error = e.getMessage();
            }
            final String err = error;
            main.post(() -> {
                if (!isAdded()) return;
                if (err == null) establishSession();
                else status.setText(getString(R.string.gog_login_failed, err));
            });
        }, "syx-gog-token").start();
        return true;
    }

    /**
     * The library endpoints authorise by a www.gog.com cookie, which the OAuth flow never set: load one
     * www page so GOG makes the login a www session (PriDroid, 2026-09-14). If it never finishes, carry
     * on: GogAuth.cookieHeader() also sends the login-host cookies.
     */
    private void establishSession() {
        establishingSession = true;
        web.loadUrl("https://www.gog.com/account");
        status.postDelayed(() -> { if (establishingSession) finishSignIn(); }, 15000);
    }

    private void finishSignIn() {
        if (!establishingSession || !isAdded()) return;
        establishingSession = false;
        CookieManager.getInstance().flush();
        Toast.makeText(requireContext(), R.string.gog_login_ok, Toast.LENGTH_SHORT).show();
        showSignedIn(true);
        status.setText("");
    }

    // ---- GogGameDownload.Listener (main thread) ----

    @Override
    public void onGogStatus(String line, int percent, boolean running) {
        if (!isAdded()) return;
        status.setText(line);
        btnDownload.setEnabled(!running);
        btnCancel.setVisibility(running ? View.VISIBLE : View.GONE);
        progress.setVisibility(running ? View.VISIBLE : View.GONE);
        if (running) {
            if (percent < 0) {
                progress.setIndeterminate(true);
            } else {
                progress.setIndeterminate(false);
                progress.setProgressCompat(percent, true);
            }
        }
    }

    @Override
    public void onGogZip(Uri zip, String name) {
        if (!isAdded()) return;
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.steam_done_title)
                .setMessage(status.getText())
                .setPositiveButton(R.string.steam_create_instance, (d, w) -> {
                    if (getActivity() instanceof LauncherActivity)
                        ((LauncherActivity) getActivity()).createInstanceFromZip(zip);
                })
                .setNegativeButton(R.string.steam_later, null)
                .show();
    }

    @Override
    public void onDestroyView() {
        if (web != null) {
            web.stopLoading();
            web.setWebViewClient(new WebViewClient());
            web.destroy();
            web = null;
        }
        super.onDestroyView();
    }
}
