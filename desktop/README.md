# 虚空中继 Windows 端

用 USB 数据线连接一台手机，在手机上允许 USB 调试，再从虚空中继启动 Warframe。运行 `desktop\run.cmd`，选择设备并连接。画面出现后在窗口里按 **F10** 接管键鼠。如果游戏仍显示触屏按钮，轻按一次 **W** 切到键鼠模式，再移动鼠标转视角。再按 **F10** 或切出窗口即可释放键鼠，投屏继续。

开发环境使用 Python 3.11–3.13。可在 `desktop/.venv` 安装 `requirements.txt` 中的依赖。将 ADB（含配套 DLL）放进 `desktop/runtime/`，也可以用 `ADB` 指向已有文件。本机安装的 `E:\phone-keymapper` 可提供运行依赖。

Windows 原始鼠标读取和 OpenGL 预览沿用 Phone Keymapper。虚空中继直接编码游戏虚拟屏，并通过 USB 传输画面与键鼠。请配套使用同一版手机端与 Windows 端。
