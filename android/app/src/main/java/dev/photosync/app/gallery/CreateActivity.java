package dev.photosync.app.gallery;

import android.app.Activity;
import android.graphics.*;
import android.media.MediaScannerConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.*;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.*;

import dev.photosync.app.Prefs;
import dev.photosync.app.core.GifEncoder;

/**
 * Makes a collage (2–6 photos in one picture) or an animated GIF (2–40 photos) from the
 * selected photos. Results go to Pictures/Collages or Pictures/GIFs.
 */
public class CreateActivity extends Activity {
    public static List<MediaRepo.Media> picked = new ArrayList<>();
    private final List<MediaRepo.Media> items = new ArrayList<>(picked);
    private final List<Bitmap> bitmaps = new ArrayList<>();
    private boolean gif;
    private ImageView preview;
    private int layout, gap = 12, speed = 1;
    private boolean dark;
    private final Handler main = new Handler(Looper.getMainLooper());
    private static final int[] SPEEDS_CS = {25, 50, 100, 200};
    private static final String[] SPEED_NAMES = {"Fast", "Normal", "Slow", "Very slow"};

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        Ui.window(this);
        gif = "gif".equals(getIntent().getStringExtra("kind"));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.bg(this));
        root.setFitsSystemWindows(true);
        TextView title = Ui.label(this, gif ? "‹  New GIF" : "‹  New collage", 22, Ui.text(this), true);
        title.setOnClickListener(v -> finish());
        LinearLayout bar = Ui.topBar(this, title);
        TextView save = Ui.action(this, "Save", v -> save());
        save.setTextColor(Ui.ACCENT);
        bar.addView(save);
        root.addView(bar);
        preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(preview, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout opts = new LinearLayout(this);
        opts.setGravity(Gravity.CENTER);
        if (gif) {
            for (int i = 0; i < SPEED_NAMES.length; i++) {
                int k = i;
                opts.addView(Ui.action(this, SPEED_NAMES[i], v -> { speed = k; render(); }));
            }
        } else {
            opts.addView(Ui.action(this, "Next layout", v -> { layout++; render(); }));
            opts.addView(Ui.action(this, "Border", v -> { gap = gap == 0 ? 12 : gap == 12 ? 30 : 0; render(); }));
            opts.addView(Ui.action(this, "Black / white", v -> { dark = !dark; render(); }));
        }
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.addView(opts);
        root.addView(hs);
        setContentView(root);
        new Thread(() -> {
            for (MediaRepo.Media m : items) {
                try {
                    bitmaps.add(ImageDecoder.decodeBitmap(ImageDecoder.createSource(m.file), (d, info, src) -> {
                        d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                        int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                        float f = Math.min(1f, (gif ? 640f : 1600f) / Math.max(w, h));
                        if (f < 1f) d.setTargetSize(Math.max(1, Math.round(w * f)), Math.max(1, Math.round(h * f)));
                    }));
                } catch (Exception ignored) {}
            }
            main.post(this::render);
        }).start();
    }

    // ------------------------------------------------------------------ collage
    /** Cell layouts (left, top, right, bottom as fractions) for 2..6 photos. */
    private static float[][][] layouts(int n) {
        switch (n) {
            case 2: return new float[][][]{
                    {{0, 0, .5f, 1}, {.5f, 0, 1, 1}},
                    {{0, 0, 1, .5f}, {0, .5f, 1, 1}}};
            case 3: return new float[][][]{
                    {{0, 0, .5f, 1}, {.5f, 0, 1, .5f}, {.5f, .5f, 1, 1}},
                    {{0, 0, 1, .5f}, {0, .5f, .5f, 1}, {.5f, .5f, 1, 1}},
                    {{0, 0, 1 / 3f, 1}, {1 / 3f, 0, 2 / 3f, 1}, {2 / 3f, 0, 1, 1}}};
            case 4: return new float[][][]{
                    {{0, 0, .5f, .5f}, {.5f, 0, 1, .5f}, {0, .5f, .5f, 1}, {.5f, .5f, 1, 1}},
                    {{0, 0, 1, .6f}, {0, .6f, 1 / 3f, 1}, {1 / 3f, .6f, 2 / 3f, 1}, {2 / 3f, .6f, 1, 1}}};
            case 5: return new float[][][]{
                    {{0, 0, .5f, .5f}, {.5f, 0, 1, .5f}, {0, .5f, 1 / 3f, 1}, {1 / 3f, .5f, 2 / 3f, 1}, {2 / 3f, .5f, 1, 1}},
                    {{0, 0, .6f, 1}, {.6f, 0, 1, .25f}, {.6f, .25f, 1, .5f}, {.6f, .5f, 1, .75f}, {.6f, .75f, 1, 1}}};
            default: return new float[][][]{
                    {{0, 0, 1 / 3f, .5f}, {1 / 3f, 0, 2 / 3f, .5f}, {2 / 3f, 0, 1, .5f}, {0, .5f, 1 / 3f, 1}, {1 / 3f, .5f, 2 / 3f, 1}, {2 / 3f, .5f, 1, 1}},
                    {{0, 0, .5f, 1 / 3f}, {.5f, 0, 1, 1 / 3f}, {0, 1 / 3f, .5f, 2 / 3f}, {.5f, 1 / 3f, 1, 2 / 3f}, {0, 2 / 3f, .5f, 1}, {.5f, 2 / 3f, 1, 1}}};
        }
    }

    private Bitmap collage(int size) {
        int n = Math.min(6, Math.max(2, bitmaps.size()));
        float[][][] all = layouts(n);
        float[][] cells = all[layout % all.length];
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        c.drawColor(dark ? Color.BLACK : Color.WHITE);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        float g = gap * size / 1000f;
        for (int i = 0; i < cells.length && i < bitmaps.size(); i++) {
            float[] r = cells[i];
            RectF dst = new RectF(r[0] * size + g, r[1] * size + g, r[2] * size - g, r[3] * size - g);
            if (r[0] == 0) dst.left += g;
            if (r[1] == 0) dst.top += g;
            if (r[2] == 1) dst.right -= g;
            if (r[3] == 1) dst.bottom -= g;
            Bitmap b = bitmaps.get(i);
            float ca = dst.width() / dst.height(), ba = b.getWidth() / (float) b.getHeight();
            Rect src;
            if (ba > ca) { int w = Math.round(b.getHeight() * ca); src = new Rect((b.getWidth() - w) / 2, 0, (b.getWidth() + w) / 2, b.getHeight()); }
            else { int h = Math.round(b.getWidth() / ca); src = new Rect(0, (b.getHeight() - h) / 2, b.getWidth(), (b.getHeight() + h) / 2); }
            c.drawBitmap(b, src, dst, p);
        }
        return out;
    }

    // ------------------------------------------------------------------ GIF
    private int gifW, gifH;

    private Bitmap frame(Bitmap b) {
        Bitmap out = Bitmap.createBitmap(gifW, gifH, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        c.drawColor(Color.BLACK);
        float s = Math.min(gifW / (float) b.getWidth(), gifH / (float) b.getHeight());
        float w = b.getWidth() * s, h = b.getHeight() * s;
        c.drawBitmap(b, null, new RectF((gifW - w) / 2, (gifH - h) / 2, (gifW + w) / 2, (gifH + h) / 2), new Paint(Paint.FILTER_BITMAP_FLAG));
        return out;
    }

    private void render() {
        if (bitmaps.isEmpty()) return;
        if (gif) {
            Bitmap first = bitmaps.get(0);
            float s = Math.min(1f, 480f / Math.max(first.getWidth(), first.getHeight()));
            gifW = Math.max(2, Math.round(first.getWidth() * s));
            gifH = Math.max(2, Math.round(first.getHeight() * s));
            // simple live preview: flip through the frames
            main.removeCallbacksAndMessages(null);
            Runnable step = new Runnable() {
                int i;
                @Override public void run() {
                    preview.setImageBitmap(bitmaps.get(i++ % bitmaps.size()));
                    main.postDelayed(this, SPEEDS_CS[speed] * 10L);
                }
            };
            main.post(step);
        } else {
            preview.setImageBitmap(collage(1200));
        }
    }

    private void save() {
        Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String msg;
            try {
                String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new Date());
                Map<String, File> roots = Prefs.folders(this);
                File pics = roots.containsKey("Pictures") ? roots.get("Pictures") : new File(Prefs.storage(), "Pictures");
                File dir = new File(pics, gif ? "GIFs" : "Collages");
                dir.mkdirs();
                File out = new File(dir, (gif ? "gif_" : "collage_") + stamp + (gif ? ".gif" : ".jpg"));
                try (FileOutputStream o = new FileOutputStream(out)) {
                    if (gif) {
                        GifEncoder enc = new GifEncoder(new java.io.BufferedOutputStream(o), gifW, gifH);
                        int[] px = new int[gifW * gifH];
                        for (Bitmap b : bitmaps) {
                            Bitmap f = frame(b);
                            f.getPixels(px, 0, gifW, 0, 0, gifW, gifH);
                            f.recycle();
                            enc.addFrame(px, SPEEDS_CS[speed]);
                        }
                        enc.finish();
                    } else {
                        collage(2400).compress(Bitmap.CompressFormat.JPEG, 93, o);
                    }
                }
                MediaScannerConnection.scanFile(this, new String[]{out.getPath()}, null, null);
                msg = "Saved to " + dir.getName() + " album";
            } catch (Exception e) {
                msg = "Could not save: " + e.getMessage();
            }
            String m = msg;
            main.post(() -> { Toast.makeText(this, m, Toast.LENGTH_LONG).show(); finish(); });
        }).start();
    }

    @Override protected void onDestroy() { main.removeCallbacksAndMessages(null); super.onDestroy(); }
}
