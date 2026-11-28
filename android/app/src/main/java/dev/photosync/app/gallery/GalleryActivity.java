package dev.photosync.app.gallery;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

import dev.photosync.app.Prefs;
import dev.photosync.app.SyncSettingsActivity;
import dev.photosync.app.SyncWorker;

/** Home screen: Pictures (all, by day) and Albums (one per folder) tabs. */
public class GalleryActivity extends GridScreen {
    private GalleryGrid pictures;
    private RecyclerView albumsView;
    private final List<MediaRepo.Album> albums = new ArrayList<>();
    private TextView tabPictures, tabAlbums;
    private GridLayoutManager albumLm;
    static final int MIN_ALBUM_SPAN = 2, MAX_ALBUM_SPAN = 6;
    private boolean onAlbums;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        pictures = new GalleryGrid(this, true, this);
        albumsView = new RecyclerView(this);
        albumLm = new GridLayoutManager(this, albumSpan());
        albumsView.setLayoutManager(albumLm);
        albumsView.setAdapter(new AlbumAdapter());
        pinchAlbums();
        albumsView.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 8), Ui.dp(this, 24));
        albumsView.setClipToPadding(false);

        LinearLayout tabs = new LinearLayout(this);
        tabs.setBackgroundColor(Ui.bar(this));
        tabPictures = tab("Pictures", v -> showTab(false));
        tabAlbums = tab("Albums", v -> showTab(true));
        tabs.addView(tabPictures, new LinearLayout.LayoutParams(0, -2, 1));
        tabs.addView(tabAlbums, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(tabs);
        onAlbums = b != null && b.getBoolean("albums");
        showTab(onAlbums);
        Actions.purgeOld();
    }

    // ------------------------------------------------------------------ album size
    private int albumSpan() {
        return Math.max(MIN_ALBUM_SPAN, Math.min(MAX_ALBUM_SPAN, Prefs.get(this).getInt("album_span", 4)));
    }

    private void setAlbumSpan(int span) {
        span = Math.max(MIN_ALBUM_SPAN, Math.min(MAX_ALBUM_SPAN, span));
        Prefs.get(this).edit().putInt("album_span", span).apply();
        albumLm.setSpanCount(span);
        albumsView.getAdapter().notifyDataSetChanged();
    }

    /** Pinch out = bigger albums (fewer per row), pinch in = smaller. */
    private void pinchAlbums() {
        android.view.ScaleGestureDetector pinch = new android.view.ScaleGestureDetector(this,
                new android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    float acc = 1;
                    @Override public boolean onScaleBegin(@NonNull android.view.ScaleGestureDetector d) { acc = 1; return true; }
                    @Override public boolean onScale(@NonNull android.view.ScaleGestureDetector d) {
                        acc *= d.getScaleFactor();
                        if (acc > 1.3f) { setAlbumSpan(albumSpan() - 1); acc = 1; }
                        else if (acc < 0.77f) { setAlbumSpan(albumSpan() + 1); acc = 1; }
                        return true;
                    }
                });
        albumsView.addOnItemTouchListener(new RecyclerView.SimpleOnItemTouchListener() {
            @Override public boolean onInterceptTouchEvent(@NonNull RecyclerView rv, @NonNull android.view.MotionEvent e) {
                pinch.onTouchEvent(e);
                return e.getPointerCount() > 1;
            }
            @Override public void onTouchEvent(@NonNull RecyclerView rv, @NonNull android.view.MotionEvent e) { pinch.onTouchEvent(e); }
        });
    }

    private void chooseAlbumSize() {
        String[] labels = {"Large (2 per row)", "3 per row", "Medium (4 per row)", "5 per row", "Small (6 per row)"};
        new android.app.AlertDialog.Builder(this).setTitle("Album size")
                .setSingleChoiceItems(labels, albumSpan() - MIN_ALBUM_SPAN, (d, which) -> {
                    setAlbumSpan(which + MIN_ALBUM_SPAN);
                    d.dismiss();
                }).show();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("albums", onAlbums);
    }

    private TextView tab(String s, View.OnClickListener l) {
        TextView t = Ui.action(this, s, l);
        t.setTextSize(16);
        t.setPadding(0, Ui.dp(this, 16), 0, Ui.dp(this, 16));
        return t;
    }

    private void showTab(boolean albumsTab) {
        if (pictures.selecting()) pictures.endSelection();
        onAlbums = albumsTab;
        tabPictures.setTextColor(albumsTab ? Ui.sub(this) : Ui.text(this));
        tabAlbums.setTextColor(albumsTab ? Ui.text(this) : Ui.sub(this));
        render();
    }

    private void render() {
        content.removeAllViews();
        if (!Environment.isExternalStorageManager()) {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER);
            box.addView(empty("PhotoSync needs access to your photos and videos to show and sync them."));
            TextView go = Ui.action(this, "Allow access", v -> startActivity(new Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName()))));
            go.setTextColor(Ui.ACCENT);
            box.addView(go);
            content.addView(box, new FrameLayout.LayoutParams(-1, -1));
        } else if (!loaded) {
            // first load still running: show nothing rather than "no pictures"
        } else if (all.isEmpty()) {
            content.addView(empty("No pictures or videos yet."), new FrameLayout.LayoutParams(-1, -1));
        } else {
            content.addView(onAlbums ? albumsView : pictures.view, new FrameLayout.LayoutParams(-1, -1));
        }
        normalBar();
    }

    @Override protected GalleryGrid grid() { return pictures; }

    @Override protected void show(List<MediaRepo.Media> fresh) {
        pictures.setItems(fresh);
        albums.clear();
        albums.addAll(MediaRepo.albums(this, fresh));
        if (albumsView.getAdapter() != null) albumsView.getAdapter().notifyDataSetChanged();
        boolean showingGrid = content.getChildCount() > 0 && content.getChildAt(0) instanceof RecyclerView;
        if (!showingGrid || fresh.isEmpty()) render();
    }

    @Override protected void normalBar() {
        if (pictures.selecting()) return;
        title.setText(onAlbums ? "Albums" : "Pictures");
        title.setTextSize(26);
        actions.removeAllViews();
        actions.addView(Ui.action(this, "⟳", v -> {
            SyncWorker.runNow(this, false);
            android.widget.Toast.makeText(this, "Syncing…", android.widget.Toast.LENGTH_SHORT).show();
        }));
        TextView more = Ui.action(this, "⋮", null);
        more.setOnClickListener(v -> {
            PopupMenu pm = new PopupMenu(this, more);
            pm.getMenu().add(0, 1, 0, "Select");
            if (onAlbums) pm.getMenu().add(0, 4, 1, "Album size…");
            pm.getMenu().add(0, 2, 2, "Recycle bin");
            pm.getMenu().add(0, 3, 3, "Sync and settings");
            pm.setOnMenuItemClickListener(it -> {
                if (it.getItemId() == 1) { showTab(false); pictures.startSelection(); }
                if (it.getItemId() == 2) startActivity(new Intent(this, TrashActivity.class));
                if (it.getItemId() == 3) startActivity(new Intent(this, SyncSettingsActivity.class));
                if (it.getItemId() == 4) chooseAlbumSize();
                return true;
            });
            pm.show();
        });
        actions.addView(more);
        String st = Prefs.get(this).getString("status", "");
        if (st.contains("failed") || st.contains("paused") || st.contains("needs")) more.setTextColor(0xFFE5484D);
    }

    @Override protected void onResume() {
        super.onResume();
        render();
    }

    // ------------------------------------------------------------------ albums tab
    private class AlbumAdapter extends RecyclerView.Adapter<AlbumAdapter.H> {
        class H extends RecyclerView.ViewHolder {
            final ImageView cover;
            final TextView name, count;
            MediaRepo.Album album;
            H(LinearLayout v) {
                super(v);
                cover = new ImageView(GalleryActivity.this);
                cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
                cover.setBackgroundColor(Ui.placeholder(GalleryActivity.this));
                Ui.round(cover, 10);
                GalleryGrid.SquareFrame sq = new GalleryGrid.SquareFrame(GalleryActivity.this);
                sq.addView(cover, new FrameLayout.LayoutParams(-1, -1));
                v.addView(sq);
                name = Ui.label(GalleryActivity.this, "", 14, Ui.text(GalleryActivity.this), true);
                name.setSingleLine(true);
                name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                name.setPadding(Ui.dp(GalleryActivity.this, 2), Ui.dp(GalleryActivity.this, 4), 0, 0);
                count = Ui.label(GalleryActivity.this, "", 12, Ui.sub(GalleryActivity.this), false);
                count.setPadding(Ui.dp(GalleryActivity.this, 2), 0, 0, 0);
                v.addView(name);
                v.addView(count);
                v.setOnClickListener(x -> startActivity(new Intent(GalleryActivity.this, AlbumActivity.class)
                        .putExtra("dir", album.dir.getPath())));
            }
        }

        @NonNull @Override public H onCreateViewHolder(@NonNull ViewGroup p, int t) {
            LinearLayout v = new LinearLayout(GalleryActivity.this);
            v.setOrientation(LinearLayout.VERTICAL);
            int pad = Ui.dp(GalleryActivity.this, 4);
            v.setPadding(pad, pad, pad, Ui.dp(GalleryActivity.this, 8));
            v.setLayoutParams(new RecyclerView.LayoutParams(-1, -2));
            return new H(v);
        }

        @Override public void onBindViewHolder(@NonNull H h, int pos) {
            MediaRepo.Album a = albums.get(pos);
            h.album = a;
            int span = albumLm.getSpanCount();
            h.name.setText(a.name);
            h.name.setTextSize(span >= 5 ? 11 : span == 4 ? 12.5f : 14);
            h.count.setTextSize(span >= 5 ? 10 : 11.5f);
            h.count.setText(a.items.size() + (a.sdCard ? "  ·  SD card" : ""));
            int px = Math.min(480, getResources().getDisplayMetrics().widthPixels / span);
            Thumbs.load(GalleryActivity.this, h.cover, a.cover(), Math.max(px, 160));
        }

        @Override public int getItemCount() { return albums.size(); }
    }
}
