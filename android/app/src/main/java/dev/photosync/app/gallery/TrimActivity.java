package dev.photosync.app.gallery;

import android.app.Activity;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.*;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.Locale;

/** Cut the start and end off a video. Saved as a copy, without re-encoding (no quality loss). */
public class TrimActivity extends Activity {
    private File file;
    private VideoView video;
    private SeekBar from, to;
    private TextView info;
    private int duration;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable stopAtEnd = new Runnable() {
        @Override public void run() {
            if (video.isPlaying() && video.getCurrentPosition() >= to.getProgress()) video.pause();
            main.postDelayed(this, 100);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        file = new File(getIntent().getStringExtra("path"));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.setFitsSystemWindows(true);
        LinearLayout bar = new LinearLayout(this);
        bar.addView(white(Ui.action(this, "✕ Cancel", v -> finish())));
        bar.addView(new android.view.View(this), new LinearLayout.LayoutParams(0, 1, 1));
        TextView save = Ui.action(this, "Save copy", v -> save());
        save.setTextColor(Ui.ACCENT);
        bar.addView(save);
        root.addView(bar);
        video = new VideoView(this);
        FrameLayout vb = new FrameLayout(this);
        vb.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        root.addView(vb, new LinearLayout.LayoutParams(-1, 0, 1));
        info = white(Ui.label(this, "", 14, Color.WHITE, false));
        info.setGravity(Gravity.CENTER);
        root.addView(info);
        from = new SeekBar(this);
        to = new SeekBar(this);
        root.addView(white(Ui.label(this, "  Start", 13, Color.WHITE, false)));
        root.addView(from);
        root.addView(white(Ui.label(this, "  End", 13, Color.WHITE, false)));
        root.addView(to);
        root.addView(white(Ui.action(this, "▶ Play selection", v -> { video.seekTo(from.getProgress()); video.start(); })));
        setContentView(root);

        video.setVideoPath(file.getPath());
        video.setOnPreparedListener(p -> {
            duration = video.getDuration();
            from.setMax(duration); to.setMax(duration);
            from.setProgress(0); to.setProgress(duration);
            label();
        });
        SeekBar.OnSeekBarChangeListener l = new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (!user) return;
                if (s == from && p > to.getProgress() - 500) from.setProgress(Math.max(0, to.getProgress() - 500));
                if (s == to && p < from.getProgress() + 500) to.setProgress(Math.min(duration, from.getProgress() + 500));
                video.seekTo(s.getProgress());
                label();
            }
            public void onStartTrackingTouch(SeekBar s) { video.pause(); }
            public void onStopTrackingTouch(SeekBar s) {}
        };
        from.setOnSeekBarChangeListener(l);
        to.setOnSeekBarChangeListener(l);
        main.post(stopAtEnd);
    }

    private TextView white(TextView t) { t.setTextColor(Color.WHITE); return t; }

    private static String fmt(int ms) {
        return String.format(Locale.ROOT, "%d:%02d.%d", ms / 60000, ms / 1000 % 60, ms / 100 % 10);
    }

    private void label() {
        info.setText(fmt(from.getProgress()) + "  →  " + fmt(to.getProgress()) + "   (" + fmt(to.getProgress() - from.getProgress()) + ")");
    }

    private void save() {
        long startUs = from.getProgress() * 1000L, endUs = to.getProgress() * 1000L;
        Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String msg;
            String base = file.getName().replaceAll("\\.[^.]+$", "");
            File out = new File(file.getParentFile(), base + "_trim.mp4");
            for (int i = 2; out.exists(); i++) out = new File(file.getParentFile(), base + "_trim" + i + ".mp4");
            try {
                trim(file, out, startUs, endUs);
                MediaScannerConnection.scanFile(this, new String[]{out.getPath()}, null, null);
                msg = "Saved " + out.getName();
            } catch (Exception e) {
                out.delete();
                msg = "Could not trim this video: " + e.getMessage();
            }
            String m = msg;
            main.post(() -> { Toast.makeText(this, m, Toast.LENGTH_LONG).show(); finish(); });
        }).start();
    }

    /** Copies the samples between start and end into a new MP4 (starting at the keyframe before start). */
    static void trim(File in, File out, long startUs, long endUs) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(in.getPath());
        MediaMuxer mux = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        r.setDataSource(in.getPath());
        String rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
        r.release();
        if (rot != null) mux.setOrientationHint(Integer.parseInt(rot));
        int n = ex.getTrackCount();
        int[] map = new int[n];
        int maxSize = 1 << 20;
        for (int i = 0; i < n; i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime == null || !(mime.startsWith("video/") || mime.startsWith("audio/"))) { map[i] = -1; continue; }
            ex.selectTrack(i);
            map[i] = mux.addTrack(f);
            if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) maxSize = Math.max(maxSize, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
        }
        ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        mux.start();
        ByteBuffer buf = ByteBuffer.allocate(maxSize);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long first = -1;
        while (true) {
            int size = ex.readSampleData(buf, 0);
            if (size < 0) break;
            long t = ex.getSampleTime();
            if (t > endUs) break;
            int track = ex.getSampleTrackIndex();
            if (map[track] >= 0) {
                if (first < 0) first = t;
                info.set(0, size, Math.max(0, t - first), (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                mux.writeSampleData(map[track], buf, info);
            }
            ex.advance();
        }
        mux.stop();
        mux.release();
        ex.release();
    }

    @Override protected void onDestroy() { main.removeCallbacks(stopAtEnd); video.stopPlayback(); super.onDestroy(); }
}
