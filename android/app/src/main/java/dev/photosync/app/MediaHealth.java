package dev.photosync.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.media.MediaMetadataRetriever;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.util.*;

import dev.photosync.app.core.LocalFolder;
import dev.photosync.app.core.MediaCheckPolicy;
import dev.photosync.app.core.Sync;
import dev.photosync.app.gallery.Locked;

/** Bounded local readability checks. Files and sync history are never modified here. */
final class MediaHealth {
    private static final Set<String> IMAGES = new HashSet<>(Arrays.asList(
            "jpg","jpeg","png","gif","bmp","heif","heic","webp","avif","dng"));
    private static final Set<String> VIDEOS = new HashSet<>(Arrays.asList(
            "mp4","mov","3gp","3g2","mkv","webm","avi","m4v"));
    private final Map<String,String> approved = new HashMap<>();
    private final List<String> examples = new ArrayList<>();
    int total, pending, problems;
    boolean incomplete;

    boolean canOffload(String path, Sync.Entry entry) {
        return entry.hash.equals(approved.get(path));
    }

    private static void decode(File file, boolean video) throws IOException {
        if (!video) {
            Bitmap bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file), (decoder, info, source) -> {
                int edge = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
                decoder.setTargetSampleSize(Math.max(1, (edge + 1535) / 1536));
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                decoder.setOnPartialImageListener(error -> false);
            });
            bitmap.recycle();
            return;
        }
        try (MediaMetadataRetriever reader = new MediaMetadataRetriever()) {
            reader.setDataSource(file.getAbsolutePath());
            long ms = Long.parseLong(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            if (ms <= 0) throw new IOException("Missing duration");
            for (int percent : new int[]{0, 50, 95}) {
                Bitmap frame = reader.getScaledFrameAtTime(ms * 10L * percent,
                        MediaMetadataRetriever.OPTION_CLOSEST, 320, 320);
                if (frame == null) throw new IOException("Unreadable video frame");
                frame.recycle();
            }
        }
    }

    void check(Context c, LocalFolder folder, boolean documents) {
        if (folder == null) { incomplete = true; return; }
        try {
            SharedPreferences cache = c.getSharedPreferences(documents ? "media_files" : "media_photos", 0);
            Map<String,?> old = cache.getAll();
            SharedPreferences.Editor updates = cache.edit();
            Map<String,Long> results = new HashMap<>();
            Map<String,Sync.Entry> inventory = folder.localEntries();
            List<String> paths = new ArrayList<>(inventory.keySet());
            paths.sort(Comparator.comparingLong((String p) -> inventory.get(p).mtimeMs).reversed());
            long now = System.currentTimeMillis(), deadline = SystemClock.elapsedRealtime() + 15000;
            int attempts = 0;
            for (String path : paths) {
                String ext = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
                boolean video = VIDEOS.contains(ext);
                if (!video && !IMAGES.contains(ext)) continue;
                total++;
                Sync.Entry entry = inventory.get(path);
                String key = entry.hash + "." + ext;
                // Positive timestamps passed. Negative timestamps need review.
                long stamp = results.containsKey(key) ? results.get(key) :
                        old.get(key) instanceof Long ? (Long) old.get(key) : 0L;
                if (MediaCheckPolicy.due(stamp, now)
                        && attempts < 50 && SystemClock.elapsedRealtime() < deadline) {
                    attempts++;
                    File file = folder.file(path);
                    long modified = file.lastModified();
                    try {
                        decode(file, video);
                        stamp = now;
                    } catch (IOException | RuntimeException error) {
                        stamp = -now;
                    }
                    if (modified != file.lastModified() || file.length() != entry.size) stamp = 0;
                    updates.putLong(key, stamp);
                }
                results.put(key, stamp);
                if (stamp >= 0 && MediaCheckPolicy.due(stamp, now)) pending++;
                else if (stamp < 0) {
                    problems++;
                    if (examples.size() < 30) examples.add(path.startsWith(Locked.KEY + "/") ?
                            "Locked album item" : (documents ? "FoneSync · " : "PhotoSync · ") + path);
                } else if (!documents) approved.put(path, entry.hash);
            }
            for (String key : old.keySet()) if (!results.containsKey(key)) updates.remove(key);
            updates.apply();
        } catch (RuntimeException error) {
            incomplete = true;
            if (!documents) approved.clear();
        }
    }

    String summary() {
        return "Local media · " + (total - pending) + " checked · " + pending + " pending · " +
                problems + " need review" + (incomplete ? " · check incomplete" : "");
    }

    String details() {
        if (examples.isEmpty()) return "";
        return "Unreadable or unsupported media (first 30)\n" + String.join("\n", examples);
    }
}
