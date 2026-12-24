package io.github.veki34715create.stillwave;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Lyrics {
    private static final String AMLL = "https://raw.githubusercontent.com/amll-dev/amll-ttml-db/main/";
    private static final Pattern LINE = Pattern.compile("\\[(\\d+):([\\d.]+)\\](.*)");
    private static final Pattern YRC_LINE = Pattern.compile("^\\[(\\d+),(\\d+)]");
    private static final Pattern YRC_WORD = Pattern.compile("\\((\\d+),(\\d+),\\d+\\)([^()]*)");
    private static final Pattern FILE = Pattern.compile("[\\w-]+\\.ttml");

    private static final Map<String, Object> MEMO = new LinkedHashMap<String, Object>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Object> eldest) {
            return size() > 256;
        }
    };
    private static Map<String, String> songbook;
    private static long songbookAt;

    private Lyrics() {}

    static String encode(String v) {
        try {
            return URLEncoder.encode(v, "UTF-8");
        } catch (Exception e) {
            return v;
        }
    }

    static String qs(Object... kv) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (i > 0) sb.append('&');
            sb.append(kv[i]).append('=').append(encode(String.valueOf(kv[i + 1])));
        }
        return sb.toString();
    }

    static synchronized Object memoGet(String key) {
        return MEMO.get(key);
    }

    static synchronized void memoPut(String key, Object value) {
        MEMO.put(key, value);
    }

    static JSONObject getJson(String url) throws IOException {
        String res = Net.get(url, 7000, 2_000_000);
        try {
            return new JSONObject(res);
        } catch (Exception e) {
            throw new IOException("Bad JSON", e);
        }
    }

    static String normalize(String value) {
        if (value == null) return "";
        String low = value.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < low.length(); i++) {
            char c = low.charAt(i);
            if (Character.isLetterOrDigit(c)) sb.append(c);
        }
        return sb.toString();
    }

    static boolean matches(String song, List<String> artists, long ms, String title, String name, int duration) {
        if (song == null || title == null || name == null) return false;
        if (Math.abs(ms / 1000.0 - duration) >= 4) return false;
        if (!normalize(song).equals(normalize(title))) return false;
        String n = normalize(name);
        for (String a : artists) if (normalize(a).equals(n)) return true;
        return false;
    }

    static String firstString(JSONObject o, String key) {
        if (o == null) return "";
        Object v = o.opt(key);
        if (v == null || v == JSONObject.NULL) return "";
        return String.valueOf(v);
    }

    static JSONArray lyrics(String title, String name, double duration) throws IOException, org.json.JSONException {
        String key = "lrclib:" + title + "|" + name + "|" + duration;
        Object hit = memoGet(key);
        if (hit != null) return (JSONArray) hit;
        String url = "https://lrclib.net/api/search?" + qs("track_name", title, "artist_name", name);
        JSONArray results;
        try {
            results = new JSONArray(Net.get(url, 17000, 4_000_000));
        } catch (Exception e) {
            throw new IOException("lrclib unavailable", e);
        }
        JSONObject best = null;
        double bestDiff = Double.MAX_VALUE;
        for (int i = 0; i < results.length(); i++) {
            JSONObject x = results.optJSONObject(i);
            if (x == null) continue;
            double d = x.optDouble("duration", Double.NaN);
            String synced = x.optString("syncedLyrics", "");
            if (Double.isNaN(d) || synced.isEmpty()) continue;
            double diff = Math.abs(d - duration);
            if (diff < 5 && diff < bestDiff) {
                bestDiff = diff;
                best = x;
            }
        }
        JSONArray out = new JSONArray();
        if (best != null) {
            String raw = best.optString("syncedLyrics", "");
            Matcher m = LINE.matcher(raw);
            while (m.find()) {
                double at = Math.round((Integer.parseInt(m.group(1)) * 60 + Double.parseDouble(m.group(2))) * 1000.0) / 1000.0;
                JSONObject line = new JSONObject();
                line.put("at", at);
                line.put("text", m.group(3).trim());
                out.put(line);
            }
        }
        memoPut(key, out);
        return out;
    }

    static JSONObject better(String source, String title, String name, int duration, String album) throws IOException, org.json.JSONException {
        JSONObject r = getJson("https://api.betterlyrics.org/" + source + "/getLyrics?" + qs("s", title, "a", name, "d", duration, "al", album));
        return new JSONObject().put("text", r.opt("lyrics") == null ? JSONObject.NULL : r.opt("lyrics"));
    }

    static JSONObject kugou(String title, String name, int duration, String album) {
        String host = "https://lyrics.kugou.com/";
        try {
            JSONObject data = getJson(host + "search?" + qs("ver", 1, "man", "yes", "client", "pc", "keyword", name + " - " + title, "duration", (long) duration * 1000));
            JSONArray cands = data.optJSONArray("candidates");
            if (cands != null) for (int i = 0; i < cands.length(); i++) {
                JSONObject t = cands.optJSONObject(i);
                if (t == null) continue;
                String singer = t.optString("singer", "");
                String[] parts = singer.split("、| & |,");
                List<String> list = new ArrayList<>();
                for (String p : parts) list.add(p.trim());
                if (!matches(t.optString("song", ""), list, t.optLong("duration", 0), title, name, duration)) continue;
                JSONObject dl = getJson(host + "download?" + qs("ver", 1, "client", "pc", "id", t.optString("id", ""), "accesskey", t.optString("accesskey", ""), "fmt", "lrc", "charset", "utf8"));
                String content = dl.optString("content", "");
                if (!content.isEmpty()) {
                    String text = new String(Base64.getDecoder().decode(content), StandardCharsets.UTF_8);
                    if (text.startsWith("\uFEFF")) text = text.substring(1);
                    return new JSONObject().put("text", text);
                }
            }
        } catch (Exception ignored) {}
        try {
            return better("kugou", title, name, duration, album);
        } catch (Exception e) {
            return null;
        }
    }

    static JSONArray yrc(String text) throws Exception {
        JSONArray rows = new JSONArray();
        if (text == null) return rows;
        for (String line : text.split("\n")) {
            line = line.replace("\r", "");
            Matcher m = YRC_LINE.matcher(line);
            if (!m.find()) continue;
            long start = Long.parseLong(m.group(1));
            long span = Long.parseLong(m.group(2));
            JSONArray words = new JSONArray();
            Matcher w = YRC_WORD.matcher(line);
            StringBuilder joined = new StringBuilder();
            while (w.find()) {
                String word = w.group(3).trim();
                if (word.isEmpty()) continue;
                long at = Long.parseLong(w.group(1));
                long len = Long.parseLong(w.group(2));
                words.put(new JSONObject().put("at", at / 1000.0).put("end", (at + len) / 1000.0).put("text", word));
                if (joined.length() > 0) joined.append(' ');
                joined.append(word);
            }
            if (words.length() > 0) {
                rows.put(new JSONObject().put("at", start / 1000.0).put("end", (start + span) / 1000.0)
                    .put("text", joined.toString()).put("words", words));
            }
        }
        return rows;
    }

    static JSONObject netease(String title, String name, int duration) {
        String host = "https://music.163.com/api/";
        try {
            JSONObject results = getJson(host + "search/get?" + qs("s", name + " " + title, "type", 1, "limit", 8));
            JSONArray songs = results.optJSONObject("result") == null ? null : results.optJSONObject("result").optJSONArray("songs");
            if (songs != null) for (int i = 0; i < songs.length(); i++) {
                JSONObject t = songs.optJSONObject(i);
                if (t == null) continue;
                JSONArray aa = t.optJSONArray("artists");
                List<String> names = new ArrayList<>();
                if (aa != null) for (int j = 0; j < aa.length(); j++) names.add(aa.optJSONObject(j).optString("name", ""));
                if (!matches(t.optString("name", ""), names, t.optLong("duration", 0), title, name, duration)) continue;
                JSONObject data = getJson(host + "song/lyric?" + qs("id", t.optString("id", ""), "lv", -1, "kv", -1, "tv", -1, "yv", -1));
                JSONObject yrcObj = data.optJSONObject("yrc");
                JSONArray rows = yrc(yrcObj == null ? "" : yrcObj.optString("lyric", ""));
                int multi = 0;
                for (int j = 0; j < rows.length(); j++) if (rows.optJSONObject(j).optJSONArray("words").length() > 1) multi++;
                if (multi >= 3) return new JSONObject().put("lines", rows);
                JSONObject lrcObj = data.optJSONObject("lrc");
                Object text = lrcObj == null ? null : lrcObj.opt("lyric");
                return new JSONObject().put("text", text == null || text == JSONObject.NULL ? JSONObject.NULL : text);
            }
        } catch (Exception ignored) {}
        return null;
    }

    static JSONObject lookup(String provider, String video, String title, String name, int duration, String album) {
        if (provider == null) return null;
        if (provider.equals("ttml") || provider.equals("qq")) {
            try {
                return better(provider, title, name, duration, album);
            } catch (Exception e) {
                return null;
            }
        }
        if (provider.equals("kugou")) return kugou(title, name, duration, album);
        if (provider.equals("netease")) return netease(title, name, duration);
        if (provider.equals("ovh")) {
            try {
                JSONObject data = getJson("https://api.lyrics.ovh/v1/" + encode(name) + "/" + encode(title));
                Object lyr = data.opt("lyrics");
                return new JSONObject().put("text", lyr == null ? JSONObject.NULL : lyr).put("plain", true);
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    static synchronized Map<String, String> songbook() {
        if (songbook != null && System.currentTimeMillis() - songbookAt < 86400_000L) return songbook;
        Map<String, String> index = new HashMap<>();
        try {
            String body = Net.get(AMLL + "metadata/raw-lyrics-index.jsonl", 10000, 40_000_000);
            for (String row : body.split("\n")) {
                if (row.trim().isEmpty()) continue;
                try {
                    JSONObject item = new JSONObject(row);
                    JSONObject meta = item.optJSONObject("metadata");
                    String filename = item.optString("rawLyricFile", "");
                    if (meta == null || !FILE.matcher(filename).matches()) continue;
                    JSONArray titles = meta.optJSONArray("musicName");
                    JSONArray artists = meta.optJSONArray("artists");
                    if (titles == null || artists == null) continue;
                    for (int i = 0; i < titles.length(); i++) {
                        for (int j = 0; j < artists.length(); j++) {
                            index.put(normalize(titles.optString(i)) + ":" + normalize(artists.optString(j)), filename);
                        }
                    }
                } catch (Exception ignored) {}
            }
            songbook = index;
            songbookAt = System.currentTimeMillis();
        } catch (Exception e) {
            if (songbook == null) songbook = index;
        }
        return songbook;
    }

    static String score(String title, String artist) {
        String filename = songbook().get(normalize(title) + ":" + normalize(artist));
        if (filename == null) return null;
        try {
            String body = Net.get(AMLL + "raw-lyrics/" + filename, 8000, 512_000);
            return body;
        } catch (Exception e) {
            return null;
        }
    }
}
