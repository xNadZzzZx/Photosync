package dev.photosync.app;

import android.content.Context;
import android.media.MediaDataSource;
import java.io.IOException;
import dev.photosync.app.core.VideoBlocks;

/** The player receives media bytes only. NAS credentials stay inside the app. */
public final class NasVideoSource extends MediaDataSource {
    private final Context app;
    private final Offload.Row row;
    private final VideoBlocks blocks;
    private NasClient client;
    private volatile boolean closed;

    public NasVideoSource(Context context, Offload.Row row) {
        this.app = context.getApplicationContext();
        this.row = row;
        blocks = new VideoBlocks(this::range, row.size, row.hash, Offload.get(app).cache,
                () -> Offload.cacheLimit(app), () -> Offload.floor(app));
    }
    private synchronized byte[] range(long first, int length) throws IOException {
        if (closed || !Prefs.nasOn(app)) throw new IOException("Playback stopped");
        for (int attempt = 0; ; attempt++) {
            try {
                if (client == null) client = Prefs.nas(app, null, null).connect();
                return client.videoRange(row.nasId, row.size, first, length);
            } catch (IOException e) {
                disconnect();
                if (attempt > 0 || closed) throw e;
            }
        }
    }
    private synchronized void disconnect() {
        if (client != null) client.logout();
        client = null;
    }
    @Override public int readAt(long pos, byte[] buffer, int offset, int size) throws IOException {
        if (closed) return -1;
        return blocks.read(pos, buffer, offset, size);
    }
    @Override public long getSize() { return row.size; }
    @Override public void close() {
        if (!closed) {
            closed = true;
            new Thread(this::disconnect, "PhotoSync video logout").start();
        }
    }
}
