package dev.wfassistant.mobile;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.RemoteException;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.wfassistant.mobile.SmtpNotifications.Event;

public final class BackgroundTaskService extends Service {
    private static final String START = "dev.wfassistant.mobile.START_BACKGROUND_TASK";
    private static final String LOCK_SCREEN = "dev.wfassistant.mobile.LOCK_SCREEN_FROM_NOTIFICATION";
    private static final String CHANNEL = "running_task";
    private static final int NOTIFICATION_ID = 1;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Runnable poll = this::pollSession;
    private GameConnection connection;
    private TaskHistory history;
    private PowerManager.WakeLock wakeLock;
    private ISurvivalSession session;
    private String header, sessionLog = "";
    private final StringBuilder taskLog = new StringBuilder();
    private long logCursor;
    private boolean foreground, finishing;

    static void start(Context context, boolean relic, int limit, String macroJson, long pauseAtSeconds, int pauseBelowOxygen) {
        GameConnection connection = AssistantApplication.connection(context);
        if (!connection.beginBackgroundTask()) return;
        TaskHistory history = new TaskHistory(context);
        PowerManager power = context.getSystemService(PowerManager.class);
        boolean exempt = power.isIgnoringBatteryOptimizations(context.getPackageName());
        boolean restricted = context.getSystemService(ActivityManager.class).isBackgroundRestricted();
        try {
            history.begin("请求启动后台任务 · 系统电池优化" + (exempt ? "已豁免" : "仍开启")
                    + " · Android 后台限制" + (restricted ? "已启用" : "未启用"));
        } catch (IOException error) {
            connection.endBackgroundTask();
            Toast.makeText(context, "上次日志归档失败，任务未启动", Toast.LENGTH_LONG).show();
            Log.w("WarframeSurvival", "Could not archive previous task log", error);
            return;
        }
        try {
            context.startForegroundService(new Intent(context, BackgroundTaskService.class).setAction(START)
                    .putExtra("relic", relic).putExtra("limit", limit).putExtra("macro", macroJson)
                    .putExtra("pauseAtSeconds", pauseAtSeconds)
                    .putExtra("pauseBelowOxygen", pauseBelowOxygen));
        } catch (RuntimeException error) {
            String reason = "系统拒绝启动后台任务 · " + error.getMessage();
            String log = history.finish(history.read(), reason);
            SmtpNotifications.deliver(context, Event.ERROR, reason, log, null, null);
            connection.endBackgroundTask();
            Toast.makeText(context, "后台任务启动失败，详情见日志", Toast.LENGTH_LONG).show();
            Log.w("WarframeSurvival", reason, error);
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        connection = AssistantApplication.connection(this);
        history = new TaskHistory(this);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (LOCK_SCREEN.equals(action)) {
            ISurvivalSession active = session;
            if (active != null && !finishing) {
                worker.execute(() -> {
                    try {
                        active.lockScreen();
                    } catch (RemoteException | RuntimeException error) {
                        Log.w("WarframeSurvival", "Could not lock screen from notification", error);
                    }
                });
            } else if (header == null) {
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (!START.equals(action) || !connection.hasBackgroundTask()) {
            if (header == null) stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (header != null) return START_NOT_STICKY;

        PowerManager power = getSystemService(PowerManager.class);
        header = history.read();
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            foreground = true;
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WarframeSurvival:RunningTask");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        } catch (RuntimeException error) {
            Log.w("WarframeSurvival", "Could not protect background task", error);
            Toast.makeText(this, "无法保护后台任务，详情见日志", Toast.LENGTH_LONG).show();
            finish("后台保护启动失败 · " + error, Event.ERROR, null);
            return START_NOT_STICKY;
        }
        session = connection.session();
        if (session == null) {
            finish("Shizuku 用户服务未连接，任务未启动", Event.ERROR, null);
            return START_NOT_STICKY;
        }

        ISurvivalSession active = session;
        boolean relic = intent.getBooleanExtra("relic", false);
        int limit = intent.getIntExtra("limit", 0);
        String macro = intent.getStringExtra("macro");
        long pauseAtSeconds = intent.getLongExtra("pauseAtSeconds", 0);
        int pauseBelowOxygen = intent.getIntExtra("pauseBelowOxygen", 0);
        worker.execute(() -> {
            try {
                boolean started = active.startSurvival(relic, limit, macro, pauseAtSeconds, pauseBelowOxygen);
                readSession(active, started);
            } catch (RemoteException | RuntimeException error) {
                connectionLost(error);
            }
        });
        return START_NOT_STICKY;
    }

    private Notification notification() {
        NotificationChannel channel = new NotificationChannel(CHANNEL, "后台任务", NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent lock = PendingIntent.getService(this, 0,
                new Intent(this, BackgroundTaskService.class).setAction(LOCK_SCREEN), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_task_notification).setContentTitle(getString(R.string.app_name))
                .setContentText("后台运行中 · 可以锁屏").setOngoing(true).setOnlyAlertOnce(true)
                .setContentIntent(open).setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(new Notification.Action.Builder(null, "锁屏", lock).build()).build();
    }

    private void pollSession() {
        ISurvivalSession active = session;
        if (finishing || active == null) return;
        if (active != connection.session()) {
            finish("Shizuku 连接中断，后台任务已结束", Event.INTERRUPTED, null);
            return;
        }
        worker.execute(() -> {
            try {
                readSession(active, true);
            } catch (RemoteException | RuntimeException error) {
                connectionLost(error);
            }
        });
    }

    private void readSession(ISurvivalSession active, boolean started) throws RemoteException {
        int phase = active.phase();
        String status = active.status();
        String log = started ? collectLog(active) : null;
        Event event = !started ? Event.ERROR : phase == VirtualGameSession.RUNNING ? null
                : switch (active.taskOutcome()) {
                    case VirtualGameSession.TASK_COMPLETED -> Event.COMPLETED;
                    case VirtualGameSession.TASK_ERROR -> Event.ERROR;
                    default -> null;
                };
        byte[] screenshot = event == Event.COMPLETED && SmtpNotifications.wantsScreenshot(this)
                ? completionScreenshot(active) : null;
        main.post(() -> {
            if (finishing) return;
            if (log != null) sessionLog = log;
            if (!started) finish("任务未启动 · " + status, event, null);
            else if (phase != VirtualGameSession.RUNNING) finish("后台任务结束 · " + status, event, screenshot);
            else {
                history.update(logText());
                main.postDelayed(poll, 1_000);
            }
        });
    }

    private byte[] completionScreenshot(ISurvivalSession active) {
        File file = null;
        try {
            file = File.createTempFile("smtp-screen-", ".png", getCacheDir());
            try (ParcelFileDescriptor output = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY)) {
                if (!active.saveScreenshot(output)) return null;
            }
            return Files.readAllBytes(file.toPath());
        } catch (IOException | RemoteException | RuntimeException error) {
            Log.w("WarframeSMTP", "Completion screenshot unavailable", error);
            return null;
        } finally {
            if (file != null && !file.delete()) Log.w("WarframeSMTP", "Could not remove temporary screenshot");
        }
    }

    private String collectLog(ISurvivalSession active) throws RemoteException {
        String[] batch = active.taskLogSince(logCursor);
        if (batch.length == 0) return null;
        long first = Long.parseLong(batch[0]);
        if (first > logCursor + 1) appendLog("部分日志超出服务缓冲区 · " + (first - logCursor - 1) + " 条");
        for (int i = 1; i < batch.length; i++) appendLog(batch[i]);
        logCursor = first + batch.length - 2;
        return taskLog.toString();
    }

    private void appendLog(String entry) {
        if (taskLog.length() > 0) taskLog.append('\n');
        taskLog.append(entry);
    }

    private void stopSession(ISurvivalSession active) {
        try {
            active.stopSurvival();
        } catch (RemoteException | RuntimeException error) {
            Log.w("WarframeSurvival", "Could not stop session during background service teardown", error);
        }
    }

    private void connectionLost(Exception error) {
        Log.w("WarframeSurvival", "Background task lost its Shizuku connection", error);
        main.post(() -> finish("Shizuku 用户服务通信失败 · " + error.getClass().getSimpleName(),
                Event.INTERRUPTED, null));
    }

    private String logText() {
        return sessionLog.isEmpty() ? header : header + "\n" + sessionLog;
    }

    private void finish(String reason, Event event, byte[] screenshot) {
        if (finishing) return;
        finishLogAndNotify(reason, event, screenshot, foreground ? () -> main.post(this::stopSelf) : null);
        if (!foreground) stopSelf();
    }

    private void finishLogAndNotify(String reason, Event event, byte[] screenshot, Runnable done) {
        finishing = true;
        String log = header == null ? null : history.finish(logText(), reason);
        SmtpNotifications.deliver(this, event, reason, log, screenshot, done);
    }

    @Override public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if (!finishing && header != null) {
            finishLogAndNotify("后台服务被停止", Event.INTERRUPTED, null, null);
            ISurvivalSession active = session;
            if (active != null) worker.execute(() -> stopSession(active));
        }
        worker.shutdown();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE);
        if (header != null) connection.endBackgroundTask();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
