package io.github.veki34715create.stillwave;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class LocalServer {
    interface Assets {
        byte[] read(String path) throws IOException;
    }

    private static final String TAG = "StillwaveServer";
    private static final int MAX_WORKERS = 32;
    private static final int REQUEST_TIMEOUT_MS = 30000;
    // Fixed loopback ports keep the WebView origin stable between launches, so
    // localStorage (playlists, likes, history, session) is still there on reopen.
    private static final int PORT_FIRST = 47321;
    private static final int PORT_LAST = 47340;
    private static final int MAX_LINE = 16384;
    private static final int MAX_HEADERS = 128;
    private static final int MAX_TARGET = 8192;
    private static final int MAX_BODY = 65536;
    private static final long MAX_DRAIN = 1024 * 1024;

    private final ServerSocket socket;
    private final Assets assets;
    private final Audio audio;
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(0, MAX_WORKERS, 60L, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> {
                Thread t = new Thread(r, "http");
                t.setDaemon(true);
                return t;
            });
    private volatile boolean running = true;

    LocalServer(Assets assets, Audio audio) throws IOException {
        this.assets = assets;
        this.audio = audio;
        InetAddress loop = InetAddress.getByName("127.0.0.1");
        ServerSocket bound = null;
        for (int port = PORT_FIRST; port <= PORT_LAST && bound == null; port++) {
            ServerSocket candidate = null;
            try {
                candidate = new ServerSocket();
                candidate.setReuseAddress(true);
                candidate.bind(new java.net.InetSocketAddress(loop, port), 64);
                bound = candidate;
            } catch (IOException e) {
                if (candidate != null) {
                    try { candidate.close(); } catch (IOException ignored) {}
                }
            }
        }
        socket = bound != null ? bound : new ServerSocket(0, 64, loop);
    }

    int port() {
        return socket.getLocalPort();
    }

    void start() {
        Thread t = new Thread(this::acceptLoop, "accept");
        t.setDaemon(true);
        t.start();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = socket.accept();
                try {
                    s.setTcpNoDelay(true);
                    s.setSoTimeout(REQUEST_TIMEOUT_MS);
                    pool.execute(() -> handle(s));
                } catch (RejectedExecutionException e) {
                    try (Socket rejected = s) {
                        sendText(rejected.getOutputStream(), 503, "Server busy");
                    } catch (IOException ignored) {}
                }
            } catch (IOException e) {
                if (!running) break;
                logWarn("accept failed", e);
            }
        }
    }

    void stop() {
        running = false;
        try {
            socket.close();
        } catch (IOException ignored) {}
        pool.shutdownNow();
    }

    private void handle(Socket s) {
        ResponseOut out = null;
        try (Socket sock = s) {
            InputStream in = new BufferedInputStream(sock.getInputStream());
            out = new ResponseOut(new BufferedOutputStream(sock.getOutputStream(), 16384));
            String line;
            try {
                line = readLine(in);
            } catch (BadRequest e) {
                sendText(out, 400, "Bad Request");
                return;
            }
            if (line == null || line.isEmpty()) return;
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 2) {
                sendText(out, 400, "Bad Request");
                return;
            }
            String method = parts[0].toUpperCase(Locale.ROOT);
            String target = parts[1];
            if (target.length() > MAX_TARGET) {
                sendText(out, 414, "URI Too Long");
                return;
            }
            Map<String, String> headers = new HashMap<>();
            try {
                String hl;
                int count = 0;
                while ((hl = readLine(in)) != null && !hl.isEmpty()) {
                    if (++count > MAX_HEADERS) throw new BadRequest();
                    int c = hl.indexOf(':');
                    if (c <= 0) continue;
                    String key = hl.substring(0, c).trim().toLowerCase(Locale.ROOT);
                    String val = hl.substring(c + 1).trim();
                    if (key.isEmpty()) continue;
                    String prev = headers.get(key);
                    if (prev == null) {
                        headers.put(key, val);
                    } else if (!key.equals("range")) {
                        headers.put(key, prev + ", " + val);
                    }
                }
            } catch (BadRequest e) {
                sendText(out, 400, "Bad Request");
                return;
            }
            if (!method.equals("GET") && !method.equals("HEAD") && !method.equals("POST")) {
                sendText(out, 405, "Method Not Allowed");
                return;
            }
            if (isAbsoluteTarget(target)) target = originPath(target);
            byte[] body = readBody(in, headers);
            int q = target.indexOf('?');
            String path = q >= 0 ? target.substring(0, q) : target;
            Map<String, String> query = parseQuery(q >= 0 ? target.substring(q + 1) : "");
            if (path.startsWith("/api/")) {
                String route = path.substring(5);
                while (route.length() > 1 && route.endsWith("/")) route = route.substring(0, route.length() - 1);
                try {
                    api(method, route, query, headers, body, out);
                } catch (Throwable e) {
                    logError("api /" + route + " failed", e);
                    if (!out.started) {
                        try {
                            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                            sendJson(out, 502, new JSONObject().put("detail", msg));
                        } catch (Throwable ignored) {}
                    } else {
                        flushQuietly(out);
                    }
                }
                return;
            }
            staticFile(method, path, out);
        } catch (SocketTimeoutException e) {
            logDebug("request timed out", e);
        } catch (Throwable e) {
            logError("request failed", e);
            if (out != null) {
                if (!out.started) {
                    try {
                        sendJson(out, 502, new JSONObject().put("detail", "Bad Gateway"));
                    } catch (Throwable ignored) {}
                } else {
                    flushQuietly(out);
                }
            }
        }
    }

    private void api(String method, String route, Map<String, String> q, Map<String, String> headers, byte[] body, OutputStream out) throws Exception {
        if (route.equals("version")) {
            sendJson(out, 200, new JSONObject().put("version", "1.4.0"));
            return;
        }
        if (route.equals("search")) {
            String query = q.getOrDefault("q", "").trim();
            if (query.isEmpty()) {
                sendJson(out, 200, new JSONObject().put("songs", new JSONArray()).put("artists", new JSONArray()).put("albums", new JSONArray()));
                return;
            }
            if ("1".equals(q.get("songs"))) {
                sendJson(out, 200, new JSONObject().put("songs", YT.searchSongsCached(query)));
                return;
            }
            sendJson(out, 200, YT.search(query));
            return;
        }
        if (route.equals("home")) {
            sendJson(out, 200, YT.home());
            return;
        }
        if (route.startsWith("detail/")) {
            String rest = route.substring(7);
            int slash = rest.indexOf('/');
            if (slash > 0) {
                String kind = rest.substring(0, slash);
                String id = decodePath(rest.substring(slash + 1));
                if (kind.equals("artist")) {
                    sendJson(out, 200, YT.artistDetail(id));
                    return;
                }
                if (kind.equals("album")) {
                    sendJson(out, 200, YT.albumDetail(id));
                    return;
                }
            }
        }
        if (route.startsWith("radio/")) {
            sendJson(out, 200, YT.radio(decodePath(route.substring(6))));
            return;
        }
        if (route.startsWith("lyrics/")) {
            String title = q.get("title");
            String name = q.get("name");
            JSONArray lines = new JSONArray();
            if (title != null && name != null && !title.isEmpty()) lines = Lyrics.lyrics(title, name, num(q.get("duration")));
            sendJson(out, 200, new JSONObject().put("lines", lines).put("pending", false));
            return;
        }
        if (route.startsWith("provider/")) {
            String rest = route.substring(9);
            int slash = rest.indexOf('/');
            JSONObject res = null;
            if (slash > 0) {
                String prov = rest.substring(0, slash);
                res = Lyrics.lookup(prov, decodePath(rest.substring(slash + 1)), q.getOrDefault("title", ""), q.getOrDefault("name", ""),
                    (int) num(q.get("duration")), q.getOrDefault("album", ""));
            }
            sendJson(out, 200, res == null ? new JSONObject() : res);
            return;
        }
        if (route.equals("score")) {
            String text = Lyrics.score(q.getOrDefault("title", ""), q.getOrDefault("name", ""));
            sendJson(out, 200, new JSONObject().put("text", text == null ? JSONObject.NULL : text));
            return;
        }
        if (route.equals("storage")) {
            sendJson(out, 200, audio.info());
            return;
        }
        if (route.equals("storage/clear")) {
            sendJson(out, 200, audio.clear(q.getOrDefault("keep", "")));
            return;
        }
        if (route.startsWith("audio/")) {
            String id = decodePath(route.substring(6));
            if (!Audio.valid(id)) {
                sendJson(out, 400, new JSONObject().put("detail", "Bad id"));
                return;
            }
            try {
                audio.serve(id, header(headers, "range"), out, method.equals("HEAD"));
            } catch (IOException e) {
                if (started(out)) {
                    logWarn("audio stream ended early id=" + id + " " + e.getMessage(), e);
                    flushQuietly(out);
                } else {
                    logError("audio failed id=" + id, e);
                    sendJson(out, 502, new JSONObject().put("detail", "Audio unavailable"));
                }
            }
            return;
        }
        if (route.startsWith("warm/") || route.startsWith("next/")) {
            String id = decodePath(route.substring(route.indexOf('/') + 1));
            boolean accepted = Audio.valid(id) && audio.warm(id);
            sendJson(out, 200, new JSONObject().put("accepted", accepted));
            return;
        }
        if (route.equals("import") && method.equals("POST")) {
            try {
                JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
                JSONObject res = Imports.importUrl(req.optString("url", ""));
                sendJson(out, 200, res);
            } catch (Exception e) {
                sendJson(out, 422, new JSONObject().put("detail", Imports.IMPORT_ERROR));
            }
            return;
        }
        if (route.equals("match") && method.equals("POST")) {
            JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String title = req.optString("title", "").trim();
            String artist = req.optString("artist", "").trim();
            if (title.isEmpty()) {
                sendJson(out, 422, new JSONObject().put("detail", "Title is required"));
                return;
            }
            sendJson(out, 200, Imports.match(title, artist, req.optDouble("seconds", 0), req.optBoolean("similar", false)));
            return;
        }
        if (route.equals("presence")) {
            sendJson(out, 200, new JSONObject().put("ok", true));
            return;
        }
        sendJson(out, 404, new JSONObject().put("detail", "Not Found"));
    }

    private void staticFile(String method, String path, OutputStream out) throws IOException {
        String rel;
        if (path.equals("/")) {
            rel = "index.html";
        } else if (path.startsWith("/")) {
            rel = decodePath(path.substring(1));
        } else {
            rel = "";
        }
        if (!safeRelative(rel)) {
            sendText(out, 400, "Bad path");
            return;
        }
        byte[] data = assets.read(rel);
        if (data == null && !rel.contains(".")) data = assets.read("index.html");
        if (data == null) {
            sendText(out, 404, "Not Found");
            return;
        }
        String h = "HTTP/1.1 200 OK\r\nContent-Type: " + mime(rel) + "\r\nContent-Length: " + data.length
            + "\r\nCache-Control: " + (rel.startsWith("assets/") ? "public, max-age=86400" : "no-cache")
            + "\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.US_ASCII));
        if (!method.equals("HEAD")) out.write(data);
        out.flush();
    }

    private static boolean safeRelative(String rel) {
        if (rel == null || rel.isEmpty()) return false;
        if (rel.startsWith("/") || rel.contains("\\") || rel.indexOf('\0') >= 0) return false;
        if (rel.contains("..")) return false;
        return true;
    }

    static String mime(String rel) {
        String low = rel.toLowerCase(Locale.ROOT);
        if (low.endsWith(".html")) return "text/html; charset=utf-8";
        if (low.endsWith(".js") || low.endsWith(".mjs")) return "text/javascript; charset=utf-8";
        if (low.endsWith(".css")) return "text/css; charset=utf-8";
        if (low.endsWith(".svg")) return "image/svg+xml";
        if (low.endsWith(".png")) return "image/png";
        if (low.endsWith(".jpg") || low.endsWith(".jpeg")) return "image/jpeg";
        if (low.endsWith(".webp")) return "image/webp";
        if (low.endsWith(".ico")) return "image/x-icon";
        if (low.endsWith(".json") || low.endsWith(".webmanifest")) return "application/json; charset=utf-8";
        if (low.endsWith(".woff2")) return "font/woff2";
        if (low.endsWith(".woff")) return "font/woff";
        if (low.endsWith(".mp3")) return "audio/mpeg";
        if (low.endsWith(".m4a")) return "audio/mp4";
        return "application/octet-stream";
    }

    private static void sendJson(OutputStream out, int code, Object body) throws IOException {
        send(out, code, "application/json; charset=utf-8", body.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void sendText(OutputStream out, int code, String text) throws IOException {
        send(out, code, "text/plain; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(OutputStream out, int code, String type, byte[] body) throws IOException {
        String h = "HTTP/1.1 " + code + " " + reason(code) + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
            + "\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.US_ASCII));
        if (code != 204 && body.length > 0) out.write(body);
        out.flush();
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 204: return "No Content";
            case 206: return "Partial Content";
            case 400: return "Bad Request";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 414: return "URI Too Long";
            case 422: return "Unprocessable Entity";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            case 504: return "Gateway Timeout";
            default: return "Error";
        }
    }

    private static byte[] readBody(InputStream in, Map<String, String> headers) throws IOException {
        String te = headers.get("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) return new byte[0];
        long clen = 0;
        String cl = headers.get("content-length");
        if (cl != null) {
            try {
                clen = Long.parseLong(cl.trim());
            } catch (NumberFormatException e) {
                clen = 0;
            }
        }
        if (clen <= 0) return new byte[0];
        if (clen <= MAX_BODY) {
            byte[] body = new byte[(int) clen];
            int off = 0;
            while (off < body.length) {
                int n = in.read(body, off, body.length - off);
                if (n < 0) break;
                off += n;
            }
            return off < body.length ? Arrays.copyOf(body, off) : body;
        }
        byte[] skip = new byte[16384];
        long left = Math.min(clen, MAX_DRAIN);
        while (left > 0) {
            int n = in.read(skip, 0, (int) Math.min(left, skip.length));
            if (n < 0) break;
            left -= n;
        }
        return new byte[0];
    }

    private static boolean isAbsoluteTarget(String target) {
        String low = target.toLowerCase(Locale.ROOT);
        return low.startsWith("http://") || low.startsWith("https://");
    }

    private static String originPath(String target) {
        int scheme = target.indexOf("://");
        int slash = target.indexOf('/', scheme + 3);
        return slash >= 0 ? target.substring(slash) : "/";
    }

    private static String header(Map<String, String> headers, String name) {
        return headers.get(name.toLowerCase(Locale.ROOT));
    }

    private static Map<String, String> parseQuery(String s) {
        Map<String, String> m = new HashMap<>();
        if (s == null || s.isEmpty()) return m;
        for (String pair : s.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            m.put(decode(k), decode(v));
        }
        return m;
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String decodePath(String s) {
        if (s == null) return "";
        if (s.indexOf('%') < 0 && s.indexOf('+') < 0) return s;
        return decode(s.replace("+", "%2B"));
    }

    private static double num(String s) {
        if (s == null) return 0;
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c == '\r') continue;
            if (bo.size() >= MAX_LINE) throw new BadRequest();
            bo.write(c);
        }
        if (c < 0 && bo.size() == 0) return null;
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    private static boolean started(OutputStream out) {
        return out instanceof ResponseOut && ((ResponseOut) out).started;
    }

    private static void flushQuietly(OutputStream out) {
        try {
            out.flush();
        } catch (IOException ignored) {}
    }

    private static void logError(String msg, Throwable t) {
        try {
            android.util.Log.e(TAG, msg, t);
        } catch (Throwable ignored) {
            System.err.println(TAG + " E " + msg + (t == null ? "" : ": " + t));
        }
    }

    private static void logWarn(String msg, Throwable t) {
        try {
            android.util.Log.w(TAG, msg, t);
        } catch (Throwable ignored) {
            System.err.println(TAG + " W " + msg + (t == null ? "" : ": " + t));
        }
    }

    private static void logDebug(String msg, Throwable t) {
        try {
            android.util.Log.d(TAG, msg, t);
        } catch (Throwable ignored) {}
    }

    private static final class BadRequest extends IOException {
        BadRequest() {
            super("Bad Request");
        }
    }

    private static final class ResponseOut extends OutputStream {
        private final OutputStream out;
        volatile boolean started;

        ResponseOut(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            started = true;
            out.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (len > 0) started = true;
            out.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        @Override
        public void close() throws IOException {
            out.close();
        }
    }
}
