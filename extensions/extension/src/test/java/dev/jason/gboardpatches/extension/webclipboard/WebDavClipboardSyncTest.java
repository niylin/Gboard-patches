package dev.jason.gboardpatches.extension.webclipboard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(RobolectricTestRunner.class)
public final class WebDavClipboardSyncTest {
    private static final byte[] TINY_PNG = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, (byte) 0xC4,
            (byte) 0x89, 0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41,
            0x54, 0x78, (byte) 0x9C, 0x63, 0x00, 0x01, 0x00, 0x00,
            0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, (byte) 0xB4, 0x00,
            0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, (byte) 0xAE,
            0x42, 0x60, (byte) 0x82
    };

    private Context context;
    private HttpServer server;
    private ExecutorService serverExecutor;
    private String stateUrl;

    @Before
    public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        WebDavClipboardSync.resetForTests(context);
        WebDavClipboardSync.setRetryDelaysForTests(new long[] { 20L, 40L });
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool();
        server.setExecutor(serverExecutor);
        server.start();
        stateUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/clipboard/state.json";
        WebDavClipboardSync.setEnabled(context, true);
        WebDavClipboardSync.setUrl(context, stateUrl);
    }

    @After
    public void tearDown() {
        WebDavClipboardSync.resetForTests(context);
        if (server != null) {
            server.stop(0);
        }
        if (serverExecutor != null) {
            serverExecutor.shutdownNow();
        }
    }

    @Test
    public void pullRetries5xxUpToTwoTimesAndSucceedsOnThirdAttempt() throws Exception {
        AtomicInteger attempts = new AtomicInteger(0);
        byte[] stateBytes = WebDavClipboardState.text("from-retry", 100L).toJsonBytes();
        server.createContext("/clipboard/state.json", exchange -> {
            int attempt = attempts.incrementAndGet();
            if (attempt <= 2) {
                sendResponse(exchange, 503, new byte[0]);
            } else {
                sendResponse(exchange, 200, stateBytes);
            }
        });

        WebDavClipboardSync.onWindowShown(context);
        waitForPullIdle();

        assertEquals(3, attempts.get());
        assertEquals("from-retry", primaryClipText());
    }

    @Test
    public void pullDoesNotRetryOn4xx() throws Exception {
        AtomicInteger attempts = new AtomicInteger(0);
        server.createContext("/clipboard/state.json", exchange -> {
            attempts.incrementAndGet();
            sendResponse(exchange, 403, new byte[0]);
        });

        WebDavClipboardSync.onWindowShown(context);
        waitForPullIdle();

        assertEquals(1, attempts.get());
    }

    @Test
    public void onWindowHiddenCancelsAutoPullRetry() throws Exception {
        AtomicInteger attempts = new AtomicInteger(0);
        CountDownLatch firstFailed = new CountDownLatch(1);
        WebDavClipboardSync.setRetryDelaysForTests(new long[] { 2_000L, 3_000L });
        server.createContext("/clipboard/state.json", exchange -> {
            attempts.incrementAndGet();
            sendResponse(exchange, 502, new byte[0]);
            firstFailed.countDown();
        });

        WebDavClipboardSync.onWindowShown(context);
        assertTrue(firstFailed.await(2, TimeUnit.SECONDS));
        WebDavClipboardSync.onWindowHidden();
        waitForPullIdle();

        assertEquals(1, attempts.get());
    }

    @Test
    public void pullDownloadsImageOnceThenSkipsWhenOnlyUpdatedAtChanged()
            throws Exception {
        String hash = WebClipboardMediaStore.sha256Hex(TINY_PNG);
        String name = WebDavClipboardState.imageName(hash, WebClipboardMediaStore.MIME_PNG);
        AtomicInteger imageGets = new AtomicInteger(0);
        AtomicReference<byte[]> remoteState = new AtomicReference<>(
                WebDavClipboardState.image(name, WebClipboardMediaStore.MIME_PNG, hash,
                        TINY_PNG.length, 100L).toJsonBytes());

        server.createContext("/clipboard/state.json", exchange ->
                sendResponse(exchange, 200, remoteState.get()));
        server.createContext("/clipboard/" + name, exchange -> {
            imageGets.incrementAndGet();
            sendResponse(exchange, 200, TINY_PNG);
        });

        WebDavClipboardSync.onWindowShown(context);
        waitForPullIdle();
        assertEquals(1, imageGets.get());

        // Only updatedAt changed: must not re-download image.
        remoteState.set(WebDavClipboardState.image(
                name, WebClipboardMediaStore.MIME_PNG, hash, TINY_PNG.length, 999L)
                .toJsonBytes());
        WebDavClipboardSync.onWindowShown(context);
        waitForPullIdle();
        assertEquals(1, imageGets.get());
    }

    @Test
    public void pullAppliesTextOnceThenSkipsWhenOnlyUpdatedAtChanged()
            throws Exception {
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        clipboard.setPrimaryClip(ClipData.newPlainText("user", "old-local-text"));
        AtomicReference<byte[]> remoteState = new AtomicReference<>(
                WebDavClipboardState.text("same-local-text", 555L).toJsonBytes());
        server.createContext("/clipboard/state.json", exchange ->
                sendResponse(exchange, 200, remoteState.get()));

        WebDavClipboardSync.onWindowShown(context);
        waitForPullIdle();

        assertEquals("same-local-text", primaryClipText());
        String appliedLabel = clipboard.getPrimaryClipDescription().getLabel().toString();
        assertFalse("user".equals(appliedLabel));

        // Only updatedAt changed; the content key is identical, so no second write is needed.
        remoteState.set(WebDavClipboardState.text("same-local-text", 999L).toJsonBytes());
        WebDavClipboardSync.onWindowShown(context);
        waitForPullIdle();

        assertEquals("same-local-text", primaryClipText());
        assertEquals(appliedLabel, clipboard.getPrimaryClipDescription().getLabel().toString());
    }

    @Test
    public void pullRejectsImageWithMismatchedSha256() throws Exception {
        String wrongHash = "0000000000000000000000000000000000000000000000000000000000000000";
        String name = WebDavClipboardState.imageName(wrongHash, WebClipboardMediaStore.MIME_PNG);
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        clipboard.setPrimaryClip(ClipData.newPlainText("user", "keep-me"));

        server.createContext("/clipboard/state.json", exchange ->
                sendResponse(exchange, 200, WebDavClipboardState.image(
                        name, WebClipboardMediaStore.MIME_PNG, wrongHash,
                        TINY_PNG.length, 100L).toJsonBytes()));
        server.createContext("/clipboard/" + name, exchange ->
                sendResponse(exchange, 200, TINY_PNG));

        WebDavClipboardSync.onWindowShown(context);
        waitForPullIdle();

        assertEquals("keep-me", primaryClipText());
    }

    @Test
    public void pullDiscardsResultIfLocalCopyHappensDuringDownload() throws Exception {
        CountDownLatch stateRequested = new CountDownLatch(1);
        CountDownLatch allowResponse = new CountDownLatch(1);
        byte[] stateBytes = WebDavClipboardState.text("remote-old", 100L).toJsonBytes();

        server.createContext("/clipboard/state.json", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                stateRequested.countDown();
                try {
                    allowResponse.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                sendResponse(exchange, 200, stateBytes);
            } else {
                sendResponse(exchange, 200, new byte[0]);
            }
        });

        WebDavClipboardSync.onWindowShown(context);
        assertTrue(stateRequested.await(2, TimeUnit.SECONDS));
        WebDavClipboardSync.onLocalClipboardChanged(context, "new-local-copy");
        allowResponse.countDown();
        waitForPullIdle();

        assertFalse("remote-old".equals(primaryClipText()));
    }

    @Test
    public void uploadSkipsWhenRemoteMatchesAndNeverDeletesOldImages() throws Exception {
        List<String> methods = new CopyOnWriteArrayList<>();
        String hash = WebClipboardMediaStore.sha256Hex(TINY_PNG);
        String oldImageName = WebDavClipboardState.imageName(hash, WebClipboardMediaStore.MIME_PNG);
        AtomicReference<byte[]> remoteState = new AtomicReference<>(
                WebDavClipboardState.image(oldImageName, WebClipboardMediaStore.MIME_PNG,
                        hash, TINY_PNG.length, 10L).toJsonBytes());
        CountDownLatch remoteChecked = new CountDownLatch(1);
        CountDownLatch uploaded = new CountDownLatch(1);

        server.createContext("/clipboard/state.json", exchange -> {
            methods.add("STATE:" + exchange.getRequestMethod());
            if ("GET".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 200, remoteState.get());
                remoteChecked.countDown();
            } else if ("PUT".equals(exchange.getRequestMethod())) {
                remoteState.set(readAll(exchange.getRequestBody()));
                sendResponse(exchange, 200, new byte[0]);
                uploaded.countDown();
            } else {
                sendResponse(exchange, 405, new byte[0]);
            }
        });
        server.createContext("/clipboard/" + oldImageName, exchange -> {
            methods.add("IMG:" + exchange.getRequestMethod());
            sendResponse(exchange, 200, new byte[0]);
        });

        // Same content as remote image -> must not PUT.
        WebDavClipboardSync.onLocalImageBytes(
                context, TINY_PNG, WebClipboardMediaStore.MIME_PNG, hash);
        assertTrue(remoteChecked.await(2, TimeUnit.SECONDS));
        WebDavClipboardSync.onLocalClipboardChanged(context, "after-image-text");
        assertTrue(uploaded.await(3, TimeUnit.SECONDS));

        for (String method : methods) {
            assertFalse("Unexpected DELETE call: " + method, method.contains("DELETE"));
            assertFalse("Same image should not be uploaded: " + method, "IMG:PUT".equals(method));
        }
        assertEquals("after-image-text",
                WebDavClipboardState.fromJson(remoteState.get()).text);
    }

    @Test
    public void ownUploadedImageIsNotDownloadedAgainOnKeyboardShow() throws Exception {
        AtomicInteger imageGets = new AtomicInteger(0);
        AtomicInteger imagePuts = new AtomicInteger(0);
        AtomicReference<byte[]> remoteState = new AtomicReference<>(new byte[0]);
        String hash = WebClipboardMediaStore.sha256Hex(TINY_PNG);
        String name = WebDavClipboardState.imageName(hash, WebClipboardMediaStore.MIME_PNG);

        server.createContext("/clipboard/state.json", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                byte[] state = remoteState.get();
                sendResponse(exchange, state.length == 0 ? 404 : 200, state);
            } else if ("PUT".equals(exchange.getRequestMethod())) {
                remoteState.set(readAll(exchange.getRequestBody()));
                sendResponse(exchange, 200, new byte[0]);
            } else {
                sendResponse(exchange, 405, new byte[0]);
            }
        });
        server.createContext("/clipboard/" + name, exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                imageGets.incrementAndGet();
            } else if ("PUT".equals(exchange.getRequestMethod())) {
                imagePuts.incrementAndGet();
            }
            sendResponse(exchange, 200, new byte[0]);
        });

        WebDavClipboardSync.onLocalImageBytes(context, TINY_PNG,
                WebClipboardMediaStore.MIME_PNG, hash);
        waitForUploadIdle();
        assertEquals(1, imagePuts.get());
        assertEquals(0, imageGets.get());

        // Keyboard show reads only the state JSON; the key recorded on upload must end it here.
        WebDavClipboardSync.onWindowShown(context);
        waitForPullIdle();

        assertEquals(1, imagePuts.get());
        assertEquals("Own upload must not be downloaded back into clipboard history",
                0, imageGets.get());
    }

    @Test
    public void uploadCoalescesRapidCopiesAndUploadsOnlyLatest() throws Exception {
        List<String> uploadedTexts = new ArrayList<>();
        CountDownLatch firstPutBlocked = new CountDownLatch(1);
        CountDownLatch releaseFirstPut = new CountDownLatch(1);
        CountDownLatch latestUploaded = new CountDownLatch(1);
        AtomicInteger putCount = new AtomicInteger(0);

        server.createContext("/clipboard/state.json", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                sendResponse(exchange, 404, new byte[0]);
                return;
            }
            if ("PUT".equals(exchange.getRequestMethod())) {
                int index = putCount.incrementAndGet();
                String body = new String(readAll(exchange.getRequestBody()), StandardCharsets.UTF_8);
                if (index == 1) {
                    firstPutBlocked.countDown();
                    try {
                        releaseFirstPut.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
                synchronized (uploadedTexts) {
                    uploadedTexts.add(WebDavClipboardState.fromJson(
                            body.getBytes(StandardCharsets.UTF_8)).text);
                }
                sendResponse(exchange, 200, new byte[0]);
                if (body.contains("copy-3")) {
                    latestUploaded.countDown();
                }
            }
        });

        WebDavClipboardSync.onLocalClipboardChanged(context, "copy-1");
        assertTrue(firstPutBlocked.await(2, TimeUnit.SECONDS));
        WebDavClipboardSync.onLocalClipboardChanged(context, "copy-2");
        WebDavClipboardSync.onLocalClipboardChanged(context, "copy-3");
        releaseFirstPut.countDown();

        assertTrue(latestUploaded.await(3, TimeUnit.SECONDS));
        synchronized (uploadedTexts) {
            assertFalse("Superseded copy-2 must be skipped", uploadedTexts.contains("copy-2"));
            assertEquals("copy-3", uploadedTexts.get(uploadedTexts.size() - 1));
        }
    }

    private String primaryClipText() {
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        if (clipboard == null || !clipboard.hasPrimaryClip()) {
            return null;
        }
        ClipData clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            return null;
        }
        CharSequence text = clip.getItemAt(0).getText();
        return text == null ? null : text.toString();
    }

    private void waitForPullIdle() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3_000L;
        while (WebDavClipboardSync.isPullInFlightForTests()
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        assertFalse("Pull task did not finish in time",
                WebDavClipboardSync.isPullInFlightForTests());
    }

    private void waitForUploadIdle() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3_000L;
        while (WebDavClipboardSync.isUploadInFlightForTests()
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        assertFalse("Upload task did not finish in time",
                WebDavClipboardSync.isUploadInFlightForTests());
    }

    private static void sendResponse(HttpExchange exchange, int status, byte[] body)
            throws IOException {
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static byte[] readAll(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = input.read(buffer)) != -1) {
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }
}
