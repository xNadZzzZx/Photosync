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
    private MediaPlayer mp, stream;
    private dev.photosync.app.NasVideoSource source;
    private boolean streaming, resumed;
    private int resumeAt, generation, quality;
    private TextView qualityBtn;
    private Runnable reload;
    private static final String[] QUALITIES = dev.photosync.app.core.StreamQuality.LABELS;

    private void chooseQuality() {
        new android.app.AlertDialog.Builder(this).setTitle("Quality for this video")
                .setSingleChoiceItems(QUALITIES, quality, (dialog, i) -> {
                    dialog.dismiss();
                    switchQuality(i);
                }).show();
    }

    private void switchQuality(int i) {
        quality = i;
        if (mp != null) resumeAt = position();
        releaseStream();
        if (reload != null) reload.run();
    }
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
                    int pos = position(), dur = Math.max(1, duration());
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
        String online = getIntent().getStringExtra("nasVideo");
        streaming = online != null;
        video = new VideoView(this);
        if (streaming) {
            video.setVisibility(View.GONE);
            android.view.SurfaceView surface = new android.view.SurfaceView(this);
            root.addView(surface, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
            surface.getHolder().addCallback(new android.view.SurfaceHolder.Callback() {
                @Override public void surfaceCreated(android.view.SurfaceHolder holder) {
                    reload = () -> startStream(online, holder, surface, root);
                    reload.run();
                }
                @Override public void surfaceChanged(android.view.SurfaceHolder holder, int format, int w, int h) {}
                @Override public void surfaceDestroyed(android.view.SurfaceHolder holder) { reload = null; releaseStream(); }
            });
        } else root.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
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
        if (streaming) {
            quality = dev.photosync.app.Prefs.get(this).getInt("stream_quality", 0);
            qualityBtn = add(row, "Quality", v -> chooseQuality());
        }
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
                if (user) { seekTo(p); time.setText(fmt(p) + " / " + fmt(duration())); }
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
        if (streaming) time.setText("Buffering…");
        main.post(tick);
    }

    private void startStream(String path, android.view.SurfaceHolder holder, android.view.SurfaceView view,
                             FrameLayout root) {
        dev.photosync.app.Offload.Row row = dev.photosync.app.Offload.get(this).row(path);
        if (row == null || row.nasId == null) { finish(); return; }
        int request = ++generation, setting = quality;
        qualityBtn.setText(QUALITIES[setting] + " …");
        time.setText("Buffering…");
        new Thread(() -> {
            try {
                dev.photosync.app.NasVideoSource opened =
                        dev.photosync.app.NasVideoSource.open(getApplicationContext(), row, setting);
                main.post(() -> {
                    if (generation != request || isFinishing() || isDestroyed()) { opened.close(); return; }
                    source = opened;
                    qualityBtn.setText((setting == 0 ? "Auto · " : "") + QUALITIES[opened.quality]);
                    prepareStream(holder, view, root);
                });
            } catch (Exception ex) {
                main.post(() -> {
                    if (generation != request || isFinishing() || isDestroyed()) return;
                    time.setText("Unavailable");
                    qualityBtn.setText("Quality");
                    new android.app.AlertDialog.Builder(this).setTitle("Stream unavailable")
                            .setMessage("Check the NAS connection or choose another quality. The original can use more data.")
                            .setPositiveButton("Play original", (d, i) -> switchQuality(1))
                            .setNeutralButton("Quality", (d, i) -> chooseQuality())
                            .setNegativeButton("Close", (d, i) -> finish()).show();
                });
            }
        }, "PhotoSync quality").start();
    }

    private void prepareStream(android.view.SurfaceHolder holder, android.view.SurfaceView view, FrameLayout root) {
        MediaPlayer player = stream = new MediaPlayer();
        player.setDisplay(holder);
        player.setOnPreparedListener(p -> {
            if (stream != p) return;
            mp = p;
            int w = p.getVideoWidth(), h = p.getVideoHeight();
            if (w > 0 && h > 0 && root.getWidth() > 0 && root.getHeight() > 0) {
                double scale = Math.min((double) root.getWidth()/w, (double) root.getHeight()/h);
                view.setLayoutParams(new FrameLayout.LayoutParams((int)(w*scale), (int)(h*scale), Gravity.CENTER));
            }
            if (resumeAt > 0) p.seekTo(resumeAt, MediaPlayer.SEEK_CLOSEST);
            if (muted) p.setVolume(0, 0);
            if (resumed) { p.start(); applySpeed(); playBtn.setText("❚❚"); }
        });
        player.setOnCompletionListener(p -> playBtn.setText("▶"));
        player.setOnErrorListener((p, what, extra) -> {
            if (stream == p) streamFailed();
            return true;
        });
        try {
            player.setDataSource(source);
            player.prepareAsync();
        } catch (Exception e) { streamFailed(); }
    }

    private void streamFailed() {
        mp = null;
        Toast.makeText(this, "Cannot stream this video. Check the NAS connection or use Keep on device.",
                Toast.LENGTH_LONG).show();
        finish();
    }

    private void releaseStream() {
        generation++;
        if (stream == null) return;
        MediaPlayer old = stream;
        stream = null;
        mp = null;
        source.close();
        new Thread(old::release, "PhotoSync release player").start();
    }

    @Override protected void onResume() { super.onResume(); resumed = true; }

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

    private int position() { return streaming ? (mp == null ? 0 : mp.getCurrentPosition()) : video.getCurrentPosition(); }
    private int duration() { return streaming ? (mp == null ? 0 : mp.getDuration()) : video.getDuration(); }
    private boolean playing() { return streaming ? mp != null && mp.isPlaying() : video.isPlaying(); }
    private void pausePlayback() { if (streaming) mp.pause(); else video.pause(); }

    private void togglePlay() {
        if (streaming && mp == null) return;
        if (playing()) { pausePlayback(); playBtn.setText("▶"); }
        else { if (streaming) mp.start(); else video.start(); applySpeed(); playBtn.setText("❚❚"); }
    }

    private void seekTo(int ms) {
        if (mp != null) mp.seekTo(ms, MediaPlayer.SEEK_CLOSEST); else video.seekTo(ms);
    }

    private void jump(int ms) { seekTo(Math.max(0, Math.min(duration(), position() + ms))); }

    /** One frame back/forward (videos are usually 30 frames a second). */
    private void frame(int dir) {
        if (playing()) { pausePlayback(); playBtn.setText("▶"); }
        jump(dir * 34);
    }

    private void nextSpeed() {
        speedIdx = (speedIdx + 1) % SPEEDS.length;
        float sp = SPEEDS[speedIdx];
        speedBtn.setText((sp == (int) sp ? String.valueOf((int) sp) : String.valueOf(sp)) + "×");
        applySpeed();
    }

    private void applySpeed() {
        if (mp == null || !playing()) return;     // setting a speed would also start playback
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
        if (streaming) {
            Toast.makeText(this, "Keep this video on the device before saving frames", Toast.LENGTH_SHORT).show();
            return;
        }
        int pos = position();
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
        resumed = false;
        if (streaming && mp != null) resumeAt = position();
        super.onPause();
        if (playing()) { pausePlayback(); playBtn.setText("▶"); }
    }

    @Override protected void onDestroy() {
        main.removeCallbacks(tick);
        if (streaming) releaseStream(); else video.stopPlayback();
        super.onDestroy();
    }
}
