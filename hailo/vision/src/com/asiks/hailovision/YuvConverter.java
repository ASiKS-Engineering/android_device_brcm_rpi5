package com.asiks.hailovision;

import android.media.Image;

import java.nio.ByteBuffer;

/** YUV_420_888 to packed RGB888 (BT.601), written straight into the shared frame buffer. */
final class YuvConverter {
    private YuvConverter() {}

    static void toRgb(Image image, ByteBuffer out) {
        final int w = image.getWidth();
        final int h = image.getHeight();
        final Image.Plane[] planes = image.getPlanes();
        final ByteBuffer yBuf = planes[0].getBuffer();
        final ByteBuffer uBuf = planes[1].getBuffer();
        final ByteBuffer vBuf = planes[2].getBuffer();
        final int yRow = planes[0].getRowStride();
        final int uvRow = planes[1].getRowStride();
        final int uvPixel = planes[1].getPixelStride();

        final byte[] row = new byte[w * 3];
        out.position(0);
        for (int y = 0; y < h; y++) {
            final int yBase = y * yRow;
            final int uvBase = (y >> 1) * uvRow;
            int o = 0;
            for (int x = 0; x < w; x++) {
                final int yy = yBuf.get(yBase + x) & 0xff;
                final int uvIndex = uvBase + (x >> 1) * uvPixel;
                final int u = (uBuf.get(uvIndex) & 0xff) - 128;
                final int v = (vBuf.get(uvIndex) & 0xff) - 128;
                row[o++] = clamp(yy + ((1436 * v) >> 10));
                row[o++] = clamp(yy - ((352 * u + 731 * v) >> 10));
                row[o++] = clamp(yy + ((1815 * u) >> 10));
            }
            out.put(row);
        }
    }

    private static byte clamp(int v) {
        return (byte) (v < 0 ? 0 : Math.min(v, 255));
    }
}
