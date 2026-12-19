package com.lushu.q07installer;

import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;

import javax.crypto.Cipher;

/**
 * 极简 ADB 客户端（TCP 5555）：RSA AUTH + sync SEND 推文件 + shell 命令。
 * 协议参考 AOSP adb，签名规则：SHA1 DigestInfo 前缀 + 20 字节 token，直接用私钥做 PKCS#1 v1.5 加密。
 */
public final class AdbClient {
    private static final String TAG = "Q07Installer";

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_WRTE = 0x45545257;
    private static final int A_CLSE = 0x45534c43;

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;

    private static final int HOST_MAX_DATA = 256 * 1024;
    private static final int SYNC_CHUNK = 64 * 1024;
    private static final byte[] SHA1_DIGEST_INFO_PREFIX = hex("3021300906052b0e03021a05000414");

    public interface Listener {
        void onAuthRequired();
        void onStatus(String msg);
    }

    public interface StreamProgress {
        void onProgress(long sent, long total);
    }

    private final KeyPair keyPair;
    private Socket socket;
    private DataInputStream in;
    private DataOutputStream out;
    private int nextLocalId = 1;
    private int maxData = HOST_MAX_DATA;
    private volatile String lastError = "";
    private String deviceInfo = "";

    public AdbClient(KeyPair keyPair) {
        this.keyPair = keyPair;
    }

    public static KeyPair generateKeyPair() throws Exception {
        java.security.KeyPairGenerator gen = java.security.KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        return gen.generateKeyPair();
    }

    public static String encodePrivate(PrivateKey key) {
        return Base64.encodeToString(key.getEncoded(), Base64.NO_WRAP);
    }

    public static String encodePublic(PublicKey key) {
        return Base64.encodeToString(key.getEncoded(), Base64.NO_WRAP);
    }

    public static KeyPair decodeKeyPair(String privB64, String pubB64) throws Exception {
        KeyFactory kf = KeyFactory.getInstance("RSA");
        PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(Base64.decode(privB64, Base64.NO_WRAP)));
        PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(Base64.decode(pubB64, Base64.NO_WRAP)));
        return new KeyPair(pub, priv);
    }

    public String lastError() {
        return lastError;
    }

    public String deviceInfo() {
        return deviceInfo;
    }

    public boolean isConnected() {
        return socket != null && socket.isConnected() && !socket.isClosed();
    }

    public synchronized void close() {
        try {
            if (socket != null) socket.close();
        } catch (Throwable ignored) {
        }
        socket = null;
        in = null;
        out = null;
    }

    /** 连接车机 adbd，并完成 CNXN/AUTH 握手。 */
    public synchronized boolean connect(String host, int port, int connectTimeoutMs,
                                        long authTimeoutMs, Listener listener) {
        close();
        lastError = "";
        deviceInfo = "";
        try {
            Socket s = new Socket();
            s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            s.setSoTimeout(1000);
            s.setTcpNoDelay(true);
            DataInputStream di = new DataInputStream(s.getInputStream());
            DataOutputStream dos = new DataOutputStream(s.getOutputStream());

            // 0x01000001 为现代 adb 协议版本；maxdata 用 256KB 加快 sync 推送
            msg(dos, A_CNXN, 0x01000001, HOST_MAX_DATA, "host::\0".getBytes("UTF-8"));

            long tokenDeadline = System.currentTimeMillis() + 6000;
            long authDeadline = 0;
            int tokenCount = 0;
            long lastPubKeyAt = 0;
            boolean prompted = false;

            while (true) {
                int[] h;
                try {
                    h = readHeader(di);
                } catch (SocketTimeoutException te) {
                    long now = System.currentTimeMillis();
                    if (authDeadline > 0) {
                        if (now > authDeadline) {
                            lastError = "等待车机授权超时：请在车机上点“允许”；若车机没弹授权框或一闪而过，请确认车机网络 ADB 已正确开启（service.adb.tcp.port=5555）";
                            s.close();
                            return false;
                        }
                        continue;
                    }
                    if (now > tokenDeadline) {
                        lastError = "车机未响应 ADB 握手";
                        s.close();
                        return false;
                    }
                    continue;
                }
                byte[] payload = readPayload(di, h[3]);
                int cmd = h[0];
                if (cmd == A_CNXN) {
                    deviceInfo = new String(payload, "UTF-8");
                    if (h[2] > 0) maxData = Math.min(HOST_MAX_DATA, h[2]);
                    s.setSoTimeout(15000);
                    socket = s;
                    in = di;
                    out = dos;
                    Log.i(TAG, "adb connected " + host + ":" + port + " maxData=" + maxData);
                    return true;
                }
                if (cmd == A_AUTH && h[1] == AUTH_TOKEN) {
                    if (tokenCount == 0) {
                        byte[] sig = signToken(payload);
                        msg(dos, A_AUTH, AUTH_SIGNATURE, 0, sig);
                    } else {
                        long now = System.currentTimeMillis();
                        if (authDeadline == 0) authDeadline = now + authTimeoutMs;
                        if (!prompted) {
                            msg(dos, A_AUTH, AUTH_RSAPUBLICKEY, 0, adbPublicKey(keyPair));
                            prompted = true;
                            lastPubKeyAt = now;
                            Log.i(TAG, "adb auth prompt required");
                            if (listener != null) listener.onAuthRequired();
                        } else if (now - lastPubKeyAt > 2500) {
                            // 车机可能重复发 token；节流重发公钥，避免弹窗刚出来就被丢弃
                            msg(dos, A_AUTH, AUTH_RSAPUBLICKEY, 0, adbPublicKey(keyPair));
                            lastPubKeyAt = now;
                        }
                    }
                    tokenCount++;
                }
            }
        } catch (Throwable t) {
            lastError = host + ":" + port + " 连接失败: " + t.getMessage();
            Log.w(TAG, "connect: " + t);
            close();
            return false;
        }
    }

    private byte[] signToken(byte[] token) throws Exception {
        byte[] data = new byte[SHA1_DIGEST_INFO_PREFIX.length + token.length];
        System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, data, 0, SHA1_DIGEST_INFO_PREFIX.length);
        System.arraycopy(token, 0, data, SHA1_DIGEST_INFO_PREFIX.length, token.length);
        byte[] raw;
        try {
            // Android adb 的 token 已经是 20 字节摘要，这里只做 PKCS#1 v1.5 填充，不能再 SHA1 一次
            java.security.Signature sig = java.security.Signature.getInstance("NONEwithRSA");
            sig.initSign(keyPair.getPrivate());
            sig.update(data);
            raw = sig.sign();
        } catch (Throwable t) {
            Cipher c = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            c.init(Cipher.ENCRYPT_MODE, keyPair.getPrivate());
            raw = c.doFinal(data);
        }
        if (raw.length == 256) return raw;
        if (raw.length < 256) {
            byte[] padded = new byte[256];
            System.arraycopy(raw, 0, padded, 256 - raw.length, raw.length);
            return padded;
        }
        return raw;
    }

    /** 安卓 adb 公钥格式：words(4) + n0inv(4) + modulus + rr + exponent(4)。 */
    private static byte[] adbPublicKey(KeyPair kp) throws Exception {
        RSAPublicKey pub = (RSAPublicKey) kp.getPublic();
        BigInteger n = pub.getModulus();
        BigInteger e = pub.getPublicExponent();
        int words = (n.bitLength() + 31) / 32;
        int len = 4 + 4 + words * 4 + words * 4 + 4;
        byte[] out = new byte[len + 1];
        int p = 0;
        put32(out, p, words); p += 4;
        BigInteger two32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = two32.subtract(n.mod(two32).modInverse(two32)).mod(two32);
        put32(out, p, n0inv.intValue()); p += 4;
        p = putBig(out, p, n, words);
        BigInteger rr = BigInteger.ONE.shiftLeft(words * 64).mod(n);
        p = putBig(out, p, rr, words);
        put32(out, p, e.intValue()); p += 4;
        out[p] = 0;
        String b64 = Base64.encodeToString(out, Base64.NO_WRAP);
        return (b64 + " q07installer@android\n").getBytes("UTF-8");
    }

    private static int putBig(byte[] out, int p, BigInteger v, int words) {
        for (int i = 0; i < words; i++) {
            put32(out, p, v.shiftRight(i * 32).intValue());
            p += 4;
        }
        return p;
    }

    private static void put32(byte[] b, int p, int v) {
        b[p] = (byte) (v & 0xFF);
        b[p + 1] = (byte) ((v >> 8) & 0xFF);
        b[p + 2] = (byte) ((v >> 16) & 0xFF);
        b[p + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static int[] readHeader(DataInputStream d) throws Exception {
        byte[] buf = new byte[24];
        d.readFully(buf);
        int[] h = new int[6];
        for (int i = 0; i < 6; i++) {
            h[i] = (buf[i * 4] & 0xFF) | ((buf[i * 4 + 1] & 0xFF) << 8)
                    | ((buf[i * 4 + 2] & 0xFF) << 16) | ((buf[i * 4 + 3] & 0xFF) << 24);
        }
        return h;
    }

    private static byte[] readPayload(DataInputStream d, int len) throws Exception {
        if (len <= 0) return new byte[0];
        byte[] b = new byte[len];
        d.readFully(b);
        return b;
    }

    private static void msg(DataOutputStream o, int cmd, int arg0, int arg1, byte[] data) throws Exception {
        byte[] h = new byte[24];
        int len = data == null ? 0 : data.length;
        int[] f = {cmd, arg0, arg1, len, 0, cmd ^ 0xFFFFFFFF};
        for (int i = 0; i < 6; i++) {
            h[i * 4] = (byte) (f[i] & 0xFF);
            h[i * 4 + 1] = (byte) ((f[i] >> 8) & 0xFF);
            h[i * 4 + 2] = (byte) ((f[i] >> 16) & 0xFF);
            h[i * 4 + 3] = (byte) ((f[i] >> 24) & 0xFF);
        }
        o.write(h);
        if (data != null && len > 0) o.write(data);
        o.flush();
    }

    /** 执行 shell 命令，返回 stdout+stderr 合并文本。 */
    public synchronized String exec(String command) throws Exception {
        return exec(command, 60000);
    }

    public synchronized String exec(String command, int timeoutMs) throws Exception {
        if (!isConnected()) throw new IOException("ADB 未连接");
        int lid = nextLocalId++;
        byte[] open = ("shell:" + command + "\0").getBytes("UTF-8");
        msg(out, A_OPEN, lid, 0, open);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        long deadline = System.currentTimeMillis() + timeoutMs;
        socket.setSoTimeout(Math.min(timeoutMs, 30000));
        while (true) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) throw new IOException("命令执行超时: " + command);
            int[] h;
            try {
                h = readHeader(in);
            } catch (SocketTimeoutException te) {
                if (System.currentTimeMillis() >= deadline) throw new IOException("命令执行超时: " + command);
                continue;
            }
            byte[] p = readPayload(in, h[3]);
            int cmd = h[0];
            if (cmd == A_OKAY) {
                // 只关心当前 stream；旧 stream 的残留包直接忽略
            } else if (cmd == A_WRTE) {
                if (h[2] == lid) {
                    bo.write(p);
                    msg(out, A_OKAY, lid, h[1], new byte[0]);
                }
            } else if (cmd == A_CLSE) {
                if (h[2] == lid) break;
            }
        }
        socket.setSoTimeout(15000);
        return bo.toString("UTF-8");
    }

    private void sendSyncPacket(int lid, int rid, byte[] payload) throws Exception {
        int off = 0;
        while (off < payload.length) {
            int n = Math.min(maxData, payload.length - off);
            byte[] chunk = (off == 0 && n == payload.length)
                    ? payload : Arrays.copyOfRange(payload, off, off + n);
            msg(out, A_WRTE, lid, rid, chunk);
            while (true) {
                int[] h = readHeader(in);
                byte[] p = readPayload(in, h[3]);
                int cmd = h[0];
                if (cmd == A_OKAY) {
                    if (h[2] == lid) break;
                } else if (cmd == A_WRTE) {
                    if (h[2] == lid) msg(out, A_OKAY, lid, h[1], new byte[0]);
                } else if (cmd == A_CLSE) {
                    if (h[2] == lid) throw new IOException("sync 流已关闭: " + new String(p, "UTF-8"));
                }
            }
            off += n;
        }
    }

    /** 用 ADB sync:SEND 推送文件到车机路径。 */
    public synchronized void syncSend(String path, InputStream data, long totalLength,
                                      StreamProgress progress) throws Exception {
        if (!isConnected()) throw new IOException("ADB 未连接");
        int lid = nextLocalId++;
        socket.setSoTimeout(15000);
        msg(out, A_OPEN, lid, 0, "sync:\0".getBytes("UTF-8"));
        int rid = -1;
        long deadline = System.currentTimeMillis() + 15000;
        while (rid < 0) {
            int[] h = readHeader(in);
            byte[] p = readPayload(in, h[3]);
            int cmd = h[0];
            if (cmd == A_OKAY && h[2] == lid) {
                rid = h[1];
            } else if (cmd == A_CLSE && h[2] == lid) {
                throw new IOException("sync 服务拒绝连接");
            }
            if (System.currentTimeMillis() > deadline) throw new IOException("打开 sync 服务超时");
        }

        // SEND 参数是现代 adb 格式：path,mode（无 NUL）
        byte[] pathArg = (path + ",33206").getBytes("UTF-8");
        ByteArrayOutputStream send = new ByteArrayOutputStream();
        send.write("SEND".getBytes("US-ASCII"));
        writeInt(send, pathArg.length);
        send.write(pathArg);
        sendSyncPacket(lid, rid, send.toByteArray());

        byte[] buf = new byte[SYNC_CHUNK];
        long sent = 0;
        int n;
        while ((n = data.read(buf)) > 0) {
            ByteArrayOutputStream pkt = new ByteArrayOutputStream(8 + n);
            pkt.write("DATA".getBytes("US-ASCII"));
            writeInt(pkt, n);
            pkt.write(buf, 0, n);
            sendSyncPacket(lid, rid, pkt.toByteArray());
            sent += n;
            if (progress != null) progress.onProgress(sent, totalLength);
        }

        ByteArrayOutputStream done = new ByteArrayOutputStream();
        done.write("DONE".getBytes("US-ASCII"));
        writeInt(done, (int) (System.currentTimeMillis() / 1000L));
        sendSyncPacket(lid, rid, done.toByteArray());

        // 读 sync 服务响应：OKAY(8字节) 或 FAIL + 错误文本
        ByteArrayOutputStream acc = new ByteArrayOutputStream();
        boolean complete = false;
        socket.setSoTimeout(30000);
        while (!complete) {
            int[] h = readHeader(in);
            byte[] p = readPayload(in, h[3]);
            int cmd = h[0];
            if (cmd == A_OKAY) {
                continue;
            } else if (cmd == A_WRTE) {
                if (h[2] == lid) {
                    acc.write(p);
                    msg(out, A_OKAY, lid, h[1], new byte[0]);
                }
                byte[] arr = acc.toByteArray();
                if (arr.length >= 8) {
                    String id = new String(arr, 0, 4, "US-ASCII");
                    int len = leInt(arr, 4);
                    if ((id.equals("OKAY") || id.equals("FAIL")) && arr.length >= 8 + len) {
                        complete = true;
                        if (id.equals("FAIL")) {
                            throw new IOException("推送失败: " + new String(arr, 8, len, "UTF-8"));
                        }
                    }
                }
            } else if (cmd == A_CLSE) {
                if (h[2] == lid) throw new IOException("推送过程中连接关闭");
            }
        }
        socket.setSoTimeout(15000);
    }

    private static void writeInt(ByteArrayOutputStream b, int v) {
        b.write(v & 0xFF);
        b.write((v >> 8) & 0xFF);
        b.write((v >> 16) & 0xFF);
        b.write((v >> 24) & 0xFF);
    }

    private static int leInt(byte[] b, int p) {
        return (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8)
                | ((b[p + 2] & 0xFF) << 16) | ((b[p + 3] & 0xFF) << 24);
    }

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return b;
    }
}
