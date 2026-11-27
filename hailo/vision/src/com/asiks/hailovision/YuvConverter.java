package com.asiks.hailovision;

import android.media.Image;

import java.nio.ByteBuffer;

/**
 * YUV_420_888 to packed RGB888 (BT.601), written straight into the shared frame buffer. Optionally produces the same
 * picture as ARGB ints for the viewer in the same pass. The planes are copied into arrays first: reading them through
 * ByteBuffer.get() per pixel was ~8x slower (77 ms for 640x480).
 */
final class YuvConverter {
    private byte[] mY = new byte[0];
    private byte[] mU = new byte[0];
    private byte[] mV = new byte[0];
    private byte[] mRow = new byte[0];

    void toRgb(Image image, ByteBuffer out, int[] argb) {
        final int w = image.getWidth();
        final int h = image.getHeight();
        final Image.Plane[] planes = image.getPlanes();
        final int yRow = planes[0].getRowStride();
        final int uvRow = planes[1].getRowStride();
        final int uvPixel = planes[1].getPixelStride();

        mY = copy(planes[0].getBuffer(), mY);
        mU = copy(planes[1].getBuffer(), mU);
        mV = copy(planes[2].getBuffer(), mV);
        if (mRow.length < w * 3) mRow = new byte[w * 3];

        final byte[] yBuf = mY;
        final byte[] uBuf = mU;
        final byte[] vBuf = mV;
        final byte[] row = mRow;
        out.position(0);
        for (int y = 0; y < h; y++) {
            final int yBase = y * yRow;
            final int uvBase = (y >> 1) * uvRow;
            final int argbBase = y * w;
            int o = 0;
            for (int x = 0; x < w; x += 2) {
                final int uvIndex = uvBase + (x >> 1) * uvPixel;
                final int u = (uBuf[uvIndex] & 0xff) - 128;
                final int v = (vBuf[uvIndex] & 0xff) - 128;
                final int rAdd = (1436 * v) >> 10;
                final int gSub = (352 * u + 731 * v) >> 10;
                final int bAdd = (1815 * u) >> 10;
                for (int k = 0; k < 2 && x + k < w; k++) {
                    final int yy = yBuf[yBase + x + k] & 0xff;
                    final int r = clamp(yy + rAdd);
                    final int g = clamp(yy - gSub);
                    final int b = clamp(yy + bAdd);
                    row[o++] = (byte) r;
                    row[o++] = (byte) g;
                    row[o++] = (byte) b;
                    if (argb != null) argb[argbBase + x + k] = 0xff000000 | (r << 16) | (g << 8) | b;
                }
            }
            out.put(row, 0, w * 3);
        }
    }

    /** Copies everything that is left in the plane buffer into {@code dst} (grown when needed). */
    private static byte[] copy(ByteBuffer src, byte[] dst) {
        final ByteBuffer b = src.duplicate();
        final int n = b.remaining();
        if (dst.length < n) dst = new byte[n];
        b.get(dst, 0, n);
        return dst;
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }
}
