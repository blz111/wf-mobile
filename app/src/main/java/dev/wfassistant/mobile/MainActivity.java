package dev.wfassistant.mobile;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.RemoteException;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import static dev.wfassistant.mobile.ComposeDashboard.HOME_PAGE;
import static dev.wfassistant.mobile.ComposeDashboard.TASK_PAGE;

public final class MainActivity extends ComponentActivity {
    private static final int REQUEST_NOTIFICATIONS = 1;
    private static final int MAX_MACRO_FILE_BYTES = 4 * 1024 * 1024;
    private static final int TASK_TAB = 0, MACRO_TAB = 1, TAKEOVER_TAB = 2, LOG_TAB = 3;
    private static final int RELIC_SETTINGS = 0, MACRO_SETTINGS = 1, PAUSE_SETTINGS = 2, OXYGEN_SETTINGS = 3;
    private int ink, accent, pale, surface, background, onAccent;
    private boolean dark, changingTheme;
    private int page = HOME_PAGE;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService statusWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService screenshotWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService macroFileWorker = Executors.newSingleThreadExecutor();
    private final ActivityResultLauncher<String> macroFilePicker =
            registerForActivityResult(new ActivityResultContracts.GetContent(), this::readMacroFile);
    private GameConnection gameConnection;
    private TaskHistory taskHistory;
    private ISurvivalSession session;
    private boolean visible, polling, expanded, touching, saving, hasGameFrame, desktopDirect;
    private boolean takeoverActive, takeoverSwitching;
    private boolean closeBusy;
    private final boolean[] feedbackBusy = new boolean[2];
    private final Boolean[] feedbackMuted = new Boolean[2];
    private int phase = VirtualGameSession.CLOSED;
    private String statusMessage = "";
    private long lastSurvivalSeconds = SurvivalClock.UNREADABLE;
    private int lastOxygenPercent = SurvivalAlerts.UNREADABLE;
    private FrameLayout smallPreview, fullPreview;
    private ScrollView compact;
    private LinearLayout taskPage;
    private QuickTaskBar taskBar;
    private ComposeDashboard dashboard;
    private TextView state, taskLog, pickingHint;
    private TextureView preview;
    private Surface previewSurface;
    private int previewWidth, previewHeight;
    private Button takeoverButton;
    private VirtualGamepadView gamepad;
    private final Button[] tabs = new Button[4];
    private final LinearLayout[] panels = new LinearLayout[4];
    private LinearLayout tabContent, relicSettings, macroSettings, pauseSettings, oxygenSettings;
    private TextView relicLabel, macroLabel, pauseLabel, oxygenLabel;
    private CheckBox relicTask, macroTask, pauseTask, oxygenTask;
    private EditText relicLimit, pauseDuration, oxygenThreshold;
    private Spinner macroPicker, pauseUnit;
    private MacroEditor macroEditor;
    private int activeTab = TASK_TAB;
    private Consumer<Point> pointReceiver;
    private final OnBackInvokedCallback closeExpandedPreview = () -> setExpanded(false);

    private final GameConnection.Listener connectionListener = this::connectionChanged;
    private final Runnable nextPoll = this::poll;

    @Override protected void onCreate(Bundle savedState) {
        dark = Screen.dark(this);
        if (dark) setTheme(R.style.AssistantTheme_Dark);
        super.onCreate(savedState);
        DashboardPalette palette = new DashboardPalette(dark);
        ink = palette.getInk();
        accent = palette.getAccent();
        pale = palette.getSelected();
        surface = palette.getSurface();
        background = palette.getBackground();
        onAccent = palette.getOnAccent();
        if (savedState != null) {
            page = savedState.getInt("page", HOME_PAGE);
            activeTab = savedState.getInt("task_tab", TASK_TAB);
        }
        gameConnection = AssistantApplication.connection(this);
        taskHistory = AssistantApplication.history(this);
        if (Build.VERSION.SDK_INT < 35) {
            getWindow().setDecorFitsSystemWindows(false);
            getWindow().setStatusBarColor(Color.TRANSPARENT);
            getWindow().setNavigationBarColor(Color.TRANSPARENT);
        }
        buildUi();
        if (getLastCustomNonConfigurationInstance() instanceof MacroEditor.Draft draft) macroEditor.restoreDraft(draft);
        applySystemBars();
        gameConnection.attach(connectionListener);
    }

    private void readMacroFile(Uri uri) {
        if (uri == null) return;
        macroFileWorker.execute(() -> {
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IOException("无法打开所选文件");
                byte[] bytes = input.readNBytes(MAX_MACRO_FILE_BYTES + 1);
                if (bytes.length > MAX_MACRO_FILE_BYTES) throw new IOException("JSON 文件不能超过 4 MB");
                List<SkillMacro> imported = SkillMacro.parseImport(new String(bytes, StandardCharsets.UTF_8));
                ui.post(() -> {
                    if (!isDestroyed()) macroEditor.importFile(imported);
                });
            } catch (Exception error) {
                ui.post(() -> {
                    if (!isDestroyed()) Toast.makeText(this, "导入失败 · " + error.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("page", page);
        state.putInt("task_tab", activeTab);
    }

    @Override public Object onRetainCustomNonConfigurationInstance() {
        return macroEditor.retainDraft();
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        updateTakeoverControls();
        gameConnection.connect(false);
        updatePreviewSurface();
        refreshTaskLog(null);
        if (taskBar.isOpen()) readFeedback();
        poll();
    }

    @Override protected void onResume() {
        super.onResume();
        updateBackgroundOptions();
    }

    @Override protected void onStop() {
        endGesture();
        visible = false;
        taskBar.dismiss();
        updateTakeoverControls();
        if (takeoverActive) call(ISurvivalSession::releaseManualGamepad);
        updatePreviewSurface();
        ui.removeCallbacks(nextPoll);
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (expanded) getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(closeExpandedPreview);
        gameConnection.detach(connectionListener, changingTheme || isChangingConfigurations());
        session = null;
        ui.removeCallbacksAndMessages(null);
        if (previewSurface != null) previewSurface.release();
        previewSurface = null;
        statusWorker.shutdownNow();
        screenshotWorker.shutdown();
        macroFileWorker.shutdownNow();
        super.onDestroy();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) applySystemBars();
        else if (gamepad != null) gamepad.releaseAll();
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(background);
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(background);
        root.addView(shell, new FrameLayout.LayoutParams(-1, -1));
        shell.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        FrameLayout pages = new FrameLayout(this);
        shell.addView(pages, new LinearLayout.LayoutParams(-1, 0, 1));
        compact = new ScrollView(this) {
            @Override protected void measureChildWithMargins(View child, int widthSpec, int widthUsed,
                                                             int heightSpec, int heightUsed) {
                if (activeTab != LOG_TAB) {
                    super.measureChildWithMargins(child, widthSpec, widthUsed, heightSpec, heightUsed);
                    return;
                }
                // The log tab uses the screen as its viewport and scrolls only its log pane.
                ViewGroup.MarginLayoutParams margins = (ViewGroup.MarginLayoutParams) child.getLayoutParams();
                int horizontal = getPaddingLeft() + getPaddingRight() + margins.leftMargin + margins.rightMargin;
                int vertical = getPaddingTop() + getPaddingBottom() + margins.topMargin + margins.bottomMargin;
                child.measure(getChildMeasureSpec(widthSpec, horizontal + widthUsed, margins.width),
                        getChildMeasureSpec(heightSpec, vertical + heightUsed, margins.height));
            }

            @Override public boolean onInterceptTouchEvent(MotionEvent event) {
                return activeTab != LOG_TAB && super.onInterceptTouchEvent(event);
            }
        };
        compact.setFillViewport(true);
        compact.setBackgroundColor(background);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setFocusableInTouchMode(true);
        body.setPadding(dp(16), dp(12), dp(16), dp(16));
        compact.addView(body, new ScrollView.LayoutParams(-1, -1));
        taskPage = new LinearLayout(this);
        taskPage.setOrientation(LinearLayout.VERTICAL);
        pages.addView(taskPage, new FrameLayout.LayoutParams(-1, -1));
        taskPage.addView(compact, new LinearLayout.LayoutParams(-1, 0, 1));
        taskBar = new QuickTaskBar(this, dark);
        taskPage.addView(taskBar.getView(), new LinearLayout.LayoutParams(-1, -2));
        smallPreview = new FrameLayout(this);
        smallPreview.setBackground(card(0xff101117, 14));
        smallPreview.setClipToOutline(true);
        body.addView(smallPreview, new LinearLayout.LayoutParams(-1, dp(200)));
        preview = new TextureView(this);
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
                if (previewSurface != null) previewSurface.release();
                previewSurface = new Surface(texture);
                onSurfaceTextureSizeChanged(texture, width, height);
            }

            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
                previewWidth = width;
                previewHeight = height;
                updatePreviewSurface();
            }

            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
                Surface previous = previewSurface;
                previewSurface = null;
                updatePreviewSurface();
                if (previous != null) previous.release();
                return true;
            }

            @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) {}
        });
        preview.setAlpha(0);
        preview.setContentDescription("Warframe 预览，轻触放大");
        preview.setOnClickListener(view -> setExpanded(true));
        preview.setOnTouchListener((view, event) -> expanded && forwardTouch(event));
        smallPreview.addView(preview, new FrameLayout.LayoutParams(-1, -1));

        state = Screen.text(body, "");
        showStatus("正在检查 Shizuku…");
        buildDashboard(body);
        var displayMode = getWindowManager().getDefaultDisplay().getMode();
        dashboard = new ComposeDashboard(this, dark, displayMode.getPhysicalWidth(), displayMode.getPhysicalHeight(),
                VirtualGameSession.WIDTH, VirtualGameSession.HEIGHT);
        pages.addView(dashboard.getContent(), new FrameLayout.LayoutParams(-1, -1));
        shell.addView(dashboard.getNavigation(), new LinearLayout.LayoutParams(-1, -2));

        fullPreview = new FrameLayout(this);
        fullPreview.setBackgroundColor(Color.BLACK);
        fullPreview.setVisibility(View.GONE);
        root.addView(fullPreview, new FrameLayout.LayoutParams(-1, -1));
        ImageButton closePreview = new ImageButton(this);
        closePreview.setImageResource(R.drawable.ic_close_preview);
        closePreview.setContentDescription("退出放大预览");
        closePreview.setScaleType(ImageView.ScaleType.CENTER);
        TypedValue ripple = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true);
        closePreview.setBackgroundResource(ripple.resourceId);
        closePreview.setOnClickListener(view -> setExpanded(false));
        FrameLayout.LayoutParams controls = new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP | Gravity.END);
        controls.topMargin = dp(8);
        controls.setMarginEnd(dp(8));
        fullPreview.addView(closePreview, controls);
        pickingHint = new TextView(this);
        pickingHint.setText("点画面选取坐标");
        pickingHint.setTextColor(Color.WHITE);
        pickingHint.setPadding(dp(12), dp(8), dp(12), dp(8));
        pickingHint.setBackground(card(0xdd191e31, 10));
        pickingHint.setVisibility(View.GONE);
        FrameLayout.LayoutParams hint = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        hint.topMargin = dp(8);
        fullPreview.addView(pickingHint, hint);
        fullPreview.setOnApplyWindowInsetsListener((view, insets) -> {
            var cutout = insets.getInsets(WindowInsets.Type.displayCutout());
            closePreview.setTranslationX(-cutout.right);
            closePreview.setTranslationY(cutout.top);
            return insets;
        });
        setContentView(root);
        showPage(page);
        body.requestFocus();
        updateControls();
    }

    void authorizeShizuku() { gameConnection.connect(true); }

    void authorizeNotifications() {
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATIONS);
    }

    void openAppSettings() {
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", getPackageName(), null)));
    }

    void openLink(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (android.content.ActivityNotFoundException error) {
            Toast.makeText(this, "没有可打开链接的应用", Toast.LENGTH_SHORT).show();
        }
    }

    void setDarkTheme(boolean desired) {
        if (dark == desired) return;
        Screen.setDark(this, desired);
        changingTheme = true;
        recreate();
    }

    void showPage(int selected) {
        page = selected;
        boolean showTasks = !expanded && page == TASK_PAGE;
        if (!showTasks) taskBar.dismiss();
        taskPage.setVisibility(showTasks ? View.VISIBLE : View.GONE);
        dashboard.select(page, expanded);
        if (visible && previewSurface != null) updatePreviewSurface();
        updateTakeoverControls();
    }

    private void buildDashboard(LinearLayout body) {
        LinearLayout tabBar = row(body);
        tabBar.setBackground(card(pale, 12));
        tabBar.setPadding(dp(4), dp(4), dp(4), dp(4));
        String[] titles = {"一键挂机", "宏配置", "手动接管", "日志"};
        for (int i = 0; i < titles.length; i++) {
            int tab = i;
            tabs[i] = rowButton(tabBar, titles[i], () -> showTab(tab));
            tabs[i].setMinHeight(dp(42));
            tabs[i].setPadding(dp(4), 0, dp(4), 0);
        }
        tabContent = column(body);
        tabContent.setPadding(0, dp(10), 0, dp(8));
        for (int i = 0; i < panels.length; i++) panels[i] = column(tabContent);

        LinearLayout taskSplit = row(panels[TASK_TAB]);
        taskSplit.setMinimumHeight(dp(156));
        LinearLayout taskList = new LinearLayout(this);
        taskList.setOrientation(LinearLayout.VERTICAL);
        taskSplit.addView(taskList, new LinearLayout.LayoutParams(0, -1, 5));
        LinearLayout settings = new LinearLayout(this);
        settings.setOrientation(LinearLayout.VERTICAL);
        settings.setPadding(dp(12), dp(8), dp(12), dp(8));
        settings.setBackground(card(surface, 12));
        LinearLayout.LayoutParams settingsSize = new LinearLayout.LayoutParams(0, -1, 7);
        settingsSize.setMarginStart(dp(8));
        taskSplit.addView(settings, settingsSize);
        LinearLayout relicRow = row(taskList);
        LinearLayout macroRow = row(taskList);
        LinearLayout pauseRow = row(taskList);
        LinearLayout oxygenRow = row(taskList);
        relicTask = taskCheck(relicRow, "识别核桃", "relic_task_enabled", true, RELIC_SETTINGS);
        macroTask = taskCheck(macroRow, "技能宏", "macro_task_enabled", false, MACRO_SETTINGS);
        pauseTask = taskCheck(pauseRow, "定时暂停", "pause_task_enabled", false, PAUSE_SETTINGS);
        oxygenTask = taskCheck(oxygenRow, "低氧保险", "oxygen_task_enabled", false, OXYGEN_SETTINGS);
        relicLabel = taskLabel(relicRow, "识别核桃", () -> selectTask(RELIC_SETTINGS));
        macroLabel = taskLabel(macroRow, "技能宏", () -> selectTask(MACRO_SETTINGS));
        pauseLabel = taskLabel(pauseRow, "定时暂停", () -> selectTask(PAUSE_SETTINGS));
        oxygenLabel = taskLabel(oxygenRow, "低氧保险", () -> selectTask(OXYGEN_SETTINGS));
        relicSettings = column(settings);
        TextView relicLimitLabel = Screen.text(relicSettings, "开核桃数");
        relicLimit = new EditText(this);
        relicLimit.setId(View.generateViewId());
        relicLimitLabel.setLabelFor(relicLimit.getId());
        relicLimit.setSingleLine();
        relicLimit.setInputType(InputType.TYPE_CLASS_NUMBER);
        relicLimit.setText(String.valueOf(getPreferences(MODE_PRIVATE).getInt("relic_limit", 0)));
        relicSettings.addView(relicLimit, new LinearLayout.LayoutParams(-1, -2));
        Screen.text(relicSettings, "0 表示不限");
        macroSettings = column(settings);
        Screen.text(macroSettings, "使用的宏");
        macroPicker = new Spinner(this, Spinner.MODE_DROPDOWN);
        macroPicker.setContentDescription("使用的宏");
        macroSettings.addView(macroPicker, new LinearLayout.LayoutParams(-1, dp(42)));
        Screen.button(macroSettings, "编辑宏", () -> showTab(MACRO_TAB));
        pauseSettings = column(settings);
        TextView pauseDurationLabel = Screen.text(pauseSettings, "游戏内生存时长");
        pauseDuration = new EditText(this);
        pauseDuration.setId(View.generateViewId());
        pauseDurationLabel.setLabelFor(pauseDuration.getId());
        pauseDuration.setSingleLine();
        pauseDuration.setInputType(InputType.TYPE_CLASS_NUMBER);
        pauseDuration.setText(String.valueOf(getPreferences(MODE_PRIVATE).getInt("pause_duration", 30)));
        pauseSettings.addView(pauseDuration, new LinearLayout.LayoutParams(-1, -2));
        pauseUnit = new Spinner(this, Spinner.MODE_DROPDOWN);
        pauseUnit.setContentDescription("时长单位");
        ArrayAdapter<String> pauseUnits = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item,
                new String[]{"分钟", "小时"});
        pauseUnits.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        pauseUnit.setAdapter(pauseUnits);
        pauseUnit.setSelection(getPreferences(MODE_PRIVATE).getBoolean("pause_hours", false) ? 1 : 0);
        pauseSettings.addView(pauseUnit, new LinearLayout.LayoutParams(-1, dp(42)));
        oxygenSettings = column(settings);
        TextView oxygenLabelText = Screen.text(oxygenSettings, "氧气低于（%）");
        oxygenThreshold = new EditText(this);
        oxygenThreshold.setId(View.generateViewId());
        oxygenLabelText.setLabelFor(oxygenThreshold.getId());
        oxygenThreshold.setSingleLine();
        oxygenThreshold.setInputType(InputType.TYPE_CLASS_NUMBER);
        oxygenThreshold.setText(String.valueOf(getPreferences(MODE_PRIVATE).getInt("oxygen_threshold", 30)));
        oxygenSettings.addView(oxygenThreshold, new LinearLayout.LayoutParams(-1, -2));
        Screen.text(oxygenSettings, "连续两次读数低于该值时暂停");
        selectTask(RELIC_SETTINGS);

        macroEditor = new MacroEditor(panels[MACRO_TAB], this::pickPoint, () -> macroFilePicker.launch("*/*"),
                this::refreshMacroPicker, this::macroDeleted);
        refreshMacroPicker(getPreferences(MODE_PRIVATE).getInt("selected_macro", 0));
        macroPicker.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position == macroPicker.getSelectedItemPosition() && position < macroEditor.macros().size()) {
                    getPreferences(MODE_PRIVATE).edit().putInt("selected_macro", position).apply();
                }
            }

            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        LinearLayout takeoverPanel = panels[TAKEOVER_TAB];
        takeoverButton = Screen.button(takeoverPanel, "开始接管", this::toggleTakeover);
        takeoverButton.setTextColor(onAccent);
        takeoverButton.setBackgroundTintList(android.content.res.ColorStateList.valueOf(accent));
        gamepad = new VirtualGamepadView(this, new VirtualGamepadView.Listener() {
            @Override public void key(int code, boolean pressed) {
                call(service -> service.manualGamepadKey(code, pressed));
            }

            @Override public void stick(boolean right, float x, float y) {
                call(service -> service.manualGamepadStick(right, x, y));
            }

            @Override public void release() { call(ISurvivalSession::releaseManualGamepad); }
        });
        LinearLayout.LayoutParams padSize = new LinearLayout.LayoutParams(-1, -2);
        padSize.topMargin = dp(8);
        takeoverPanel.addView(gamepad, padSize);

        LinearLayout logPanel = panels[LOG_TAB];
        logPanel.setLayoutParams(new LinearLayout.LayoutParams(-1, -1));
        logPanel.setPadding(dp(12), dp(8), dp(12), dp(12));
        logPanel.setBackground(card(surface, 12));
        LinearLayout logHeader = row(logPanel);
        logHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView logTitle = Screen.text(logHeader, "本次日志");
        logTitle.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        Screen.button(logHeader, "历史日志", this::showArchivedLogs);
        ScrollView logScroll = new ScrollView(this);
        logScroll.setFillViewport(true);
        logPanel.addView(logScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout logContent = new LinearLayout(this);
        logContent.setOrientation(LinearLayout.VERTICAL);
        logScroll.addView(logContent, new ScrollView.LayoutParams(-1, -2));
        taskLog = Screen.text(logContent, "暂无任务日志");
        taskLog.setTextIsSelectable(true);

        showTab(activeTab);
    }

    private CheckBox taskCheck(LinearLayout row, String title, String preference, boolean fallback, int settings) {
        CheckBox box = new CheckBox(this);
        box.setContentDescription("启用" + title);
        box.setChecked(getPreferences(MODE_PRIVATE).getBoolean(preference, fallback));
        row.addView(box, new LinearLayout.LayoutParams(dp(38), dp(48)));
        box.setOnCheckedChangeListener((button, checked) -> {
            getPreferences(MODE_PRIVATE).edit().putBoolean(preference, checked).apply();
            selectTask(settings);
            if (settings == OXYGEN_SETTINGS) showStatus(statusMessage);
            updateControls();
        });
        return box;
    }

    private TextView taskLabel(LinearLayout row, String title, Runnable click) {
        TextView label = new TextView(this);
        label.setText(title);
        label.setTextColor(ink);
        label.setTextSize(14);
        label.setGravity(Gravity.CENTER_VERTICAL);
        label.setPadding(dp(4), 0, dp(4), 0);
        label.setOnClickListener(view -> click.run());
        row.addView(label, new LinearLayout.LayoutParams(0, dp(48), 1));
        return label;
    }

    private void selectTask(int settings) {
        relicSettings.setVisibility(settings == RELIC_SETTINGS ? View.VISIBLE : View.GONE);
        macroSettings.setVisibility(settings == MACRO_SETTINGS ? View.VISIBLE : View.GONE);
        oxygenSettings.setVisibility(settings == OXYGEN_SETTINGS ? View.VISIBLE : View.GONE);
        oxygenLabel.setBackground(settings == OXYGEN_SETTINGS ? card(pale, 8) : null);
        pauseSettings.setVisibility(settings == PAUSE_SETTINGS ? View.VISIBLE : View.GONE);
        relicLabel.setBackground(settings == RELIC_SETTINGS ? card(pale, 8) : null);
        macroLabel.setBackground(settings == MACRO_SETTINGS ? card(pale, 8) : null);
        pauseLabel.setBackground(settings == PAUSE_SETTINGS ? card(pale, 8) : null);
    }

    private void showTab(int tab) {
        activeTab = tab;
        tabContent.setLayoutParams(new LinearLayout.LayoutParams(-1, tab == LOG_TAB ? 0 : -2, 1));
        for (int i = 0; i < panels.length; i++) {
            panels[i].setVisibility(i == tab ? View.VISIBLE : View.GONE);
            tabs[i].setBackground(card(i == tab ? accent : pale, 9));
            tabs[i].setTextColor(i == tab ? onAccent : ink);
            tabs[i].setSelected(i == tab);
        }
        if (tab != TASK_TAB) taskBar.dismiss();
        taskBar.getView().setVisibility(tab == TASK_TAB ? View.VISIBLE : View.GONE);
        updateTakeoverControls();
        if (tab == LOG_TAB) {
            compact.scrollTo(0, 0);
            refreshTaskLog(null);
            poll();
        }
    }

    void launchGame() {
        boolean nativePad = getSharedPreferences("performance", MODE_PRIVATE).getBoolean("native_pad", false);
        call(active -> active.launch(nativePad));
    }

    void lockGameScreen() { call(ISurvivalSession::lockScreen); }

    void closeQuickGame() { closeGame(session, null); }

    private void closeGame(ISurvivalSession active, String confirmation) {
        if (active == null || session != active || closeBusy) return;
        closeBusy = true;
        updateControls();
        statusWorker.execute(() -> {
            try {
                boolean closed = active.closeGame(confirmation);
                boolean needsConfirmation = !closed && confirmation == null && active.phase() == VirtualGameSession.RUNNING;
                String failure = !closed && !needsConfirmation ? active.status() : null;
                ui.post(() -> {
                    if (session != active || isDestroyed()) return;
                    closeBusy = false;
                    if (closed) {
                        phase = VirtualGameSession.CLOSED;
                        showStatus("游戏已关闭");
                    } else if (needsConfirmation && visible) {
                        showCloseConfirmation(active);
                    } else if (failure != null) {
                        showStatus(failure.startsWith("操作失败") ? failure : "关闭游戏失败");
                    }
                    updateControls();
                });
            } catch (RemoteException error) {
                ui.post(() -> {
                    if (session == active) gameConnection.disconnected("Shizuku 用户服务已断开");
                });
            } catch (RuntimeException error) {
                ui.post(() -> {
                    if (session != active || isDestroyed()) return;
                    closeBusy = false;
                    showStatus("关闭游戏失败 · " + error.getMessage());
                    updateControls();
                });
            }
        });
    }

    private void showCloseConfirmation(ISurvivalSession active) {
        String word = VirtualGameSession.CLOSE_CONFIRMATION;
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(24), 0, dp(24), 0);
        EditText input = new EditText(this);
        input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setHint("输入「" + word + "」");
        form.addView(input, new LinearLayout.LayoutParams(-1, -2));
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("关闭游戏")
                .setMessage("当前任务正在运行，关闭游戏会结束这局。请输入「" + word + "」后点确认。")
                .setView(form)
                .setNegativeButton("取消", null)
                .setPositiveButton("确认", (ignored, which) -> {
                    if (word.contentEquals(input.getText())) closeGame(active, input.getText().toString());
                }).create();
        dialog.setOnShowListener(ignored -> {
            Button confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            confirm.setEnabled(word.contentEquals(input.getText()));
            input.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                    confirm.setEnabled(word.contentEquals(text));
                }
                @Override public void afterTextChanged(Editable text) {}
            });
        });
        dialog.show();
    }

    private void toggleTakeover() {
        ISurvivalSession active = session;
        if (active == null || takeoverSwitching) return;
        boolean enable = !takeoverActive;
        takeoverSwitching = true;
        updateTakeoverControls();
        statusWorker.execute(() -> {
            try {
                boolean accepted = active.setManualTakeover(enable);
                boolean current = active.manualTakeover();
                String status = active.status();
                ui.post(() -> {
                    if (session != active) return;
                    takeoverActive = current;
                    takeoverSwitching = false;
                    showStatus(status);
                    updateControls();
                    if (!accepted) Toast.makeText(this, enable ? "暂时无法接管游戏" : "释放手柄输入失败，请重试",
                            Toast.LENGTH_SHORT).show();
                });
            } catch (RemoteException error) {
                ui.post(() -> {
                    if (session == active) gameConnection.disconnected("Shizuku 用户服务已断开");
                });
            } catch (RuntimeException error) {
                ui.post(() -> {
                    if (session != active) return;
                    takeoverSwitching = false;
                    showStatus("手动接管切换失败 · " + error.getMessage());
                    updateControls();
                });
            }
        });
    }

    private void refreshMacroPicker(int index) {
        int requested = index >= 0 ? index : macroPicker.getSelectedItemPosition();
        List<String> names = new ArrayList<>();
        for (SkillMacro macro : macroEditor.macros()) names.add(macro.name());
        MacroEditor.setItems(macroPicker, names.isEmpty() ? List.of("暂无已保存的宏") : names);
        int selected = Math.max(0, Math.min(requested, names.size() - 1));
        macroPicker.setSelection(selected);
        getPreferences(MODE_PRIVATE).edit().putInt("selected_macro", selected).apply();
        if (dashboard != null) updateControls();
    }

    private void macroDeleted(int removed) {
        int selected = macroPicker.getSelectedItemPosition();
        refreshMacroPicker(Math.max(0, selected > removed ? selected - 1 : selected));
    }

    private GradientDrawable card(int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        return background;
    }

    void startSurvival() {
        if (phase == VirtualGameSession.RUNNING) {
            call(ISurvivalSession::stopSurvival);
            return;
        }
        boolean relicEnabled = relicTask.isChecked();
        String text = relicLimit.getText().toString().trim();
        int limit;
        try {
            limit = !relicEnabled || text.isEmpty() ? 0 : Integer.parseInt(text);
            if (limit < 0) throw new NumberFormatException();
        } catch (NumberFormatException error) {
            selectTask(RELIC_SETTINGS);
            relicLimit.setError("请输入有效的非负整数");
            return;
        }
        if (relicEnabled) {
            getPreferences(MODE_PRIVATE).edit().putInt("relic_limit", limit).apply();
            relicLimit.setText(String.valueOf(limit));
        }
        long pauseAtSeconds = 0;
        if (pauseTask.isChecked()) {
            boolean hours = pauseUnit.getSelectedItemPosition() == 1;
            try {
                int duration = Integer.parseInt(pauseDuration.getText().toString().trim());
                pauseAtSeconds = duration * (hours ? 3600L : 60L);
                if (duration <= 0 || pauseAtSeconds > TimedPause.MAX_SECONDS) throw new NumberFormatException();
                getPreferences(MODE_PRIVATE).edit().putInt("pause_duration", duration)
                        .putBoolean("pause_hours", hours).apply();
            } catch (NumberFormatException error) {
                selectTask(PAUSE_SETTINGS);
                pauseDuration.setError("请输入有效的正整数");
                return;
            }
        }
        int pauseBelowOxygen = 0;
        if (oxygenTask.isChecked()) {
            try {
                pauseBelowOxygen = Integer.parseInt(oxygenThreshold.getText().toString().trim());
                if (pauseBelowOxygen < 1 || pauseBelowOxygen > 100) throw new NumberFormatException();
                getPreferences(MODE_PRIVATE).edit().putInt("oxygen_threshold", pauseBelowOxygen).apply();
            } catch (NumberFormatException error) {
                selectTask(OXYGEN_SETTINGS);
                oxygenThreshold.setError("请输入 1 到 100 之间的整数");
                return;
            }
        }
        String macroJson = "";
        if (macroTask.isChecked()) {
            int selected = macroPicker.getSelectedItemPosition();
            if (selected < 0 || selected >= macroEditor.macros().size()) {
                Toast.makeText(this, "请先保存一个技能宏", Toast.LENGTH_SHORT).show();
                showTab(MACRO_TAB);
                return;
            }
            try {
                macroJson = macroEditor.macros().get(selected).toJson().toString();
            } catch (org.json.JSONException error) {
                showStatus("读取宏失败 · " + error.getMessage());
                return;
            }
            getPreferences(MODE_PRIVATE).edit().putInt("selected_macro", selected).apply();
        }
        relicLimit.clearFocus();
        pauseDuration.clearFocus();
        oxygenThreshold.clearFocus();
        WindowInsetsController bars = getWindow().getInsetsController();
        if (bars != null) bars.hide(WindowInsets.Type.ime());
        BackgroundTaskService.start(this, relicEnabled, limit, macroJson, pauseAtSeconds, pauseBelowOxygen);
    }

    private void setExpanded(boolean show) {
        if (expanded == show || (show && !hasGameFrame)) return;
        Consumer<Point> cancelledPick = show ? null : pointReceiver;
        if (!show) pointReceiver = null;
        endGesture();
        expanded = show;
        if (show) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, closeExpandedPreview);
            smallPreview.removeView(preview);
            preview.setContentDescription("可操作的 Warframe 画面");
            fullPreview.addView(preview, 0, new FrameLayout.LayoutParams(-1, -1));
        } else {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(closeExpandedPreview);
            fullPreview.removeView(preview);
            preview.setContentDescription("Warframe 预览，轻触放大");
            smallPreview.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        }
        showPage(page);
        fullPreview.setVisibility(show ? View.VISIBLE : View.GONE);
        applySystemBars();
        setRequestedOrientation(show ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        pickingHint.setVisibility(show && pointReceiver != null ? View.VISIBLE : View.GONE);
        if (cancelledPick != null) cancelledPick.accept(null);
    }

    private boolean pickPoint(Consumer<Point> result) {
        if (!hasGameFrame) {
            Toast.makeText(this, "请先启动游戏，或直接填写坐标", Toast.LENGTH_SHORT).show();
            return false;
        }
        pointReceiver = result;
        setExpanded(true);
        return true;
    }

    private void applySystemBars() {
        WindowInsetsController bars = getWindow().getInsetsController();
        if (bars == null) return;
        int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        bars.setSystemBarsAppearance(expanded || dark ? 0 : light, light);
        if (expanded) {
            bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            bars.hide(WindowInsets.Type.systemBars());
        } else {
            bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_DEFAULT);
            bars.show(WindowInsets.Type.systemBars());
        }
    }

    private void updatePreviewSurface() {
        Surface target = visible && (expanded || page == TASK_PAGE) ? previewSurface : null;
        call(service -> service.setPreviewSurface(target, previewWidth, previewHeight));
    }

    private boolean forwardTouch(MotionEvent event) {
        int action = event.getActionMasked();
        if (pointReceiver != null) {
            if (action == MotionEvent.ACTION_UP) {
                Rect bounds = GpuPreview.fit(preview.getWidth(), preview.getHeight(),
                        VirtualGameSession.WIDTH, VirtualGameSession.HEIGHT);
                if (bounds.contains((int) event.getX(), (int) event.getY())) {
                    Point point = new Point((int) ((event.getX() - bounds.left)
                            * VirtualGameSession.WIDTH / bounds.width()), (int) ((event.getY() - bounds.top)
                            * VirtualGameSession.HEIGHT / bounds.height()));
                    Consumer<Point> result = pointReceiver;
                    pointReceiver = null;
                    setExpanded(false);
                    result.accept(point);
                }
            }
            return true;
        }
        if (action == MotionEvent.ACTION_CANCEL) {
            endGesture();
            return true;
        }
        if ((phase != VirtualGameSession.READY && phase != VirtualGameSession.RUNNING)
                || session == null || !hasGameFrame) return true;
        if (action != MotionEvent.ACTION_DOWN && !touching) return true;
        Rect bounds = GpuPreview.fit(preview.getWidth(), preview.getHeight(),
                VirtualGameSession.WIDTH, VirtualGameSession.HEIGHT);
        if (bounds.isEmpty()) return true;
        if (action == MotionEvent.ACTION_DOWN && !bounds.contains((int) event.getX(), (int) event.getY())) {
            return true;
        }
        int count = event.getPointerCount();
        int[] ids = new int[count];
        float[] xs = new float[count], ys = new float[count];
        for (int i = 0; i < count; i++) {
            ids[i] = event.getPointerId(i);
            xs[i] = Math.max(0, Math.min(VirtualGameSession.WIDTH - 1,
                    (event.getX(i) - bounds.left) * VirtualGameSession.WIDTH / bounds.width()));
            ys[i] = Math.max(0, Math.min(VirtualGameSession.HEIGHT - 1,
                    (event.getY(i) - bounds.top) * VirtualGameSession.HEIGHT / bounds.height()));
        }
        touching = action != MotionEvent.ACTION_UP;
        call(service -> service.touch(event.getAction(), ids, xs, ys));
        return true;
    }

    private void endGesture() {
        if (!touching) return;
        touching = false;
        call(service -> service.touch(MotionEvent.ACTION_CANCEL, null, null, null));
    }

    void saveScreenshot() {
        ISurvivalSession active = session;
        if (active == null || saving) return;
        saving = true;
        updateControls();
        screenshotWorker.execute(() -> {
            Uri uri = null;
            String message;
            var resolver = getContentResolver();
            try {
                ContentValues values = new ContentValues();
                String time = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(new Date());
                values.put(MediaStore.Images.Media.DISPLAY_NAME, "Warframe-" + time + ".png");
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/WarframeSurvival");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
                uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) throw new IOException("无法创建截图文件");
                try (ParcelFileDescriptor output = resolver.openFileDescriptor(uri, "w")) {
                    if (output == null || !active.saveScreenshot(output)) throw new IOException("还没有可保存的画面");
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Images.Media.IS_PENDING, 0);
                resolver.update(uri, done, null, null);
                message = "已保存 1280 × 720 截图 · " + time;
            } catch (Exception error) {
                if (uri != null) resolver.delete(uri, null, null);
                message = "截图失败 · " + error.getMessage();
            }
            String result = message;
            ui.post(() -> {
                if (isDestroyed()) return;
                saving = false;
                updateControls();
                Toast.makeText(this, result, Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void poll() {
        ISurvivalSession active = session;
        if (!visible || active == null || polling) return;
        ui.removeCallbacks(nextPoll);
        polling = true;
        boolean readLog = page == TASK_PAGE && !expanded && activeTab == LOG_TAB;
        statusWorker.execute(() -> {
            try {
                Bundle snapshot = active.snapshot();
                int currentPhase = snapshot.getInt("phase");
                boolean takingOver = snapshot.getBoolean("takeover");
                String message = snapshot.getString("status", "");
                long survivalSeconds = snapshot.getLong("seconds", -1);
                int oxygenPercent = snapshot.getInt("oxygen", -1);
                boolean frameAvailable = currentPhase != VirtualGameSession.CLOSED && snapshot.getBoolean("frame");
                String log = readLog && taskHistory.read().isEmpty() ? active.taskLog() : null;
                ui.post(() -> {
                    if (session != active || !visible) return;
                    phase = currentPhase;
                    takeoverActive = takingOver;
                    desktopDirect = snapshot.getBoolean("direct");
                    if (desktopDirect && expanded) setExpanded(false);
                    lastSurvivalSeconds = survivalSeconds;
                    lastOxygenPercent = oxygenPercent;
                    if (showStatus(message) && expanded && message.startsWith("操作失败")) {
                        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
                    }
                    if (hasGameFrame != frameAvailable) {
                        hasGameFrame = frameAvailable;
                        preview.setAlpha(frameAvailable ? 1 : 0);
                    }
                    if (readLog) refreshTaskLog(log);
                    updateControls();
                });
            } catch (RemoteException error) {
                ui.post(() -> {
                    if (session == active) gameConnection.disconnected("Shizuku 用户服务已断开");
                });
            } catch (RuntimeException error) {
                ui.post(() -> {
                    if (session == active) showStatus("虚拟屏预览失败 · " + error.getMessage());
                });
            } finally {
                ui.post(() -> {
                    polling = false;
                    if (visible && session != null) ui.postDelayed(nextPoll, page == TASK_PAGE ? 250 : 1000);
                });
            }
        });
    }

    private boolean showStatus(String message) {
        boolean changed = !message.equals(statusMessage);
        statusMessage = message;
        String text = "状态：" + message;
        if (lastSurvivalSeconds >= 0) {
            text += String.format(Locale.ROOT, " · 生存计时 %02d:%02d",
                    lastSurvivalSeconds / 60, lastSurvivalSeconds % 60);
        }
        if (lastOxygenPercent >= 0 && oxygenTask != null && oxygenTask.isChecked()) {
            text += " · 氧气 " + lastOxygenPercent + "%";
        }
        if (!text.contentEquals(state.getText())) state.setText(text);
        return changed;
    }

    void readFeedback() {
        updateFeedback(0, null);
        updateFeedback(1, null);
    }

    void toggleFeedback(int type) {
        Boolean current = feedbackMuted[type];
        updateFeedback(type, current == null ? null : !current);
    }

    private void updateFeedback(int type, Boolean muted) {
        ISurvivalSession active = session;
        if (active == null || feedbackBusy[type]) return;
        feedbackBusy[type] = true;
        updateControls();
        statusWorker.execute(() -> {
            try {
                boolean result = type == 0
                        ? (muted == null ? active.isGameVibrationMuted() : active.setGameVibrationMuted(muted))
                        : (muted == null ? active.isGameAudioMuted() : active.setGameAudioMuted(muted));
                ui.post(() -> {
                    if (session != active) return;
                    feedbackBusy[type] = false;
                    feedbackMuted[type] = result;
                    updateControls();
                });
            } catch (RemoteException | RuntimeException error) {
                ui.post(() -> {
                    if (session != active) return;
                    feedbackBusy[type] = false;
                    feedbackMuted[type] = null;
                    updateControls();
                    Toast.makeText(this, error.getMessage(), Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    void requestBatteryExemption() {
        Intent request = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.fromParts("package", getPackageName(), null));
        try {
            startActivity(request);
        } catch (android.content.ActivityNotFoundException | SecurityException error) {
            Toast.makeText(this, "请在手机系统的电池优化设置中允许本应用", Toast.LENGTH_LONG).show();
        }
    }

    private void updateBackgroundOptions() {
        boolean exempt = getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName());
        dashboard.updatePermissions(exempt,
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED);
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == REQUEST_NOTIFICATIONS) updateBackgroundOptions();
    }

    private void refreshTaskLog(String remoteLog) {
        String content = taskHistory.read();
        if (content.isEmpty()) content = remoteLog == null || remoteLog.isEmpty() ? "暂无任务日志" : remoteLog;
        if (!content.contentEquals(taskLog.getText())) taskLog.setText(content);
    }

    void showArchivedLogs() {
        File[] files = taskHistory.archives();
        AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle("历史日志");
        if (files.length == 0) {
            dialog.setMessage("暂无历史日志").setPositiveButton("关闭", null).show();
            return;
        }
        String[] names = new String[files.length];
        for (int i = 0; i < files.length; i++) names[i] = files[i].getName();
        dialog.setItems(names, (ignored, index) -> openArchivedLog(files[index]))
                .setNeutralButton("清理历史日志", (ignored, which) -> confirmClearArchivedLogs(files))
                .setNegativeButton("关闭", null).show();
    }

    private void confirmClearArchivedLogs(File[] files) {
        new AlertDialog.Builder(this).setTitle("清理历史日志")
                .setMessage("删除这 " + files.length + " 份已归档日志？删除后无法恢复。")
                .setNegativeButton("取消", (dialog, which) -> showArchivedLogs())
                .setOnCancelListener(dialog -> showArchivedLogs())
                .setPositiveButton("删除", (dialog, which) -> {
                    int failed = taskHistory.clearArchives(files);
                    String result = failed == 0 ? "历史日志已清理" : failed + " 份历史日志未能删除";
                    Toast.makeText(this, result, Toast.LENGTH_SHORT).show();
                    showArchivedLogs();
                }).show();
    }

    private void openArchivedLog(File file) {
        try {
            ScrollView scroll = new ScrollView(this);
            LinearLayout body = new LinearLayout(this);
            body.setOrientation(LinearLayout.VERTICAL);
            body.setPadding(dp(20), 0, dp(20), 0);
            scroll.addView(body);
            Screen.text(body, taskHistory.readArchive(file)).setTextIsSelectable(true);
            new AlertDialog.Builder(this).setTitle(file.getName()).setView(scroll)
                    .setPositiveButton("关闭", null).show();
        } catch (IOException error) {
            Toast.makeText(this, "读取历史日志失败", Toast.LENGTH_SHORT).show();
        }
    }

    private void connectionChanged(ISurvivalSession active, String message) {
        if (session != active) {
            takeoverActive = false;
            takeoverSwitching = false;
            closeBusy = false;
            session = active;
            touching = hasGameFrame = desktopDirect = false;
            phase = VirtualGameSession.CLOSED;
            lastSurvivalSeconds = SurvivalClock.UNREADABLE;
            lastOxygenPercent = SurvivalAlerts.UNREADABLE;
            preview.setAlpha(0);
            for (int i = 0; i < feedbackBusy.length; i++) {
                feedbackBusy[i] = false;
                feedbackMuted[i] = null;
            }
            if (active != null) {
                updatePreviewSurface();
                if (taskBar.isOpen()) readFeedback();
                poll();
            }
        }
        if (message != null) showStatus(message);
        if (activeTab == LOG_TAB) refreshTaskLog(null);
        updateControls();
    }

    private void updateControls() {
        boolean connected = session != null;
        boolean hasFrame = connected && hasGameFrame;
        boolean running = phase == VirtualGameSession.RUNNING;
        boolean connectedOrConnecting = gameConnection.bound();
        dashboard.updateService(connected, connectedOrConnecting);
        boolean canStart = connected && (running || phase == VirtualGameSession.READY && !desktopDirect && !takeoverActive
                && !takeoverSwitching && !gameConnection.hasBackgroundTask()
                && (relicTask.isChecked() || macroTask.isChecked() || pauseTask.isChecked() || oxygenTask.isChecked()));
        taskBar.update(running, canStart, connected, connectedOrConnecting,
                phase != VirtualGameSession.CLOSED,
                connected && phase == VirtualGameSession.CLOSED,
                connected && phase != VirtualGameSession.CLOSED && !closeBusy,
                hasFrame && !saving, feedbackLabel(0, "震动"), feedbackBusy[0],
                feedbackLabel(1, "声音"), feedbackBusy[1]);
        relicTask.setEnabled(!running);
        macroTask.setEnabled(!running);
        relicLimit.setEnabled(!running);
        pauseTask.setEnabled(!running);
        oxygenTask.setEnabled(!running);
        oxygenThreshold.setEnabled(!running);
        pauseDuration.setEnabled(!running);
        pauseUnit.setEnabled(!running);
        macroPicker.setEnabled(!running && !macroEditor.macros().isEmpty());
        updateTakeoverControls();
    }

    private void updateTakeoverControls() {
        boolean ready = session != null && (phase == VirtualGameSession.READY || phase == VirtualGameSession.RUNNING);
        takeoverButton.setEnabled(ready && !desktopDirect && !takeoverSwitching);
        takeoverButton.setAlpha(takeoverButton.isEnabled() ? 1 : 0.55f);
        String label = takeoverSwitching ? "正在切换…" : takeoverActive ? "停止接管" : "开始接管";
        if (!label.contentEquals(takeoverButton.getText())) takeoverButton.setText(label);
        gamepad.setInteractive(ready && takeoverActive && !takeoverSwitching && visible && !expanded
                && page == TASK_PAGE && activeTab == TAKEOVER_TAB);
    }

    private String feedbackLabel(int type, String name) {
        return feedbackBusy[type] ? "正在更新" + name
                : feedbackMuted[type] == null ? "读取" + name
                : (feedbackMuted[type] ? "恢复" : "关闭") + name;
    }

    private void call(SessionAction action) {
        if (session == null) return;
        try {
            action.run(session);
        } catch (RemoteException error) {
            gameConnection.disconnected("Shizuku 用户服务已断开");
        }
    }

    private int dp(int value) { return Screen.dp(this, value); }

    private LinearLayout row(LinearLayout body) {
        LinearLayout row = new LinearLayout(this);
        body.addView(row);
        return row;
    }

    private LinearLayout column(LinearLayout parent) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        parent.addView(column, new LinearLayout.LayoutParams(-1, -2));
        return column;
    }

    private Button rowButton(LinearLayout row, String label, Runnable action) {
        Button button = Screen.button(row, label, action);
        button.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        return button;
    }

    @FunctionalInterface
    private interface SessionAction {
        void run(ISurvivalSession service) throws RemoteException;
    }
}
