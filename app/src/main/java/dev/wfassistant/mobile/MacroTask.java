package dev.wfassistant.mobile;

import dev.wfassistant.mobile.GameTaskScheduler.Decision;
import dev.wfassistant.mobile.GameTaskScheduler.State;
import dev.wfassistant.mobile.GameTaskScheduler.Step;
import dev.wfassistant.mobile.GameTaskScheduler.Tap;
import dev.wfassistant.mobile.SurvivalRecognition.Frame;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class MacroTask implements GameTaskScheduler.Task {
    private static final int INPUT_RETRY_MS = 500;

    interface Input {
        boolean isIdle();
        boolean press(SkillMacro.Action action) throws Exception;
        void release(SkillMacro.Action action) throws Exception;
        void resetController() throws Exception;
        default void pause() throws Exception { resetController(); }
        default String describeTemporaryRejection(Exception error) { return null; }
    }

    private final SkillMacro macro;
    private final ScheduledExecutorService worker;
    private final Input input;
    private final Consumer<String> log;
    private final Consumer<Exception> onFailure;
    private final boolean hasDelay;
    private final Set<Integer> sentKeys = new HashSet<>();
    private ScheduledFuture<?> pending;
    private SkillMacro.Action pressed;
    private int actionIndex;
    private int inputRejections;
    private boolean running;
    private boolean loggedJoystick;
    private long dueAt, maxDelay;

    long takeMaxDelay() {
        long delay = maxDelay;
        maxDelay = 0;
        return delay;
    }

    MacroTask(SkillMacro macro, ScheduledExecutorService worker, Input input,
              Consumer<String> log, Consumer<Exception> onFailure) {
        this.macro = macro;
        this.worker = worker;
        this.input = input;
        this.log = log;
        this.onFailure = onFailure;
        hasDelay = macro.actions().stream().anyMatch(action -> action.milliseconds() > 0);
    }

    @Override public State state() { return State.NORMAL; }

    @Override public Step run(State state, Frame frame, Tap tap) throws Exception {
        if (state != State.NORMAL || !frame.hasImage()) {
            pause();
            return new Step(Decision.CHECK_SOON, null);
        }
        if (!running && input.isIdle()) {
            running = true;
            log.accept("执行技能宏 · " + macro.name());
            dueAt = android.os.SystemClock.uptimeMillis();
            pending = worker.schedule(this::advance, 0, TimeUnit.MILLISECONDS);
        }
        return new Step(running ? Decision.WAIT : Decision.WAIT_FOR_RELEASE, running ? "普通状态 · 技能宏 " + macro.name()
                : "普通状态 · 等待手动输入结束");
    }

    private void advance() {
        pending = null;
        if (!running) return;
        maxDelay = Math.max(maxDelay, android.os.SystemClock.uptimeMillis() - dueAt);
        SkillMacro.Action action = pressed;
        boolean releasingPrevious = action != null;
        try {
            releasePressed();
            action = null;
            releasingPrevious = false;
            if (!input.isIdle()) {
                pause();
                return;
            }
            if (actionIndex == macro.actions().size()) {
                input.resetController();
                actionIndex = 0;
            }
            action = macro.actions().get(actionIndex);
            if (action.kind().isRelease()) {
                input.release(action);
            } else if (action.kind() != SkillMacro.Kind.WAIT) {
                if (!input.press(action)) {
                    pause();
                    return;
                }
                if (!action.kind().isInstant()) pressed = action;
                if (action.kind().isKey() && sentKeys.add(action.key())) {
                    log.accept("已提交手柄按键 · " + action.describe());
                }
                if (action.kind().isStick() && !loggedJoystick) {
                    log.accept("已提交手柄摇杆 · " + action.describe());
                    loggedJoystick = true;
                }
            }
            if (inputRejections > 0) log.accept("技能宏已恢复 · " + macro.name());
            inputRejections = 0;
            actionIndex++;
            int delay = !hasDelay && actionIndex == macro.actions().size() ? 16 : action.milliseconds();
            dueAt = android.os.SystemClock.uptimeMillis() + delay;
            pending = worker.schedule(this::advance, delay, TimeUnit.MILLISECONDS);
        } catch (Exception error) {
            String detail = input.describeTemporaryRejection(error);
            if (detail == null) {
                onFailure.accept(error);
                return;
            }
            if (inputRejections++ % 20 == 0) {
                String operation = "释放宏输入";
                if (action != null) {
                    operation = (releasingPrevious ? "释放第 " + actionIndex : "执行第 " + (actionIndex + 1))
                            + " 步 · " + action.describe();
                }
                log.accept("技能宏输入暂未送达 · " + operation + " · " + detail + " · 正在重试");
            }
            dueAt = android.os.SystemClock.uptimeMillis() + INPUT_RETRY_MS;
            pending = worker.schedule(this::advance, INPUT_RETRY_MS, TimeUnit.MILLISECONDS);
        }
    }

    @Override public void pause() throws Exception {
        if (pending != null) pending.cancel(false);
        pending = null;
        actionIndex = 0;
        inputRejections = 0;
        if (running) log.accept("暂停技能宏 · " + macro.name());
        running = false;
        try {
            releasePressed();
        } catch (Exception error) {
            try {
                input.pause();
            } catch (Exception resetError) {
                error.addSuppressed(resetError);
            }
            throw error;
        }
        input.pause();
    }

    private void releasePressed() throws Exception {
        if (pressed == null) return;
        input.release(pressed);
        pressed = null;
    }

    @Override public String progress() { return "技能宏 " + macro.name(); }
}
