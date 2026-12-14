package dev.wfassistant.mobile;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

// One encoder thread produces, one USB writer consumes. Keep SPS/PPS with its frame.
final class VideoQueue {
    record Packet(long timestamp, byte[] data, byte[] configuration) {}

    private final ArrayBlockingQueue<Packet> frames = new ArrayBlockingQueue<>(6);
    private boolean waitingForKey;
    private byte[] configuration;
    private boolean sendConfiguration;

    void configure(byte[] data) {
        configuration = data;
        sendConfiguration = true;
    }

    boolean waitingForKey() { return waitingForKey; }

    // False tells the producer to request a new sync frame. Never emit a broken GOP.
    boolean offer(long timestamp, byte[] data, boolean key) {
        if (waitingForKey && !key) return true;
        if (frames.offer(new Packet(timestamp, data, sendConfiguration ? configuration : null))) {
            sendConfiguration = false;
            waitingForKey = false;
            return true;
        }
        frames.clear();
        sendConfiguration = true;
        waitingForKey = true;
        return false;
    }

    Packet poll() throws InterruptedException {
        return frames.poll(1, TimeUnit.SECONDS);
    }
}
