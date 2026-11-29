package dev.photosync.app.gallery;

import android.app.Activity;
import android.content.Intent;
import android.database.ContentObserver;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Base for screens with a photo grid: title bar that turns into a selection bar
 * (All / Share / Move / Delete), and reloading when photos change on the phone.
 */
public abstract class GridScreen extends Activity implements GalleryGrid.Listener {
    protected LinearLayout root, bar, actions;
    protected TextView title;
    protected FrameLayout content;
    protected List<MediaRepo.Media> all = new ArrayList<>();
    protected boolean loaded;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable reload = this::reload;
    private final ContentObserver observer = new ContentObserver(main) {
        @Override public void onChange(boolean self) { main.removeCallbacks(reload); main.postDelayed(reload, 700); }
    };

    /** The grid whose selection the bar acts on (may change, e.g. when switching tabs). */
    protected abstract GalleryGrid grid();

    /** Called on the main thread with fresh data. */
    protected abstract void show(List<MediaRepo.Media> all);

    /** Loads the items (off the main thread). */
    protected List<MediaRepo.Media> fetch() { return MediaRepo.load(this); }

    /** Normal (not selecting) title-bar actions. */
    protected abstract void normalBar();

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        Ui.window(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.bg(this));
        root.setFitsSystemWindows(true);
        title = Ui.label(this, "", 26, Ui.text(this), true);
        bar = Ui.topBar(this, title);
        actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(actions);
        root.addView(bar);
        content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
    }

    @Override protected void onResume() {
        super.onResume();
        getContentResolver().registerContentObserver(MediaStore.Files.getContentUri("external"), true, observer);
        reload();
    }

    @Override protected void onPause() {
        getContentResolver().unregisterContentObserver(observer);
        super.onPause();
    }

    protected void reload() {
        IO.execute(() -> {
            List<MediaRepo.Media> fresh = fetch();
            SyncStatus.refresh(this);
            main.post(() -> { all = fresh; loaded = true; show(fresh); });
        });
    }

    // ------------------------------------------------------------------ selection bar
    @Override public void selectionChanged(int count) {
        actions.removeAllViews();
        if (count < 0) { normalBar(); return; }
        title.setText(count == 0 ? "Select items" : count + " selected");
        title.setTextSize(20);
        actions.addView(Ui.action(this, "All", v -> grid().selectAll()));
        actions.addView(Ui.action(this, "Share", v -> { if (!grid().selection().isEmpty()) Actions.share(this, grid().selection()); }));
        actions.addView(Ui.action(this, "Move", v -> {
            if (grid().selection().isEmpty()) return;
            Actions.chooseAlbum(this, grid().selection(), MediaRepo.albums(this, all), false, this::afterChange);
        }));
        actions.addView(Ui.action(this, "Delete", v -> {
            if (grid().selection().isEmpty()) return;
            Actions.confirmDelete(this, grid().selection(), this::afterChange);
        }));
        TextView more = Ui.action(this, "⋮", null);
        more.setOnClickListener(v -> {
            List<MediaRepo.Media> sel = grid().selection();
            if (sel.isEmpty()) return;
            android.widget.PopupMenu pm = new android.widget.PopupMenu(this, more);
            pm.getMenu().add(0, 2, 1, "Copy to album");
            pm.getMenu().add(0, 5, 2, "Make collage (2–6 photos)");
            pm.getMenu().add(0, 6, 2, "Make GIF (2–40 photos)");
            pm.getMenu().add(0, 3, 2, "Add to Favourites");
            pm.getMenu().add(0, 4, 3, "Remove from Favourites");
            pm.getMenu().add(0, 7, 4, "Add tag…");
            pm.getMenu().add(0, 8, 5, "Move to Locked album");
            pm.getMenu().add(0, 9, 6, "Export as PDF…");
            pm.getMenu().add(0, 10, 7, "Export as ZIP");
            pm.setOnMenuItemClickListener(it -> {
                switch (it.getItemId()) {
                    case 1: Actions.chooseAlbum(this, sel, MediaRepo.albums(this, all), false, this::afterChange); break;
                    case 2: Actions.chooseAlbum(this, sel, MediaRepo.albums(this, all), true, this::afterChange); break;
                    case 3: Actions.favourite(this, sel, true); afterChange(); break;
                    case 4: Actions.favourite(this, sel, false); afterChange(); break;
                    case 7: addTag(sel); break;
                    case 8: Locked.moveIn(this, sel, this::afterChange); break;
                    case 9: Export.pdf(this, sel); break;
                    case 10: Export.zip(this, sel); break;
                    case 5: case 6: {
                        List<MediaRepo.Media> photos = new ArrayList<>();
                        for (MediaRepo.Media m : sel) if (!m.video && !m.cloud()) photos.add(m);
                        int max = it.getItemId() == 5 ? 6 : 40;
                        if (photos.size() < 2 || photos.size() > max) {
                            android.widget.Toast.makeText(this, "Select 2–" + max + " photos (not videos)", android.widget.Toast.LENGTH_SHORT).show();
                            break;
                        }
                        CreateActivity.picked = photos;
                        startActivity(new Intent(this, CreateActivity.class).putExtra("kind", it.getItemId() == 5 ? "collage" : "gif"));
                        grid().endSelection();
                        break;
                    }
                }
                return true;
            });
            pm.show();
        });
        actions.addView(more);
    }

    private void addTag(List<MediaRepo.Media> sel) {
        dev.photosync.app.analysis.AnalysisDb adb = dev.photosync.app.analysis.AnalysisDb.get(this);
        android.widget.AutoCompleteTextView in = new android.widget.AutoCompleteTextView(this);
        in.setHint("Tag (e.g. holiday)");
        in.setThreshold(1);
        in.setAdapter(new android.widget.ArrayAdapter<>(this, android.R.layout.simple_dropdown_item_1line, adb.allTags()));
        FrameLayout box = new FrameLayout(this);
        int pad = Ui.dp(this, 20);
        box.setPadding(pad, Ui.dp(this, 8), pad, 0);
        box.addView(in);
        new android.app.AlertDialog.Builder(this).setTitle("Add a tag to " + sel.size()).setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Add", (d, w) -> {
                    String t = in.getText().toString().trim();
                    if (t.isEmpty()) return;
                    for (MediaRepo.Media m : sel) adb.addTag(m.file.getPath(), t);
                    android.widget.Toast.makeText(this, "Tagged " + sel.size() + " with \"" + t + "\" — search for it any time",
                            android.widget.Toast.LENGTH_SHORT).show();
                    grid().endSelection();
                }).show();
    }

    protected void afterChange() {
        grid().endSelection();
        main.postDelayed(reload, 400);
    }

    @Override public void onBackPressed() {
        if (grid() != null && grid().selecting()) grid().endSelection();
        else super.onBackPressed();
    }

    @Override public void open(List<MediaRepo.Media> list, int index) {
        MediaRepo.viewing = new ArrayList<>(list);
        startActivity(new Intent(this, ViewerActivity.class).putExtra("index", index));
    }

    protected View empty(String msg) {
        TextView t = Ui.label(this, msg, 16, Ui.sub(this), false);
        t.setGravity(Gravity.CENTER);
        t.setPadding(Ui.dp(this, 32), 0, Ui.dp(this, 32), 0);
        return t;
    }
}
