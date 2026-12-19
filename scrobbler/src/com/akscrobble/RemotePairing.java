package com.akscrobble;

import android.content.Context;
import android.os.SystemClock;

import com.akscrobble.core.ClientTokens;
import com.akscrobble.core.PairingCode;

import java.util.List;

/**
 * Process-wide pairing state shared by RemoteServer and the UI. The code lives
 * in memory only; the issued tokens are persisted. Neither is ever logged.
 */
final class RemotePairing {
    static final PairingCode CODE = new PairingCode();

    static String code() {
        return CODE.current(SystemClock.elapsedRealtime());
    }

    static long remainingMs() {
        return CODE.remainingMs(SystemClock.elapsedRealtime());
    }

    static void regenerate() {
        CODE.regenerate(SystemClock.elapsedRealtime());
    }

    /** Returns the new client's token, or null for a wrong or expired code. */
    static synchronized String pair(Context context, String code, String clientName) {
        if (!CODE.redeem(code, SystemClock.elapsedRealtime())) return null;
        ClientTokens tokens = load(context);
        String token = tokens.issue(clientName);
        save(context, tokens);
        return token;
    }

    static synchronized String clientFor(Context context, String token) {
        return load(context).nameFor(token);
    }

    static synchronized List<String> clients(Context context) {
        return load(context).names();
    }

    static synchronized void revoke(Context context, String clientName) {
        ClientTokens tokens = load(context);
        tokens.revoke(clientName);
        save(context, tokens);
    }

    private static ClientTokens load(Context context) {
        return ClientTokens.parse(new Prefs(context).getString(Prefs.REMOTE_CLIENTS));
    }

    private static void save(Context context, ClientTokens tokens) {
        new Prefs(context).putString(Prefs.REMOTE_CLIENTS, tokens.serialize());
    }

    private RemotePairing() {}
}
