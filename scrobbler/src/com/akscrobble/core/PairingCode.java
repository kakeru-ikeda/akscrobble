package com.akscrobble.core;

import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * The one-time 6-digit pairing code: lifetime and guess limit. Time is passed
 * in by the caller (a monotonic clock). The code is a secret: never log it.
 */
public final class PairingCode {
    public static final long TTL_MS = 10L * 60L * 1000L;
    public static final int MAX_FAILURES = 5;

    private final SecureRandom random = new SecureRandom();
    private String code;
    private long expiresAt;
    private int failures;

    /** The live code, issuing a new one when there is none or it has expired. */
    public synchronized String current(long nowMs) {
        if (code == null || nowMs >= expiresAt) regenerate(nowMs);
        return code;
    }

    public synchronized void regenerate(long nowMs) {
        String previous = code;
        do {
            code = String.valueOf(1000000 + random.nextInt(1000000)).substring(1);
        } while (code.equals(previous));
        expiresAt = nowMs + TTL_MS;
        failures = 0;
    }

    public synchronized void clear() {
        code = null;
        expiresAt = 0L;
        failures = 0;
    }

    public synchronized long remainingMs(long nowMs) {
        return code == null ? 0L : Math.max(0L, expiresAt - nowMs);
    }

    /**
     * Consumes the code on success. After MAX_FAILURES wrong guesses, and on
     * success, the code is replaced; an expired code never matches.
     */
    public synchronized boolean redeem(String submitted, long nowMs) {
        if (code == null || nowMs >= expiresAt) {
            regenerate(nowMs);
            return false;
        }
        if (submitted != null
                && MessageDigest.isEqual(code.getBytes(), submitted.getBytes())) {
            regenerate(nowMs);
            return true;
        }
        if (++failures >= MAX_FAILURES) regenerate(nowMs);
        return false;
    }

    /** "482916" becomes "482 916". */
    public static String grouped(String code) {
        if (code == null || code.length() != 6) return code;
        return code.substring(0, 3) + " " + code.substring(3);
    }

    /** M:SS, rounded up so a live code never shows 0:00. */
    public static String countdown(long remainingMs) {
        long seconds = (Math.max(0L, remainingMs) + 999L) / 1000L;
        long rest = seconds % 60L;
        return (seconds / 60L) + (rest < 10L ? ":0" : ":") + rest;
    }
}
