package com.lushu.q07shell;

import android.util.Log;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地 ADB 客户端：连车机自己的 adbd（127.0.0.1:5555），以 shell 身份执行命令。
 *
 * 为什么可行：车机上 `service.adb.tcp.port=5555`，adbd 在本机监听；
 * App 作为 adb 客户端连接，用 RSA 签名完成 AUTH，用户点一次"允许调试"即可长期使用。
 *
 * 只实现我们需要的最小子集：CNXN / AUTH / OPEN / WRTE / OKAY / CLSE。
 */
public final class LocalAdb {

    private static final String TAG = "Q07Shell";

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_WRTE = 0x45545257;
    private static final int A_CLSE = 0x45534c43;

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;

    private static final int MAX_DATA = 4096;

    private final KeyPair keyPair;
    private final List<Integer> ports;

    private Socket socket;
    private DataInputStream in;
    private DataOutputStream out;
    private int nextLocalId = 1;
    private volatile String lastError = "";

    public LocalAdb(KeyPair keyPair, List<Integer> candidatePorts) {
        this.keyPair = keyPair;
        this.ports = candidatePorts;
    }

    public String lastError() {
        return lastError;
    }

    public boolean isConnected() {
        return socket != null && socket.isConnected() && !socket.isClosed();
    }

    private void close() {
        try {
            if (socket != null) socket.close();
        } catch (Throwable ignored) {
        }
        socket = null;
        in = null;
        out = null;
    }

    /** 尝试连接并完成握手；已连接直接返回 true。 */
    public synchronized boolean connect() {
        if (isConnected()) return true;
        close();
        java.util.List<String> hosts = new java.util.ArrayList<>();
        hosts.add("127.0.0.1");
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis = java.net.NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a instanceof java.net.Inet4Address) hosts.add(a.getHostAddress());
                }
            }
        } catch (Throwable ignored) {
        }
        Log.i(TAG, "local adb try hosts=" + hosts + " ports=" + ports);
        for (String host : hosts) {
            for (int port : ports) {
                try {
                    Socket s = new Socket();
                    s.connect(new InetSocketAddress(host, port), 1200);
                    s.setSoTimeout(6000);
                    DataInputStream di = new DataInputStream(s.getInputStream());
                    DataOutputStream dos = new DataOutputStream(s.getOutputStream());

                    msg(dos, A_CNXN, 0x01000000, MAX_DATA, ("host::\0").getBytes("UTF-8"));

                    boolean ok = handshake(di, dos, s);
                    if (ok) {
                        socket = s;
                        in = di;
                        out = dos;
                        socket.setSoTimeout(10000);
                        Log.i(TAG, "local adb connected " + host + ":" + port);
                        return true;
                    }
                    s.close();
                } catch (Throwable t) {
                    lastError = host + ":" + port + " " + t;
                    Log.w(TAG, "local adb " + lastError);
                }
            }
        }
        Log.w(TAG, "local adb connect failed: " + lastError);
        return false;
    }

    private boolean handshake(DataInputStream di, DataOutputStream dos, Socket s) throws Exception {
        long deadline = System.currentTimeMillis() + 120000;   // 等用户点"允许"
        int[] h = new int[6];
        int authTokens = 0;
        long lastPubKeyAt = 0;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (!readHeader(di, h)) return false;
            } catch (java.net.SocketTimeoutException te) {
                s.setSoTimeout(1000);
                continue;
            }
            int cmd = h[0];
            byte[] payload = readPayload(di, h[3]);
            if (cmd == A_CNXN) {
                return true;
            }
            if (cmd == A_AUTH && h[1] == AUTH_TOKEN) {
                if (authTokens == 0) {
                    // adb token 本身就是 20 字节 SHA1 摘要：只做 DigestInfo 包装 + PKCS#1 v1.5 签名，
                    // 不能再走 SHA1withRSA（那会二次哈希导致签名被拒）。
                    byte[] prefix = hex("3021300906052b0e03021a05000414");
                    byte[] data = new byte[prefix.length + payload.length];
                    System.arraycopy(prefix, 0, data, 0, prefix.length);
                    System.arraycopy(payload, 0, data, prefix.length, payload.length);
                    byte[] signature;
                    try {
                        Signature sig = Signature.getInstance("NONEwithRSA");
                        sig.initSign(keyPair.getPrivate());
                        sig.update(data);
                        signature = sig.sign();
                    } catch (Throwable t) {
                        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding");
                        c.init(javax.crypto.Cipher.ENCRYPT_MODE, keyPair.getPrivate());
                        signature = c.doFinal(data);
                    }
                    byte[] padded = new byte[256];
                    System.arraycopy(signature, 0, padded, 256 - signature.length, signature.length);
                    msg(dos, A_AUTH, AUTH_SIGNATURE, 0, padded);
                } else {
                    long now = System.currentTimeMillis();
                    if (lastPubKeyAt == 0 || now - lastPubKeyAt > 2500) {
                        msg(dos, A_AUTH, AUTH_RSAPUBLICKEY, 0, adbPublicKey(keyPair));
                        lastPubKeyAt = now;
                    }
                }
                authTokens++;
            }
        }
        lastError = "handshake timeout (是否忘了在车机上点允许调试?)";
        return false;
    }

    private static byte[] hex(String x) {
        byte[] b = new byte[x.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) Integer.parseInt(x.substring(i * 2, i * 2 + 2), 16);
        }
        return b;
    }

    private static void readFully(DataInputStream d, byte[] b) throws Exception {
        d.readFully(b);
    }

    private static boolean readHeader(DataInputStream d, int[] h) throws Exception {
        byte[] buf = new byte[24];
        readFully(d, buf);
        for (int i = 0; i < 6; i++) {
            h[i] = (buf[i * 4] & 0xFF) | ((buf[i * 4 + 1] & 0xFF) << 8)
                    | ((buf[i * 4 + 2] & 0xFF) << 16) | ((buf[i * 4 + 3] & 0xFF) << 24);
        }
        return true;
    }

    private static byte[] readPayload(DataInputStream d, int len) throws Exception {
        if (len <= 0) return new byte[0];
        byte[] b = new byte[len];
        readFully(d, b);
        return b;
    }

    private static void msg(DataOutputStream o, int cmd, int arg0, int arg1, byte[] data) throws Exception {
        byte[] h = new byte[24];
        int[] f = {cmd, arg0, arg1, data == null ? 0 : data.length, 0, cmd ^ 0xFFFFFFFF};
        for (int i = 0; i < 6; i++) {
            h[i * 4] = (byte) (f[i] & 0xFF);
            h[i * 4 + 1] = (byte) ((f[i] >> 8) & 0xFF);
            h[i * 4 + 2] = (byte) ((f[i] >> 16) & 0xFF);
            h[i * 4 + 3] = (byte) ((f[i] >> 24) & 0xFF);
        }
        o.write(h);
        if (data != null && data.length > 0) o.write(data);
        o.flush();
    }

    /** 执行一条 shell 命令，返回标准输出（含 stderr 合并）。 */
    public synchronized String exec(String command) {
        if (!connect()) return "ADB 未连接: " + lastError;
        try {
            int localId = nextLocalId++;
            byte[] open = ("shell:" + command + "\0").getBytes("UTF-8");
            msg(out, A_OPEN, localId, 0, open);

            StringBuilder sb = new StringBuilder();
            int[] h = new int[6];
            long deadline = System.currentTimeMillis() + 20000;
            while (System.currentTimeMillis() < deadline) {
                if (!readHeader(in, h)) break;
                byte[] payload = readPayload(in, h[3]);
                int cmd = h[0];
                if (cmd == A_WRTE) {
                    sb.append(new String(payload, "UTF-8"));
                    // 确认收到，adbd 才会继续发
                    msg(out, A_OKAY, localId, h[1], new byte[0]);
                } else if (cmd == A_CLSE) {
                    if (h[1] == localId) break;
                    msg(out, A_CLSE, localId, h[1], new byte[0]);
                } else if (cmd == A_OKAY) {
                    // 服务端确认，继续等数据
                } else if (cmd == A_AUTH) {
                    // 会话中途要求重新认证：放弃本次
                    lastError = "会话需要重新认证";
                    close();
                    break;
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            lastError = "exec: " + t;
            close();
            return "执行失败: " + t;
        }
    }

    // ---------------------------------------------------------------- 公钥编码

    /** Android adb 的 RSA 公钥格式（base64 后跟 " user@host"）。 */
    private static byte[] adbPublicKey(KeyPair kp) throws Exception {
        RSAPublicKey pub = (RSAPublicKey) kp.getPublic();
        BigInteger n = pub.getModulus();
        BigInteger e = pub.getPublicExponent();

        int words = (n.bitLength() + 31) / 32;
        int len = 4 + 4 + words * 4 + words * 4 + 4;
        byte[] out = new byte[len + 1];
        int p = 0;

        put32(out, p, words); p += 4;                         // modulus_size_words
        // n0inv = -1/n mod 2^32
        BigInteger n0inv = BigInteger.ONE.shiftLeft(32)
                .subtract(n.mod(BigInteger.ONE.shiftLeft(32)).modInverse(BigInteger.ONE.shiftLeft(32)))
                .mod(BigInteger.ONE.shiftLeft(32));
        put32(out, p, n0inv.intValue()); p += 4;
        // modulus, little-endian words
        p = putBig(out, p, n, words);
        // rr = 2^(2*32*words) mod n
        BigInteger rr = BigInteger.ONE.shiftLeft(words * 64).mod(n);
        p = putBig(out, p, rr, words);
        put32(out, p, e.intValue()); p += 4;
        out[p] = 0;

        String b64 = android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP);
        return (b64 + " q07@app\n").getBytes("UTF-8");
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
}
