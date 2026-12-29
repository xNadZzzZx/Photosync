package dev.photosync.app.core;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** Hold complete actions after planning, never hide a local file from deletion detection. */
public final class PhotoSettling {
    private PhotoSettling() {}
    public static final long QUIET_MS = 60_000;

    public static long defer(List<Sync.Action> actions, Map<String, Sync.Entry> local, long now) {
        long next = 0;
        for (Iterator<Sync.Action> it = actions.iterator(); it.hasNext();) {
            Sync.Action action = it.next();
            String path;
            switch (action.kind) {
                case "upload":
                case "conflict": path = action.path; break;
                case "move_remote": path = action.dest; break;
                default: continue;
            }
            Sync.Entry entry = local.get(path);
            if (entry == null) continue;
            long age = now - entry.mtimeMs;
            // Do not permanently strand imported files with a far-future camera clock.
            if (age >= QUIET_MS || age < -QUIET_MS) continue;
            it.remove();
            long ready = entry.mtimeMs + QUIET_MS;
            if (next == 0 || ready < next) next = ready;
        }
        return next;
    }
}
