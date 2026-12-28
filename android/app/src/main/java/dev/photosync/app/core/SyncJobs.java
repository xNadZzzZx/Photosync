package dev.photosync.app.core;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.Locale;

/** One running scan per library, shared across all worker entry points. */
public final class SyncJobs {
    private final AtomicBoolean photos = new AtomicBoolean(), documents = new AtomicBoolean();
    private AtomicBoolean flag(boolean files) { return files ? documents : photos; }
    public boolean start(boolean files) { return flag(files).compareAndSet(false, true); }
    public boolean active(boolean files) { return flag(files).get(); }
    public void finish(boolean files) { flag(files).set(false); }

    private static String root(String path) {
        return ("/" + path.trim() + "/").replaceAll("/+", "/").toLowerCase(Locale.ROOT);
    }
    public static boolean overlaps(String a, String b) {
        String x = root(a), y = root(b);
        return x.startsWith(y) || y.startsWith(x);
    }
}
