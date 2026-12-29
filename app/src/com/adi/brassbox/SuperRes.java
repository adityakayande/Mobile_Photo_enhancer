package com.adi.brassbox;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Sub-pixel multi-frame merge. No Android classes, so it can be tested on a computer.
 *
 * Stacker lines frames up to whole pixels, which blurs the average by up to half a pixel.
 * Here every frame is lined up to a fraction of a pixel, and each of its pixels is treated as
 * a measurement taken at a known, slightly different position. The output pixel is a weighted
 * average of every measurement near it (a narrow Gaussian), so detail that fell between pixels
 * in one frame is picked up by another.
 *
 *   1. Motion: for each 32x32 tile (on a half-size copy) search for the whole-pixel match, then
 *      refine with Lucas-Kanade: use the image gradient to solve for the leftover fraction.
 *   2. Cleanup: tiles that disagree with their neighbours, or have no texture to lock onto,
 *      take the neighbours' motion. The tile motions are blended into a smooth field.
 *   3. Check: where a frame still does not match the reference after alignment (something
 *      moved), its weight is reduced or removed for that 8x8 patch.
 *   4. Merge: gather every frame's pixels around each output position, weighted by distance.
 *      With scale 2 the output has twice the pixels in each direction, which is real zoom.
 */
public final class SuperRes {
    static final int CELL = 8;
    static final int TILE = 32;
    private static final int SEARCH = 6;
    private static final int OUT_ROWS = 128;
    private static final float Q = 0.25f;
    private static final int LUT_N = 256;
    private static final float LUT_SCALE = 128f;

    /** Width of the averaging kernel in reference pixels. Smaller is sharper but needs more frames. */
    static float sigma = 0.40f;
    /** Tests switch this off to see what the movement check is worth. */
    static boolean robust = true;

    private static final class Motion {
        float[] dx, dy;      // where the reference pixel is in this frame, per 8x8 cell (full-size pixels)
        byte[] rob;          // 0..255 trust for each cell
        float minDy, maxDy;
        float gain = 1f;
    }

    private static int luma(int p) {
        return (((p >> 16) & 255) * 77 + ((p >> 8) & 255) * 150 + (p & 255) * 29) >> 8;
    }

    private static void run(ExecutorService pool, List<Callable<Void>> jobs) {
        try {
            for (Future<Void> f : pool.invokeAll(jobs)) f.get();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** Brightness of each 2x2 block (sum of four, 0..1020). Alignment works on this. */
    private static short[] halfRes(Stacker.Frame f) {
        int w = f.width(), h = f.height(), hw = w / 2, hh = h / 2;
        short[] out = new short[hw * hh];
        for (int y = 0; y < hh; y += 128) {
            int rows = Math.min(128, hh - y);
            int[] px = f.read(0, 2 * y, 2 * hw, 2 * rows);
            for (int j = 0; j < rows; j++) {
                for (int i = 0; i < hw; i++) {
                    int a = 2 * j * 2 * hw + 2 * i, b = a + 2 * hw;
                    out[(y + j) * hw + i] = (short) (luma(px[a]) + luma(px[a + 1]) + luma(px[b]) + luma(px[b + 1]));
                }
            }
        }
        return out;
    }

    private static double average(short[] a) {
        long s = 0;
        int n = 0;
        for (int i = 0; i < a.length; i += 7) { s += a[i]; n++; }
        return (double) s / n;
    }

    private static float sample(short[] f, int hw, float x, float y) {
        int ix = (int) x, iy = (int) y, i = iy * hw + ix;
        float ax = x - ix, ay = y - iy;
        float a = f[i] + (f[i + 1] - f[i]) * ax, b = f[i + hw] + (f[i + hw + 1] - f[i + hw]) * ax;
        return (a + (b - a) * ay) * Q;
    }

    /* ---------------------------------------------------------------- motion ---------------------------------------------------------------- */

    /** Offset of one tile, in half-size pixels: res = {dx, dy, 1 if the tile had enough texture}. */
    private static void solveTile(short[] R, short[] F, int hw, int hh, int tx, int ty,
                                  int gx, int gy, float gain, float[] res) {
        int x0 = tx * TILE, y0 = ty * TILE, x1 = Math.min(hw, x0 + TILE), y1 = Math.min(hh, y0 + TILE);

        // whole-pixel search around the whole-picture guess
        long best = Long.MAX_VALUE;
        int bx = gx, by = gy;
        for (int dy = gy - SEARCH; dy <= gy + SEARCH; dy++) {
            for (int dx = gx - SEARCH; dx <= gx + SEARCH; dx++) {
                long sad = 0;
                int n = 0;
                for (int y = y0 + 1; y < y1 - 1; y += 2) {
                    int yy = y + dy;
                    if (yy < 0 || yy >= hh) continue;
                    int ro = y * hw, fo = yy * hw;
                    for (int x = x0 + 1; x < x1 - 1; x += 2) {
                        int xx = x + dx;
                        if (xx < 0 || xx >= hw) continue;
                        int d = (int) (F[fo + xx] * gain) - R[ro + x];
                        sad += d < 0 ? -d : d;
                        n++;
                    }
                }
                if (n < 40) continue;
                long score = sad * 64 / n + Math.abs(dx - gx) + Math.abs(dy - gy);
                if (score < best) { best = score; bx = dx; by = dy; }
            }
        }
        res[0] = bx;
        res[1] = by;
        res[2] = 0;
        if (best == Long.MAX_VALUE) return;

        // gradient of the reference over the tile
        int tw = x1 - x0, th = y1 - y0, cnt = 0;
        int[] xs = new int[tw * th], ys = new int[tw * th];
        float[] gxs = new float[tw * th], gys = new float[tw * th], rs = new float[tw * th];
        double hxx = 0, hxy = 0, hyy = 0;
        for (int y = Math.max(y0, 1); y < Math.min(y1, hh - 1); y++) {
            for (int x = Math.max(x0, 1); x < Math.min(x1, hw - 1); x++) {
                int i = y * hw + x;
                float gxv = (R[i + 1] - R[i - 1]) * Q * 0.5f, gyv = (R[i + hw] - R[i - hw]) * Q * 0.5f;
                xs[cnt] = x; ys[cnt] = y; gxs[cnt] = gxv; gys[cnt] = gyv; rs[cnt] = R[i] * Q;
                hxx += gxv * gxv; hxy += gxv * gyv; hyy += gyv * gyv;
                cnt++;
            }
        }
        if (cnt < 200) return;
        double det = hxx * hyy - hxy * hxy, tr = hxx + hyy;
        double minEig = tr / 2 - Math.sqrt(Math.max(0, tr * tr / 4 - det));
        if (minEig < 20.0 * cnt || det <= 0) return;      // too flat to measure a fraction of a pixel

        // Lucas-Kanade: use the gradient to solve for the leftover fraction, a few times over
        float ox = 0, oy = 0;
        for (int it = 0; it < 6; it++) {
            double bxs = 0, bys = 0;
            int used = 0;
            for (int k = 0; k < cnt; k++) {
                float fx = xs[k] + bx + ox, fy = ys[k] + by + oy;
                if (fx < 0 || fy < 0 || fx > hw - 1.001f || fy > hh - 1.001f) continue;
                float e = sample(F, hw, fx, fy) * gain - rs[k];
                bxs += gxs[k] * e;
                bys += gys[k] * e;
                used++;
            }
            if (used < cnt / 2) return;
            double sx = -(hyy * bxs - hxy * bys) / det, sy = -(hxx * bys - hxy * bxs) / det;
            ox += sx;
            oy += sy;
            if (Math.abs(sx) < 0.004 && Math.abs(sy) < 0.004) break;
        }
        if (Math.abs(ox) > 1.5f || Math.abs(oy) > 1.5f) { ox = 0; oy = 0; }
        res[0] = bx + ox;
        res[1] = by + oy;
        res[2] = 1;
    }

    private static float median(float[] a, int n) {
        float[] c = Arrays.copyOf(a, n);
        Arrays.sort(c);
        return c[n / 2];
    }

    /** Drop tiles that disagree with their neighbours; give every unreliable tile its neighbours' motion. */
    private static void cleanup(float[] dx, float[] dy, boolean[] good, int ntx, int nty, int gx, int gy) {
        boolean[] keep = good.clone();
        float[] mx = new float[8], my = new float[8];
        for (int ty = 0; ty < nty; ty++) {
            for (int tx = 0; tx < ntx; tx++) {
                int k = ty * ntx + tx;
                if (!good[k]) continue;
                int n = 0;
                for (int j = Math.max(0, ty - 1); j <= Math.min(nty - 1, ty + 1); j++)
                    for (int i = Math.max(0, tx - 1); i <= Math.min(ntx - 1, tx + 1); i++) {
                        int q = j * ntx + i;
                        if (q != k && good[q]) { mx[n] = dx[q]; my[n] = dy[q]; n++; }
                    }
                if (n >= 3 && (Math.abs(dx[k] - median(mx, n)) > 2 || Math.abs(dy[k] - median(my, n)) > 2)) keep[k] = false;
            }
        }
        for (int pass = 0; pass < 8; pass++) {
            List<Integer> filled = new ArrayList<Integer>();
            float[] nx = dx.clone(), ny = dy.clone();
            for (int ty = 0; ty < nty; ty++) {
                for (int tx = 0; tx < ntx; tx++) {
                    int k = ty * ntx + tx;
                    if (keep[k]) continue;
                    float sx = 0, sy = 0;
                    int n = 0;
                    for (int j = Math.max(0, ty - 1); j <= Math.min(nty - 1, ty + 1); j++)
                        for (int i = Math.max(0, tx - 1); i <= Math.min(ntx - 1, tx + 1); i++) {
                            int q = j * ntx + i;
                            if (keep[q]) { sx += dx[q]; sy += dy[q]; n++; }
                        }
                    if (n > 0) { nx[k] = sx / n; ny[k] = sy / n; filled.add(k); }
                }
            }
            if (filled.isEmpty()) break;
            System.arraycopy(nx, 0, dx, 0, dx.length);
            System.arraycopy(ny, 0, dy, 0, dy.length);
            for (int k : filled) keep[k] = true;
        }
        for (int k = 0; k < keep.length; k++) if (!keep[k]) { dx[k] = gx; dy[k] = gy; }
    }

    private static float blend(float[] t, int ntx, int nty, float cx, float cy) {
        int i0 = (int) cx, j0 = (int) cy, i1 = Math.min(ntx - 1, i0 + 1), j1 = Math.min(nty - 1, j0 + 1);
        float ax = cx - i0, ay = cy - j0;
        float a = t[j0 * ntx + i0] * (1 - ax) + t[j0 * ntx + i1] * ax;
        float b = t[j1 * ntx + i0] * (1 - ax) + t[j1 * ntx + i1] * ax;
        return a * (1 - ay) + b * ay;
    }

    private static Motion estimate(final short[] R, final short[] F, final int hw, final int hh,
                                   final int w, final int h, final int gx, final int gy,
                                   final float gain, ExecutorService pool) {
        final int ntx = (hw + TILE - 1) / TILE, nty = (hh + TILE - 1) / TILE;
        final float[] tdx = new float[ntx * nty], tdy = new float[ntx * nty];
        final boolean[] good = new boolean[ntx * nty];
        List<Callable<Void>> jobs = new ArrayList<Callable<Void>>();
        for (int ty = 0; ty < nty; ty++) {
            final int row = ty;
            jobs.add(new Callable<Void>() {
                public Void call() {
                    float[] res = new float[3];
                    for (int tx = 0; tx < ntx; tx++) {
                        solveTile(R, F, hw, hh, tx, row, gx, gy, gain, res);
                        int k = row * ntx + tx;
                        tdx[k] = res[0]; tdy[k] = res[1]; good[k] = res[2] > 0;
                    }
                    return null;
                }
            });
        }
        run(pool, jobs);
        cleanup(tdx, tdy, good, ntx, nty, gx, gy);

        // blend the tile motions into one value per 8x8 cell
        final int cw8 = (w + CELL - 1) / CELL, ch8 = (h + CELL - 1) / CELL;
        final Motion m = new Motion();
        m.gain = gain;
        m.dx = new float[cw8 * ch8];
        m.dy = new float[cw8 * ch8];
        m.rob = new byte[cw8 * ch8];
        m.minDy = Float.MAX_VALUE;
        m.maxDy = -Float.MAX_VALUE;
        for (int cy = 0; cy < ch8; cy++) {
            float hy = (cy * CELL + CELL / 2f - 0.5f - 0.5f) / 2f;
            float tcy = Math.max(0, Math.min(nty - 1, (hy - (TILE / 2f - 0.5f)) / TILE));
            for (int cx = 0; cx < cw8; cx++) {
                float hx = (cx * CELL + CELL / 2f - 0.5f - 0.5f) / 2f;
                float tcx = Math.max(0, Math.min(ntx - 1, (hx - (TILE / 2f - 0.5f)) / TILE));
                int c = cy * cw8 + cx;
                m.dx[c] = 2 * blend(tdx, ntx, nty, tcx, tcy);
                m.dy[c] = 2 * blend(tdy, ntx, nty, tcx, tcy);
                m.minDy = Math.min(m.minDy, m.dy[c]);
                m.maxDy = Math.max(m.maxDy, m.dy[c]);
            }
        }

        // trust: how well does this frame match the reference after alignment?
        final float[] score = new float[cw8 * ch8];
        jobs = new ArrayList<Callable<Void>>();
        for (int cy = 0; cy < ch8; cy++) {
            final int row = cy;
            jobs.add(new Callable<Void>() {
                public Void call() {
                    for (int cx = 0; cx < cw8; cx++) {
                        int c = row * cw8 + cx;
                        float ox = m.dx[c] / 2, oy = m.dy[c] / 2, sum = 0;
                        int n = 0;
                        for (int j = 0; j < 4; j++) {
                            int y = row * 4 + j;
                            if (y >= hh) continue;
                            for (int i = 0; i < 4; i++) {
                                int x = cx * 4 + i;
                                if (x >= hw) continue;
                                float fx = x + ox, fy = y + oy;
                                if (fx < 0 || fy < 0 || fx > hw - 1.001f || fy > hh - 1.001f) continue;
                                sum += Math.abs(sample(F, hw, fx, fy) * gain - R[y * hw + x] * Q);
                                n++;
                            }
                        }
                        score[c] = n >= 6 ? sum / n : -1;
                    }
                    return null;
                }
            });
        }
        run(pool, jobs);
        int n = 0;
        float[] valid = new float[score.length];
        for (float s : score) if (s >= 0) valid[n++] = s;
        float noise = n > 0 ? median(valid, n) : 5;
        float lo = noise * 1.35f + 2, hi = lo + noise * 1.2f + 6;
        for (int c = 0; c < score.length; c++) {
            float s = score[c];
            float t = s < 0 ? 0 : !robust || s <= lo ? 1 : s >= hi ? 0 : (hi - s) / (hi - lo);
            m.rob[c] = (byte) Math.round(t * 255);
        }
        return m;
    }

    /* ---------------------------------------------------------------- merge ---------------------------------------------------------------- */

    private static void accumulate(int[] px, int top, int rowsRead, int w, int h, Motion m, int x0, int y0,
                                   int scale, int outW, int Y0, int ya, int yb,
                                   float[] sr, float[] sg, float[] sb, float[] sw, float[] lut, int cw8, int ch8, boolean wide) {
        int span = wide ? 3 : 2;
        float inv = 1f / scale, gain = m.gain;
        for (int Y = ya; Y < yb; Y++) {
            float v = y0 + (Y0 + Y + 0.5f) * inv - 0.5f;
            int cy = Math.min(ch8 - 1, Math.max(0, ((int) v) >> 3));
            int o = Y * outW;
            for (int X = 0; X < outW; X++, o++) {
                float u = x0 + (X + 0.5f) * inv - 0.5f;
                int c = cy * cw8 + Math.min(cw8 - 1, Math.max(0, ((int) u) >> 3));
                int rb = m.rob[c] & 255;
                if (rb == 0) continue;
                float fx = u + m.dx[c], fy = v + m.dy[c];
                int ix = wide ? Math.round(fx) - 1 : (int) Math.floor(fx), iy = wide ? Math.round(fy) - 1 : (int) Math.floor(fy);
                float rw = rb * (1f / 255f);
                for (int j = 0; j < span; j++) {
                    int yy = iy + j;
                    if (yy < top || yy >= top + rowsRead || yy >= h) continue;
                    float ddy = yy - fy, dy2 = ddy * ddy;
                    int ro = (yy - top) * w;
                    for (int i = 0; i < span; i++) {
                        int xx = ix + i;
                        if (xx < 0 || xx >= w) continue;
                        float ddx = xx - fx;
                        int li = (int) ((ddx * ddx + dy2) * LUT_SCALE);
                        if (li >= LUT_N) continue;
                        float wt = lut[li] * rw, g = wt * gain;
                        int p = px[ro + xx];
                        sr[o] += ((p >> 16) & 255) * g;
                        sg[o] += ((p >> 8) & 255) * g;
                        sb[o] += (p & 255) * g;
                        sw[o] += wt;
                    }
                }
            }
        }
    }

    /**
     * Merge the frames into one picture. (x0, y0, cw, ch) is the part of the reference frame to
     * produce; the output is (cw*scale) x (ch*scale), delivered to out in strips. Returns the
     * number of frames used. gamma below 1 brightens (night).
     */
    public static int merge(Stacker.Frame[] frames, int ref, int x0, int y0, int cw, int ch,
                            int scale, Stacker.Output out, double gamma) {
        final int w = frames[0].width(), h = frames[0].height(), hw = w / 2, hh = h / 2;
        int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            final int cw8 = (w + CELL - 1) / CELL, ch8 = (h + CELL - 1) / CELL;
            Motion[] motion = new Motion[frames.length];
            Motion still = new Motion();
            still.dx = new float[cw8 * ch8];
            still.dy = new float[cw8 * ch8];
            still.rob = new byte[cw8 * ch8];
            Arrays.fill(still.rob, (byte) 255);
            motion[ref] = still;

            // alignment
            short[] refHalf = halfRes(frames[ref]);
            int[] refThumb = Stacker.lumas(frames[ref].thumb());
            double refMean = average(refHalf), refSharp = Stacker.sharpness(frames[ref]);
            int tw = w / Stacker.THUMB, th = h / Stacker.THUMB, used = 1;
            for (int i = 0; i < frames.length; i++) {
                if (i == ref || Stacker.sharpness(frames[i]) < refSharp * 0.5) continue;   // too blurry to help
                int[] g = Stacker.globalShift(refThumb, Stacker.lumas(frames[i].thumb()), tw, th);
                if (g[2] > 25) continue;                                                      // a different scene
                short[] half = halfRes(frames[i]);
                float gain = (float) Math.max(0.8, Math.min(1.25, refMean / Math.max(1, average(half))));
                motion[i] = estimate(refHalf, half, hw, hh, w, h, g[0] * Stacker.THUMB / 2, g[1] * Stacker.THUMB / 2, gain, pool);
                used++;
            }
            refHalf = null;

            // merge, one strip of output rows at a time
            final int outW = cw * scale, outH = ch * scale;
            float[] lut = new float[LUT_N];
            for (int i = 0; i < LUT_N; i++) lut[i] = (float) Math.exp(-(i / LUT_SCALE) / (2 * sigma * sigma));
            int[] gam = new int[256];
            for (int i = 0; i < 256; i++) gam[i] = (int) Math.round(255 * Math.pow(i / 255.0, gamma));
            final boolean wide = sigma > 0.45f;          // a wider kernel reaches past the nearest 2x2 pixels
            final float[] sr = new float[outW * OUT_ROWS], sg = new float[outW * OUT_ROWS],
                    sb = new float[outW * OUT_ROWS], sw = new float[outW * OUT_ROWS];

            for (int Y0 = 0; Y0 < outH; Y0 += OUT_ROWS) {
                final int rows = Math.min(OUT_ROWS, outH - Y0);
                Arrays.fill(sr, 0, outW * rows, 0f);
                Arrays.fill(sg, 0, outW * rows, 0f);
                Arrays.fill(sb, 0, outW * rows, 0f);
                Arrays.fill(sw, 0, outW * rows, 0f);
                float vmin = y0 + (Y0 + 0.5f) / scale - 0.5f, vmax = y0 + (Y0 + rows - 0.5f) / scale - 0.5f;
                for (int f = 0; f < frames.length; f++) {
                    final Motion m = motion[f];
                    if (m == null) continue;
                    final int top = Math.max(0, (int) Math.floor(vmin + m.minDy) - 1);
                    final int bot = Math.min(h, (int) Math.ceil(vmax + m.maxDy) + 3);
                    if (bot <= top) continue;
                    final int[] px = frames[f].read(0, top, w, bot - top);
                    final int rowsRead = bot - top, startY = Y0, xx0 = x0, yy0 = y0, sc = scale;
                    final float[] lutF = lut;
                    List<Callable<Void>> jobs = new ArrayList<Callable<Void>>();
                    int band = (rows + threads * 2 - 1) / (threads * 2);
                    for (int ya = 0; ya < rows; ya += band) {
                        final int a = ya, b = Math.min(rows, ya + band);
                        jobs.add(new Callable<Void>() {
                            public Void call() {
                                accumulate(px, top, rowsRead, w, h, m, xx0, yy0, sc, outW, startY, a, b, sr, sg, sb, sw, lutF, cw8, ch8, wide);
                                return null;
                            }
                        });
                    }
                    run(pool, jobs);
                }
                int[] pixels = new int[outW * rows];
                for (int i = 0; i < pixels.length; i++) {
                    float ws = sw[i];
                    if (ws < 1e-6f) { pixels[i] = 0xFF000000; continue; }
                    int r = Math.min(255, Math.max(0, Math.round(sr[i] / ws)));
                    int g = Math.min(255, Math.max(0, Math.round(sg[i] / ws)));
                    int bl = Math.min(255, Math.max(0, Math.round(sb[i] / ws)));
                    pixels[i] = 0xFF000000 | gam[r] << 16 | gam[g] << 8 | gam[bl];
                }
                out.write(Y0, rows, pixels);
            }
            return used;
        } finally {
            pool.shutdown();
        }
    }
}
