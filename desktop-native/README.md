# 虚空中继 · Windows 原生版

虚空中继的 Windows USB 投屏与键鼠客户端。手机同一时间只能连接一个客户端，使用前请先断开旧版。

## 使用

1. 在手机助手里启动游戏，连接一台已授权 USB 调试的手机。先断开其他投屏客户端。
2. 双击 **run.cmd** 自动连接。也可以直接打开 **build\bin\VoidRelay.exe**，选择投屏模式和帧率后点击连接。
3. **F10** 接管或释放键鼠。切换到其他应用时自动释放。**F11** 切换全屏，未接管时也可以双击画面。

默认使用直连模式和 60 FPS。断开后可以点工具栏切换到兼容模式或 30 FPS。断开只结束电脑连接，游戏继续在手机上运行。视频中断最多重试三次，重连后需要重新按 F10。USB 断开或键鼠服务中断后请手动连接。

右下角分别显示每秒解码帧数、提交给 Windows 的帧数。提交数不代表显示器实际刷新次数，也不能用来估算操作延迟。连接状态和定期采样保存在 %LOCALAPPDATA%\wf-mobile\logs\native.log。

## 环境与构建

- Windows 10/11 x64，需要支持 H.264 硬解和 D3D11 视频处理的显卡及驱动。没有软件解码回退。
- 安装 Android SDK Platform-Tools。可将 adb.exe 所在目录加入 PATH，也可以设置 ADB 为 adb.exe 的完整路径。
- 在 Visual Studio 的 x64 Native Tools 命令提示符中切换到本目录，执行下面的命令。首次从源码运行 run.cmd 也需要这个构建环境。

~~~bat
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
~~~

脚本下载并校验 FFmpeg 7.1.1 头文件，优先使用原客户端虚拟环境的 av.libs。没有时用 py -3.12 和 pip 获取 av 14.2.0 的 Windows x64 轮子，也可用 -DllDir 指定兼容的 DLL 目录。运行时只需要 build\bin 内的程序和配套 DLL，以及 ADB。修改源码后请先退出原生版再重新构建。

视频由 FFmpeg D3D11VA 解码，D3D11 视频处理器从解码纹理直接转换及缩放到 DXGI 交换链。渲染线程仅保留最新待显示帧，键鼠使用独立发送线程。程序不记录按键内容。

构建产物供本地使用。分发前请核对所用 FFmpeg 构建和第三方 DLL 的许可证、源码提供及署名要求。
