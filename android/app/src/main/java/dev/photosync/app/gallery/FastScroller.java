package dev.photosync.app.gallery;

import android.annotation.SuppressLint;
import android.content.Context;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

/**
 * Scroll bar on the right that appears while scrolling and fades away after a moment.
 * Drag it to jump through the list; a bubble shows where you are (e.g. the date).
 */
@SuppressLint("ViewConstructor")
public class FastScroller extends FrameLayout {
    public interface Label { String at(int position); }

    private final RecyclerView list;
    private final View thumb;
    private final TextView bubble;
    private final Label label;
    private boolean dragging;
    private final Runnable hide = this::fadeOut;

    private void fadeOut() {
        if (!dragging) { thumb.animate().alpha(0).setDuration(300); bubble.animate().alpha(0).setDuration(200); }
    }

    public FastScroller(Context c, RecyclerView list, Label label) {
        super(c);
        this.list = list;
        this.label = label;
        addView(list, new LayoutParams(-1, -1));
        thumb = new View(c);
        thumb.setBackground(Ui.pill(Ui.dark(c) ? 0xCCB0B0B0 : 0xCC707070, Ui.dp(c, 4)));
        thumb.setAlpha(0);
        LayoutParams tp = new LayoutParams(Ui.dp(c, 6), Ui.dp(c, 52), Gravity.END | Gravity.TOP);
        tp.setMargins(0, 0, Ui.dp(c, 4), 0);
        addView(thumb, tp);
        bubble = Ui.label(c, "", 14, Ui.WHITE, true);
        bubble.setBackground(Ui.pill(Ui.ACCENT, Ui.dp(c, 18)));
        bubble.setPadding(Ui.dp(c, 14), Ui.dp(c, 8), Ui.dp(c, 14), Ui.dp(c, 8));
        bubble.setAlpha(0);
        LayoutParams bp = new LayoutParams(-2, -2, Gravity.END | Gravity.TOP);
        bp.setMargins(0, 0, Ui.dp(c, 28), 0);
        addView(bubble, bp);
        list.setVerticalScrollBarEnabled(false);
        list.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                if (dy != 0 || dragging) show(false);
            }
        });
    }

    private boolean scrollable() { return list.computeVerticalScrollRange() > list.getHeight() * 1.5f; }

    private void show(boolean withBubble) {
        if (!scrollable()) { thumb.setAlpha(0); return; }
        float frac = fraction();
        float y = frac * (getHeight() - thumb.getHeight());
        thumb.setTranslationY(y);
        thumb.animate().cancel();
        thumb.setAlpha(1);
        if (withBubble && label != null) {
            int pos = position(frac);
            String s = pos >= 0 ? label.at(pos) : null;
            if (s != null) {
                bubble.setText(s);
                bubble.setTranslationY(Math.max(0, y + thumb.getHeight() / 2f - bubble.getHeight() / 2f));
                bubble.animate().cancel();
                bubble.setAlpha(1);
            }
        }
        removeCallbacks(hide);
        postDelayed(hide, 1500);
    }

    private float fraction() {
        int range = list.computeVerticalScrollRange() - list.computeVerticalScrollExtent();
        return range <= 0 ? 0 : Math.min(1f, Math.max(0f, list.computeVerticalScrollOffset() / (float) range));
    }

    private int position(float frac) {
        RecyclerView.Adapter<?> a = list.getAdapter();
        if (a == null || a.getItemCount() == 0) return -1;
        return Math.min(a.getItemCount() - 1, Math.round(frac * (a.getItemCount() - 1)));
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN && thumb.getAlpha() > 0.1f
                && e.getX() > getWidth() - Ui.dp(getContext(), 36)
                && e.getY() >= thumb.getTranslationY() - Ui.dp(getContext(), 16)
                && e.getY() <= thumb.getTranslationY() + thumb.getHeight() + Ui.dp(getContext(), 16)) {
            dragging = true;
            return true;
        }
        return false;
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override public boolean onTouchEvent(MotionEvent e) {
        if (!dragging) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_DOWN: {
                float frac = Math.min(1f, Math.max(0f, (e.getY() - thumb.getHeight() / 2f) / (getHeight() - thumb.getHeight())));
                int pos = position(frac);
                if (pos >= 0) {
                    RecyclerView.LayoutManager lm = list.getLayoutManager();
                    if (lm instanceof GridLayoutManager) ((GridLayoutManager) lm).scrollToPositionWithOffset(pos, 0);
                    else list.scrollToPosition(pos);
                }
                post(() -> show(true));
                return true;
            }
            default:
                dragging = false;
                removeCallbacks(hide);
                postDelayed(hide, 1200);
                return true;
        }
    }
}
