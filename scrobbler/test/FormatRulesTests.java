import com.akscrobble.core.FormatRules;

import java.util.Arrays;

final class FormatRulesTests {
    static void run() {
        TestKit.section("FormatRules");

        // Codec resolution priority and grounding
        TestKit.eq("FLAC signature overrides audio/raw", "FLAC",
                FormatRules.codec(bytes("fLaC", 64), null, "audio/raw"));
        TestKit.eq("4-byte FLAC signature", "FLAC",
                FormatRules.signatureCodec(bytes("fLaC", 4)));
        TestKit.eq("store WAV overrides audio/raw", "WAV",
                FormatRules.codec(null, "audio/x-wav", "audio/raw"));
        TestKit.eq("extractor audio/flac fallback", "FLAC",
                FormatRules.codec(null, null, "audio/flac"));
        TestKit.eq("DSD signature gives DSF", "DSF",
                FormatRules.codec(bytes("DSD ", 16), null, "audio/raw"));
        TestKit.eq("zero head + audio/raw is null", null,
                FormatRules.codec(new byte[64], null, "audio/raw"));
        TestKit.eq("octet-stream + audio/raw is null", null,
                FormatRules.codec(new byte[64], "application/octet-stream", "audio/raw"));

        // ADTS AAC vs MP3 frame sync
        byte[] adts = new byte[] {(byte) 0xFF, (byte) 0xF1, 0x50, (byte) 0x80};
        TestKit.eq("ADTS AAC signatureCodec is null", null,
                FormatRules.signatureCodec(adts));
        TestKit.eq("ADTS AAC falls through to extractor", "AAC",
                FormatRules.codec(adts, null, "audio/mp4a-latm"));
        byte[] mp3 = new byte[] {(byte) 0xFF, (byte) 0xFB, (byte) 0x90, 0x00};
        TestKit.eq("MP3 frame sync", "MP3", FormatRules.signatureCodec(mp3));

        // Container ftyp falls through to extractor
        byte[] ftyp = new byte[16];
        System.arraycopy(bytes("ftyp", 4), 0, ftyp, 4, 4);
        TestKit.eq("ftyp + audio/mp4 falls through to ALAC", "ALAC",
                FormatRules.codec(ftyp, "audio/mp4", "audio/alac"));

        // RIFF/WAVE, FORM/AIFF, FRM8
        byte[] riff = new byte[16];
        System.arraycopy(bytes("RIFF", 4), 0, riff, 0, 4);
        System.arraycopy(bytes("WAVE", 4), 0, riff, 8, 4);
        TestKit.eq("RIFF/WAVE signature", "WAV", FormatRules.signatureCodec(riff));

        byte[] form = new byte[16];
        System.arraycopy(bytes("FORM", 4), 0, form, 0, 4);
        System.arraycopy(bytes("AIFF", 4), 0, form, 8, 4);
        TestKit.eq("FORM/AIFF signature", "AIFF", FormatRules.signatureCodec(form));

        TestKit.eq("FRM8 signature", "DFF",
                FormatRules.signatureCodec(bytes("FRM8", 16)));

        // Store case-insensitivity and extractor passthrough
        TestKit.eq("storeMime case-insensitive", "FLAC",
                FormatRules.storeCodec("AUDIO/X-FLAC"));
        TestKit.eq("unknown extractor mime passthrough", "audio/x-foo",
                FormatRules.extractorCodec("audio/x-foo"));

        // ID3v2 audioOffset and FLAC after ID3
        byte[] id3 = new byte[] {'I', 'D', '3', 4, 0, 0, 0, 0, 0, 20};
        TestKit.eq("ID3 offset without footer", Integer.valueOf(30),
                Integer.valueOf(FormatRules.audioOffset(id3)));
        byte[] id3Footer = new byte[] {'I', 'D', '3', 4, 0, 0x10, 0, 0, 0, 20};
        TestKit.eq("ID3 offset with footer", Integer.valueOf(40),
                Integer.valueOf(FormatRules.audioOffset(id3Footer)));
        byte[] id3InvalidSyncsafe = new byte[] {'I', 'D', '3', 4, 0, 0, 0, 0, (byte) 0x80, 20};
        TestKit.eq("ID3 invalid syncsafe returns 0", Integer.valueOf(0),
                Integer.valueOf(FormatRules.audioOffset(id3InvalidSyncsafe)));
        TestKit.eq("non-ID3 head returns 0", Integer.valueOf(0),
                Integer.valueOf(FormatRules.audioOffset(bytes("fLaC", 16))));

        byte[] id3Flac = new byte[94];
        System.arraycopy(id3, 0, id3Flac, 0, 10);
        System.arraycopy(bytes("fLaC", 4), 0, id3Flac, 30, 4);
        byte[] atOffset = Arrays.copyOfRange(id3Flac, 30, 94);
        TestKit.eq("FLAC after ID3 tag", "FLAC",
                FormatRules.codec(atOffset, null, "audio/raw"));
        TestKit.eq("ID3 head signatureCodec is null", null,
                FormatRules.signatureCodec(id3));

        // FLAC STREAMINFO
        byte[] streamInfo = new byte[42];
        System.arraycopy(bytes("fLaC", 4), 0, streamInfo, 0, 4);
        streamInfo[4] = 0;
        streamInfo[18] = 0x17;
        streamInfo[19] = 0x70;
        streamInfo[20] = 0x03;
        streamInfo[21] = (byte) 0x70;
        int[] parsed = FormatRules.parseFlacStreamInfo(streamInfo);
        TestKit.check("STREAMINFO parsed non-null", parsed != null && parsed.length == 2);
        TestKit.eq("STREAMINFO sampleRate 96000", Integer.valueOf(96000),
                Integer.valueOf(parsed[0]));
        TestKit.eq("STREAMINFO bitDepth 24", Integer.valueOf(24),
                Integer.valueOf(parsed[1]));
        TestKit.check("STREAMINFO too short returns null",
                FormatRules.parseFlacStreamInfo(new byte[41]) == null);
        byte[] badMagic = new byte[42];
        TestKit.check("STREAMINFO wrong magic returns null",
                FormatRules.parseFlacStreamInfo(badMagic) == null);

        // deviceName fallback
        TestKit.eq("deviceName uses setting", "SP3000 Living",
                FormatRules.deviceName("SP3000 Living", "SP3000"));
        TestKit.eq("deviceName trims setting", "Den",
                FormatRules.deviceName("  Den  ", "SP3000"));
        TestKit.eq("deviceName null setting falls back to model", "SP3000",
                FormatRules.deviceName(null, "SP3000"));
        TestKit.eq("deviceName blank setting falls back to model", "SP3000",
                FormatRules.deviceName("   ", "SP3000"));
        TestKit.eq("deviceName null setting and null model", null,
                FormatRules.deviceName(null, null));
    }

    private static byte[] bytes(String ascii, int length) {
        byte[] out = new byte[length];
        for (int i = 0; i < ascii.length() && i < length; i++) {
            out[i] = (byte) ascii.charAt(i);
        }
        return out;
    }
}
