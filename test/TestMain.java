import com.softstudio.softflash.FlashPlan;
import com.softstudio.softflash.Lz4;
import com.softstudio.softflash.Odin;
import com.softstudio.softflash.Pit;
import com.softstudio.softflash.Tar;
import com.softstudio.softflash.StockZip;

import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Queue;

/** Host-side tests: packet layout, PIT parse, tar parse, and a full mock
 *  Download-Mode flash session against a simulated LOKE bootloader. */
public class TestMain {
    static int passed = 0, failed = 0;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (ok) passed++; else failed++;
    }

    static byte[] pitBytes() {
        // header 28 + 3 entries x 132
        byte[] d = new byte[28 + 3 * 132];
        put(d, 0, 0x12349876); put(d, 4, 3);
        System.arraycopy("ON7XELTE".getBytes(StandardCharsets.US_ASCII), 0, d, 8, 8);
        entry(d, 0, 0, 2, 80, "BOOTLOADER", "sboot.bin", 8192);
        entry(d, 1, 0, 2, 20, "RECOVERY", "recovery.img", 81920); // 40 MB
        entry(d, 2, 1, 2, 13, "RADIO", "modem.bin", 40960);
        return d;
    }

    static void entry(byte[] d, int idx, int bin, int dev, int id, String name, String file, int blocks) {
        int off = 28 + idx * 132;
        put(d, off, bin); put(d, off + 4, dev); put(d, off + 8, id);
        put(d, off + 24, blocks);
        System.arraycopy(name.getBytes(StandardCharsets.US_ASCII), 0, d, off + 36, name.length());
        System.arraycopy(file.getBytes(StandardCharsets.US_ASCII), 0, d, off + 68, file.length());
    }

    static void put(byte[] b, int off, int v) {
        b[off] = (byte) v; b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16); b[off + 3] = (byte) (v >> 24);
    }

    static int get(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    /** Simulated LOKE bootloader. */
    static final class MockLoke implements Odin.Transport {
        final ArrayDeque<byte[]> replies = new ArrayDeque<>();
        final List<byte[]> commands = new ArrayList<>();
        byte[] pit = pitBytes();
        int chunkIndex = 0;
        long dataBytes = 0;
        int dataWrites = 0;
        byte[] commitPacket;
        final List<byte[]> commits = new ArrayList<>();
        boolean sawClose = false;
        int emptyPackets = 0;
        boolean gadgetSerial = false;
        final List<Integer> closeSubs = new ArrayList<>();
        boolean captureData = false;
        final ByteArrayOutputStream captured = new ByteArrayOutputStream();
        // Quirk switches for bug-fix tests
        boolean leadingZlp = false;       // empty packet before LOKE
        boolean splitResponses = false;   // 8-byte replies arrive as 3+5
        boolean dropChunkAck = false;     // never ACK data chunks
        int sessionValue = 0x00028000;    // protocol v2

        private void reply(int type, int value) {
            byte[] r = new byte[8];
            put(r, 0, type); put(r, 4, value);
            replies.add(r);
        }

        @Override public boolean write(byte[] data, int offset, int length, int timeoutMs) {
            byte[] copy = Arrays.copyOfRange(data, offset, offset + length);
            if (length == 4 && "ODIN".equals(new String(copy, StandardCharsets.US_ASCII))) {
                if (leadingZlp) replies.add(new byte[0]);
                replies.add("LOKE".getBytes(StandardCharsets.US_ASCII));
                return true;
            }
            if (length == 1024) {
                commands.add(copy);
                int id = get(copy, 0), sub = get(copy, 4);
                if (id == 0x64 && sub == 0) reply(0x64, sessionValue);      // protocol v2
                else if (id == 0x64 && sub == 5) reply(0x64, 0);             // packet size
                else if (id == 0x64 && sub == 2) reply(0x64, 0);             // total bytes
                else if (id == 0x65 && sub == 1) reply(0x65, pit.length);    // pit dump size
                else if (id == 0x65 && sub == 2) {                           // pit block
                    int idx = get(copy, 8);
                    int from = idx * 500;
                    int len = Math.min(500, pit.length - from);
                    // Real device pads even the last partial block to full 500.
                    byte[] block = new byte[500];
                    System.arraycopy(pit, from, block, 0, len);
                    replies.add(block);
                }
                else if (id == 0x65 && sub == 3) reply(0x65, 0);             // pit end
                else if (id == 0x66 && sub == 0) { chunkIndex = 0; reply(0x66, 0); }
                else if (id == 0x66 && sub == 2) reply(0x66, 0);             // slice announce
                else if (id == 0x66 && sub == 3) { commitPacket = copy; commits.add(copy); reply(0x66, 0); }
                else if (id == 0x67) { closeSubs.add(sub); if (sub == 0) sawClose = true; reply(0x67, 0); }
                else reply(0xFFFFFFFF, -1);
                return true;
            }
            // data chunk
            if (captureData) captured.write(copy, 0, length);
            dataBytes += length;
            dataWrites++;
            if (!dropChunkAck) reply(0x00, chunkIndex++);
            return true;
        }

        @Override public int read(byte[] buffer, int length, int timeoutMs) {
            byte[] r = replies.poll();
            if (r == null) return -1;
            if (splitResponses && r.length == 8 && length >= 3) {
                System.arraycopy(r, 0, buffer, 0, 3);
                replies.addFirst(Arrays.copyOfRange(r, 3, 8));
                return 3;
            }
            int n = Math.min(length, r.length);
            System.arraycopy(r, 0, buffer, 0, n);
            if (n < r.length) replies.addFirst(Arrays.copyOfRange(r, n, r.length));
            return n;
        }

        @Override public void sendEmptyPacket() { emptyPackets++; }
        @Override public boolean needsEmptyPacketAfterCommand() { return gadgetSerial; }
    }


    static byte[] pitAllBytes() {
        byte[] d = new byte[28 + 6 * 132];
        put(d, 0, 0x12349876); put(d, 4, 6);
        System.arraycopy("ON7XELTE".getBytes(StandardCharsets.US_ASCII), 0, d, 8, 8);
        entry(d, 0, 0, 2, 80, "BOOTLOADER", "sboot.bin", 8192);
        entry(d, 1, 0, 2, 10, "BOOT", "boot.img", 65536);
        entry(d, 2, 0, 2, 11, "RECOVERY", "recovery.img", 77824);
        entry(d, 3, 0, 2, 21, "SYSTEM", "system.img", 100000);
        entry(d, 4, 1, 2, 14, "RADIO", "modem.bin", 40960);
        entry(d, 5, 0, 2, 22, "CACHE", "cache.img", 409600);
        return d;
    }

    static File makeTar(String prefix, String[] names, int[] sizes) throws Exception {
        File f = File.createTempFile(prefix, ".tar");
        try (FileOutputStream os = new FileOutputStream(f)) {
            for (int i = 0; i < names.length; i++) {
                byte[] header = new byte[512];
                System.arraycopy(names[i].getBytes(StandardCharsets.US_ASCII), 0,
                        header, 0, names[i].length());
                String sizeOctal = String.format("%011o\0", sizes[i]);
                System.arraycopy(sizeOctal.getBytes(StandardCharsets.US_ASCII), 0,
                        header, 124, 12);
                header[156] = '0';
                os.write(header);
                byte[] data = new byte[sizes[i]];
                if (sizes[i] >= 8) {
                    System.arraycopy("ANDROID!".getBytes(StandardCharsets.US_ASCII),
                            0, data, 0, 8);
                }
                os.write(data);
                os.write(new byte[(512 - sizes[i] % 512) % 512]);
            }
            os.write(new byte[1024]);
        }
        return f;
    }

    static File makeFile(String prefix, int size) throws Exception {
        File f = File.createTempFile(prefix, ".img");
        try (FileOutputStream os = new FileOutputStream(f)) {
            byte[] data = new byte[size];
            System.arraycopy("ANDROID!".getBytes(StandardCharsets.US_ASCII), 0, data, 0, 8);
            os.write(data);
        }
        return f;
    }


    static File makeTarData(String prefix, String[] names, byte[][] datas) throws Exception {
        File f = File.createTempFile(prefix, ".tar");
        try (FileOutputStream os = new FileOutputStream(f)) {
            for (int i = 0; i < names.length; i++) {
                byte[] header = new byte[512];
                System.arraycopy(names[i].getBytes(StandardCharsets.US_ASCII), 0,
                        header, 0, names[i].length());
                String sizeOctal = String.format("%011o\0", datas[i].length);
                System.arraycopy(sizeOctal.getBytes(StandardCharsets.US_ASCII), 0,
                        header, 124, 12);
                header[156] = '0';
                os.write(header);
                os.write(datas[i]);
                os.write(new byte[(512 - datas[i].length % 512) % 512]);
            }
            os.write(new byte[1024]);
        }
        return f;
    }

    // Real LZ4 frames (python lz4.frame) over: pattern(50000,7) +
    // "SoftFlash LZ4 Samsung sboot system boot " x3000 = 170000 bytes.
    static final String LZ4_LINKED_B64 =
            "BCJNGFxAEJgCAAAAAABXMAIAAP/sByZFZIOiweAEI0JhgJ++3QEgP159nLva+R08W3qZuNf2GjlYd5a11PMXNlV0k7LR8BQzUnGQr87tETBPbo2sy+oOLUxriqnI5wsqSWiHpsXkCCdGZYSjwuEFJENigaC/3gIhQF9+nbzb+h49XHuaudj3GzpZeJe21fQYN1Z1lLPS8RU0U3KRsM/uEjFQb46tzOsPLk1si6rJ6AwrSmmIp8blCShHZoWkw+IGJURjgqHA3wMiQWB/nr3cAB8+XXybutn4HDtaeZi31vUZOFd2lbTT8hY1VHOSsdDvEzJRcI+uzewQL05tjKvK6Q0sS2qJqMfmCilIZ4alxOP7AP///////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////wXxFFNvZnRGbGFzaCBMWjQgU2Ftc3VuZyBzYm9vdCBzeXN0ZW0gDAAPKAD///////////////////////////////////////////////////////////////////////////////+sUFo0IFNh0edGHAoBAAAPoDz/////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////6FAgc3lzdADlK3DFAAAA8RBlbSBib290IFNvZnRGbGFzaCBMWjQgU2Ftc3VuZyBzHAAPKAD//////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////2xQYm9vdCA9eJd5AAAAAH4qNGY=";
    static final String LZ4_INDEP_B64 =
            "BCJNGGBAgjACAAD/7AcmRWSDosHgBCNCYYCfvt0BID9efZy72vkdPFt6mbjX9ho5WHeWtdTzFzZVdJOy0fAUM1JxkK/O7REwT26NrMvqDi1Ma4qpyOcLKkloh6bF5AgnRmWEo8LhBSRDYoGgv94CIUBffp282/oePVx7mrnY9xs6WXiXttX0GDdWdZSz0vEVNFNykbDP7hIxUG+OrczrDy5NbIuqyegMK0ppiKfG5QkoR2aFpMPiBiVEY4KhwN8DIkFgf5693AAfPl18m7rZ+Bw7WnmYt9b1GThXdpW00/IWNVRzkrHQ7xMyUXCPrs3sEC9ObYyryukNLEtqiajH5gopSGeGpcTj+wD///////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////8F8RRTb2Z0Rmxhc2ggTFo0IFNhbXN1bmcgc2Jvb3Qgc3lzdGVtIAwADygA////////////////////////////////////////////////////////////////////////////////rFBaNCBTYTIBAADxBG1zdW5nIHNib290IHN5c3RlbSAMAP8BU29mdEZsYXNoIExaNCBTYSgA/////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////8BQIHN5c3TJAAAA8RBlbSBib290IFNvZnRGbGFzaCBMWjQgU2Ftc3VuZyBzHABPc3lzdCgA//////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////9oUGJvb3QgAAAAAA==";

    static byte[] lz4Expected() throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(pattern(50000, 7));
        byte[] phrase = "SoftFlash LZ4 Samsung sboot system boot "
                .getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < 3000; i++) o.write(phrase);
        return o.toByteArray();
    }

    static byte[] lz4DecompressAll(byte[] frame) throws Exception {
        File f = File.createTempFile("lz4vec", ".lz4");
        Files.write(f.toPath(), frame);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        try (Lz4.Reader r = new Lz4.Reader(f, 0, frame.length)) {
            byte[] buf = new byte[8192]; // small reads: streaming boundaries
            int n;
            while ((n = r.read(buf, 0, buf.length)) >= 0) o.write(buf, 0, n);
        }
        return o.toByteArray();
    }

    // ---- SAMFW-style ZIP64 + data-descriptor zip (local sizes zero) ----
    static void w16(ByteArrayOutputStream o, int v) { o.write(v & 0xFF); o.write((v >> 8) & 0xFF); }
    static void w32(ByteArrayOutputStream o, long v) { w16(o, (int) v); w16(o, (int) (v >> 16)); }
    static void w64(ByteArrayOutputStream o, long v) { w32(o, v); w32(o, v >> 32); }

    static byte[] deflateRaw(byte[] data) {
        Deflater d = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        d.setInput(data);
        d.finish();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        while (!d.finished()) {
            int n = d.deflate(buf);
            o.write(buf, 0, n);
        }
        d.end();
        return o.toByteArray();
    }

    static byte[] pattern(int size, int seed) {
        byte[] d = new byte[size];
        for (int i = 0; i < size; i++) d[i] = (byte) ((i * 31 + seed) % 251);
        return d;
    }

    /** Entries with zero local sizes, data descriptors, ZIP64 central
     *  extra fields and a ZIP64 end-of-central-directory, like SAMFW. */
    static File makeSamfwZip(String[] names, int[] methods, byte[][] datas) throws Exception {
        ByteArrayOutputStream zip = new ByteArrayOutputStream();
        long[] offsets = new long[names.length];
        long[] crcs = new long[names.length];
        byte[][] compressed = new byte[names.length][];
        for (int i = 0; i < names.length; i++) {
            CRC32 crc = new CRC32();
            crc.update(datas[i]);
            crcs[i] = crc.getValue();
            compressed[i] = methods[i] == 8 ? deflateRaw(datas[i]) : datas[i];
            offsets[i] = zip.size();
            byte[] name = names[i].getBytes(StandardCharsets.UTF_8);
            w32(zip, 0x04034b50L);       // local header
            w16(zip, 45);                // version needed (ZIP64)
            w16(zip, 0x0808);            // UTF-8 + data descriptor
            w16(zip, methods[i]);
            w16(zip, 0); w16(zip, 0);    // time/date
            w32(zip, 0);                 // crc in descriptor
            w32(zip, 0);                 // compressed size in descriptor
            w32(zip, 0);                 // uncompressed size in descriptor
            w16(zip, name.length);
            w16(zip, 4 + 16);            // ZIP64 extra
            zip.write(name);
            w16(zip, 0x0001); w16(zip, 16);
            w64(zip, datas[i].length);
            w64(zip, compressed[i].length);
            zip.write(compressed[i]);
            w32(zip, 0x08074b50L);       // data descriptor
            w32(zip, crcs[i]);
            w64(zip, compressed[i].length);
            w64(zip, datas[i].length);
        }
        long cdOffset = zip.size();
        for (int i = 0; i < names.length; i++) {
            byte[] name = names[i].getBytes(StandardCharsets.UTF_8);
            w32(zip, 0x02014b50L);       // central header
            w16(zip, 45); w16(zip, 45);
            w16(zip, 0x0808);
            w16(zip, methods[i]);
            w16(zip, 0); w16(zip, 0);
            w32(zip, crcs[i]);
            w32(zip, 0xFFFFFFFFL);       // compressed -> ZIP64 extra
            w32(zip, 0xFFFFFFFFL);       // uncompressed -> ZIP64 extra
            w16(zip, name.length);
            w16(zip, 4 + 28);            // ZIP64 extra: size, comp, offset, disk
            w16(zip, 0);                 // comment
            w16(zip, 0xFFFF);            // disk start -> ZIP64 extra
            w16(zip, 0);                 // internal attrs
            w32(zip, 0);                 // external attrs
            w32(zip, 0xFFFFFFFFL);       // local offset -> ZIP64 extra
            zip.write(name);
            w16(zip, 0x0001); w16(zip, 28);
            w64(zip, datas[i].length);
            w64(zip, compressed[i].length);
            w64(zip, offsets[i]);
            w32(zip, 0);
        }
        long cdSize = zip.size() - cdOffset;
        long zip64Offset = zip.size();
        w32(zip, 0x06064b50L);           // ZIP64 EOCD
        w64(zip, 44);
        w16(zip, 45); w16(zip, 45);
        w32(zip, 0); w32(zip, 0);
        w64(zip, names.length);
        w64(zip, names.length);
        w64(zip, cdSize);
        w64(zip, cdOffset);
        w32(zip, 0x07064b50L);           // ZIP64 locator
        w32(zip, 0);
        w64(zip, zip64Offset);
        w32(zip, 1);
        w32(zip, 0x06054b50L);           // EOCD with ZIP64 sentinels
        w16(zip, 0); w16(zip, 0);
        w16(zip, 0xFFFF); w16(zip, 0xFFFF);
        w32(zip, 0xFFFFFFFFL);
        w32(zip, 0xFFFFFFFFL);
        w16(zip, 0);
        File f = File.createTempFile("SAMFW_G610F", ".zip");
        Files.write(f.toPath(), zip.toByteArray());
        return f;
    }

    public static void main(String[] args) throws Exception {
        // PIT parse
        Pit pit = Pit.parse(pitBytes());
        check("pit entries", pit.entries.size() == 3);
        check("pit project", "ON7XELTE".equals(pit.projectName));
        Pit.Entry rec = pit.byName("RECOVERY");
        check("pit recovery id/size", rec != null && rec.partitionId == 20
                && rec.sizeBytes() == 81920L * 512);
        check("pit by flash filename", pit.byFlashFilename("modem.bin") != null
                && pit.byFlashFilename("modem.bin").partitionId == 13);

        // Tar parse + md5 trailer
        File tarFile = File.createTempFile("AP_G610F", ".tar.md5");
        byte[] img = new byte[100000];
        System.arraycopy("ANDROID!".getBytes(StandardCharsets.US_ASCII), 0, img, 0, 8);
        try (FileOutputStream os = new FileOutputStream(tarFile)) {
            byte[] header = new byte[512];
            System.arraycopy("recovery.img".getBytes(StandardCharsets.US_ASCII), 0, header, 0, 12);
            String sizeOctal = String.format("%011o\0", img.length);
            System.arraycopy(sizeOctal.getBytes(StandardCharsets.US_ASCII), 0, header, 124, 12);
            header[156] = '0';
            os.write(header);
            os.write(img);
            os.write(new byte[(512 - img.length % 512) % 512]);
            os.write(new byte[1024]);
        }
        byte[] tarData = java.nio.file.Files.readAllBytes(tarFile.toPath());
        String md5 = hex(java.security.MessageDigest.getInstance("MD5").digest(tarData));
        try (FileOutputStream os = new FileOutputStream(tarFile, true)) {
            os.write((md5 + "  AP_G610F.tar\n").getBytes(StandardCharsets.US_ASCII));
        }
        Tar tar = Tar.open(tarFile);
        check("tar entry", tar.entries.size() == 1 && tar.find("recovery.img").size == img.length);
        check("tar md5 verify", Boolean.TRUE.equals(tar.verifyMd5Trailer()));
        check("tar read entry magic", "ANDROID!".equals(new String(
                tar.readEntry(tar.find("recovery.img"), 1 << 20), 0, 8, StandardCharsets.US_ASCII)));

        // Full mock flash: 2.5 MB recovery image, protocol v2 => 1 MB chunks
        MockLoke mock = new MockLoke();
        List<String> logs = new ArrayList<>();
        Odin odin = new Odin(mock, new Odin.Listener() {
            @Override public void log(String m) { logs.add(m); }
            @Override public void progress(long d, long t, String w) {}
        });
        odin.handshake();
        odin.beginSession();
        check("protocol v2", odin.protocolVersion() == 2);
        check("packet 1MB", odin.packetSize() == 1024 * 1024);
        Pit downloaded = odin.downloadPit();
        check("pit downloaded", downloaded.byName("RECOVERY") != null);

        byte[] twrp = new byte[2_500_000];
        System.arraycopy("ANDROID!".getBytes(StandardCharsets.US_ASCII), 0, twrp, 0, 8);
        Odin.FlashItem item = new Odin.FlashItem();
        item.displayName = "twrp.img";
        item.partition = downloaded.byName("RECOVERY");
        item.memoryData = twrp;
        item.size = twrp.length;
        odin.flashItems(Collections.singletonList(item));
        odin.closeSession();

        check("data streamed padded to chunks", mock.dataBytes == 3L * 1024 * 1024);
        check("session closed no reboot", mock.sawClose);
        // commit packet: 0x66/3, magic 0, slice size, binary 0, device 2, id 20, eof 1
        byte[] c = mock.commitPacket;
        check("commit packet fields", c != null && get(c, 0) == 0x66 && get(c, 4) == 3
                && get(c, 8) == 0 && get(c, 12) == twrp.length && get(c, 16) == 0
                && get(c, 20) == 2 && get(c, 24) == 20 && get(c, 28) == 1);
        // slice announce = chunks * packetSize (Heimdall): 2500000 -> 3MB,
        // never send more bytes than announced.
        boolean announceOk = false;
        for (byte[] cmd : mock.commands) {
            if (get(cmd, 0) == 0x66 && get(cmd, 4) == 2) announceOk = get(cmd, 8) == 3 * 1024 * 1024;
        }
        check("slice announce chunks*packetSize", announceOk);
        check("commit reply logged", logs.stream().anyMatch(
                m -> m.startsWith("Commit reply twrp.img -> RECOVERY: 0")));

        // Gadget Serial ZLP + end-session-before-reboot (Heimdall order)
        MockLoke mockZ = new MockLoke();
        mockZ.gadgetSerial = true;
        Odin odinZ = new Odin(mockZ, new Odin.Listener() {
            @Override public void log(String m) {}
            @Override public void progress(long d, long t, String w) {}
        });
        odinZ.handshake();
        odinZ.beginSession();
        Pit pitZ = odinZ.downloadPit();
        Odin.FlashItem itemZ = new Odin.FlashItem();
        itemZ.displayName = "twrp.img";
        itemZ.partition = pitZ.byName("RECOVERY");
        itemZ.memoryData = twrp;
        itemZ.size = twrp.length;
        int emptyBeforeFlash = mockZ.emptyPackets;
        odinZ.flashItems(Collections.singletonList(itemZ));
        // flash ZLP: total(1)+transmit0(1)+announce(1)+before chunk1/2(2)
        // +before commit(1)+after commit(1) = 7
        check("gadget serial ZLP count in flash", mockZ.emptyPackets - emptyBeforeFlash == 7);
        odinZ.rebootDevice();
        check("end session before reboot order",
                mockZ.closeSubs.size() == 2 && mockZ.closeSubs.get(0) == 0
                        && mockZ.closeSubs.get(1) == 1);
        check("pit size not multiple of 500, padded block consumed",
                pitBytes().length % 500 != 0 && downloaded.entries.size() == 3);

        // Quirk session: leading ZLP, split 3+5 responses, session reply
        // with high bit set, padded PIT block.
        MockLoke mock2 = new MockLoke();
        mock2.leadingZlp = true;
        mock2.splitResponses = true;
        mock2.sessionValue = 0x80028000;
        Odin odin2 = new Odin(mock2, new Odin.Listener() {
            @Override public void log(String m) {}
            @Override public void progress(long d, long t, String w) {}
        });
        odin2.handshake();
        check("handshake skips leading ZLP", true);
        odin2.beginSession();
        check("session high-bit value not error, protocol v2", odin2.protocolVersion() == 2);
        Pit pit2 = odin2.downloadPit();
        check("partial responses + padded PIT block", pit2.entries.size() == 3
                && pit2.byName("RECOVERY") != null);
        odin2.closeSession();

        // Chunk ACK timeout must NOT resend the chunk (protocol desync).
        MockLoke mock3 = new MockLoke();
        mock3.dropChunkAck = true;
        Odin odin3 = new Odin(mock3, new Odin.Listener() {
            @Override public void log(String m) {}
            @Override public void progress(long d, long t, String w) {}
        });
        odin3.handshake();
        odin3.beginSession();
        Pit pit3 = odin3.downloadPit();
        Odin.FlashItem item3 = new Odin.FlashItem();
        item3.displayName = "boot.img";
        item3.partition = pit3.byName("RECOVERY");
        item3.memoryData = new byte[1000];
        item3.size = 1000;
        boolean threw = false;
        try {
            odin3.flashItems(Collections.singletonList(item3));
        } catch (Exception e) {
            threw = e.getMessage() != null && e.getMessage().contains("ACK");
        }
        check("chunk ACK timeout fails without resend", threw && mock3.dataWrites == 1);


        // ALL-IN-ONE: stock BL/AP/CP/CSC, stock boot/recovery skipped,
        // Magisk patched boot + TWRP last, all in one mock session.
        List<Tar> stockTars = Arrays.asList(
                Tar.open(makeTar("BL_G610F", new String[]{"sboot.bin"}, new int[]{1000})),
                Tar.open(makeTar("AP_G610F",
                        new String[]{"boot.img", "system.img", "recovery.img"},
                        new int[]{2000, 3000, 2000})),
                Tar.open(makeTar("CP_G610F", new String[]{"modem.bin"}, new int[]{1500})),
                Tar.open(makeTar("HOME_CSC_G610F", new String[]{"cache.img"}, new int[]{1200})));
        check("all-in-one AP found", FlashPlan.requireAllInOneAp(stockTars) == stockTars.get(1));
        Pit pitAll = Pit.parse(pitAllBytes());
        List<Odin.FlashItem> allItems = FlashPlan.build(stockTars, pitAll,
                makeFile("patched-boot", 2500), makeFile("twrp", 2600), null);
        int[] wantIds = {80, 21, 14, 22, 10, 11};
        boolean orderOk = allItems.size() == wantIds.length;
        for (int i = 0; orderOk && i < wantIds.length; i++) {
            orderOk = allItems.get(i).partition.partitionId == wantIds[i];
        }
        check("all-in-one order stock->Magisk boot->TWRP", orderOk);
        check("all-in-one skips stock boot/recovery",
                allItems.stream().noneMatch(it -> it.displayName.equals("boot.img")
                        || it.displayName.equals("recovery.img")));
        MockLoke mockAll = new MockLoke();
        mockAll.pit = pitAllBytes();
        Odin odinAll = new Odin(mockAll, new Odin.Listener() {
            @Override public void log(String m) {}
            @Override public void progress(long d, long t, String w) {}
        });
        odinAll.handshake();
        odinAll.beginSession();
        Pit downloadedAll = odinAll.downloadPit();
        List<Odin.FlashItem> sessionItems = FlashPlan.build(stockTars, downloadedAll,
                makeFile("patched-boot2", 2500), makeFile("twrp2", 2600), null);
        odinAll.flashItems(sessionItems);
        odinAll.closeSession();
        boolean commitsOk = mockAll.commits.size() == wantIds.length && mockAll.sawClose;
        for (int i = 0; commitsOk && i < wantIds.length; i++) {
            byte[] commit = mockAll.commits.get(i);
            int commitId = get(commit, 8) == 1 ? get(commit, 32) : get(commit, 24);
            commitsOk = commitId == wantIds[i];
        }
        check("all-in-one one session commit sequence, no reboot", commitsOk);

        boolean missingSystemThrew = false;
        try {
            FlashPlan.requireAllInOneAp(Collections.singletonList(Tar.open(
                    makeTar("AP_G610F", new String[]{"boot.img"}, new int[]{2000}))));
        } catch (Exception e) {
            missingSystemThrew = e.getMessage().contains("system.img");
        }
        check("all-in-one missing system blocked before flash", missingSystemThrew);

        // LZ4 frames: block-linked + checksums + stored size, and
        // block-independent without checksums, exact bytes both.
        byte[] lz4Want = lz4Expected();
        byte[] lz4Linked = java.util.Base64.getDecoder().decode(LZ4_LINKED_B64);
        byte[] lz4Indep = java.util.Base64.getDecoder().decode(LZ4_INDEP_B64);
        check("lz4 linked+checksums exact bytes",
                Arrays.equals(lz4DecompressAll(lz4Linked), lz4Want));
        check("lz4 independent exact bytes",
                Arrays.equals(lz4DecompressAll(lz4Indep), lz4Want));

        // Corrupt LZ4 must fail the pre-flash scan, before any session.
        byte[] corrupt = lz4Linked.clone();
        corrupt[corrupt.length - 1] ^= 0x55; // content checksum
        boolean corruptThrew = false;
        try {
            FlashPlan.requireAllInOneAp(Collections.singletonList(Tar.open(
                    makeTarData("AP_G610F",
                            new String[]{"boot.img", "system.img", "vendor.img.lz4"},
                            new byte[][]{pattern(2000, 1), pattern(3000, 2), corrupt}))));
        } catch (Exception e) {
            corruptThrew = e.getMessage().contains("LZ4");
        }
        check("corrupt LZ4 blocked before flash", corruptThrew);

        // ALL-IN-ONE with Samsung .lz4 firmware: sboot/boot/system/
        // recovery/modem/cache all .lz4, CSC (fresh) tar.
        List<Tar> lz4Tars = Arrays.asList(
                Tar.open(makeTarData("BL_G610F",
                        new String[]{"sboot.bin.lz4"}, new byte[][]{lz4Linked})),
                Tar.open(makeTarData("AP_G610F",
                        new String[]{"boot.img.lz4", "system.img.lz4", "recovery.img.lz4"},
                        new byte[][]{lz4Linked, lz4Indep, lz4Linked})),
                Tar.open(makeTarData("CP_G610F",
                        new String[]{"modem.bin.lz4"}, new byte[][]{lz4Indep})),
                Tar.open(makeTarData("CSC_G610F",
                        new String[]{"cache.img.lz4"}, new byte[][]{lz4Linked})));
        check("all-in-one LZ4 AP found (boot/system .lz4)",
                FlashPlan.requireAllInOneAp(lz4Tars) == lz4Tars.get(1));
        List<Odin.FlashItem> lz4Items = FlashPlan.build(lz4Tars, Pit.parse(pitAllBytes()),
                makeFile("patched-boot3", 2500), makeFile("twrp3", 2600), null);
        boolean lz4OrderOk = lz4Items.size() == wantIds.length;
        for (int i = 0; lz4OrderOk && i < wantIds.length; i++) {
            lz4OrderOk = lz4Items.get(i).partition.partitionId == wantIds[i];
        }
        check("all-in-one LZ4 order stock->Magisk boot->TWRP", lz4OrderOk);
        check("all-in-one LZ4 decompressed sizes in plan",
                lz4Items.get(0).lz4 && lz4Items.get(0).size == lz4Want.length
                        && lz4Items.get(1).size == lz4Want.length);
        MockLoke mockLz4 = new MockLoke();
        mockLz4.pit = pitAllBytes();
        mockLz4.captureData = true;
        Odin odinLz4 = new Odin(mockLz4, new Odin.Listener() {
            @Override public void log(String m) {}
            @Override public void progress(long d, long t, String w) {}
        });
        odinLz4.handshake();
        odinLz4.beginSession();
        Pit pitLz4 = odinLz4.downloadPit();
        odinLz4.flashItems(FlashPlan.build(lz4Tars, pitLz4,
                makeFile("patched-boot4", 2500), makeFile("twrp4", 2600), null));
        odinLz4.closeSession();
        byte[] streamed = mockLz4.captured.toByteArray();
        // First item sboot.bin.lz4 streams decompressed bytes in 1 MB chunk.
        check("lz4 streamed decompressed bytes to phone",
                streamed.length >= lz4Want.length
                        && Arrays.equals(Arrays.copyOf(streamed, lz4Want.length), lz4Want));
        check("all-in-one LZ4 one session commits", mockLz4.commits.size() == wantIds.length);


        // SAMFW ZIP64 + data descriptor: BL size = exact reported failure
        // size (1,792,177 bytes, "expected 0 but got 1792177").
        byte[] blData = pattern(1792177, 7);
        byte[] apData = pattern(300000, 13);       // stored + descriptor
        byte[] cscData = pattern(12345, 29);       // deflated + descriptor
        File samfw = makeSamfwZip(
                new String[]{
                        "BL_G610FDXS1CTE2_CL14381225_QB31346037_REV00_user_low_ship.tar.md5",
                        "AP_G610FDXS1CTE2_CL14381225_QB31346037_REV00_user_low_ship.tar.md5",
                        "HOME_CSC_XNZ_G610FDXS1CTE2_CL14381225_QB31346037_REV00_user_low_ship.tar.md5",
                        "readme.txt"},
                new int[]{8, 0, 8, 8},
                new byte[][]{blData, apData, cscData, pattern(100, 3)});
        File extractDir = Files.createTempDirectory("stockzip-test").toFile();
        List<File> extracted = StockZip.extract(samfw, extractDir, base -> {
            String upper = base.toUpperCase(java.util.Locale.US);
            return (upper.startsWith("BL_") || upper.startsWith("AP_")
                    || upper.startsWith("CP_") || upper.startsWith("CSC_")
                    || upper.startsWith("HOME_CSC") || upper.startsWith("USERDATA"))
                    && (upper.endsWith(".TAR.MD5") || upper.endsWith(".TAR"));
        }, m -> {});
        check("samfw zip64 extract count (unwanted skipped)", extracted.size() == 3);
        check("samfw zip64 BL exact bytes", extracted.size() == 3
                && Arrays.equals(Files.readAllBytes(extracted.get(0).toPath()), blData));
        check("samfw stored+descriptor AP exact bytes", extracted.size() == 3
                && Arrays.equals(Files.readAllBytes(extracted.get(1).toPath()), apData));
        check("samfw zip64 HOME_CSC exact bytes", extracted.size() == 3
                && Arrays.equals(Files.readAllBytes(extracted.get(2).toPath()), cscData));

        // ---- USB split-write: 1 MB packet, host rejects >16 KB transfers
        // and sometimes accepts partial pieces (device evidence 2026-12-26).
        {
            byte[] packet = pattern(1024 * 1024, 7);
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            int[] calls = {0};
            int[] maxPiece = {0};
            Odin.PieceWriter host = (d, o, l, t) -> {
                calls[0]++;
                maxPiece[0] = Math.max(maxPiece[0], l);
                if (l > 16 * 1024) return -1; // bulkTransfer large-buffer reject
                int accept = (calls[0] % 5 == 0) ? Math.max(512, l / 2) : l;
                sink.write(d, o, accept);
                return accept;
            };
            int sent = Odin.writeAllPieces(host, packet, 0, packet.length, 60000);
            check("split-write 1MB exact reassembly",
                    sent == packet.length && Arrays.equals(sink.toByteArray(), packet));
            check("split-write never exceeds 16KB piece", maxPiece[0] <= 16 * 1024);
            check("split-write bounded call count (not 512B crawl)", calls[0] < 200);

            // Host that only accepts <=512 B: adaptive halving must find it
            // and still deliver exact bytes.
            ByteArrayOutputStream sink2 = new ByteArrayOutputStream();
            int[] calls2 = {0};
            Odin.PieceWriter tiny = (d, o, l, t) -> {
                calls2[0]++;
                if (l > 512) return -1;
                sink2.write(d, o, l);
                return l;
            };
            byte[] small = pattern(64 * 1024, 9);
            int sent2 = Odin.writeAllPieces(tiny, small, 0, small.length, 60000);
            check("split-write adaptive fallback to 512 exact",
                    sent2 == small.length && Arrays.equals(sink2.toByteArray(), small));

            // Dead link: bounded retries, reports short write, no hang.
            int[] calls3 = {0};
            int sent3 = Odin.writeAllPieces((d, o, l, t) -> { calls3[0]++; return -1; },
                    small, 0, small.length, 60000);
            check("split-write dead link short + bounded", sent3 == 0 && calls3[0] <= 6);
        }


        // ---- PUSH NOW two-stage button-less TWRP entry.
        {
            Pit pitPush = Pit.parse(pitAllBytes()); // BOOT id10 32MB, RECOVERY id11 38MB
            File twrpF = makeFile("push-twrp", 2600);
            File patchedF = makeFile("push-patched", 2500);

            List<Odin.FlashItem> stage1 = FlashPlan.pushNowItems(1, pitPush, null, twrpF, null);
            check("push stage1 BOOT=TWRP RECOVERY=TWRP",
                    stage1.size() == 2
                            && stage1.get(0).partition.partitionId == 10
                            && stage1.get(0).sourceFile == twrpF
                            && stage1.get(1).partition.partitionId == 11
                            && stage1.get(1).sourceFile == twrpF);

            List<Odin.FlashItem> stage2 = FlashPlan.pushNowItems(2, pitPush, patchedF, twrpF, null);
            check("push stage2 BOOT=patched RECOVERY=TWRP",
                    stage2.size() == 2
                            && stage2.get(0).partition.partitionId == 10
                            && stage2.get(0).sourceFile == patchedF
                            && stage2.get(1).partition.partitionId == 11
                            && stage2.get(1).sourceFile == twrpF);

            check("push stage transitions 1->2->1",
                    FlashPlan.nextPushStage(1) == 2 && FlashPlan.nextPushStage(2) == 1);

            // Mock LOKE session per stage: commits BOOT(10) then RECOVERY(11).
            for (int stage = 1; stage <= 2; stage++) {
                MockLoke mockPush = new MockLoke();
                mockPush.pit = pitAllBytes();
                Odin odinPush = new Odin(mockPush, new Odin.Listener() {
                    @Override public void log(String m) {}
                    @Override public void progress(long d, long t, String w) {}
                });
                odinPush.handshake();
                odinPush.beginSession();
                Pit dl = odinPush.downloadPit();
                odinPush.flashItems(FlashPlan.pushNowItems(stage, dl,
                        stage == 2 ? patchedF : null, twrpF, null));
                odinPush.closeSession();
                boolean ok = mockPush.commits.size() == 2 && mockPush.sawClose;
                for (int i = 0; ok && i < 2; i++) {
                    byte[] commit = mockPush.commits.get(i);
                    int commitId = get(commit, 8) == 1 ? get(commit, 32) : get(commit, 24);
                    ok = commitId == (i == 0 ? 10 : 11);
                }
                check("push stage" + stage + " mock session commits BOOT->RECOVERY", ok);
            }

            // Oversize TWRP (> BOOT 32MB) must block stage 1 before flash.
            File bigTwrp = File.createTempFile("push-big-twrp", ".img");
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(bigTwrp, "rw")) {
                raf.setLength(33L * 1024 * 1024);
            }
            boolean oversizeThrew = false;
            try {
                FlashPlan.pushNowItems(1, pitPush, null, bigTwrp, null);
            } catch (Exception e) {
                oversizeThrew = e.getMessage() != null && e.getMessage().contains("larger");
            }
            check("push stage1 oversize TWRP blocked by BOOT size check", oversizeThrew);

            // AUTO ORANGEFOX: same img to BOOT + RECOVERY, one session.
            File foxF = makeFile("orangefox", 2800);
            List<Odin.FlashItem> foxItems = FlashPlan.orangeFoxItems(pitPush, foxF, null);
            check("orangefox BOOT=fox RECOVERY=fox",
                    foxItems.size() == 2
                            && foxItems.get(0).partition.partitionId == 10
                            && foxItems.get(0).sourceFile == foxF
                            && foxItems.get(1).partition.partitionId == 11
                            && foxItems.get(1).sourceFile == foxF);
            boolean foxOversizeThrew = false;
            try {
                FlashPlan.orangeFoxItems(pitPush, bigTwrp, null);
            } catch (Exception e) {
                foxOversizeThrew = e.getMessage() != null && e.getMessage().contains("larger");
            }
            check("orangefox oversize blocked by BOOT size check", foxOversizeThrew);
        }

        System.out.println("\n" + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }
}
