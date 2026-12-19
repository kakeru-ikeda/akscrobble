package com.akscrobble.core;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Long-term tokens issued to paired clients, one per client name. */
public final class ClientTokens {
    public static final int MAX_NAME_LENGTH = 64;

    private final Map<String, String> tokens = new LinkedHashMap<String, String>();

    /** Returns the usable form of a client name, or null when it is unusable. */
    public static String cleanName(Object raw) {
        if (!(raw instanceof String)) return null;
        String name = ((String) raw).trim();
        if (name.length() == 0 || name.length() > MAX_NAME_LENGTH) return null;
        for (int i = 0; i < name.length(); i++) {
            if (Character.isISOControl(name.charAt(i))) return null;
        }
        return name;
    }

    /** Restores serialize() output. Lines that do not parse are dropped. */
    public static ClientTokens parse(String stored) {
        ClientTokens result = new ClientTokens();
        if (stored == null) return result;
        for (String line : stored.split("\n")) {
            int tab = line.indexOf('\t');
            if (tab <= 0) continue;
            String name = cleanName(line.substring(tab + 1));
            if (name != null) result.tokens.put(name, line.substring(0, tab));
        }
        return result;
    }

    /** One "token TAB name" line per client; names cannot contain either. */
    public String serialize() {
        StringBuilder text = new StringBuilder();
        for (Map.Entry<String, String> entry : tokens.entrySet()) {
            text.append(entry.getValue()).append('\t').append(entry.getKey()).append('\n');
        }
        return text.toString();
    }

    /** Issues a new token; re-pairing a known name replaces its old one. */
    public String issue(String name) {
        byte[] raw = new byte[18];
        new SecureRandom().nextBytes(raw);
        StringBuilder hex = new StringBuilder(raw.length * 2);
        for (byte b : raw) {
            hex.append(Character.forDigit((b >> 4) & 0xF, 16));
            hex.append(Character.forDigit(b & 0xF, 16));
        }
        String token = hex.toString();
        tokens.put(name, token);
        return token;
    }

    public void revoke(String name) {
        tokens.remove(name);
    }

    /** The client owning this token, or null. */
    public String nameFor(String token) {
        if (token == null) return null;
        byte[] actual = token.trim().getBytes();
        String found = null;
        // Every entry is compared so timing does not depend on which one matched.
        for (Map.Entry<String, String> entry : tokens.entrySet()) {
            if (MessageDigest.isEqual(entry.getValue().getBytes(), actual)) {
                found = entry.getKey();
            }
        }
        return found;
    }

    public List<String> names() {
        return new ArrayList<String>(tokens.keySet());
    }
}
