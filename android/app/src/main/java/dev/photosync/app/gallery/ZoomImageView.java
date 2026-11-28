package dev.photosync.app.gallery;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;

import androidx.annotation.NonNull;
import android.widget.ImageView;

/** Image that fits the screen and can be pinched, double-tapped and panned. */
public class ZoomImageView extends ImageView {
    private final Matrix base = new Matrix(), user = new Matrix(), shown = new Matrix();
    private final ScaleGestureDetector scaler;
    private final GestureDetector gestures;
    private float scale = 1;
    private Runnable onTap;

    public ZoomImageView(Context c) {
        super(c);
        setScaleType(ScaleType.MATRIX);
        scaler = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(@NonNull ScaleGestureDetector d) {
                float f = Math.max(1f / scale, Math.min(d.getScaleFactor(), 6f / scale));
                scale *= f;
                user.postScale(f, f, d.getFocusX(), d.getFocusY());
                apply();
                return true;
            }
        });
        gestures = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDoubleTap(@NonNull MotionEvent e) {
                if (scale > 1.05f) { user.reset(); scale = 1; }
                else { user.postScale(2.5f, 2.5f, e.getX(), e.getY()); scale = 2.5f; }
                apply();
                return true;
            }
            @Override public boolean onSingleTapConfirmed(@NonNull MotionEvent e) {
                if (onTap != null) onTap.run();
                return true;
            }
            @Override public boolean onScroll(MotionEvent a, @NonNull MotionEvent b, float dx, float dy) {
                if (scale <= 1.01f) return false;
                user.postTranslate(-dx, -dy);
                apply();
                return true;
            }
        });
    }

    public void setOnTap(Runnable r) { onTap = r; }

    public boolean zoomed() { return scale > 1.01f; }

    @Override public void setImageDrawable(Drawable d) {
        super.setImageDrawable(d);
        user.reset();
        scale = 1;
        fit();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        fit();
    }

    private void fit() {
        Drawable d = getDrawable();
        if (d == null || getWidth() == 0 || d.getIntrinsicWidth() <= 0) return;
        base.setRectToRect(new RectF(0, 0, d.getIntrinsicWidth(), d.getIntrinsicHeight()),
                new RectF(0, 0, getWidth(), getHeight()), Matrix.ScaleToFit.CENTER);
        apply();
    }

    /** Keeps the picture on screen: centred when smaller than the view, edges never pulled inside. */
    private void apply() {
        Drawable d = getDrawable();
        if (d == null) return;
        shown.set(base);
        shown.postConcat(user);
        RectF r = new RectF(0, 0, d.getIntrinsicWidth(), d.getIntrinsicHeight());
        shown.mapRect(r);
        float dx = 0, dy = 0, w = getWidth(), h = getHeight();
        if (r.width() <= w) dx = (w - r.width()) / 2 - r.left;
        else if (r.left > 0) dx = -r.left;
        else if (r.right < w) dx = w - r.right;
        if (r.height() <= h) dy = (h - r.height()) / 2 - r.top;
        else if (r.top > 0) dy = -r.top;
        else if (r.bottom < h) dy = h - r.bottom;
        user.postTranslate(dx, dy);
        shown.postTranslate(dx, dy);
        setImageMatrix(shown);
    }

    /** True when the picture is zoomed and can still move in that direction (so the pager must not swipe). */
    public boolean canPan(int direction) {
        if (!zoomed() || getDrawable() == null) return false;
        RectF r = new RectF(0, 0, getDrawable().getIntrinsicWidth(), getDrawable().getIntrinsicHeight());
        shown.mapRect(r);
        return direction < 0 ? r.left < -1 : r.right > getWidth() + 1;
    }

    @Override public boolean canScrollHorizontally(int direction) { return canPan(direction); }

    @Override public boolean onTouchEvent(MotionEvent e) {
        scaler.onTouchEvent(e);
        gestures.onTouchEvent(e);
        if (zoomed() || e.getPointerCount() > 1) getParent().requestDisallowInterceptTouchEvent(true);
        return true;
    }
}
