package com.sillage.zeeho.dashboardota;

import java.io.*;
import java.nio.*;
import java.util.*;

/** Zeeho-Tool 10-byte, big-endian frame format, with bounded persistent receive state. */
public final class OtaWire {
    public static final int MAX_PAYLOAD = 1024 * 1024;
    private final byte[] header = new byte[10];
    private int headerUsed, payloadUsed, command;
    private byte[] payload;
    // Remember the phase of the first byte, even if END is sent mid-header.
    private boolean beforeEnd, early;
    private boolean started, prepared;
    void accepted(int reply) {
        if (reply == 0x80000001) started = true;
        if (reply == 0x80000002) prepared = true;
    }
    boolean previousStep(int reply) {
        return (started && reply == 0x80000001) || (prepared && reply == 0x80000002);
    }
    void beginPush() { beforeEnd = true; }
    void endSent() { beforeEnd = false; }

    public static final class Frame {
        public final int command;
        public final byte[] payload;
        Frame(int command, byte[] payload) { this.command = command; this.payload = payload; }
    }
    public static byte[] frame(int command, byte[] payload) throws IOException {
        if (payload.length > MAX_PAYLOAD) throw new IOException("控制帧超长");
        return ByteBuffer.allocate(10 + payload.length).order(ByteOrder.BIG_ENDIAN)
                .put((byte) 0).put((byte) (command == 0x10000005 || command == 0x10000006 ? 0 : 1))
                .putInt(command).putInt(payload.length).put(payload).array();
    }
    public List<Frame> feed(byte[] bytes, int count) throws IOException {
        if (count < 0 || count > bytes.length || (long)pendingBytes() + count > MAX_PAYLOAD + 65546)
            throw new IOException("接收缓存超过限制");
        ArrayList<Frame> frames = new ArrayList<>();
        int off = 0;
        while (off < count) {
            if (headerUsed < header.length) {
                if (headerUsed == 0) early = beforeEnd;
                int n = Math.min(count - off, header.length - headerUsed);
                System.arraycopy(bytes, off, header, headerUsed, n);
                off += n;
                headerUsed += n;
                if (headerUsed != header.length) break;
                if (header[0] != 0 || header[1] < 0 || header[1] > 2)
                    throw new IOException("仪表帧头无效");
                ByteBuffer b = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
                command = b.getInt(2);
                int len = b.getInt(6);
                if (len < 0 || len > MAX_PAYLOAD) throw new IOException("仪表帧长度无效：" + len);
                if (early && (command == 0x10000004 || command == 0x80000003))
                    throw new IOException("仪表提前请求校验，未发送更新确认");
                payload = new byte[len];
            }
            int n = Math.min(count - off, payload.length - payloadUsed);
            System.arraycopy(bytes, off, payload, payloadUsed, n);
            off += n;
            payloadUsed += n;
            if (payloadUsed == payload.length) {
                frames.add(new Frame(command, payload));
                payload = null;
                headerUsed = payloadUsed = 0;
            }
        }
        return frames;
    }
    public int pendingBytes() { return headerUsed + payloadUsed; }
}
