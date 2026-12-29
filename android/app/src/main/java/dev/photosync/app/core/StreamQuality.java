package dev.photosync.app.core;

public final class StreamQuality {
    public static final String[] LABELS = {"Auto", "Original", "1080p", "720p", "480p"};
    private StreamQuality() {}

    public static int choose(int setting, boolean home, boolean metered, int kbps) {
        if (setting > 0 && setting < LABELS.length) return setting;
        if (kbps > 0 && kbps < 3000) return 4;
        if (metered) return 3;
        return home ? 1 : 2;
    }

    public static String path(String md5, int quality) {
        if (md5 == null || !md5.matches("[a-f0-9]{32}") || quality < 2 || quality > 4)
            throw new IllegalArgumentException("Invalid stream key");
        return "/home/PhotoSyncStreams/v1-" + md5 + "-" + LABELS[quality] + ".mp4";
    }
}
