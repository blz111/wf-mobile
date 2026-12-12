package dev.wfassistant.mobile;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.PowerManager;
import android.util.Log;
import android.view.Surface;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

final class DesktopVideo implements AutoCloseable {
    private static final String SOCKET = "wf-mobile-video-v1";
    private static final int MAGIC = 0x57465631; // WFV1
    private static final int BIT_RATE = 8_000_000;
    private final GpuPreview renderer;
    private final PowerManager power;
    private final LocalServerSocket server;
    private volatile boolean closed;
    private LocalSocket connection;

    DesktopVideo(GpuPreview renderer, PowerManager power) throws IOException {
        this.renderer = renderer;
        this.power = power;
        server = new LocalServerSocket(SOCKET);
    }

    void start() {
        new Thread(this::listen, "wf-desktop-video").start();
    }

    private void listen() {
        while (!closed) {
            try (LocalSocket client = server.accept()) {
                synchronized (this) {
                    if (closed) return;
                    connection = client;
                }
                int uid = client.getPeerCredentials().getUid();
                if (uid == VirtualGameSession.SHELL_UID || uid == 0) encode(client);
            } catch (Exception error) {
                if (!closed) Log.w("WarframeDesktop", "Desktop video session ended", error);
            } finally {
                synchronized (this) { connection = null; }
            }
        }
    }

    private void encode(LocalSocket client) throws Exception {
        int width = VirtualGameSession.WIDTH, height = VirtualGameSession.HEIGHT;
        var output = new DataOutputStream(new BufferedOutputStream(client.getOutputStream()));
        output.writeInt(MAGIC);
        output.writeInt(width);
        output.writeInt(height);
        output.flush();
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        PowerManager.WakeLock wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WarframeSurvival:DesktopVideo");
        wakeLock.acquire();
        try {
            MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            try {
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                Surface surface = encoder.createInputSurface();
                try {
                    encoder.start();
                    renderer.attachEncoder(surface);
                    stream(output, encoder);
                } finally {
                    try {
                        renderer.detachEncoder(surface);
                    } finally {
                        surface.release();
                    }
                }
            } finally {
                encoder.release();
            }
        } finally {
            wakeLock.release();
        }
    }

    private void stream(DataOutputStream output, MediaCodec encoder) throws Exception {
        var packets = new ArrayBlockingQueue<Packet>(6);
        var connected = new AtomicBoolean(true);
        Thread writer = new Thread(() -> write(output, packets, connected), "wf-desktop-video-out");
        writer.start();
        try {
            var info = new MediaCodec.BufferInfo();
            byte[] configuration = null;
            boolean configurationSent = false;
            while (!closed && connected.get()) {
                int index = encoder.dequeueOutputBuffer(info, 100_000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    configuration = codecConfiguration(encoder.getOutputFormat());
                    configurationSent = false;
                } else if (index >= 0) {
                    byte[] data = null;
                    try {
                        ByteBuffer buffer = encoder.getOutputBuffer(index);
                        if (buffer != null && info.size > 0) {
                            data = new byte[info.size];
                            buffer.position(info.offset);
                            buffer.get(data);
                        }
                    } finally {
                        encoder.releaseOutputBuffer(index, false);
                    }
                    if (data == null) continue;
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        configuration = data;
                        configurationSent = false;
                    } else {
                        if (!configurationSent && configuration != null && configuration.length > 0) {
                            offer(packets, new Packet(Long.MIN_VALUE, configuration));
                            configurationSent = true;
                        }
                        offer(packets, new Packet(info.presentationTimeUs, data));
                    }
                }
            }
        } finally {
            connected.set(false);
            writer.interrupt();
        }
    }

    private static byte[] codecConfiguration(MediaFormat format) throws IOException {
        var data = new ByteArrayOutputStream();
        for (String key : new String[]{"csd-0", "csd-1"}) {
            ByteBuffer buffer = format.getByteBuffer(key);
            if (buffer == null) continue;
            byte[] bytes = new byte[buffer.remaining()];
            buffer.duplicate().get(bytes);
            data.write(bytes);
        }
        return data.toByteArray();
    }

    private static void offer(ArrayBlockingQueue<Packet> packets, Packet packet) throws IOException {
        if (!packets.offer(packet)) throw new IOException("USB 视频发送积压");
    }

    private static void write(DataOutputStream output, ArrayBlockingQueue<Packet> packets,
                              AtomicBoolean connected) {
        try {
            while (connected.get()) {
                Packet packet = packets.poll(1, TimeUnit.SECONDS);
                output.writeLong(packet == null ? 0 : packet.timestamp());
                output.writeInt(packet == null ? 0 : packet.data().length);
                if (packet != null) output.write(packet.data());
                output.flush();
            }
        } catch (IOException | InterruptedException error) {
            connected.set(false);
        }
    }

    private record Packet(long timestamp, byte[] data) {}

    @Override public synchronized void close() {
        closed = true;
        try {
            if (connection != null) connection.close();
        } catch (IOException error) {
            Log.w("WarframeDesktop", "Could not close video client", error);
        }
        try {
            server.close();
        } catch (IOException error) {
            Log.w("WarframeDesktop", "Could not close video listener", error);
        }
    }
}
