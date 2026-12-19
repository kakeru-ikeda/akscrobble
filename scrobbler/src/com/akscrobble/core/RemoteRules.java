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
    public static final String COMMAND_PREPARE = "CUSTOM_COMMAND_ACTION_PREPARE";
    public static final String EXTRA_REPEAT = "CUSTOM_ACTION_PLAY_EXTRA_REPEAT";
    public static final String EXTRA_SHUFFLE = "CUSTOM_ACTION_PLAY_EXTRA_SHUFFLE";
    public static final String EXTRA_REMOTE_CONTROLLER = "CUSTOM_ACTION_PLAY_REMOTE_CONTROLLER";
    public static final int SHUFFLE_OFF = 0, SHUFFLE_ON = 1;
    public static final int REPEAT_OFF = 0, REPEAT_ONE = 1, REPEAT_ALL = 2;

    /** A validated /api/control request. When error is set nothing may run. */
    public static final class Command {
        public final String error;
        public final String action;
        public final long value;
        public final Boolean darEnabled;
        public final Integer darOption;
        public final Integer mode;

        private Command(String error, String action, long value,
                Boolean darEnabled, Integer darOption, Integer mode) {
            this.error = error;
            this.action = action;
            this.value = value;
            this.darEnabled = darEnabled;
            this.darOption = darOption;
            this.mode = mode;
        }
    }

    public static Command parse(Map<String, Object> request) {
        Object raw = request.get("action");
        if (!(raw instanceof String)) return fail("missing_action");
        String action = (String) raw;
        if ("play".equals(action) || "pause".equals(action) || "next".equals(action)
                || "prev".equals(action)) {
            return new Command(null, action, 0L, null, null, null);
        }
        if ("shuffle".equals(action) || "repeat".equals(action)) {
            if (!request.containsKey("value")) {
                return new Command(null, action, 0L, null, null, null);
            }
            Long value = finiteLong(request.get("value"));
            if (value == null) return fail("invalid_value");
            if (("shuffle".equals(action) && !validShuffle(value.longValue()))
                    || ("repeat".equals(action) && !validRepeat(value.longValue()))) {
                return fail("value_out_of_range");
            }
            return new Command(null, action, 0L, null, null, Integer.valueOf(value.intValue()));
        }
        if ("seek".equals(action) || "setVolume".equals(action)
                || "jumpToIndex".equals(action)) {
            Long value = finiteLong(request.get("value"));
            if (value == null) return fail("invalid_value");
            if ("jumpToIndex".equals(action)
                    && (value.longValue() < 0L || value.longValue() > Integer.MAX_VALUE)) {
                return fail("index_out_of_range");
            }
            return new Command(null, action, value.longValue(), null, null, null);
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
            return new Command(null, action, 0L, enabled, option, null);
        }
        return fail("unknown_action");
    }

    /** True when value is a valid AKMusic shuffle mode (0 or 1). */
    public static boolean validShuffle(long v) {
        return v == SHUFFLE_OFF || v == SHUFFLE_ON;
    }

    /** True when value is a valid AKMusic repeat mode (0..2). */
    public static boolean validRepeat(long v) {
        return v >= REPEAT_OFF && v <= REPEAT_ALL;
    }

    /** Cycles shuffle mode: 0 -> 1 -> 0. */
    public static int nextShuffle(int current) {
        if (current == SHUFFLE_OFF) return SHUFFLE_ON;
        if (current == SHUFFLE_ON) return SHUFFLE_OFF;
        throw new IllegalArgumentException("invalid shuffle mode: " + current);
    }

    /** Cycles repeat mode: 0 (off) -> 2 (all) -> 1 (one) -> 0 (off). */
    public static int nextRepeat(int current) {
        if (current == REPEAT_OFF) return REPEAT_ALL;
        if (current == REPEAT_ALL) return REPEAT_ONE;
        if (current == REPEAT_ONE) return REPEAT_OFF;
        throw new IllegalArgumentException("invalid repeat mode: " + current);
    }

    /** 古いセッションへの応答や、コマンドより前に出したクエリへの応答を捨てる。 */
    public static boolean acceptModeReply(long queryId, long inFlightId,
            int issuedGeneration, int currentGeneration,
            long issuedStamp, long currentStamp) {
        return queryId != 0L
                && queryId == inFlightId
                && issuedGeneration == currentGeneration
                && issuedStamp == currentStamp;
    }

    /** Milliseconds remaining before a background query may start. */
    public static long throttleDelay(long lastStartElapsed, long nowElapsed, long minIntervalMs) {
        if (lastStartElapsed < 0L) return 0L;
        return Math.max(0L, lastStartElapsed + minIntervalMs - nowElapsed);
    }

    /** True when the cached value has never been set or has exceeded maxAgeMs. */
    public static boolean isStale(long atElapsed, long nowElapsed, long maxAgeMs) {
        if (atElapsed < 0L) return true;
        return nowElapsed - atElapsed > maxAgeMs;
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
        return new Command(error, null, 0L, null, null, null);
    }

    private RemoteRules() {}
}
