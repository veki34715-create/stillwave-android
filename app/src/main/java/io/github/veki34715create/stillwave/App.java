package io.github.veki34715create.stillwave;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;

import com.yausername.youtubedl_android.YoutubeDL;

import java.net.HttpURLConnection;
import java.net.URL;

public class App extends Application {
    private static final long PROBE_TIMEOUT_MS = 3000;
    private static final long UPDATE_INTERVAL_MS = 24L * 60 * 60 * 1000;
    private static final long UPDATE_RETRY_MS = 60L * 60 * 1000;

    private static final String PREFS = "stillwave_ytdlp";
    private static final String KEY_LAST_ATTEMPT = "update_attempt_ms";
    private static final String KEY_LAST_SUCCESS = "update_success_ms";

    private static final Object UPDATE_LOCK = new Object();
    private static volatile boolean ready;
    private static volatile String initError;
    private static volatile boolean updateFinished;

    @Override
    public void onCreate() {
        super.onCreate();
        Thread t = new Thread(this::initYtDlp, "ytdlp-init");
        t.setDaemon(true);
        t.start();
    }

    private void initYtDlp() {
        try {
            YoutubeDL.getInstance().init(this);
        } catch (Throwable e) {
            initError = e.getMessage() == null ? e.toString() : e.getMessage();
            return;
        }
        ready = true;
        try {
            maybeUpdate(this);
        } catch (Throwable ignored) {
            // update is best-effort; keep the current yt-dlp
        } finally {
            synchronized (UPDATE_LOCK) {
                updateFinished = true;
                UPDATE_LOCK.notifyAll();
            }
        }
    }

    private static void maybeUpdate(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        long lastSuccess = prefs.getLong(KEY_LAST_SUCCESS, 0);
        long lastAttempt = prefs.getLong(KEY_LAST_ATTEMPT, 0);
        boolean due = lastSuccess == 0 || now - lastSuccess >= UPDATE_INTERVAL_MS;
        if (!due) return;
        if (lastAttempt > 0 && now - lastAttempt < UPDATE_RETRY_MS) return;
        prefs.edit().putLong(KEY_LAST_ATTEMPT, now).apply();
        if (!networkReachable()) return;
        try {
            YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel._STABLE);
            prefs.edit().putLong(KEY_LAST_SUCCESS, System.currentTimeMillis()).apply();
        } catch (Throwable ignored) {
            // fall back silently to the bundled/previous yt-dlp
        }
    }

    private static boolean networkReachable() {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://api.github.com/");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout((int) PROBE_TIMEOUT_MS);
            conn.setReadTimeout((int) PROBE_TIMEOUT_MS);
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("HEAD");
            conn.getResponseCode();
            return true;
        } catch (Throwable e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static boolean waitReady(long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (!ready && initError == null && System.currentTimeMillis() < end) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return ready;
    }

    static void waitUpdate(long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        synchronized (UPDATE_LOCK) {
            while (!updateFinished && initError == null) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) return;
                try {
                    UPDATE_LOCK.wait(Math.min(left, 250));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    static String initError() {
        return initError;
    }
}
