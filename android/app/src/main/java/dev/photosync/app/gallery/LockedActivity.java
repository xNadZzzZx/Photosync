package dev.photosync.app.gallery;

import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.util.*;

/** The Locked album. Opens after fingerprint / face / screen lock; screenshots are blocked. */
public class LockedActivity extends GridScreen {
    private GalleryGrid grid;
    private volatile boolean ready;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        grid = new GalleryGrid(this, true, this);
        content.addView(grid.container, new FrameLayout.LayoutParams(-1, -1));
        title.setOnClickListener(v -> finish());
        normalBar();
    }

    @Override protected void onResume() {
        if (Locked.isOpen()) { ready = true; content.setAlpha(1f); super.onResume(); return; }
        ready = false;
        content.setAlpha(0f);
        super.onResume();
        Locked.unlock(this, ok -> {
            if (!ok) { finish(); return; }
            ready = true;
            content.setAlpha(1f);
            reload();
        });
    }

    @Override protected void onStop() { Locked.left(); super.onStop(); }

    @Override protected List<MediaRepo.Media> fetch() {
        return ready ? MediaRepo.loadFolder(Locked.dir()) : new ArrayList<>();
    }

    @Override protected GalleryGrid grid() { return grid; }

    @Override protected void show(List<MediaRepo.Media> fresh) {
        grid.setItems(Library.sortedMedia(this, fresh));
        normalBar();
    }

    @Override protected void normalBar() {
        if (grid == null || grid.selecting()) return;
        title.setText("‹  Locked album");
        title.setTextSize(22);
        actions.removeAllViews();
        actions.addView(Ui.action(this, String.valueOf(grid.items().size()), null));
        actions.addView(Ui.action(this, "Select", v -> grid.startSelection()));
        actions.addView(Ui.action(this, "⚙", v -> settings()));
    }

    private void settings() {
        boolean on = Locked.backedUp(this);
        new AlertDialog.Builder(this).setTitle("Locked album")
                .setMessage("Back up: " + (on ? "on — kept in a \"Locked\" folder on Google Drive / the NAS / your PC."
                        : "off — only on this device.") + "\n\nIt locks again a minute after you leave the app.")
                .setPositiveButton(on ? "Turn backup off" : "Turn backup on", (d, w) -> {
                    if (on) new AlertDialog.Builder(this)
                            .setMessage("Turn backup off? The copies on Google Drive, the NAS and your PC are removed at the "
                                    + "next sync (they go to the Recycle Bin there).")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Turn off", (d2, w2) -> Locked.setBackedUp(this, false)).show();
                    else Locked.setBackedUp(this, true);
                })
                .setNeutralButton("Lock now", (d, w) -> { Locked.lockNow(); finish(); })
                .setNegativeButton("Close", null).show();
    }

    @Override public void selectionChanged(int count) {
        actions.removeAllViews();
        if (count < 0) { normalBar(); return; }
        title.setText(count == 0 ? "Select items" : count + " selected");
        title.setTextSize(20);
        actions.addView(Ui.action(this, "All", v -> grid.selectAll()));
        actions.addView(Ui.action(this, "Move out", v -> {
            if (grid.selection().isEmpty()) return;
            List<MediaRepo.Media> sel = grid.selection();
            new Thread(() -> {
                List<MediaRepo.Album> albums = MediaRepo.albums(this, MediaRepo.load(this));
                runOnUiThread(() -> Actions.chooseAlbum(this, sel, albums, false, this::afterChange));
            }).start();
        }));
        actions.addView(Ui.action(this, "Delete", v -> {
            if (!grid.selection().isEmpty()) Actions.confirmDelete(this, grid.selection(), this::afterChange);
        }));
    }

    @Override public void open(List<MediaRepo.Media> list, int index) {
        MediaRepo.viewing = new ArrayList<>(list);
        startActivity(new Intent(this, ViewerActivity.class).putExtra("index", index).putExtra("locked", true));
    }
}
