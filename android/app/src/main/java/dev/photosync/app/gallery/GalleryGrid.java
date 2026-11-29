package dev.photosync.app.gallery;

import android.content.Context;
import android.graphics.Color;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.text.SimpleDateFormat;
import java.util.*;

/**
 * Grid of photos/videos with optional day headers, square previews, video length badges,
 * long-press multi-select and pinch to change the number of columns.
 */
public class GalleryGrid {
    public interface Listener {
        void open(List<MediaRepo.Media> list, int index);
        void selectionChanged(int count);
    }

    /** Tile widths (dp) from biggest to smallest; the number of columns follows the screen width. */
    public static final int[] SIZES = {220, 160, 120, 96, 76, 60};
    public static final String[] SIZE_NAMES = {"Largest", "Large", "Medium", "Small", "Smaller", "Smallest"};
    private final Context c;
    public final RecyclerView view;
    /** The grid with its scroll bar - add this to the screen. */
    public final FastScroller container;
    private final GridLayoutManager lm;
    private final Adapter adapter = new Adapter();
    private final Listener listener;
    private final boolean headers;
    private final List<Object> rows = new ArrayList<>();        // String header or Media
    private final List<MediaRepo.Media> items = new ArrayList<>();
    private final Set<Long> selected = new LinkedHashSet<>();
    private boolean selecting;
    private int sizeIdx;
    private final String key;

    public GalleryGrid(Context c, boolean dayHeaders, Listener l) {
        this.c = c; this.headers = dayHeaders; this.listener = l;
        key = "size_photos";
        sizeIdx = Math.max(0, Math.min(SIZES.length - 1, dev.photosync.app.Prefs.get(c).getInt(key, 3)));
        view = new RecyclerView(c);
        lm = new GridLayoutManager(c, 4);
        lm.setSpanSizeLookup(new GridLayoutManager.SpanSizeLookup() {
            @Override public int getSpanSize(int pos) { return rows.get(pos) instanceof String ? lm.getSpanCount() : 1; }
        });
        view.setLayoutManager(lm);
        view.setAdapter(adapter);
        view.addOnLayoutChangeListener((v, l1, t, r, b, ol, ot, or, ob) -> { if (r - l1 != or - ol) fitColumns(); });
        container = new FastScroller(c, view, pos -> {
            for (int i = Math.min(pos, rows.size() - 1); i >= 0; i--)
                if (rows.get(i) instanceof String) return (String) rows.get(i);
            Object r = pos < rows.size() ? rows.get(pos) : null;
            if (!(r instanceof MediaRepo.Media)) return null;
            MediaRepo.Media m = (MediaRepo.Media) r;
            int ps = Library.photoSort(c);
            return ps == 4 ? m.name.substring(0, 1).toUpperCase(Locale.ROOT)
                    : ps == 5 ? android.text.format.Formatter.formatShortFileSize(c, m.size)
                    : monthLabel(Library.dateOf(c, m));
        });
        view.setClipToPadding(false);
        view.setPadding(0, 0, 0, Ui.dp(c, 80));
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
                if (dragStart >= 0) {                       // hold-and-slide selection in progress
                    int a = e.getActionMasked();
                    if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) { stopDrag(); return false; }
                    if (a == MotionEvent.ACTION_MOVE) { dragTo(e.getX(), e.getY()); return true; }
                    return false;
                }
                pinch.onTouchEvent(e);
                return e.getPointerCount() > 1;
            }
            @Override public void onTouchEvent(@NonNull RecyclerView rv, @NonNull MotionEvent e) {
                if (dragStart >= 0) {
                    int a = e.getActionMasked();
                    if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) stopDrag();
                    else dragTo(e.getX(), e.getY());
                    return;
                }
                pinch.onTouchEvent(e);
            }
        });
    }

    public int size() { return sizeIdx; }

    public void setSize(int idx) {
        sizeIdx = Math.max(0, Math.min(SIZES.length - 1, idx));
        dev.photosync.app.Prefs.get(c).edit().putInt(key, sizeIdx).apply();
        fitColumns();
    }

    private void fitColumns() {
        int w = view.getWidth() > 0 ? view.getWidth() : c.getResources().getDisplayMetrics().widthPixels;
        int span = Math.max(2, Math.round(w / (float) Ui.dp(c, SIZES[sizeIdx])));
        if (span != lm.getSpanCount()) { lm.setSpanCount(span); adapter.notifyDataSetChanged(); }
    }

    private static String yearLabel(long ms) {
        return new SimpleDateFormat("yyyy", Locale.getDefault()).format(new Date(ms));
    }

    private static String monthLabel(long ms) {
        return new SimpleDateFormat("MMMM yyyy", Locale.getDefault()).format(new Date(ms));
    }

    public void setItems(List<MediaRepo.Media> list) {
        items.clear();
        items.addAll(list);
        rows.clear();
        String last = null;
        boolean grouped = headers && Library.grouped(c);
        int group = Library.group(c);
        for (MediaRepo.Media m : list) {
            if (grouped) {
                long d = Library.dateOf(c, m);
                String h = group == 1 ? monthLabel(d) : group == 2 ? yearLabel(d) : dayLabel(d);
                if (!h.equals(last)) { rows.add(h); last = h; }
            }
            rows.add(m);
        }
        Set<Long> ids = new HashSet<>();
        for (MediaRepo.Media m : list) ids.add(m.id);
        selected.retainAll(ids);
        adapter.notifyDataSetChanged();
        if (selecting) listener.selectionChanged(selected.size());
    }

    public List<MediaRepo.Media> items() { return items; }

    private String dayLabel(long ms) {
        Calendar now = Calendar.getInstance(), d = Calendar.getInstance();
        d.setTimeInMillis(ms);
        if (sameDay(now, d)) return "Today";
        now.add(Calendar.DAY_OF_YEAR, -1);
        if (sameDay(now, d)) return "Yesterday";
        boolean thisYear = d.get(Calendar.YEAR) == Calendar.getInstance().get(Calendar.YEAR);
        return new SimpleDateFormat(thisYear ? "EEE, d MMM" : "EEE, d MMM yyyy", Locale.getDefault()).format(new Date(ms));
    }

    private static boolean sameDay(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }

    // ------------------------------------------------------------------ selection
    public boolean selecting() { return selecting; }

    public List<MediaRepo.Media> selection() {
        List<MediaRepo.Media> out = new ArrayList<>();
        for (MediaRepo.Media m : items) if (selected.contains(m.id)) out.add(m);
        return out;
    }

    public void startSelection() {
        selecting = true;
        selected.clear();
        adapter.notifyDataSetChanged();
        listener.selectionChanged(0);
    }

    public void endSelection() {
        selecting = false;
        selected.clear();
        adapter.notifyDataSetChanged();
        listener.selectionChanged(-1);
    }

    public void selectAll() {
        boolean all = selected.size() == items.size();
        selected.clear();
        if (!all) for (MediaRepo.Media m : items) selected.add(m.id);
        adapter.notifyDataSetChanged();
        listener.selectionChanged(selected.size());
    }

    // ------------------------------------------------------------------ hold and slide to select
    private int dragStart = -1, dragLast = -1;
    private boolean dragAdd;
    private final Set<Long> dragBefore = new HashSet<>();
    private float dragX, dragY;
    private int autoScroll;                    // px per frame while the finger is near the top / bottom edge
    private final Runnable scroller = new Runnable() {
        @Override public void run() {
            if (dragStart < 0 || autoScroll == 0) return;
            view.scrollBy(0, autoScroll);
            pick(dragX, dragY);
            view.postOnAnimation(this);
        }
    };

    private void startDrag(int pos, boolean add, Set<Long> before) {
        dragStart = dragLast = pos;
        dragAdd = add;
        dragBefore.clear();
        dragBefore.addAll(before);
        if (view.getParent() != null) view.getParent().requestDisallowInterceptTouchEvent(true);
    }

    private void dragTo(float x, float y) {
        dragX = x; dragY = y;
        float edge = Ui.dp(c, 64);
        int was = autoScroll;
        autoScroll = y < edge ? -(int) Math.max(4, (edge - y) / 3) : y > view.getHeight() - edge
                ? (int) Math.max(4, (y - (view.getHeight() - edge)) / 3) : 0;
        if (autoScroll != 0 && was == 0) view.postOnAnimation(scroller);
        pick(x, y);
    }

    private void pick(float x, float y) {
        View child = view.findChildViewUnder(x, Math.max(0, Math.min(view.getHeight() - 1, y)));
        if (child == null) return;
        int pos = view.getChildAdapterPosition(child);
        if (pos == RecyclerView.NO_POSITION || pos == dragLast) return;
        dragLast = pos;
        selected.clear();
        selected.addAll(dragBefore);
        for (int i = Math.min(dragStart, pos); i <= Math.max(dragStart, pos) && i < rows.size(); i++) {
            Object r = rows.get(i);
            if (r instanceof MediaRepo.Media) {
                long id = ((MediaRepo.Media) r).id;
                if (dragAdd) selected.add(id); else selected.remove(id);
            }
        }
        adapter.notifyDataSetChanged();
        listener.selectionChanged(selected.size());
    }

    private void stopDrag() {
        dragStart = dragLast = -1;
        autoScroll = 0;
        view.removeCallbacks(scroller);
    }

    private void toggle(MediaRepo.Media m) {
        if (!selected.remove(m.id)) selected.add(m.id);
        adapter.notifyDataSetChanged();
        listener.selectionChanged(selected.size());
    }

    // ------------------------------------------------------------------ adapter
    private class Adapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        @Override public int getItemViewType(int pos) { return rows.get(pos) instanceof String ? 0 : 1; }

        @Override public int getItemCount() { return rows.size(); }

        @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
            if (type == 0) {
                TextView t = Ui.label(c, "", 15, Ui.text(c), true);
                t.setPadding(Ui.dp(c, 16), Ui.dp(c, 18), Ui.dp(c, 16), Ui.dp(c, 8));
                t.setLayoutParams(new RecyclerView.LayoutParams(-1, -2));
                return new RecyclerView.ViewHolder(t) {};
            }
            SquareFrame f = new SquareFrame(c);
            f.setLayoutParams(new RecyclerView.LayoutParams(-1, -2));
            return new Cell(f);
        }

        @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder h, int pos) {
            Object row = rows.get(pos);
            if (row instanceof String) { ((TextView) h.itemView).setText((String) row); return; }
            ((Cell) h).bind((MediaRepo.Media) row);
        }
    }

    private class Cell extends RecyclerView.ViewHolder {
        final ImageView img;
        final TextView badge, check, album, synced;
        final FrameLayout albumBox;
        final ImageView albumImg;
        MediaRepo.Media m;

        Cell(SquareFrame f) {
            super(f);
            int gap = Ui.dp(c, 1);
            f.setPadding(gap, gap, gap, gap);
            img = new ImageView(c);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setBackgroundColor(Ui.placeholder(c));
            f.addView(img, new FrameLayout.LayoutParams(-1, -1));
            badge = Ui.label(c, "", 11, Ui.WHITE, true);
            badge.setShadowLayer(4, 0, 1, Color.BLACK);
            FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-2, -2, Gravity.END | Gravity.BOTTOM);
            bp.setMargins(0, 0, Ui.dp(c, 6), Ui.dp(c, 4));
            f.addView(badge, bp);
            albumBox = new FrameLayout(c);                  // "this photo is in an album": its colour / emoji / picture
            albumImg = new ImageView(c);
            albumBox.addView(albumImg, new FrameLayout.LayoutParams(-1, -1));
            album = Ui.label(c, "▣", 12, Ui.WHITE, true);
            album.setGravity(Gravity.CENTER);
            albumBox.addView(album, new FrameLayout.LayoutParams(-1, -1));
            int as = Ui.dp(c, 22);
            FrameLayout.LayoutParams ap = new FrameLayout.LayoutParams(as, as, Gravity.END | Gravity.TOP);
            ap.setMargins(0, Ui.dp(c, 5), Ui.dp(c, 5), 0);
            f.addView(albumBox, ap);
            synced = Ui.label(c, "", 11, Ui.WHITE, true);   // green ✓ = saved in the cloud, grey ↑ = waiting
            synced.setGravity(Gravity.CENTER);
            int ss = Ui.dp(c, 18);
            FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(ss, ss, Gravity.START | Gravity.BOTTOM);
            sp.setMargins(Ui.dp(c, 5), 0, 0, Ui.dp(c, 5));
            f.addView(synced, sp);
            check = Ui.label(c, "", 13, Ui.WHITE, true);
            check.setGravity(Gravity.CENTER);
            int s = Ui.dp(c, 22);
            FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(s, s, Gravity.START | Gravity.TOP);
            cp.setMargins(Ui.dp(c, 6), Ui.dp(c, 6), 0, 0);
            f.addView(check, cp);
            f.setOnClickListener(v -> {
                if (selecting) toggle(m);
                else listener.open(items, items.indexOf(m));
            });
            f.setOnLongClickListener(v -> {
                // the position must be read before toggling: refreshing the list makes it unknown until the next layout
                int pos = getBindingAdapterPosition();
                if (pos == RecyclerView.NO_POSITION) pos = rows.indexOf(m);
                if (!selecting) { selecting = true; selected.clear(); }
                Set<Long> before = new HashSet<>(selected);
                toggle(m);
                if (pos >= 0) startDrag(pos, selected.contains(m.id), before);   // keep holding and slide to select more
                return true;
            });
        }

        void bind(MediaRepo.Media m) {
            this.m = m;
            int px = Math.max(160, Math.max(view.getWidth(), 1) / lm.getSpanCount());
            Thumbs.load(c, img, m, Math.min(px, 480));
            badge.setText(m.video ? "▶ " + Ui.duration(m.duration) : "");
            if (inCamera(m)) albumBox.setVisibility(View.GONE);
            else {
                albumBox.setVisibility(View.VISIBLE);
                AlbumStyle.paintBadge(c, albumBox, albumImg, album, AlbumStyle.of(c, m.file.getParentFile()), Ui.dp(c, 22));
            }
            SyncStatus.State st = SyncStatus.of(c, m.file);
            if (m.cloud()) Ui.cloudBadge(synced); else Ui.syncBadge(synced, st);
            boolean on = selected.contains(m.id);
            check.setVisibility(selecting ? View.VISIBLE : View.GONE);
            check.setText(on ? "✓" : "");
            check.setBackground(on ? Ui.pill(Ui.ACCENT, 999) : ring());
            img.setAlpha(selecting && on ? 0.75f : 1f);
            img.setScaleX(selecting && on ? 0.9f : 1f);
            img.setScaleY(selecting && on ? 0.9f : 1f);
        }

        private android.graphics.drawable.GradientDrawable ring() {
            android.graphics.drawable.GradientDrawable d = Ui.pill(0x55000000, 999);
            d.setStroke(Ui.dp(c, 2), Color.WHITE);
            return d;
        }
    }

    private Set<String> cameraDirs;

    /** Camera folders (phone and memory card); photos elsewhere get the album badge. */
    private boolean inCamera(MediaRepo.Media m) {
        if (cameraDirs == null) {
            cameraDirs = new HashSet<>();
            for (Map.Entry<String, java.io.File> r : dev.photosync.app.Prefs.folders(c).entrySet())
                if (r.getKey().startsWith("DCIM") || r.getKey().startsWith("SD-DCIM"))
                    cameraDirs.add(new java.io.File(r.getValue(), "Camera").getPath());
        }
        return cameraDirs.contains(m.file.getParent());
    }

    /** A cell that is always as tall as it is wide. */
    static class SquareFrame extends FrameLayout {
        SquareFrame(Context c) { super(c); }
        @Override protected void onMeasure(int w, int h) { super.onMeasure(w, w); }
    }
}
