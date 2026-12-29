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
import android.widget.Toast;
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
    private TextView when, fav;
    private boolean chrome = true;
    private boolean locked;
    private TextView cloud;
    private String cloudInfo = "";
    private final ExecutorService io = Executors.newFixedThreadPool(2);
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (items.isEmpty()) { finish(); return; }
        locked = getIntent().getBooleanExtra("locked", false);
        if (locked) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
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
        cloud = Ui.label(this, "", 13, Color.WHITE, true);
        cloud.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4));
        cloud.setOnClickListener(v -> {
            if (current().cloud()) keepOnDevice(); else Toast.makeText(this, cloudInfo, Toast.LENGTH_LONG).show();
        });
        top.addView(cloud);
        root.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        bottom = new LinearLayout(this);
        bottom.setBackgroundColor(0x88000000);
        bottom.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 28));
        fav = addBottom("♡", v -> {
            boolean on = !Library.isFav(this, current().file);
            Actions.favourite(this, Collections.singletonList(current()), on);
            title();
        });
        addBottom("Edit", v -> {
            MediaRepo.Media m = current();
            if (needsFile(m)) return;
            startActivityForResult(new android.content.Intent(this, m.video ? TrimActivity.class : EditorActivity.class)
                    .putExtra("path", m.file.getPath()), 77);
        });
        addBottom("Draw", v -> {                             // S Pen or finger, straight into the drawing tools
            MediaRepo.Media m = current();
            if (needsFile(m)) return;
            if (m.video) { Toast.makeText(this, "Drawing works on photos", Toast.LENGTH_SHORT).show(); return; }
            startActivityForResult(new android.content.Intent(this, EditorActivity.class)
                    .putExtra("path", m.file.getPath()).putExtra("tab", "Draw"), 77);
        });
        addBottom("Share", v -> Actions.share(this, Collections.singletonList(current())));
        addBottom("Delete", v -> Actions.confirmDelete(this, Collections.singletonList(current()), this::removeCurrent));
        TextView more = addBottom("⋮", null);
        more.setOnClickListener(v -> moreMenu(more));
        root.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        setContentView(root);

        pager.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
            @Override public void onPageSelected(int pos) { title(); }
        });
        pager.setCurrentItem(Math.max(0, Math.min(getIntent().getIntExtra("index", 0), items.size() - 1)), false);
        title();
        if (getIntent().getBooleanExtra("slideshow", false)) setSlideshow(true);
    }

    private TextView white(TextView t) { t.setTextColor(Color.WHITE); return t; }

    private TextView addBottom(String s, View.OnClickListener l) {
        TextView t = white(Ui.action(this, s, l));
        bottom.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        return t;
    }

    private void moreMenu(View anchor) {
        MediaRepo.Media m = current();
        android.widget.PopupMenu pm = new android.widget.PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, "Details");
        if (!m.video) {
            pm.getMenu().add(0, 2, 1, "Rotate left");
            pm.getMenu().add(0, 3, 2, "Rotate right");
        }
        pm.getMenu().add(0, 4, 3, "Rename");
        pm.getMenu().add(0, 5, 4, "Move to album");
        pm.getMenu().add(0, 6, 5, "Copy to album");
        if (!m.video) pm.getMenu().add(0, 7, 6, "Set as wallpaper / contact photo");
        pm.getMenu().add(0, 8, 7, "Open with…");
        pm.getMenu().add(0, 10, 7, "Edit in another app…");
        pm.getMenu().add(0, 9, 8, slideshow ? "Stop slideshow" : "Slideshow");
        if (!locked) {
            pm.getMenu().add(0, 11, 4, "Tags and note…");
            pm.getMenu().add(0, 12, 6, "Move to Locked album");
        }
        dev.photosync.app.Offload store = dev.photosync.app.Offload.get(this);
        if (m.cloud()) pm.getMenu().add(0, 13, 0, "⬇ Keep on this device");
        else pm.getMenu().add(0, 15, 0, store.pinned(m.file) ? "Remove offline pin" : "Pin for offline viewing");
        if (!m.video && !m.cloud()) pm.getMenu().add(0, 14, 9, "Use as album icon");
        pm.setOnMenuItemClickListener(it -> {
            int id = it.getItemId();
            if (m.cloud() && (id == 2 || id == 3 || id == 4 || id == 6 || id == 7 || id == 8 || id == 10 || id == 12)) { needsFile(m); return true; }
            switch (id) {
                case 13: keepOnDevice(); break;
                case 15:
                    store.pin(m.file, !store.pinned(m.file));
                    Toast.makeText(this, store.pinned(m.file) ? "Pinned offline" : "Offline pin removed", Toast.LENGTH_SHORT).show();
                    break;
                case 14:
                    AlbumStyle.useAsIcon(this, m);
                    Toast.makeText(this, "Now the icon of " + m.file.getParentFile().getName(), Toast.LENGTH_SHORT).show();
                    break;
                case 1: details(); break;
                case 2: case 3:
                    if (Actions.rotate(this, m, it.getItemId() == 3)) {
                        Thumbs.clear();
                        pager.getAdapter().notifyItemChanged(pager.getCurrentItem());
                    }
                    break;
                case 4: Actions.rename(this, m, () -> refreshCurrent(m)); break;
                case 5: Actions.chooseAlbum(this, Collections.singletonList(m),
                        MediaRepo.albums(this, MediaRepo.load(this)), false, () -> refreshCurrent(m)); break;
                case 6: Actions.chooseAlbum(this, Collections.singletonList(m),
                        MediaRepo.albums(this, MediaRepo.load(this)), true, () -> {}); break;
                case 7: Actions.setAs(this, m); break;
                case 8: Actions.openWith(this, m); break;
                case 9: setSlideshow(!slideshow); break;
                case 10: Actions.edit(this, m); break;
                case 11: tagsAndNote(); break;
                case 12: Locked.moveIn(this, Collections.singletonList(m), () -> refreshCurrent(m)); break;
            }
            return true;
        });
        pm.show();
    }

    /** Online-only photos must come back to the device for this. */
    private boolean needsFile(MediaRepo.Media m) {
        if (!m.cloud()) return false;
        Toast.makeText(this, "This one is online only. Tap ☁ at the top to keep it on the device first.", Toast.LENGTH_LONG).show();
        return true;
    }

    /** Brings an online-only photo back onto the device, where it was. */
    private void keepOnDevice() {
        MediaRepo.Media m = current();
        dev.photosync.app.Offload off = dev.photosync.app.Offload.get(this);
        String sp = Actions.syncPath(this, m.file);
        dev.photosync.app.Offload.Row r = sp == null ? null : off.row(sp);
        if (r == null) return;
        cloud.setText("⬇ Downloading…");
        io.execute(() -> {
            String err = null;
            try { Actions.lastDest = off.restore(r, m.file); off.pin(m.file, true); } catch (Exception e) { err = e.getMessage(); }
            String e = err;
            main.post(() -> {
                if (e != null) { Toast.makeText(this, "Couldn't download: " + e, Toast.LENGTH_LONG).show(); title(); return; }
                android.media.MediaScannerConnection.scanFile(this, new String[]{m.file.getPath()}, null, null);
                Toast.makeText(this, "Saved on this device", Toast.LENGTH_SHORT).show();
                refreshCurrent(m);
            });
        });
    }

    @Override protected void onStart() {
        super.onStart();
        if (locked && !Locked.isOpen()) finish();          // locked again while away: back to the unlock screen
    }

    @Override protected void onStop() {
        if (locked) Locked.left();
        super.onStop();
    }

    /** Tags (comma separated) and a free-text note; both are searchable. */
    private void tagsAndNote() {
        MediaRepo.Media m = current();
        dev.photosync.app.analysis.AnalysisDb adb = dev.photosync.app.analysis.AnalysisDb.get(this);
        String path = m.file.getPath();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 20);
        box.setPadding(pad, Ui.dp(this, 8), pad, 0);
        android.widget.EditText tags = new android.widget.EditText(this);
        tags.setHint("Tags, separated by commas (e.g. holiday, grandma)");
        tags.setText(String.join(", ", adb.tagsOf(path)));
        android.widget.EditText note = new android.widget.EditText(this);
        note.setHint("Note");
        note.setMinLines(2);
        note.setText(adb.noteOf(path));
        box.addView(tags);
        box.addView(note);
        List<String> known = adb.allTags();
        if (!known.isEmpty()) {
            TextView hint = Ui.label(this, "Used before: " + String.join(", ", known.subList(0, Math.min(15, known.size()))),
                    12, Ui.sub(this), false);
            hint.setOnClickListener(v -> {
                String[] arr = known.toArray(new String[0]);
                new AlertDialog.Builder(this).setItems(arr, (d, w) -> {
                    String cur = tags.getText().toString().trim();
                    tags.setText(cur.isEmpty() ? arr[w] : cur + ", " + arr[w]);
                }).show();
            });
            box.addView(hint);
        }
        new AlertDialog.Builder(this).setTitle("Tags and note").setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (d, w) -> {
                    List<String> t = new ArrayList<>();
                    for (String x : tags.getText().toString().split(",")) if (!x.trim().isEmpty()) t.add(x.trim());
                    adb.setTags(path, t);
                    adb.setNote(path, note.getText().toString().trim());
                    Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show();
                }).show();
    }

    @Override protected void onActivityResult(int req, int res, android.content.Intent data) {
        super.onActivityResult(req, res, data);
        if (req == 77 && res == RESULT_OK && !items.isEmpty()) {
            MediaRepo.Media m = current();
            if (!m.file.exists()) refreshCurrent(m);           // replaced: show the edited picture
            else { Thumbs.clear(); pager.getAdapter().notifyItemChanged(pager.getCurrentItem()); }
        }
    }

    /** After a rename or move: show the same picture under its new name/album. */
    private void refreshCurrent(MediaRepo.Media old) {
        int i = pager.getCurrentItem();
        io.execute(() -> {
            List<MediaRepo.Media> fresh = MediaRepo.load(this);
            main.post(() -> {
                MediaRepo.Media found = null;
                for (MediaRepo.Media f : fresh) if (f.file.equals(Actions.lastDest)) { found = f; break; }
                if (found != null && i < items.size()) { items.set(i, found); pager.getAdapter().notifyItemChanged(i); title(); }
                else removeCurrent();
            });
        });
    }

    // ------------------------------------------------------------------ slideshow
    private boolean slideshow;
    private final Runnable next = new Runnable() {
        @Override public void run() {
            if (!slideshow) return;
            int n = pager.getCurrentItem() + 1;
            if (n >= items.size()) { setSlideshow(false); return; }
            pager.setCurrentItem(n, true);
            main.postDelayed(this, 3500);
        }
    };

    private void setSlideshow(boolean on) {
        slideshow = on;
        main.removeCallbacks(next);
        getWindow().getDecorView().setKeepScreenOn(on);
        if (on) {
            if (chrome) toggleChrome();
            main.postDelayed(next, 3500);
            Toast.makeText(this, "Slideshow - tap to stop", Toast.LENGTH_SHORT).show();
        }
    }

    private MediaRepo.Media current() { return items.get(pager.getCurrentItem()); }

    private void title() {
        if (items.isEmpty()) return;
        when.setText(new SimpleDateFormat("d MMM yyyy  HH:mm", Locale.getDefault()).format(new Date(current().date)));
        boolean on = Library.isFav(this, current().file);
        fav.setText(on ? "♥" : "♡");
        fav.setTextColor(on ? 0xFFFF5A6E : Color.WHITE);
        SyncStatus.State st = SyncStatus.of(this, current().file);
        if (current().cloud()) {
            cloud.setVisibility(View.VISIBLE);
            cloud.setText("☁ Online only · ⬇ Keep on device");
            cloud.setBackground(Ui.pill(Ui.ACCENT, 999));
            return;
        }
        cloud.setVisibility(st == SyncStatus.State.NONE ? View.GONE : View.VISIBLE);
        boolean done = st == SyncStatus.State.DONE;
        cloud.setText(done ? "☁ ✓ Saved" : "☁ ↑ Waiting");
        cloud.setBackground(Ui.pill(done ? Ui.SYNC_GREEN : 0x66FFFFFF, 999));
        cloudInfo = done ? "Uploaded and saved on Google Drive / the NAS (every place you turned on)."
                : "Not uploaded everywhere yet. It goes up at the next sync.";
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
        dev.photosync.app.analysis.AnalysisDb adb = dev.photosync.app.analysis.AnalysisDb.get(this);
        List<String> names = adb.namesIn(m.file.getPath()), things = new ArrayList<>();
        for (String l : adb.labelsIn(m.file.getPath())) {
            String pl = adb.translate(l, "pl");
            things.add(pl.equalsIgnoreCase(l) ? l : l + " / " + pl);
        }
        List<String> places = adb.placesIn(m.file.getPath());
        if (!places.isEmpty()) s.append("\nPlace: ").append(String.join(", ", places.subList(0, Math.min(4, places.size()))));
        if (!names.isEmpty()) s.append("\nPeople: ").append(String.join(", ", names));
        if (!things.isEmpty()) s.append("\nFound: ").append(String.join(", ", things));
        List<String> tagList = adb.tagsOf(m.file.getPath());
        if (!tagList.isEmpty()) s.append("\nTags: ").append(String.join(", ", tagList));
        String noteText = adb.noteOf(m.file.getPath());
        if (noteText != null && !noteText.isEmpty()) s.append("\nNote: ").append(noteText);
        s.append("\nAlbum: ").append(m.file.getParentFile().getName());
        s.append("\nSynced as: ").append(String.valueOf(Actions.syncPath(this, m.file)));
        new AlertDialog.Builder(this).setTitle("Details").setMessage(s.toString()).setPositiveButton("OK", null).show();
    }

    @Override protected void onDestroy() {
        main.removeCallbacks(next);
        io.shutdownNow();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ pages
    private class Pages extends RecyclerView.Adapter<Pages.H> {
        class H extends RecyclerView.ViewHolder {
            final FrameLayout box;
            final ZoomImageView img;
            final TextView play, motion;
            VideoView video;
            MediaRepo.Media m;
            long motionAt = -1;
            H(FrameLayout f) {
                super(f);
                box = f;
                img = new ZoomImageView(ViewerActivity.this);
                img.setOnTap(() -> { if (slideshow) setSlideshow(false); else toggleChrome(); });
                f.addView(img, new FrameLayout.LayoutParams(-1, -1));
                play = Ui.label(ViewerActivity.this, "▶", 34, Color.WHITE, true);
                play.setGravity(Gravity.CENTER);
                play.setBackground(Ui.pill(0x99000000, 999));
                int s = Ui.dp(ViewerActivity.this, 76);
                f.addView(play, new FrameLayout.LayoutParams(s, s, Gravity.CENTER));
                play.setOnClickListener(v -> startVideo());
                motion = Ui.label(ViewerActivity.this, "◉ Motion", 14, Color.WHITE, true);
                motion.setBackground(Ui.pill(0x99000000, 999));
                motion.setPadding(Ui.dp(ViewerActivity.this, 14), Ui.dp(ViewerActivity.this, 8), Ui.dp(ViewerActivity.this, 14), Ui.dp(ViewerActivity.this, 8));
                FrameLayout.LayoutParams mp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
                mp.setMargins(0, Ui.dp(ViewerActivity.this, 90), Ui.dp(ViewerActivity.this, 14), 0);
                f.addView(motion, mp);
                motion.setVisibility(View.GONE);
                motion.setOnClickListener(v -> playMotion());
            }

            /** Videos open in the full player (speed, frame by frame, save frame). */
            void startVideo() {
                if (m.cloud()) {
                    String path = Actions.syncPath(ViewerActivity.this, m.file);
                    dev.photosync.app.Offload.Row row = path == null ? null :
                            dev.photosync.app.Offload.get(ViewerActivity.this).row(path);
                    if (row != null && row.nasId != null && dev.photosync.app.Prefs.nasOn(ViewerActivity.this)) {
                        startActivity(new android.content.Intent(ViewerActivity.this, PlayerActivity.class)
                                .putExtra("nasVideo", path));
                        return;
                    }
                    Actions.withFiles(ViewerActivity.this, java.util.Collections.singletonList(m), got ->
                            startActivity(new android.content.Intent(ViewerActivity.this, PlayerActivity.class)
                                    .setData(got.get(0).uri).putExtra("path", got.get(0).file.getPath())));
                    return;
                }
                startActivity(new android.content.Intent(ViewerActivity.this, PlayerActivity.class)
                        .setData(m.uri).putExtra("path", m.file.getPath()));
            }

            void playMotion() {
                MediaRepo.Media cur = m;
                long at = motionAt;
                io.execute(() -> {
                    java.io.File clip = MotionPhoto.extract(ViewerActivity.this, cur.file, at);
                    main.post(() -> {
                        if (clip == null) { Toast.makeText(ViewerActivity.this, "Can't play this motion photo", Toast.LENGTH_SHORT).show(); return; }
                        startActivity(new android.content.Intent(ViewerActivity.this, PlayerActivity.class)
                                .putExtra("path", clip.getPath()).putExtra("loop", true)
                                .putExtra("saveDir", cur.file.getParent()));
                    });
                });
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
            h.motion.setVisibility(View.GONE);
            h.motionAt = -1;
            if (m.cloud()) {                        // online only: preview now, full photo from the cloud
                showCloud(h, m);
                return;
            }
            if (!m.video) io.execute(() -> {
                long at = MotionPhoto.find(m.file);
                main.post(() -> { if (m == h.m && at > 0) { h.motionAt = at; h.motion.setVisibility(View.VISIBLE); } });
            });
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

        private void showCloud(H h, MediaRepo.Media m) {
            int max = Math.max(getResources().getDisplayMetrics().widthPixels, getResources().getDisplayMetrics().heightPixels) * 2;
            io.execute(() -> {
                Bitmap pv = android.graphics.BitmapFactory.decodeFile(m.preview.getPath());
                main.post(() -> { if (m.uri.equals(h.img.getTag()) && pv != null) h.img.setImageBitmap(pv); });
                if (m.video) return;
                try {
                    dev.photosync.app.Offload off = dev.photosync.app.Offload.get(ViewerActivity.this);
                    dev.photosync.app.Offload.Row r = off.row(Actions.syncPath(ViewerActivity.this, m.file));
                    if (r == null) return;
                    java.io.File full = off.cached(r);
                    Bitmap bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(full), (d, info, src) -> {
                        int w = info.getSize().getWidth(), hh = info.getSize().getHeight();
                        float f = Math.min(1f, (float) max / Math.max(w, hh));
                        if (f < 1f) d.setTargetSize(Math.max(1, Math.round(w * f)), Math.max(1, Math.round(hh * f)));
                    });
                    main.post(() -> { if (m.uri.equals(h.img.getTag()) && bmp != null) h.img.setImageBitmap(bmp); });
                } catch (Exception ignored) { /* offline: the preview stays */ }
            });
        }

        @Override public void onViewRecycled(@NonNull H h) { h.stopVideo(); }

        @Override public int getItemCount() { return items.size(); }
    }
}
