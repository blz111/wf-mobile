package dev.wfassistant.mobile;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

final class DesktopInput implements AutoCloseable {
    private static final String PREFIX = "android.hardware.input.";
    private static final Set<Integer> BUTTONS = Set.of(1, 2, 4, 8, 16);
    private final AutoCloseable mouse, keyboard;
    private final Event movement, button, scroll, key;
    private final RelativeMotion camera;
    private final Set<Integer> keysDown = new LinkedHashSet<>();
    private final Set<Integer> buttonsDown = new LinkedHashSet<>();

    DesktopInput(Object device, int displayId, int gameUid) throws Exception {
        mouse = create(device, "Mouse", displayId);
        AutoCloseable createdKeyboard = null;
        try {
            createdKeyboard = create(device, "Keyboard", displayId);
            movement = new Event(mouse, "MouseRelativeEvent", "sendRelativeEvent",
                    "setRelativeX", "setRelativeY", float.class);
            button = new Event(mouse, "MouseButtonEvent", "sendButtonEvent", "setButtonCode", "setAction", int.class);
            scroll = new Event(mouse, "MouseScrollEvent", "sendScrollEvent",
                    "setXAxisMovement", "setYAxisMovement", float.class);
            key = new Event(createdKeyboard, "KeyEvent", "sendKeyEvent", "setKeyCode", "setAction", int.class);
            Method getDeviceId = mouse.getClass().getMethod("getInputDeviceId");
            getDeviceId.setAccessible(true);
            int mouseId = (int) VirtualGameDisplay.invoke(getDeviceId, mouse);
            camera = new RelativeMotion(displayId, gameUid, mouseId);
            keyboard = createdKeyboard;
        } catch (Exception error) {
            if (createdKeyboard != null) try { createdKeyboard.close(); } catch (Exception close) { error.addSuppressed(close); }
            try { mouse.close(); } catch (Exception close) { error.addSuppressed(close); }
            throw error;
        }
    }

    private static AutoCloseable create(Object device, String kind, int displayId) throws Exception {
        Class<?> configType = Class.forName(PREFIX + "Virtual" + kind + "Config");
        Class<?> builderType = Class.forName(configType.getName() + "$Builder");
        Object builder = builderType.getConstructor().newInstance();
        builderType.getMethod("setInputDeviceName", String.class).invoke(builder, "WF Desktop " + kind);
        builderType.getMethod("setAssociatedDisplayId", int.class).invoke(builder, displayId);
        Object config = builderType.getMethod("build").invoke(builder);
        return (AutoCloseable) VirtualGameDisplay.invoke(
                device.getClass().getMethod("createVirtual" + kind, configType), device, config);
    }

    void send(int kind, int first, int second) throws Exception {
        switch (kind) {
            case 'M' -> {
                float dx = clamp(first, 32767), dy = clamp(second, 32767);
                movement.send(dx, dy);
                if (camera.needsRelativeEvent()) {
                    int buttonState = 0;
                    for (int held : buttonsDown) buttonState |= held;
                    camera.send(dx, dy, buttonState);
                }
            }
            case 'B' -> {
                if (BUTTONS.contains(first) && (second == 11 || second == 12)) {
                    sendButton(first, second == 11);
                }
            }
            case 'W' -> scroll.send(clamp(first / 120f, 1), clamp(second / 120f, 1));
            case 'K' -> {
                if (first > 0 && first <= KeyEvent.getMaxKeyCode() && (second == 0 || second == 1)) {
                    sendKey(first, second == 0);
                }
            }
            default -> throw new IllegalArgumentException("未知桌面输入类型");
        }
    }

    void sendKey(int code, boolean down) throws Exception {
        sendHeld(key, keysDown, code, down, KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP);
    }

    void sendButton(int code, boolean down) throws Exception {
        sendHeld(button, buttonsDown, code, down, MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE);
    }

    private static void sendHeld(Event event, Set<Integer> held, int code, boolean down, int press, int release)
            throws Exception {
        if (down == held.contains(code)) return;
        if (!event.send(code, down ? press : release)) throw new IOException("系统拒绝键鼠输入 · " + code);
        if (down) held.add(code);
        else held.remove(code);
    }

    private static float clamp(float value, float limit) {
        return Math.max(-limit, Math.min(limit, value));
    }

    @Override public void close() throws Exception {
        try {
            releaseHeld();
        } catch (IOException error) {
            android.util.Log.w("WarframeDesktop", "Could not release desktop input", error);
        } finally {
            try {
                keyboard.close();
            } finally {
                mouse.close();
            }
        }
    }

    void releaseHeld() throws IOException {
        IOException failure = new IOException("释放键鼠输入失败");
        for (int code : List.copyOf(keysDown)) {
            try { sendKey(code, false); } catch (Exception error) { failure.addSuppressed(error); }
        }
        for (int code : List.copyOf(buttonsDown)) {
            try { sendButton(code, false); } catch (Exception error) { failure.addSuppressed(error); }
        }
        if (failure.getSuppressed().length > 0) throw failure;
    }

    private static final class RelativeMotion {
        private final Object manager;
        private final Method setDisplayId, inject;
        private final int displayId, targetUid, deviceId;
        private final MotionEvent.PointerProperties[] pointers = {new MotionEvent.PointerProperties()};
        private final MotionEvent.PointerCoords[] positions = {new MotionEvent.PointerCoords()};

        RelativeMotion(int displayId, int targetUid, int deviceId) throws Exception {
            this.displayId = displayId;
            this.targetUid = targetUid;
            this.deviceId = deviceId;
            pointers[0].id = 0;
            pointers[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
            Class<?> type = Class.forName(PREFIX + "InputManagerGlobal");
            manager = type.getMethod("getInstance").invoke(null);
            setDisplayId = InputEvent.class.getMethod("setDisplayId", int.class);
            inject = type.getMethod("injectInputEvent", InputEvent.class, int.class, int.class);
        }

        boolean needsRelativeEvent() {
            InputDevice device = InputDevice.getDevice(deviceId);
            return device == null || !device.supportsSource(InputDevice.SOURCE_MOUSE_RELATIVE);
        }

        void send(float dx, float dy, int buttons) throws Exception {
            MotionEvent.PointerCoords coords = positions[0];
            coords.x = dx;
            coords.y = dy;
            coords.setAxisValue(MotionEvent.AXIS_RELATIVE_X, dx);
            coords.setAxisValue(MotionEvent.AXIS_RELATIVE_Y, dy);
            long now = SystemClock.uptimeMillis();
            MotionEvent event = MotionEvent.obtain(now, now, MotionEvent.ACTION_MOVE, 1,
                    pointers, positions, 0, buttons, 1, 1, deviceId, 0, InputDevice.SOURCE_MOUSE_RELATIVE, 0);
            try {
                setDisplayId.invoke(event, displayId);
                VirtualGameDisplay.invoke(inject, manager, event, 1, targetUid);
            } finally {
                event.recycle();
            }
        }
    }

    private static final class Event {
        private final Object device;
        private final java.lang.reflect.Constructor<?> builder;
        private final Method first, second, build, send;

        Event(Object device, String type, String sender, String setFirst, String setSecond, Class<?> valueType)
                throws ReflectiveOperationException {
            this.device = device;
            Class<?> eventType = Class.forName(PREFIX + "Virtual" + type);
            Class<?> builderType = Class.forName(eventType.getName() + "$Builder");
            builder = builderType.getConstructor();
            first = builderType.getMethod(setFirst, valueType);
            second = builderType.getMethod(setSecond, valueType);
            build = builderType.getMethod("build");
            send = device.getClass().getMethod(sender, eventType);
        }

        boolean send(Object a, Object b) throws Exception {
            Object event = builder.newInstance();
            first.invoke(event, a);
            second.invoke(event, b);
            return !Boolean.FALSE.equals(VirtualGameDisplay.invoke(send, device, build.invoke(event)));
        }
    }
}
