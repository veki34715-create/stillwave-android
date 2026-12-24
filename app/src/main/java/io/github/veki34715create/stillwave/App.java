package io.github.veki34715create.stillwave;

import android.app.Application;

import com.yausername.youtubedl_android.YoutubeDL;

public class App extends Application {
    private static volatile boolean ready;
    private static volatile String initError;

    @Override
    public void onCreate() {
        super.onCreate();
        new Thread(() -> {
            try {
                YoutubeDL.getInstance().init(this);
                ready = true;
            } catch (Throwable e) {
                initError = e.getMessage() == null ? e.toString() : e.getMessage();
            }
        }, "ytdlp-init").start();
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

    static String initError() {
        return initError;
    }
}
