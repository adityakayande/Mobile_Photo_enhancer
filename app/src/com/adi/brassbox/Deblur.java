package com.adi.brassbox;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Sharpening that undoes measured blur, instead of just adding contrast to edges.
 *
 * Step 1 measures the blur: the strongest edges in the picture are blurred a little more
 * on purpose, and how much their steepness drops tells how blurry they already were
 * (a sharp edge loses a lot, a soft one hardly changes).
 * Step 2 is Richardson-Lucy deconvolution: it repeatedly asks "if the real scene were blurred
 * by this much, would it look like my picture?" and nudges the guess until it does. Sharpening
 * that comes from this has detail restored where a plain sharpen filter only draws a halo.
 * Small differences, which are mostly leftover noise, are ignored so they are not amplified,
 * and the result is kept within the range of its neighbours so edges do not ring.
 *
 * Works on brightness only; colour is carried along. No Android classes, so it can be tested
 * on a computer. Works in place, strip by strip.
 */
public final class Deblur {
    /** 0 = off, 1 = full. */
    static float amount = 1f;
    /** Fraction of the measured blur to undo. Under 1 is safer: a little blur left is better than ringing. */
    static float psfScale = 1.3f;
    /** Below this blur (in pixels) the picture is already sharp and is left alone. */
    static float minBlur = 0.4f;
    /** The same threshold, for messages. */
    public static final float MIN_BLUR = 0.4f;
    static float maxPsf = 1.5f;
    static int iterations = 8;
    /** The blur reading behind the last call, kept for tests. */
    static float lastMeasured;

    private static final int STRIP = 192;
    private static final float FLOOR = 0.5f;

    private static int luma(int p) {
        return (((p >> 16) & 255) * 77 + ((p >> 8) & 255) * 150 + (p & 255) * 29) >> 8;
    }

    private static float clamp(float v) { return v < 0 ? 0 : v > 255 ? 255 : v; }

    /* ------------------------------------------------------------ measuring ------------------------------------------------------------ */

    private static final float[] G1 = gauss(1f, 2);

    private static float[] gauss(float sigma, int r) {
        float[] k = new float[r + 1];
        float sum = 0;
        for (int i = 0; i <= r; i++) { k[i] = (float) Math.exp(-i * i / (2 * sigma * sigma)); sum += i == 0 ? k[i] : 2 * k[i]; }
        for (int i = 0; i <= r; i++) k[i] /= sum;
        return k;
    }

    /** Blur in pixels (Gaussian sigma) of the sharpest edges, or 0 if there are no usable edges. */
    public static float measureBlur(Finish.Picture pic) {
        int w = pic.width(), h = pic.height();
        if (w < 16 || h < 16) return 0;
        int[] hist = new int[1024];
        long total = 0;
        // pass 1: how steep are the edges at the 98th percentile?
        for (int pass = 0; pass < 2; pass++) {
            float thresh = 0;
            if (pass == 1) {
                long target = total * 98 / 100, seen = 0;
                int k = 0;
                while (k < 1023 && seen + hist[k] < target) seen += hist[k++];
                thresh = Math.max(6f, k / 8f);
            }
            double sI = 0, sG = 0;
            long n = 0;
            for (int y0 = 0; y0 + 8 < h; y0 += STRIP) {
                int rows = Math.min(STRIP + 8, h - y0);
                int[] px = pic.read(0, y0, w, rows);
                float[] L = new float[w * rows], B = new float[w * rows], T = new float[w * rows];
                for (int i = 0; i < L.length; i++) L[i] = luma(px[i]);
                // blur by sigma 1 (5 taps each way)
                for (int y = 0; y < rows; y++)
                    for (int x = 2; x < w - 2; x++) {
                        int i = y * w + x;
                        T[i] = G1[0] * L[i] + G1[1] * (L[i - 1] + L[i + 1]) + G1[2] * (L[i - 2] + L[i + 2]);
                    }
                for (int y = 2; y < rows - 2; y++)
                    for (int x = 2; x < w - 2; x++) {
                        int i = y * w + x;
                        B[i] = G1[0] * T[i] + G1[1] * (T[i - w] + T[i + w]) + G1[2] * (T[i - 2 * w] + T[i + 2 * w]);
                    }
                // gradient steepness of the picture; interior rows 3 .. rows-4 are fully valid
                float[] g = new float[w * rows];
                for (int y = 3; y < rows - 3; y++)
                    for (int x = 3; x < w - 3; x++) {
                        int i = y * w + x;
                        float gx = (L[i + 1] - L[i - 1]) * 0.5f, gy = (L[i + w] - L[i - w]) * 0.5f;
                        g[i] = (float) Math.sqrt(gx * gx + gy * gy);
                    }
                // rows 4 .. STRIP+3 belong to this strip; the next strip counts the ones after
                for (int y = 4; y <= rows - 5 && y <= STRIP + 3; y += 2) {
                    for (int x = 4; x < w - 4; x += 2) {
                        int i = y * w + x;
                        float gi = g[i];
                        if (pass == 0) { hist[Math.min(1023, (int) (gi * 8))]++; total++; continue; }
                        if (gi < thresh) continue;
                        // only the top of an edge: steeper than its neighbours
                        if (gi < g[i - 1] || gi < g[i + 1] || gi < g[i - w] || gi < g[i + w]) continue;
                        float bx = (B[i + 1] - B[i - 1]) * 0.5f, by = (B[i + w] - B[i - w]) * 0.5f;
                        sI += gi;
                        sG += Math.sqrt(bx * bx + by * by);
                        n++;
                    }
                }
            }
            if (pass == 1) {
                if (n < 60 || sI <= 0) return 0;
                double s = Math.max(0.3, Math.min(0.97, sG / sI));
                return (float) (s / Math.sqrt(1 - s * s));
            }
        }
        return 0;
    }

    /* ------------------------------------------------------------ sharpening ------------------------------------------------------------ */

    private interface Rows { void run(int from, int to); }

    private static void parallel(ExecutorService pool, int threads, int n, final Rows task) {
        int band = Math.max(1, (n + threads - 1) / threads);
        List<Future<?>> fs = new ArrayList<Future<?>>();
        for (int a = 0; a < n; a += band) {
            final int from = a, to = Math.min(n, a + band);
            fs.add(pool.submit(new Callable<Void>() {
                public Void call() { task.run(from, to); return null; }
            }));
        }
        for (Future<?> f : fs) {
            try { f.get(); } catch (Exception e) { throw new RuntimeException(e); }
        }
    }

    /** Blur with a symmetric kernel k[0..r] (edges repeated). tmp is scratch. */
    private static void blur(ExecutorService pool, int threads, final float[] src, final float[] dst, final float[] tmp,
                             final int W, final int hh, final float[] k) {
        final int r = k.length - 1;
        parallel(pool, threads, hh, new Rows() {
            public void run(int from, int to) {
                for (int y = from; y < to; y++) {
                    int o = y * W;
                    for (int x = 0; x < W; x++) {
                        float s = k[0] * src[o + x];
                        for (int i = 1; i <= r; i++)
                            s += k[i] * (src[o + Math.max(0, x - i)] + src[o + Math.min(W - 1, x + i)]);
                        tmp[o + x] = s;
                    }
                }
            }
        });
        parallel(pool, threads, hh, new Rows() {
            public void run(int from, int to) {
                for (int y = from; y < to; y++) {
                    for (int x = 0; x < W; x++) {
                        float s = k[0] * tmp[y * W + x];
                        for (int i = 1; i <= r; i++)
                            s += k[i] * (tmp[Math.max(0, y - i) * W + x] + tmp[Math.min(hh - 1, y + i) * W + x]);
                        dst[y * W + x] = s;
                    }
                }
            }
        });
    }

    /**
     * Sharpens the picture. noiseSigma is the noise level measured before noise removal (0 if unknown).
     * Returns the blur that was measured, in pixels; 0 means the picture was left alone.
     */
    public static float apply(Finish.Picture pic, float noiseSigma) {
        final int w = pic.width(), h = pic.height();
        // Even a perfect edge is read as slightly blurred, because pixels have size; take that part off.
        float raw = measureBlur(pic);
        final float blurNow = (float) Math.sqrt(Math.max(0, raw * raw - FLOOR * FLOOR));
        lastMeasured = blurNow;
        if (blurNow < minBlur || amount <= 0) return blurNow;
        // a picture only just over the line is sharpened gently
        final float ramp = Math.min(1f, (blurNow - minBlur) / 0.25f + 0.3f);
        final float sp = Math.min(maxPsf, blurNow * psfScale);
        final float[] k = gauss(sp, (int) Math.ceil(2.5 * sp));
        final int r = k.length - 1;
        final int H = iterations * 2 * r + 3;                // each round reaches 2r pixels further out
        final float tau = 0.3f * noiseSigma + 0.4f;
        int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            final int W2 = w + 2 * H;
            int[] above = null;
            for (int y0 = 0; y0 < h; y0 += STRIP) {
                final int rows = Math.min(STRIP, h - y0);
                final int hh = rows + 2 * H;
                int below = Math.min(H, h - y0 - rows);
                final int[] now = pic.read(0, y0, w, rows + below);

                final float[] obs = new float[W2 * hh];
                for (int rr = 0; rr < hh; rr++) {
                    int p = y0 + rr - H;
                    int[] from;
                    int off;
                    if (p < y0) {
                        if (above != null) { from = above; off = rr * w; } else { from = now; off = 0; }
                    } else {
                        from = now;
                        off = Math.min(p - y0, rows + below - 1) * w;
                    }
                    int o = rr * W2;
                    for (int x = 0; x < W2; x++, o++) obs[o] = luma(from[off + Math.min(w - 1, Math.max(0, x - H))]);
                }
                if (y0 + rows < h) {
                    above = new int[H * w];
                    System.arraycopy(now, (rows - H) * w, above, 0, H * w);
                }

                final float[] est = obs.clone(), B = new float[W2 * hh], R = new float[W2 * hh], T = new float[W2 * hh];
                for (int it = 0; it < iterations; it++) {
                    blur(pool, threads, est, B, T, W2, hh, k);
                    parallel(pool, threads, hh, new Rows() {
                        public void run(int from, int to) {
                            for (int i = from * W2; i < to * W2; i++) {
                                float d = obs[i] - B[i];
                                d = d > tau ? d - tau : d < -tau ? d + tau : 0;       // ignore what is probably noise
                                R[i] = 1f + d / Math.max(B[i], 8f);
                            }
                        }
                    });
                    blur(pool, threads, R, B, T, W2, hh, k);
                    parallel(pool, threads, hh, new Rows() {
                        public void run(int from, int to) {
                            for (int i = from * W2; i < to * W2; i++) est[i] = clamp(est[i] * B[i]);
                        }
                    });
                }

                // keep the result within the range of the neighbours (with a little room), so edges do not ring
                final float[] mx = B, mn = R;
                parallel(pool, threads, hh, new Rows() {
                    public void run(int from, int to) {
                        for (int y = from; y < to; y++)
                            for (int x = 0; x < W2; x++) {
                                float hi = -1, lo = 999;
                                for (int i = -2; i <= 2; i++) {
                                    float v = obs[y * W2 + Math.max(0, Math.min(W2 - 1, x + i))];
                                    if (v > hi) hi = v;
                                    if (v < lo) lo = v;
                                }
                                T[y * W2 + x] = hi;
                                mn[y * W2 + x] = lo;
                            }
                    }
                });
                final float[] hiH = T.clone();                       // row-wise maxima; mn holds row-wise minima
                final int[] out = new int[w * rows];
                final float amt = amount * ramp;
                parallel(pool, threads, rows, new Rows() {
                    public void run(int from, int to) {
                        for (int y = from; y < to; y++) {
                            int yy = y + H;
                            for (int x = 0; x < w; x++) {
                                int xx = x + H, i = yy * W2 + xx;
                                float hi = -1, lo = 999;
                                for (int j = -2; j <= 2; j++) {
                                    int rj = Math.max(0, Math.min(hh - 1, yy + j)) * W2 + xx;
                                    if (hiH[rj] > hi) hi = hiH[rj];
                                    if (mn[rj] < lo) lo = mn[rj];
                                }
                                float room = 0.08f * (hi - lo) + 1f;
                                float e = Math.max(lo - room, Math.min(hi + room, est[i]));
                                float delta = amt * (e - obs[i]);
                                int p = now[y * w + x];
                                int nr = (int) (clamp(((p >> 16) & 255) + delta) + 0.5f);
                                int ng = (int) (clamp(((p >> 8) & 255) + delta) + 0.5f);
                                int nb = (int) (clamp((p & 255) + delta) + 0.5f);
                                out[y * w + x] = 0xFF000000 | nr << 16 | ng << 8 | nb;
                            }
                        }
                    }
                });
                pic.write(y0, rows, out);
            }
        } finally {
            pool.shutdown();
        }
        return blurNow;
    }
}
