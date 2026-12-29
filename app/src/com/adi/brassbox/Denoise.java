package com.adi.brassbox;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Noise removal that measures the noise first, then removes only that much.
 *
 * Step 1 measures how noisy the picture is (a high-pass filter that ignores edges, read in the
 * flat areas). Step 2 is "non-local means": every pixel is replaced by an average of nearby pixels,
 * but each neighbour only counts if the small patch around it looks like the patch around this
 * pixel. Two patches that differ by no more than the measured noise are probably the same surface;
 * a bigger difference means a real edge or texture, so that neighbour is ignored. Colour noise is
 * averaged more widely than brightness noise, guided by the brightness patches, because the eye
 * minds blotchy colour but not softened colour.
 *
 * No Android classes, so it can be tested on a computer. Works in place, strip by strip.
 */
public final class Denoise {
    private static final int R = 3;              // search radius: neighbours within 3 pixels
    private static final int P = 1;              // patch radius: 3x3 patches
    private static final int HALO = R + P;
    private static final int STRIP = 128;
    private static final int LUT_N = 1024;
    private static final float LUT_RES = 32f;    // table steps per unit of (patch difference / noise variance)

    /** How readily a neighbour counts as "the same surface" for brightness and colour. Larger = smoother. */
    static float lambdaLuma = 1.2f, lambdaChroma = 6f;
    /** Corrects the measured noise level (merged noise is a little smoother than white noise). */
    static float sigmaScale = 1.0f;
    /** 0 = off, 1 = full. */
    static float strength = 1f;

    private static float clamp(float v) { return v < 0 ? 0 : v > 255 ? 255 : v; }

    private static int luma(int p) {
        return (((p >> 16) & 255) * 77 + ((p >> 8) & 255) * 150 + (p & 255) * 29) >> 8;
    }

    /** The two raw readings behind the last estimate, kept for tests: noise at pixel scale and at 2x2 scale. */
    static float lastFine, lastCoarse;

    /**
     * Standard deviation of the noise in brightness, in levels (0-255).
     * Noise that is smooth from pixel to pixel (as it is after merging, or after a phone's own
     * smoothing) hides from a pixel-scale reading, so the noise is also read after averaging 2x2
     * blocks. White noise falls by exactly half there; the less it falls, the more the first
     * reading under-counts, and the estimate is raised to match.
     */
    public static float estimateSigma(Finish.Picture pic) {
        int w = pic.width(), h = pic.height();
        int[] fine = new int[2048], coarse = new int[2048];
        long totalFine = 0, totalCoarse = 0;
        int rowsPer = 258;
        for (int y0 = 0; y0 + 2 < h; y0 += rowsPer - 2) {
            int rows = Math.min(rowsPer, h - y0);
            int[] px = pic.read(0, y0, w, rows);
            int[] l = new int[px.length];
            for (int i = 0; i < l.length; i++) l[i] = luma(px[i]);
            for (int y = 1; y < rows - 1; y += 2) {
                for (int x = 1; x < w - 1; x += 2) {
                    int i = y * w + x;
                    int v = 4 * l[i] - 2 * (l[i - 1] + l[i + 1] + l[i - w] + l[i + w])
                            + l[i - w - 1] + l[i - w + 1] + l[i + w - 1] + l[i + w + 1];
                    fine[Math.min(2047, Math.abs(v) * 2)]++;
                    totalFine++;
                }
            }
            // same reading on a picture averaged down 2x2: 4 pixels apart in the original
            int cw = w / 2, chh = rows / 2;
            if (cw >= 3 && chh >= 3) {
                float[] d = new float[cw * chh];
                for (int y = 0; y < chh; y++)
                    for (int x = 0; x < cw; x++) {
                        int i = 2 * y * w + 2 * x;
                        d[y * cw + x] = (l[i] + l[i + 1] + l[i + w] + l[i + w + 1]) * 0.25f;
                    }
                for (int y = 1; y < chh - 1; y++)
                    for (int x = 1; x < cw - 1; x++) {
                        int i = y * cw + x;
                        float v = 4 * d[i] - 2 * (d[i - 1] + d[i + 1] + d[i - cw] + d[i + cw])
                                + d[i - cw - 1] + d[i - cw + 1] + d[i + cw - 1] + d[i + cw + 1];
                        coarse[Math.min(2047, (int) (Math.abs(v) * 4))]++;
                        totalCoarse++;
                    }
            }
        }
        if (totalFine == 0) return 0;
        // The 35th percentile ignores the edges and texture that push the middle upward.
        // For Gaussian noise that percentile of |N * I| is 0.4538 * 6 * sigma = 2.723 * sigma.
        float f = percentile(fine, totalFine, 0.35) / 2f / 2.723f;
        float c = totalCoarse > 0 ? percentile(coarse, totalCoarse, 0.35) / 4f / 2.723f : f * 0.5f;
        lastFine = f;
        lastCoarse = c;
        float rho = f > 0.3f ? Math.max(1f, Math.min(4f, c / (f * 0.5f))) : 1f;
        return f * correction(rho) * sigmaScale;
    }

    /** How much to raise the pixel-scale reading, given how much slower than white noise it falls on averaging. */
    static float correction(float rho) {
        return rho;
    }

    private static float percentile(int[] hist, long total, double q) {
        long target = (long) (total * q), seen = 0;
        int k = 0;
        while (k < hist.length - 1 && seen + hist[k] < target) seen += hist[k++];
        return k + 0.5f;
    }

    /** Removes noise from the picture. Returns the noise level that was measured. */
    public static float apply(Finish.Picture pic) {
        final int w = pic.width(), h = pic.height();
        final float sigma = estimateSigma(pic);
        if (sigma < 1.2f || strength <= 0) return sigma;
        final float s2 = sigma * sigma, inv = 1f / s2;
        final float[] lutL = new float[LUT_N], lutC = new float[LUT_N];
        for (int i = 0; i < LUT_N; i++) {
            float u = i / LUT_RES;
            lutL[i] = (float) Math.exp(-u / lambdaLuma);
            lutC[i] = (float) Math.exp(-u / lambdaChroma);
        }
        int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            final int W2 = w + 2 * HALO;
            int[] above = null;
            for (int y0 = 0; y0 < h; y0 += STRIP) {
                final int rows = Math.min(STRIP, h - y0);
                final int hh = rows + 2 * HALO;
                int below = Math.min(HALO, h - y0 - rows);
                int[] now = pic.read(0, y0, w, rows + below);

                // planes with a border of HALO pixels all round (edge pixels repeated)
                final float[] Y = new float[W2 * hh], U = new float[W2 * hh], V = new float[W2 * hh];
                for (int r = 0; r < hh; r++) {
                    int p = y0 + r - HALO;                       // picture row wanted
                    int[] from;
                    int off;
                    if (p < y0) {
                        if (above != null) { from = above; off = r * w; }       // rows kept from the strip before
                        else { from = now; off = 0; }
                    } else {
                        int q = Math.min(p - y0, rows + below - 1);
                        from = now;
                        off = q * w;
                    }
                    int o = r * W2;
                    for (int x = 0; x < W2; x++, o++) {
                        int px = from[off + Math.min(w - 1, Math.max(0, x - HALO))];
                        float rr = (px >> 16) & 255, gg = (px >> 8) & 255, bb = px & 255;
                        float yy = 0.299f * rr + 0.587f * gg + 0.114f * bb;
                        Y[o] = yy;
                        U[o] = bb - yy;
                        V[o] = rr - yy;
                    }
                }
                if (y0 + rows < h) {
                    above = new int[HALO * w];
                    System.arraycopy(now, (rows - HALO) * w, above, 0, HALO * w);
                }

                final int[] out = new int[w * rows];
                List<Callable<Void>> jobs = new ArrayList<Callable<Void>>();
                int band = Math.max(8, (rows + threads - 1) / threads);
                for (int a = 0; a < rows; a += band) {
                    final int ra = HALO + a, rb = HALO + Math.min(rows, a + band);
                    jobs.add(new Callable<Void>() {
                        public Void call() {
                            band(Y, U, V, W2, w, ra, rb, HALO, s2, inv, lutL, lutC, out);
                            return null;
                        }
                    });
                }
                for (java.util.concurrent.Future<Void> f : invoke(pool, jobs)) {
                    try { f.get(); } catch (Exception e) { throw new RuntimeException(e); }
                }
                pic.write(y0, rows, out);
            }
        } finally {
            pool.shutdown();
        }
        return sigma;
    }

    private static List<java.util.concurrent.Future<Void>> invoke(ExecutorService pool, List<Callable<Void>> jobs) {
        List<java.util.concurrent.Future<Void>> fs = new ArrayList<java.util.concurrent.Future<Void>>();
        for (Callable<Void> j : jobs) fs.add(pool.submit(j));
        return fs;
    }

    /** Rows ra..rb-1 of the strip (the strip's own rows start at HALO). Writes into out, whose row 0 is strip row HALO. */
    private static void band(float[] Y, float[] U, float[] V, int W2, int w, int ra, int rb, int halo,
                             float s2, float inv, float[] lutL, float[] lutC, int[] out) {
        final int n = rb - ra;
        final int xs = halo - P, xe = W2 - halo + P;      // columns where a difference is needed
        float[] nY = new float[n * W2], nU = new float[n * W2], nV = new float[n * W2];
        float[] dL = new float[n * W2], dC = new float[n * W2];
        float[] D = new float[(n + 2 * P) * W2], H = new float[(n + 2 * P) * W2];
        final float noiseFloor = 2f * s2;
        for (int dy = -R; dy <= R; dy++) {
            for (int dx = -R; dx <= R; dx++) {
                if (dx == 0 && dy == 0) continue;
                for (int r = ra - P; r < rb + P; r++) {
                    int lr = (r - (ra - P)) * W2, pi = r * W2, qi = (r + dy) * W2 + dx;
                    for (int x = xs; x < xe; x++) {
                        float d = Y[pi + x] - Y[qi + x];
                        D[lr + x] = d * d;
                    }
                    for (int x = xs + P; x < xe - P; x++) H[lr + x] = D[lr + x - 1] + D[lr + x] + D[lr + x + 1];
                }
                for (int r = ra; r < rb; r++) {
                    int lr = (r - (ra - P)) * W2, ci = (r - ra) * W2, pi = r * W2, qi = (r + dy) * W2 + dx;
                    for (int x = halo; x < W2 - halo; x++) {
                        float s = H[lr - W2 + x] + H[lr + x] + H[lr + W2 + x];
                        float u = (s * (1f / 9f) - noiseFloor) * inv;
                        if (u < 0) u = 0;
                        int k = (int) (u * LUT_RES);
                        if (k >= LUT_N) continue;
                        float wl = lutL[k], wc = lutC[k];
                        int q = qi + x;
                        nY[ci + x] += wl * Y[q];
                        dL[ci + x] += wl;
                        nU[ci + x] += wc * U[q];
                        nV[ci + x] += wc * V[q];
                        dC[ci + x] += wc;
                    }
                }
            }
        }
        final float st = strength;
        for (int r = ra; r < rb; r++) {
            int ci = (r - ra) * W2, pi = r * W2, o = (r - halo) * w;
            for (int x = halo; x < W2 - halo; x++, o++) {
                float y0 = Y[pi + x], u0 = U[pi + x], v0 = V[pi + x];
                float y1 = (y0 + nY[ci + x]) / (1f + dL[ci + x]);
                float u1 = (u0 + nU[ci + x]) / (1f + dC[ci + x]);
                float v1 = (v0 + nV[ci + x]) / (1f + dC[ci + x]);
                float yy = y0 + st * (y1 - y0), uu = u0 + st * (u1 - u0), vv = v0 + st * (v1 - v0);
                float rr = yy + vv, bb = yy + uu;
                float gg = (yy - 0.299f * rr - 0.114f * bb) / 0.587f;
                out[o] = 0xFF000000 | (int) (clamp(rr) + 0.5f) << 16 | (int) (clamp(gg) + 0.5f) << 8 | (int) (clamp(bb) + 0.5f);
            }
        }
    }
}
