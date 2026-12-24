package io.github.veki34715create.stillwave;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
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
    }

    static final class Resolved {
        String url;
        Map<String, String> headers;
        long size;
    }

    static final class Download {
        final String id;
        volatile boolean done, failed;
        volatile String error;
        volatile long total = -1;
        volatile long received;
        File part, file;

        Download(String id) {
            this.id = id;
        }
    }

    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    private static final long WAIT_MS = 75000;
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

    private void arm(Download d, long size) {
        synchronized (this) {
            if (size > 0) d.total = size;
            notifyAll();
        }
    }

    private void run(Download d) {
        HttpURLConnection c = null;
        try {
            Resolved r = resolver.resolve(d.id);
            if (r == null || r.url == null || r.url.isEmpty()) throw new IOException("No audio");
            arm(d, r.size);
            Map<String, String> headers = new HashMap<>();
            if (r.headers != null) headers.putAll(r.headers);
            headers.put("Range", "bytes=0-");
            c = Net.open("GET", r.url, headers, 30000);
            int code = c.getResponseCode();
            if (code >= 400) throw new IOException("HTTP " + code);
            long cl = c.getContentLengthLong();
            if (cl > 0) arm(d, cl);
            long pos = 0;
            try (InputStream in = c.getInputStream(); RandomAccessFile out = new RandomAccessFile(d.part, "rw")) {
                out.setLength(0);
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    pos += n;
                    synchronized (this) {
                        d.received = pos;
                        notifyAll();
                    }
                }
            }
            if (d.file.exists()) d.file.delete();
            if (!d.part.renameTo(d.file)) throw new IOException("Rename failed");
            synchronized (this) {
                d.total = d.received = d.file.length();
                d.done = true;
                notifyAll();
            }
            prune(d.id);
        } catch (Throwable e) {
            synchronized (this) {
                d.failed = true;
                d.error = e.getMessage() == null ? e.toString() : e.getMessage();
                if (d.part != null) d.part.delete();
                notifyAll();
            }
        } finally {
            if (c != null) c.disconnect();
        }
    }

    synchronized Download ensure(String id) {
        Download d = tasks.get(id);
        if (d != null && !d.failed && (!d.done || (d.file != null && d.file.exists() && d.file.length() > 0))) return d;
        File done = file(id);
        if (d == null && done.exists() && done.length() > 0) {
            d = new Download(id);
            d.file = done;
            d.part = new File(dir, id + ".part");
            d.total = d.received = done.length();
            d.done = true;
            tasks.put(id, d);
            return d;
        }
        d = new Download(id);
        d.file = done;
        d.part = new File(dir, id + ".part");
        tasks.put(id, d);
        final Download task = d;
        Thread t = new Thread(() -> run(task), "audio-" + id);
        t.setDaemon(true);
        t.start();
        return d;
    }

    boolean warm(String id) {
        return !ensure(id).failed;
    }

    void serve(String id, String rangeHeader, OutputStream out, boolean head) throws IOException {
        Download d = ensure(id);
        long deadline = System.currentTimeMillis() + WAIT_MS;
        long total;
        synchronized (this) {
            active.add(id);
        }
        try {
            synchronized (this) {
                while (true) {
                    if (d.failed) {
                        fail(out, 502, "Audio unavailable");
                        return;
                    }
                    if (d.done) break;
                    long t = d.total;
                    if (t > 0 && d.received >= Math.min(t, 12288)) break;
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) {
                        fail(out, 504, "Timeout");
                        return;
                    }
                    try {
                        wait(Math.min(left, 500));
                    } catch (InterruptedException e) {
                        throw new IOException("Interrupted");
                    }
                }
                total = d.total > 0 ? d.total : d.received;
            }
            if (total <= 0) {
                fail(out, 502, "Audio unavailable");
                return;
            }
            long start = 0;
            long end = total - 1;
            boolean hasRange = false;
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                String spec = rangeHeader.substring(6).trim();
                int comma = spec.indexOf(',');
                if (comma >= 0) spec = spec.substring(0, comma);
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    String a = spec.substring(0, dash).trim();
                    String b = spec.substring(dash + 1).trim();
                    try {
                        if (a.isEmpty()) {
                            long n = Long.parseLong(b);
                            start = Math.max(0, total - n);
                            end = total - 1;
                            hasRange = true;
                        } else {
                            start = Long.parseLong(a);
                            if (!b.isEmpty()) end = Math.min(Long.parseLong(b), total - 1);
                            hasRange = true;
                        }
                    } catch (NumberFormatException ignored) {
                        hasRange = false;
                    }
                }
            }
            if (hasRange && (start > end || start >= total)) {
                String h = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + total
                    + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                out.write(h.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                return;
            }
            long len = end - start + 1;
            StringBuilder h = new StringBuilder();
            h.append(hasRange ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
            h.append("Content-Type: audio/mp4\r\n");
            h.append("Accept-Ranges: bytes\r\n");
            h.append("Content-Length: ").append(len).append("\r\n");
            if (hasRange) h.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(total).append("\r\n");
            h.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n");
            out.write(h.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();
            if (head) return;

            File src;
            synchronized (this) {
                src = d.done ? d.file : d.part;
            }
            FileChannel r;
            try {
                r = FileChannel.open(src.toPath(), StandardOpenOption.READ);
            } catch (IOException e) {
                throw new IOException("Audio unavailable");
            }
            try {
                long pos = start;
                ByteBuffer buf = ByteBuffer.allocate(65536);
                long stallSince = System.currentTimeMillis();
                long lastSeen = -1;
                while (pos <= end) {
                    long avail;
                    boolean finished;
                    synchronized (this) {
                        if (d.failed) throw new IOException("Source failed");
                        avail = d.received;
                        finished = d.done;
                    }
                    if (pos >= avail && !finished) {
                        if (avail != lastSeen) {
                            lastSeen = avail;
                            stallSince = System.currentTimeMillis();
                        } else if (System.currentTimeMillis() - stallSince > 30000) {
                            throw new IOException("Stalled");
                        }
                        Thread.sleep(100);
                        continue;
                    }
                    if (pos >= avail) break;
                    int want = (int) Math.min(buf.capacity(), Math.min(avail, end + 1) - pos);
                    buf.clear();
                    buf.limit(want);
                    int n = r.read(buf, pos);
                    if (n > 0) {
                        stallSince = System.currentTimeMillis();
                        lastSeen = avail;
                        out.write(buf.array(), 0, n);
                        pos += n;
                        continue;
                    }
                    if (finished) break;
                    Thread.sleep(50);
                }
                out.flush();
            } finally {
                r.close();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted");
        } finally {
            synchronized (this) {
                active.remove(id);
            }
        }
    }

    private static void fail(OutputStream out, int code, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        String h = "HTTP/1.1 " + code + " " + text + "\r\nContent-Type: text/plain\r\nContent-Length: " + body.length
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

    synchronized JSONObject clear(String keep) throws org.json.JSONException {
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) {
            String n = f.getName();
            if (!(n.endsWith(".m4a") || n.endsWith(".webm") || n.endsWith(".part"))) continue;
            String stem = n.substring(0, n.lastIndexOf('.'));
            if (stem.equals(keep) || active.contains(stem)) continue;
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
            if (f.getName().endsWith(".m4a")) {
                audio.add(f);
                total += f.length();
            }
        }
        if (total <= CACHE_LIMIT) return;
        audio.sort((a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (File f : audio) {
            if (total <= CACHE_LIMIT) break;
            String stem = f.getName().substring(0, f.getName().length() - 4);
            if (stem.equals(keep) || active.contains(stem)) continue;
            long len = f.length();
            if (f.delete()) {
                total -= len;
                tasks.remove(stem);
            }
        }
    }
}
