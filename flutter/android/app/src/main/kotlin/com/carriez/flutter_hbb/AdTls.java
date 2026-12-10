package com.carriez.flutter_hbb;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.io.ByteArrayInputStream;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * RustDeskAD (#106): TLS 1.3 for Android wireless debugging (Android 11+), as the adb host does it.
 * The client certificate is a self-signed X.509 built from the app's adb RSA key: adbd recognises the
 * client by that key (stored on pairing). The server certificate is not checked — adb does the same;
 * the pairing protocol binds the TLS channel to the pairing code through exported keying material.
 */
final class AdTls {
    private static final String ALIAS = "adb";

    private AdTls() {
    }

    /** TLS 1.3 context presenting our adb key. */
    static SSLContext context(KeyPair key) throws IOException {
        try {
            final X509Certificate cert = certificate(key);
            final PrivateKey priv = key.getPrivate();
            KeyManager km = new X509ExtendedKeyManager() {
                @Override
                public String[] getClientAliases(String t, Principal[] i) {
                    return new String[]{ALIAS};
                }

                @Override
                public String chooseClientAlias(String[] t, Principal[] i, Socket s) {
                    return ALIAS;
                }

                @Override
                public String chooseEngineClientAlias(String[] t, Principal[] i, SSLEngine e) {
                    return ALIAS;
                }

                @Override
                public String[] getServerAliases(String t, Principal[] i) {
                    return new String[]{ALIAS};
                }

                @Override
                public String chooseServerAlias(String t, Principal[] i, Socket s) {
                    return ALIAS;
                }

                @Override
                public String chooseEngineServerAlias(String t, Principal[] i, SSLEngine e) {
                    return ALIAS;
                }

                @Override
                public X509Certificate[] getCertificateChain(String a) {
                    return new X509Certificate[]{cert};
                }

                @Override
                public PrivateKey getPrivateKey(String a) {
                    return priv;
                }
            };
            TrustManager tm = new X509TrustManager() {  // adb peers are self-signed; see the class comment
                @Override
                public void checkClientTrusted(X509Certificate[] c, String a) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] c, String a) {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            };
            SSLContext ctx = SSLContext.getInstance("TLSv1.3");
            ctx.init(new KeyManager[]{km}, new TrustManager[]{tm}, null);
            return ctx;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("TLS 1.3 unavailable: " + e, e);
        }
    }

    /** Client-mode TLS 1.3 over an already connected socket; handshake done on return. */
    static SSLSocket client(SSLContext ctx, Socket raw, String host, int port) throws IOException {
        SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(raw, host, port, true);
        s.setUseClientMode(true);
        s.setEnabledProtocols(new String[]{"TLSv1.3"});
        s.startHandshake();
        return s;
    }

    /**
     * RFC 5705/8446 exported keying material: android.net.ssl.SSLSockets (Android 10+) or, for desktop
     * tests, org.conscrypt.Conscrypt — both have exportKeyingMaterial(SSLSocket, String, byte[], int).
     */
    static byte[] exportKeyingMaterial(SSLSocket s, String label, int length) throws IOException {
        Throwable last = null;
        for (String cls : new String[]{"android.net.ssl.SSLSockets", "org.conscrypt.Conscrypt"}) {
            try {
                Object r = Class.forName(cls)
                        .getMethod("exportKeyingMaterial", SSLSocket.class, String.class, byte[].class, int.class)
                        .invoke(null, s, label, null, length);
                if (r instanceof byte[] && ((byte[]) r).length == length) return (byte[]) r;
            } catch (ClassNotFoundException e) {
                last = e;
            } catch (java.lang.reflect.InvocationTargetException e) {
                last = e.getCause();
            } catch (Exception e) {
                last = e;
            }
        }
        throw new IOException("exportKeyingMaterial unavailable: " + last);
    }

    // ---- self-signed certificate (hand-written DER: Android has no public certificate builder) ----

    static X509Certificate certificate(KeyPair key) throws Exception {
        byte[] sha256WithRsa = seq(oid(new int[]{1, 2, 840, 113549, 1, 1, 11}), new byte[]{0x05, 0x00});
        byte[] name = seq(set(seq(oid(new int[]{2, 5, 4, 3}),
                tlv(0x0c, "adb".getBytes(StandardCharsets.US_ASCII)))));
        byte[] validity = seq(tlv(0x17, "000101000000Z".getBytes(StandardCharsets.US_ASCII)),
                tlv(0x17, "491231235959Z".getBytes(StandardCharsets.US_ASCII)));
        byte[] tbs = seq(tlv(0xa0, tlv(0x02, new byte[]{2})), tlv(0x02, new byte[]{1}), sha256WithRsa, name,
                validity, name, key.getPublic().getEncoded());
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(key.getPrivate());
        sig.update(tbs);
        byte[] s = sig.sign();
        byte[] bits = new byte[s.length + 1];
        System.arraycopy(s, 0, bits, 1, s.length);
        byte[] der = seq(tbs, sha256WithRsa, tlv(0x03, bits));
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
    }

    private static byte[] seq(byte[]... parts) {
        return tlv(0x30, cat(parts));
    }

    private static byte[] set(byte[]... parts) {
        return tlv(0x31, cat(parts));
    }

    private static byte[] oid(int[] arcs) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(arcs[0] * 40 + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            int v = arcs[i];
            int n = 0;
            byte[] tmp = new byte[5];
            do {
                tmp[n++] = (byte) (v & 0x7f);
                v >>>= 7;
            } while (v != 0);
            for (int j = n - 1; j >= 0; j--) b.write(tmp[j] | (j > 0 ? 0x80 : 0));
        }
        return tlv(0x06, b.toByteArray());
    }

    private static byte[] tlv(int tag, byte[] v) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(tag);
        int len = v.length;
        if (len < 0x80) {
            b.write(len);
        } else if (len < 0x100) {
            b.write(0x81);
            b.write(len);
        } else if (len < 0x10000) {
            b.write(0x82);
            b.write(len >> 8);
            b.write(len & 0xff);
        } else {
            b.write(0x83);
            b.write(len >> 16);
            b.write(len >> 8 & 0xff);
            b.write(len & 0xff);
        }
        b.write(v, 0, v.length);
        return b.toByteArray();
    }

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (byte[] p : parts) b.write(p, 0, p.length);
        return b.toByteArray();
    }
}
