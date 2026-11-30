package dev.wfassistant.mobile

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

@Composable
internal fun NotificationSettings(activity: MainActivity, close: () -> Unit) {
    val original = remember {
        runCatching { SmtpNotifications.read(activity) }.getOrElse {
            Toast.makeText(activity, "请重新填写 SMTP 设置和授权码", Toast.LENGTH_LONG).show()
            SmtpNotifications.Config(false, "", 465, true, "", "", "", "", true, true, true, false, false)
        }
    }
    var enabled by remember { mutableStateOf(original.enabled()) }
    var completed by remember { mutableStateOf(original.completed()) }
    var error by remember { mutableStateOf(original.error()) }
    var interrupted by remember { mutableStateOf(original.interrupted()) }
    var logs by remember { mutableStateOf(original.logs()) }
    var screenshot by remember { mutableStateOf(original.screenshot()) }
    var host by remember { mutableStateOf(original.host()) }
    var port by remember { mutableStateOf(original.port().toString()) }
    var ssl by remember { mutableStateOf(original.ssl()) }
    var authenticate by remember { mutableStateOf(original.user().isNotEmpty()) }
    var user by remember { mutableStateOf(original.user()) }
    var password by remember { mutableStateOf(original.password()) }
    var from by remember { mutableStateOf(original.from()) }
    var to by remember { mutableStateOf(original.to()) }
    var testing by remember { mutableStateOf(false) }
    var discardDialog by remember { mutableStateOf(false) }

    fun config(checkCredentials: Boolean = false): SmtpNotifications.Config {
        val portNumber = port.trim().toIntOrNull() ?: throw IllegalArgumentException("请填写有效的 SMTP 端口")
        if (checkCredentials && authenticate && (user.isBlank() || password.isBlank())) {
            throw IllegalArgumentException("请填写 SMTP 账号和密码或授权码")
        }
        return SmtpNotifications.Config(
            enabled, host.trim(), portNumber, ssl,
            if (authenticate) user.trim() else "", if (authenticate) password else "",
            from.trim(), to.trim(), completed, error, interrupted, logs, screenshot,
        )
    }

    fun requestClose() {
        if (runCatching { config() }.getOrNull() == original) close() else discardDialog = true
    }

    fun test() {
        val candidate = runCatching { config(checkCredentials = true).also { it.validate() } }.getOrElse {
            Toast.makeText(activity, it.message, Toast.LENGTH_LONG).show()
            return
        }
        testing = true
        SmtpNotifications.WORKER.execute {
            val result = runCatching {
                SmtpNotifications.send(activity.applicationContext, candidate, "测试通知", "SMTP 配置可正常发送邮件。", null, null)
            }
            activity.runOnUiThread {
                if (!activity.isDestroyed) {
                    testing = false
                    Toast.makeText(activity, if (result.isSuccess) "测试邮件已发送"
                    else "发送失败，请检查服务器、端口、加密方式或授权码", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    BackHandler(onBack = ::requestClose)
    DashboardScreen(
        "通知设置", back = ::requestClose,
        footer = {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(onClick = ::test, enabled = !testing, modifier = Modifier.weight(1f)) {
                        Text(if (testing) "正在发送…" else "发送测试")
                    }
                    Button(
                        onClick = {
                            runCatching { SmtpNotifications.save(activity, config(checkCredentials = enabled)) }
                                .onSuccess { close() }
                                .onFailure { Toast.makeText(activity, it.message ?: "保存 SMTP 配置失败",
                                    Toast.LENGTH_LONG).show() }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("保存设置") }
                }
            }
        },
    ) {
        SectionLabel("外部通知")
        DashboardCard {
            ToggleRow("任务完成时通知", completed) { completed = it }
            DashboardDivider()
            ToggleRow("任务出错时通知", error) { error = it }
            DashboardDivider()
            ToggleRow("服务异常终止时通知", interrupted) { interrupted = it }
        }
        SectionLabel("邮件内容")
        DashboardCard {
            ToggleRow("附带日志", logs, "附上本次任务的日志文件") { logs = it }
            DashboardDivider()
            ToggleRow("完成通知附带截图", screenshot, "附上任务结束时的游戏画面") { screenshot = it }
        }
        SectionLabel("邮件方式")
        DashboardCard {
            ToggleRow("SMTP", enabled) { enabled = it }
            DashboardDivider()
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                MailField("SMTP 服务器", host, { host = it }, KeyboardType.Uri)
                MailField("端口", port, { port = it }, KeyboardType.Number)
                ToggleRow("使用 SSL/TLS", ssl, if (ssl) null else "使用 STARTTLS", padding = 0) { ssl = it }
                ToggleRow("需要认证", authenticate, padding = 0) { authenticate = it }
                if (authenticate) {
                    MailField("账号", user, { user = it }, KeyboardType.Email)
                    MailField("密码或授权码", password, { password = it }, KeyboardType.Password)
                }
                MailField("发件邮箱", from, { from = it }, KeyboardType.Email)
                MailField("收件邮箱", to, { to = it }, KeyboardType.Email, "多个地址用英文逗号隔开")
            }
        }
    }

    if (discardDialog) {
        AlertDialog(
            onDismissRequest = { discardDialog = false },
            title = { Text("放弃未保存的通知设置？") },
            confirmButton = { TextButton(onClick = close) { Text("放弃") } },
            dismissButton = { TextButton(onClick = { discardDialog = false }) { Text("继续编辑") } },
        )
    }
}

@Composable
private fun ToggleRow(
    title: String,
    checked: Boolean,
    description: String? = null,
    padding: Int = 14,
    change: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = change)
            .heightIn(min = 58.dp).padding(horizontal = padding.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (description != null) {
                Text(description, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
private fun MailField(
    label: String, value: String, change: (String) -> Unit, type: KeyboardType, help: String? = null,
) {
    val supporting: (@Composable () -> Unit)? = if (help == null) null else { { Text(help) } }
    OutlinedTextField(
        value = value,
        onValueChange = change,
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = type),
        visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None,
        supportingText = supporting,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}
