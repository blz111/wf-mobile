from __future__ import annotations

import os
import queue
import shutil
import socket
import struct
import subprocess
import threading
from pathlib import Path

import av


ROOT = Path(__file__).resolve().parent
HIDDEN = {'creationflags': subprocess.CREATE_NO_WINDOW} if os.name == 'nt' else {}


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
    def __init__(self, serial, on_frame, on_event, frame_rate=60):
        super().__init__(name='wf-desktop-video', daemon=True)
        if frame_rate not in (30, 60):
            raise ValueError('投屏帧率仅支持 30 或 60')
        self.frame_rate = frame_rate
        self.serial = serial
        self.on_frame = on_frame
        self.on_event = on_event
        self.stopped = threading.Event()
        self.outgoing = queue.Queue(maxsize=256)
        self.sockets = []
        self.ports = []

    def device(self, *args):
        return adb('-s', self.serial, *args)

    def stop(self):
        self.stopped.set()
        for sock in tuple(self.sockets):
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass

    def send(self, command, first=0, second=0):
        if self.stopped.is_set():
            return
        packet = command if command in (b'S', b'E') else struct.pack('>cii', command, first, second)
        try:
            self.outgoing.put_nowait(packet)
        except queue.Full:
            self.on_event('error', '键鼠连接积压，已断开')
            self.stop()

    def _forward(self, name):
        port = int(self.device('forward', 'tcp:0', f'localabstract:{name}'))
        self.ports.append(port)
        return port

    def _connect(self, port, handshake_size):
        for _ in range(45):
            if self.stopped.is_set():
                break
            sock = socket.socket()
            sock.settimeout(1)
            try:
                sock.connect(('127.0.0.1', port))
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                hello = read_exact(sock, handshake_size)
                if self.stopped.is_set():
                    raise ConnectionError('连接已取消')
                self.sockets.append(sock)
                return sock, hello
            except OSError:
                sock.close()
                self.stopped.wait(0.1)
        raise ConnectionError('无法连接手机端，请确认手机端已更新并启动游戏')

    def _controls(self, sock):
        try:
            while not self.stopped.is_set():
                try:
                    packet = self.outgoing.get(timeout=1)
                except queue.Empty:
                    packet = b'P'
                sock.sendall(packet)
                if packet in (b'S', b'E'):
                    accepted = read_exact(sock, 1) == b'\x01'
                    self.on_event('capture', (packet == b'S', accepted))
        except OSError as error:
            if not self.stopped.is_set():
                self.on_event('error', f'键鼠连接断开 · {error}')
                self.stop()

    def _video(self, display_id):
        port = self._forward('wf-mobile-video-v1')
        video, hello = self._connect(port, 12)
        magic, width, height = struct.unpack('>4sII', hello)
        if magic != b'WFV1' or not (width and height):
            raise ConnectionError('投屏视频格式无效')
        video.settimeout(8)
        self.on_event('ready', (display_id, width, height))
        decoder = av.CodecContext.create('h264', 'r')
        decoder.thread_count = min(4, os.cpu_count() or 1)
        decoder.thread_type = 'SLICE'
        configuration = b''
        while not self.stopped.is_set():
            flags, length = struct.unpack('>QI', read_exact(video, 12))
            if flags == 0 and length == 0:
                continue
            if not 0 < length <= 32 * 1024 * 1024:
                raise ConnectionError('投屏数据长度无效')
            body = read_exact(video, length)
            if flags & (1 << 63):
                configuration = body
                continue
            frames = decoder.decode(av.Packet(configuration + body))
            for frame in frames:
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
            if self.frame_rate == 30:
                control.sendall(struct.pack('>cii', b'F', self.frame_rate, 0))
                try:
                    accepted = read_exact(control, 1)
                except OSError as error:
                    raise ConnectionError('手机未确认 30 帧模式，请更新手机端后重连') from error
                if accepted != b'\x01':
                    raise ConnectionError('手机端不支持 30 帧模式')
            threading.Thread(target=self._controls, args=(control,), daemon=True).start()
            self._video(display_id)
        except Exception as error:
            if not self.stopped.is_set():
                self.on_event('error', str(error))
        finally:
            self.stop()
            for sock in self.sockets:
                sock.close()
            for port in self.ports:
                try:
                    self.device('forward', '--remove', f'tcp:{port}')
                except Exception:
                    pass
            self.on_event('closed', None)
