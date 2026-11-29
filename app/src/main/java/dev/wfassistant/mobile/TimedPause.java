package dev.wfassistant.mobile;

final class TimedPause {
    static final long MAX_SECONDS = 999_999L * 60 + 59;
    private static final long MAX_SAMPLE_GAP_MS = GameTaskScheduler.MONITOR_INTERVAL_MS + 2_500L;

    private final long targetSeconds;
    private long lastSeconds = -1;
    private long lastReadingAt;
    private int advances;

    TimedPause(long targetSeconds) {
        this.targetSeconds = targetSeconds;
    }

    boolean reached(long seconds, long now) {
        if (seconds == lastSeconds) return false;
        long elapsed = now - lastReadingAt;
        long advance = seconds - lastSeconds;
        boolean advancing = lastSeconds >= 0 && elapsed > 0 && elapsed <= MAX_SAMPLE_GAP_MS
                && advance > 0 && advance <= (elapsed + 999) / 1000;
        lastSeconds = seconds;
        lastReadingAt = now;
        advances = advancing ? Math.min(2, advances + 1) : 0;
        return advances == 2 && seconds >= targetSeconds;
    }
}
