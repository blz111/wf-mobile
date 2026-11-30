package dev.wfassistant.mobile

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp

internal class QuickTaskBar(private val activity: MainActivity, dark: Boolean) {
    private data class State(
        val running: Boolean = false,
        val canStart: Boolean = false,
        val connected: Boolean = false,
        val connecting: Boolean = false,
        val gameActive: Boolean = false,
        val canLaunch: Boolean = false,
        val canClose: Boolean = false,
        val canCapture: Boolean = false,
        val vibrationLabel: String = "关闭震动",
        val vibrationBusy: Boolean = false,
        val audioLabel: String = "关闭声音",
        val audioBusy: Boolean = false,
    )

    private var state by mutableStateOf(State())
    private var open by mutableStateOf(false)
    private val palette = DashboardPalette(dark).colors()

    val view = ComposeView(activity).apply {
        id = R.id.task_bar
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MaterialTheme(colorScheme = palette) { TaskBar() } }
    }

    fun isOpen() = open

    fun dismiss() { open = false }

    fun update(
        running: Boolean, canStart: Boolean, connected: Boolean, connecting: Boolean,
        gameActive: Boolean, canLaunch: Boolean, canClose: Boolean, canCapture: Boolean,
        vibrationLabel: String, vibrationBusy: Boolean, audioLabel: String, audioBusy: Boolean,
    ) {
        state = State(running, canStart, connected, connecting, gameActive, canLaunch, canClose, canCapture,
            vibrationLabel, vibrationBusy, audioLabel, audioBusy)
    }

    @Composable
    private fun TaskBar() {
        val shape = RoundedCornerShape(8.dp)
        Surface(color = palette.background) {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                val menuWidth = maxWidth
                Row(
                    Modifier.fillMaxWidth().padding(top = 3.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = activity::startSurvival,
                        enabled = state.canStart,
                        shape = shape,
                        modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                    ) {
                        Text(if (state.running) "停止任务" else "开始任务")
                    }
                    OutlinedButton(
                        onClick = {
                            open = !open
                            if (open) activity.readFeedback()
                        },
                        shape = shape,
                        border = BorderStroke(1.dp, if (open) palette.primary else palette.outline),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                        modifier = Modifier.heightIn(min = 44.dp),
                    ) {
                        Icon(painterResource(R.drawable.ic_ui_more), null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("快捷选项", maxLines = 1)
                    }
                }
                DropdownMenu(
                    expanded = open,
                    onDismissRequest = ::dismiss,
                    modifier = Modifier.width(menuWidth),
                    offset = DpOffset(0.dp, (-4).dp),
                    shape = RoundedCornerShape(15.dp),
                    containerColor = palette.surface,
                    tonalElevation = 0.dp,
                    shadowElevation = 8.dp,
                    border = BorderStroke(1.dp, palette.outline),
                ) {
                    QuickOptions()
                }
            }
        }
    }

    @Composable
    private fun QuickOptions() {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Text("快捷操作", color = palette.primary, style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(start = 1.dp, bottom = 2.dp))
            if (!state.connected) {
                Action(R.drawable.ic_ui_link, if (state.connecting) "正在连接 Shizuku…" else "连接 Shizuku",
                    enabled = !state.connecting, onClick = activity::authorizeShizuku)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Action(R.drawable.ic_ui_power, "锁屏", state.connected, Modifier.weight(1f), prominent = true) {
                    dismiss()
                    activity.lockGameScreen()
                }
                if (state.gameActive) {
                    Action(R.drawable.ic_ui_stop, "关闭游戏", state.canClose, Modifier.weight(1f), prominent = true) {
                        dismiss()
                        activity.closeQuickGame()
                    }
                } else {
                    Action(R.drawable.ic_ui_tasks, "启动游戏", state.canLaunch, Modifier.weight(1f), prominent = true) {
                        dismiss()
                        activity.launchGame()
                    }
                }
            }
            Action(R.drawable.ic_ui_volume, state.audioLabel, state.connected && !state.audioBusy) {
                activity.toggleFeedback(1)
            }
            Action(R.drawable.ic_ui_vibration, state.vibrationLabel, state.connected && !state.vibrationBusy) {
                activity.toggleFeedback(0)
            }
            Action(R.drawable.ic_ui_capture, "截图", state.canCapture) {
                dismiss()
                activity.saveScreenshot()
            }
        }
    }

    @Composable
    private fun Action(
        icon: Int, title: String, enabled: Boolean, modifier: Modifier = Modifier,
        prominent: Boolean = false, onClick: () -> Unit,
    ) {
        val content = if (enabled) palette.onSurface else palette.onSurface.copy(alpha = 0.40f)
        Surface(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier.fillMaxWidth(),
            shape = RoundedCornerShape(7.dp),
            color = if (prominent && enabled) palette.secondaryContainer else palette.surface,
            contentColor = content,
            border = BorderStroke(1.dp, palette.outline.copy(alpha = if (enabled) 0.85f else 0.40f)),
        ) {
            Row(
                Modifier.heightIn(min = 44.dp).padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(painterResource(icon), null, Modifier.size(16.dp),
                    tint = if (enabled && prominent) palette.primary else content)
                Text(title, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
