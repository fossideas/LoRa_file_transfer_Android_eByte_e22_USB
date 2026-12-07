package com.example.loratransfer.proto;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.BitSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.CRC32;

/**
 * Receiving side. Frames are handled on a private single thread, so {@link #onFrame(Frame)} never blocks the USB
 * read thread (replies go through the rate limiter, which sleeps).
 *
 * Every DATA frame has already been CRC16-checked by {@link FrameParser}; damaged frames never reach this class,
 * they simply show up as "missing" in the next ACK bitmap, which is how re-sends are requested.
 */
public final class FileReceiver {

    public interface Listener {
        void onLog(String msg);
        void onProgress(String fileName, int packetsReceived, int totalPackets);
        void onFileReceived(File file);
        void onError(String message);
    }

    private static final class Session {
        int id;
        String name;
        long size;
        long crc;
        int dataSize;
        int total;
        BitSet got;
        File part;
        File target;
        RandomAccessFile raf;
    }

    private final LoraLink link;
    private final File outDir;
    private final Listener listener;
    private final ExecutorService exec = Executors.newSingleThreadExecutor(r -> new Thread(r, "LoraFileReceiver"));

    // only touched from exec thread
    private Session cur;
    private int lastDoneSession = -1;
    private int lastDoneStatus = 0;

    public FileReceiver(LoraLink link, File outDir, Listener listener) {
        this.link = link;
        this.outDir = outDir;
        this.listener = listener;
    }

    public void onFrame(final Frame f) {
        try {
            exec.execute(() -> {
                try {
                    handle(f);
                } catch (Exception e) {
                    listener.onError("Receiver error: " + e);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }

    public void close() {
        exec.shutdownNow();
        try { exec.awaitTermination(1, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        closeSession(true);
    }

    private void closeSession(boolean deletePart) {
        if (cur == null) return;
        try { cur.raf.close(); } catch (IOException ignored) { }
        if (deletePart) cur.part.delete();
        cur = null;
    }

    private void handle(Frame f) throws Exception {
        switch (f.type) {
            case Protocol.TYPE_START: onStart(f); break;
            case Protocol.TYPE_DATA: onData(f); break;
            case Protocol.TYPE_POLL: onPoll(f); break;
            case Protocol.TYPE_ABORT:
                if (cur != null && cur.id == f.session) {
                    listener.onError("Sender aborted the transfer");
                    closeSession(true);
                }
                break;
            default: break;
        }
    }

    private void onStart(Frame f) throws Exception {
        if (cur != null && cur.id == f.session) { // repeated START (our START_ACK got lost)
            link.send(new Frame(Protocol.TYPE_START_ACK, f.session, 0, null));
            return;
        }
        if (f.payload.length < 10) return;
        ByteBuffer b = ByteBuffer.wrap(f.payload);
        long size = b.getInt() & 0xFFFFFFFFL;
        long crc = b.getInt() & 0xFFFFFFFFL;
        int dataSize = b.get() & 0xFF;
        byte[] nb = new byte[b.remaining()];
        b.get(nb);
        String name = Protocol.sanitizeName(new String(nb, StandardCharsets.UTF_8));
        if (dataSize < 1 || dataSize > Protocol.MAX_PAYLOAD || size < 1 || size > Protocol.MAX_FILE_SIZE) {
            listener.onError("Rejected START (invalid parameters)");
            link.send(new Frame(Protocol.TYPE_ABORT, f.session, 0, null));
            return;
        }
        int total = (int) ((size + dataSize - 1) / dataSize);
        if (total > Protocol.MAX_PACKETS) {
            link.send(new Frame(Protocol.TYPE_ABORT, f.session, 0, null));
            return;
        }
        closeSession(true);
        if (!outDir.exists() && !outDir.mkdirs()) {
            listener.onError("Cannot create " + outDir);
            return;
        }
        Session s = new Session();
        s.id = f.session;
        s.name = name;
        s.size = size;
        s.crc = crc;
        s.dataSize = dataSize;
        s.total = total;
        s.got = new BitSet(total);
        s.target = uniqueFile(name);
        s.part = new File(outDir, s.target.getName() + ".part");
        s.raf = new RandomAccessFile(s.part, "rw");
        s.raf.setLength(size);
        cur = s;
        listener.onLog("Incoming file " + name + " (" + size + " bytes, " + total + " packets)");
        listener.onProgress(name, 0, total);
        link.send(new Frame(Protocol.TYPE_START_ACK, f.session, 0, null));
    }

    private File uniqueFile(String name) {
        File t = new File(outDir, name);
        int i = 1;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        while (t.exists() || new File(outDir, t.getName() + ".part").exists()) {
            t = new File(outDir, stem + "_" + (i++) + ext);
        }
        return t;
    }

    private void onData(Frame f) throws IOException {
        Session s = cur;
        if (s == null || s.id != f.session || f.seq >= s.total) return;
        int expected = (f.seq == s.total - 1) ? (int) (s.size - (long) f.seq * s.dataSize) : s.dataSize;
        if (f.payload.length != expected) return; // malformed, will be requested again
        if (s.got.get(f.seq)) return; // duplicate
        s.raf.seek((long) f.seq * s.dataSize);
        s.raf.write(f.payload);
        s.got.set(f.seq);
        listener.onProgress(s.name, s.got.cardinality(), s.total);
    }

    private void onPoll(Frame f) throws Exception {
        Session s = cur;
        if (s == null || s.id != f.session) {
            if (f.session == lastDoneSession) { // our DONE got lost
                link.send(new Frame(Protocol.TYPE_DONE, f.session, f.seq, new byte[]{(byte) lastDoneStatus}));
            }
            return;
        }
        if (s.got.cardinality() == s.total) {
            finish(s, f);
            return;
        }
        int base = s.got.nextClearBit(0);
        int bitmap = 0;
        for (int i = 0; i < 32; i++) {
            if (base + i < s.total && s.got.get(base + i)) bitmap |= (1 << i);
        }
        ByteBuffer b = ByteBuffer.allocate(6);
        b.putShort((short) base).putInt(bitmap);
        listener.onLog("POLL " + f.seq + ": have " + s.got.cardinality() + "/" + s.total + ", first missing " + base);
        link.send(new Frame(Protocol.TYPE_ACK, f.session, f.seq, b.array()));
    }

    private void finish(Session s, Frame poll) throws Exception {
        s.raf.getFD().sync();
        s.raf.close();
        CRC32 c = new CRC32();
        try (FileInputStream in = new FileInputStream(s.part)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) c.update(buf, 0, n);
        }
        int status;
        if (c.getValue() == s.crc && s.part.renameTo(s.target)) {
            status = 0;
            listener.onFileReceived(s.target);
        } else {
            status = 1;
            s.part.delete();
            listener.onError("CRC32 mismatch for " + s.name);
        }
        lastDoneSession = s.id;
        lastDoneStatus = status;
        cur = null;
        link.send(new Frame(Protocol.TYPE_DONE, s.id, poll.seq, new byte[]{(byte) status}));
    }
}
