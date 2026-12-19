package com.akscrobble.core;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;

/** Android-free decisions of the AKRemote server (see akremote docs/api.md). */
public final class RemoteRules {
    // Real AKMusic / firmware keys. The misspellings are intentional: do not fix.
    public static final String CUSTOM_SHUFFLE = "CUSTOM_ACTION_PLAY_SUFFLE_MODE";
    public static final String CUSTOM_REPEAT = "CUSTOM_ACTION_PLAY_REPEAT_MODE";
    public static final String EXTRA_JUMP_INDEX = "CONTROLL_ACTION_OPTON";
    public static final String DAR_ENABLE = "dar_enable";
    public static final String DAR_OPTION = "dar_option";

    /** A validated /api/control request. When error is set nothing may run. */
    public static final class Command {
        public final String error;
        public final String action;
        public final long value;
        public final Boolean darEnabled;
        public final Integer darOption;

        private Command(String error, String action, long value,
                Boolean darEnabled, Integer darOption) {
            this.error = error;
            this.action = action;
            this.value = value;
            this.darEnabled = darEnabled;
            this.darOption = darOption;
        }
    }

    public static Command parse(Map<String, Object> request) {
        Object raw = request.get("action");
        if (!(raw instanceof String)) return fail("missing_action");
        String action = (String) raw;
        if ("play".equals(action) || "pause".equals(action) || "next".equals(action)
                || "prev".equals(action) || "shuffle".equals(action)
                || "repeat".equals(action)) {
            return new Command(null, action, 0L, null, null);
        }
        if ("seek".equals(action) || "setVolume".equals(action)
                || "jumpToIndex".equals(action)) {
            Long value = finiteLong(request.get("value"));
            if (value == null) return fail("invalid_value");
            if ("jumpToIndex".equals(action)
                    && (value.longValue() < 0L || value.longValue() > Integer.MAX_VALUE)) {
                return fail("index_out_of_range");
            }
            return new Command(null, action, value.longValue(), null, null);
        }
        if ("setDar".equals(action)) {
            boolean hasEnabled = request.containsKey("darEnabled");
            boolean hasOption = request.containsKey("darOption");
            if (!hasEnabled && !hasOption) return fail("missing_fields");
            Boolean enabled = null;
            Integer option = null;
            if (hasEnabled) {
                Object value = request.get("darEnabled");
                if (!(value instanceof Boolean)) return fail("invalid_dar_enabled");
                enabled = (Boolean) value;
            }
            if (hasOption) {
                Long value = finiteLong(request.get("darOption"));
                if (value == null || (value.longValue() != 0L && value.longValue() != 1L)) {
                    return fail("invalid_dar_option");
                }
                option = Integer.valueOf(value.intValue());
            }
            return new Command(null, action, 0L, enabled, option);
        }
        return fail("unknown_action");
    }

    /** A wrong volume is never rounded to the maximum; it is rejected. */
    public static boolean volumeInRange(long value, long max) {
        return value >= 0L && value <= max;
    }

    public static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    /** PlaybackState reports the position as of its last update; advance it to now. */
    public static long currentPosition(long positionMs, long updatedElapsedMs,
            long nowElapsedMs, float speed, boolean playing, long durationMs) {
        long position = positionMs;
        if (playing && updatedElapsedMs > 0L && nowElapsedMs > updatedElapsedMs) {
            position += (long) ((nowElapsedMs - updatedElapsedMs) * (double) finite(speed));
        }
        if (position < 0L) return 0L;
        return durationMs > 0L ? Math.min(position, durationMs) : position;
    }

    /** NaN and infinity are not representable in JSON. */
    public static float finite(float value) {
        return Float.isNaN(value) || Float.isInfinite(value) ? 0f : value;
    }

    /** The one playlist matching both the session track count and the current
     * track, or -1 when none or several do. */
    public static long currentPlaylist(List<Long> ids, List<List<Long>> members,
            long currentMediaId, long numTracks) {
        if (currentMediaId <= 0L || numTracks <= 0L) return -1L;
        long found = -1L;
        int matches = 0;
        for (int i = 0; i < ids.size(); i++) {
            List<Long> tracks = members.get(i);
            if (tracks.size() == numTracks && tracks.contains(Long.valueOf(currentMediaId))) {
                matches++;
                found = ids.get(i).longValue();
            }
        }
        return matches == 1 ? found : -1L;
    }

    /** True for peers on this host or a private network. */
    public static boolean isLanPeer(InetAddress address) {
        if (address == null) return false;
        if (address.isLoopbackAddress() || address.isSiteLocalAddress()
                || address.isLinkLocalAddress()) {
            return true;
        }
        byte[] raw = address.getAddress();
        // IPv6 unique local addresses (fc00::/7).
        return raw.length == 16 && (raw[0] & 0xFE) == 0xFC;
    }

    private static Long finiteLong(Object value) {
        if (!(value instanceof Number)) return null;
        double number = ((Number) value).doubleValue();
        if (Double.isNaN(number) || Double.isInfinite(number)) return null;
        return Long.valueOf(((Number) value).longValue());
    }

    private static Command fail(String error) {
        return new Command(error, null, 0L, null, null);
    }

    private RemoteRules() {}
}
