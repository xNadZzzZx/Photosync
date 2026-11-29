package dev.photosync.app.gallery;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.*;
import android.view.MotionEvent;
import android.view.View;

/**
 * Shows the photo being edited. In crop mode it draws a frame with handles that can be
 * dragged (corners, edges, or the whole frame); outside the frame is dimmed.
 */
@SuppressLint("ViewConstructor")
public class CropView extends View {
    public Bitmap bitmap;
    public ColorFilter filter;
    public boolean cropping;
    /** Crop frame as fractions of the picture (0..1). */
    public final RectF crop = new RectF(0, 0, 1, 1);

    // ------------------------------------------------------------------ drawing (S Pen or finger)
    /** One line: points as fractions of the (cropped) picture, width as a fraction of its width. */
    public static final class Stroke {
        public int color;
        public float width;
        public boolean highlighter, eraser;
        public final java.util.ArrayList<float[]> pts = new java.util.ArrayList<>();   // {x, y, pressure}
    }
    public final java.util.ArrayList<Stroke> strokes = new java.util.ArrayList<>();
    public boolean drawing, fingerDraws = true;
    public int penColor = 0xFFE5484D;
    public float penWidth = 0.008f;
    public int penMode;                 // 0 pen, 1 highlighter, 2 eraser
    private Stroke live;
    private final RectF picture = new RectF();      // where the cropped picture is on screen
    public Runnable onStroke;

    /** Draws the strokes onto c, with the picture occupying dst (used on screen and when saving). */
    public static void drawStrokes(Canvas c, RectF dst, java.util.List<Stroke> strokes) {
        if (strokes.isEmpty()) return;
        int layer = c.saveLayer(dst, null);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        for (Stroke s : strokes) {
            p.setXfermode(s.eraser ? new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR) : null);
            p.setColor(s.highlighter ? (s.color & 0x00FFFFFF) | 0x66000000 : s.color);
            float base = s.width * dst.width();
            if (s.highlighter || s.eraser || s.pts.size() < 2) {      // even width: one path
                android.graphics.Path path = new android.graphics.Path();
                for (int i = 0; i < s.pts.size(); i++) {
                    float[] q = s.pts.get(i);
                    float x = dst.left + q[0] * dst.width(), y = dst.top + q[1] * dst.height();
                    if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
                }
                if (s.pts.size() == 1) path.lineTo(dst.left + s.pts.get(0)[0] * dst.width() + 0.1f, dst.top + s.pts.get(0)[1] * dst.height());
                p.setStrokeWidth(s.highlighter ? base * 3 : s.eraser ? base * 2.5f : base);
                c.drawPath(path, p);
            } else {                                                   // pen: thicker where pressed harder
                for (int i = 1; i < s.pts.size(); i++) {
                    float[] a = s.pts.get(i - 1), b = s.pts.get(i);
                    p.setStrokeWidth(base * (0.35f + 0.9f * (a[2] + b[2]) / 2));
                    c.drawLine(dst.left + a[0] * dst.width(), dst.top + a[1] * dst.height(),
                            dst.left + b[0] * dst.width(), dst.top + b[1] * dst.height(), p);
                }
            }
        }
        c.restoreToCount(layer);
    }

    private void addPoint(MotionEvent e, int h) {
        float x = h < 0 ? e.getX() : e.getHistoricalX(h), y = h < 0 ? e.getY() : e.getHistoricalY(h);
        float pr = e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS ? (h < 0 ? e.getPressure() : e.getHistoricalPressure(h)) : 0.7f;
        if (picture.width() <= 0) return;
        live.pts.add(new float[]{(x - picture.left) / picture.width(), (y - picture.top) / picture.height(), Math.min(1f, pr)});
    }

    private boolean drawTouch(MotionEvent e) {
        int tool = e.getToolType(0);
        if (!fingerDraws && tool == MotionEvent.TOOL_TYPE_FINGER) return true;    // S Pen only: resting hand ignored
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                live = new Stroke();
                live.color = penColor; live.width = penWidth;
                live.highlighter = penMode == 1; live.eraser = penMode == 2;
                addPoint(e, -1);
                strokes.add(live);
                break;
            case MotionEvent.ACTION_MOVE:
                if (live == null) break;
                for (int h = 0; h < e.getHistorySize(); h++) addPoint(e, h);
                addPoint(e, -1);
                break;
            case MotionEvent.ACTION_POINTER_DOWN:                 // a second finger: not a drawing
                if (live != null && tool == MotionEvent.TOOL_TYPE_FINGER) { strokes.remove(live); live = null; }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (live != null && onStroke != null) onStroke.run();
                live = null;
                break;
        }
        invalidate();
        return true;
    }
    public float aspect;            // width/height of the frame, 0 = free
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG), dim = new Paint();
    private final RectF shown = new RectF();
    private int drag;               // 0 none, 1..8 handles, 9 move
    private float lastX, lastY;

    public CropView(Context c) {
        super(c);
        line.setColor(Color.WHITE);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(Ui.dp(c, 2));
        dim.setColor(0x99000000);
    }

    /** Where the picture is drawn on screen. */
    private RectF frame() {
        if (bitmap == null) return new RectF();
        float pad = Ui.dp(getContext(), cropping ? 24 : 8);
        float w = getWidth() - 2 * pad, h = getHeight() - 2 * pad;
        float s = Math.min(w / bitmap.getWidth(), h / bitmap.getHeight());
        float bw = bitmap.getWidth() * s, bh = bitmap.getHeight() * s;
        return new RectF((getWidth() - bw) / 2, (getHeight() - bh) / 2, (getWidth() + bw) / 2, (getHeight() + bh) / 2);
    }

    @Override protected void onDraw(Canvas c) {
        if (bitmap == null) return;
        RectF f = frame();
        shown.set(f);
        paint.setColorFilter(filter);
        if (!cropping) {
            // show only the cropped part, filling the view
            Rect src = new Rect((int) (crop.left * bitmap.getWidth()), (int) (crop.top * bitmap.getHeight()),
                    (int) (crop.right * bitmap.getWidth()), (int) (crop.bottom * bitmap.getHeight()));
            float pad = Ui.dp(getContext(), 8);
            float w = getWidth() - 2 * pad, h = getHeight() - 2 * pad;
            float s = Math.min(w / Math.max(1, src.width()), h / Math.max(1, src.height()));
            float dw = src.width() * s, dh = src.height() * s;
            picture.set((getWidth() - dw) / 2, (getHeight() - dh) / 2, (getWidth() + dw) / 2, (getHeight() + dh) / 2);
            c.drawBitmap(bitmap, src, picture, paint);
            drawStrokes(c, picture, strokes);
            return;
        }
        c.drawBitmap(bitmap, null, f, paint);
        RectF r = cropOnScreen(f);
        c.drawRect(f.left, f.top, f.right, r.top, dim);
        c.drawRect(f.left, r.bottom, f.right, f.bottom, dim);
        c.drawRect(f.left, r.top, r.left, r.bottom, dim);
        c.drawRect(r.right, r.top, f.right, r.bottom, dim);
        c.drawRect(r, line);
        Paint thin = new Paint(line);
        thin.setStrokeWidth(1);
        thin.setAlpha(140);
        for (int i = 1; i < 3; i++) {
            c.drawLine(r.left + r.width() * i / 3, r.top, r.left + r.width() * i / 3, r.bottom, thin);
            c.drawLine(r.left, r.top + r.height() * i / 3, r.right, r.top + r.height() * i / 3, thin);
        }
        Paint h = new Paint(line);
        h.setStrokeWidth(Ui.dp(getContext(), 5));
        float L = Ui.dp(getContext(), 18);
        float[][] corners = {{r.left, r.top, 1, 1}, {r.right, r.top, -1, 1}, {r.left, r.bottom, 1, -1}, {r.right, r.bottom, -1, -1}};
        for (float[] k : corners) {
            c.drawLine(k[0], k[1], k[0] + L * k[2], k[1], h);
            c.drawLine(k[0], k[1], k[0], k[1] + L * k[3], h);
        }
    }

    private RectF cropOnScreen(RectF f) {
        return new RectF(f.left + crop.left * f.width(), f.top + crop.top * f.height(),
                f.left + crop.right * f.width(), f.top + crop.bottom * f.height());
    }

    /** Sets a fixed frame shape (e.g. 1 for square) centred on the picture. */
    public void setAspect(float a) {
        aspect = a;
        if (bitmap == null) return;
        crop.set(0, 0, 1, 1);
        if (a > 0) {
            float imgA = bitmap.getWidth() / (float) bitmap.getHeight();
            if (a > imgA) { float h = imgA / a; crop.set(0, (1 - h) / 2, 1, (1 + h) / 2); }
            else { float w = a / imgA; crop.set((1 - w) / 2, 0, (1 + w) / 2, 1); }
        }
        invalidate();
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override public boolean onTouchEvent(MotionEvent e) {
        if (drawing && bitmap != null) return drawTouch(e);
        if (!cropping || bitmap == null) return false;
        RectF f = shown, r = cropOnScreen(f);
        float x = e.getX(), y = e.getY(), t = Ui.dp(getContext(), 28);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                boolean l = Math.abs(x - r.left) < t, ri = Math.abs(x - r.right) < t;
                boolean to = Math.abs(y - r.top) < t, b = Math.abs(y - r.bottom) < t;
                boolean inY = y > r.top - t && y < r.bottom + t, inX = x > r.left - t && x < r.right + t;
                drag = l && to ? 1 : ri && to ? 2 : l && b ? 3 : ri && b ? 4
                        : l && inY ? 5 : ri && inY ? 6 : to && inX ? 7 : b && inX ? 8 : r.contains(x, y) ? 9 : 0;
                lastX = x; lastY = y;
                return drag != 0;
            case MotionEvent.ACTION_MOVE:
                float dx = (x - lastX) / f.width(), dy = (y - lastY) / f.height();
                lastX = x; lastY = y;
                RectF n = new RectF(crop);
                float min = 0.08f;
                if (drag == 9) {
                    dx = Math.max(-n.left, Math.min(1 - n.right, dx));
                    dy = Math.max(-n.top, Math.min(1 - n.bottom, dy));
                    n.offset(dx, dy);
                } else {
                    if (drag == 1 || drag == 3 || drag == 5) n.left = Math.max(0, Math.min(n.right - min, n.left + dx));
                    if (drag == 2 || drag == 4 || drag == 6) n.right = Math.min(1, Math.max(n.left + min, n.right + dx));
                    if (drag == 1 || drag == 2 || drag == 7) n.top = Math.max(0, Math.min(n.bottom - min, n.top + dy));
                    if (drag == 3 || drag == 4 || drag == 8) n.bottom = Math.min(1, Math.max(n.top + min, n.bottom + dy));
                    if (aspect > 0) keepAspect(n);
                }
                crop.set(n);
                invalidate();
                return true;
            default:
                drag = 0;
                return true;
        }
    }

    /** Adjusts the frame height so it keeps the chosen shape and stays on the picture. */
    private void keepAspect(RectF n) {
        float imgA = bitmap.getWidth() / (float) bitmap.getHeight();
        float h = n.width() * imgA / aspect;
        boolean fromTop = drag == 1 || drag == 2 || drag == 7;
        if (fromTop) n.top = n.bottom - h; else n.bottom = n.top + h;
        if (n.top < 0) { n.top = 0; n.bottom = Math.min(1, h); }
        if (n.bottom > 1) { n.bottom = 1; n.top = Math.max(0, 1 - h); }
        float w = n.height() * aspect / imgA;
        if (Math.abs(w - n.width()) > 0.001f) {
            if (drag == 1 || drag == 3 || drag == 5) n.left = n.right - w; else n.right = n.left + w;
        }
    }
}
