package com.thedrackjesus.jarvislauncher;

import android.content.Context;
import android.util.Base64;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

import javax.crypto.Cipher;

/**
 * RSA authentication for the launcher's own ADB client.
 *
 * Proven 21/12/2026: once /data/misc/adb/adb_keys exists, adbd
 * demands AUTH from every TCP client, and the old unauthenticated
 * bootstrap client gave up -- after a reboot the helper never
 * came back and buttons stayed dead. The launcher now owns an
 * RSA keypair (private key only in its private files dir, never
 * logged or sent over the LAN); its public key in Android adb
 * format is exposed for one-time seeding into adb_keys, after
 * which bootstrap/reserve authenticate like any authorized host
 * and LAN ADB stays authenticated too.
 */
final class AdbAuth {
    private static KeyPair cached;

    private AdbAuth() {}

    static synchronized KeyPair keyPair(Context ctx) throws Exception {
        if (cached != null) return cached;
        File priv = new File(ctx.getFilesDir(), "adb_client_key.pkcs8");
        File pub = new File(ctx.getFilesDir(), "adb_client_key.x509");
        KeyFactory kf = KeyFactory.getInstance("RSA");
        if (priv.exists() && pub.exists()) {
            PrivateKey pk = kf.generatePrivate(new PKCS8EncodedKeySpec(
                    readAll(priv)));
            PublicKey uk = kf.generatePublic(new X509EncodedKeySpec(
                    readAll(pub)));
            cached = new KeyPair(uk, pk);
            return cached;
        }
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        cached = gen.generateKeyPair();
        writeAll(priv, cached.getPrivate().getEncoded());
        writeAll(pub, cached.getPublic().getEncoded());
        // Public key also in external files so an authorized shell
        // can seed adb_keys without the LAN token. Public only.
        try {
            File dir = ctx.getExternalFilesDir(null);
            if (dir != null) {
                writeAll(new File(dir, "adb_pubkey.txt"),
                        (adbPublicKey(ctx) + "\n")
                                .getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {}
        State.log(ctx, "adb client keypair generated");
        return cached;
    }

    private static byte[] readAll(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        byte[] buf = new byte[(int) f.length()];
        int got = 0;
        while (got < buf.length) {
            int n = in.read(buf, got, buf.length - got);
            if (n < 0) break;
            got += n;
        }
        in.close();
        return buf;
    }

    private static void writeAll(File f, byte[] data) throws Exception {
        FileOutputStream out = new FileOutputStream(f);
        out.write(data);
        out.close();
    }

    /** Sign the 20-byte AUTH token (already a SHA-1 digest):
     *  PKCS#1 v1.5 with the SHA-1 DigestInfo prefix, which is what
     *  adbd verifies with RSA_verify(NID_sha1). */
    static byte[] signToken(Context ctx, byte[] token) throws Exception {
        byte[] prefix = {
                0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
                0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14};
        byte[] digestInfo = new byte[prefix.length + token.length];
        System.arraycopy(prefix, 0, digestInfo, 0, prefix.length);
        System.arraycopy(token, 0, digestInfo, prefix.length,
                token.length);
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, keyPair(ctx).getPrivate());
        return cipher.doFinal(digestInfo);
    }

    /** Android adb public key format: base64 of
     *  {u32 words, u32 n0inv, modulus LE, rr LE, u32 exponent}
     *  plus a name. */
    static String adbPublicKey(Context ctx) throws Exception {
        RSAPublicKey pub = (RSAPublicKey) keyPair(ctx).getPublic();
        BigInteger modulus = pub.getModulus();
        int words = 64; // 2048-bit
        BigInteger two32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = two32.subtract(
                modulus.modInverse(two32)).mod(two32);
        BigInteger rr = BigInteger.ONE.shiftLeft(2 * 2048)
                .mod(modulus);
        byte[] struct = new byte[4 + 4 + 256 + 256 + 4];
        put32le(struct, 0, words);
        put32le(struct, 4, n0inv.intValue());
        putLe(struct, 8, modulus, 256);
        putLe(struct, 8 + 256, rr, 256);
        put32le(struct, 8 + 512, pub.getPublicExponent().intValue());
        return Base64.encodeToString(struct, Base64.NO_WRAP)
                + " jarvis-launcher@hy320";
    }

    private static void put32le(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16);
        b[off + 3] = (byte) (v >> 24);
    }

    private static void putLe(byte[] b, int off, BigInteger v, int len) {
        byte[] be = v.toByteArray();
        for (int i = 0; i < len; i++) {
            int src = be.length - 1 - i;
            b[off + i] = src >= 0 ? be[src] : 0;
        }
    }
}
