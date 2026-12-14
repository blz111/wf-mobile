from __future__ import annotations

import logging
from logging.handlers import RotatingFileHandler
import os
import queue
import shutil
import socket
import struct
import subprocess
import threading
import time
from pathlib import Path

import av


ROOT = Path(__file__).resolve().parent
HIDDEN = {'creationflags': subprocess.CREATE_NO_WINDOW} if os.name == 'nt' else {}


def connection_logger():
    logger = logging.getLogger('wf.desktop.connection')
    if not logger.handlers:
        try:
            directory = Path(os.getenv('LOCALAPPDATA') or Path.home()) / 'wf-mobile' / 'logs'
            directory.mkdir(parents=True, exist_ok=True)
            handler = RotatingFileHandler(directory / 'connection.log', maxBytes=512 * 1024,
                                          backupCount=3, encoding='utf-8')
            handler.setFormatter(logging.Formatter('%(asctime)s %(message)s'))
            logger.addHandler(handler)
            logger.setLevel(logging.INFO)
        except OSError:
            logger.addHandler(logging.NullHandler())
    return logger


log = connection_logger()


def find_adb():
    paths = [os.getenv('ADB'), ROOT / 'runtime' / 'adb.exe']
    for name in ('ANDROID_HOME', 'ANDROID_SDK_ROOT'):
        if sdk := os.getenv(name):
            paths.append(Path(sdk) / 'platform-tools' / 'adb.exe')
    if local := os.getenv('LOCALAPPDATA'):
        paths.append(Path(local) / 'Android' / 'Sdk' / 'platform-tools' / 'adb.exe')
    if reference := os.getenv('PHONE_KEYMAPPER_HOME'):
        paths.append(Path(reference) / 'runtime' / 'adb.exe')
    paths.append(shutil.which('adb'))
    for path in paths:
        if path and Path(path).is_file():
            return str(path)
    raise FileNotFoundError('缺少 adb.exe，请安装 Android SDK Platform-Tools、放入 desktop/runtime 或设置 ADB')


def adb(*args):
    result = subprocess.run([find_adb(), *args],
                            capture_output=True, encoding='utf-8', errors='replace', timeout=15, **HIDDEN)
    if result.returncode:
        raise RuntimeError(result.stderr.strip() or result.stdout.strip())
    return result.stdout.strip()


def devices():
    try:
        serial = adb('-d', 'get-serialno')
    except RuntimeError as error:
        raise RuntimeError('请通过 USB 数据线连接一台手机，并在手机上允许 USB 调试。') from error
    if not serial:
        raise RuntimeError('未找到可用的 USB 调试设备。')
    return [serial]


def read_exact(sock, length):
    data = bytearray()
    while len(data) < length:
        part = sock.recv(length - len(data))
        if not part:
            raise ConnectionError('手机已关闭连接')
        data.extend(part)
    return bytes(data)


class Session(threading.Thread):
    def __init__(self, serial, on_frame, on_event, frame_rate=60, direct=True):
        super().__init__(name='wf-desktop-video', daemon=True)
        if frame_rate not in (30, 60):
            raise ValueError('投屏帧率仅支持 30 或 60')
        self.frame_rate = frame_rate
        self.direct = direct
        self.serial = serial
        self.on_frame = on_frame
        self.on_event = on_event
        self.stopped = threading.Event()
        self.outgoing = queue.Queue(maxsize=256)
        self.sockets = []
        self.ports = []
        self.last_error = None
        self.streaming = False
        self.video_failures = 0
        self.control_thread = None
        self.last_diagnostic = float('-inf')

    def device(self, *args):
        return adb('-s', self.serial, *args)

    def stop(self):
        self.stopped.set()
        for sock in tuple(self.sockets):
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass

    def _phone_diagnostic(self):
        # Capture only this app's transport tag before the phone's small log ring wraps.
        if time.monotonic() - self.last_diagnostic < 10:
            return
        self.last_diagnostic = time.monotonic()

        def collect():
            try:
                lines = self.device('logcat', '-d', '-t', '500', '-s', 'WarframeDesktop:W').splitlines()
                for line in lines[-16:]:
                    if 'WarframeDesktop' in line:
                        log.info('手机近期日志 · %s', line[:400])
            except Exception as error:
                log.info('无法获取手机连接日志 · %s', error)

        threading.Thread(target=collect, name='wf-connection-log', daemon=True).start()

    def _fail(self, reason):
        if not self.stopped.is_set():
            self.last_error = reason
            log.warning('连接中断 · %s', reason)
            self.stop()
            self.on_event('lost', reason)
            if self.streaming:
                self._phone_diagnostic()

    def send(self, command, first=0, second=0):
        if self.stopped.is_set():
            return
        packet = command if command in (b'S', b'E') else struct.pack('>cii', command, first, second)
        try:
            self.outgoing.put_nowait(packet)
        except queue.Full:
            self._fail('键鼠连接积压')

    def _forward(self, name):
        port = int(self.device('forward', 'tcp:0', f'localabstract:{name}'))
        self.ports.append(port)
        return port

    def _connect(self, port, handshake_size, attempts=45):
        for _ in range(attempts):
            if self.stopped.is_set():
                break
            sock = socket.socket()
            self.sockets.append(sock)
            sock.settimeout(1)
            try:
                sock.connect(('127.0.0.1', port))
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                # Direct video acknowledges the actual route after the encoder starts.
                if handshake_size == 12:
                    sock.settimeout(4)
                hello = read_exact(sock, handshake_size)
                if self.stopped.is_set():
                    raise ConnectionError('连接已取消')
                return sock, hello
            except OSError:
                self.sockets.remove(sock)
                sock.close()
                if attempts == 1:
                    raise
                self.stopped.wait(0.1)
        raise ConnectionError('无法连接手机端，请确认手机端已更新并启动游戏')

    def _controls(self, sock):
        try:
            while not self.stopped.is_set():
                try:
                    packet = self.outgoing.get(timeout=1)
                except queue.Empty:
                    packet = b'P'
                if self.stopped.is_set():
                    break
                sock.sendall(packet)
                if packet in (b'S', b'E'):
                    accepted = read_exact(sock, 1) == b'\x01'
                    if not self.stopped.is_set():
                        self.on_event('capture', (packet == b'S', accepted))
        except OSError as error:
            self._fail(f'键鼠连接断开 · {error}')

    def _video(self, display_id):
        port = self._forward('wf-mobile-video-v1')
        while not self.stopped.is_set():
            video = None
            try:
                video, hello = self._connect(port, 12, 1 if self.streaming else 45)
                self._decode(video, hello, display_id)
            except (OSError, av.FFmpegError) as error:
                if self.stopped.is_set():
                    return
                if not self.streaming or self.video_failures >= 3:
                    raise
                self.video_failures += 1
                log.warning('视频中断 · %s · 仅重连视频 %d/3', error, self.video_failures)
                self.on_event('video_retry', self.video_failures)
                self._phone_diagnostic()
            finally:
                if video is not None:
                    self.sockets.remove(video)
                    video.close()
            if self.video_failures:
                self.stopped.wait(0.15 * self.video_failures)

    def _decode(self, video, hello, display_id):
        magic, width, height = struct.unpack('>4sII', hello)
        if magic not in (b'WFV1', b'WFD1') or not (width and height):
            raise ConnectionError('投屏视频格式无效')
        video.settimeout(8)
        first = True
        started = time.monotonic()
        decoder = av.CodecContext.create('h264', 'r')
        decoder.thread_count = min(4, os.cpu_count() or 1)
        decoder.thread_type = 'SLICE'
        configuration = b''
        while not self.stopped.is_set():
            flags, length = struct.unpack('>QI', read_exact(video, 12))
            if flags == 0 and length == 0:
                if first and time.monotonic() - started > 8:
                    raise ConnectionError('等待首帧超时')
                continue
            if not 0 < length <= 32 * 1024 * 1024:
                raise ConnectionError('投屏数据长度无效')
            body = read_exact(video, length)
            if flags & (1 << 63):
                if not first:
                    log.info('视频流重新同步 · 收到编码参数')
                configuration = body
                continue
            frames = decoder.decode(av.Packet(configuration + body))
            for frame in frames:
                if first:
                    first = False
                    self.streaming = True
                    started = time.monotonic()
                    log.info('收到首帧 · 屏幕 %d · %s %d FPS · %dx%d', display_id,
                             '直连' if magic == b'WFD1' else '兼容', self.frame_rate, width, height)
                    self.on_event('ready', (display_id, width, height, magic == b'WFD1'))
                if self.video_failures and time.monotonic() - started >= 5:
                    self.video_failures = 0
                self.on_frame(frame)
            configuration = b''

    def run(self):
        try:
            if self.serial not in devices():
                raise ConnectionError('所选 USB 设备已断开，请刷新设备。')
            port = self._forward('wf-mobile-desktop-v1')
            control, hello = self._connect(port, 8)
            magic, display_id = struct.unpack('>4sI', hello)
            if magic != b'WFM1' or display_id == 0:
                raise ConnectionError('手机端返回的虚拟屏无效')
            control.settimeout(3)
            # Older phones default to 60 and don't acknowledge frame-rate requests.
            if self.direct or self.frame_rate == 30:
                control.sendall(struct.pack('>cii', b'F', self.frame_rate, int(self.direct)))
                try:
                    accepted = read_exact(control, 1)
                except OSError as error:
                    raise ConnectionError('手机未确认投屏设置，请更新手机端或选择兼容模式 60 帧') from error
                if accepted != b'\x01':
                    raise ConnectionError('手机端不支持当前投屏设置')
            self.control_thread = threading.Thread(target=self._controls, args=(control,), daemon=True)
            self.control_thread.start()
            self._video(display_id)
        except Exception as error:
            self._fail(f'{type(error).__name__} · {error}')
        finally:
            self.stop()
            for sock in self.sockets:
                sock.close()
            if self.control_thread is not None and self.control_thread.is_alive():
                self.control_thread.join()
            for port in self.ports:
                try:
                    self.device('forward', '--remove', f'tcp:{port}')
                except Exception:
                    pass
            if not self.last_error:
                log.info('用户断开连接')
            self.on_event('closed', self.last_error)
