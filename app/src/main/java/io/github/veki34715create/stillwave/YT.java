package io.github.veki34715create.stillwave;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.regex.Pattern;

final class YT {
    private static final String BASE = System.getProperty("stillwave.ytBase", "https://music.youtube.com/youtubei/v1/");
    private static final String CONTEXT = "{\"client\":{\"clientName\":\"WEB_REMIX\",\"clientVersion\":\"1.20261224.01.00\",\"hl\":\"en\"},\"user\":{}}";
    private static final String P_SONGS = "EgWKAQIIAWoMEA4QChADEAQQCRAF";
    private static final String P_ARTISTS = "EgWKAQIgAWoMEA4QChADEAQQCRAF";
    private static final String P_ALBUMS = "EgWKAQIYAWoMEA4QChADEAQQCRAF";
    static final ExecutorService POOL = Executors.newFixedThreadPool(32);
    private static final ExecutorService SEARCH_POOL = Executors.newCachedThreadPool();
    private static final ExecutorService HOME_POOL = Executors.newFixedThreadPool(16);
    private static final Pattern SIZE = Pattern.compile("=w\\d+-h\\d+");
    private static final Pattern DURATION = Pattern.compile("^\\d+:\\d+$");
    private static final Pattern YEAR = Pattern.compile("^\\d{4}$");

    static final String[] PICKS = {
        "Save Your Tears The Weeknd", "Birds of a Feather Billie Eilish", "Pink + White Frank Ocean",
        "Good Days SZA", "Nights Like This The Kid Laroi", "Espresso Sabrina Carpenter",
        "Die With A Smile Lady Gaga", "Ivy Frank Ocean", "Supercut Lorde", "Saturn SZA",
        "Midnight City M83", "As It Was Harry Styles",
    };
    static final String[] NAMES = {
        "SZA", "Sabrina Carpenter", "The Weeknd", "Kendrick Lamar", "Rihanna", "Billie Eilish",
        "Lana Del Rey", "Drake", "Ariana Grande", "Tyler The Creator", "Bruno Mars", "Olivia Rodrigo",
    };

    private static final Map<String, Object[]> MEMO = new LinkedHashMap<String, Object[]>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Object[]> eldest) {
            return size() > 64;
        }
    };

    private YT() {}

    private interface Fn {
        Object call() throws Exception;
    }

    private static final Map<String, Flight> FLIGHTS = new HashMap<>();

    private static final class Flight {
        final CountDownLatch done = new CountDownLatch(1);
        Object value;
        IOException error;

        void finish(Object v, IOException e) {
            value = v;
            error = e;
            done.countDown();
        }

        Object await() throws IOException {
            try {
                done.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted");
            }
            if (error != null) throw error;
            return value;
        }
    }

    private static Object memo(String key, long ttlMs, Fn fn) throws IOException {
        Object hit = memoGet(key, ttlMs);
        if (hit != null) return hit;
        Flight f;
        boolean owner = false;
        synchronized (FLIGHTS) {
            f = FLIGHTS.get(key);
            if (f == null) {
                f = new Flight();
                FLIGHTS.put(key, f);
                owner = true;
            }
        }
        if (!owner) return f.await();
        try {
            Object value = fn.call();
            memoPut(key, value);
            f.finish(value, null);
            return value;
        } catch (IOException e) {
            f.finish(null, e);
            throw e;
        } catch (Throwable t) {
            IOException io = new IOException(t.getMessage() == null ? t.toString() : t.getMessage(), t);
            f.finish(null, io);
            throw io;
        } finally {
            synchronized (FLIGHTS) {
                FLIGHTS.remove(key);
            }
        }
    }

    static JSONObject api(String action, JSONObject body) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                body.put("context", new JSONObject(CONTEXT));
                return new JSONObject(Net.post(BASE + action + "?alt=json&prettyPrint=false", body.toString()));
            } catch (JSONException e) {
                throw new IOException("Bad response", e);
            } catch (IOException e) {
                last = e;
                String msg = String.valueOf(e.getMessage());
                boolean transientErr = msg.startsWith("HTTP 5") || msg.startsWith("HTTP 429") || !msg.startsWith("HTTP ");
                if (!transientErr || attempt == 2) throw e;
                try { Thread.sleep(300L * (attempt + 1)); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw e; }
            }
        }
        throw last == null ? new IOException("Request failed") : last;
    }

    private static Object memoGet(String key, long ttlMs) {
        synchronized (MEMO) {
            Object[] hit = MEMO.get(key);
            if (hit != null && System.currentTimeMillis() - (Long) hit[0] < ttlMs) return hit[1];
            return null;
        }
    }

    private static void memoPut(String key, Object value) {
        synchronized (MEMO) {
            MEMO.put(key, new Object[]{System.currentTimeMillis(), value});
        }
    }

    static String s(Object o) {
        return o == null || o == JSONObject.NULL ? "" : String.valueOf(o);
    }

    static JSONObject obj(Object root, String... keys) {
        Object cur = root;
        for (String k : keys) {
            if (!(cur instanceof JSONObject)) return null;
            cur = ((JSONObject) cur).opt(k);
        }
        return cur instanceof JSONObject ? (JSONObject) cur : null;
    }

    static JSONArray arr(Object root, String... keys) {
        Object cur = root;
        for (String k : keys) {
            if (!(cur instanceof JSONObject)) return null;
            cur = ((JSONObject) cur).opt(k);
        }
        return cur instanceof JSONArray ? (JSONArray) cur : null;
    }

    static String str(Object root, String... keys) {
        Object cur = root;
        for (String k : keys) {
            if (!(cur instanceof JSONObject)) return "";
            cur = ((JSONObject) cur).opt(k);
        }
        return cur == null || cur == JSONObject.NULL ? "" : String.valueOf(cur);
    }

    static JSONObject at(JSONArray a, int i) {
        return a == null ? null : a.optJSONObject(i);
    }

    static JSONObject find(JSONObject root, String key) {
        if (root == null) return null;
        ArrayDeque<JSONObject> q = new ArrayDeque<>();
        q.add(root);
        int seen = 0;
        while (!q.isEmpty() && seen++ < 200000) {
            JSONObject cur = q.poll();
            Object v = cur.opt(key);
            if (v instanceof JSONObject) return (JSONObject) v;
            Iterator<String> it = cur.keys();
            while (it.hasNext()) {
                Object c = cur.opt(it.next());
                if (c instanceof JSONObject) q.add((JSONObject) c);
                else if (c instanceof JSONArray) pushAll(q, (JSONArray) c);
            }
        }
        return null;
    }

    private static void pushAll(ArrayDeque<JSONObject> q, JSONArray a) {
        for (int i = 0; i < a.length(); i++) {
            Object e = a.opt(i);
            if (e instanceof JSONObject) q.add((JSONObject) e);
            else if (e instanceof JSONArray) pushAll(q, (JSONArray) e);
        }
    }

    static JSONArray runs(JSONObject text) {
        if (text == null) return null;
        Object r = text.opt("runs");
        return r instanceof JSONArray ? (JSONArray) r : null;
    }

    static String joined(JSONObject text) {
        if (text == null) return null;
        JSONArray r = runs(text);
        if (r == null) {
            Object st = text.opt("simpleText");
            return st instanceof String ? (String) st : null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < r.length(); i++) {
            JSONObject run = r.optJSONObject(i);
            if (run != null) sb.append(run.optString("text", ""));
        }
        return sb.toString();
    }

    static String photo(JSONArray thumbs, int size) {
        if (thumbs == null || thumbs.length() == 0) return "";
        JSONObject last = thumbs.optJSONObject(thumbs.length() - 1);
        String url = last == null ? "" : last.optString("url", "");
        if (url.isEmpty()) return "";
        return SIZE.matcher(url).replaceAll("=w" + size + "-h" + size);
    }

    static JSONArray thumbsOf(JSONObject item) {
        if (item == null) return null;
        JSONArray a = arr(item, "thumbnail", "musicThumbnailRenderer", "thumbnail", "thumbnails");
        if (a == null) a = arr(item, "thumbnail", "thumbnails");
        if (a == null) a = arr(item, "thumbnailRenderer", "musicThumbnailRenderer", "thumbnail", "thumbnails");
        if (a == null) a = arr(item, "thumbnailRenderer", "thumbnail", "thumbnails");
        if (a == null && item.opt("thumbnail") instanceof JSONArray) a = (JSONArray) item.opt("thumbnail");
        if (a == null) a = arr(item, "thumbnails");
        return a;
    }

    private static String photoOf(JSONObject item, int size) {
        return photo(thumbsOf(item), size);
    }

    static String browseId(JSONObject o) {
        return str(o, "browseEndpoint", "browseId");
    }

    static String pageType(JSONObject run) {
        return str(run, "navigationEndpoint", "browseEndpoint", "browseEndpointContextSupportedConfigs", "browseEndpointContextMusicConfig", "pageType");
    }

    static JSONArray flexRuns(JSONObject item, int col) {
        if (item == null) return null;
        JSONArray fc = arr(item, "flexColumns");
        JSONObject c = at(fc, col);
        return runs(obj(c, "musicResponsiveListItemFlexColumnRenderer", "text"));
    }

    private static String fixedText(JSONObject item) {
        JSONArray fc = arr(item, "fixedColumns");
        JSONObject col = at(fc, 0);
        JSONObject r = obj(col, "musicResponsiveListItemFixedColumnRenderer");
        String t = joined(obj(r, "text"));
        return t == null ? "" : t.trim();
    }

    static JSONObject artistRef(String id, String name) throws JSONException {
        return new JSONObject().put("id", id).put("name", name == null ? "" : name);
    }

    static JSONObject parseSong(JSONObject item, JSONObject parent) throws JSONException {
        if (item == null) return null;
        Object avail = item.opt("isAvailable");
        if (avail != null && !Boolean.TRUE.equals(avail)) return null;
        JSONArray f0 = flexRuns(item, 0);
        JSONObject first = f0 == null ? null : f0.optJSONObject(0);
        String title = first == null ? "" : first.optString("text", "");
        String vid = str(item, "playlistItemData", "videoId");
        if (vid.isEmpty()) vid = str(first, "navigationEndpoint", "watchEndpoint", "videoId");
        if (vid.isEmpty() || title.isEmpty()) return null;

        Map<String, String> artists = new LinkedHashMap<>();
        JSONObject album = null;
        String dur = null;
        int cols = arr(item, "flexColumns") == null ? 0 : arr(item, "flexColumns").length();
        for (int c = 1; c < cols; c++) {
            JSONArray runs = flexRuns(item, c);
            if (runs == null) continue;
            for (int i = 0; i < runs.length(); i++) {
                JSONObject run = runs.optJSONObject(i);
                if (run == null) continue;
                String text = run.optString("text", "");
                String type = pageType(run);
                String id = browseId(obj(run, "navigationEndpoint"));
                if (type.endsWith("MUSIC_PAGE_TYPE_ARTIST") && !id.isEmpty()) {
                    if (!artists.containsKey(id)) artists.put(id, text);
                } else if (type.endsWith("MUSIC_PAGE_TYPE_ALBUM") && !id.isEmpty() && album == null) {
                    album = new JSONObject().put("name", text).put("id", id);
                } else if (dur == null && DURATION.matcher(text.trim()).matches()) {
                    dur = text.trim();
                }
            }
        }
        if (dur == null) {
            String fx = fixedText(item);
            if (DURATION.matcher(fx).matches()) dur = fx;
        }

        JSONArray artistArr = new JSONArray();
        if (artists.isEmpty()) {
            JSONArray pa = parent == null ? null : parent.optJSONArray("artists");
            if (pa != null) artistArr = pa;
        } else {
            for (Map.Entry<String, String> e : artists.entrySet()) {
                artistArr.put(artistRef(e.getKey(), e.getValue()));
            }
        }

        String img = photoOf(item, 480);
        if (img.isEmpty() && parent != null) img = parent.optString("img", "");

        Object albumOut = album;
        if (albumOut == null && parent != null) albumOut = parent.opt("album");

        JSONObject song = new JSONObject();
        song.put("id", vid);
        song.put("name", title);
        song.put("artists", artistArr);
        song.put("img", img);
        song.put("duration", dur == null ? JSONObject.NULL : dur);
        song.put("album", albumOut == null ? JSONObject.NULL : albumOut);
        return song;
    }

    private static JSONArray searchRaw(String q, String params) throws IOException {
        JSONObject res;
        try {
            res = api("search", new JSONObject().put("query", q).put("params", params));
        } catch (JSONException e) {
            throw new IOException(e);
        }
        JSONObject shelf = find(res, "musicShelfRenderer");
        JSONArray items = shelf == null ? null : shelf.optJSONArray("contents");
        return items == null ? new JSONArray() : items;
    }

    private static JSONArray parseList(JSONArray items, boolean artistKind, boolean albumKind) throws JSONException {
        JSONArray out = new JSONArray();
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = obj(items.optJSONObject(i), "musicResponsiveListItemRenderer");
            if (it == null) continue;
            JSONArray f0 = flexRuns(it, 0);
            JSONObject first = f0 == null ? null : f0.optJSONObject(0);
            if (first == null) continue;
            String name = first.optString("text", "");
            String id = browseId(obj(first, "navigationEndpoint"));
            if (id.isEmpty()) id = browseId(obj(it, "navigationEndpoint"));
            if (id.isEmpty()) continue;
            JSONObject row = new JSONObject();
            row.put("id", id);
            row.put("name", name);
            row.put("img", photoOf(it, 480));
            if (albumKind) {
                String sub = null;
                int cols = arr(it, "flexColumns") == null ? 0 : arr(it, "flexColumns").length();
                for (int c = 1; c < cols && sub == null; c++) {
                    JSONArray runs = flexRuns(it, c);
                    if (runs == null) continue;
                    for (int j = 0; j < runs.length(); j++) {
                        String t = runs.optJSONObject(j).optString("text", "").trim();
                        if (YEAR.matcher(t).matches()) { sub = t; break; }
                    }
                }
                row.put("sub", sub == null ? JSONObject.NULL : sub);
            }
            out.put(row);
        }
        return out;
    }

    static JSONArray searchSongs(String q) throws IOException {
        JSONArray items = searchRaw(q, P_SONGS);
        JSONArray out = new JSONArray();
        for (int i = 0; i < items.length(); i++) {
            try {
                JSONObject song = parseSong(obj(items.optJSONObject(i), "musicResponsiveListItemRenderer"), null);
                if (song != null) out.put(song);
            } catch (JSONException ignored) {}
        }
        return out;
    }

    static JSONArray searchArtists(String q) throws IOException {
        try {
            return parseList(searchRaw(q, P_ARTISTS), true, false);
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    static JSONArray searchAlbums(String q) throws IOException {
        try {
            return parseList(searchRaw(q, P_ALBUMS), false, true);
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    static JSONArray searchSongsCached(String q) throws IOException {
        return (JSONArray) memo("songs:" + q, 6 * 3600_000L, () -> searchSongs(q));
    }

    static JSONArray searchArtistsCached(String q) throws IOException {
        return (JSONArray) memo("artists:" + q, 6 * 3600_000L, () -> searchArtists(q));
    }

    static JSONArray searchAlbumsCached(String q) throws IOException {
        return (JSONArray) memo("albums:" + q, 6 * 3600_000L, () -> searchAlbums(q));
    }

    @SuppressWarnings("unchecked")
    static JSONObject search(String q) throws IOException {
        try {
            return (JSONObject) memo("search:" + q, 6 * 3600_000L, () -> {
                Future<JSONArray> songs = SEARCH_POOL.submit((Callable<JSONArray>) () -> searchSongsCached(q));
                Future<JSONArray> artists = SEARCH_POOL.submit((Callable<JSONArray>) () -> searchArtistsCached(q));
                Future<JSONArray> albums = SEARCH_POOL.submit((Callable<JSONArray>) () -> searchAlbumsCached(q));
                JSONArray s = songs.get(), ar = artists.get(), al = albums.get();
                return new JSONObject().put("songs", s).put("artists", ar).put("albums", al);
            });
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.toString(), e);
        }
    }

    @SuppressWarnings("unchecked")
    static JSONArray radio(String id) throws IOException {
        try {
            return (JSONArray) memo("radio:" + id, 6 * 3600_000L, () -> {
                JSONObject body = new JSONObject()
                    .put("enablePersistentPlaylistPanel", true)
                    .put("isAudioOnly", true)
                    .put("tunerSettingValue", "AUTOMIX_SETTING_NORMAL")
                    .put("videoId", id)
                    .put("playlistId", "RDAMVM" + id)
                    .put("params", "wAEB");
                JSONObject res = api("next", body);
                JSONArray tabs = arr(res, "contents", "singleColumnMusicWatchNextResultsRenderer", "tabbedRenderer", "watchNextTabbedResultsRenderer", "tabs");
                JSONObject panel = obj(at(tabs, 0), "tabRenderer", "content", "musicQueueRenderer", "content", "playlistPanelRenderer");
                if (panel == null) panel = find(res, "playlistPanelRenderer");
                JSONArray out = new JSONArray();
                JSONArray items = panel == null ? null : panel.optJSONArray("contents");
                if (items != null) for (int i = 0; i < items.length(); i++) {
                    JSONObject c = items.optJSONObject(i);
                    JSONObject v = obj(c, "playlistPanelVideoRenderer");
                    if (v == null) v = find(c, "playlistPanelVideoRenderer");
                    if (v == null) continue;
                    String vid = v.optString("videoId", "");
                    if (vid.isEmpty()) continue;
                    JSONArray artists = new JSONArray();
                    JSONObject album = null;
                    JSONArray by = runs(obj(v, "longBylineText"));
                    if (by != null) for (int j = 0; j < by.length(); j++) {
                        JSONObject run = by.optJSONObject(j);
                        if (run == null) continue;
                        String type = pageType(run);
                        String rid = browseId(obj(run, "navigationEndpoint"));
                        if (type.endsWith("MUSIC_PAGE_TYPE_ARTIST") && !rid.isEmpty()) {
                            artists.put(artistRef(rid, run.optString("text", "")));
                        } else if (type.endsWith("MUSIC_PAGE_TYPE_ALBUM") && !rid.isEmpty() && album == null) {
                            album = new JSONObject().put("name", run.optString("text", "")).put("id", rid);
                        }
                    }
                    JSONObject row = new JSONObject();
                    row.put("id", vid);
                    row.put("name", joined(obj(v, "title")));
                    row.put("artists", artists);
                    row.put("img", "");
                    row.put("duration", JSONObject.NULL);
                    row.put("album", album == null ? JSONObject.NULL : album);
                    out.put(row);
                }
                return out;
            });
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.toString(), e);
        }
    }

    private static JSONArray playlistSongs(String browseId, String artistId, String artistName) throws IOException {
        String bid = browseId.startsWith("VL") ? browseId : "VL" + browseId;
        JSONObject res;
        JSONObject parent;
        try {
            res = api("browse", new JSONObject().put("browseId", bid));
            parent = new JSONObject().put("artists", new JSONArray().put(artistRef(artistId, artistName)));
        } catch (JSONException e) {
            throw new IOException(e);
        }
        JSONObject shelf = find(res, "musicPlaylistShelfRenderer");
        JSONArray items = shelf == null ? null : shelf.optJSONArray("contents");
        JSONArray out = new JSONArray();
        if (items == null) return out;
        for (int i = 0; i < items.length(); i++) {
            try {
                JSONObject song = parseSong(obj(items.optJSONObject(i), "musicResponsiveListItemRenderer"), parent);
                if (song != null) out.put(song);
            } catch (JSONException ignored) {}
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    static JSONObject artistDetail(String id) throws IOException {
        try {
            return (JSONObject) memo("artist:" + id, 6 * 3600_000L, () -> {
                JSONObject res = api("browse", new JSONObject().put("browseId", id));
                JSONObject hdr = find(res, "musicImmersiveHeaderRenderer");
                if (hdr == null) hdr = find(res, "musicVisualHeaderRenderer");
                if (hdr == null) hdr = find(res, "musicResponsiveHeaderRenderer");
                String name = joined(obj(hdr, "title"));
                if (name == null) name = "";
                JSONObject out = new JSONObject();
                out.put("id", id);
                out.put("name", name);
                JSONArray thumbs = arr(hdr, "thumbnail", "musicThumbnailRenderer", "thumbnail", "thumbnails");
                if (thumbs == null) thumbs = thumbsOf(hdr);
                out.put("img", photo(thumbs, 480));
                String bio = joined(obj(hdr, "description"));
                out.put("bio", bio == null ? JSONObject.NULL : bio);
                String sub = joined(obj(hdr, "subscriptionButton", "subscribeButtonRenderer", "subscriberCountText"));
                out.put("sub", sub == null ? JSONObject.NULL : sub);

                JSONArray tabs = arr(res, "contents", "singleColumnBrowseResultsRenderer", "tabs");
                JSONArray sections = arr(at(tabs, 0), "tabRenderer", "content", "sectionListRenderer", "contents");
                JSONArray top = new JSONArray();
                String playlist = null;
                JSONArray albums = new JSONArray();
                JSONArray related = new JSONArray();
                if (sections != null) for (int i = 0; i < sections.length(); i++) {
                    JSONObject sec = sections.optJSONObject(i);
                    if (sec == null) continue;
                    JSONObject shelf = obj(sec, "musicShelfRenderer");
                    if (shelf != null) {
                        String st = joined(obj(shelf, "title"));
                        if (st != null && st.toLowerCase(Locale.ROOT).contains("top songs")) {
                            JSONArray items = shelf.optJSONArray("contents");
                            if (items != null) for (int j = 0; j < items.length(); j++) {
                                try {
                                    JSONObject song = parseSong(obj(items.optJSONObject(j), "musicResponsiveListItemRenderer"),
                                        new JSONObject().put("artists", new JSONArray().put(artistRef(id, name))));
                                    if (song != null) top.put(song);
                                } catch (JSONException ignored) {}
                            }
                            String p = str(shelf, "bottomEndpoint", "browseEndpoint", "browseId");
                            if (!p.isEmpty()) playlist = p;
                        }
                        continue;
                    }
                    JSONObject car = obj(sec, "musicCarouselShelfRenderer");
                    if (car == null) continue;
                    String ct = joined(obj(car, "header", "musicCarouselShelfBasicHeaderRenderer", "title"));
                    if (ct == null) ct = "";
                    String low = ct.toLowerCase(Locale.ROOT);
                    boolean isAlbums = low.equals("albums") || low.startsWith("singles");
                    boolean isArtists = low.contains("fans might also like") || low.contains("similar artists");
                    if (!isAlbums && !isArtists) continue;
                    JSONArray items = car.optJSONArray("contents");
                    if (items == null) continue;
                    for (int j = 0; j < items.length(); j++) {
                        JSONObject two = obj(items.optJSONObject(j), "musicTwoRowItemRenderer");
                        if (two == null) continue;
                        String rid = str(two, "navigationEndpoint", "browseEndpoint", "browseId");
                        if (rid.isEmpty()) continue;
                        JSONArray tr = runs(obj(two, "title"));
                        String tname = tr != null && tr.length() > 0 ? tr.optJSONObject(0).optString("text", "") : "";
                        String img = photoOf(two, 480);
                        if (isAlbums) {
                            String year = null;
                            String firstSub = null;
                            JSONArray sr = runs(obj(two, "subtitle"));
                            if (sr != null) for (int k = 0; k < sr.length(); k++) {
                                String t = sr.optJSONObject(k).optString("text", "").trim();
                                if (firstSub == null && !t.isEmpty()) firstSub = t;
                                if (YEAR.matcher(t).matches()) year = t;
                            }
                            String asub = year != null ? year : firstSub;
                            albums.put(new JSONObject().put("id", rid).put("name", tname).put("img", img)
                                .put("sub", asub == null ? JSONObject.NULL : asub));
                        } else {
                            related.put(new JSONObject().put("id", rid).put("name", tname).put("img", img));
                        }
                    }
                }
                if (playlist != null) {
                    try {
                        JSONArray pl = playlistSongs(playlist, id, name);
                        if (pl.length() > 0) top = pl;
                    } catch (Exception ignored) {}
                }
                out.put("songs", top);
                out.put("albums", albums);
                out.put("artists", related);
                return out;
            });
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.toString(), e);
        }
    }

    @SuppressWarnings("unchecked")
    static JSONObject albumDetail(String id) throws IOException {
        try {
            return (JSONObject) memo("album:" + id, 6 * 3600_000L, () -> {
                JSONObject res = api("browse", new JSONObject().put("browseId", id));
                JSONObject hdr = find(res, "musicResponsiveHeaderRenderer");
                String name = joined(obj(hdr, "title"));
                if (name == null) name = "";
                JSONArray thumbs = thumbsOf(hdr);
                String img720 = photo(thumbs, 720);
                String img480 = photo(thumbs, 480);
                String year = null;
                JSONArray sr = runs(obj(hdr, "subtitle"));
                if (sr != null) for (int i = 0; i < sr.length(); i++) {
                    String t = sr.optJSONObject(i).optString("text", "").trim();
                    if (YEAR.matcher(t).matches()) { year = t; break; }
                }
                JSONArray artists = new JSONArray();
                JSONArray strap = runs(obj(hdr, "straplineTextOne"));
                if (strap != null) for (int i = 0; i < strap.length(); i++) {
                    JSONObject run = strap.optJSONObject(i);
                    if (run == null) continue;
                    String aid = browseId(obj(run, "navigationEndpoint"));
                    if (!aid.isEmpty()) artists.put(artistRef(aid, run.optString("text", "")));
                }
                JSONObject parent = new JSONObject().put("artists", artists).put("img", img480).put("album", name);
                JSONArray songs = new JSONArray();
                JSONObject shelf = find(res, "musicShelfRenderer");
                JSONArray items = shelf == null ? null : shelf.optJSONArray("contents");
                if (items != null) for (int i = 0; i < items.length(); i++) {
                    try {
                        JSONObject song = parseSong(obj(items.optJSONObject(i), "musicResponsiveListItemRenderer"), parent);
                        if (song != null) songs.put(song);
                    } catch (JSONException ignored) {}
                }
                return new JSONObject().put("id", id).put("name", name).put("img", img720)
                    .put("sub", year == null ? JSONObject.NULL : year)
                    .put("artists", artists).put("songs", songs);
            });
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.toString(), e);
        }
    }

    @SuppressWarnings("unchecked")
    static JSONObject home() throws IOException {
        Object cached = memoGet("home", 3600_000L);
        if (cached instanceof JSONObject) return (JSONObject) cached;
        Object partial = memoGet("homep", 120_000L);
        if (partial instanceof JSONObject) return (JSONObject) partial;
        String key = "home:flight";
        Flight f;
        boolean owner = false;
        synchronized (FLIGHTS) {
            f = FLIGHTS.get(key);
            if (f == null) {
                f = new Flight();
                FLIGHTS.put(key, f);
                owner = true;
            }
        }
        if (!owner) return (JSONObject) f.await();
        try {
            JSONObject out = loadHome();
            if (complete(out)) memoPut("home", out); else memoPut("homep", out);
            f.finish(out, null);
            return out;
        } catch (IOException e) {
            f.finish(null, e);
            throw e;
        } catch (Throwable t) {
            IOException io = new IOException(t.getMessage() == null ? t.toString() : t.getMessage(), t);
            f.finish(null, io);
            throw io;
        } finally {
            synchronized (FLIGHTS) {
                FLIGHTS.remove(key);
            }
        }
    }

    private static boolean complete(JSONObject feed) {
        JSONArray artists = feed.optJSONArray("artists");
        JSONArray songs = feed.optJSONArray("songs");
        return artists != null && artists.length() == NAMES.length
                && songs != null && songs.length() == PICKS.length;
    }

    private static JSONObject loadHome() throws IOException {
        final int total = NAMES.length + PICKS.length;
        final AtomicReferenceArray<Object> results = new AtomicReferenceArray<>(total);
        final CountDownLatch done = new CountDownLatch(total);
        for (int i = 0; i < total; i++) {
            final int idx = i;
            try {
                HOME_POOL.execute(() -> {
                    Net.fast(5000, 6000);
                    try {
                        Object v = idx < NAMES.length
                                ? firstRetry(() -> searchArtists(NAMES[idx]))
                                : firstRetry(() -> searchSongs(PICKS[idx - NAMES.length]));
                        if (v != null && v != JSONObject.NULL) results.set(idx, v);
                    } catch (Throwable ignored) {
                    } finally {
                        Net.clearFast();
                        done.countDown();
                    }
                });
            } catch (RejectedExecutionException e) {
                done.countDown();
            }
        }
        boolean finished;
        try {
            finished = done.await(9000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finished = false;
        }
        JSONObject out = buildHome(results);
        if (!finished) {
            Thread fill = new Thread(() -> {
                try {
                    done.await();
                    JSONObject full = buildHome(results);
                    if (complete(full)) memoPut("home", full);
                } catch (Throwable ignored) {}
            }, "stillwave-home-fill");
            fill.setDaemon(true);
            fill.start();
        }
        return out;
    }

    private static JSONObject buildHome(AtomicReferenceArray<Object> results) throws IOException {
        JSONArray artists = new JSONArray();
        JSONArray songs = new JSONArray();
        for (int i = 0; i < NAMES.length + PICKS.length; i++) {
            Object v = results.get(i);
            if (v == null || v == JSONObject.NULL) continue;
            if (i < NAMES.length) artists.put(v); else songs.put(v);
        }
        if (artists.length() == 0 || songs.length() == 0) {
            throw new IOException("Home feed incomplete: " + artists.length() + " artists, " + songs.length() + " songs");
        }
        try {
            return new JSONObject().put("artists", artists).put("songs", songs);
        } catch (JSONException e) {
            throw new IOException("Bad home feed", e);
        }
    }

    private static Object firstRetry(Fn fetch) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Object v = first((JSONArray) fetch.call());
                if (v != null) return v;
            } catch (IOException e) {
                last = e;
            } catch (Exception e) {
                last = new IOException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
            }
            try { Thread.sleep(400L * (attempt + 1)); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
        }
        throw last == null ? new IOException("No results") : last;
    }

    private static Object first(JSONArray a) {
        if (a == null || a.length() == 0) return null;
        Object v = a.opt(0);
        return v == null || v == JSONObject.NULL ? null : v;
    }
}
