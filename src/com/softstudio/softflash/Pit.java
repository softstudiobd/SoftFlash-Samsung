package com.softstudio.softflash;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Samsung PIT (Partition Information Table) parser.
 *  Header 28 bytes: magic 0x12349876, entry count, project/cpu tags.
 *  Entries 132 bytes each. */
public final class Pit {
    public static final int MAGIC = 0x12349876;
    public static final int HEADER_SIZE = 28;
    public static final int ENTRY_SIZE = 132;

    public static final class Entry {
        public int binaryType;      // 0 = AP, 1 = CP (modem)
        public int deviceType;      // 2 = MMC, 8 = UFS
        public int partitionId;
        public int attributes;
        public int updateAttributes;
        public int startBlock;
        public int blockCount;
        public String partitionName = "";
        public String flashFilename = "";
        public String fotaFilename = "";

        public long sizeBytes() {
            long block = (deviceType == 8) ? 4096L : 512L;
            return blockCount * block;
        }
    }

    public String projectName = "";
    public final List<Entry> entries = new ArrayList<>();

    public Entry byName(String name) {
        for (Entry e : entries) {
            if (e.partitionName.equalsIgnoreCase(name)) return e;
        }
        return null;
    }

    public Entry byFlashFilename(String filename) {
        String base = filename;
        int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (slash >= 0) base = base.substring(slash + 1);
        for (Entry e : entries) {
            if (!e.flashFilename.isEmpty() && e.flashFilename.equalsIgnoreCase(base)) return e;
        }
        return null;
    }

    public static Pit parse(byte[] data) throws Exception {
        if (data == null || data.length < HEADER_SIZE) throw new Exception("PIT too small");
        int magic = le32(data, 0);
        if (magic != MAGIC) {
            throw new Exception(String.format("PIT magic mismatch: 0x%08X (expected 0x12349876)", magic));
        }
        int count = le32(data, 4);
        if (count <= 0 || count > 512) throw new Exception("PIT entry count invalid: " + count);
        int need = HEADER_SIZE + count * ENTRY_SIZE;
        if (data.length < need) {
            throw new Exception("PIT truncated: have " + data.length + " bytes, need " + need);
        }
        Pit pit = new Pit();
        pit.projectName = fixedString(data, 8, 8);
        for (int i = 0; i < count; i++) {
            int off = HEADER_SIZE + i * ENTRY_SIZE;
            Entry e = new Entry();
            e.binaryType = le32(data, off);
            e.deviceType = le32(data, off + 4);
            e.partitionId = le32(data, off + 8);
            e.attributes = le32(data, off + 12);
            e.updateAttributes = le32(data, off + 16);
            e.startBlock = le32(data, off + 20);
            e.blockCount = le32(data, off + 24);
            e.partitionName = fixedString(data, off + 36, 32);
            e.flashFilename = fixedString(data, off + 68, 32);
            e.fotaFilename = fixedString(data, off + 100, 32);
            pit.entries.add(e);
        }
        return pit;
    }

    static int le32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    static String fixedString(byte[] b, int off, int len) {
        int end = off;
        int max = Math.min(off + len, b.length);
        while (end < max && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.US_ASCII).trim();
    }
}
