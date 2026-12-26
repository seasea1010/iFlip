// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import java.util.ArrayList;
import java.util.List;

/**
 * Reading a member's chunk list: how many bytes, from its start, of each chunk
 * of the .part are on the storage. A list begins with "#chunk N" naming its
 * chunk size, then a line "I" for chunk I whole and "I+N" for its first N
 * bytes. A list without the first line is an earlier build's, counted on
 * LEGACY_CHUNK bytes; it is read across onto the current grid, so a download
 * begun before an update keeps every byte it had. Only lines ended by a
 * newline count: one cut short when the app was ended says more than is
 * there, and what it was about is fetched again. No line vouches for bytes
 * past the .part's length.
 */
final class FirmwareChunks {
    static final long LEGACY_CHUNK = 32L << 20;

    private FirmwareChunks() { }

    /**
     * The prefix of each chunk of {@code chunk} bytes that {@code text} vouches
     * for, of a member of {@code size} bytes whose .part is {@code partLength}
     * bytes long.
     */
    static long[] parse(String text, long size, long partLength, long chunk) {
        long[] got = new long[(int) ((size + chunk - 1) / chunk)];
        String[] lines = text.substring(0, text.lastIndexOf('\n') + 1).split("\n");
        long grid = LEGACY_CHUNK;
        int first = 0;
        if (lines.length > 0 && lines[0].startsWith("#")) {
            first = 1;
            try {
                if (!lines[0].startsWith("#chunk ")) return got;
                grid = Long.parseLong(lines[0].substring(7).trim());
            } catch (NumberFormatException e) {
                return got;  // a declaration that cannot be read vouches for nothing
            }
            if (grid < (64L << 10) || grid > (256L << 20)) return got;
        }
        List<long[]> intervals = new ArrayList<>();
        for (int k = first; k < lines.length; k++) {
            String line = lines[k];
            try {
                int plus = line.indexOf('+');
                long i = Long.parseLong(plus < 0 ? line : line.substring(0, plus));
                if (i < 0 || i > size / grid) continue;
                long chunkBytes = Math.min(size, (i + 1) * grid) - i * grid;
                long n = plus < 0 ? chunkBytes : Long.parseLong(line.substring(plus + 1));
                if (n <= 0 || n > chunkBytes) continue;
                long from = i * grid;
                long to = Math.min(from + n, partLength);
                if (to > from) intervals.add(new long[] {from, to});
            } catch (NumberFormatException e) {
                // not a line of this format: ignored
            }
        }
        intervals.sort((a, b) -> Long.compare(a[0], b[0]));
        // Merge, then each chunk's prefix is what a merged interval covering
        // its start gives it.
        long mergedFrom = -1, mergedTo = -1;
        for (int k = 0; k <= intervals.size(); k++) {
            long[] in = k < intervals.size() ? intervals.get(k) : null;
            if (in != null && mergedFrom >= 0 && in[0] <= mergedTo) {
                mergedTo = Math.max(mergedTo, in[1]);
                continue;
            }
            if (mergedFrom >= 0) {
                for (int i = (int) (mergedFrom / chunk); i < got.length && i * chunk < mergedTo; i++) {
                    if (mergedFrom <= i * chunk)
                        got[i] = Math.max(got[i], Math.min(mergedTo, (i + 1) * chunk) - i * chunk);
                }
            }
            if (in != null) {
                mergedFrom = in[0];
                mergedTo = in[1];
            }
        }
        return got;
    }
}
