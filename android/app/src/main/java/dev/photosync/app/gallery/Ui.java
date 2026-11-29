package dev.photosync.app.gallery;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Colours and small building blocks shared by the gallery screens (follows the phone's light/dark mode). */
public final class Ui {
    private Ui() {}

    public static boolean dark(Context c) {
        return (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    public static int bg(Context c) { return dark(c) ? 0xFF000000 : 0xFFFCFCFC; }
    public static int bar(Context c) { return dark(c) ? 0xFF121212 : 0xFFF4F4F4; }
    public static int text(Context c) { return dark(c) ? 0xFFF2F2F2 : 0xFF111111; }
    public static int sub(Context c) { return dark(c) ? 0xFF9A9A9A : 0xFF6B6B6B; }
    public static final int ACCENT = 0xFF3E7BFA;

    public static int dp(Context c, float v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

    public static void window(Activity a) {
        Window w = a.getWindow();
        w.setStatusBarColor(bg(a));
        w.setNavigationBarColor(bar(a));
        if (!dark(a)) w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
    }

    public static TextView label(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    /** A flat text button for bars. */
    public static TextView action(Context c, String s, View.OnClickListener l) {
        TextView t = label(c, s, 15, text(c), true);
        t.setGravity(Gravity.CENTER);
        int p = dp(c, 12);
        t.setPadding(p, p, p, p);
        t.setOnClickListener(l);
        t.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(ripple(c)), null, null));   // round press glow
        return t;
    }

    public static int ripple(Context c) { return dark(c) ? 0x40FFFFFF : 0x26000000; }

    /** Background that shows it can be pressed: a fill (may be transparent) with a ripple, rounded. */
    public static android.graphics.drawable.Drawable pressable(Context c, int fill, float radiusPx) {
        return new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(ripple(c)),
                pill(fill, radiusPx), pill(0xFFFFFFFF, radiusPx));
    }

    /** Soft accent tint (selected items, secondary buttons). */
    public static int tint(Context c) { return dark(c) ? 0x333E7BFA : 0x1F3E7BFA; }

    /** A real-looking button: filled accent (primary) or tinted (secondary). */
    public static TextView button(Context c, String s, boolean primary, View.OnClickListener l) {
        TextView t = label(c, s, 15, primary ? WHITE : ACCENT, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 18), dp(c, 11), dp(c, 18), dp(c, 11));
        t.setBackground(pressable(c, primary ? ACCENT : tint(c), dp(c, 999)));
        t.setOnClickListener(l);
        return t;
    }

    /** A rounded card surface. */
    public static int card(Context c) { return dark(c) ? 0xFF161616 : 0xFFFFFFFF; }

    /** Large title + a row of actions on the right. */
    public static LinearLayout topBar(Context c, TextView title) {
        LinearLayout bar = new LinearLayout(c);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(c, 20), dp(c, 8), dp(c, 4), dp(c, 8));
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return bar;
    }

    public static void round(View v, float radiusDp) {
        float r = dp(v.getContext(), radiusDp);
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline o) { o.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r); }
        });
        v.setClipToOutline(true);
    }

    public static GradientDrawable pill(int color, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        return d;
    }

    public static String duration(long ms) {
        long s = ms / 1000;
        return s >= 3600 ? String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String.format("%d:%02d", s / 60, s % 60);
    }

    public static int placeholder(Context c) { return dark(c) ? 0xFF1E1E1E : 0xFFE9E9E9; }

    public static final int WHITE = Color.WHITE;

    public static final int SYNC_GREEN = 0xFF22C55E;

    /** Blue cloud = online only (on the NAS / Google Drive, opens from there). */
    public static void cloudBadge(TextView t) {
        t.setVisibility(View.VISIBLE);
        t.setText("☁");
        t.setTextColor(WHITE);
        t.setBackground(pill(ACCENT, 999));
    }

    /** Green circle with ✓ = uploaded and saved in the cloud; grey ↑ = not uploaded yet; hidden = not synced. */
    public static void syncBadge(TextView t, SyncStatus.State st) {
        if (st == SyncStatus.State.NONE) { t.setVisibility(View.GONE); return; }
        t.setVisibility(View.VISIBLE);
        boolean done = st == SyncStatus.State.DONE;
        t.setText(done ? "✓" : "↑");
        t.setTextColor(WHITE);
        t.setBackground(pill(done ? SYNC_GREEN : 0x99000000, 999));
    }

    public interface IntSet { void set(int v); }

    /** Small slider for the top bar: left = smaller pictures, right = bigger. idx 0 = largest. */
    public static View sizeSlider(Context c, int idx, int count, IntSet set) {
        LinearLayout box = new LinearLayout(c);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(c, 10), 0, dp(c, 4), 0);
        box.setBackground(pill(dark(c) ? 0x14FFFFFF : 0x0F000000, dp(c, 999)));
        box.addView(label(c, "▪", 12, sub(c), false));
        android.widget.SeekBar sb = new android.widget.SeekBar(c);
        sb.setMax(count - 1);
        sb.setProgress(count - 1 - idx);
        sb.setProgressTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        sb.setThumbTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        sb.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar s, int p, boolean user) { if (user) set.set(count - 1 - p); }
            @Override public void onStartTrackingTouch(android.widget.SeekBar s) {}
            @Override public void onStopTrackingTouch(android.widget.SeekBar s) {}
        });
        box.addView(sb, new LinearLayout.LayoutParams(dp(c, 130), -2));
        box.addView(label(c, "■", 18, sub(c), false));
        box.setContentDescription("Picture size");
        return box;
    }
}
