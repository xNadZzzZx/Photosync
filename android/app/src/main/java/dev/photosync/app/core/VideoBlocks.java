package dev.photosync.app.core;

import java.io.*;
import java.util.function.LongSupplier;

/** One memory block for playback, optional disk caching, exact random access. */
public final class VideoBlocks {
    public interface Source { byte[] read(long offset, int length) throws IOException; }
    public static final int BLOCK = 2 * 1024 * 1024;
    private final Source source;
    private final long size;
    private final String key;
    private final ViewingCache cache;
    private final LongSupplier limit, floor;
    private long start = -1;
    private byte[] current;

    public VideoBlocks(Source source, long size, String key, ViewingCache cache,
                       LongSupplier limit, LongSupplier floor) {
        this.source = source;
        this.size = size;
        this.key = key.replaceAll("[^a-zA-Z0-9]", "");
        this.cache = cache;
        this.limit = limit;
        this.floor = floor;
    }

    /** A cache hit for offline viewing requires all blocks from the same encode. */
    public static long[] offline(File directory, String prefix) {
        File[] files = directory.listFiles();
        if (files == null) return null;
        String start = "video-" + prefix;
        long[] best = null;
        for (File file : files) {
            String name = file.getName();
            if (!name.startsWith(start) || !name.endsWith("-0")) continue;
            String[] parts = name.substring(start.length()).split("-");
            if (parts.length != 3) continue;
            try {
                long stamp = Long.parseLong(parts[0]), bytes = Long.parseLong(parts[1]);
                if (bytes <= 0 || bytes > (long) files.length * BLOCK || (best != null && stamp <= best[1])) continue;
                String base = start + stamp + "-" + bytes + "-";
                long pos = 0;
                while (pos < bytes && new File(directory, base + pos).length() == Math.min(BLOCK, bytes - pos))
                    pos += BLOCK;
                if (pos >= bytes) best = new long[]{bytes, stamp};
            } catch (NumberFormatException ignored) {}
        }
        return best;
    }

    public synchronized int read(long pos, byte[] dest, int offset, int count) throws IOException {
        if (pos < 0) throw new IOException("Invalid position");
        if (count == 0) return 0;
        if (pos >= size) return -1;
        long base = pos - pos % BLOCK;
        if (base != start) {
            int length = (int) Math.min(BLOCK, size - base);
            File file = new File(cache.directory, "video-" + key + "-" + size + "-" + base);
            byte[] data = null;
            if (file.length() == length) {
                try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
                    byte[] hit = new byte[length];
                    in.readFully(hit);
                    data = hit;
                    cache.touch(file);
                } catch (IOException ignored) { /* Android may reclaim cache files. */ }
            }
            if (data == null) {
                data = source.read(base, length);
                if (data.length != length) throw new EOFException("Incomplete video segment");
                // Streaming still works in memory when the device is near its reserve.
                if (cache.reserve(length, limit.getAsLong(), floor.getAsLong())) {
                    File tmp = null;
                    try {
                        tmp = File.createTempFile("block", ".part", cache.directory);
                        try (OutputStream out = new FileOutputStream(tmp)) { out.write(data); }
                        tmp.renameTo(file);
                    } catch (IOException ignored) {
                    } finally {
                        if (tmp != null) tmp.delete();
                        cache.finish(length, file);
                    }
                }
            }
            start = base;
            current = data;
        }
        int index = (int) (pos - start);
        int n = Math.min(count, current.length - index);
        System.arraycopy(current, index, dest, offset, n);
        return n;
    }
}
