package dev.photosync.app.core;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Plain-Java simulation of a PC and a phone syncing through one fake Drive. Run with: java SyncSimulation */
public class SyncSimulation {
    public static class MemState implements Sync.StateStore {
        Map<String, String> synced = new HashMap<>(), md5 = new HashMap<>();
        Map<String, String[]> cache = new HashMap<>();
        public Map<String, String> all() { return new HashMap<>(synced); }
        public Map<String, String> md5s() { return new HashMap<>(md5); }
        public void set(String p, String h, String m) { synced.put(p, h); md5.put(p, m); }
        public void remove(String p) { synced.remove(p); md5.remove(p); }
        public String[] cachedHash(String p, long s, long t) {
            String[] c = cache.get(p);
            return c != null && c[0].equals(s + "") && c[1].equals(t + "") ? new String[]{c[2], c[3]} : null;
        }
        public void cacheHash(String p, long s, long t, String sha, String m) { cache.put(p, new String[]{s + "", t + "", sha, m}); }
        public void pruneCache(Set<String> keep) { cache.keySet().retainAll(keep); }
        public void commit() {}
    }

    static class FakeDrive implements Sync.Remote {
        Map<String, byte[]> files = new HashMap<>();
        Map<String, Sync.Entry> entries = new HashMap<>();
        Map<String, String> idToPath = new HashMap<>();
        Set<String> md5Only = new HashSet<>();   // paths for which "Drive" reports no SHA-256
        int uploads, downloads, n;
        boolean interruptDownload, corruptDownload;
        Sync.Entry mk(String p) {
            n++; String id = "id" + n; idToPath.put(id, p);
            byte[] b = files.get(p);
            String m = digest("MD5", b);
            return new Sync.Entry(md5Only.contains(p) ? "md5:" + m : digest("SHA-256", b), b.length, 1000 + n, id, m);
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
            downloads++;
            byte[] data = files.get(idToPath.get(e.id));
            if (interruptDownload) {
                Files.write(dest.toPath(), Arrays.copyOf(data, data.length / 2));
                throw new IOException("Simulated interrupted download");
            }
            if (corruptDownload) {
                data = data.clone();
                data[0] ^= 1;
            }
            Files.write(dest.toPath(), data);
        }
        public void trash(String p) { files.remove(p); entries.remove(p); }
        public void move(String s, String d) {
            files.put(d, files.remove(s)); entries.remove(s); Sync.Entry e = mk(d); entries.put(d, e);
        }
    }

    static String digest(String alg, byte[] b) {
        try {
            StringBuilder sb = new StringBuilder();
            for (byte x : MessageDigest.getInstance(alg).digest(b)) sb.append(String.format("%02x", x));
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
        Map<String, Integer> sync() throws Exception { return sync(root); }
        void migrate() throws Exception {
            LocalFolder lf = new LocalFolder(root, trash, st, null);
            lf.migrationMode = true;
            List<Sync.Action> actions = Sync.migrationPlan(lf.scan(), d.listAll());
            for (Sync.Action a : actions)
                if (a.kind.startsWith("delete") || a.kind.startsWith("move")) throw new AssertionError(a);
            Sync.execute(actions, lf, d, st, name, "import", s -> {});
        }
        final List<String> transfers = new java.util.ArrayList<>();
        long syncAt(long now) throws Exception {
            LocalFolder lf = new LocalFolder(root, trash, st, null);
            Map<String, Sync.Entry> local = lf.scan();
            List<Sync.Action> actions = Sync.plan(local, d.listAll(), st.all(), st.md5s());
            long ready = PhotoSettling.defer(actions, local, now);
            Sync.checkSafety(actions, st.all().size(), 20, 0.25);
            Map<String, Integer> result = Sync.execute(actions, lf, d, st, name, "settle", s -> {});
            if (result.containsKey("errors")) throw new AssertionError(result);
            return ready;
        }
        Map<String, Integer> sync(File source) throws Exception {
            LocalFolder lf = new LocalFolder(source, trash, st, null);
            List<Sync.Action> a = Sync.plan(lf.scan(), d.listAll(), st.all(), st.md5s());
            Sync.checkSafety(a, Math.max(st.all().size(), 1), 20, 0.25);
            transfers.clear();
            return Sync.execute(a, lf, d, st, name, "20261127-1100", s -> {}, null, transfers::add);
        }
    }

    static int failures = 0;
    static void check(boolean ok, String what) {
        System.out.println((ok ? "ok    " : "FAIL  ") + what);
        if (!ok) failures++;
    }

    static void storageTests() throws Exception {
        long now = 500L * 86400000L, gb = StoragePlan.GB;
        Map<String, Sync.Entry> media = new HashMap<>();
        media.put("recent", new Sync.Entry("a", 16*gb, now, null, null));
        media.put("second", new Sync.Entry("b", 6*gb, now-1, null, null));
        media.put("old", new Sync.Entry("c", 2*gb, now-40L*86400000, null, null));
        media.put("small", new Sync.Entry("d", 3*gb, now-2, null, null));
        check(StoragePlan.select(media, Set.of(), Set.of(), 30, now, 20*gb).equals(Set.of("recent","small")),
                "Storage cap takes newest fitting originals");
        check(StoragePlan.select(media, Set.of(), Set.of(), 60, now, 30*gb).size() == 4,
                "60 day option retains older items");
        check(StoragePlan.select(media, Set.of(), Set.of("old"), 0, now, gb).equals(Set.of("old")),
                "Pinned original survives zero days even above budget");
        check(StoragePlan.select(media, Set.of("old"), Set.of(), -2, now, gb).equals(Set.of("old")),
                "Own-device option preserves existing files");
        check(StoragePlan.fits(16*gb, 15*gb, gb) && !StoragePlan.fits(16*gb, 15*gb, gb+1),
                "Free space reserve is respected");
        File folder = Files.createTempDirectory("viewcache").toFile();
        ViewingCache vc = new ViewingCache(folder);
        File first = new File(folder,"first"), second = new File(folder,"second");
        Files.writeString(first.toPath(),"1234"); vc.touch(first);
        Files.writeString(second.toPath(),"1234"); vc.touch(second); vc.touch(first);
        check(vc.reserve(4,8,0) && first.exists() && !second.exists(), "Cache evicts least recently used first");
        check(!vc.reserve(9,8,0) && !vc.reserve(5,8,0), "Cache includes outstanding writes");
        vc.finish(4,null);
        int page = VideoBlocks.BLOCK;
        File offlineDir = Files.createTempDirectory("offline-proxy").toFile();
        String key = "proxyv1abcq3t";
        String stem = "video-" + key + "42-" + (page + 1) + "-";
        Files.write(new File(offlineDir, stem+"0").toPath(), new byte[page]);
        check(VideoBlocks.offline(offlineDir,key)==null, "Partial proxy is unavailable offline");
        Files.write(new File(offlineDir, stem+page).toPath(), new byte[1]);
        check(Arrays.equals(VideoBlocks.offline(offlineDir,key), new long[]{page+1,42})
                && VideoBlocks.offline(offlineDir,"proxyv1abcq4t")==null, "Complete cached quality plays offline");
        Files.delete(new File(offlineDir, stem+"0").toPath());
        Files.delete(new File(offlineDir, stem+page).toPath());
        Files.delete(offlineDir.toPath());
        List<Long> requests = new ArrayList<>();
        VideoBlocks.Source reader = (start,length) -> {
            requests.add(start);
            byte[] data = new byte[length];
            Arrays.fill(data, (byte)(start/page+1));
            return data;
        };
        VideoBlocks movie = new VideoBlocks(reader, 8L*page+9, "test", vc, () -> 3L*page, () -> 0);
        byte[] buf = new byte[24];
        check(movie.read(0,buf,1,16) == 16 && buf[1]==1 && requests.size()==1, "Playback reads only first block");
        check(movie.read(8L*page,buf,0,20)==9 && buf[0]==9 && requests.size()==2, "Video seek skips intermediate blocks");
        check(movie.read(0,buf,0,20)==20 && requests.size()==2 && movie.read(8L*page+9,buf,0,1)==-1,
                "Video seek back reuses cached block and handles EOF");
        VideoBlocks offline = new VideoBlocks((p,n) -> {throw new IOException();},8L*page+9,"test",
                new ViewingCache(folder), () -> 3L*page, () -> 0);
        check(offline.read(0,buf,0,1)==1, "Previously viewed segment available offline after restart");
        long used = vc.usage();
        VideoBlocks low = new VideoBlocks(reader, page, "other", vc, () -> 0, () -> 0);
        check(low.read(1,buf,0,1)==1 && used==vc.usage(), "Video plays in memory with no disk budget");
        boolean failed=false;
        try { new VideoBlocks((p,n)->new byte[0], 1024, "bad", vc, ()->1024, ()->0).read(0,buf,0,1); }
        catch (EOFException expected) { failed=true; }
        check(failed,"Truncated segments rejected");
    }

    public static void main(String[] args) throws Exception {
        storageTests();
        LogSummary summary = new LogSummary("29.12 01:27  secret · FoneSync: ERROR move_local Download/private.gpx : Unexpected NAS reply");
        check(summary.error && summary.scope.equals("FoneSync") && summary.operation.equals("move_local")
                && summary.reason.equals("unexpected nas reply") && summary.stamp.equals("29.12 01:27"),
                "Diagnostic export keeps event type and excludes private text");
        LogSummary relay = new LogSummary("29.12 03:54  device sync failed: Cannot reach the NAS. https://synr-zone.example:123: timeout");
        check(relay.error && relay.route.equals("relay") && relay.reason.equals("timeout"), "Relay timeout diagnosis");
        check(StreamQuality.choose(0,true,false,50000)==1 && StreamQuality.choose(0,false,false,20000)==2
                && StreamQuality.choose(0,false,true,8000)==3 && StreamQuality.choose(0,true,false,1500)==4
                && StreamQuality.choose(4,true,false,50000)==4, "Automatic and manual streaming quality");
        String digest = "0123456789abcdef0123456789abcdef";
        check(StreamQuality.path(digest,3).equals("/home/PhotoSyncStreams/v1-"+digest+"-720p.mp4"),
                "Private video stream path");
        boolean blockedStream = false;
        try { StreamQuality.path("../other",4); } catch (IllegalArgumentException ex) { blockedStream = true; }
        check(blockedStream, "Reject malformed stream path");
        SyncJobs jobs = new SyncJobs();
        check(jobs.start(true), "FoneSync starts");
        java.util.concurrent.FutureTask<Boolean> camera = new java.util.concurrent.FutureTask<>(() -> jobs.start(false));
        new Thread(camera).start();
        check(camera.get() && jobs.active(true), "Camera job can run during FoneSync");
        check(!jobs.start(false) && !jobs.start(true), "Busy libraries signal retry");
        jobs.finish(false);
        check(jobs.start(false) && jobs.active(true), "Pending photo can retry before documents finish");
        jobs.finish(false);
        jobs.finish(true);
        check(SyncJobs.overlaps("/Photo", "/photo/DCIM/") && !SyncJobs.overlaps("/Photo", "/Photos"),
                "Overlapping roots are distinguished from sibling folders");
        long day = 86400000L, now = 100 * day;
        check(MediaCheckPolicy.due(0, now), "New media needs checking");
        check(!MediaCheckPolicy.due(now - 29 * day, now), "Recent media check is current");
        check(MediaCheckPolicy.due(now - 30 * day, now), "Expired approval must wait for recheck");
        check(MediaCheckPolicy.due(-(now - day), now), "Retry unreadable media daily");
        check(!MediaCheckPolicy.due(-now, now), "Avoid immediately repeating failed checks");
        check(MediaCheckPolicy.due(now + day, now), "Recheck after clock rollback");
        File base = Files.createTempDirectory("ps").toFile();
        FakeDrive nas = new FakeDrive();
        Device pixel = new Device(base, "pixel", nas);
        String shot = "Pictures/Screenshots/test.png";
        File image = new File(pixel.root, shot);
        pixel.write(shot, "original");
        long start = image.lastModified();
        check(pixel.syncAt(start + 1000) == start + 60000 && nas.files.isEmpty(), "New screenshot waits");
        pixel.write(shot, "annotated");
        image.setLastModified(start + 18000);
        check(pixel.syncAt(start + 60000) == start + 78000 && nas.files.isEmpty(), "Annotation restarts timer");
        check(pixel.syncAt(start + 77999) != 0 && nas.uploads == 0, "No early original or edit");
        check(pixel.syncAt(start + 78000) == 0 && nas.uploads == 1 && nas.files.size() == 1
                && new String(nas.files.get(shot)).equals("annotated"), "Only final screenshot reaches NAS");
        pixel.write(shot, "second edit");
        image.setLastModified(start + 80000);
        check(pixel.syncAt(start + 81000) != 0 && nas.files.size() == 1 && nas.uploads == 1,
                "Pending edit never looks like a deletion");
        pixel.syncAt(start + 140000);
        check(nas.uploads == 2 && nas.files.size() == 1, "Settled edit replaces previously synced file");
        Files.delete(image.toPath());
        pixel.write("fresh.png", "new");
        File fresh = new File(pixel.root, "fresh.png");
        fresh.setLastModified(start + 141000);
        check(pixel.syncAt(start + 142000) != 0 && nas.files.isEmpty(), "Pixel deletion reaches NAS while another photo waits");
        Files.delete(fresh.toPath());
        pixel.syncAt(start + 202000);
        check(nas.files.isEmpty() && nas.uploads == 2, "Deleted pending screenshot is never uploaded");
        pixel.write(shot, "new photo");
        pixel.syncAt(image.lastModified() + 60000);
        nas.trash(shot);
        pixel.syncAt(image.lastModified() + 61000);
        check(!image.exists() && nas.files.isEmpty(), "NAS deletion reaches Pixel without reupload");
        FakeDrive imported = new FakeDrive();
        Device samsung = new Device(base, "samsung", imported);
        samsung.write("DCIM/a.jpg", "first");
        samsung.write("Pictures/b.jpg", "second");
        samsung.write("Pictures/c.jpg", "third");
        samsung.sync();
        check(samsung.transfers.equals(java.util.Collections.nCopies(3, "upload")), "Three completed uploads");
        Device otherPhone = new Device(base, "otherPhone", imported);
        otherPhone.sync();
        check(otherPhone.transfers.equals(java.util.Collections.nCopies(3, "download")), "Three completed downloads");
        otherPhone.sync();
        check(otherPhone.transfers.isEmpty(), "Empty scan leaves transfer times unchanged");
        Files.delete(new File(samsung.root, "DCIM/a.jpg").toPath());
        imported.trash("Pictures/b.jpg");
        samsung.write("Pictures/c.jpg", "changed");
        samsung.write("Pictures/c (conflict import 1).jpg", "keep");
        samsung.migrate();
        check(samsung.files().equals(imported.files.keySet()) && imported.files.size() == 5
                && new String(imported.files.get("Pictures/c (conflict import 2).jpg")).equals("changed")
                && samsung.sync().isEmpty(), "migration restores missing files, preserves conflicts and resumes normally");
        long originalDate = MediaDates.exif("2015:06:15 12:00:00", "+02:00");
        check(originalDate > 0 && originalDate == MediaDates.video("20150615T100000.000Z"),
                "capture date preserves EXIF offset and video creation timestamp");
        long namedDate = MediaDates.filename("IMG_20150615_120000.jpg");
        check(namedDate > 0 && MediaDates.filename("IMG_20230231.jpg") == 0,
                "filename dates are recognized and invalid calendar dates rejected");
        check(MediaDates.capture(originalDate, 200, namedDate, 300) == originalDate
                && MediaDates.capture(0, 300, namedDate, 300) == namedDate,
                "embedded capture date outranks import date; filename fallback beats copied file time");
        for (String invalid : new String[]{"../outside.jpg", "/absolute.jpg", "DCIM//a.jpg",
                "DCIM/../a.jpg", "DCIM/a\\b.jpg", "C:/file.jpg", "DCIM/CON.txt", "a.jpg:stream",
                "DCIM/.", "DCIM/.. ", "DCIM/ . ", "DCIM/... "}) {
            boolean rejected = false;
            try { SafePaths.relative(invalid); } catch (IllegalArgumentException e) { rejected = true; }
            check(rejected, "unsafe path rejected: " + invalid);
        }
        check(SafePaths.relative("DCIM/Za\u017c\u00f3\u0142\u0107 g\u0119\u015bl\u0105.jpg").startsWith("DCIM/"),
                "ordinary Unicode and spaces are accepted");
        File protectedRoot = new File(base, "path-protection");
        File outside = new File(base, "outside");
        protectedRoot.mkdirs(); outside.mkdirs();
        File untouched = new File(outside, "keep.jpg");
        Files.write(untouched.toPath(), "original".getBytes());
        LocalFolder protectedLocal = new LocalFolder(protectedRoot, new File(base, "path-trash"), new MemState(), null);
        boolean pathBlocked = false;
        try { protectedLocal.tempFile("../outside/keep.jpg"); } catch (IllegalArgumentException e) { pathBlocked = true; }
        check(pathBlocked && new String(Files.readAllBytes(untouched.toPath())).equals("original"),
                "staging cannot escape the configured root");
        Files.createSymbolicLink(new File(protectedRoot, "redirect").toPath(), outside.toPath());
        pathBlocked = false;
        try { protectedLocal.tempFile("redirect/keep.jpg"); } catch (IllegalArgumentException e) { pathBlocked = true; }
        check(pathBlocked, "symbolic-link ancestor cannot redirect a download");
        pathBlocked = false;
        try { protectedLocal.scan(); } catch (IOException e) { pathBlocked = true; }
        check(pathBlocked, "unsafe local scan aborts instead of returning a partial inventory");
        pathBlocked = false;
        try { Sync.plan(Collections.emptyMap(), Collections.singletonMap("../outside/keep.jpg",
                new Sync.Entry("fake", 8, 1, "id", null)), Collections.emptyMap(), Collections.emptyMap()); }
        catch (IllegalArgumentException e) { pathBlocked = true; }
        check(pathBlocked, "unsafe remote inventory aborts before planning");
        // Regression: a real FoneSync folder ending in a space must round-trip
        // verbatim on Android/Linux. Do not silently trim or rename it.
        if (File.separatorChar != '\\') {
            FakeDrive spaceDrive = new FakeDrive();
            Device sender = new Device(base, "space-sender", spaceDrive);
            Device receiver = new Device(base, "space-receiver", spaceDrive);
            String unusual = "Download/Brazil, Sao Paulo - Parque Ibirapeura park /photo.jpg ";
            String ordinary = "Download/Brazil, Sao Paulo - Parque Ibirapeura park/photo.jpg";
            String dotted = "Download/another.folder./notes.txt";
            sender.write(unusual, "trailing space");
            sender.write(ordinary, "distinct regular name");
            sender.write(dotted, "trailing dot");
            sender.sync(); receiver.sync(); sender.sync();
            check(receiver.files().equals(sender.files()) && receiver.files().size() == 3,
                    "trailing spaces and dots survive two-device sync without renaming or collisions");
            check("trailing space".equals(new String(Files.readAllBytes(new File(receiver.root, unusual).toPath())))
                    && "distinct regular name".equals(new String(Files.readAllBytes(new File(receiver.root, ordinary).toPath()))),
                    "names with and without trailing spaces are different files");
            check(receiver.st.all().containsKey(unusual) && receiver.sync().isEmpty(),
                    "exact filename preserved in sync history, next run unchanged");
        }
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
        check(phone.files().stream().anyMatch(p -> p.startsWith("c (conflict phone 20261127-1100-") && p.endsWith(".jpg")) && pc.files().equals(phone.files()), "edit on both keeps both copies");

        u = drive.uploads; dl = drive.downloads;
        new File(phone.root, "Album").mkdirs();
        new File(phone.root, "IMG_1.jpg").renameTo(new File(phone.root, "Album/IMG_1.jpg"));
        Map<String, Integer> c1 = phone.sync(); Map<String, Integer> c2 = pc.sync();
        check(c1.containsKey("move_remote") && c2.containsKey("move_local") && drive.uploads == u && drive.downloads == dl
                && pc.files().contains("Album/IMG_1.jpg"), "rename = move, no re-transfer");

        drive.md5Only.add("old/a.jpg"); drive.md5Only.add("old/b.jpg");
        pc.write("old/a.jpg", "old a"); pc.write("old/b.jpg", "old b"); phone.write("old/b.jpg", "old b");
        u = drive.uploads; dl = drive.downloads;
        pc.sync(); phone.sync(); pc.sync();
        check(drive.uploads - u == 2 && drive.downloads - dl == 1, "Drive without SHA-256: matched by MD5");
        u = drive.uploads; dl = drive.downloads;
        pc.sync(); phone.sync(); pc.sync();
        check(drive.uploads == u && drive.downloads == dl, "MD5-only files stay stable (no re-upload loop)");
        drive.md5Only.add("old/b-renamed.jpg");
        new File(pc.root, "old/b.jpg").renameTo(new File(pc.root, "old/b-renamed.jpg"));
        new File(phone.root, "old/a.jpg").delete();
        pc.sync(); phone.sync(); pc.sync();
        check(drive.uploads == u && drive.downloads == dl && phone.files().contains("old/b-renamed.jpg")
                && !pc.files().contains("old/a.jpg"), "MD5-only files: rename and delete recognised");


        // Simulate an unreadable directory and a file vanishing during enumeration, independent of OS permissions.
        Set<String> remoteBefore = new HashSet<>(drive.files.keySet());
        Map<String, String> stateBefore = phone.st.all();
        File inaccessible = new File(phone.root.getPath()) {
            @Override public File[] listFiles() { return null; }
        };
        boolean scanBlocked = false;
        try { phone.sync(inaccessible); } catch (IOException e) { scanBlocked = true; }
        check(scanBlocked && remoteBefore.equals(drive.files.keySet()) && stateBefore.equals(phone.st.all()),
                "directory listing failure stops sync without remote deletes or history changes");
        File incomplete = new File(phone.root.getPath()) {
            @Override public File[] listFiles() { return new File[]{new File(phone.root, "vanished-during-scan.jpg")}; }
        };
        scanBlocked = false;
        try { phone.sync(incomplete); } catch (IOException e) { scanBlocked = true; }
        check(scanBlocked && remoteBefore.equals(drive.files.keySet()) && stateBefore.equals(phone.st.all()),
                "file disappearing during scan stops sync without remote deletes");
        phone.sync();
        check(remoteBefore.equals(drive.files.keySet()), "normal sync resumes after transient scan failure");

        FakeDrive replacementDrive = new FakeDrive();
        Device writer = new Device(base, "writer", replacementDrive);
        Device reader = new Device(base, "reader", replacementDrive);
        writer.write("a.jpg", "original");
        writer.sync(); reader.sync();
        Map<String, String> beforeReplacement = reader.st.all();
        writer.write("a.jpg", "new version");
        writer.sync();
        File original = new File(reader.root, "a.jpg");
        replacementDrive.interruptDownload = true;
        Map<String, Integer> interrupted = reader.sync();
        check(interrupted.getOrDefault("errors", 0) == 1
                && new String(Files.readAllBytes(original.toPath())).equals("original")
                && reader.st.all().equals(beforeReplacement)
                && reader.files().equals(Collections.singleton("a.jpg")),
                "interrupted download preserves original, history and cleans staging file");
        replacementDrive.interruptDownload = false;
        replacementDrive.corruptDownload = true;
        Map<String, Integer> corrupted = reader.sync();
        check(corrupted.getOrDefault("errors", 0) == 1
                && new String(Files.readAllBytes(original.toPath())).equals("original")
                && reader.st.all().equals(beforeReplacement)
                && reader.files().equals(Collections.singleton("a.jpg")),
                "same-size corrupt download preserves original and history");
        replacementDrive.corruptDownload = false;
        reader.sync();
        check(new String(Files.readAllBytes(original.toPath())).equals("new version")
                && reader.st.all().equals(writer.st.all())
                && reader.files().equals(Collections.singleton("a.jpg")),
                "successful retry atomically replaces original");
        LocalFolder staged = new LocalFolder(reader.root, reader.trash, reader.st, null);
        staged.scan();
        long oldTime = original.lastModified();
        Files.write(original.toPath(), "new versioN".getBytes());
        original.setLastModified(oldTime);
        boolean stale = false;
        try { staged.trash("a.jpg"); } catch (IOException e) { stale = true; }
        check(stale && original.isFile()
                && new String(Files.readAllBytes(original.toPath())).equals("new versioN"),
                "same-size local edit after scan is not deleted");
        staged.scan();
        File transfer = staged.tempFile("a.jpg");
        Files.write(transfer.toPath(), "replacement".getBytes());
        String[] transferHash = LocalFolder.hash(transfer);
        Files.write(original.toPath(), "local edit!".getBytes());
        stale = false;
        try { staged.finishDownload(transfer, "a.jpg", new Sync.Entry(transferHash[0], transfer.length(), 1, null, transferHash[1])); }
        catch (IOException e) { stale = true; }
        check(stale && new String(Files.readAllBytes(original.toPath())).equals("local edit!"),
                "local edit during download is not overwritten");
        transfer.delete();
        File first = staged.tempFile("a.jpg"), second = staged.tempFile("a.jpg");
        check(!first.equals(second) && first.getParentFile().equals(original.getParentFile())
                && LocalFolder.skipped(first.getName()) && LocalFolder.skipped(second.getName()),
                "concurrent staging paths are distinct, hidden and beside destination");
        first.delete(); second.delete();

        for (int i = 0; i < 40; i++) pc.write("bulk/" + i + ".jpg", "x" + i);
        pc.sync(); phone.sync();
        for (int i = 0; i < 40; i++) new File(phone.root, "bulk/" + i + ".jpg").delete();
        boolean blocked = false;
        try { phone.sync(); } catch (Sync.MassDeleteException e) { blocked = true; }
        check(blocked && drive.files.size() >= 40, "mass delete is blocked");

        List<Sync.Action> deletes = new ArrayList<>();
        Map<String, Sync.Entry> victims = new HashMap<>();
        for (int i = 0; i < 21; i++) {
            String p = "folder/" + i;
            deletes.add(new Sync.Action("delete_remote", p, null, "deleted locally"));
            victims.put(p, new Sync.Entry("hash" + i, 5, 1, p, "md5" + i));
        }
        blocked = false;
        try { Sync.checkSafety(deletes, 100000, 20, .25); } catch (Sync.MassDeleteException e) { blocked = true; }
        check(blocked, "absolute limit protects large libraries even below percentage limit");
        blocked = false;
        try { Sync.checkSafety(deletes.subList(0, 2), 3, 20, .25); } catch (Sync.MassDeleteException e) { blocked = true; }
        check(blocked, "relative limit protects small libraries");
        Sync.checkSafety(deletes.subList(0, 1), 1, 20, .25);
        Sync.checkSafety(deletes.subList(0, 20), 1000, 20, .25);
        String approved = Sync.deletionToken(deletes, Collections.emptyMap(), victims, "nas");
        Collections.reverse(deletes);
        check(approved.equals(Sync.deletionToken(deletes, Collections.emptyMap(), victims, "nas"))
                && !approved.equals(Sync.deletionToken(deletes, Collections.emptyMap(), victims, "nasfiles"))
                && !approved.equals(Sync.deletionToken(deletes.subList(0, 20), Collections.emptyMap(), victims, "nas")),
                "approval is independent of order but bound to target and exact deletion paths");
        victims.get("folder/0").hash = "edited";
        check(!approved.equals(Sync.deletionToken(deletes, Collections.emptyMap(), victims, "nas")),
                "changed deletion victim requires fresh approval");
        List<Sync.Action> approvedPlan = Sync.plan(new LocalFolder(phone.root, phone.trash, phone.st, null).scan(),
                drive.listAll(), phone.st.all(), phone.st.md5s());
        LocalFolder approvedLocal = new LocalFolder(phone.root, phone.trash, phone.st, null);
        approvedLocal.scan();
        Map<String, Integer> approvedCounts = Sync.execute(approvedPlan, approvedLocal, drive, phone.st, "phone",
                "20261130-2200", s -> {});
        check(approvedCounts.getOrDefault("delete_remote", 0) == 40
                && !drive.files.containsKey("bulk/0.jpg"), "explicitly approved mass delete still executes");

        System.out.println(failures == 0 ? "\nALL PASSED" : "\n" + failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
