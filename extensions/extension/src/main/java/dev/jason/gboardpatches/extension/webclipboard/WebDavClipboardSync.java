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

import org.json.JSONException;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Text and image clipboard synchronization through a WebDAV state file and sibling image. */
public final class WebDavClipboardSync {
    private static final String TAG = "GboardWebDavClipboard";
    private static final String PREF_FILE = "gboard_web_clipboard";
    private static final String KEY_ENABLED = "pref_webdav_clipboard_enabled";
    private static final String KEY_URL = "pref_webdav_clipboard_url";
    private static final String KEY_USER = "pref_webdav_clipboard_user";
    private static final String KEY_PASSWORD = "pref_webdav_clipboard_password";
    private static final String KEY_LAST_APPLIED_CONTENT_KEY =
            "pref_webdav_clipboard_last_applied_content_key";
    private static final int CONNECT_TIMEOUT_MS = 4_000;
    private static final int READ_TIMEOUT_MS = 5_000;
    private static final long[] DEFAULT_RETRY_DELAYS_MS = { 1_000L, 3_000L };
    private static final int MAX_TEXT_BYTES = 1_000_000;
    private static final int MAX_STATE_BYTES = 1_100_000;
    private static final int MAX_IMAGE_BYTES = WebClipboardMediaStore.MAX_IMAGE_BYTES;
    private static final String STATE_CONTENT_TYPE = "application/json; charset=utf-8";

    private static final ExecutorService PULL_EXECUTOR =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "GboardWebDavClipboardPull");
                thread.setDaemon(true);
                return thread;
            });
    private static final ExecutorService UPLOAD_EXECUTOR =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "GboardWebDavClipboardUpload");
                thread.setDaemon(true);
                return thread;
            });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean PULL_IN_FLIGHT = new AtomicBoolean(false);
    private static final AtomicLong PULL_CANCEL_EPOCH = new AtomicLong(0L);
    private static final AtomicLong LOCAL_COPY_GENERATION = new AtomicLong(0L);
    private static final AtomicLong UPLOAD_GENERATION = new AtomicLong(0L);
    private static final Object PULL_RETRY_LOCK = new Object();
    private static final Object UPLOAD_LOCK = new Object();

    private static PendingUpload pendingUpload;
    private static boolean uploadWorkerRunning;
    private static volatile long[] retryDelaysMs = DEFAULT_RETRY_DELAYS_MS;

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

    public static void setEnabled(Context context, boolean enabled) {
        preferences(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
        if (!enabled) {
            onWindowHidden();
        }
    }

    public static void setUrl(Context context, String value) {
        String normalized = value == null ? "" : value.trim();
        SharedPreferences prefs = preferences(context);
        String previous = prefs.getString(KEY_URL, "");
        SharedPreferences.Editor editor = prefs.edit().putString(KEY_URL, normalized);
        if (!normalized.equals(previous)) {
            editor.remove(KEY_LAST_APPLIED_CONTENT_KEY);
        }
        editor.apply();
    }

    public static void setUsername(Context context, String value) {
        preferences(context).edit().putString(KEY_USER, value == null ? "" : value).apply();
    }

    public static void setPassword(Context context, String value) {
        preferences(context).edit().putString(KEY_PASSWORD, value == null ? "" : value).apply();
    }

    /** Pulls once each time the keyboard window is shown. */
    public static void onWindowShown(Context context) {
        if (context == null || !isEnabled(context) || getUrl(context).trim().isEmpty()) {
            return;
        }
        triggerPull(context, false, true);
    }

    /** Cancels any pending pull retries when the keyboard window is hidden. */
    public static void onWindowHidden() {
        PULL_CANCEL_EPOCH.incrementAndGet();
        synchronized (PULL_RETRY_LOCK) {
            PULL_RETRY_LOCK.notifyAll();
        }
    }

    /** Called for local text changes; uploads are coalesced so only the newest copy uploads. */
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
        notifyLocalCopyObserved();
        enqueueUpload(appContext(context), PendingUpload.forText(body, bodyHash));
    }

    /** Called for local image clips; coalesced so only the newest copy uploads. */
    public static void onLocalImageChanged(Context context, Uri imageUri, String declaredMime) {
        if (context == null || imageUri == null || !isEnabled(context)) {
            return;
        }
        notifyLocalCopyObserved();
        enqueueUpload(appContext(context), PendingUpload.forImageUri(imageUri, declaredMime));
    }

    static void onLocalImageBytes(Context context, byte[] imageBytes, String declaredMime,
            String precomputedSha256) {
        if (context == null || imageBytes == null || imageBytes.length == 0
                || imageBytes.length > MAX_IMAGE_BYTES || !isEnabled(context)) {
            return;
        }
        String mime = WebClipboardMediaStore.detectMimeType(imageBytes, declaredMime);
        if (mime == null) {
            return;
        }
        String hash = (precomputedSha256 != null && !precomputedSha256.isEmpty())
                ? WebDavClipboardState.normalizeSha256(precomputedSha256)
                : WebClipboardMediaStore.sha256Hex(imageBytes);
        notifyLocalCopyObserved();
        enqueueUpload(appContext(context), PendingUpload.forImageBytes(imageBytes, mime, hash));
    }

    /** Reads the current primary clip (text or image) and uploads it if different from cloud. */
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
            logWarn("Unable to read the current clipboard for upload", error);
        }
    }

    /** Reads the state file first, then downloads the text or image it points to. */
    public static void pull(Context context, boolean showResult) {
        if (context == null) {
            return;
        }
        triggerPull(context, showResult, false);
    }

    private static void triggerPull(Context context, boolean showResult,
            boolean cancelOnWindowHidden) {
        if (!PULL_IN_FLIGHT.compareAndSet(false, true)) {
            return;
        }
        final Context app = appContext(context);
        final long expectedCancelEpoch = PULL_CANCEL_EPOCH.get();
        final long startLocalCopyGen = LOCAL_COPY_GENERATION.get();
        try {
            PULL_EXECUTOR.execute(() -> pullBlocking(
                    app, showResult, cancelOnWindowHidden, expectedCancelEpoch, startLocalCopyGen));
        } catch (Throwable error) {
            PULL_IN_FLIGHT.set(false);
            logWarn("Unable to schedule WebDAV clipboard pull", error);
        }
    }

    private static void notifyLocalCopyObserved() {
        LOCAL_COPY_GENERATION.incrementAndGet();
        synchronized (PULL_RETRY_LOCK) {
            PULL_RETRY_LOCK.notifyAll();
        }
    }

    private static void enqueueUpload(Context app, PendingUpload upload) {
        synchronized (UPLOAD_LOCK) {
            long generation = UPLOAD_GENERATION.incrementAndGet();
            pendingUpload = upload.withGeneration(generation);
            UPLOAD_LOCK.notifyAll();
            if (!uploadWorkerRunning) {
                uploadWorkerRunning = true;
                try {
                    UPLOAD_EXECUTOR.execute(() -> runUploadLoop(app));
                } catch (Throwable error) {
                    uploadWorkerRunning = false;
                    logWarn("Unable to schedule WebDAV clipboard upload", error);
                }
            }
        }
    }

    private static void runUploadLoop(Context app) {
        while (true) {
            PendingUpload task;
            synchronized (UPLOAD_LOCK) {
                task = pendingUpload;
                if (task == null) {
                    uploadWorkerRunning = false;
                    return;
                }
                pendingUpload = null;
            }
            try {
                processUpload(app, task);
            } catch (OperationCancelledException ignored) {
                // Superseded by a newer local copy; next loop iteration picks up only the latest.
            } catch (Throwable error) {
                logWarn("WebDAV clipboard upload failed", error);
            }
        }
    }

    private static void processUpload(Context app, PendingUpload task) throws Exception {
        final long generation = task.generation;
        final RetryCancelChecker superseded = () -> UPLOAD_GENERATION.get() != generation;
        if (superseded.isCancelled()) {
            throw new OperationCancelledException();
        }

        String text = task.text;
        byte[] imageBytes = task.imageBytes;
        String imageMime = task.imageMime;
        String contentHash = task.contentHash;
        String contentType;

        if (task.isImage) {
            contentType = WebDavClipboardState.TYPE_IMAGE;
            if (imageBytes == null) {
                imageBytes = GboardWebClipboardCaptureBootstrap.readUriBytesBounded(
                        app, task.imageUri, MAX_IMAGE_BYTES);
                if (imageBytes == null || imageBytes.length == 0) {
                    return;
                }
                imageMime = WebClipboardMediaStore.detectMimeType(imageBytes, task.declaredMime);
                if (imageMime == null) {
                    return;
                }
                contentHash = WebClipboardMediaStore.sha256Hex(imageBytes);
            }
        } else {
            contentType = WebDavClipboardState.TYPE_TEXT;
        }

        if (superseded.isCancelled()) {
            throw new OperationCancelledException();
        }

        SharedPreferences prefs = preferences(app);
        String stateUrl = prefs.getString(KEY_URL, "").trim();
        if (stateUrl.isEmpty()) {
            return;
        }
        String localContentKey = WebDavClipboardState.contentKey(contentType, contentHash);

        byte[] remoteStateBytes = getBytesWithRetry(
                app, stateUrl, MAX_STATE_BYTES, true, superseded, UPLOAD_LOCK);
        if (superseded.isCancelled()) {
            throw new OperationCancelledException();
        }
        if (remoteStateBytes != null) {
            try {
                WebDavClipboardState remoteState = WebDavClipboardState.fromJson(remoteStateBytes);
                if (localContentKey.equals(remoteState.contentKey())) {
                    return;
                }
            } catch (JSONException invalidRemote) {
                logWarn("Ignoring malformed remote WebDAV clipboard state before upload",
                        invalidRemote);
            }
        }

        if (superseded.isCancelled()) {
            throw new OperationCancelledException();
        }

        if (WebDavClipboardState.TYPE_TEXT.equals(contentType)) {
            WebDavClipboardState newState =
                    WebDavClipboardState.text(text, System.currentTimeMillis());
            putBytesWithRetry(app, stateUrl, newState.toJsonBytes(),
                    STATE_CONTENT_TYPE, superseded, UPLOAD_LOCK);
        } else {
            String imageName = WebDavClipboardState.imageName(contentHash, imageMime);
            putBytesWithRetry(app, imageUrl(app, imageName), imageBytes,
                    imageMime, superseded, UPLOAD_LOCK);
            if (superseded.isCancelled()) {
                throw new OperationCancelledException();
            }
            WebDavClipboardState newState = WebDavClipboardState.image(
                    imageName, imageMime, contentHash, imageBytes.length,
                    System.currentTimeMillis());
            putBytesWithRetry(app, stateUrl, newState.toJsonBytes(),
                    STATE_CONTENT_TYPE, superseded, UPLOAD_LOCK);
        }
    }

    private static void pullBlocking(Context app, boolean showResult,
            boolean cancelOnWindowHidden, long expectedCancelEpoch, long startLocalCopyGen) {
        String message = null;
        try {
            SharedPreferences prefs = preferences(app);
            String stateUrl = prefs.getString(KEY_URL, "").trim();
            RetryCancelChecker cancelChecker = () -> isPullCancelled(
                    cancelOnWindowHidden, expectedCancelEpoch, startLocalCopyGen);
            if (cancelChecker.isCancelled()) {
                if (LOCAL_COPY_GENERATION.get() != startLocalCopyGen) {
                    message = "拉取期间本机有新复制，已取消同步";
                }
                return;
            }
            byte[] stateBytes = getBytesWithRetry(
                    app, stateUrl, MAX_STATE_BYTES, true, cancelChecker, PULL_RETRY_LOCK);
            if (cancelChecker.isCancelled()) {
                if (LOCAL_COPY_GENERATION.get() != startLocalCopyGen) {
                    message = "拉取期间本机有新复制，已取消同步";
                }
                return;
            }
            if (stateBytes == null) {
                message = "WebDAV 剪贴板状态文件不存在";
                return;
            }
            WebDavClipboardState state = WebDavClipboardState.fromJson(stateBytes);
            String remoteContentKey = state.contentKey();
            String lastAppliedKey = prefs.getString(KEY_LAST_APPLIED_CONTENT_KEY, "");
            if (remoteContentKey.equals(lastAppliedKey) || matchesLocalClipboard(app, state)) {
                message = "剪贴板已是最新";
                return;
            }
            if (WebDavClipboardState.TYPE_TEXT.equals(state.type)) {
                if (!state.text.isEmpty()) {
                    if (LOCAL_COPY_GENERATION.get() != startLocalCopyGen) {
                        message = "拉取期间本机有新复制，已取消同步";
                        return;
                    }
                    applyText(app, state.text);
                    prefs.edit().putString(KEY_LAST_APPLIED_CONTENT_KEY, remoteContentKey).apply();
                }
                message = "已从 WebDAV 同步文本剪贴板";
            } else if (WebDavClipboardState.TYPE_IMAGE.equals(state.type)) {
                boolean applied = applyRemoteImage(
                        app, state, cancelChecker, startLocalCopyGen);
                if (!applied) {
                    if (LOCAL_COPY_GENERATION.get() != startLocalCopyGen) {
                        message = "拉取期间本机有新复制，已取消同步";
                    }
                    return;
                }
                prefs.edit().putString(KEY_LAST_APPLIED_CONTENT_KEY, remoteContentKey).apply();
                message = "已从 WebDAV 同步图片剪贴板";
            } else {
                throw new IllegalStateException("未知剪贴板类型: " + state.type);
            }
        } catch (OperationCancelledException cancelled) {
            if (LOCAL_COPY_GENERATION.get() != startLocalCopyGen) {
                message = "拉取期间本机有新复制，已取消同步";
            }
        } catch (Throwable error) {
            logWarn("WebDAV clipboard download failed", error);
            message = "WebDAV 同步失败：" + error.getMessage();
        } finally {
            PULL_IN_FLIGHT.set(false);
            if (showResult && message != null) {
                final String result = message;
                MAIN.post(() -> Toast.makeText(app, result, Toast.LENGTH_LONG).show());
            }
        }
    }

    private static boolean isPullCancelled(boolean cancelOnWindowHidden,
            long expectedCancelEpoch, long startLocalCopyGen) {
        if (LOCAL_COPY_GENERATION.get() != startLocalCopyGen) {
            return true;
        }
        return cancelOnWindowHidden && PULL_CANCEL_EPOCH.get() != expectedCancelEpoch;
    }

    private static boolean matchesLocalClipboard(Context app, WebDavClipboardState state) {
        ClipboardManager clipboard = app.getSystemService(ClipboardManager.class);
        if (clipboard == null) {
            return false;
        }
        try {
            if (!clipboard.hasPrimaryClip()) {
                return false;
            }
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                return false;
            }
            Uri imageUri = GboardWebClipboardCaptureBootstrap.extractImageClipUri(app, clip);
            if (WebDavClipboardState.TYPE_IMAGE.equals(state.type)) {
                if (imageUri == null) {
                    return false;
                }
                byte[] bytes = GboardWebClipboardCaptureBootstrap.readUriBytesBounded(
                        app, imageUri, MAX_IMAGE_BYTES);
                if (bytes == null || bytes.length == 0) {
                    return false;
                }
                String localHash = WebClipboardMediaStore.sha256Hex(bytes);
                return localHash.equals(state.contentHash());
            }
            if (WebDavClipboardState.TYPE_TEXT.equals(state.type)) {
                if (imageUri != null) {
                    return false;
                }
                CharSequence text = clip.getItemAt(0).coerceToText(app);
                if (text == null || text.length() == 0) {
                    return false;
                }
                String localHash = WebClipboardMediaStore.sha256Hex(
                        text.toString().getBytes(StandardCharsets.UTF_8));
                return localHash.equals(state.contentHash());
            }
            return false;
        } catch (Throwable error) {
            logWarn("Unable to inspect local clipboard for deduplication", error);
            return false;
        }
    }

    private static boolean applyRemoteImage(Context app, WebDavClipboardState state,
            RetryCancelChecker cancelChecker, long startLocalCopyGen) throws Exception {
        byte[] bytes = getBytesWithRetry(app, imageUrl(app, state.imageName),
                MAX_IMAGE_BYTES, false, cancelChecker, PULL_RETRY_LOCK);
        if (cancelChecker.isCancelled() || LOCAL_COPY_GENERATION.get() != startLocalCopyGen) {
            return false;
        }
        if (bytes == null || bytes.length == 0) {
            throw new IllegalStateException("远端图片不存在");
        }
        String hash = WebClipboardMediaStore.sha256Hex(bytes);
        String expectedHash = WebDavClipboardState.normalizeSha256(state.imageSha256);
        if (expectedHash.isEmpty() || !hash.equals(expectedHash)) {
            throw new IllegalStateException("远端图片校验失败");
        }
        String mime = WebClipboardMediaStore.detectMimeType(bytes, state.imageMime);
        String expectedMime = WebClipboardMediaStore.normalizeSupportedMimeType(state.imageMime);
        if (mime == null || !mime.equals(expectedMime)) {
            throw new IllegalStateException("远端图片类型不匹配");
        }
        if (LOCAL_COPY_GENERATION.get() != startLocalCopyGen) {
            return false;
        }
        WebDavImageClipboardApplier.apply(app, bytes, mime);
        return true;
    }

    private static void applyText(Context app, String text) {
        ClipboardManager clipboard = app.getSystemService(ClipboardManager.class);
        if (clipboard == null) {
            throw new IllegalStateException("ClipboardManager unavailable");
        }
        clipboard.setPrimaryClip(ClipData.newPlainText(
                ClipboardSyncIngressContract.WEB_CLIPBOARD_LABEL, text));
    }

    private static byte[] getBytesWithRetry(Context app, String endpoint, int maxBytes,
            boolean allowNotFound, RetryCancelChecker cancelChecker, Object waitLock)
            throws Exception {
        return executeWithRetry(
                () -> getBytes(app, endpoint, maxBytes, allowNotFound),
                cancelChecker,
                waitLock);
    }

    private static void putBytesWithRetry(Context app, String endpoint, byte[] bytes,
            String contentType, RetryCancelChecker cancelChecker, Object waitLock)
            throws Exception {
        executeWithRetry(() -> {
            putBytes(app, endpoint, bytes, contentType);
            return null;
        }, cancelChecker, waitLock);
    }

    private static <T> T executeWithRetry(RetryableOperation<T> operation,
            RetryCancelChecker cancelChecker, Object waitLock) throws Exception {
        long[] delays = retryDelaysMs;
        int maxAttempts = 1 + delays.length;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            if (cancelChecker != null && cancelChecker.isCancelled()) {
                throw new OperationCancelledException();
            }
            try {
                return operation.run();
            } catch (Throwable error) {
                if (cancelChecker != null && cancelChecker.isCancelled()) {
                    throw new OperationCancelledException();
                }
                boolean canRetry = attempt < delays.length && isRetryableFailure(error);
                if (!canRetry) {
                    if (error instanceof Exception exception) {
                        throw exception;
                    }
                    throw new IllegalStateException(error);
                }
                sleepRetryBackoff(delays[attempt], cancelChecker, waitLock);
            }
        }
        throw new IllegalStateException("Retry loop exited unexpectedly");
    }

    static boolean isRetryableFailure(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 16) {
            if (current instanceof HttpStatusException httpError) {
                return httpError.status >= 500 && httpError.status < 600;
            }
            if (current instanceof SocketTimeoutException
                    || current instanceof ConnectException
                    || current instanceof UnknownHostException
                    || current instanceof SocketException
                    || current instanceof EOFException) {
                return true;
            }
            Throwable cause = current.getCause();
            if (cause == current) {
                break;
            }
            current = cause;
            depth++;
        }
        return false;
    }

    private static void sleepRetryBackoff(long delayMs, RetryCancelChecker cancelChecker,
            Object waitLock) throws OperationCancelledException {
        if (delayMs <= 0L) {
            if (cancelChecker != null && cancelChecker.isCancelled()) {
                throw new OperationCancelledException();
            }
            return;
        }
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs);
        synchronized (waitLock) {
            while (true) {
                if (cancelChecker != null && cancelChecker.isCancelled()) {
                    throw new OperationCancelledException();
                }
                long remainingNs = deadlineNs - System.nanoTime();
                if (remainingNs <= 0L) {
                    return;
                }
                long waitMs = remainingNs / 1_000_000L;
                int waitNanos = (int) (remainingNs % 1_000_000L);
                try {
                    waitLock.wait(waitMs, waitNanos);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new OperationCancelledException();
                }
            }
        }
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
                throw new HttpStatusException(status);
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
                throw new HttpStatusException(status);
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

    private static void logWarn(String message, Throwable throwable) {
        try {
            Log.w(TAG, message, throwable);
        } catch (Throwable ignored) {
            // android.util.Log may be unavailable in plain JVM tests.
        }
    }

    static boolean isPullInFlightForTests() {
        return PULL_IN_FLIGHT.get();
    }

    static void setRetryDelaysForTests(long[] delaysMs) {
        retryDelaysMs = delaysMs == null ? DEFAULT_RETRY_DELAYS_MS : delaysMs;
    }

    static void resetForTests(Context context) {
        retryDelaysMs = DEFAULT_RETRY_DELAYS_MS;
        PULL_CANCEL_EPOCH.incrementAndGet();
        synchronized (PULL_RETRY_LOCK) {
            PULL_RETRY_LOCK.notifyAll();
        }
        synchronized (UPLOAD_LOCK) {
            UPLOAD_GENERATION.incrementAndGet();
            pendingUpload = null;
            UPLOAD_LOCK.notifyAll();
        }
        if (context != null) {
            preferences(context).edit().clear().apply();
        }
    }

    private interface RetryableOperation<T> {
        T run() throws Exception;
    }

    private interface RetryCancelChecker {
        boolean isCancelled();
    }

    private static final class OperationCancelledException extends Exception {
    }

    private static final class HttpStatusException extends IllegalStateException {
        final int status;

        HttpStatusException(int status) {
            super("WebDAV HTTP " + status);
            this.status = status;
        }
    }

    private static final class PendingUpload {
        final long generation;
        final boolean isImage;
        final String text;
        final String contentHash;
        final byte[] imageBytes;
        final String imageMime;
        final Uri imageUri;
        final String declaredMime;

        private PendingUpload(long generation, boolean isImage, String text, String contentHash,
                byte[] imageBytes, String imageMime, Uri imageUri, String declaredMime) {
            this.generation = generation;
            this.isImage = isImage;
            this.text = text;
            this.contentHash = contentHash;
            this.imageBytes = imageBytes;
            this.imageMime = imageMime;
            this.imageUri = imageUri;
            this.declaredMime = declaredMime;
        }

        static PendingUpload forText(String text, String hash) {
            return new PendingUpload(0L, false, text, hash, null, null, null, null);
        }

        static PendingUpload forImageBytes(byte[] bytes, String mime, String hash) {
            return new PendingUpload(0L, true, null, hash, bytes, mime, null, mime);
        }

        static PendingUpload forImageUri(Uri uri, String declaredMime) {
            return new PendingUpload(0L, true, null, null, null, null, uri, declaredMime);
        }

        PendingUpload withGeneration(long generation) {
            return new PendingUpload(generation, isImage, text, contentHash,
                    imageBytes, imageMime, imageUri, declaredMime);
        }
    }
}
