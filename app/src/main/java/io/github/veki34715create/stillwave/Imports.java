package io.github.veki34715create.stillwave;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Imports {
    static final String IMPORT_ERROR = "Couldn\u2019t read this playlist. Use the full HTTPS link to a public Spotify, YouTube, Apple Music or SoundCloud playlist.";
    private static final String BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36";
    private static final int MAX_TRACKS = 500;

    private static final Pattern SPOTIFY = Pattern.compile("/(?:intl-[\\w-]+/)?(?:embed/)?playlist/([a-zA-Z0-9]{22})/?");
    private static final Pattern APPLE = Pattern.compile("/(?:[a-z]{2}/)?playlist/(?:[^/?#\\\\]+/)?pl\\.[\\w.-]+/?");
    private static final Pattern SOUNDCLOUD_SET = Pattern.compile("/[\\w-]+/sets/[\\w-]+/?");
    private static final Pattern SHORT = Pattern.compile("/[\\w-]+/?");
    private static final Pattern LIST_ID = Pattern.compile("[a-zA-Z0-9_-]{10,100}");
    private static final Pattern VIDEO_ID = Pattern.compile("[a-zA-Z0-9_-]{11}");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}_]+");

    private Imports() {}

    static JSONObject importUrl(String url) throws Exception {
        if (url == null || url.trim().isEmpty() || url.trim().length() > 2048) throw new IOException("Bad link");
        String[] res = parse(url.trim(), 0);
        JSONArray tracks = new JSONArray();
        JSONArray rows = new JSONArray(res[1]);
        if (rows.length() == 0) throw new IOException(IMPORT_ERROR);
        for (int i = 0; i < rows.length() && i < MAX_TRACKS; i++) tracks.put(rows.opt(i));
        return new JSONObject().put("name", res[0]).put("tracks", tracks);
    }

    private static String[] parse(String url, int depth) throws Exception {
        URI u = new URI(url);
        String host = u.getHost();
        String authority = u.getRawAuthority();
        if (!"https".equalsIgnoreCase(u.getScheme()) || host == null || authority == null
            || !authority.equalsIgnoreCase(host) || u.getPort() != -1 || depth > 3) {
            throw new IOException("Bad link");
        }
        host = host.toLowerCase(Locale.ROOT);
        String path = u.getPath() == null ? "" : u.getPath();
        if ((host.equals("spotify.link") || host.equals("spotify.app.link") || host.equals("on.soundcloud.com")
            || host.equals("apple.co")) && SHORT.matcher(path).matches()) {
            String loc = redirect(url);
            if (loc == null) throw new IOException("Bad link");
            return parse(u.resolve(loc).toString(), depth + 1);
        }
        if ((host.equals("youtube.com") || host.equals("www.youtube.com") || host.equals("music.youtube.com"))
            && path.equals("/playlist")) {
            String list = queryParam(u.getRawQuery(), "list");
            if (list == null || !LIST_ID.matcher(list).matches()) throw new IOException("Bad playlist id");
            return youTubePlaylist(list);
        }
        if (host.equals("open.spotify.com")) {
            Matcher m = SPOTIFY.matcher(path);
            if (m.matches()) return spotify(page("https://open.spotify.com/embed/playlist/" + m.group(1)));
        }
        if (host.equals("music.apple.com") && APPLE.matcher(path).matches()) {
            return apple(page("https://music.apple.com" + path));
        }
        if ((host.equals("soundcloud.com") || host.equals("www.soundcloud.com") || host.equals("m.soundcloud.com"))
            && SOUNDCLOUD_SET.matcher(path).matches()) {
            return soundcloud(page("https://soundcloud.com" + path.replaceAll("/+$", "")));
        }
        throw new IOException("Unsupported link");
    }

    private static String queryParam(String rawQuery, String key) {
        if (rawQuery == null) return null;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            if (k.equals(key)) return eq >= 0 ? pair.substring(eq + 1) : "";
        }
        return null;
    }

    private static Map<String, String> browserHeaders() {
        Map<String, String> h = new HashMap<>();
        h.put("User-Agent", BROWSER_UA);
        h.put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
        h.put("Accept-Language", "en-US,en;q=0.9");
        return h;
    }

    private static String redirect(String url) throws IOException {
        HttpURLConnection c = Net.open("GET", url, browserHeaders(), 12000);
        try {
            c.setInstanceFollowRedirects(false);
            int code = c.getResponseCode();
            if (code < 300 || code >= 400) return null;
            return c.getHeaderField("Location");
        } finally {
            c.disconnect();
        }
    }

    private static String page(String url) throws IOException {
        String current = url;
        for (int hop = 0; hop < 4; hop++) {
            HttpURLConnection c = Net.open("GET", current, browserHeaders(), 15000);
            try {
                c.setInstanceFollowRedirects(false);
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null) throw new IOException("HTTP " + code);
                    current = new URI(current).resolve(loc).toString();
                    continue;
                }
                if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
                InputStream raw = c.getInputStream();
                try {
                    return new String(Net.readCapped(raw, 8_000_000), StandardCharsets.UTF_8);
                } finally {
                    raw.close();
                }
            } catch (java.net.URISyntaxException e) {
                throw new IOException(e);
            } finally {
                c.disconnect();
            }
        }
        throw new IOException("Too many redirects");
    }

    private static String script(String html, String attrPattern) throws IOException {
        Matcher m = Pattern.compile("<script[^>]+" + attrPattern + "[^>]*>(.*?)</script>", Pattern.DOTALL).matcher(html);
        if (!m.find()) return null;
        return m.group(1);
    }

    private static JSONObject source(String title, String artist, double seconds) throws JSONException {
        String t = title == null ? "" : title.trim();
        String a = artist == null ? "" : artist.trim();
        return new JSONObject()
            .put("title", t.length() > 250 ? t.substring(0, 250) : t)
            .put("artist", a.length() > 200 ? a.substring(0, 200) : a)
            .put("seconds", seconds > 0 ? seconds : 0);
    }

    private static String[] spotify(String html) throws Exception {
        String body = script(html, "id=\"__NEXT_DATA__\"");
        if (body == null) throw new IOException("No data");
        JSONObject entity = new JSONObject(body).getJSONObject("props").getJSONObject("pageProps")
            .getJSONObject("state").getJSONObject("data").getJSONObject("entity");
        JSONArray list = entity.optJSONArray("trackList");
        List<JSONObject> out = new ArrayList<>();
        if (list != null) {
            for (int i = 0; i < list.length() && out.size() < MAX_TRACKS; i++) {
                JSONObject x = list.optJSONObject(i);
                if (x == null || x.optString("title", "").isEmpty()) continue;
                out.add(source(x.optString("title"), x.optString("subtitle", ""), x.optDouble("duration", 0) / 1000.0));
            }
        }
        return new String[]{entity.optString("name", "Playlist"), new JSONArray(out).toString()};
    }

    private static String[] apple(String html) throws Exception {
        String body = script(html, "id=\"serialized-server-data\"");
        List<JSONObject> rows = new ArrayList<>();
        if (body != null) {
            if (body.trim().startsWith("[")) walkApple(new JSONArray(body), rows);
            else walkApple(new JSONObject(body), rows);
        }
        String schemaText = script(html, "type=\"application/ld\\+json\"");
        if (schemaText == null) throw new IOException("No data");
        JSONObject schema = new JSONObject(schemaText);
        if (rows.isEmpty()) {
            JSONArray tracks = schema.optJSONArray("track");
            if (tracks != null) {
                for (int i = 0; i < tracks.length() && rows.size() < MAX_TRACKS; i++) {
                    JSONObject t = tracks.optJSONObject(i);
                    if (t == null) continue;
                    JSONObject by = t.optJSONObject("byArtist");
                    rows.add(source(t.optString("name", ""), by == null ? "" : by.optString("name", ""), 0));
                }
            }
        }
        return new String[]{schema.optString("name", "Playlist"), new JSONArray(rows).toString()};
    }

    private static void walkApple(Object o, List<JSONObject> out) throws JSONException {
        if (out.size() >= MAX_TRACKS) return;
        if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            for (int i = 0; i < a.length() && out.size() < MAX_TRACKS; i++) walkApple(a.opt(i), out);
        } else if (o instanceof JSONObject) {
            JSONObject j = (JSONObject) o;
            if (j.optString("id", "").startsWith("track-lockup") && !j.optString("title", "").isEmpty()) {
                String artist = j.optString("artistName", "");
                if (artist.isEmpty()) {
                    JSONArray links = j.optJSONArray("subtitleLinks");
                    StringBuilder sb = new StringBuilder();
                    if (links != null) for (int i = 0; i < links.length(); i++) {
                        JSONObject l = links.optJSONObject(i);
                        if (l == null || l.optString("title", "").isEmpty()) continue;
                        if (sb.length() > 0) sb.append(", ");
                        sb.append(l.optString("title"));
                    }
                    artist = sb.toString();
                }
                double d = j.optDouble("duration", 0);
                out.add(source(j.optString("title"), artist, d > 10000 ? d / 1000.0 : d));
                return;
            }
            JSONArray names = j.names();
            if (names != null) for (int i = 0; i < names.length() && out.size() < MAX_TRACKS; i++) {
                walkApple(j.opt(names.optString(i)), out);
            }
        }
    }

    private static String[] soundcloud(String html) throws Exception {
        Matcher m = Pattern.compile("window\\.__sc_hydration\\s*=\\s*(\\[.*?\\]);", Pattern.DOTALL).matcher(html);
        if (!m.find()) throw new IOException("No data");
        JSONArray arr = new JSONArray(m.group(1));
        JSONObject data = null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item != null && "playlist".equals(item.optString("hydratable")) && item.optJSONObject("data") != null) {
                data = item.optJSONObject("data");
                break;
            }
        }
        if (data == null) throw new IOException("No playlist");
        JSONArray list = data.optJSONArray("tracks");
        List<JSONObject> out = new ArrayList<>();
        if (list != null) {
            for (int i = 0; i < list.length() && out.size() < MAX_TRACKS; i++) {
                JSONObject x = list.optJSONObject(i);
                if (x == null || x.optString("title", "").isEmpty()) continue;
                String artist = "";
                JSONObject pub = x.optJSONObject("publisher_metadata");
                if (pub != null) artist = pub.optString("artist", "");
                if (artist.isEmpty()) {
                    JSONObject user = x.optJSONObject("user");
                    if (user != null) artist = user.optString("username", "");
                }
                String title = x.optString("title");
                int dash = title.indexOf(" - ");
                if (dash >= 0) {
                    artist = title.substring(0, dash);
                    title = title.substring(dash + 3);
                }
                double dur = x.optDouble("full_duration", 0);
                if (dur <= 0) dur = x.optDouble("duration", 0);
                dur = dur / 1000.0;
                out.add(source(title, artist, dur > 30 ? dur : 0));
            }
        }
        return new String[]{data.optString("title", "Playlist"), new JSONArray(out).toString()};
    }

    private static String[] youTubePlaylist(String listId) throws Exception {
        JSONObject res = YT.api("browse", new JSONObject().put("browseId", "VL" + listId));
        JSONObject header = YT.find(res, "musicDetailHeaderRenderer");
        if (header == null) header = YT.find(res, "musicEditablePlaylistDetailHeaderRenderer");
        if (header == null) header = YT.find(res, "musicResponsiveHeaderRenderer");
        String name = YT.joined(YT.obj(header, "title"));
        if (name == null || name.isEmpty()) {
            JSONObject meta = res.optJSONObject("metadata");
            if (meta != null) name = YT.str(meta, "playlistMetadataRenderer", "title");
        }
        if (name == null || name.isEmpty()) name = "Playlist";
        JSONArray out = new JSONArray();
        JSONObject shelf = YT.find(res, "musicPlaylistShelfRenderer");
        String token = continuation(shelf);
        collectShelf(shelf == null ? null : shelf.optJSONArray("contents"), out);
        int pages = 0;
        while (!token.isEmpty() && out.length() < MAX_TRACKS && pages++ < 30) {
            JSONObject next = YT.api("browse", new JSONObject().put("continuation", token));
            JSONObject cont = YT.find(next, "musicPlaylistShelfContinuation");
            if (cont == null) break;
            collectShelf(cont.optJSONArray("contents"), out);
            String t = continuation(cont);
            if (t.equals(token)) break;
            token = t;
        }
        return new String[]{name, out.toString()};
    }

    private static String continuation(JSONObject holder) {
        JSONArray c = holder == null ? null : holder.optJSONArray("continuations");
        JSONObject first = YT.at(c, 0);
        if (first == null) return "";
        JSONObject d = first.optJSONObject("nextContinuationData");
        if (d == null) d = first.optJSONObject("nextRadioContinuationData");
        return d == null ? "" : d.optString("continuation", "");
    }

    private static void collectShelf(JSONArray items, JSONArray out) {
        if (items == null) return;
        for (int i = 0; i < items.length() && out.length() < MAX_TRACKS; i++) {
            JSONObject item = items.optJSONObject(i);
            JSONObject row = item == null ? null : item.optJSONObject("musicResponsiveListItemRenderer");
            if (row == null) continue;
            try {
                JSONObject song = YT.parseSong(row, null);
                if (song == null) continue;
                String id = song.optString("id", "");
                if (!VIDEO_ID.matcher(id).matches()) continue;
                JSONObject src = source(song.optString("name"), firstArtist(song), parseSeconds(song.optString("duration", "")));
                src.put("direct", song);
                out.put(src);
            } catch (JSONException ignored) {}
        }
    }

    private static String firstArtist(JSONObject song) {
        JSONArray artists = song.optJSONArray("artists");
        JSONObject a = YT.at(artists, 0);
        return a == null ? "" : a.optString("name", "");
    }

    private static double parseSeconds(String duration) {
        if (duration == null || duration.isEmpty()) return 0;
        double seconds = 0;
        for (String part : duration.split(":")) {
            String p = part.trim();
            if (!p.isEmpty() && p.chars().allMatch(Character::isDigit)) seconds = seconds * 60 + Integer.parseInt(p);
        }
        return seconds;
    }

    private static final class Ranked {
        final boolean exact;
        final JSONArray options;
        final double score;

        Ranked(boolean exact, JSONArray options, double score) {
            this.exact = exact;
            this.options = options;
            this.score = score;
        }
    }

    static JSONObject match(String title, String artist, double seconds) throws Exception {
        return match(title, artist, seconds, false);
    }

    static JSONObject match(String title, String artist, double seconds, boolean similar) throws Exception {
        String t = title == null ? "" : title.trim();
        String a = artist == null ? "" : artist.trim();
        String artistName = firstArtistPart(a);
        List<String> queries = new ArrayList<>();
        if (similar && !artistName.isEmpty()) {
            addQuery(queries, artistName);
        } else {
            addQuery(queries, (t + " " + a).trim());
            String clean = cleanTitle(t);
            if (!clean.isEmpty() && !norm(clean).equals(norm(t))) addQuery(queries, (clean + " " + a).trim());
            if (!a.isEmpty()) addQuery(queries, clean.isEmpty() ? t : clean);
            if (!artistName.isEmpty()) addQuery(queries, artistName);
        }
        JSONArray pool = new JSONArray();
        Set<String> seen = new HashSet<>();
        IOException failure = null;
        Ranked ranked = new Ranked(false, new JSONArray(), 0);
        for (int qi = 0; qi < queries.size(); qi++) {
            boolean lastResort = qi == queries.size() - 1 && !artistName.isEmpty();
            if (lastResort && pool.length() > 0) break;
            String query = queries.get(qi);
            if (query.length() > 150) query = query.substring(0, 150);
            try {
                JSONArray found = YT.searchSongsCached(query);
                for (int i = 0; i < found.length(); i++) {
                    JSONObject x = found.optJSONObject(i);
                    if (x == null) continue;
                    String id = x.optString("id", "");
                    String key = !id.isEmpty() ? id : norm(x.optString("name", "")) + "|" + norm(firstArtist(x));
                    if (seen.add(key)) pool.put(x);
                }
            } catch (IOException e) {
                failure = e;
            }
            if (pool.length() > 0) {
                ranked = rank(t, a, seconds, pool);
                if (ranked.exact) break;
                if (qi < queries.size() - 1 && ranked.score >= 0.8) break;
            }
        }
        if (pool.length() == 0 && failure != null) throw failure;
        return new JSONObject().put("exact", ranked.exact).put("options", ranked.options);
    }

    private static Ranked rank(String t, String a, double seconds, JSONArray tracks) throws JSONException {
        String nTitle = norm(t);
        String nClean = norm(cleanTitle(t));
        String nArtist = norm(firstArtistPart(a));
        int n = tracks.length();
        List<Integer> order = new ArrayList<>();
        double[] score = new double[n];
        boolean[] exact = new boolean[n];
        for (int i = 0; i < n; i++) {
            JSONObject x = tracks.optJSONObject(i);
            if (x == null) continue;
            String rawName = x.optString("name", "");
            String nName = norm(rawName);
            String nCleanName = norm(cleanTitle(rawName));
            double dur = parseSeconds(x.optString("duration", ""));
            double delta = (seconds > 0 && dur > 0) ? Math.abs(seconds - dur) : 0;
            boolean hasArtist = artistMatches(nArtist, x.optJSONArray("artists"), nName);
            exact[i] = !nArtist.isEmpty() && !nTitle.isEmpty() && nTitle.equals(nName) && hasArtist && delta <= 6;
            double sim = similarity(nTitle, nName);
            if (!nClean.isEmpty() && !nCleanName.isEmpty()) sim = Math.max(sim, similarity(nClean, nCleanName));
            score[i] = sim + (hasArtist ? 0.55 : 0) - Math.min(delta / 200.0, 0.3);
            order.add(i);
        }
        order.sort(new Comparator<Integer>() {
            @Override
            public int compare(Integer i1, Integer i2) {
                int e = Boolean.compare(exact[i2], exact[i1]);
                if (e != 0) return e;
                return Double.compare(score[i2], score[i1]);
            }
        });
        JSONArray options = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (int idx : order) {
            if (options.length() >= 6) break;
            JSONObject x = tracks.optJSONObject(idx);
            if (x == null) continue;
            StringBuilder key = new StringBuilder(norm(x.optString("name", "")));
            JSONArray artists = x.optJSONArray("artists");
            if (artists != null) for (int j = 0; j < artists.length(); j++) {
                JSONObject aj = artists.optJSONObject(j);
                key.append('|').append(norm(aj == null ? "" : aj.optString("name", "")));
            }
            if (seen.add(key.toString())) options.put(x);
        }
        boolean top = !order.isEmpty() && exact[order.get(0)];
        double best = order.isEmpty() ? 0 : score[order.get(0)];
        return new Ranked(top, options, best);
    }

    private static void addQuery(List<String> out, String q) {
        if (q == null) return;
        String clean = q.replaceAll("\\s+", " ").trim();
        if (clean.isEmpty()) return;
        String key = norm(clean);
        for (String existing : out) if (norm(existing).equals(key)) return;
        out.add(clean);
    }

    private static String firstArtistPart(String artist) {
        String a = artist == null ? "" : artist.trim();
        if (a.isEmpty()) return "";
        String[] parts = a.split(", | & | feat\\.? | ft\\.? | x ", 2);
        return parts.length > 0 ? parts[0].trim() : a;
    }

    private static boolean artistMatches(String nArtist, JSONArray artists, String nName) {
        if (nArtist.isEmpty()) return false;
        if (artists != null) for (int j = 0; j < artists.length(); j++) {
            JSONObject aj = artists.optJSONObject(j);
            if (aj == null) continue;
            String n = norm(aj.optString("name", ""));
            if (n.isEmpty()) continue;
            if (n.equals(nArtist) || n.contains(nArtist) || (n.length() >= 3 && nArtist.contains(n))) return true;
        }
        return nName.startsWith(nArtist + " ") || nName.contains(" " + nArtist + " ");
    }

    private static String cleanTitle(String s) {
        if (s == null) return "";
        String out = s.replaceAll("(?i)\\s*[\\[(][^\\])]*(?:feat\\.?|ft\\.?|with |remaster|live|radio edit|single version|album version|edit|mono|stereo|deluxe|bonus|explicit|clean|acoustic|demo|instrumental|extended|version)[^\\])]*[\\])]", " ");
        out = out.replaceAll("(?i)\\s+-\\s+(?:\\d{4}\\s+)?(?:remaster(?:ed)?|live|radio edit|single version|album version|edit|mono|stereo|deluxe|bonus|explicit|clean|acoustic|demo|instrumental|extended|version|feat\\.?.{0,60}|ft\\.?.{0,60})$", " ");
        out = out.replaceAll("(?i)\\s+(?:feat\\.|ft\\.)\\s+[^()\\[\\]]+$", " ");
        return out.replaceAll("\\s+", " ").trim();
    }

    private static String norm(String s) {
        if (s == null || s.isEmpty()) return "";
        String folded = Normalizer.normalize(s.toLowerCase(Locale.ROOT), Normalizer.Form.NFKD).replaceAll("\\p{M}+", "");
        Matcher m = WORD.matcher(folded);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(m.group());
        }
        return sb.toString();
    }

    private static double similarity(String a, String b) {
        int max = Math.max(a.length(), b.length());
        if (max == 0) return 1;
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = cur;
            cur = tmp;
        }
        return 1.0 - (double) prev[b.length()] / max;
    }
}
