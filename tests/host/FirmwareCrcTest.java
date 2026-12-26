// SPDX-License-Identifier: GPL-3.0-or-later
package dev.seasea.iflip;

import java.util.Random;
import java.util.zip.CRC32;

public final class FirmwareCrcTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static long crc(byte[] data, int from, int length) {
        CRC32 crc = new CRC32();
        crc.update(data, from, length);
        return crc.getValue();
    }

    public static void main(String[] args) {
        Random random = new Random(42);
        for (int trial = 0; trial < 200; trial++) {
            byte[] data = new byte[random.nextInt(100000)];
            random.nextBytes(data);
            long whole = crc(data, 0, data.length);
            // Every split into pieces, combined left to right, is the whole.
            int pieces = 1 + random.nextInt(8);
            long combined = 0;
            int at = 0;
            for (int piece = 0; piece < pieces; piece++) {
                int end = piece == pieces - 1 ? data.length
                        : at + random.nextInt(data.length - at + 1);
                combined = FirmwareCrc.combine(combined, crc(data, at, end - at), end - at);
                at = end;
            }
            check(combined == whole);
            check(FirmwareCrc.combine(whole, crc(data, 0, 0), 0) == whole);
        }
        System.out.println("FirmwareCrcTest passed");
    }
}
