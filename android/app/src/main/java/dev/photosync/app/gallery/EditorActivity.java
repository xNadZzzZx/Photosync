package dev.photosync.app.gallery;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.*;
import android.media.MediaScannerConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.*;

import androidx.exifinterface.media.ExifInterface;

import java.io.File;
import java.io.FileOutputStream;
import java.util.*;

/**
 * Photo editor: Crop (free or fixed shape, straighten, rotate, flip), Adjust (brightness,
 * contrast, saturation, warmth) and Filters. Saves as a copy, or replaces the original
 * (the original then goes to the Recycle bin, so it can be restored).
 */
public class EditorActivity extends Activity {
    private static final String[] FILTERS = {"Original", "Vivid", "Warm", "Cool", "Mono", "Noir", "Sepia", "Fade"};
    private static final String[] ADJUST = {"Brightness", "Contrast", "Saturation", "Warmth"};
    private File file;
    private Bitmap original, preview;
    private CropView view;
    private LinearLayout tools;
    private int rot90;              // 0, 90, 180, 270
    private boolean flip;
    private float straighten;       // degrees, -45..45
    private final int[] adjust = new int[4];   // -100..100
    private int filter;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        file = new File(getIntent().getStringExtra("path"));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF101010);
        root.setFitsSystemWindows(true);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(white(Ui.action(this, "✕ Cancel", v -> finish())));
        View space = new View(this);
        bar.addView(space, new LinearLayout.LayoutParams(0, 1, 1));
        bar.addView(white(Ui.action(this, "Reset", v -> reset())));
        TextView save = Ui.action(this, "Save", v -> askSave());
        save.setTextColor(Ui.ACCENT);
        bar.addView(save);
        root.addView(bar);

        view = new CropView(this);
        root.addView(view, new LinearLayout.LayoutParams(-1, 0, 1));
        tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.VERTICAL);
        tools.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        root.addView(tools, new LinearLayout.LayoutParams(-1, Ui.dp(this, 150)));
        LinearLayout tabs = new LinearLayout(this);
        for (String t : new String[]{"Crop", "Adjust", "Filters", "Draw"}) {
            TextView tv = white(Ui.action(this, t, v -> tab(t)));
            tabs.addView(tv, new LinearLayout.LayoutParams(0, -2, 1));
        }
        root.addView(tabs);
        setContentView(root);

        new Thread(() -> {
            try {
                original = load(2048);
                String first = getIntent().getStringExtra("tab");
                main.post(() -> { rebuild(); tab(first != null ? first : "Crop"); });
            } catch (Exception e) {
                main.post(() -> { Toast.makeText(this, "Can't open this picture", Toast.LENGTH_SHORT).show(); finish(); });
            }
        }).start();
    }

    private TextView white(TextView t) { t.setTextColor(Color.WHITE); return t; }

    private Bitmap load(int max) throws Exception {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file), (d, info, src) -> {
            d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            int w = info.getSize().getWidth(), h = info.getSize().getHeight();
            float f = Math.min(1f, (float) max / Math.max(w, h));
            if (f < 1f) d.setTargetSize(Math.max(1, Math.round(w * f)), Math.max(1, Math.round(h * f)));
        });
    }

    // ------------------------------------------------------------------ tools
    private void tab(String t) {
        tools.removeAllViews();
        view.cropping = t.equals("Crop");
        view.drawing = t.equals("Draw");
        if (t.equals("Draw")) {
            drawTools();
        } else if (t.equals("Crop")) {
            LinearLayout shapes = new LinearLayout(this);
            String[] names = {"Free", "1:1", "4:3", "3:4", "16:9", "9:16"};
            float[] as = {0, 1, 4 / 3f, 3 / 4f, 16 / 9f, 9 / 16f};
            for (int i = 0; i < names.length; i++) {
                float a = as[i];
                shapes.addView(white(Ui.action(this, names[i], v -> view.setAspect(a))));
            }
            shapes.addView(white(Ui.action(this, "⟲ Rotate", v -> { rot90 = (rot90 + 270) % 360; rebuild(); view.setAspect(view.aspect); })));
            shapes.addView(white(Ui.action(this, "⇋ Flip", v -> { flip = !flip; rebuild(); })));
            HorizontalScrollView hs = new HorizontalScrollView(this);
            hs.addView(shapes);
            tools.addView(hs);
            tools.addView(slider("Straighten", Math.round(straighten), 45, v -> { straighten = v; rebuild(); }));
        } else if (t.equals("Adjust")) {
            ScrollView sv = new ScrollView(this);
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            for (int i = 0; i < ADJUST.length; i++) {
                int k = i;
                col.addView(slider(ADJUST[i], adjust[i], 100, v -> { adjust[k] = v; colors(); }));
            }
            sv.addView(col);
            tools.addView(sv);
        } else {
            LinearLayout row = new LinearLayout(this);
            for (int i = 0; i < FILTERS.length; i++) {
                int k = i;
                TextView f = white(Ui.action(this, FILTERS[i], v -> { filter = k; colors(); tab("Filters"); }));
                if (i == filter) f.setTextColor(Ui.ACCENT);
                row.addView(f);
            }
            HorizontalScrollView hs = new HorizontalScrollView(this);
            hs.addView(row);
            tools.addView(hs);
        }
        view.invalidate();
    }

    private static final int[] PENS = {0xFFE5484D, 0xFFF76B15, 0xFFFFC53D, 0xFF30A46C, 0xFF0090FF, 0xFF8E4EC6,
            0xFFFFFFFF, 0xFF111111};

    /** Pen colours, pen / highlighter / eraser, size, undo. Works with the S Pen (pressure) or a finger. */
    private void drawTools() {
        LinearLayout colorsRow = new LinearLayout(this);
        colorsRow.setGravity(Gravity.CENTER_VERTICAL);
        int ds = Ui.dp(this, 30);
        for (int col : PENS) {
            TextView d = Ui.label(this, view.penColor == col && view.penMode != 2 ? "✓" : "", 14,
                    col == 0xFFFFFFFF ? 0xFF111111 : Color.WHITE, true);
            d.setGravity(Gravity.CENTER);
            d.setBackground(Ui.pill(col, 999));
            d.setOnClickListener(v -> { view.penColor = col; if (view.penMode == 2) view.penMode = 0; tab("Draw"); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ds, ds);
            lp.setMargins(0, 0, Ui.dp(this, 8), 0);
            colorsRow.addView(d, lp);
        }
        HorizontalScrollView hc = new HorizontalScrollView(this);
        hc.addView(colorsRow);
        tools.addView(hc);

        LinearLayout modes = new LinearLayout(this);
        modes.setGravity(Gravity.CENTER_VERTICAL);
        String[] names = {"✏️ Pen", "🖍 Highlighter", "🧽 Eraser"};
        for (int i = 0; i < names.length; i++) {
            int k = i;
            TextView m = white(Ui.action(this, names[i], v -> { view.penMode = k; tab("Draw"); }));
            if (view.penMode == i) m.setTextColor(Ui.ACCENT);
            modes.addView(m);
        }
        modes.addView(white(Ui.action(this, "↶ Undo", v -> {
            if (!view.strokes.isEmpty()) { view.strokes.remove(view.strokes.size() - 1); view.invalidate(); }
        })));
        modes.addView(white(Ui.action(this, "Clear", v -> { view.strokes.clear(); view.invalidate(); })));
        TextView finger = white(Ui.action(this, view.fingerDraws ? "☝ Finger: on" : "☝ Finger: off (S Pen only)", null));
        finger.setOnClickListener(v -> { view.fingerDraws = !view.fingerDraws; tab("Draw"); });
        modes.addView(finger);
        HorizontalScrollView hm = new HorizontalScrollView(this);
        hm.addView(modes);
        tools.addView(hm);
        tools.addView(slider("Size", Math.round(view.penWidth * 1000) - 17, 15, v -> view.penWidth = (v + 17) / 1000f));
    }

    interface OnValue { void set(int v); }

    private View slider(String name, int value, int range, OnValue on) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = white(Ui.label(this, name + "  " + value, 13, Color.WHITE, false));
        label.setMinWidth(Ui.dp(this, 120));
        SeekBar s = new SeekBar(this);
        s.setMax(range * 2);
        s.setProgress(value + range);
        s.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar sb, int p, boolean user) {
                if (!user) return;
                label.setText(name + "  " + (p - range));
                on.set(p - range);
            }
            public void onStartTrackingTouch(SeekBar sb) {}
            public void onStopTrackingTouch(SeekBar sb) {}
        });
        r.addView(label);
        r.addView(s, new LinearLayout.LayoutParams(0, -2, 1));
        return r;
    }

    private void reset() {
        rot90 = 0; flip = false; straighten = 0; filter = 0;
        Arrays.fill(adjust, 0);
        view.crop.set(0, 0, 1, 1);
        view.aspect = 0;
        view.strokes.clear();
        rebuild();
        tab("Crop");
    }

    private void rebuild() {
        if (original == null) return;
        preview = geometry(original);
        view.bitmap = preview;
        colors();
    }

    private void colors() {
        view.filter = new ColorMatrixColorFilter(matrix());
        view.invalidate();
    }

    // ------------------------------------------------------------------ the edits
    /** Rotation, flip and straightening (zoomed in just enough to leave no empty corners). */
    private Bitmap geometry(Bitmap src) {
        boolean swap = rot90 % 180 != 0;
        int w = swap ? src.getHeight() : src.getWidth(), h = swap ? src.getWidth() : src.getHeight();
        double a = Math.toRadians(Math.abs(straighten));
        float scale = (float) Math.max((w * Math.cos(a) + h * Math.sin(a)) / w, (w * Math.sin(a) + h * Math.cos(a)) / h);
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Matrix m = new Matrix();
        m.postTranslate(-src.getWidth() / 2f, -src.getHeight() / 2f);
        if (flip) m.postScale(-1, 1);
        m.postRotate(rot90 + straighten);
        if (straighten != 0) m.postScale(scale, scale);
        m.postTranslate(w / 2f, h / 2f);
        c.drawBitmap(src, m, new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG));
        return out;
    }

    private ColorMatrix matrix() {
        ColorMatrix cm = new ColorMatrix();
        switch (filter) {
            case 1: cm.setSaturation(1.35f); cm.postConcat(contrast(1.12f)); break;                     // Vivid
            case 2: cm.postConcat(scale(1.08f, 1.0f, 0.88f)); break;                                   // Warm
            case 3: cm.postConcat(scale(0.9f, 1.0f, 1.1f)); break;                                     // Cool
            case 4: cm.setSaturation(0); break;                                                       // Mono
            case 5: cm.setSaturation(0); cm.postConcat(contrast(1.35f)); break;                       // Noir
            case 6: cm.setSaturation(0); cm.postConcat(scale(1.07f, 0.95f, 0.78f)); break;            // Sepia
            case 7: cm.setSaturation(0.75f); cm.postConcat(contrast(0.85f)); cm.postConcat(offset(18)); break; // Fade
            default: break;
        }
        cm.postConcat(offset(adjust[0] * 1.2f));                                                       // Brightness
        cm.postConcat(contrast(1 + adjust[1] / 100f));                                                 // Contrast
        ColorMatrix sat = new ColorMatrix();
        sat.setSaturation(1 + adjust[2] / 100f);                                                       // Saturation
        cm.postConcat(sat);
        float w = adjust[3] / 100f;                                                                    // Warmth
        cm.postConcat(scale(1 + 0.12f * w, 1, 1 - 0.12f * w));
        return cm;
    }

    private static ColorMatrix scale(float r, float g, float b) {
        ColorMatrix m = new ColorMatrix();
        m.setScale(r, g, b, 1);
        return m;
    }

    private static ColorMatrix offset(float v) {
        return new ColorMatrix(new float[]{1, 0, 0, 0, v, 0, 1, 0, 0, v, 0, 0, 1, 0, v, 0, 0, 0, 1, 0});
    }

    private static ColorMatrix contrast(float c) {
        float t = 128 * (1 - c);
        return new ColorMatrix(new float[]{c, 0, 0, 0, t, 0, c, 0, 0, t, 0, 0, c, 0, t, 0, 0, 0, 1, 0});
    }

    // ------------------------------------------------------------------ save
    private void askSave() {
        new AlertDialog.Builder(this).setTitle("Save")
                .setItems(new String[]{"Save as a copy", "Replace the original (original goes to the Recycle bin)"},
                        (d, w) -> save(w == 1)).show();
    }

    private void save(boolean replace) {
        Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
        RectF crop = new RectF(view.crop);
        new Thread(() -> {
            String msg;
            try {
                Bitmap full = load(6000);
                Bitmap g = geometry(full);
                full.recycle();
                int x = Math.round(crop.left * g.getWidth()), y = Math.round(crop.top * g.getHeight());
                int w = Math.max(1, Math.round(crop.width() * g.getWidth())), h = Math.max(1, Math.round(crop.height() * g.getHeight()));
                w = Math.min(w, g.getWidth() - x); h = Math.min(h, g.getHeight() - y);
                Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
                p.setColorFilter(new ColorMatrixColorFilter(matrix()));
                Canvas oc = new Canvas(out);
                oc.drawBitmap(g, new Rect(x, y, x + w, y + h), new Rect(0, 0, w, h), p);
                CropView.drawStrokes(oc, new RectF(0, 0, w, h), view.strokes);   // your drawing, at full size
                g.recycle();

                String base = file.getName().replaceAll("\\.[^.]+$", "");
                File dest;
                if (replace) dest = new File(file.getParentFile(), base + ".jpg");
                else {
                    dest = new File(file.getParentFile(), base + "_edited.jpg");
                    for (int i = 2; dest.exists(); i++) dest = new File(file.getParentFile(), base + "_edited" + i + ".jpg");
                }
                File tmp = new File(file.getParentFile(), "." + dest.getName() + ".part");
                try (FileOutputStream o = new FileOutputStream(tmp)) { out.compress(Bitmap.CompressFormat.JPEG, 94, o); }
                out.recycle();
                copyExif(file, tmp);
                long taken = file.lastModified();
                List<File> changed = new ArrayList<>();
                if (replace) {
                    Actions.delete(this, Collections.singletonList(MediaRepo.fileOnly(file)));   // original → Recycle bin
                    changed.add(file);
                }
                if (!tmp.renameTo(dest)) throw new IllegalStateException("rename");
                dest.setLastModified(replace ? taken : System.currentTimeMillis());
                changed.add(dest);
                String[] paths = new String[changed.size()];
                for (int i = 0; i < paths.length; i++) paths[i] = changed.get(i).getPath();
                MediaScannerConnection.scanFile(this, paths, null, null);
                Actions.lastDest = dest;
                msg = replace ? "Saved (original is in the Recycle bin)" : "Saved as " + dest.getName();
            } catch (Throwable e) {
                msg = "Could not save: " + e.getMessage();
            }
            String m = msg;
            main.post(() -> { Toast.makeText(this, m, Toast.LENGTH_LONG).show(); setResult(RESULT_OK); finish(); });
        }).start();
    }

    /** Keeps date taken, camera and location; the picture is now upright, so orientation is reset. */
    private static void copyExif(File from, File to) {
        try {
            ExifInterface a = new ExifInterface(from), b = new ExifInterface(to);
            for (String t : new String[]{ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME,
                    ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_MAKE,
                    ExifInterface.TAG_MODEL, ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF,
                    ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE,
                    ExifInterface.TAG_GPS_ALTITUDE_REF}) {
                String v = a.getAttribute(t);
                if (v != null) b.setAttribute(t, v);
            }
            b.setAttribute(ExifInterface.TAG_ORIENTATION, String.valueOf(ExifInterface.ORIENTATION_NORMAL));
            b.saveAttributes();
        } catch (Exception ignored) {}
    }
}
