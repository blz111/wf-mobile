package dev.wfassistant.mobile;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.Process;
import android.util.Log;
import android.view.Surface;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

final class DesktopVideo implements AutoCloseable {
    private static final String SOCKET = "wf-mobile-video-v1";
    private static final int MAGIC = 0x57465631; // WFV1
    private static final int DIRECT_MAGIC = 0x57464431; // WFD1, only for clients requesting direct output
    private final Predicate<Surface> route;
    private static final int BIT_RATE = 8_000_000;
    private static final String QTI_LOW_LATENCY = "vendor.qti-ext-enc-low-latency.enable";
    private final GpuPreview renderer;
    private final PowerManager power;
    private final LocalServerSocket server;
    private volatile boolean closed;
    private LocalSocket connection;

    DesktopVideo(GpuPreview renderer, PowerManager power, Predicate<Surface> route) throws IOException {
        this.renderer = renderer;
        this.power = power;
        this.route = route;
        server = new LocalServerSocket(SOCKET);
    }

    void start() {
        new Thread(this::listen, "wf-desktop-video").start();
    }

    private void listen() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        } catch (SecurityException error) {
            Log.w("WarframeDesktop", "Using default encoder drain priority", error);
        }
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
        PowerManager.WakeLock wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WarframeSurvival:DesktopVideo");
        wakeLock.acquire();
        try {
            int frameRate = renderer.desktopFrameRate;
            MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            Surface surface;
            try {
                surface = startEncoder(encoder, frameRate, true);
            } catch (RuntimeException error) {
                encoder.release();
                Log.w("WarframeDesktop", "Low latency setup failed, retrying standard AVC", error);
                encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                try {
                    surface = startEncoder(encoder, frameRate, false);
                } catch (RuntimeException failure) {
                    encoder.release();
                    throw failure;
                }
            }
            boolean direct = false;
            try {
                direct = renderer.directRequested && route.test(surface);
                if (!direct) renderer.attachEncoder(surface);
                output.writeInt(direct ? DIRECT_MAGIC : MAGIC);
                output.writeInt(width);
                output.writeInt(height);
                output.flush();
                Log.i("WarframeDesktop", "Video route=" + (direct ? "direct" : "preview") + " fps=" + frameRate);
                stream(output, encoder);
            } finally {
                try {
                    if (direct) route.test(null);
                    else renderer.detachEncoder(surface);
                } finally {
                    surface.release();
                    encoder.release();
                }
            }
        } finally {
            wakeLock.release();
        }
    }

    private static Surface startEncoder(MediaCodec encoder, int frameRate, boolean lowLatency) {
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,
                VirtualGameSession.WIDTH, VirtualGameSession.HEIGHT);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
        // Surface input may receive compositor updates faster than the game renders.
        format.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, frameRate);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        if (lowLatency) {
            format.setInteger(MediaFormat.KEY_PRIORITY, 0);
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, frameRate);
            format.setInteger(MediaFormat.KEY_LATENCY, 0);
            var capabilities = encoder.getCodecInfo().getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
            if (capabilities.getEncoderCapabilities().isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
                format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            }
            if (encoder.getSupportedVendorParameters().contains(QTI_LOW_LATENCY)) {
                format.setInteger(QTI_LOW_LATENCY, 1);
            }
        }
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface surface = encoder.createInputSurface();
        try {
            encoder.start();
            return surface;
        } catch (RuntimeException error) {
            surface.release();
            throw error;
        }
    }

    private void stream(DataOutputStream output, MediaCodec encoder) throws Exception {
        var packets = new VideoQueue();
        var connected = new AtomicBoolean(true);
        Thread writer = new Thread(() -> write(output, packets, connected), "wf-desktop-video-out");
        writer.start();
        try {
            var info = new MediaCodec.BufferInfo();
            while (!closed && connected.get()) {
                int index = encoder.dequeueOutputBuffer(info, 100_000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    packets.configure(codecConfiguration(encoder.getOutputFormat()));
                } else if (index >= 0) {
                    byte[] data = null;
                    try {
                        ByteBuffer buffer = encoder.getOutputBuffer(index);
                        if (buffer != null && info.size > 0) {
                            if (packets.waitingForKey() && (info.flags & (MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                                    | MediaCodec.BUFFER_FLAG_KEY_FRAME)) == 0) continue;
                            data = new byte[info.size];
                            buffer.position(info.offset);
                            buffer.get(data);
                        }
                    } finally {
                        encoder.releaseOutputBuffer(index, false);
                    }
                    if (data == null) continue;
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        packets.configure(data);
                    } else {
                        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        if (!packets.offer(info.presentationTimeUs, data, key)) {
                            Log.w("WarframeDesktop", "USB 视频发送积压，已清空队列并请求关键帧");
                            Bundle params = new Bundle();
                            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                            try {
                                encoder.setParameters(params);
                            } catch (IllegalArgumentException | IllegalStateException error) {
                                Log.w("WarframeDesktop", "请求关键帧失败，等待定期关键帧", error);
                            }
                        }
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

    private static void write(DataOutputStream output, VideoQueue packets,
                              AtomicBoolean connected) {
        try {
            while (connected.get()) {
                VideoQueue.Packet packet = packets.poll();
                if (packet != null && packet.configuration() != null && packet.configuration().length > 0) {
                    output.writeLong(Long.MIN_VALUE);
                    output.writeInt(packet.configuration().length);
                    output.write(packet.configuration());
                }
                output.writeLong(packet == null ? 0 : packet.timestamp());
                output.writeInt(packet == null ? 0 : packet.data().length);
                if (packet != null) output.write(packet.data());
                output.flush();
            }
        } catch (IOException error) {
            if (connected.getAndSet(false)) Log.w("WarframeDesktop", "USB 视频写入失败", error);
        } catch (InterruptedException error) {
            connected.set(false);
            Thread.currentThread().interrupt();
        }
    }

    @Override public synchronized void close() {
        closed = true;
        try {
            if (connection != null) connection.close();
        } catch (IOException error) {
            Log.w("WarframeDesktop", "Could not close video client", error);
        }
        DesktopControl.closeListener(server);
    }
}
