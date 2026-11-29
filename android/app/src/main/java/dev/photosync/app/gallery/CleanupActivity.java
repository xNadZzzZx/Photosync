package dev.photosync.app.gallery;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.*;

/** Overview of what could be cleaned up. Nothing is deleted without you choosing. */
public class CleanupActivity extends Activity {
    static Cleanup.Result last;
    private LinearLayout list;
    private TextView status;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        Ui.window(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.bg(this));
        root.setFitsSystemWindows(true);
        TextView title = Ui.label(this, "‹  Clean up", 24, Ui.text(this), true);
        title.setOnClickListener(v -> finish());
        LinearLayout bar = Ui.topBar(this, title);
        bar.addView(Ui.action(this, "⟳", v -> scan()));
        root.addView(bar);
        status = Ui.label(this, "", 13, Ui.sub(this), false);
        status.setPadding(Ui.dp(this, 20), 0, Ui.dp(this, 20), Ui.dp(this, 8));
        root.addView(status);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 24));
        ScrollView sv = new ScrollView(this);
        sv.addView(list);
        root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
    }

    @Override protected void onResume() {
        super.onResume();
        scan();
    }

    private void scan() {
        status.setText("Looking through your photos…");
        new Thread(() -> {
            List<MediaRepo.Media> all = Library.visible(this, MediaRepo.load(this));
            Cleanup.Result r = Cleanup.run(this, all, (d, t) -> main.post(() -> status.setText("Measuring photos… " + d + " / " + t)));
            main.post(() -> { last = r; show(r); });
        }).start();
    }

    private void show(Cleanup.Result r) {
        status.setText("Tap a card to review. Nothing is deleted until you choose; deleted items go to the Recycle bin.");
        list.removeAllViews();
        int dupItems = 0, lookItems = 0;
        for (List<MediaRepo.Media> g : r.duplicates) dupItems += g.size() - 1;
        for (List<MediaRepo.Media> g : r.lookalikes) lookItems += g.size() - 1;
        card("Exact copies", dupItems + " extra copies in " + r.duplicates.size() + " groups · " + size(r.duplicateBytes),
                dupItems > 0, v -> GroupsActivity.open(this, "Exact copies", r.duplicates, true));
        card("Look-alikes", lookItems + " similar shots in " + r.lookalikes.size() + " groups · " + size(r.lookalikeBytes),
                lookItems > 0, v -> GroupsActivity.open(this, "Look-alikes", r.lookalikes, false));
        card("Blurry", r.blurry.size() + " photos", !r.blurry.isEmpty(), v -> openList("Blurry", r.blurry));
        card("Very dark", r.dark.size() + " photos", !r.dark.isEmpty(), v -> openList("Very dark", r.dark));
        card("Big videos", r.bigVideos.size() + " videos over 100 MB · " + size(r.bigVideoBytes), !r.bigVideos.isEmpty(),
                v -> openList("Big videos", r.bigVideos));
        card("Screenshots", r.screenshots.size() + " screenshots", !r.screenshots.isEmpty(), v -> openList("Screenshots", r.screenshots));
    }

    private String size(long bytes) { return Formatter.formatShortFileSize(this, bytes); }

    private void openList(String title, List<MediaRepo.Media> items) {
        List<String> paths = new ArrayList<>();
        for (MediaRepo.Media m : items) paths.add(m.file.getPath());
        MediaListActivity.open(this, title, paths);
    }

    private void card(String title, String sub, boolean enabled, View.OnClickListener l) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(enabled ? Ui.pressable(this, Ui.bar(this), Ui.dp(this, 16)) : Ui.pill(Ui.bar(this), Ui.dp(this, 16)));
        c.setPadding(Ui.dp(this, 18), Ui.dp(this, 14), Ui.dp(this, 18), Ui.dp(this, 14));
        c.addView(Ui.label(this, title, 17, enabled ? Ui.text(this) : Ui.sub(this), true));
        c.addView(Ui.label(this, sub, 13, Ui.sub(this), false));
        if (enabled) c.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
        c.setGravity(Gravity.CENTER_VERTICAL);
        list.addView(c, lp);
    }
}
