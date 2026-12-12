package dev.wfassistant.mobile;

import android.graphics.Bitmap;
import android.util.Base64;

import java.util.BitSet;

final class SurvivalClock {
    static final long UNREADABLE = -1;
    private static final int LEFT = 42, TOP = 48, WIDTH = 120, HEIGHT = 330;
    private static final int MAX_MINUTE_DIGITS = 6;
    // HUD labels and digits at the virtual screen's 1280 × 720 resolution.
    private static final Shape SURVIVAL = new Shape(46, 19,
            "MAwAgAMADAMA4AAAwwAAHADgOAD8/z/4/w/+/w///wM4AMDAAAAGADgwAMD5HwYMADj+BwADAA/gAP8/wAEc4P8ffIAB+P8HH2AAAAPA5v8HwACA+f8BMABggAEADAAYYAAAAwAGGOAHD4DBBwA=");
    private static final Shape TIME = new Shape(41, 15,
            "ABAAAAAAIJj/APxAYP8BmP0DAAIx+2cABGMGwvwJxg+EGROA3wgzJgAzE+ZPAGYmzJgAzECYMQH4gTB/AjEAYQAEZwDDAAgGgIcBHAA=");
    private static final Shape TIME_CORE = new Shape(41, 15,
            "AAAAAAAAIJj/AHxAIAABiMAAAAIQ+QMABCMCgvwIxgcECRGAyQgSIgAREeRHACIkSIgARECQEAH4gCAjAhAAQQAEAwCCAAgGgAMBGAA=");
    private static final Shape[][] DIGITS = {
            {new Shape(8, 13, "GH5mw8PDw8PDw2Z+GA=="), new Shape(9, 13, "OPgYM2bc8GHDxo0Z44MD"),
                    new Shape(8, 12, "EHzGhoOCgoKChsR8")},
            {new Shape(7, 12, "nw+Hw+FwOBzO3wc="), new Shape(7, 11, "jweDwWAwGAzGHw=="),
                    new Shape(8, 13, "GB4eGBgYGBgYGBj/fw=="), new Shape(7, 13, "iMeDwWAwGAwG4/8H")},
            {new Shape(8, 13, "PH9zYGBwMDgcDgb//w=="), new Shape(8, 12, "BH5AwMBgYDAYHA7/")},
            {new Shape(8, 13, "PH9i4GB8PGDAwON/PA=="), new Shape(8, 13, "HH9iYGA4PGDgwON/HA=="),
                    new Shape(8, 12, "CH9gQGAwGGDAwGB+"), new Shape(8, 12, "EH7AwMBgOMCBgML+"),
                    new Shape(8, 13, "Pn9xYHA8PnDg4OF/Pg==")},
            {new Shape(9, 13, "4OBBw8aMmTFj/4EBAwYM"), new Shape(9, 13, "cODhY8fOnLlx//+DAwcG")},
            {new Shape(8, 13, "fn4GBgZ+YsDAwOF/HA=="), new Shape(7, 11, "v0Eg8IGBwWDYBw=="),
                    new Shape(8, 13, "fn8HBwM/YuDg4GF/HA==")},
            {new Shape(8, 13, "OPwGAgM7b8PDw8Z8OA==")},
            {new Shape(8, 12, "//9gYDAwEBgYGBgc")},
            {new Shape(8, 13, "PH5nZ2Y+PH7nw+d+PA=="), new Shape(8, 13, "PH5DQ2YuPGPDw+N+GA==")},
            {new Shape(7, 13, "HN94OBz6uUCg+McB"), new Shape(8, 13, "HD9jY+Pj/95gYHA/Hg==")}
    };
    private static final Shape COLON = new Shape(3, 9, "PwDsAg==");
    private static final Shape TALL_COLON = new Shape(3, 10, "+gFgHw==");
    private static final Shape COLON_CORE = new Shape(2, 8, "D/A=");

    private static final BinaryRows.Template TIME_LABEL = new BinaryRows.Template(TIME.width, TIME.height, TIME.mask);
    private static final BinaryRows.Template TIME_CORE_LABEL = new BinaryRows.Template(TIME_CORE.width, TIME_CORE.height, TIME_CORE.mask);
    private static final BinaryRows.Template SURVIVAL_LABEL = new BinaryRows.Template(SURVIVAL.width, SURVIVAL.height, SURVIVAL.mask);
    private final BinaryRows whiteRows = new BinaryRows(WIDTH, HEIGHT);
    private final BinaryRows whiteMidRows = new BinaryRows(WIDTH, HEIGHT);
    private final BinaryRows whiteCoreRows = new BinaryRows(WIDTH, HEIGHT);
    private final BinaryRows dimRows = new BinaryRows(WIDTH, HEIGHT);
    private final int[] pixels = new int[WIDTH * HEIGHT];
    private final boolean[] white = new boolean[pixels.length];
    private final boolean[] whiteMid = new boolean[pixels.length];
    private final boolean[] whiteCore = new boolean[pixels.length];
    private final boolean[] dim = new boolean[pixels.length];

    long read(Bitmap frame) {
        if (!ScanRegions.valid(frame)) return UNREADABLE;
        ScanRegions.read(frame, pixels, LEFT, TOP, WIDTH, HEIGHT);
        for (int i = 0; i < pixels.length; i++) {
            int r = (pixels[i] >> 16) & 255, g = (pixels[i] >> 8) & 255, b = pixels[i] & 255;
            int min = Math.min(r, Math.min(g, b));
            int spread = Math.max(r, Math.max(g, b)) - min;
            white[i] = min >= 170 && spread <= 45;
            whiteMid[i] = min >= 205 && spread <= 45;
            whiteCore[i] = min >= 250;
            dim[i] = min >= 30 && min <= 90 && spread <= 19;
        }
        whiteRows.pack(white, WIDTH);
        whiteMidRows.pack(whiteMid, WIDTH);
        whiteCoreRows.pack(whiteCore, WIDTH);
        dimRows.pack(dim, WIDTH);
        for (int y = 40; y < HEIGHT - 34; y++) {
            for (int x = 9; x <= 30; x++) {
                // Two strokes give a cheap filter before matching the complete label.
                int start = (y + 3) * WIDTH + x;
                if (!white[start] || !white[start + 4]) continue;
                long seconds = UNREADABLE;
                if (TIME_LABEL.score(whiteRows, x, y) >= 0.78) seconds = readValue(white, x, y + 16);
                if (seconds < 0 && whiteMid[start] && whiteMid[start + 4]
                        && TIME_LABEL.score(whiteMidRows, x, y) >= 0.78) {
                    seconds = readValue(whiteMid, x, y + 16);
                }
                if (seconds < 0 && whiteCore[start] && whiteCore[start + 4]
                        && TIME_CORE_LABEL.score(whiteCoreRows, x, y) >= 0.86) {
                    seconds = readValue(whiteCore, x, y + 16);
                }
                if (seconds >= 0 && hasSurvivalLabel(x + 1, y)) return seconds;
            }
        }
        return UNREADABLE;
    }

    private boolean hasSurvivalLabel(int x, int timeY) {
        for (int y = Math.max(0, timeY - 160); y <= timeY - 45; y++) {
            for (int offset = -2; offset <= 2; offset++) {
                int left = x + offset;
                if (SURVIVAL_LABEL.score(whiteRows, left, y) >= 0.76
                        || SURVIVAL_LABEL.score(whiteCoreRows, left, y) >= 0.76) return true;
                // Loot popups can dim the survival title while leaving the clock fully visible.
                if (Math.abs(timeY - y - 84) <= 4 && SURVIVAL_LABEL.score(dimRows, left, y) >= 0.71) return true;
            }
        }
        return false;
    }

    private long readValue(boolean[] foreground, int x, int y) {
        int start = x - 2;
        while (start <= x + 2 && !occupied(foreground, start, y)) start++;
        if (start > x + 2) return UNREADABLE;
        int minutes = 0, seconds = 0, minuteDigits = 0, secondDigits = 0;
        boolean haveColon = false;
        while (start < WIDTH - 12) {
            int end = start;
            while (end - start <= 11 && occupied(foreground, end, y)) end++;
            int width = end - start;
            if (width == 0 || width > 11) return UNREADABLE;
            int top = y, bottom = y + 13;
            while (top < bottom && !occupiedRow(foreground, start, end, top)) top++;
            while (bottom > top && !occupiedRow(foreground, start, end, bottom - 1)) bottom--;
            int height = bottom - top;
            if (!haveColon && width <= 4 && height >= 7 && height <= 10
                    && isColon(foreground, start, top, width, height)) {
                if (minuteDigits == 0) return UNREADABLE;
                haveColon = true;
            } else {
                int digit = identifyDigit(foreground, start, top, width, height);
                if (digit < 0) return UNREADABLE;
                if (haveColon) {
                    seconds = seconds * 10 + digit;
                    if (++secondDigits == 2) return seconds < 60 ? minutes * 60L + seconds : UNREADABLE;
                } else {
                    minutes = minutes * 10 + digit;
                    if (++minuteDigits > MAX_MINUTE_DIGITS) return UNREADABLE;
                }
            }
            start = end + 1;
            while (start <= end + 4 && !occupied(foreground, start, y)) start++;
            if (start > end + 4) return UNREADABLE;
        }
        return UNREADABLE;
    }

    private boolean isColon(boolean[] foreground, int x, int y, int width, int height) {
        return COLON.score(foreground, x, y, width, height) >= 0.73
                || TALL_COLON.score(foreground, x, y, width, height) >= 0.73
                || COLON_CORE.score(foreground, x, y, width, height) >= 0.73;
    }

    private boolean occupied(boolean[] foreground, int x, int y) {
        for (int dy = 0; dy < 13; dy++) {
            if (foreground[(y + dy) * WIDTH + x]) return true;
        }
        return false;
    }

    private boolean occupiedRow(boolean[] foreground, int left, int right, int y) {
        for (int x = left; x < right; x++) {
            if (foreground[y * WIDTH + x]) return true;
        }
        return false;
    }

    private int identifyDigit(boolean[] foreground, int x, int y, int width, int height) {
        if (width < 5 || height < 11) return -1;
        double best = 0, second = 0;
        int result = -1;
        for (int digit = 0; digit < DIGITS.length; digit++) {
            double score = 0;
            for (Shape shape : DIGITS[digit]) score = Math.max(score, shape.score(foreground, x, y, width, height));
            if (score > best) {
                second = best;
                best = score;
                result = digit;
            } else {
                second = Math.max(second, score);
            }
        }
        return best >= 0.80 && best - second >= 0.05 ? result : -1;
    }

    static double scoreDigitCell(int digit, boolean[] frame, int stride, int x, int y) {
        double best = 0;
        for (Shape shape : DIGITS[digit]) {
            for (int width = 7; width <= 9; width++) {
                for (int offset = 0; offset <= 10 - width; offset++) {
                    best = Math.max(best, shape.score(frame, stride, x + offset, y, width, 13));
                }
            }
        }
        return best;
    }

    private record Shape(int width, int height, BitSet mask, int area) {
        Shape(int width, int height, String encoded) {
            this(width, height, BitSet.valueOf(Base64.decode(encoded, Base64.DEFAULT)));
        }

        private Shape(int width, int height, BitSet mask) {
            this(width, height, mask, mask.cardinality());
        }

        double score(boolean[] frame, int x, int y, int observedWidth, int observedHeight) {
            return score(frame, WIDTH, x, y, observedWidth, observedHeight);
        }

        double score(boolean[] frame, int stride, int x, int y, int observedWidth, int observedHeight) {
            int shared = 0, observed = 0;
            for (int row = 0; row < height; row++) {
                int offset = (y + (row * observedHeight + observedHeight / 2) / height) * stride + x;
                for (int col = 0; col < width; col++) {
                    if (!frame[offset + (col * observedWidth + observedWidth / 2) / width]) continue;
                    observed++;
                    if (mask.get(row * width + col)) shared++;
                }
            }
            return 2.0 * shared / (area + observed);
        }
    }
}
