package dev.photosync.app.analysis;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.graphics.Rect;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.face.Face;
import com.google.mlkit.vision.face.FaceDetection;
import com.google.mlkit.vision.face.FaceDetector;
import com.google.mlkit.vision.face.FaceDetectorOptions;
import com.google.mlkit.vision.label.ImageLabel;
import com.google.mlkit.vision.label.ImageLabeler;
import com.google.mlkit.vision.label.ImageLabeling;
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions;

import java.io.File;
import java.io.FileOutputStream;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Looks at one photo: what's in it (labels) and who's in it (faces). On the device only. */
public final class Analyzer implements AutoCloseable {
    /** How similar two face fingerprints must be to count as the same person (0..1). */
    static final float SAME_PERSON = 0.62f;
    private static final int MAX_SIDE = 1280;
    private final Context c;
    private final AnalysisDb db;
    private final ImageLabeler labeler;
    private final FaceDetector detector;
    private final FaceNet net;
    private final List<AnalysisDb.Person> persons;

    public Analyzer(Context c) {
        this.c = c.getApplicationContext();
        db = AnalysisDb.get(c);
        labeler = ImageLabeling.getClient(new ImageLabelerOptions.Builder().setConfidenceThreshold(0.65f).build());
        detector = FaceDetection.getClient(new FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setMinFaceSize(0.06f).build());
        net = FaceNet.load(c);
        persons = db.persons();
    }

    public boolean canRecogniseFaces() { return net != null; }

    public static File faceThumb(Context c, long faceId) { return new File(new File(c.getFilesDir(), "faces"), faceId + ".jpg"); }

    public void analyze(File file) throws Exception {
        Bitmap bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file), (d, info, src) -> {
            d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            int w = info.getSize().getWidth(), h = info.getSize().getHeight();
            float f = Math.min(1f, (float) MAX_SIDE / Math.max(w, h));
            if (f < 1f) d.setTargetSize(Math.max(1, Math.round(w * f)), Math.max(1, Math.round(h * f)));
        });
        if (bmp.getConfig() != Bitmap.Config.ARGB_8888) {
            Bitmap c2 = bmp.copy(Bitmap.Config.ARGB_8888, false);
            bmp.recycle();
            bmp = c2;
        }
        try {
            InputImage img = InputImage.fromBitmap(bmp, 0);
            Map<String, Float> labels = new LinkedHashMap<>();
            for (ImageLabel l : Tasks.await(labeler.process(img), 30, TimeUnit.SECONDS)) labels.put(l.getText(), l.getConfidence());

            List<AnalysisDb.Face> faces = new ArrayList<>();
            List<Bitmap> crops = new ArrayList<>();
            if (net != null) {
                for (Face f : Tasks.await(detector.process(img), 30, TimeUnit.SECONDS)) {
                    Rect r = f.getBoundingBox();
                    if (r.width() < 48 || r.height() < 48) continue;          // too small to recognise
                    Bitmap crop = crop(bmp, r);
                    AnalysisDb.Face face = new AnalysisDb.Face();
                    face.l = r.left / (float) bmp.getWidth(); face.t = r.top / (float) bmp.getHeight();
                    face.r = r.right / (float) bmp.getWidth(); face.b = r.bottom / (float) bmp.getHeight();
                    face.emb = net.embed(crop);
                    face.person = db.assign(face.emb, persons, SAME_PERSON);
                    faces.add(face);
                    crops.add(crop);
                }
            }
            db.save(file.getPath(), file.lastModified(), labels, faces);
            for (int i = 0; i < faces.size(); i++) {
                AnalysisDb.Face f = faces.get(i);
                saveThumb(crops.get(i), faceThumb(c, f.id));
                db.setCover(f.person, f.id);
                crops.get(i).recycle();
            }
        } finally {
            bmp.recycle();
        }
    }

    /** Square crop around the face with a little room, like a passport photo. */
    private static Bitmap crop(Bitmap src, Rect r) {
        int side = (int) (Math.max(r.width(), r.height()) * 1.25f);
        int cx = r.centerX(), cy = r.centerY();
        int l = Math.max(0, cx - side / 2), t = Math.max(0, cy - side / 2);
        int w = Math.min(side, src.getWidth() - l), h = Math.min(side, src.getHeight() - t);
        return Bitmap.createBitmap(src, l, t, Math.max(1, w), Math.max(1, h));
    }

    private static void saveThumb(Bitmap face, File out) {
        out.getParentFile().mkdirs();
        Bitmap s = Bitmap.createScaledBitmap(face, 160, 160, true);
        try (FileOutputStream o = new FileOutputStream(out)) { s.compress(Bitmap.CompressFormat.JPEG, 85, o); }
        catch (Exception ignored) {}
        if (s != face) s.recycle();
    }

    @Override public void close() {
        labeler.close();
        detector.close();
        if (net != null) net.close();
    }
}
