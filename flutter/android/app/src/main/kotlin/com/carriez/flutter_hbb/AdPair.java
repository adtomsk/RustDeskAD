package com.carriez.flutter_hbb;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * RustDeskAD (#106): Android 11+ wireless debugging "Pair device with pairing code", client side —
 * the same protocol as `adb pair host:port code` (adb/pairing_connection, adb/pairing_auth):
 *   TLS 1.3 -> exported keying material (label "adb-label\0", 64 bytes) -> SPAKE2 (BoringSSL, Ed25519,
 *   password = code + EKM) -> HKDF-SHA256 -> AES-128-GCM -> PeerInfo exchange (our adb public key).
 * After success adbd trusts our key: AdAdb connects to the TLS port with the same key.
 */
public final class AdPair {
    static final byte[] CLIENT_NAME = "adb pair client\0".getBytes(StandardCharsets.US_ASCII);
    static final byte[] SERVER_NAME = "adb pair server\0".getBytes(StandardCharsets.US_ASCII);
    static final String EKM_LABEL = "adb-label\0";
    static final int EKM_SIZE = 64;
    static final int MSG_SPAKE2 = 0, MSG_PEER_INFO = 1;
    static final int PEER_INFO_SIZE = 8192, MAX_PAYLOAD = 2 * PEER_INFO_SIZE;

    private AdPair() {
    }

    /** Pairs with the code shown on the screen. Throws IOException on a wrong code or any failure. */
    public static void pair(String host, int port, String code, KeyPair key, String name, int timeoutMs)
            throws IOException {
        SSLContext ctx = AdTls.context(key);
        Socket raw = new Socket();
        raw.setTcpNoDelay(true);
        raw.connect(new InetSocketAddress(host, port), timeoutMs);
        raw.setSoTimeout(timeoutMs);
        try (SSLSocket s = AdTls.client(ctx, raw, host, port)) {
            byte[] ekm = AdTls.exportKeyingMaterial(s, EKM_LABEL, EKM_SIZE);
            Auth auth = new Auth(true, password(code, ekm));
            exchange(s, auth, peerInfo(AdAdb.publicKeyBlob(key, name)));
        } finally {
            raw.close();
        }
    }

    static byte[] password(String code, byte[] ekm) {
        byte[] c = code.trim().getBytes(StandardCharsets.UTF_8);
        byte[] pw = new byte[c.length + ekm.length];
        System.arraycopy(c, 0, pw, 0, c.length);
        System.arraycopy(ekm, 0, pw, c.length, ekm.length);
        return pw;
    }

    static byte[] peerInfo(byte[] pubKey) {
        byte[] info = new byte[PEER_INFO_SIZE];
        info[0] = 0;  // ADB_RSA_PUB_KEY
        System.arraycopy(pubKey, 0, info, 1, Math.min(pubKey.length, PEER_INFO_SIZE - 1));
        return info;
    }

    /** Both sides: send own SPAKE2 message, read the peer's; then the encrypted PeerInfo. Returns the peer's. */
    static byte[] exchange(SSLSocket s, Auth auth, byte[] myInfo) throws IOException {
        OutputStream out = s.getOutputStream();
        DataInputStream in = new DataInputStream(s.getInputStream());
        writePacket(out, MSG_SPAKE2, auth.msg());
        auth.init(readPacket(in, MSG_SPAKE2));
        writePacket(out, MSG_PEER_INFO, auth.encrypt(myInfo));
        byte[] theirs = auth.decrypt(readPacket(in, MSG_PEER_INFO));  // wrong code -> GCM tag mismatch
        if (theirs.length != PEER_INFO_SIZE) throw new IOException("bad peer info");
        return theirs;
    }

    static void writePacket(OutputStream out, int type, byte[] payload) throws IOException {
        ByteBuffer h = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN);
        h.put((byte) 1).put((byte) type).putInt(payload.length);
        out.write(h.array());
        out.write(payload);
        out.flush();
    }

    static byte[] readPacket(DataInputStream in, int type) throws IOException {
        byte[] hb = new byte[6];
        in.readFully(hb);
        ByteBuffer h = ByteBuffer.wrap(hb).order(ByteOrder.BIG_ENDIAN);
        int version = h.get(), t = h.get(), len = h.getInt();
        if (version != 1 || t != type || len <= 0 || len > MAX_PAYLOAD) {
            throw new IOException("bad pairing packet " + version + "/" + t + "/" + len);
        }
        byte[] p = new byte[len];
        in.readFully(p);
        return p;
    }

    // ---- pairing_auth: SPAKE2 + AES-128-GCM ----

    static final class Auth {
        private final Spake2 spake;
        private final byte[] msg;
        private SecretKeySpec aes;
        private long encSeq, decSeq;

        Auth(boolean client, byte[] password) {
            spake = client ? new Spake2(true, CLIENT_NAME, SERVER_NAME) : new Spake2(false, SERVER_NAME, CLIENT_NAME);
            msg = spake.generateMsg(password, new SecureRandom());
        }

        byte[] msg() {
            return msg.clone();
        }

        void init(byte[] theirMsg) throws IOException {
            byte[] key = spake.processMsg(theirMsg);
            aes = new SecretKeySpec(hkdf(key, "adb pairing_auth aes-128-gcm key".getBytes(StandardCharsets.US_ASCII),
                    16), "AES");
        }

        byte[] encrypt(byte[] plain) throws IOException {
            return gcm(Cipher.ENCRYPT_MODE, encSeq++, plain);
        }

        byte[] decrypt(byte[] data) throws IOException {
            return gcm(Cipher.DECRYPT_MODE, decSeq++, data);
        }

        private byte[] gcm(int mode, long seq, byte[] data) throws IOException {
            try {
                byte[] nonce = new byte[12];
                ByteBuffer.wrap(nonce).order(ByteOrder.LITTLE_ENDIAN).putLong(seq);
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(mode, aes, new GCMParameterSpec(128, nonce));
                return c.doFinal(data);
            } catch (Exception e) {
                throw new IOException(mode == Cipher.DECRYPT_MODE ? "wrong pairing code" : "encrypt failed", e);
            }
        }
    }

    /** HKDF-SHA256 with an empty salt (RFC 5869: HashLen zero bytes), as BoringSSL HKDF(salt=NULL). */
    static byte[] hkdf(byte[] ikm, byte[] info, int len) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(new byte[32], "HmacSHA256"));
            byte[] prk = mac.doFinal(ikm);
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            byte[] out = new byte[len];
            byte[] t = new byte[0];
            for (int off = 0, i = 1; off < len; i++) {
                mac.update(t);
                mac.update(info);
                mac.update((byte) i);
                t = mac.doFinal();
                int n = Math.min(t.length, len - off);
                System.arraycopy(t, 0, out, off, n);
                off += n;
            }
            return out;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    // ---- SPAKE2 over edwards25519, byte-compatible with BoringSSL crypto/curve25519/spake25519 ----

    static final class Spake2 {
        // M and N from BoringSSL spake25519 (encoded points, see the comment there)
        static final String M_HEX = "5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e";
        static final String N_HEX = "10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778";

        private final boolean alice;
        private final byte[] myName, theirName;
        private BigInteger privateKey, passwordScalar;
        private byte[] passwordHash, myMsg;

        Spake2(boolean alice, byte[] myName, byte[] theirName) {
            this.alice = alice;
            this.myName = myName.clone();
            this.theirName = theirName.clone();
        }

        byte[] generateMsg(byte[] password, SecureRandom rnd) {
            byte[] tmp = new byte[64];
            rnd.nextBytes(tmp);
            // x25519_sc_reduce, then left_shift_3 (multiply by the cofactor)
            privateKey = Ed.leInt(tmp).mod(Ed.L).shiftLeft(3);
            Ed.Point p = Ed.B.mul(privateKey);
            passwordHash = sha512(password);
            BigInteger ps = Ed.leInt(passwordHash).mod(Ed.L);
            // BoringSSL "password scalar hack": add L, 2L, 4L so the scalar is a multiple of 8
            BigInteger order = Ed.L;
            for (int bit = 1; bit <= 4; bit <<= 1) {
                if (ps.testBit(Integer.numberOfTrailingZeros(bit))) ps = ps.add(order);
                order = order.shiftLeft(1);
            }
            passwordScalar = ps;
            Ed.Point mask = (alice ? Ed.M : Ed.N).mul(passwordScalar);
            myMsg = p.add(mask).encode();
            return myMsg.clone();
        }

        byte[] processMsg(byte[] theirMsg) throws IOException {
            if (myMsg == null || theirMsg.length != 32) throw new IOException("spake2 state");
            Ed.Point q = Ed.decode(theirMsg);
            if (q == null) throw new IOException("spake2: point not on curve");
            Ed.Point peersMask = (alice ? Ed.N : Ed.M).mul(passwordScalar);
            byte[] dh = q.add(peersMask.negate()).mul(privateKey).encode();
            try {
                MessageDigest sha = MessageDigest.getInstance("SHA-512");
                if (alice) {
                    lp(sha, myName);
                    lp(sha, theirName);
                    lp(sha, myMsg);
                    lp(sha, theirMsg);
                } else {
                    lp(sha, theirName);
                    lp(sha, myName);
                    lp(sha, theirMsg);
                    lp(sha, myMsg);
                }
                lp(sha, dh);
                lp(sha, passwordHash);
                return sha.digest();
            } catch (Exception e) {
                throw new IOException(e);
            }
        }

        private static void lp(MessageDigest sha, byte[] d) {
            byte[] len = new byte[8];
            ByteBuffer.wrap(len).order(ByteOrder.LITTLE_ENDIAN).putLong(d.length);
            sha.update(len);
            sha.update(d);
        }

        private static byte[] sha512(byte[] d) {
            try {
                return MessageDigest.getInstance("SHA-512").digest(d);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** Minimal edwards25519 (affine, BigInteger): a handful of scalar multiplications per pairing. */
    static final class Ed {
        static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
        static final BigInteger L = BigInteger.ONE.shiftLeft(252)
                .add(new BigInteger("27742317777372353535851937790883648493"));
        static final BigInteger D = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
        static final BigInteger SQRT_M1 = BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).shiftRight(2), P);
        static final Point ZERO = new Point(BigInteger.ZERO, BigInteger.ONE);
        static final Point B = decode(encodeY(BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)));
        static final Point M = decode(hex(Spake2.M_HEX));
        static final Point N = decode(hex(Spake2.N_HEX));

        static final class Point {
            final BigInteger x, y;

            Point(BigInteger x, BigInteger y) {
                this.x = x;
                this.y = y;
            }

            Point add(Point o) {
                BigInteger t = D.multiply(x).multiply(o.x).multiply(y).multiply(o.y).mod(P);
                BigInteger x3 = x.multiply(o.y).add(y.multiply(o.x)).multiply(BigInteger.ONE.add(t).modInverse(P)).mod(P);
                BigInteger y3 = y.multiply(o.y).add(x.multiply(o.x))
                        .multiply(BigInteger.ONE.subtract(t).mod(P).modInverse(P)).mod(P);
                return new Point(x3, y3);
            }

            Point negate() {
                return new Point(P.subtract(x).mod(P), y);
            }

            Point mul(BigInteger k) {
                Point r = ZERO;
                for (int i = k.bitLength() - 1; i >= 0; i--) {
                    r = r.add(r);
                    if (k.testBit(i)) r = r.add(this);
                }
                return r;
            }

            byte[] encode() {
                byte[] b = encodeY(y);
                if (x.testBit(0)) b[31] |= (byte) 0x80;
                return b;
            }
        }

        /** Decodes a point (as ge_frombytes_vartime); null if not on the curve. */
        static Point decode(byte[] s) {
            if (s.length != 32) return null;
            byte[] c = s.clone();
            boolean sign = (c[31] & 0x80) != 0;
            c[31] &= 0x7f;
            BigInteger y = leInt(c);
            if (y.compareTo(P) >= 0) return null;
            BigInteger y2 = y.multiply(y).mod(P);
            BigInteger u = y2.subtract(BigInteger.ONE).mod(P);
            BigInteger v = D.multiply(y2).add(BigInteger.ONE).mod(P);
            BigInteger x2 = u.multiply(v.modInverse(P)).mod(P);
            BigInteger x = x2.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P);
            if (!x.multiply(x).mod(P).equals(x2)) x = x.multiply(SQRT_M1).mod(P);
            if (!x.multiply(x).mod(P).equals(x2)) return null;
            if (x.signum() == 0 && sign) return null;
            if (x.testBit(0) != sign) x = P.subtract(x);
            return new Point(x, y);
        }

        static byte[] encodeY(BigInteger y) {
            byte[] be = y.toByteArray();
            byte[] le = new byte[32];
            for (int i = 0; i < 32 && i < be.length; i++) le[i] = be[be.length - 1 - i];
            return le;
        }

        static BigInteger leInt(byte[] le) {
            byte[] be = new byte[le.length];
            for (int i = 0; i < le.length; i++) be[i] = le[le.length - 1 - i];
            return new BigInteger(1, be);
        }

        static byte[] hex(String h) {
            byte[] b = new byte[h.length() / 2];
            for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
            return b;
        }
    }
}
