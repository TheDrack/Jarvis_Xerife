package com.thedrackjesus.jarvislauncher;

/**
 * Structural QR tests. The encoder was additionally verified by
 * decoding generated matrices with an independent decoder
 * (zxing-cpp) during development for the setup URL and edge
 * sizes; these JVM checks pin finder/timing/format structure,
 * version selection and determinism so regressions fail loudly.
 */
public class QrCodeTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        String url = "http://192.168.0.4:18765/remote/setup?t=TOKENATUAL1";
        QrCode q = QrCode.encode(url);
        check(q.version == 4 && q.size == 33, "setup URL fits v4-M");
        check(q.mask >= 0 && q.mask <= 7, "mask in range");

        // Finder patterns: dark ring + 3x3 core, light separator.
        int[][] centers = {{3, 3}, {q.size - 4, 3}, {3, q.size - 4}};
        for (int[] c : centers) {
            check(q.module(c[0], c[1]), "finder core dark");
            check(q.module(c[0] - 3, c[1] - 3), "finder ring dark");
            check(!q.module(c[0] - 2, c[1] - 2), "finder inner light");
        }
        check(!q.module(7, 0) && !q.module(0, 7), "separators light");
        // Timing patterns alternate.
        for (int i = 8; i < q.size - 8; i++) {
            check(q.module(i, 6) == (i % 2 == 0), "timing row " + i);
            check(q.module(6, i) == (i % 2 == 0), "timing col " + i);
        }
        // Dark module always present.
        check(q.module(8, q.size - 8), "dark module");
        // Alignment pattern center for v4 is (26,26).
        check(q.module(26, 26), "alignment center dark");
        check(!q.module(25, 25), "alignment inner light");

        // Format bits: BCH-valid for ECC M and the chosen mask.
        int bits = 0;
        for (int i = 0; i <= 5; i++) if (q.module(8, i)) bits |= 1 << i;
        if (q.module(8, 7)) bits |= 1 << 6;
        if (q.module(8, 8)) bits |= 1 << 7;
        if (q.module(7, 8)) bits |= 1 << 8;
        for (int i = 9; i < 15; i++) {
            if (q.module(14 - i, 8)) bits |= 1 << i;
        }
        int unmasked = bits ^ 0x5412;
        int data = unmasked >>> 10;
        check((data >>> 3) == 0, "format ECC level M");
        check((data & 7) == q.mask, "format mask matches");
        int rem = data;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        }
        check(((data << 10) | rem) == unmasked, "format BCH valid");

        // Version selection grows with payload and caps honestly.
        check(QrCode.encode("A").version == 1, "tiny payload v1");
        check(QrCode.encode("x".repeat(150)).version == 8, "150 bytes v8");
        boolean threw = false;
        try {
            QrCode.encode("x".repeat(400));
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "oversized payload rejected");

        // Deterministic: same input, same matrix.
        QrCode again = QrCode.encode(url);
        check(again.mask == q.mask, "deterministic mask");
        for (int y = 0; y < q.size; y++) {
            for (int x = 0; x < q.size; x++) {
                check(again.module(x, y) == q.module(x, y),
                        "deterministic module " + x + "," + y);
            }
        }
        // Different token, different matrix (dynamic QR).
        QrCode other = QrCode.encode(
                "http://192.168.0.4:18765/remote/setup?t=TOKENNOVO22");
        boolean differs = false;
        for (int y = 0; y < q.size && !differs; y++) {
            for (int x = 0; x < q.size; x++) {
                if (other.module(x, y) != q.module(x, y)) differs = true;
            }
        }
        check(differs, "different token changes matrix");
        System.out.println("QrCodeTest OK");
    }
}
