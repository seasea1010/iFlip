// SPDX-License-Identifier: GPL-3.0-or-later
package dev.seasea.iflip;

public final class FirmwareSpeedTest {
    private static final long SECOND = 1_000_000_000L;
    private static final long MB = 1_000_000L;

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    public static void main(String[] args) {
        // A steady 5 MB/s: the speed settles there and the time left counts
        // down by about the time that passes, without jumping.
        FirmwareSpeed steady = new FirmwareSpeed();
        long total = 1000 * MB;
        long previousEta = -1;
        for (int s = 0; s <= 60; s++) {
            long done = Math.min(total, s * 5 * MB);
            steady.record(s * SECOND, done, total - done);
            if (s == 30) {
                check(Math.abs(steady.speed() - 5 * MB) < MB / 2, "steady speed " + steady.speed());
                check(Math.abs(steady.etaSeconds() - 170) <= 20, "steady eta " + steady.etaSeconds());
            }
            if (previousEta > 0 && steady.etaSeconds() > 0)
                check(Math.abs(steady.etaSeconds() - previousEta) <= 12,
                        "eta jump " + previousEta + " -> " + steady.etaSeconds());
            previousEta = steady.etaSeconds();
        }

        // Bursts and pauses averaging 5 MB/s: the shown speed stays near the
        // average instead of swinging between nothing and the burst rate.
        FirmwareSpeed bursty = new FirmwareSpeed();
        long done = 0;
        for (int s = 0; s <= 120; s++) {
            if (s % 4 == 0 && s > 0) done += 20 * MB;  // 20 MB at once, then three quiet seconds
            bursty.record(s * SECOND, done, total - done);
            if (s >= 60)
                check(bursty.speed() > 2 * MB && bursty.speed() < 9 * MB,
                        "bursty speed at " + s + ": " + bursty.speed());
        }

        // A stall holds the time left where it was instead of climbing, and
        // says it is not progressing; the speed falls away.
        FirmwareSpeed stalled = new FirmwareSpeed();
        for (int s = 0; s <= 40; s++)
            stalled.record(s * SECOND, s * 5 * MB, total - s * 5 * MB);
        long heldEta = stalled.etaSeconds();
        check(heldEta > 0, "eta before stall");
        for (int s = 41; s <= 80; s++)
            stalled.record(s * SECOND, 40 * 5 * MB, total - 40 * 5 * MB);
        check(!stalled.progressing(80 * SECOND), "stall not progressing");
        check(stalled.etaSeconds() == heldEta,
                "eta held in stall: " + heldEta + " -> " + stalled.etaSeconds());
        check(stalled.speed() < MB, "speed falls in stall: " + stalled.speed());

        // Nothing to tell at the very start, and done means no time left.
        FirmwareSpeed fresh = new FirmwareSpeed();
        fresh.record(0, 0, total);
        check(fresh.etaSeconds() < 0, "eta unknown at start");
        fresh.record(SECOND, total, 0);
        check(fresh.etaSeconds() == 0, "eta zero when done");

        System.out.println("FirmwareSpeedTest passed");
    }
}
