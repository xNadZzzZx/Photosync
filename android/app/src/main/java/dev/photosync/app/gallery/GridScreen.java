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
            List<MediaRepo.Media> fresh = MediaRepo.load(this);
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
            Actions.chooseAlbum(this, grid().selection(), MediaRepo.albums(this, all), this::afterChange);
        }));
        actions.addView(Ui.action(this, "Delete", v -> {
            if (grid().selection().isEmpty()) return;
            Actions.confirmDelete(this, grid().selection(), this::afterChange);
        }));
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
