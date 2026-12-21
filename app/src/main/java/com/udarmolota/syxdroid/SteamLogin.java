package com.udarmolota.syxdroid;

import android.content.Context;

import java.util.concurrent.CompletableFuture;

import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.authentication.AuthPollResult;
import in.dragonbra.javasteam.steam.authentication.AuthSessionDetails;
import in.dragonbra.javasteam.steam.authentication.CredentialsAuthSession;
import in.dragonbra.javasteam.steam.authentication.IAuthenticator;
import in.dragonbra.javasteam.steam.authentication.SteamAuthentication;
import in.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;

/**
 * The Steam login of one download or one play session, reconnects included: a remembered sign-in
 * ({@link SteamSessionStore}), or the player's login and password, approved in Steam Mobile, with
 * "Remember" keeping the token it gives. Ported from Zomdroid (2026-12-21).
 */
public final class SteamLogin {
    /** What the password sign-in needs from the screen. */
    public interface Prompt {
        /** Steam Guard code, when the sign-in is not approved through the Steam Mobile push. */
        CompletableFuture<String> requestSteamGuardCode(boolean previousWrong, String email);
        /** Waiting for the player to approve the sign-in in Steam Mobile. */
        void onApprove();
    }

    private final Context context;
    private final String username;
    private String password;
    private final boolean remember;
    private final long revision;
    private final SteamSessionStore.Session saved;
    private volatile SteamSessionStore.Session token;
    private boolean rememberAttempted;

    private SteamLogin(Context context, String username, String password, boolean remember,
                       SteamSessionStore.Session saved) {
        this.context = context != null ? context.getApplicationContext() : null;
        this.username = username;
        this.password = password;
        this.remember = remember;
        this.saved = saved;
        this.token = saved;
        this.revision = SteamSessionStore.revision();
    }

    public static SteamLogin credentials(Context context, String username, String password, boolean remember) {
        return new SteamLogin(context, username, password, remember, null);
    }

    /** The remembered sign-in, or null. */
    public static SteamLogin saved(Context context) {
        SteamSessionStore.Session session = SteamSessionStore.current(context);
        return session == null ? null : new SteamLogin(context, session.account, null, false, session);
    }

    public String accountName() { return username; }

    public boolean isCurrent() { return saved == null || SteamSessionStore.current(context) == saved; }

    public static boolean forget(Context context) { return SteamSessionStore.forget(context); }

    /** Signed in already (a remembered sign-in, or a reconnect of this one): no approval needed. */
    public boolean hasToken() { return token != null; }

    /**
     * The logon for {@code client}: straight from the token when there is one, otherwise the password
     * sign-in first (blocking, until the player approves it). loginId keeps two sessions of the same
     * account (a download and the play time) from pushing each other off.
     */
    public LogOnDetails logOnDetails(SteamClient client, Prompt prompt, int loginId) throws Exception {
        if (token == null) {
            AuthSessionDetails details = new AuthSessionDetails();
            details.username = username;
            details.password = password;
            details.persistentSession = remember;
            details.deviceFriendlyName = "SyxDroid";
            details.authenticator = new IAuthenticator() {
                @Override public CompletableFuture<Boolean> acceptDeviceConfirmation() {
                    return CompletableFuture.completedFuture(true);
                }
                @Override public CompletableFuture<String> getDeviceCode(boolean wrong) {
                    return guardCode(wrong, null);
                }
                @Override public CompletableFuture<String> getEmailCode(String email, boolean wrong) {
                    return guardCode(wrong, email);
                }
                private CompletableFuture<String> guardCode(boolean wrong, String email) {
                    return prompt != null ? prompt.requestSteamGuardCode(wrong, email)
                            : CompletableFuture.completedFuture("");
                }
            };
            CredentialsAuthSession auth = new SteamAuthentication(client).beginAuthSessionViaCredentials(details).get();
            if (prompt != null) prompt.onApprove();
            AuthPollResult poll = auth.pollingWaitForResult().get();
            token = new SteamSessionStore.Session(poll.getAccountName(), poll.getRefreshToken());
            password = null;
        }
        LogOnDetails details = new LogOnDetails();
        details.setUsername(token.account);
        details.setAccessToken(token.token);
        details.setShouldRememberPassword(remember || saved != null);
        details.setLoginID(loginId);
        return details;
    }

    /** After a successful logon: with "Remember", the sign-in is saved; the line says whether. */
    public String logonSucceeded() {
        if (!remember || rememberAttempted) return null;
        rememberAttempted = true;
        return SteamSessionStore.remember(context, revision, token)
                ? context.getString(R.string.steam_session_saved)
                : context.getString(R.string.steam_session_save_failed);
    }

    /** A refused logon: a remembered sign-in Steam no longer takes is forgotten. */
    public String logonRejected(EResult result) {
        if (saved != null && requiresNewLogin(result)) {
            SteamSessionStore.reject(context, saved);
            return context.getString(R.string.steam_session_sign_in_again);
        }
        return context.getString(R.string.steam_auth_failed, String.valueOf(result));
    }

    public static String authError(Throwable failure) {
        Throwable cause = failure instanceof java.util.concurrent.ExecutionException && failure.getCause() != null
                ? failure.getCause() : failure;
        if (cause instanceof in.dragonbra.javasteam.steam.authentication.AuthenticationException)
            return ((in.dragonbra.javasteam.steam.authentication.AuthenticationException) cause).getResult().toString();
        return cause.getClass().getSimpleName();
    }

    static boolean requiresNewLogin(EResult result) {
        return result == EResult.Expired || result == EResult.Revoked
                || result == EResult.InvalidPassword || result == EResult.CachedCredentialInvalid
                || result == EResult.RequirePasswordReEntry || result == EResult.AccessDenied
                || result == EResult.AccountLogonDenied || result == EResult.AccountLoginDeniedNeedTwoFactor;
    }
}
