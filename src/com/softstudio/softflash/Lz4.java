package com.softstudio.softflash;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Pure-Java LZ4 frame decoder for Samsung stock firmware images
 * (sboot.bin.lz4, boot.img.lz4, system.img.lz4, ... in BL/AP/CP/CSC tars).
 *
 * Streaming: a multi-GB system.img.lz4 is decompressed slice-by-slice
 * during flashing, never loaded into RAM and never written to a huge
 * temp file. Supports the standard LZ4 frame format (block-linked and
 * block-independent, optional content size, block/content xxHash32
 * checksums, skippable frames, concatenated frames) and the legacy
 * frame format. Checksums are verified; a corrupt image fails the
 * pre-flash scan before anything is written to the phone.
 */
public final class Lz4 {
    private Lz4() {}

    private static final int MAGIC_FRAME = 0x184D2204;
    private static final int MAGIC_LEGACY = 0x184C2102;
    private static final int MAGIC_SKIPPABLE_MIN = 0x184D2A50;
    private static final int MAGIC_SKIPPABLE_MAX = 0x184D2A5F;

    // Decompressed-size cache so the pre-flash scan is not repeated when
    // the flash plan is built inside the Odin session.
    private static final Map<String, Long> SIZE_CACHE = new HashMap<>();

    private static String cacheKey(File f, long offset, long size) {
        return f.getAbsolutePath() + "|" + f.length() + "|" + f.lastModified()
                + "|" + offset + "|" + size;
    }

    /** Full decompression scan (checksums verified). Returns output size. */
    public static long decompressedSize(File f, long offset, long size) throws IOException {
        String key = cacheKey(f, offset, size);
        synchronized (SIZE_CACHE) {
            Long cached = SIZE_CACHE.get(key);
            if (cached != null) return cached;
        }
        long total;
        try (Reader r = new Reader(f, offset, size)) {
            byte[] buf = new byte[1 << 20];
            while (r.read(buf, 0, buf.length) >= 0) {
                // discard; read() verifies checksums at frame end
            }
            total = r.totalOut();
        }
        synchronized (SIZE_CACHE) {
            if (SIZE_CACHE.size() > 64) SIZE_CACHE.clear();
            SIZE_CACHE.put(key, total);
        }
        return total;
    }

    /** Decompress a (small) entry to a file, refusing output over maxBytes. */
    public static long extractToFile(File f, long offset, long size,
                                     File out, long maxBytes) throws IOException {
        long total = 0;
        try (Reader r = new Reader(f, offset, size);
             OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = r.read(buf, 0, buf.length)) >= 0) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException("LZ4 decompressed image too big: > "
                            + maxBytes + " bytes");
                }
                os.write(buf, 0, n);
            }
        }
        return total;
    }

    // ------------------------------------------------------------- xxHash32

    static final class XxHash32 {
        private static final int P1 = 0x9E3779B1;
        private static final int P2 = 0x85EBCA77;
        private static final int P3 = 0xC2B2AE3D;
        private static final int P4 = 0x27D4EB2F;
        private static final int P5 = 0x165667B1;

        private int v1 = P1 + P2;
        private int v2 = P2;
        private int v3 = 0;
        private int v4 = -P1;
        private long total = 0;
        private final byte[] tail = new byte[16];
        private int tailLen = 0;

        private static int round(int acc, int input) {
            return Integer.rotateLeft(acc + input * P2, 13) * P1;
        }

        private static int le32(byte[] b, int off) {
            return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                    | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
        }

        void update(byte[] b, int off, int len) {
            total += len;
            int p = off;
            int end = off + len;
            if (tailLen > 0) {
                int take = Math.min(16 - tailLen, len);
                System.arraycopy(b, p, tail, tailLen, take);
                tailLen += take;
                p += take;
                if (tailLen == 16) {
                    v1 = round(v1, le32(tail, 0));
                    v2 = round(v2, le32(tail, 4));
                    v3 = round(v3, le32(tail, 8));
                    v4 = round(v4, le32(tail, 12));
                    tailLen = 0;
                }
            }
            while (p + 16 <= end) {
                v1 = round(v1, le32(b, p));
                v2 = round(v2, le32(b, p + 4));
                v3 = round(v3, le32(b, p + 8));
                v4 = round(v4, le32(b, p + 12));
                p += 16;
            }
            if (p < end) {
                System.arraycopy(b, p, tail, 0, end - p);
                tailLen = end - p;
            }
        }

        int digest() {
            int h;
            if (total >= 16) {
                h = Integer.rotateLeft(v1, 1) + Integer.rotateLeft(v2, 7)
                        + Integer.rotateLeft(v3, 12) + Integer.rotateLeft(v4, 18);
            } else {
                h = P5;
            }
            h += (int) total;
            int p = 0;
            while (p + 4 <= tailLen) {
                h = Integer.rotateLeft(h + le32(tail, p) * P3, 17) * P4;
                p += 4;
            }
            while (p < tailLen) {
                h = Integer.rotateLeft(h + (tail[p] & 0xFF) * P5, 11) * P1;
                p++;
            }
            h ^= h >>> 15;
            h *= P2;
            h ^= h >>> 13;
            h *= P3;
            h ^= h >>> 16;
            return h;
        }

        static int hash(byte[] b, int off, int len) {
            XxHash32 h = new XxHash32();
            h.update(b, off, len);
            return h.digest();
        }
    }

    // --------------------------------------------------------------- Reader

    /** Streaming decoder over a byte range of a file (a tar entry). */
    public static final class Reader implements Closeable {
        private final InputStream in;
        private long remaining;          // compressed bytes not yet consumed
        private boolean finished = false;

        // Current frame state
        private boolean inFrame = false;
        private boolean legacy = false;
        private boolean blockChecksum = false;
        private boolean contentChecksum = false;
        private long contentSize = -1;   // per frame, -1 = unknown
        private long frameOut = 0;
        private int blockMax = 64 * 1024;
        private XxHash32 contentHash;

        // Decoded block waiting to be handed out
        private byte[] outBuf = new byte[0];
        private int outPos = 0;
        private int outLen = 0;

        // Last 64 KB of output, for block-linked matches
        private final byte[] history = new byte[65536];
        private int historyLen = 0;

        private long totalOut = 0;

        public Reader(File f, long offset, long size) throws IOException {
            FileInputStream fis = new FileInputStream(f);
            try {
                long skipped = 0;
                while (skipped < offset) {
                    long s = fis.skip(offset - skipped);
                    if (s <= 0) throw new IOException("LZ4 entry offset beyond file");
                    skipped += s;
                }
            } catch (IOException e) {
                try { fis.close(); } catch (IOException ignored) {}
                throw e;
            }
            this.in = new BufferedInputStream(fis, 1 << 20);
            this.remaining = size;
        }

        public long totalOut() { return totalOut; }

        /** Returns bytes read, or -1 at verified end of stream. */
        public int read(byte[] buf, int off, int len) throws IOException {
            if (len == 0) return 0;
            while (outPos >= outLen) {
                if (finished) return -1;
                decodeNextBlock();
                if (finished && outPos >= outLen) return -1;
            }
            int n = Math.min(len, outLen - outPos);
            System.arraycopy(outBuf, outPos, buf, off, n);
            outPos += n;
            return n;
        }

        @Override public void close() throws IOException {
            in.close();
        }

        // ---------------------------------------------------- input helpers

        private int readRaw(byte[] b, int off, int len) throws IOException {
            int got = 0;
            while (got < len) {
                if (remaining <= 0) break;
                int want = (int) Math.min(len - got, remaining);
                int n = in.read(b, off + got, want);
                if (n < 0) break;
                got += n;
                remaining -= n;
            }
            return got;
        }

        private byte[] readExact(int len, String what) throws IOException {
            byte[] b = new byte[len];
            int got = readRaw(b, 0, len);
            if (got < len) {
                throw new IOException("LZ4 truncated (" + what + "): "
                        + got + "/" + len + " bytes");
            }
            return b;
        }

        private static int le32(byte[] b, int off) {
            return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                    | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
        }

        private static long le64(byte[] b, int off) {
            return (le32(b, off) & 0xFFFFFFFFL) | ((long) le32(b, off + 4) << 32);
        }

        // ------------------------------------------------------ frame logic

        private void decodeNextBlock() throws IOException {
            outPos = 0;
            outLen = 0;
            if (!inFrame) {
                if (!startFrame()) {
                    finished = true;
                    return;
                }
            }
            if (legacy && remaining <= 0) {
                endFrame();
                finished = true;
                return;
            }
            byte[] sizeBytes = readExact(4, "block size");
            int rawSize = le32(sizeBytes, 0);
            if (rawSize == 0) {
                endFrame();
                // Loop into a possible concatenated frame on next call.
                decodeNextBlock();
                return;
            }
            boolean uncompressed = (rawSize & 0x80000000) != 0;
            int blockSize = rawSize & 0x7FFFFFFF;
            int limit = legacy ? (8 << 20) : blockMax;
            if (blockSize <= 0 || blockSize > limit + (limit / 255) + 64) {
                throw new IOException("LZ4 block size invalid: " + blockSize);
            }
            byte[] block = readExact(blockSize, "block data");
            if (!legacy && blockChecksum) {
                int stored = le32(readExact(4, "block checksum"), 0);
                int actual = XxHash32.hash(block, 0, block.length);
                if (stored != actual) {
                    throw new IOException("LZ4 block checksum mismatch — file corrupted");
                }
            }
            if (uncompressed) {
                outBuf = block;
                outLen = block.length;
            } else {
                int cap = legacy ? (8 << 20) : blockMax;
                byte[] decoded = new byte[cap];
                outLen = decodeBlock(block, decoded);
                outBuf = decoded;
            }
            outPos = 0;
            frameOut += outLen;
            totalOut += outLen;
            if (contentHash != null) contentHash.update(outBuf, 0, outLen);
            rememberHistory(outBuf, outLen);
        }

        /** @return false when no more frames (clean end of entry). */
        private boolean startFrame() throws IOException {
            // Skip zero padding some Samsung tars leave after the frame.
            while (true) {
                if (remaining <= 0) return false;
                byte[] magicBytes = new byte[4];
                int got = readRaw(magicBytes, 0, 4);
                if (got == 0) return false;
                if (got < 4) {
                    for (int i = 0; i < got; i++) {
                        if (magicBytes[i] != 0) {
                            throw new IOException("LZ4 trailing garbage after frame");
                        }
                    }
                    return false;
                }
                int magic = le32(magicBytes, 0);
                if (magic == 0) continue; // padding
                if (magic >= MAGIC_SKIPPABLE_MIN && magic <= MAGIC_SKIPPABLE_MAX) {
                    int skip = le32(readExact(4, "skippable frame size"), 0);
                    if (skip < 0 || skip > remaining) {
                        throw new IOException("LZ4 skippable frame size invalid");
                    }
                    byte[] sink = new byte[Math.min(skip, 65536)];
                    int left = skip;
                    while (left > 0) {
                        int n = readRaw(sink, 0, Math.min(left, sink.length));
                        if (n <= 0) throw new IOException("LZ4 skippable frame truncated");
                        left -= n;
                    }
                    continue;
                }
                if (magic == MAGIC_LEGACY) {
                    legacy = true;
                    blockChecksum = false;
                    contentChecksum = false;
                    contentSize = -1;
                    contentHash = null;
                    frameOut = 0;
                    historyLen = 0;
                    inFrame = true;
                    return true;
                }
                if (magic != MAGIC_FRAME) {
                    throw new IOException(String.format(
                            "LZ4 magic mismatch: 0x%08X — this is not an LZ4 frame, check the file",
                            magic));
                }
                break;
            }
            legacy = false;
            byte[] flgBd = readExact(2, "frame header");
            int flg = flgBd[0] & 0xFF;
            int bd = flgBd[1] & 0xFF;
            int version = (flg >> 6) & 0x3;
            if (version != 1) throw new IOException("LZ4 frame version unsupported: " + version);
            blockChecksum = (flg & 0x10) != 0;
            boolean hasContentSize = (flg & 0x08) != 0;
            contentChecksum = (flg & 0x04) != 0;
            boolean hasDictId = (flg & 0x01) != 0;
            int blockMaxCode = (bd >> 4) & 0x7;
            switch (blockMaxCode) {
                case 4: blockMax = 64 * 1024; break;
                case 5: blockMax = 256 * 1024; break;
                case 6: blockMax = 1024 * 1024; break;
                case 7: blockMax = 4 * 1024 * 1024; break;
                default: throw new IOException("LZ4 block max size code invalid: " + blockMaxCode);
            }
            // Header bytes covered by the header checksum: FLG..last optional.
            byte[] headerExtra = new byte[(hasContentSize ? 8 : 0) + (hasDictId ? 4 : 0)];
            if (headerExtra.length > 0) {
                headerExtra = readExact(headerExtra.length, "frame header fields");
            }
            contentSize = hasContentSize ? le64(headerExtra, 0) : -1;
            int hc = readExact(1, "header checksum")[0] & 0xFF;
            XxHash32 hh = new XxHash32();
            hh.update(flgBd, 0, 2);
            if (headerExtra.length > 0) hh.update(headerExtra, 0, headerExtra.length);
            int expectedHc = (hh.digest() >> 8) & 0xFF;
            if (hc != expectedHc) {
                throw new IOException("LZ4 header checksum mismatch — file corrupted");
            }
            frameOut = 0;
            historyLen = 0;
            contentHash = contentChecksum ? new XxHash32() : null;
            inFrame = true;
            return true;
        }

        private void endFrame() throws IOException {
            if (!legacy && contentChecksum) {
                int stored = le32(readExact(4, "content checksum"), 0);
                int actual = contentHash.digest();
                if (stored != actual) {
                    throw new IOException("LZ4 content checksum mismatch — file corrupted");
                }
            }
            if (contentSize >= 0 && frameOut != contentSize) {
                throw new IOException("LZ4 content size mismatch: header "
                        + contentSize + ", decoded " + frameOut);
            }
            inFrame = false;
            legacy = false;
            contentHash = null;
        }

        private void rememberHistory(byte[] b, int len) {
            if (len >= history.length) {
                System.arraycopy(b, len - history.length, history, 0, history.length);
                historyLen = history.length;
            } else {
                int keep = Math.min(historyLen, history.length - len);
                System.arraycopy(history, historyLen - keep, history, 0, keep);
                System.arraycopy(b, 0, history, keep, len);
                historyLen = keep + len;
            }
        }

        /** Decode one LZ4 block into out; returns decoded length. */
        private int decodeBlock(byte[] src, byte[] out) throws IOException {
            int sp = 0;
            int op = 0;
            while (sp < src.length) {
                int token = src[sp++] & 0xFF;
                int literalLen = token >> 4;
                if (literalLen == 15) {
                    int extra;
                    do {
                        if (sp >= src.length) throw new IOException("LZ4 literal length truncated");
                        extra = src[sp++] & 0xFF;
                        literalLen += extra;
                    } while (extra == 255);
                }
                if (sp + literalLen > src.length) {
                    throw new IOException("LZ4 literals overrun block");
                }
                if (op + literalLen > out.length) {
                    throw new IOException("LZ4 decoded block overruns block max size");
                }
                System.arraycopy(src, sp, out, op, literalLen);
                sp += literalLen;
                op += literalLen;
                if (sp >= src.length) break; // last sequence: literals only
                if (sp + 2 > src.length) throw new IOException("LZ4 match offset truncated");
                int offset = (src[sp] & 0xFF) | ((src[sp + 1] & 0xFF) << 8);
                sp += 2;
                if (offset == 0) throw new IOException("LZ4 match offset 0 — corrupted");
                int matchLen = token & 0x0F;
                if (matchLen == 15) {
                    int extra;
                    do {
                        if (sp >= src.length) throw new IOException("LZ4 match length truncated");
                        extra = src[sp++] & 0xFF;
                        matchLen += extra;
                    } while (extra == 255);
                }
                matchLen += 4;
                if (op + matchLen > out.length) {
                    throw new IOException("LZ4 decoded block overruns block max size");
                }
                // Match source may reach into the previous blocks' history
                // (block-linked frames) and may overlap the output.
                long available = (long) historyLen + op;
                if (offset > available) {
                    throw new IOException("LZ4 match offset beyond history — corrupted");
                }
                for (int i = 0; i < matchLen; i++) {
                    long srcPos = available - offset + i;
                    byte v;
                    if (srcPos < historyLen) {
                        v = history[(int) srcPos];
                    } else {
                        v = out[(int) (srcPos - historyLen)];
                    }
                    out[op++] = v;
                }
            }
            return op;
        }
    }
}
