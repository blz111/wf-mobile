package dev.wfassistant.mobile;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.PowerManager;
import android.os.Process;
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
    private static final String QTI_LOW_LATENCY = "vendor.qti-ext-enc-low-latency.enable";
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
        output.writeInt(MAGIC);
        output.writeInt(width);
        output.writeInt(height);
        output.flush();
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
            try {
                renderer.attachEncoder(surface);
                stream(output, encoder);
            } finally {
                try {
                    renderer.detachEncoder(surface);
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
        Log.i("WarframeDesktop", "Starting " + encoder.getName() + " with " + format);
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
        var packets = new ArrayBlockingQueue<Packet>(6);
        var connected = new AtomicBoolean(true);
        Thread writer = new Thread(() -> write(output, packets, connected), "wf-desktop-video-out");
        writer.start();
        try {
            var info = new MediaCodec.BufferInfo();
            byte[] configuration = null;
            boolean configurationSent = false;
            long start = System.nanoTime(), previousInput = renderer.totalFrames();
            long previousEncoded = 0, maxGap = 0, maxGapPts = 0, lastPts = 0;
            int encoded = 0, maxQueue = 0;
            long maxDelayUs = 0;
            while (!closed && connected.get()) {
                int index = encoder.dequeueOutputBuffer(info, 100_000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    Log.i("WarframeDesktop", "Encoder output: " + encoder.getOutputFormat());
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
                        long now = System.nanoTime();
                        lastPts = info.presentationTimeUs;
                        maxDelayUs = Math.max(maxDelayUs, now / 1000 - lastPts);
                        if (previousEncoded != 0 && now - previousEncoded > maxGap) {
                            maxGap = now - previousEncoded;
                            maxGapPts = lastPts;
                        }
                        previousEncoded = now;
                        encoded++;
                        maxQueue = Math.max(maxQueue, packets.size());
                    }
                }
                long now = System.nanoTime();
                if (now - start >= 1_000_000_000L) {
                    long input = renderer.totalFrames();
                    double seconds = (now - start) / 1_000_000_000.0;
                    Log.i("WFVideoStats", "虚拟屏=" + Math.round((input - previousInput) / seconds)
                            + " 编码=" + Math.round(encoded / seconds) + " 最长编码间隔us=" + maxGap / 1000
                            + " 对应PTS=" + maxGapPts + " 末帧PTS=" + lastPts + " 最大发送队列=" + maxQueue
                            + " 提交到取帧最长us=" + maxDelayUs);
                    start = now;
                    previousInput = input;
                    encoded = maxQueue = 0;
                    maxGap = maxGapPts = 0;
                    maxDelayUs = 0;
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
