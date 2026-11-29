package dev.wfassistant.mobile;

import android.graphics.Bitmap;
import android.graphics.Point;

import java.util.ArrayList;
import java.util.List;

final class GameTaskScheduler {
    static final int MONITOR_INTERVAL_MS = 5_000;
    static final int INTERACTION_INTERVAL_MS = 300;
    private static final int RELIC_PERIOD_SECONDS = 5 * 60;
    private static final int RELIC_WINDOW_SECONDS = 5;

    enum State { NORMAL, SELECTING_RELIC }
    enum Decision { WAIT, CHECK_SOON, WAIT_FOR_RELEASE, RETURN_TO_NORMAL, FINISHED }
    enum TapResult { SENT, MANUAL_TOUCH_ACTIVE, REJECTED }

    record Step(Decision decision, String status, int delayMs) {
        Step(Decision decision, String status) {
            this(decision, status, INTERACTION_INTERVAL_MS);
        }
    }
    record Tick(String status, int delayMs, boolean finished) {}

    @FunctionalInterface
    interface Tap {
        TapResult whenIdle(String operation, Point point) throws Exception;
    }

    interface Task {
        State state();
        Step run(State state, Bitmap frame, Tap tap) throws Exception;
        String progress();
        default void pause() throws Exception {}
        default void resumeAfterTakeover() {}
    }

    private final List<Task> tasks;
    private final boolean relicEnabled;
    private final SurvivalRecognition recognition = new SurvivalRecognition();
    private State state = State.NORMAL;
    private Task screenOwner;
    private boolean waitingForRelease;
    private long candidateRelicMilestone;
    private long detectedRelicMilestone;

    GameTaskScheduler(List<Task> selectedTasks) {
        tasks = new ArrayList<>(selectedTasks);
        relicEnabled = selectedTasks.stream().anyMatch(task -> task.state() == State.SELECTING_RELIC);
    }

    boolean waitingForRelease() {
        return waitingForRelease;
    }

    State state() { return state; }

    boolean isRelicScreen(Bitmap frame) {
        return frame != null && (recognition.relicSelection(frame)
                || recognition.relicConfirmation(frame) != SurvivalRecognition.Confirmation.NONE);
    }

    Tick runFrame(Bitmap frame, boolean relicScreen, long survivalSeconds, Tap tap) throws Exception {
        waitingForRelease = false;
        if (relicEnabled) {
            if (survivalSeconds >= 0) candidateRelicMilestone = relicMilestone(survivalSeconds);
            if (relicScreen && candidateRelicMilestone > 0) detectedRelicMilestone = candidateRelicMilestone;
        }
        if (screenOwner == null && frame != null) {
            state = relicScreen ? State.SELECTING_RELIC : State.NORMAL;
            if (state != State.NORMAL) pauseNormalTasks();
            for (Task task : tasks) {
                if (state == State.NORMAL || task.state() != state) continue;
                screenOwner = task;
                break;
            }
        }

        String status = state != State.NORMAL && screenOwner == null ? "选核桃页面 · 等待返回普通状态" : null;
        boolean searchingForRelic = candidateRelicMilestone > 0 && candidateRelicMilestone != detectedRelicMilestone;
        boolean waitingForUnmanagedRelicScreen = state == State.SELECTING_RELIC && screenOwner == null;
        int delay = searchingForRelic || waitingForUnmanagedRelicScreen ? INTERACTION_INTERVAL_MS : MONITOR_INTERVAL_MS;
        List<Task> scheduled = screenOwner != null ? List.of(screenOwner)
                : state == State.NORMAL ? List.copyOf(tasks) : List.of();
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
                }
                case FINISHED -> {
                    tasks.remove(task);
                    if (screenOwner == task) {
                        state = State.NORMAL;
                        screenOwner = null;
                    }
                }
                case WAIT -> {}
            }
        }
        return new Tick(status, delay, tasks.isEmpty());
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
        for (Task task : tasks) task.resumeAfterTakeover();
    }

    String stopMessage() {
        String result = "任务已停止";
        for (Task task : tasks) result += " · " + task.progress();
        return result;
    }
}
