package dev.wfassistant.mobile;

import android.graphics.Bitmap;
import android.util.Base64;

import java.util.BitSet;

final class SurvivalAlerts {
    static final int UNREADABLE = -1;
    private static final int LEFT = 101, TOP = 60, WIDTH = 62, HEIGHT = 230;
    private static final int DIGIT_WIDTH = 10, DIGIT_HEIGHT = 13;
    private static final Mask TITLE = new Mask(50, 15,
            "EBAAAgBgQMjACMD/gCAAIQAwAMI//j9gCCQTGANAEPhGMAiAPwD5ByAAMADCDIAAYBAMEfB/8P/wzAAMwBAE8AcgAEAAQASAABgZcBMAAjDEOPzz/0MYBhDA/w9wAA==");
    private static final Mask FAILURE = new Mask(88, 20,
            "AAAAAAAAgAAAAADAAAbAAADGAAAAAUDgB2AAAMYA8A8BYH8A8P8BwgAwiAEgYQAYwAD/fzCJfzBgAC5gAP9/MIl/OGAAwjiAwQAwyRA8YACAD4DAADBJEDxgAOA/wMAAMGkQNmAAf/AHwAAw6RCw/x8DAcD//zGJGDBgAAABwP//MYkJMGAAAAEAwAGwCQkwYAD+/wFgAbAJDzBgAICBATADoAgGMGAAwIABOAaAAgYwYABggAEcDMAGDzBgADCAAA44YIwZMP8fHMCAA/AgyDAwAAAHfMAAwBFoYA==");

    // Each glyph occupies a fixed HUD cell. White and red samples share the same positions.
    private static final Mask[][] DIGITS = {
            {digit("cPDDjGGGGWaYYYYRxgw+MAA=")},
            {digit("YPDBBwgwwAADCCCAAAJ/AAA="), digit("cPPNN9gwwAADCCCAAAJ/AAA=")},
            {digit("EPABDDDAAAMEGDBgwIB/AAA=")},
            {},
            {},
            {digit("/vnjgANu+EMMYIABJow/MAA=")},
            {digit("YODDAAEGmOGMYYYRxhg+IAA=")},
            {},
            {digit("MPBDCCGMYIEHMYYZZhg/MAA="), digit("+PDDCGGMYIMHMYYZZhg/MAA="), digit("//97yDnu+MOHMYYZZhg/MAA=")},
            {digit("MPBhjCGGGcYcZoABAowfEAA="), digit("ePBhjCGGGcYeZoABAowfEAA=")}
    };
    private static final Mask[] PERCENT = {
            new Mask(15, 13, "DAAJgohARCASEMlIkhCJQEQAIggRgAQBAQ=="),
            new Mask(15, 13, "HoQJwohgRDASmMlIkhCJQEYgIwgRgAQBAQ=="),
            new Mask(15, 13, "/43bw6xgZrATmMn5shCJQEYgIwgRhAUBAQ=="),
            new Mask(15, 13, "/g/bw+hhZjATkMnZshGJQEYgIwgRhAUBAQ==")
    };

    private static final BinaryRows.Template OXYGEN_LABEL = new BinaryRows.Template(TITLE.width, TITLE.height, TITLE.bits);
    private final BinaryRows whiteRows = new BinaryRows(WIDTH, HEIGHT);
    private final BinaryRows redRows = new BinaryRows(WIDTH, HEIGHT);
    private final BinaryRows grayRows = new BinaryRows(WIDTH, HEIGHT);
    private final int[] pixels = new int[WIDTH * HEIGHT];
    private final boolean[] white = new boolean[pixels.length];
    private final boolean[] gray = new boolean[pixels.length];
    private final boolean[] red = new boolean[pixels.length];
    private final int[] failurePixels = new int[276 * 72];
    private final boolean[] gold = new boolean[failurePixels.length];

    boolean missionFailed(Bitmap frame) {
        if (!ScanRegions.valid(frame)) return false;
        int width = 276;
        ScanRegions.read(frame, failurePixels, 923, 383, width, 72);
        for (int i = 0; i < failurePixels.length; i++) {
            int r = (failurePixels[i] >> 16) & 255;
            int g = (failurePixels[i] >> 8) & 255;
            int b = failurePixels[i] & 255;
            gold[i] = r >= 180 && g >= 150 && r - b >= 25 && r - g <= 70;
        }
        for (int y = 2; y <= 10; y += 2) {
            for (int x = 2; x <= 10; x += 2) {
                if (FAILURE.score(gold, width, x, y, 3) >= 0.81) return true;
            }
        }
        return false;
    }

    int oxygen(Bitmap frame) {
        if (!ScanRegions.valid(frame)) return UNREADABLE;
        ScanRegions.read(frame, pixels, LEFT, TOP, WIDTH, HEIGHT);
        for (int i = 0; i < pixels.length; i++) {
            int r = (pixels[i] >> 16) & 255, g = (pixels[i] >> 8) & 255, b = pixels[i] & 255;
            int min = Math.min(r, Math.min(g, b));
            int spread = Math.max(r, Math.max(g, b)) - min;
            white[i] = min >= 205 && spread <= 45;
            gray[i] = min >= 98 && spread <= 36;
            red[i] = r >= 155 && r - g >= 95 && r - b >= 90;
        }
        whiteRows.pack(white, WIDTH);
        grayRows.pack(gray, WIDTH);
        redRows.pack(red, WIDTH);
        for (int y = 0; y <= HEIGHT - 31; y++) {
            for (int x = 2; x <= 6; x++) {
                boolean whiteTitle = OXYGEN_LABEL.score(whiteRows, x, y) >= 0.78;
                if (whiteTitle) {
                    int value = readPercent(white, x, y + 18);
                    if (value >= 0) return value;
                }
                if (whiteTitle || OXYGEN_LABEL.score(redRows, x, y) >= 0.72
                        || OXYGEN_LABEL.score(grayRows, x, y) >= 0.78) {
                    int value = readPercent(red, x, y + 18);
                    if (value >= 0) return value;
                }
            }
        }
        return UNREADABLE;
    }

    private int readPercent(boolean[] ink, int x, int y) {
        for (int count = 1; count <= 3; count++) {
            int percentX = x + count * DIGIT_WIDTH;
            if (bestScore(PERCENT, ink, percentX, y) < 0.77) continue;
            int value = 0;
            for (int col = 0; col < count; col++) {
                int digit = readDigit(ink, x + col * DIGIT_WIDTH, y);
                if (digit < 0 || col == 0 && digit == 0 && count > 1) {
                    value = UNREADABLE;
                    break;
                }
                value = value * 10 + digit;
            }
            if (value >= 0 && value <= 100) return value;
        }
        return UNREADABLE;
    }

    private int readDigit(boolean[] ink, int x, int y) {
        int bestDigit = UNREADABLE;
        double best = 0, second = 0;
        for (int digit = 0; digit < DIGITS.length; digit++) {
            double score = bestScore(DIGITS[digit], ink, x, y);
            score = Math.max(score, SurvivalClock.scoreDigitCell(digit, ink, WIDTH, x, y));
            if (score > best) {
                second = best;
                best = score;
                bestDigit = digit;
            } else second = Math.max(second, score);
        }
        return best >= 0.76 && best - second >= 0.035 ? bestDigit : UNREADABLE;
    }

    private static double bestScore(Mask[] shapes, boolean[] ink, int x, int y) {
        double best = 0;
        for (Mask shape : shapes) best = Math.max(best, shape.score(ink, WIDTH, x, y, 1));
        return best;
    }

    private static Mask digit(String data) { return new Mask(DIGIT_WIDTH, DIGIT_HEIGHT, data); }

    private record Mask(int width, int height, BitSet bits, int size) {
        Mask(int width, int height, String data) {
            this(width, height, BitSet.valueOf(Base64.decode(data, Base64.DEFAULT)));
        }

        private Mask(int width, int height, BitSet bits) {
            this(width, height, bits, bits.cardinality());
        }

        double score(boolean[] ink, int stride, int x, int y, int step) {
            int matches = 0, observed = 0;
            for (int row = 0; row < height; row++) {
                int offset = (y + row * step) * stride + x;
                for (int col = 0; col < width; col++) {
                    if (!ink[offset + col * step]) continue;
                    observed++;
                    if (bits.get(row * width + col)) matches++;
                }
            }
            return 2.0 * matches / (size + observed);
        }
    }
}
