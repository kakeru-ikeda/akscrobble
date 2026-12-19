package com.akscrobble;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadata;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;

import com.akscrobble.core.Const;
import com.akscrobble.core.TrackInfo;
import com.akscrobble.core.update.MiniJson;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Minimal LAN HTTP server that lets AKRemote clients see and control the
 * player AKScrobble is currently linked to. Plain ServerSocket based, no
 * external dependencies. All /api/ endpoints require the pairing token in
 * the X-AKRemote-Token header. Started and stopped by ScrobbleService;
 * fully off unless Prefs.REMOTE_ENABLED is set.
 */
public final class RemoteServer {
    /** Supplies the server with the currently active player link. */
    public interface Host {
        String activePackage();
        PlayerLink activeLink();
        TrackInfo activeTrack();
    }

    public static final int DEFAULT_PORT = 8765;

    private static final String NSD_SERVICE_NAME = "AKScrobble";
    private static final String NSD_SERVICE_TYPE = "_akscrobble._tcp";
    private static final String TOKEN_HEADER = "x-akremote-token";
    private static final String CUSTOM_SHUFFLE = "CUSTOM_ACTION_PLAY_SUFFLE_MODE";
    private static final String CUSTOM_REPEAT = "CUSTOM_ACTION_PLAY_REPEAT_MODE";
    private static final String EXTRA_JUMP_INDEX = "CONTROLL_ACTION_OPTON";
    private static final String DAR_ENABLE = "dar_enable";
    private static final String DAR_OPTION = "dar_option";
    private static final int MAX_HEADER_BYTES = 16384;
    private static final int MAX_BODY_BYTES = 65536;
    private static final int SOCKET_TIMEOUT_MS = 30000;
    private static final long SSE_HEARTBEAT_MS = 15000L;

    private final Context context;
    private final Host host;
    private final int port;
    private final String token;
    private final ExecutorService pool;
    private final List<SseClient> sseClients = new ArrayList<SseClient>();

    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private NsdManager nsdManager;
    private NsdManager.RegistrationListener nsdListener;

    private long artMediaId = Long.MIN_VALUE;
    private byte[] artBytes;
    private long formatMediaId = Long.MIN_VALUE;
    private String formatJson;

    public RemoteServer(Context context, Host host) {
        this.context = context.getApplicationContext();
        this.host = host;
        this.port = configuredPort(context);
        this.token = token(context);
        this.pool = Executors.newCachedThreadPool(new ThreadFactory() {
            @Override public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "akremote-http");
                thread.setDaemon(true);
                return thread;
            }
        });
    }

    public int port() {
        return port;
    }

    public static int configuredPort(Context context) {
        int value = new Prefs(context).getInt(Prefs.REMOTE_PORT, 0);
        return value > 0 && value < 65536 ? value : DEFAULT_PORT;
    }

    /** Returns the pairing token, generating and persisting one on first use. */
    public static synchronized String token(Context context) {
        Prefs prefs = new Prefs(context);
        String value = prefs.getString(Prefs.REMOTE_TOKEN);
        if (value == null || value.length() < 16) {
            byte[] raw = new byte[18];
            new SecureRandom().nextBytes(raw);
            StringBuilder hex = new StringBuilder(raw.length * 2);
            for (byte b : raw) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            value = hex.toString();
            prefs.putString(Prefs.REMOTE_TOKEN, value);
        }
        return value;
    }

    /** Best-effort LAN IPv4 address of this device, for display and pairing. */
    public static String localIpv4() {
        String fallback = null;
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                Enumeration<InetAddress> addresses = iface.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                        if (address.isSiteLocalAddress()) return address.getHostAddress();
                        if (fallback == null) fallback = address.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) { }
        return fallback == null ? "0.0.0.0" : fallback;
    }

    public synchronized void start() {
        if (running) return;
        try {
            ServerSocket socket = new ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(port));
            serverSocket = socket;
        } catch (IOException error) {
            Log.e(Const.TAG, "RemoteServer failed to bind port " + port, error);
            return;
        }
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override public void run() {
                acceptLoop();
            }
        }, "akremote-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        registerNsd();
        StatusBus.put("remote", "on");
        StatusBus.put("remote_addr", "http://" + localIpv4() + ":" + port);
        Log.i(Const.TAG, "RemoteServer listening on port " + port);
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        unregisterNsd();
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException ignored) { }
            serverSocket = null;
        }
        synchronized (sseClients) {
            for (SseClient client : sseClients) client.close();
            sseClients.clear();
        }
        pool.shutdownNow();
        StatusBus.put("remote", "off");
        StatusBus.remove("remote_addr");
        Log.i(Const.TAG, "RemoteServer stopped");
    }

    /** Pushes a fresh status event to all SSE subscribers (async). */
    public void notifyChanged() {
        if (!running) return;
        try {
            pool.execute(new Runnable() {
                @Override public void run() {
                    if (running) broadcastStatus();
                }
            });
        } catch (Throwable ignored) { }
    }

    private void acceptLoop() {
        while (running) {
            final Socket client;
            try {
                client = serverSocket.accept();
            } catch (IOException error) {
                if (running) Log.w(Const.TAG, "RemoteServer accept failed", error);
                return;
            }
            try {
                pool.execute(new Runnable() {
                    @Override public void run() {
                        handle(client);
                    }
                });
            } catch (Throwable rejected) {
                try { client.close(); } catch (IOException ignored) { }
            }
        }
    }

    private void handle(Socket client) {
        try {
            client.setSoTimeout(SOCKET_TIMEOUT_MS);
            InputStream in = new BufferedInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();
            String requestLine = readLine(in);
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                sendJson(out, 400, errorJson("bad_request"));
                return;
            }
            String method = parts[0];
            String target = parts[1];
            Map<String, String> headers = readHeaders(in);
            if (headers == null) {
                sendJson(out, 400, errorJson("bad_request"));
                return;
            }
            String path = target;
            String query = "";
            int q = target.indexOf('?');
            if (q >= 0) {
                path = target.substring(0, q);
                query = target.substring(q + 1);
            }
            if (path.startsWith("/api/")
                    && !tokenMatches(headers.get(TOKEN_HEADER))) {
                sendJson(out, 401, errorJson("unauthorized"));
                return;
            }
            if ("GET".equals(method) && "/api/status".equals(path)) {
                sendJson(out, 200, buildStatusJson());
            } else if ("GET".equals(method) && "/api/art".equals(path)) {
                byte[] art = currentArt();
                if (art == null) sendJson(out, 404, errorJson("no_art"));
                else sendBytes(out, 200, "image/jpeg", art);
            } else if ("GET".equals(method) && "/api/events".equals(path)) {
                serveEvents(client, out);
            } else if ("POST".equals(method) && "/api/control".equals(path)) {
                handleControl(in, out, headers);
            } else if ("GET".equals(method) && "/api/library/playlists".equals(path)) {
                sendJson(out, 200, buildPlaylistsJson());
            } else if ("GET".equals(method) && "/api/library/tracks".equals(path)) {
                Long playlistId = parseLongParam(query, "playlistId");
                if (playlistId == null) {
                    sendJson(out, 400, errorJson("missing_playlist_id"));
                } else {
                    sendJson(out, 200, buildTracksJson(playlistId.longValue()));
                }
            } else {
                sendJson(out, 404, errorJson("not_found"));
            }
        } catch (Throwable error) {
            Log.w(Const.TAG, "RemoteServer request failed", error);
            try {
                sendJson(client.getOutputStream(), 500, errorJson("internal_error"));
            } catch (Throwable ignored) { }
        } finally {
            try { client.close(); } catch (IOException ignored) { }
        }
    }

    private void handleControl(InputStream in, OutputStream out,
            Map<String, String> headers) throws IOException {
        int length = 0;
        String lengthHeader = headers.get("content-length");
        if (lengthHeader != null) {
            try { length = Integer.parseInt(lengthHeader.trim()); }
            catch (NumberFormatException ignored) { length = -1; }
        }
        if (length < 0 || length > MAX_BODY_BYTES) {
            sendJson(out, 413, errorJson("body_too_large"));
            return;
        }
        byte[] body = new byte[length];
        int read = 0;
        while (read < length) {
            int n = in.read(body, read, length - read);
            if (n < 0) break;
            read += n;
        }
        Object parsed;
        try {
            parsed = MiniJson.parse(new String(body, 0, read, "UTF-8"));
        } catch (Throwable error) {
            sendJson(out, 400, errorJson("invalid_json"));
            return;
        }
        if (!(parsed instanceof Map)) {
            sendJson(out, 400, errorJson("invalid_json"));
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> request = (Map<String, Object>) parsed;
        try {
            doControl(request);
        } catch (HttpError error) {
            sendJson(out, error.code, errorJson(error.error));
            return;
        }
        sendJson(out, 200, buildStatusJson());
    }

    private void doControl(Map<String, Object> request) throws HttpError {
        Object rawAction = request.get("action");
        if (!(rawAction instanceof String)) throw new HttpError(400, "missing_action");
        String action = (String) rawAction;
        if ("setDar".equals(action)) {
            setDar(request);
            return;
        }
        if ("setVolume".equals(action)) {
            Long value = numberValue(request.get("value"));
            if (value == null) throw new HttpError(400, "missing_value");
            AudioManager audio = (AudioManager)
                    context.getSystemService(Context.AUDIO_SERVICE);
            if (audio == null) throw new HttpError(503, "audio_unavailable");
            int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int clamped = (int) Math.max(0L, Math.min((long) max, value.longValue()));
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, 0);
            return;
        }
        PlayerLink link = host.activeLink();
        if (link == null || !link.isConnected()) {
            throw new HttpError(503, "player_unavailable");
        }
        boolean ok;
        if ("play".equals(action)) {
            ok = link.play();
        } else if ("pause".equals(action)) {
            ok = link.pause();
        } else if ("next".equals(action)) {
            ok = link.skipToNext();
        } else if ("prev".equals(action)) {
            ok = link.skipToPrevious();
        } else if ("seek".equals(action)) {
            Long position = numberValue(request.get("positionMs"));
            if (position == null) throw new HttpError(400, "missing_position_ms");
            ok = link.seekTo(position.longValue());
        } else if ("jumpToIndex".equals(action)) {
            Long index = numberValue(request.get("index"));
            if (index == null) throw new HttpError(400, "missing_index");
            Bundle extras = new Bundle();
            extras.putInt(EXTRA_JUMP_INDEX, index.intValue());
            String mediaId = currentMediaIdString(link);
            ok = link.playFromMediaId(mediaId == null ? "0" : mediaId, extras);
        } else if ("shuffle".equals(action)) {
            ok = link.sendCustomAction(CUSTOM_SHUFFLE, null);
        } else if ("repeat".equals(action)) {
            ok = link.sendCustomAction(CUSTOM_REPEAT, null);
        } else {
            throw new HttpError(400, "unknown_action");
        }
        if (!ok) throw new HttpError(503, "player_unavailable");
    }

    private void setDar(Map<String, Object> request) throws HttpError {
        boolean hasEnabled = request.containsKey("enabled");
        boolean hasOption = request.containsKey("option");
        if (!hasEnabled && !hasOption) throw new HttpError(400, "missing_fields");
        Boolean enabled = null;
        Long option = null;
        if (hasEnabled) {
            enabled = booleanValue(request.get("enabled"));
            if (enabled == null) throw new HttpError(400, "invalid_enabled");
        }
        if (hasOption) {
            option = numberValue(request.get("option"));
            if (option == null) throw new HttpError(400, "invalid_option");
        }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.System.canWrite(context)) {
            throw new HttpError(403, "write_settings_not_granted");
        }
        try {
            ContentResolver resolver = context.getContentResolver();
            if (enabled != null) {
                Settings.System.putInt(resolver, DAR_ENABLE, enabled.booleanValue() ? 1 : 0);
            }
            if (option != null) {
                Settings.System.putInt(resolver, DAR_OPTION, option.intValue());
            }
        } catch (SecurityException error) {
            throw new HttpError(403, "write_settings_not_granted");
        }
    }

    private String currentMediaIdString(PlayerLink link) {
        MediaMetadata metadata = link.currentMetadata();
        if (metadata == null) return null;
        return metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
    }

    // ------------------------------------------------------------------ SSE

    private void serveEvents(Socket client, OutputStream out) throws IOException {
        client.setSoTimeout(0);
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 200 OK\r\n");
        head.append("Content-Type: text/event-stream\r\n");
        head.append("Cache-Control: no-cache\r\n");
        head.append("Connection: keep-alive\r\n\r\n");
        out.write(head.toString().getBytes("UTF-8"));
        out.flush();
        SseClient sse = new SseClient(client, out);
        synchronized (sseClients) {
            sseClients.add(sse);
        }
        try {
            sse.sendEvent("status", buildStatusJson());
            while (running && !client.isClosed()) {
                Thread.sleep(SSE_HEARTBEAT_MS);
                sse.sendRaw(": hb\n\n");
            }
        } catch (Throwable ignored) {
        } finally {
            synchronized (sseClients) {
                sseClients.remove(sse);
            }
            sse.close();
        }
    }

    private void broadcastStatus() {
        String json = buildStatusJson();
        List<SseClient> snapshot;
        synchronized (sseClients) {
            snapshot = new ArrayList<SseClient>(sseClients);
        }
        for (SseClient client : snapshot) {
            try {
                client.sendEvent("status", json);
            } catch (Throwable error) {
                synchronized (sseClients) {
                    sseClients.remove(client);
                }
                client.close();
            }
        }
    }

    private static final class SseClient {
        private final Socket socket;
        private final OutputStream out;

        SseClient(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        synchronized void sendEvent(String event, String data) throws IOException {
            sendRaw("event: " + event + "\ndata: " + data + "\n\n");
        }

        synchronized void sendRaw(String text) throws IOException {
            out.write(text.getBytes("UTF-8"));
            out.flush();
        }

        void close() {
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    // ---------------------------------------------------------------- status

    private String buildStatusJson() {
        PlayerLink link = host.activeLink();
        TrackInfo track = host.activeTrack();
        MediaMetadata metadata = link == null ? null : link.currentMetadata();
        PlaybackState playback = link == null ? null : link.currentPlaybackState();
        boolean connected = link != null && link.isConnected();

        long mediaId = track == null ? -1L : track.mediaId;
        if (metadata != null) {
            String rawId = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
            if (rawId != null) {
                try { mediaId = Long.parseLong(rawId); }
                catch (NumberFormatException ignored) { }
            }
        }

        StringBuilder json = new StringBuilder(512);
        json.append('{');
        stringField(json, "player", host.activePackage());
        json.append(',');
        boolField(json, "connected", connected);
        json.append(',');
        int state = playback == null ? Const.STATE_NONE : playback.getState();
        numberField(json, "state", state);
        json.append(',');
        stringField(json, "stateName", stateName(state));
        json.append(',');
        stringField(json, "title", track == null ? null : track.title);
        json.append(',');
        stringField(json, "artist", track == null ? null : track.artist);
        json.append(',');
        stringField(json, "album", track == null ? null : track.album);
        json.append(',');
        stringField(json, "albumArtist", track == null ? null : track.albumArtist);
        json.append(',');
        numberField(json, "mediaId", mediaId);
        json.append(',');
        numberField(json, "durationMs",
                metadata != null ? metadata.getLong(MediaMetadata.METADATA_KEY_DURATION)
                        : track == null ? 0L : track.durationMs);
        json.append(',');
        numberField(json, "positionMs", playback == null ? 0L : playback.getPosition());
        json.append(',');
        numberField(json, "positionUpdateElapsedMs",
                playback == null ? 0L : playback.getLastPositionUpdateTime());
        json.append(',');
        numberField(json, "positionAtWallMs", System.currentTimeMillis());
        json.append(',');
        json.append("\"speed\":");
        json.append(playback == null ? 0f : playback.getPlaybackSpeed());
        json.append(',');
        numberField(json, "trackNumber",
                metadata != null ? metadata.getLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER)
                        : 0L);
        json.append(',');
        numberField(json, "numTracks",
                metadata != null ? metadata.getLong(MediaMetadata.METADATA_KEY_NUM_TRACKS)
                        : 0L);
        json.append(',');
        json.append("\"volume\":");
        json.append(buildVolumeJson());
        json.append(',');
        json.append("\"battery\":");
        json.append(buildBatteryJson());
        json.append(',');
        json.append("\"dar\":");
        String dar = buildDarJson();
        json.append(dar == null ? "null" : dar);
        json.append(',');
        json.append("\"format\":");
        String format = buildFormatJson(mediaId);
        json.append(format == null ? "null" : format);
        json.append(',');
        numberField(json, "serverTimeMs", System.currentTimeMillis());
        json.append('}');
        return json.toString();
    }

    private String buildVolumeJson() {
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) return "null";
        int current = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        return "{\"current\":" + current + ",\"max\":" + max + "}";
    }

    private String buildBatteryJson() {
        try {
            Intent intent = context.registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (intent == null) return "null";
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            int percent = level >= 0 && scale > 0 ? (int) (level * 100L / scale) : -1;
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
            return "{\"level\":" + percent + ",\"charging\":" + charging + "}";
        } catch (Throwable error) {
            return "null";
        }
    }

    private String buildDarJson() {
        try {
            ContentResolver resolver = context.getContentResolver();
            int enabled = Settings.System.getInt(resolver, DAR_ENABLE);
            int option = Settings.System.getInt(resolver, DAR_OPTION);
            return "{\"enabled\":" + (enabled != 0) + ",\"option\":" + option + "}";
        } catch (Settings.SettingNotFoundException missing) {
            return null;
        } catch (Throwable error) {
            return null;
        }
    }

    // ------------------------------------------------------------- album art

    private byte[] currentArt() {
        PlayerLink link = host.activeLink();
        if (link == null) return null;
        MediaMetadata metadata = link.currentMetadata();
        if (metadata == null) return null;
        long mediaId = -1L;
        String rawId = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        if (rawId != null) {
            try { mediaId = Long.parseLong(rawId); }
            catch (NumberFormatException ignored) { }
        }
        synchronized (this) {
            if (artBytes != null && mediaId == artMediaId) return artBytes;
        }
        Bitmap bitmap = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
        if (bitmap == null) return null;
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, bytes)) return null;
            byte[] result = bytes.toByteArray();
            synchronized (this) {
                artMediaId = mediaId;
                artBytes = result;
            }
            return result;
        } catch (Throwable error) {
            return null;
        }
    }

    // ---------------------------------------------------------------- format

    private String buildFormatJson(long mediaId) {
        if (mediaId <= 0L) return null;
        synchronized (this) {
            if (mediaId == formatMediaId) return formatJson;
        }
        String result = null;
        String path = queryMediaPath(mediaId);
        if (path != null) {
            MediaExtractor extractor = new MediaExtractor();
            try {
                extractor.setDataSource(path);
                for (int i = 0; i < extractor.getTrackCount(); i++) {
                    MediaFormat format = extractor.getTrackFormat(i);
                    String mime = format.getString(MediaFormat.KEY_MIME);
                    if (mime == null || !mime.startsWith("audio/")) continue;
                    int sampleRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                            ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 0;
                    Integer bitDepth = null;
                    if ("audio/flac".equals(mime)) {
                        int[] flac = readFlacStreamInfo(path);
                        if (flac != null) {
                            if (sampleRate <= 0) sampleRate = flac[0];
                            bitDepth = Integer.valueOf(flac[1]);
                        }
                    }
                    StringBuilder json = new StringBuilder();
                    json.append("{\"sampleRate\":").append(sampleRate);
                    json.append(",\"bitDepth\":");
                    json.append(bitDepth == null ? "null" : bitDepth.toString());
                    json.append(",\"codec\":");
                    appendJsonString(json, codecName(mime));
                    json.append('}');
                    result = json.toString();
                    break;
                }
            } catch (Throwable error) {
                result = null;
            } finally {
                extractor.release();
            }
        }
        synchronized (this) {
            formatMediaId = mediaId;
            formatJson = result;
        }
        return result;
    }

    private String queryMediaPath(long mediaId) {
        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    new String[] {MediaStore.Audio.Media.DATA},
                    MediaStore.Audio.Media._ID + "=?",
                    new String[] {Long.toString(mediaId)}, null);
            if (cursor == null || !cursor.moveToFirst()) return null;
            return cursor.getString(0);
        } catch (Throwable error) {
            return null;
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    /** Reads sample rate and bits per sample from a FLAC STREAMINFO block. */
    private static int[] readFlacStreamInfo(String path) {
        InputStream in = null;
        try {
            in = new FileInputStream(path);
            byte[] head = new byte[42];
            int read = 0;
            while (read < head.length) {
                int n = in.read(head, read, head.length - read);
                if (n < 0) return null;
                read += n;
            }
            if (head[0] != 'f' || head[1] != 'L' || head[2] != 'a' || head[3] != 'C') {
                return null;
            }
            int sampleRate = ((head[18] & 0xFF) << 12) | ((head[19] & 0xFF) << 4)
                    | ((head[20] & 0xFF) >> 4);
            int bitDepth = (((head[20] & 0x01) << 4) | ((head[21] >> 4) & 0x0F)) + 1;
            return new int[] {sampleRate, bitDepth};
        } catch (Throwable error) {
            return null;
        } finally {
            if (in != null) {
                try { in.close(); } catch (IOException ignored) { }
            }
        }
    }

    private static String codecName(String mime) {
        if ("audio/flac".equals(mime)) return "FLAC";
        if ("audio/mpeg".equals(mime)) return "MP3";
        if ("audio/mp4a-latm".equals(mime) || "audio/aac".equals(mime)) return "AAC";
        if ("audio/x-ms-wma".equals(mime)) return "WMA";
        if ("audio/vorbis".equals(mime) || "audio/ogg".equals(mime)) return "OGG";
        if ("audio/opus".equals(mime)) return "OPUS";
        if ("audio/raw".equals(mime) || "audio/x-wav".equals(mime)) return "WAV";
        return mime;
    }

    // --------------------------------------------------------------- library

    private String buildPlaylistsJson() {
        long currentMediaId = -1L;
        long numTracks = 0L;
        PlayerLink link = host.activeLink();
        if (link != null) {
            MediaMetadata metadata = link.currentMetadata();
            if (metadata != null) {
                String rawId = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
                if (rawId != null) {
                    try { currentMediaId = Long.parseLong(rawId); }
                    catch (NumberFormatException ignored) { }
                }
                numTracks = metadata.getLong(MediaMetadata.METADATA_KEY_NUM_TRACKS);
            }
        }
        StringBuilder json = new StringBuilder();
        json.append("{\"playlists\":[");
        long currentPlaylistId = -1L;
        int matchCount = 0;
        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(
                    MediaStore.Audio.Playlists.EXTERNAL_CONTENT_URI,
                    new String[] {MediaStore.Audio.Playlists._ID,
                            MediaStore.Audio.Playlists.NAME},
                    null, null, MediaStore.Audio.Playlists.NAME);
            boolean first = true;
            while (cursor != null && cursor.moveToNext()) {
                long id = cursor.getLong(0);
                String name = cursor.getString(1);
                List<Long> memberIds = playlistMemberIds(id);
                boolean containsCurrent = currentMediaId > 0L
                        && memberIds.contains(Long.valueOf(currentMediaId));
                boolean candidate = numTracks > 0L && memberIds.size() == numTracks
                        && containsCurrent;
                if (candidate) {
                    matchCount++;
                    currentPlaylistId = id;
                }
                if (!first) json.append(',');
                first = false;
                json.append("{\"id\":").append(id);
                json.append(",\"name\":");
                appendJsonString(json, name);
                json.append(",\"trackCount\":").append(memberIds.size());
                json.append(",\"containsCurrentTrack\":").append(containsCurrent);
                json.append('}');
            }
        } catch (Throwable error) {
            Log.w(Const.TAG, "RemoteServer playlist query failed", error);
        } finally {
            if (cursor != null) cursor.close();
        }
        json.append(']');
        // Only claim a current context when exactly one playlist matches both
        // the session track count and current track membership.
        if (matchCount == 1) {
            json.append(",\"currentPlaylistId\":").append(currentPlaylistId);
        }
        json.append('}');
        return json.toString();
    }

    private List<Long> playlistMemberIds(long playlistId) {
        List<Long> result = new ArrayList<Long>();
        Cursor cursor = null;
        try {
            Uri uri = MediaStore.Audio.Playlists.Members.getContentUri(
                    "external", playlistId);
            cursor = context.getContentResolver().query(uri,
                    new String[] {MediaStore.Audio.Playlists.Members.AUDIO_ID},
                    null, null, MediaStore.Audio.Playlists.Members.PLAY_ORDER);
            while (cursor != null && cursor.moveToNext()) {
                result.add(Long.valueOf(cursor.getLong(0)));
            }
        } catch (Throwable error) {
            Log.w(Const.TAG, "RemoteServer member query failed", error);
        } finally {
            if (cursor != null) cursor.close();
        }
        return result;
    }

    private String buildTracksJson(long playlistId) {
        StringBuilder json = new StringBuilder();
        json.append("{\"playlistId\":").append(playlistId).append(",\"tracks\":[");
        Uri uri = MediaStore.Audio.Playlists.Members.getContentUri("external", playlistId);
        String[] fullProjection = {
            MediaStore.Audio.Playlists.Members.AUDIO_ID,
            MediaStore.Audio.Playlists.Members.PLAY_ORDER,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION
        };
        Cursor cursor = null;
        boolean first = true;
        try {
            cursor = context.getContentResolver().query(uri, fullProjection, null, null,
                    MediaStore.Audio.Playlists.Members.PLAY_ORDER);
            int index = 0;
            while (cursor != null && cursor.moveToNext()) {
                if (!first) json.append(',');
                first = false;
                appendTrackJson(json, index++, cursor.getLong(0), cursor.getLong(1),
                        cursor.getString(2), cursor.getString(3), cursor.getString(4),
                        cursor.getLong(5));
            }
        } catch (Throwable error) {
            // Some providers only expose ids on the members table; fall back to
            // resolving metadata per track from the audio table.
            if (cursor != null) {
                cursor.close();
                cursor = null;
            }
            try {
                cursor = context.getContentResolver().query(uri,
                        new String[] {MediaStore.Audio.Playlists.Members.AUDIO_ID,
                                MediaStore.Audio.Playlists.Members.PLAY_ORDER},
                        null, null, MediaStore.Audio.Playlists.Members.PLAY_ORDER);
                int index = 0;
                while (cursor != null && cursor.moveToNext()) {
                    long audioId = cursor.getLong(0);
                    long playOrder = cursor.getLong(1);
                    String[] meta = queryTrackMeta(audioId);
                    if (!first) json.append(',');
                    first = false;
                    appendTrackJson(json, index++, audioId, playOrder,
                            meta[0], meta[1], meta[2],
                            meta[3] == null ? 0L : Long.parseLong(meta[3]));
                }
            } catch (Throwable fallbackError) {
                Log.w(Const.TAG, "RemoteServer tracks query failed", fallbackError);
            }
        } finally {
            if (cursor != null) cursor.close();
        }
        json.append("]}");
        return json.toString();
    }

    private void appendTrackJson(StringBuilder json, int index, long audioId, long playOrder,
            String title, String artist, String album, long durationMs) {
        json.append("{\"index\":").append(index);
        json.append(",\"audioId\":").append(audioId);
        json.append(",\"playOrder\":").append(playOrder);
        json.append(",\"title\":");
        appendJsonString(json, title);
        json.append(",\"artist\":");
        appendJsonString(json, artist);
        json.append(",\"album\":");
        appendJsonString(json, album);
        json.append(",\"durationMs\":").append(durationMs);
        json.append('}');
    }

    private String[] queryTrackMeta(long audioId) {
        String[] result = new String[4];
        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    new String[] {MediaStore.Audio.Media.TITLE,
                            MediaStore.Audio.Media.ARTIST,
                            MediaStore.Audio.Media.ALBUM,
                            MediaStore.Audio.Media.DURATION},
                    MediaStore.Audio.Media._ID + "=?",
                    new String[] {Long.toString(audioId)}, null);
            if (cursor != null && cursor.moveToFirst()) {
                result[0] = cursor.getString(0);
                result[1] = cursor.getString(1);
                result[2] = cursor.getString(2);
                result[3] = Long.toString(cursor.getLong(3));
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
        return result;
    }

    // ------------------------------------------------------------------- NSD

    private void registerNsd() {
        try {
            nsdManager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
            if (nsdManager == null) return;
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName(NSD_SERVICE_NAME);
            info.setServiceType(NSD_SERVICE_TYPE);
            info.setPort(port);
            nsdListener = new NsdManager.RegistrationListener() {
                @Override public void onServiceRegistered(NsdServiceInfo serviceInfo) {
                    Log.i(Const.TAG, "RemoteServer NSD registered: "
                            + serviceInfo.getServiceName());
                }

                @Override public void onRegistrationFailed(
                        NsdServiceInfo serviceInfo, int errorCode) {
                    Log.w(Const.TAG, "RemoteServer NSD registration failed: " + errorCode);
                }

                @Override public void onServiceUnregistered(NsdServiceInfo serviceInfo) { }

                @Override public void onUnregistrationFailed(
                        NsdServiceInfo serviceInfo, int errorCode) {
                    Log.w(Const.TAG, "RemoteServer NSD unregistration failed: " + errorCode);
                }
            };
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, nsdListener);
        } catch (Throwable error) {
            Log.w(Const.TAG, "RemoteServer NSD unavailable", error);
            nsdManager = null;
            nsdListener = null;
        }
    }

    private void unregisterNsd() {
        if (nsdManager != null && nsdListener != null) {
            try { nsdManager.unregisterService(nsdListener); }
            catch (Throwable ignored) { }
        }
        nsdManager = null;
        nsdListener = null;
    }

    // -------------------------------------------------------------- HTTP core

    private boolean tokenMatches(String provided) {
        if (provided == null) return false;
        byte[] expected = token.getBytes();
        byte[] actual = provided.trim().getBytes();
        return MessageDigest.isEqual(expected, actual);
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int b;
        boolean any = false;
        while ((b = in.read()) >= 0) {
            any = true;
            if (b == '\n') break;
            buffer.write(b);
            if (buffer.size() > MAX_HEADER_BYTES) throw new IOException("line too long");
        }
        if (!any) return null;
        byte[] bytes = buffer.toByteArray();
        int length = bytes.length;
        if (length > 0 && bytes[length - 1] == '\r') length--;
        return new String(bytes, 0, length, "UTF-8");
    }

    private static Map<String, String> readHeaders(InputStream in) throws IOException {
        Map<String, String> headers = new LinkedHashMap<String, String>();
        String line;
        while ((line = readLine(in)) != null) {
            if (line.length() == 0) return headers;
            int colon = line.indexOf(':');
            if (colon <= 0) return null;
            headers.put(line.substring(0, colon).trim().toLowerCase(),
                    line.substring(colon + 1).trim());
        }
        return null;
    }

    private static void sendJson(OutputStream out, int code, String json) throws IOException {
        sendBytes(out, code, "application/json; charset=utf-8", json.getBytes("UTF-8"));
    }

    private static void sendBytes(OutputStream out, int code, String contentType, byte[] body)
            throws IOException {
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        head.append("Content-Type: ").append(contentType).append("\r\n");
        head.append("Content-Length: ").append(body.length).append("\r\n");
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes("UTF-8"));
        out.write(body);
        out.flush();
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 413: return "Payload Too Large";
            case 503: return "Service Unavailable";
            default: return "Internal Server Error";
        }
    }

    // -------------------------------------------------------------- JSON help

    private static String errorJson(String error) {
        StringBuilder json = new StringBuilder();
        json.append('{');
        stringField(json, "error", error);
        json.append('}');
        return json.toString();
    }

    private static void stringField(StringBuilder json, String name, String value) {
        appendJsonString(json, name);
        json.append(':');
        appendJsonString(json, value);
    }

    private static void numberField(StringBuilder json, String name, long value) {
        appendJsonString(json, name);
        json.append(':').append(value);
    }

    private static void boolField(StringBuilder json, String name, boolean value) {
        appendJsonString(json, name);
        json.append(':').append(value);
    }

    private static void appendJsonString(StringBuilder json, String value) {
        if (value == null) {
            json.append("null");
            return;
        }
        json.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': json.append("\\\""); break;
                case '\\': json.append("\\\\"); break;
                case '\n': json.append("\\n"); break;
                case '\r': json.append("\\r"); break;
                case '\t': json.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        json.append("\\u");
                        String hex = Integer.toHexString(c);
                        for (int pad = hex.length(); pad < 4; pad++) json.append('0');
                        json.append(hex);
                    } else {
                        json.append(c);
                    }
            }
        }
        json.append('"');
    }

    private static String stateName(int state) {
        switch (state) {
            case PlaybackState.STATE_STOPPED: return "stopped";
            case PlaybackState.STATE_PAUSED: return "paused";
            case PlaybackState.STATE_PLAYING: return "playing";
            case PlaybackState.STATE_FAST_FORWARDING: return "fast_forwarding";
            case PlaybackState.STATE_REWINDING: return "rewinding";
            case PlaybackState.STATE_BUFFERING: return "buffering";
            case PlaybackState.STATE_ERROR: return "error";
            case PlaybackState.STATE_CONNECTING: return "connecting";
            case PlaybackState.STATE_SKIPPING_TO_PREVIOUS: return "skipping_to_previous";
            case PlaybackState.STATE_SKIPPING_TO_NEXT: return "skipping_to_next";
            case PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM: return "skipping_to_queue_item";
            default: return "none";
        }
    }

    private static Long numberValue(Object value) {
        if (value instanceof Number) return Long.valueOf(((Number) value).longValue());
        if (value instanceof String) {
            try { return Long.valueOf(((String) value).trim()); }
            catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }

    private static Boolean booleanValue(Object value) {
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof String) {
            if ("true".equalsIgnoreCase((String) value)) return Boolean.TRUE;
            if ("false".equalsIgnoreCase((String) value)) return Boolean.FALSE;
        }
        return null;
    }

    private static Long parseLongParam(String query, String name) {
        if (query == null) return null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            if (name.equals(pair.substring(0, eq))) {
                try { return Long.valueOf(pair.substring(eq + 1).trim()); }
                catch (NumberFormatException ignored) { return null; }
            }
        }
        return null;
    }

    private static final class HttpError extends Exception {
        final int code;
        final String error;

        HttpError(int code, String error) {
            super(error);
            this.code = code;
            this.error = error;
        }
    }
}
