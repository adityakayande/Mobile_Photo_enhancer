package android.media;

import java.nio.ByteBuffer;

/** Test-only stand-in for Android's Image, so YuvFrame can run on a computer. */
public abstract class Image implements AutoCloseable {
    public abstract int getWidth();
    public abstract int getHeight();
    public abstract Plane[] getPlanes();
    public void close() { }

    public abstract static class Plane {
        public abstract int getRowStride();
        public abstract int getPixelStride();
        public abstract ByteBuffer getBuffer();
    }
}
