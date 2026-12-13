package dev.jason.gboardpatches.extension.webclipboard;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicLong;

/** Writes an image downloaded from WebDAV into Android's primary clipboard. */
final class WebDavImageClipboardApplier {
    private static final String IMAGE_DIR = "clipboard_image";
    private static final String FILE_PREFIX = "webdav-";
    private static final int MAX_IMAGE_FILES = 20;
    private static final AtomicLong SEQUENCE = new AtomicLong(1L);
    private static final AtomicLong LAST_HISTORY_ID = new AtomicLong(0L);
    private static final Object FILE_LOCK = new Object();

    private WebDavImageClipboardApplier() {
    }

    static void apply(Context context, byte[] bytes, String mimeType) throws IOException {
        if (context == null || bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("Invalid WebDAV clipboard image");
        }
        long timestampMs = LAST_HISTORY_ID.updateAndGet(previous ->
                Math.max(Math.max(1L, System.currentTimeMillis()), previous + 1L));
        File imageFile;
        synchronized (FILE_LOCK) {
            File dir = new File(context.getFilesDir(), IMAGE_DIR);
            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) {
                throw new IOException("Unable to create WebDAV image cache directory");
            }
            String name = FILE_PREFIX + timestampMs + "-" + SEQUENCE.getAndIncrement()
                    + WebClipboardMediaStore.extensionForMimeType(mimeType);
            imageFile = new File(dir, name);
            try (FileOutputStream output = new FileOutputStream(imageFile)) {
                output.write(bytes);
                output.flush();
            }
            pruneImageFiles(dir);
        }
        Uri contentUri = new Uri.Builder()
                .scheme("content")
                .authority(context.getPackageName() + ".fileprovider")
                .appendPath(IMAGE_DIR)
                .appendPath(imageFile.getName())
                .build();
        ClipDescription description = new ClipDescription(
                ClipboardSyncIngressContract.WEB_CLIPBOARD_LABEL, new String[] { mimeType });
        ClipData clipData = new ClipData(description, new ClipData.Item(contentUri));
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        if (clipboard == null) {
            throw new IOException("ClipboardManager unavailable");
        }
        clipboard.setPrimaryClip(clipData);
        insertImageIntoClipboardHistoryBestEffort(context, contentUri, timestampMs);
    }

    private static void pruneImageFiles(File dir) {
        File[] files = dir.listFiles((currentDir, name) ->
                name != null && name.startsWith(FILE_PREFIX));
        if (files == null || files.length <= MAX_IMAGE_FILES) {
            return;
        }
        Arrays.sort(files, Comparator.comparingLong(File::lastModified)
                .thenComparing(File::getName)
                .reversed());
        for (int index = MAX_IMAGE_FILES; index < files.length; index++) {
            if (!files[index].delete()) {
                files[index].deleteOnExit();
            }
        }
    }

    private static void insertImageIntoClipboardHistoryBestEffort(Context context,
            Uri contentUri, long timestampMs) {
        try {
            Uri clipsUri = new Uri.Builder()
                    .scheme("content")
                    .authority(context.getPackageName() + ".clipboard_content")
                    .appendPath("clips")
                    .build();
            ContentValues values = new ContentValues();
            values.put("_id", timestampMs);
            values.put("text", "");
            values.put("html_text", "");
            values.put("timestamp", timestampMs);
            values.put("item_type", 0);
            values.put("entity_type", 0);
            values.put("uri", contentUri.toString());
            values.put("sensitive", false);
            context.getContentResolver().insert(clipsUri, values);
        } catch (Throwable ignored) {
            // Clipboard history is optional; the primary clip is already set.
        }
    }
}
