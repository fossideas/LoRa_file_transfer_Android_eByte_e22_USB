package com.example.loratransfer.proto;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.BitSet;
import java.util.Random;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;

/**
 * Sends one file using a half-duplex friendly selective-repeat ARQ:
 *
 * <ol>
 *   <li>START (name, size, CRC32) -> wait START_ACK</li>
 *   <li>send all not-yet-acknowledged packets of the current window (WINDOW packets), then POLL</li>
 *   <li>receiver answers ACK(base, bitmap) listing exactly which packets it has; missing ones are re-sent in the next round
 *       (a lost POLL/ACK is handled by re-sending the POLL after a timeout)</li>
 *   <li>when everything arrived the receiver verifies the file CRC32 and answers DONE</li>
 * </ol>
 *
 * Run it in its own thread ({@link #run()}). Feed incoming frames with {@link #onFrame(Frame)}.
 */
public final class FileSender implements Runnable {

    public interface Listener {
        void onLog(String msg);
        void onProgress(int packetsAcked, int totalPackets);
        void onFinished(boolean success, String message);
    }

    public static final class Config {
        public int window = Protocol.WINDOW;
        public int ackTimeoutMs = Protocol.ACK_TIMEOUT_MS;
        public int maxPollTries = Protocol.MAX_POLL_TRIES;
        public int maxStallRounds = Protocol.MAX_STALL_ROUNDS;
        public int startTries = Protocol.START_TRIES;
    }

    private final LoraLink link;
    private final File file;
    private final String name;
    private final Listener listener;
    private final Config cfg;
    private final int session;
    private final LinkedBlockingQueue<Frame> inbox = new LinkedBlockingQueue<>();
    private volatile boolean cancelled = false;
    private Thread thread;

    public FileSender(LoraLink link, File file, String displayName, Listener listener) {
        this(link, file, displayName, listener, new Config());
    }

    public FileSender(LoraLink link, File file, String displayName, Listener listener, Config cfg) {
        this.link = link;
        this.file = file;
        this.name = Protocol.sanitizeName(displayName);
        this.listener = listener;
        this.cfg = cfg;
        if (cfg.window < 1 || cfg.window > 32) throw new IllegalArgumentException("window must be 1..32");
        this.session = 1 + new Random().nextInt(255);
    }

    /** Called from the serial read path, must not block. */
    public void onFrame(Frame f) {
        if (f.session == session) inbox.offer(f);
    }

    public void cancel() {
        cancelled = true;
        if (thread != null) thread.interrupt();
    }

    public Thread start() {
        thread = new Thread(this, "LoraFileSender");
        thread.start();
        return thread;
    }

    @Override
    public void run() {
        try {
            transfer();
        } catch (InterruptedException e) {
            safeSend(new Frame(Protocol.TYPE_ABORT, session, 0, null));
            listener.onFinished(false, "Cancelled");
        } catch (Exception e) {
            listener.onFinished(false, "Error: " + e);
        }
    }

    private void safeSend(Frame f) {
        try { link.send(f); } catch (InterruptedException ignored) { }
    }

    private void transfer() throws Exception {
        final int dataSize = Protocol.MAX_PAYLOAD;
        long size = file.length();
        if (size == 0) { listener.onFinished(false, "File is empty"); return; }
        if (size > Protocol.MAX_FILE_SIZE) {
            listener.onFinished(false, "File too large, max " + Protocol.MAX_FILE_SIZE + " bytes");
            return;
        }
        final int total = (int) ((size + dataSize - 1) / dataSize);
        long crc = crc32(file);
        listener.onLog("File " + name + ": " + size + " bytes, " + total + " packets, CRC32 " + Long.toHexString(crc));

        // ---- START handshake -------------------------------------------------------------
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        ByteBuffer sp = ByteBuffer.allocate(9 + nameBytes.length);
        sp.putInt((int) size).putInt((int) crc).put((byte) dataSize).put(nameBytes);
        Frame start = new Frame(Protocol.TYPE_START, session, 0, sp.array());

        boolean started = false;
        for (int i = 0; i < cfg.startTries && !started && !cancelled; i++) {
            listener.onLog("Sending START (try " + (i + 1) + ")");
            link.send(start);
            Frame r = waitFor(cfg.ackTimeoutMs, -1, Protocol.TYPE_START_ACK);
            if (r != null) started = true;
        }
        if (!started) { listener.onFinished(false, "No answer from receiver"); return; }
        listener.onLog("Receiver ready");

        // ---- data phase ------------------------------------------------------------------
        BitSet acked = new BitSet(total);
        int base = 0;
        int round = 0;
        int stall = 0;
        long t0 = System.currentTimeMillis();
        int resent = 0;
        BitSet sentOnce = new BitSet(total);
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            byte[] chunk = new byte[dataSize];
            while (!cancelled) {
                int end = Math.min(total, base + cfg.window);
                for (int i = base; i < end; i++) {
                    if (acked.get(i)) continue;
                    long off = (long) i * dataSize;
                    int len = (int) Math.min(dataSize, size - off);
                    raf.seek(off);
                    raf.readFully(chunk, 0, len);
                    byte[] p = new byte[len];
                    System.arraycopy(chunk, 0, p, 0, len);
                    link.send(new Frame(Protocol.TYPE_DATA, session, i, p));
                    if (sentOnce.get(i)) resent++; else sentOnce.set(i);
                }

                Frame reply = null;
                for (int t = 0; t < cfg.maxPollTries && reply == null && !cancelled; t++) {
                    link.send(new Frame(Protocol.TYPE_POLL, session, round, null));
                    reply = waitFor(cfg.ackTimeoutMs, round, Protocol.TYPE_ACK, Protocol.TYPE_DONE);
                    if (reply == null) listener.onLog("No ACK for round " + round + " (try " + (t + 1) + ")");
                }
                if (cancelled) throw new InterruptedException();
                if (reply == null) { listener.onFinished(false, "Link lost: no ACK from receiver"); return; }

                if (reply.type == Protocol.TYPE_DONE) {
                    boolean ok = reply.payload.length > 0 && reply.payload[0] == 0;
                    listener.onProgress(ok ? total : acked.cardinality(), total);
                    long secs = Math.max(1, (System.currentTimeMillis() - t0) / 1000);
                    listener.onFinished(ok, ok
                            ? "Transfer complete, CRC32 verified by receiver (" + secs + " s, " + (size / secs) + " B/s, " + resent + " packets re-sent)"
                            : "Receiver reports CRC error, file corrupted");
                    return;
                }

                // ACK: base u16, bitmap u32
                ByteBuffer b = ByteBuffer.wrap(reply.payload);
                if (reply.payload.length < 6) continue;
                int rbase = b.getShort() & 0xFFFF;
                int bitmap = b.getInt();
                int before = acked.cardinality();
                if (rbase > 0) acked.set(0, Math.min(rbase, total));
                for (int i = 0; i < 32; i++) {
                    if ((bitmap & (1 << i)) != 0 && rbase + i < total) acked.set(rbase + i);
                }
                base = acked.nextClearBit(0);
                int after = acked.cardinality();
                listener.onProgress(after, total);
                stall = (after == before) ? stall + 1 : 0;
                if (stall >= cfg.maxStallRounds) { listener.onFinished(false, "No progress, giving up"); return; }
                round = (round + 1) & 0xFFFF;
            }
        }
        throw new InterruptedException();
    }

    /** @param round expected seq of ACK frames, -1 = don't care */
    private Frame waitFor(int timeoutMs, int round, int... types) throws InterruptedException, IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            long left = deadline - System.nanoTime();
            if (left <= 0) return null;
            Frame f = inbox.poll(left, TimeUnit.NANOSECONDS);
            if (f == null) return null;
            if (f.type == Protocol.TYPE_ABORT) throw new IOException("Receiver aborted the transfer");
            for (int t : types) {
                if (f.type != t) continue;
                if (t == Protocol.TYPE_ACK && round >= 0 && f.seq != round) continue; // stale ACK
                return f;
            }
        }
    }

    private static long crc32(File f) throws IOException {
        CRC32 c = new CRC32();
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) c.update(b, 0, n);
        }
        return c.getValue();
    }
}
