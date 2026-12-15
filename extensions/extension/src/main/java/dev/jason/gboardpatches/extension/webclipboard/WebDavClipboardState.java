package dev.jason.gboardpatches.extension.webclipboard;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** The JSON state file stored on WebDAV, plus helpers for its sibling image resource. */
final class WebDavClipboardState {
    static final String TYPE_TEXT = "text";
    static final String TYPE_IMAGE = "image";
    private static final int VERSION = 1;

    final String type;
    final long updatedAtMs;
    final String text;
    final String imageName;
    final String imageMime;
    final String imageSha256;
    final int imageSizeBytes;

    private WebDavClipboardState(String type, long updatedAtMs, String text,
            String imageName, String imageMime, String imageSha256, int imageSizeBytes) {
        this.type = type;
        this.updatedAtMs = updatedAtMs;
        this.text = text;
        this.imageName = imageName;
        this.imageMime = imageMime;
        this.imageSha256 = imageSha256;
        this.imageSizeBytes = imageSizeBytes;
    }

    static WebDavClipboardState text(String text, long updatedAtMs) {
        return new WebDavClipboardState(TYPE_TEXT, updatedAtMs,
                text == null ? "" : text, null, null, null, 0);
    }

    static WebDavClipboardState image(String name, String mime, String sha256,
            int sizeBytes, long updatedAtMs) {
        return new WebDavClipboardState(TYPE_IMAGE, updatedAtMs, null,
                name, mime, sha256, sizeBytes);
    }

    String contentHash() {
        if (TYPE_TEXT.equals(type)) {
            return WebClipboardMediaStore.sha256Hex(
                    (text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
        }
        return normalizeSha256(imageSha256);
    }

    String contentKey() {
        return contentKey(type, contentHash());
    }

    static String contentKey(String type, String contentHash) {
        return (type == null ? "" : type) + ":" + normalizeSha256(contentHash);
    }

    static String normalizeSha256(String sha256) {
        return sha256 == null ? "" : sha256.trim().toLowerCase(Locale.ROOT);
    }

    boolean hasSameContent(WebDavClipboardState other) {
        if (other == null) {
            return false;
        }
        return contentKey().equals(other.contentKey());
    }

    String toJson() throws JSONException {
        JSONObject root = new JSONObject();
        root.put("version", VERSION);
        root.put("type", type);
        root.put("updatedAt", updatedAtMs);
        if (TYPE_TEXT.equals(type)) {
            root.put("text", text);
        } else {
            JSONObject image = new JSONObject();
            image.put("name", imageName);
            image.put("mime", imageMime);
            image.put("sha256", imageSha256);
            image.put("size", imageSizeBytes);
            root.put("image", image);
        }
        return root.toString();
    }

    byte[] toJsonBytes() throws JSONException {
        return toJson().getBytes(StandardCharsets.UTF_8);
    }

    static WebDavClipboardState fromJson(byte[] bytes) throws JSONException {
        JSONObject root = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        int version = root.getInt("version");
        if (version != VERSION) {
            throw new JSONException("Unsupported WebDAV clipboard state version: " + version);
        }
        String type = root.getString("type");
        long updatedAt = root.optLong("updatedAt", 0L);
        if (TYPE_TEXT.equals(type)) {
            return text(root.optString("text", ""), updatedAt);
        }
        if (TYPE_IMAGE.equals(type)) {
            JSONObject image = root.getJSONObject("image");
            return image(
                    image.getString("name"),
                    image.getString("mime"),
                    image.getString("sha256"),
                    image.optInt("size", 0),
                    updatedAt);
        }
        throw new JSONException("Unsupported WebDAV clipboard type: " + type);
    }

    static String directoryUrl(String stateUrl) throws Exception {
        URL url = validate(stateUrl);
        String path = url.getPath();
        int slash = path.lastIndexOf('/');
        if (slash < 0) {
            throw new IllegalArgumentException("WebDAV 状态地址必须包含文件名");
        }
        return new URL(url.getProtocol(), url.getHost(), url.getPort(),
                path.substring(0, slash + 1)).toString();
    }

    static String imageUrl(String stateUrl, String imageName) throws Exception {
        String name = imageName == null ? "" : imageName.trim();
        if (!isSafeImageName(name)) {
            throw new IllegalArgumentException("不合法的 WebDAV 图片文件名");
        }
        return directoryUrl(stateUrl) + name;
    }

    static String imageName(String sha256, String mime) {
        String hash = sha256 == null ? "" : sha256.trim().toLowerCase(java.util.Locale.ROOT);
        if (!isSafeImageName(hash)) {
            throw new IllegalArgumentException("不合法的 WebDAV 图片哈希");
        }
        return hash + WebClipboardMediaStore.extensionForMimeType(mime);
    }

    private static boolean isSafeImageName(String name) {
        if (name == null || name.isEmpty() || name.length() > 80) {
            return false;
        }
        for (int index = 0; index < name.length(); index++) {
            char current = name.charAt(index);
            boolean allowed = (current >= 'a' && current <= 'z')
                    || (current >= '0' && current <= '9')
                    || current == '.';
            if (!allowed) {
                return false;
            }
        }
        return true;
    }

    private static URL validate(String stateUrl) throws Exception {
        String endpoint = stateUrl == null ? "" : stateUrl.trim();
        if (endpoint.isEmpty()) {
            throw new IllegalStateException("请先填写 WebDAV 状态文件地址");
        }
        URL url = new URL(endpoint);
        if (!"https".equalsIgnoreCase(url.getProtocol())
                && !"http".equalsIgnoreCase(url.getProtocol())) {
            throw new IllegalArgumentException("WebDAV 地址必须使用 HTTP 或 HTTPS");
        }
        return url;
    }
}
