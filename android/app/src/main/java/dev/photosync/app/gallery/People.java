package dev.photosync.app.gallery;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputType;
import android.widget.EditText;
import android.widget.Toast;

import java.util.*;

import dev.photosync.app.analysis.AnalysisDb;

/** Naming, merging and hiding people (dialogs shared by the screens). */
public final class People {
    private People() {}

    /** People worth showing: named ones, and unnamed groups with at least 2 photos. */
    public static List<AnalysisDb.Person> visible(Activity a, boolean hidden) {
        List<AnalysisDb.Person> out = new ArrayList<>();
        for (AnalysisDb.Person p : AnalysisDb.get(a).persons()) {
            if (p.hidden != hidden) continue;
            boolean named = p.name != null && !p.name.isEmpty();
            if (named || p.n >= 2) out.add(p);
        }
        return out;
    }

    public static void name(Activity a, AnalysisDb.Person p, Actions.Done done) {
        EditText e = new EditText(a);
        e.setHint("Name");
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        if (p.name != null) e.setText(p.name);
        e.setSelectAllOnFocus(true);
        new AlertDialog.Builder(a).setTitle("Who is this?").setView(e)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (d, w) -> {
                    String n = e.getText().toString().trim();
                    // same name as someone else: they're the same person, so join them
                    for (AnalysisDb.Person o : AnalysisDb.get(a).persons())
                        if (o.id != p.id && n.equalsIgnoreCase(o.name)) {
                            AnalysisDb.get(a).merge(p.id, o.id);
                            Toast.makeText(a, "Joined with " + o.name, Toast.LENGTH_SHORT).show();
                            done.run();
                            return;
                        }
                    AnalysisDb.get(a).rename(p.id, n);
                    done.run();
                }).show();
    }

    public static void merge(Activity a, AnalysisDb.Person p, Actions.Done done) {
        List<AnalysisDb.Person> others = new ArrayList<>();
        for (AnalysisDb.Person o : visible(a, false)) if (o.id != p.id) others.add(o);
        if (others.isEmpty()) { Toast.makeText(a, "No other people yet", Toast.LENGTH_SHORT).show(); return; }
        String[] names = new String[others.size()];
        for (int i = 0; i < names.length; i++) names[i] = others.get(i).label() + "  (" + others.get(i).n + ")";
        new AlertDialog.Builder(a).setTitle("Same person as…").setItems(names, (d, w) -> {
            AnalysisDb.Person into = others.get(w);
            AnalysisDb.get(a).merge(p.id, into.id);
            if ((into.name == null || into.name.isEmpty()) && p.name != null) AnalysisDb.get(a).rename(into.id, p.name);
            done.run();
        }).show();
    }

    public static void menu(Activity a, AnalysisDb.Person p, Actions.Done done) {
        String[] opts = {p.name == null || p.name.isEmpty() ? "Add name" : "Change name", "Same person as…",
                p.hidden ? "Show again" : "Hide this person"};
        new AlertDialog.Builder(a).setTitle(p.label()).setItems(opts, (d, w) -> {
            if (w == 0) name(a, p, done);
            else if (w == 1) merge(a, p, done);
            else { AnalysisDb.get(a).setHidden(p.id, !p.hidden); done.run(); }
        }).show();
    }
}
