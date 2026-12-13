package dev.jason.gboardpatches.extension.webclipboard;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Text clipboard synchronization through a single shared WebDAV resource. */
public final class WebDavClipboardSync {
    private static final String TAG = "GboardWebDavClipboard";
    private static final String PREF_FILE = "gboard_web_clipboard";
    private static final String KEY_ENABLED = "pref_webdav_clipboard_enabled";
    private static final String KEY_URL = "pref_webdav_clipboard_url";
    private static final String KEY_USER = "pref_webdav_clipboard_user";
    private static final String KEY_PASSWORD = "pref_webdav_clipboard_password";
    private static final String KEY_PULL_INTERVAL_SECONDS =
            "pref_webdav_clipboard_pull_interval_seconds";
    private static final String KEY_REMOTE_HASH = "pref_webdav_clipboard_remote_hash";
    public static final int DEFAULT_PULL_INTERVAL_SECONDS = 30;
    private static final int MIN_PULL_INTERVAL_SECONDS = 5;
    private static final int MAX_PULL_INTERVAL_SECONDS = 3600;
    private static final int CONNECT_TIMEOUT_MS = 12_000;
    private static final int READ_TIMEOUT_MS = 12_000;
    private static final int MAX_TEXT_BYTES = 1_000_000;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final ScheduledExecutorService POLL =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "GboardWebDavClipboardPoll");
                thread.setDaemon(true);
                return thread;
            });
    private static final Object SCHEDULE_LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static ScheduledFuture<?> pollFuture;
    private static volatile String lastAppliedHash = "";

    private WebDavClipboardSync() { }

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

    public static void setPullIntervalSeconds(Context context, int seconds) {
        int safeSeconds = Math.max(MIN_PULL_INTERVAL_SECONDS,
                Math.min(MAX_PULL_INTERVAL_SECONDS, seconds));
        preferences(context).edit().putInt(KEY_PULL_INTERVAL_SECONDS, safeSeconds).apply();
        applyPullSchedule(context);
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
        int intervalSeconds = getPullIntervalSeconds(context);
        if (intervalSeconds <= 0) {
            return;
        }
        Context app = appContext(context);
        try {
            synchronized (SCHEDULE_LOCK) {
                if (pollFuture == null && isEnabled(app)) {
                    pollFuture = POLL.scheduleWithFixedDelay(
                            () -> {
                                try {
                                    if (isEnabled(app)) {
                                        pullBlocking(app, false);
                                    }
                                } catch (Throwable error) {
                                    Log.w(TAG, "Scheduled WebDAV clipboard pull failed", error);
                                }
                            },
                            intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "Unable to schedule WebDAV clipboard pull", error);
        }
    }

    /** Called for local clipboard changes; uploads are serialized and content-deduplicated. */
    public static void onLocalClipboardChanged(Context context, CharSequence text) {
        if (context == null || text == null || text.length() == 0 || !isEnabled(context)) return;
        final String body = text.toString();
        if (body.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_BYTES) return;
        IO.execute(() -> {
            try {
                String hash = sha256(body);
                SharedPreferences prefs = preferences(context);
                if (hash.equals(prefs.getString(KEY_REMOTE_HASH, ""))
                        || hash.equals(lastAppliedHash)) return;
                HttpURLConnection connection = open(context, "PUT");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream output = connection.getOutputStream()) { output.write(bytes); }
                int status = connection.getResponseCode();
                if (status < 200 || status >= 300) throw new IllegalStateException("WebDAV HTTP " + status);
                prefs.edit().putString(KEY_REMOTE_HASH, hash).apply();
                connection.disconnect();
            } catch (Throwable error) {
                Log.w(TAG, "WebDAV clipboard upload failed", error);
            }
        });
    }

    /** Reads the current primary clip while the settings screen is foregrounded and uploads it. */
    public static void pushCurrent(Context context) {
        if (context == null) return;
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        if (clipboard == null) return;
        try {
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return;
            CharSequence text = clip.getItemAt(0).coerceToText(context);
            if (text != null && text.length() > 0) onLocalClipboardChanged(context, text);
        } catch (Throwable error) {
            Log.w(TAG, "Unable to read the current clipboard for upload", error);
        }
    }

    /** Pulls the shared text and applies it to Android's primary clipboard. */
    public static void pull(Context context, boolean showResult) {
        if (context == null) return;
        Context app = appContext(context);
        IO.execute(() -> pullBlocking(app, showResult));
    }

    private static void pullBlocking(Context app, boolean showResult) {
        String message;
        try {
            HttpURLConnection connection = open(app, "GET");
            int status = connection.getResponseCode();
            if (status == HttpURLConnection.HTTP_NOT_FOUND) {
                message = "WebDAV 剪贴板文件不存在";
            } else if (status < 200 || status >= 300) {
                throw new IllegalStateException("WebDAV HTTP " + status);
            } else {
                byte[] bytes;
                try (InputStream input = connection.getInputStream()) {
                    bytes = readBounded(input, MAX_TEXT_BYTES);
                }
                String text = new String(bytes, StandardCharsets.UTF_8);
                if (!text.isEmpty()) {
                    String hash = sha256(text);
                    SharedPreferences prefs = preferences(app);
                    if (!hash.equals(prefs.getString(KEY_REMOTE_HASH, ""))) {
                        ClipboardManager clipboard = app.getSystemService(ClipboardManager.class);
                        if (clipboard == null) throw new IllegalStateException("Clipboard unavailable");
                        lastAppliedHash = hash;
                        prefs.edit().putString(KEY_REMOTE_HASH, hash).apply();
                        clipboard.setPrimaryClip(ClipData.newPlainText("WebDAV", text));
                    }
                }
                message = "已从 WebDAV 同步剪贴板";
            }
            connection.disconnect();
        } catch (Throwable error) {
            Log.w(TAG, "WebDAV clipboard download failed", error);
            message = "WebDAV 同步失败：" + error.getMessage();
        }
        if (showResult) {
            final String result = message;
            MAIN.post(() -> Toast.makeText(app, result, Toast.LENGTH_LONG).show());
        }
    }

    private static HttpURLConnection open(Context context, String method) throws Exception {
        SharedPreferences prefs = preferences(context);
        String endpoint = prefs.getString(KEY_URL, "").trim();
        if (endpoint.isEmpty()) throw new IllegalStateException("请先填写 WebDAV 文件地址");
        URL url = new URL(endpoint);
        if (!"https".equalsIgnoreCase(url.getProtocol()) && !"http".equalsIgnoreCase(url.getProtocol())) {
            throw new IllegalArgumentException("WebDAV 地址必须使用 HTTP 或 HTTPS");
        }
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setUseCaches(false);
        String username = prefs.getString(KEY_USER, "");
        String password = prefs.getString(KEY_PASSWORD, "");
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
            if (output.size() + count > max) throw new IllegalStateException("WebDAV 文件过大");
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private static String sha256(String text) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder result = new StringBuilder(digest.length * 2);
        for (byte value : digest) result.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
        return result.toString();
    }
}
