package dev.photosync.app.gallery;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.TextView;
import android.widget.VideoView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewpager2.widget.ViewPager2;

import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Full-screen viewer: swipe between items, pinch/double-tap zoom, videos, share, details, move, delete. */
public class ViewerActivity extends Activity {
    private final List<MediaRepo.Media> items = new ArrayList<>(MediaRepo.viewing);
    private ViewPager2 pager;
    private LinearLayout top, bottom;
    private TextView when;
    private boolean chrome = true;
    private final ExecutorService io = Executors.newFixedThreadPool(2);
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (items.isEmpty()) { finish(); return; }
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        pager = new ViewPager2(this);
        pager.setAdapter(new Pages());
        pager.setOffscreenPageLimit(1);
        root.addView(pager, new FrameLayout.LayoutParams(-1, -1));

        top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setBackgroundColor(0x88000000);
        top.setPadding(Ui.dp(this, 4), Ui.dp(this, 28), Ui.dp(this, 16), Ui.dp(this, 8));
        TextView back = white(Ui.action(this, "‹", v -> finish()));
        back.setTextSize(26);
        top.addView(back);
        when = white(Ui.label(this, "", 15, Color.WHITE, true));
        top.addView(when, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        bottom = new LinearLayout(this);
        bottom.setBackgroundColor(0x88000000);
        bottom.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 28));
        addBottom("Share", v -> Actions.share(this, Collections.singletonList(current())));
        addBottom("Details", v -> details());
        addBottom("Move", v -> Actions.chooseAlbum(this, Collections.singletonList(current()),
                MediaRepo.albums(this, MediaRepo.load(this)), this::removeCurrent));
        addBottom("Delete", v -> Actions.confirmDelete(this, Collections.singletonList(current()), this::removeCurrent));
        root.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        setContentView(root);

        pager.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
            @Override public void onPageSelected(int pos) { title(); }
        });
        pager.setCurrentItem(Math.max(0, Math.min(getIntent().getIntExtra("index", 0), items.size() - 1)), false);
        title();
    }

    private TextView white(TextView t) { t.setTextColor(Color.WHITE); return t; }

    private void addBottom(String s, View.OnClickListener l) {
        bottom.addView(white(Ui.action(this, s, l)), new LinearLayout.LayoutParams(0, -2, 1));
    }

    private MediaRepo.Media current() { return items.get(pager.getCurrentItem()); }

    private void title() {
        if (items.isEmpty()) return;
        when.setText(new SimpleDateFormat("d MMM yyyy  HH:mm", Locale.getDefault()).format(new Date(current().date)));
    }

    private void removeCurrent() {
        int i = pager.getCurrentItem();
        items.remove(i);
        if (items.isEmpty()) { finish(); return; }
        pager.getAdapter().notifyItemRemoved(i);
        title();
    }

    private void toggleChrome() {
        chrome = !chrome;
        top.animate().alpha(chrome ? 1 : 0).setDuration(150);
        bottom.animate().alpha(chrome ? 1 : 0).setDuration(150);
        top.setVisibility(View.VISIBLE);
        bottom.setVisibility(View.VISIBLE);
        main.postDelayed(() -> {
            top.setVisibility(chrome ? View.VISIBLE : View.GONE);
            bottom.setVisibility(chrome ? View.VISIBLE : View.GONE);
        }, 160);
        WindowInsetsController wic = getWindow().getInsetsController();
        if (wic != null) {
            if (chrome) wic.show(WindowInsets.Type.systemBars());
            else {
                wic.hide(WindowInsets.Type.systemBars());
                wic.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        }
    }

    private void details() {
        MediaRepo.Media m = current();
        StringBuilder s = new StringBuilder();
        s.append(m.name).append("\n\n");
        s.append(new SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm", Locale.getDefault()).format(new Date(m.date))).append("\n");
        if (m.width > 0) s.append(m.width).append(" × ").append(m.height).append("   ");
        s.append(Formatter.formatShortFileSize(this, m.size)).append("\n");
        if (m.video) s.append("Length ").append(Ui.duration(m.duration)).append("\n");
        s.append("\nAlbum: ").append(m.file.getParentFile().getName());
        s.append("\nSynced as: ").append(String.valueOf(Actions.syncPath(this, m.file)));
        new AlertDialog.Builder(this).setTitle("Details").setMessage(s.toString()).setPositiveButton("OK", null).show();
    }

    @Override protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ pages
    private class Pages extends RecyclerView.Adapter<Pages.H> {
        class H extends RecyclerView.ViewHolder {
            final FrameLayout box;
            final ZoomImageView img;
            final TextView play;
            VideoView video;
            MediaRepo.Media m;
            H(FrameLayout f) {
                super(f);
                box = f;
                img = new ZoomImageView(ViewerActivity.this);
                img.setOnTap(ViewerActivity.this::toggleChrome);
                f.addView(img, new FrameLayout.LayoutParams(-1, -1));
                play = Ui.label(ViewerActivity.this, "▶", 34, Color.WHITE, true);
                play.setGravity(Gravity.CENTER);
                play.setBackground(Ui.pill(0x99000000, 999));
                int s = Ui.dp(ViewerActivity.this, 76);
                f.addView(play, new FrameLayout.LayoutParams(s, s, Gravity.CENTER));
                play.setOnClickListener(v -> startVideo());
            }

            void startVideo() {
                stopVideo();
                video = new VideoView(ViewerActivity.this);
                MediaController mc = new MediaController(ViewerActivity.this);
                mc.setAnchorView(video);
                video.setMediaController(mc);
                video.setVideoURI(m.uri);
                box.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
                play.setVisibility(View.GONE);
                video.setOnPreparedListener(p -> { img.setVisibility(View.INVISIBLE); video.start(); });
                video.setOnCompletionListener(p -> stopVideo());
            }

            void stopVideo() {
                if (video != null) { video.stopPlayback(); box.removeView(video); video = null; }
                img.setVisibility(View.VISIBLE);
                play.setVisibility(m != null && m.video ? View.VISIBLE : View.GONE);
            }
        }

        @NonNull @Override public H onCreateViewHolder(@NonNull ViewGroup p, int t) {
            FrameLayout f = new FrameLayout(ViewerActivity.this);
            f.setLayoutParams(new RecyclerView.LayoutParams(-1, -1));
            return new H(f);
        }

        @Override public void onBindViewHolder(@NonNull H h, int pos) {
            MediaRepo.Media m = items.get(pos);
            h.m = m;
            h.stopVideo();
            h.img.setImageDrawable(null);
            h.img.setTag(m.uri);
            int max = Math.max(getResources().getDisplayMetrics().widthPixels, getResources().getDisplayMetrics().heightPixels) * 2;
            io.execute(() -> {
                Bitmap bmp = null;
                try {
                    android.util.Size half = new android.util.Size(max / 2, max / 2);
                    if (m.video) bmp = m.indexed ? getContentResolver().loadThumbnail(m.uri, half, null)
                            : android.media.ThumbnailUtils.createVideoThumbnail(m.file, half, null);
                    else bmp = ImageDecoder.decodeBitmap(m.indexed ? ImageDecoder.createSource(getContentResolver(), m.uri)
                            : ImageDecoder.createSource(m.file), (d, info, src) -> {
                        int w = info.getSize().getWidth(), hh = info.getSize().getHeight();
                        float f = Math.min(1f, (float) max / Math.max(w, hh));
                        if (f < 1f) d.setTargetSize(Math.max(1, Math.round(w * f)), Math.max(1, Math.round(hh * f)));
                    });
                } catch (Exception ignored) {}
                Bitmap res = bmp;
                main.post(() -> { if (m.uri.equals(h.img.getTag()) && res != null) h.img.setImageBitmap(res); });
            });
        }

        @Override public void onViewRecycled(@NonNull H h) { h.stopVideo(); }

        @Override public int getItemCount() { return items.size(); }
    }
}
