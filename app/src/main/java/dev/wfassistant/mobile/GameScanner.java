package dev.wfassistant.mobile;

import android.graphics.Bitmap;
import android.os.SystemClock;

import dev.wfassistant.mobile.SurvivalRecognition.Frame;

/** Confined to the recognition thread. No mutable image crosses back to the input worker. */
final class GameScanner {
    private final SurvivalClock clock = new SurvivalClock();
    private final SurvivalAlerts alerts = new SurvivalAlerts();
    private boolean compact;

    GameScanner(boolean compact) { this.compact = compact; }

    record Result(Frame frame, long seconds, int oxygen, boolean failed,
                  long capturedAt, long captureUs, long recognitionUs, String fallback) {
        boolean stale() { return SystemClock.uptimeMillis() - capturedAt > 500; }
    }

    Result read(GpuPreview renderer, boolean normal, boolean checkAlerts, boolean oxygenEnabled) throws Exception {
        long start = System.nanoTime();
        String fallback = null;
        Bitmap image = null;
        if (compact) {
            try {
                image = renderer.scanImage();
            } catch (Exception error) {
                compact = false;
                fallback = "局部采样失败，已切换全屏采样 · " + error.getMessage();
            }
        }
        if (!compact) image = renderer.screenshot();
        long capturedAt = SystemClock.uptimeMillis();
        long captured = System.nanoTime();
        try {
            Frame frame = Frame.detect(image);
            boolean inGame = normal && frame.hasImage() && !frame.isRelicScreen();
            boolean alert = inGame && checkAlerts;
            boolean failed = alert && alerts.missionFailed(image);
            int oxygen = alert && oxygenEnabled && !failed ? alerts.oxygen(image) : -1;
            long seconds = inGame && !failed ? clock.read(image) : SurvivalClock.UNREADABLE;
            return new Result(frame, seconds, oxygen, failed, capturedAt, (captured - start) / 1000,
                    (System.nanoTime() - captured) / 1000, fallback);
        } finally {
            if (!compact && image != null) image.recycle();
        }
    }
}
