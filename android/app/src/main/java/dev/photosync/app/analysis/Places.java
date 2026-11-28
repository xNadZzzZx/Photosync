package dev.photosync.app.analysis;

import android.content.Context;
import android.location.Address;
import android.location.Geocoder;

import androidx.exifinterface.media.ExifInterface;

import java.io.File;
import java.io.IOException;
import java.util.*;

/**
 * Where a photo was taken: the GPS position the camera saved in the photo, turned into
 * place names (city, region, country) in Polish and English, e.g. "Rzeszów", "Polska",
 * "Poland". Positions close together share one lookup.
 */
public final class Places {
    private final AnalysisDb db;
    private final Geocoder pl, en, local;

    public Places(Context c) {
        db = AnalysisDb.get(c);
        pl = new Geocoder(c, new Locale("pl", "PL"));
        en = new Geocoder(c, Locale.ENGLISH);
        local = new Geocoder(c, Locale.getDefault());
    }

    public static boolean available() { return Geocoder.isPresent(); }

    /** Returns false when the lookup needs the internet and there is none (try again later). */
    @SuppressWarnings("deprecation")
    public boolean locate(File f) {
        double[] ll;
        try { ll = new ExifInterface(f).getLatLong(); } catch (Exception e) { ll = null; }
        if (ll == null || (ll[0] == 0 && ll[1] == 0)) { db.savePlaces(f.getPath(), Collections.emptyList()); return true; }
        String key = String.format(Locale.ROOT, "%.2f,%.2f", ll[0], ll[1]);     // about 1 km
        String cached = db.cachedPlaces(key);
        if (cached == null) {
            LinkedHashSet<String> names = new LinkedHashSet<>();
            try {
                for (Geocoder g : new Geocoder[]{local, pl, en}) {
                    List<Address> a = g.getFromLocation(ll[0], ll[1], 1);
                    if (a == null || a.isEmpty()) continue;
                    Address x = a.get(0);
                    for (String s : new String[]{x.getLocality(), x.getSubAdminArea(), x.getAdminArea(),
                            x.getCountryName(), x.getSubLocality()})
                        if (s != null && !s.trim().isEmpty()) names.add(s.trim());
                }
            } catch (IOException e) {
                return false;                                    // offline: leave it for the next run
            }
            cached = String.join("\n", names);
            db.cachePlaces(key, cached);
        }
        db.savePlaces(f.getPath(), cached.isEmpty() ? Collections.emptyList() : Arrays.asList(cached.split("\n")));
        return true;
    }
}
