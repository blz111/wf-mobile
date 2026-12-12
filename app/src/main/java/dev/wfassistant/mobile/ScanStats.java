package dev.wfassistant.mobile;

import android.os.SystemClock;
import java.util.Locale;
import java.util.function.Consumer;

/** Aggregates timings on the input worker. FPS describes texture delivery, not game simulation. */
final class ScanStats {
    private long since = SystemClock.elapsedRealtime();
    private long captureUs, recognitionUs, slowestUs;
    private int count, stale;
    private boolean first = true;

    void record(GameScanner.Result result, GpuPreview source, GameTaskScheduler tasks, Consumer<String> log) {
        count++;
        captureUs += result.captureUs();
        recognitionUs += result.recognitionUs();
        slowestUs = Math.max(slowestUs, result.captureUs() + result.recognitionUs());
        if (result.stale()) stale++;
        if (first || SystemClock.elapsedRealtime() - since >= 60_000) flush(source, tasks, log);
    }

    void flush(GpuPreview source, GameTaskScheduler tasks, Consumer<String> log) {
        if (count == 0 || source == null) return;
        log.accept(String.format(Locale.ROOT,
                "性能 · 收帧 %d / 预览 %d FPS · %d 次 · 平均采样 %.1f / 识别 %.1f ms · 最慢 %.1f ms · 宏最大迟到 %d ms · 过期 %d",
                source.inputFps(), source.previewFps(), count, captureUs / (1000.0 * count),
                recognitionUs / (1000.0 * count), slowestUs / 1000.0, tasks.takeMacroDelay(), stale));
        first = false;
        since = SystemClock.elapsedRealtime();
        count = stale = 0;
        captureUs = recognitionUs = slowestUs = 0;
    }
}
