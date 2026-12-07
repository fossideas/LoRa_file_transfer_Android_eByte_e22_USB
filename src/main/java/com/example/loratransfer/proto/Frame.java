package com.example.loratransfer.proto;

/** One protocol frame (see {@link Protocol}). */
public final class Frame {
    public final int type;
    public final int session;
    public final int seq;
    public final byte[] payload;

    public Frame(int type, int session, int seq, byte[] payload) {
        if (payload == null) payload = new byte[0];
        if (payload.length > Protocol.MAX_PAYLOAD) throw new IllegalArgumentException("payload too large");
        this.type = type & 0xFF;
        this.session = session & 0xFF;
        this.seq = seq & 0xFFFF;
        this.payload = payload;
    }

    public byte[] encode() {
        int len = payload.length;
        byte[] out = new byte[Protocol.HEADER_LEN + len + Protocol.CRC_LEN];
        out[0] = (byte) Protocol.MAGIC0;
        out[1] = (byte) Protocol.MAGIC1;
        out[2] = (byte) type;
        out[3] = (byte) session;
        out[4] = (byte) (seq >> 8);
        out[5] = (byte) seq;
        out[6] = (byte) len;
        System.arraycopy(payload, 0, out, Protocol.HEADER_LEN, len);
        int crc = Protocol.crc16(out, 2, Protocol.HEADER_LEN - 2 + len);
        out[out.length - 2] = (byte) (crc >> 8);
        out[out.length - 1] = (byte) crc;
        return out;
    }

    @Override
    public String toString() {
        return "Frame{type=" + type + ", session=" + session + ", seq=" + seq + ", len=" + payload.length + "}";
    }
}
