package dev.photosync.app.gallery;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Locale;

/**
 * Video player: play/pause, ±10 s, frame by frame, speed (0.25×–2×), mute, and save the
 * current frame as a photo next to the video.
 */
public class PlayerActivity extends Activity {
    private static final float[] SPEEDS = {0.25f, 0.5f, 1f, 1.5f, 2f};
    private VideoView video;
    private MediaPlayer mp;
    private SeekBar seek;
    private TextView time, playBtn, speedBtn, muteBtn;
    private LinearLayout controls;
    private int speedIdx = 2;
    private boolean muted, loop, dragging;
    private File file;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (mp != null && !dragging) {
                try {
                    int pos = video.getCurrentPosition(), dur = Math.max(1, video.getDuration());
                    seek.setMax(dur);
                    seek.setProgress(pos);
                    time.setText(fmt(pos) + " / " + fmt(dur));
                } catch (IllegalStateException ignored) {}
            }
            main.postDelayed(this, 200);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        String path = getIntent().getStringExtra("path");
        file = path == null ? null : new File(path);
        Uri uri = getIntent().getData();
        loop = getIntent().getBooleanExtra("loop", false);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        video = new VideoView(this);
        root.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        root.setOnClickListener(v -> toggleControls());

        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setBackgroundColor(0xAA000000);
        controls.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 26));
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        time = white(Ui.label(this, "0:00 / 0:00", 13, Color.WHITE, false));
        seek = new SeekBar(this);
        top.addView(seek, new LinearLayout.LayoutParams(0, -2, 1));
        top.addView(time);
        controls.addView(top);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER);
        add(row, "‹ Back", v -> finish());
        add(row, "−10s", v -> jump(-10000));
        add(row, "◀ frame", v -> frame(-1));
        playBtn = add(row, "❚❚", v -> togglePlay());
        add(row, "frame ▶", v -> frame(1));
        add(row, "+10s", v -> jump(10000));
        speedBtn = add(row, "1×", v -> nextSpeed());
        muteBtn = add(row, "🔊", v -> toggleMute());
        add(row, "Save frame", v -> saveFrame());
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(this);
        hs.addView(row);
        controls.addView(hs);
        root.addView(controls, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        setContentView(root);

        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (user) { seekTo(p); time.setText(fmt(p) + " / " + fmt(video.getDuration())); }
            }
            public void onStartTrackingTouch(SeekBar s) { dragging = true; }
            public void onStopTrackingTouch(SeekBar s) { dragging = false; }
        });
        video.setOnPreparedListener(p -> {
            mp = p;
            p.setLooping(loop);
            applySpeed();
            if (muted) p.setVolume(0, 0);
            video.start();
            playBtn.setText("❚❚");
        });
        video.setOnCompletionListener(p -> playBtn.setText("▶"));
        video.setOnErrorListener((p, w, e) -> { Toast.makeText(this, "Can't play this video", Toast.LENGTH_SHORT).show(); return true; });
        if (uri != null) video.setVideoURI(uri); else if (file != null) video.setVideoPath(file.getPath());
        main.post(tick);
    }

    private TextView white(TextView t) { t.setTextColor(Color.WHITE); return t; }

    private TextView add(LinearLayout row, String s, View.OnClickListener l) {
        TextView t = white(Ui.action(this, s, l));
        t.setTextSize(15);
        row.addView(t);
        return t;
    }

    private static String fmt(int ms) {
        int s = ms / 1000;
        return s >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    private void togglePlay() {
        if (video.isPlaying()) { video.pause(); playBtn.setText("▶"); }
        else { video.start(); applySpeed(); playBtn.setText("❚❚"); }
    }

    private void seekTo(int ms) {
        if (mp != null) mp.seekTo(ms, MediaPlayer.SEEK_CLOSEST); else video.seekTo(ms);
    }

    private void jump(int ms) { seekTo(Math.max(0, Math.min(video.getDuration(), video.getCurrentPosition() + ms))); }

    /** One frame back/forward (videos are usually 30 frames a second). */
    private void frame(int dir) {
        if (video.isPlaying()) { video.pause(); playBtn.setText("▶"); }
        jump(dir * 34);
    }

    private void nextSpeed() {
        speedIdx = (speedIdx + 1) % SPEEDS.length;
        float sp = SPEEDS[speedIdx];
        speedBtn.setText((sp == (int) sp ? String.valueOf((int) sp) : String.valueOf(sp)) + "×");
        applySpeed();
    }

    private void applySpeed() {
        if (mp == null || !video.isPlaying()) return;     // setting a speed would also start playback
        try { mp.setPlaybackParams(mp.getPlaybackParams().setSpeed(SPEEDS[speedIdx])); } catch (Exception ignored) {}
    }

    private void toggleMute() {
        muted = !muted;
        if (mp != null) mp.setVolume(muted ? 0 : 1, muted ? 0 : 1);
        muteBtn.setText(muted ? "🔇" : "🔊");
    }

    private void toggleControls() {
        boolean show = controls.getVisibility() != View.VISIBLE;
        controls.setVisibility(show ? View.VISIBLE : View.GONE);
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            if (show) c.show(WindowInsets.Type.systemBars());
            else { c.hide(WindowInsets.Type.systemBars()); c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE); }
        }
    }

    /** Saves the frame on screen as a JPEG next to the video (or in Pictures for motion photos). */
    private void saveFrame() {
        int pos = video.getCurrentPosition();
        new Thread(() -> {
            String msg;
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            try {
                if (file != null) r.setDataSource(file.getPath()); else r.setDataSource(this, getIntent().getData());
                Bitmap bmp = r.getFrameAtTime(pos * 1000L, MediaMetadataRetriever.OPTION_CLOSEST);
                if (bmp == null) throw new IllegalStateException("no frame");
                File dir = getIntent().getStringExtra("saveDir") != null ? new File(getIntent().getStringExtra("saveDir"))
                        : file != null ? file.getParentFile() : new File(dev.photosync.app.Prefs.storage(), "Pictures");
                String base = file != null ? file.getName().replaceAll("\\.[^.]+$", "") : "video";
                File out = new File(dir, base + "_frame_" + fmt(pos).replace(':', '-') + ".jpg");
                for (int i = 1; out.exists(); i++) out = new File(dir, base + "_frame_" + fmt(pos).replace(':', '-') + "_" + i + ".jpg");
                try (FileOutputStream o = new FileOutputStream(out)) { bmp.compress(Bitmap.CompressFormat.JPEG, 95, o); }
                MediaScannerConnection.scanFile(this, new String[]{out.getPath()}, null, null);
                msg = "Saved " + out.getName();
            } catch (Exception e) {
                msg = "Could not save the frame";
            } finally {
                try { r.release(); } catch (Exception ignored) {}
            }
            String m = msg;
            main.post(() -> Toast.makeText(this, m, Toast.LENGTH_SHORT).show());
        }).start();
    }

    @Override protected void onPause() {
        super.onPause();
        if (video.isPlaying()) { video.pause(); playBtn.setText("▶"); }
    }

    @Override protected void onDestroy() {
        main.removeCallbacks(tick);
        video.stopPlayback();
        super.onDestroy();
    }
}
