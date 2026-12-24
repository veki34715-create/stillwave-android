package io.github.veki34715create.stillwave;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.WindowInsets;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;

public class MainActivity extends Activity {
    private static final String TAG = "StillwaveWeb";
    private static final int FILE_REQUEST = 1001;
    private WebView web;
    private LocalServer server;
    private ValueCallback<Uri[]> filePathCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true);
        }
        web = new WebView(this);
        web.setBackgroundColor(Color.rgb(0x14, 0x14, 0x16));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        web.addJavascriptInterface(new Bridge(), "StillwaveAndroid");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                Log.i(TAG, "page started " + url);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                Log.i(TAG, "page finished " + url);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                Log.e(TAG, "load error " + request.getUrl() + " " + error.getErrorCode() + " " + error.getDescription());
                if (request.isForMainFrame()) {
                    showError("Could not reach the music engine (" + error.getErrorCode() + " " + error.getDescription() + ").");
                }
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request, android.webkit.WebResourceResponse errorResponse) {
                Log.e(TAG, "http error " + errorResponse.getStatusCode() + " " + request.getUrl());
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.i(TAG, m.message() + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
                return true;
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = callback;
                try {
                    String[] accept = params.getAcceptTypes();
                    String type = accept != null && accept.length > 0 && accept[0] != null ? accept[0].trim() : "";
                    if (type.isEmpty() || type.startsWith(".") || type.contains(",") || type.contains(" ")) type = "*/*";
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType(type);
                    startActivityForResult(Intent.createChooser(intent, "Choose a file"), FILE_REQUEST);
                    return true;
                } catch (Throwable e) {
                    Log.e(TAG, "file chooser failed", e);
                    filePathCallback = null;
                    return false;
                }
            }
        });
        setContentView(web);
        if (Build.VERSION.SDK_INT >= 35) EdgeToEdge.apply(web);

        try {
            File cache = new File(getCacheDir(), "audio");
            Audio audio = new Audio(cache, new YtDlpResolver());
            server = new LocalServer(this::asset, audio);
            server.start();
            web.loadUrl("http://127.0.0.1:" + server.port() + "/");
        } catch (Throwable e) {
            String msg = String.valueOf(e.getMessage()).replace("<", "&lt;").replace(">", "&gt;");
            web.loadData("<html><body style='background:#000;color:#fff;font-family:sans-serif;padding:24px'><h2>Stillwave could not start</h2><p>" + msg + "</p></body></html>", "text/html", "utf-8");
            return;
        }
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
    }

    private final class Bridge {
        @JavascriptInterface
        public void setPlaying(final boolean playing, final String title, final String artist) {
            runOnUiThread(() -> updatePlayback(playing, title, artist));
        }

        @JavascriptInterface
        public void retry() {
            runOnUiThread(() -> {
                if (server != null) web.loadUrl("http://127.0.0.1:" + server.port() + "/");
            });
        }
    }

    private void updatePlayback(boolean playing, String title, String artist) {
        try {
            if (playing) {
                Intent intent = new Intent(this, PlaybackService.class)
                    .putExtra(PlaybackService.EXTRA_TITLE, title == null ? "" : title)
                    .putExtra(PlaybackService.EXTRA_ARTIST, artist == null ? "" : artist);
                if (PlaybackService.running) {
                    intent.setAction(PlaybackService.ACTION_UPDATE);
                    startService(intent);
                } else {
                    intent.setAction(PlaybackService.ACTION_START);
                    startForegroundService(intent);
                }
            } else if (PlaybackService.running) {
                stopService(new Intent(this, PlaybackService.class));
            }
        } catch (Throwable e) {
            Log.w(TAG, "playback service update failed", e);
        }
    }

    private static final class EdgeToEdge {
        static void apply(WebView web) {
            web.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
            web.requestApplyInsets();
        }
    }

    private void showError(String msg) {
        String html = "<html><body style='background:#141416;color:#fafafa;font-family:sans-serif;padding:24px;line-height:1.5'>"
            + "<h2>Stillwave could not load</h2><p>" + msg + "</p>"
            + "<p><button style='padding:12px 20px;font-size:16px;border-radius:8px;border:0;background:#ff5575;color:#141416' onclick='StillwaveAndroid.retry()'>Try again</button></p>"
            + "</body></html>";
        web.post(() -> web.loadDataWithBaseURL("http://127.0.0.1:" + server.port() + "/", html, "text/html", "utf-8", null));
    }

    private byte[] asset(String path) {
        try (InputStream in = getAssets().open("dist/" + path)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == FILE_REQUEST) {
            if (filePathCallback != null) {
                Uri[] result = null;
                if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                    result = new Uri[]{data.getData()};
                }
                filePathCallback.onReceiveValue(result);
                filePathCallback = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        stopService(new Intent(this, PlaybackService.class));
        if (server != null) server.stop();
        super.onDestroy();
    }
}
