// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

/**
 * How fast the firmware is coming down, and how long the rest should take,
 * estimated so that neither swings with every burst and pause of the
 * connection. The shown speed is an exponential average (time constant
 * about eight seconds) of the rate over the last ten seconds. The time left
 * divides what remains by a blend of the last thirty seconds' rate and the
 * whole run's average, so a burst does not halve it and a stall does not
 * send it climbing: while nothing has arrived for a few seconds the estimate
 * is held as it was, and the phase (reconnecting, waiting) says why instead.
 * Samples are (nanoTime, bytes done); the caller records as it goes.
 */
final class FirmwareSpeed {
    private static final int SAMPLES = 240;               // two minutes at two a second
    private static final long WINDOW_NS = 10_000_000_000L;
    private static final long LONG_WINDOW_NS = 30_000_000_000L;
    private static final long KEEP_NS = 90_000_000_000L;
    private static final long STALL_NS = 4_000_000_000L;  // no bytes this long: hold the estimate
    private static final double TAU_SECONDS = 8.0;
    private static final long ETA_CAP_SECONDS = 7L * 24 * 3600;

    private final long[] at = new long[SAMPLES];
    private final long[] done = new long[SAMPLES];
    private int count;          // samples held, oldest first from head
    private int head;
    private long startAt = -1;  // the run's first sample
    private long startDone;
    private long lastAt = -1;
    private long lastDone;
    private long lastProgressAt = -1;  // when done last grew
    private double speed;              // bytes a second, smoothed
    private long eta = -1;             // seconds left, or -1 while not known

    void reset() {
        count = 0;
        head = 0;
        startAt = -1;
        lastAt = -1;
        lastProgressAt = -1;
        speed = 0;
        eta = -1;
    }

    /**
     * A sample at {@code now} (System.nanoTime()): the bytes done so far and
     * the bytes still to come, from which the speed and time left are kept.
     */
    void record(long now, long bytesDone, long remaining) {
        if (startAt < 0) {
            startAt = now;
            startDone = bytesDone;
            lastProgressAt = now;
        }
        boolean grew = bytesDone > lastDone;
        if (grew) lastProgressAt = now;
        // Drop samples too old to be in any window, keeping one just outside
        // the longest so its rate still spans the whole window.
        while (count > 1 && now - at[head] > KEEP_NS) {
            head = (head + 1) % SAMPLES;
            count--;
        }
        if (count == SAMPLES) {
            head = (head + 1) % SAMPLES;
            count--;
        }
        int tail = (head + count) % SAMPLES;
        at[tail] = now;
        done[tail] = bytesDone;
        count++;
        long previousAt = lastAt;
        lastAt = now;
        lastDone = bytesDone;
        if (previousAt >= 0 && now > previousAt) {
            double rate = windowRate(now, WINDOW_NS);
            if (rate >= 0) {
                double alpha = 1 - Math.exp(-(now - previousAt) / 1e9 / TAU_SECONDS);
                speed = speed == 0 ? rate : speed + alpha * (rate - speed);
                if (speed < 1) speed = 0;
            }
        }
        // Only a sample that brought bytes moves the estimate: a stall or a
        // wait holds it where it was instead of letting it climb.
        if (grew || remaining <= 0) updateEta(now, remaining);
    }

    /** The smoothed speed in bytes a second; 0 before it can be told. */
    double speed() {
        return speed;
    }

    /** Whether bytes have arrived within the last few seconds. */
    boolean progressing(long now) {
        return lastProgressAt >= 0 && now - lastProgressAt < STALL_NS;
    }

    /**
     * Seconds until {@code remaining} more bytes are here, or -1 while there
     * is too little to tell. Held unchanged while stalled: the wait is the
     * phase's to report, not a number climbing on its own.
     */
    long etaSeconds() {
        return eta;
    }

    private void updateEta(long now, long remaining) {
        if (remaining <= 0) {
            eta = 0;
            return;
        }
        if (!progressing(now)) return;  // held while stalled or waiting
        double recent = windowRate(now, LONG_WINDOW_NS);
        double overall = -1;
        if (startAt >= 0 && now - startAt >= 10_000_000_000L && lastDone > startDone)
            overall = (lastDone - startDone) * 1e9 / (now - startAt);
        double rate;
        if (recent > 0 && overall > 0) rate = 0.65 * recent + 0.35 * overall;
        else if (recent > 0) rate = recent;
        else if (overall > 0) rate = overall;
        else return;
        long next = Math.min(ETA_CAP_SECONDS, Math.round(remaining / rate));
        if (eta < 0) {
            eta = next;
            return;
        }
        // Ease toward the new estimate: down at most a twentieth (or two
        // seconds) a sample, up at most a fiftieth, so the shown time left
        // moves steadily instead of jumping with the connection's bursts.
        long down = Math.max(2, eta / 20);
        long up = Math.max(2, eta / 50);
        eta += Math.max(-down, Math.min(up, next - eta));
    }

    /** Bytes a second over the last {@code window} ns, or -1 with too short a span. */
    private double windowRate(long now, long window) {
        if (count == 0) return -1;
        long from = now - window;
        int i = head;
        // The oldest sample at or before the window's start, else the oldest held.
        for (int k = 0; k < count; k++) {
            int idx = (head + k) % SAMPLES;
            if (at[idx] <= from) i = idx;
            else break;
        }
        long span = now - at[i];
        if (span < 2_000_000_000L) return -1;
        long bytes = lastDone - done[i];
        if (bytes < 0) bytes = 0;  // a member thrown away and fetched again
        return bytes * 1e9 / span;
    }
}
