package com.example.loratransfer.proto;

import java.util.concurrent.TimeUnit;

/**
 * Transmit side of the serial link. Every frame passes through here, so this is the single place that
 * enforces the throughput cap: a frame of L bytes occupies L * bitsPerByte / maxBps seconds, the next frame
 * is not handed to the serial port before that time has elapsed (plus a small guard gap).
 *
 * {@link #send(Frame)} blocks the calling thread while it waits, so it must not be called from the USB read thread.
 */
public final class LoraLink {
    public interface Sink {
        void write(byte[] data);
    }

    private final Sink sink;
    private final int maxBps;
    private final int bitsPerByte;
    private final int guardMs;
    private long nextFreeNanos = System.nanoTime();
    private volatile boolean closed = false;
    private long bytesSent = 0;

    public LoraLink(Sink sink) {
        this(sink, Protocol.MAX_BPS, Protocol.BITS_PER_BYTE, Protocol.GUARD_MS);
    }

    public LoraLink(Sink sink, int maxBps, int bitsPerByte, int guardMs) {
        this.sink = sink;
        this.maxBps = maxBps;
        this.bitsPerByte = bitsPerByte;
        this.guardMs = guardMs;
    }

    public void close() {
        closed = true;
    }

    public synchronized long getBytesSent() { return bytesSent; }

    /** Blocks until the rate limiter allows this frame, then writes it. */
    public void send(Frame frame) throws InterruptedException {
        byte[] bytes = frame.encode();
        long waitNanos;
        synchronized (this) {
            long now = System.nanoTime();
            long start = Math.max(now, nextFreeNanos);
            long air = bytes.length * (long) bitsPerByte * 1_000_000_000L / maxBps;
            nextFreeNanos = start + air + guardMs * 1_000_000L;
            waitNanos = start - now;
            bytesSent += bytes.length;
        }
        if (waitNanos > 0) TimeUnit.NANOSECONDS.sleep(waitNanos);
        if (!closed) sink.write(bytes);
    }
}
