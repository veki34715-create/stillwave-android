package io.github.veki34715create.stillwave;

import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import com.yausername.youtubedl_android.YoutubeDLResponse;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

final class YtDlpResolver implements Audio.Resolver {
    private static final long READY_TIMEOUT_MS = 60000;
    private static final long CACHE_TTL_MS = 15L * 60 * 1000;
    private static final long CACHE_GRACE_MS = 120000;
    private static final String FORMAT_PRIMARY = "ba[ext=m4a][protocol^=http]/ba[protocol^=http]/ba[ext=m4a]/ba/b";
    private static final String FORMAT_FALLBACK = "ba[ext=m4a][protocol^=http]/ba[protocol^=http][acodec^=mp4a]/ba[protocol^=http]/ba[ext=m4a]/ba/b";
    private static final String PLAYER_URL = "https://music.youtube.com/youtubei/v1/player";
    private static final String VR_UA = "com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip";
    private static final String PRODUCER_UA = "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)";
    private static final String VISIONOS_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15";
    // clientName, clientVersion, userAgent, osName, osVersion, deviceMake, deviceModel
    private static final String[][] FAST_CLIENTS = {
        {"IOS_PRODUCER", "0.147.945", PRODUCER_UA, "iPhone", "18.3.2.22D82", "Apple", "iPhone16,2"},
        {"VISIONOS", "1.02", VISIONOS_UA, "visionOS", "26.5.23O471", "Apple", "RealityDevice17,1"},
        {"ANDROID_VR", "1.62.27", VR_UA, "Android", "12", "Oculus", "Quest 3"},
    };

    private static final class CacheEntry {
        final Audio.Resolved value;
        final long expiresAt;

        CacheEntry(Audio.Resolved value, long expiresAt) {
            this.value = value;
            this.expiresAt = expiresAt;
        }
    }

    private static final Map<String, CacheEntry> CACHE = new LinkedHashMap<String, CacheEntry>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> eldest) {
            return size() > 32;
        }
    };

    @Override
    public Audio.Resolved resolve(String videoId) throws Exception {
        Audio.Resolved hit = cached(videoId);
        if (hit != null) return hit;
        String fastError = null;
        for (String[] client : FAST_CLIENTS) {
            try {
                Audio.Resolved r = tryFast(videoId, client);
                if (r != null) {
                    cache(videoId, r);
                    return r;
                }
            } catch (Exception e) {
                fastError = e.getMessage() == null ? e.toString() : e.getMessage();
            }
        }
        if (!App.waitReady(READY_TIMEOUT_MS)) {
            throw new IOException("yt-dlp not ready" + (App.initError() == null ? "" : ": " + App.initError())
                    + (fastError == null ? "" : "; fast: " + fastError));
        }
        String lastError = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Audio.Resolved resolved = tryResolve(videoId, attempt == 0);
                if (resolved != null && resolved.url != null && !resolved.url.isEmpty()) {
                    if (verify(resolved.url, resolved.headers, resolved.size)) {
                        cache(videoId, resolved);
                        return resolved;
                    }
                    lastError = "stream rejected";
                } else {
                    lastError = "no stream URL";
                }
            } catch (Exception e) {
                lastError = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            if (attempt == 0) App.waitUpdate(12000);
        }
        throw new IOException("yt-dlp failed: " + lastError + (fastError == null ? "" : "; fast: " + fastError));
    }

    private Audio.Resolved tryFast(String videoId, String[] spec) throws Exception {
        String clientName = spec[0];
        String ua = spec[2];
        JSONObject client = new JSONObject();
        client.put("clientName", clientName);
        client.put("clientVersion", spec[1]);
        client.put("hl", "en");
        client.put("gl", "US");
        client.put("userAgent", ua);
        client.put("osName", spec[3]);
        client.put("osVersion", spec[4]);
        client.put("deviceMake", spec[5]);
        client.put("deviceModel", spec[6]);
        if ("ANDROID_VR".equals(clientName)) client.put("androidSdkVersion", 32);
        JSONObject ctx = new JSONObject();
        ctx.put("client", client);
        JSONObject body = new JSONObject();
        body.put("context", ctx);
        body.put("videoId", videoId);
        body.put("contentCheckOk", true);
        body.put("racyCheckOk", true);

        Map<String, String> headers = new HashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("User-Agent", ua);
        headers.put("Origin", "https://music.youtube.com");
        headers.put("Referer", "https://music.youtube.com/");
        String text = Net.request("POST", PLAYER_URL, body.toString(), 12000, 2_000_000, "application/json", headers);
        JSONObject res = new JSONObject(text);
        JSONObject ps = res.optJSONObject("playabilityStatus");
        String status = ps == null ? "" : ps.optString("status", "");
        if (!"OK".equals(status)) {
            throw new IOException(clientName + " status " + status + " " + (ps == null ? "" : ps.optString("reason", "")));
        }
        JSONObject st = res.optJSONObject("streamingData");
        JSONArray formats = st == null ? null : st.optJSONArray("adaptiveFormats");
        if (formats == null) throw new IOException(clientName + " no formats");
        JSONObject bestM4a = null;
        JSONObject bestOther = null;
        for (int i = 0; i < formats.length(); i++) {
            JSONObject f = formats.optJSONObject(i);
            if (f == null) continue;
            String url = f.optString("url", "");
            if (url.isEmpty() || f.has("signatureCipher") || f.has("cipher")) continue;
            String mime = f.optString("mimeType", "");
            if (mime.startsWith("audio/mp4")) {
                if (bestM4a == null || f.optLong("bitrate", 0) > bestM4a.optLong("bitrate", 0)) bestM4a = f;
            } else if (mime.startsWith("audio/webm")) {
                if (bestOther == null || f.optLong("bitrate", 0) > bestOther.optLong("bitrate", 0)) bestOther = f;
            }
        }
        JSONObject chosen = bestM4a != null ? bestM4a : bestOther;
        if (chosen == null) throw new IOException(clientName + " no direct audio");
        String url = chosen.optString("url");
        if (url.indexOf("&n=") >= 0 || url.indexOf("?n=") >= 0) throw new IOException(clientName + " throttled url");
        Audio.Resolved r = new Audio.Resolved();
        r.url = url;
        r.ext = bestM4a != null ? "m4a" : "webm";
        r.size = chosen.optLong("contentLength", 0);
        r.headers = new HashMap<>();
        r.headers.put("User-Agent", ua);
        if (!verify(r.url, r.headers, r.size)) throw new IOException(clientName + " stream rejected");
        return r;
    }

    static boolean verify(String url, Map<String, String> headers, long size) {
        int head = rangeCode(url, headers, "bytes=0-1");
        if (head != 200 && head != 206) return false;
        if (size > 2_000_000) {
            long off = size / 2;
            int mid = rangeCode(url, headers, "bytes=" + off + "-" + (off + 1));
            if (mid != 200 && mid != 206 && mid != 416) return false;
        }
        return true;
    }

    private static int rangeCode(String url, Map<String, String> headers, String range) {
        if (url == null || url.isEmpty()) return -1;
        HttpURLConnection c = null;
        try {
            Map<String, String> h = new HashMap<>();
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    String k = e.getKey();
                    if (k == null || e.getValue() == null) continue;
                    if (k.equalsIgnoreCase("Range") || k.equalsIgnoreCase("Accept-Encoding")
                        || k.equalsIgnoreCase("Connection")) continue;
                    h.put(k, e.getValue());
                }
            }
            h.put("Range", range);
            c = Net.open("GET", url, h, 8000);
            return c.getResponseCode();
        } catch (IOException e) {
            return -1;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    @Override
    public void invalidate(String videoId) {
        if (videoId == null) return;
        synchronized (CACHE) {
            CACHE.remove(videoId);
        }
    }

    private static Audio.Resolved cached(String id) {
        synchronized (CACHE) {
            CacheEntry e = CACHE.get(id);
            if (e == null) return null;
            if (System.currentTimeMillis() >= e.expiresAt) {
                CACHE.remove(id);
                return null;
            }
            return copy(e.value);
        }
    }

    private static void cache(String id, Audio.Resolved r) {
        long exp = System.currentTimeMillis() + CACHE_TTL_MS;
        try {
            String url = r.url;
            int i = url.indexOf("expire=");
            if (i >= 0) {
                int j = i + 7;
                int k = j;
                while (k < url.length() && Character.isDigit(url.charAt(k))) k++;
                if (k > j) {
                    long limit = Long.parseLong(url.substring(j, k)) * 1000L - CACHE_GRACE_MS;
                    if (limit < exp) exp = limit;
                }
            }
        } catch (Exception ignored) {
        }
        if (exp <= System.currentTimeMillis()) return;
        synchronized (CACHE) {
            CACHE.put(id, new CacheEntry(copy(r), exp));
        }
    }

    private static Audio.Resolved copy(Audio.Resolved src) {
        Audio.Resolved r = new Audio.Resolved();
        r.url = src.url;
        r.size = src.size;
        r.ext = src.ext;
        r.headers = src.headers == null ? null : new HashMap<>(src.headers);
        return r;
    }

    private Audio.Resolved tryResolve(String videoId, boolean first) throws Exception {
        YoutubeDLRequest req = new YoutubeDLRequest("https://music.youtube.com/watch?v=" + videoId);
        req.addOption("-f", first ? FORMAT_PRIMARY : FORMAT_FALLBACK);
        req.addOption("--no-playlist");
        req.addOption("--no-warnings");
        req.addOption("--no-progress");
        req.addOption("--quiet");
        req.addOption("--socket-timeout", "15");
        req.addOption("--retries", "2");
        req.addOption("--extractor-retries", "1");
        req.addOption("--extractor-args", "youtube:skip=hls,dash,translated_subs");
        req.addOption("-J");
        // The library appends --js-runtimes quickjs:<libqjs.so>, --ffmpeg-location and --no-cache-dir itself.
        YoutubeDLResponse resp = YoutubeDL.getInstance().execute(req, null, true);
        String out = resp.getOut();
        String err = resp.getErr();
        JSONObject info = parseInfo(out, resp);
        JSONObject rdFirst = firstItem(info.optJSONArray("requested_downloads"));
        JSONObject rfBest = bestRequestedFormat(info.optJSONArray("requested_formats"));
        JSONObject fmt = pickFormat(info, rdFirst, rfBest);
        if (fmt == null || fmt.optString("url", "").isEmpty()) {
            throw new IOException("No stream URL (exit=" + resp.getExitCode() + ", err=" + snippet(err));
        }
        Audio.Resolved r = new Audio.Resolved();
        r.url = fmt.optString("url");
        String ext = fmt.optString("ext", "");
        if (ext.isEmpty()) ext = info.optString("ext", "");
        r.ext = ext;
        r.headers = new HashMap<>();
        JSONObject headers = fmt.optJSONObject("http_headers");
        if (headers == null) headers = info.optJSONObject("http_headers");
        if (headers != null) {
            Iterator<String> keys = headers.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                Object v = headers.opt(k);
                if (v instanceof String) r.headers.put(k, (String) v);
            }
        }
        long size = exactSize(fmt);
        if (size <= 0) size = exactSize(info);
        if (size <= 0) size = exactSize(rdFirst);
        if (size <= 0) size = exactSize(rfBest);
        if (size <= 0) size = approxSize(fmt);
        if (size <= 0) size = approxSize(info);
        if (size <= 0) size = approxSize(rdFirst);
        if (size <= 0) size = approxSize(rfBest);
        r.size = size;
        return r;
    }

    private static JSONObject parseInfo(String out, YoutubeDLResponse resp) throws IOException {
        if (out == null || out.isEmpty()) {
            throw new IOException("No output (exit=" + resp.getExitCode() + ", err=" + snippet(resp.getErr()));
        }
        String[] lines = out.split("\r?\n");
        for (String line : lines) {
            String t = line.trim();
            if (t.startsWith("{")) {
                try {
                    return new JSONObject(t);
                } catch (JSONException ignored) {
                }
            }
        }
        int from = 0;
        while (true) {
            int brace = out.indexOf('{', from);
            if (brace < 0) break;
            try {
                return new JSONObject(out.substring(brace));
            } catch (JSONException ignored) {
                from = brace + 1;
            }
        }
        throw new IOException("Unexpected yt-dlp output (exit=" + resp.getExitCode() + ", err=" + snippet(resp.getErr())
                + ", out=" + snippet(out));
    }

    private static JSONObject pickFormat(JSONObject info, JSONObject rdFirst, JSONObject rfBest) {
        if (!info.optString("url", "").isEmpty()) return info;
        if (rdFirst != null && !rdFirst.optString("url", "").isEmpty()) return rdFirst;
        if (rfBest != null && !rfBest.optString("url", "").isEmpty()) return rfBest;
        String formatId = info.optString("format_id", "");
        JSONArray formats = info.optJSONArray("formats");
        if (formats != null && !formatId.isEmpty()) {
            for (int i = 0; i < formats.length(); i++) {
                JSONObject f = formats.optJSONObject(i);
                if (f != null && formatId.equals(f.optString("format_id", "")) && !f.optString("url", "").isEmpty()) {
                    return f;
                }
            }
        }
        return null;
    }

    private static JSONObject firstItem(JSONArray array) {
        if (array == null || array.length() == 0) return null;
        JSONObject o = array.optJSONObject(0);
        return o != null && !o.optString("url", "").isEmpty() ? o : null;
    }

    private static JSONObject bestRequestedFormat(JSONArray array) {
        if (array == null || array.length() == 0) return null;
        JSONObject first = null;
        for (int i = 0; i < array.length(); i++) {
            JSONObject f = array.optJSONObject(i);
            if (f == null || f.optString("url", "").isEmpty()) continue;
            if (first == null) first = f;
            if ("none".equals(f.optString("vcodec", ""))) return f;
        }
        return first;
    }

    private static long exactSize(JSONObject o) {
        return o == null ? 0 : o.optLong("filesize", 0);
    }

    private static long approxSize(JSONObject o) {
        return o == null ? 0 : o.optLong("filesize_approx", 0);
    }

    private static String snippet(String s) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= 500 ? t : t.substring(t.length() - 500);
    }
}
