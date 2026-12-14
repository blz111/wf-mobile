package dev.wfassistant.mobile;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.function.Predicate;

final class DesktopControl implements AutoCloseable {
    private static final String SOCKET = "wf-mobile-desktop-v1";
    private static final int HANDSHAKE = 0x57464d31; // WFM1
    private final VirtualGameDisplay display;
    private final GpuPreview renderer;
    private final int gameUid;
    private final LocalServerSocket server;
    private final Predicate<Boolean> takeover;
    private volatile boolean closed;
    private LocalSocket connection;

    DesktopControl(VirtualGameDisplay display, int gameUid, GpuPreview renderer, Predicate<Boolean> takeover) throws IOException {
        this.display = display;
        this.renderer = renderer;
        this.gameUid = gameUid;
        this.takeover = takeover;
        server = new LocalServerSocket(SOCKET);
    }

    void start() {
        new Thread(this::listen, "wf-desktop-control").start();
    }

    private void listen() {
        while (!closed) {
            try (LocalSocket client = server.accept()) {
                synchronized (this) {
                    if (closed) return;
                    connection = client;
                }
                int uid = client.getPeerCredentials().getUid();
                if (uid == VirtualGameSession.SHELL_UID || uid == 0) serve(client);
            } catch (Exception error) {
                if (!closed) Log.w("WarframeDesktop", "Desktop connection ended", error);
            } finally {
                synchronized (this) { connection = null; }
            }
        }
    }

    private void serve(LocalSocket client) throws Exception {
        client.setSoTimeout(6_000);
        var reader = new DataInputStream(new BufferedInputStream(client.getInputStream()));
        var writer = new DataOutputStream(client.getOutputStream());
        writer.writeInt(HANDSHAKE);
        writer.writeInt(display.display().getDisplay().getDisplayId());
        DesktopInput input = null;
        try {
            int command;
            while ((command = reader.read()) >= 0) {
                if (command == 'S') {
                    if (input == null && takeover.test(true)) {
                        try {
                            input = display.openDesktopInput(gameUid);
                        } catch (Exception error) {
                            takeover.test(false);
                            Log.w("WarframeDesktop", "Could not open native input", error);
                        }
                    }
                    writer.writeBoolean(input != null);
                } else if (command == 'E') {
                    if (input != null) {
                        DesktopInput previous = input;
                        input = null;
                        stopInput(previous);
                    }
                    writer.writeBoolean(true);
                } else if (command != 'P') {
                    int first = reader.readInt(), second = reader.readInt();
                    if (command == 'F') {
                        boolean valid = first == 30 || first == 60;
                        if (valid) {
                            renderer.desktopFrameRate = first;
                            renderer.directRequested = second == 1;
                        }
                        writer.writeBoolean(valid);
                    } else if (input != null) {
                        input.send(command, first, second);
                    }
                }
            }
        } finally {
            renderer.directRequested = false;
            renderer.desktopFrameRate = 60;
            if (input != null) stopInput(input);
        }
    }

    private void stopInput(DesktopInput input) throws Exception {
        try {
            input.close();
        } finally {
            takeover.test(false);
        }
    }

    @Override public synchronized void close() {
        closed = true;
        try {
            if (connection != null) connection.close();
        } catch (IOException error) {
            Log.w("WarframeDesktop", "Could not close desktop client", error);
        }
        closeListener(server);
    }

    static void closeListener(LocalServerSocket listener) {
        // A blocked accept() can keep the abstract socket bound after close().
        try {
            Os.shutdown(listener.getFileDescriptor(), OsConstants.SHUT_RDWR);
        } catch (ErrnoException error) {
            Log.w("WarframeDesktop", "Could not wake desktop listener", error);
        }
        try {
            listener.close();
        } catch (IOException error) {
            Log.w("WarframeDesktop", "Could not close desktop listener", error);
        }
    }
}
