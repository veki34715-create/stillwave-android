package io.github.veki34715create.stillwave;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class Audio {
    interface Resolver {
        Resolved resolve(String videoId) throws Exception;
        default void invalidate(String videoId) {}
    }

    private static final class Forbidden extends IOException {
        Forbidden(int code) {
            super("HTTP " + code);
        }
    }

    static final class Resolved {
        String url;
        Map<String, String> headers;
        long size;
        String ext;
    }

    static final class Download {
        final String id;
        volatile boolean done, failed;
        volatile String error;
        volatile String ext;
        volatile long total = -1;
        volatile long received;
        File part, file;

        Download(String id) {
            this.id = id;
        }
    }

    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    private static final long WAIT_MS = 120000;
    private static final long STALL_MS = 60000;
    private static final long READ_TIMEOUT_MS = 30000;
    private static final long START_BYTES = 12288;
    private static final int MAX_ROUNDS = 128;
    private static final long RANGE_CHUNK = 1024L * 1024;
    private static final long CACHE_LIMIT = 1536L * 1024 * 1024;

    private final File dir;
    private final Resolver resolver;
    private final Map<String, Download> tasks = new HashMap<>();
    private final Set<String> active = new HashSet<>();

    Audio(File dir, Resolver resolver) {
        this.dir = dir;
        this.resolver = resolver;
        if (!dir.exists()) dir.mkdirs();
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) if (f.getName().endsWith(".part")) f.delete();
    }

    static boolean valid(String id) {
        return id != null && ID.matcher(id).matches();
    }

    File file(String id) {
        return new File(dir, id + ".m4a");
    }

    private static void log(String msg) {
        System.err.println("Audio: " + msg);
    }

    private static String message(Throwable e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    private void reset(Download d, long received) {
        synchronized (this) {
            d.received = received;
            d.total = -1;
            notifyAll();
        }
    }

    private void run(Download d) {
        Throwable last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                download(d);
                return;
            } catch (Throwable e) {
                last = e;
                if (attempt == 0) {
                    log("download " + d.id + " attempt 1 failed: " + message(e) + " (retrying)");
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                } else {
                    log("download " + d.id + " failed: " + message(e));
                }
            }
        }
        synchronized (this) {
            d.failed = true;
            d.error = last == null ? "Audio unavailable" : message(last);
            if (d.part != null) d.part.delete();
            notifyAll();
        }
    }

    private Resolved resolveFresh(Download d) throws Exception {
        Resolved r = resolver.resolve(d.id);
        if (r == null || r.url == null || r.url.isEmpty()) throw new IOException("No audio");
        d.ext = r.ext;
        return r;
    }

    private static Map<String, String> headersOf(Resolved r) {
        Map<String, String> base = new HashMap<>();
        if (r.headers != null) {
            for (Map.Entry<String, String> e : r.headers.entrySet()) {
                String k = e.getKey();
                if (k == null || e.getValue() == null) continue;
                if (k.equalsIgnoreCase("Range") || k.equalsIgnoreCase("Accept-Encoding")
                    || k.equalsIgnoreCase("Connection")) continue;
                base.put(k, e.getValue());
            }
        }
        return base;
    }

    private static String hostOf(String url) {
        try {
            return new URL(url).getHost();
        } catch (Exception e) {
            return "?";
        }
    }

    private void download(Download d) throws Exception {
        Resolved r = resolveFresh(d);
        Map<String, String> base = headersOf(r);
        int refreshed = 0;
        int stuck = 0;
        for (int round = 0; round < MAX_ROUNDS; round++) {
            long before;
            synchronized (this) {
                before = d.received;
            }
            boolean complete;
            try {
                complete = fetch(d, r.url, base, before);
            } catch (Forbidden e) {
                if (++refreshed > 2) throw e;
                log("download " + d.id + " " + message(e) + " from " + hostOf(r.url) + " (refreshing link)");
                resolver.invalidate(d.id);
                r = resolveFresh(d);
                base = headersOf(r);
                continue;
            }
            if (complete) return;
            long after;
            synchronized (this) {
                after = d.received;
            }
            if (after <= before) {
                if (++stuck >= 2) throw new IOException("No download progress");
                try {
                    Thread.sleep(150);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted");
                }
            } else {
                stuck = 0;
            }
        }
        throw new IOException("Too many range rounds");
    }

    private boolean fetch(Download d, String url, Map<String, String> base, long existing) throws IOException {
        HttpURLConnection c = null;
        try {
            Map<String, String> headers = new HashMap<>(base);
            headers.put("Range", "bytes=" + existing + "-" + (existing + RANGE_CHUNK - 1));
            c = Net.open("GET", url, headers, (int) READ_TIMEOUT_MS);
            int code = c.getResponseCode();
            if (code == 416 && existing > 0) {
                long tot = parseUnsatisfiedTotal(c.getHeaderField("Content-Range"));
                if (tot > 0 && tot == existing) {
                    complete(d, existing);
                    return true;
                }
                throw new IOException("HTTP 416");
            }
            if (code == 401 || code == 403 || code == 410) throw new Forbidden(code);
            if (code >= 400) throw new IOException("HTTP " + code);
            long startPos;
            long total = -1;
            long respLen = c.getContentLengthLong();
            if (code == 206) {
                long[] cr = parseContentRange(c.getHeaderField("Content-Range"));
                if (cr == null) {
                    if (existing > 0) throw new IOException("Missing Content-Range");
                    startPos = 0;
                } else {
                    startPos = cr[0];
                    total = cr[2];
                }
            } else if (code == 200) {
                startPos = 0;
                if (respLen >= 0) total = respLen;
            } else {
                throw new IOException("Unexpected HTTP " + code);
            }
            if (respLen == 0) throw new IOException("Empty response");
            if (startPos > existing) throw new IOException("Range gap " + startPos + " > " + existing);
            long skip = existing - startPos;
            if (respLen >= 0 && respLen <= skip) {
                if (respLen == skip && (total <= 0 || total == existing)) {
                    complete(d, existing);
                    return true;
                }
                if (startPos != 0) throw new IOException("Range did not advance");
                reset(d, 0);
                existing = 0;
                skip = 0;
                if (respLen > 0) total = respLen;
            }
            synchronized (this) {
                if (total > 0) d.total = total;
                else if (existing == 0) d.total = -1;
                notifyAll();
            }
            long pos = existing;
            long consumed = 0;
            try (InputStream in = c.getInputStream(); RandomAccessFile raf = new RandomAccessFile(d.part, "rw")) {
                if (existing == 0) {
                    raf.setLength(0);
                    raf.seek(0);
                } else {
                    if (raf.length() < existing) throw new IOException("Partial file truncated");
                    raf.seek(existing);
                }
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    consumed += n;
                    int off = 0;
                    if (skip > 0) {
                        int s = (int) Math.min(skip, n);
                        skip -= s;
                        off = s;
                    }
                    if (off < n) {
                        raf.write(buf, off, n - off);
                        pos += n - off;
                        synchronized (this) {
                            d.received = pos;
                            notifyAll();
                        }
                    }
                }
                if (skip > 0) {
                    if (startPos == 0) reset(d, 0);
                    throw new IOException("Response shorter than existing data");
                }
                if (respLen >= 0 && consumed != respLen) {
                    throw new IOException("Short read " + consumed + "/" + respLen);
                }
                if (total > 0 && pos > total) {
                    throw new IOException("Oversized response " + pos + " > " + total);
                }
                raf.setLength(pos);
            }
            if (total > 0) {
                if (pos == total) {
                    complete(d, pos);
                    return true;
                }
                return false;
            }
            complete(d, pos);
            return true;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void complete(Download d, long pos) throws IOException {
        if (pos <= 0) throw new IOException("Empty audio");
        synchronized (this) {
            if (d.file.exists() && !d.file.delete()) throw new IOException("Cannot replace cache");
            if (!d.part.renameTo(d.file)) throw new IOException("Rename failed");
            d.total = pos;
            d.received = pos;
            d.done = true;
            notifyAll();
        }
        prune(d.id);
    }

    private static long[] parseContentRange(String header) {
        if (header == null) return null;
        String s = header.trim();
        if (s.regionMatches(true, 0, "bytes", 0, 5)) s = s.substring(5).trim();
        int slash = s.indexOf('/');
        int dash = s.indexOf('-');
        if (slash < 0 || dash <= 0 || dash > slash) return null;
        String rangePart = s.substring(0, slash).trim();
        String totalPart = s.substring(slash + 1).trim();
        int d = rangePart.indexOf('-');
        if (d <= 0) return null;
        try {
            long start = Long.parseLong(rangePart.substring(0, d).trim());
            long end = Long.parseLong(rangePart.substring(d + 1).trim());
            long total = totalPart.equals("*") ? -1 : Long.parseLong(totalPart);
            if (start < 0 || end < start) return null;
            return new long[]{start, end, total};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long parseUnsatisfiedTotal(String header) {
        if (header == null) return -1;
        String s = header.trim();
        if (s.regionMatches(true, 0, "bytes", 0, 5)) s = s.substring(5).trim();
        int slash = s.indexOf('/');
        if (slash < 0) return -1;
        try {
            return Long.parseLong(s.substring(slash + 1).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    synchronized Download ensure(String id) {
        if (!valid(id)) {
            Download bad = new Download(id == null ? "" : id);
            bad.failed = true;
            bad.error = "Bad id";
            return bad;
        }
        Download d = tasks.get(id);
        if (d != null) {
            if (!d.failed && !d.done) return d;
            if (!d.failed && d.done && d.file != null && d.file.exists() && d.file.length() > 0) return d;
            tasks.remove(id);
        }
        File done = file(id);
        if (done.exists() && done.length() > 0) {
            d = new Download(id);
            d.file = done;
            d.part = new File(dir, id + ".part");
            d.total = d.received = done.length();
            d.done = true;
            tasks.put(id, d);
            return d;
        }
        if (done.exists()) done.delete();
        d = new Download(id);
        d.file = done;
        d.part = new File(dir, id + ".part");
        tasks.put(id, d);
        Download task = d;
        Thread t = new Thread(() -> run(task), "audio-" + id);
        t.setDaemon(true);
        t.start();
        return d;
    }

    boolean warm(String id) {
        if (!valid(id)) return false;
        return !ensure(id).failed;
    }

    void serve(String id, String rangeHeader, OutputStream out, boolean head) throws IOException {
        Download d;
        synchronized (this) {
            active.add(id);
            d = ensure(id);
        }
        try {
            long deadline = System.currentTimeMillis() + WAIT_MS;
            long total;
            boolean unavailable = false;
            boolean timedOut = false;
            synchronized (this) {
                while (true) {
                    if (d.failed) {
                        unavailable = true;
                        break;
                    }
                    if (d.done) break;
                    long t = d.total;
                    if (t > 0 && (head || d.received >= Math.min(t, START_BYTES))) break;
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) {
                        timedOut = true;
                        break;
                    }
                    try {
                        wait(Math.min(left, 500));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted");
                    }
                }
                total = d.total;
            }
            if (unavailable) {
                fail(out, 502, unavailableText(d));
                return;
            }
            if (timedOut) {
                log("serve " + id + " timed out waiting for download");
                fail(out, 504, "Timeout");
                return;
            }
            if (total <= 0) {
                fail(out, 502, unavailableText(d));
                return;
            }
            long start = 0;
            long end = total - 1;
            boolean hasRange = false;
            boolean unsatisfiable = false;
            if (rangeHeader != null) {
                String h = rangeHeader.trim();
                if (h.regionMatches(true, 0, "bytes=", 0, 6)) {
                    String spec = h.substring(6).trim();
                    int comma = spec.indexOf(',');
                    if (comma >= 0) spec = spec.substring(0, comma).trim();
                    int dash = spec.indexOf('-');
                    if (dash >= 0) {
                        String a = spec.substring(0, dash).trim();
                        String b = spec.substring(dash + 1).trim();
                        try {
                            if (a.isEmpty()) {
                                if (!b.isEmpty()) {
                                    long n = Long.parseLong(b);
                                    if (n <= 0) {
                                        unsatisfiable = true;
                                    } else {
                                        start = Math.max(0, total - n);
                                        end = total - 1;
                                        hasRange = true;
                                    }
                                }
                            } else {
                                long s = Long.parseLong(a);
                                if (s < 0) {
                                    unsatisfiable = true;
                                } else {
                                    long e = b.isEmpty() ? total - 1 : Long.parseLong(b);
                                    if (e < s) {
                                        unsatisfiable = true;
                                    } else {
                                        start = s;
                                        end = Math.min(e, total - 1);
                                        hasRange = true;
                                    }
                                }
                            }
                        } catch (NumberFormatException ignored) {
                            hasRange = false;
                            unsatisfiable = false;
                        }
                    }
                }
            }
            if (unsatisfiable || (hasRange && (start >= total || start > end || end < 0))) {
                String h = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + total
                    + "\r\nContent-Length: 0\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n";
                out.write(h.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                return;
            }
            long len = end - start + 1;
            StringBuilder h = new StringBuilder();
            h.append(hasRange ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
            h.append("Content-Type: ").append(mime(d.ext)).append("\r\n");
            h.append("Accept-Ranges: bytes\r\n");
            h.append("Content-Length: ").append(len).append("\r\n");
            if (hasRange) h.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(total).append("\r\n");
            h.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n");
            out.write(h.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();
            if (head) return;

            FileChannel r;
            synchronized (this) {
                if (d.failed) {
                    log("serve " + id + " source failed before streaming");
                    throw new IOException("Source failed");
                }
                File src = d.done ? d.file : d.part;
                try {
                    r = FileChannel.open(src.toPath(), StandardOpenOption.READ);
                } catch (IOException e) {
                    log("serve " + id + " cannot open " + src.getName() + ": " + message(e));
                    throw new IOException("Audio unavailable");
                }
            }
            try {
                long pos = start;
                ByteBuffer buf = ByteBuffer.allocate(65536);
                long stallDeadline = System.currentTimeMillis() + STALL_MS;
                int emptyReads = 0;
                while (pos <= end) {
                    long avail;
                    boolean finished;
                    synchronized (this) {
                        while (true) {
                            if (d.failed) {
                                log("serve " + id + " source failed at offset " + pos);
                                throw new IOException("Source failed");
                            }
                            finished = d.done;
                            avail = finished ? Math.max(d.total, d.received) : d.received;
                            if (avail > pos || finished) break;
                            long left = stallDeadline - System.currentTimeMillis();
                            if (left <= 0) {
                                log("serve " + id + " stalled at offset " + pos);
                                throw new IOException("Stalled");
                            }
                            try {
                                wait(Math.min(left, 500));
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new IOException("Interrupted");
                            }
                        }
                    }
                    if (pos >= avail) break;
                    int want = (int) Math.min(buf.capacity(), Math.min(avail, end + 1) - pos);
                    if (want <= 0) break;
                    buf.clear();
                    buf.limit(want);
                    int n = r.read(buf, pos);
                    if (n > 0) {
                        out.write(buf.array(), 0, n);
                        pos += n;
                        emptyReads = 0;
                        stallDeadline = System.currentTimeMillis() + STALL_MS;
                        continue;
                    }
                    if (finished && pos >= avail) break;
                    if (++emptyReads > 200) {
                        log("serve " + id + " cannot read at offset " + pos);
                        throw new IOException("Read failed");
                    }
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted");
                    }
                }
                if (pos != end + 1) {
                    log("serve " + id + " ended early at " + pos + " expected " + (end + 1));
                    throw new IOException("Short stream");
                }
                out.flush();
            } finally {
                r.close();
            }
        } finally {
            synchronized (this) {
                active.remove(id);
            }
        }
    }

    private static String mime(String ext) {
        String e = ext == null ? "" : ext.toLowerCase(java.util.Locale.ROOT);
        if (e.equals("webm")) return "audio/webm";
        if (e.equals("ogg") || e.equals("opus") || e.equals("oga")) return "audio/ogg";
        if (e.equals("mp3")) return "audio/mpeg";
        return "audio/mp4";
    }

    private static String unavailableText(Download d) {
        String why = d == null ? null : d.error;
        if (why == null || why.isEmpty()) return "Audio unavailable";
        String t = why.replace('\r', ' ').replace('\n', ' ').trim();
        if (t.length() > 200) t = t.substring(0, 200);
        return "Audio unavailable: " + t;
    }

    private static String reason(int code) {
        switch (code) {
            case 416: return "Range Not Satisfiable";
            case 502: return "Bad Gateway";
            case 504: return "Gateway Timeout";
            default: return "Error";
        }
    }

    private static void fail(OutputStream out, int code, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        String h = "HTTP/1.1 " + code + " " + reason(code) + "\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: " + body.length
            + "\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    synchronized JSONObject info() throws org.json.JSONException {
        long bytes = 0;
        int songs = 0;
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) {
            String n = f.getName();
            if (n.endsWith(".m4a") || n.endsWith(".webm")) {
                bytes += f.length();
                songs++;
            }
        }
        JSONObject o = new JSONObject();
        o.put("bytes", bytes);
        o.put("songs", songs);
        return o;
    }

    private boolean inProgress(String id) {
        Download d = tasks.get(id);
        return d != null && !d.done && !d.failed;
    }

    synchronized JSONObject clear(String keep) throws org.json.JSONException {
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) {
            String n = f.getName();
            if (!(n.endsWith(".m4a") || n.endsWith(".webm") || n.endsWith(".part"))) continue;
            int dot = n.lastIndexOf('.');
            if (dot <= 0) continue;
            String stem = n.substring(0, dot);
            if (stem.equals(keep) || active.contains(stem) || inProgress(stem)) continue;
            if (f.delete()) tasks.remove(stem);
        }
        return info();
    }

    private synchronized void prune(String keep) {
        File[] files = dir.listFiles();
        if (files == null) return;
        List<File> audio = new ArrayList<>();
        long total = 0;
        for (File f : files) {
            String n = f.getName();
            if (n.endsWith(".m4a") || n.endsWith(".webm")) {
                audio.add(f);
                total += f.length();
            }
        }
        if (total <= CACHE_LIMIT) return;
        audio.sort((a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (File f : audio) {
            if (total <= CACHE_LIMIT) break;
            String n = f.getName();
            int dot = n.lastIndexOf('.');
            if (dot <= 0) continue;
            String stem = n.substring(0, dot);
            if (stem.equals(keep) || active.contains(stem) || inProgress(stem)) continue;
            long len = f.length();
            if (f.delete()) {
                total -= len;
                tasks.remove(stem);
            }
        }
    }
}
