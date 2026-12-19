import com.akscrobble.core.ClientTokens;
import com.akscrobble.core.PairingCode;

import java.util.Arrays;

final class PairingTests {
    static void run() {
        TestKit.section("Pairing code");
        PairingCode pairing = new PairingCode();
        String code = pairing.current(1000L);
        TestKit.check("six digits", code.matches("[0-9]{6}"));
        TestKit.eq("code is stable", code, pairing.current(2000L));
        long end = 1000L + PairingCode.TTL_MS;
        TestKit.eq("lives ten minutes", Long.valueOf(1L),
                Long.valueOf(pairing.remainingMs(end - 1L)));
        TestKit.check("replaced at expiry", !code.equals(pairing.current(end)));

        code = pairing.current(end);
        TestKit.check("expired code rejected",
                !pairing.redeem(code, end + PairingCode.TTL_MS));

        pairing.regenerate(0L);
        code = pairing.current(0L);
        TestKit.check("correct code accepted", pairing.redeem(code, 1L));
        TestKit.check("code is single use", !pairing.redeem(code, 2L));
        TestKit.check("success issues a new code", !code.equals(pairing.current(2L)));

        pairing.regenerate(0L);
        code = pairing.current(0L);
        String wrong = code.equals("000000") ? "000001" : "000000";
        for (int i = 0; i < PairingCode.MAX_FAILURES - 1; i++) pairing.redeem(wrong, 1L);
        TestKit.eq("survives four failures", code, pairing.current(1L));
        pairing.redeem(null, 1L);
        TestKit.check("fifth failure replaces the code", !code.equals(pairing.current(1L)));
        TestKit.check("old code is dead", !pairing.redeem(code, 1L));

        pairing.regenerate(0L);
        for (int i = 0; i < PairingCode.MAX_FAILURES - 1; i++) pairing.redeem("x", 1L);
        pairing.regenerate(1L);
        code = pairing.current(1L);
        pairing.redeem("x", 2L);
        TestKit.eq("a new code resets the count", code, pairing.current(2L));

        pairing.clear();
        TestKit.eq("cleared has no time left", Long.valueOf(0L),
                Long.valueOf(pairing.remainingMs(0L)));

        TestKit.eq("grouped keeps leading zero", "012 345", PairingCode.grouped("012345"));
        TestKit.eq("countdown full", "10:00", PairingCode.countdown(PairingCode.TTL_MS));
        TestKit.eq("countdown pads seconds", "0:05", PairingCode.countdown(4001L));
        TestKit.eq("countdown over", "0:00", PairingCode.countdown(-1L));

        TestKit.section("Client tokens");
        ClientTokens tokens = new ClientTokens();
        String first = tokens.issue("MacBook Air");
        String other = tokens.issue("デスクトップ \"2\"");
        TestKit.check("tokens differ", !first.equals(other));
        TestKit.eq("token finds its client", "MacBook Air", tokens.nameFor(first));
        String renewed = tokens.issue("MacBook Air");
        TestKit.eq("re-pairing kills the old token", null, tokens.nameFor(first));
        ClientTokens restored = ClientTokens.parse(tokens.serialize());
        TestKit.eq("round trip token", "MacBook Air", restored.nameFor(renewed));
        TestKit.eq("round trip names",
                Arrays.asList("MacBook Air", "デスクトップ \"2\""), restored.names());
        restored.revoke("MacBook Air");
        TestKit.eq("revoked token", null, restored.nameFor(renewed));
        TestKit.eq("other client kept", "デスクトップ \"2\"", restored.nameFor(other));
        TestKit.eq("empty token", null, restored.nameFor(""));
        TestKit.eq("missing token", null, restored.nameFor(null));
        TestKit.eq("name trimmed", "a", ClientTokens.cleanName("  a "));
        TestKit.eq("blank name", null, ClientTokens.cleanName("  "));
        TestKit.eq("control character", null, ClientTokens.cleanName("a\nb"));
        TestKit.eq("non-string name", null, ClientTokens.cleanName(Long.valueOf(1L)));
        TestKit.eq("long name", null, ClientTokens.cleanName(
                new String(new char[65]).replace('\0', 'a')));
    }

    private PairingTests() {}
}
