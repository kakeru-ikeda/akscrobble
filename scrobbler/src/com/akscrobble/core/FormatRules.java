package com.akscrobble.core;

import java.util.Locale;

/**
 * Pure decisions for audio format and device info used by the remote server.
 */
public final class FormatRules {
    private FormatRules() {}

    /** Returns the byte offset of the audio payload after any leading ID3v2 tag. */
    public static int audioOffset(byte[] head) {
        if (head == null || head.length < 10) return 0;
        if (head[0] != 'I' || head[1] != 'D' || head[2] != '3') return 0;
        for (int i = 6; i < 10; i++) {
            if ((head[i] & 0x80) != 0) return 0;
        }
        int size = ((head[6] & 0x7F) << 21)
                | ((head[7] & 0x7F) << 14)
                | ((head[8] & 0x7F) << 7)
                | (head[9] & 0x7F);
        int footer = (head[5] & 0x10) != 0 ? 10 : 0;
        return 10 + size + footer;
    }

    /**
     * Identifies the codec from file signature bytes starting at {@link #audioOffset(byte[])}.
     * Returns null when the signature is unrecognized or ambiguous (e.g. MP4 ftyp, ID3, ADTS).
     */
    public static String signatureCodec(byte[] head) {
        if (head == null) return null;
        if (matchesAscii(head, 0, "fLaC")) return "FLAC";
        if (matchesAscii(head, 0, "DSD ")) return "DSF";
        if (matchesAscii(head, 0, "FRM8")) return "DFF";
        if (matchesAscii(head, 0, "RIFF") && matchesAscii(head, 8, "WAVE")) return "WAV";
        if (matchesAscii(head, 0, "FORM")
                && (matchesAscii(head, 8, "AIFF") || matchesAscii(head, 8, "AIFC"))) {
            return "AIFF";
        }
        if (head.length >= 2
                && (head[0] & 0xFF) == 0xFF
                && (head[1] & 0xE0) == 0xE0
                && (head[1] & 0x06) != 0) {
            return "MP3";
        }
        return null;
    }

    /** Maps a MediaStore MIME type to a display codec name, or null if ungrounded. */
    public static String storeCodec(String storeMime) {
        if (storeMime == null) return null;
        String norm = storeMime.trim().toLowerCase(Locale.ROOT);
        switch (norm) {
            case "audio/flac":
            case "audio/x-flac":
                return "FLAC";
            case "audio/x-wav":
            case "audio/wav":
            case "audio/wave":
            case "audio/vnd.wave":
                return "WAV";
            case "audio/mpeg":
                return "MP3";
            case "audio/aiff":
            case "audio/x-aiff":
            case "audio/x-aifc":
                return "AIFF";
            case "audio/dsf":
            case "audio/x-dsf":
                return "DSF";
            case "audio/dff":
            case "audio/x-dff":
                return "DFF";
            default:
                return null;
        }
    }

    /** Maps an extractor MIME type to a display codec name, returning null for audio/raw. */
    public static String extractorCodec(String mime) {
        if (mime == null) return null;
        switch (mime) {
            case "audio/flac":
                return "FLAC";
            case "audio/mpeg":
                return "MP3";
            case "audio/mp4a-latm":
            case "audio/aac":
                return "AAC";
            case "audio/alac":
                return "ALAC";
            case "audio/x-ms-wma":
                return "WMA";
            case "audio/vorbis":
            case "audio/ogg":
                return "OGG";
            case "audio/opus":
                return "OPUS";
            case "audio/x-wav":
                return "WAV";
            case "audio/raw":
                return null;
            default:
                return mime;
        }
    }

    /**
     * Resolves the grounded codec from signature bytes starting at {@code audioOffset},
     * falling back to MediaStore MIME type and then extractor MIME type.
     */
    public static String codec(byte[] head, String storeMime, String extractorMime) {
        String sig = signatureCodec(head);
        if (sig != null) return sig;
        String store = storeCodec(storeMime);
        if (store != null) return store;
        return extractorCodec(extractorMime);
    }

    /**
     * Parses sample rate and bit depth from a FLAC header starting at {@code audioOffset}.
     * Returns {@code {sampleRate, bitDepth}} or null if invalid.
     */
    public static int[] parseFlacStreamInfo(byte[] b) {
        if (b == null || b.length < 42) return null;
        if (!matchesAscii(b, 0, "fLaC")) return null;
        if ((b[4] & 0x7F) != 0) return null;
        int sampleRate = ((b[18] & 0xFF) << 12)
                | ((b[19] & 0xFF) << 4)
                | ((b[20] & 0xFF) >> 4);
        int bitDepth = (((b[20] & 0x01) << 4) | ((b[21] >> 4) & 0x0F)) + 1;
        return new int[] {sampleRate, bitDepth};
    }

    /** Returns trimmed device_name setting if non-empty, otherwise Build.MODEL. */
    public static String deviceName(String setting, String model) {
        if (setting != null) {
            String trimmed = setting.trim();
            if (!trimmed.isEmpty()) return trimmed;
        }
        return model;
    }

    private static boolean matchesAscii(byte[] b, int offset, String ascii) {
        int len = ascii.length();
        if (b.length < offset + len) return false;
        for (int i = 0; i < len; i++) {
            if (b[offset + i] != (byte) ascii.charAt(i)) return false;
        }
        return true;
    }
}
