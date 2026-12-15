package dev.jason.gboardpatches.extension.webclipboard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.nio.charset.StandardCharsets;

@RunWith(RobolectricTestRunner.class)
public final class WebDavClipboardStateTest {
    private static final String STATE_URL =
            "https://dav.example.com:8443/clipboard/state.json";

    @Test
    public void textStateRoundTrips() throws Exception {
        WebDavClipboardState state = WebDavClipboardState.text("line1\nline2\"x\"", 123L);
        WebDavClipboardState parsed =
                WebDavClipboardState.fromJson(state.toJsonBytes());

        assertEquals(WebDavClipboardState.TYPE_TEXT, parsed.type);
        assertEquals("line1\nline2\"x\"", parsed.text);
        assertEquals(123L, parsed.updatedAtMs);
        assertNull(parsed.imageName);
    }

    @Test
    public void imageStateRoundTrips() throws Exception {
        String hash = "a1b2c3d4e5f6";
        String name = WebDavClipboardState.imageName(hash, "image/png");
        assertEquals("a1b2c3d4e5f6.png", name);
        WebDavClipboardState state =
                WebDavClipboardState.image(name, "image/png", hash, 2048, 456L);

        WebDavClipboardState parsed = WebDavClipboardState.fromJson(state.toJsonBytes());

        assertEquals(WebDavClipboardState.TYPE_IMAGE, parsed.type);
        assertEquals(name, parsed.imageName);
        assertEquals("image/png", parsed.imageMime);
        assertEquals(hash, parsed.imageSha256);
        assertEquals(2048, parsed.imageSizeBytes);
        assertNull(parsed.text);
    }

    @Test
    public void imageUrlsAreDerivedFromTheStateDirectory() throws Exception {
        assertEquals("https://dav.example.com:8443/clipboard/",
                WebDavClipboardState.directoryUrl(STATE_URL));
        assertEquals("https://dav.example.com:8443/clipboard/a1b2.png",
                WebDavClipboardState.imageUrl(STATE_URL, "a1b2.png"));
    }

    @Test
    public void unsafeImageNamesAreRejected() {
        try {
            WebDavClipboardState.imageUrl(STATE_URL, "../secret.txt");
            fail("path traversal must be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("图片文件名"));
        }
        try {
            WebDavClipboardState.imageName("bad hash!", "image/png");
            fail("invalid hash must be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("图片哈希"));
        }
    }

    @Test
    public void unsupportedStateIsRejected() {
        try {
            WebDavClipboardState.fromJson("{\"version\":1,\"type\":\"video\"}"
                    .getBytes(StandardCharsets.UTF_8));
            fail("unknown type must be rejected");
        } catch (JSONException expected) {
            assertTrue(expected.getMessage().contains("clipboard type"));
        }
    }

    @Test
    public void contentKeyIgnoresUpdatedAtAndTracksTypeAndHash() {
        WebDavClipboardState text1 = WebDavClipboardState.text("hello", 100L);
        WebDavClipboardState text2 = WebDavClipboardState.text("hello", 999L);
        assertEquals(text1.contentKey(), text2.contentKey());
        assertTrue(text1.hasSameContent(text2));

        WebDavClipboardState img1 = WebDavClipboardState.image(
                "a1b2.png", "image/png", "A1B2", 10, 100L);
        WebDavClipboardState img2 = WebDavClipboardState.image(
                "a1b2.png", "image/png", "a1b2", 10, 500L);
        assertEquals(img1.contentKey(), img2.contentKey());
        assertTrue(img1.hasSameContent(img2));
    }
}
