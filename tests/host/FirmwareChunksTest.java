// SPDX-License-Identifier: GPL-3.0-or-later
package dev.seasea.iflip;

import java.util.Arrays;

public final class FirmwareChunksTest {
    private static final long MB = 1L << 20;
    private static final long CHUNK = 8 * MB;

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static long bytes(long[] got) {
        long n = 0;
        for (long g : got) n += g;
        return n;
    }

    public static void main(String[] args) {
        // An earlier build's list, counted on 32 MB chunks with no header, read
        // across onto the 8 MB grid: whole chunks stay whole, a partial chunk
        // keeps its bytes. This is a download begun before an update.
        long size = 200 * MB;
        long[] got = FirmwareChunks.parse("0\n2\n1+26214400\n", size, size, CHUNK);
        check(got.length == 25, "chunks " + got.length);
        for (int i = 0; i < 4; i++) check(got[i] == CHUNK, "legacy chunk 0, piece " + i);
        // Legacy chunk 1 has 25 MB: three whole 8 MB pieces and 1 MB of the next.
        check(got[4] == CHUNK && got[5] == CHUNK && got[6] == CHUNK && got[7] == MB,
                "legacy partial " + Arrays.toString(Arrays.copyOfRange(got, 4, 8)));
        for (int i = 8; i < 12; i++) check(got[i] == CHUNK, "legacy chunk 2, piece " + i);
        check(bytes(got) == 32 * MB + 25 * MB + 32 * MB, "legacy bytes " + bytes(got));

        // The HomeView system member's size, half of it down on the old grid.
        long homeView = 7449083904L;
        StringBuilder legacy = new StringBuilder();
        for (int i = 0; i < 111; i++) legacy.append(i).append('\n');
        legacy.append("111+10000000\n");
        got = FirmwareChunks.parse(legacy.toString(), homeView, homeView, CHUNK);
        check(bytes(got) == 111 * 32 * MB + 10000000L, "homeview bytes " + bytes(got));
        check(got[444] == CHUNK && got[445] == 10000000L - CHUNK,
                "homeview partial " + got[444] + " " + got[445]);

        // The current format, with its header.
        got = FirmwareChunks.parse("#chunk 8388608\n0\n1+100\n", size, size, CHUNK);
        check(got[0] == CHUNK && got[1] == 100 && bytes(got) == CHUNK + 100, "current format");

        // A list for a smaller grid, read across: adjacent pieces join up.
        got = FirmwareChunks.parse("#chunk 4194304\n0\n1\n2+100\n", size, size, CHUNK);
        check(got[0] == CHUNK && got[1] == 100, "smaller grid " + got[0] + " " + got[1]);

        // A torn last line vouches for nothing, and no line vouches past the
        // .part's length.
        got = FirmwareChunks.parse("0\n1", size, size, CHUNK);
        check(bytes(got) == 32 * MB, "torn line " + bytes(got));
        got = FirmwareChunks.parse("0\n1\n", size, 40 * MB, CHUNK);
        check(bytes(got) == 40 * MB, "past part length " + bytes(got));

        // A header that cannot be read vouches for nothing rather than being
        // misread on the wrong grid.
        check(bytes(FirmwareChunks.parse("#chunk soon\n0\n", size, size, CHUNK)) == 0,
                "unreadable header");
        check(bytes(FirmwareChunks.parse("#other\n0\n", size, size, CHUNK)) == 0, "other header");

        // Out-of-range and malformed lines are ignored, not fatal.
        got = FirmwareChunks.parse("#chunk 8388608\n999\n-1\nx\n1+99999999\n2\n", size, size, CHUNK);
        check(bytes(got) == CHUNK && got[2] == CHUNK, "malformed lines " + bytes(got));

        System.out.println("FirmwareChunksTest passed");
    }
}
