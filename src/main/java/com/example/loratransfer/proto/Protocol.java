package com.example.loratransfer.proto;

/**
 * Wire format and tunables of the LoRa file-transfer protocol.
 *
 * Frame layout (big endian), total length of a frame is never more than {@link #MAX_FRAME} (240) bytes:
 *
 * <pre>
 *  0      1      2      3        4      5      6      7 .. 7+len-1   +0      +1
 * +------+------+------+--------+------+------+------+--------------+-------+-------+
 * | 0xAA | 0x55 | type | session| seq hi|seq lo| len  |   payload    | crc hi| crc lo|
 * +------+------+------+--------+------+------+------+--------------+-------+-------+
 * </pre>
 *
 * CRC16-CCITT (poly 0x1021, init 0xFFFF) is computed over bytes 2 .. 7+len-1 (type..payload).
 */
public final class Protocol {
    private Protocol() {}

    public static final int MAGIC0 = 0xAA;
    public static final int MAGIC1 = 0x55;

    public static final int HEADER_LEN = 7;
    public static final int CRC_LEN = 2;
    /** Maximum size of one frame on the serial line ("240 byte packets"). */
    public static final int MAX_FRAME = 240;
    /** Maximum payload of a single frame (231 bytes). */
    public static final int MAX_PAYLOAD = MAX_FRAME - HEADER_LEN - CRC_LEN;

    // Frame types
    /** sender -> receiver: size u32, crc32 u32, dataSize u8, file name (UTF-8) */
    public static final int TYPE_START = 1;
    /** receiver -> sender: empty payload, confirms START */
    public static final int TYPE_START_ACK = 2;
    /** sender -> receiver: seq = packet index, payload = file chunk */
    public static final int TYPE_DATA = 3;
    /** sender -> receiver: "tell me what you have", seq = round id */
    public static final int TYPE_POLL = 4;
    /** receiver -> sender: seq = round id, payload = base u16 (first missing packet), bitmap u32 (base+i received) */
    public static final int TYPE_ACK = 5;
    /** receiver -> sender: payload = status u8 (0 = file complete and CRC32 verified) */
    public static final int TYPE_DONE = 6;
    /** either direction: abort the session */
    public static final int TYPE_ABORT = 7;

    // ---- Serial line / rate limiting -------------------------------------------------------
    /** Baud rate configured on the CH341. */
    public static final int BAUD_RATE = 9600;
    /** Application throughput cap in bit/s. */
    public static final int MAX_BPS = 4000;
    /**
     * Bits counted per byte when pacing. 10 = 8 data + start + stop bit, i.e. the cap is applied to the
     * real line rate (conservative). Set to 8 if the cap is meant for data bits only.
     */
    public static final int BITS_PER_BYTE = 10;
    /** Extra idle time between two frames (ms), lets the LoRa module switch between TX/RX. */
    public static final int GUARD_MS = 20;

    // ---- Selective repeat parameters ---------------------------------------------------------
    /** Packets sent between two polls. Must be <= 32 (size of the ACK bitmap). */
    public static final int WINDOW = 16;
    /** Max packets in one file (u16 sequence number). */
    public static final int MAX_PACKETS = 65535;
    public static final int ACK_TIMEOUT_MS = 6000;
    public static final int MAX_POLL_TRIES = 10;
    public static final int MAX_STALL_ROUNDS = 30;
    public static final int START_TRIES = 10;
    /** Maximum file size accepted by the receiver (bytes). */
    public static final long MAX_FILE_SIZE = (long) MAX_PACKETS * MAX_PAYLOAD;

    /** CRC16-CCITT (False): poly 0x1021, init 0xFFFF, no reflection, no xor-out. */
    public static int crc16(byte[] d, int off, int len) {
        int crc = 0xFFFF;
        for (int i = off; i < off + len; i++) {
            crc ^= (d[i] & 0xFF) << 8;
            for (int b = 0; b < 8; b++) {
                crc = ((crc & 0x8000) != 0) ? (crc << 1) ^ 0x1021 : (crc << 1);
                crc &= 0xFFFF;
            }
        }
        return crc;
    }

    /** Keep file names safe and short. */
    public static String sanitizeName(String name) {
        if (name == null) name = "file.bin";
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) name = name.substring(slash + 1);
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.isEmpty() || name.startsWith(".")) name = "file_" + name;
        if (name.length() > 64) {
            int dot = name.lastIndexOf('.');
            String ext = (dot > 0 && name.length() - dot <= 8) ? name.substring(dot) : "";
            name = name.substring(0, 64 - ext.length()) + ext;
        }
        return name;
    }
}
