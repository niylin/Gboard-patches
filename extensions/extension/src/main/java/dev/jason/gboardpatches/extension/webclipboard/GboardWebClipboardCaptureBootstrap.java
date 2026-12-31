package dev.jason.gboardpatches.extension.webclipboard;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class GboardWebClipboardCaptureBootstrap {
    private static final String TAG = "GboardWebClipboard";
    private static final long DUPLICATE_SUPPRESSION_WINDOW_MS = 1_000L;
    private static final long IMAGE_DUPLICATE_SUPPRESSION_WINDOW_MS = 5_000L;
    private static final long INSERT_RECENCY_WINDOW_MS = 60_000L;
    private static final String SELF_INCOMING_URI_SEGMENT =
            "/clipboard_image/" + ClipboardSyncService.INCOMING_IMAGE_PREFIX;
    private static final String SELF_WEBDAV_IMAGE_URI_SEGMENT = "/clipboard_image/webdav-";
    private static final int PORTAL_PROOF_ATTEMPTS = 3;
    private static final long PORTAL_PROOF_RETRY_DELAY_MS = 150L;
    private static final Object LISTENER_LOCK = new Object();
    private static final ExecutorService LOOPBACK_DISPATCH_EXECUTOR =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "GboardWebClipboardLoopbackIngress");
                thread.setDaemon(true);
                return thread;
            });

    private static volatile Context installedContext;
    private static volatile ClipboardManager installedClipboardManager;
    private static volatile ClipboardManager.OnPrimaryClipChangedListener installedListener;
    private static volatile String lastDispatchedHash;
    private static volatile long lastDispatchedElapsedMs;
    private static volatile String lastCapturedImageHash;
    private static volatile long lastCapturedImageElapsedMs;

    private GboardWebClipboardCaptureBootstrap() {
    }

    public static void afterLatinImeOnCreate(Object receiver) {
        try {
            if (!(receiver instanceof Context context)) {
                return;
            }
            ensureClipboardListenerInstalled(context);
        } catch (Throwable throwable) {
            logWarn("Failed to install Web Clipboard capture bootstrap", throwable);
        }
    }

    public static void onWindowShown(Object receiver) {
        try {
            if (!(receiver instanceof Context context)) {
                return;
            }
            ensureClipboardListenerInstalled(context);
            WebDavClipboardSync.onWindowShown(context);
        } catch (Throwable throwable) {
            logWarn("Failed to handle Web Clipboard onWindowShown", throwable);
        }
    }

    public static void onWindowHidden() {
        try {
            WebDavClipboardSync.onWindowHidden();
        } catch (Throwable throwable) {
            logWarn("Failed to handle Web Clipboard onWindowHidden", throwable);
        }
    }

    /**
     * Background entry point: Android creates content providers at Gboard process startup,
     * so the primary-clip listener is installed even when the keyboard window was never shown
     * (for example, taking a screenshot or copying text in another app).
     */
    public static void afterClipboardProviderCreate(Object providerObj) {
        try {
            if (!(providerObj instanceof ContentProvider provider)) {
                return;
            }
            Context context = provider.getContext();
            if (context != null) {
                ensureClipboardListenerInstalled(context);
            }
        } catch (Throwable throwable) {
            logWarn("Failed to install background Web Clipboard capture listener", throwable);
        }
    }

    public static void afterClipboardProviderInsert(Object providerObj, Object valuesObj) {
        try {
            if (!(providerObj instanceof ContentProvider provider)
                    || !(valuesObj instanceof ContentValues values)) {
                return;
            }
            Context context = provider.getContext();
            if (context == null) {
                return;
            }
            ensureClipboardListenerInstalled(context);
            String uriString = values.getAsString("uri");
            if (uriString == null || uriString.isBlank()
                    || uriString.contains(SELF_INCOMING_URI_SEGMENT)
                    || uriString.contains(SELF_WEBDAV_IMAGE_URI_SEGMENT)) {
                return;
            }
            String text = values.getAsString("text");
            if (text != null && !text.isEmpty()) {
                return;
            }
            Long timestamp = values.getAsLong("timestamp");
            if (timestamp != null && timestamp > 0L
                    && Math.abs(System.currentTimeMillis() - timestamp) > INSERT_RECENCY_WINDOW_MS) {
                return;
            }
            Context appContext = context.getApplicationContext() != null
                    ? context.getApplicationContext()
                    : context;
            LOOPBACK_DISPATCH_EXECUTOR.execute(
                    () -> dispatchImageUriFromInsert(appContext, uriString));
        } catch (Throwable throwable) {
            logWarn("Failed to capture clipboard provider insert", throwable);
        }
    }

    private static void ensureClipboardListenerInstalled(Context context) {
        Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        synchronized (LISTENER_LOCK) {
            if (installedContext == appContext && installedListener != null) {
                return;
            }

            if (installedClipboardManager != null && installedListener != null) {
                try {
                    installedClipboardManager.removePrimaryClipChangedListener(installedListener);
                } catch (Throwable ignored) {
                    // Best effort.
                }
            }

            ClipboardManager clipboardManager = appContext.getSystemService(ClipboardManager.class);
            if (clipboardManager == null) {
                return;
            }

            ClipboardManager.OnPrimaryClipChangedListener listener =
                    () -> dispatchClipboardEvent(appContext, clipboardManager);
            clipboardManager.addPrimaryClipChangedListener(listener);
            installedContext = appContext;
            installedClipboardManager = clipboardManager;
            installedListener = listener;
        }
    }

    private static void dispatchClipboardEvent(Context context, ClipboardManager clipboardManager) {
        if (context == null || clipboardManager == null) {
            return;
        }
        try {
            LOOPBACK_DISPATCH_EXECUTOR.execute(
                    () -> dispatchLoopbackIngress(context, clipboardManager));
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    private static void dispatchLoopbackIngress(Context context,
            ClipboardManager clipboardManager) {
        try {
            ClipData currentClip = currentClipboardData(clipboardManager);
            if (currentClip == null || isWebClipboardEcho(currentClip)) {
                return;
            }
            Uri imageUri = extractImageClipUri(context, currentClip);
            if (imageUri != null) {
                String declaredMime = resolveImageClipMimeType(context, currentClip, imageUri);
                dispatchImageUri(context, imageUri, declaredMime);
                return;
            }
            CharSequence text = currentClipboardText(context, currentClip);
            if (text == null) {
                return;
            }
            String normalizedText = text.toString();
            if (normalizedText.isEmpty()) {
                return;
            }

            lastCapturedImageHash = null;
            lastCapturedImageElapsedMs = 0L;
            WebDavClipboardSync.onLocalClipboardChanged(context, normalizedText);

            RuntimeLookup runtimeLookup = webClipboardRuntimeConfig(context);
            if (runtimeLookup.config == null || !isExpectedPortalWithRetry(runtimeLookup.config)) {
                return;
            }
            String hash = sha256Hex(normalizedText);
            long now = SystemClock.elapsedRealtime();
            if (hash.equals(lastDispatchedHash)
                    && now - lastDispatchedElapsedMs <= DUPLICATE_SUPPRESSION_WINDOW_MS) {
                return;
            }

            boolean accepted = ClipboardSyncLoopbackIngressClient.submitPhoneClipboard(
                    normalizedText,
                    runtimeLookup.config.port,
                    runtimeLookup.config.loopbackIngressToken);
            if (accepted) {
                lastDispatchedHash = hash;
                lastDispatchedElapsedMs = SystemClock.elapsedRealtime();
            }
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    private static void dispatchImageUriFromInsert(Context context, String uriString) {
        try {
            if (context == null || uriString == null || uriString.isBlank()) {
                return;
            }
            Uri uri;
            try {
                uri = Uri.parse(uriString);
            } catch (Throwable ignored) {
                return;
            }
            dispatchImageUri(context, uri, null);
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    private static void dispatchImageUri(Context context, Uri uri, String declaredMime) {
        if (context == null || uri == null || !"content".equalsIgnoreCase(uri.getScheme())
                || isSelfIncomingImage(uri)) {
            return;
        }
        boolean webDavEnabled = WebDavClipboardSync.isEnabled(context);
        RuntimeLookup runtimeLookup = webClipboardRuntimeConfig(context);
        if (!webDavEnabled && runtimeLookup.config == null) {
            return;
        }
        if (declaredMime == null) {
            try {
                declaredMime = context.getContentResolver().getType(uri);
            } catch (Throwable ignored) {
                // Fall back to magic-byte sniffing.
            }
        }
        byte[] imageBytes = readUriBytesBounded(
                context,
                uri,
                WebClipboardMediaStore.MAX_IMAGE_BYTES);
        if (imageBytes == null || imageBytes.length == 0) {
            return;
        }
        String resolvedMime = WebClipboardMediaStore.detectMimeType(imageBytes, declaredMime);
        if (resolvedMime == null) {
            return;
        }
        String hash = WebClipboardMediaStore.sha256Hex(imageBytes);
        long now = SystemClock.elapsedRealtime();
        if (hash.equals(lastCapturedImageHash)
                && now - lastCapturedImageElapsedMs <= IMAGE_DUPLICATE_SUPPRESSION_WINDOW_MS) {
            return;
        }
        lastCapturedImageHash = hash;
        lastCapturedImageElapsedMs = now;

        if (webDavEnabled) {
            WebDavClipboardSync.onLocalImageBytes(context, imageBytes, resolvedMime, hash);
        }

        if (runtimeLookup.config == null || !isExpectedPortalWithRetry(runtimeLookup.config)) {
            return;
        }
        if (hash.equals(lastDispatchedHash)
                && now - lastDispatchedElapsedMs <= IMAGE_DUPLICATE_SUPPRESSION_WINDOW_MS) {
            return;
        }
        String fileName = uri.getLastPathSegment();
        try {
            boolean accepted = ClipboardSyncLoopbackIngressClient.submitPhoneClipboardImage(
                    imageBytes,
                    resolvedMime,
                    fileName,
                    runtimeLookup.config.port,
                    runtimeLookup.config.loopbackIngressToken);
            if (accepted) {
                lastDispatchedHash = hash;
                lastDispatchedElapsedMs = SystemClock.elapsedRealtime();
            }
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    private static boolean isExpectedPortalWithRetry(RuntimeConfig runtimeConfig) {
        if (runtimeConfig == null) {
            return false;
        }
        for (int attempt = 1; attempt <= PORTAL_PROOF_ATTEMPTS; attempt++) {
            if (ClipboardSyncLoopbackIngressClient.isExpectedPortal(
                    runtimeConfig.port,
                    runtimeConfig.loopbackIngressToken)) {
                return true;
            }
            if (attempt < PORTAL_PROOF_ATTEMPTS) {
                sleepBeforePortalProofRetry();
            }
        }
        return false;
    }

    private static void sleepBeforePortalProofRetry() {
        try {
            Thread.sleep(PORTAL_PROOF_RETRY_DELAY_MS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static RuntimeLookup webClipboardRuntimeConfig(Context context) {
        try {
            SharedPreferences preferences = WebClipboardPreferences.preferences(context);
            if (!WebClipboardPreferences.isEnabled(preferences)) {
                return RuntimeLookup.unavailable();
            }
            String loopbackIngressToken =
                    WebClipboardPreferences.getLoopbackIngressToken(preferences);
            if (!ClipboardSyncLoopbackAuth.isUsableToken(loopbackIngressToken)) {
                return RuntimeLookup.unavailable();
            }
            return RuntimeLookup.available(new RuntimeConfig(
                    WebClipboardPreferences.readPort(preferences),
                    loopbackIngressToken));
        } catch (Throwable ignored) {
            return RuntimeLookup.unavailable();
        }
    }

    private static ClipData currentClipboardData(ClipboardManager clipboardManager) {
        try {
            if (!clipboardManager.hasPrimaryClip()) {
                return null;
            }
            return clipboardManager.getPrimaryClip();
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean isSelfIncomingImage(Uri uri) {
        try {
            if (uri == null) {
                return false;
            }
            String value = uri.toString();
            return value.contains(SELF_INCOMING_URI_SEGMENT)
                    || value.contains(SELF_WEBDAV_IMAGE_URI_SEGMENT);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isWebClipboardEcho(ClipData clipData) {
        try {
            ClipDescription description = clipData.getDescription();
            CharSequence label = description == null ? null : description.getLabel();
            return ClipboardSyncIngressContract.WEB_CLIPBOARD_LABEL.contentEquals(
                    label == null ? "" : label);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static CharSequence currentClipboardText(Context context, ClipData clipData) {
        try {
            if (clipData == null || clipData.getItemCount() <= 0) {
                return null;
            }
            return clipData.getItemAt(0).coerceToText(context);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Uri extractImageClipUri(Context context, ClipData clipData) {
        try {
            if (clipData == null || clipData.getItemCount() <= 0) {
                return null;
            }
            ClipData.Item item = clipData.getItemAt(0);
            Uri uri = item == null ? null : item.getUri();
            if (uri == null || !"content".equalsIgnoreCase(uri.getScheme())) {
                return null;
            }
            String mimeType = resolveImageClipMimeType(context, clipData, uri);
            return mimeType != null && mimeType.toLowerCase(Locale.US).startsWith("image/")
                    ? uri
                    : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String resolveImageClipMimeType(Context context, ClipData clipData, Uri uri) {
        try {
            ClipDescription description = clipData == null ? null : clipData.getDescription();
            if (description != null) {
                int count = description.getMimeTypeCount();
                for (int index = 0; index < count; index++) {
                    String mime = description.getMimeType(index);
                    if (mime != null && mime.toLowerCase(Locale.US).startsWith("image/")) {
                        return mime;
                    }
                }
            }
            if (context != null && uri != null) {
                String resolved = context.getContentResolver().getType(uri);
                if (resolved != null && resolved.toLowerCase(Locale.US).startsWith("image/")) {
                    return resolved;
                }
            }
        } catch (Throwable ignored) {
            // Best effort.
        }
        return null;
    }

    static byte[] readUriBytesBounded(Context context, Uri uri, int maxBytes) {
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) {
                return null;
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[16_384];
            int total = 0;
            int read;
            while ((read = input.read(buffer)) >= 0) {
                total += read;
                if (total > maxBytes) {
                    return null;
                }
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void logWarn(String message, Throwable throwable) {
        try {
            Log.w(TAG, message, throwable);
        } catch (Throwable ignored) {
            // android.util.Log is unavailable in local JVM unit tests.
        }
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(bytes.length * 2);
            for (byte current : bytes) {
                builder.append(Character.forDigit((current >> 4) & 0xF, 16));
                builder.append(Character.forDigit(current & 0xF, 16));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException exception) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private static final class RuntimeConfig {
        final int port;
        final String loopbackIngressToken;

        RuntimeConfig(int port, String loopbackIngressToken) {
            this.port = port;
            this.loopbackIngressToken = loopbackIngressToken;
        }
    }

    private static final class RuntimeLookup {
        final RuntimeConfig config;

        private RuntimeLookup(RuntimeConfig config) {
            this.config = config;
        }

        static RuntimeLookup available(RuntimeConfig config) {
            return new RuntimeLookup(config);
        }

        static RuntimeLookup unavailable() {
            return new RuntimeLookup(null);
        }
    }
}
