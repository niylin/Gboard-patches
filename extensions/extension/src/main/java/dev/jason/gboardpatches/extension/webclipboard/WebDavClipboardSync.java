package dev.jason.gboardpatches.extension.webclipboard;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Text and image clipboard synchronization through a WebDAV state file and sibling image. */
public final class WebDavClipboardSync {
    private static final String TAG = "GboardWebDavClipboard";
    private static final String PREF_FILE = "gboard_web_clipboard";
    private static final String KEY_ENABLED = "pref_webdav_clipboard_enabled";
    private static final String KEY_URL = "pref_webdav_clipboard_url";
    private static final String KEY_USER = "pref_webdav_clipboard_user";
    private static final String KEY_PASSWORD = "pref_webdav_clipboard_password";
    private static final String KEY_PULL_INTERVAL_SECONDS =
            "pref_webdav_clipboard_pull_interval_seconds";
    private static final String KEY_STATE_HASH = "pref_webdav_clipboard_state_hash";
    private static final String KEY_REMOTE_CONTENT_HASH =
            "pref_webdav_clipboard_remote_content_hash";
    public static final int DEFAULT_PULL_INTERVAL_SECONDS = 30;
    private static final int MIN_PULL_INTERVAL_SECONDS = 5;
    private static final int MAX_PULL_INTERVAL_SECONDS = 3600;
    private static final int CONNECT_TIMEOUT_MS = 12_000;
    private static final int READ_TIMEOUT_MS = 12_000;
    private static final int MAX_TEXT_BYTES = 1_000_000;
    private static final int MAX_STATE_BYTES = 1_100_000;
    private static final int MAX_IMAGE_BYTES = WebClipboardMediaStore.MAX_IMAGE_BYTES;
    private static final String STATE_CONTENT_TYPE = "application/json; charset=utf-8";
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final ScheduledExecutorService POLL =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "GboardWebDavClipboardPoll");
                thread.setDaemon(true);
                return thread;
            });
    private static final Object SCHEDULE_LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean PULL_IN_FLIGHT = new AtomicBoolean(false);
    private static ScheduledFuture<?> pollFuture;
    private static volatile String lastAppliedContentHash = "";

    private WebDavClipboardSync() {
    }

    public static boolean isEnabled(Context context) {
        return preferences(context).getBoolean(KEY_ENABLED, false);
    }

    public static String getUrl(Context context) {
        return preferences(context).getString(KEY_URL, "");
    }

    public static String getUsername(Context context) {
        return preferences(context).getString(KEY_USER, "");
    }

    public static String getPassword(Context context) {
        return preferences(context).getString(KEY_PASSWORD, "");
    }

    public static int getPullIntervalSeconds(Context context) {
        return preferences(context).getInt(KEY_PULL_INTERVAL_SECONDS, DEFAULT_PULL_INTERVAL_SECONDS);
    }

    public static void setEnabled(Context context, boolean enabled) {
        preferences(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
        applyPullSchedule(context);
    }

    public static void setUrl(Context context, String value) {
        preferences(context).edit().putString(KEY_URL, value == null ? "" : value.trim()).apply();
        applyPullSchedule(context);
    }

    public static void setUsername(Context context, String value) {
        preferences(context).edit().putString(KEY_USER, value == null ? "" : value).apply();
    }

    public static void setPassword(Context context, String value) {
        preferences(context).edit().putString(KEY_PASSWORD, value == null ? "" : value).apply();
    }

    public static void setPullIntervalSeconds(Context context, int seconds) {
        int safeSeconds = Math.max(MIN_PULL_INTERVAL_SECONDS,
                Math.min(MAX_PULL_INTERVAL_SECONDS, seconds));
        preferences(context).edit().putInt(KEY_PULL_INTERVAL_SECONDS, safeSeconds).apply();
        applyPullSchedule(context);
    }

    /** Pulls immediately when the IME starts and arms the periodic background download. */
    public static void onKeyboardStarted(Context context) {
        if (context == null || !isEnabled(context)) {
            return;
        }
        pull(context, false);
        applyPullSchedule(context);
    }

    /** Applies the current enabled state and interval to the background download timer. */
    public static void applyPullSchedule(Context context) {
        ScheduledFuture<?> previous;
        synchronized (SCHEDULE_LOCK) {
            previous = pollFuture;
            pollFuture = null;
        }
        if (previous != null) {
            previous.cancel(false);
        }
        if (context == null || !isEnabled(context) || getUrl(context).isEmpty()) {
            return;
        }
        final int intervalSeconds = getPullIntervalSeconds(context);
        if (intervalSeconds <= 0) {
            return;
        }
        final Context app = appContext(context);
        try {
            synchronized (SCHEDULE_LOCK) {
                if (pollFuture == null && isEnabled(app)) {
                    pollFuture = POLL.scheduleWithFixedDelay(
                            () -> pull(app, false),
                            intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "Unable to schedule WebDAV clipboard pull", error);
        }
    }

    /** Called for local text changes; uploads are serialized and content-deduplicated. */
    public static void onLocalClipboardChanged(Context context, CharSequence text) {
        if (context == null || text == null || text.length() == 0 || !isEnabled(context)) {
            return;
        }
        final String body = text.toString();
        final byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        if (bodyBytes.length > MAX_TEXT_BYTES) {
            return;
        }
        final String bodyHash = WebClipboardMediaStore.sha256Hex(bodyBytes);
        if (bodyHash.equals(lastAppliedContentHash)) {
            return;
        }
        final Context app = appContext(context);
        IO.execute(() -> {
            try {
                SharedPreferences prefs = preferences(app);
                if (bodyHash.equals(prefs.getString(KEY_REMOTE_CONTENT_HASH, ""))) {
                    return;
                }
                String previousImageName = readPreviousImageName(app);
                putState(app, WebDavClipboardState.text(body, System.currentTimeMillis()));
                lastAppliedContentHash = bodyHash;
                prefs.edit().putString(KEY_REMOTE_CONTENT_HASH, bodyHash).apply();
                if (previousImageName != null) {
                    deleteResource(app, imageUrl(app, previousImageName));
                }
            } catch (Throwable error) {
                Log.w(TAG, "WebDAV text clipboard upload failed", error);
            }
        });
    }

    /** Called for local image clips; the image is uploaded before the state file is replaced. */
    public static void onLocalImageChanged(Context context, Uri imageUri, String declaredMime) {
        if (context == null || imageUri == null || !isEnabled(context)) {
            return;
        }
        final Context app = appContext(context);
        IO.execute(() -> {
            try {
                byte[] bytes = GboardWebClipboardCaptureBootstrap.readUriBytesBounded(
                        app, imageUri, MAX_IMAGE_BYTES);
                if (bytes == null || bytes.length == 0) {
                    return;
                }
                String mime = WebClipboardMediaStore.detectMimeType(bytes, declaredMime);
                if (mime == null) {
                    return;
                }
                String hash = WebClipboardMediaStore.sha256Hex(bytes);
                SharedPreferences prefs = preferences(app);
                if (hash.equals(lastAppliedContentHash)
                        || hash.equals(prefs.getString(KEY_REMOTE_CONTENT_HASH, ""))) {
                    return;
                }
                String name = WebDavClipboardState.imageName(hash, mime);
                String previousImageName = readPreviousImageName(app);
                putBytes(app, imageUrl(app, name), bytes, mime);
                putState(app, WebDavClipboardState.image(
                        name, mime, hash, bytes.length, System.currentTimeMillis()));
                lastAppliedContentHash = hash;
                prefs.edit().putString(KEY_REMOTE_CONTENT_HASH, hash).apply();
                if (previousImageName != null && !previousImageName.equals(name)) {
                    deleteResource(app, imageUrl(app, previousImageName));
                }
            } catch (Throwable error) {
                Log.w(TAG, "WebDAV image clipboard upload failed", error);
            }
        });
    }

    /** Reads the current primary clip (text or image) and uploads it for both manual actions. */
    public static void pushCurrent(Context context) {
        if (context == null) {
            return;
        }
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        if (clipboard == null) {
            return;
        }
        try {
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                return;
            }
            Uri imageUri = GboardWebClipboardCaptureBootstrap.extractImageClipUri(context, clip);
            if (imageUri != null
                    && !GboardWebClipboardCaptureBootstrap.isSelfIncomingImage(imageUri)) {
                onLocalImageChanged(context, imageUri,
                        GboardWebClipboardCaptureBootstrap.resolveImageClipMimeType(
                                context, clip, imageUri));
                return;
            }
            CharSequence text = clip.getItemAt(0).coerceToText(context);
            if (text != null && text.length() > 0) {
                onLocalClipboardChanged(context, text);
            }
        } catch (Throwable error) {
            Log.w(TAG, "Unable to read the current clipboard for upload", error);
        }
    }

    /** Reads the state file first, then downloads the text or image it points to. */
    public static void pull(Context context, boolean showResult) {
        if (context == null) {
            return;
        }
        Context app = appContext(context);
        IO.execute(() -> pullBlocking(app, showResult));
    }

    private static void pullBlocking(Context app, boolean showResult) {
        if (!PULL_IN_FLIGHT.compareAndSet(false, true)) {
            return;
        }
        String message;
        try {
            SharedPreferences prefs = preferences(app);
            String stateUrl = prefs.getString(KEY_URL, "").trim();
            byte[] stateBytes = getBytes(app, stateUrl, MAX_STATE_BYTES, true);
            if (stateBytes == null) {
                message = "WebDAV 剪贴板状态文件不存在";
            } else {
                String stateHash = WebClipboardMediaStore.sha256Hex(stateBytes);
                if (stateHash.equals(prefs.getString(KEY_STATE_HASH, ""))) {
                    message = "剪贴板已是最新";
                } else {
                    WebDavClipboardState state = WebDavClipboardState.fromJson(stateBytes);
                    if (WebDavClipboardState.TYPE_TEXT.equals(state.type)) {
                        if (!state.text.isEmpty()) {
                            applyText(app, state.text);
                            lastAppliedContentHash = WebClipboardMediaStore.sha256Hex(
                                    state.text.getBytes(StandardCharsets.UTF_8));
                            prefs.edit().putString(KEY_REMOTE_CONTENT_HASH, lastAppliedContentHash)
                                    .apply();
                        }
                        message = "已从 WebDAV 同步文本剪贴板";
                    } else if (WebDavClipboardState.TYPE_IMAGE.equals(state.type)) {
                        applyRemoteImage(app, state);
                        message = "已从 WebDAV 同步图片剪贴板";
                    } else {
                        throw new IllegalStateException("未知剪贴板类型: " + state.type);
                    }
                    prefs.edit().putString(KEY_STATE_HASH, stateHash).apply();
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "WebDAV clipboard download failed", error);
            message = "WebDAV 同步失败：" + error.getMessage();
        } finally {
            PULL_IN_FLIGHT.set(false);
        }
        if (showResult) {
            final String result = message;
            MAIN.post(() -> Toast.makeText(app, result, Toast.LENGTH_LONG).show());
        }
    }

    private static void applyRemoteImage(Context app, WebDavClipboardState state) throws Exception {
        byte[] bytes = getBytes(app, imageUrl(app, state.imageName), MAX_IMAGE_BYTES, false);
        if (bytes == null || bytes.length == 0) {
            throw new IllegalStateException("远端图片不存在");
        }
        String hash = WebClipboardMediaStore.sha256Hex(bytes);
        if (!hash.equals(state.imageSha256)) {
            throw new IllegalStateException("远端图片校验失败");
        }
        String mime = WebClipboardMediaStore.detectMimeType(bytes, state.imageMime);
        if (mime == null || !mime.equals(state.imageMime)) {
            throw new IllegalStateException("远端图片类型不匹配");
        }
        WebDavImageClipboardApplier.apply(app, bytes, mime);
        lastAppliedContentHash = hash;
        preferences(app).edit().putString(KEY_REMOTE_CONTENT_HASH, hash).apply();
    }

    private static void applyText(Context app, String text) {
        ClipboardManager clipboard = app.getSystemService(ClipboardManager.class);
        if (clipboard == null) {
            throw new IllegalStateException("ClipboardManager unavailable");
        }
        clipboard.setPrimaryClip(ClipData.newPlainText(
                ClipboardSyncIngressContract.WEB_CLIPBOARD_LABEL, text));
    }

    private static String readPreviousImageName(Context app) {
        try {
            String stateUrl = preferences(app).getString(KEY_URL, "").trim();
            byte[] bytes = getBytes(app, stateUrl, MAX_STATE_BYTES, true);
            if (bytes == null) {
                return null;
            }
            return WebDavClipboardState.fromJson(bytes).imageName;
        } catch (Throwable error) {
            Log.w(TAG, "Unable to read previous WebDAV clipboard state", error);
            return null;
        }
    }

    private static void putState(Context app, WebDavClipboardState state) throws Exception {
        byte[] bytes = state.toJsonBytes();
        putBytes(app, preferences(app).getString(KEY_URL, "").trim(), bytes, STATE_CONTENT_TYPE);
        preferences(app).edit()
                .putString(KEY_STATE_HASH, WebClipboardMediaStore.sha256Hex(bytes)).apply();
    }

    private static byte[] getBytes(Context app, String endpoint, int maxBytes,
            boolean allowNotFound) throws Exception {
        HttpURLConnection connection = open(app, "GET", endpoint);
        try {
            int status = connection.getResponseCode();
            if (status == HttpURLConnection.HTTP_NOT_FOUND && allowNotFound) {
                return null;
            }
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("WebDAV HTTP " + status);
            }
            try (InputStream input = connection.getInputStream()) {
                return readBounded(input, maxBytes);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static void putBytes(Context app, String endpoint, byte[] bytes, String contentType)
            throws Exception {
        HttpURLConnection connection = open(app, "PUT", endpoint);
        try {
            connection.setDoOutput(true);
            if (contentType != null) {
                connection.setRequestProperty("Content-Type", contentType);
            }
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(bytes);
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("WebDAV HTTP " + status);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static void deleteResource(Context app, String endpoint) throws Exception {
        HttpURLConnection connection = open(app, "DELETE", endpoint);
        try {
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_NOT_FOUND && (status < 200 || status >= 300)) {
                throw new IllegalStateException("WebDAV HTTP " + status);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String imageUrl(Context app, String imageName) throws Exception {
        return WebDavClipboardState.imageUrl(preferences(app).getString(KEY_URL, ""), imageName);
    }

    private static HttpURLConnection open(Context context, String method, String endpoint)
            throws Exception {
        String url = endpoint == null ? "" : endpoint.trim();
        if (url.isEmpty()) {
            throw new IllegalStateException("请先填写 WebDAV 状态文件地址");
        }
        java.net.URL parsed = new java.net.URL(url);
        if (!"https".equalsIgnoreCase(parsed.getProtocol())
                && !"http".equalsIgnoreCase(parsed.getProtocol())) {
            throw new IllegalArgumentException("WebDAV 地址必须使用 HTTP 或 HTTPS");
        }
        HttpURLConnection connection = (HttpURLConnection) parsed.openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setUseCaches(false);
        String username = preferences(context).getString(KEY_USER, "");
        String password = preferences(context).getString(KEY_PASSWORD, "");
        if (!username.isEmpty() || !password.isEmpty()) {
            String credentials = username + ":" + password;
            connection.setRequestProperty("Authorization", "Basic " + Base64.encodeToString(
                    credentials.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
        }
        return connection;
    }

    private static SharedPreferences preferences(Context context) {
        return appContext(context).getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE);
    }

    private static Context appContext(Context context) {
        return context.getApplicationContext() != null ? context.getApplicationContext() : context;
    }

    private static byte[] readBounded(InputStream input, int max) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (output.size() + count > max) {
                throw new IllegalStateException("WebDAV 文件过大");
            }
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }
}
