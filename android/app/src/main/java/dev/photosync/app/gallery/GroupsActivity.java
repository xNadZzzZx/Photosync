package dev.photosync.app.gallery;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.Gravity;
import android.widget.*;

import java.util.*;

/**
 * Review groups of copies / look-alikes. In each group the best one is kept (no tick);
 * the others are ticked. Tap to change, then move the ticked ones to the Recycle bin.
 */
public class GroupsActivity extends Activity {
    private static List<List<MediaRepo.Media>> pending = new ArrayList<>();
    private List<List<MediaRepo.Media>> groups;
    private final Set<MediaRepo.Media> ticked = new HashSet<>();
    private TextView go;

    public static void open(Context c, String title, List<List<MediaRepo.Media>> groups, boolean exact) {
        pending = groups;
        c.startActivity(new Intent(c, GroupsActivity.class).putExtra("title", title).putExtra("exact", exact));
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        Ui.window(this);
        groups = pending;
        for (List<MediaRepo.Media> g : groups) for (int i = 1; i < g.size(); i++) ticked.add(g.get(i));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.bg(this));
        root.setFitsSystemWindows(true);
        TextView title = Ui.label(this, "‹  " + getIntent().getStringExtra("title"), 22, Ui.text(this), true);
        title.setOnClickListener(v -> finish());
        root.addView(Ui.topBar(this, title));
        TextView hint = Ui.label(this, getIntent().getBooleanExtra("exact", false)
                ? "These files are identical. The first in each row is kept; ticked ones can go."
                : "Similar shots taken close together. The sharpest is kept; ticked ones can go. Tap to change.", 13, Ui.sub(this), false);
        hint.setPadding(Ui.dp(this, 20), 0, Ui.dp(this, 20), Ui.dp(this, 8));
        root.addView(hint);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int tile = Ui.dp(this, 110);
        for (List<MediaRepo.Media> g : groups) {
            LinearLayout row = new LinearLayout(this);
            row.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
            for (MediaRepo.Media m : g) {
                FrameLayout cell = new FrameLayout(this);
                ImageView img = new ImageView(this);
                img.setScaleType(ImageView.ScaleType.CENTER_CROP);
                img.setBackgroundColor(Ui.placeholder(this));
                Ui.round(img, 8);
                cell.addView(img, new FrameLayout.LayoutParams(tile, tile));
                TextView mark = Ui.label(this, "✓", 13, Ui.WHITE, true);
                mark.setGravity(Gravity.CENTER);
                int s = Ui.dp(this, 24);
                FrameLayout.LayoutParams mp = new FrameLayout.LayoutParams(s, s, Gravity.TOP | Gravity.END);
                mp.setMargins(0, Ui.dp(this, 4), Ui.dp(this, 4), 0);
                cell.addView(mark, mp);
                TextView info = Ui.label(this, Formatter.formatShortFileSize(this, m.file.length()), 10, Ui.WHITE, true);
                info.setShadowLayer(4, 0, 1, 0xFF000000);
                FrameLayout.LayoutParams ip = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
                ip.setMargins(Ui.dp(this, 6), 0, 0, Ui.dp(this, 4));
                cell.addView(info, ip);
                Runnable paint = () -> {
                    boolean on = ticked.contains(m);
                    mark.setBackground(on ? Ui.pill(0xFFE5484D, 999) : Ui.pill(0x66000000, 999));
                    mark.setText(on ? "✕" : "✓");
                    img.setAlpha(on ? 0.6f : 1f);
                };
                paint.run();
                cell.setOnClickListener(v -> { if (!ticked.remove(m)) ticked.add(m); paint.run(); count(); });
                cell.setOnLongClickListener(v -> {
                    MediaRepo.viewing = new ArrayList<>(g);
                    startActivity(new Intent(this, ViewerActivity.class).putExtra("index", g.indexOf(m)));
                    return true;
                });
                Thumbs.load(this, img, m, 300);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(tile, tile);
                lp.setMargins(0, 0, Ui.dp(this, 6), 0);
                row.addView(cell, lp);
            }
            HorizontalScrollView hs = new HorizontalScrollView(this);
            hs.addView(row);
            col.addView(hs);
        }
        ScrollView sv = new ScrollView(this);
        sv.addView(col);
        root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));
        go = Ui.action(this, "", v -> {
            if (ticked.isEmpty()) return;
            Actions.confirmDelete(this, new ArrayList<>(ticked), this::finish);
        });
        go.setTextColor(0xFFE5484D);
        go.setBackgroundColor(Ui.bar(this));
        root.addView(go, new LinearLayout.LayoutParams(-1, -2));
        setContentView(root);
        count();
    }

    private void count() {
        long bytes = 0;
        for (MediaRepo.Media m : ticked) bytes += m.file.length();
        go.setText("Move " + ticked.size() + " to the Recycle bin  (" + Formatter.formatShortFileSize(this, bytes) + ")");
    }
}
