package dev.photosync.app.gallery;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ImageDecoder;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.pdf.PdfDocument;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.text.format.Formatter;
import android.widget.TextView;
import android.widget.Toast;

import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Selected pictures as one PDF (a page each) or one ZIP (best compression), saved in Downloads. */
public final class Export {
    private Export() {}

    private static final String[] PAGE = {"Fit each photo on an A4 page", "Page the size of each photo"};
    private static final String[] QUALITY = {"High quality (bigger file)", "Medium", "Small file"};
    private static final int[] PX = {3000, 1800, 1100};

    public static void pdf(Activity a, List<MediaRepo.Media> sel) {
        List<MediaRepo.Media> photos = new ArrayList<>();
        for (MediaRepo.Media m : sel) if (!m.video) photos.add(m);
        if (photos.isEmpty()) { Toast.makeText(a, "Pick some photos (videos can't go in a PDF)", Toast.LENGTH_SHORT).show(); return; }
        int[] choice = {0, 1};
        new AlertDialog.Builder(a).setTitle("PDF pages").setSingleChoiceItems(PAGE, 0, (d, w) -> choice[0] = w)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Next", (d, w) -> new AlertDialog.Builder(a).setTitle("Picture quality")
                        .setSingleChoiceItems(QUALITY, 1, (d2, w2) -> choice[1] = w2)
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Make PDF", (d2, w2) -> Actions.withFiles(a, photos,
                                got -> run(a, "PDF", got, out -> writePdf(a, got, out, choice[0] == 0, PX[choice[1]]), "pdf")))
                        .show())
                .show();
    }

    public static void zip(Activity a, List<MediaRepo.Media> sel) {
        Actions.withFiles(a, sel, got -> run(a, "ZIP", got, out -> writeZip(got, out), "zip"));
    }

    // ------------------------------------------------------------------ runner with progress
    interface Writer { void write(Progress out) throws Exception; }

    static final class Progress {
        File file;
        Activity a;
        TextView label;
        String what;
        int total;
        void at(int i) { a.runOnUiThread(() -> label.setText("Adding " + (i + 1) + " of " + total + "…")); }
    }

    private static void run(Activity a, String what, List<MediaRepo.Media> items, Writer w, String ext) {
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "PhotoSync");
        dir.mkdirs();
        String stamp = new SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.ROOT).format(new Date());
        File f = new File(dir, "Photos_" + stamp + "." + ext);
        for (int i = 2; f.exists(); i++) f = new File(dir, "Photos_" + stamp + "_" + i + "." + ext);
        Progress p = new Progress();
        p.file = f; p.a = a; p.what = what; p.total = items.size();
        p.label = Ui.label(a, "Starting…", 15, Ui.text(a), false);
        int pad = Ui.dp(a, 24);
        p.label.setPadding(pad, pad / 2, pad, 0);
        AlertDialog dlg = new AlertDialog.Builder(a).setTitle("Making " + what).setView(p.label).setCancelable(false).show();
        File out = f;
        new Thread(() -> {
            String err = null;
            try { w.write(p); } catch (Throwable e) { err = e.getMessage(); out.delete(); }
            String e = err;
            a.runOnUiThread(() -> {
                dlg.dismiss();
                if (e != null) { Toast.makeText(a, "Couldn't make the " + what + ": " + e, Toast.LENGTH_LONG).show(); return; }
                MediaScannerConnection.scanFile(a, new String[]{out.getPath()}, null, null);
                done(a, out, ext.equals("pdf") ? "application/pdf" : "application/zip");
            });
        }).start();
    }

    private static void done(Activity a, File f, String mime) {
        Uri u = androidx.core.content.FileProvider.getUriForFile(a, a.getPackageName() + ".files", f);
        new AlertDialog.Builder(a).setTitle("Saved")
                .setMessage("Downloads/PhotoSync/" + f.getName() + "\n" + Formatter.formatShortFileSize(a, f.length()))
                .setNegativeButton("Close", null)
                .setNeutralButton("Open", (d, w) -> {
                    try {
                        a.startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(u, mime)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                    } catch (Exception e) { Toast.makeText(a, "No app here opens this kind of file", Toast.LENGTH_SHORT).show(); }
                })
                .setPositiveButton("Share", (d, w) -> a.startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND)
                        .setType(mime).putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share")))
                .show();
    }

    // ------------------------------------------------------------------ PDF
    private static void writePdf(Activity a, List<MediaRepo.Media> items, Progress p, boolean a4, int maxPx) throws Exception {
        PdfDocument doc = new PdfDocument();
        try {
            for (int i = 0; i < items.size(); i++) {
                p.at(i);
                MediaRepo.Media m = items.get(i);
                Bitmap b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(m.file), (d, info, src) -> {
                    d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                    float f = Math.min(1f, (float) maxPx / Math.max(w, h));
                    if (f < 1f) d.setTargetSize(Math.max(1, Math.round(w * f)), Math.max(1, Math.round(h * f)));
                });
                // re-compress as JPEG so the PDF stays a sensible size
                ByteArrayOutputStream jpg = new ByteArrayOutputStream();
                b.compress(Bitmap.CompressFormat.JPEG, maxPx >= 3000 ? 90 : maxPx >= 1800 ? 82 : 72, jpg);
                b.recycle();
                Bitmap img = android.graphics.BitmapFactory.decodeByteArray(jpg.toByteArray(), 0, jpg.size());
                boolean land = img.getWidth() > img.getHeight();
                int pw, ph;                                       // points (1/72 inch)
                if (a4) { pw = land ? 842 : 595; ph = land ? 595 : 842; }
                else { float s = 842f / Math.max(img.getWidth(), img.getHeight()); pw = Math.round(img.getWidth() * s); ph = Math.round(img.getHeight() * s); }
                PdfDocument.Page page = doc.startPage(new PdfDocument.PageInfo.Builder(pw, ph, i + 1).create());
                Canvas c = page.getCanvas();
                float margin = a4 ? 24 : 0;
                float s = Math.min((pw - 2 * margin) / img.getWidth(), (ph - 2 * margin) / img.getHeight());
                float dw = img.getWidth() * s, dh = img.getHeight() * s;
                c.drawBitmap(img, null, new RectF((pw - dw) / 2, (ph - dh) / 2, (pw + dw) / 2, (ph + dh) / 2),
                        new Paint(Paint.FILTER_BITMAP_FLAG));
                doc.finishPage(page);
                img.recycle();
            }
            try (OutputStream o = new FileOutputStream(p.file)) { doc.writeTo(o); }
        } finally { doc.close(); }
    }

    // ------------------------------------------------------------------ ZIP
    private static void writeZip(List<MediaRepo.Media> items, Progress p) throws Exception {
        Set<String> names = new HashSet<>();
        try (ZipOutputStream z = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(p.file)))) {
            z.setLevel(Deflater.BEST_COMPRESSION);                  // strongest compression
            byte[] buf = new byte[1 << 16];
            for (int i = 0; i < items.size(); i++) {
                p.at(i);
                MediaRepo.Media m = items.get(i);
                String name = m.name != null ? m.name : m.file.getName();
                String base = name, n = name;
                for (int k = 2; !names.add(n.toLowerCase(Locale.ROOT)); k++) {
                    int dot = base.lastIndexOf('.');
                    n = dot > 0 ? base.substring(0, dot) + " (" + k + ")" + base.substring(dot) : base + " (" + k + ")";
                }
                ZipEntry e = new ZipEntry(n);
                e.setTime(m.file.lastModified());
                z.putNextEntry(e);
                try (InputStream in = new FileInputStream(m.file)) { for (int r; (r = in.read(buf)) > 0; ) z.write(buf, 0, r); }
                z.closeEntry();
            }
        }
    }
}
