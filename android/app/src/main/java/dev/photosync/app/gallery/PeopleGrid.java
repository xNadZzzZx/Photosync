package dev.photosync.app.gallery;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

import dev.photosync.app.analysis.AnalysisDb;
import dev.photosync.app.analysis.Analyzer;

/** Round face tiles with the person's name and number of photos. */
public class PeopleGrid {
    public interface Listener {
        void openPerson(AnalysisDb.Person p);
        void personMenu(AnalysisDb.Person p);
    }

    private final Context c;
    private final Listener listener;
    private final List<AnalysisDb.Person> people = new ArrayList<>();
    private final RecyclerView view;
    private final GridLayoutManager lm;
    private final A adapter = new A();
    public final FastScroller container;

    public PeopleGrid(Context c, Listener l) {
        this.c = c; this.listener = l;
        view = new RecyclerView(c);
        lm = new GridLayoutManager(c, 3);
        view.setLayoutManager(lm);
        view.setAdapter(adapter);
        view.setPadding(Ui.dp(c, 8), Ui.dp(c, 4), Ui.dp(c, 8), Ui.dp(c, 32));
        view.setClipToPadding(false);
        view.addOnLayoutChangeListener((v, l1, t, r, b, ol, ot, or, ob) -> {
            if (r - l1 != or - ol) {
                int span = Math.max(3, Math.round((r - l1) / (float) Ui.dp(c, 120)));
                if (span != lm.getSpanCount()) { lm.setSpanCount(span); adapter.notifyDataSetChanged(); }
            }
        });
        container = new FastScroller(c, view, pos -> pos < people.size() ? people.get(pos).label() : null);
    }

    public void setPeople(List<AnalysisDb.Person> list) {
        people.clear();
        people.addAll(list);
        adapter.notifyDataSetChanged();
    }

    private class A extends RecyclerView.Adapter<A.H> {
        class H extends RecyclerView.ViewHolder {
            final ImageView face;
            final TextView name, count;
            AnalysisDb.Person p;
            H(LinearLayout v) {
                super(v);
                face = new ImageView(c);
                face.setScaleType(ImageView.ScaleType.CENTER_CROP);
                face.setBackgroundColor(Ui.placeholder(c));
                Ui.round(face, 999);
                GalleryGrid.SquareFrame sq = new GalleryGrid.SquareFrame(c);
                int m = Ui.dp(c, 8);
                FrameLayout.LayoutParams fp = new FrameLayout.LayoutParams(-1, -1);
                fp.setMargins(m, m, m, m);
                sq.addView(face, fp);
                v.addView(sq);
                name = Ui.label(c, "", 13, Ui.text(c), true);
                name.setGravity(Gravity.CENTER);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.END);
                count = Ui.label(c, "", 11, Ui.sub(c), false);
                count.setGravity(Gravity.CENTER);
                v.addView(name, new LinearLayout.LayoutParams(-1, -2));
                v.addView(count, new LinearLayout.LayoutParams(-1, -2));
                v.setOnClickListener(x -> listener.openPerson(p));
                v.setOnLongClickListener(x -> { listener.personMenu(p); return true; });
            }
        }

        @NonNull @Override public H onCreateViewHolder(@NonNull ViewGroup parent, int t) {
            LinearLayout v = new LinearLayout(c);
            v.setOrientation(LinearLayout.VERTICAL);
            v.setPadding(0, 0, 0, Ui.dp(c, 10));
            v.setLayoutParams(new RecyclerView.LayoutParams(-1, -2));
            return new H(v);
        }

        @Override public void onBindViewHolder(@NonNull H h, int pos) {
            AnalysisDb.Person p = people.get(pos);
            h.p = p;
            h.name.setText(p.label());
            h.name.setTextColor(p.name == null || p.name.isEmpty() ? Ui.ACCENT : Ui.text(c));
            h.count.setText(p.n + (p.n == 1 ? " photo" : " photos"));
            Thumbs.loadFile(h.face, Analyzer.faceThumb(c, p.cover), false, 200);
        }

        @Override public int getItemCount() { return people.size(); }
    }
}
