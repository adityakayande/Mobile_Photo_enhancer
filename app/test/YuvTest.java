package com.adi.brassbox;

import android.media.Image;
import java.nio.ByteBuffer;

/** Feeds YuvFrame the two memory layouts real cameras use, and checks the pictures come back right. */
public class YuvTest {
    static Image.Plane plane(final byte[] data, final int rowStride, final int pixelStride) {
        return new Image.Plane() {
            public int getRowStride() { return rowStride; }
            public int getPixelStride() { return pixelStride; }
            public ByteBuffer getBuffer() { return ByteBuffer.wrap(data); }
        };
    }

    /** layout 0: three separate planes, rows padded. layout 1: colour interleaved (NV21 style), rows padded. */
    static Image makeImage(final int[] rgb, final int w, final int h, int layout) {
        int cw = w / 2, ch = h / 2;
        int ys = w + 16;
        byte[] y = new byte[ys * h];
        int[][] cu = new int[ch][cw], cv = new int[ch][cw];
        for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) {
            int p = rgb[j * w + i], r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
            y[j * ys + i] = (byte) Math.round(0.299 * r + 0.587 * g + 0.114 * b);
            cu[j / 2][i / 2] += Math.round(128 + (-0.169 * r - 0.331 * g + 0.5 * b));
            cv[j / 2][i / 2] += Math.round(128 + (0.5 * r - 0.419 * g - 0.081 * b));
        }
        final Image.Plane[] planes = new Image.Plane[3];
        planes[0] = plane(y, ys, 1);
        if (layout == 0) {
            int cs = cw + 8;
            byte[] u = new byte[cs * ch], v = new byte[cs * ch];
            for (int j = 0; j < ch; j++) for (int i = 0; i < cw; i++) { u[j * cs + i] = (byte) (cu[j][i] / 4); v[j * cs + i] = (byte) (cv[j][i] / 4); }
            planes[1] = plane(u, cs, 1);
            planes[2] = plane(v, cs, 1);
        } else {
            int cs = w + 32;                                  // interleaved: pixel stride 2
            byte[] uv = new byte[cs * ch];
            for (int j = 0; j < ch; j++) for (int i = 0; i < cw; i++) { uv[j * cs + 2 * i] = (byte) (cv[j][i] / 4); uv[j * cs + 2 * i + 1] = (byte) (cu[j][i] / 4); }
            // V comes first in the buffer, U one byte later, both stepping by 2 (as NV21 is reported)
            byte[] vbuf = uv, ubuf = java.util.Arrays.copyOfRange(uv, 1, uv.length);
            planes[1] = plane(ubuf, cs, 2);
            planes[2] = plane(vbuf, cs, 2);
        }
        final int fw = w, fh = h;
        return new Image() {
            public int getWidth() { return fw; }
            public int getHeight() { return fh; }
            public Plane[] getPlanes() { return planes; }
        };
    }

    public static void main(String[] a) {
        SuperResTest.LW = 1024; SuperResTest.LH = 768;
        SuperResTest.makeScene(0.8f);
        Stacker.Frame[] rgb = SuperResTest.shoot(6);
        int w = 1024, h = 768;

        for (int layout = 0; layout < 2; layout++) {
            YuvFrame f = YuvFrame.copy(makeImage(((SuperResTest.Mem) rgb[1]).p, w, h, layout));
            int[] back = f.read(0, 0, w, h);
            System.out.printf("layout %d (%s): picture comes back at %.1f dB, size %dx%d%n", layout,
                    layout == 0 ? "three planes, padded rows" : "interleaved colour, padded rows",
                    SuperResTest.psnr(back, ((SuperResTest.Mem) rgb[1]).p, w, h, 4), f.width(), f.height());
            int[] part = f.read(101, 57, 200, 90);                       // an odd-positioned rectangle
            int diff = 0;
            for (int j = 0; j < 90; j++) for (int i = 0; i < 200; i++) if (part[j * 200 + i] != back[(57 + j) * w + 101 + i]) diff++;
            int[] t = f.thumb(), tm = rgb[1].thumb();
            double tp = SuperResTest.psnr(t, tm, w / 8, h / 8, 1);
            System.out.printf("   rectangle read matches whole read: %s; thumbnail %dx%d matches at %.1f dB%n",
                    diff == 0 ? "yes" : diff + " pixels differ", w / 8, h / 8, tp);
        }

        // the whole merge, on frames that went through YUV
        Stacker.Frame[] yuv = new Stacker.Frame[rgb.length];
        for (int i = 0; i < rgb.length; i++) yuv[i] = YuvFrame.copy(makeImage(((SuperResTest.Mem) rgb[i]).p, w, h, i % 2));
        int[] truth = SuperResTest.view(0, 0, 0, 0, 0, w, h, 1, 0, 0);
        SuperRes.sigma = 0.4f;
        int[] viaRgb = new int[w * h], viaYuv = new int[w * h];
        SuperRes.merge(rgb, 0, 0, 0, w, h, 1, SuperResTest.into(viaRgb, w), 1.0);
        int used = SuperRes.merge(yuv, 0, 0, 0, w, h, 1, SuperResTest.into(viaYuv, w), 1.0);
        System.out.printf("merge of 6 noisy frames: straight from RGB %.2f dB, through YUV %.2f dB (used %d frames)%n",
                SuperResTest.psnr(viaRgb, truth, w, h, 40), SuperResTest.psnr(viaYuv, truth, w, h, 40), used);
    }
}
