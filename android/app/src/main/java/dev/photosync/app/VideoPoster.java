package dev.photosync.app;

import android.graphics.Bitmap;
import android.media.MediaDataSource;
import android.media.MediaMetadataRetriever;
import java.io.*;
import java.util.LinkedHashMap;
import java.util.Map;
import dev.photosync.app.core.Sync;

/** Some DSM shares don't generate video posters. Read at most 4 MB, never stage a video file. */
final class VideoPoster extends MediaDataSource {
    private static final int PAGE = 256 * 1024;
    private final Map<Long,byte[]> pages = new LinkedHashMap<>();
    private final NasClient nas;
    private final Sync.Entry entry;

    private VideoPoster(NasClient nas, Sync.Entry entry) { this.nas = nas; this.entry = entry; }

    @Override public long getSize() { return entry.size; }
    @Override public synchronized int readAt(long pos, byte[] dest, int offset, int count) throws IOException {
        if (pos < 0 || pos >= entry.size) return -1;
        if (count == 0) return 0;
        long start = pos - pos % PAGE;
        byte[] data = pages.get(start);
        if (data == null) {
            if (pages.size() >= 16) throw new IOException("Video preview budget reached");
            data = nas.videoRange(entry.id, entry.size, start, (int)Math.min(PAGE, entry.size - start));
            pages.put(start, data);
        }
        int index = (int)(pos - start);
        int n = Math.min(count, data.length - index);
        System.arraycopy(data, index, dest, offset, n);
        return n;
    }
    @Override public void close() {}

    static void create(NasClient nas, Sync.Entry entry, File dest) throws IOException {
        try (MediaMetadataRetriever media = new MediaMetadataRetriever()) {
            media.setDataSource(new VideoPoster(nas, entry));
            Bitmap image = media.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 720, 720);
            if (image == null) throw new IOException("No video frame available");
            try (FileOutputStream out = new FileOutputStream(dest)) {
                if (!image.compress(Bitmap.CompressFormat.JPEG, 85, out)) throw new IOException("Cannot save video preview");
            } finally { image.recycle(); }
        }
    }
}
