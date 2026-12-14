package dev.wfassistant.mobile;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.AttributionSource;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import org.json.JSONObject;

import dev.wfassistant.mobile.GameTaskScheduler.TapResult;

public final class VirtualGameSession extends ISurvivalSession.Stub {
    static final int SHELL_UID = 2000;
    static final int CLOSED = 0, OPENING = 1, READY = 2, RUNNING = 3;
    static final int TASK_STOPPED = 0, TASK_COMPLETED = 1, TASK_ERROR = 2;
    static final String CLOSE_CONFIRMATION = "确认";
    static final int WIDTH = 1280, HEIGHT = 720;
    private static final int MANUAL_TOUCH_SETTLE_MS = 250;
    private static final int GAME_TASK_WATCH_MS = 1_500;
    private static final int INPUT_RELEASE_RETRIES = 3;
    private static final int INPUT_RELEASE_RETRY_MS = 200;
    private static final String INPUT_RELEASE_PENDING = " · 输入释放待重试";
    private static final int DISPLAY_ALWAYS_UNLOCKED = 1 << 9;
    private static final String GAME = "com.digitalextremes.warframemobile";
    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int OWN_DISPLAY_GROUP = 1 << 11;
    private static final int DISPLAY_FLAGS = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            | (1 << 6)   // SUPPORTS_TOUCH
            | (1 << 8)   // DESTROY_CONTENT_ON_REMOVAL
            | (1 << 10)  // TRUSTED
            | (1 << 14)  // OWN_FOCUS
            | (1 << 16); // STEAL_TOP_FOCUS_DISABLED
    private static final int NON_STEALING_FOCUS = (1 << 11) | (1 << 12);

    private final Context shellContext;
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1);
    private final ScheduledThreadPoolExecutor displayPowerWorker = new ScheduledThreadPoolExecutor(1, task ->
            new Thread(task, "wf-display-power"));
    private final AtomicInteger queuedManualTouches = new AtomicInteger();
    private final ArrayDeque<String> log = new ArrayDeque<>();
    private long logSequence;
    private volatile String message = "Shizuku 已连接";
    private volatile int phase = CLOSED;
    private volatile int taskOutcome = TASK_STOPPED;
    private volatile long lastSurvivalSeconds = SurvivalClock.UNREADABLE;
    private volatile int lastOxygenPercent = SurvivalAlerts.UNREADABLE;
    private volatile boolean manualTakeover;
    private final ControllerInput manualController = new ControllerInput();
    private final ControllerInput pauseController = new ControllerInput();
    private final ScheduledThreadPoolExecutor recognition = new ScheduledThreadPoolExecutor(1,
            task -> new Thread(task, "wf-recognition"));
    private GameScanner scanner;
    private long scanGeneration;
    private java.util.concurrent.Future<?> inFlight;
    private ScanStats stats;
    private record PauseCheck(boolean oxygen, long seconds, boolean moved) {}
    private PauseCheck pauseCheck;
    private VirtualDisplay display;
    private RegisteredGamepad gamepad;
    private NativeGamepad nativePad;
    private String padStatus = "手柄 · uinput";
    private VirtualGameDisplay virtualGameDisplay;
    private DesktopControl desktopControl;
    private DesktopVideo desktopVideo;
    private boolean desktopTakeover;
    private volatile boolean desktopDirect;
    private volatile GpuPreview renderer;
    private Surface previewSurface;
    private int previewWidth, previewHeight;
    private int gameUid;
    private Set<ComponentName> loginWindows = Set.of();
    private final Map<String, Integer> loginWindowUids = new LinkedHashMap<>();
    private int gestureUid;
    private String gameUser;
    private int trackedTaskId = -1;
    private int recentsHandledTaskId = -1;
    private long lastTaskMove;
    private long gameStartedAt;
    private ScheduledFuture<?> pending;
    private ScheduledFuture<?> powerKeepAlive;
    private ScheduledFuture<?> gameTaskWatch;
    private GameTaskScheduler taskScheduler;
    private GameTaskScheduler releasingTasks;
    private TimedPause timedPause;
    private int pauseBelowOxygen;
    private int lowOxygenReadings;
    private long nextAlertScan;
    private long lastManualTouch;
    private long gestureStart;
    private boolean userGesture;
    private int[] activeIds;
    private float[] activeXs, activeYs;
    private int maxTouches;
    private Object inputManager;
    private Method injectEvent, setDisplayId;

    public VirtualGameSession(Context context) {
        if (Process.myUid() != SHELL_UID) throw new SecurityException("需要 ADB shell 身份");
        shellContext = new ContextWrapper(context) {
            @Override public Context getApplicationContext() { return this; }
            @Override public String getPackageName() { return VirtualGameDisplay.SHELL_PACKAGE; }
            @Override public String getOpPackageName() { return VirtualGameDisplay.SHELL_PACKAGE; }
            @Override public AttributionSource getAttributionSource() {
                return new AttributionSource.Builder(SHELL_UID).setPackageName(getPackageName()).build();
            }
        };
        worker.setRemoveOnCancelPolicy(true);
        recognition.setRemoveOnCancelPolicy(true);
        displayPowerWorker.setRemoveOnCancelPolicy(true);
    }

    @Override public String status() { return message; }
    @Override public long lastSurvivalSeconds() { return lastSurvivalSeconds; }
    @Override public int lastOxygenPercent() { return lastOxygenPercent; }
    @Override public int phase() { return phase; }
    @Override public int taskOutcome() { return taskOutcome; }
    @Override public boolean manualTakeover() { return manualTakeover; }

    @Override public android.os.Bundle snapshot() {
        android.os.Bundle state = new android.os.Bundle();
        state.putInt("phase", phase);
        state.putBoolean("takeover", manualTakeover);
        state.putBoolean("direct", desktopDirect);
        state.putString("status", desktopDirect ? "PC 直连中，断开投屏后恢复手机预览" : message);
        state.putLong("seconds", lastSurvivalSeconds);
        state.putInt("oxygen", lastOxygenPercent);
        state.putBoolean("frame", hasFrame());
        state.putInt("outcome", taskOutcome);
        return state;
    }

    @Override public synchronized String taskLog() { return String.join("\n", log); }

    @Override public synchronized String[] taskLogSince(long after) {
        if (after >= logSequence || log.isEmpty()) return new String[0];
        long oldest = logSequence - log.size() + 1;
        long first = Math.max(oldest, after + 1);
        String[] batch = new String[(int) (logSequence - first + 2)];
        batch[0] = Long.toString(first);
        int index = 1;
        long sequence = oldest;
        for (String entry : log) {
            if (sequence++ >= first) batch[index++] = entry;
        }
        return batch;
    }

    private synchronized void logEvent(String message) {
        if (log.size() == 120) log.removeFirst();
        log.addLast(LocalTime.now().format(LOG_TIME) + "  " + message);
        logSequence++;
    }

    private synchronized void startTaskLog(String summary) {
        log.clear();
        logSequence = 0;
        logEvent(summary);
    }

    @Override public boolean isGameVibrationMuted() { return gameOpMuted("VIBRATE"); }
    @Override public boolean setGameVibrationMuted(boolean muted) { return setGameOpMuted("VIBRATE", muted); }
    @Override public boolean isGameAudioMuted() { return gameOpMuted("PLAY_AUDIO"); }
    @Override public boolean setGameAudioMuted(boolean muted) { return setGameOpMuted("PLAY_AUDIO", muted); }

    private static boolean gameOpMuted(String op) {
        try {
            return readGameOpMuted(currentUser(), op);
        } catch (Exception error) {
            throw new IllegalStateException("读取 Warframe " + op + " 设置失败", error);
        }
    }

    private boolean setGameOpMuted(String op, boolean muted) {
        try {
            String user = currentUser();
            command("/system/bin/cmd", "appops", "set", "--user", user, GAME, op,
                    muted ? "ignore" : "allow");
            if (readGameOpMuted(user, op) != muted) {
                throw new IOException("Android 未应用 " + op + " 设置");
            }
            logEvent((muted ? "已关闭游戏" : "已恢复游戏") + ("VIBRATE".equals(op) ? "震动" : "声音"));
            return muted;
        } catch (Exception error) {
            throw new IllegalStateException("修改 Warframe " + op + " 设置失败", error);
        }
    }

    private static boolean readGameOpMuted(String user, String op) throws Exception {
        String result = command("/system/bin/cmd", "appops", "get", "--user", user, GAME, op);
        var mode = Pattern.compile("(?m)^\\s*(?:" + op + ":|Default mode:)\\s*(\\w+)").matcher(result);
        if (!mode.find()) throw new IOException("系统未返回 Warframe " + op + " 状态");
        return switch (mode.group(1)) {
            case "ignore", "deny", "errored" -> true;
            case "allow", "default", "foreground" -> false;
            default -> throw new IOException("未知 " + op + " 状态 · " + mode.group(1));
        };
    }

    private static String currentUser() throws Exception {
        return command("/system/bin/am", "get-current-user").trim();
    }

    @Override public boolean hasFrame() {
        GpuPreview active = renderer;
        return !desktopDirect && active != null && active.hasFrame();
    }

    @Override public void setPreviewSurface(Surface surface, int width, int height) {
        worker.execute(() -> {
            Surface previous = previewSurface;
            previewSurface = surface;
            previewWidth = width;
            previewHeight = height;
            try {
                if (renderer != null) attachPreview();
            } catch (Exception error) {
                Log.w("WarframePreview", "Could not attach preview surface", error);
                report(error);
            } finally {
                if (previous != null) previous.release();
            }
        });
    }

    @Override public void launch(boolean nativeGamepad) {
        worker.execute(() -> {
            if (phase != CLOSED) return;
            phase = OPENING;
            maxTouches = 0;
            message = "正在启动 Warframe…";
            try {
                gameUser = currentUser();
                loginWindowUids.clear();
                String component = findLine(command("/system/bin/cmd", "package", "resolve-activity",
                        "--brief", "--user", gameUser, "-a", "android.intent.action.MAIN",
                        "-c", "android.intent.category.LAUNCHER", GAME),
                        GAME + "/", "当前用户未安装 Warframe");
                gameUid = packageUid(GAME);
                createDisplay(ComponentName.unflattenFromString(component));
                int id = display.getDisplay().getDisplayId();
                padStatus = "手柄 · uinput";
                if (nativeGamepad) {
                    try {
                        nativePad = new NativeGamepad(id);
                        padStatus = "手柄 · Android 原生";
                    } catch (Exception error) {
                        padStatus = "原生手柄不可用，已回退 uinput · " + error.getClass().getSimpleName();
                        logEvent(padStatus);
                    }
                }
                gameStartedAt = System.currentTimeMillis();
                String result = command("/system/bin/am", "start", "--display", String.valueOf(id),
                        "--user", gameUser, "-f", String.valueOf(Intent.FLAG_ACTIVITY_NEW_TASK
                                | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS), "-a", "android.intent.action.MAIN", "-c",
                        "android.intent.category.LAUNCHER", "-n", component);
                if (result.contains("Error:") || result.contains("Exception")) throw new IOException(result.trim());
                waitForGame(id, SystemClock.uptimeMillis() + 15_000);
            } catch (Exception error) {
                release();
                report(error);
            }
        });
    }

    private void createDisplay(ComponentName launcher) throws Exception {
        if (launcher == null) throw new IOException("无法解析 Warframe 启动窗口");
        Set<ComponentName> allowed = new HashSet<>();
        allowed.add(launcher);
        allowed.add(new ComponentName(GAME, GAME + ".MainActivity"));
        PackageManager packages = shellContext.getPackageManager();
        loginWindows = LoginWindows.resolve(packages);
        allowed.addAll(loginWindows);
        ActivityInfo[] activities = packages
                .getPackageInfo(GAME, PackageManager.PackageInfoFlags.of(PackageManager.GET_ACTIVITIES)).activities;
        if (activities != null) {
            for (ActivityInfo activity : activities) allowed.add(new ComponentName(GAME, activity.name));
        }

        renderer = new GpuPreview(WIDTH, HEIGHT);
        // On Android 17, let the system put this trusted display in its virtual device's power group.
        int flags = Build.VERSION.SDK_INT >= 37 ? DISPLAY_FLAGS : DISPLAY_FLAGS | OWN_DISPLAY_GROUP;
        VirtualDisplayConfig config = new VirtualDisplayConfig.Builder("Warframe Assistant", WIDTH, HEIGHT, 280)
                .setFlags(flags).setSurface(renderer.inputSurface()).build();
        virtualGameDisplay = VirtualGameDisplay.open(shellContext, config, allowed);
        display = virtualGameDisplay.display();
        if (display.getDisplay().getDisplayId() == Display.DEFAULT_DISPLAY
                || (display.getDisplay().getFlags() & NON_STEALING_FOCUS) != NON_STEALING_FOCUS) {
            throw new IOException("系统未创建具备独立焦点的虚拟屏");
        }
        if ((display.getDisplay().getFlags() & DISPLAY_ALWAYS_UNLOCKED) == 0) {
            logEvent("系统未授予虚拟屏始终解锁权限，已使用普通锁屏策略");
        }
        logEvent("虚拟屏已启用窗口白名单");
        startDesktopServices(virtualGameDisplay, 0);
        attachPreview();
        startDisplayKeepAlive(display.getDisplay());
    }

    private void startDesktopServices(VirtualGameDisplay desktopDisplay, int attempt) {
        if (desktopDisplay == null || virtualGameDisplay != desktopDisplay) return;
        if (desktopControl == null) {
            try {
                desktopControl = new DesktopControl(desktopDisplay, gameUid, renderer, enabled -> requestOnWorker(() -> {
                    if (virtualGameDisplay != desktopDisplay || desktopControl == null) return false;
                    if (enabled ? manualTakeover : !desktopTakeover) return false;
                    if (!changeManualTakeover(enabled)) return false;
                    desktopTakeover = enabled;
                    return true;
                }));
                desktopControl.start();
            } catch (IOException error) {
                Log.w("WarframeDesktop", "Could not open desktop control socket", error);
            }
        }
        if (desktopVideo == null) {
            try {
                desktopVideo = new DesktopVideo(renderer, shellContext.getSystemService(android.os.PowerManager.class),
                        surface -> requestOnWorker(() -> routeDesktopVideo(desktopDisplay, surface)));
                desktopVideo.start();
            } catch (IOException error) {
                Log.w("WarframeDesktop", "Could not open desktop video socket", error);
            }
        }
        if (desktopControl != null && desktopVideo != null) return;
        if (attempt == 0) logEvent("PC 连接服务未就绪，正在重试");
        worker.schedule(() -> startDesktopServices(desktopDisplay, attempt + 1),
                Math.min(5000, 250L << Math.min(attempt, 5)), TimeUnit.MILLISECONDS);
    }

    // Serialise display routing with task start, takeover and game shutdown.
    private boolean routeDesktopVideo(VirtualGameDisplay owner, Surface encoder) {
        if (virtualGameDisplay != owner || renderer == null) return false;
        if (encoder != null && (desktopDirect || phase != READY || (manualTakeover && !desktopTakeover)
                || releasingTasks != null
                || pauseController.hasActiveInput())) return false;
        try {
            if (encoder != null) {
                cancelTouches();
                display.setSurface(encoder);
                desktopDirect = true;
            } else {
                renderer.invalidateFrame();
                display.setSurface(renderer.inputSurface());
                desktopDirect = false;
            }
            return true;
        } catch (Exception error) {
            Log.w("WarframeDesktop", "Could not switch virtual display surface", error);
            if (encoder == null) {
                message = "恢复手机预览失败，正在重试";
                worker.schedule(() -> {
                    if (desktopDirect && virtualGameDisplay == owner) routeDesktopVideo(owner, null);
                }, 500, TimeUnit.MILLISECONDS);
            }
            return false;
        }
    }

    private void startDisplayKeepAlive(Display target) {
        try {
            int id = target.getDisplayId();
            VirtualDisplayPower power = new VirtualDisplayPower(id);
            Log.i("WarframePower", "Display " + id + " keep-alive enabled, alwaysUnlocked="
                    + ((target.getFlags() & DISPLAY_ALWAYS_UNLOCKED) != 0));
            powerKeepAlive = displayPowerWorker.scheduleWithFixedDelay(new Runnable() {
                private boolean failed;

                @Override public void run() {
                    try {
                        if (!target.isValid()) return;
                        power.keepAwake();
                        if (failed) logEvent("虚拟屏保活已恢复");
                        failed = false;
                    } catch (ReflectiveOperationException | RuntimeException error) {
                        if (!failed && target.isValid()) {
                            Log.w("WarframePower", "Could not keep virtual display awake", error);
                            logEvent("虚拟屏保活失败 · " + (error.getCause() == null ? error : error.getCause()));
                        }
                        failed = true;
                    }
                }
            }, 0, 4, TimeUnit.SECONDS);
        } catch (ReflectiveOperationException | RuntimeException error) {
            Log.w("WarframePower", "Display keep-alive unavailable", error);
            logEvent("无法启用虚拟屏保活 · " + error.getMessage());
        }
    }

    private void attachPreview() throws Exception {
        Surface target = previewSurface != null && previewSurface.isValid()
                && previewWidth > 0 && previewHeight > 0 ? previewSurface : null;
        renderer.attach(target, previewWidth, previewHeight);
    }

    private void waitForGame(int id, long deadline) {
        pending = null;
        try {
            Object task = findGameTask(id, false);
            if (previewActivity(task) != null) {
                trackGameTask(task, id);
                phase = READY;
                message = "Warframe 已在虚拟屏打开";
                logEvent(message);
                gameTaskWatch = worker.scheduleWithFixedDelay(() -> watchGameTask(id),
                        GAME_TASK_WATCH_MS, GAME_TASK_WATCH_MS, TimeUnit.MILLISECONDS);
            } else if (SystemClock.uptimeMillis() < deadline) {
                restoreMovedTask(id);
                pending = worker.schedule(() -> waitForGame(id, deadline), 600, TimeUnit.MILLISECONDS);
            } else {
                throw new IOException("等待 Warframe 出现在虚拟屏超时");
            }
        } catch (Exception error) {
            release();
            report(error);
        }
    }

    private void watchGameTask(int id) {
        try {
            Object task = findGameTask(id, false);
            if (task == null) restoreMovedTask(id);
            else trackGameTask(task, id);
            if (phase == READY && (releasingTasks != null || pauseController.hasActiveInput())) {
                ComponentName top = previewActivity(task);
                if (top != null && GAME.equals(top.getPackageName()) && tryReleaseTaskInputs() == null) {
                    if (message.endsWith(INPUT_RELEASE_PENDING)) {
                        message = message.substring(0, message.length() - INPUT_RELEASE_PENDING.length());
                    }
                    logEvent("已完成任务输入释放");
                }
            }
        } catch (Exception error) {
            Log.w("WarframeTask", "Could not verify Warframe task", error);
        }
    }

    private void trackGameTask(Object task, int id) throws Exception {
        int taskId = task.getClass().getField("taskId").getInt(task);
        trackedTaskId = taskId;
        if (recentsHandledTaskId == taskId) return;
        recentsHandledTaskId = taskId;
        Intent base = (Intent) task.getClass().getField("baseIntent").get(task);
        Log.i("WarframeTask", "Warframe task " + taskId + " on display " + id
                + ", excludeFromRecents=" + (base != null && (base.getFlags() & Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) != 0));
        if (Build.VERSION.SDK_INT >= 37) {
            try {
                Object token = task.getClass().getField("token").get(task);
                Class<?> transactionType = Class.forName("android.window.WindowContainerTransaction");
                Object transaction = transactionType.getConstructor().newInstance();
                transactionType.getMethod("setTaskForceExcludedFromRecents",
                        Class.forName("android.window.WindowContainerToken"), boolean.class)
                        .invoke(transaction, token, true);
                Object organizer = taskManagerType().getMethod("getWindowOrganizerController").invoke(taskManager());
                Class.forName("android.window.IWindowOrganizerController")
                        .getMethod("applyTransaction", transactionType).invoke(organizer, transaction);
            } catch (ReflectiveOperationException error) {
                Log.w("WarframeTask", "Could not apply task-level Recents exclusion", error);
            }
        }
    }

    private boolean restoreMovedTask(int id) throws Exception {
        Object task = findGameTask(-1, true);
        if (task == null || task.getClass().getField("displayId").getInt(task) == id) return false;
        long now = SystemClock.uptimeMillis();
        if (now - lastTaskMove < GAME_TASK_WATCH_MS) return true;
        lastTaskMove = now;
        int taskId = task.getClass().getField("taskId").getInt(task);
        taskManagerType().getMethod("moveRootTaskToDisplay", int.class, int.class)
                .invoke(taskManager(), taskId, id);
        trackedTaskId = taskId;
        Log.i("WarframeTask", "Moved Warframe task " + taskId + " back to display " + id);
        return true;
    }

    private Object findGameTask(int displayId, boolean trackedOnly) throws Exception {
        List<?> tasks = (List<?>) (displayId < 0
                ? taskManagerType().getMethod("getAllRootTaskInfos").invoke(taskManager())
                : taskManagerType().getMethod("getAllRootTaskInfosOnDisplay", int.class).invoke(taskManager(), displayId));
        Object candidate = null;
        boolean multipleMatches = false;
        int user = Integer.parseInt(gameUser);
        for (Object task : tasks) {
            Class<?> type = task.getClass();
            ComponentName base = (ComponentName) type.getField("baseActivity").get(task);
            if (base == null || !GAME.equals(base.getPackageName())
                    || type.getField("userId").getInt(task) != user) continue;
            int taskId = type.getField("taskId").getInt(task);
            if (taskId == trackedTaskId) return task;
            if (trackedOnly && trackedTaskId >= 0) continue;
            if (candidate == null) candidate = task;
            else multipleMatches = true;
        }
        return multipleMatches ? null : candidate;
    }

    private static Class<?> taskManagerType() throws ClassNotFoundException {
        return Class.forName("android.app.IActivityTaskManager");
    }

    private static Object taskManager() throws ReflectiveOperationException {
        return Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
    }

    private Bitmap copyFrame() throws Exception {
        GpuPreview active = renderer;
        return desktopDirect || active == null ? null : active.screenshot();
    }

    @Override public boolean saveScreenshot(ParcelFileDescriptor output) {
        if (output == null) return false;
        try (var stream = new ParcelFileDescriptor.AutoCloseOutputStream(output)) {
            Bitmap screenshot = copyFrame();
            if (screenshot == null) return false;
            try {
                return screenshot.compress(Bitmap.CompressFormat.PNG, 100, stream);
            } finally {
                screenshot.recycle();
            }
        } catch (Exception error) {
            Log.w("WarframePreview", "Could not save screenshot", error);
            return false;
        }
    }

    @Override public void touch(int action, int[] ids, float[] xs, float[] ys) {
        queuedManualTouches.incrementAndGet();
        worker.execute(() -> {
            try {
                if (desktopDirect || (phase != READY && phase != RUNNING)) return;
                int masked = action & MotionEvent.ACTION_MASK;
                if (masked == MotionEvent.ACTION_CANCEL) {
                    cancelTouches();
                    return;
                }
                if (masked != MotionEvent.ACTION_DOWN && activeIds == null) return;
                if (masked == MotionEvent.ACTION_DOWN && taskScheduler != null && !manualTakeover) {
                    taskScheduler.pauseNormalTasks();
                    if (!pauseController.hasActiveInput()) {
                        cancelPending();
                        scheduleScan(GameTaskScheduler.INTERACTION_INTERVAL_MS);
                    }
                }
                int targetUid = masked == MotionEvent.ACTION_DOWN ? manualTargetUid() : gestureUid;
                sendTouch(action, ids, xs, ys, targetUid);
                userGesture = activeIds != null;
                if (masked == MotionEvent.ACTION_DOWN && phase == READY) message = targetUid == gameUid
                        ? "Warframe 已在虚拟屏打开" : "Google 选账号窗口 · 手动操作";
                if (ids.length > maxTouches) {
                    maxTouches = ids.length;
                    Log.i("WarframeSurvival", "Android accepted " + ids.length
                            + " simultaneous pointers on display " + display.getDisplay().getDisplayId());
                }
            } catch (Exception error) {
                cancelTouches();
                report(error);
            } finally {
                lastManualTouch = SystemClock.uptimeMillis();
                queuedManualTouches.decrementAndGet();
                int actionMasked = action & MotionEvent.ACTION_MASK;
                if (taskScheduler != null && !manualTakeover && !pauseController.hasActiveInput()
                        && (actionMasked == MotionEvent.ACTION_UP || actionMasked == MotionEvent.ACTION_CANCEL)) {
                    cancelPending();
                    scheduleScan(MANUAL_TOUCH_SETTLE_MS);
                }
            }
        });
    }

    @Override public boolean startSurvival(boolean relicEnabled, int limit, String macroJson, long pauseAtSeconds,
                                           int oxygenThreshold, boolean compact, boolean diagnostics) {
        return requestOnWorker(() -> {
            if (phase != READY || manualTakeover || desktopDirect) return false;
            if (limit < 0) {
                message = "开核桃数需要是非负整数";
                return false;
            }
            if (pauseAtSeconds < 0 || pauseAtSeconds > TimedPause.MAX_SECONDS) {
                message = "定时暂停时长无效";
                return false;
            }
            if (oxygenThreshold < 0 || oxygenThreshold > 100) {
                message = "氧气暂停阈值无效";
                return false;
            }
            try {
                releaseTaskInputs();
                List<GameTaskScheduler.Task> tasks = new ArrayList<>();
                if (relicEnabled) tasks.add(new RelicTask(limit));
                if (macroJson != null && !macroJson.isBlank()) {
                    SkillMacro macro = SkillMacro.fromJson(new JSONObject(macroJson));
                    tasks.add(new MacroTask(macro, worker, new MacroInput(), this::logEvent, this::failTasks));
                }
                if (tasks.isEmpty() && pauseAtSeconds == 0 && oxygenThreshold == 0) return false;
                lastSurvivalSeconds = SurvivalClock.UNREADABLE;
                lastOxygenPercent = SurvivalAlerts.UNREADABLE;
                timedPause = pauseAtSeconds == 0 ? null : new TimedPause(pauseAtSeconds);
                pauseBelowOxygen = oxygenThreshold;
                lowOxygenReadings = 0;
                nextAlertScan = 0;
                scanner = new GameScanner(compact);
                stats = diagnostics ? new ScanStats() : null;
                taskScheduler = new GameTaskScheduler(tasks);
                taskOutcome = TASK_STOPPED;
                phase = RUNNING;
                List<String> progress = new ArrayList<>();
                for (GameTaskScheduler.Task task : tasks) progress.add(task.progress());
                if (timedPause != null) {
                    progress.add("定时暂停 · 游戏内 " + pauseAtSeconds / 60 + " 分钟");
                    message = "定时暂停已启用 · 等待生存计时";
                }
                if (pauseBelowOxygen > 0) {
                    progress.add("低氧保险 · 低于 " + pauseBelowOxygen + "% 时暂停");
                    if (timedPause == null) message = "低氧保险已启用 · 等待维生系统画面";
                }
                startTaskLog("开始任务 · " + String.join(" · ", progress));
                logEvent(padStatus);
                logEvent("异步识别 · " + (compact ? "局部采样" : "全屏采样") + (diagnostics ? " · 已开启性能日志" : ""));
                scheduleScan(0);
                return true;
            } catch (Exception error) {
                failTasks(error);
                return false;
            }
        });
    }

    @Override public boolean setManualTakeover(boolean enabled) {
        return requestOnWorker(() -> !desktopDirect && !desktopTakeover && changeManualTakeover(enabled));
    }

    private boolean changeManualTakeover(boolean enabled) {
        if (manualTakeover == enabled) return true;
        try {
            if (enabled) {
                if ((phase != READY && phase != RUNNING)
                        || releasingTasks != null || pauseController.hasActiveInput()) return false;
                checkTarget();
                if (taskScheduler != null) {
                    taskScheduler.pauseNormalTasks();
                    cancelPending();
                }
                if (timedPause != null) timedPause.reached(SurvivalClock.UNREADABLE, SystemClock.elapsedRealtime());
                cancelTouches();
                manualTakeover = true;
                message = taskScheduler == null ? "手动接管中" : "手动接管中 · 任务已暂停";
            } else {
                manualController.reset();
                cancelTouches();
                manualTakeover = false;
                if (taskScheduler != null) {
                    taskScheduler.resumeAfterTakeover();
                    scheduleScan(0);
                }
                message = taskScheduler == null ? "手动接管已结束" : "手动接管已结束 · 恢复任务";
            }
            logEvent(message);
            return true;
        } catch (Exception error) {
            report(error);
            return false;
        }
    }

    @Override public void manualGamepadKey(int keyCode, boolean pressed) {
        if (SkillMacro.keyIndex(keyCode) < 0) return;
        runManualInput(() -> {
            if (pressed) manualController.pressKey(keyCode);
            else manualController.releaseKey(keyCode);
        });
    }

    @Override public void manualGamepadStick(boolean right, float x, float y) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || Math.hypot(x, y) > 1.01) return;
        StickPosition position = new StickPosition(x, y);
        runManualInput(() -> manualController.moveStick(
                right ? SkillMacro.Stick.RIGHT : SkillMacro.Stick.LEFT, position));
    }

    @Override public void releaseManualGamepad() {
        runManualInput(manualController::reset);
    }

    @FunctionalInterface
    private interface ManualInput {
        void run() throws Exception;
    }

    private void runManualInput(ManualInput input) {
        worker.execute(() -> {
            if (!manualTakeover || desktopTakeover) return;
            try {
                input.run();
            } catch (Exception error) {
                report(error);
            }
        });
    }

    private boolean requestOnWorker(Callable<Boolean> action) {
        FutureTask<Boolean> request = new FutureTask<>(action);
        worker.execute(request);
        try {
            return request.get();
        } catch (InterruptedException error) {
            request.cancel(false);
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException error) {
            Log.e("WarframeSurvival", "Worker request failed", error);
            return false;
        }
    }

    private final class MacroInput implements MacroTask.Input {
        private final ControllerInput controller = new ControllerInput();
        private DesktopInput keyboardMouse;

        @Override public boolean isIdle() { return !manualTakeover && !manualTouchActive(); }

        @Override public boolean press(SkillMacro.Action action) throws Exception {
            if (phase != RUNNING || !isIdle()) return false;
            checkTarget();
            switch (action.kind()) {
                case GAMEPAD, GAMEPAD_DOWN -> controller.pressKey(action.key());
                case JOYSTICK, JOYSTICK_MOVE -> controller.moveStick(action.stick(),
                        new StickPosition(action.direction().x, action.direction().y));
                case TAP, HOLD -> sendPoint(MotionEvent.ACTION_DOWN, new Point(action.x(), action.y()));
                case KEYBOARD_DOWN -> desktopInput().sendKey(action.key(), true);
                case MOUSE_DOWN -> desktopInput().sendButton(action.key(), true);
                default -> throw new IllegalArgumentException("此动作无需按下");
            }
            return true;
        }

        @Override public void release(SkillMacro.Action action) throws Exception {
            switch (action.kind()) {
                case GAMEPAD, GAMEPAD_UP -> controller.releaseKey(action.key());
                case JOYSTICK, JOYSTICK_CENTER -> controller.moveStick(action.stick(), StickPosition.CENTER);
                case TAP, HOLD -> sendPoint(MotionEvent.ACTION_UP, new Point(action.x(), action.y()));
                case KEYBOARD_UP -> { if (keyboardMouse != null) keyboardMouse.sendKey(action.key(), false); }
                case MOUSE_UP -> { if (keyboardMouse != null) keyboardMouse.sendButton(action.key(), false); }
                default -> throw new IllegalArgumentException("此动作无需松开");
            }
        }

        private DesktopInput desktopInput() throws Exception {
            if (keyboardMouse == null) keyboardMouse = virtualGameDisplay.openDesktopInput(gameUid);
            return keyboardMouse;
        }

        @Override public void resetController() throws Exception {
            try {
                controller.reset();
            } finally {
                if (keyboardMouse != null) keyboardMouse.releaseHeld();
            }
        }

        @Override public void pause() throws Exception {
            try {
                controller.reset();
            } finally {
                if (keyboardMouse != null) {
                    DesktopInput previous = keyboardMouse;
                    keyboardMouse = null;
                    previous.close();
                }
            }
        }

        @Override public String describeTemporaryRejection(Exception error) {
            if (error instanceof InputRejectedException rejected && rejected.getCause() == null) {
                return rejected.getMessage() + " · " + inputWindowDetails();
            }
            if (!(error instanceof ControllerReleaseException)) return null;
            List<String> details = new ArrayList<>();
            for (Throwable failure : error.getSuppressed()) {
                if (!(failure instanceof InputRejectedException rejected) || rejected.getCause() != null) return null;
                details.add(rejected.getMessage());
            }
            return String.join(" · ", details) + " · " + inputWindowDetails();
        }
    }

    private static final class ControllerReleaseException extends IOException {
        ControllerReleaseException() { super("释放手柄输入失败"); }
    }

    private record StickPosition(float x, float y) {
        private static final StickPosition CENTER = new StickPosition(0, 0);
    }

    private final class ControllerInput {
        private final Set<Integer> keysDown = new LinkedHashSet<>();
        private StickPosition left = StickPosition.CENTER, right = StickPosition.CENTER;

        private void pressKey(int key) throws Exception {
            if (keysDown.contains(key)) return;
            if (manualTakeover) checkTarget();
            if (nativePad == null && gamepad == null) {
                Display target = display.getDisplay();
                String uniqueId = (String) Display.class.getMethod("getUniqueId").invoke(target);
                gamepad = new RegisteredGamepad(target.getDisplayId(), uniqueId);
                logEvent("虚拟手柄已连接 · 游戏虚拟屏 " + target.getDisplayId());
            }
            sendKey(key, true);
            keysDown.add(key);
        }

        private void releaseKey(int key) throws Exception {
            if (!keysDown.contains(key)) return;
            sendKey(key, false);
            keysDown.remove(key);
        }

        private void sendKey(int key, boolean down) throws Exception {
            try {
                if (nativePad != null) nativePad.send(key, down);
                else gamepad.send(key, down);
            } catch (Exception error) {
                if (nativePad != null) {
                    nativePad.close();
                    nativePad = null;
                    padStatus = "原生手柄已断开，后续使用 uinput";
                    logEvent(padStatus);
                    left = right = StickPosition.CENTER;
                }
                if (gamepad != null) gamepad.close();
                gamepad = null;
                keysDown.clear();
                throw error;
            }
        }

        private void moveStick(SkillMacro.Stick stick, StickPosition position) throws Exception {
            StickPosition nextLeft = stick == SkillMacro.Stick.LEFT ? position : left;
            StickPosition nextRight = stick == SkillMacro.Stick.RIGHT ? position : right;
            if (nextLeft.equals(left) && nextRight.equals(right)) return;
            sendJoystick(nextLeft, nextRight);
            left = nextLeft;
            right = nextRight;
        }

        private boolean hasActiveInput() {
            return !keysDown.isEmpty() || !left.equals(StickPosition.CENTER) || !right.equals(StickPosition.CENTER);
        }

        private void reset() throws Exception {
            boolean sticksMoved = !left.equals(StickPosition.CENTER) || !right.equals(StickPosition.CENTER);
            if (keysDown.isEmpty() && !sticksMoved) return;
            IOException failure = new ControllerReleaseException();
            for (int key : List.copyOf(keysDown)) {
                try {
                    releaseKey(key);
                } catch (Exception error) {
                    failure.addSuppressed(error);
                }
            }
            if (sticksMoved) {
                try {
                    sendJoystick(StickPosition.CENTER, StickPosition.CENTER);
                    left = right = StickPosition.CENTER;
                } catch (Exception error) {
                    failure.addSuppressed(error);
                }
            }
            if (failure.getSuppressed().length > 0) throw failure;
        }

        private void clear() {
            keysDown.clear();
            left = right = StickPosition.CENTER;
        }
    }

    private void scheduleScan(long delay) {
        pending = worker.schedule(this::scan, delay, TimeUnit.MILLISECONDS);
    }

    private void scan() {
        pending = null;
        GameTaskScheduler scheduler = taskScheduler;
        if (scheduler == null || manualTakeover) return;
        boolean normal = scheduler.state() == GameTaskScheduler.State.NORMAL;
        boolean checkAlerts = normal && (pauseCheck != null || SystemClock.elapsedRealtime() >= nextAlertScan);
        if ((scheduler.waitingForRelease() || userGesture) && !checkAlerts && manualTouchActive()) {
            scheduleScan(GameTaskScheduler.INTERACTION_INTERVAL_MS);
            return;
        }
        try {
            int id = display.getDisplay().getDisplayId();
            if (findGameTask(id, false) == null && restoreMovedTask(id)) {
                scheduler.pauseNormalTasks();
                pauseCheck = null;
                scheduleScan(700);
                return;
            }
            long generation = scanGeneration;
            GameScanner active = scanner;
            GpuPreview source = renderer;
            boolean oxygenEnabled = pauseBelowOxygen > 0;
            // One outstanding scan. Only the input worker may schedule its successor.
            inFlight = recognition.submit(() -> {
                try {
                    GameScanner.Result result = active.read(source, normal, checkAlerts, oxygenEnabled);
                    worker.execute(() -> {
                        if (generation != scanGeneration || scheduler != taskScheduler || manualTakeover) return;
                        inFlight = null;
                        try {
                            checkTarget();
                            if (stats != null) stats.record(result, source, scheduler, this::logEvent);
                            if (result.fallback() != null) logEvent(result.fallback());
                            if (result.stale()) {
                                scheduleScan(GameTaskScheduler.INTERACTION_INTERVAL_MS);
                                return;
                            }
                            applyScan(scheduler, result, checkAlerts);
                        } catch (Exception error) {
                            failTasks(error);
                        }
                    });
                } catch (Exception error) {
                    worker.execute(() -> {
                        if (generation == scanGeneration && scheduler == taskScheduler) failTasks(error);
                    });
                }
            });
        } catch (Exception error) {
            failTasks(error);
        }
    }

    private void applyScan(GameTaskScheduler scheduler, GameScanner.Result result, boolean checkAlerts) throws Exception {
        SurvivalRecognition.Frame frame = result.frame();
        boolean normal = scheduler.state() == GameTaskScheduler.State.NORMAL && !frame.isRelicScreen();
        if (result.failed()) {
            beginTaskStop("识别到任务失败 · 已停止任务", TASK_ERROR);
            cancelTouches();
            return;
        }
        long clock = result.seconds();
        if (clock >= 0) lastSurvivalSeconds = clock;
        if (result.oxygen() >= 0) lastOxygenPercent = result.oxygen();
        if (pauseCheck != null) {
            confirmPause(result);
            return;
        }
        if (normal && checkAlerts) {
            nextAlertScan = SystemClock.elapsedRealtime() + GameTaskScheduler.MONITOR_INTERVAL_MS;
            if (pauseBelowOxygen > 0 && hasConfirmedLowOxygen(result.oxygen()) && !manualTouchActive()) {
                startPause(scheduler, true, clock);
                return;
            }
        }
        if (userGesture || (scheduler.waitingForRelease() && manualTouchActive())) {
            scheduleScan(GameTaskScheduler.INTERACTION_INTERVAL_MS);
            return;
        }
        if (timedPause != null && !manualTouchActive() && timedPause.reached(clock, SystemClock.elapsedRealtime())) {
            startPause(scheduler, false, clock);
            return;
        }
        GameTaskScheduler.State previous = scheduler.state();
        GameTaskScheduler.Tick tick = scheduler.runFrame(frame, clock, this::tapWhenIdle);
        if (previous != scheduler.state()) logEvent(scheduler.state() == GameTaskScheduler.State.NORMAL
                ? "返回普通状态" : "识别到选核桃页面");
        if (tick.status() != null && !tick.status().equals(message)) {
            message = tick.status();
            if (!message.startsWith("等待选核桃页面") && !message.startsWith("普通状态")) logEvent(message);
        }
        long delay = tick.delayMs();
        if (scheduler.state() == GameTaskScheduler.State.NORMAL) {
            delay = Math.min(delay, Math.max(1, nextAlertScan - SystemClock.elapsedRealtime()));
        }
        scheduleScan(delay);
    }

    private boolean hasConfirmedLowOxygen(int oxygen) {
        if (oxygen < 0) return false;
        if (oxygen >= pauseBelowOxygen) {
            lowOxygenReadings = 0;
            return false;
        }
        if (lowOxygenReadings < 2) lowOxygenReadings++;
        return lowOxygenReadings == 2;
    }

    private void startPause(GameTaskScheduler scheduler, boolean oxygen, long seconds) throws Exception {
        scheduler.pauseNormalTasks();
        releaseTouches();
        pauseCheck = new PauseCheck(oxygen, seconds, false);
        scheduleScan(0);
    }

    private void confirmPause(GameScanner.Result result) throws Exception {
        PauseCheck check = pauseCheck;
        pauseCheck = null;
        boolean valid = check.oxygen ? result.oxygen() >= 0 && result.oxygen() < pauseBelowOxygen
                : result.seconds() >= check.seconds && result.seconds() <= check.seconds + 1;
        if (!valid || !result.frame().hasImage() || result.frame().isRelicScreen() || manualTouchActive()) {
            scheduleScan(0);
            return;
        }
        if (!check.moved) {
            logEvent((check.oxygen ? "低氧保险" : "定时暂停") + " · 已释放输入，轻推左摇杆");
            pauseController.moveStick(SkillMacro.Stick.LEFT, new StickPosition(0, -0.65f));
            pauseCheck = new PauseCheck(check.oxygen, check.seconds, true);
            pending = worker.schedule(() -> {
                try {
                    pauseController.reset();
                    scan();
                } catch (Exception error) {
                    failTasks(error);
                }
            }, 120, TimeUnit.MILLISECONDS);
            return;
        }
        pauseController.pressKey(KeyEvent.KEYCODE_BUTTON_START);
        pending = worker.schedule(() -> {
            String reason = check.oxygen ? "低氧保险触发 · 维生系统 " + result.oxygen() + "%"
                    : "定时暂停 · 生存 " + check.seconds / 60 + " 分 " + check.seconds % 60 + " 秒";
            beginTaskStop(reason + " · 已发送 START", check.oxygen ? TASK_ERROR : TASK_COMPLETED);
        }, 65, TimeUnit.MILLISECONDS);
    }

    private void failTasks(Exception error) {
        report(error);
        if (phase == RUNNING) {
            beginTaskStop(message, TASK_ERROR);
            cancelTouches();
        }
    }

    private void checkTarget() throws Exception {
        Display target = display.getDisplay();
        Point size = new Point();
        target.getRealSize(size);
        int id = target.getDisplayId();
        if (id == Display.DEFAULT_DISPLAY || !target.isValid()) {
            throw new IOException("游戏虚拟屏已失效");
        }
        int displayState = target.getState();
        if (displayState != Display.STATE_ON) {
            throw new IOException("游戏虚拟屏未亮起 · 显示状态 " + displayState);
        }
        if (size.x != WIDTH || size.y != HEIGHT) {
            throw new IOException("游戏虚拟屏尺寸已变化 · " + size.x + "×" + size.y);
        }
        ComponentName activity = previewActivity(findGameTask(id, false));
        if (activity == null && phase == RUNNING) {
            throw new IOException("游戏画面已退出" + recentGameExit());
        }
        if (activity == null || !GAME.equals(activity.getPackageName())) {
            throw new IOException("请先进入 Warframe 游戏画面");
        }
    }

    private String recentGameExit() {
        try {
            ActivityManager manager = shellContext.getSystemService(ActivityManager.class);
            for (ApplicationExitInfo exit : manager.getHistoricalProcessExitReasons(GAME, 0, 4)) {
                if (exit.getTimestamp() >= gameStartedAt && GAME.equals(exit.getProcessName())) {
                    return " · Android 记录：" + TaskHistory.describeExit(exit.getReason());
                }
            }
        } catch (RuntimeException error) {
            Log.w("WarframeSurvival", "Could not read Warframe exit history", error);
        }
        return "";
    }

    private int manualTargetUid() throws Exception {
        Display target = display.getDisplay();
        int id = target.getDisplayId();
        if (id == Display.DEFAULT_DISPLAY || target.getState() != Display.STATE_ON) {
            throw new IOException("虚拟屏不可用");
        }
        ComponentName activity = previewActivity(findGameTask(id, false));
        if (activity != null) {
            String packageName = activity.getPackageName();
            if (GAME.equals(packageName)) return gameUid;
            Integer uid = loginWindowUids.get(packageName);
            if (uid == null) {
                uid = packageUid(packageName);
                loginWindowUids.put(packageName, uid);
            }
            return uid;
        }
        throw new IOException("当前窗口无法转发触摸");
    }

    private int packageUid(String name) throws Exception {
        String prefix = "package:" + name + " uid:";
        String uid = findLine(command("/system/bin/cmd", "package", "list", "packages",
                "-U", "--user", gameUser, name), prefix, "无法解析窗口应用的 UID");
        return Integer.parseInt(uid.substring(prefix.length()));
    }

    private ComponentName previewActivity(Object task) throws ReflectiveOperationException {
        if (task == null || !task.getClass().getField("visible").getBoolean(task)) return null;
        ComponentName top = (ComponentName) task.getClass().getField("topActivity").get(task);
        return top != null && (GAME.equals(top.getPackageName()) || loginWindows.contains(top)) ? top : null;
    }

    private boolean manualTouchActive() {
        return userGesture || queuedManualTouches.get() > 0
                || SystemClock.uptimeMillis() - lastManualTouch < MANUAL_TOUCH_SETTLE_MS;
    }

    private TapResult tapWhenIdle(String operation, Point point) throws Exception {
        if (manualTouchActive()) return TapResult.MANUAL_TOUCH_ACTIVE;
        try {
            sendPoint(MotionEvent.ACTION_DOWN, point);
            SystemClock.sleep(45);
            sendPoint(MotionEvent.ACTION_UP, point);
            return TapResult.SENT;
        } catch (InputRejectedException error) {
            cancelTouches();
            String detail = operation + " · 坐标 (" + point.x + ", " + point.y + ") · "
                    + error.getMessage() + " · " + inputWindowDetails() + " · 继续识别游戏画面";
            Log.w("WarframeInput", detail, error);
            logEvent(detail);
            return TapResult.REJECTED;
        } catch (Exception error) {
            cancelTouches();
            throw error;
        }
    }

    private String inputWindowDetails() {
        Display target = display.getDisplay();
        String window;
        try {
            Object task = findGameTask(target.getDisplayId(), false);
            if (task == null) {
                window = "未找到游戏任务";
            } else {
                Class<?> type = task.getClass();
                ComponentName top = (ComponentName) type.getField("topActivity").get(task);
                window = "游戏任务顶部 " + (top == null ? "未知" : top.flattenToShortString())
                        + " · 任务可见 " + type.getField("visible").getBoolean(task);
            }
        } catch (Exception error) {
            window = "读取游戏窗口失败 " + error.getClass().getSimpleName();
        }
        return window + " · 显示状态 " + target.getState();
    }

    private void sendPoint(int action, Point point) throws Exception {
        sendTouch(action, new int[]{0}, new float[]{point.x}, new float[]{point.y}, gameUid);
    }

    private void sendTouch(int action, int[] ids, float[] xs, float[] ys, int targetUid) throws Exception {
        int masked = action & MotionEvent.ACTION_MASK;
        int pointerIndex = (action & MotionEvent.ACTION_POINTER_INDEX_MASK) >> MotionEvent.ACTION_POINTER_INDEX_SHIFT;
        if (ids == null || xs == null || ys == null || ids.length < 1 || ids.length > 10
                || ids.length != xs.length || ids.length != ys.length || pointerIndex >= ids.length) {
            throw new IllegalArgumentException("触点数据无效");
        }
        if (masked == MotionEvent.ACTION_DOWN) {
            cancelTouches();
            gestureStart = SystemClock.uptimeMillis();
            gestureUid = targetUid;
        } else if (activeIds == null) {
            return;
        }
        emitTouch(action, ids, xs, ys);
        switch (masked) {
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> activeIds = null;
            case MotionEvent.ACTION_POINTER_UP -> {
                activeIds = new int[ids.length - 1];
                activeXs = new float[activeIds.length];
                activeYs = new float[activeIds.length];
                for (int i = 0, j = 0; i < ids.length; i++) {
                    if (i == pointerIndex) continue;
                    activeIds[j] = ids[i];
                    activeXs[j] = xs[i];
                    activeYs[j++] = ys[i];
                }
            }
            default -> {
                activeIds = ids;
                activeXs = xs;
                activeYs = ys;
            }
        }
    }

    private void emitTouch(int action, int[] ids, float[] xs, float[] ys) throws Exception {
        int masked = action & MotionEvent.ACTION_MASK;
        int lifted = masked == MotionEvent.ACTION_POINTER_UP
                ? (action & MotionEvent.ACTION_POINTER_INDEX_MASK) >> MotionEvent.ACTION_POINTER_INDEX_SHIFT : -1;
        var pointers = new MotionEvent.PointerProperties[ids.length];
        var positions = new MotionEvent.PointerCoords[ids.length];
        for (int i = 0; i < ids.length; i++) {
            if (ids[i] < 0 || ids[i] > 31 || !Float.isFinite(xs[i]) || !Float.isFinite(ys[i])
                    || xs[i] < 0 || xs[i] >= WIDTH || ys[i] < 0 || ys[i] >= HEIGHT) {
                throw new IllegalArgumentException("触点超出虚拟屏");
            }
            pointers[i] = new MotionEvent.PointerProperties();
            pointers[i].id = ids[i];
            pointers[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            positions[i] = new MotionEvent.PointerCoords();
            positions[i].x = xs[i];
            positions[i].y = ys[i];
            positions[i].pressure = i == lifted || masked == MotionEvent.ACTION_UP ? 0 : 1;
            positions[i].size = 1;
        }
        MotionEvent event = MotionEvent.obtain(gestureStart, SystemClock.uptimeMillis(), action, ids.length,
                pointers, positions, 0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            injectToGame(event, gestureUid);
        } finally {
            event.recycle();
        }
    }

    private void sendJoystick(StickPosition left, StickPosition right) throws Exception {
        if (nativePad != null) {
            nativePad.move(left.x(), left.y(), right.x(), right.y());
            return;
        }
        MotionEvent.PointerProperties pointer = new MotionEvent.PointerProperties();
        pointer.id = 0;
        pointer.toolType = MotionEvent.TOOL_TYPE_UNKNOWN;
        MotionEvent.PointerCoords axes = new MotionEvent.PointerCoords();
        axes.setAxisValue(MotionEvent.AXIS_X, left.x());
        axes.setAxisValue(MotionEvent.AXIS_Y, left.y());
        axes.setAxisValue(MotionEvent.AXIS_Z, right.x());
        axes.setAxisValue(MotionEvent.AXIS_RZ, right.y());
        long now = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(now, now, MotionEvent.ACTION_MOVE, 1,
                new MotionEvent.PointerProperties[]{pointer}, new MotionEvent.PointerCoords[]{axes},
                0, 0, 1, 1, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, InputDevice.SOURCE_JOYSTICK, 0);
        try {
            injectToGame(event, gameUid);
        } finally {
            event.recycle();
        }
    }

    private void injectToGame(InputEvent event, int targetUid) throws Exception {
        if (inputManager == null) {
            Class<?> type = Class.forName("android.hardware.input.InputManagerGlobal");
            injectEvent = type.getMethod("injectInputEvent", InputEvent.class, int.class, int.class);
            setDisplayId = InputEvent.class.getMethod("setDisplayId", int.class);
            inputManager = type.getMethod("getInstance").invoke(null);
        }
        int displayId = display.getDisplay().getDisplayId();
        setDisplayId.invoke(event, displayId);
        try {
            if (!Boolean.TRUE.equals(injectEvent.invoke(inputManager, event, 1, targetUid))) {
                throw new InputRejectedException(event, displayId, targetUid, null);
            }
        } catch (InvocationTargetException error) {
            if (error.getCause() instanceof SecurityException denied) {
                throw new InputRejectedException(event, displayId, targetUid, denied);
            }
            throw error;
        }
    }

    private static final class InputRejectedException extends IOException {
        InputRejectedException(InputEvent event, int displayId, int targetUid, SecurityException denied) {
            super("Android 拒绝了" + describe(event) + " · 虚拟屏 " + displayId + " · 目标 UID " + targetUid
                    + " · " + (denied == null ? "输入接口返回 false，系统未提供具体原因" : denied), denied);
        }

        private static String describe(InputEvent event) {
            MotionEvent motion = (MotionEvent) event;
            String source = motion.isFromSource(InputDevice.SOURCE_JOYSTICK) ? "摇杆事件" : "触摸事件";
            return source + " " + MotionEvent.actionToString(motion.getAction());
        }
    }

    private void cancelTouches() {
        try {
            releaseTouches();
        } catch (Exception error) {
            Log.w("WarframeSurvival", "Could not cancel touch gesture", error);
        } finally {
            activeIds = null;
        }
    }

    private void releaseTouches() throws Exception {
        userGesture = false;
        if (activeIds == null) return;
        emitTouch(MotionEvent.ACTION_CANCEL, activeIds, activeXs, activeYs);
        activeIds = null;
    }

    @Override public void stopSurvival() {
        worker.execute(() -> {
            if (taskScheduler == null) return;
            beginTaskStop(taskScheduler.stopMessage(), TASK_STOPPED);
        });
    }

    private void beginTaskStop(String result, int outcome) {
        cancelPending();
        timedPause = null;
        detachTasks();
        completeTaskStop(result, outcome, INPUT_RELEASE_RETRIES);
    }

    private void completeTaskStop(String result, int outcome, int retries) {
        pending = null;
        Exception failure = tryReleaseTaskInputs();
        if (failure != null && retries > 0) {
            message = "正在停止任务 · 释放输入";
            pending = worker.schedule(() -> completeTaskStop(result, outcome, retries - 1),
                    INPUT_RELEASE_RETRY_MS, TimeUnit.MILLISECONDS);
            return;
        }
        String status = result;
        if (failure != null) {
            Exception detail = failure.getSuppressed().length > 0
                    && failure.getSuppressed()[0] instanceof Exception suppressed ? suppressed : failure;
            logEvent("释放任务输入失败 · " + detail.getMessage());
            status += INPUT_RELEASE_PENDING;
        }
        if (!status.equals(message)) logEvent(status);
        message = status;
        taskOutcome = failure == null ? outcome : TASK_ERROR;
        phase = READY;
    }

    @Override public void lockScreen() {
        displayPowerWorker.execute(() -> {
            try {
                DisplayManager manager = shellContext.getSystemService(DisplayManager.class);
                Display mainDisplay = manager.getDisplay(Display.DEFAULT_DISPLAY);
                if (mainDisplay == null) throw new IOException("未找到手机主屏");
                command("/system/bin/input", "-d", String.valueOf(Display.DEFAULT_DISPLAY), "keyevent", "KEYCODE_SLEEP");
                long deadline = SystemClock.uptimeMillis() + 1_200;
                do {
                    int state = mainDisplay.getState();
                    if (state == Display.STATE_OFF || state == Display.STATE_DOZE || state == Display.STATE_DOZE_SUSPEND) {
                        logEvent("手机主屏已熄灭");
                        return;
                    }
                    SystemClock.sleep(100);
                } while (SystemClock.uptimeMillis() < deadline);
                throw new IOException("主屏仍亮着，请查看系统锁屏设置");
            } catch (Exception error) {
                report(new IOException("锁屏失败 · " + error.getMessage(), error));
            }
        });
    }

    @Override public boolean closeGame(String confirmation) {
        return requestOnWorker(() -> {
            if (phase == RUNNING && !CLOSE_CONFIRMATION.equals(confirmation)) return false;
            if (phase == CLOSED) return true;
            try {
                command("/system/bin/am", "force-stop", "--user", gameUser, GAME);
            } catch (Exception error) {
                report(new IOException("关闭 Warframe 失败 · " + error.getMessage(), error));
                return false;
            }
            release();
            message = "游戏已关闭";
            logEvent(message);
            return true;
        });
    }

    @Override public void destroy() {
        worker.execute(() -> {
            try {
                release();
            } finally {
                recognition.shutdownNow();
                displayPowerWorker.shutdownNow();
                if (previewSurface != null) previewSurface.release();
                System.exit(0);
            }
        });
    }

    private void cancelPending() {
        scanGeneration++;
        pauseCheck = null;
        if (inFlight != null) {
            inFlight.cancel(false);
            inFlight = null;
        }
        if (pending != null) pending.cancel(false);
        pending = null;
    }

    private void detachTasks() {
        if (taskScheduler == null) return;
        if (stats != null) stats.flush(renderer, taskScheduler, this::logEvent);
        stats = null;
        scanner = null;
        releasingTasks = taskScheduler;
        taskScheduler = null;
    }

    private void releaseTaskInputs() throws Exception {
        if (releasingTasks != null) {
            releasingTasks.pauseNormalTasks();
            releasingTasks = null;
        }
        pauseController.reset();
    }

    private Exception tryReleaseTaskInputs() {
        try {
            releaseTaskInputs();
            return null;
        } catch (Exception error) {
            Log.w("WarframeSurvival", "Could not release task input", error);
            return error;
        }
    }

    private void release() {
        cancelPending();
        if (desktopControl != null) desktopControl.close();
        desktopControl = null;
        if (desktopVideo != null) desktopVideo.close();
        desktopVideo = null;
        desktopDirect = false;
        desktopTakeover = false;
        timedPause = null;
        lastSurvivalSeconds = SurvivalClock.UNREADABLE;
        lastOxygenPercent = SurvivalAlerts.UNREADABLE;
        if (powerKeepAlive != null) powerKeepAlive.cancel(false);
        powerKeepAlive = null;
        if (gameTaskWatch != null) gameTaskWatch.cancel(false);
        gameTaskWatch = null;
        trackedTaskId = recentsHandledTaskId = -1;
        lastTaskMove = 0;
        detachTasks();
        tryReleaseTaskInputs();
        releasingTasks = null;
        pauseController.clear();
        if (manualTakeover) {
            try {
                manualController.reset();
            } catch (Exception error) {
                Log.w("WarframeSurvival", "Could not release manual gamepad", error);
            }
            manualController.clear();
            manualTakeover = false;
        }
        cancelTouches();
        phase = CLOSED;
        if (nativePad != null) nativePad.close();
        nativePad = null;
        if (gamepad != null) gamepad.close();
        gamepad = null;
        if (virtualGameDisplay != null) virtualGameDisplay.close();
        virtualGameDisplay = null;
        display = null;
        loginWindows = Set.of();
        GpuPreview active = renderer;
        renderer = null;
        if (active != null) active.close();
    }

    private static String findLine(String output, String prefix, String error) throws IOException {
        return output.lines().map(String::strip).filter(line -> line.startsWith(prefix)).findFirst()
                .orElseThrow(() -> new IOException(error));
    }

    static String command(String... args) throws Exception {
        java.lang.Process process = new ProcessBuilder(args).redirectErrorStream(true).start();
        FutureTask<byte[]> read = new FutureTask<>(() -> {
            try (var stream = process.getInputStream()) {
                return stream.readAllBytes();
            }
        });
        new Thread(read, "wf-shell-output").start();
        try {
            if (!process.waitFor(8, TimeUnit.SECONDS)) throw new IOException("系统命令超时");
            String output = new String(read.get(1, TimeUnit.SECONDS), StandardCharsets.UTF_8);
            if (process.exitValue() != 0) throw new IOException(output.trim());
            return output;
        } finally {
            process.destroyForcibly();
        }
    }

    private void report(Exception error) {
        Throwable cause = error;
        while ((cause instanceof java.lang.reflect.InvocationTargetException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        String detail = cause.getMessage();
        message = "操作失败 · " + (detail == null || detail.isBlank() ? cause.getClass().getSimpleName() : detail);
        Log.w("WarframeSurvival", message, error);
        logEvent(message);
    }
}
