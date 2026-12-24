package io.github.veki34715create.stillwave;

import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import com.yausername.youtubedl_android.YoutubeDLResponse;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.HashMap;
import java.util.Iterator;

final class YtDlpResolver implements Audio.Resolver {
    private static final long READY_TIMEOUT_MS = 60000;
    private static final String FORMAT_PRIMARY = "ba[ext=m4a][protocol^=http]/ba[protocol^=http]/ba[ext=m4a]/ba/b";
    private static final String FORMAT_FALLBACK = "ba[ext=m4a][protocol^=http]/ba[protocol^=http][acodec^=mp4a]/ba[protocol^=http]/ba[ext=m4a]/ba/b";

    @Override
    public Audio.Resolved resolve(String videoId) throws Exception {
        if (!App.waitReady(READY_TIMEOUT_MS)) {
            throw new IOException("yt-dlp not ready" + (App.initError() == null ? "" : ": " + App.initError()));
        }
        App.waitUpdate(10000);
        String lastError = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Audio.Resolved resolved = tryResolve(videoId, attempt == 0);
                if (resolved != null) return resolved;
                lastError = "no stream URL";
            } catch (Exception e) {
                lastError = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            if (attempt == 0) App.waitUpdate(12000);
        }
        throw new IOException("yt-dlp failed: " + lastError);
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
