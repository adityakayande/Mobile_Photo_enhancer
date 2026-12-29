package com.adi.brassbox;

import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.image.AffineTransformOp;
import java.awt.image.BufferedImage;
import java.util.Random;

/**
 * Renders hand-held, noisy photos of a known high-resolution scene, runs the merges, and
 * scores each against the scene as the camera would have seen it. In package
 * com.adi.brassbox so it can reach the package-private settings.
 */
public class SuperResTest {
    static int LW = 1024, LH = 768;

    static class Mem implements Stacker.Frame {
        final int w, h;
        final int[] p;
        Mem(int w, int h, int[] p) { this.w = w; this.h = h; this.p = p; }
        public int width() { return w; }
        public int height() { return h; }
        public int[] read(int l, int t, int rw, int rh) {
            int[] o = new int[rw * rh];
            for (int y = 0; y < rh; y++) System.arraycopy(p, (t + y) * w + l, o, y * rw, rw);
            return o;
        }
        public int[] thumb() {
            int f = Stacker.THUMB, tw = w / f, th = h / f;
            int[] o = new int[tw * th];
            for (int y = 0; y < th; y++) for (int x = 0; x < tw; x++) {
                int r = 0, g = 0, b = 0;
                for (int j = 0; j < f; j++) for (int i = 0; i < f; i++) {
                    int c = p[(y * f + j) * w + x * f + i];
                    r += (c >> 16) & 255; g += (c >> 8) & 255; b += c & 255;
                }
                o[y * tw + x] = 0xFF000000 | (r / (f * f)) << 16 | (g / (f * f)) << 8 | (b / (f * f));
            }
            return o;
        }
    }

    /* ---- the scene: a high-resolution picture, blurred by the lens ---- */
    static int HW, HH;
    static float[][] scene;

    static void makeScene(float lens) {
        HW = LW * 2; HH = LH * 2;
        BufferedImage im = new BufferedImage(HW, HH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = im.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setPaint(new GradientPaint(0, 0, new Color(70, 110, 160), HW, HH, new Color(190, 160, 110)));
        g.fillRect(0, 0, HW, HH);
        Random r = new Random(5);
        for (int i = 0; i < 900; i++) {
            g.setColor(new Color(30 + r.nextInt(200), 30 + r.nextInt(200), 30 + r.nextInt(200)));
            int x = r.nextInt(HW), y = r.nextInt(HH);
            switch (i % 3) {
                case 0: g.fillOval(x, y, 6 + r.nextInt(80), 6 + r.nextInt(80)); break;
                case 1: g.fillRect(x, y, 3 + r.nextInt(100), 2 + r.nextInt(30)); break;
                default: g.setStroke(new BasicStroke(1.2f + r.nextFloat() * 2));
                    g.drawLine(x, y, x + r.nextInt(160) - 80, y + r.nextInt(160) - 80);
            }
        }
        // a zone plate: finer and finer rings, which show aliasing and what can be recovered
        for (int y = 0; y < 500; y++) for (int x = 0; x < 500; x++) {
            double d = (x - 250) * (x - 250) + (y - 250) * (y - 250);
            int v = (int) (128 + 110 * Math.sin(d * 0.0016));
            im.setRGB(60 + x, 60 + y, v << 16 | v << 8 | v);
        }
        g.dispose();
        float[][] raw = new float[3][HW * HH];
        for (int y = 0; y < HH; y++) for (int x = 0; x < HW; x++) {
            int c = im.getRGB(x, y);
            raw[0][y * HW + x] = (c >> 16) & 255; raw[1][y * HW + x] = (c >> 8) & 255; raw[2][y * HW + x] = c & 255;
        }
        scene = new float[3][];
        for (int c = 0; c < 3; c++) scene[c] = blur(raw[c], HW, HH, lens);   // lens blur, in high-res pixels (2 per low-res pixel)
    }

    static float[] blur(float[] a, int w, int h, float sigma) {
        int rad = (int) Math.ceil(sigma * 3);
        float[] k = new float[2 * rad + 1];
        float s = 0;
        for (int i = -rad; i <= rad; i++) s += k[i + rad] = (float) Math.exp(-i * i / (2 * sigma * sigma));
        for (int i = 0; i < k.length; i++) k[i] /= s;
        float[] t = new float[a.length], o = new float[a.length];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            float v = 0;
            for (int i = -rad; i <= rad; i++) v += k[i + rad] * a[y * w + Math.max(0, Math.min(w - 1, x + i))];
            t[y * w + x] = v;
        }
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            float v = 0;
            for (int i = -rad; i <= rad; i++) v += k[i + rad] * t[Math.max(0, Math.min(h - 1, y + i)) * w + x];
            o[y * w + x] = v;
        }
        return o;
    }

    static float bilinear(float[] a, double x, double y) {
        x = Math.max(0, Math.min(HW - 1.001, x));
        y = Math.max(0, Math.min(HH - 1.001, y));
        int ix = (int) x, iy = (int) y;
        float ax = (float) (x - ix), ay = (float) (y - iy);
        int i = iy * HW + ix;
        float p = a[i] + (a[i + 1] - a[i]) * ax, q = a[i + HW] + (a[i + HW + 1] - a[i + HW]) * ax;
        return p + (q - p) * ay;
    }

    /** The scene as seen by a camera at (tx, ty, degrees), on a grid of the given scale and region. */
    static int[] view(double tx, double ty, double deg, int x0, int y0, int cw, int ch, int scale, double noise, long seed) {
        int[] out = new int[cw * scale * ch * scale];
        double c = Math.cos(Math.toRadians(deg)), s = Math.sin(Math.toRadians(deg));
        Random r = new Random(seed);
        for (int Y = 0; Y < ch * scale; Y++) for (int X = 0; X < cw * scale; X++) {
            double px = x0 + (X + 0.5) / scale, py = y0 + (Y + 0.5) / scale;   // continuous low-res coordinates
            double ax = c * (px - LW / 2.0) - s * (py - LH / 2.0) + LW / 2.0 + tx;
            double ay = s * (px - LW / 2.0) + c * (py - LH / 2.0) + LH / 2.0 + ty;
            int v = 0xFF000000;
            for (int k = 0, sh = 16; k < 3; k++, sh -= 8) {
                double val = bilinear(scene[k], 2 * ax - 0.5, 2 * ay - 0.5) + (noise > 0 ? r.nextGaussian() * noise : 0);
                v |= (int) Math.max(0, Math.min(255, Math.round(val))) << sh;
            }
            out[Y * cw * scale + X] = v;
        }
        return out;
    }

    static double psnr(int[] a, int[] b, int w, int h, int border) {
        double se = 0; long n = 0;
        for (int y = border; y < h - border; y++) for (int x = border; x < w - border; x++)
            for (int s = 16; s >= 0; s -= 8) {
                int d = ((a[y * w + x] >> s) & 255) - ((b[y * w + x] >> s) & 255);
                se += d * d; n++;
            }
        return 10 * Math.log10(255.0 * 255.0 / Math.max(1e-9, se / n));
    }

    static int[] bicubic(int[] src, int w, int h, int scale) {
        BufferedImage in = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        in.setRGB(0, 0, w, h, src, 0, w);
        BufferedImage o = new AffineTransformOp(AffineTransform.getScaleInstance(scale, scale),
                AffineTransformOp.TYPE_BICUBIC).filter(in, null);
        return o.getRGB(0, 0, w * scale, h * scale, null, 0, w * scale);
    }

    static Stacker.Output into(final int[] dst, final int width) {
        return new Stacker.Output() {
            public void write(int top, int rows, int[] px) { System.arraycopy(px, 0, dst, top * width, rows * width); }
        };
    }

    static final double[][] MOVES = {{0, 0, 0}, {5.3, -3.7, .25}, {-8.6, 4.4, -.3}, {2.2, 9.1, .2}, {-4.7, -7.9, .35}, {10.4, 1.6, -.15}};

    static Stacker.Frame[] shoot(double noise) {
        Stacker.Frame[] fr = new Stacker.Frame[MOVES.length];
        for (int i = 0; i < fr.length; i++)
            fr[i] = new Mem(LW, LH, view(MOVES[i][0], MOVES[i][1], MOVES[i][2], 0, 0, LW, LH, 1, noise, 40 + i));
        return fr;
    }

    /** Sharpen the same way for every method, trying a few strengths and keeping the best score. */
    static double best(int[] img, int[] truth, int w, int h, int border) {
        double top = psnr(img, truth, w, h, border);
        float[][] ch = new float[3][w * h];
        for (int i = 0; i < w * h; i++) for (int c = 0, sh = 16; c < 3; c++, sh -= 8) ch[c][i] = (img[i] >> sh) & 255;
        float[][] bl = new float[3][];
        for (int c = 0; c < 3; c++) bl[c] = blurGrid(ch[c], w, h, 1.0f);
        for (float amount : new float[]{0.5f, 1f, 1.5f, 2f, 3f}) {
            int[] o = new int[w * h];
            for (int i = 0; i < w * h; i++) {
                int v = 0xFF000000;
                for (int c = 0, sh = 16; c < 3; c++, sh -= 8)
                    v |= Math.max(0, Math.min(255, Math.round(ch[c][i] + amount * (ch[c][i] - bl[c][i])))) << sh;
                o[i] = v;
            }
            top = Math.max(top, psnr(o, truth, w, h, border));
        }
        return top;
    }

    static float[] blurGrid(float[] a, int w, int h, float sigma) {
        int rad = (int) Math.ceil(sigma * 3);
        float[] k = new float[2 * rad + 1];
        float s = 0;
        for (int i = -rad; i <= rad; i++) s += k[i + rad] = (float) Math.exp(-i * i / (2 * sigma * sigma));
        float[] t = new float[a.length], o = new float[a.length];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            float v = 0;
            for (int i = -rad; i <= rad; i++) v += k[i + rad] * a[y * w + Math.max(0, Math.min(w - 1, x + i))];
            t[y * w + x] = v / s;
        }
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            float v = 0;
            for (int i = -rad; i <= rad; i++) v += k[i + rad] * t[Math.max(0, Math.min(h - 1, y + i)) * w + x];
            o[y * w + x] = v / s;
        }
        return o;
    }

    public static void main(String[] args) {
        float[] lenses = {0.6f, 1.0f};
        String[] names = {"sharp lens", "soft lens"};
        for (int li = 0; li < lenses.length; li++) {
            makeScene(lenses[li]);
            for (double noise : new double[]{2, 8}) {
                Stacker.Frame[] frames = shoot(noise);
                int sharp = Stacker.sharpest(frames);
                double[] mv = MOVES[sharp];
                int ref = 0;
                System.out.printf("%n=== %s, noise sigma %.0f, 6 frames; scores in dB, each after its best sharpening ===%n", names[li], noise);

                int[] t1 = view(0, 0, 0, 0, 0, LW, LH, 1, 0, 0);
                int[] t2 = view(0, 0, 0, 0, 0, LW, LH, 2, 0, 0);
                int[] old = new int[LW * LH];
                Stacker.merge(frames, into(old, LW), 1.0);
                int[] told1 = view(mv[0], mv[1], mv[2], 0, 0, LW, LH, 1, 0, 0), told2 = view(mv[0], mv[1], mv[2], 0, 0, LW, LH, 2, 0, 0);
                System.out.printf("same size   one frame            %.2f%n", best(((Mem) frames[ref]).p, t1, LW, LH, 40));
                System.out.printf("            old merge            %.2f%n", best(old, told1, LW, LH, 40));
                for (float sg : new float[]{0.35f, 0.4f, 0.45f}) {
                    SuperRes.sigma = sg;
                    int[] sr = new int[LW * LH];
                    SuperRes.merge(frames, ref, 0, 0, LW, LH, 1, into(sr, LW), 1.0);
                    System.out.printf("            sub-pixel, kernel %.1f %.2f%n", sg, best(sr, t1, LW, LH, 40));
                }
                System.out.printf("2x size     one frame, bicubic   %.2f%n", best(bicubic(((Mem) frames[ref]).p, LW, LH, 2), t2, LW * 2, LH * 2, 80));
                System.out.printf("            old merge, bicubic   %.2f%n", best(bicubic(old, LW, LH, 2), told2, LW * 2, LH * 2, 80));
                for (float sg : new float[]{0.5f, 0.6f, 0.7f, 0.8f}) {
                    SuperRes.sigma = sg;
                    int[] z = new int[LW * LH * 4];
                    SuperRes.merge(frames, ref, 0, 0, LW, LH, 2, into(z, LW * 2), 1.0);
                    System.out.printf("            sub-pixel, kernel %.2f %.2f%n", sg, best(z, t2, LW * 2, LH * 2, 80));
                }
            }
        }
        SuperRes.sigma = 0.4f;

        // something moves in the other frames: does the movement check keep it out of the picture?
        makeScene(0.8f);
        Stacker.Frame[] frames = shoot(4);
        for (int i = 1; i < frames.length; i++) {
            int[] p = ((Mem) frames[i]).p;
            int bx = 200 + i * 90, by = 250 + (i % 2) * 120;
            for (int y = by; y < by + 70; y++) for (int x = bx; x < bx + 70; x++) p[y * LW + x] = 0xFFF0F0F0;
        }
        int[] truth = view(0, 0, 0, 0, 0, LW, LH, 1, 0, 0);
        for (boolean on : new boolean[]{false, true}) {
            SuperRes.robust = on;
            int[] sr = new int[LW * LH];
            SuperRes.merge(frames, 0, 0, 0, LW, LH, 1, into(sr, LW), 1.0);
            System.out.printf("%nwhite squares moving between frames, movement check %s: %.2f dB%n", on ? "on " : "off", psnr(sr, truth, LW, LH, 40));
        }
        SuperRes.robust = true;
    }
}
