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
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class LocalServer {
    interface Assets {
        byte[] read(String path) throws IOException;
    }

    private final ServerSocket socket;
    private final Assets assets;
    private final Audio audio;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "http");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;

    LocalServer(Assets assets, Audio audio) throws IOException {
        this.assets = assets;
        this.audio = audio;
        socket = new ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"));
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
                s.setTcpNoDelay(true);
                pool.execute(() -> handle(s));
            } catch (IOException e) {
                if (!running) break;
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
        try (Socket sock = s) {
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = new BufferedOutputStream(sock.getOutputStream(), 16384);
            String line = readLine(in);
            if (line == null || line.isEmpty()) return;
            String[] parts = line.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.ROOT);
            String target = parts[1];
            Map<String, String> headers = new HashMap<>();
            String hl;
            while ((hl = readLine(in)) != null && !hl.isEmpty()) {
                int c = hl.indexOf(':');
                if (c > 0) headers.put(hl.substring(0, c).trim().toLowerCase(Locale.ROOT), hl.substring(c + 1).trim());
            }
            int clen = 0;
            try {
                clen = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            } catch (NumberFormatException ignored) {}
            byte[] body = new byte[0];
            if (clen > 0 && clen <= 65536) {
                body = new byte[clen];
                int off = 0;
                while (off < clen) {
                    int n = in.read(body, off, clen - off);
                    if (n < 0) break;
                    off += n;
                }
                if (off < clen) body = java.util.Arrays.copyOf(body, off);
            } else if (clen > 65536) {
                byte[] skip = new byte[16384];
                int left = clen;
                while (left > 0) {
                    int n = in.read(skip, 0, Math.min(left, skip.length));
                    if (n < 0) break;
                    left -= n;
                }
            }
            int q = target.indexOf('?');
            String path = q >= 0 ? target.substring(0, q) : target;
            Map<String, String> query = parseQuery(q >= 0 ? target.substring(q + 1) : "");
            if (path.startsWith("/api/")) {
                try {
                    api(method, path.substring(5), query, headers, body, out);
                } catch (Throwable e) {
                    String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    sendJson(out, 502, new JSONObject().put("detail", msg));
                }
                return;
            }
            staticFile(method, path, out);
        } catch (Throwable ignored) {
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
                String id = decode(rest.substring(slash + 1));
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
            sendJson(out, 200, YT.radio(decode(route.substring(6))));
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
                res = Lyrics.lookup(prov, decode(rest.substring(slash + 1)), q.getOrDefault("title", ""), q.getOrDefault("name", ""),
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
            String id = decode(route.substring(6));
            if (!Audio.valid(id)) {
                sendJson(out, 400, new JSONObject().put("detail", "Bad id"));
                return;
            }
            try {
                audio.serve(id, headers.get("range"), out, method.equals("HEAD"));
            } catch (IOException e) {
                out.flush();
            }
            return;
        }
        if (route.startsWith("warm/") || route.startsWith("next/")) {
            String id = decode(route.substring(route.indexOf('/') + 1));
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
            sendJson(out, 200, Imports.match(title, artist, req.optDouble("seconds", 0)));
            return;
        }
        if (route.equals("presence")) {
            sendJson(out, 200, new JSONObject().put("ok", true));
            return;
        }
        sendJson(out, 404, new JSONObject().put("detail", "Not Found"));
    }

    private void staticFile(String method, String path, OutputStream out) throws IOException {
        String rel = path.equals("/") ? "index.html" : decode(path.substring(1));
        if (rel.contains("..") || rel.startsWith("/")) {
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
            + "\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.US_ASCII));
        if (!method.equals("HEAD")) out.write(data);
        out.flush();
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
        String reason = code == 200 ? "OK" : code == 204 ? "No Content" : code == 400 ? "Bad Request" : code == 404 ? "Not Found" : code == 422 ? "Unprocessable Entity" : code == 502 ? "Bad Gateway" : "Error";
        String h = "HTTP/1.1 " + code + " " + reason + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
            + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.US_ASCII));
        if (code != 204 && body.length > 0) out.write(body);
        out.flush();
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
            if (bo.size() > 16384) return null;
            bo.write(c);
        }
        if (c < 0 && bo.size() == 0) return null;
        String s = bo.toString("UTF-8");
        if (s.endsWith("\r")) s = s.substring(0, s.length() - 1);
        return s;
    }
}
