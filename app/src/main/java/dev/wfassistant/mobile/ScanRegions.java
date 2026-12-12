package dev.wfassistant.mobile;

import android.graphics.Bitmap;

/** The GPU packs unscaled HUD regions into a single readback. Coordinates stay in game pixels. */
final class ScanRegions {
    static final int WIDTH = 448, HEIGHT = 336;
    record Tile(int x, int y, int width, int height, int u, int v) {}
    static final Tile[] TILES = {
            new Tile(40, 48, 144, 332, 0, 0),       // clock, oxygen, no-relic marker
            new Tile(923, 383, 276, 72, 144, 0),    // mission failure
            new Tile(302, 282, 254, 40, 144, 72),   // equip confirmation
            new Tile(488, 384, 304, 36, 144, 152),  // yes/no
            new Tile(696, 356, 216, 32, 144, 188),  // selection hint
            new Tile(732, 592, 154, 32, 144, 220)   // equip
    };

    static boolean valid(Bitmap image) {
        return image != null && ((image.getWidth() == WIDTH && image.getHeight() == HEIGHT)
                || (image.getWidth() == 1280 && image.getHeight() == 720));
    }

    static void read(Bitmap image, int[] pixels, int x, int y, int width, int height) {
        if (image.getWidth() != WIDTH) {
            image.getPixels(pixels, 0, width, x, y, width, height);
            return;
        }
        for (Tile tile : TILES) {
            int dx = x - tile.x, dy = y - tile.y;
            if (dx < 0 || dy < 0 || dx + width > tile.width || dy + height > tile.height) continue;
            // glReadPixels stores rows bottom-up. Reverse the destination stride without another copy.
            image.getPixels(pixels, (height - 1) * width, -width,
                    tile.u + dx, tile.v + tile.height - dy - height, width, height);
            return;
        }
        throw new IllegalArgumentException("识别区域未配置 " + x + "," + y);
    }
}
