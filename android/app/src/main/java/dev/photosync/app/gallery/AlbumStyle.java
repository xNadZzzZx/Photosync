package dev.photosync.app.gallery;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.*;

import java.io.File;
import java.util.*;

import dev.photosync.app.Prefs;

/**
 * Your own look for an album: a colour, an emoji and/or one of its pictures as its icon.
 * Shown on the album tile and on the album badge of every picture in it.
 * Shared public album appearance is synchronized through the PhotoSync NAS library.
 */
public final class AlbumStyle {
    public int color;          // 0 = none
    public String emoji = "";  // "" = none
    public String cover = "";  // path of a picture used as the icon, "" = none

    private static final String PREFIX = "album_style:";
    private static Map<String, AlbumStyle> cache;

    public static final int[] COLORS = {0xFFE5484D, 0xFFF76B15, 0xFFFFC53D, 0xFF30A46C, 0xFF12A594, 0xFF0090FF,
            0xFF3E63DD, 0xFF8E4EC6, 0xFFD6409F, 0xFF8D8D8D};
    static final String[] EMOJIS = {"❤️", "⭐", "🏖️", "✈️", "🐶", "🐱", "👶", "🎉", "🎂", "🏠", "🚗", "🍕", "⚽", "🎵",
            "📷", "🌲", "🏔️", "💼", "🎓", "🎄", "👨‍👩‍👧", "💍", "🛠️", "📄"};

    public boolean empty() { return color == 0 && emoji.isEmpty() && cover.isEmpty(); }

    private static synchronized Map<String, AlbumStyle> all(Context c) {
        if (cache == null) {
            cache = new HashMap<>();
            for (Map.Entry<String, ?> e : Prefs.get(c).getAll().entrySet()) {
                if (!e.getKey().startsWith(PREFIX) || !(e.getValue() instanceof String)) continue;
                String[] p = ((String) e.getValue()).split("\t", -1);
                AlbumStyle s = new AlbumStyle();
                try { s.color = (int) Long.parseLong(p[0]); } catch (Exception ignored) {}
                if (p.length > 1) s.emoji = p[1];
                if (p.length > 2) s.cover = p[2];
                cache.put(e.getKey().substring(PREFIX.length()), s);
            }
        }
        return cache;
    }

    /** The album's look, or null when it has none. */
    public static AlbumStyle of(Context c, File dir) {
        if (dir == null) return null;
        AlbumStyle shared = SharedAlbumStyles.lookup(c,dir);
        if (shared != null) return shared.empty() ? null : shared;
        AlbumStyle s = all(c).get(dir.getPath());
        return s == null || s.empty() ? null : s;
    }

    public static synchronized void set(Context c, File dir, AlbumStyle s) {
        SharedPreferences.Editor e = Prefs.get(c).edit();
        if (s == null || s.empty()) { e.remove(PREFIX + dir.getPath()); all(c).remove(dir.getPath()); }
        else {
            e.putString(PREFIX + dir.getPath(), s.color + "\t" + s.emoji + "\t" + s.cover);
            all(c).put(dir.getPath(), s);
        }
        e.apply();
        try { SharedAlbumStyles.edit(c,dir,s); }
        catch (Exception ex) { android.util.Log.w("PhotoSync","Could not save shared album appearance",ex);
            Toast.makeText(c,"Appearance sync unavailable; see sync activity",Toast.LENGTH_SHORT).show(); }
    }

    /** Keeps the look when an album is renamed. */
    public static synchronized void moved(Context c, File from, File to) {
        AlbumStyle original = of(c,from);
        if (original == null) return;
        AlbumStyle s = new AlbumStyle();
        s.color=original.color; s.emoji=original.emoji; s.cover=original.cover;
        if (s.cover.startsWith(from.getPath() + "/")) s.cover = to.getPath() + s.cover.substring(from.getPath().length());
        set(c, from, null);
        set(c, to, s);
    }

    /** Use this picture as its album's icon. */
    public static void useAsIcon(Context c, MediaRepo.Media m) {
        File dir = m.file.getParentFile();
        AlbumStyle s = of(c, dir);
        if (s == null) s = new AlbumStyle();
        s.cover = m.file.getPath();
        set(c, dir, s);
    }

    // ------------------------------------------------------------------ editor
    public static void edit(Activity a, MediaRepo.Album album, Runnable done) {
        AlbumStyle cur = of(a, album.dir);
        AlbumStyle s = new AlbumStyle();
        if (cur != null) { s.color = cur.color; s.emoji = cur.emoji; s.cover = cur.cover; }
        int pad = Ui.dp(a, 20);
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, Ui.dp(a, 8), pad, 0);

        // preview of the badge
        LinearLayout prevRow = new LinearLayout(a);
        prevRow.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout badge = new FrameLayout(a);
        ImageView bImg = new ImageView(a);
        TextView bTxt = Ui.label(a, "", 18, Ui.WHITE, true);
        bTxt.setGravity(Gravity.CENTER);
        badge.addView(bImg, new FrameLayout.LayoutParams(-1, -1));
        badge.addView(bTxt, new FrameLayout.LayoutParams(-1, -1));
        int bs = Ui.dp(a, 44);
        prevRow.addView(badge, new LinearLayout.LayoutParams(bs, bs));
        TextView prevName = Ui.label(a, "  " + album.name + "\n  This is how pictures in it are marked", 13, Ui.sub(a), false);
        prevRow.addView(prevName);
        box.addView(prevRow);
        Runnable paint = () -> paintBadge(a, badge, bImg, bTxt, s, bs);

        box.addView(head(a, "Colour"));
        HorizontalScrollView hsc = new HorizontalScrollView(a);
        LinearLayout colors = new LinearLayout(a);
        hsc.addView(colors);
        List<TextView> dots = new ArrayList<>();
        int ds = Ui.dp(a, 34);
        for (int i = -1; i < COLORS.length; i++) {
            int col = i < 0 ? 0 : COLORS[i];
            TextView d = Ui.label(a, "", 14, Ui.WHITE, true);
            d.setGravity(Gravity.CENTER);
            d.setBackground(Ui.pill(col == 0 ? (Ui.dark(a) ? 0xFF333333 : 0xFFDDDDDD) : col, 999));
            d.setOnClickListener(v -> { s.color = col; for (int k = 0; k < dots.size(); k++) mark(dots, k, s.color); paint.run(); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ds, ds);
            lp.setMargins(0, 0, Ui.dp(a, 8), 0);
            colors.addView(d, lp);
            dots.add(d);
        }
        for (int k = 0; k < dots.size(); k++) mark(dots, k, s.color);
        box.addView(hsc);

        box.addView(head(a, "Icon"));
        EditText own = new EditText(a);
        own.setHint("Type or pick an emoji");
        own.setInputType(InputType.TYPE_CLASS_TEXT);
        own.setSingleLine(true);
        own.setText(s.emoji);
        own.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence x, int st, int co, int af) {}
            public void onTextChanged(CharSequence x, int st, int be, int co) {}
            public void afterTextChanged(android.text.Editable e) { s.emoji = e.toString().trim(); paint.run(); }
        });
        HorizontalScrollView hse = new HorizontalScrollView(a);
        LinearLayout emo = new LinearLayout(a);
        hse.addView(emo);
        for (String e : EMOJIS) {
            TextView t = Ui.label(a, e, 22, Ui.text(a), false);
            t.setPadding(Ui.dp(a, 8), Ui.dp(a, 4), Ui.dp(a, 8), Ui.dp(a, 4));
            t.setBackground(Ui.pressable(a, 0, Ui.dp(a, 10)));
            t.setOnClickListener(v -> own.setText(e));
            emo.addView(t);
        }
        box.addView(hse);
        box.addView(own);

        box.addView(head(a, "Or one of its pictures as the icon"));
        LinearLayout picRow = new LinearLayout(a);
        TextView pick = Ui.button(a, "Choose picture", false, null);
        TextView clear = Ui.button(a, "No picture", false, null);
        picRow.addView(pick);
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(-2, -2);
        cl.setMargins(Ui.dp(a, 8), 0, 0, 0);
        picRow.addView(clear, cl);
        box.addView(picRow);
        pick.setOnClickListener(v -> choosePicture(a, album, m -> { s.cover = m.file.getPath(); paint.run(); }));
        clear.setOnClickListener(v -> { s.cover = ""; paint.run(); });
        paint.run();

        ScrollView sv = new ScrollView(a);
        sv.addView(box);
        new AlertDialog.Builder(a).setTitle("Album colour and icon").setView(sv)
                .setNegativeButton("Cancel", null)
                .setNeutralButton("Reset", (d, w) -> { set(a, album.dir, null); done.run(); })
                .setPositiveButton("Save", (d, w) -> { set(a, album.dir, s); done.run(); })
                .show();
    }

    private static void mark(List<TextView> dots, int k, int color) {
        int col = k == 0 ? 0 : COLORS[k - 1];
        dots.get(k).setText(col == color ? "✓" : k == 0 ? "∅" : "");
    }

    private static TextView head(Context c, String s) {
        TextView t = Ui.label(c, s, 13, Ui.sub(c), true);
        t.setPadding(0, Ui.dp(c, 16), 0, Ui.dp(c, 6));
        return t;
    }

    interface Picked { void got(MediaRepo.Media m); }

    private static void choosePicture(Activity a, MediaRepo.Album album, Picked picked) {
        List<MediaRepo.Media> pics = new ArrayList<>();
        for (MediaRepo.Media m : album.items) if (!m.video && !m.cloud() && pics.size() < 300) pics.add(m);
        if (pics.isEmpty()) { Toast.makeText(a, "No pictures in this album", Toast.LENGTH_SHORT).show(); return; }
        GridView g = new GridView(a);
        g.setNumColumns(4);
        int gap = Ui.dp(a, 4);
        g.setHorizontalSpacing(gap); g.setVerticalSpacing(gap);
        g.setPadding(gap * 3, gap * 3, gap * 3, gap * 3);
        int tile = Ui.dp(a, 76);
        AlertDialog[] dlg = new AlertDialog[1];
        g.setAdapter(new BaseAdapter() {
            public int getCount() { return pics.size(); }
            public Object getItem(int i) { return pics.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i, View v, android.view.ViewGroup p) {
                ImageView iv = v instanceof ImageView ? (ImageView) v : new ImageView(a);
                iv.setLayoutParams(new AbsListView.LayoutParams(-1, tile));
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setBackgroundColor(Ui.placeholder(a));
                Thumbs.load(a, iv, pics.get(i), 200);
                return iv;
            }
        });
        g.setOnItemClickListener((p, v, i, id) -> { picked.got(pics.get(i)); if (dlg[0] != null) dlg[0].dismiss(); });
        dlg[0] = new AlertDialog.Builder(a).setTitle("Pick the album's picture").setView(g).setNegativeButton("Cancel", null).show();
    }

    /** Draws the album badge: the picture (with a coloured ring), or the emoji on its colour. */
    static void paintBadge(Context c, FrameLayout box, ImageView img, TextView txt, AlbumStyle s, int sizePx) {
        int ring = s != null && s.color != 0 ? s.color : 0xCC000000;
        if (s != null && !s.cover.isEmpty() && new File(s.cover).exists()) {
            int p = Math.max(2, sizePx / 12);
            box.setPadding(p, p, p, p);
            box.setBackground(Ui.pill(ring, sizePx));
            img.setVisibility(View.VISIBLE);
            Ui.round(img, 999);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            Thumbs.loadFile(img, new File(s.cover), false, 96);
            txt.setVisibility(View.GONE);
            return;
        }
        box.setPadding(0, 0, 0, 0);
        img.setVisibility(View.GONE);
        img.setImageDrawable(null);
        txt.setVisibility(View.VISIBLE);
        txt.setText(s != null && !s.emoji.isEmpty() ? s.emoji : "▣");
        txt.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, sizePx * (s != null && !s.emoji.isEmpty() ? 0.55f : 0.6f));
        box.setBackground(Ui.pill(s != null && s.color != 0 ? s.color : 0x88000000, sizePx / 3f));
    }
}
