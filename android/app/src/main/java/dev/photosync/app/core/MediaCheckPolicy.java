package dev.photosync.app.core;

public final class MediaCheckPolicy {
    private static final long DAY = 86400000L;

    private MediaCheckPolicy() {}

    // Positive timestamps passed, negative ones failed. Zero has no result.
    public static boolean due(long stamp, long now) {
        long age = now - Math.abs(stamp);
        return stamp == 0 || age < 0 || age >= (stamp < 0 ? DAY : 30 * DAY);
    }
}
