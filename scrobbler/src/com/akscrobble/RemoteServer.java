package com.akscrobble;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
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
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;

import com.akscrobble.core.ClientTokens;
import com.akscrobble.core.Const;
import com.akscrobble.core.FormatRules;
import com.akscrobble.core.RemoteRules;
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
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Minimal LAN HTTP server that lets AKRemote clients see and control the
 * player AKScrobble is currently linked to. Plain ServerSocket based, no
 * external dependencies. Only private-network peers are accepted and every
 * request
 * except POST /api/pair requires a paired client's token in the X-AKRemote-Token
 * header. Started and stopped by ScrobbleService;
 * fully off unless Prefs.REMOTE_ENABLED is set.
 */
public final class RemoteServer {
    /** Supplies the server with the currently active player link. */
    public interface Host {
        /** Called from server threads; all three must be thread safe. */
        String activePackage();
        PlayerLink link(String pkg);
        TrackInfo track(String pkg);
    }

    public static final int DEFAULT_PORT = 8765;

    private static final String NSD_SERVICE_NAME = "AKScrobble";
    private static final String NSD_SERVICE_TYPE = "_akscrobble._tcp";
    private static final String TOKEN_HEADER = "x-akremote-token";
    private static final int MAX_HEADER_BYTES = 16384;
    private static final int MAX_BODY_BYTES = 65536;
    private static final int SOCKET_TIMEOUT_MS = 10000;
    private static final long REQUEST_DEADLINE_MS = 20000L;
    private static final long SSE_WRITE_DEADLINE_MS = 10000L;
    private static final int MAX_PAIR_BODY_BYTES = 4096;
    private static final int MAX_CONNECTIONS = 24;
    private static final int MAX_SSE_CLIENTS = 6;
    private static final long SSE_HEARTBEAT_MS = 15000L;
    private static final long MODE_STALE_MS = 3000L;
    private static final long MODE_MIN_INTERVAL_MS = 1000L;
    private static final long MODE_QUERY_TIMEOUT_MS = 1500L;
    private static final long MODE_WAIT_MS = 500L;
    private static final long MODE_POST_CONTROL_DELAY_MS = 1000L;

    private static volatile RemoteServer active;

    private final Context context;
    private final Host host;
    private final int port;
    private final List<SseClient> sseClients = new ArrayList<SseClient>();
    /** Accepted sockets; the value is the authenticated client name, if any. */
    private final Map<Socket, String> openSockets = new HashMap<Socket, String>();
    private final Object sseLock = new Object();
    private final Object formatLock = new Object();
    private final Object modeLock = new Object();
    private final Object modeControlLock = new Object();
    private final AtomicBoolean pushPending = new AtomicBoolean();

    private volatile boolean running;
    private ServerSocket serverSocket;
    private volatile ExecutorService pool;
    private volatile ExecutorService pusher;
    private volatile ScheduledThreadPoolExecutor watchdog;
    private ContentObserver settingsObserver;
    private NsdManager nsdManager;
    private NsdManager.RegistrationListener nsdListener;

    /** Guarded by sseLock: the latest pushed status and its sequence number. */
    private String latestStatus;
    private long statusVersion;

    private long formatMediaId = Long.MIN_VALUE;
    private String formatJson;

    /** Guarded by modeLock. */
    private PlayerLink modeLink;
    /** Guarded by modeLock. */
    private int modeGeneration = -1;
    /** Guarded by modeLock; -1 means unknown. */
    private int shuffleMode = -1;
    /** Guarded by modeLock; -1 means unknown. */
    private int repeatMode = -1;
    /** Guarded by modeLock. */
    private long modesAtElapsed = -1L;
    /** Guarded by modeLock. */
    private long modesVersion;
    /** Guarded by modeLock. */
    private long commandStamp;
    /** Guarded by modeLock. */
    private long queryCounter;
    /** Guarded by modeLock; 0 means no query in flight. */
    private long inFlightId;
    /** Guarded by modeLock. */
    private long inFlightStartedElapsed;
    /** Guarded by modeLock. */
    private long lastQueryElapsed = -1L;
    /** Guarded by modeLock; elapsed time of the last successful mode command. */
    private long lastCommandElapsed = -1L;
    /** Guarded by modeLock. */
    private boolean refreshPending;
    /** Guarded by modeLock. */
    private boolean deferredScheduled;
    /** Guarded by modeLock. */
    private long seenMediaId = Long.MIN_VALUE;

    public RemoteServer(Context context, Host host) {
        this.context = context.getApplicationContext();
        this.host = host;
        this.port = configuredPort(context);
    }

    public int port() {
        return port;
    }

    public static int configuredPort(Context context) {
        int value = new Prefs(context).getInt(Prefs.REMOTE_PORT, 0);
        return value > 0 && value < 65536 ? value : DEFAULT_PORT;
    }

    /** The listening server, or null. */
    static RemoteServer active() {
        return active;
    }

    /** Names of the paired clients that hold a live event stream. */
    static Set<String> connectedClients() {
        Set<String> names = new TreeSet<String>();
        RemoteServer server = active;
        if (server == null) return names;
        synchronized (server.sseLock) {
            for (SseClient client : server.sseClients) {
                if (!client.closed) names.add(client.name);
            }
        }
        return names;
    }

    /** Revokes the client's token, then drops its live connections. */
    static void revokeClient(Context context, String name) {
        RemotePairing.revoke(context, name);
        RemoteServer server = active;
        if (server != null) server.drop(name);
    }

    private void drop(String name) {
        synchronized (sseLock) {
            for (int i = sseClients.size() - 1; i >= 0; i--) {
                if (name.equals(sseClients.get(i).name)) sseClients.remove(i).close();
            }
            sseLock.notifyAll();
        }
        synchronized (openSockets) {
            for (Map.Entry<Socket, String> entry : openSockets.entrySet()) {
                if (name.equals(entry.getValue())) closeQuietly(entry.getKey());
            }
        }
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

    /** Returns false when the port cannot be bound. */
    public synchronized boolean start() {
        if (running) return true;
        final ServerSocket socket;
        try {
            socket = new ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(port));
        } catch (IOException error) {
            Log.e(Const.TAG, "RemoteServer failed to bind port " + port, error);
            StatusBus.put("remote", "error");
            return false;
        }
        serverSocket = socket;
        ThreadFactory threads = new ThreadFactory() {
            @Override public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "akremote-worker");
                thread.setDaemon(true);
                return thread;
            }
        };
        pool = new ThreadPoolExecutor(0, MAX_CONNECTIONS, 60L, TimeUnit.SECONDS,
                new SynchronousQueue<Runnable>(), threads);
        pusher = Executors.newSingleThreadExecutor(threads);
        watchdog = new ScheduledThreadPoolExecutor(1, threads);
        watchdog.setRemoveOnCancelPolicy(true);
        running = true;
        Thread acceptThread = new Thread(new Runnable() {
            @Override public void run() {
                acceptLoop(socket);
            }
        }, "akremote-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        // Volume and DAR live in Settings.System and fire no player callback.
        settingsObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override public void onChange(boolean selfChange) {
                notifyChanged();
            }
        };
        context.getContentResolver().registerContentObserver(
                Settings.System.CONTENT_URI, true, settingsObserver);
        registerNsd();
        active = this;
        StatusBus.put("remote", "on");
        StatusBus.put("remote_addr", "http://" + localIpv4() + ":" + port);
        Log.i(Const.TAG, "RemoteServer listening on port " + port);
        return true;
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        if (active == this) active = null;
        unregisterNsd();
        context.getContentResolver().unregisterContentObserver(settingsObserver);
        try { serverSocket.close(); } catch (IOException ignored) { }
        synchronized (sseLock) {
            for (SseClient client : sseClients) client.close();
            sseClients.clear();
            sseLock.notifyAll();
        }
        synchronized (openSockets) {
            for (Socket socket : openSockets.keySet()) closeQuietly(socket);
            openSockets.clear();
        }
        pool.shutdownNow();
        pusher.shutdownNow();
        watchdog.shutdownNow();
        StatusBus.put("remote", "off");
        StatusBus.remove("remote_addr");
        Log.i(Const.TAG, "RemoteServer stopped");
    }

    /** Pushes a fresh status event to all SSE subscribers (async, coalesced). */
    public void notifyChanged() {
        ExecutorService executor = pusher;
        if (!running || executor == null || !pushPending.compareAndSet(false, true)) return;
        try {
            executor.execute(new Runnable() {
                @Override public void run() {
                    pushPending.set(false);
                    try {
                        pollModeTriggers();
                        if (running) broadcastStatus();
                    } catch (Throwable error) {
                        Log.w(Const.TAG, "RemoteServer push failed", error);
                    }
                }
            });
        } catch (Throwable rejected) {
            pushPending.set(false);
        }
    }

    private void acceptLoop(ServerSocket server) {
        while (running && !server.isClosed()) {
            final Socket client;
            try {
                client = server.accept();
            } catch (IOException error) {
                if (!running || server.isClosed()) return;
                Log.w(Const.TAG, "RemoteServer accept failed", error);
                SystemClock.sleep(1000L);
                continue;
            }
            if (!RemoteRules.isLanPeer(client.getInetAddress())) {
                closeQuietly(client);
                continue;
            }
            synchronized (openSockets) {
                openSockets.put(client, null);
            }
            try {
                pool.execute(new Runnable() {
                    @Override public void run() {
                        handle(client);
                    }
                });
            } catch (Throwable rejected) {
                release(client);
            }
        }
    }

    private void release(Socket client) {
        synchronized (openSockets) {
            openSockets.remove(client);
        }
        closeQuietly(client);
    }

    private static void closeQuietly(Socket socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }

    /** Closes the socket if the guarded I/O does not finish in time. */
    private ScheduledFuture<?> deadline(final Socket socket, long delayMs) {
        return watchdog.schedule(new Runnable() {
            @Override public void run() {
                closeQuietly(socket);
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private void handle(Socket client) {
        ScheduledFuture<?> timeout = null;
        try {
            timeout = deadline(client, REQUEST_DEADLINE_MS);
            client.setSoTimeout(SOCKET_TIMEOUT_MS);
            InputStream in = new BufferedInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();
            String requestLine = readLine(in, MAX_HEADER_BYTES);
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
            // The bootstrap route: the pairing code is its only credential.
            if ("POST".equals(method) && "/api/pair".equals(path)) {
                handlePair(in, out, headers);
                return;
            }
            String token = headers.get(TOKEN_HEADER);
            String clientName = RemotePairing.clientFor(context, token);
            if (clientName == null) {
                sendJson(out, 401, errorJson("unauthorized"));
                return;
            }
            synchronized (openSockets) {
                openSockets.put(client, clientName);
            }
            if ("GET".equals(method) && "/api/status".equals(path)) {
                sendJson(out, 200, buildStatusJson());
            } else if ("GET".equals(method) && "/api/art".equals(path)) {
                byte[] art = currentArt();
                if (art == null) sendJson(out, 404, errorJson("no_art"));
                else sendBytes(out, 200, "image/jpeg", art);
            } else if ("GET".equals(method) && "/api/events".equals(path)) {
                timeout.cancel(false);
                serveEvents(client, out, token);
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
            if (timeout != null) timeout.cancel(false);
            release(client);
        }
    }

    private void handlePair(InputStream in, OutputStream out,
            Map<String, String> headers) throws IOException {
        Map<String, Object> request = readJsonObject(in, out, headers, MAX_PAIR_BODY_BYTES);
        if (request == null) return;
        String name = ClientTokens.cleanName(request.get("clientName"));
        if (name == null) {
            sendJson(out, 400, errorJson("invalid_client_name"));
            return;
        }
        Object code = request.get("code");
        String token = code instanceof String
                ? RemotePairing.pair(context, ((String) code).replace(" ", ""), name) : null;
        if (token == null) {
            sendJson(out, 403, errorJson("invalid_code"));
            return;
        }
        // Re-pairing replaced this name's token; end sessions using the old one.
        drop(name);
        StringBuilder json = new StringBuilder("{");
        stringField(json, "token", token);
        sendJson(out, 200, json.append('}').toString());
    }

    private void handleControl(InputStream in, OutputStream out,
            Map<String, String> headers) throws IOException {
        Map<String, Object> request = readJsonObject(in, out, headers, MAX_BODY_BYTES);
        if (request == null) return;
        try {
            doControl(RemoteRules.parse(request));
        } catch (HttpError error) {
            sendJson(out, error.code, errorJson(error.error));
            return;
        }
        sendJson(out, 200, "{\"ok\":true}");
    }

    /** Returns null after answering with an error. */
    private Map<String, Object> readJsonObject(InputStream in, OutputStream out,
            Map<String, String> headers, int limit) throws IOException {
        int length = 0;
        String lengthHeader = headers.get("content-length");
        if (lengthHeader != null) {
            try { length = Integer.parseInt(lengthHeader.trim()); }
            catch (NumberFormatException ignored) { length = -1; }
        }
        if (length < 0) {
            sendJson(out, 400, errorJson("bad_request"));
            return null;
        }
        if (length > limit) {
            sendJson(out, 413, errorJson("body_too_large"));
            return null;
        }
        byte[] body = new byte[length];
        int read = 0;
        while (read < length) {
            int n = in.read(body, read, length - read);
            if (n < 0) break;
            read += n;
        }
        if (read < length) {
            sendJson(out, 400, errorJson("bad_request"));
            return null;
        }
        Object parsed;
        try {
            parsed = MiniJson.parse(new String(body, 0, read, "UTF-8"));
        } catch (Throwable error) {
            sendJson(out, 400, errorJson("invalid_json"));
            return null;
        }
        if (!(parsed instanceof Map)) {
            sendJson(out, 400, errorJson("invalid_json"));
            return null;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) parsed;
        return result;
    }

    private void doControl(RemoteRules.Command command) throws HttpError {
        if (command.error != null) throw new HttpError(400, command.error);
        String action = command.action;
        if ("setDar".equals(action)) {
            setDar(command);
            return;
        }
        if ("setVolume".equals(action)) {
            setVolume(command.value);
            return;
        }
        String pkg = host.activePackage();
        PlayerLink link = pkg == null ? null : host.link(pkg);
        if (link == null || !link.isConnected()) {
            throw new HttpError(503, "player_unavailable");
        }
        boolean akMusicOnly = "jumpToIndex".equals(action) || "shuffle".equals(action)
                || "repeat".equals(action);
        if (akMusicOnly && !Const.PKG_AKMUSIC.equals(pkg)) {
            throw new HttpError(409, "unsupported_by_player");
        }
        MediaMetadata metadata = link.currentMetadata();
        boolean ok = false;
        if ("play".equals(action)) {
            ok = link.play();
        } else if ("pause".equals(action)) {
            ok = link.pause();
        } else if ("next".equals(action)) {
            ok = link.skipToNext();
        } else if ("prev".equals(action)) {
            ok = link.skipToPrevious();
        } else if ("seek".equals(action)) {
            long duration = metadata == null ? 0L
                    : metadata.getLong(MediaMetadata.METADATA_KEY_DURATION);
            ok = link.seekTo(RemoteRules.clamp(command.value, 0L,
                    duration > 0L ? duration : Long.MAX_VALUE));
        } else if ("jumpToIndex".equals(action)) {
            long numTracks = metadata == null ? 0L
                    : metadata.getLong(MediaMetadata.METADATA_KEY_NUM_TRACKS);
            // Never hand AKMusic an index that cannot be checked.
            if (numTracks <= 0L) throw new HttpError(409, "track_count_unknown");
            if (command.value >= numTracks) {
                throw new HttpError(400, "index_out_of_range");
            }
            Bundle extras = new Bundle();
            extras.putInt(RemoteRules.EXTRA_JUMP_INDEX, (int) command.value);
            String mediaId = metadata == null ? null
                    : metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
            ok = link.playFromMediaId(mediaId == null ? "0" : mediaId, extras);
        } else if ("shuffle".equals(action) || "repeat".equals(action)) {
            controlMode(link, "shuffle".equals(action), command);
            return;
        }
        if (!ok) throw new HttpError(503, "player_unavailable");
    }

    private void controlMode(PlayerLink link, boolean shuffle, RemoteRules.Command command)
            throws HttpError {
        synchronized (modeControlLock) {
            int target;
            if (command.mode != null) {
                target = command.mode.intValue();
            } else {
                Integer current = awaitCurrentMode(link, shuffle);
                if (current == null) throw new HttpError(503, "player_unavailable");
                target = shuffle ? RemoteRules.nextShuffle(current.intValue())
                        : RemoteRules.nextRepeat(current.intValue());
            }
            Bundle extras = new Bundle();
            extras.putInt(shuffle ? RemoteRules.EXTRA_SHUFFLE : RemoteRules.EXTRA_REPEAT, target);
            boolean ok = link.sendCustomAction(
                    shuffle ? RemoteRules.CUSTOM_SHUFFLE : RemoteRules.CUSTOM_REPEAT, extras);
            if (!ok) throw new HttpError(503, "player_unavailable");
            recordCommandedMode(link, shuffle, target);
        }
        notifyChanged();
        requestModeRefresh(link, false, MODE_POST_CONTROL_DELAY_MS);
    }

    private void recordCommandedMode(PlayerLink link, boolean shuffle, int target) {
        synchronized (modeLock) {
            syncModeLinkLocked(link);
            if (shuffle) shuffleMode = target;
            else repeatMode = target;
            long now = SystemClock.elapsedRealtime();
            modesAtElapsed = now;
            lastCommandElapsed = now;
            commandStamp++;
            modesVersion++;
            modeLock.notifyAll();
        }
    }

    private Integer awaitCurrentMode(PlayerLink link, boolean shuffle) {
        long startVersion;
        synchronized (modeLock) {
            syncModeLinkLocked(link);
            startVersion = modesVersion;
            long now = SystemClock.elapsedRealtime();
            int cached = shuffle ? shuffleMode : repeatMode;
            if (!RemoteRules.isStale(lastCommandElapsed, now, MODE_POST_CONTROL_DELAY_MS)
                    && cached >= 0) {
                return Integer.valueOf(cached);
            }
        }
        requestModeRefresh(link, true, 0L);
        synchronized (modeLock) {
            long now = SystemClock.elapsedRealtime();
            long deadline = now + MODE_WAIT_MS;
            while (true) {
                if (modesVersion != startVersion
                        && link == modeLink
                        && link.generation() == modeGeneration) {
                    int value = shuffle ? shuffleMode : repeatMode;
                    if (value >= 0) return Integer.valueOf(value);
                }
                long remaining = deadline - now;
                if (remaining <= 0L) break;
                try {
                    modeLock.wait(remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
                now = SystemClock.elapsedRealtime();
            }
            if (!RemoteRules.isStale(modesAtElapsed, now, MODE_STALE_MS)
                    && link == modeLink
                    && link.generation() == modeGeneration) {
                int value = shuffle ? shuffleMode : repeatMode;
                if (value >= 0) return Integer.valueOf(value);
            }
            return null;
        }
    }

    private boolean syncModeLinkLocked(PlayerLink link) {
        int gen = link.generation();
        if (link == modeLink && gen == modeGeneration) return false;
        modeLink = link;
        modeGeneration = gen;
        shuffleMode = -1;
        repeatMode = -1;
        modesAtElapsed = -1L;
        commandStamp++;
        modesVersion++;
        inFlightId = 0L;
        refreshPending = false;
        seenMediaId = Long.MIN_VALUE;
        return true;
    }

    private void requestModeRefresh(final PlayerLink link, boolean bypassInterval,
            long minDelayMs) {
        ScheduledThreadPoolExecutor timer = watchdog;
        if (!running || timer == null) return;
        long delay = 0L;
        boolean scheduleDeferred = false;
        boolean startQuery = false;
        long queryId = 0L;
        int issuedGen = 0;
        long issuedStamp = 0L;
        synchronized (modeLock) {
            long now = SystemClock.elapsedRealtime();
            syncModeLinkLocked(link);
            if (inFlightId != 0L && now - inFlightStartedElapsed >= MODE_QUERY_TIMEOUT_MS) {
                inFlightId = 0L;
            }
            if (inFlightId != 0L) {
                refreshPending = true;
                return;
            }
            long intervalDelay = bypassInterval ? 0L
                    : RemoteRules.throttleDelay(lastQueryElapsed, now, MODE_MIN_INTERVAL_MS);
            long postControlDelay = RemoteRules.throttleDelay(
                    lastCommandElapsed, now, MODE_POST_CONTROL_DELAY_MS);
            delay = Math.max(minDelayMs, Math.max(intervalDelay, postControlDelay));
            if (delay > 0L) {
                refreshPending = true;
                if (!deferredScheduled) {
                    deferredScheduled = true;
                    scheduleDeferred = true;
                }
            } else {
                queryId = ++queryCounter;
                inFlightId = queryId;
                inFlightStartedElapsed = now;
                lastQueryElapsed = now;
                refreshPending = false;
                issuedGen = modeGeneration;
                issuedStamp = commandStamp;
                startQuery = true;
            }
        }
        if (scheduleDeferred) {
            try {
                timer.schedule(new Runnable() {
                    @Override public void run() {
                        synchronized (modeLock) {
                            deferredScheduled = false;
                        }
                        runPendingModeRefresh();
                    }
                }, delay, TimeUnit.MILLISECONDS);
            } catch (Throwable rejected) {
                synchronized (modeLock) {
                    deferredScheduled = false;
                }
            }
            return;
        }
        if (startQuery) {
            final long id = queryId;
            final int gen = issuedGen;
            final long stamp = issuedStamp;
            try {
                timer.schedule(new Runnable() {
                    @Override public void run() {
                        onModeQueryTimeout(id);
                    }
                }, MODE_QUERY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) { }
            boolean sent = link.sendCommand(RemoteRules.COMMAND_PREPARE, null,
                    new ResultReceiver(null) {
                        @Override
                        protected void onReceiveResult(int resultCode, Bundle resultData) {
                            onModesReply(id, gen, stamp, resultCode, resultData);
                        }
                    });
            if (!sent) {
                synchronized (modeLock) {
                    if (inFlightId == id) inFlightId = 0L;
                }
            }
        }
    }

    private void runPendingModeRefresh() {
        synchronized (modeLock) {
            if (!refreshPending) return;
        }
        String pkg = host.activePackage();
        PlayerLink link = pkg == null ? null : host.link(pkg);
        if (Const.PKG_AKMUSIC.equals(pkg) && link != null && link.isConnected()) {
            requestModeRefresh(link, false, 0L);
        } else {
            synchronized (modeLock) {
                refreshPending = false;
            }
        }
    }

    private void onModeQueryTimeout(long id) {
        boolean pending;
        synchronized (modeLock) {
            if (inFlightId == id) inFlightId = 0L;
            pending = refreshPending;
        }
        if (pending) runPendingModeRefresh();
    }

    private void onModesReply(long id, int gen, long stamp, int code, Bundle data) {
        boolean valid = false;
        int s = -1;
        int r = -1;
        if (code == 0 && data != null) {
            try {
                if (data.containsKey(RemoteRules.EXTRA_SHUFFLE)
                        && data.containsKey(RemoteRules.EXTRA_REPEAT)) {
                    s = data.getInt(RemoteRules.EXTRA_SHUFFLE, -1);
                    r = data.getInt(RemoteRules.EXTRA_REPEAT, -1);
                    valid = RemoteRules.validShuffle(s) && RemoteRules.validRepeat(r);
                }
            } catch (Throwable ignored) {
                valid = false;
            }
        }
        boolean changed = false;
        boolean pending;
        synchronized (modeLock) {
            boolean accept = RemoteRules.acceptModeReply(
                    id, inFlightId, gen, modeGeneration, stamp, commandStamp);
            if (inFlightId == id) inFlightId = 0L;
            if (accept && valid) {
                changed = s != shuffleMode || r != repeatMode;
                shuffleMode = s;
                repeatMode = r;
                modesAtElapsed = SystemClock.elapsedRealtime();
                modesVersion++;
            }
            modeLock.notifyAll();
            pending = refreshPending;
        }
        if (changed) notifyChanged();
        if (pending) runPendingModeRefresh();
    }

    private void pollModeTriggers() {
        String pkg = host.activePackage();
        if (!Const.PKG_AKMUSIC.equals(pkg)) return;
        PlayerLink link = host.link(pkg);
        if (link == null || !link.isConnected()) return;
        MediaMetadata md = link.currentMetadata();
        long mid = md == null ? -1L : mediaId(md);
        boolean need;
        synchronized (modeLock) {
            need = syncModeLinkLocked(link);
            if (mid != seenMediaId) {
                seenMediaId = mid;
                need = true;
            }
        }
        if (need) requestModeRefresh(link, false, 0L);
    }

    private void setVolume(long value) throws HttpError {
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) throw new HttpError(503, "audio_unavailable");
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (!RemoteRules.volumeInRange(value, max)) {
            throw new HttpError(400, "value_out_of_range");
        }
        try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, (int) value, 0);
        } catch (SecurityException error) {
            throw new HttpError(403, "volume_not_permitted");
        }
    }

    private void setDar(RemoteRules.Command command) throws HttpError {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.System.canWrite(context)) {
            throw new HttpError(403, "write_settings_not_granted");
        }
        try {
            ContentResolver resolver = context.getContentResolver();
            if (command.darEnabled != null) {
                Settings.System.putInt(resolver, RemoteRules.DAR_ENABLE,
                        command.darEnabled.booleanValue() ? 1 : 0);
            }
            if (command.darOption != null) {
                Settings.System.putInt(resolver, RemoteRules.DAR_OPTION, command.darOption.intValue());
            }
        } catch (SecurityException error) {
            throw new HttpError(403, "write_settings_rejected");
        } catch (IllegalArgumentException error) {
            // Android refuses non-public System keys from apps targeting API 23+,
            // even with WRITE_SETTINGS granted.
            throw new HttpError(403, "write_settings_rejected");
        }
    }

    // ------------------------------------------------------------------ SSE

    private void serveEvents(Socket client, OutputStream out, String token)
            throws IOException {
        SseClient sse;
        long seen;
        synchronized (sseLock) {
            if (!running) return;
            // Checked under sseLock so that a concurrent revoke cannot be missed.
            String name = RemotePairing.clientFor(context, token);
            if (name == null) return;
            sse = new SseClient(client, name);
            // Evict the oldest so that reconnects reclaim half-open sessions.
            while (sseClients.size() >= MAX_SSE_CLIENTS) sseClients.remove(0).close();
            sseClients.add(sse);
            seen = statusVersion;
            sseLock.notifyAll();
        }
        try {
            writeSse(client, out, "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/event-stream\r\n"
                    + "Cache-Control: no-cache\r\n"
                    + "Connection: keep-alive\r\n\r\n");
            writeSse(client, out, "data: " + buildStatusJson() + "\n\n");
            while (true) {
                String next = null;
                synchronized (sseLock) {
                    long until = SystemClock.elapsedRealtime() + SSE_HEARTBEAT_MS;
                    long wait = SSE_HEARTBEAT_MS;
                    while (running && !sse.closed && seen == statusVersion && wait > 0L) {
                        sseLock.wait(wait);
                        wait = until - SystemClock.elapsedRealtime();
                    }
                    if (!running || sse.closed) break;
                    if (seen != statusVersion) {
                        seen = statusVersion;
                        next = latestStatus;
                    }
                }
                writeSse(client, out, next == null ? ": hb\n\n" : "data: " + next + "\n\n");
            }
        } catch (IOException gone) {
            // The client disconnected.
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (sseLock) {
                sseClients.remove(sse);
            }
        }
    }

    /** Only the client's own thread writes, so a stalled peer delays nobody else. */
    private void writeSse(Socket client, OutputStream out, String text) throws IOException {
        ScheduledFuture<?> timeout = deadline(client, SSE_WRITE_DEADLINE_MS);
        try {
            out.write(text.getBytes("UTF-8"));
            out.flush();
        } finally {
            timeout.cancel(false);
        }
    }

    private void broadcastStatus() {
        synchronized (sseLock) {
            if (sseClients.isEmpty()) return;
        }
        String json = buildStatusJson();
        synchronized (sseLock) {
            latestStatus = json;
            statusVersion++;
            sseLock.notifyAll();
        }
    }

    private static final class SseClient {
        private final Socket socket;
        final String name;
        volatile boolean closed;

        SseClient(Socket socket, String name) {
            this.socket = socket;
            this.name = name;
        }

        void close() {
            closed = true;
            closeQuietly(socket);
        }
    }

    // ---------------------------------------------------------------- status

    private String buildStatusJson() {
        String pkg = host.activePackage();
        PlayerLink link = pkg == null ? null : host.link(pkg);
        TrackInfo track = pkg == null ? null : host.track(pkg);
        MediaMetadata metadata = link == null ? null : link.currentMetadata();
        PlaybackState playback = link == null ? null : link.currentPlaybackState();
        boolean connected = link != null && link.isConnected();

        long mediaId = track == null ? -1L : track.mediaId;
        String title = track == null ? null : track.title;
        String artist = track == null ? null : track.artist;
        String album = track == null ? null : track.album;
        String albumArtist = track == null ? null : track.albumArtist;
        long durationMs = track == null ? 0L : track.durationMs;
        if (metadata != null) {
            long liveId = mediaId(metadata);
            String liveTitle = metadata.getString(MediaMetadata.METADATA_KEY_TITLE);
            // The cached TrackInfo (which carries the enriched album) may lag
            // behind the session; never mix two tracks.
            if (track == null || liveId != track.mediaId
                    || (liveTitle != null && !liveTitle.equals(track.title))) {
                title = liveTitle;
                artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST);
                album = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM);
                albumArtist = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
            }
            mediaId = liveId;
            durationMs = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION);
        }

        StringBuilder json = new StringBuilder(512);
        json.append('{');
        stringField(json, "player", pkg);
        json.append(',');
        boolField(json, "connected", connected);
        json.append(',');
        int state = playback == null ? Const.STATE_NONE : playback.getState();
        numberField(json, "state", state);
        json.append(',');
        stringField(json, "stateName", stateName(state));
        json.append(',');
        stringField(json, "title", title);
        json.append(',');
        stringField(json, "artist", artist);
        json.append(',');
        stringField(json, "album", album);
        json.append(',');
        stringField(json, "albumArtist", albumArtist);
        json.append(',');
        numberField(json, "mediaId", mediaId);
        json.append(',');
        numberField(json, "durationMs", durationMs);
        json.append(',');
        float speed = playback == null ? 0f : RemoteRules.finite(playback.getPlaybackSpeed());
        long position = playback == null ? 0L : RemoteRules.currentPosition(
                playback.getPosition(), playback.getLastPositionUpdateTime(),
                SystemClock.elapsedRealtime(), speed,
                state == PlaybackState.STATE_PLAYING, durationMs);
        numberField(json, "positionMs", position);
        json.append(',');
        numberField(json, "positionAtWallMs", System.currentTimeMillis());
        json.append(',');
        json.append("\"speed\":").append(speed);
        json.append(',');
        numberField(json, "trackNumber",
                metadata != null ? metadata.getLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER)
                        : 0L);
        json.append(',');
        numberField(json, "numTracks",
                metadata != null ? metadata.getLong(MediaMetadata.METADATA_KEY_NUM_TRACKS)
                        : 0L);
        json.append(',');
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        json.append("\"volume\":").append(audio == null ? "null"
                : Integer.toString(audio.getStreamVolume(AudioManager.STREAM_MUSIC)));
        json.append(",\"volumeMax\":").append(audio == null ? "null"
                : Integer.toString(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)));
        json.append(',');
        json.append("\"battery\":");
        json.append(buildBatteryJson());
        json.append(',');
        json.append("\"dar\":");
        String dar = buildDarJson();
        json.append(dar == null ? "null" : dar);
        json.append(',');
        json.append("\"format\":");
        // Media ids only refer to MediaStore rows for AKMusic.
        String format = Const.PKG_AKMUSIC.equals(pkg) ? buildFormatJson(mediaId) : null;
        json.append(format == null ? "null" : format);
        json.append(',');
        stringField(json, "deviceModel", Build.MODEL);
        json.append(',');
        stringField(json, "deviceName", FormatRules.deviceName(deviceNameSetting(), Build.MODEL));
        json.append(',');
        appendModesJson(json, pkg, link, connected);
        json.append(',');
        numberField(json, "serverTimeMs", System.currentTimeMillis());
        json.append('}');
        return json.toString();
    }

    private void appendModesJson(StringBuilder json, String pkg, PlayerLink link,
            boolean connected) {
        if (!Const.PKG_AKMUSIC.equals(pkg) || link == null || !connected) {
            appendJsonString(json, "shuffleMode");
            json.append(":null,");
            appendJsonString(json, "repeatMode");
            json.append(":null");
            return;
        }
        int s = -1;
        int r = -1;
        boolean needRefresh;
        synchronized (modeLock) {
            if (link == modeLink && link.generation() == modeGeneration) {
                s = shuffleMode;
                r = repeatMode;
            }
            long now = SystemClock.elapsedRealtime();
            needRefresh = RemoteRules.isStale(modesAtElapsed, now, MODE_STALE_MS)
                    && RemoteRules.isStale(lastQueryElapsed, now, MODE_STALE_MS);
        }
        appendJsonString(json, "shuffleMode");
        json.append(':').append(s < 0 ? "null" : Integer.toString(s));
        json.append(',');
        appendJsonString(json, "repeatMode");
        json.append(':').append(r < 0 ? "null" : Integer.toString(r));
        if (needRefresh) {
            requestModeRefresh(link, false, 0L);
        }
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
            int enabled = Settings.System.getInt(resolver, RemoteRules.DAR_ENABLE);
            int option = Settings.System.getInt(resolver, RemoteRules.DAR_OPTION);
            return "{\"enabled\":" + (enabled != 0) + ",\"option\":" + option + "}";
        } catch (Settings.SettingNotFoundException missing) {
            return null;
        } catch (Throwable error) {
            return null;
        }
    }

    // ------------------------------------------------------------- album art

    private byte[] currentArt() {
        String pkg = host.activePackage();
        PlayerLink link = pkg == null ? null : host.link(pkg);
        MediaMetadata metadata = link == null ? null : link.currentMetadata();
        if (metadata == null) return null;
        Bitmap bitmap = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
        if (bitmap == null) return null;
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, bytes)) return null;
            return bytes.toByteArray();
        } catch (Throwable error) {
            return null;
        }
    }

    private static long mediaId(MediaMetadata metadata) {
        String raw = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        if (raw != null) {
            try { return Long.parseLong(raw); }
            catch (NumberFormatException ignored) { }
        }
        return -1L;
    }

    private String deviceNameSetting() {
        try {
            return Settings.Global.getString(context.getContentResolver(), "device_name");
        } catch (Throwable error) {
            return null;
        }
    }

    // ---------------------------------------------------------------- format

    private String buildFormatJson(long mediaId) {
        if (mediaId <= 0L) return null;
        synchronized (formatLock) {
            if (mediaId == formatMediaId) return formatJson;
        }
        String result = null;
        String[] info = queryMediaInfo(mediaId);
        String path = info == null ? null : info[0];
        String storeMime = info == null ? null : info[1];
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
                    StringBuilder json = new StringBuilder();
                    json.append("{\"sampleRate\":").append(sampleRate);
                    json.append(",\"bitDepth\":");
                    json.append(bitDepth == null ? "null" : bitDepth.toString());
                    json.append(",\"codec\":");
                    appendJsonString(json, codec);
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
        // Failures are not cached: storage permission may be granted later.
        if (result != null) {
            synchronized (formatLock) {
                formatMediaId = mediaId;
                formatJson = result;
            }
        }
        return result;
    }

    private String[] queryMediaInfo(long mediaId) {
        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    new String[] {MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.MIME_TYPE},
                    MediaStore.Audio.Media._ID + "=?",
                    new String[] {Long.toString(mediaId)}, null);
            if (cursor == null || !cursor.moveToFirst()) return null;
            return new String[] {cursor.getString(0), cursor.getString(1)};
        } catch (Throwable error) {
            return null;
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    /** Reads up to 64 bytes starting at {@link FormatRules#audioOffset(byte[])}. */
    private static byte[] readAudioHead(String path) {
        if (path == null) return null;
        InputStream in = null;
        try {
            in = new FileInputStream(path);
            byte[] buf = new byte[64];
            int headRead = 0;
            while (headRead < 10) {
                int n = in.read(buf, headRead, 10 - headRead);
                if (n < 0) break;
                headRead += n;
            }
            if (headRead < 10) {
                byte[] out = new byte[headRead];
                System.arraycopy(buf, 0, out, 0, headRead);
                return out;
            }
            byte[] first10 = new byte[10];
            System.arraycopy(buf, 0, first10, 0, 10);
            int offset = FormatRules.audioOffset(first10);
            if (offset == 0) {
                int total = headRead;
                while (total < buf.length) {
                    int n = in.read(buf, total, buf.length - total);
                    if (n < 0) break;
                    total += n;
                }
                if (total == buf.length) return buf;
                byte[] out = new byte[total];
                System.arraycopy(buf, 0, out, 0, total);
                return out;
            }
            int remaining = offset - 10;
            byte[] scratch = new byte[4096];
            while (remaining > 0) {
                int toRead = Math.min(remaining, scratch.length);
                int n = in.read(scratch, 0, toRead);
                if (n < 0) return null;
                remaining -= n;
            }
            int freshRead = 0;
            while (freshRead < buf.length) {
                int n = in.read(buf, freshRead, buf.length - freshRead);
                if (n < 0) break;
                freshRead += n;
            }
            if (freshRead == buf.length) return buf;
            byte[] out = new byte[freshRead];
            System.arraycopy(buf, 0, out, 0, freshRead);
            return out;
        } catch (Throwable error) {
            return null;
        } finally {
            if (in != null) {
                try { in.close(); } catch (IOException ignored) { }
            }
        }
    }

    // --------------------------------------------------------------- library

    private String buildPlaylistsJson() {
        long currentMediaId = -1L;
        long numTracks = 0L;
        String pkg = host.activePackage();
        PlayerLink link = pkg == null ? null : host.link(pkg);
        if (link != null && Const.PKG_AKMUSIC.equals(pkg)) {
            MediaMetadata metadata = link.currentMetadata();
            if (metadata != null) {
                currentMediaId = mediaId(metadata);
                numTracks = metadata.getLong(MediaMetadata.METADATA_KEY_NUM_TRACKS);
            }
        }
        StringBuilder json = new StringBuilder();
        json.append("{\"playlists\":[");
        List<Long> ids = new ArrayList<Long>();
        List<List<Long>> members = new ArrayList<List<Long>>();
        // Uniqueness cannot be claimed when any playlist could not be read.
        boolean complete = true;
        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(
                    MediaStore.Audio.Playlists.EXTERNAL_CONTENT_URI,
                    new String[] {MediaStore.Audio.Playlists._ID,
                            MediaStore.Audio.Playlists.NAME},
                    null, null, MediaStore.Audio.Playlists.NAME);
            while (cursor != null && cursor.moveToNext()) {
                long id = cursor.getLong(0);
                String name = cursor.getString(1);
                List<Long> memberIds = playlistMemberIds(id);
                if (memberIds == null) {
                    complete = false;
                    memberIds = new ArrayList<Long>();
                }
                if (!ids.isEmpty()) json.append(',');
                ids.add(Long.valueOf(id));
                members.add(memberIds);
                json.append("{\"id\":").append(id);
                json.append(",\"name\":");
                appendJsonString(json, name);
                json.append(",\"trackCount\":").append(memberIds.size());
                json.append(",\"containsCurrentTrack\":").append(currentMediaId > 0L
                        && memberIds.contains(Long.valueOf(currentMediaId)));
                json.append('}');
            }
        } catch (Throwable error) {
            complete = false;
            Log.w(Const.TAG, "RemoteServer playlist query failed", error);
        } finally {
            if (cursor != null) cursor.close();
        }
        json.append(']');
        long current = complete
                ? RemoteRules.currentPlaylist(ids, members, currentMediaId, numTracks) : -1L;
        if (current >= 0L) {
            json.append(",\"currentPlaylistId\":").append(current);
        }
        json.append('}');
        return json.toString();
    }

    /** Returns null when the members cannot be read. */
    private List<Long> playlistMemberIds(long playlistId) {
        List<Long> result = new ArrayList<Long>();
        Cursor cursor = null;
        try {
            Uri uri = MediaStore.Audio.Playlists.Members.getContentUri(
                    "external", playlistId);
            cursor = context.getContentResolver().query(uri,
                    new String[] {MediaStore.Audio.Playlists.Members.AUDIO_ID},
                    null, null, MediaStore.Audio.Playlists.Members.PLAY_ORDER);
            if (cursor == null) return null;
            while (cursor.moveToNext()) {
                result.add(Long.valueOf(cursor.getLong(0)));
            }
        } catch (Throwable error) {
            Log.w(Const.TAG, "RemoteServer member query failed", error);
            return null;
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
        int rowsStart = json.length();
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
            // Drop rows written before the failure so none is listed twice.
            json.setLength(rowsStart);
            first = true;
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
            setTxt(info, "model", Build.MODEL);
            setTxt(info, "name", FormatRules.deviceName(deviceNameSetting(), Build.MODEL));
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

    private static void setTxt(NsdServiceInfo info, String key, String value) {
        if (value == null) return;
        try {
            info.setAttribute(key, value);
        } catch (IllegalArgumentException tooLong) {
            Log.w(Const.TAG, "RemoteServer NSD TXT skipped: " + key);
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

    private static String readLine(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int b;
        boolean any = false;
        while ((b = in.read()) >= 0) {
            any = true;
            if (b == '\n') break;
            buffer.write(b);
            if (buffer.size() > limit) throw new IOException("line too long");
        }
        if (!any) return null;
        byte[] bytes = buffer.toByteArray();
        int length = bytes.length;
        if (length > 0 && bytes[length - 1] == '\r') length--;
        return new String(bytes, 0, length, "UTF-8");
    }

    private static Map<String, String> readHeaders(InputStream in) throws IOException {
        Map<String, String> headers = new LinkedHashMap<String, String>();
        int remaining = MAX_HEADER_BYTES;
        String line;
        while ((line = readLine(in, remaining)) != null) {
            if (line.length() == 0) return headers;
            remaining -= line.length() + 2;
            if (remaining <= 0) return null;
            int colon = line.indexOf(':');
            if (colon <= 0) return null;
            headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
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
            case 409: return "Conflict";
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
