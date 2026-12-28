package dev.photosync.app.gallery;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.*;

import dev.photosync.app.Prefs;
import dev.photosync.app.SyncSettingsActivity;
import dev.photosync.app.SyncWorker;

/**
 * Home screen. A side menu on the left (☰ shows or hides it) with Pictures, Videos,
 * Favourites, Recent, Albums, Hidden albums, Recycle bin and Sync. On tablets the menu
 * sits next to the photos; on phones it slides over them.
 */
public class GalleryActivity extends GridScreen implements AlbumGrid.Listener, PeopleGrid.Listener {
    enum Section { PICTURES, VIDEOS, FAVOURITES, RECENT, ALBUMS, PEOPLE, HIDDEN, SEARCH }

    private static final String[] NAMES = {"Pictures", "Videos", "Favourites", "Recently added", "Albums", "People", "Hidden albums", "Search"};
    private PeopleGrid peopleGrid;
    private Section section = Section.PICTURES, beforeSearch = Section.PICTURES;
    private GalleryGrid photos;
    private AlbumGrid albumGrid;
    private LinearLayout panel, panelItems;
    private View scrim;
    private boolean docked;
    private EditText search;
    private String query = "";
    private TextView panelStatus, deletionBanner;
    private boolean foreground;
    private AlertDialog deletionDialog;

    private void updateDeletionWarning() {
        if (deletionBanner == null) return;
        boolean pending = SyncWorker.hasPendingDeletes(this);
        deletionBanner.setVisibility(pending ? View.VISIBLE : View.GONE);
        if (foreground && pending && dev.photosync.app.DeletionReview.hasUnseen(this)
                && (deletionDialog == null || !deletionDialog.isShowing()))
            deletionDialog = dev.photosync.app.DeletionReview.show(this, true);
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        photos = new GalleryGrid(this, true, this);
        albumGrid = new AlbumGrid(this, this);
        peopleGrid = new PeopleGrid(this, this);
        if (b != null) section = Section.values()[b.getInt("section", 0)];
        if (section == Section.SEARCH) section = Section.PICTURES;

        // ☰ in front of the title
        TextView burger = Ui.action(this, "☰", v -> togglePanel());
        burger.setTextSize(22);
        bar.addView(burger, 0);
        bar.setPadding(Ui.dp(this, 4), bar.getPaddingTop(), bar.getPaddingRight(), bar.getPaddingBottom());

        deletionBanner = Ui.label(this, "⚠  Deletion approval required — tap to review", 14, 0xFFFFFFFF, true);
        deletionBanner.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12));
        deletionBanner.setBackgroundColor(0xFFB3261E);
        deletionBanner.setVisibility(View.GONE);
        deletionBanner.setOnClickListener(v -> {
            if (deletionDialog == null || !deletionDialog.isShowing())
                deletionDialog = dev.photosync.app.DeletionReview.show(this, false);
        });
        root.addView(deletionBanner, 1, new LinearLayout.LayoutParams(-1, -2));
        buildPanel();
        ((ViewGroup) root.getParent()).removeView(root);
        root.setFitsSystemWindows(false);
        FrameLayout shell = new FrameLayout(this);
        shell.setFitsSystemWindows(true);
        shell.setBackgroundColor(Ui.bg(this));
        LinearLayout row = new LinearLayout(this);
        docked = getResources().getConfiguration().smallestScreenWidthDp >= 600;
        if (docked) {
            row.addView(panel, new LinearLayout.LayoutParams(Ui.dp(this, 250), -1));
            row.addView(root, new LinearLayout.LayoutParams(0, -1, 1));
            shell.addView(row, new FrameLayout.LayoutParams(-1, -1));
            panel.setVisibility(Prefs.get(this).getBoolean("panel_open", true) ? View.VISIBLE : View.GONE);
        } else {
            row.addView(root, new LinearLayout.LayoutParams(-1, -1));
            shell.addView(row, new FrameLayout.LayoutParams(-1, -1));
            scrim = new View(this);
            scrim.setBackgroundColor(0x88000000);
            scrim.setVisibility(View.GONE);
            scrim.setOnClickListener(v -> togglePanel());
            shell.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
            panel.setElevation(Ui.dp(this, 12));
            panel.setVisibility(View.GONE);
            shell.addView(panel, new FrameLayout.LayoutParams(Ui.dp(this, 280), -1, Gravity.START));
        }
        setContentView(shell);
        Actions.purgeOld(this);
        render();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("section", section.ordinal());
    }

    // ------------------------------------------------------------------ side menu
    private void buildPanel() {
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(Ui.bar(this));
        panel.setClickable(true);
        TextView app = Ui.label(this, "PhotoSync", 22, Ui.text(this), true);
        app.setPadding(Ui.dp(this, 24), Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 12));
        panel.addView(app);
        panelItems = new LinearLayout(this);
        panelItems.setOrientation(LinearLayout.VERTICAL);
        ScrollView sv = new ScrollView(this);
        sv.addView(panelItems);
        panel.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));
        panelStatus = Ui.label(this, "", 12, Ui.sub(this), false);
        panelStatus.setPadding(Ui.dp(this, 24), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 16));
        panelStatus.setOnClickListener(v -> startActivity(new Intent(this, SyncSettingsActivity.class)));
        panel.addView(panelStatus);
    }

    private void fillPanel() {
        panelItems.removeAllViews();
        List<MediaRepo.Media> vis = Library.visible(this, all);
        int videos = 0;
        for (MediaRepo.Media m : vis) if (m.video) videos++;
        int people = dev.photosync.app.analysis.AnalyzeWorker.on(this) ? People.visible(this, false).size() : 0;
        int[] counts = {vis.size(), videos, Library.favourites(this, vis).size(), recent(vis).size(),
                visibleAlbums().size(), people, hiddenAlbums().size()};
        for (int i = 0; i < 7; i++) {
            Section s = Section.values()[i];
            if (s == Section.HIDDEN && counts[i] == 0 && section != Section.HIDDEN) continue;
            String count = s == Section.PEOPLE && !dev.photosync.app.analysis.AnalyzeWorker.on(this) ? "" : String.valueOf(counts[i]);
            panelItems.addView(item(NAMES[i], count, section == s, v -> go(s)));
        }
        View line = new View(this);
        line.setBackgroundColor(Ui.dark(this) ? 0x22FFFFFF : 0x22000000);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, Ui.dp(this, 1));
        lp.setMargins(Ui.dp(this, 20), Ui.dp(this, 10), Ui.dp(this, 20), Ui.dp(this, 10));
        panelItems.addView(line, lp);
        List<String> shots = new ArrayList<>();
        for (MediaRepo.Media m : vis) if (Cleanup.isScreenshot(m)) shots.add(m.file.getPath());
        if (!shots.isEmpty()) panelItems.addView(item("Screenshots", String.valueOf(shots.size()), false,
                v -> { closeOverlay(); MediaListActivity.open(this, "Screenshots", shots); }));
        panelItems.addView(item("Locked album", "🔒", false,
                v -> { closeOverlay(); startActivity(new Intent(this, LockedActivity.class)); }));
        panelItems.addView(item("Clean up", "", false,
                v -> { closeOverlay(); startActivity(new Intent(this, CleanupActivity.class)); }));
        panelItems.addView(item("Map", "", false,
                v -> { closeOverlay(); startActivity(new Intent(this, MapActivity.class)); }));
        panelItems.addView(item("Recycle bin", String.valueOf(Actions.trashed().size()), false,
                v -> { closeOverlay(); startActivity(new Intent(this, TrashActivity.class)); }));
        panelItems.addView(item("Sync and settings", "", false,
                v -> { closeOverlay(); startActivity(new Intent(this, SyncSettingsActivity.class)); }));
        String version = "";
        try { version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) {}
        this.version = version;
        showStatus();
    }

    private String version = "";

    /** Bottom-left: live progress while syncing ("NAS: uploading 3 of 40 · 12 MB of 300 MB"), else the last result. */
    private void showStatus() {
        if (panelStatus == null) return;
        String prog = Prefs.get(this).getString("progress", "");
        boolean fresh = System.currentTimeMillis() - Prefs.get(this).getLong("progress_at", 0) < 15 * 60_000;
        if (!prog.isEmpty() && fresh) {           // (an old line left by a sync that was stopped is ignored)
            panelStatus.setText("⟳ " + prog + "\n\nVersion " + version);
            panelStatus.setTextColor(0xFF4C8DFF);
            return;
        }
        String st = Prefs.get(this).getString("status", "Not synced yet");
        boolean bad = st.contains("failed") || st.contains("paused") || st.contains("needs");
        panelStatus.setText((bad ? "⚠ " : "") + st + "\n\nVersion " + version);
        panelStatus.setTextColor(bad ? 0xFFE5484D : Ui.sub(this));
    }

    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener statusListener = (sp, key) -> {
        if ("progress".equals(key) || "status".equals(key)) runOnUiThread(this::showStatus);
        if (SharedAlbumStyles.KEY.equals(key)) runOnUiThread(this::render);
        if (key != null && key.startsWith("delete_pending_")) deletionBanner.post(this::updateDeletionWarning);
    };

    @Override protected void onPause() {
        foreground = false;
        Prefs.get(this).unregisterOnSharedPreferenceChangeListener(statusListener);
        super.onPause();
    }

    private static final Map<String, String> ICONS = new HashMap<>();
    static {
        String[][] m = {{"Pictures", "🖼"}, {"Videos", "🎬"}, {"Favourites", "♥"}, {"Recently added", "🕘"}, {"Albums", "📁"},
                {"People", "👤"}, {"Hidden albums", "🙈"}, {"Hidden", "🙈"}, {"Search", "🔍"}, {"Screenshots", "📱"},
                {"Locked album", "🔒"}, {"Clean up", "🧹"}, {"Map", "🗺"}, {"Recycle bin", "🗑"}, {"Sync and settings", "⚙"}};
        for (String[] x : m) ICONS.put(x[0], x[1]);
    }

    private View item(String name, String count, boolean on, View.OnClickListener l) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(Ui.dp(this, 14), Ui.dp(this, 11), Ui.dp(this, 16), Ui.dp(this, 11));
        r.setBackground(Ui.pressable(this, on ? Ui.tint(this) : 0, Ui.dp(this, 24)));
        String ic = ICONS.get(name);
        TextView icon = Ui.label(this, ic == null ? "•" : ic, 17, on ? Ui.ACCENT : Ui.text(this), false);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(Ui.pill(on ? Ui.ACCENT & 0x40FFFFFF : (Ui.dark(this) ? 0x14FFFFFF : 0x0F000000), Ui.dp(this, 10)));
        int is = Ui.dp(this, 34);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(is, is);
        ip.setMargins(0, 0, Ui.dp(this, 14), 0);
        r.addView(icon, ip);
        TextView n = Ui.label(this, name, 16, on ? Ui.ACCENT : Ui.text(this), true);
        r.addView(n, new LinearLayout.LayoutParams(0, -2, 1));
        if (!count.isEmpty()) {
            TextView cnt = Ui.label(this, count, 12, on ? Ui.ACCENT : Ui.sub(this), true);
            cnt.setPadding(Ui.dp(this, 8), Ui.dp(this, 2), Ui.dp(this, 8), Ui.dp(this, 2));
            cnt.setBackground(Ui.pill(Ui.dark(this) ? 0x14FFFFFF : 0x0F000000, Ui.dp(this, 999)));
            r.addView(cnt);
        }
        r.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(Ui.dp(this, 8), Ui.dp(this, 1), Ui.dp(this, 8), Ui.dp(this, 1));
        r.setLayoutParams(lp);
        return r;
    }

    private void togglePanel() {
        boolean open = panel.getVisibility() != View.VISIBLE;
        panel.setVisibility(open ? View.VISIBLE : View.GONE);
        if (docked) Prefs.get(this).edit().putBoolean("panel_open", open).apply();
        else scrim.setVisibility(open ? View.VISIBLE : View.GONE);
        if (open) fillPanel();
    }

    private void closeOverlay() {
        if (!docked && panel.getVisibility() == View.VISIBLE) togglePanel();
    }

    private void go(Section s) {
        if (photos.selecting()) photos.endSelection();
        if (section == Section.SEARCH && s != Section.SEARCH) closeSearch(false);
        section = s;
        closeOverlay();
        render();
    }

    // ------------------------------------------------------------------ content
    private List<MediaRepo.Media> recent(List<MediaRepo.Media> vis) {
        long since = System.currentTimeMillis() - 30L * 24 * 3600 * 1000;
        List<MediaRepo.Media> out = new ArrayList<>();
        for (MediaRepo.Media m : vis) if (m.added >= since) out.add(m);
        out.sort((a, b) -> Long.compare(b.added, a.added));
        return out;
    }

    private List<MediaRepo.Album> visibleAlbums() {
        List<MediaRepo.Album> out = new ArrayList<>();
        for (MediaRepo.Album a : MediaRepo.albums(this, all)) if (!Library.isHidden(this, a.dir)) out.add(a);
        return Library.sorted(this, out);
    }

    private List<MediaRepo.Album> hiddenAlbums() {
        List<MediaRepo.Album> out = new ArrayList<>();
        for (MediaRepo.Album a : MediaRepo.albums(this, all)) if (Library.isHidden(this, a.dir)) out.add(a);
        return Library.sorted(this, out);
    }

    private List<MediaRepo.Media> mediaFor(Section s) {
        List<MediaRepo.Media> vis = Library.visible(this, all), out = new ArrayList<>();
        switch (s) {
            case VIDEOS: for (MediaRepo.Media m : vis) if (m.video) out.add(m); return out;
            case FAVOURITES: return Library.favourites(this, vis);
            case RECENT: return recent(vis);
            case SEARCH: {
                String q = dev.photosync.app.analysis.AnalysisDb.norm(query);
                if (q.isEmpty()) return out;
                // things ("dog"/"pies"), people's names, places ("Egypt", "rzeszow"), file and album names
                Set<String> found = dev.photosync.app.analysis.AnalysisDb.get(this).search(q);
                for (MediaRepo.Media m : all)
                    if (found.contains(m.file.getPath())
                            || dev.photosync.app.analysis.AnalysisDb.norm(m.name).contains(q)
                            || dev.photosync.app.analysis.AnalysisDb.norm(m.file.getParentFile().getName()).contains(q)) out.add(m);
                return out;
            }
            default: return vis;
        }
    }

    private boolean albumsSection() { return section == Section.ALBUMS || section == Section.HIDDEN; }

    private boolean mediaSection() { return !albumsSection() && section != Section.PEOPLE; }

    private void render() {
        if (content == null || photos == null) return;
        content.removeAllViews();
        if (!Environment.isExternalStorageManager()) {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER);
            box.addView(empty("PhotoSync needs access to your photos and videos to show and sync them."));
            TextView go = Ui.action(this, "Allow access", v -> startActivity(new Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName()))));
            go.setTextColor(Ui.ACCENT);
            box.addView(go);
            content.addView(box, new FrameLayout.LayoutParams(-1, -1));
        } else if (loaded) {
            if (section == Section.PEOPLE) {
                renderPeople();
            } else if (albumsSection()) {
                List<MediaRepo.Album> list = section == Section.HIDDEN ? hiddenAlbums() : visibleAlbums();
                albumGrid.setAlbums(list);
                content.addView(list.isEmpty() ? empty(section == Section.HIDDEN ? "No hidden albums."
                        : "No albums yet.") : albumGrid.container, new FrameLayout.LayoutParams(-1, -1));
            } else {
                List<MediaRepo.Media> list = section == Section.RECENT ? mediaFor(section)
                        : Library.sortedMedia(this, mediaFor(section));
                photos.setItems(list, section == Section.RECENT);
                String none = section == Section.FAVOURITES ? "No favourites yet. Tap ♡ when viewing a picture."
                        : section == Section.SEARCH ? (query.trim().isEmpty() ? searchHint() : "Nothing found.")
                        : section == Section.RECENT ? "No pictures or videos added in the last 30 days."
                        : section == Section.VIDEOS ? "No videos." : "No pictures or videos yet.";
                android.view.View body = list.isEmpty() ? empty(none) : photos.container;
                if (section == Section.SEARCH) {
                    LinearLayout col = new LinearLayout(this);
                    col.setOrientation(LinearLayout.VERTICAL);
                    col.addView(suggestions());
                    col.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
                    body = col;
                }
                content.addView(body, new FrameLayout.LayoutParams(-1, -1));
            }
        }
        normalBar();
        if (panel != null && panel.getVisibility() == View.VISIBLE) fillPanel();
    }

    // ------------------------------------------------------------------ people and things
    private void renderPeople() {
        if (!dev.photosync.app.analysis.AnalyzeWorker.on(this)) {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER);
            box.addView(empty("Find the people in your photos, things like dogs, cars or beaches, and where photos were "
                    + "taken, so you can name people and search in Polish or English.\n\nEverything happens on this device. Nothing is uploaded, and face data "
                    + "is not synced to your PC, Google Drive or the NAS."));
            TextView on = Ui.action(this, "Turn on", v -> {
                dev.photosync.app.analysis.AnalyzeWorker.setOn(this, true);
                Toast.makeText(this, "Looking through your photos in the background…", Toast.LENGTH_LONG).show();
                render();
            });
            on.setTextColor(Ui.ACCENT);
            box.addView(on);
            content.addView(box, new FrameLayout.LayoutParams(-1, -1));
            return;
        }
        List<dev.photosync.app.analysis.AnalysisDb.Person> list = People.visible(this, false);
        peopleGrid.setPeople(list);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView prog = Ui.label(this, dev.photosync.app.analysis.AnalyzeWorker.progress(this), 12, Ui.sub(this), false);
        prog.setPadding(Ui.dp(this, 20), 0, Ui.dp(this, 20), Ui.dp(this, 6));
        col.addView(prog);
        col.addView(list.isEmpty() ? empty("No people found yet. This fills in while PhotoSync looks through your photos.")
                : peopleGrid.container, new LinearLayout.LayoutParams(-1, 0, 1));
        content.addView(col, new FrameLayout.LayoutParams(-1, -1));
    }

    @Override public void openPerson(dev.photosync.app.analysis.AnalysisDb.Person p) {
        startActivity(new Intent(this, PersonActivity.class).putExtra("person", p.id));
    }

    @Override public void personMenu(dev.photosync.app.analysis.AnalysisDb.Person p) { People.menu(this, p, this::render); }

    private String searchHint() {
        return dev.photosync.app.analysis.AnalyzeWorker.on(this)
                ? "Search for things (dog / pies, beach / plaża…), people's names, places (Egypt, Rzeszów), files or albums."
                : "Search file or album names.\n\nTo search for things, people and places, turn on People in the menu.";
    }

    /** Tappable suggestions: named people and the most common things found. */
    private android.view.View suggestions() {
        LinearLayout row = new LinearLayout(this);
        row.setPadding(Ui.dp(this, 12), Ui.dp(this, 4), Ui.dp(this, 12), Ui.dp(this, 8));
        List<String> words = new ArrayList<>();
        if (dev.photosync.app.analysis.AnalyzeWorker.on(this)) {
            for (dev.photosync.app.analysis.AnalysisDb.Person p : People.visible(this, false))
                if (p.name != null && !p.name.isEmpty()) words.add(p.name);
            dev.photosync.app.analysis.AnalysisDb adb = dev.photosync.app.analysis.AnalysisDb.get(this);
            words.addAll(adb.topPlaces(8));
            for (String l : adb.topLabels(20)) words.add(adb.translate(l, "pl"));
        }
        for (String w : words) {
            TextView chip = Ui.label(this, w, 14, Ui.text(this), false);
            chip.setBackground(Ui.pill(Ui.placeholder(this), Ui.dp(this, 16)));
            chip.setPadding(Ui.dp(this, 14), Ui.dp(this, 7), Ui.dp(this, 14), Ui.dp(this, 7));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(0, 0, Ui.dp(this, 8), 0);
            chip.setOnClickListener(v -> { if (search != null) { search.setText(w); search.setSelection(w.length()); } });
            row.addView(chip, lp);
        }
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.addView(row);
        if (words.isEmpty()) hs.setVisibility(android.view.View.GONE);
        return hs;
    }

    @Override protected GalleryGrid grid() { return photos; }

    @Override protected void show(List<MediaRepo.Media> fresh) { render(); }

    @Override protected void onResume() {
        super.onResume();
        Prefs.get(this).registerOnSharedPreferenceChangeListener(statusListener);
        foreground = true;
        deletionBanner.post(this::updateDeletionWarning);
        showStatus();
        SyncWorker.onAppOpened(this);
        render();
    }

    // ------------------------------------------------------------------ title bar
    @Override protected void normalBar() {
        if (photos == null || photos.selecting()) return;
        title.setText(NAMES[section.ordinal()]);
        title.setTextSize(24);
        actions.removeAllViews();
        if (section == Section.SEARCH) {
            actions.addView(Ui.action(this, "✕", v -> closeSearch(true)));
            return;
        }
        if (section != Section.PEOPLE && getResources().getConfiguration().screenWidthDp >= 600) { // size: this device only (phones: pinch)
            boolean alb = albumsSection();
            View slider = Ui.sizeSlider(this, alb ? albumGrid.size() : photos.size(), GalleryGrid.SIZES.length,
                    v -> { if (albumsSection()) albumGrid.setSize(v); else photos.setSize(v); });
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, Ui.dp(this, 36));
            slp.setMargins(0, 0, Ui.dp(this, 6), 0);
            actions.addView(slider, slp);
        }
        actions.addView(Ui.action(this, "🔍", v -> openSearch()));
        actions.addView(Ui.action(this, "⟳", v -> {
            SyncWorker.runNow(this, false);
            Toast.makeText(this, "Syncing…", Toast.LENGTH_SHORT).show();
        }));
        TextView more = Ui.action(this, "⋮", null);
        more.setOnClickListener(v -> {
            PopupMenu pm = new PopupMenu(this, more);
            if (mediaSection()) {
                pm.getMenu().add(0, 1, 0, "Select");
                if (section != Section.RECENT) pm.getMenu().add(0, 9, 1, "Sort pictures…");
                pm.getMenu().add(0, 10, 1, "Group by…");
                pm.getMenu().add(0, 5, 1, "Slideshow");
            } else if (albumsSection()) {
                pm.getMenu().add(0, 6, 1, "Sort albums…");
            } else if (dev.photosync.app.analysis.AnalyzeWorker.on(this)) {
                pm.getMenu().add(0, 7, 1, "Look for new photos now");
                pm.getMenu().add(0, 8, 1, "Hidden people");
            }
            if (section != Section.PEOPLE) pm.getMenu().add(0, 4, 2, "View size…");
            pm.getMenu().add(0, 2, 3, "Recycle bin");
            pm.getMenu().add(0, 3, 4, "Sync and settings");
            pm.setOnMenuItemClickListener(it -> {
                switch (it.getItemId()) {
                    case 1: photos.startSelection(); break;
                    case 2: startActivity(new Intent(this, TrashActivity.class)); break;
                    case 3: startActivity(new Intent(this, SyncSettingsActivity.class)); break;
                    case 4: chooseSize(); break;
                    case 5: slideshow(); break;
                    case 6: chooseSort(); break;
                    case 7: dev.photosync.app.analysis.AnalyzeWorker.scanNow(this);
                        Toast.makeText(this, "Looking for new photos…", Toast.LENGTH_SHORT).show(); break;
                    case 8: hiddenPeople(); break;
                    case 9: choose("Sort pictures", Library.PHOTO_SORTS, Library.photoSort(this), w -> Library.setPhotoSort(this, w)); break;
                    case 10: choose("Group by", Library.GROUPS, Library.group(this), w -> Library.setGroup(this, w)); break;
                }
                return true;
            });
            pm.show();
        });
        actions.addView(more);
        String st = Prefs.get(this).getString("status", "");
        if (st.contains("failed") || st.contains("paused") || st.contains("needs")) more.setTextColor(0xFFE5484D);
    }

    private void chooseSize() {
        boolean alb = albumsSection();
        String[] names = alb ? AlbumGrid.SIZE_NAMES : GalleryGrid.SIZE_NAMES;
        int cur = alb ? albumGrid.size() : photos.size();
        new AlertDialog.Builder(this).setTitle((alb ? "Album size" : "Picture size") + " (or pinch the grid)")
                .setSingleChoiceItems(names, cur, (d, which) -> {
                    if (alb) albumGrid.setSize(which); else photos.setSize(which);
                    d.dismiss();
                }).show();
    }

    interface Pick { void set(int which); }

    private void choose(String title, String[] options, int current, Pick pick) {
        new AlertDialog.Builder(this).setTitle(title).setSingleChoiceItems(options, current, (d, w) -> {
            pick.set(w);
            d.dismiss();
            render();
        }).show();
    }

    private void hiddenPeople() {
        List<dev.photosync.app.analysis.AnalysisDb.Person> hid = People.visible(this, true);
        if (hid.isEmpty()) { Toast.makeText(this, "No hidden people", Toast.LENGTH_SHORT).show(); return; }
        String[] names = new String[hid.size()];
        for (int i = 0; i < names.length; i++) names[i] = hid.get(i).label() + "  (" + hid.get(i).n + ")";
        new AlertDialog.Builder(this).setTitle("Tap to show again").setItems(names, (d, w) -> {
            dev.photosync.app.analysis.AnalysisDb.get(this).setHidden(hid.get(w).id, false);
            render();
        }).show();
    }

    private void chooseSort() {
        new AlertDialog.Builder(this).setTitle("Sort albums by")
                .setSingleChoiceItems(Library.SORTS, Library.sort(this), (d, which) -> {
                    Library.setSort(this, which);
                    d.dismiss();
                    render();
                }).show();
    }

    private void slideshow() {
        List<MediaRepo.Media> list = photos.items();
        if (list.isEmpty()) return;
        MediaRepo.viewing = new ArrayList<>(list);
        startActivity(new Intent(this, ViewerActivity.class).putExtra("index", 0).putExtra("slideshow", true));
    }

    // ------------------------------------------------------------------ search
    private void openSearch() {
        beforeSearch = section;
        section = Section.SEARCH;
        query = "";
        if (search == null) {
            search = new EditText(this);
            search.setHint("Search file or album name");
            search.setSingleLine(true);
            search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            search.setTextColor(Ui.text(this));
            search.setHintTextColor(Ui.sub(this));
            search.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                public void onTextChanged(CharSequence s, int a, int b, int c) {}
                public void afterTextChanged(Editable e) { query = e.toString(); if (section == Section.SEARCH) render(); }
            });
        }
        search.setText("");
        title.setVisibility(View.GONE);
        if (search.getParent() == null) bar.addView(search, bar.indexOfChild(title) + 1, new LinearLayout.LayoutParams(0, -2, 1));
        render();
        search.requestFocus();
        getSystemService(InputMethodManager.class).showSoftInput(search, InputMethodManager.SHOW_IMPLICIT);
    }

    private void closeSearch(boolean back) {
        if (search != null && search.getParent() != null) {
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(search.getWindowToken(), 0);
            bar.removeView(search);
        }
        title.setVisibility(View.VISIBLE);
        if (back) { section = beforeSearch; render(); }
    }

    @Override public void onBackPressed() {
        if (photos.selecting()) { photos.endSelection(); return; }
        if (!docked && panel.getVisibility() == View.VISIBLE) { togglePanel(); return; }
        if (section == Section.SEARCH) { closeSearch(true); return; }
        if (section != Section.PICTURES) { go(Section.PICTURES); return; }
        super.onBackPressed();
    }

    // ------------------------------------------------------------------ albums
    @Override public void openAlbum(MediaRepo.Album a) {
        startActivity(new Intent(this, AlbumActivity.class).putExtra("dir", a.dir.getPath()));
    }

    @Override public void albumMenu(MediaRepo.Album a) {
        boolean hidden = Library.isHidden(this, a.dir);
        String[] opts = {"Open", "Rename album", hidden ? "Show album again" : "Hide album", "Delete album (to Recycle bin)",
                "Colour and icon…"};
        new AlertDialog.Builder(this).setTitle(a.name).setItems(opts, (d, w) -> {
            switch (w) {
                case 0: openAlbum(a); break;
                case 1: Actions.renameAlbum(this, a, this::reload); break;
                case 2:
                    Library.setHidden(this, a.dir, !hidden);
                    Toast.makeText(this, hidden ? "Album shown again" : "Album hidden. Find it under Hidden albums.",
                            Toast.LENGTH_SHORT).show();
                    render();
                    break;
                case 3: Actions.deleteAlbum(this, a, this::reload); break;
                case 4: AlbumStyle.edit(this, a, this::render); break;
            }
        }).show();
    }
}
