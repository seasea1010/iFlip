// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

/**
 * Combining CRC-32 values (the zip's, java.util.zip.CRC32's) of consecutive
 * pieces into the CRC of the whole, so a big member can be checked by several
 * threads over pieces of it at once instead of one thread reading gigabytes
 * while the network stands idle. The operator algebra is the standard one
 * (as in zlib's crc32_combine): the effect of appending zero bytes is a
 * linear operator over GF(2), squared as the length's bits require.
 */
final class FirmwareCrc {
    private FirmwareCrc() { }

    /** The CRC of A followed by B, from A's CRC, B's CRC and B's length in bytes. */
    static long combine(long crcA, long crcB, long lenB) {
        if (lenB <= 0) return crcA;
        long[] odd = new long[32];
        long[] even = new long[32];
        odd[0] = 0xedb88320L;  // the CRC-32 polynomial, reflected
        long row = 1;
        for (int n = 1; n < 32; n++) {
            odd[n] = row;
            row <<= 1;
        }
        square(even, odd);   // operator for two zero bits
        square(odd, even);   // operator for four zero bits
        long crc = crcA;
        long len = lenB;
        for (;;) {
            square(even, odd);              // operator for one zero byte, then squared per bit
            if ((len & 1) != 0) crc = times(even, crc);
            len >>= 1;
            if (len == 0) break;
            square(odd, even);
            if ((len & 1) != 0) crc = times(odd, crc);
            len >>= 1;
            if (len == 0) break;
        }
        return (crc ^ crcB) & 0xffffffffL;
    }

    private static long times(long[] mat, long vec) {
        long sum = 0;
        int index = 0;
        while (vec != 0) {
            if ((vec & 1) != 0) sum ^= mat[index];
            vec >>= 1;
            index++;
        }
        return sum;
    }

    private static void square(long[] square, long[] mat) {
        for (int n = 0; n < 32; n++) square[n] = times(mat, mat[n]);
    }
}
