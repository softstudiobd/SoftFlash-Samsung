package com.softstudio.softflash;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Minimal ustar reader for Odin .tar / .tar.md5 firmware packages.
 *  Entries are exposed as (name, offset, size) into the source file so
 *  multi-GB system images never need to be loaded into RAM. */
public final class Tar {
    public static final class Entry {
        public String name;
        public long offset; // start of file data inside the tar
        public long size;
        public String baseName() {
            int s = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
            return s >= 0 ? name.substring(s + 1) : name;
        }
    }

    public final File file;
    public final List<Entry> entries = new ArrayList<>();

    private Tar(File file) { this.file = file; }

    public static boolean looksLikeTar(File f) {
        String n = f.getName().toLowerCase();
        return n.endsWith(".tar") || n.endsWith(".tar.md5");
    }

    public static Tar open(File f) throws IOException {
        Tar tar = new Tar(f);
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long pos = 0;
            byte[] header = new byte[512];
            while (pos + 512 <= raf.length()) {
                raf.seek(pos);
                raf.readFully(header);
                if (isZeroBlock(header)) break;
                String name = fixed(header, 0, 100);
                if (name.isEmpty()) break;
                String prefix = fixed(header, 345, 155);
                if (!prefix.isEmpty()) name = prefix + "/" + name;
                long size = parseOctal(header, 124, 12);
                byte type = header[156];
                if (type == 0 || type == '0') {
                    Entry e = new Entry();
                    e.name = name;
                    e.offset = pos + 512;
                    e.size = size;
                    tar.entries.add(e);
                }
                pos += 512 + ((size + 511) / 512) * 512;
            }
        }
        if (tar.entries.isEmpty()) throw new IOException("No files inside tar: " + f.getName());
        return tar;
    }

    public Entry find(String baseName) {
        for (Entry e : entries) {
            if (e.baseName().equalsIgnoreCase(baseName)) return e;
        }
        return null;
    }

    /** Read a small entry fully (recovery images, PIT). Refuses huge entries. */
    public byte[] readEntry(Entry e, long maxBytes) throws IOException {
        if (e.size > maxBytes) throw new IOException(e.baseName() + " too big: " + e.size);
        byte[] data = new byte[(int) e.size];
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(e.offset);
            raf.readFully(data);
        }
        return data;
    }

    /** Odin .tar.md5 = tar payload + appended "<md5>  <name>" trailer.
     *  Returns TRUE/FALSE, or null when no trailer is recognised. */
    public Boolean verifyMd5Trailer() {
        if (!file.getName().toLowerCase().endsWith(".md5")) return null;
        try {
            long len = file.length();
            int tailLen = (int) Math.min(len, 512);
            byte[] tail = new byte[tailLen];
            try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                raf.seek(len - tailLen);
                raf.readFully(tail);
            }
            String tailStr = new String(tail, StandardCharsets.US_ASCII);
            Matcher m = Pattern.compile("([0-9a-fA-F]{32})[ \\t]+\\S+\\s*$").matcher(tailStr);
            if (!m.find()) return null;
            String expected = m.group(1).toLowerCase();
            long payloadLen = (len - tailLen) + m.start();
            MessageDigest md = MessageDigest.getInstance("MD5");
            try (FileInputStream in = new FileInputStream(file)) {
                byte[] buf = new byte[1 << 20];
                long remaining = payloadLen;
                while (remaining > 0) {
                    int r = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                    if (r < 0) break;
                    md.update(buf, 0, r);
                    remaining -= r;
                }
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : md.digest()) hex.append(String.format("%02x", b));
            return hex.toString().equals(expected);
        } catch (Exception ex) {
            return null;
        }
    }

    private static boolean isZeroBlock(byte[] h) {
        for (byte b : h) if (b != 0) return false;
        return true;
    }

    private static String fixed(byte[] b, int off, int len) {
        int end = off;
        int max = Math.min(off + len, b.length);
        while (end < max && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.US_ASCII).trim();
    }

    private static long parseOctal(byte[] b, int off, int len) {
        // GNU base-256 size encoding (high bit set) for very large files.
        if ((b[off] & 0x80) != 0) {
            long v = b[off] & 0x7F;
            for (int i = 1; i < len; i++) v = (v << 8) | (b[off + i] & 0xFF);
            return v;
        }
        long v = 0;
        for (int i = 0; i < len; i++) {
            byte c = b[off + i];
            if (c == 0 || c == ' ') {
                if (v > 0) break;
                continue;
            }
            if (c < '0' || c > '7') break;
            v = v * 8 + (c - '0');
        }
        return v;
    }
}
