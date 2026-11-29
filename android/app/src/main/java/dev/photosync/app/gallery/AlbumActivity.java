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
        grid = new GalleryGrid(this, true, this);
        content.addView(grid.container, new FrameLayout.LayoutParams(-1, -1));
        normalBar();
    }

    @Override protected GalleryGrid grid() { return grid; }

    @Override protected void show(List<MediaRepo.Media> fresh) {
        List<MediaRepo.Media> mine = MediaRepo.inDir(fresh, dir);
        grid.setItems(Library.sortedMedia(this, mine));
        if (mine.isEmpty() && !grid.selecting()) finish();     // album emptied (moved or deleted)
        else normalBar();
    }

    @Override protected void normalBar() {
        if (grid == null || grid.selecting()) return;
        title.setText(dir.getName());
        title.setTextSize(24);
        actions.removeAllViews();
        android.widget.LinearLayout.LayoutParams slp = new android.widget.LinearLayout.LayoutParams(-2, Ui.dp(this, 36));
        slp.setMargins(0, 0, Ui.dp(this, 6), 0);
        if (getResources().getConfiguration().screenWidthDp >= 600)
            actions.addView(Ui.sizeSlider(this, grid.size(), GalleryGrid.SIZES.length, grid::setSize), slp);
        actions.addView(Ui.action(this, grid.items().size() + "", null));
        actions.addView(Ui.action(this, "Select", v -> grid.startSelection()));
        android.widget.TextView more = Ui.action(this, "⋮", null);
        more.setOnClickListener(v -> {
            android.widget.PopupMenu pm = new android.widget.PopupMenu(this, more);
            pm.getMenu().add(0, 1, 0, "Sort pictures…");
            pm.getMenu().add(0, 2, 1, "Group by…");
            pm.getMenu().add(0, 3, 2, "View size…");
            pm.getMenu().add(0, 4, 3, "Colour and icon…");
            pm.setOnMenuItemClickListener(it -> {
                if (it.getItemId() == 4) {
                    MediaRepo.Album al = new MediaRepo.Album(dir, false);
                    al.items.addAll(grid.items());
                    AlbumStyle.edit(this, al, () -> show(all));
                    return true;
                }
                String[] opts = it.getItemId() == 1 ? Library.PHOTO_SORTS : it.getItemId() == 2 ? Library.GROUPS : GalleryGrid.SIZE_NAMES;
                int cur = it.getItemId() == 1 ? Library.photoSort(this) : it.getItemId() == 2 ? Library.group(this) : grid.size();
                new android.app.AlertDialog.Builder(this).setTitle(it.getTitle())
                        .setSingleChoiceItems(opts, cur, (d, w) -> {
                            if (it.getItemId() == 1) Library.setPhotoSort(this, w);
                            else if (it.getItemId() == 2) Library.setGroup(this, w);
                            else grid.setSize(w);
                            d.dismiss();
                            show(all);
                        }).show();
                return true;
            });
            pm.show();
        });
        actions.addView(more);
        title.setOnClickListener(v -> finish());
        title.setCompoundDrawablePadding(Ui.dp(this, 8));
        title.setText("‹  " + dir.getName());
    }
}
