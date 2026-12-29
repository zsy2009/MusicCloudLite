package org.musiccloud.lite;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Locale;

/**
 * 服务地址白名单。除封面和音频流固定同源外，不接受任何服务端下发的任意主机，
 * 也禁止跟随重定向，避免 query token 被带到其它主机。
 */
final class Endpoint {
    static final String BASE_URL = BuildConfig.API_BASE_URL;
    static final URL BASE;
    static final String HOST;
    static final int PORT;
    static final boolean SECURE;

    static {
        try {
            BASE = new URL(BASE_URL);
        } catch (MalformedURLException invalid) {
            throw new IllegalStateException("API_BASE_URL 配置无效", invalid);
        }
        String scheme = BASE.getProtocol().toLowerCase(Locale.ROOT);
        SECURE = "https".equals(scheme);
        if (!SECURE && !("http".equals(scheme) && BuildConfig.DEBUG)) {
            throw new IllegalStateException("Release 构建只允许 HTTPS 服务地址。");
        }
        HOST = BASE.getHost();
        PORT = BASE.getPort() == -1 ? BASE.getDefaultPort() : BASE.getPort();
        if (HOST == null || HOST.isEmpty() || PORT <= 0 || BASE.getUserInfo() != null
                || BASE.getQuery() != null || BASE.getRef() != null
                || !(BASE.getPath().isEmpty() || "/".equals(BASE.getPath()))) {
            throw new IllegalStateException("API_BASE_URL 必须是不带用户信息和路径的站点根地址。");
        }
    }

    private Endpoint() { }

    static boolean allowed(URL url) {
        if (url == null) return false;
        String scheme = url.getProtocol() == null ? "" : url.getProtocol().toLowerCase(Locale.ROOT);
        boolean schemeOk = SECURE ? "https".equals(scheme) : "http".equals(scheme);
        int port = url.getPort() == -1 ? url.getDefaultPort() : url.getPort();
        return schemeOk && HOST.equalsIgnoreCase(url.getHost()) && PORT == port && url.getUserInfo() == null;
    }

    static URL api(String path, String... queryPairs) throws IOException {
        if (path == null || !path.startsWith("/api/") || path.contains("?") || path.contains("#")
                || path.contains("..") || path.contains("\\")) {
            throw new IOException("接口地址无效。");
        }
        StringBuilder target = new StringBuilder(BASE_URL).append(path.substring(1));
        if (queryPairs.length > 0) {
            if (queryPairs.length % 2 != 0) throw new IllegalArgumentException("查询参数必须成对出现");
            target.append('?');
            for (int i = 0; i < queryPairs.length; i += 2) {
                if (i > 0) target.append('&');
                target.append(encode(queryPairs[i])).append('=').append(encode(queryPairs[i + 1]));
            }
        }
        URL url = new URL(target.toString());
        if (!allowed(url)) throw new IOException("服务地址未被允许。");
        return url;
    }

    /** 播放用 URI 只带 quality 与尝试序号，不含 token；token 仅由传输层在内存中追加。 */
    static URL streamUrl(long songId, String quality, int generation) throws IOException {
        return api("/api/stream/" + songId, "quality", AudioQuality.normalize(quality),
                "gen", Integer.toString(generation));
    }

    static boolean isStreamUrl(URL url) {
        return allowed(url) && url.getPath() != null && url.getPath().matches("/api/stream/[1-9][0-9]*");
    }

    static long streamSongId(URL url) {
        String path = url.getPath();
        return Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
    }

    static String streamQuality(URL url) {
        String quality = url.getQuery();
        if (quality == null) return AudioQuality.ORIGINAL;
        for (String pair : quality.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0 && "quality".equals(pair.substring(0, equals))) {
                return AudioQuality.normalize(pair.substring(equals + 1));
            }
        }
        return AudioQuality.ORIGINAL;
    }

    static int streamGeneration(URL url) {
        String query = url.getQuery();
        if (query == null) return 0;
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0 && "gen".equals(pair.substring(0, equals))) {
                try {
                    return Integer.parseInt(pair.substring(equals + 1));
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    /** 封面只允许同源的 /covers/ 与 /custom-covers/；null 表示使用占位图。 */
    static String resolveCover(String value) {
        if (value == null || value.trim().isEmpty()) return null;
        try {
            URL url = new URL(BASE, value.trim());
            if (!allowed(url) || url.getUserInfo() != null) return null;
            String path = url.getPath();
            if (path == null || !(path.startsWith("/covers/") || path.startsWith("/custom-covers/"))) return null;
            return url.toString();
        } catch (MalformedURLException invalid) {
            return null;
        }
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, "UTF-8");
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
