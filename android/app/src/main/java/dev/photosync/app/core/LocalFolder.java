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

    public static String md5(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[1 << 20];
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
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
                String m = state.cachedMd5(rel, size, mt);
                if (m == null) { m = md5(f); state.cacheMd5(rel, size, mt, m); }
                entries.put(rel, new Sync.Entry(m, size, mt, null));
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

    @Override public void finishDownload(File tmp, String path, String md5, long mtimeMs) throws IOException {
        String got = md5(tmp);
        if (!got.equals(md5)) { tmp.delete(); throw new IOException("MD5 mismatch after download"); }
        if (mtimeMs > 0) tmp.setLastModified(mtimeMs);
        File dest = file(path);
        if (dest.exists() && !dest.delete()) throw new IOException("Cannot replace " + dest);
        if (!tmp.renameTo(dest)) throw new IOException("Cannot write " + dest);
        state.cacheMd5(path, dest.length(), dest.lastModified(), md5);
        entries.put(path, new Sync.Entry(md5, dest.length(), dest.lastModified(), null));
        changed(dest);
    }

    @Override public void move(String src, String dst) throws IOException {
        File s = file(src), d = file(dst);
        mkdirs(d.getParentFile());
        if (!s.renameTo(d)) throw new IOException("Cannot move " + src + " to " + dst);
        Sync.Entry e = entries.remove(src);
        state.cacheMd5(dst, d.length(), d.lastModified(), e.md5);
        entries.put(dst, new Sync.Entry(e.md5, d.length(), d.lastModified(), null));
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
