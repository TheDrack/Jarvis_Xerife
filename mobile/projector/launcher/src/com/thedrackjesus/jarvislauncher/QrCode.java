package com.thedrackjesus.jarvislauncher;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Minimal QR Code encoder (byte mode, error correction level M,
 * versions 1-10) written for the "Conectar celular" screen so the
 * launcher needs no external library. Pure Java (no Android
 * imports) so JVM tests can verify structure, format/version bits
 * and Reed-Solomon syndromes.
 *
 * Algorithm follows the QR specification (ISO/IEC 18004):
 * bitstream -> Reed-Solomon blocks -> interleaving -> module
 * placement -> mask chosen by the four penalty rules.
 */
final class QrCode {
    static final int MIN_VERSION = 1;
    static final int MAX_VERSION = 10;
    // ECC level M tables, indexed by version (index 0 unused).
    private static final int[] ECC_PER_BLOCK =
            {-1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26};
    private static final int[] NUM_BLOCKS =
            {-1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5};
    private static final int[][] ALIGN_POS = {
            null, null,
            {6, 18}, {6, 22}, {6, 26}, {6, 30}, {6, 34},
            {6, 22, 38}, {6, 24, 42}, {6, 26, 46}, {6, 28, 50},
    };

    final int version;
    final int size;
    final int mask;
    private final boolean[][] modules; // [y][x], true = dark

    private QrCode(int version, int mask, boolean[][] modules) {
        this.version = version;
        this.size = modules.length;
        this.mask = mask;
        this.modules = modules;
    }

    boolean module(int x, int y) {
        return modules[y][x];
    }

    /** Encodes text as UTF-8 bytes, smallest version that fits. */
    static QrCode encode(String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        for (int ver = MIN_VERSION; ver <= MAX_VERSION; ver++) {
            int capacityBits = dataCapacityCodewords(ver) * 8;
            int usedBits = 4 + (ver <= 9 ? 8 : 16) + data.length * 8;
            if (usedBits <= capacityBits) {
                return encodeVersion(data, ver);
            }
        }
        throw new IllegalArgumentException("texto longo demais para QR v"
                + MAX_VERSION + "-M: " + data.length + " bytes");
    }

    static int dataCapacityCodewords(int ver) {
        return rawDataModules(ver) / 8
                - ECC_PER_BLOCK[ver] * NUM_BLOCKS[ver];
    }

    private static int rawDataModules(int ver) {
        int result = (16 * ver + 128) * ver + 64;
        if (ver >= 2) {
            int numAlign = ver / 7 + 2;
            result -= (25 * numAlign - 10) * numAlign - 55;
            if (ver >= 7) result -= 36;
        }
        return result;
    }

    private static QrCode encodeVersion(byte[] data, int ver) {
        byte[] dataCodewords = makeDataCodewords(data, ver);
        byte[] allCodewords = addEccAndInterleave(dataCodewords, ver);

        boolean[][] best = null;
        int bestMask = -1;
        int bestPenalty = Integer.MAX_VALUE;
        for (int mask = 0; mask < 8; mask++) {
            boolean[][] modules = draw(allCodewords, ver, mask);
            int penalty = penaltyScore(modules);
            if (penalty < bestPenalty) {
                bestPenalty = penalty;
                best = modules;
                bestMask = mask;
            }
        }
        return new QrCode(ver, bestMask, best);
    }

    // ---------------------------------------------------- bitstream

    private static final class BitBuffer {
        private final List<Boolean> bits = new ArrayList<>();
        void append(int value, int length) {
            for (int i = length - 1; i >= 0; i--) {
                bits.add(((value >>> i) & 1) != 0);
            }
        }
        int size() { return bits.size(); }
        boolean get(int i) { return bits.get(i); }
    }

    private static byte[] makeDataCodewords(byte[] data, int ver) {
        int capacityBits = dataCapacityCodewords(ver) * 8;
        BitBuffer bb = new BitBuffer();
        bb.append(0x4, 4); // byte mode
        bb.append(data.length, ver <= 9 ? 8 : 16);
        for (byte b : data) bb.append(b & 0xFF, 8);
        // Terminator and byte alignment.
        bb.append(0, Math.min(4, capacityBits - bb.size()));
        bb.append(0, (8 - bb.size() % 8) % 8);
        // Pad bytes alternating 0xEC, 0x11.
        for (int pad = 0xEC; bb.size() < capacityBits; pad ^= 0xEC ^ 0x11) {
            bb.append(pad, 8);
        }
        byte[] out = new byte[bb.size() / 8];
        for (int i = 0; i < bb.size(); i++) {
            if (bb.get(i)) out[i / 8] |= (byte) (1 << (7 - i % 8));
        }
        return out;
    }

    private static byte[] addEccAndInterleave(byte[] data, int ver) {
        int numBlocks = NUM_BLOCKS[ver];
        int eccLen = ECC_PER_BLOCK[ver];
        int rawCodewords = rawDataModules(ver) / 8;
        int numShort = numBlocks - rawCodewords % numBlocks;
        int shortLen = rawCodewords / numBlocks;

        byte[][] blocks = new byte[numBlocks][];
        byte[] divisor = reedSolomonDivisor(eccLen);
        int k = 0;
        for (int i = 0; i < numBlocks; i++) {
            int datLen = shortLen - eccLen + (i >= numShort ? 1 : 0);
            byte[] block = new byte[shortLen + 1];
            System.arraycopy(data, k, block, 0, datLen);
            k += datLen;
            byte[] ecc = reedSolomonRemainder(
                    Arrays.copyOf(block, datLen), divisor);
            System.arraycopy(ecc, 0, block, block.length - eccLen, eccLen);
            blocks[i] = block;
        }
        // Interleave data bytes, skipping the pad slot of short blocks,
        // then interleave ECC bytes.
        byte[] result = new byte[rawCodewords];
        int idx = 0;
        for (int i = 0; i < blocks[0].length; i++) {
            for (int j = 0; j < numBlocks; j++) {
                if (i != shortLen - eccLen || j >= numShort) {
                    result[idx++] = blocks[j][i];
                }
            }
        }
        return result;
    }

    // ------------------------------------------------ Reed-Solomon

    private static byte[] reedSolomonDivisor(int degree) {
        byte[] result = new byte[degree];
        result[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < result.length; j++) {
                result[j] = (byte) reedSolomonMultiply(result[j] & 0xFF, root);
                if (j + 1 < result.length) result[j] ^= result[j + 1];
            }
            root = reedSolomonMultiply(root, 0x02);
        }
        return result;
    }

    private static byte[] reedSolomonRemainder(byte[] data, byte[] divisor) {
        byte[] result = new byte[divisor.length];
        for (byte b : data) {
            int factor = (b ^ result[0]) & 0xFF;
            System.arraycopy(result, 1, result, 0, result.length - 1);
            result[result.length - 1] = 0;
            for (int i = 0; i < result.length; i++) {
                result[i] ^= (byte) reedSolomonMultiply(
                        divisor[i] & 0xFF, factor);
            }
        }
        return result;
    }

    private static int reedSolomonMultiply(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * 0x11D);
            if (((y >>> i) & 1) != 0) z ^= x;
        }
        return z;
    }

    // ----------------------------------------------------- drawing

    private static boolean[][] draw(byte[] codewords, int ver, int mask) {
        int size = ver * 4 + 17;
        boolean[][] modules = new boolean[size][size];
        boolean[][] function = new boolean[size][size];

        // Timing patterns.
        for (int i = 0; i < size; i++) {
            setFunction(modules, function, 6, i, i % 2 == 0);
            setFunction(modules, function, i, 6, i % 2 == 0);
        }
        // Finder patterns with separators.
        drawFinder(modules, function, 3, 3);
        drawFinder(modules, function, size - 4, 3);
        drawFinder(modules, function, 3, size - 4);
        // Alignment patterns.
        int[] align = ALIGN_POS[ver];
        if (align != null) {
            for (int ay : align) {
                for (int ax : align) {
                    if (!((ax == align[0] && ay == align[0])
                            || (ax == align[0] && ay == align[align.length - 1])
                            || (ax == align[align.length - 1] && ay == align[0]))) {
                        drawAlignment(modules, function, ax, ay);
                    }
                }
            }
        }
        // Reserve format bits (drawn for real below) and version bits.
        drawFormatBits(modules, function, mask);
        if (ver >= 7) drawVersionBits(modules, function, ver);

        // Data modules in the two-column zigzag, mask applied.
        int bitIndex = 0;
        int totalBits = codewords.length * 8;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < size; vert++) {
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    boolean upward = ((right + 1) & 2) == 0;
                    int y = upward ? size - 1 - vert : vert;
                    if (!function[y][x]) {
                        boolean bit = false;
                        if (bitIndex < totalBits) {
                            bit = ((codewords[bitIndex / 8]
                                    >>> (7 - bitIndex % 8)) & 1) != 0;
                            bitIndex++;
                        }
                        if (maskBit(mask, x, y)) bit = !bit;
                        modules[y][x] = bit;
                    }
                }
            }
        }
        return modules;
    }

    private static void setFunction(boolean[][] modules,
                                    boolean[][] function,
                                    int x, int y, boolean dark) {
        modules[y][x] = dark;
        function[y][x] = true;
    }

    private static void drawFinder(boolean[][] modules,
                                   boolean[][] function, int cx, int cy) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int x = cx + dx, y = cy + dy;
                if (x < 0 || x >= modules.length
                        || y < 0 || y >= modules.length) continue;
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                setFunction(modules, function, x, y,
                        dist != 2 && dist != 4);
            }
        }
    }

    private static void drawAlignment(boolean[][] modules,
                                      boolean[][] function, int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                setFunction(modules, function, cx + dx, cy + dy,
                        Math.max(Math.abs(dx), Math.abs(dy)) != 1);
            }
        }
    }

    private static void drawFormatBits(boolean[][] modules,
                                       boolean[][] function, int mask) {
        int size = modules.length;
        int data = (0 << 3) | mask; // ECC level M format bits = 0
        int rem = data;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        }
        int bits = ((data << 10) | rem) ^ 0x5412;
        // First copy, around the top-left finder.
        for (int i = 0; i <= 5; i++) {
            setFunction(modules, function, 8, i, getBit(bits, i));
        }
        setFunction(modules, function, 8, 7, getBit(bits, 6));
        setFunction(modules, function, 8, 8, getBit(bits, 7));
        setFunction(modules, function, 7, 8, getBit(bits, 8));
        for (int i = 9; i < 15; i++) {
            setFunction(modules, function, 14 - i, 8, getBit(bits, i));
        }
        // Second copy, split along the other two finders.
        for (int i = 0; i < 8; i++) {
            setFunction(modules, function, size - 1 - i, 8,
                    getBit(bits, i));
        }
        for (int i = 8; i < 15; i++) {
            setFunction(modules, function, 8, size - 15 + i,
                    getBit(bits, i));
        }
        setFunction(modules, function, 8, size - 8, true); // dark module
    }

    private static void drawVersionBits(boolean[][] modules,
                                        boolean[][] function, int ver) {
        int size = modules.length;
        int rem = ver;
        for (int i = 0; i < 12; i++) {
            rem = (rem << 1) ^ ((rem >>> 11) * 0x1F25);
        }
        int bits = (ver << 12) | rem;
        for (int i = 0; i < 18; i++) {
            boolean bit = getBit(bits, i);
            setFunction(modules, function, size - 11 + i % 3, i / 3, bit);
            setFunction(modules, function, i / 3, size - 11 + i % 3, bit);
        }
    }

    private static boolean getBit(int value, int index) {
        return ((value >>> index) & 1) != 0;
    }

    private static boolean maskBit(int mask, int x, int y) {
        switch (mask) {
            case 0: return (x + y) % 2 == 0;
            case 1: return y % 2 == 0;
            case 2: return x % 3 == 0;
            case 3: return (x + y) % 3 == 0;
            case 4: return (x / 3 + y / 2) % 2 == 0;
            case 5: return (x * y) % 2 + (x * y) % 3 == 0;
            case 6: return ((x * y) % 2 + (x * y) % 3) % 2 == 0;
            case 7: return ((x + y) % 2 + (x * y) % 3) % 2 == 0;
            default: throw new IllegalArgumentException("mask " + mask);
        }
    }

    // ----------------------------------------------------- penalty

    private static final int PENALTY_N1 = 3;
    private static final int PENALTY_N2 = 3;
    private static final int PENALTY_N3 = 40;
    private static final int PENALTY_N4 = 10;

    static int penaltyScore(boolean[][] modules) {
        int size = modules.length;
        int result = 0;
        int[] runHistory = new int[7];

        // Adjacent modules in rows, with finder-like patterns.
        for (int y = 0; y < size; y++) {
            boolean runColor = false;
            int runX = 0;
            Arrays.fill(runHistory, 0);
            for (int x = 0; x < size; x++) {
                if (modules[y][x] == runColor) {
                    runX++;
                    if (runX == 5) result += PENALTY_N1;
                    else if (runX > 5) result++;
                } else {
                    finderPenaltyAddHistory(runX, runHistory, size);
                    if (!runColor) {
                        result += finderPenaltyCountPatterns(runHistory)
                                * PENALTY_N3;
                    }
                    runColor = modules[y][x];
                    runX = 1;
                }
            }
            result += finderPenaltyTerminateAndCount(
                    runColor, runX, runHistory, size) * PENALTY_N3;
        }
        // Adjacent modules in columns, with finder-like patterns.
        for (int x = 0; x < size; x++) {
            boolean runColor = false;
            int runY = 0;
            Arrays.fill(runHistory, 0);
            for (int y = 0; y < size; y++) {
                if (modules[y][x] == runColor) {
                    runY++;
                    if (runY == 5) result += PENALTY_N1;
                    else if (runY > 5) result++;
                } else {
                    finderPenaltyAddHistory(runY, runHistory, size);
                    if (!runColor) {
                        result += finderPenaltyCountPatterns(runHistory)
                                * PENALTY_N3;
                    }
                    runColor = modules[y][x];
                    runY = 1;
                }
            }
            result += finderPenaltyTerminateAndCount(
                    runColor, runY, runHistory, size) * PENALTY_N3;
        }
        // 2x2 blocks of the same color.
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean color = modules[y][x];
                if (color == modules[y][x + 1]
                        && color == modules[y + 1][x]
                        && color == modules[y + 1][x + 1]) {
                    result += PENALTY_N2;
                }
            }
        }
        // Balance of dark and light modules.
        int dark = 0;
        for (boolean[] row : modules) {
            for (boolean cell : row) if (cell) dark++;
        }
        int total = size * size;
        int k = (int) Math.ceil(Math.abs(dark * 20L - total * 10L)
                / (double) total) - 1;
        result += Math.max(0, k) * PENALTY_N4;
        return result;
    }

    private static int finderPenaltyCountPatterns(int[] runHistory) {
        int n = runHistory[1];
        boolean core = n > 0 && runHistory[2] == n
                && runHistory[3] == n * 3 && runHistory[4] == n
                && runHistory[5] == n;
        return (core && runHistory[0] >= n * 4 && runHistory[6] >= n ? 1 : 0)
                + (core && runHistory[6] >= n * 4 && runHistory[0] >= n
                        ? 1 : 0);
    }

    private static int finderPenaltyTerminateAndCount(
            boolean currentRunColor, int currentRunLength,
            int[] runHistory, int size) {
        if (currentRunColor) {
            finderPenaltyAddHistory(currentRunLength, runHistory, size);
            currentRunLength = 0;
        }
        currentRunLength += size; // virtual light border
        finderPenaltyAddHistory(currentRunLength, runHistory, size);
        return finderPenaltyCountPatterns(runHistory);
    }

    private static void finderPenaltyAddHistory(int currentRunLength,
                                                int[] runHistory, int size) {
        if (runHistory[0] == 0) currentRunLength += size; // light border
        System.arraycopy(runHistory, 0, runHistory, 1,
                runHistory.length - 1);
        runHistory[0] = currentRunLength;
    }
}
