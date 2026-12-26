package com.softstudio.softflash;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Samsung Odin / LOKE download-mode protocol engine.
 *
 * Wire format (verified against Heimdall / Thor / samloader-rs behaviour):
 *  - Handshake: host sends "ODIN", device replies "LOKE".
 *  - Commands are fixed 1024-byte little-endian packets:
 *      offset 0: command id (0x64 session, 0x65 PIT, 0x66 transmit, 0x67 close)
 *      offset 4: sub-command, offset 8+: int arguments.
 *  - Replies are 8 bytes: (command echo, value). 0xFFFFFFFF = failure.
 *  - File data streams in slices (max 30 MB); each slice is announced with
 *    its size rounded up to 128 KB, sent in packet-size chunks (1 MB on
 *    protocol >= 2, else 128 KB) zero-padded to the chunk size, every chunk
 *    ACKed with (0x00, chunk index), then committed with partition info.
 *  - PIT dump: 0x65/1 returns size, 0x65/2+index returns raw 500-byte
 *    blocks, 0x65/3 ends.
 *
 * One session per Download Mode entry: after close, the phone must re-enter
 * Download Mode before it will answer "ODIN" again.
 */
public final class Odin {
    public interface Transport {
        /** Write all bytes. Returns false on failure. */
        boolean write(byte[] data, int offset, int length, int timeoutMs);
        /** Read up to length bytes into buffer. Returns bytes read, 0 for a
         *  zero-length packet, -1 on timeout/error. */
        int read(byte[] buffer, int length, int timeoutMs);
        /** Send a zero-length packet (needed after commands on old Exynos
         *  "Gadget Serial" bootloaders). Best effort. */
        void sendEmptyPacket();
        boolean needsEmptyPacketAfterCommand();
    }

    public interface Listener {
        void log(String message);
        void progress(long doneBytes, long totalBytes, String what);
    }

    /** A file to flash into one partition. Data may live inside a tar. */
    public static final class FlashItem {
        public String displayName;
        public Pit.Entry partition;
        public File sourceFile;
        public long sourceOffset;
        public long size;
        /** In-memory alternative (small images). */
        public byte[] memoryData;
        /** Source range is an LZ4 frame; size is the decompressed size and
         *  data is decompressed streaming, slice by slice. */
        public boolean lz4;
        public long compressedSize;
    }

    static final int CMD_SESSION = 0x64;
    static final int CMD_PIT = 0x65;
    static final int CMD_TRANSMIT = 0x66;
    static final int CMD_CLOSE = 0x67;
    static final int STATUS_FAIL = 0xFFFFFFFF;

    /** One raw USB bulk OUT transfer. Returns bytes accepted, <=0 on failure. */
    public interface PieceWriter {
        int writePiece(byte[] data, int offset, int length, int timeoutMs);
    }

    // Android bulkTransfer rejects / stalls on very large buffers on many
    // hosts (the 1 MB Odin packet failed on device 2026-12-26 and the old
    // fallback then crawled at 512 B per iteration, re-trying the huge
    // write first every time). 16 KB pieces are the historically safe
    // bulkTransfer size; the host controller still splits them into
    // 512-byte USB packets, so the bootloader sees the same byte stream.
    static final int USB_PIECE = 16 * 1024;
    static final int USB_MIN_PIECE = 512;

    /**
     * Write all bytes in bounded pieces, handling partial writes. If a
     * piece size is rejected, halve it (down to 512) and remember the
     * working size for the rest of this write instead of re-trying the
     * failing size before every piece. Returns bytes written; equal to
     * length on success. No per-piece logging.
     */
    public static int writeAllPieces(PieceWriter writer, byte[] data, int offset,
                              int length, int timeoutMs) {
        int sent = 0;
        int piece = USB_PIECE;
        long deadline = System.currentTimeMillis() + Math.max(timeoutMs, 1000);
        while (sent < length) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) break;
            int want = Math.min(piece, length - sent);
            int pieceTimeout = (int) Math.min(remain, 10000);
            int n = writer.writePiece(data, offset + sent, want, pieceTimeout);
            if (n > 0) {
                sent += Math.min(n, want);
                continue;
            }
            if (piece > USB_MIN_PIECE) {
                piece = Math.max(USB_MIN_PIECE, piece / 2);
                continue;
            }
            break;
        }
        return sent;
    }

    static final int MAX_SLICE = 30 * 1024 * 1024;
    static final int DEFAULT_PACKET = 128 * 1024;
    static final int BIG_PACKET = 1024 * 1024;

    private final Transport io;
    private final Listener listener;
    private int packetSize = DEFAULT_PACKET;
    private int protocolVersion = 1;
    private int sliceTimeoutMs = 30000;
    private boolean sessionOpen = false;

    public Odin(Transport io, Listener listener) {
        this.io = io;
        this.listener = listener;
    }

    public int protocolVersion() { return protocolVersion; }
    public int packetSize() { return packetSize; }

    // ------------------------------------------------------------ packets

    static byte[] command(int id, int sub, int... args) {
        byte[] buf = new byte[1024];
        put32(buf, 0, id);
        put32(buf, 4, sub);
        for (int i = 0; i < args.length; i++) put32(buf, 8 + i * 4, args[i]);
        return buf;
    }

    static void put32(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16);
        b[off + 3] = (byte) (v >> 24);
    }

    static int get32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static final class Response {
        int type;
        int value;
    }

    private void sendCommand(byte[] cmd, int timeoutMs) throws Exception {
        if (!io.write(cmd, 0, cmd.length, timeoutMs)) {
            throw new Exception("USB write failed (command 0x" + Integer.toHexString(get32(cmd, 0)) + ")");
        }
        if (io.needsEmptyPacketAfterCommand()) io.sendEmptyPacket();
    }

    private Response readResponse(int timeoutMs) throws Exception {
        // The reply is 8 bytes, but a bulk read may be partial (e.g. 3+5),
        // and a zero-length packet may arrive in between. Collect until 8 bytes arrive.
        byte[] buf = new byte[8];
        int got = 0;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (got < 8) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) break;
            byte[] tmp = new byte[512];
            int n = io.read(tmp, tmp.length, (int) Math.min(remain, Integer.MAX_VALUE));
            if (n == 0) continue; // ZLP skip
            if (n < 0) break;
            int copy = Math.min(n, 8 - got);
            System.arraycopy(tmp, 0, buf, got, copy);
            got += copy;
        }
        if (got < 8) {
            throw new Exception("Phone reply did not arrive / arrived incomplete (read=" + got
                    + "/8). Check whether the cable/OTG is loose, and re-enter Download Mode.");
        }
        Response r = new Response();
        r.type = get32(buf, 0);
        r.value = get32(buf, 4);
        return r;
    }

    /** Send command, expect reply echoing the command id. Returns value. */
    private int request(byte[] cmd, int timeoutMs) throws Exception {
        return request(cmd, timeoutMs, false);
    }

    private int request(byte[] cmd, int timeoutMs, boolean allowNegativeValue) throws Exception {
        int expected = get32(cmd, 0);
        sendCommand(cmd, timeoutMs);
        Response r = readResponse(timeoutMs);
        if (r.type == STATUS_FAIL) {
            throw new Exception("Phone rejected command 0x" + Integer.toHexString(expected)
                    + " (status " + r.value + "). This may be due to OEM Unlock being OFF / FRP / a wrong file.");
        }
        if (r.type != expected) {
            throw new Exception("Reply mismatch: expected 0x" + Integer.toHexString(expected)
                    + " got 0x" + Integer.toHexString(r.type));
        }
        // The session-begin reply may have a high bit set (protocol version/flags);
        // that is not an error.
        if (r.value < 0 && !allowNegativeValue) {
            throw new Exception("Phone error " + r.value + " on command 0x"
                    + Integer.toHexString(expected));
        }
        return r.value;
    }

    // ------------------------------------------------------------ session

    public void handshake() throws Exception {
        listener.log("Stage: handshake (ODIN -> LOKE)...");
        byte[] odin = "ODIN".getBytes(StandardCharsets.US_ASCII);
        String reply = "";
        for (int attempt = 0; attempt < 2; attempt++) {
            if (!io.write(odin, 0, odin.length, 2000)) {
                if (attempt == 0) {
                    // Try with a 512-byte padded ODIN packet (some bootloaders
                    // do not accept bulk OUT without a full-size packet).
                    byte[] padded = new byte[512];
                    System.arraycopy(odin, 0, padded, 0, odin.length);
                    listener.log("Handshake 4-byte write failed, trying 512-byte padded...");
                    if (io.write(padded, 0, padded.length, 2000)) {
                        reply = readString(3000);
                        if ("LOKE".equals(reply)) break;
                    }
                    listener.log("Handshake write failed, retrying after 500 ms...");
                    Thread.sleep(500);
                    continue;
                }
                throw new Exception("Handshake stage failed: could not write ODIN (tried 2 times). "
                        + "Check the cable/OTG and re-enter Download Mode.");
            }
            reply = readString(3000);
            if ("LOKE".equals(reply)) break;
            if (reply.startsWith("FAIL")) {
                String second = readString(1000);
                if ("LOKE".equals(second)) { reply = "LOKE"; break; }
            }
            if (reply.isEmpty() && attempt == 0) {
                listener.log("Handshake reply was empty, sending ODIN again...");
                continue;
            }
            break;
        }
        if (!"LOKE".equals(reply)) {
            throw new Exception("Handshake stage failed, phone replied: '" + reply
                    + "'. Check that the phone is in Download Mode; once a session has ended, "
                    + "you must re-enter Download Mode.");
        }
        listener.log("Handshake OK (LOKE).");
    }

    private String readString(int timeoutMs) {
        // Skip zero-length packets and read the actual reply.
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            byte[] buf = new byte[1024];
            int remain = (int) (deadline - System.currentTimeMillis());
            int n = io.read(buf, buf.length, remain);
            if (n == 0) continue;
            if (n < 0) return "";
            String s = new String(buf, 0, n, StandardCharsets.US_ASCII).trim();
            if (!s.isEmpty()) return s;
        }
        return "";
    }

    public void beginSession() throws Exception {
        listener.log("Stage: session begin...");
        int value = request(command(CMD_SESSION, 0, Integer.MAX_VALUE), 10000, true);
        protocolVersion = (value == 0) ? 1 : ((value >> 16) & 0x7FFF);
        if (protocolVersion < 1) protocolVersion = 1;
        listener.log("Session begun. Protocol v" + protocolVersion
                + " (raw 0x" + Integer.toHexString(value) + ")");
        sessionOpen = true;
        Thread.sleep(1000);
        if (protocolVersion >= 2) {
            packetSize = BIG_PACKET;
            sliceTimeoutMs = 120000;
            int v = request(command(CMD_SESSION, 5, packetSize), 5000);
            if (v != 0) throw new Exception("Packet size negotiation failed: " + v);
            listener.log("Packet size 1 MB set.");
        } else {
            packetSize = DEFAULT_PACKET;
            sliceTimeoutMs = 30000;
            listener.log("Packet size 128 KB (old protocol).");
        }
    }

    public void setTotalBytes(long total) throws Exception {
        byte[] cmd = command(CMD_SESSION, 2, (int) (total & 0xFFFFFFFFL), (int) (total >> 32));
        int v = request(cmd, 5000);
        if (v != 0) throw new Exception("Total bytes announce failed: " + v);
    }

    /** Close session without rebooting (TWRP path: boot recovery by hand). */
    public void closeSession() {
        if (!sessionOpen) return;
        try {
            int v = request(command(CMD_CLOSE, 0), 5000);
            listener.log("Session closed (value " + v + "). The phone will stay in Download Mode.");
        } catch (Exception e) {
            listener.log("No session-close reply received (this can be normal): " + e.getMessage());
        }
        sessionOpen = false;
    }

    /** Reboot straight back into Download Mode (fresh session). */
    public void rebootDownload() {
        try {
            sendCommand(command(CMD_CLOSE, 2), 2000);
            listener.log("Command sent to reboot back into Download Mode.");
        } catch (Exception e) {
            listener.log("Download Mode reboot command failed: " + e.getMessage());
        }
        sessionOpen = false;
    }

    public void rebootDevice() {
        // Heimdall EndSession(reboot): first send end-session (0x67/0) and get
        // the reply, then reboot (0x67/1). Sending only the reboot may leave the
        // session unfinalized and the phone may return to Emergency recovery
        // (device evidence 2026-12-26: flash PASS, Emergency on reboot).
        if (sessionOpen) {
            try {
                int v = request(command(CMD_CLOSE, 0), 5000);
                listener.log("End session reply: " + v);
            } catch (Exception e) {
                listener.log("No end-session reply received: " + e.getMessage());
            }
        }
        try {
            sendCommand(command(CMD_CLOSE, 1), 2000);
            listener.log("Reboot command sent.");
        } catch (Exception e) {
            listener.log("Reboot command failed: " + e.getMessage());
        }
        sessionOpen = false;
    }

    // ---------------------------------------------------------------- PIT

    public Pit downloadPit() throws Exception {
        listener.log("Stage: requesting PIT size...");
        int fileSize = request(command(CMD_PIT, 1), 5000);
        if (fileSize <= 0 || fileSize > 1024 * 1024) {
            throw new Exception("PIT size stage fail: invalid size " + fileSize);
        }
        listener.log("PIT size " + fileSize + " bytes, downloading blocks...");
        byte[] data = new byte[fileSize];
        int got = 0;
        int index = 0;
        while (got < fileSize) {
            sendCommand(command(CMD_PIT, 2, index), 5000);
            int want = Math.min(500, fileSize - got);
            // The phone sends a full 500 bytes even for the last block (with padding).
            // If the full 500 are not read, the padding stays in the stream and corrupts the PIT-end reply.
            byte[] block = new byte[500];
            int readTotal = 0;
            long deadline = System.currentTimeMillis() + 5000;
            while (readTotal < 500) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) break;
                byte[] tmp = new byte[500 - readTotal];
                int n = io.read(tmp, tmp.length, (int) remain);
                if (n == 0) continue; // ZLP
                if (n < 0) break;
                System.arraycopy(tmp, 0, block, readTotal, n);
                readTotal += n;
            }
            if (readTotal < want) {
                throw new Exception("PIT block stage failed: block " + index + " received "
                        + readTotal + "/500 bytes. Check the cable/OTG and "
                        + "re-enter Download Mode.");
            }
            System.arraycopy(block, 0, data, got, want);
            got += want;
            index++;
        }
        listener.log("Stage: PIT end...");
        int v = request(command(CMD_PIT, 3, 0), 5000);
        if (v != 0) throw new Exception("PIT end stage fail: value " + v);
        Pit pit = Pit.parse(data);
        listener.log("PIT OK: " + pit.entries.size() + " partitions, project " + pit.projectName);
        return pit;
    }

    // ------------------------------------------------------------- flashing

    public void flashItems(List<FlashItem> items) throws Exception {
        long total = 0;
        for (FlashItem it : items) total += it.size;
        setTotalBytes(total);
        long done = 0;
        for (FlashItem it : items) {
            listener.log("Flashing " + it.displayName + " -> " + it.partition.partitionName
                    + " (" + it.size + " bytes)");
            flashOne(it, done, total);
            done += it.size;
            listener.progress(done, total, it.displayName);
            listener.log("[OK] " + it.displayName + " done.");
        }
    }

    private void flashOne(FlashItem item, long doneBefore, long totalAll) throws Exception {
        RandomAccessFile raf = null;
        Lz4.Reader lz4 = null;
        try {
            if (item.lz4) {
                lz4 = new Lz4.Reader(item.sourceFile, item.sourceOffset,
                        item.compressedSize);
            } else if (item.memoryData == null) {
                raf = new RandomAccessFile(item.sourceFile, "r");
                raf.seek(item.sourceOffset);
            }
            long remaining = item.size;
            long memPos = 0;
            while (remaining > 0) {
                int sliceSize = (int) Math.min(MAX_SLICE, remaining);
                boolean lastSlice = (remaining - sliceSize) == 0;
                byte[] slice = new byte[sliceSize];
                if (lz4 != null) {
                    int got = 0;
                    while (got < sliceSize) {
                        int n = lz4.read(slice, got, sliceSize - got);
                        if (n < 0) {
                            throw new Exception(item.displayName
                                    + " LZ4 stream ended early: " + (item.size - remaining + got)
                                    + "/" + item.size + " bytes");
                        }
                        got += n;
                    }
                } else if (item.memoryData != null) {
                    System.arraycopy(item.memoryData, (int) memPos, slice, 0, sliceSize);
                    memPos += sliceSize;
                } else {
                    raf.readFully(slice);
                }
                transmitSlice(item, slice, lastSlice, doneBefore + (item.size - remaining), totalAll);
                remaining -= sliceSize;
            }
            if (item.size == 0) throw new Exception(item.displayName + " is empty");
            if (lz4 != null && lz4.read(new byte[1], 0, 1) >= 0) {
                throw new Exception(item.displayName
                        + " LZ4 decompressed size is larger than planned");
            }
        } finally {
            if (raf != null) try { raf.close(); } catch (Exception ignored) {}
            if (lz4 != null) try { lz4.close(); } catch (Exception ignored) {}
        }
    }

    private void transmitSlice(FlashItem item, byte[] slice, boolean lastSlice,
                               long doneBeforeSlice, long totalAll) throws Exception {
        int v = request(command(CMD_TRANSMIT, 0), 5000);
        if (v != 0) throw new Exception("Transmit init failed: " + v);
        // Heimdall sequenceTotalByteCount = packets * packetSize. Previously
        // a 128K-aligned size was announced but 1MB-padded chunks were sent, i.e.
        // more bytes went out than announced (about 917 KB of extra zeros for TWRP) —
        // the bootloader may return to Emergency without finalizing the commit.
        int chunkCount = (slice.length + packetSize - 1) / packetSize;
        int announced = chunkCount * packetSize;
        v = request(command(CMD_TRANSMIT, 2, announced), 5000);
        if (v != 0) throw new Exception("Slice announce failed: " + v);
        listener.log("Slice announce " + announced + " bytes (" + chunkCount
                + " chunks), actual " + slice.length + " bytes.");
        byte[] chunkBuf = new byte[packetSize];
        int lastLoggedPct = -1;
        for (int i = 0; i < chunkCount; i++) {
            int off = i * packetSize;
            int len = Math.min(packetSize, slice.length - off);
            java.util.Arrays.fill(chunkBuf, (byte) 0);
            System.arraycopy(slice, off, chunkBuf, 0, len);
            // Retry only if the write itself fails. Once data has been sent, if no ACK
            // arrives, resending the chunk would make the phone treat it as the next
            // chunk and desync the protocol, so fail then and re-enter Download Mode.
            // Heimdall: an empty transfer (ZLP) before every file part except the
            // first — "entirely ridiculous, but required".
            if (i > 0 && io.needsEmptyPacketAfterCommand()) io.sendEmptyPacket();
            boolean written = false;
            for (int retry = 0; retry < 3 && !written; retry++) {
                if (retry > 0) listener.log("Chunk " + i + " write retry " + retry + "...");
                written = io.write(chunkBuf, 0, packetSize, 60000);
            }
            if (!written) {
                throw new Exception("Chunk " + i + "/" + chunkCount
                        + " USB write failed. Check the cable/OTG.");
            }
            Response r;
            try {
                r = readResponse(sliceTimeoutMs);
            } catch (Exception e) {
                throw new Exception("Chunk " + i + "/" + chunkCount + " was sent but "
                        + "no ACK arrived (" + e.getMessage() + "). It cannot be resent, "
                        + "as that would desync the protocol. Re-enter Download Mode and flash again.");
            }
            if (r.type == STATUS_FAIL) {
                throw new Exception("Phone rejected chunk " + i + " (status " + r.value
                        + "). This may be a file/partition mismatch or OEM lock.");
            }
            if (r.type != 0) {
                throw new Exception("Chunk ACK type mismatch: 0x"
                        + Integer.toHexString(r.type));
            }
            if (r.value != i) {
                throw new Exception("Chunk ACK index mismatch: expected " + i
                        + " got " + r.value);
            }
            long sliceDone = Math.min(slice.length, (long) (i + 1) * packetSize);
            listener.progress(doneBeforeSlice + sliceDone, totalAll, item.displayName);
            int pct = (int) (sliceDone * 100 / slice.length);
            if (pct >= lastLoggedPct + 10 || pct == 100) {
                lastLoggedPct = pct;
                listener.log(item.displayName + " " + pct + "% (chunk "
                        + (i + 1) + "/" + chunkCount + ")");
            }
        }

        Pit.Entry p = item.partition;
        byte[] endCmd;
        if (protocolVersion >= 3 || p.binaryType == 0) {
            // Unified: magic 0, slice size, binary type, device type, partition id, eof
            endCmd = command(CMD_TRANSMIT, 3, 0, slice.length, p.binaryType, p.deviceType,
                    p.partitionId, lastSlice ? 1 : 0);
        } else {
            // Legacy modem: magic 1, slice size, unknown1=0 (Heimdall/odin4;
            // not binaryType), device type, eof, reserved, id
            endCmd = command(CMD_TRANSMIT, 3, 1, slice.length, 0, p.deviceType,
                    lastSlice ? 1 : 0, 0, p.partitionId);
        }
        // Heimdall end packet: empty transfer before AND after (the one after
        // is sent by sendCommand's ZLP).
        if (io.needsEmptyPacketAfterCommand()) io.sendEmptyPacket();
        v = request(endCmd, sliceTimeoutMs);
        listener.log("Commit reply " + item.displayName + " -> " + p.partitionName
                + ": " + v + " (id " + p.partitionId + ", binary " + p.binaryType
                + ", device " + p.deviceType + ", eof " + (lastSlice ? 1 : 0) + ")");
        if (v != 0) throw new Exception("Slice commit failed for " + item.displayName + ": " + v);
    }
}
