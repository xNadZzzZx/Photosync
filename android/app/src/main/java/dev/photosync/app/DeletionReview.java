package dev.photosync.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;

/** Foreground review only; rejecting or dismissing a plan never authorizes a deletion. */
public final class DeletionReview {
    private DeletionReview() {}
    private static String seenKey(String name) { return "delete_prompt_seen_" + name; }

    public static boolean hasUnseen(Context c) {
        for (String name : SyncWorker.DELETE_TARGETS) {
            String token = SyncWorker.pendingToken(c, name);
            if (!token.isEmpty() && !token.equals(Prefs.get(c).getString(seenKey(name), ""))) return true;
        }
        return false;
    }

    public static AlertDialog show(Activity a, boolean automatic) {
        if (a.isFinishing() || a.isDestroyed()) return null;
        List<String> names = new ArrayList<>(), labels = new ArrayList<>();
        for (String name : SyncWorker.DELETE_TARGETS) {
            String token = SyncWorker.pendingToken(a, name);
            if (token.isEmpty() || (automatic && token.equals(Prefs.get(a).getString(seenKey(name), "")))) continue;
            names.add(name);
            labels.add(SyncWorker.pendingSummary(a, name).split("\n", 2)[0]);
        }
        if (names.isEmpty()) {
            if (automatic) return null;
            return new AlertDialog.Builder(a).setTitle("No paused deletions")
                    .setMessage("Run Preview or Sync now to check for changes.")
                    .setPositiveButton("OK", null).show();
        }
        if (names.size() == 1) return review(a, names.get(0));
        return new AlertDialog.Builder(a).setTitle("Deletion approval required")
                .setItems(labels.toArray(new String[0]), (d, which) -> review(a, names.get(which)))
                .setNegativeButton("Not now", (d, which) -> markSeen(a, names))
                .setOnCancelListener(d -> markSeen(a, names)).show();
    }

    private static void markSeen(Activity a, List<String> names) {
        android.content.SharedPreferences.Editor e = Prefs.get(a).edit();
        for (String name : names) e.putString(seenKey(name), SyncWorker.pendingToken(a, name));
        e.apply();
    }

    private static AlertDialog review(Activity a, String name) {
        String token = SyncWorker.pendingToken(a, name);
        String summary = SyncWorker.pendingSummary(a, name);
        Prefs.get(a).edit().putString(seenKey(name), token).apply();
        return new AlertDialog.Builder(a).setTitle("Large deletion detected")
                .setMessage(summary + "\n\nDid you intend to synchronize these deletions?")
                .setNegativeButton("Deny / keep paused", (d, which) ->
                        new AlertDialog.Builder(a).setTitle("Keep synchronization paused?")
                                .setMessage("No approval will be granted. Files already deleted are not automatically restored.")
                                .setNegativeButton("Back", (x, y) -> review(a, name))
                                .setPositiveButton("Confirm pause", (x, y) ->
                                        Toast.makeText(a, "Deletion not approved", Toast.LENGTH_SHORT).show()).show())
                .setPositiveButton("Accept", (d, which) ->
                        new AlertDialog.Builder(a).setTitle("Confirm deletion")
                                .setMessage(summary + "\n\nThis authorizes only this exact plan. A changed plan requires another review.")
                                .setNegativeButton("Cancel", null)
                                .setPositiveButton("Confirm once", (x, y) -> {
                                    if (token.isEmpty() || !token.equals(SyncWorker.pendingToken(a, name))) {
                                        Toast.makeText(a, "The plan changed. Review it again.", Toast.LENGTH_LONG).show();
                                        return;
                                    }
                                    SyncWorker.approveDeletion(a, name, token);
                                    Toast.makeText(a, "Approval submitted", Toast.LENGTH_SHORT).show();
                                }).show()).show();
    }
}
