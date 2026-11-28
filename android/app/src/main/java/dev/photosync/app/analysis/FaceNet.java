package dev.photosync.app.analysis;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;

import org.tensorflow.lite.Interpreter;

import java.io.FileInputStream;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Turns a face picture into 128 numbers (a "fingerprint"). Two photos of the same
 * person give similar numbers. Runs entirely on the device (assets/facenet.tflite).
 */
public final class FaceNet implements AutoCloseable {
    public static final int SIZE = 160;
    private final Interpreter tflite;

    private FaceNet(Interpreter i) { tflite = i; }

    /** Null if the model isn't in this build. */
    public static FaceNet load(Context c) {
        try (AssetFileDescriptor fd = c.getAssets().openFd("facenet.tflite");
             FileInputStream in = new FileInputStream(fd.getFileDescriptor())) {
            MappedByteBuffer model = in.getChannel().map(FileChannel.MapMode.READ_ONLY, fd.getStartOffset(), fd.getDeclaredLength());
            Interpreter.Options o = new Interpreter.Options();
            o.setNumThreads(4);
            return new FaceNet(new Interpreter(model, o));
        } catch (Exception e) {
            return null;
        }
    }

    /** face: any size, it is scaled to 160x160. Returns a unit-length vector. */
    public float[] embed(Bitmap face) {
        Bitmap b = Bitmap.createScaledBitmap(face, SIZE, SIZE, true);
        int[] px = new int[SIZE * SIZE];
        b.getPixels(px, 0, SIZE, 0, 0, SIZE, SIZE);
        if (b != face) b.recycle();
        // per-face standardisation, as the model was trained: (value - mean) / std
        double sum = 0, sq = 0;
        float[] v = new float[SIZE * SIZE * 3];
        for (int i = 0; i < px.length; i++) {
            int p = px[i];
            v[i * 3] = (p >> 16) & 0xff;
            v[i * 3 + 1] = (p >> 8) & 0xff;
            v[i * 3 + 2] = p & 0xff;
        }
        for (float x : v) { sum += x; sq += x * x; }
        double mean = sum / v.length, std = Math.sqrt(Math.max(sq / v.length - mean * mean, 1e-6));
        float[][][][] in = new float[1][SIZE][SIZE][3];
        for (int y = 0, k = 0; y < SIZE; y++)
            for (int x = 0; x < SIZE; x++)
                for (int ch = 0; ch < 3; ch++, k++) in[0][y][x][ch] = (float) ((v[k] - mean) / std);
        float[][] out = new float[1][128];
        tflite.run(in, out);
        return AnalysisDb.normalize(out[0]);
    }

    @Override public void close() { tflite.close(); }
}
