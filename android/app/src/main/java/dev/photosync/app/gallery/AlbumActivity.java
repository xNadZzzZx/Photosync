package dev.photosync.app.gallery;

import android.os.Bundle;
import android.widget.FrameLayout;

import java.io.File;
import java.util.List;

/** One album (folder): its photos and videos, newest first. */
public class AlbumActivity extends GridScreen {
    private GalleryGrid grid;
    private File dir;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        dir = new File(getIntent().getStringExtra("dir"));
        grid = new GalleryGrid(this, false, this);
        content.addView(grid.container, new FrameLayout.LayoutParams(-1, -1));
        normalBar();
    }

    @Override protected GalleryGrid grid() { return grid; }

    @Override protected void show(List<MediaRepo.Media> fresh) {
        List<MediaRepo.Media> mine = MediaRepo.inDir(fresh, dir);
        grid.setItems(mine);
        if (mine.isEmpty() && !grid.selecting()) finish();     // album emptied (moved or deleted)
        else normalBar();
    }

    @Override protected void normalBar() {
        if (grid == null || grid.selecting()) return;
        title.setText(dir.getName());
        title.setTextSize(24);
        actions.removeAllViews();
        actions.addView(Ui.action(this, grid.items().size() + "", null));
        actions.addView(Ui.action(this, "Select", v -> grid.startSelection()));
        actions.addView(Ui.action(this, "Size", v -> new android.app.AlertDialog.Builder(this)
                .setTitle("Picture size (or pinch the grid)")
                .setSingleChoiceItems(GalleryGrid.SIZE_NAMES, grid.size(), (d, w) -> { grid.setSize(w); d.dismiss(); })
                .show()));
        title.setOnClickListener(v -> finish());
        title.setCompoundDrawablePadding(Ui.dp(this, 8));
        title.setText("‹  " + dir.getName());
    }
}
