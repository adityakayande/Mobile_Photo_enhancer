package com.adi.brassbox;

/**
 * The step after merging. Merging lowers noise but leaves the picture looking the same;
 * this spends that headroom on things you can see:
 *   1. open up shadows, judged by the brightness of the surrounding area
 *   2. a little more local contrast
 *   3. richer colour
 *   4. sharpening
 * No Android classes, so it can be tested on a computer. Works in place, strip by strip.
 */
public final class Finish {
    public interface Picture {
        int width();
        int height();
        int[] read(int left, int top, int w, int h);
        void write(int top, int rows, int[] pixels);
    }

    private static final int BLOCK = 32, STRIP = 256, EDGE = 2;

    private static int luma(int p) {
        return (((p >> 16) & 255) * 77 + ((p >> 8) & 255) * 150 + (p & 255) * 29) >> 8;
    }
    private static float clamp(float v) { return v < 0 ? 0 : v > 255 ? 255 : v; }

    public static void apply(Picture pic) {
        int w = pic.width(), h = pic.height();
        int mw = Math.max(2, w / BLOCK), mh = Math.max(2, h / BLOCK);

        // Pass 1: a tiny brightness map of the neighbourhoods, and the darkest/brightest levels.
        float[] sum = new float[mw * mh];
        int[] count = new int[mw * mh], hist = new int[256];
        for (int y0 = 0; y0 < h; y0 += STRIP) {
            int rows = Math.min(STRIP, h - y0);
            int[] px = pic.read(0, y0, w, rows);
            for (int y = 0; y < rows; y += 2) {
                int my = Math.min(mh - 1, (y0 + y) / BLOCK);
                for (int x = 0; x < w; x += 2) {
                    int l = luma(px[y * w + x]), m = my * mw + Math.min(mw - 1, x / BLOCK);
                    sum[m] += l;
                    count[m]++;
                    hist[l]++;
                }
            }
        }
        long total = 0;
        for (int v : hist) total += v;
        int black = 0, white = 255;
        for (long seen = hist[0]; seen < total / 200 && black < 255; seen += hist[++black]) { }
        for (long seen = hist[255]; seen < total / 200 && white > 0; seen += hist[--white]) { }
        black = Math.min(black, 40);
        white = Math.max(white, 210);

        float[] map = new float[mw * mh];
        for (int i = 0; i < map.length; i++) map[i] = count[i] == 0 ? 128 : sum[i] / count[i];
        map = smooth(smooth(map, mw, mh), mw, mh);

        // Pass 2: apply. The last rows of each strip are kept so sharpening reads untouched pixels.
        int[] above = null;
        float scale = 255f / (white - black);
        for (int y0 = 0; y0 < h; y0 += STRIP) {
            int rows = Math.min(STRIP, h - y0);
            int below = Math.min(EDGE, h - y0 - rows);
            int[] src = new int[w * (EDGE + rows + EDGE)];
            int[] now = pic.read(0, y0, w, rows + below);
            System.arraycopy(now, 0, src, EDGE * w, now.length);
            for (int k = 0; k < EDGE; k++) {
                if (above != null) System.arraycopy(above, k * w, src, k * w, w);
                else System.arraycopy(now, 0, src, k * w, w);
                if (k >= below) System.arraycopy(src, (EDGE + rows + below - 1) * w, src, (EDGE + rows + k) * w, w);
            }
            above = new int[w * EDGE];
            System.arraycopy(src, rows * w, above, 0, w * EDGE);

            int[] l = new int[src.length];
            for (int i = 0; i < src.length; i++) l[i] = luma(src[i]);

            int[] out = new int[w * rows];
            for (int y = 0; y < rows; y++) {
                float fy = Math.max(0, Math.min(mh - 1.001f, (y0 + y + 0.5f) / BLOCK - 0.5f));
                int iy = (int) fy;
                float ay = fy - iy;
                for (int x = 0; x < w; x++) {
                    float fx = Math.max(0, Math.min(mw - 1.001f, (x + 0.5f) / BLOCK - 0.5f));
                    int ix = (int) fx;
                    float ax = fx - ix;
                    int k = iy * mw + ix;
                    float around = (map[k] * (1 - ax) + map[k + 1] * ax) * (1 - ay)
                            + (map[k + mw] * (1 - ax) + map[k + mw + 1] * ax) * ay;

                    int i = (y + EDGE) * w + x;
                    int left = x >= 2 ? i - 2 : i, right = x < w - 2 ? i + 2 : i;
                    int blur = (l[left] + l[right] + l[i - 2 * w] + l[i + 2 * w]
                            + l[left - w] + l[right - w] + l[left + w] + l[right + w]) / 8;
                    int fine = l[i] - blur;
                    float sharp = Math.abs(fine) < 3 ? 0 : Math.max(-14, Math.min(14, fine * 0.6f));

                    float before = clamp((l[i] - black) * scale);
                    float dark = 1 - around / 255f;
                    float gain = 1 + 1.1f * dark * dark;                       // shadows only
                    float after = gain * before / (1 + (gain - 1) * before / 255f);   // never clips
                    after = clamp(after + 0.18f * (l[i] - around) + sharp);

                    int p = src[i];
                    int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                    // colour strength follows the brightness change, up to a limit
                    float colour = 1.18f * Math.min(1.8f, (after + 12) / (l[i] + 12));
                    int nr = (int) clamp(after + (r - l[i]) * colour);
                    int ng = (int) clamp(after + (g - l[i]) * colour);
                    int nb = (int) clamp(after + (b - l[i]) * colour);
                    out[y * w + x] = 0xFF000000 | nr << 16 | ng << 8 | nb;
                }
            }
            pic.write(y0, rows, out);
        }
    }

    private static float[] smooth(float[] a, int w, int h) {
        float[] out = new float[a.length];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float s = 0;
                int n = 0;
                for (int j = Math.max(0, y - 1); j <= Math.min(h - 1, y + 1); j++)
                    for (int i = Math.max(0, x - 1); i <= Math.min(w - 1, x + 1); i++) { s += a[j * w + i]; n++; }
                out[y * w + x] = s / n;
            }
        }
        return out;
    }
}
