# Format codec grounding + device info in /api/status and NSD

Open questions: none.

## Goal

On SP3000 firmware, `MediaExtractor` reports `audio/raw` for FLAC files.
`RemoteServer.buildFormatJson()` currently takes the codec only from the extractor's
`KEY_MIME` (via `codecName()`, which maps `audio/raw` to "WAV"), and it reads FLAC
STREAMINFO only when the extractor mime is `audio/flac`. As a result, a FLAC file was shown
as "6.1MHz / WAV" with no bitDepth.

This change does the following:

1. Grounds the codec in this order: (a) the file signature at the start of the audio data,
   (b) MediaStore `MIME_TYPE`, (c) the extractor mime as a fallback. A bare extractor
   `audio/raw` is never reported as WAV. When nothing grounds the codec, the JSON `codec` is
   `null`. When the grounded codec is FLAC, STREAMINFO is read whatever the extractor mime
   is, and the STREAMINFO sample rate takes priority.
2. Adds two flat fields to `/api/status`: `"deviceModel"` (Build.MODEL) and `"deviceName"`
   (Settings.Global `"device_name"`, trimmed, falling back to Build.MODEL).
3. Adds the TXT attributes `model` and `name` to the NSD advertisement.

## Non-goals

- No DAR behaviour change: `buildDarJson` and the setDar handling stay as they are.
- No change to other endpoints, the caching policy (failures are still not cached), the
  manifest, build scripts, verify scripts, CHANGELOG, or version.txt.
- No release, push, PR, or device install.

## Design notes

- **New pure class** `scrobbler/src/com/akscrobble/core/FormatRules.java`. It follows the
  `RemoteRules` pattern (`public final class`, static methods, private constructor) and
  holds all the logic that can be unit-tested: ID3v2 skipping, signature detection, the
  MediaStore and extractor mime tables, STREAMINFO parsing, and the deviceName fallback.
  `RemoteServer` only does I/O and wiring.
- **ID3 handling**: an ID3 prefix is not proof of MP3. `RemoteServer` reads the first 10
  bytes, gets `FormatRules.audioOffset(head10)` (the total ID3v2 tag length, or 0), skips to
  that offset, and reads 64 bytes there. Those bytes are passed to `codec()` and
  `parseFlacStreamInfo()`. This finds `fLaC` after an ID3v2 tag cheaply. If the bytes at
  the offset still start with `ID3`, or match nothing, the signature does not ground the
  codec, and detection falls through to MediaStore and then the extractor.
- **ftyp (MP4/M4A)** is a container that can hold AAC or ALAC, so it does not ground the
  codec by itself. The MediaStore type `audio/mp4` also falls through, and the extractor
  mime decides (`audio/mp4a-latm` -> AAC, `audio/alac` -> ALAC).
- **MP3 frame sync** grounds MP3 only when the layer bits are nonzero
  (`(b1 & 0x06) != 0`). ADTS AAC (`FF F1` / `FF F9`) has layer `00` and is not MP3.
- **Extractor table**: keeps the existing mappings, adds `audio/alac` -> ALAC, and changes
  `audio/raw` to null. `audio/x-wav` -> WAV stays, because that mime is explicit.
- **JSON null**: `appendJsonString(json, null)` already emits `null`. No change is needed.
- **deviceName** reads the literal `"device_name"`, because
  `Settings.Global.DEVICE_NAME` needs API 25 and minSdk is 21.
- **NSD TXT**: `NsdServiceInfo.setAttribute` exists on API 21, so no version guard is
  needed. It throws `IllegalArgumentException` when key=value is over 255 bytes. Each call
  gets its own try/catch, and null values are skipped, so the advertisement is never lost.
- **Convention checks**: `verify/test_no_hardcoded_strings.py` flags only Japanese string
  literals, and `verify/test_ui_conventions.py` inspects only `*Activity.java`. Neither one
  affects this change. `verify/test_scrobbler_purity.py` forbids the substring `android.` on
  any line of core files, including comments and Javadoc. Tests may import only
  `com.akscrobble.core.*`.
- **Java level**: the APK build compiles with `-source 8 -target 8`
  (`build/build_scrobbler.sh`). Do not use `var`, `List.of`, `String.isBlank`, or other
  post-8 APIs.
- **Rejected alternatives**:
  - Trusting the extractor and special-casing SP3000 by model. This is fragile and does
    not fix other devices.
  - Mapping `audio/raw` to FLAC. That is wrong for real PCM files.
  - Parsing whole ID3 frames. Skipping the tag is enough.
- **Split**: two tasks, because the total is about 300 lines or more. Task 1 adds the core
  class and tests, and RemoteServer is untouched. Task 2 wires the class into RemoteServer.
  Verify is green after each task.

Common verify command: `bash verify/run_all.sh`

### Task 1: Add pure FormatRules core helper with unit tests

- Files to touch:
  - `scrobbler/src/com/akscrobble/core/FormatRules.java` (new)
  - `scrobbler/test/FormatRulesTests.java` (new)
  - `scrobbler/test/ScrobblerTests.java` (add one line)
- Files NOT to touch: `scrobbler/src/com/akscrobble/RemoteServer.java`, every other file
  under `scrobbler/src/**`, `verify/**`, `build/**`, `scrobbler/AndroidManifest.xml`,
  `CHANGELOG.md`, `version.txt`
- New dependencies: none
- Steps:
  1. Create `scrobbler/src/com/akscrobble/core/FormatRules.java` with
     `package com.akscrobble.core;` and `public final class FormatRules` (private
     constructor). The Javadoc should say it holds pure decisions for audio format and
     device info used by the remote server.
     - PURITY RULE: no line in this file may contain the substring `android.`, including
       comments. Write "MediaStore" or "Build.MODEL", never a fully qualified Android
       name.
     - Java 8 only.
     - Every method must be null-safe and length-checked, and must never throw.
  2. Add `public static int audioOffset(byte[] head)`:
     - Return 0 when `head == null`, when `head.length < 10`, or when
       `head[0..2] != 'I','D','3'`.
     - Return 0 if any of `head[6..9]` has bit 0x80 set, because the syncsafe size is
       then invalid.
     - Otherwise compute
       `size = ((h6&0x7F)<<21)|((h7&0x7F)<<14)|((h8&0x7F)<<7)|(h9&0x7F)` and return
       `10 + size + ((head[5] & 0x10) != 0 ? 10 : 0)`, which includes the footer.
  3. Add `public static String signatureCodec(byte[] head)`. Here `head` is the bytes at
     `audioOffset` (not file offset 0). Return null for null input. Do NOT add one upfront
     minimum-length check. Each rule checks only the bytes it reads and is skipped when the
     head is shorter than that: 4 bytes for `fLaC`, `DSD `, and `FRM8`; 2 bytes for MP3
     sync; 8 bytes for `ftyp`; 12 bytes for RIFF/WAVE and FORM/AIFF. A 4-byte `"fLaC"`
     must return `"FLAC"`. Rules:
     - `head[0..3] == "fLaC"` -> `"FLAC"`
     - `head[0..3] == "RIFF"` and `head[8..11] == "WAVE"` -> `"WAV"`
     - `head[0..3] == "DSD "` (trailing space) -> `"DSF"`
     - `head[0..3] == "FRM8"` -> `"DFF"`
     - `head[0..3] == "FORM"` and `head[8..11]` is `"AIFF"` or `"AIFC"` -> `"AIFF"`
     - `(head[0]&0xFF)==0xFF && (head[1]&0xE0)==0xE0 && (head[1]&0x06)!=0` -> `"MP3"`
       (ADTS AAC has layer 00 and must not match)
     - Anything else, including a head that starts with `"ID3"` and `"ftyp"` at offset
       4, -> null.
  4. Add `public static String storeCodec(String storeMime)`. Use
     `trim().toLowerCase(Locale.ROOT)` with `java.util.Locale`. Return null for null
     input. Mapping:
     - `audio/flac`, `audio/x-flac` -> `"FLAC"`
     - `audio/x-wav`, `audio/wav`, `audio/wave`, `audio/vnd.wave` -> `"WAV"`
     - `audio/mpeg` -> `"MP3"`
     - `audio/aiff`, `audio/x-aiff`, `audio/x-aifc` -> `"AIFF"`
     - `audio/dsf`, `audio/x-dsf` -> `"DSF"`
     - `audio/dff`, `audio/x-dff` -> `"DFF"`
     - Everything else returns null, including `audio/mp4`, `application/octet-stream`,
       `unknown`, and the empty string.
  5. Add `public static String extractorCodec(String mime)`. This is an exact-match table.
     Null returns null.
     - `audio/flac` -> `"FLAC"`
     - `audio/mpeg` -> `"MP3"`
     - `audio/mp4a-latm`, `audio/aac` -> `"AAC"`
     - `audio/alac` -> `"ALAC"`
     - `audio/x-ms-wma` -> `"WMA"`
     - `audio/vorbis`, `audio/ogg` -> `"OGG"`
     - `audio/opus` -> `"OPUS"`
     - `audio/x-wav` -> `"WAV"`
     - `audio/raw` -> null
     - Any other non-null mime is returned unchanged.
  6. Add `public static String codec(byte[] head, String storeMime, String extractorMime)`.
     It returns the first non-null of `signatureCodec(head)`, `storeCodec(storeMime)`, and
     `extractorCodec(extractorMime)`. Its Javadoc must say that `head` is the bytes
     starting at `audioOffset`.
  7. Add `public static int[] parseFlacStreamInfo(byte[] b)`.
     - Return null when `b == null`, when `b.length < 42`, when `b[0..3] != "fLaC"`, or
       when `(b[4] & 0x7F) != 0`, meaning the first block is not STREAMINFO.
     - Otherwise return `{sampleRate, bitDepth}` with the existing formula:
       `sampleRate = ((b[18]&0xFF)<<12)|((b[19]&0xFF)<<4)|((b[20]&0xFF)>>4)` and
       `bitDepth = (((b[20]&0x01)<<4)|((b[21]>>4)&0x0F)) + 1`.
  8. Add `public static String deviceName(String setting, String model)`. If `setting` is
     non-null and `setting.trim()` is non-empty, return the trimmed value. Otherwise return
     `model`, which may be null.
  9. Create `scrobbler/test/FormatRulesTests.java`.
     - Default package: no `package` line. The only allowed core import is
       `import com.akscrobble.core.FormatRules;`, plus `java.*` if needed.
     - Shape: `final class FormatRulesTests { static void run() { TestKit.section("FormatRules"); ... } }`,
       using `TestKit.eq` and `TestKit.check` like `scrobbler/test/RemoteRulesTests.java`.
     - Build byte arrays with a small private helper, for example
       `bytes(String ascii, int length)` that zero-pads to `length`.
     - Required assertions:
       - FLAC signature (`"fLaC"`, padded to 64) + store null + extractor `"audio/raw"` ->
         `"FLAC"`
       - head null + store `"audio/x-wav"` + extractor `"audio/raw"` -> `"WAV"`
       - head null + store null + extractor `"audio/flac"` -> `"FLAC"`
       - `"DSD "` signature + extractor `"audio/raw"` -> `"DSF"`
       - Ungrounded: zero head + store null + extractor `"audio/raw"` -> `null`
       - Ungrounded: store `"application/octet-stream"` + extractor `"audio/raw"` -> `null`
       - ADTS is not MP3: head `FF F1 ...` + store null + extractor `"audio/mp4a-latm"` ->
         `"AAC"`; `signatureCodec` of `FF F1 ...` -> `null`
       - MP3 frame sync `FF FB ...` -> `"MP3"`
       - ftyp: head with `"ftyp"` at offset 4 + store `"audio/mp4"` + extractor
         `"audio/alac"` -> `"ALAC"`
       - RIFF/WAVE -> `"WAV"`, FORM/AIFF -> `"AIFF"`, FRM8 -> `"DFF"`
       - Store `"AUDIO/X-FLAC"` -> `"FLAC"`, which checks case-insensitivity
       - Unknown extractor mime `"audio/x-foo"` passes through unchanged
       - ID3: a 10-byte header `'I','D','3',4,0,0, 0,0,0,20` -> `audioOffset == 30`. The
         same header with flag byte `0x10` -> `40`. A size byte `0x80` -> `0`. A non-ID3
         head -> `0`. Then build a 94-byte array: the 10-byte header, then 20 zero bytes,
         then `"fLaC"` at offset 30, then zeros. Copy it with
         `java.util.Arrays.copyOfRange(arr, 30, 94)` and assert
         `codec(..., null, "audio/raw") == "FLAC"`. Also, `signatureCodec` on a head
         starting with `"ID3"` -> `null`.
       - STREAMINFO: a 42-byte array starting with `"fLaC"`, with `b[4]=0`,
         `b[18]=0x17, b[19]=0x70, b[20]=0x03, b[21]=(byte)0x70`, ->
         `parseFlacStreamInfo` returns `{96000, 24}` (check both elements). A 41-byte
         array -> `null`. A wrong magic -> `null`.
       - deviceName: `("SP3000 Living", "SP3000")` -> `"SP3000 Living"`;
         `("  Den  ", "SP3000")` -> `"Den"`; `(null, "SP3000")` -> `"SP3000"`;
         `("   ", "SP3000")` -> `"SP3000"`; `(null, null)` -> `null`
  10. In `scrobbler/test/ScrobblerTests.java`, add `FormatRulesTests.run();` on the line
      right after `RemoteRulesTests.run();`.
- Acceptance:
  - `bash verify/run_all.sh` passes. The output includes `-- FormatRules --` with only
    PASS lines and `ALL TESTS PASS`.
  - `grep -n "android\." scrobbler/src/com/akscrobble/core/FormatRules.java` prints
    nothing.
  - `RemoteServer.java` is unchanged.
- Verify: `bash verify/run_all.sh`

### Task 2: Wire FormatRules into RemoteServer format, status and NSD

- Files to touch: `scrobbler/src/com/akscrobble/RemoteServer.java`
- Files NOT to touch:
  - `scrobbler/src/com/akscrobble/core/**`
  - `scrobbler/test/**`
  - `verify/**`, `build/**`
  - `scrobbler/AndroidManifest.xml`, `CHANGELOG.md`, `version.txt`
  - In `RemoteServer.java`, the DAR code paths: `buildDarJson`, the setDar handling near
    the `Settings.System.putInt` calls, and the settings observer
- New dependencies: none
- Steps:
  1. Add `import com.akscrobble.core.FormatRules;` in alphabetical order with the other
     `com.akscrobble.core` imports.
  2. Replace `private String queryMediaPath(long mediaId)` with
     `private String[] queryMediaInfo(long mediaId)`. It uses the same query, but the
     projection is `new String[] {MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.MIME_TYPE}`.
     It returns `new String[] {cursor.getString(0), cursor.getString(1)}`. It returns null
     when the cursor is null or empty, or on Throwable, and it still closes the cursor in
     `finally`.
  3. Replace `private static int[] readFlacStreamInfo(String path)` with
     `private static byte[] readAudioHead(String path)`:
     - Open a `FileInputStream`.
     - Read up to 10 bytes in a loop.
     - Compute `int offset = FormatRules.audioOffset(first10)`.
     - When `offset == 0`: read up to 54 more bytes and return the first 10 bytes followed
       by those bytes (64 bytes at most).
     - When `offset > 0`: discard the remaining `offset - 10` bytes with a read loop into
       a scratch buffer (for example `byte[4096]`), reducing the remaining count by each
       read's return value. Return null if a read returns -1. Do not use `skip()`. Then
       read up to 64 fresh bytes.
     - Return a byte array trimmed to the number of bytes actually read.
     - Return null on Throwable. Close the stream in `finally`, as the old method did.
  4. In `buildFormatJson(long mediaId)`:
     - Call `String[] info = queryMediaInfo(mediaId)`. Set
       `String path = info == null ? null : info[0]` and
       `String storeMime = info == null ? null : info[1]`.
     - Keep the extractor block and the loop exactly as the gate. If the extractor throws
       or finds no audio track, the result stays null, and failures stay uncached.
     - Inside the loop, after `sampleRate` is computed from the extractor:
       ```java
       byte[] head = readAudioHead(path);
       String codec = FormatRules.codec(head, storeMime, mime);
       Integer bitDepth = null;
       if ("FLAC".equals(codec)) {
           int[] flac = FormatRules.parseFlacStreamInfo(head);
           if (flac != null) {
               if (flac[0] > 0) sampleRate = flac[0];
               bitDepth = Integer.valueOf(flac[1]);
           }
       }
       ```
       Then build the JSON as today, but call `appendJsonString(json, codec)`. `codec` may
       be null, and `appendJsonString` already writes `null`.
     - Remove the old `if ("audio/flac".equals(mime))` block.
  5. Delete `private static String codecName(String mime)`. Run
     `grep -n "codecName\|readFlacStreamInfo\|queryMediaPath" scrobbler/src/com/akscrobble/RemoteServer.java`
     and confirm it prints nothing.
  6. Add a helper: `private String deviceNameSetting()`. It returns
     `Settings.Global.getString(context.getContentResolver(), "device_name")` inside a
     try/catch Throwable that returns null. Use the literal `"device_name"`, because
     `Settings.Global.DEVICE_NAME` is API 25.
  7. In `buildStatusJson()`, right before `numberField(json, "serverTimeMs", ...)`, add:
     ```java
     stringField(json, "deviceModel", Build.MODEL);
     json.append(',');
     stringField(json, "deviceName", FormatRules.deviceName(deviceNameSetting(), Build.MODEL));
     json.append(',');
     ```
     The field names must be exactly `deviceModel` and `deviceName`, because a client
     consumes them.
  8. In `registerNsd()`, after `info.setPort(port);` and before `registerService`, add:
     ```java
     setTxt(info, "model", Build.MODEL);
     setTxt(info, "name", FormatRules.deviceName(deviceNameSetting(), Build.MODEL));
     ```
     Add a new private static method `setTxt(NsdServiceInfo info, String key, String value)`:
     - If `value == null`, return without doing anything.
     - Otherwise run `try { info.setAttribute(key, value); } catch (IllegalArgumentException tooLong) { Log.w(Const.TAG, "RemoteServer NSD TXT skipped: " + key); }`.
     - Because each attribute fails on its own, registration always goes ahead.
  9. Do not change any other behaviour or text. Do not add Japanese string literals.
- Acceptance:
  - `bash verify/run_all.sh` passes, including the APK build steps.
  - `codecName`, `readFlacStreamInfo`, and `queryMediaPath` no longer exist in
    `RemoteServer.java`.
  - `buildStatusJson` emits `"deviceModel"` and `"deviceName"` before `"serverTimeMs"`.
  - `registerNsd` calls `setAttribute` for `model` and `name`, each guarded on its own.
  - The FLAC path uses `FormatRules.codec` and `FormatRules.parseFlacStreamInfo`,
    whatever the extractor mime is.
  - The DAR code is unchanged (`git diff` shows no changes in `buildDarJson` or the setDar
    branch).
- Verify: `bash verify/run_all.sh`
