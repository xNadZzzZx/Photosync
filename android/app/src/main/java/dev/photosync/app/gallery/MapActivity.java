package dev.photosync.app.gallery;

import android.app.Activity;
import android.graphics.*;
import android.graphics.drawable.BitmapDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Size;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.exifinterface.media.ExifInterface;

import org.osmdroid.config.Configuration;
import org.osmdroid.events.DelayedMapListener;
import org.osmdroid.events.MapListener;
import org.osmdroid.events.ScrollEvent;
import org.osmdroid.events.ZoomEvent;
import org.osmdroid.tileprovider.tilesource.TileSourceFactory;
import org.osmdroid.util.BoundingBox;
import org.osmdroid.util.GeoPoint;
import org.osmdroid.views.CustomZoomButtonsController;
import org.osmdroid.views.MapView;
import org.osmdroid.views.overlay.Marker;

import java.io.File;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.photosync.app.analysis.AnalysisDb;

/**
 * Photos on a map (OpenStreetMap). Nearby photos are grouped into one round thumbnail
 * with a count; zoom in to split them, tap to see the photos.
 */
public class MapActivity extends Activity {
    private MapView map;
    private TextView info;
    private final List<MediaRepo.Media> placed = new ArrayList<>();
    private final Map<MediaRepo.Media, GeoPoint> points = new HashMap<>();
    private final Map<Long, Bitmap> thumbs = new HashMap<>();
    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean zoomedToAll;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        Ui.window(this);
        Configuration.getInstance().setUserAgentValue(getPackageName());
        Configuration.getInstance().setOsmdroidBasePath(new File(getFilesDir(), "osmdroid"));
        Configuration.getInstance().setOsmdroidTileCache(new File(getCacheDir(), "osmdroid-tiles"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.bg(this));
        root.setFitsSystemWindows(true);
        TextView title = Ui.label(this, "‹  Map", 24, Ui.text(this), true);
        title.setOnClickListener(v -> finish());
        LinearLayout bar = Ui.topBar(this, title);
        info = Ui.label(this, "Reading photo locations…", 13, Ui.sub(this), false);
        bar.addView(info);
        root.addView(bar);
        map = new MapView(this);
        map.setTileSource(TileSourceFactory.MAPNIK);
        map.setMultiTouchControls(true);
        map.getZoomController().setVisibility(CustomZoomButtonsController.Visibility.SHOW_AND_FADEOUT);
        map.setMinZoomLevel(2.0);
        map.getController().setZoom(3.0);
        map.getController().setCenter(new GeoPoint(50.0, 20.0));
        map.addMapListener(new DelayedMapListener(new MapListener() {
            @Override public boolean onScroll(ScrollEvent e) { cluster(); return true; }
            @Override public boolean onZoom(ZoomEvent e) { cluster(); return true; }
        }, 200));
        FrameLayout box = new FrameLayout(this);
        box.addView(map, new FrameLayout.LayoutParams(-1, -1));
        TextView credit = Ui.label(this, "© OpenStreetMap contributors", 10, 0xFF333333, false);
        credit.setBackgroundColor(0xBBFFFFFF);
        credit.setPadding(6, 2, 6, 2);
        box.addView(credit, new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END));
        root.addView(box, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        load();
    }

    /** Reads the GPS position saved in each photo (remembered, so it's quick next time). */
    private void load() {
        io.execute(() -> {
            AnalysisDb db = AnalysisDb.get(this);
            Map<String, double[]> known = db.coords();
            List<MediaRepo.Media> all = Library.visible(this, MediaRepo.load(this));
            int done = 0, without = 0;
            List<MediaRepo.Media> found = new ArrayList<>();
            Map<MediaRepo.Media, GeoPoint> pts = new HashMap<>();
            for (MediaRepo.Media m : all) {
                long mt = m.cloud() ? m.date : m.file.lastModified();   // online only: as it was on the device
                String key = m.file.getPath() + "|" + mt;
                double[] ll;
                if (known.containsKey(key)) ll = known.get(key);
                else if (m.cloud()) ll = null;
                else {
                    try { ll = new ExifInterface(m.file).getLatLong(); } catch (Exception e) { ll = null; }
                    if (ll != null && ll[0] == 0 && ll[1] == 0) ll = null;
                    db.saveCoords(m.file.getPath(), m.file.lastModified(), ll);
                }
                if (ll != null) { found.add(m); pts.put(m, new GeoPoint(ll[0], ll[1])); } else without++;
                if (++done % 300 == 0) {
                    int d = done;
                    main.post(() -> info.setText("Reading photo locations… " + d + " / " + all.size()));
                }
            }
            int w = without;
            main.post(() -> {
                placed.clear(); placed.addAll(found);
                points.clear(); points.putAll(pts);
                info.setText(found.size() + " on the map · " + w + " without location");
                if (!found.isEmpty() && !zoomedToAll) {
                    zoomedToAll = true;
                    List<GeoPoint> g = new ArrayList<>(pts.values());
                    map.post(() -> {
                        if (g.size() == 1) { map.getController().setZoom(14.0); map.getController().setCenter(g.get(0)); }
                        else map.zoomToBoundingBox(BoundingBox.fromGeoPoints(g).increaseByScale(1.2f), false);
                        cluster();
                    });
                }
                cluster();
            });
        });
    }

    /** Groups photos that are close together on screen. */
    private void cluster() {
        if (map.getWidth() == 0) return;
        map.getOverlays().clear();
        int cell = Ui.dp(this, 70);
        Map<String, List<MediaRepo.Media>> groups = new LinkedHashMap<>();
        Point p = new Point();
        BoundingBox view = map.getBoundingBox().increaseByScale(1.3f);
        for (MediaRepo.Media m : placed) {
            GeoPoint g = points.get(m);
            if (!view.contains(g)) continue;
            map.getProjection().toPixels(g, p);
            groups.computeIfAbsent((p.x / cell) + ":" + (p.y / cell), k -> new ArrayList<>()).add(m);
        }
        for (List<MediaRepo.Media> list : groups.values()) {
            list.sort((a, c) -> Long.compare(c.date, a.date));
            MediaRepo.Media cover = list.get(0);
            double lat = 0, lon = 0;
            for (MediaRepo.Media m : list) { lat += points.get(m).getLatitude(); lon += points.get(m).getLongitude(); }
            Marker mk = new Marker(map);
            mk.setPosition(new GeoPoint(lat / list.size(), lon / list.size()));
            mk.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER);
            mk.setIcon(new BitmapDrawable(getResources(), pin(cover, list.size())));
            mk.setInfoWindow(null);
            mk.setOnMarkerClickListener((marker, mv) -> {
                if (list.size() == 1) {
                    MediaRepo.viewing = new ArrayList<>(list);
                    startActivity(new android.content.Intent(this, ViewerActivity.class).putExtra("index", 0));
                } else {
                    List<String> paths = new ArrayList<>();
                    for (MediaRepo.Media m : list) paths.add(m.file.getPath());
                    MediaListActivity.open(this, list.size() + " photos here", paths);
                }
                return true;
            });
            map.getOverlays().add(mk);
            if (!thumbs.containsKey(cover.id)) loadThumb(cover);
        }
        map.invalidate();
    }

    private void loadThumb(MediaRepo.Media m) {
        thumbs.put(m.id, null);
        io.execute(() -> {
            Bitmap b = null;
            try {
                Size s = new Size(160, 160);
                b = m.indexed ? getContentResolver().loadThumbnail(m.uri, s, null)
                        : m.video ? android.media.ThumbnailUtils.createVideoThumbnail(m.file, s, null)
                        : android.media.ThumbnailUtils.createImageThumbnail(m.file, s, null);
            } catch (Exception ignored) {}
            Bitmap res = b;
            main.post(() -> { thumbs.put(m.id, res); cluster(); });
        });
    }

    /** Round photo with a white ring and a count bubble. */
    private Bitmap pin(MediaRepo.Media cover, int count) {
        int size = Ui.dp(this, 54), ring = Ui.dp(this, 3);
        Bitmap out = Bitmap.createBitmap(size + Ui.dp(this, 10), size + Ui.dp(this, 10), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        float cx = size / 2f, cy = size / 2f + Ui.dp(this, 10);
        paint.setColor(Color.WHITE);
        c.drawCircle(cx, cy, size / 2f, paint);
        Bitmap t = thumbs.get(cover.id);
        RectF inner = new RectF(ring, cy - size / 2f + ring, size - ring, cy + size / 2f - ring);
        if (t != null) {
            Path clip = new Path();
            clip.addOval(inner, Path.Direction.CW);
            c.save();
            c.clipPath(clip);
            int side = Math.min(t.getWidth(), t.getHeight());
            Rect src = new Rect((t.getWidth() - side) / 2, (t.getHeight() - side) / 2, (t.getWidth() + side) / 2, (t.getHeight() + side) / 2);
            c.drawBitmap(t, src, inner, paint);
            c.restore();
        } else {
            paint.setColor(0xFFB0B0B0);
            c.drawOval(inner, paint);
        }
        if (count > 1) {
            String s = count > 999 ? "999+" : String.valueOf(count);
            paint.setTextSize(Ui.dp(this, 12));
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            float w = Math.max(paint.measureText(s) + Ui.dp(this, 10), Ui.dp(this, 22));
            RectF badge = new RectF(out.getWidth() - w, 0, out.getWidth(), Ui.dp(this, 22));
            paint.setColor(Ui.ACCENT);
            c.drawRoundRect(badge, Ui.dp(this, 11), Ui.dp(this, 11), paint);
            paint.setColor(Color.WHITE);
            paint.setTextAlign(Paint.Align.CENTER);
            c.drawText(s, badge.centerX(), badge.centerY() + Ui.dp(this, 4), paint);
        }
        return out;
    }

    @Override protected void onResume() { super.onResume(); map.onResume(); }

    @Override protected void onPause() { map.onPause(); super.onPause(); }

    @Override protected void onDestroy() { io.shutdownNow(); super.onDestroy(); }
}
