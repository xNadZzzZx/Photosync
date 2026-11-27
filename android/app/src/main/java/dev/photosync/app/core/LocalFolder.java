package dev.photosync.app.core;

import java.io.*;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.*;

/** The phone folder (e.g. DCIM/Camera), read and written with plain file access. */
public class LocalFolder implements Sync.Local {
    public interface Changed { void files(List<File> changed); }

    public static final String TEMP_SUFFIX = ".photosync-part";
    private final File root, trashRoot;
    private final Sync.StateStore state;
    private final Changed onChanged;   // lets Android tell the Gallery about changes
    private final Map<String, Sync.Entry> entries = new HashMap<>();

    public LocalFolder(File root, File trashRoot, Sync.StateStore state, Changed onChanged) {
        this.root = root; this.trashRoot = trashRoot; this.state = state; this.onChanged = onChanged;
    }

    public static boolean skipped(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.startsWith(".") || n.endsWith(TEMP_SUFFIX) || n.endsWith(".tmp")
                || n.equals("thumbs.db") || n.equals("desktop.ini");
    }

    /** SHA-256 and MD5 in one read of the file: {sha256, md5}. */
    public static String[] hash(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest sha = MessageDigest.getInstance("SHA-256"), md = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[1 << 20];
            for (int n; (n = in.read(buf)) > 0; ) { sha.update(buf, 0, n); md.update(buf, 0, n); }
            return new String[]{hex(sha.digest()), hex(md.digest())};
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        return sb.toString();
    }

    @Override public Map<String, Sync.Entry> scan() throws IOException {
        if (!root.isDirectory()) throw new FileNotFoundException("Phone folder not found: " + root);
        entries.clear();
        walk(root, "");
        state.pruneCache(entries.keySet());
        state.commit();
        return new HashMap<>(entries);
    }

    private void walk(File dir, String prefix) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (skipped(f.getName())) continue;
            String rel = prefix + f.getName();
            if (f.isDirectory()) { walk(f, rel + "/"); continue; }
            try {
                long size = f.length(), mt = f.lastModified();
                String[] h = state.cachedHash(rel, size, mt);
                if (h == null) { h = hash(f); state.cacheHash(rel, size, mt, h[0], h[1]); }
                entries.put(rel, new Sync.Entry(h[0], size, mt, null, h[1]));
            } catch (IOException ignored) { /* being written; next run */ }
        }
    }

    @Override public Sync.Entry entry(String path) { return entries.get(path); }

    @Override public File file(String path) { return new File(root, path); }

    @Override public File tempFile(String path) throws IOException {
        File t = new File(root, path + TEMP_SUFFIX);
        mkdirs(t.getParentFile());
        return t;
    }

    @Override public Sync.Entry finishDownload(File tmp, String path, Sync.Entry remote) throws IOException {
        String[] h = hash(tmp);
        if (!Sync.sameContent(new Sync.Entry(h[0], 0, 0, null, h[1]), remote)) {
            tmp.delete();
            throw new IOException("hash mismatch after download");
        }
        if (remote.mtimeMs > 0) tmp.setLastModified(remote.mtimeMs);
        File dest = file(path);
        if (dest.exists() && !dest.delete()) throw new IOException("Cannot replace " + dest);
        if (!tmp.renameTo(dest)) throw new IOException("Cannot write " + dest);
        state.cacheHash(path, dest.length(), dest.lastModified(), h[0], h[1]);
        Sync.Entry e = new Sync.Entry(h[0], dest.length(), dest.lastModified(), null, h[1]);
        entries.put(path, e);
        changed(dest);
        return e;
    }

    @Override public void move(String src, String dst) throws IOException {
        File s = file(src), d = file(dst);
        mkdirs(d.getParentFile());
        if (!s.renameTo(d)) throw new IOException("Cannot move " + src + " to " + dst);
        Sync.Entry e = entries.remove(src);
        state.cacheHash(dst, d.length(), d.lastModified(), e.hash, e.md5);
        entries.put(dst, new Sync.Entry(e.hash, d.length(), d.lastModified(), null, e.md5));
        changed(s, d);
    }

    /** Moves the file into PhotoSync-Trash/<date>/ instead of deleting it. */
    @Override public void trash(String path) throws IOException {
        File s = file(path);
        String day = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new Date());
        File d = new File(new File(trashRoot, day), path);
        mkdirs(d.getParentFile());
        if (d.exists()) d = new File(d.getParentFile(), System.currentTimeMillis() + "_" + d.getName());
        if (!s.renameTo(d)) throw new IOException("Cannot move " + path + " to trash");
        entries.remove(path);
        changed(s);
    }

    private void mkdirs(File dir) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create " + dir);
    }

    private void changed(File... files) {
        if (onChanged != null) onChanged.files(Arrays.asList(files));
    }
}
