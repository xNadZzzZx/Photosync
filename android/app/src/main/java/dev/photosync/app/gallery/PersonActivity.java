package dev.photosync.app.gallery;

import android.os.Bundle;
import android.widget.FrameLayout;

import java.util.*;

import dev.photosync.app.analysis.AnalysisDb;

/** All photos of one person. */
public class PersonActivity extends GridScreen {
    private GalleryGrid grid;
    private long personId;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        personId = getIntent().getLongExtra("person", -1);
        grid = new GalleryGrid(this, true, this);
        content.addView(grid.container, new FrameLayout.LayoutParams(-1, -1));
        title.setOnClickListener(v -> finish());
        normalBar();
    }

    private AnalysisDb.Person person() {
        for (AnalysisDb.Person p : AnalysisDb.get(this).persons()) if (p.id == personId) return p;
        return null;
    }

    @Override protected GalleryGrid grid() { return grid; }

    @Override protected void show(List<MediaRepo.Media> fresh) {
        Set<String> paths = AnalysisDb.get(this).pathsOf(personId);
        List<MediaRepo.Media> mine = new ArrayList<>();
        for (MediaRepo.Media m : fresh) if (paths.contains(m.file.getPath())) mine.add(m);
        grid.setItems(Library.sortedMedia(this, mine));
        normalBar();
    }

    @Override protected void normalBar() {
        if (grid == null || grid.selecting()) return;
        AnalysisDb.Person p = person();
        if (p == null) { finish(); return; }
        title.setText("‹  " + p.label());
        title.setTextSize(24);
        actions.removeAllViews();
        actions.addView(Ui.action(this, p.name == null || p.name.isEmpty() ? "Add name" : "Name", v -> People.name(this, p, this::normalBar)));
        actions.addView(Ui.action(this, "⋮", v -> People.menu(this, p, () -> { normalBar(); reload(); })));
    }
}
