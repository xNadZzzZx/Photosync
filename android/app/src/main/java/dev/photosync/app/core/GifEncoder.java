package dev.photosync.app.core;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Small animated-GIF writer. Each frame gets its own 256-colour palette, chosen from the
 * colours used most in that frame.
 */
public final class GifEncoder {
    private final OutputStream out;
    private final int w, h;

    public GifEncoder(OutputStream out, int w, int h) throws IOException {
        this.out = out; this.w = w; this.h = h;
        out.write("GIF89a".getBytes("US-ASCII"));
        short16(w); short16(h);
        out.write(0x70);            // no global colour table, 8-bit colour resolution
        out.write(0); out.write(0);
        // loop forever
        out.write(new byte[]{0x21, (byte) 0xFF, 0x0B});
        out.write("NETSCAPE2.0".getBytes("US-ASCII"));
        out.write(new byte[]{0x03, 0x01, 0x00, 0x00, 0x00});
    }

    private void short16(int v) throws IOException { out.write(v & 0xff); out.write((v >> 8) & 0xff); }

    /** argb: w*h pixels; delay in hundredths of a second. */
    public void addFrame(int[] argb, int delayCs) throws IOException {
        // --- palette: the 256 most used colours (on a 4-bit-per-channel grid, which spreads them well)
        int[] count = new int[4096];
        long[] sr = new long[4096], sg = new long[4096], sb = new long[4096];
        for (int p : argb) {
            int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
            int k = ((r >> 4) << 8) | ((g >> 4) << 4) | (b >> 4);
            count[k]++; sr[k] += r; sg[k] += g; sb[k] += b;
        }
        int[] top = new int[256];
        int used = 0;
        boolean[] taken = new boolean[4096];
        for (; used < 256; used++) {
            int best = -1;
            for (int k = 0; k < 4096; k++) if (!taken[k] && count[k] > 0 && (best < 0 || count[k] > count[best])) best = k;
            if (best < 0) break;
            taken[best] = true;
            top[used] = best;
        }
        if (used == 0) { top[0] = 0; used = 1; }
        byte[] pal = new byte[768];
        int[] pr = new int[used], pg = new int[used], pb = new int[used];
        for (int i = 0; i < used; i++) {
            int k = top[i], n = Math.max(1, count[k]);
            pr[i] = (int) (sr[k] / n); pg[i] = (int) (sg[k] / n); pb[i] = (int) (sb[k] / n);
            pal[i * 3] = (byte) pr[i]; pal[i * 3 + 1] = (byte) pg[i]; pal[i * 3 + 2] = (byte) pb[i];
        }
        // --- each pixel to its nearest palette colour (cached per grid cell)
        int[] near = new int[32768];
        java.util.Arrays.fill(near, -1);
        byte[] idx = new byte[argb.length];
        for (int i = 0; i < argb.length; i++) {
            int p = argb[i];
            int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
            int k = ((r >> 3) << 10) | ((g >> 3) << 5) | (b >> 3);
            if (near[k] < 0) {
                int cr = ((k >> 10) << 3) + 4, cg = (((k >> 5) & 31) << 3) + 4, cb = ((k & 31) << 3) + 4;
                int bi = 0, bd = Integer.MAX_VALUE;
                for (int j = 0; j < used; j++) {
                    int dr = cr - pr[j], dg = cg - pg[j], db = cb - pb[j];
                    int d = 2 * dr * dr + 4 * dg * dg + 3 * db * db;
                    if (d < bd) { bd = d; bi = j; }
                }
                near[k] = bi;
            }
            idx[i] = (byte) near[k];
        }
        // --- graphic control extension (delay)
        out.write(new byte[]{0x21, (byte) 0xF9, 0x04, 0x04});
        short16(delayCs);
        out.write(0); out.write(0);
        // --- image descriptor with a local 256-colour table
        out.write(0x2C);
        short16(0); short16(0); short16(w); short16(h);
        out.write(0x87);
        out.write(pal);
        lzw(idx);
    }

    public void finish() throws IOException {
        out.write(0x3B);
        out.flush();
    }

    // ------------------------------------------------------------------ LZW
    private int bitBuf, bitCount;
    private final byte[] block = new byte[255];
    private int blockLen;

    private void lzw(byte[] data) throws IOException {
        final int minCode = 8, clear = 1 << minCode, eoi = clear + 1;
        out.write(minCode);
        bitBuf = 0; bitCount = 0; blockLen = 0;
        java.util.HashMap<Integer, Integer> dict = new java.util.HashMap<>();
        int codeSize = minCode + 1, next = eoi + 1;
        emit(clear, codeSize);
        int prefix = data.length > 0 ? (data[0] & 0xff) : 0;
        for (int i = 1; i < data.length; i++) {
            int c = data[i] & 0xff;
            int key = (prefix << 8) | c;
            Integer hit = dict.get(key);
            if (hit != null) { prefix = hit; continue; }
            emit(prefix, codeSize);
            if (next < 4096) {
                dict.put(key, next++);
                if (next > (1 << codeSize) && codeSize < 12) codeSize++;
            } else {
                emit(clear, codeSize);
                dict.clear();
                codeSize = minCode + 1;
                next = eoi + 1;
            }
            prefix = c;
        }
        emit(prefix, codeSize);
        emit(eoi, codeSize);
        if (bitCount > 0) byteOut(bitBuf & 0xff);
        if (blockLen > 0) flushBlock();
        out.write(0);
    }

    private void emit(int code, int size) throws IOException {
        bitBuf |= code << bitCount;
        bitCount += size;
        while (bitCount >= 8) { byteOut(bitBuf & 0xff); bitBuf >>>= 8; bitCount -= 8; }
    }

    private void byteOut(int b) throws IOException {
        block[blockLen++] = (byte) b;
        if (blockLen == 255) flushBlock();
    }

    private void flushBlock() throws IOException {
        out.write(blockLen);
        out.write(block, 0, blockLen);
        blockLen = 0;
    }
}
