"""Windows foreground relative mouse input, with cursor-displacement fallback."""
import ctypes
from ctypes import wintypes
import sys
import time
import threading

from PySide6.QtCore import QAbstractNativeEventFilter, Qt
from PySide6.QtGui import QCursor
from PySide6.QtWidgets import QApplication


class RawInputDevice(ctypes.Structure):
    _fields_ = [('usage_page', wintypes.USHORT), ('usage', wintypes.USHORT),
                ('flags', wintypes.DWORD), ('target', wintypes.HWND)]


class RawInputHeader(ctypes.Structure):
    _fields_ = [('kind', wintypes.DWORD), ('size', wintypes.DWORD),
                ('device', wintypes.HANDLE), ('wparam', ctypes.c_size_t)]


class RawMouse(ctypes.Structure):
    # ulButtons represents the ULONG-aligned union of button flags and data.
    _fields_ = [('flags', wintypes.USHORT), ('buttons', wintypes.ULONG),
                ('raw_buttons', wintypes.ULONG), ('dx', wintypes.LONG),
                ('dy', wintypes.LONG), ('extra', wintypes.ULONG)]


def relative_delta(payload):
    header_size = ctypes.sizeof(RawInputHeader)
    if len(payload) < header_size + ctypes.sizeof(RawMouse):
        return None
    header = RawInputHeader.from_buffer_copy(payload)
    if header.kind != 0 or header.size > len(payload) or header.size < header_size + ctypes.sizeof(RawMouse):
        return None
    mouse = RawMouse.from_buffer_copy(payload, header_size)
    if mouse.flags & 0x01:  # MOUSE_MOVE_ABSOLUTE (tablets, some remote sessions)
        return None
    return mouse.dx, mouse.dy


def windows_api():
    if sys.platform != 'win32':
        raise RuntimeError('鼠标锁定目前只支持 Windows。')
    api = ctypes.WinDLL('user32', use_last_error=True)
    api.RegisterRawInputDevices.argtypes = [ctypes.POINTER(RawInputDevice), wintypes.UINT, wintypes.UINT]
    api.RegisterRawInputDevices.restype = wintypes.BOOL
    api.GetRawInputData.argtypes = [wintypes.HANDLE, wintypes.UINT, ctypes.c_void_p,
                                    ctypes.POINTER(wintypes.UINT), wintypes.UINT]
    api.GetRawInputData.restype = wintypes.UINT
    api.GetForegroundWindow.restype = wintypes.HWND
    api.GetCursorPos.argtypes = [ctypes.POINTER(wintypes.POINT)]
    api.GetCursorPos.restype = wintypes.BOOL
    api.SetCursorPos.argtypes = [ctypes.c_int, ctypes.c_int]
    api.SetCursorPos.restype = wintypes.BOOL
    api.GetClientRect.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.RECT)]
    api.GetClientRect.restype = wintypes.BOOL
    api.ClientToScreen.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.POINT)]
    api.ClientToScreen.restype = wintypes.BOOL
    api.ClipCursor.argtypes = [ctypes.POINTER(wintypes.RECT)]
    api.ClipCursor.restype = wintypes.BOOL
    api.CreateWindowExW.argtypes = [wintypes.DWORD, wintypes.LPCWSTR, wintypes.LPCWSTR,
                                    wintypes.DWORD, *([ctypes.c_int] * 4), wintypes.HWND,
                                    wintypes.HMENU, wintypes.HINSTANCE, ctypes.c_void_p]
    api.CreateWindowExW.restype = wintypes.HWND
    api.DestroyWindow.argtypes = [wintypes.HWND]
    api.GetRawInputBuffer.argtypes = [ctypes.c_void_p, ctypes.POINTER(wintypes.UINT), wintypes.UINT]
    api.GetRawInputBuffer.restype = wintypes.UINT
    api.MsgWaitForMultipleObjectsEx.argtypes = [wintypes.DWORD, ctypes.POINTER(wintypes.HANDLE),
                                                wintypes.DWORD, wintypes.DWORD, wintypes.DWORD]
    api.MsgWaitForMultipleObjectsEx.restype = wintypes.DWORD
    return api


def buffered_delta(buffer, count):
    # NEXTRAWINPUTBLOCK aligns each variable-length record to a native word.
    header_size = ctypes.sizeof(RawInputHeader)
    offset = dx = dy = 0
    for _ in range(count):
        header = RawInputHeader.from_buffer(buffer, offset)
        end = offset + header.size
        if header.size < header_size or end > len(buffer):
            raise ValueError('鼠标输入包长度异常')
        if header.kind == 0 and header.size >= header_size + ctypes.sizeof(RawMouse):
            mouse = RawMouse.from_buffer(buffer, offset + header_size)
            if not mouse.flags & 1:
                dx += mouse.dx
                dy += mouse.dy
        offset = (end + 7) & ~7
    return dx, dy


class RawMouseCapture(QAbstractNativeEventFilter):
    def __init__(self, on_motion, on_error, api=None):
        super().__init__()
        self.on_motion = on_motion
        self.on_error = on_error
        self.api = api
        self.sampler = None
        self.stopping = threading.Event()
        self.active = False
        self.registered = False
        self.installed = False
        self.hidden = False
        self.clipped = False
        self.saved_cursor = None
        self.center = None
        self.last_raw_motion = float('-inf')

    def register(self, hwnd):
        # Flags=0: only foreground input; retain normal Qt keyboard/mouse events.
        device = RawInputDevice(1, 2, 0, hwnd)
        if not self.api.RegisterRawInputDevices(ctypes.byref(device), 1, ctypes.sizeof(device)):
            raise OSError(ctypes.get_last_error(), '无法注册鼠标原始输入')
        self.registered = True

    def start(self, hwnd, mode):
        if self.active:
            return
        if self.api is None:
            self.api = windows_api()
        try:
            if mode == 'raw':
                try:
                    self.register(hwnd)
                except OSError:
                    # Keep the original cursor fallback if registration fails.
                    pass
            position = wintypes.POINT()
            if not self.api.GetCursorPos(ctypes.byref(position)):
                raise OSError(ctypes.get_last_error(), '无法读取鼠标位置')
            self.saved_cursor = (position.x, position.y)
            area = wintypes.RECT()
            if not self.api.GetClientRect(hwnd, ctypes.byref(area)):
                raise OSError(ctypes.get_last_error(), '无法读取窗口区域')
            center = wintypes.POINT((area.left + area.right) // 2, (area.top + area.bottom) // 2)
            if not self.api.ClientToScreen(hwnd, ctypes.byref(center)):
                raise OSError(ctypes.get_last_error(), '无法确定鼠标锁定位置')
            # Leave room for cursor movement when the device supplies no relative Raw Input.
            dx = min(240, max(0, (area.right - area.left - 1) // 2))
            dy = min(240, max(0, (area.bottom - area.top - 1) // 2))
            if mode == 'event':
                # Relative input doesn't require cursor warping or a polling fallback.
                dx = dy = 0
            bounds = wintypes.RECT(center.x - dx, center.y - dy, center.x + dx + 1, center.y + dy + 1)
            if not self.api.ClipCursor(ctypes.byref(bounds)):
                raise OSError(ctypes.get_last_error(), '无法锁定鼠标')
            self.clipped = True
            self.center = center.x, center.y
            if not self.api.SetCursorPos(*self.center):
                raise OSError(ctypes.get_last_error(), '无法将鼠标置于窗口中心')
            if self.registered:
                QApplication.instance().installNativeEventFilter(self)
                self.installed = True
            QApplication.setOverrideCursor(QCursor(Qt.CursorShape.BlankCursor))
            self.hidden = True
            self.active = True
            if not self.registered:
                self.stopping.clear()
                if mode == 'event':
                    self.start_error = None
                    ready = threading.Event()
                    self.sampler = threading.Thread(target=self._events, args=(hwnd, ready),
                                                    name='wf-mouse-events', daemon=True)
                else:
                    self.sampler = threading.Thread(target=self._sample, args=(hwnd,), daemon=True)
                self.sampler.start()
                if mode == 'event':
                    ready.wait()
                    if self.start_error:
                        raise self.start_error
        except Exception:
            self.stop()
            raise

    def _events(self, hwnd, ready):
        api = self.api
        window = None
        try:
            if ctypes.sizeof(ctypes.c_void_p) != 8:
                raise RuntimeError('低延迟模式需要 64 位 Python')
            # HWND_MESSAGE on this thread keeps WM_INPUT out of the Qt event loop.
            window = api.CreateWindowExW(0, 'STATIC', None, 0, 0, 0, 0, 0, -3, None, None, None)
            if not window:
                raise ctypes.WinError(ctypes.get_last_error())
            self.register(window)
            buffer = ctypes.create_string_buffer(32768)
            size = wintypes.UINT()
            ready.set()
            while not self.stopping.is_set():
                # QS_RAWINPUT, MWMO_INPUTAVAILABLE. Timeout only checks for shutdown.
                result = api.MsgWaitForMultipleObjectsEx(0, None, 25, 0x0400, 4)
                if result == 258:  # WAIT_TIMEOUT
                    continue
                if result == 0xffffffff:
                    raise ctypes.WinError(ctypes.get_last_error())
                size.value = len(buffer)
                count = api.GetRawInputBuffer(buffer, ctypes.byref(size), ctypes.sizeof(RawInputHeader))
                if count == 0xffffffff:
                    raise ctypes.WinError(ctypes.get_last_error())
                dx, dy = buffered_delta(buffer, count)
                if (dx or dy) and not self.stopping.is_set() and api.GetForegroundWindow() == hwnd:
                    self.on_motion(dx, dy)
        except Exception as error:
            if not ready.is_set():
                self.start_error = error
            elif not self.stopping.is_set():
                self.on_error(str(error))
        finally:
            ready.set()
            self.unregister()
            if window:
                api.DestroyWindow(window)

    def _sample(self, hwnd):
        # WM_TIMER can be delayed by mouse traffic and painting. Never touch Qt here.
        # Python 3.11+ uses a high-resolution waitable timer for sleep on Windows.
        while not self.stopping.is_set():
            time.sleep(.004)
            if self.stopping.is_set() or self.api.GetForegroundWindow() != hwnd:
                return
            self.poll_position()

    def stop(self):
        self.active = False
        self.stopping.set()
        if self.sampler is not None and self.sampler.is_alive():
            self.sampler.join()
        self.sampler = None
        self.center = None
        self.last_raw_motion = float('-inf')
        if self.installed:
            QApplication.instance().removeNativeEventFilter(self)
            self.installed = False
        if self.clipped:
            self.api.ClipCursor(None)
            self.clipped = False
        self.unregister()
        if self.saved_cursor is not None:
            self.api.SetCursorPos(*self.saved_cursor)
            self.saved_cursor = None
        if self.hidden:
            QApplication.restoreOverrideCursor()
            self.hidden = False

    def unregister(self):
        if self.registered:
            device = RawInputDevice(1, 2, 1, None)  # RIDEV_REMOVE requires NULL target
            self.api.RegisterRawInputDevices(ctypes.byref(device), 1, ctypes.sizeof(device))
            self.registered = False

    def poll_position(self):
        if not self.active or self.center is None:
            return
        position = wintypes.POINT()
        if not self.api.GetCursorPos(ctypes.byref(position)):
            return
        x, y = self.center
        dx, dy = position.x - x, position.y - y
        if (dx or dy) and self.api.SetCursorPos(x, y):
            if time.monotonic() - self.last_raw_motion > .075:
                self.on_motion(dx, dy)

    def nativeEventFilter(self, event_type, message):
        if not self.active:
            return False, 0
        msg = wintypes.MSG.from_address(int(message))
        if msg.message != 0x00FF:  # WM_INPUT
            return False, 0
        size = wintypes.UINT()
        header_size = ctypes.sizeof(RawInputHeader)
        result = self.api.GetRawInputData(msg.lParam, 0x10000003, None, ctypes.byref(size), header_size)
        if result == 0xFFFFFFFF or not header_size <= size.value <= 65536:
            return False, 0
        buffer = ctypes.create_string_buffer(size.value)
        copied = self.api.GetRawInputData(msg.lParam, 0x10000003, buffer, ctypes.byref(size), header_size)
        if copied != 0xFFFFFFFF:
            delta = relative_delta(buffer.raw[:copied])
            if delta and any(delta):
                self.last_raw_motion = time.monotonic()
                self.on_motion(*delta)
        # Allow Qt/DefWindowProc to perform foreground WM_INPUT cleanup.
        return False, 0
