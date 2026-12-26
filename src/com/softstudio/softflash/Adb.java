package com.softstudio.softflash;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;

/**
 * Minimal ADB client: connect, RSA auth, open one shell service.
 * Used to send "reboot download" without working Volume buttons.
 */
public final class Adb {

    public interface Transport {
        void write(byte[] data) throws Exception;
        byte[] readExact(int n, int timeoutMs) throws Exception;
    }

    public interface Listener {
        void log(String message);
    }

    private static final int CMD_CNXN = 0x4e584e43;
    private static final int CMD_AUTH = 0x48545541;
    private static final int CMD_OPEN = 0x4e45504f;
    private static final int CMD_OKAY = 0x59414b4f;
    private static final int CMD_WRTE = 0x45545257;
    private static final int CMD_CLSE = 0x45534c43;

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;

    private static final int VERSION = 0x01000001;
    private static final int MAX_DATA = 256 * 1024;

    private final Transport transport;
    private final Listener listener;
    private final KeyPair keyPair;

    public Adb(Transport transport, Listener listener, KeyPair keyPair) {
        this.transport = transport;
        this.listener = listener;
        this.keyPair = keyPair;
    }

    private static final class Message {
        int command, arg0, arg1;
        byte[] data = new byte[0];
    }

    private void send(int command, int arg0, int arg1, byte[] data) throws Exception {
        if (data == null) data = new byte[0];
        byte[] header = new byte[24];
        put32(header, 0, command);
        put32(header, 4, arg0);
        put32(header, 8, arg1);
        put32(header, 12, data.length);
        int crc = 0;
        for (byte b : data) crc += b & 0xff;
        put32(header, 16, crc);
        put32(header, 20, command ^ 0xffffffff);
        transport.write(header);
        if (data.length > 0) transport.write(data);
    }

    private Message receive(int timeoutMs) throws Exception {
        byte[] header = transport.readExact(24, timeoutMs);
        Message m = new Message();
        m.command = get32(header, 0);
        m.arg0 = get32(header, 4);
        m.arg1 = get32(header, 8);
        int len = get32(header, 12);
        if (len < 0 || len > MAX_DATA) throw new Exception("ADB: invalid data length " + len);
        if (len > 0) m.data = transport.readExact(len, timeoutMs);
        return m;
    }

    /** Connect + auth. Throws with an explanation when it cannot. */
    public void connect() throws Exception {
        send(CMD_CNXN, VERSION, MAX_DATA,
                "host::softflash\0".getBytes(StandardCharsets.UTF_8));
        boolean sentSignature = false;
        boolean sentPublicKey = false;
        for (int i = 0; i < 10; i++) {
            Message m = receive(15000);
            if (m.command == CMD_CNXN) {
                listener.log("[OK] ADB connected: "
                        + new String(m.data, StandardCharsets.UTF_8).trim());
                return;
            }
            if (m.command == CMD_AUTH && m.arg0 == AUTH_TOKEN) {
                if (!sentSignature) {
                    sentSignature = true;
                    listener.log("ADB auth: sending signature...");
                    send(CMD_AUTH, AUTH_SIGNATURE, 0, signToken(m.data));
                } else if (!sentPublicKey) {
                    sentPublicKey = true;
                    listener.log("If an 'Allow USB debugging?' popup appears on the phone, tap Allow.");
                    send(CMD_AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyPayload());
                } else {
                    throw new Exception("ADB auth failed. Tap Allow on the phone popup; "
                            + "if it does not appear, check that USB debugging is ON.");
                }
                continue;
            }
            throw new Exception("ADB: unexpected reply " + Integer.toHexString(m.command));
        }
        throw new Exception("ADB connection failed.");
    }

    /** Open shell service, collect output until close or timeout. */
    public String shell(String command) throws Exception {
        int localId = 1;
        send(CMD_OPEN, localId, 0,
                ("shell:" + command + "\0").getBytes(StandardCharsets.UTF_8));
        int remoteId = 0;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < 50; i++) {
            Message m;
            try {
                m = receive(10000);
            } catch (Exception e) {
                break; // The connection drops during reboot; that is expected
            }
            if (m.command == CMD_OKAY) {
                remoteId = m.arg0;
            } else if (m.command == CMD_WRTE) {
                out.append(new String(m.data, StandardCharsets.UTF_8));
                send(CMD_OKAY, localId, remoteId, null);
            } else if (m.command == CMD_CLSE) {
                break;
            }
        }
        return out.toString();
    }

    private byte[] signToken(byte[] token) throws Exception {
        RSAPrivateKey priv = (RSAPrivateKey) keyPair.getPrivate();
        BigInteger n = priv.getModulus();
        int keyBytes = (n.bitLength() + 7) / 8;
        byte[] digestInfoPrefix = new byte[]{
                0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a,
                0x05, 0x00, 0x04, 0x10};
        byte[] padded = new byte[keyBytes];
        padded[0] = 0x00;
        padded[1] = 0x01;
        int psLen = keyBytes - digestInfoPrefix.length - token.length - 3;
        Arrays.fill(padded, 2, 2 + psLen, (byte) 0xff);
        int pos = 2 + psLen;
        padded[pos++] = 0x00;
        System.arraycopy(digestInfoPrefix, 0, padded, pos, digestInfoPrefix.length);
        pos += digestInfoPrefix.length;
        System.arraycopy(token, 0, padded, pos, token.length);
        BigInteger m = new BigInteger(1, padded);
        BigInteger s = m.modPow(priv.getPrivateExponent(), n);
        byte[] raw = s.toByteArray();
        byte[] out = new byte[keyBytes];
        int copy = Math.min(raw.length, keyBytes);
        System.arraycopy(raw, raw.length - copy, out, keyBytes - copy, copy);
        return out;
    }

    private byte[] publicKeyPayload() {
        RSAPublicKey pub = (RSAPublicKey) keyPair.getPublic();
        BigInteger n = pub.getModulus();
        int words = 64; // 2048-bit
        byte[] struct = new byte[4 + 4 + words * 4 + words * 4 + 4];
        put32(struct, 0, words);
        BigInteger two32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0 = n.mod(two32);
        BigInteger n0inv = two32.subtract(n0.modInverse(two32)).mod(two32);
        put32(struct, 4, n0inv.intValue());
        writeWordsLE(struct, 8, n, words);
        BigInteger rr = BigInteger.ONE.shiftLeft(words * 64).mod(n);
        writeWordsLE(struct, 8 + words * 4, rr, words);
        put32(struct, 8 + words * 8, pub.getPublicExponent().intValue());
        String b64 = Base64.getEncoder().encodeToString(struct);
        return (b64 + " softflash@softstudio\0").getBytes(StandardCharsets.UTF_8);
    }

    private static void writeWordsLE(byte[] out, int offset, BigInteger value, int words) {
        BigInteger mask = BigInteger.valueOf(0xffffffffL);
        BigInteger v = value;
        for (int i = 0; i < words; i++) {
            put32(out, offset + i * 4, v.and(mask).intValue());
            v = v.shiftRight(32);
        }
    }

    private static void put32(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
        b[off + 2] = (byte) (v >>> 16);
        b[off + 3] = (byte) (v >>> 24);
    }

    private static int get32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }
}
