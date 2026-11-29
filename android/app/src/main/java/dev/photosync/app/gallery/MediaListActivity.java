package dev.photosync.app.gallery;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.widget.FrameLayout;

import java.util.*;

/** A list of photos picked elsewhere (a place on the map, a cleaner category…), with selection. */
public class MediaListActivity extends GridScreen {
    private static Set<String> pending = new HashSet<>();
    private Set<String> paths;
    private GalleryGrid grid;

    public static void open(Context c, String title, Collection<String> paths) {
        pending = new HashSet<>(paths);
        c.startActivity(new Intent(c, MediaListActivity.class).putExtra("title", title));
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        paths = pending;
        grid = new GalleryGrid(this, true, this);
        content.addView(grid.container, new FrameLayout.LayoutParams(-1, -1));
        title.setOnClickListener(v -> finish());
        normalBar();
    }

    @Override protected GalleryGrid grid() { return grid; }

    @Override protected void show(List<MediaRepo.Media> fresh) {
        List<MediaRepo.Media> mine = new ArrayList<>();
        for (MediaRepo.Media m : fresh) if (paths.contains(m.file.getPath())) mine.add(m);
        grid.setItems(Library.sortedMedia(this, mine));
        normalBar();
    }

    @Override protected void normalBar() {
        if (grid == null || grid.selecting()) return;
        title.setText("‹  " + getIntent().getStringExtra("title"));
        title.setTextSize(22);
        actions.removeAllViews();
        actions.addView(Ui.action(this, String.valueOf(grid.items().size()), null));
        actions.addView(Ui.action(this, "Select", v -> grid.startSelection()));
    }
}
