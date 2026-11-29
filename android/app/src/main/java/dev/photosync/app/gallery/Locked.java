package dev.photosync.app.gallery;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;
import android.widget.CheckBox;

import java.io.File;
import java.util.*;

import dev.photosync.app.Prefs;

/**
 * The Locked album: a folder (PhotoSync-Locked, with .nomedia so other apps and the gallery
 * don't see it) that only opens after fingerprint, face or the screen lock. It locks again
 * when you leave the app for more than a minute.
 */
public final class Locked {
    private Locked() {}
    public static final String KEY = "Locked";
    private static final int AUTH = BiometricManager.Authenticators.BIOMETRIC_STRONG
            | BiometricManager.Authenticators.DEVICE_CREDENTIAL;
    private static boolean unlocked;
    private static long leftAt;

    public static File dir() { return new File(Prefs.storage(), "PhotoSync-Locked"); }

    static File ensureDir() {
        File d = dir();
        d.mkdirs();
        try { new File(d, ".nomedia").createNewFile(); } catch (Exception ignored) {}
        return d;
    }

    /** Whether the Locked album is backed up (to the same places as everything else). On by default. */
    public static boolean backedUp(Context c) { return Prefs.get(c).getBoolean("locked_backup", true); }

    public static void setBackedUp(Context c, boolean on) {
        Prefs.get(c).edit().putBoolean("locked_backup", on).apply();
        applyBackup(c);
    }

    /** Adds or removes the Locked folder in the synced-folder list. */
    static void applyBackup(Context c) {
        LinkedHashMap<String, File> f = Prefs.folders(c);
        boolean want = backedUp(c) && dir().isDirectory();
        if (want == f.containsKey(KEY)) return;
        if (want) f.put(KEY, dir()); else f.remove(KEY);
        Prefs.setFolders(c, f);
    }

    // ------------------------------------------------------------------ lock state
    static void left() { if (unlocked) leftAt = System.currentTimeMillis(); }

    static boolean isOpen() {
        if (unlocked && leftAt > 0 && System.currentTimeMillis() - leftAt > 60_000) unlocked = false;
        leftAt = 0;
        return unlocked;
    }

    static void lockNow() { unlocked = false; }

    interface Result { void done(boolean ok); }

    static void unlock(Activity a, Result r) {
        if (isOpen()) { r.done(true); return; }
        BiometricManager bm = a.getSystemService(BiometricManager.class);
        if (bm == null || bm.canAuthenticate(AUTH) != BiometricManager.BIOMETRIC_SUCCESS) {
            new AlertDialog.Builder(a).setTitle("Locked album")
                    .setMessage("Set up a screen lock first (fingerprint, face, PIN, pattern or password) in Android Settings → Security. "
                            + "The Locked album opens with it.")
                    .setPositiveButton("OK", (d, w) -> r.done(false))
                    .setOnCancelListener(d -> r.done(false)).show();
            return;
        }
        BiometricPrompt p = new BiometricPrompt.Builder(a)
                .setTitle("Locked album")
                .setSubtitle("Use your fingerprint, face or screen lock")
                .setAllowedAuthenticators(AUTH)
                .build();
        p.authenticate(new CancellationSignal(), a.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
            @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult res) {
                unlocked = true; leftAt = 0; r.done(true);
            }
            @Override public void onAuthenticationError(int code, CharSequence msg) { r.done(false); }
        });
    }

    // ------------------------------------------------------------------ moving in / out
    /** Asks, then moves the items into the Locked album. */
    public static void moveIn(Activity a, List<MediaRepo.Media> all, Actions.Done done) {
        List<MediaRepo.Media> items = new ArrayList<>();
        for (MediaRepo.Media m : all) if (!m.cloud()) items.add(m);
        if (items.size() < all.size())
            android.widget.Toast.makeText(a, "Online-only photos must be downloaded first", android.widget.Toast.LENGTH_SHORT).show();
        if (items.isEmpty()) return;
        CheckBox backup = new CheckBox(a);
        backup.setText("Keep backing them up (in a \"Locked\" folder on Google Drive / the NAS / your PC)");
        backup.setChecked(backedUp(a));
        int pad = Ui.dp(a, 20);
        backup.setPadding(pad / 2, pad / 2, pad, 0);
        new AlertDialog.Builder(a).setTitle("Move " + items.size() + " to the Locked album?")
                .setMessage("They disappear from the gallery, search and other apps, and only open with your fingerprint, "
                        + "face or screen lock. If backup is off, the copies on Google Drive, the NAS and your PC are "
                        + "removed at the next sync (they go to the Recycle Bin there).")
                .setView(backup)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Move", (d, w) -> {
                    File dir = ensureDir();
                    setBackedUp(a, backup.isChecked());
                    Actions.move(a, items, dir);
                    // nothing about locked pictures (faces, things, places) stays in search
                    for (File f : dir.listFiles() == null ? new File[0] : dir.listFiles())
                        dev.photosync.app.analysis.AnalysisDb.get(a).forget(f.getPath());
                    done.run();
                }).show();
    }
}
