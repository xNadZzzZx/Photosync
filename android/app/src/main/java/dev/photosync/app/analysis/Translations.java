package dev.photosync.app.analysis;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;

import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * The photo labels come in English ("Dog", "Beach"). This translates them on the device
 * (Google's offline translator; its dictionary is downloaded once over Wi-Fi) so you can
 * search in Polish ("pies", "plaża") and in the phone's own language.
 */
public final class Translations {
    private Translations() {}

    /** Polish always, plus the phone's language if that is something else. */
    public static List<String> languages() {
        List<String> out = new ArrayList<>();
        out.add(TranslateLanguage.POLISH);
        String dev = TranslateLanguage.fromLanguageTag(Locale.getDefault().getLanguage());
        if (dev != null && !dev.equals(TranslateLanguage.ENGLISH) && !out.contains(dev)) out.add(dev);
        return out;
    }

    /** Translates labels that aren't translated yet. Returns how many were done. */
    public static int fill(AnalysisDb db, long deadline) {
        int n = 0;
        for (String lang : languages()) {
            List<String> todo = db.untranslated(lang);
            if (todo.isEmpty()) continue;
            Translator t = Translation.getClient(new TranslatorOptions.Builder()
                    .setSourceLanguage(TranslateLanguage.ENGLISH).setTargetLanguage(lang).build());
            try {
                Tasks.await(t.downloadModelIfNeeded(new DownloadConditions.Builder().requireWifi().build()), 10, TimeUnit.MINUTES);
                for (String en : todo) {
                    if (System.currentTimeMillis() > deadline) break;
                    String tr = Tasks.await(t.translate(en), 30, TimeUnit.SECONDS);
                    if (tr != null && !tr.trim().isEmpty()) { db.saveTranslation(en, lang, tr.trim()); n++; }
                }
            } catch (Exception e) {
                // no Wi-Fi yet for the dictionary download: try again next time
            } finally {
                t.close();
            }
        }
        return n;
    }
}
