// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

/**
 * How many ranges of a firmware member are fetched at once, at most. Apple's
 * servers give one connection only so much speed, so more ranges can mean a
 * faster download; a network where parallel range requests are throttled, or
 * a device that should not spend the battery on them, can choose fewer. The
 * chosen number is a ceiling, not a promise: the download itself backs off
 * below it when the server or the network pushes back (rate limiting, broken
 * connections) and climbs back when chunks land cleanly, so a high choice
 * does not have to mean a fragile download.
 */
final class FirmwareConnections {
    /** The preference key, in the app's panel preferences. */
    static final String KEY = "firmware-connections";
    static final int DEFAULT = 8;
    static final int[] CHOICES = {1, 2, 4, 6, 8, 12, 16};

    private FirmwareConnections() { }

    /** The chosen value if supported, else the default (also for an unset or corrupt one). */
    static int sanitize(int value) {
        for (int choice : CHOICES) if (choice == value) return value;
        return DEFAULT;
    }
}
