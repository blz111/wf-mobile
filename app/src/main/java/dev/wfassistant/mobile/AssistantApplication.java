package dev.wfassistant.mobile;

import android.app.Application;
import android.content.Context;

import rikka.shizuku.ShizukuProvider;

public final class AssistantApplication extends Application {
    private GameConnection gameConnection;
    private TaskHistory history;

    static TaskHistory history(Context context) {
        return ((AssistantApplication) context.getApplicationContext()).history;
    }

    static GameConnection connection(Context context) {
        AssistantApplication app = (AssistantApplication) context.getApplicationContext();
        if (app.gameConnection == null) app.gameConnection = new GameConnection(app);
        return app.gameConnection;
    }

    @Override public void onCreate() {
        super.onCreate();
        history = new TaskHistory(this);
        history.recoverInterruptedRun();
    }

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        ShizukuProvider.disableAutomaticSuiInitialization();
    }
}
