package com.carriez.flutter_hbb;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * RustDeskAD (#106): minimal ADB client to the device's own adbd ("ADB to self", plain TCP, e.g. port 5555).
 * One connection, one stream. RSA key authentication like the adb host: the first time Android shows
 * "Allow debugging?" on the screen; with "Always allow" later connections need no confirmation.
 * Wireless debugging (Android 11+): adbd answers CNXN with STLS; with an SSLContext from AdTls the
 * connection continues inside TLS 1.3 and adbd recognises the key stored by pairing (AdPair).
 */
public final class AdAdb implements Closeable {
    private static final int A_CNXN = 0x4e584e43, A_AUTH = 0x48545541, A_OPEN = 0x4e45504f,
            A_OKAY = 0x59414b4f, A_CLSE = 0x45534c43, A_WRTE = 0x45545257, A_STLS = 0x534c5453;
    private static final int VERSION = 0x01000001, MAX_DATA = 256 * 1024, STLS_VERSION = 0x01000000;
    private static final int AUTH_TOKEN = 1, AUTH_SIGNATURE = 2, AUTH_RSAPUBLICKEY = 3;
    // DigestInfo prefix for SHA-1: adbd verifies the token as a SHA-1 digest
    private static final byte[] SHA1_PREFIX = {0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a,
            0x05, 0x00, 0x04, 0x14};

    private Socket socket;
    private DataInputStream in;
    private OutputStream out;
    private int maxData = 4096;

    private AdAdb(Socket s) throws IOException {
        socket = s;
        in = new DataInputStream(s.getInputStream());
        out = s.getOutputStream();
    }

    /**
     * Connects and authenticates. Waits up to authWaitMs for the user to confirm the on-screen prompt.
     * Throws IOException on any failure (port closed, refused, not confirmed, TLS-only adbd).
     */
    public static AdAdb connect(String host, int port, KeyPair key, String name, int connectMs, int authWaitMs)
            throws IOException {
        return connect(host, port, key, name, connectMs, authWaitMs, null);
    }

    /** As above; tls != null allows the STLS upgrade (wireless debugging port). */
    public static AdAdb connect(String host, int port, KeyPair key, String name, int connectMs, int authWaitMs,
            SSLContext tls) throws IOException {
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.connect(new InetSocketAddress(host, port), connectMs);
        AdAdb a = new AdAdb(s);
        try {
            s.setSoTimeout(connectMs);
            a.send(A_CNXN, VERSION, MAX_DATA, "host::RustDeskAD\0".getBytes(StandardCharsets.UTF_8));
            boolean sentSignature = false, sentKey = false;
            while (true) {
                Msg m = a.read();
                if (m.cmd == A_CNXN) {
                    a.maxData = Math.max(1024, Math.min(m.arg1, MAX_DATA));
                    a.socket.setSoTimeout(0);
                    return a;
                }
                if (m.cmd == A_STLS) {
                    if (tls == null) throw new IOException("adbd requires TLS");
                    a.send(A_STLS, STLS_VERSION, 0, null);
                    SSLSocket ss = AdTls.client(tls, s, host, port);
                    ss.setSoTimeout(connectMs);
                    a.socket = ss;
                    a.in = new DataInputStream(ss.getInputStream());
                    a.out = ss.getOutputStream();
                    continue;  // adbd now sends CNXN inside TLS (key known from pairing) or closes
                }
                if (m.cmd != A_AUTH || m.arg0 != AUTH_TOKEN) throw new IOException("unexpected " + Integer.toHexString(m.cmd));
                if (!sentSignature) {
                    a.send(A_AUTH, AUTH_SIGNATURE, 0, sign(key, m.data));
                    sentSignature = true;
                } else if (!sentKey) {
                    a.send(A_AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyBlob(key, name));
                    sentKey = true;
                    a.socket.setSoTimeout(authWaitMs);  // the user confirms on the TV
                } else {
                    throw new IOException("key not accepted");
                }
            }
        } catch (IOException | RuntimeException e) {
            a.close();
            throw e instanceof IOException ? (IOException) e : new IOException(e);
        }
    }

    /** Opens a service ("exec:cmd" or "shell:cmd"); the stream lives until either side closes it. */
    public Stream open(String service) throws IOException {
        int localId = 1;
        send(A_OPEN, localId, 0, (service + "\0").getBytes(StandardCharsets.UTF_8));
        socket.setSoTimeout(10000);
        while (true) {
            Msg m = read();
            if (m.cmd == A_OKAY && m.arg1 == localId) {
                socket.setSoTimeout(0);
                return new Stream(localId, m.arg0);
            }
            if (m.cmd == A_CLSE) throw new IOException("service refused: " + service);
        }
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    /** Bidirectional stream: write() sends WRTE and waits for OKAY; output arrives on the reader thread. */
    public final class Stream implements Closeable {
        private final int localId, remoteId;
        private final Semaphore ready = new Semaphore(1);
        private final LinkedBlockingQueue<byte[]> incoming = new LinkedBlockingQueue<>();
        private volatile boolean closed;
        private final InputStream input = new InputStream() {
            private byte[] cur;
            private int pos;

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                while (cur == null || pos >= cur.length) {
                    try {
                        cur = incoming.take();
                    } catch (InterruptedException e) {
                        throw new IOException(e);
                    }
                    pos = 0;
                    if (cur.length == 0) {  // end marker
                        incoming.offer(cur);
                        return -1;
                    }
                }
                int n = Math.min(len, cur.length - pos);
                System.arraycopy(cur, pos, b, off, n);
                pos += n;
                return n;
            }
        };

        private Stream(int localId, int remoteId) {
            this.localId = localId;
            this.remoteId = remoteId;
            Thread t = new Thread(this::pump, "AdAdb-reader");
            t.setDaemon(true);
            t.start();
        }

        public InputStream input() {
            return input;
        }

        public boolean isClosed() {
            return closed;
        }

        private void pump() {
            try {
                while (!closed) {
                    Msg m = read();
                    if (m.cmd == A_WRTE) {
                        send(A_OKAY, localId, remoteId, null);
                        incoming.offer(m.data);
                    } else if (m.cmd == A_OKAY) {
                        ready.release();
                    } else if (m.cmd == A_CLSE) {
                        break;
                    }
                }
            } catch (IOException ignored) {
            }
            closed = true;
            ready.release();
            incoming.offer(new byte[0]);
            AdAdb.this.close();
        }

        public void write(byte[] data) throws IOException {
            for (int off = 0; off < data.length; ) {
                int n = Math.min(maxData, data.length - off);
                try {
                    if (!ready.tryAcquire(5, TimeUnit.SECONDS)) throw new IOException("adb write timeout");
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                if (closed) throw new IOException("adb stream closed");
                byte[] chunk = new byte[n];
                System.arraycopy(data, off, chunk, 0, n);
                send(A_WRTE, localId, remoteId, chunk);
                off += n;
            }
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                try {
                    send(A_CLSE, localId, remoteId, null);
                } catch (IOException ignored) {
                }
            }
            AdAdb.this.close();
        }
    }

    // ---- wire format ----

    private static final class Msg {
        int cmd, arg0, arg1;
        byte[] data;
    }

    private synchronized void send(int cmd, int arg0, int arg1, byte[] data) throws IOException {
        int len = data == null ? 0 : data.length;
        int sum = 0;
        for (int i = 0; i < len; i++) sum += data[i] & 0xff;
        ByteBuffer h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        h.putInt(cmd).putInt(arg0).putInt(arg1).putInt(len).putInt(sum).putInt(cmd ^ 0xffffffff);
        out.write(h.array());
        if (len > 0) out.write(data);
        out.flush();
    }

    private Msg read() throws IOException {
        byte[] hb = new byte[24];
        in.readFully(hb);
        ByteBuffer h = ByteBuffer.wrap(hb).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = h.getInt();
        m.arg0 = h.getInt();
        m.arg1 = h.getInt();
        int len = h.getInt();
        h.getInt();
        if ((h.getInt() ^ 0xffffffff) != m.cmd) throw new IOException("bad adb header");
        if (len < 0 || len > 1024 * 1024) throw new IOException("bad adb length");
        m.data = new byte[len];
        in.readFully(m.data);
        return m;
    }

    // ---- keys ----

    private static byte[] sign(KeyPair key, byte[] token) throws IOException {
        try {
            Signature s = Signature.getInstance("NONEwithRSA");
            s.initSign(key.getPrivate());
            s.update(SHA1_PREFIX);
            s.update(token);
            return s.sign();
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    /** Android adb public key: base64 of mincrypt RSAPublicKey (2048 bit) + " name\0". */
    static byte[] publicKeyBlob(KeyPair key, String name) {
        RSAPublicKey pub = (RSAPublicKey) key.getPublic();
        BigInteger n = pub.getModulus();
        int words = 64;
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = n.mod(r32).modInverse(r32).negate().mod(r32);
        BigInteger rr = BigInteger.ONE.shiftLeft(words * 32 * 2).mod(n);
        ByteBuffer b = ByteBuffer.allocate(4 + 4 + words * 4 * 2 + 4).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(words);
        b.putInt(n0inv.intValue());
        putWords(b, n, words);
        putWords(b, rr, words);
        b.putInt(pub.getPublicExponent().intValue());
        String s = base64(b.array()) + " " + name + "\0";
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // java.util.Base64 needs API 26; minSdk is lower
    private static String base64(byte[] d) {
        final String abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        StringBuilder sb = new StringBuilder((d.length + 2) / 3 * 4);
        for (int i = 0; i < d.length; i += 3) {
            int n = (d[i] & 0xff) << 16 | (i + 1 < d.length ? (d[i + 1] & 0xff) << 8 : 0)
                    | (i + 2 < d.length ? d[i + 2] & 0xff : 0);
            sb.append(abc.charAt(n >> 18 & 63)).append(abc.charAt(n >> 12 & 63))
                    .append(i + 1 < d.length ? abc.charAt(n >> 6 & 63) : '=')
                    .append(i + 2 < d.length ? abc.charAt(n & 63) : '=');
        }
        return sb.toString();
    }

    private static void putWords(ByteBuffer b, BigInteger v, int words) {
        BigInteger mask = BigInteger.ONE.shiftLeft(32).subtract(BigInteger.ONE);
        for (int i = 0; i < words; i++) {
            b.putInt(v.shiftRight(32 * i).and(mask).intValue());
        }
    }
}
