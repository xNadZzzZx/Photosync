package dev.photosync.app.gallery;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * Motion photos (Samsung "Motion photo", Google "Top shot"/"Motion"): a normal JPEG with a
 * short MP4 clip appended after the picture. This finds the clip and copies it out so it
 * can be played.
 */
public final class MotionPhoto {
    private MotionPhoto() {}

    /** Byte offset of the embedded MP4, or -1 if this isn't a motion photo. */
    public static long find(File f) {
        String n = f.getName().toLowerCase(java.util.Locale.ROOT);
        if (!n.endsWith(".jpg") && !n.endsWith(".jpeg") && !n.endsWith(".heic")) return -1;
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long len = r.length();
            if (len < 64 * 1024 || len > 200L * 1024 * 1024) return -1;
            byte[] all = new byte[(int) len];
            r.readFully(all);
            // the clip starts with an MP4 "ftyp" box: [size][ftyp][brand]; skip the photo's own header
            for (int i = 4096; i < all.length - 12; i++) {
                if (all[i] == 'f' && all[i + 1] == 't' && all[i + 2] == 'y' && all[i + 3] == 'p') {
                    int size = ((all[i - 4] & 0xff) << 24) | ((all[i - 3] & 0xff) << 16) | ((all[i - 2] & 0xff) << 8) | (all[i - 1] & 0xff);
                    String brand = new String(all, i + 4, 4, StandardCharsets.ISO_8859_1);
                    if (size >= 16 && size <= 64 && (brand.startsWith("mp4") || brand.startsWith("isom")
                            || brand.startsWith("qt") || brand.startsWith("iso") || brand.startsWith("avc")))
                        return i - 4;
                }
            }
        } catch (Exception ignored) {}
        return -1;
    }

    /** Copies the clip to the app's cache and returns it (or null). */
    public static File extract(Context c, File f, long offset) {
        File out = new File(new File(c.getCacheDir(), "motion"), Integer.toHexString(f.getPath().hashCode()) + "_" + f.lastModified() + ".mp4");
        if (out.exists() && out.length() > 0) return out;
        out.getParentFile().mkdirs();
        try (RandomAccessFile r = new RandomAccessFile(f, "r"); FileOutputStream o = new FileOutputStream(out)) {
            r.seek(offset);
            byte[] buf = new byte[1 << 16];
            for (int n; (n = r.read(buf)) > 0; ) o.write(buf, 0, n);
            return out;
        } catch (Exception e) {
            out.delete();
            return null;
        }
    }
}
