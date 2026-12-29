import com.adi.brassbox.Stacker;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.geom.AffineTransform;
import java.util.Random;

/** Runs the merging code on made-up photos where the true picture is known, and scores it. */
public class StackerTest {
    static final int W = 2048, H = 1536;

    static class Mem implements Stacker.Frame {
        final int[] p;
        Mem(int[] p) { this.p = p; }
        public int width() { return W; }
        public int height() { return H; }
        public int[] read(int l, int t, int w, int h) {
            int[] o = new int[w * h];
            for (int y = 0; y < h; y++) System.arraycopy(p, (t + y) * W + l, o, y * w, w);
            return o;
        }
        public int[] thumb() {
            int f = Stacker.THUMB, tw = W / f, th = H / f;
            int[] o = new int[tw * th];
            for (int y = 0; y < th; y++) for (int x = 0; x < tw; x++) {
                int r = 0, g = 0, b = 0;
                for (int j = 0; j < f; j++) for (int i = 0; i < f; i++) {
                    int c = p[(y * f + j) * W + x * f + i];
                    r += (c >> 16) & 255; g += (c >> 8) & 255; b += c & 255;
                }
                o[y * tw + x] = 0xFF000000 | (r / (f * f)) << 16 | (g / (f * f)) << 8 | (b / (f * f));
            }
            return o;
        }
    }

    static BufferedImage scene() {
        BufferedImage im = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = im.createGraphics();
        g.setPaint(new GradientPaint(0, 0, new Color(40, 90, 150), W, H, new Color(180, 140, 90)));
        g.fillRect(0, 0, W, H);
        Random r = new Random(3);
        for (int i = 0; i < 700; i++) {
            g.setColor(new Color(40 + r.nextInt(170), 40 + r.nextInt(170), 40 + r.nextInt(170)));
            if (i % 2 == 0) g.fillOval(r.nextInt(W), r.nextInt(H), 8 + r.nextInt(90), 8 + r.nextInt(90));
            else g.fillRect(r.nextInt(W), r.nextInt(H), 4 + r.nextInt(120), 3 + r.nextInt(40));
        }
        g.dispose();
        return im;
    }

    /** A hand-held shot: moved, slightly turned, darkened or brightened, and noisy. */
    static int[] shot(BufferedImage src, double dx, double dy, double degrees, double exposure, double noise, long seed) {
        BufferedImage im = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = im.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(src, 0, 0, null);   // fills the border
        AffineTransform t = AffineTransform.getTranslateInstance(dx, dy);
        t.rotate(Math.toRadians(degrees), W / 2.0, H / 2.0);
        g.drawImage(src, t, null);
        g.dispose();
        int[] p = im.getRGB(0, 0, W, H, null, 0, W);
        Random r = new Random(seed);
        for (int i = 0; i < p.length; i++) {
            int out = 0xFF000000;
            for (int s = 16; s >= 0; s -= 8) {
                double v = ((p[i] >> s) & 255) * exposure + r.nextGaussian() * noise;
                out |= (int) Math.max(0, Math.min(255, Math.round(v))) << s;
            }
            p[i] = out;
        }
        return p;
    }

    static double psnr(int[] a, int[] b) {
        double se = 0; long n = 0;
        for (int y = 40; y < H - 40; y++) for (int x = 40; x < W - 40; x++) for (int s = 16; s >= 0; s -= 8) {
            int d = ((a[y * W + x] >> s) & 255) - ((b[y * W + x] >> s) & 255);
            se += d * d; n++;
        }
        return 10 * Math.log10(255.0 * 255.0 / (se / n));
    }

    static Stacker.Output into(final int[] out) {
        return new Stacker.Output() {
            public void write(int top, int rows, int[] px) { System.arraycopy(px, 0, out, top * W, rows * W); }
        };
    }

    public static void main(String[] args) {
        BufferedImage s = scene();
        int[] truth = s.getRGB(0, 0, W, H, null, 0, W);
        double[][] moves = {{0, 0, 0}, {17, -9, .2}, {-22, 13, -.3}, {8, 25, .15}, {-31, -18, .25}, {12, 4, -.1}};
        Stacker.Frame[] frames = new Stacker.Frame[moves.length];
        for (int i = 0; i < moves.length; i++)
            frames[i] = new Mem(shot(s, moves[i][0], moves[i][1], moves[i][2], 1, 14, 100 + i));
        // score against the true picture moved the same way as whichever frame is chosen
        int ref = Stacker.sharpest(frames);
        int[] target = shot(s, moves[ref][0], moves[ref][1], moves[ref][2], 1, 0, 1);
        int[] out = new int[W * H];
        long t = System.currentTimeMillis();
        int used = Stacker.merge(frames, into(out), 1.0);
        System.out.printf("merge: used %d/%d, %.1f s, single shot %.1f dB -> merged %.1f dB%n", used, frames.length,
                (System.currentTimeMillis() - t) / 1000.0, psnr(((Mem) frames[ref]).p, target), psnr(out, target));

        Stacker.Frame[] hdr = {
            new Mem(shot(s, 9, -6, 0, .45, 3, 1)),
            new Mem(shot(s, 0, 0, 0, 1.3, 3, 2)),
            new Mem(shot(s, -14, 10, 0, 2.6, 3, 3))};
        Stacker.fuse(hdr, into(out));
        int clipNormal = 0, clipFused = 0;
        for (int i = 0; i < out.length; i++) {
            if (((((Mem) hdr[1]).p[i] >> 8) & 255) >= 250) clipNormal++;
            if (((out[i] >> 8) & 255) >= 250) clipFused++;
        }
        System.out.printf("hdr: washed-out pixels %.1f%% in the normal shot -> %.1f%% after fusion%n",
                100.0 * clipNormal / out.length, 100.0 * clipFused / out.length);
    }
}
