import sys
import threading
import time

from PySide6.QtCore import QEvent, QRectF, QSettings, Qt, QTimer, Signal
from PySide6.QtOpenGLWidgets import QOpenGLWidget
from PySide6.QtWidgets import QApplication, QComboBox, QHBoxLayout, QLabel, QMainWindow, QPushButton, QVBoxLayout, QWidget

from .raw_mouse import RawMouseCapture
from .transport import Session, devices, log
from .video_renderer import YuvRenderer, configure_graphics


VK_ANDROID = {
    0x08: 67, 0x09: 61, 0x0D: 66, 0x13: 121, 0x14: 115, 0x1B: 111, 0x20: 62,
    0x21: 92, 0x22: 93, 0x23: 123, 0x24: 122, 0x25: 21, 0x26: 19, 0x27: 22, 0x28: 20,
    0x2C: 120, 0x2D: 124, 0x2E: 112, 0x5B: 117, 0x5C: 118,
    0x6A: 155, 0x6B: 157, 0x6D: 156, 0x6E: 158, 0x6F: 154, 0x90: 143, 0x91: 116,
    0xA0: 59, 0xA1: 60, 0xA2: 113, 0xA3: 114, 0xA4: 57, 0xA5: 58,
    0xBA: 74, 0xBB: 70, 0xBC: 55, 0xBD: 69, 0xBE: 56, 0xBF: 76, 0xC0: 68,
    0xDB: 71, 0xDC: 73, 0xDD: 72, 0xDE: 75,
    **{0x30 + i: 7 + i for i in range(10)},
    **{0x41 + i: 29 + i for i in range(26)},
    **{0x60 + i: 144 + i for i in range(10)},
    **{0x70 + i: 131 + i for i in range(12)},
}
MOUSE_BUTTONS = dict(zip((Qt.MouseButton.LeftButton, Qt.MouseButton.RightButton,
                         Qt.MouseButton.MiddleButton, Qt.MouseButton.BackButton,
                         Qt.MouseButton.ForwardButton), (1, 2, 4, 8, 16)))


def android_key(event):
    vk, scan = event.nativeVirtualKey(), event.nativeScanCode()
    extended = bool(scan & 0x100)
    if vk == 0x10:
        return 60 if scan & 0xff == 0x36 else 59
    if vk == 0x11:
        return 114 if extended else 113
    if vk == 0x12:
        return 58 if extended else 57
    if vk == 0x0D and extended:
        return 160
    return VK_ANDROID.get(vk)


class Preview(QOpenGLWidget):
    render_error = Signal(str)

    def __init__(self):
        super().__init__()
        self.frame = None
        self.renderer = None
        self.failed = False
        self.frames_drawn = 0

    def initializeGL(self):
        try:
            self.renderer = YuvRenderer()
            self.context().aboutToBeDestroyed.connect(self.cleanup)
        except Exception as error:
            self.render_error.emit(str(error))

    def paintGL(self):
        gl = self.context().functions()
        ratio = self.devicePixelRatioF()
        gl.glDisable(0x0C11)
        gl.glViewport(0, 0, round(self.width() * ratio), round(self.height() * ratio))
        gl.glClearColor(.047, .067, .106, 1)
        gl.glClear(0x00004000)
        if self.frame is None or self.renderer is None or self.failed:
            return
        scale = min(self.width() / self.frame.width, self.height() / self.frame.height)
        width, height = self.frame.width * scale, self.frame.height * scale
        rect = QRectF((self.width() - width) / 2, (self.height() - height) / 2, width, height)
        try:
            new_frame = self.frame is not self.renderer.uploaded_frame
            self.renderer.draw(self.frame, rect, self.height(), ratio)
            if new_frame:
                self.frames_drawn += 1
        except Exception as error:
            self.failed = True
            self.render_error.emit(str(error))

    def cleanup(self):
        if self.renderer is not None:
            self.makeCurrent()
            self.renderer.destroy()
            self.renderer = None
            self.doneCurrent()


class Window(QMainWindow):
    phone_event = Signal(str, object)
    frame_available = Signal()

    def __init__(self):
        super().__init__()
        self.setWindowTitle('虚空中继 · Windows')
        self.resize(1100, 710)
        self.session = None
        self.retry = QTimer(self, singleShot=True)
        self.retry.timeout.connect(self.start_session)
        self.video_grace = QTimer(self, singleShot=True, interval=2000)
        self.video_grace.timeout.connect(self.release_capture)
        self.retry_count = 0
        self.target_device = None
        self.online_since = None
        self.connected = self.requested = self.captured = False
        self.releasing = False
        self.frame_lock = threading.Lock()
        self.latest_frame = None
        self.frames_received = 0
        self.dx = self.dy = 0
        self.raw_mouse = RawMouseCapture(self.move_mouse, lambda msg: self.phone_event.emit('mouse_error', msg))
        self.preview = Preview()
        self.device = QComboBox()
        self.settings = QSettings('wf-mobile', 'desktop')
        self.mouse_mode = QComboBox()
        self.mouse_mode.addItem('低延迟 · 事件驱动', 'event')
        self.mouse_mode.addItem('光标采样 · 4 ms', 'cursor')
        self.mouse_mode.addItem('原始输入 · 4 ms', 'raw')
        self.mouse_mode.setCurrentIndex(max(0, self.mouse_mode.findData(self.settings.value('mouseMode', 'event'))))
        self.mouse_mode.currentIndexChanged.connect(
            lambda: self.settings.setValue('mouseMode', self.mouse_mode.currentData()))
        self.mouse_mode.setToolTip('F10 释放后可切换鼠标输入方式')
        self.route = QComboBox()
        self.route.addItem('直连', 'direct')
        self.route.addItem('兼容', 'preview')
        self.route.setCurrentIndex(max(0, self.route.findData(self.settings.value('route', 'direct'))))
        self.route.currentIndexChanged.connect(lambda: self.settings.setValue('route', self.route.currentData()))
        self.route.setToolTip('直连时暂停手机预览和截图。需要在手机上操作或启动任务时选兼容。')
        self.frame_rate = QComboBox()
        self.frame_rate.addItem('60 帧', 60)
        self.frame_rate.addItem('30 帧', 30)
        if str(self.settings.value('frameRate', 60)) == '30':
            self.frame_rate.setCurrentIndex(1)
        self.frame_rate.currentIndexChanged.connect(
            lambda: self.settings.setValue('frameRate', self.frame_rate.currentData()))
        self.frame_rate.setToolTip('断开后可切换投屏帧率。游戏帧率请在游戏内设置。')
        refresh = QPushButton('刷新设备')
        refresh.clicked.connect(self.refresh_devices)
        self.connect_button = QPushButton('连接')
        self.connect_button.clicked.connect(self.toggle_connection)
        self.capture_button = QPushButton('开始接管  F10')
        self.capture_button.clicked.connect(self.toggle_capture)
        self.capture_button.setEnabled(False)
        self.status = QLabel('请用 USB 连接手机，并在虚空中继中启动游戏。')
        self.status.setWordWrap(True)
        controls = QHBoxLayout()
        for widget in (QLabel('USB 设备'), self.device, refresh, QLabel('投屏'), self.route, self.frame_rate,
                       self.connect_button, self.capture_button):
            controls.addWidget(widget)
        controls.addWidget(self.mouse_mode)
        controls.addStretch()
        self.fps = QLabel()
        controls.addWidget(self.fps)
        body = QWidget()
        layout = QVBoxLayout(body)
        layout.addLayout(controls)
        layout.addWidget(self.preview, 1)
        layout.addWidget(self.status)
        self.setCentralWidget(body)
        self.phone_event.connect(self.handle_phone_event, Qt.ConnectionType.QueuedConnection)
        self.frame_available.connect(self.present_latest_frame, Qt.ConnectionType.QueuedConnection)
        self.preview.render_error.connect(lambda message: self.status.setText('预览绘制失败 · ' + message))
        QApplication.instance().installEventFilter(self)
        self.timer = QTimer(self, interval=4, timerType=Qt.TimerType.PreciseTimer)
        self.timer.timeout.connect(self.update_preview)
        self.stats_timer = QTimer(self, interval=1000)
        self.stats_timer.timeout.connect(self.update_stats)
        self.refresh_devices()

    def update_stats(self):
        now = time.monotonic()
        if self.retry_count and self.online_since is not None and now - self.online_since >= 10:
            self.retry_count = 0
        seconds = now - self.stats_start
        with self.frame_lock:
            received, self.frames_received = self.frames_received, 0
        drawn, self.preview.frames_drawn = self.preview.frames_drawn, 0
        self.stats_start = now
        receive_fps, draw_fps = received / seconds, drawn / seconds
        self.fps.setText(f'接收 {receive_fps:.0f} · 绘制 {draw_fps:.0f} FPS')

    def refresh_devices(self):
        try:
            available = devices()
        except Exception as error:
            self.device.clear()
            self.status.setText(str(error))
            return
        selected = self.device.currentText()
        self.device.clear()
        self.device.addItems(available)
        if selected in available:
            self.device.setCurrentText(selected)

    def toggle_connection(self):
        if self.target_device is not None:
            self.cancel_connection()
        elif self.device.currentText():
            self.retry_count = 0
            self.target_device = self.device.currentText()
            self.start_session()

    def start_session(self):
        if self.target_device is None or self.session is not None:
            return
        self.status.setText('正在连接虚拟屏…' if not self.retry_count else f'正在恢复连接 · {self.retry_count}/3')
        self.frames_received = self.preview.frames_drawn = 0
        self.connect_button.setText('断开')
        self.route.setEnabled(False)
        self.frame_rate.setEnabled(False)
        self.session = Session(self.target_device, self.receive_frame, self.phone_event.emit,
                               frame_rate=self.frame_rate.currentData(), direct=self.route.currentData() == 'direct')
        self.session.start()

    def cancel_connection(self):
        self.target_device = None
        self.retry.stop()
        self.video_grace.stop()
        self.release_capture()
        if self.session is not None:
            self.session.stop()
        else:
            self.finish_connection(None)

    def finish_connection(self, error):
        self.target_device = None
        self.connect_button.setText('连接')
        self.route.setEnabled(True)
        self.frame_rate.setEnabled(True)
        self.status.setText('连接失败 · ' + error if error else '已断开')

    def clear_video(self):
        self.stats_timer.stop()
        self.fps.clear()
        self.connected = False
        with self.frame_lock:
            self.latest_frame = None
        self.preview.frame = None
        self.preview.update()

    def receive_frame(self, frame):
        if frame.format.name not in ('yuv420p', 'yuvj420p'):
            frame = frame.reformat(format='yuv420p')
        with self.frame_lock:
            self.frames_received += 1
            notify = self.latest_frame is None
            self.latest_frame = frame
        if notify:
            self.frame_available.emit()

    def handle_phone_event(self, event, value):
        if event == 'mouse_error':
            self.release_capture()
            self.status.setText(f'低延迟鼠标不可用 · {value}，请切换光标采样')
            return
        if event in ('ready', 'video_retry', 'capture') and self.target_device is None:
            return
        if event == 'video_retry':
            self.clear_video()
            self.frames_received = self.preview.frames_drawn = 0
            if self.requested and not self.video_grace.isActive():
                self.video_grace.start()
            self.status.setText(f'视频中断，正在重连 · {value}/3')
        elif event == 'lost':
            self.clear_video()
            self.video_grace.stop()
            self.release_capture()
            self.status.setText('连接中断 · ' + value)
        elif event == 'ready':
            self.video_grace.stop()
            self.online_since = time.monotonic()
            self.connected = True
            self.stats_start = time.monotonic()
            self.stats_timer.start()
            _, width, height, direct = value
            self.active_route = '直连' if direct else '兼容'
            if not direct and self.route.currentData() == 'direct':
                self.active_route = '已回退兼容'
            action = 'F10 释放' if self.requested else 'F10 接管键鼠'
            self.status.setText(f'{self.active_route} · 已连接虚拟屏 · {width} × {height} · {action}')
        elif event == 'capture':
            start, accepted = value
            if not start:
                self.releasing = False
            elif accepted and self.requested and self.isActiveWindow():
                try:
                    self.raw_mouse.start(int(self.winId()), self.mouse_mode.currentData())
                    self.mouse_mode.setEnabled(False)
                    self.captured = True
                    if self.raw_mouse.installed:
                        self.timer.start()
                    self.status.setText(f'{self.active_route} · 正在转发键鼠 · 若仍显示触屏按钮，轻按 W · F10 释放')
                except Exception as error:
                    self.release_capture()
                    self.status.setText(str(error))
            elif self.requested:
                if accepted:
                    self.release_capture()
                else:
                    self.requested = False
                    self.status.setText('手机端未能接管，请确认游戏预览已打开')
        elif event == 'closed':
            self.clear_video()
            self.video_grace.stop()
            self.release_capture()
            self.releasing = False
            self.session = None
            # Retry only a previously working session, always on the same USB device.
            retryable = self.online_since is not None or self.retry_count > 0
            self.online_since = None
            if value and self.target_device and retryable and self.retry_count < 3:
                self.retry_count += 1
                log.info('重建整条连接 %d/3', self.retry_count)
                self.status.setText(f'等待重连 {self.retry_count}/3 · {value}')
                self.connect_button.setText('取消重连')
                self.retry.start(1000 << (self.retry_count - 1))
            else:
                self.finish_connection(value if self.target_device else None)
        self.capture_button.setText('停止接管  F10' if self.requested else '开始接管  F10')
        self.capture_button.setEnabled(self.requested or (self.connected and self.preview.frame is not None))

    def toggle_capture(self):
        if self.requested:
            self.release_capture()
            self.status.setText(f'{self.active_route}投屏中 · F10 接管键鼠')
        elif self.connected and self.preview.frame is not None and not self.releasing:
            self.requested = True
            self.session.send(b'S')
        self.capture_button.setText('停止接管  F10' if self.requested else '开始接管  F10')

    def release_capture(self):
        self.captured = False
        self.timer.stop()
        self.raw_mouse.stop()
        self.mouse_mode.setEnabled(True)
        if self.requested and self.session is not None:
            self.session.send(b'E')
            self.releasing = True
        self.requested = self.captured = False
        self.dx = self.dy = 0
        self.capture_button.setText('开始接管  F10')

    def move_mouse(self, dx, dy):
        if self.captured:
            if self.raw_mouse.sampler is not None:
                self.session.send(b'M', dx, dy)
                return
            self.dx += dx
            self.dy += dy

    def flush_motion(self):
        if self.captured and (self.dx or self.dy):
            self.session.send(b'M', self.dx, self.dy)
            self.dx = self.dy = 0

    def update_preview(self):
        if self.captured and self.raw_mouse.sampler is None and self.isActiveWindow():
            self.raw_mouse.poll_position()
        self.flush_motion()

    def present_latest_frame(self):
        with self.frame_lock:
            frame, self.latest_frame = self.latest_frame, None
        if frame is not None:
            self.preview.frame = frame
            self.preview.update()
            self.capture_button.setEnabled(self.connected)

    def eventFilter(self, watched, event):
        kind = event.type()
        if kind == QEvent.Type.WindowDeactivate and watched is self:
            self.release_capture()
        if kind not in (QEvent.Type.KeyPress, QEvent.Type.KeyRelease, QEvent.Type.MouseButtonPress,
                        QEvent.Type.MouseButtonDblClick, QEvent.Type.MouseButtonRelease, QEvent.Type.Wheel):
            return False
        if not self.isActiveWindow():
            return False
        if kind in (QEvent.Type.KeyPress, QEvent.Type.KeyRelease):
            if event.key() == Qt.Key.Key_F10:
                if kind == QEvent.Type.KeyPress and not event.isAutoRepeat():
                    self.toggle_capture()
                return True
            if self.captured:
                code = android_key(event)
                if code is not None and not event.isAutoRepeat():
                    self.flush_motion()
                    self.session.send(b'K', code, int(kind == QEvent.Type.KeyRelease))
                return True
        if self.captured:
            if kind in (QEvent.Type.MouseButtonPress, QEvent.Type.MouseButtonDblClick, QEvent.Type.MouseButtonRelease):
                code = MOUSE_BUTTONS.get(event.button())
                if code is not None:
                    self.flush_motion()
                    self.session.send(b'B', code, 12 if kind == QEvent.Type.MouseButtonRelease else 11)
                return True
            if kind == QEvent.Type.Wheel:
                self.flush_motion()
                delta = event.angleDelta()
                self.session.send(b'W', delta.x(), delta.y())
                return True
        return False

    def closeEvent(self, event):
        self.cancel_connection()
        super().closeEvent(event)


if __name__ == '__main__':
    configure_graphics()
    app = QApplication(sys.argv)
    window = Window()
    window.show()
    exit_code = app.exec()
    if window.session is not None:
        window.session.join(timeout=8)
    sys.exit(exit_code)
