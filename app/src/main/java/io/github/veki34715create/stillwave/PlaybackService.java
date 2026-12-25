package io.github.veki34715create.stillwave;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class PlaybackService extends Service {
    static final String ACTION_START = "io.github.veki34715create.stillwave.START";
    static final String ACTION_UPDATE = "io.github.veki34715create.stillwave.UPDATE";
    static final String ACTION_POSITION = "io.github.veki34715create.stillwave.POSITION";
    static final String ACTION_REMOTE = "io.github.veki34715create.stillwave.REMOTE";
    static final String EXTRA_TITLE = "title";
    static final String EXTRA_ARTIST = "artist";
    static final String EXTRA_ARTWORK = "artwork";
    static final String EXTRA_PLAYING = "playing";
    static final String EXTRA_DURATION = "duration";
    static final String EXTRA_POSITION = "position";
    static final String EXTRA_CMD = "cmd";
    static final String EXTRA_ARG = "arg";
    static volatile boolean running;

    private static final String TAG = "StillwavePlayback";
    private static final String CHANNEL_ID = "playback";
    private static final int NOTIFICATION_ID = 1;
    private static final long STEP_MS = 15000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private ExecutorService artLoader;
    private MediaSession session;
    private PowerManager.WakeLock lock;

    private boolean playing;
    private String title = "";
    private String artist = "";
    private String artworkUrl = "";
    private Bitmap artwork;
    private long durationMs;
    private long positionMs;
    private long positionAt;
    private boolean foreground;

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.channel_desc));
        channel.setShowBadge(false);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(channel);
        artLoader = Executors.newSingleThreadExecutor();

        session = new MediaSession(this, "Stillwave");
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        session.setSessionActivity(open);
        session.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                sendCommand("play");
            }

            @Override
            public void onPause() {
                sendCommand("pause");
            }

            @Override
            public void onStop() {
                sendCommand("pause");
            }

            @Override
            public void onSkipToNext() {
                sendCommand("next");
            }

            @Override
            public void onSkipToPrevious() {
                sendCommand("prev");
            }

            @Override
            public void onSeekTo(long pos) {
                sendCommand("seek", pos / 1000.0);
            }

            @Override
            public void onFastForward() {
                sendCommand("forward");
            }

            @Override
            public void onRewind() {
                sendCommand("back");
            }

            @Override
            public void onCustomAction(String action, android.os.Bundle extras) {
                if (action == null) return;
                if (action.equals("FORWARD")) sendCommand("forward");
                else if (action.equals("REWIND")) sendCommand("back");
            }
        });
        session.setActive(true);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String action = intent.getAction();
            if (ACTION_POSITION.equals(action)) {
                applyPosition(intent);
                return startMode();
            }
            String t = intent.getStringExtra(EXTRA_TITLE);
            String a = intent.getStringExtra(EXTRA_ARTIST);
            String art = intent.getStringExtra(EXTRA_ARTWORK);
            if (t != null) title = t;
            if (a != null) artist = a;
            if (intent.hasExtra(EXTRA_PLAYING)) playing = intent.getBooleanExtra(EXTRA_PLAYING, playing);
            if (intent.hasExtra(EXTRA_DURATION)) durationMs = Math.max(0, intent.getLongExtra(EXTRA_DURATION, durationMs));
            if (intent.hasExtra(EXTRA_POSITION)) {
                positionMs = Math.max(0, intent.getLongExtra(EXTRA_POSITION, positionMs));
                positionAt = SystemClock.elapsedRealtime();
            }
            if (art != null && !art.equals(artworkUrl)) {
                artworkUrl = art;
                artwork = null;
                loadArtwork(art);
            }
        }
        try {
            updateSession(false);
            Notification notification = buildNotification();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            foreground = true;
        } catch (Throwable e) {
            Log.w(TAG, "startForeground failed", e);
            stopSelf();
            return START_NOT_STICKY;
        }
        running = true;
        ensureLock();
        return startMode();
    }

    private int startMode() {
        return START_NOT_STICKY;
    }

    private void applyPosition(Intent intent) {
        if (intent.hasExtra(EXTRA_POSITION)) {
            positionMs = Math.max(0, intent.getLongExtra(EXTRA_POSITION, positionMs));
            positionAt = SystemClock.elapsedRealtime();
        }
        if (intent.hasExtra(EXTRA_DURATION)) durationMs = Math.max(0, intent.getLongExtra(EXTRA_DURATION, durationMs));
        updateSession(false);
    }

    private void ensureLock() {
        if (lock == null) {
            PowerManager pm = getSystemService(PowerManager.class);
            lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "stillwave:playback");
            lock.setReferenceCounted(false);
        }
        if (playing && !lock.isHeld()) lock.acquire();
        else if (!playing && lock.isHeld()) lock.release();
    }

    private void loadArtwork(final String url) {
        if (url == null || url.isEmpty()) return;
        artLoader.execute(() -> {
            Bitmap bitmap = fetchArtwork(url);
            if (bitmap == null) return;
            main.post(() -> {
                if (!url.equals(artworkUrl)) return;
                artwork = bitmap;
                updateSession(true);
            });
        });
    }

    private static Bitmap fetchArtwork(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (c.getResponseCode() / 100 != 2) return null;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bo.write(buf, 0, n);
                    if (bo.size() > 4_000_000) return null;
                }
            }
            byte[] data = bo.toByteArray();
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, opts);
            int max = Math.max(opts.outWidth, opts.outHeight);
            int sample = 1;
            while (max / sample > 768) sample *= 2;
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(data, 0, data.length, opts);
        } catch (Throwable e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private long currentPosition() {
        if (!playing) return Math.max(0, positionMs);
        long pos = positionMs + (SystemClock.elapsedRealtime() - positionAt);
        if (durationMs > 0) pos = Math.min(pos, durationMs);
        return Math.max(0, pos);
    }

    private void updateSession(boolean notify) {
        if (session == null) return;
        MediaMetadata.Builder meta = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs);
        if (artwork != null) {
            meta.putBitmap(MediaMetadata.METADATA_KEY_ART, artwork)
                    .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artwork);
        }
        if (artworkUrl != null && !artworkUrl.isEmpty()) meta.putString(MediaMetadata.METADATA_KEY_ART_URI, artworkUrl);
        try {
            session.setMetadata(meta.build());
        } catch (Throwable e) {
            Log.w(TAG, "metadata failed", e);
        }
        PlaybackState.Builder state = new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_STOP | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO
                        | PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        currentPosition(), playing ? 1f : 0f);
        try {
            state.addCustomAction(new PlaybackState.CustomAction.Builder("REWIND", "Back 15 seconds",
                    android.R.drawable.ic_media_rew).build());
            state.addCustomAction(new PlaybackState.CustomAction.Builder("FORWARD", "Forward 15 seconds",
                    android.R.drawable.ic_media_ff).build());
        } catch (Throwable ignored) {}
        try {
            session.setPlaybackState(state.build());
        } catch (Throwable e) {
            Log.w(TAG, "playback state failed", e);
        }
        if (notify && foreground) {
            try {
                NotificationManager nm = getSystemService(NotificationManager.class);
                nm.notify(NOTIFICATION_ID, buildNotification());
            } catch (Throwable e) {
                Log.w(TAG, "notify failed", e);
            }
        }
    }

    private PendingIntent commandIntent(String cmd, int requestCode) {
        Intent intent = new Intent(ACTION_REMOTE)
                .setPackage(getPackageName())
                .putExtra(EXTRA_CMD, cmd);
        return PendingIntent.getBroadcast(this, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification.Action action(int icon, String label, String cmd, int requestCode) {
        return new Notification.Action.Builder(
                Icon.createWithResource(this, icon),
                label,
                commandIntent(cmd, requestCode)
        ).build();
    }

    private Notification buildNotification() {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.MediaStyle style = new Notification.MediaStyle()
                .setMediaSession(session.getSessionToken())
                .setShowActionsInCompactView(0, 2, 4);
        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title.isEmpty() ? getString(R.string.notification_title) : title)
                .setContentText(artist.isEmpty() ? getString(R.string.notification_text) : artist)
                .setContentIntent(open)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setOngoing(playing)
                .setStyle(style)
                .addAction(action(android.R.drawable.ic_media_previous, "Previous", "prev", 1))
                .addAction(action(android.R.drawable.ic_media_rew, "Back 15 seconds", "back", 2))
                .addAction(action(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        playing ? "Pause" : "Play", "toggle", 3))
                .addAction(action(android.R.drawable.ic_media_ff, "Forward 15 seconds", "forward", 4))
                .addAction(action(android.R.drawable.ic_media_next, "Next", "next", 5));
        if (artwork != null) b.setLargeIcon(artwork);
        return b.build();
    }

    private void sendCommand(String cmd) {
        sendCommand(cmd, null);
    }

    private void sendCommand(String cmd, Double arg) {
        Intent intent = new Intent(ACTION_REMOTE)
                .setPackage(getPackageName())
                .putExtra(EXTRA_CMD, cmd);
        if (arg != null) intent.putExtra(EXTRA_ARG, arg);
        sendBroadcast(intent);
    }

    @Override
    public void onDestroy() {
        running = false;
        foreground = false;
        if (session != null) {
            try {
                session.setActive(false);
                session.release();
            } catch (Throwable ignored) {}
            session = null;
        }
        if (artLoader != null) artLoader.shutdownNow();
        if (lock != null && lock.isHeld()) lock.release();
        stopForeground(true);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(NOTIFICATION_ID);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
