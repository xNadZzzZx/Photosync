package dev.photosync.app.core;

import java.io.*;
import java.util.*;

/** One LRU budget for verified full files and seekable video blocks. No library files here. */
public final class ViewingCache {
    public final File directory;
    private final Map<File,Long> sizes = new LinkedHashMap<>(64, .75f, true);
    private long used, reserved;
    private boolean loaded;

    public ViewingCache(File directory) { this.directory = directory; }

    private void load() {
        if (loaded) return;
        directory.mkdirs();
        File[] files = directory.listFiles();
        if (files == null) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        for (File file : files) {
            if (!file.isFile()) continue;
            if (file.getName().endsWith(".part") && file.delete()) continue;
            sizes.put(file, file.length());
            used += file.length();
        }
        loaded = true;
    }

    public synchronized long usage() { load(); return used; }

    public synchronized void touch(File file) {
        load();
        Long old = sizes.remove(file);
        if (old != null) used -= old;
        if (file.isFile()) {
            file.setLastModified(System.currentTimeMillis());
            sizes.put(file, file.length());
            used += file.length();
        }
    }

    public synchronized boolean reserve(long bytes, long cap, long floor) {
        load();
        if (!loaded || bytes < 0 || bytes > cap - reserved) return false;
        Iterator<Map.Entry<File,Long>> it = sizes.entrySet().iterator();
        while (used > cap - reserved - bytes ||
                !StoragePlan.fits(directory.getUsableSpace(), floor, reserved + bytes)) {
            if (!it.hasNext()) return false;
            Map.Entry<File,Long> e = it.next();
            if (!e.getKey().exists() || e.getKey().delete()) {
                used -= e.getValue();
                it.remove();
            }
        }
        reserved += bytes;
        return true;
    }

    public synchronized void finish(long bytes, File file) {
        reserved -= bytes;
        if (file != null) touch(file);
    }
}
