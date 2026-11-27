package dev.photosync.app.core;

import java.io.File;
import java.io.IOException;
import java.util.*;

/**
 * Two-way sync planner and executor - same rules as the Windows app (engine.py).
 *
 *   L = MD5 of the phone file, R = MD5 of the Drive file,
 *   S = MD5 recorded the last time this path was in sync (null = never).
 */
public final class Sync {
    private Sync() {}

    public static final class Entry {
        public final String md5; public final long size; public final long mtimeMs; public final String id;
        public Entry(String md5, long size, long mtimeMs, String id) {
            this.md5 = md5; this.size = size; this.mtimeMs = mtimeMs; this.id = id;
        }
    }

    public static final class Action {
        public final String kind, path, dest, reason;
        public Action(String kind, String path, String dest, String reason) {
            this.kind = kind; this.path = path; this.dest = dest; this.reason = reason;
        }
        @Override public String toString() {
            return kind + ": " + path + (dest != null ? " -> " + dest : "") + "  (" + reason + ")";
        }
    }

    /** Last-synced MD5 per path + MD5 cache. */
    public interface StateStore {
        Map<String, String> all();
        void set(String path, String md5);
        void remove(String path);
        String cachedMd5(String path, long size, long mtimeMs);
        void cacheMd5(String path, long size, long mtimeMs, String md5);
        void pruneCache(Set<String> keep);
        void commit();
    }

    public interface Local {
        Map<String, Entry> scan() throws IOException;
        Entry entry(String path);
        File file(String path);
        File tempFile(String path) throws IOException;
        void finishDownload(File tmp, String path, String md5, long mtimeMs) throws IOException;
        void move(String src, String dst) throws IOException;
        void trash(String path) throws IOException;
    }

    public interface Remote {
        Map<String, Entry> listAll() throws IOException;
        Entry entry(String path);
        Entry upload(File file, String path, long mtimeMs) throws IOException;
        void download(Entry e, File dest) throws IOException;
        void trash(String path) throws IOException;
        void move(String src, String dst) throws IOException;
    }

    public interface Log { void line(String s); }

    public static List<Action> plan(Map<String, Entry> local, Map<String, Entry> remote, Map<String, String> state) {
        TreeSet<String> paths = new TreeSet<>();
        paths.addAll(local.keySet()); paths.addAll(remote.keySet()); paths.addAll(state.keySet());
        List<Action> out = new ArrayList<>();
        for (String p : paths) {
            String L = local.containsKey(p) ? local.get(p).md5 : null;
            String R = remote.containsKey(p) ? remote.get(p).md5 : null;
            String S = state.get(p);
            if (L != null && R != null) {
                if (L.equals(R)) { if (!L.equals(S)) out.add(new Action("record", p, null, "same MD5")); }
                else if (S == null) out.add(new Action("conflict", p, null, "different on both, never synced"));
                else if (L.equals(S)) out.add(new Action("download", p, null, "changed on Drive"));
                else if (R.equals(S)) out.add(new Action("upload", p, null, "changed locally"));
                else out.add(new Action("conflict", p, null, "changed on both"));
            } else if (L != null) {
                if (S == null) out.add(new Action("upload", p, null, NEW_LOCAL));
                else if (L.equals(S)) out.add(new Action("delete_local", p, null, "deleted on Drive"));
                else out.add(new Action("upload", p, null, "edited locally, deleted on Drive; keeping edit"));
            } else if (R != null) {
                if (S == null) out.add(new Action("download", p, null, NEW_REMOTE));
                else if (R.equals(S)) out.add(new Action("delete_remote", p, null, "deleted locally"));
                else out.add(new Action("download", p, null, "edited on Drive, deleted locally; keeping edit"));
            } else {
                out.add(new Action("forget", p, null, "gone everywhere"));
            }
        }
        pairMoves(out, "delete_remote", "upload", local, remote, "move_remote");
        pairMoves(out, "delete_local", "download", remote, local, "move_local");
        List<Action> res = new ArrayList<>();
        for (Action a : out) if (!a.kind.equals("_drop")) res.add(a);
        return res;
    }

    private static final String NEW_LOCAL = "new local file", NEW_REMOTE = "new on Drive";

    /** A rename is a delete + a new file with the same MD5: turn it into a move. */
    private static void pairMoves(List<Action> out, String delKind, String newKind,
                                  Map<String, Entry> newSide, Map<String, Entry> oldSide, String moveKind) {
        Map<String, Deque<Integer>> dels = new HashMap<>();
        for (int i = 0; i < out.size(); i++) {
            Action a = out.get(i);
            if (a.kind.equals(delKind))
                dels.computeIfAbsent(oldSide.get(a.path).md5, k -> new ArrayDeque<>()).add(i);
        }
        for (int i = 0; i < out.size(); i++) {
            Action a = out.get(i);
            if (!a.kind.equals(newKind) || !newSide.containsKey(a.path)) continue;
            if (!a.reason.equals(NEW_LOCAL) && !a.reason.equals(NEW_REMOTE)) continue;
            Deque<Integer> q = dels.get(newSide.get(a.path).md5);
            if (q != null && !q.isEmpty()) {
                int j = q.poll();
                String src = out.get(j).path;
                out.set(j, new Action("_drop", src, null, ""));
                out.set(i, new Action(moveKind, src, a.path, "renamed/moved (same MD5)"));
            }
        }
    }

    public static String conflictName(String path, String device, String stamp) {
        int slash = path.lastIndexOf('/');
        String dir = slash >= 0 ? path.substring(0, slash + 1) : "";
        String base = path.substring(slash + 1);
        int dot = base.lastIndexOf('.');
        String stem = dot > 0 ? base.substring(0, dot) : base, ext = dot > 0 ? base.substring(dot) : "";
        return dir + stem + " (conflict " + device + " " + stamp + ")" + ext;
    }

    public static final class MassDeleteException extends Exception {
        public MassDeleteException(String m) { super(m); }
    }

    public static void checkSafety(List<Action> actions, int tracked, int maxDeletes, double maxRatio)
            throws MassDeleteException {
        int dels = 0;
        for (Action a : actions) if (a.kind.equals("delete_local") || a.kind.equals("delete_remote")) dels++;
        if (dels > 0 && dels > maxDeletes && dels > tracked * maxRatio)
            throw new MassDeleteException("Sync stopped: it would delete " + dels + " of " + tracked
                    + " files. Tap \"Allow deletes once\" if that is intended.");
    }

    public static Map<String, Integer> execute(List<Action> actions, Local local, Remote remote,
                                               StateStore state, String device, String stamp, Log log) {
        Map<String, Integer> counts = new TreeMap<>();
        for (Action a : actions) {
            try {
                switch (a.kind) {
                    case "record": state.set(a.path, local.entry(a.path).md5); break;
                    case "upload": upload(local, remote, state, a.path); break;
                    case "download": download(local, remote, state, a.path); break;
                    case "delete_local": local.trash(a.path); state.remove(a.path); break;
                    case "delete_remote": remote.trash(a.path); state.remove(a.path); break;
                    case "move_local": {
                        String md5 = local.entry(a.path).md5;
                        local.move(a.path, a.dest); state.remove(a.path); state.set(a.dest, md5); break;
                    }
                    case "move_remote": {
                        String md5 = remote.entry(a.path).md5;
                        remote.move(a.path, a.dest); state.remove(a.path); state.set(a.dest, md5); break;
                    }
                    case "conflict": {
                        String renamed = conflictName(a.path, device, stamp);
                        local.move(a.path, renamed);
                        upload(local, remote, state, renamed);
                        download(local, remote, state, a.path);
                        break;
                    }
                    case "forget": state.remove(a.path); break;
                    default: throw new IllegalStateException(a.kind);
                }
                counts.merge(a.kind, 1, Integer::sum);
                if (!a.kind.equals("record") && !a.kind.equals("forget")) log.line(a.toString());
            } catch (Exception ex) {
                counts.merge("errors", 1, Integer::sum);
                log.line("ERROR " + a.kind + " " + a.path + ": " + ex.getMessage());
            }
            state.commit();
        }
        return counts;
    }

    private static void upload(Local local, Remote remote, StateStore state, String path) throws IOException {
        Entry e = local.entry(path);
        Entry r = remote.upload(local.file(path), path, e.mtimeMs);
        if (!r.md5.equals(e.md5)) throw new IOException("MD5 mismatch after upload");
        state.set(path, e.md5);
    }

    private static void download(Local local, Remote remote, StateStore state, String path) throws IOException {
        Entry r = remote.entry(path);
        File tmp = local.tempFile(path);
        remote.download(r, tmp);
        local.finishDownload(tmp, path, r.md5, r.mtimeMs);
        state.set(path, r.md5);
    }
}
