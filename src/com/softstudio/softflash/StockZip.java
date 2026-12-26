package com.softstudio.softflash;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Stock firmware zip extractor based on the ZIP central directory.
 *
 * SAMFW firmware zips use ZIP64 extra fields and data descriptors: the
 * local header carries zero / 0xFFFFFFFF sizes and the real sizes live
 * only in the central directory. Android's ZipInputStream reads local
 * headers sequentially and dies on such entries with
 * "invalid entry size (expected 0 but got N bytes)".
 *
 * This reader parses the (ZIP64) end-of-central-directory and the
 * central directory, then copies each wanted entry straight from its
 * local-header data offset, verifying size and CRC32. Stored and
 * deflated entries are supported; anything else is rejected loudly
 * before any flash starts.
 */
public final class StockZip {
    private StockZip() {}

    private static final long SIG_LOCAL = 0x04034b50L;
    private static final long SIG_CENTRAL = 0x02014b50L;
    private static final long SIG_EOCD = 0x06054b50L;
    private static final long SIG_ZIP64_EOCD = 0x06064b50L;
    private static final long SIG_ZIP64_LOCATOR = 0x07064b50L;

    static final class Entry {
        String name;
        int flags;
        int method;
        long crc;
        long compressedSize;
        long size;
        long localOffset;
    }

    /** Extract wanted entries (predicate gets the base file name). */
    public static List<File> extract(File zip, File dir, Predicate<String> wanted,
                              Consumer<String> log) throws Exception {
        if (!dir.exists() && !dir.mkdirs()) {
            throw new Exception("Could not create the extract folder: " + dir);
        }
        List<File> out = new ArrayList<>();
        try (RandomAccessFile raf = new RandomAccessFile(zip, "r")) {
            List<Entry> entries = readCentralDirectory(raf);
            for (Entry entry : entries) {
                String base = entry.name.substring(entry.name.lastIndexOf('/') + 1);
                if (base.isEmpty() || entry.name.endsWith("/")) continue;
                if (!wanted.test(base)) continue;
                if ((entry.flags & 0x1) != 0) {
                    throw new Exception(base + " is an encrypted zip entry, which is not supported.");
                }
                if (entry.method != 0 && entry.method != 8) {
                    throw new Exception(base + " compression method " + entry.method
                            + " is not supported (stored/deflate required).");
                }
                long usable = dir.getUsableSpace();
                if (usable > 0 && usable < entry.size) {
                    throw new Exception("Not enough storage space: extracting " + base + " needs "
                            + (entry.size / (1024 * 1024)) + " MB, but only "
                            + (usable / (1024 * 1024)) + " MB.");
                }
                File dest = uniqueDest(dir, base, out);
                log.accept("Extracting: " + base + " (" + (entry.size / (1024 * 1024)) + " MB)");
                try {
                    extractEntry(raf, entry, dest);
                } catch (Exception e) {
                    // So a partial file is never flashed by mistake.
                    if (dest.exists()) dest.delete();
                    throw e;
                }
                out.add(dest);
            }
        }
        return out;
    }

    private static File uniqueDest(File dir, String base, List<File> already) {
        File dest = new File(dir, base);
        int n = 2;
        while (already.contains(dest)) {
            int dot = base.indexOf('.');
            String renamed = dot > 0
                    ? base.substring(0, dot) + "-" + n + base.substring(dot)
                    : base + "-" + n;
            dest = new File(dir, renamed);
            n++;
        }
        return dest;
    }

    private static void extractEntry(RandomAccessFile raf, Entry entry, File dest)
            throws Exception {
        if (entry.localOffset < 0 || entry.localOffset + 30 > raf.length()) {
            throw new Exception(entry.name + " has an invalid local header offset (zip corrupted?).");
        }
        raf.seek(entry.localOffset);
        byte[] local = new byte[30];
        raf.readFully(local);
        if (u32(local, 0) != SIG_LOCAL) {
            throw new Exception(entry.name + " local header signature does not match (zip corrupted?).");
        }
        int nameLen = u16(local, 26);
        int extraLen = u16(local, 28);
        long dataOffset = entry.localOffset + 30L + nameLen + extraLen;
        if (dataOffset + entry.compressedSize > raf.length()) {
            throw new Exception(entry.name + " data extends beyond the zip file (zip corrupted?).");
        }
        raf.seek(dataOffset);
        InputStream raw = new SegmentInputStream(raf, entry.compressedSize);
        InputStream in = entry.method == 8
                ? new InflaterInputStream(raw, new Inflater(true), 1 << 16)
                : raw;
        CRC32 crc = new CRC32();
        long written = 0;
        byte[] buf = new byte[1 << 20];
        try (OutputStream os = new BufferedOutputStream(new FileOutputStream(dest), 1 << 20)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n == 0) continue;
                os.write(buf, 0, n);
                crc.update(buf, 0, n);
                written += n;
                if (written > entry.size) {
                    throw new Exception(entry.name + " size is larger than in the central directory"
                            + " (zip corrupted?).");
                }
            }
        } finally {
            try { in.close(); } catch (IOException ignored) {}
        }
        if (written != entry.size) {
            throw new Exception(entry.name + " extracted size does not match: expected "
                    + entry.size + " bytes, got " + written + " bytes.");
        }
        if (crc.getValue() != entry.crc) {
            throw new Exception(entry.name + " CRC mismatch — zip is corrupted, download it again.");
        }
    }

    static List<Entry> readCentralDirectory(RandomAccessFile raf) throws Exception {
        long fileLen = raf.length();
        if (fileLen < 22) throw new Exception("Zip file is too small / corrupted.");
        int tailLen = (int) Math.min(fileLen, 22 + 65535);
        byte[] tail = new byte[tailLen];
        raf.seek(fileLen - tailLen);
        raf.readFully(tail);
        int eocdAt = -1;
        for (int i = tailLen - 22; i >= 0; i--) {
            if (u32(tail, i) == SIG_EOCD && i + 22 + u16(tail, i + 20) == tailLen) {
                eocdAt = i;
                break;
            }
        }
        if (eocdAt < 0) {
            throw new Exception("Zip central directory not found (zip corrupted / download incomplete?).");
        }
        long eocdOffset = fileLen - tailLen + eocdAt;
        int disk = u16(tail, eocdAt + 4);
        int cdDisk = u16(tail, eocdAt + 6);
        long totalEntries = u16(tail, eocdAt + 10);
        long cdSize = u32(tail, eocdAt + 12);
        long cdOffset = u32(tail, eocdAt + 16);
        if (disk != 0 || cdDisk != 0) {
            throw new Exception("Multi-disk zip is not supported.");
        }
        boolean zip64 = totalEntries == 0xFFFF || cdSize == 0xFFFFFFFFL
                || cdOffset == 0xFFFFFFFFL;
        if (zip64) {
            long[] zip64Info = readZip64End(raf, eocdOffset);
            totalEntries = zip64Info[0];
            cdSize = zip64Info[1];
            cdOffset = zip64Info[2];
        }
        if (cdOffset < 0 || cdOffset + cdSize > fileLen) {
            throw new Exception("Zip central directory extends beyond the file (zip corrupted?).");
        }
        List<Entry> entries = new ArrayList<>();
        raf.seek(cdOffset);
        byte[] header = new byte[46];
        for (long i = 0; i < totalEntries; i++) {
            raf.readFully(header);
            if (u32(header, 0) != SIG_CENTRAL) {
                throw new Exception("Zip central directory entry " + i + " signature does not match.");
            }
            Entry entry = new Entry();
            entry.flags = u16(header, 8);
            entry.method = u16(header, 10);
            entry.crc = u32(header, 16);
            entry.compressedSize = u32(header, 20);
            entry.size = u32(header, 24);
            int nameLen = u16(header, 28);
            int extraLen = u16(header, 30);
            int commentLen = u16(header, 32);
            long diskStart = u16(header, 34);
            entry.localOffset = u32(header, 42);
            byte[] nameBytes = new byte[nameLen];
            raf.readFully(nameBytes);
            entry.name = new String(nameBytes, StandardCharsets.UTF_8);
            byte[] extra = new byte[extraLen];
            raf.readFully(extra);
            if (commentLen > 0) raf.skipBytes(commentLen);
            applyZip64Extra(entry, extra, diskStart);
            entries.add(entry);
        }
        return entries;
    }

    /** ZIP64 extra field: values appear only for fields set to all-ones,
     *  in order uncompressed size, compressed size, local offset, disk. */
    private static void applyZip64Extra(Entry entry, byte[] extra, long diskStart)
            throws Exception {
        boolean needSize = entry.size == 0xFFFFFFFFL;
        boolean needCompressed = entry.compressedSize == 0xFFFFFFFFL;
        boolean needOffset = entry.localOffset == 0xFFFFFFFFL;
        boolean needDisk = diskStart == 0xFFFF;
        if (!needSize && !needCompressed && !needOffset && !needDisk) return;
        int pos = 0;
        while (pos + 4 <= extra.length) {
            int tag = u16(extra, pos);
            int len = u16(extra, pos + 2);
            pos += 4;
            if (pos + len > extra.length) break;
            if (tag == 0x0001) {
                int p = pos;
                if (needSize) { entry.size = u64(extra, p); p += 8; }
                if (needCompressed) { entry.compressedSize = u64(extra, p); p += 8; }
                if (needOffset) { entry.localOffset = u64(extra, p); p += 8; }
                if (needDisk) {
                    long disk = u32(extra, p);
                    if (disk != 0) throw new Exception("Multi-disk zip is not supported.");
                }
                return;
            }
            pos += len;
        }
        throw new Exception(entry.name + " ZIP64 extra field not found (zip corrupted?).");
    }

    private static long[] readZip64End(RandomAccessFile raf, long eocdOffset) throws Exception {
        if (eocdOffset < 20) throw new Exception("ZIP64 locator not found (zip corrupted?).");
        byte[] locator = new byte[20];
        raf.seek(eocdOffset - 20);
        raf.readFully(locator);
        if (u32(locator, 0) != SIG_ZIP64_LOCATOR) {
            throw new Exception("ZIP64 locator not found (zip corrupted?).");
        }
        long zip64Offset = u64(locator, 8);
        if (zip64Offset < 0 || zip64Offset + 56 > raf.length()) {
            throw new Exception("ZIP64 record extends beyond the file (zip corrupted?).");
        }
        byte[] record = new byte[56];
        raf.seek(zip64Offset);
        raf.readFully(record);
        if (u32(record, 0) != SIG_ZIP64_EOCD) {
            throw new Exception("ZIP64 record signature does not match (zip corrupted?).");
        }
        long totalEntries = u64(record, 32);
        long cdSize = u64(record, 40);
        long cdOffset = u64(record, 48);
        return new long[]{totalEntries, cdSize, cdOffset};
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static long u32(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }

    private static long u64(byte[] b, int off) {
        return u32(b, off) | (u32(b, off + 4) << 32);
    }

    /** Bounded view over the next N bytes of the RandomAccessFile. */
    private static final class SegmentInputStream extends InputStream {
        private final RandomAccessFile raf;
        private long remaining;

        SegmentInputStream(RandomAccessFile raf, long length) {
            this.raf = raf;
            this.remaining = length;
        }

        @Override public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = raf.read();
            if (b >= 0) remaining--;
            return b;
        }

        @Override public int read(byte[] buf, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int want = (int) Math.min(len, remaining);
            int n = raf.read(buf, off, want);
            if (n > 0) remaining -= n;
            return n;
        }

        @Override public long skip(long n) throws IOException {
            long skipped = Math.min(n, remaining);
            raf.seek(raf.getFilePointer() + skipped);
            remaining -= skipped;
            return skipped;
        }

        @Override public int available() {
            return (int) Math.min(remaining, Integer.MAX_VALUE);
        }
    }
}
