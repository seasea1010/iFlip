// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;

/**
 * The guest memory soft limit: how much memory the guest is told it has, so it trims
 * earlier instead of growing until Android stops the whole app. It is a soft limit,
 * not a hard cap: nothing here (or in ikernel) promises the guest can never use more.
 *
 * <p>One preference, read by the home screen, by Settings and at boot. The stored
 * value is a byte count; {@link #AUTO} (0) is an explicit "no limit". An unset
 * preference is not auto everywhere: on a Flip 2, and on any host with at most
 * {@link #DEFAULT_MAX_HOST_BYTES} of RAM, the default is {@link #DEFAULT_BYTES}
 * (3 GB), because those are the hosts where the guest and Android together are tight
 * enough that Android killing the app is the failure to avoid. On a larger host the
 * default is auto, so a roomy device is not restricted for no reason. Choosing Auto
 * explicitly stores 0 and stands on every host.
 *
 * <p>Units are binary throughout (1 GB = 1024 MB = 2^30 bytes), matching the byte
 * count handed to ikernel, so 3072 MB and 3 GB are the same limit.
 *
 * <p>Honest limits of the current shape: the one preference is shared by every
 * device this app can boot (there is no per-device key, so a limit chosen for the
 * phone also applies to a Mac guest), and simultaneous guests are not given shares
 * of it: each guest is shed against the whole limit on its own, so two guests
 * together can use twice the limit before either trims.
 *
 * <p>The slider range, its step, the default and the scope of that default are the
 * constants below and nowhere else: changing the tuning is changing these values.
 * Direct entry may go outside the slider range; ikernel raises anything under
 * {@link #KERNEL_MIN_BYTES} to that floor and lowers anything over the host's memory
 * to the host, and the control says so instead of silently rewriting the entry.
 */
final class GuestMemoryLimit {
    /** Explicit "no limit": stored as 0, and no environment variable is passed. */
    static final long AUTO = 0;
    static final long GIB = 1L << 30;
    static final long MIB = 1L << 20;

    // ---- the tuning, in one place ----
    /** The default where it applies (see the class comment): 3 GB. */
    static final long DEFAULT_BYTES = 3 * GIB;
    /** The default applies at or below this much host RAM (and always on a Flip 2). */
    static final long DEFAULT_MAX_HOST_BYTES = 8 * GIB;
    /** The slider's range and step: 1.5 GB to 6 GB, in 0.5 GB steps. */
    static final long SLIDER_MIN_BYTES = 3 * GIB / 2;
    static final long SLIDER_MAX_BYTES = 6 * GIB;
    static final long SLIDER_STEP_BYTES = GIB / 2;
    /** Direct entry accepts up to this; beyond it is taken for a typo, not a limit. */
    static final long MAX_INPUT_BYTES = 64 * GIB;
    /** ikernel's floor: an entry below this is raised to it at boot. */
    static final long KERNEL_MIN_BYTES = GIB;
    /** Below this the guest may not boot, or may be unstable: warned about, not blocked. */
    static final long LOW_WARNING_BYTES = 2 * GIB;
    /** Within this of the host's memory, the control warns Android may still kill us. */
    static final long NEAR_HOST_MARGIN_BYTES = GIB;

    /** The environment variable ikernel reads the limit from, in bytes. */
    static final String ENV_NAME = "IDROID_GUEST_MEMORY_LIMIT";

    private static final String PREFS = "guest-memory";
    private static final String KEY = "limit-bytes";
    /** The non-auto figure Auto was last turned on from, so turning it off again
     *  restores that figure even after the screen (or the process) is recreated. */
    private static final String KEY_BEFORE_AUTO = "limit-bytes-before-auto";

    /** The units direct entry can be typed in. Both binary; see the class comment. */
    enum Unit {
        GB(GIB), MB(MIB);

        final long bytes;

        Unit(long bytes) {
            this.bytes = bytes;
        }
    }

    private GuestMemoryLimit() { }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Whether the user has chosen, auto included, rather than taking the default. */
    static boolean isExplicit(Context c) {
        return prefs(c).contains(KEY);
    }

    /**
     * What an unset preference means on this host: {@link #DEFAULT_BYTES} on a Flip 2
     * or a host with at most {@link #DEFAULT_MAX_HOST_BYTES} of RAM, else auto. A host
     * whose memory cannot be read and is not a Flip 2 gets auto: restricting a device
     * we know nothing about is the worse surprise.
     */
    static long defaultBytes(Context c) {
        if (FlipProfile.detect(c).flip2) return DEFAULT_BYTES;
        long total = Setup.totalMemory(c);
        return total > 0 && total <= DEFAULT_MAX_HOST_BYTES ? DEFAULT_BYTES : AUTO;
    }

    /**
     * The limit in force: the stored choice, or {@link #defaultBytes} where none was
     * made. A corrupt negative value reads as unset; an over-large stored value is
     * read at the entry ceiling (ikernel lowers it to the host either way).
     */
    static long get(Context c) {
        SharedPreferences p = prefs(c);
        if (!p.contains(KEY)) return defaultBytes(c);
        long stored;
        try {
            stored = p.getLong(KEY, AUTO);
        } catch (ClassCastException e) {
            // A value of the wrong type under our key (a hand-edited or restored
            // preference file): corrupt, so read as unset rather than crash every
            // screen that shows the limit, the home screen included.
            return defaultBytes(c);
        }
        return stored < 0 ? defaultBytes(c) : Math.min(stored, MAX_INPUT_BYTES);
    }

    /**
     * The figure turning Auto off restores: the last non-auto choice, kept across
     * recreations, or the default where none was ever recorded. A corrupt value
     * reads as the default, as in {@link #get}.
     */
    static long beforeAuto(Context c) {
        long stored;
        try {
            stored = prefs(c).getLong(KEY_BEFORE_AUTO, DEFAULT_BYTES);
        } catch (ClassCastException e) {
            return DEFAULT_BYTES;
        }
        return stored <= AUTO ? DEFAULT_BYTES : Math.min(stored, MAX_INPUT_BYTES);
    }

    /**
     * Records a choice: {@link #AUTO} for no limit, else a byte count, together
     * with the figure turning Auto off would restore ({@code restoreBytes}: the
     * choice itself where it is not auto, else the figure Auto was turned on
     * from). Committed, not applied: this is the setting a user reaches for when
     * the guest is about to get the app killed, and an apply still in flight when
     * Android does kill it would lose the very change meant to prevent the next
     * kill. Returns whether the commit landed, so the control can put its
     * display back to the stored figure where it did not.
     */
    static boolean set(Context c, long bytes, long restoreBytes) {
        SharedPreferences.Editor editor = prefs(c).edit()
                .putLong(KEY, Math.max(AUTO, bytes));
        if (restoreBytes > AUTO) editor.putLong(KEY_BEFORE_AUTO, restoreBytes);
        return editor.commit();
    }

    /**
     * The value for {@link #ENV_NAME} at boot, or null where no limit is in force
     * (auto, chosen or defaulted): the caller then passes no variable at all.
     */
    static String envValue(Context c) {
        long bytes = get(c);
        return bytes == AUTO ? null : Long.toString(bytes);
    }

    /**
     * The slider's position for a byte count: clamped to its range and snapped to a
     * step, as the slider only stands on steps. A direct entry between steps keeps
     * its exact value; the slider merely shows the nearest step until it is moved.
     */
    static float sliderValue(long bytes) {
        long clamped = Math.max(SLIDER_MIN_BYTES, Math.min(SLIDER_MAX_BYTES, bytes));
        long steps = Math.round((clamped - SLIDER_MIN_BYTES) / (double) SLIDER_STEP_BYTES);
        return (SLIDER_MIN_BYTES + steps * SLIDER_STEP_BYTES) / (float) GIB;
    }

    /** The byte count a slider position stands for (positions are exact halves). */
    static long sliderBytes(float value) {
        return Math.round(value * (double) GIB);
    }

    /**
     * A typed entry as bytes, or -1 where it is not a usable limit: not a plain
     * decimal number (a comma decimal separator is accepted in GB), not above
     * zero, or over {@link #MAX_INPUT_BYTES}. In MB a comma is a thousands
     * separator instead ("3,072" is 3072 MB, the figure people copy from a spec
     * sheet), and only in proper groups: "3,5" MB is refused rather than guessed
     * at as 35 or 3.5. Outside the slider range is fine here; the warnings below
     * are what speak about that.
     */
    static long parseInput(String text, Unit unit) {
        if (text == null) return -1;
        String trimmed = text.trim();
        if (unit == Unit.MB && trimmed.indexOf(',') >= 0) {
            if (!trimmed.matches("[0-9]{1,3}(,[0-9]{3})+")) return -1;
            trimmed = trimmed.replace(",", "");
        }
        String s = trimmed.replace(',', '.');
        if (!s.matches("[0-9]*(\\.[0-9]*)?") || !s.matches(".*[0-9].*")) return -1;
        double value;
        try {
            value = Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return -1;
        }
        if (!(value > 0) || Double.isInfinite(value)) return -1;
        long bytes = Math.round(value * unit.bytes);
        return bytes > 0 && bytes <= MAX_INPUT_BYTES ? bytes : -1;
    }

    /**
     * A byte count as typed text in a unit, without trailing zeros ("3", "2.5",
     * "3072"). Ten decimals, so even a byte count far below the unit (a tiny
     * direct entry) survives the round trip through the field instead of
     * rounding to "0" and reading back as invalid.
     */
    static String formatInput(long bytes, Unit unit) {
        return trim(String.format(Locale.ROOT, "%.10f", bytes / (double) unit.bytes));
    }

    /** How a limit reads: "Auto (no limit)", "3 GB", "2.5 GB", "2800 MB". */
    static String label(Context c, long bytes) {
        if (bytes == AUTO) return c.getString(R.string.guest_memory_auto);
        // GB where it is exact to two decimals (what the slider and a GB entry make),
        // MB otherwise (what an MB entry makes), so the label is the number entered.
        if ((bytes * 100) % GIB == 0) {
            return c.getString(R.string.guest_memory_gb,
                    trim(String.format(Locale.ROOT, "%.2f", bytes / (double) GIB)));
        }
        // Under half of the MB label's last decimal it would read "0 MB": say the
        // byte count itself, so a tiny entry is shown as what it is.
        if (bytes < MIB / 200) {
            return c.getString(R.string.guest_memory_bytes, Long.toString(bytes));
        }
        return c.getString(R.string.guest_memory_mb,
                trim(String.format(Locale.ROOT, "%.2f", bytes / (double) MIB)));
    }

    /** The host's memory as a round GB figure, for a warning to compare against. */
    private static String hostLabel(Context c, long total) {
        return c.getString(R.string.guest_memory_gb,
                String.format(Locale.getDefault(), "%.1f", total / (double) GIB));
    }

    private static String trim(String number) {
        if (number.indexOf('.') < 0) return number;
        int end = number.length();
        while (end > 0 && number.charAt(end - 1) == '0') end--;
        if (end > 0 && number.charAt(end - 1) == '.') end--;
        return number.substring(0, end);
    }

    /**
     * What is worth warning about a chosen limit on this host, or null. The entry
     * itself is never rewritten: ikernel clamps it at boot, and this says by how much
     * the effective limit will differ, or that Android may still stop the app.
     */
    static String warning(Context c, long bytes) {
        if (bytes == AUTO) return null;
        long total = Setup.totalMemory(c);
        if (bytes < KERNEL_MIN_BYTES) {
            return c.getString(R.string.guest_memory_warning_below_min,
                    label(c, KERNEL_MIN_BYTES), label(c, LOW_WARNING_BYTES));
        }
        if (bytes < LOW_WARNING_BYTES) {
            return c.getString(R.string.guest_memory_warning_low,
                    label(c, LOW_WARNING_BYTES));
        }
        if (total > 0 && bytes > total) {
            return c.getString(R.string.guest_memory_warning_above_host,
                    hostLabel(c, total));
        }
        if (total > 0 && bytes >= total - NEAR_HOST_MARGIN_BYTES) {
            return c.getString(R.string.guest_memory_warning_near_host,
                    hostLabel(c, total));
        }
        if (bytes < SLIDER_MIN_BYTES || bytes > SLIDER_MAX_BYTES) {
            return c.getString(R.string.guest_memory_warning_outside_slider,
                    label(c, SLIDER_MIN_BYTES), label(c, SLIDER_MAX_BYTES));
        }
        return null;
    }
}
