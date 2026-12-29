package com.adi.brassbox;

import android.media.Image;

import java.nio.ByteBuffer;

/**
 * One uncompressed camera frame (YUV 4:2:0), copied out of the camera's buffer.
 *
 * JPEG frames have already been smoothed by the phone and then squeezed into 8x8 blocks.
 * This is the picture before that, so the fine detail the merge looks for is still there.
 * Brightness (Y) is stored at full size, colour (U, V) at half size, as the camera makes it.
 */
public final class YuvFrame implements Stacker.Frame {
    private final int w, h, cw;
    private final byte[] y, u, v;

    private YuvFrame(int w, int h) {
        this.w = w;
        this.h = h;
        this.cw = w / 2;
        y = new byte[w * h];
        u = new byte[cw * (h / 2)];
        v = new byte[cw * (h / 2)];
    }

    /** Copy a frame out of an Image. Handles any row padding and interleaved colour the camera uses. */
    public static YuvFrame copy(Image image) {
        int w = image.getWidth() & ~1, h = image.getHeight() & ~1;
        YuvFrame f = new YuvFrame(w, h);
        Image.Plane[] planes = image.getPlanes();
        copyPlane(planes[0], w, h, f.y);
        copyPlane(planes[1], w / 2, h / 2, f.u);
        copyPlane(planes[2], w / 2, h / 2, f.v);
        return f;
    }

    private static void copyPlane(Image.Plane plane, int width, int height, byte[] dst) {
        ByteBuffer src = plane.getBuffer();
        int rowStride = plane.getRowStride(), pixelStride = plane.getPixelStride();
        if (pixelStride == 1) {
            for (int r = 0; r < height; r++) {
                int pos = r * rowStride;
                if (pos >= src.limit()) break;
                src.position(pos);
                src.get(dst, r * width, Math.min(width, src.remaining()));
            }
        } else {
            byte[] row = new byte[(width - 1) * pixelStride + 1];
            for (int r = 0; r < height; r++) {
                int pos = r * rowStride;
                if (pos >= src.limit()) break;
                src.position(pos);
                int n = Math.min(row.length, src.remaining());
                src.get(row, 0, n);
                int o = r * width;
                for (int c = 0; c < width && c * pixelStride < n; c++) dst[o + c] = row[c * pixelStride];
            }
        }
    }

    private static int clamp(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }

    public int width() { return w; }
    public int height() { return h; }

    /** A rectangle of the frame as ARGB pixels. */
    public int[] read(int left, int top, int rw, int rh) {
        int[] out = new int[rw * rh];
        for (int j = 0; j < rh; j++) {
            int row = top + j, yo = row * w + left, co = (row >> 1) * cw, o = j * rw;
            for (int i = 0; i < rw; i++) {
                int ci = co + ((left + i) >> 1);
                int Y = y[yo + i] & 255, U = (u[ci] & 255) - 128, V = (v[ci] & 255) - 128;
                out[o + i] = 0xFF000000
                        | clamp(Y + ((359 * V) >> 8)) << 16
                        | clamp(Y - ((88 * U + 183 * V) >> 8)) << 8
                        | clamp(Y + ((454 * U) >> 8));
            }
        }
        return out;
    }

    /** The frame shrunk by Stacker.THUMB in each direction. */
    public int[] thumb() {
        int f = Stacker.THUMB, tw = w / f, th = h / f;
        int[] out = new int[tw * th];
        for (int ty = 0; ty < th; ty++) {
            for (int tx = 0; tx < tw; tx++) {
                int sum = 0;
                for (int j = 0; j < f; j += 2) {
                    int yo = (ty * f + j) * w + tx * f;
                    for (int i = 0; i < f; i += 2) sum += y[yo + i] & 255;
                }
                int Y = sum / ((f / 2) * (f / 2));
                int ci = ((ty * f + f / 2) >> 1) * cw + ((tx * f + f / 2) >> 1);
                int U = (u[ci] & 255) - 128, V = (v[ci] & 255) - 128;
                out[ty * tw + tx] = 0xFF000000
                        | clamp(Y + ((359 * V) >> 8)) << 16
                        | clamp(Y - ((88 * U + 183 * V) >> 8)) << 8
                        | clamp(Y + ((454 * U) >> 8));
            }
        }
        return out;
    }
}
