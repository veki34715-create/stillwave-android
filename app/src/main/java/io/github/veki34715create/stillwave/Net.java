package io.github.veki34715create.stillwave;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.GZIPInputStream;

final class Net {
    static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0";
    static final int CONNECT = 15000;
    static final int READ = 20000;

    private static final ThreadLocal<int[]> FAST = new ThreadLocal<>();

    private Net() {}

    static void fast(int connectMs, int readMs) {
        FAST.set(new int[]{connectMs, readMs});
    }

    static void clearFast() {
        FAST.remove();
    }

    static HttpURLConnection open(String method, String url, Map<String, String> headers, int readTimeout) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        int[] fast = FAST.get();
        c.setConnectTimeout(fast == null ? CONNECT : Math.min(CONNECT, fast[0]));
        c.setReadTimeout(fast == null ? readTimeout : Math.min(readTimeout, fast[1]));
        c.setRequestMethod(method);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept-Encoding", "identity");
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        }
        return c;
    }

    static String get(String url) throws IOException {
        return request("GET", url, null, READ, 20_000_000, null, null);
    }

    static String get(String url, int readTimeoutMs, int cap) throws IOException {
        return request("GET", url, null, readTimeoutMs, cap, null, null);
    }

    static String post(String url, String json) throws IOException {
        return request("POST", url, json, READ, 20_000_000, "application/json", null);
    }

    static String request(String method, String url, String body, int readTimeout, int cap, String contentType, Map<String, String> headers) throws IOException {
        HttpURLConnection c = open(method, url, headers, readTimeout);
        try {
            if (contentType != null) c.setRequestProperty("Content-Type", contentType);
            if (body != null) {
                byte[] b = body.getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(b.length);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(b);
                }
            }
            int code = c.getResponseCode();
            InputStream raw = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (raw == null) throw new IOException("HTTP " + code);
            InputStream in = "gzip".equalsIgnoreCase(c.getContentEncoding()) ? new GZIPInputStream(raw) : raw;
            try {
                byte[] data = readCapped(in, cap);
                if (code >= 400) throw new IOException("HTTP " + code);
                return new String(data, StandardCharsets.UTF_8);
            } finally {
                in.close();
            }
        } finally {
            c.disconnect();
        }
    }

    static byte[] readCapped(InputStream in, int cap) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        int total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > cap) throw new IOException("Oversized response");
            bo.write(buf, 0, n);
        }
        return bo.toByteArray();
    }
}
