package io.github.veki34715create.stillwave;

import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import com.yausername.youtubedl_android.YoutubeDLResponse;

import org.json.JSONObject;

import java.io.IOException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

final class YtDlpResolver implements Audio.Resolver {
    @Override
    public Audio.Resolved resolve(String videoId) throws Exception {
        if (!App.waitReady(60000)) throw new IOException("yt-dlp not ready" + (App.initError() == null ? "" : ": " + App.initError()));
        YoutubeDLRequest req = new YoutubeDLRequest("https://music.youtube.com/watch?v=" + videoId);
        req.addOption("-f", "ba[ext=m4a][protocol^=http]/ba[protocol^=http]/ba[ext=m4a]/ba/b");
        req.addOption("--no-playlist");
        req.addOption("--no-warnings");
        req.addOption("--no-progress");
        req.addOption("--quiet");
        req.addOption("-J");
        YoutubeDLResponse resp = YoutubeDL.getInstance().execute(req, null, true);
        String out = resp.getOut();
        if (out == null) throw new IOException("No output");
        int brace = out.indexOf('{');
        if (brace < 0) throw new IOException("Unexpected yt-dlp output");
        JSONObject info = new JSONObject(out.substring(brace));
        JSONObject fmt = info;
        if (info.optString("url", "").isEmpty()) {
            fmt = null;
            org.json.JSONArray rd = info.optJSONArray("requested_downloads");
            if (rd != null && rd.length() > 0) fmt = rd.optJSONObject(0);
            if (fmt == null || fmt.optString("url", "").isEmpty()) {
                org.json.JSONArray rf = info.optJSONArray("requested_formats");
                if (rf != null && rf.length() > 0) fmt = rf.optJSONObject(0);
            }
        }
        if (fmt == null || fmt.optString("url", "").isEmpty()) throw new IOException("No stream URL");
        Audio.Resolved r = new Audio.Resolved();
        r.url = fmt.optString("url");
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
        long size = fmt.optLong("filesize", 0);
        if (size <= 0) size = fmt.optLong("filesize_approx", 0);
        if (size <= 0) size = info.optLong("filesize", 0);
        if (size <= 0) size = info.optLong("filesize_approx", 0);
        r.size = size;
        return r;
    }
}
