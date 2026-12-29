package com.adi.brassbox;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * The image maths. Nothing here depends on Android, so it can be tested on a computer.
 *
 * Why stacking works: each pixel = true light + random noise. The light is the same in
 * every frame, the noise is not. Averaging N aligned frames keeps the light and shrinks
 * the noise by about the square root of N.
 *
 * The work is done in horizontal strips so a 13 MP photo never has to sit in memory
 * several times over.
 */
public final class Stacker {
    /** One captured photo. Pixels are ARGB ints. */
    public interface Frame {
        int width();
        int height();
        int[] read(int left, int top, int w, int h);
        /** The photo shrunk by THUMB, size (width/THUMB) x (height/THUMB). */
        int[] thumb();
    }

    /** Receives the finished picture, a few rows at a time. */
    public interface Output {
        void write(int top, int rows, int[] pixels);
    }

    public static final int THUMB = 8;
    static final int TILE = 128, STRIP = 256;
    private static final int COARSE = 12;                 // per-tile search, +/- pixels
    private static final int MARGIN = COARSE + 3;

    private static int green(int p) { return (p >> 8) & 255; }
    private static int luma(int p) {
        return (((p >> 16) & 255) * 77 + ((p >> 8) & 255) * 150 + (p & 255) * 29) >> 8;
    }
    private static int clamp(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }

    static int[] lumas(int[] px) {
        int[] out = new int[px.length];
        for (int i = 0; i < px.length; i++) out[i] = luma(px[i]);
        return out;
    }

    static double mean(int[] a) {
        long s = 0;
        for (int v : a) s += v;
        return (double) s / a.length;
    }

    /** How much fine detail the middle of the photo has. A shaken frame scores low. */
    static double sharpness(Frame f) {
        int w = Math.min(768, f.width()), h = Math.min(768, f.height());
        int[] p = f.read((f.width() - w) / 2, (f.height() - h) / 2, w, h);
        double sum = 0;
        for (int y = 2; y < h; y += 2) {
            for (int x = 2; x < w; x += 2) {
                int i = y * w + x;
                int gx = green(p[i]) - green(p[i - 2]), gy = green(p[i]) - green(p[i - 2 * w]);
                sum += gx * gx + gy * gy;
            }
        }
        return sum;
    }

    public static int sharpest(Frame[] frames) {
        int best = 0;
        double top = -1;
        for (int i = 0; i < frames.length; i++) {
            double s = sharpness(frames[i]);
            if (s > top) { top = s; best = i; }
        }
        return best;
    }

    /** Whole-picture offset of b against a, found on thumbnails. Returns {dx, dy, error}. */
    static int[] globalShift(int[] a, int[] b, int w, int h) {
        double ma = mean(a), mb = mean(b);
        int diffOfMeans = (int) Math.round(mb - ma);
        int range = Math.min(16, Math.min(w, h) / 6);
        long best = Long.MAX_VALUE;
        int bx = 0, by = 0, count = 1;
        for (int dy = -range; dy <= range; dy++) {
            for (int dx = -range; dx <= range; dx++) {
                long sum = 0;
                int n = 0;
                for (int y = range; y < h - range; y += 3) {
                    for (int x = range; x < w - range; x += 3) {
                        sum += Math.abs(b[(y + dy) * w + x + dx] - diffOfMeans - a[y * w + x]);
                        n++;
                    }
                }
                sum += (long) n * (Math.abs(dx) + Math.abs(dy)) / 50;   // on ties prefer small moves
                if (sum < best) { best = sum; bx = dx; by = dy; count = n; }
            }
        }
        return new int[]{bx, by, (int) (best / Math.max(1, count))};
    }

    private static final class Other {
        Frame frame;
        int dx, dy;
        float gain;
    }

    /**
     * Align and average. gamma below 1 brightens the result (used at night, where the
     * lower noise is what makes brightening safe). Returns the number of frames used.
     */
    public static int merge(Frame[] frames, Output out, double gamma) {
        final int w = frames[0].width(), h = frames[0].height();
        int refIndex = sharpest(frames);
        Frame ref = frames[refIndex];
        final int tw = w / THUMB, th = h / THUMB;
        int[] refThumb = lumas(ref.thumb());
        double refMean = mean(refThumb), refSharp = sharpness(ref);

        List<Other> others = new ArrayList<Other>();
        for (int i = 0; i < frames.length; i++) {
            if (i == refIndex) continue;
            if (sharpness(frames[i]) < refSharp * 0.5) continue;      // too blurry to help
            int[] thumb = lumas(frames[i].thumb());
            int[] s = globalShift(refThumb, thumb, tw, th);
            if (s[2] > 25) continue;                                   // a different scene
            Other o = new Other();
            o.frame = frames[i];
            o.dx = s[0] * THUMB;
            o.dy = s[1] * THUMB;
            o.gain = (float) Math.max(0.8, Math.min(1.25, refMean / Math.max(1, mean(thumb))));
            others.add(o);
        }

        final int[] lut = new int[256];
        for (int i = 0; i < 256; i++) lut[i] = (int) Math.round(255 * Math.pow(i / 255.0, gamma));

        int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int y0 = 0; y0 < h; y0 += STRIP) {
                final int rows = Math.min(STRIP, h - y0);
                // one extra row each side so sharpening has neighbours
                final int a = Math.max(0, y0 - 1), b = Math.min(h, y0 + rows + 1), sh = b - a;
                final int[] base = ref.read(0, a, w, sh);
                final int[] sr = new int[w * sh], sg = new int[w * sh], sb = new int[w * sh], sw = new int[w * sh];
                for (int i = 0; i < base.length; i++) {
                    sr[i] = ((base[i] >> 16) & 255) * 16;
                    sg[i] = green(base[i]) * 16;
                    sb[i] = (base[i] & 255) * 16;
                    sw[i] = 16;
                }
                for (final Other o : others) {
                    final int top = Math.max(0, a + o.dy - MARGIN);
                    final int bottom = Math.min(h, b + o.dy + MARGIN);
                    if (bottom <= top) continue;
                    final int[] px = o.frame.read(0, top, w, bottom - top);
                    List<Future<?>> jobs = new ArrayList<Future<?>>();
                    for (int ty = 0; ty < sh; ty += TILE) {
                        for (int tx = 0; tx < w; tx += TILE) {
                            final int x = tx, y = ty;
                            jobs.add(pool.submit(new Runnable() {
                                public void run() {
                                    addTile(base, px, w, a, top, bottom - top, x, y,
                                            Math.min(TILE, w - x), Math.min(TILE, sh - y),
                                            o.dx, o.dy, o.gain, sr, sg, sb, sw);
                                }
                            }));
                        }
                    }
                    for (Future<?> job : jobs) {
                        try { job.get(); } catch (Exception e) { throw new RuntimeException(e); }
                    }
                }
                int[] merged = new int[w * sh];
                for (int i = 0; i < merged.length; i++) {
                    int half = sw[i] / 2;
                    merged[i] = 0xFF000000 | ((sr[i] + half) / sw[i]) << 16
                            | ((sg[i] + half) / sw[i]) << 8 | ((sb[i] + half) / sw[i]);
                }
                out.write(y0, rows, finish(merged, w, sh, y0 - a, rows, lut));
            }
        } finally {
            pool.shutdown();
        }
        return others.size() + 1;
    }

    /**
     * Add one tile of another frame into the running sums. Each tile finds its own offset,
     * which copes with slight rotation of the hand. Pixels that still disagree by more than
     * the noise explains (something moved) are given little or no weight.
     */
    private static void addTile(int[] base, int[] px, int w, int a, int top, int pxRows,
                                int tx, int ty, int tw, int th, int gx, int gy, float gain,
                                int[] sr, int[] sg, int[] sb, int[] sw) {
        int bx = gx, by = gy;
        long best = Long.MAX_VALUE;
        for (int pass = 0; pass < 2; pass++) {
            int cx = bx, cy = by, range = pass == 0 ? COARSE : 2, step = pass == 0 ? 3 : 1;
            if (pass == 1) best = Long.MAX_VALUE;
            for (int oy = cy - range; oy <= cy + range; oy += step) {
                for (int ox = cx - range; ox <= cx + range; ox += step) {
                    long sum = 0;
                    int n = 0;
                    for (int y = ty; y < ty + th; y += 4) {
                        int sy = a + y + oy - top;
                        if (sy < 0 || sy >= pxRows) continue;
                        for (int x = tx + ((y >> 2) & 3); x < tx + tw; x += 4) {
                            int sx = x + ox;
                            if (sx < 0 || sx >= w) continue;
                            sum += Math.abs((int) (green(px[sy * w + sx]) * gain) - green(base[y * w + x]));
                            n++;
                        }
                    }
                    if (n < 16) continue;
                    long score = sum * 4096 / n + (Math.abs(ox - gx) + Math.abs(oy - gy)) * 64L;
                    if (score < best) { best = score; bx = ox; by = oy; }
                }
            }
        }

        // Measure this tile's noise from the leftover differences (median of a histogram).
        int[] hist = new int[256];
        int samples = 0;
        for (int y = ty; y < ty + th; y += 3) {
            int sy = a + y + by - top;
            if (sy < 0 || sy >= pxRows) continue;
            for (int x = tx; x < tx + tw; x += 3) {
                int sx = x + bx;
                if (sx < 0 || sx >= w) continue;
                hist[Math.min(255, Math.abs((int) (green(px[sy * w + sx]) * gain) - green(base[y * w + x])))]++;
                samples++;
            }
        }
        if (samples == 0) return;
        int median = 0;
        for (int seen = hist[0]; seen * 2 < samples && median < 255; seen += hist[++median]) { }
        int lo = Math.max(10, Math.min(36, median * 5 / 2)), hi = lo * 2;

        int g256 = (int) (gain * 256);
        for (int y = ty; y < ty + th; y++) {
            int sy = a + y + by - top;
            if (sy < 0 || sy >= pxRows) continue;
            for (int x = tx; x < tx + tw; x++) {
                int sx = x + bx;
                if (sx < 0 || sx >= w) continue;
                int p = px[sy * w + sx], i = y * w + x;
                int g = Math.min(255, (green(p) * g256) >> 8);
                int d = Math.abs(g - green(base[i]));
                if (d >= hi) continue;
                int weight = d <= lo ? 16 : 16 * (hi - d) / (hi - lo);
                sr[i] += Math.min(255, (((p >> 16) & 255) * g256) >> 8) * weight;
                sg[i] += g * weight;
                sb[i] += Math.min(255, ((p & 255) * g256) >> 8) * weight;
                sw[i] += weight;
            }
        }
    }

    /** Gentle sharpening (safe now that noise is lower), then the brightness curve. */
    private static int[] finish(int[] src, int w, int h, int first, int rows, int[] lut) {
        int[] out = new int[w * rows];
        for (int y = first; y < first + rows; y++) {
            for (int x = 0; x < w; x++) {
                int p = src[y * w + x];
                int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                if (x > 0 && x < w - 1 && y > 0 && y < h - 1) {
                    int l = src[y * w + x - 1], rt = src[y * w + x + 1];
                    int u = src[(y - 1) * w + x], dn = src[(y + 1) * w + x];
                    int edge = 4 * g - green(l) - green(rt) - green(u) - green(dn);
                    if (Math.abs(edge) > 8) {
                        int add = edge / 8;
                        r = clamp(r + add);
                        g = clamp(g + add);
                        b = clamp(b + add);
                    }
                }
                out[(y - first) * w + x] = 0xFF000000 | lut[r] << 16 | lut[g] << 8 | lut[b];
            }
        }
        return out;
    }

    /* ---------------- HDR: combine a dark, a normal and a bright photo ---------------- */

    /** 1 where the pixel is above the median brightness, -1 below, 0 too close to call. */
    private static int[] threshold(int[] l) {
        int[] hist = new int[256];
        for (int v : l) hist[v]++;
        int median = 0;
        for (int seen = hist[0]; seen * 2 < l.length && median < 255; seen += hist[++median]) { }
        int[] out = new int[l.length];
        for (int i = 0; i < l.length; i++) out[i] = l[i] > median + 3 ? 1 : l[i] < median - 3 ? -1 : 0;
        return out;
    }

    /** Alignment that ignores exposure: compare which pixels are above the median. */
    private static int[] exposureShift(int[] a, int[] b, int w, int h) {
        int[] ta = threshold(a), tb = threshold(b);
        int range = Math.min(12, Math.min(w, h) / 6);
        double best = Double.MAX_VALUE;
        int bx = 0, by = 0;
        for (int dy = -range; dy <= range; dy++) {
            for (int dx = -range; dx <= range; dx++) {
                int wrong = 0, n = 0;
                for (int y = range; y < h - range; y += 2) {
                    for (int x = range; x < w - range; x += 2) {
                        int p = ta[y * w + x] * tb[(y + dy) * w + x + dx];
                        if (p < 0) wrong++;
                        if (p != 0) n++;
                    }
                }
                double score = (double) wrong / Math.max(1, n) + (Math.abs(dx) + Math.abs(dy)) * 1e-4;
                if (score < best) { best = score; bx = dx; by = dy; }
            }
        }
        return new int[]{bx * THUMB, by * THUMB};
    }

    private static float[] boxBlur(float[] src, int w, int h, int r) {
        float[] tmp = new float[w * h], out = new float[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float s = 0;
                for (int k = -r; k <= r; k++) s += src[y * w + Math.max(0, Math.min(w - 1, x + k))];
                tmp[y * w + x] = s / (2 * r + 1);
            }
        }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float s = 0;
                for (int k = -r; k <= r; k++) s += tmp[Math.max(0, Math.min(h - 1, y + k)) * w + x];
                out[y * w + x] = s / (2 * r + 1);
            }
        }
        return out;
    }

    /**
     * Exposure fusion: at every spot, take mostly from whichever photo shows that spot
     * neither too dark nor too bright. frames[1] must be the normal exposure.
     */
    public static void fuse(Frame[] frames, Output out) {
        int n = frames.length, w = frames[0].width(), h = frames[0].height();
        int tw = w / THUMB, th = h / THUMB;
        int[][] thumbs = new int[n][];
        for (int i = 0; i < n; i++) thumbs[i] = lumas(frames[i].thumb());

        int[][] shift = new int[n][];
        float[][] weight = new float[n][tw * th];
        for (int i = 0; i < n; i++) {
            shift[i] = i == 1 ? new int[]{0, 0} : exposureShift(thumbs[1], thumbs[i], tw, th);
            for (int y = 0; y < th; y++) {
                for (int x = 0; x < tw; x++) {
                    int sx = Math.max(0, Math.min(tw - 1, x + shift[i][0] / THUMB));
                    int sy = Math.max(0, Math.min(th - 1, y + shift[i][1] / THUMB));
                    double d = thumbs[i][sy * tw + sx] / 255.0 - 0.5;
                    weight[i][y * tw + x] = (float) Math.exp(-d * d / (2 * 0.22 * 0.22)) + 0.001f;
                }
            }
        }
        for (int j = 0; j < tw * th; j++) {
            float s = 0;
            for (int i = 0; i < n; i++) s += weight[i][j];
            for (int i = 0; i < n; i++) weight[i][j] /= s;
        }
        int radius = Math.max(1, tw / 64);
        for (int i = 0; i < n; i++) weight[i] = boxBlur(boxBlur(weight[i], tw, th, radius), tw, th, radius);

        int[] straight = new int[256];
        for (int i = 0; i < 256; i++) straight[i] = i;

        for (int y0 = 0; y0 < h; y0 += STRIP) {
            int rows = Math.min(STRIP, h - y0);
            float[] r = new float[w * rows], g = new float[w * rows], b = new float[w * rows], total = new float[w * rows];
            for (int i = 0; i < n; i++) {
                int top = Math.max(0, Math.min(h - 1, y0 + shift[i][1]));
                int bottom = Math.max(top + 1, Math.min(h, y0 + rows + shift[i][1]));
                int[] px = frames[i].read(0, top, w, bottom - top);
                for (int y = 0; y < rows; y++) {
                    int sy = Math.max(0, Math.min(bottom - top - 1, y0 + y + shift[i][1] - top));
                    float fy = Math.max(0, Math.min(th - 1.001f, (y0 + y + 0.5f) / THUMB - 0.5f));
                    int iy = (int) fy;
                    float ay = fy - iy;
                    for (int x = 0; x < w; x++) {
                        float fx = Math.max(0, Math.min(tw - 1.001f, (x + 0.5f) / THUMB - 0.5f));
                        int ix = (int) fx;
                        float ax = fx - ix;
                        int k = iy * tw + ix;
                        float wt = (weight[i][k] * (1 - ax) + weight[i][k + 1] * ax) * (1 - ay)
                                + (weight[i][k + tw] * (1 - ax) + weight[i][k + tw + 1] * ax) * ay;
                        int p = px[sy * w + Math.max(0, Math.min(w - 1, x + shift[i][0]))];
                        int j = y * w + x;
                        r[j] += ((p >> 16) & 255) * wt;
                        g[j] += ((p >> 8) & 255) * wt;
                        b[j] += (p & 255) * wt;
                        total[j] += wt;
                    }
                }
            }
            int[] mixed = new int[w * rows];
            for (int j = 0; j < mixed.length; j++) {
                mixed[j] = 0xFF000000 | clamp(Math.round(r[j] / total[j])) << 16
                        | clamp(Math.round(g[j] / total[j])) << 8 | clamp(Math.round(b[j] / total[j]));
            }
            out.write(y0, rows, finish(mixed, w, rows, 0, rows, straight));
        }
    }
}
