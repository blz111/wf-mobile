package dev.wfassistant.mobile;

import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Locale;

/** Warframe rejects SOURCE_GAMEPAD key events from Android's anonymous injection device. */
final class RegisteredGamepad implements AutoCloseable {
    // Linux evdev codes mapped by Android's Generic.kl.
    private static final Map<Integer, Integer> CODES = Map.ofEntries(
            Map.entry(KeyEvent.KEYCODE_BUTTON_A, 304), Map.entry(KeyEvent.KEYCODE_BUTTON_B, 305),
            Map.entry(KeyEvent.KEYCODE_BUTTON_X, 307), Map.entry(KeyEvent.KEYCODE_BUTTON_Y, 308),
            Map.entry(KeyEvent.KEYCODE_BUTTON_L1, 310), Map.entry(KeyEvent.KEYCODE_BUTTON_R1, 311),
            Map.entry(KeyEvent.KEYCODE_BUTTON_L2, 312), Map.entry(KeyEvent.KEYCODE_BUTTON_R2, 313),
            Map.entry(KeyEvent.KEYCODE_BUTTON_SELECT, 314), Map.entry(KeyEvent.KEYCODE_BUTTON_START, 315),
            Map.entry(KeyEvent.KEYCODE_BUTTON_THUMBL, 317), Map.entry(KeyEvent.KEYCODE_BUTTON_THUMBR, 318),
            Map.entry(KeyEvent.KEYCODE_DPAD_UP, 103), Map.entry(KeyEvent.KEYCODE_DPAD_DOWN, 108),
            Map.entry(KeyEvent.KEYCODE_DPAD_LEFT, 105), Map.entry(KeyEvent.KEYCODE_DPAD_RIGHT, 106));
    private final Object manager;
    private final Method removeAssociation;
    private final Method associatedDisplay;
    private final String port;
    private final int displayId;
    private Process process;
    private int deviceId = -1;

    RegisteredGamepad(int displayId, String uniqueId) throws Exception {
        if (displayId <= 0 || uniqueId == null || uniqueId.isBlank()) throw new IOException("游戏虚拟屏无效");
        this.displayId = displayId;
        port = "uinput:" + displayId + ":1234:5678";
        Class<?> type = Class.forName("android.hardware.input.InputManagerGlobal");
        manager = type.getMethod("getInstance").invoke(null);
        removeAssociation = type.getMethod("removeUniqueIdAssociationByPort", String.class);
        associatedDisplay = InputDevice.class.getMethod("getAssociatedDisplayId");
        type.getMethod("addUniqueIdAssociationByPort", String.class, String.class).invoke(manager, port, uniqueId);
        try {
            process = new ProcessBuilder("/system/bin/uinput", "-").redirectErrorStream(true).start();
            String name = "WF Gamepad " + displayId;
            write(String.format(Locale.ROOT, """
                    {"id":%d,"command":"register","name":"%s","vid":1234,"pid":5678,"bus":"usb",
                     "configuration":[{"type":100,"data":[1,3]},{"type":101,"data":%s},{"type":103,"data":[0,1]}],
                     "abs_info":[{"code":0,"info":{"minimum":-32767,"maximum":32767}},
                                 {"code":1,"info":{"minimum":-32767,"maximum":32767}}]}
                    """, displayId, name, CODES.values()));
            // Consume uinput's initial registration timestamp before sending a real key.
            inject("0,0,0");
            long deadline = SystemClock.uptimeMillis() + 3000;
            while (process.isAlive() && SystemClock.uptimeMillis() < deadline) {
                for (int id : InputDevice.getDeviceIds()) {
                    InputDevice device = InputDevice.getDevice(id);
                    if (device != null && name.equals(device.getName()) && bound(device)) {
                        deviceId = id;
                        Thread.sleep(150);
                        return;
                    }
                }
                Thread.sleep(30);
            }
            throw new IOException("无法注册手柄到游戏虚拟屏 " + displayId);
        } catch (Exception error) {
            close();
            throw error;
        }
    }

    private boolean bound(InputDevice device) throws Exception {
        return device != null && device.supportsSource(InputDevice.SOURCE_GAMEPAD)
                && (int) associatedDisplay.invoke(device) == displayId;
    }

    void send(int key, boolean down) throws Exception {
        Integer code = CODES.get(key);
        if (code == null) throw new IOException("未知手柄按键 " + key);
        if (!process.isAlive() || !bound(InputDevice.getDevice(deviceId))) {
            throw new IOException("手柄与游戏虚拟屏已断开");
        }
        inject("1," + code + "," + (down ? 1 : 0) + ",0,0,0");
    }

    private void inject(String events) throws IOException {
        write("{\"id\":" + displayId + ",\"command\":\"inject\",\"events\":[" + events + "]}\n");
    }

    private void write(String command) throws IOException {
        OutputStream stream = process.getOutputStream();
        stream.write(command.getBytes(StandardCharsets.UTF_8));
        stream.flush();
    }

    @Override public void close() {
        if (process != null) process.destroy();
        try {
            removeAssociation.invoke(manager, port);
        } catch (Exception error) {
            Log.w("WarframeSurvival", "解除手柄屏幕绑定失败", error);
        }
    }
}
