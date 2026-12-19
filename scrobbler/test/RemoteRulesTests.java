import com.akscrobble.core.RemoteRules;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class RemoteRulesTests {
    static void run() {
        TestKit.section("RemoteRules");
        TestKit.eq("seek reads value", Long.valueOf(5000L),
                Long.valueOf(parse("action", "seek", "value", Long.valueOf(5000L)).value));
        TestKit.eq("seek without value", "invalid_value", parse("action", "seek").error);
        TestKit.eq("non-finite value", "invalid_value",
                parse("action", "setVolume", "value",
                        Double.valueOf(Double.POSITIVE_INFINITY)).error);
        TestKit.eq("negative index", "index_out_of_range",
                parse("action", "jumpToIndex", "value", Long.valueOf(-1L)).error);
        TestKit.eq("index must not wrap int", "index_out_of_range",
                parse("action", "jumpToIndex", "value", Long.valueOf(4294967296L)).error);
        TestKit.eq("unknown action", "unknown_action", parse("action", "eject").error);
        TestKit.eq("setDar contract fields", Integer.valueOf(1),
                parse("action", "setDar", "darEnabled", Boolean.TRUE,
                        "darOption", Long.valueOf(1L)).darOption);
        TestKit.eq("setDar option range", "invalid_dar_option",
                parse("action", "setDar", "darOption", Long.valueOf(7L)).error);

        TestKit.check("volume bounds", RemoteRules.volumeInRange(0L, 150L)
                && RemoteRules.volumeInRange(150L, 150L)
                && !RemoteRules.volumeInRange(151L, 150L)
                && !RemoteRules.volumeInRange(-1L, 150L));
        TestKit.eq("jump extra key", "CONTROLL_ACTION_OPTON", RemoteRules.EXTRA_JUMP_INDEX);
        TestKit.eq("shuffle action", "CUSTOM_ACTION_PLAY_SUFFLE_MODE", RemoteRules.CUSTOM_SHUFFLE);
        TestKit.eq("repeat action", "CUSTOM_ACTION_PLAY_REPEAT_MODE", RemoteRules.CUSTOM_REPEAT);
        TestKit.eq("DAR enable key", "dar_enable", RemoteRules.DAR_ENABLE);
        TestKit.eq("DAR option key", "dar_option", RemoteRules.DAR_OPTION);
        TestKit.eq("prepare command", "CUSTOM_COMMAND_ACTION_PREPARE", RemoteRules.COMMAND_PREPARE);
        TestKit.eq("repeat extra key", "CUSTOM_ACTION_PLAY_EXTRA_REPEAT", RemoteRules.EXTRA_REPEAT);
        TestKit.eq("shuffle extra key", "CUSTOM_ACTION_PLAY_EXTRA_SHUFFLE",
                RemoteRules.EXTRA_SHUFFLE);
        TestKit.eq("remote controller extra key", "CUSTOM_ACTION_PLAY_REMOTE_CONTROLLER",
                RemoteRules.EXTRA_REMOTE_CONTROLLER);

        TestKit.eq("shuffle cycle without value has null mode", null,
                parse("action", "shuffle").mode);
        TestKit.eq("repeat explicit value", Integer.valueOf(2),
                parse("action", "repeat", "value", Long.valueOf(2L)).mode);
        TestKit.eq("shuffle explicit value", Integer.valueOf(1),
                parse("action", "shuffle", "value", Long.valueOf(1L)).mode);
        TestKit.eq("repeat value out of range", "value_out_of_range",
                parse("action", "repeat", "value", Long.valueOf(3L)).error);
        TestKit.eq("shuffle value out of range", "value_out_of_range",
                parse("action", "shuffle", "value", Long.valueOf(-1L)).error);
        TestKit.eq("shuffle NaN value", "invalid_value",
                parse("action", "shuffle", "value", Double.valueOf(Double.NaN)).error);
        TestKit.eq("repeat null value", "invalid_value",
                parse("action", "repeat", "value", null).error);
        TestKit.eq("repeat string value", "invalid_value",
                parse("action", "repeat", "value", "1").error);

        TestKit.eq("nextRepeat 0->2", Integer.valueOf(2),
                Integer.valueOf(RemoteRules.nextRepeat(0)));
        TestKit.eq("nextRepeat 2->1", Integer.valueOf(1),
                Integer.valueOf(RemoteRules.nextRepeat(2)));
        TestKit.eq("nextRepeat 1->0", Integer.valueOf(0),
                Integer.valueOf(RemoteRules.nextRepeat(1)));
        TestKit.eq("nextShuffle 0->1", Integer.valueOf(1),
                Integer.valueOf(RemoteRules.nextShuffle(0)));
        TestKit.eq("nextShuffle 1->0", Integer.valueOf(0),
                Integer.valueOf(RemoteRules.nextShuffle(1)));

        boolean nextRepeatThrew = false;
        try {
            RemoteRules.nextRepeat(3);
        } catch (IllegalArgumentException expected) {
            nextRepeatThrew = true;
        }
        TestKit.check("nextRepeat(3) throws IllegalArgumentException", nextRepeatThrew);

        TestKit.check("acceptModeReply all match",
                RemoteRules.acceptModeReply(5L, 5L, 2, 2, 10L, 10L));
        TestKit.check("acceptModeReply rejects generation mismatch",
                !RemoteRules.acceptModeReply(5L, 5L, 1, 2, 10L, 10L));
        TestKit.check("acceptModeReply rejects stamp mismatch",
                !RemoteRules.acceptModeReply(5L, 5L, 2, 2, 9L, 10L));
        TestKit.check("acceptModeReply rejects id mismatch",
                !RemoteRules.acceptModeReply(4L, 5L, 2, 2, 10L, 10L));
        TestKit.check("acceptModeReply rejects zero id",
                !RemoteRules.acceptModeReply(0L, 0L, 2, 2, 10L, 10L));

        TestKit.eq("throttleDelay never started", Long.valueOf(0L),
                Long.valueOf(RemoteRules.throttleDelay(-1L, 5000L, 1000L)));
        TestKit.eq("throttleDelay remaining", Long.valueOf(500L),
                Long.valueOf(RemoteRules.throttleDelay(4500L, 5000L, 1000L)));
        TestKit.eq("throttleDelay elapsed", Long.valueOf(0L),
                Long.valueOf(RemoteRules.throttleDelay(3000L, 5000L, 1000L)));

        TestKit.check("isStale never set", RemoteRules.isStale(-1L, 10L, 3000L));
        TestKit.check("isStale at boundary", !RemoteRules.isStale(1000L, 4000L, 3000L));
        TestKit.check("isStale past boundary", RemoteRules.isStale(1000L, 4001L, 3000L));

        TestKit.eq("playing position advances", Long.valueOf(13000L), Long.valueOf(
                RemoteRules.currentPosition(10000L, 100L, 3100L, 1f, true, 60000L)));
        TestKit.eq("paused position holds", Long.valueOf(10000L), Long.valueOf(
                RemoteRules.currentPosition(10000L, 100L, 3100L, 1f, false, 60000L)));
        TestKit.eq("position capped at duration", Long.valueOf(11000L), Long.valueOf(
                RemoteRules.currentPosition(10000L, 100L, 3100L, 1f, true, 11000L)));

        List<Long> ids = Arrays.asList(Long.valueOf(1L), Long.valueOf(2L));
        List<List<Long>> members = new ArrayList<List<Long>>();
        members.add(Arrays.asList(Long.valueOf(10L), Long.valueOf(11L)));
        members.add(Arrays.asList(Long.valueOf(12L), Long.valueOf(13L)));
        TestKit.eq("unique playlist", Long.valueOf(1L),
                Long.valueOf(RemoteRules.currentPlaylist(ids, members, 10L, 2L)));
        TestKit.eq("track count mismatch", Long.valueOf(-1L),
                Long.valueOf(RemoteRules.currentPlaylist(ids, members, 10L, 3L)));
        members.set(1, members.get(0));
        TestKit.eq("ambiguous playlist", Long.valueOf(-1L),
                Long.valueOf(RemoteRules.currentPlaylist(ids, members, 10L, 2L)));

        TestKit.check("LAN peer accepted", lan(192, 168, 40, 2));
        TestKit.check("public peer rejected", !lan(8, 8, 8, 8));
    }

    private static RemoteRules.Command parse(Object... pairs) {
        Map<String, Object> request = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) request.put((String) pairs[i], pairs[i + 1]);
        return RemoteRules.parse(request);
    }

    private static boolean lan(int a, int b, int c, int d) {
        try {
            return RemoteRules.isLanPeer(InetAddress.getByAddress(
                    new byte[] {(byte) a, (byte) b, (byte) c, (byte) d}));
        } catch (Exception error) {
            return false;
        }
    }
}
