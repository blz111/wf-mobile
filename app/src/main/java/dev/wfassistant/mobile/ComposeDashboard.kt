package dev.wfassistant.mobile

import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal class DashboardPalette(private val dark: Boolean) {
    val background = if (dark) 0xff15161b.toInt() else 0xfff2f3f9.toInt()
    val surface = if (dark) 0xff1e2028.toInt() else 0xfffcfcff.toInt()
    val ink = if (dark) 0xffeeeff6.toInt() else 0xff222532.toInt()
    val muted = if (dark) 0xffadafbe.toInt() else 0xff585e72.toInt()
    val accent = if (dark) 0xffaabaff.toInt() else 0xff414fa1.toInt()
    val selected = if (dark) 0xff2b3453.toInt() else 0xffe4e8ff.toInt()
    val outline = if (dark) 0xff404452.toInt() else 0xffccd0df.toInt()
    val onAccent = if (dark) 0xff161f43.toInt() else 0xfffcfcff.toInt()

    fun colors(): ColorScheme {
        val defaults = if (dark) darkColorScheme() else lightColorScheme()
        return defaults.copy(
            primary = Color(accent), onPrimary = Color(onAccent),
            background = Color(background), onBackground = Color(ink),
            surface = Color(surface), onSurface = Color(ink), surfaceTint = Color(accent),
            surfaceVariant = Color(selected), onSurfaceVariant = Color(muted),
            secondaryContainer = Color(selected), onSecondaryContainer = Color(accent),
            outline = Color(outline), outlineVariant = Color(outline),
        )
    }
}

internal class ComposeDashboard(
    private val activity: MainActivity,
    private val dark: Boolean,
    physicalWidth: Int,
    physicalHeight: Int,
    virtualWidth: Int,
    virtualHeight: Int,
) {
    companion object {
        const val HOME_PAGE = 0
        const val TASK_PAGE = 1
        private const val SETTINGS_PAGE = 2
    }

    private val physical = "$physicalWidth × $physicalHeight"
    private val virtual = "$virtualWidth × $virtualHeight"
    private val scheme = DashboardPalette(dark).colors()
    private var page by mutableIntStateOf(HOME_PAGE)
    private var smtp by mutableStateOf(false)
    private var smtpEnabled by mutableStateOf(SmtpNotifications.enabled(activity))
    private var connected by mutableStateOf(false)
    private var connecting by mutableStateOf(false)
    private var batteryExempt by mutableStateOf(false)
    private var notificationsAllowed by mutableStateOf(false)

    val content: ComposeView = host(R.id.dashboard_content) {
        Surface(Modifier.fillMaxSize(), color = scheme.background) {
            when {
                smtp -> NotificationSettings(activity) {
                    smtpEnabled = SmtpNotifications.enabled(activity)
                    smtp = false
                    navigation.visibility = View.VISIBLE
                }
                page == HOME_PAGE -> Home()
                else -> Settings()
            }
        }
    }

    val navigation: ComposeView = host(R.id.dashboard_navigation) {
        Surface(color = scheme.surface) {
            Row(
                Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 12.dp).selectableGroup(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                NavigationItem(HOME_PAGE, "首页", R.drawable.ic_ui_home)
                NavigationItem(TASK_PAGE, "任务", R.drawable.ic_ui_tasks)
                NavigationItem(SETTINGS_PAGE, "设置", R.drawable.ic_ui_settings)
            }
        }
    }

    fun select(index: Int, expanded: Boolean) {
        page = index
        content.visibility = if (expanded || index == TASK_PAGE) View.GONE else View.VISIBLE
        navigation.visibility = if (expanded || smtp) View.GONE else View.VISIBLE
    }

    fun updateService(connected: Boolean, bound: Boolean) {
        this.connected = connected
        connecting = bound && !connected
    }

    fun updatePermissions(exempt: Boolean, allowed: Boolean) {
        batteryExempt = exempt
        notificationsAllowed = allowed
    }

    private fun host(viewId: Int, render: @Composable () -> Unit): ComposeView = ComposeView(activity).apply {
        id = viewId
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MaterialTheme(colorScheme = scheme, content = render) }
    }

    @Composable
    private fun RowScope.NavigationItem(index: Int, name: String, icon: Int) {
        val selected = index == page
        val color = if (selected) scheme.primary else scheme.onSurfaceVariant
        Column(
            Modifier.weight(1f).fillMaxHeight().selectable(selected, role = Role.Tab) { activity.showPage(index) },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                Modifier.size(46.dp, 26.dp).background(
                    if (selected) scheme.secondaryContainer else Color.Transparent, RoundedCornerShape(16.dp),
                ),
                contentAlignment = Alignment.Center,
            ) { Icon(painterResource(icon), null, Modifier.size(20.dp), tint = color) }
            Text(name, style = MaterialTheme.typography.labelSmall, color = color)
        }
    }

    @Composable
    private fun Home() {
        var permissionsExpanded by remember { mutableStateOf(false) }
        DashboardScreen(stringResource(R.string.app_name)) {
            DashboardCard {
                Column(Modifier.padding(vertical = 10.dp)) {
                    Info("屏幕分辨率", physical)
                    Info("游戏虚拟屏", virtual)
                    Info("程序版本", Screen.version(activity))
                    val status = when {
                        connected -> "Shizuku 已连接"
                        connecting -> "连接中"
                        else -> "未连接"
                    }
                    Info("服务状态", status, connected)
                }
            }
            SectionLabel("权限管理")
            DashboardCard {
                SettingItem("Shizuku 权限", when {
                    connected -> "已授权"
                    connecting -> "连接中"
                    else -> "连接并授权"
                }, enabled = !connected && !connecting, action = activity::authorizeShizuku)
                if (permissionsExpanded) {
                    SettingItem("后台运行通知", if (notificationsAllowed) "已授权" else "授权",
                        enabled = !notificationsAllowed, action = activity::authorizeNotifications)
                    SettingItem("电池优化豁免", if (batteryExempt) "已豁免" else "授权",
                        enabled = !batteryExempt, action = activity::requestBatteryExemption)
                    SettingItem("系统应用设置", external = true, action = activity::openAppSettings)
                }
                TextButton(
                    onClick = { permissionsExpanded = !permissionsExpanded },
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                ) { Text(if (permissionsExpanded) "收起其他权限" else "展开其他权限") }
            }
        }
    }

    @Composable
    private fun PerformanceOption(key: String, default: Boolean, title: String, detail: String) {
        val prefs = remember { activity.getSharedPreferences("performance", android.content.Context.MODE_PRIVATE) }
        var enabled by remember(key) { mutableStateOf(prefs.getBoolean(key, default)) }
        fun change(value: Boolean) {
            enabled = value
            prefs.edit().putBoolean(key, value).apply()
        }
        Row(Modifier.fillMaxWidth().clickable { change(!enabled) }.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(detail, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = enabled, onCheckedChange = ::change)
        }
    }

    @Composable
    private fun Settings() {
        DashboardScreen("设置") {
            SectionLabel("常规")
            DashboardCard {
                SettingItem("通知设置", if (smtpEnabled) "SMTP 已开启" else "SMTP 关闭",
                    R.drawable.ic_ui_mail) {
                    smtp = true
                    navigation.visibility = View.GONE
                }
                DashboardDivider()
                SettingItem("历史日志", icon = R.drawable.ic_ui_logs, action = activity::showArchivedLogs)
            }
            SectionLabel("外观")
            DashboardCard {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(R.drawable.ic_ui_theme), null, Modifier.size(19.dp),
                        tint = scheme.onSurfaceVariant)
                    Text("主题模式", Modifier.weight(1f).padding(start = 12.dp), style = MaterialTheme.typography.bodyLarge)
                    SingleChoiceSegmentedButtonRow {
                        listOf("亮色", "暗色").forEachIndexed { index, mode ->
                            SegmentedButton(
                                selected = dark == (index == 1),
                                onClick = { activity.setDarkTheme(index == 1) },
                                shape = SegmentedButtonDefaults.itemShape(index, 2),
                                icon = {},
                            ) { Text(mode) }
                        }
                    }
                }
            }
            SectionLabel("性能与实验")
            DashboardCard {
                PerformanceOption("compact", true, "局部采样", "下次任务生效。关闭后使用完整画面识别。")
                DashboardDivider()
                PerformanceOption("diagnostics", false, "性能日志", "下次任务记录收帧、识别耗时和宏调度延迟，每分钟汇总。")
                if (android.os.Build.VERSION.SDK_INT >= 37) {
                    DashboardDivider()
                    PerformanceOption("native_pad", false, "原生手柄（实验）", "重新启动游戏后生效。按键无响应时关闭，恢复 uinput。")
                }
            }
            SectionLabel("关于")
            DashboardCard {
                SettingItem(stringResource(R.string.app_name), "v" + Screen.version(activity))
                DashboardDivider()
                SettingItem("GitHub 项目", external = true) { activity.openLink("https://github.com/blz111/wf-mobile") }
                SettingItem("反馈问题", external = true) { activity.openLink("https://github.com/blz111/wf-mobile/issues") }
                SettingItem("项目参考", "MAA-Meow", external = true) {
                    activity.openLink("https://github.com/Aliothmoon/MAA-Meow")
                }
            }
        }
    }
}

@Composable
internal fun DashboardScreen(
    title: String,
    back: (() -> Unit)? = null,
    footer: @Composable () -> Unit = {},
    body: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().height(56.dp).padding(start = if (back == null) 16.dp else 4.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (back != null) {
                IconButton(onClick = back) { Icon(painterResource(R.drawable.ic_ui_back), "返回") }
            }
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 20.dp),
            content = body,
        )
        footer()
    }
}

@Composable
internal fun SectionLabel(label: String) {
    Text(
        label, Modifier.padding(start = 2.dp, top = 14.dp, bottom = 7.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium,
    )
}

@Composable
internal fun DashboardCard(body: @Composable ColumnScope.() -> Unit) {
    Card(
        Modifier.fillMaxWidth().padding(bottom = 6.dp),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        content = body,
    )
}

@Composable
internal fun DashboardDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun Info(title: String, value: String, enabled: Boolean = false) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 29.dp).padding(horizontal = 14.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        if (enabled) {
            Box(Modifier.padding(end = 6.dp).size(6.dp).background(MaterialTheme.colorScheme.primary, RoundedCornerShape(50)))
        }
        Text(value, color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SettingItem(
    title: String,
    detail: String = "",
    icon: Int? = null,
    external: Boolean = false,
    enabled: Boolean = true,
    action: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().then(if (enabled && action != null) Modifier.clickable(onClick = action) else Modifier)
            .heightIn(min = 49.dp).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(painterResource(icon), null, Modifier.size(19.dp), tint = scheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
        }
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        if (detail.isNotEmpty()) {
            Text(detail, color = if (enabled && action != null) scheme.primary else scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium)
        }
        if (enabled && action != null) {
            val arrow = if (external) R.drawable.ic_ui_link else R.drawable.ic_ui_chevron
            Icon(painterResource(arrow), null, Modifier.padding(start = 7.dp).size(16.dp), tint = scheme.onSurfaceVariant)
        }
    }
}
