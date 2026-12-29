import com.adi.brassbox.Denoise;
import com.adi.brassbox.Finish;

import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Field;
import java.util.Random;
import javax.imageio.ImageIO;

public class DenoiseTest {
    static class Pic implements Finish.Picture {
        final int w, h;
        final int[] px;
        Pic(int w, int h, int[] px) { this.w = w; this.h = h; this.px = px; }
        public int width() { return w; }
        public int height() { return h; }
        public int[] read(int left, int top, int ww, int hh) {
            int[] o = new int[ww * hh];
            for (int y = 0; y < hh; y++) System.arraycopy(px, (top + y) * w + left, o, y * ww, ww);
            return o;
        }
        public void write(int top, int rows, int[] p) { System.arraycopy(p, 0, px, top * w, rows * w); }
    }

    static int W = 480, H = 360;

    static int[] scene() { return scene(0.6); }

    static int[] scene(double camBlur) {
        int[] p = new int[W * H];
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
            double r = 90 + 60.0 * x / W, g = 100 + 50.0 * y / H, b = 130 - 40.0 * x / W;
            if ((x - 110) * (x - 110) + (y - 100) * (y - 100) < 70 * 70) { r = 200; g = 70; b = 60; }
            if ((x - 330) * (x - 330) + (y - 110) * (y - 110) < 55 * 55) { r = 50; g = 150; b = 210; }
            if (y > 220 && y < 300 && x < 240) { double s = Math.sin(x * 0.55 * (1 + x / 160.0)) > 0 ? 1 : 0; r = g = b = 60 + 150 * s; }
            if (y > 220 && y < 300 && x >= 240) { int c = ((x / 3) + (y / 3)) & 1; r = g = b = 80 + 100 * c; }
            if (x + y > 560 && y < 200) { r = 230; g = 220; b = 120; }
            if (Math.abs(y - 330) < 1.2) { r = g = b = 250; }
            if (Math.abs(x - 40) < 1.5 && y > 180) { r = 20; g = 20; b = 20; }
            p[y * W + x] = 0xFF000000 | cl(r) << 16 | cl(g) << 8 | cl(b);
        }
        return camBlur > 0 ? blur(p, W, H, camBlur) : p;          // a camera is never perfectly sharp
    }

    static int cl(double v) { return (int) Math.max(0, Math.min(255, Math.round(v))); }

    static int[] blur(int[] p, int w, int h, double s) {
        int rad = (int) Math.ceil(s * 3);
        double[] k = new double[2 * rad + 1];
        double sum = 0;
        for (int i = -rad; i <= rad; i++) { k[i + rad] = Math.exp(-i * i / (2 * s * s)); sum += k[i + rad]; }
        double[][] c = new double[3][w * h], t = new double[3][w * h];
        for (int i = 0; i < w * h; i++) { c[0][i] = (p[i] >> 16) & 255; c[1][i] = (p[i] >> 8) & 255; c[2][i] = p[i] & 255; }
        for (int ch = 0; ch < 3; ch++) {
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                double a = 0;
                for (int i = -rad; i <= rad; i++) a += k[i + rad] * c[ch][y * w + Math.max(0, Math.min(w - 1, x + i))];
                t[ch][y * w + x] = a / sum;
            }
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                double a = 0;
                for (int i = -rad; i <= rad; i++) a += k[i + rad] * t[ch][Math.max(0, Math.min(h - 1, y + i)) * w + x];
                c[ch][y * w + x] = a / sum;
            }
        }
        int[] o = new int[w * h];
        for (int i = 0; i < w * h; i++) o[i] = 0xFF000000 | cl(c[0][i]) << 16 | cl(c[1][i]) << 8 | cl(c[2][i]);
        return o;
    }

    /** noise of std sigma per channel; corr > 0 smooths it first (as a merge does) and rescales to keep the std. */
    static int[] noisy(int[] clean, double sigma, double corr, long seed) {
        Random rnd = new Random(seed);
        double[][] n = new double[3][W * H];
        for (int ch = 0; ch < 3; ch++) for (int i = 0; i < W * H; i++) n[ch][i] = rnd.nextGaussian();
        if (corr > 0) {
            for (int ch = 0; ch < 3; ch++) {
                int[] tmp = new int[W * H];
                for (int i = 0; i < W * H; i++) { int v = cl(128 + 40 * n[ch][i]); tmp[i] = 0xFF000000 | v << 16 | v << 8 | v; }
                int[] b = blur(tmp, W, H, corr);
                double m = 0, s2 = 0;
                for (int i = 0; i < W * H; i++) { double v = (b[i] & 255) - 128; m += v; s2 += v * v; }
                double sd = Math.sqrt(s2 / (W * H) - (m / (W * H)) * (m / (W * H)));
                for (int i = 0; i < W * H; i++) n[ch][i] = ((b[i] & 255) - 128) / sd;
            }
        }
        int[] o = new int[W * H];
        for (int i = 0; i < W * H; i++) {
            int r = cl(((clean[i] >> 16) & 255) + sigma * n[0][i]);
            int g = cl(((clean[i] >> 8) & 255) + sigma * n[1][i]);
            int b = cl((clean[i] & 255) + sigma * n[2][i]);
            o[i] = 0xFF000000 | r << 16 | g << 8 | b;
        }
        return o;
    }

    static double psnr(int[] a, int[] b) {
        double s = 0;
        for (int i = 0; i < a.length; i++) {
            for (int sh = 0; sh <= 16; sh += 8) { double d = ((a[i] >> sh) & 255) - ((b[i] >> sh) & 255); s += d * d; }
        }
        return 10 * Math.log10(255.0 * 255.0 / (s / (a.length * 3.0)));
    }

    static void set(String name, float v) throws Exception {
        Field f = Denoise.class.getDeclaredField(name);
        f.setAccessible(true);
        f.setFloat(null, v);
    }

    static float fineOf() throws Exception { Field f = Denoise.class.getDeclaredField("lastFine"); f.setAccessible(true); return f.getFloat(null); }
    static float coarseOf() throws Exception { Field f = Denoise.class.getDeclaredField("lastCoarse"); f.setAccessible(true); return f.getFloat(null); }

    static void save(int[] p, int w, int h, String path) throws Exception {
        BufferedImage im = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        im.setRGB(0, 0, w, h, p, 0, w);
        ImageIO.write(im, "png", new File(path));
    }

    public static void main(String[] a) throws Exception {
        if (a.length >= 2 && !a[0].equals("sweep")) {                       // real picture: input, output
            BufferedImage im = ImageIO.read(new File(a[0]));
            int w = im.getWidth(), h = im.getHeight();
            int[] px = im.getRGB(0, 0, w, h, null, 0, w);
            long t = System.currentTimeMillis();
            float s = Denoise.apply(new Pic(w, h, px));
            System.out.println("measured noise " + s + " levels, " + (System.currentTimeMillis() - t) + " ms for " + w + "x" + h);
            save(px, w, h, a[1]);
            return;
        }
        int[] clean = scene();
        double[][] cases = {{8, 0}, {8, 0.4}, {8, 0.6}, {8, 0.8}, {4, 0.6}, {4, 0}, {12, 0}, {0, 0}};
        for (double[] c : cases) {
            int[] nz = noisy(clean, c[0], c[1], 5);
            int[] d = nz.clone();
            float est = Denoise.apply(new Pic(W, H, d));
            double best = 0, bs = 0;
            for (double s = 0.5; s <= 2.0; s += 0.25) { double p = psnr(clean, blur(nz, W, H, s)); if (p > best) { best = p; bs = s; } }
            System.out.printf("noise %.0f corr %.1f  true luma sigma ~%.1f, measured %.1f (fine %.2f coarse %.2f) | noisy %.2f dB  denoised %.2f dB  best gaussian blur %.2f dB (s=%.2f)%n",
                    c[0], c[1], c[0] * 0.67, est, fineOf(), coarseOf(), psnr(clean, nz), psnr(clean, d), best, bs);
            if (c[0] == 8 && c[1] == 0) { save(nz, W, H, "dn_noisy.png"); save(d, W, H, "dn_clean.png"); save(clean, W, H, "dn_truth.png"); }
        }
        if (a.length == 1) {                       // sweeps: lambdaLuma lambdaChroma
            int[] nz = noisy(clean, 8, 0, 5);
            for (float ll : new float[]{0.6f, 1.0f, 1.5f, 2.2f})
                for (float lc : new float[]{3f, 6f, 12f}) {
                    set("lambdaLuma", ll); set("lambdaChroma", lc);
                    int[] d = nz.clone();
                    Denoise.apply(new Pic(W, H, d));
                    System.out.printf("lambdaLuma %.1f lambdaChroma %.0f -> %.2f dB%n", ll, lc, psnr(clean, d));
                }
        }
    }
}
