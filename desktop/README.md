# 虚空中继 Windows 端

用 USB 数据线连接一台手机，在手机上允许 USB 调试，再从虚空中继启动 Warframe。运行 `desktop\run.cmd`，选择设备并连接。画面出现后在窗口里按 **F10** 接管键鼠。如果游戏仍显示触屏按钮，轻按一次 **W** 切到键鼠模式，再移动鼠标转视角。再按 **F10** 或切出窗口即可释放键鼠，投屏继续。

连接前可选择投屏帧率。键鼠游玩选 **60 帧**，准备挂机选 **30 帧**。电脑会记住上次选择，切换时先断开投屏再重新连接。游戏内的帧率需要单独设置。

默认按光标位移转向，手感会受 Windows 鼠标速度影响。想用鼠标原始位移时，勾选「原始鼠标输入」再按 F10 接管。接管期间更改选项，下次接管生效。

首次运行请用 Python 3.12 在仓库根目录创建虚拟环境并安装依赖。

```powershell
py -3.12 -m venv desktop\.venv
desktop\.venv\Scripts\python.exe -m pip install -r desktop\requirements.txt
```

`run.cmd` 优先使用 `WF_DESKTOP_PYTHON` 指定的解释器，其次使用 `desktop/.venv`，最后使用系统 Python。ADB 可通过 `ADB` 指定，也可以把 ADB 和配套 DLL 放在 `desktop/runtime/`。程序也会查找 Android SDK 和 PATH 中的 ADB。

Windows 原始鼠标读取和 OpenGL 预览沿用 Phone Keymapper。虚空中继直接编码游戏虚拟屏，并通过 USB 传输画面与键鼠。请配套使用同一版手机端与 Windows 端。
