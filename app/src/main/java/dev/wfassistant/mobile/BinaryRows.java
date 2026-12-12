package dev.wfassistant.mobile;

import java.util.BitSet;

/** Row-major bit masks with a sentinel word for unaligned 64-bit windows. */
final class BinaryRows {
    private final int stride;
    private final long[] data;

    BinaryRows(int width, int height) {
        stride = (width + 63) / 64 + 1;
        data = new long[stride * height];
    }

    void set(int x, int y) {
        data[y * stride + (x >>> 6)] |= 1L << x;
    }

    void pack(boolean[] pixels, int width) {
        java.util.Arrays.fill(data, 0);
        for (int y = 0, i = 0; i < pixels.length; y++) {
            for (int x = 0; x < width; x++, i++) if (pixels[i]) set(x, y);
        }
    }

    static final class Template {
        private final int height, words, area;
        private final long[] bits;
        private final long lastMask;

        Template(int width, int height, BitSet source) {
            this.height = height;
            words = (width + 63) / 64;
            area = source.cardinality();
            lastMask = -1L >>> (words * 64 - width);
            bits = new long[words * height];
            for (int i = source.nextSetBit(0); i >= 0; i = source.nextSetBit(i + 1)) {
                int x = i % width;
                bits[(i / width) * words + (x >>> 6)] |= 1L << x;
            }
        }

        double score(BinaryRows image, int x, int y) {
            int offset = y * image.stride + (x >>> 6), shift = x & 63;
            int observed = 0, matches = 0, index = 0;
            for (int row = 0; row < height; row++, offset += image.stride) {
                for (int i = 0; i < words; i++) {
                    long window = image.data[offset + i] >>> shift;
                    if (shift != 0) window |= image.data[offset + i + 1] << (64 - shift);
                    if (i == words - 1) window &= lastMask;
                    observed += Long.bitCount(window);
                    matches += Long.bitCount(window & bits[index++]);
                }
            }
            return 2.0 * matches / (area + observed);
        }
    }
}
