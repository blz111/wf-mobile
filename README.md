# 虚空中继 · Warframe 手游助手

在 Android 手机上辅助游玩 Warframe 生存任务。你可以在助手里直接看游戏画面，让它处理遗物选择和重复操作，也可以随时拿回控制权。

[快速开始](#快速开始) · [宏与日志](#宏与日志) · [问题反馈](https://github.com/blz111/wf-mobile/issues)

## 能做什么

- **自动选核桃**。自动装备并确认遗物。可以设置要开的数量，达到后继续选择「不装备遗物」。填 `0` 表示不限数量。
- **运行自定义宏**。把触屏、手柄、键盘、鼠标和等待编成一套动作，助手会在普通状态循环执行。键盘和鼠标可以分别配置按下、等待和抬起。
- **到点打开暂停菜单**。设置目标时长，助手读取游戏画面里的生存计时。到点时会停止任务、释放输入并打开游戏暂停菜单。
- **随时手动接管**。点「开始接管」就会暂停任务、释放宏按住的输入，然后可以用预览下方的虚拟手柄操作。点「停止接管」会恢复任务，保留已记录的核桃计数。
- **在 Windows 上接管键鼠**。通过 USB 连接手机，电脑端可显示游戏虚拟屏，按 F10 开始或结束键鼠转发。[Windows 端使用说明](desktop/README.md)

## 快速开始

准备一台 **Android 14 或以上**的手机，安装 Warframe 安卓版，并通过无线调试或电脑 ADB 启动 **Shizuku 13 或以上版本**。使用核桃识别或定时暂停时，将游戏界面设为简体中文。[Shizuku 启动指南](https://shizuku.rikka.app/guide/setup/)

1. 安装并打开助手。在 **首页** 点 **连接并授权 Shizuku**，按提示授权。
2. 在 **任务 → 快捷选项** 点 **启动游戏**。轻触上方预览可以放大并直接操作游戏，点右上角的小叉返回。
3. 进入生存任务后，在 **一键挂机** 勾选想用的功能。点任务名称调整设置，然后点 **开始任务**。

**快捷选项**里还可以锁屏、截图，或关闭游戏的声音和震动。开启通知权限后，点任务通知可回到助手，也可以直接点通知里的 **锁屏**。锁屏后能否继续运行取决于手机系统和 Shizuku 连接。

## 宏与日志

- **宏配置**可以新建、编辑或删除宏。可以把宏导出到剪贴板，也可以粘贴 JSON 导入别人的宏。
- **日志**显示本轮任务在做什么。开始新任务时，上一轮会按时间归档，可在 **历史日志** 里回看。
- **设置**可切换亮色或暗色、查看历史日志，也可以通过 SMTP 接收任务通知。推送时机可单独选择，邮件可附带日志和任务完成截图。

## 反馈

遇到问题时，可以附上手机型号、Android 版本、助手版本和相关日志。[提交问题](https://github.com/blz111/wf-mobile/issues)

项目参考了 MAA-Meow 的虚拟屏和预览实现。[MAA-Meow](https://github.com/Aliothmoon/MAA-Meow)

Warframe 官方对第三方工具和无人值守的自动游玩有使用限制。[第三方软件说明](https://support.warframe.com/hc/en-us/articles/360030014351-Third-Party-Software-and-You) · [自动游玩与 AFK 说明](https://support.warframe.com/hc/en-us/articles/200287090-How-to-deal-with-Cheaters-AFKing-trolling)

## 从源码构建

准备 JDK 17 或 21 和 Android SDK 36，将 `ANDROID_HOME` 指向 SDK 目录，然后在项目根目录运行对应平台的命令。

```powershell
# Windows
.\gradlew.bat :app:assembleDebug
```

```sh
# macOS / Linux
./gradlew :app:assembleDebug
```

构建完成后，调试 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。如果访问 Google Maven 较慢，可在命令末尾加上 `-PandroidMavenMirror=https://maven.aliyun.com/repository/google`。
