package dev.photosync.app.gallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Size;

import java.io.File;
import java.io.FileInputStream;
import java.security.MessageDigest;
import java.util.*;

import dev.photosync.app.analysis.AnalysisDb;

/**
 * Finds what can be cleaned up: exact copies, look-alikes (burst shots, re-saved photos),
 * blurry and very dark photos, big videos and screenshots. Nothing is deleted here;
 * the screens let you review and choose.
 */
public final class Cleanup {
    private Cleanup() {}

    public interface Progress { void at(int done, int total); }

    public static final class Result {
        public final List<List<MediaRepo.Media>> duplicates = new ArrayList<>(), lookalikes = new ArrayList<>();
        public final List<MediaRepo.Media> blurry = new ArrayList<>(), dark = new ArrayList<>(),
                bigVideos = new ArrayList<>(), screenshots = new ArrayList<>();
        public long duplicateBytes, lookalikeBytes, bigVideoBytes;
    }

    public static boolean isScreenshot(MediaRepo.Media m) {
        String d = m.file.getParentFile().getName().toLowerCase(Locale.ROOT), n = m.name.toLowerCase(Locale.ROOT);
        return d.contains("screenshot") || d.contains("zrzut") || n.startsWith("screenshot") || n.startsWith("scr_");
    }

    /** Measures each photo once (from a small preview) and remembers it. */
    public static Result run(Context c, List<MediaRepo.Media> all, Progress progress) {
        AnalysisDb db = AnalysisDb.get(c);
        Map<String, AnalysisDb.Quality> known = db.quality();
        Map<MediaRepo.Media, AnalysisDb.Quality> q = new LinkedHashMap<>();
        List<MediaRepo.Media> photos = new ArrayList<>();
        List<MediaRepo.Media> here = new ArrayList<>();
        for (MediaRepo.Media m : all) if (!m.cloud()) here.add(m);           // online-only photos aren't on the device
        all = here;
        for (MediaRepo.Media m : all) if (!m.video) photos.add(m);
        int done = 0;
        for (MediaRepo.Media m : photos) {
            String key = m.file.getPath() + "|" + m.file.lastModified();
            AnalysisDb.Quality v = known.get(key);
            if (v == null) {
                v = measure(c, m);
                if (v != null) db.saveQuality(m.file.getPath(), m.file.lastModified(), v);
            }
            if (v != null) q.put(m, v);
            if (++done % 25 == 0 && progress != null) progress.at(done, photos.size());
        }
        Result r = new Result();
        // exact copies: same size, then same SHA-256
        Map<Long, List<MediaRepo.Media>> bySize = new HashMap<>();
        for (MediaRepo.Media m : all) bySize.computeIfAbsent(m.file.length(), k -> new ArrayList<>()).add(m);
        Set<MediaRepo.Media> inDup = new HashSet<>();
        for (List<MediaRepo.Media> same : bySize.values()) {
            if (same.size() < 2 || same.get(0).file.length() == 0) continue;
            Map<String, List<MediaRepo.Media>> byHash = new HashMap<>();
            for (MediaRepo.Media m : same) {
                String h = sha256(m.file);
                if (h != null) byHash.computeIfAbsent(h, k -> new ArrayList<>()).add(m);
            }
            for (List<MediaRepo.Media> g : byHash.values()) if (g.size() > 1) {
                g.sort(Cleanup::better);
                r.duplicates.add(g);
                inDup.addAll(g);
                for (int i = 1; i < g.size(); i++) r.duplicateBytes += g.get(i).file.length();
            }
        }
        // look-alikes: very similar pictures taken within 2 hours of each other
        List<MediaRepo.Media> byTime = new ArrayList<>(q.keySet());
        byTime.sort(Comparator.comparingLong(m -> m.date));
        int[] parent = new int[byTime.size()];
        for (int i = 0; i < parent.length; i++) parent[i] = i;
        for (int i = 0; i < byTime.size(); i++) {
            AnalysisDb.Quality a = q.get(byTime.get(i));
            for (int j = i + 1; j < byTime.size() && byTime.get(j).date - byTime.get(i).date < 2 * 3600_000L; j++) {
                if (Long.bitCount(a.dhash ^ q.get(byTime.get(j)).dhash) <= 8) union(parent, i, j);
            }
        }
        Map<Integer, List<MediaRepo.Media>> groups = new LinkedHashMap<>();
        for (int i = 0; i < byTime.size(); i++) groups.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(byTime.get(i));
        for (List<MediaRepo.Media> g : groups.values()) {
            if (g.size() < 2 || inDup.containsAll(g)) continue;
            g.sort((x, y) -> betterQ(q, x, y));
            r.lookalikes.add(g);
            for (int i = 1; i < g.size(); i++) r.lookalikeBytes += g.get(i).file.length();
        }
        r.duplicates.sort((x, y) -> Long.compare(y.get(0).date, x.get(0).date));
        r.lookalikes.sort((x, y) -> Long.compare(y.get(0).date, x.get(0).date));
        // blurry / dark / screenshots / big videos
        for (Map.Entry<MediaRepo.Media, AnalysisDb.Quality> e : q.entrySet()) {
            MediaRepo.Media m = e.getKey();
            if (isScreenshot(m)) continue;
            if (e.getValue().sharp < 25) r.blurry.add(m);
            if (e.getValue().bright < 28) r.dark.add(m);
        }
        for (MediaRepo.Media m : all) {
            if (isScreenshot(m)) r.screenshots.add(m);
            if (m.video && m.file.length() > 100L * 1024 * 1024) { r.bigVideos.add(m); r.bigVideoBytes += m.file.length(); }
        }
        r.bigVideos.sort((x, y) -> Long.compare(y.file.length(), x.file.length()));
        return r;
    }

    /** Keep the biggest file (most detail), then the oldest (the original). */
    private static int better(MediaRepo.Media a, MediaRepo.Media b) {
        int s = Long.compare(b.file.length(), a.file.length());
        return s != 0 ? s : Long.compare(a.file.lastModified(), b.file.lastModified());
    }

    /** Keep the sharpest, then the one with most pixels. */
    private static int betterQ(Map<MediaRepo.Media, AnalysisDb.Quality> q, MediaRepo.Media a, MediaRepo.Media b) {
        AnalysisDb.Quality x = q.get(a), y = q.get(b);
        int s = Float.compare(y.sharp, x.sharp);
        if (Math.abs(y.sharp - x.sharp) > 3 && s != 0) return s;
        return Long.compare((long) y.w * y.h, (long) x.w * x.h);
    }

    private static int find(int[] p, int i) { while (p[i] != i) { p[i] = p[p[i]]; i = p[i]; } return i; }

    private static void union(int[] p, int a, int b) { p[find(p, a)] = find(p, b); }

    static String sha256(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte x : md.digest()) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) { return null; }
    }

    /** Picture fingerprint (dHash), sharpness (variance of edges) and brightness, from a small preview. */
    static AnalysisDb.Quality measure(Context c, MediaRepo.Media m) {
        Bitmap b = null;
        try {
            Size s = new Size(256, 256);
            b = m.indexed ? c.getContentResolver().loadThumbnail(m.uri, s, null)
                    : android.media.ThumbnailUtils.createImageThumbnail(m.file, s, null);
            if (b == null) return null;
            AnalysisDb.Quality q = new AnalysisDb.Quality();
            q.w = m.width; q.h = m.height; q.size = m.file.length();
            // dHash: 9x8 grey, is each pixel brighter than its right neighbour?
            Bitmap small = Bitmap.createScaledBitmap(b, 9, 8, true);
            long hash = 0;
            for (int y = 0; y < 8; y++)
                for (int x = 0; x < 8; x++) {
                    hash <<= 1;
                    if (grey(small.getPixel(x, y)) > grey(small.getPixel(x + 1, y))) hash |= 1;
                }
            small.recycle();
            int w = b.getWidth(), h = b.getHeight();
            int[] px = new int[w * h];
            b.getPixels(px, 0, w, 0, 0, w, h);
            float[] g = new float[px.length];
            double sum = 0;
            for (int i = 0; i < px.length; i++) { g[i] = grey(px[i]); sum += g[i]; }
            double lsum = 0, lsq = 0;
            int n = 0;
            for (int y = 1; y < h - 1; y++)
                for (int x = 1; x < w - 1; x++) {
                    int i = y * w + x;
                    double lap = 4 * g[i] - g[i - 1] - g[i + 1] - g[i - w] - g[i + w];
                    lsum += lap; lsq += lap * lap; n++;
                }
            double mean = n == 0 ? 0 : lsum / n;
            q.dhash = hash;
            q.sharp = (float) (n == 0 ? 0 : lsq / n - mean * mean);
            q.bright = (float) (sum / px.length);
            return q;
        } catch (Exception e) {
            return null;
        } finally {
            if (b != null) b.recycle();
        }
    }

    private static float grey(int p) {
        return 0.299f * ((p >> 16) & 0xff) + 0.587f * ((p >> 8) & 0xff) + 0.114f * (p & 0xff);
    }
}
