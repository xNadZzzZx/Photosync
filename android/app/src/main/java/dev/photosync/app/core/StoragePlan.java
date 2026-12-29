package dev.photosync.app.core;

import java.util.*;

/** Select originals before planning downloads. Never remove anything from the sync inventory. */
public final class StoragePlan {
    public static final long GB = 1_000_000_000L;
    private StoragePlan() {}

    public static boolean fits(long free, long reserve, long bytes) {
        return bytes >= 0 && free >= reserve && bytes <= free - reserve;
    }

    // Pins and locked files get priority. Existing pins are never evicted to meet the target.
    public static Set<String> select(Map<String,Sync.Entry> all, Set<String> local,
                                     Set<String> pins, int days, long now, long limit) {
        Set<String> keep = new LinkedHashSet<>();
        List<String> sorted = new ArrayList<>(all.keySet());
        sorted.sort(Comparator.comparingLong((String p) -> all.get(p).mtimeMs).reversed()
                .thenComparing(Comparator.naturalOrder()));
        long left = limit;
        for (String p : sorted) {
            if (pins.contains(p) || (days == -2 && local.contains(p))) {
                keep.add(p);
                left = Math.max(0, left - Math.max(0, all.get(p).size));
            }
        }
        for (String p : sorted) {
            Sync.Entry e = all.get(p);
            if (keep.contains(p) || e.size < 0 || e.size > left) continue;
            if (days == -1 || (days > 0 && e.mtimeMs >= now - days * 86_400_000L)) {
                keep.add(p);
                left -= e.size;
            }
        }
        return keep;
    }
}
