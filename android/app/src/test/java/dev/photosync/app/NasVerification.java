package dev.photosync.app;

import dev.photosync.app.core.Sync;
import dev.photosync.app.core.LocalFolder;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Run by windows/tests/check_android_nas.py against a disposable Synology server. */
public final class NasVerification {
    interface Operation { void run() throws IOException; }

    static void reject(Operation op) throws IOException {
        try {
            op.run();
        } catch (IOException expected) {
            if (expected.getMessage().contains("checksum mismatch") ||
                    expected.getMessage().startsWith("NAS upload verification failed: ") ||
                    expected.getMessage().contains("keeping original")) return;
            throw expected;
        }
        throw new AssertionError("Corruption accepted");
    }

    public static void main(String[] args) throws Exception {
        if (!NasClient.homeAddress("192.168.1.20").equals("https://192.168.1.20:5001") ||
                !NasClient.homeAddress("192.168.1.20:5443/").equals("https://192.168.1.20:5443"))
            throw new AssertionError("Home normalization");
        NasClient.QC_GLOBAL = "http://127.0.0.1:1/unreachable";
        NasClient nas = new NasClient("fallback", args[0], "photo", "secret", "/photo/PhotoSync",
                null, null, null).connect();
        File file = Path.of(args[1], "photo.jpg").toFile();
        File tmp = Path.of(args[1], "download.part").toFile();
        Files.writeString(file.toPath(), "good");
        try {
            if (!nas.route().equals("Home address")) throw new AssertionError("Wrong route");
            nas.listAll();
            nas.assertCurrent("Brazil, Sao Paulo - park" + (File.separatorChar == '/' ? " " : ""), null);
            nas.assertCurrent("missing.jpg", null);
            if (args[2].equals("roundtrip")) {
                nas.enableActivity("0123456789abcdef0123456789abcdef", "Phone");
                nas.publishActivity();
                nas.publishActivity();
            }
            if (args[2].equals("upload")) {
                reject(() -> nas.upload(file, "photo.jpg", file.lastModified()));
                if (nas.entry("photo.jpg") != null) throw new AssertionError("Bad upload cached");
                return;
            }
            Sync.Entry entry = nas.upload(file, "photo.jpg", file.lastModified());
            try {
                nas.assertCurrent("photo.jpg", null);
                throw new AssertionError("Existing path treated as absent");
            } catch (IOException expected) {
                if (!expected.getMessage().contains("appeared")) throw expected;
            }
            if (args[2].equals("download")) {
                try {
                    nas.videoRange(entry.id, entry.size, 1, 2);
                    throw new AssertionError("Ignored Range accepted");
                } catch (IOException expected) { /* full body must never become a playback block */ }
                Sync.Entry pending = new Sync.Entry("pending", entry.size, entry.mtimeMs, entry.id, null);
                reject(() -> nas.download(pending, tmp));
                return;
            }
            nas.download(entry, tmp);
            if (Files.mismatch(file.toPath(), tmp.toPath()) != -1) throw new AssertionError("Bad download");
            if (!new String(nas.videoRange(entry.id, entry.size, 1, 2)).equals("oo"))
                throw new AssertionError("Wrong video byte range");
            nas.verifyBeforeOffload(file, entry, entry);
            if (!LocalFolder.matchesOriginal(file, entry)) throw new AssertionError("Valid cache rejected");
            Files.writeString(file.toPath(), "edit");
            if (LocalFolder.matchesOriginal(file, entry)) throw new AssertionError("Stale cache accepted");
            reject(() -> nas.verifyBeforeOffload(file, entry, entry));
            nas.migrationMode = true;
            try {
                nas.upload(file, "photo.jpg", file.lastModified());
                throw new AssertionError("Migration overwrote an existing NAS file");
            } catch (NasClient.NasException expected) {
                nas.download(entry, tmp);
                if (!LocalFolder.matchesOriginal(tmp, entry)) throw new AssertionError("Original changed");
            }
            nas.migrationMode = false;
            nas.upload(file, "photo.jpg", file.lastModified());
            Files.writeString(file.toPath(), "good");
            reject(() -> nas.verifyBeforeOffload(file, entry, entry));
            nas.trash("photo.jpg");
            nas.saveIndex();
            if (nas.listAll().containsKey("photo.jpg")) throw new AssertionError("Synced deletion still visible");
        } finally {
            nas.logout();
        }
    }
}
