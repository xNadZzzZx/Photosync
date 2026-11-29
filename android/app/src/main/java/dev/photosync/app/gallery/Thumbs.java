package dev.photosync.app.gallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.ThumbnailUtils;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.util.Size;
import android.widget.ImageView;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Loads small previews in the background and keeps recent ones in memory. */
public final class Thumbs {
    private static final LruCache<String, Bitmap> CACHE =
            new LruCache<String, Bitmap>((int) (Runtime.getRuntime().maxMemory() / 6)) {
                @Override protected int sizeOf(String k, Bitmap b) { return b.getAllocationByteCount(); }
            };
    private static final ExecutorService POOL = Executors.newFixedThreadPool(4);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private Thumbs() {}

    /** Preview of an indexed photo/video. */
    public static void load(Context c, ImageView v, MediaRepo.Media m, int px) {
        if (m.preview != null) { loadFile(v, m.preview, false, px); return; }   // online only
        if (!m.indexed) { loadFile(v, m.file, m.video, px); return; }
        String key = m.uri + "@" + px;
        show(v, key, () -> c.getContentResolver().loadThumbnail(m.uri, new Size(px, px), null));
    }

    /** Preview of a file that is not indexed (the recycle bin). */
    public static void loadFile(ImageView v, File f, boolean video, int px) {
        String key = f.getPath() + "@" + px;
        show(v, key, () -> video ? ThumbnailUtils.createVideoThumbnail(f, new Size(px, px), null)
                : ThumbnailUtils.createImageThumbnail(f, new Size(px, px), null));
    }

    interface Loader { Bitmap get() throws Exception; }

    private static void show(ImageView v, String key, Loader loader) {
        v.setTag(key);
        Bitmap hit = CACHE.get(key);
        if (hit != null) { v.setImageBitmap(hit); return; }
        v.setImageDrawable(null);
        POOL.execute(() -> {
            Bitmap b;
            try { b = loader.get(); } catch (Exception e) { b = null; }
            if (b != null) CACHE.put(key, b);
            Bitmap res = b;
            MAIN.post(() -> { if (key.equals(v.getTag())) v.setImageBitmap(res); });
        });
    }

    public static void clear() { CACHE.evictAll(); }
}
