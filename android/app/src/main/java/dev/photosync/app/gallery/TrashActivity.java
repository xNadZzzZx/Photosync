package dev.photosync.app.gallery;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.*;
import java.util.concurrent.Executors;

/** Recycle bin: restore or delete for good. Items are removed automatically after the time you choose (90 days unless changed). */
public class TrashActivity extends Activity {
    private final List<Actions.Trashed> items = new ArrayList<>();
    private final Set<Actions.Trashed> picked = new LinkedHashSet<>();
    private RecyclerView list;
    private TextView title, info;
    private LinearLayout actions;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        Ui.window(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.bg(this));
        root.setFitsSystemWindows(true);
        title = Ui.label(this, "‹  Recycle bin", 24, Ui.text(this), true);
        title.setOnClickListener(v -> finish());
        LinearLayout bar = Ui.topBar(this, title);
        actions = new LinearLayout(this);
        bar.addView(actions);
        root.addView(bar);
        info = Ui.label(this, "", 13, Ui.sub(this), false);
        info.setPadding(Ui.dp(this, 20), 0, Ui.dp(this, 20), Ui.dp(this, 8));
        root.addView(info);
        list = new RecyclerView(this);
        list.setLayoutManager(new GridLayoutManager(this, 4));
        list.setAdapter(new A());
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        load();
    }

    private void load() {
        Executors.newSingleThreadExecutor().execute(() -> {
            List<Actions.Trashed> t = Actions.trashed();
            main.post(() -> {
                items.clear();
                items.addAll(t);
                picked.retainAll(items);
                list.getAdapter().notifyDataSetChanged();
                bar();
            });
        });
    }

    private void bar() {
        actions.removeAllViews();
        info.setText(items.isEmpty() ? "The Recycle bin is empty."
                : "Kept " + Actions.keepText(this) + ", then deleted for good. Tap to pick, then restore or delete.");
        if (picked.isEmpty()) {
            actions.addView(Ui.action(this, "⏱ " + Actions.KEEP_NAMES[Math.max(0, keepIndex())].replace("Until I empty it", "Forever"), v -> {
                new AlertDialog.Builder(this).setTitle("Keep deleted items")
                        .setSingleChoiceItems(Actions.KEEP_NAMES, keepIndex(), (d, w) -> {
                            dev.photosync.app.Prefs.get(this).edit().putInt("trash_days", Actions.KEEP_DAYS[w]).apply();
                            d.dismiss();
                            Actions.purgeOld(this);
                            load();
                        }).show();
            }));
            if (!items.isEmpty()) actions.addView(Ui.action(this, "Empty", v -> confirmForever(new ArrayList<>(items))));
        } else {
            actions.addView(Ui.action(this, "Restore " + picked.size(), v -> {
                int n = Actions.restore(this, new ArrayList<>(picked));
                Toast.makeText(this, n + " restored", Toast.LENGTH_SHORT).show();
                picked.clear();
                load();
            }));
            actions.addView(Ui.action(this, "Delete", v -> confirmForever(new ArrayList<>(picked))));
        }
    }

    private int keepIndex() {
        int d = Actions.keepDays(this);
        for (int i = 0; i < Actions.KEEP_DAYS.length; i++) if (Actions.KEEP_DAYS[i] == d) return i;
        return 2;
    }

    private void confirmForever(List<Actions.Trashed> what) {
        new AlertDialog.Builder(this)
                .setMessage("Delete " + what.size() + " item" + (what.size() == 1 ? "" : "s")
                        + " for good? This can't be undone on this phone. (Copies in the NAS or Google Drive "
                        + "recycle bins are not affected.)")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", (d, w) -> { Actions.deleteForever(what); picked.clear(); load(); })
                .show();
    }

    private static boolean isVideo(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".mp4") || n.endsWith(".mov") || n.endsWith(".3gp") || n.endsWith(".mkv") || n.endsWith(".webm");
    }

    private class A extends RecyclerView.Adapter<A.H> {
        class H extends RecyclerView.ViewHolder {
            final ImageView img;
            final TextView mark, days;
            Actions.Trashed t;
            H(GalleryGrid.SquareFrame f) {
                super(f);
                int g = Ui.dp(TrashActivity.this, 1);
                f.setPadding(g, g, g, g);
                img = new ImageView(TrashActivity.this);
                img.setScaleType(ImageView.ScaleType.CENTER_CROP);
                img.setBackgroundColor(Ui.placeholder(TrashActivity.this));
                f.addView(img, new FrameLayout.LayoutParams(-1, -1));
                days = Ui.label(TrashActivity.this, "", 11, Color.WHITE, true);
                days.setShadowLayer(4, 0, 1, Color.BLACK);
                FrameLayout.LayoutParams dp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
                dp.setMargins(Ui.dp(TrashActivity.this, 6), 0, 0, Ui.dp(TrashActivity.this, 4));
                f.addView(days, dp);
                mark = Ui.label(TrashActivity.this, "✓", 13, Color.WHITE, true);
                mark.setGravity(Gravity.CENTER);
                mark.setBackground(Ui.pill(Ui.ACCENT, 999));
                int s = Ui.dp(TrashActivity.this, 22);
                FrameLayout.LayoutParams mp = new FrameLayout.LayoutParams(s, s, Gravity.TOP | Gravity.START);
                mp.setMargins(Ui.dp(TrashActivity.this, 6), Ui.dp(TrashActivity.this, 6), 0, 0);
                f.addView(mark, mp);
                f.setOnClickListener(v -> {
                    if (!picked.remove(t)) picked.add(t);
                    notifyItemChanged(getBindingAdapterPosition());
                    bar();
                });
            }
        }

        @NonNull @Override public H onCreateViewHolder(@NonNull ViewGroup p, int type) {
            GalleryGrid.SquareFrame f = new GalleryGrid.SquareFrame(TrashActivity.this);
            f.setLayoutParams(new RecyclerView.LayoutParams(-1, -2));
            return new H(f);
        }

        @Override public void onBindViewHolder(@NonNull H h, int pos) {
            Actions.Trashed t = items.get(pos);
            h.t = t;
            Thumbs.loadFile(h.img, t.file, isVideo(t.file.getName()), 320);
            long left = 30 - (System.currentTimeMillis() - t.deletedDay) / (24L * 3600 * 1000);
            h.days.setText(Math.max(left, 0) + " days");
            boolean on = picked.contains(t);
            h.mark.setVisibility(on ? android.view.View.VISIBLE : android.view.View.GONE);
            h.img.setAlpha(on ? 0.7f : 1f);
        }

        @Override public int getItemCount() { return items.size(); }
    }
}
