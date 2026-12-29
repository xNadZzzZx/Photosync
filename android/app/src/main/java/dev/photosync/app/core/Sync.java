package dev.photosync.app.core;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Two-way sync planner and executor - same rules as the Windows app (engine.py).
 *
 *   L = SHA-256 of the phone file, R = SHA-256 of the Drive file,
 *   S = SHA-256 recorded the last time this path was in sync (null = never).
 *
 * If Drive leaves out a file's SHA-256, its hash is "md5:<md5>" and it is
 * matched against the phone file's MD5 instead (see reconcile).
 */
public final class Sync {
    private Sync() {}

    public static final class Entry {
        public String hash;                 // SHA-256 hex, or "md5:<hex>" for a Drive file without SHA-256
        public final long size; public final long mtimeMs; public final String id; public final String md5;
        public Entry(String hash, long size, long mtimeMs, String id, String md5) {
            this.hash = hash; this.size = size; this.mtimeMs = mtimeMs; this.id = id; this.md5 = md5;
        }
    }

    public static boolean sameContent(Entry local, Entry remote) {
        if (remote.hash.startsWith("md5:")) return local.md5 != null && local.md5.equals(remote.hash.substring(4));
        return local.hash.equals(remote.hash);
    }

    /** Give MD5-only Drive files a SHA-256 when their content is known: from the phone file at the
     *  same path, or from the last sync (covers files since deleted or renamed on the phone). */
    public static void reconcile(Map<String, Entry> local, Map<String, Entry> remote,
                                 Map<String, String> state, Map<String, String> stateMd5) {
        for (Map.Entry<String, Entry> me : remote.entrySet()) {
            Entry r = me.getValue();
            if (!r.hash.startsWith("md5:")) continue;
            String p = me.getKey(), md5 = r.hash.substring(4);
            Entry l = local.get(p);
            if (l != null && sameContent(l, r)) r.hash = l.hash;
            else if (state.containsKey(p) && md5.equals(stateMd5.get(p))) r.hash = state.get(p);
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

    /**
     * A photo found only on this device (never synced here) that another device deleted (its MD5 is in
     * gone, the list of recently deleted files) goes to this device's Recycle bin instead of being
     * uploaded again - unless that same photo still exists elsewhere on the remote.
     */
    public static List<Action> skipDeleted(List<Action> actions, Map<String, Entry> L, Map<String, Entry> R,
                                           Map<String, String> S, Set<String> gone) {
        Set<String> there = new HashSet<>();
        for (Entry e : R.values()) if (e.md5 != null) there.add(e.md5);
        List<Action> out = new ArrayList<>();
        for (Action a : actions) {
            Entry e = L.get(a.path);
            if (a.kind.equals("upload") && !S.containsKey(a.path) && e != null && e.md5 != null
                    && gone.contains(e.md5) && !there.contains(e.md5))
                out.add(new Action("delete_local", a.path, null, "deleted on another device (it's in their Recycle Bin)"));
            else out.add(a);
        }
        return out;
    }

    /** Last-synced SHA-256 per path + hash cache. */
    public interface StateStore {
        Map<String, String> all();
        Map<String, String> md5s();
        void set(String path, String hash, String md5);
        void remove(String path);
        /** Returns {sha256, md5} or null. */
        String[] cachedHash(String path, long size, long mtimeMs);
        void cacheHash(String path, long size, long mtimeMs, String sha256, String md5);
        void pruneCache(Set<String> keep);
        void commit();
    }

    public interface Local {
        Map<String, Entry> scan() throws IOException;
        Entry entry(String path);
        File file(String path);
        /** Verify the on-device path against the inventory, bypassing cached hashes. */
        void assertCurrent(String path) throws IOException;
        default void checkDownload(long size) throws IOException {}
        File tempFile(String path) throws IOException;
        Entry finishDownload(File tmp, String path, Entry remote) throws IOException;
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
        /** Optional live verification; NAS checks actual bytes and path existence. */
        default void assertCurrent(String path, Entry expected) throws IOException {}
    }

    public interface Log { void line(String s); }

    public interface Filter { boolean covers(String path); }

    /** Keeps only paths inside the synced folders, so a folder that was removed from the
     *  list is left alone everywhere instead of looking "deleted". */
    public static <V> Map<String, V> within(Map<String, V> m, Filter f) {
        Map<String, V> out = new HashMap<>();
        for (Map.Entry<String, V> e : m.entrySet()) if (f.covers(e.getKey())) out.put(e.getKey(), e.getValue());
        return out;
    }

    public static List<Action> plan(Map<String, Entry> local, Map<String, Entry> remote,
                                    Map<String, String> state, Map<String, String> stateMd5) {
        // Refuse the entire unsafe inventory, rather than treating rejected names as deleted.
        for (String path : local.keySet()) SafePaths.relative(path);
        for (String path : remote.keySet()) SafePaths.relative(path);
        for (String path : state.keySet()) SafePaths.relative(path);
        reconcile(local, remote, state, stateMd5);
        TreeSet<String> paths = new TreeSet<>();
        paths.addAll(local.keySet()); paths.addAll(remote.keySet()); paths.addAll(state.keySet());
        List<Action> out = new ArrayList<>();
        for (String p : paths) {
            String L = local.containsKey(p) ? local.get(p).hash : null;
            String R = remote.containsKey(p) ? remote.get(p).hash : null;
            String S = state.get(p);
            if (L != null && R != null) {
                if (L.equals(R)) { if (!L.equals(S)) out.add(new Action("record", p, null, "same SHA-256")); }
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
        // Moved on the phone: Drive still has the old path, the phone has the new one
        pairMoves(out, "delete_remote", "upload", NEW_LOCAL, "move_remote", remote, local, true);
        // Moved on Drive: the phone still has the old path, Drive has the new one
        pairMoves(out, "delete_local", "download", NEW_REMOTE, "move_local", local, remote, false);
        List<Action> res = new ArrayList<>();
        for (Action a : out) if (!a.kind.equals("_drop")) res.add(a);
        return res;
    }

    private static final String NEW_LOCAL = "new local file", NEW_REMOTE = "new on Drive";

    /** A rename is a delete + a new file with the same content: turn it into a move.
     *  Candidates are found by MD5 (every file has one) and confirmed with SHA-256 when Drive has it. */
    private static void pairMoves(List<Action> out, String delKind, String newKind, String newReason, String moveKind,
                                  Map<String, Entry> oldSide, Map<String, Entry> newSide, boolean oldIsRemote) {
        Map<String, List<Integer>> dels = new HashMap<>();
        for (int i = 0; i < out.size(); i++) {
            Action a = out.get(i);
            if (a.kind.equals(delKind) && oldSide.get(a.path).md5 != null)
                dels.computeIfAbsent(oldSide.get(a.path).md5, k -> new ArrayList<>()).add(i);
        }
        for (int i = 0; i < out.size(); i++) {
            Action a = out.get(i);
            if (!a.kind.equals(newKind) || !a.reason.equals(newReason)) continue;
            Entry nw = newSide.get(a.path);
            List<Integer> cands = dels.get(nw.md5);
            if (cands == null) continue;
            for (int j : cands) {
                Action d = out.get(j);
                if (!d.kind.equals(delKind)) continue;
                Entry old = oldSide.get(d.path);
                boolean same = oldIsRemote ? sameContent(nw, old) : sameContent(old, nw);
                if (same) {
                    out.set(j, new Action("_drop", d.path, null, ""));
                    out.set(i, new Action(moveKind, d.path, a.path, "renamed/moved (same content)"));
                    break;
                }
            }
        }
    }

    /** Treat both libraries as new. Preserve distinct versions even when we have sync history. */
    public static List<Action> migrationPlan(Map<String, Entry> local, Map<String, Entry> remote) {
        List<Action> actions = plan(local, remote, Collections.emptyMap(), Collections.emptyMap());
        Set<String> occupied = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        occupied.addAll(local.keySet());
        occupied.addAll(remote.keySet());
        for (int i = 0; i < actions.size(); i++) {
            Action a = actions.get(i);
            if (!a.kind.equals("conflict")) continue;
            int number = 1;
            String dest;
            do { dest = conflictName(a.path, "import", Integer.toString(number++)); }
            while (!occupied.add(dest));
            actions.set(i, new Action(a.kind, a.path, dest, a.reason));
        }
        return actions;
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
        int dels = deletionCount(actions);
        // Absolute and relative limits are independent. Allow a single normal delete
        // in a tiny library unless an administrator explicitly sets maxDeletes to zero.
        if (dels > 0 && (dels > maxDeletes || (dels >= 2 && dels > Math.max(tracked, 1) * maxRatio)))
            throw new MassDeleteException("Sync stopped: " + deletionSummary(actions, tracked)
                    + ". Review and approve the paused deletion plan in Sync settings.");
    }

    public static boolean isDeletion(Action a) {
        return a.kind.equals("delete_local") || a.kind.equals("delete_remote");
    }

    public static int deletionCount(List<Action> actions) {
        int n = 0;
        for (Action a : actions) if (isDeletion(a)) n++;
        return n;
    }

    public static String deletionSummary(List<Action> actions, int tracked) {
        int local = 0, remote = 0;
        for (Action a : actions) {
            if (a.kind.equals("delete_local")) local++;
            if (a.kind.equals("delete_remote")) remote++;
        }
        return (local + remote) + " planned deletions (" + local + " on this device, "
                + remote + " on the remote; " + tracked + " previously tracked)";
    }

    private static void tokenField(MessageDigest md, String s) {
        byte[] bytes = Objects.toString(s, "").getBytes(StandardCharsets.UTF_8);
        md.update((byte)(bytes.length >>> 24)); md.update((byte)(bytes.length >>> 16));
        md.update((byte)(bytes.length >>> 8)); md.update((byte)bytes.length);
        md.update(bytes);
    }

    /** Approval is for the same target, paths, direction and snapshot of each victim only.
     *  Action order is irrelevant; a new/changed victim requires a new approval. */
    public static String deletionToken(List<Action> actions, Map<String, Entry> local,
                                       Map<String, Entry> remote, String scope) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            tokenField(md, scope);
            List<Action> sorted = new ArrayList<>();
            for (Action a : actions) if (isDeletion(a)) sorted.add(a);
            sorted.sort(Comparator.comparing((Action a) -> a.kind).thenComparing(a -> a.path));
            for (Action a : sorted) {
                tokenField(md, a.kind); tokenField(md, a.path);
                Entry e = (a.kind.equals("delete_local") ? local : remote).get(a.path);
                if (e == null) throw new IllegalArgumentException("Missing deletion victim: " + a.path);
                tokenField(md, e.hash); tokenField(md, e.md5); tokenField(md, e.id);
                tokenField(md, Long.toString(e.size)); tokenField(md, Long.toString(e.mtimeMs));
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : md.digest()) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** Told before each action starts (for "uploading 3 of 40"). */
    public interface Progress { void at(Action next); }

    public static Map<String, Integer> execute(List<Action> actions, Local local, Remote remote,
                                               StateStore state, String device, String stamp, Log log) {
        return execute(actions, local, remote, state, device, stamp, log, null);
    }

    public static Map<String, Integer> execute(List<Action> actions, Local local, Remote remote,
                                               StateStore state, String device, String stamp, Log log, Progress progress) {
        return execute(actions, local, remote, state, device, stamp, log, progress, null);
    }

    private static void completed(java.util.function.Consumer<String> listener, String direction) {
        if (listener != null) try { listener.accept(direction); } catch (RuntimeException ignored) {}
    }

    public static Map<String, Integer> execute(List<Action> actions, Local local, Remote remote,
                                               StateStore state, String device, String stamp, Log log,
                                               Progress progress, java.util.function.Consumer<String> listener) {
        Map<String, Integer> counts = new TreeMap<>();
        for (Action a : actions) {
            if (progress != null) progress.at(a);
            try {
                SafePaths.relative(a.path);
                if (a.dest != null) SafePaths.relative(a.dest);
                switch (a.kind) {
                    case "record": { Entry e = local.entry(a.path); state.set(a.path, e.hash, e.md5); break; }
                    case "upload": upload(local, remote, state, a.path); completed(listener, "upload"); break;
                    case "download": download(local, remote, state, a.path); completed(listener, "download"); break;
                    case "delete_local":
                        remote.assertCurrent(a.path, null);
                        local.trash(a.path); state.remove(a.path); break;
                    case "delete_remote":
                        local.assertCurrent(a.path);
                        remote.trash(a.path); state.remove(a.path); break;
                    case "move_local": {
                        Entry e = local.entry(a.path);
                        remote.assertCurrent(a.path, null);
                        remote.assertCurrent(a.dest, remote.entry(a.dest));
                        local.move(a.path, a.dest); state.remove(a.path); state.set(a.dest, e.hash, e.md5); break;
                    }
                    case "move_remote": {
                        local.assertCurrent(a.path);
                        local.assertCurrent(a.dest);
                        remote.move(a.path, a.dest); state.remove(a.path);
                        Entry e = local.entry(a.dest); state.set(a.dest, e.hash, e.md5); break;
                    }
                    case "conflict": {
                        local.checkDownload(remote.entry(a.path).size);
                        String renamed = a.dest != null ? a.dest : conflictName(a.path, device, stamp + "-" + UUID.randomUUID().toString().substring(0, 12));
                        local.move(a.path, renamed);
                        upload(local, remote, state, renamed); completed(listener, "upload");
                        download(local, remote, state, a.path); completed(listener, "download");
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
        local.assertCurrent(path);
        Entry e = local.entry(path);
        Entry r = remote.upload(local.file(path), path, e.mtimeMs);
        if (!sameContent(e, r)) throw new IOException("hash mismatch after upload");
        state.set(path, e.hash, e.md5);
    }

    private static void download(Local local, Remote remote, StateStore state, String path) throws IOException {
        Entry r = remote.entry(path);
        local.checkDownload(r.size);
        File tmp = local.tempFile(path);
        try {
            remote.download(r, tmp);
            r = remote.entry(path);         // a remote may only learn the fingerprint while downloading
            Entry e = local.finishDownload(tmp, path, r);
            state.set(path, e.hash, e.md5);
        } finally {
            // Only this transfer's staging file; never the original or final destination.
            tmp.delete();
        }
    }
}
