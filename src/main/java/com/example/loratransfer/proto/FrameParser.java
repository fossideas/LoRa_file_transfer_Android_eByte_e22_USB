package com.example.loratransfer.proto;

/**
 * Re-assembles frames from the raw serial byte stream. Handles fragmented reads, garbage between frames
 * and corrupted frames (bad CRC frames are dropped and the parser re-synchronises on the next magic bytes).
 */
public final class FrameParser {
    public interface Listener {
        void onFrame(Frame frame);
    }

    private final Listener listener;
    private final byte[] buf = new byte[2048];
    private int n = 0;
    private int badFrames = 0;
    private int goodFrames = 0;

    public FrameParser(Listener listener) {
        this.listener = listener;
    }

    public synchronized int getBadFrames() { return badFrames; }
    public synchronized int getGoodFrames() { return goodFrames; }

    public synchronized void feed(byte[] data) {
        feed(data, 0, data.length);
    }

    public synchronized void feed(byte[] data, int off, int len) {
        while (len > 0) {
            int chunk = Math.min(len, buf.length - n);
            System.arraycopy(data, off, buf, n, chunk);
            n += chunk;
            off += chunk;
            len -= chunk;
            parse();
            if (n == buf.length) n = 0; // cannot happen after parse(); safety net
        }
    }

    private void shift(int count) {
        System.arraycopy(buf, count, buf, 0, n - count);
        n -= count;
    }

    private void parse() {
        while (true) {
            // look for the magic bytes
            int i = 0;
            while (i + 1 < n && !((buf[i] & 0xFF) == Protocol.MAGIC0 && (buf[i + 1] & 0xFF) == Protocol.MAGIC1)) i++;
            if (i + 1 >= n) {
                // no magic found, keep a trailing MAGIC0 (may be the start of a frame)
                if (n > 0 && (buf[n - 1] & 0xFF) == Protocol.MAGIC0) {
                    buf[0] = buf[n - 1];
                    n = 1;
                } else {
                    n = 0;
                }
                return;
            }
            if (i > 0) shift(i);
            if (n < Protocol.HEADER_LEN) return;
            int len = buf[6] & 0xFF;
            if (len > Protocol.MAX_PAYLOAD) {
                badFrames++;
                shift(1);
                continue;
            }
            int total = Protocol.HEADER_LEN + len + Protocol.CRC_LEN;
            if (n < total) return; // wait for more bytes
            int calc = Protocol.crc16(buf, 2, Protocol.HEADER_LEN - 2 + len);
            int rx = ((buf[total - 2] & 0xFF) << 8) | (buf[total - 1] & 0xFF);
            if (calc != rx) {
                badFrames++;
                shift(1); // maybe a valid frame starts inside this one
                continue;
            }
            byte[] payload = new byte[len];
            System.arraycopy(buf, Protocol.HEADER_LEN, payload, 0, len);
            Frame f = new Frame(buf[2] & 0xFF, buf[3] & 0xFF, ((buf[4] & 0xFF) << 8) | (buf[5] & 0xFF), payload);
            shift(total);
            goodFrames++;
            listener.onFrame(f);
        }
    }
}
