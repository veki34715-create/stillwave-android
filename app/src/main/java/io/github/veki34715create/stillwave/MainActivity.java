package io.github.veki34715create.stillwave;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.webkit.ConsoleMessage;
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
    private WebView web;
    private LocalServer server;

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
        s.setAllowContentAccess(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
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
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.i(TAG, m.message() + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
                return true;
            }
        });
        setContentView(web);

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
        startForegroundService(new Intent(this, PlaybackService.class));
    }

    private void showError(String msg) {
        String html = "<html><body style='background:#141416;color:#fafafa;font-family:sans-serif;padding:24px;line-height:1.5'>"
            + "<h2>Stillwave could not load</h2><p>" + msg + "</p>"
            + "<p><button style='padding:12px 20px;font-size:16px;border-radius:8px;border:0;background:#ff5575;color:#141416' onclick='location.href=&quot;/&quot;'>Try again</button></p>"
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
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (server != null) server.stop();
        super.onDestroy();
    }
}
