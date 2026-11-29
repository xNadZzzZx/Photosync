package dev.photosync.app.gallery;

import android.content.Context;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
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

/** Grid of album tiles (cover, name, count) with size levels, pinch to resize and a scroll bar. */
public class AlbumGrid {
    public interface Listener {
        void openAlbum(MediaRepo.Album a);
        void albumMenu(MediaRepo.Album a);
    }

    public static final int[] SIZES = {260, 200, 160, 130, 105, 85};
    public static final String[] SIZE_NAMES = GalleryGrid.SIZE_NAMES;
    private final Context c;
    private final Listener listener;
    private final List<MediaRepo.Album> albums = new ArrayList<>();
    private final RecyclerView view;
    private final GridLayoutManager lm;
    private final A adapter = new A();
    public final FastScroller container;
    private int sizeIdx;

    public AlbumGrid(Context c, Listener l) {
        this.c = c; this.listener = l;
        sizeIdx = Math.max(0, Math.min(SIZES.length - 1, dev.photosync.app.Prefs.get(c).getInt("size_albums", 3)));
        view = new RecyclerView(c);
        lm = new GridLayoutManager(c, 3);
        view.setLayoutManager(lm);
        view.setAdapter(adapter);
        view.setPadding(Ui.dp(c, 8), 0, Ui.dp(c, 8), Ui.dp(c, 32));
        view.setClipToPadding(false);
        view.addOnLayoutChangeListener((v, l1, t, r, b, ol, ot, or, ob) -> { if (r - l1 != or - ol) fit(); });
        ScaleGestureDetector pinch = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            float acc = 1;
            @Override public boolean onScaleBegin(@NonNull ScaleGestureDetector d) { acc = 1; return true; }
            @Override public boolean onScale(@NonNull ScaleGestureDetector d) {
                acc *= d.getScaleFactor();
                if (acc > 1.3f && sizeIdx > 0) { setSize(sizeIdx - 1); acc = 1; }
                else if (acc < 0.77f && sizeIdx < SIZES.length - 1) { setSize(sizeIdx + 1); acc = 1; }
                return true;
            }
        });
        view.addOnItemTouchListener(new RecyclerView.SimpleOnItemTouchListener() {
            @Override public boolean onInterceptTouchEvent(@NonNull RecyclerView rv, @NonNull MotionEvent e) {
                pinch.onTouchEvent(e);
                return e.getPointerCount() > 1;
            }
            @Override public void onTouchEvent(@NonNull RecyclerView rv, @NonNull MotionEvent e) { pinch.onTouchEvent(e); }
        });
        container = new FastScroller(c, view, pos -> pos < albums.size() ? albums.get(pos).name : null);
    }

    public void setAlbums(List<MediaRepo.Album> list) {
        albums.clear();
        albums.addAll(list);
        adapter.notifyDataSetChanged();
    }

    public int size() { return sizeIdx; }

    public void setSize(int idx) {
        sizeIdx = Math.max(0, Math.min(SIZES.length - 1, idx));
        dev.photosync.app.Prefs.get(c).edit().putInt("size_albums", sizeIdx).apply();
        fit();
        adapter.notifyDataSetChanged();
    }

    private void fit() {
        int w = view.getWidth() > 0 ? view.getWidth() : c.getResources().getDisplayMetrics().widthPixels;
        int span = Math.max(2, Math.round(w / (float) Ui.dp(c, SIZES[sizeIdx])));
        if (span != lm.getSpanCount()) { lm.setSpanCount(span); adapter.notifyDataSetChanged(); }
    }

    private class A extends RecyclerView.Adapter<A.H> {
        class H extends RecyclerView.ViewHolder {
            final ImageView cover;
            final TextView name, count;
            final GalleryGrid.SquareFrame sq;
            MediaRepo.Album album;
            H(LinearLayout v) {
                super(v);
                cover = new ImageView(c);
                cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
                cover.setBackgroundColor(Ui.placeholder(c));
                Ui.round(cover, 10);
                sq = new GalleryGrid.SquareFrame(c);
                sq.addView(cover, new FrameLayout.LayoutParams(-1, -1));
                v.addView(sq);
                name = Ui.label(c, "", 13, Ui.text(c), true);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.END);
                name.setPadding(Ui.dp(c, 2), Ui.dp(c, 4), 0, 0);
                count = Ui.label(c, "", 11, Ui.sub(c), false);
                count.setSingleLine(true);
                count.setPadding(Ui.dp(c, 2), 0, 0, 0);
                v.addView(name);
                v.addView(count);
                v.setOnClickListener(x -> listener.openAlbum(album));
                v.setOnLongClickListener(x -> { listener.albumMenu(album); return true; });
            }
        }

        @NonNull @Override public H onCreateViewHolder(@NonNull ViewGroup p, int t) {
            LinearLayout v = new LinearLayout(c);
            v.setOrientation(LinearLayout.VERTICAL);
            int pad = Ui.dp(c, 4);
            v.setPadding(pad, pad, pad, Ui.dp(c, 8));
            v.setLayoutParams(new RecyclerView.LayoutParams(-1, -2));
            return new H(v);
        }

        @Override public void onBindViewHolder(@NonNull H h, int pos) {
            MediaRepo.Album a = albums.get(pos);
            h.album = a;
            boolean small = sizeIdx >= 4;
            AlbumStyle st = AlbumStyle.of(c, a.dir);
            h.name.setText(st != null && !st.emoji.isEmpty() ? st.emoji + "  " + a.name : a.name);
            h.name.setTextColor(st != null && st.color != 0 ? st.color : Ui.text(c));
            int ring = st != null && st.color != 0 ? Ui.dp(c, 3) : 0;            // coloured frame round the cover
            h.sq.setPadding(ring, ring, ring, ring);
            h.sq.setBackground(ring > 0 ? Ui.pill(st.color, Ui.dp(c, 13)) : null);
            h.name.setTextSize(small ? 11 : 13);
            h.count.setTextSize(small ? 10 : 11);
            h.count.setText(a.items.size() + (a.sdCard ? "  ·  SD card" : ""));
            int px = Math.max(160, Math.min(480, Math.max(view.getWidth(), 1) / lm.getSpanCount()));
            if (st != null && !st.cover.isEmpty() && new java.io.File(st.cover).exists())
                Thumbs.loadFile(h.cover, new java.io.File(st.cover), false, px);     // your chosen picture
            else if (a.cover() != null) Thumbs.load(c, h.cover, a.cover(), px);
        }

        @Override public int getItemCount() { return albums.size(); }
    }
}
