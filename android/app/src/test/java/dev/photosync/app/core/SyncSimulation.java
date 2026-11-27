package dev.photosync.app.core;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Plain-Java simulation of a PC and a phone syncing through one fake Drive. Run with: java SyncSimulation */
public class SyncSimulation {
    public static class MemState implements Sync.StateStore {
        Map<String, String> synced = new HashMap<>();
        Map<String, String[]> cache = new HashMap<>();
        public Map<String, String> all() { return new HashMap<>(synced); }
        public void set(String p, String m) { synced.put(p, m); }
        public void remove(String p) { synced.remove(p); }
        public String cachedMd5(String p, long s, long t) {
            String[] c = cache.get(p);
            return c != null && c[0].equals(s + "") && c[1].equals(t + "") ? c[2] : null;
        }
        public void cacheMd5(String p, long s, long t, String m) { cache.put(p, new String[]{s + "", t + "", m}); }
        public void pruneCache(Set<String> keep) { cache.keySet().retainAll(keep); }
        public void commit() {}
    }

    static class FakeDrive implements Sync.Remote {
        Map<String, byte[]> files = new HashMap<>();
        Map<String, Sync.Entry> entries = new HashMap<>();
        Map<String, String> idToPath = new HashMap<>();
        int uploads, downloads, n;
        Sync.Entry mk(String p) {
            n++; String id = "id" + n; idToPath.put(id, p);
            return new Sync.Entry(md5(files.get(p)), files.get(p).length, 1000 + n, id);
        }
        public Map<String, Sync.Entry> listAll() {
            Map<String, Sync.Entry> m = new HashMap<>();
            for (String p : files.keySet()) m.put(p, entries.containsKey(p) ? entries.get(p) : mk(p));
            entries = m;
            idToPath.clear(); for (Map.Entry<String, Sync.Entry> e : m.entrySet()) idToPath.put(e.getValue().id, e.getKey());
            return new HashMap<>(m);
        }
        public Sync.Entry entry(String p) { return entries.get(p); }
        public Sync.Entry upload(File f, String p, long mt) throws IOException {
            uploads++; files.put(p, Files.readAllBytes(f.toPath())); Sync.Entry e = mk(p); entries.put(p, e); return e;
        }
        public void download(Sync.Entry e, File dest) throws IOException {
            downloads++; Files.write(dest.toPath(), files.get(idToPath.get(e.id)));
        }
        public void trash(String p) { files.remove(p); entries.remove(p); }
        public void move(String s, String d) {
            files.put(d, files.remove(s)); Sync.Entry e = entries.remove(s); entries.put(d, e); idToPath.put(e.id, d);
        }
    }

    static String md5(byte[] b) {
        try {
            StringBuilder sb = new StringBuilder();
            for (byte x : MessageDigest.getInstance("MD5").digest(b)) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    static class Device {
        final File root, trash; final MemState st = new MemState(); final FakeDrive d; final String name;
        Device(File base, String name, FakeDrive d) {
            this.name = name; this.d = d; root = new File(base, name); trash = new File(base, name + "-trash"); root.mkdirs();
        }
        void write(String p, String s) throws IOException {
            File f = new File(root, p); f.getParentFile().mkdirs(); Files.write(f.toPath(), s.getBytes());
            f.setLastModified(f.lastModified() + 5000);
        }
        Set<String> files() throws IOException {
            Set<String> out = new TreeSet<>();
            Files.walk(root.toPath()).filter(Files::isRegularFile).forEach(x -> out.add(root.toPath().relativize(x).toString().replace('\\', '/')));
            return out;
        }
        Map<String, Integer> sync() throws Exception {
            LocalFolder lf = new LocalFolder(root, trash, st, null);
            List<Sync.Action> a = Sync.plan(lf.scan(), d.listAll(), st.all());
            Sync.checkSafety(a, Math.max(st.all().size(), 1), 20, 0.25);
            return Sync.execute(a, lf, d, st, name, "20261127-1100", s -> {});
        }
    }

    static int failures = 0;
    static void check(boolean ok, String what) {
        System.out.println((ok ? "ok    " : "FAIL  ") + what);
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        File base = Files.createTempDirectory("ps").toFile();
        FakeDrive drive = new FakeDrive();
        Device pc = new Device(base, "pc", drive), phone = new Device(base, "phone", drive);

        phone.write("IMG_1.jpg", "one"); pc.write("Holiday/IMG_2.jpg", "two");
        pc.write("same.jpg", "same"); phone.write("same.jpg", "same");
        for (String n : new String[]{"a", "b", "c", "d"}) pc.write(n + ".jpg", n);
        pc.sync(); phone.sync(); pc.sync();
        check(pc.files().equals(phone.files()) && pc.files().size() == 7, "new files reach both devices");
        check(drive.uploads == 7 && drive.downloads == 6, "identical file uploaded once, not re-downloaded (" + drive.uploads + "/" + drive.downloads + ")");

        int u = drive.uploads, dl = drive.downloads;
        pc.sync(); phone.sync();
        check(drive.uploads == u && drive.downloads == dl, "second run does nothing");

        new File(phone.root, "a.jpg").delete(); phone.sync(); pc.sync();
        check(!pc.files().contains("a.jpg") && new File(pc.trash, new java.text.SimpleDateFormat("yyyy-MM-dd").format(new Date()) + "/a.jpg").exists(),
                "delete on phone -> moved to trash on PC");

        phone.write("b.jpg", "b edited on phone"); phone.sync(); pc.sync();
        check(new String(Files.readAllBytes(new File(pc.root, "b.jpg").toPath())).equals("b edited on phone"), "edit propagates");

        pc.write("c.jpg", "pc edit"); phone.write("c.jpg", "phone edit");
        pc.sync(); phone.sync(); pc.sync();
        check(phone.files().contains("c (conflict phone 20261127-1100).jpg") && pc.files().equals(phone.files()), "edit on both keeps both copies");

        u = drive.uploads; dl = drive.downloads;
        new File(phone.root, "Album").mkdirs();
        new File(phone.root, "IMG_1.jpg").renameTo(new File(phone.root, "Album/IMG_1.jpg"));
        Map<String, Integer> c1 = phone.sync(); Map<String, Integer> c2 = pc.sync();
        check(c1.containsKey("move_remote") && c2.containsKey("move_local") && drive.uploads == u && drive.downloads == dl
                && pc.files().contains("Album/IMG_1.jpg"), "rename = move, no re-transfer");

        for (int i = 0; i < 40; i++) pc.write("bulk/" + i + ".jpg", "x" + i);
        pc.sync(); phone.sync();
        for (int i = 0; i < 40; i++) new File(phone.root, "bulk/" + i + ".jpg").delete();
        boolean blocked = false;
        try { phone.sync(); } catch (Sync.MassDeleteException e) { blocked = true; }
        check(blocked && drive.files.size() >= 40, "mass delete is blocked");

        System.out.println(failures == 0 ? "\nALL PASSED" : "\n" + failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
