package dev.wfassistant.mobile;

import android.graphics.Point;

import java.util.List;

import dev.wfassistant.mobile.SurvivalRecognition.Frame;

final class GameTaskScheduler {
    static final int MONITOR_INTERVAL_MS = 5_000;
    static final int INTERACTION_INTERVAL_MS = 300;
    private static final int RELIC_PERIOD_SECONDS = 5 * 60;
    private static final int RELIC_WINDOW_SECONDS = 5;

    enum State { NORMAL, SELECTING_RELIC }
    enum Decision { WAIT, CHECK_SOON, WAIT_FOR_RELEASE, RETURN_TO_NORMAL }
    enum TapResult { SENT, MANUAL_TOUCH_ACTIVE, REJECTED }

    record Step(Decision decision, String status, int delayMs) {
        Step(Decision decision, String status) {
            this(decision, status, INTERACTION_INTERVAL_MS);
        }
    }
    record Tick(String status, int delayMs) {}

    @FunctionalInterface
    interface Tap {
        TapResult whenIdle(String operation, Point point) throws Exception;
    }

    interface Task {
        State state();
        Step run(State state, Frame frame, Tap tap) throws Exception;
        String progress();
        default void pause() throws Exception {}
        default void resumeAfterTakeover() {}
    }

    private final List<Task> tasks;
    private final boolean relicEnabled;
    private State state = State.NORMAL;
    private Task screenOwner;
    private boolean waitingForRelease;
    private long candidateRelicMilestone;
    private long detectedRelicMilestone;
    private long searchDeadline;
    private static final long SEARCH_TIMEOUT_MS = 15_000;

    GameTaskScheduler(List<Task> selectedTasks) {
        tasks = List.copyOf(selectedTasks);
        relicEnabled = tasks.stream().anyMatch(task -> task.state() == State.SELECTING_RELIC);
    }

    boolean waitingForRelease() {
        return waitingForRelease;
    }

    State state() { return state; }

    long takeMacroDelay() {
        for (Task task : tasks) if (task instanceof MacroTask macro) return macro.takeMaxDelay();
        return 0;
    }

    Tick runFrame(Frame frame, long survivalSeconds, Tap tap) throws Exception {
        boolean relicScreen = frame.isRelicScreen();
        waitingForRelease = false;
        long now = android.os.SystemClock.elapsedRealtime();
        if (relicEnabled) {
            if (survivalSeconds >= 0) {
                long candidate = relicMilestone(survivalSeconds);
                if (candidate != candidateRelicMilestone) {
                    candidateRelicMilestone = candidate;
                    searchDeadline = now + SEARCH_TIMEOUT_MS;
                }
            }
            if (relicScreen && candidateRelicMilestone > 0) detectedRelicMilestone = candidateRelicMilestone;
        }
        if (screenOwner == null && frame.hasImage()) {
            state = relicScreen ? State.SELECTING_RELIC : State.NORMAL;
            if (state != State.NORMAL) pauseNormalTasks();
            for (Task task : tasks) {
                if (state == State.NORMAL || task.state() != state) continue;
                screenOwner = task;
                break;
            }
        }

        String status = state != State.NORMAL && screenOwner == null ? "选核桃页面 · 等待返回普通状态" : null;
        boolean searchingForRelic = candidateRelicMilestone > 0 && candidateRelicMilestone != detectedRelicMilestone
                && now < searchDeadline;
        boolean waitingForUnmanagedRelicScreen = state == State.SELECTING_RELIC && screenOwner == null;
        int delay = searchingForRelic || waitingForUnmanagedRelicScreen ? INTERACTION_INTERVAL_MS : MONITOR_INTERVAL_MS;
        List<Task> scheduled = screenOwner != null ? List.of(screenOwner)
                : state == State.NORMAL ? tasks : List.of();
        for (Task task : scheduled) {
            Step step = task.run(state, frame, tap);
            if (step.status() != null) status = status == null ? step.status() : status + " · " + step.status();
            switch (step.decision()) {
                case CHECK_SOON -> delay = Math.min(delay, step.delayMs());
                case WAIT_FOR_RELEASE -> {
                    waitingForRelease = true;
                    delay = INTERACTION_INTERVAL_MS;
                }
                case RETURN_TO_NORMAL -> {
                    state = State.NORMAL;
                    screenOwner = null;
                    delay = 0; // Recheck a fresh frame immediately before resuming macros.
                }
                case WAIT -> {}
            }
        }
        return new Tick(status, delay);
    }

    private static long relicMilestone(long survivalSeconds) {
        long secondsInPeriod = survivalSeconds % RELIC_PERIOD_SECONDS;
        long milestone = survivalSeconds - secondsInPeriod;
        if (secondsInPeriod >= RELIC_PERIOD_SECONDS - RELIC_WINDOW_SECONDS) return milestone + RELIC_PERIOD_SECONDS;
        return secondsInPeriod <= RELIC_WINDOW_SECONDS ? milestone : 0;
    }

    void pauseNormalTasks() throws Exception {
        for (Task task : tasks) if (task.state() == State.NORMAL) task.pause();
    }

    void resumeAfterTakeover() {
        state = State.NORMAL;
        screenOwner = null;
        waitingForRelease = false;
        candidateRelicMilestone = detectedRelicMilestone = searchDeadline = 0;
        for (Task task : tasks) task.resumeAfterTakeover();
    }

    String stopMessage() {
        String result = "任务已停止";
        for (Task task : tasks) result += " · " + task.progress();
        return result;
    }
}
