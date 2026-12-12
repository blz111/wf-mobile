package dev.wfassistant.mobile;

import android.util.Log;
import android.view.KeyEvent;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

/** Optional Android 17 controller. Hats and both sticks share one complete motion report. */
final class NativeGamepad implements AutoCloseable {
    private static final String PREFIX = "android.hardware.input.";
    private final AutoCloseable device;
    private final DesktopInput.Event buttons;
    private final Object axes;
    private final Method motion;
    private final Set<Integer> directions = new HashSet<>();

    NativeGamepad(int displayId) throws Exception {
        if (displayId <= 0) throw new IOException("游戏虚拟屏无效");
        Class<?> manager = Class.forName(PREFIX + "InputManagerGlobal");
        Class<?> type = Class.forName(PREFIX + "VirtualGamepadConfig");
        Object config = type.getConstructor().newInstance();
        type.getField("associatedDisplayId").setInt(config, displayId);
        type.getField("name").set(config, "WF Native Gamepad");
        type.getField("registerTriggerAxes").setBoolean(config, false);
        device = (AutoCloseable) VirtualGameDisplay.invoke(manager.getMethod("createVirtualGamepad", type),
                manager.getMethod("getInstance").invoke(null), config);
        if (device == null) throw new IOException("系统未创建虚拟手柄");
        try {
            buttons = new DesktopInput.Event(device, "KeyEvent", "sendKeyEvent", "setKeyCode", "setAction", int.class);
            Class<?> event = Class.forName(PREFIX + "VirtualGamepadMotionEvent");
            axes = event.getConstructor().newInstance();
            motion = device.getClass().getMethod("sendMotionEvent", event);
            // Unregistered trigger axes must be absent, even when both buttons are released.
            axis("lTrigger", Float.NaN);
            axis("rTrigger", Float.NaN);
            move(0, 0, 0, 0);
        } catch (Exception error) {
            close();
            throw error;
        }
    }

    void send(int code, boolean pressed) throws Exception {
        if (code >= KeyEvent.KEYCODE_DPAD_UP && code <= KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (pressed) directions.add(code); else directions.remove(code);
            axis("hatX", held(KeyEvent.KEYCODE_DPAD_RIGHT) - held(KeyEvent.KEYCODE_DPAD_LEFT));
            axis("hatY", held(KeyEvent.KEYCODE_DPAD_DOWN) - held(KeyEvent.KEYCODE_DPAD_UP));
            sendMotion();
        } else if (!buttons.send(code, pressed ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP)) {
            throw new IOException("系统拒绝原生手柄按键");
        }
    }

    void move(float x, float y, float z, float rz) throws Exception {
        axis("x", x);
        axis("y", y);
        axis("z", z);
        axis("rz", rz);
        sendMotion();
    }

    private int held(int code) { return directions.contains(code) ? 1 : 0; }

    private void axis(String name, float value) throws Exception {
        axes.getClass().getField(name).setFloat(axes, value);
    }

    private void sendMotion() throws Exception {
        axes.getClass().getField("eventTimeNanos").setLong(axes, System.nanoTime());
        VirtualGameDisplay.invoke(motion, device, axes);
    }

    @Override public void close() {
        try { device.close(); }
        catch (Exception error) { Log.w("WarframeSurvival", "关闭原生手柄失败", error); }
    }
}
