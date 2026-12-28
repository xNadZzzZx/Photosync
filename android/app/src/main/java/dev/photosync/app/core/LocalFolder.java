package dev.photosync.app.core;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * The phone folders, read and written with plain file access.
 * Several folders can be synced at once: each gets a name ("DCIM", "Pictures")
 * that becomes the first part of its sync paths, e.g. "DCIM/Camera/IMG_1.jpg".
 * A single folder under the name "" is synced without a prefix.
 */
public class LocalFolder implements Sync.Local {
    public interface Changed { void files(List<File> changed); }

    public static final String TEMP_SUFFIX = ".photosync-part";
    private final Map<String, File> roots;
    private final File trashRoot;
    private final Sync.StateStore state;
    private final Changed onChanged;   // lets Android tell the Gallery about changes
    private final Map<String, Sync.Entry> entries = new HashMap<>();
    public boolean migrationMode;

    public LocalFolder(Map<String, File> roots, File trashRoot, Sync.StateStore state, Changed onChanged) {
        this.roots = new LinkedHashMap<>(roots); this.trashRoot = trashRoot; this.state = state; this.onChanged = onChanged;
    }

    public LocalFolder(File root, File trashRoot, Sync.StateStore state, Changed onChanged) {
        this(Collections.singletonMap("", root), trashRoot, state, onChanged);
    }

    public Set<String> names() { return roots.keySet(); }

    public Map<String, Sync.Entry> localEntries() { return Collections.unmodifiableMap(entries); }

    public static boolean skipped(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.startsWith(".") || n.endsWith(TEMP_SUFFIX) || n.endsWith(".tmp")
                || n.endsWith(".crdownload") || n.endsWith(".partial")          // downloads still in progress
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
        for (File r : roots.values())     // e.g. SD card not mounted: never treat that as "everything deleted"
            if (!r.isDirectory()) throw new FileNotFoundException("Phone folder not found: " + r);
        entries.clear();
        for (Map.Entry<String, File> r : roots.entrySet()) {
            if (!r.getKey().isEmpty()) SafePaths.segment(r.getKey());
            walk(r.getValue(), r.getKey().isEmpty() ? "" : r.getKey() + "/");
        }
        state.pruneCache(entries.keySet());
        state.commit();
        return new HashMap<>(entries);
    }

    /** Never return a partial inventory: the planner interprets absent paths as deletions. */
    private void walk(File dir, String prefix) throws IOException {
        File[] kids = dir.listFiles();
        if (kids == null) throw new IOException("Incomplete local scan: cannot list " + dir);
        for (File f : kids) {
            if (skipped(f.getName())) continue;
            String rel = SafePaths.child(prefix.isEmpty() ? "" : prefix.substring(0, prefix.length() - 1), f.getName());
            BasicFileAttributes before = Files.readAttributes(f.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (before.isSymbolicLink()) throw new IOException("Incomplete scan: symbolic link " + rel);
            if (before.isDirectory()) { walk(f, rel + "/"); continue; }
            if (!before.isRegularFile()) throw new IOException("Incomplete local scan: not a regular file: " + f);
            long size = before.size(), mt = before.lastModifiedTime().toMillis();
            String[] h = migrationMode ? null : state.cachedHash(rel, size, mt);
            if (h == null) {
                h = hash(f);
                BasicFileAttributes after = Files.readAttributes(f.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!after.isRegularFile() || after.size() != size
                        || !before.lastModifiedTime().equals(after.lastModifiedTime())
                        || !Objects.equals(before.fileKey(), after.fileKey()))
                    throw new IOException("Incomplete local scan: file changed while hashing: " + f);
                state.cacheHash(rel, size, mt, h[0], h[1]);
            }
            entries.put(rel, new Sync.Entry(h[0], size, mt, null, h[1]));
        }
    }

    @Override public Sync.Entry entry(String path) { return entries.get(path); }

    @Override public File file(String path) {
        SafePaths.relative(path);
        if (roots.containsKey("")) return SafePaths.resolve(roots.get(""), path);
        int i = path.indexOf('/');
        File r = i > 0 ? roots.get(path.substring(0, i)) : null;
        if (r == null) throw new IllegalArgumentException("Not in a synced folder: " + path);
        return SafePaths.resolve(r, path.substring(i + 1));
    }

    /** True if a sync path belongs to one of these folders. */
    public boolean covers(String path) {
        SafePaths.relative(path);
        if (roots.containsKey("")) return true;
        int i = path.indexOf('/');
        return i > 0 && roots.containsKey(path.substring(0, i));
    }

    /** Recheck a planned path immediately before a mutation, including same-size edits. */
    @Override public void assertCurrent(String path) throws IOException {
        File root = roots.containsKey("") ? roots.get("") : roots.get(path.substring(0, path.indexOf('/')));
        if (root == null || !root.isDirectory()) throw new IOException("Storage unavailable: " + path);
        File f = file(path);
        Sync.Entry expected = entries.get(path);
        BasicFileAttributes before;
        try { before = Files.readAttributes(f.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (NoSuchFileException e) {
            if (expected == null) return;
            throw new IOException("Local file disappeared since scan: " + path, e);
        }
        if (expected == null || !before.isRegularFile())
            throw new IOException("Local path changed since scan: " + path);
        String[] h = hash(f);
        BasicFileAttributes after = Files.readAttributes(f.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!after.isRegularFile() || before.size() != after.size()
                || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !Objects.equals(before.fileKey(), after.fileKey()))
            throw new IOException("Local file changed during verification: " + path);
        // Refresh the hash cache even if a same-size edit retained the original modification time.
        state.cacheHash(path, after.size(), after.lastModifiedTime().toMillis(), h[0], h[1]);
        if (!h[0].equals(expected.hash) || expected.size != after.size()
                || expected.mtimeMs != after.lastModifiedTime().toMillis())
            throw new IOException("Local file changed since scan: " + path);
    }

    @Override public File tempFile(String path) throws IOException {
        File parent = file(path).getParentFile();
        mkdirs(parent);
        // Same directory as the destination, but never shared with another transfer.
        return File.createTempFile(".photosync-", TEMP_SUFFIX, parent);
    }

    /** Online-only originals may come from an older cache. Never trust their length alone. */
    public static boolean matchesOriginal(File file, Sync.Entry expected) throws IOException {
        if (!file.isFile() || file.length() != expected.size) return false;
        String[] h = hash(file);
        return Sync.sameContent(new Sync.Entry(h[0], file.length(), 0, null, h[1]), expected);
    }

    @Override public Sync.Entry finishDownload(File tmp, String path, Sync.Entry remote) throws IOException {
        String[] h = hash(tmp);
        if (!Sync.sameContent(new Sync.Entry(h[0], 0, 0, null, h[1]), remote)) {
            tmp.delete();
            throw new IOException("hash mismatch after download");
        }
        if (remote.mtimeMs > 0) tmp.setLastModified(remote.mtimeMs);
        File dest = file(path);
        assertCurrent(path);
        // A single atomic rename: never unlink the original first. If the filesystem
        // cannot do this, fail safely instead of falling back to delete + rename.
        if (migrationMode) Files.move(tmp.toPath(), dest.toPath());
            else Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        state.cacheHash(path, dest.length(), dest.lastModified(), h[0], h[1]);
        Sync.Entry e = new Sync.Entry(h[0], dest.length(), dest.lastModified(), null, h[1]);
        entries.put(path, e);
        changed(dest);
        return e;
    }

    @Override public void move(String src, String dst) throws IOException {
        File s = file(src), d = file(dst);
        mkdirs(d.getParentFile());
        if (entries.containsKey(dst)) throw new IOException("Move destination already existed: " + dst);
        assertCurrent(dst);
        assertCurrent(src);
        Files.move(s.toPath(), d.toPath()); // no replacement of an existing destination
        Sync.Entry e = entries.remove(src);
        state.cacheHash(dst, d.length(), d.lastModified(), e.hash, e.md5);
        entries.put(dst, new Sync.Entry(e.hash, d.length(), d.lastModified(), null, e.md5));
        changed(s, d);
    }

    /** Moves the file into PhotoSync-Trash/<date>/ instead of deleting it. */
    @Override public void trash(String path) throws IOException {
        File s = file(path);
        String day = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new Date());
        File d = SafePaths.resolve(trashRoot, day + "/" + path);
        mkdirs(d.getParentFile());
        if (d.exists()) d = new File(d.getParentFile(), UUID.randomUUID() + "_" + d.getName());
        assertCurrent(path);
        Files.move(s.toPath(), d.toPath()); // never overwrite a previous recovery copy
        entries.remove(path);
        changed(s);
    }

    /** Rename, or copy + delete when the two places are on different storage (phone vs. memory card). */
    public static boolean moveFile(File src, File dst) {
        if (src.renameTo(dst)) return true;
        File part = new File(dst.getPath() + TEMP_SUFFIX);
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(part)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        } catch (IOException e) { part.delete(); return false; }
        part.setLastModified(src.lastModified());
        if (src.length() != part.length() || !part.renameTo(dst)) { part.delete(); return false; }
        if (!src.delete()) { dst.delete(); return false; }
        return true;
    }

    private void mkdirs(File dir) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create " + dir);
    }

    private void changed(File... files) {
        if (onChanged != null) onChanged.files(Arrays.asList(files));
    }
}
