// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

/**
 * The nubia Flip 2 profile: three named bundles of settings that already exist, for a
 * device below what iOS here asks for (6 GB of RAM, a 2-core Mali-G615). Nothing here
 * invents a knob: every value written is one the boot already reads, and the bundle is
 * only ever as strong as those readings.
 *
 * What applying a mode actually writes, and where it is read:
 * - the guest's refresh ceiling, Gpu.RefreshMode in the "panel" preferences
 *   ("refresh_mode"), read at boot for ikernel's --refresh;
 * - the drawn resolution, PhoneDisplay.SCALE in the "phone-display" preferences,
 *   read at boot (Kernel) — 2, Auto (-1: 3, or 2 under Battery Saver), or 3;
 * - the GPU driver choice, Gpu.DriverMode ("gpu_driver_mode"), set to AUTO so the
 *   boot's own safe order decides -- but only where the user has not explicitly
 *   chosen a driver (Turnip, PanVK or the system driver): that choice stands
 *   through a profile, including an automatic step down after a bad boot. CPU
 *   rendering (Gpu.chooseCpu) is never touched either: where the user chose it
 *   because the GPU refused, a profile must not undo that;
 * - bridge switches in the "panel" preferences: the camera provider
 *   (CameraLink.ENABLED, read at boot), the guest microphone ("guestMicrophone",
 *   MicLink), the cellular status ("cellular-status", CellularLink) and the Dynamic
 *   Island mode (Kernel.DYNAMIC_ISLAND, read at boot). Stable turns them off.
 *   Balanced and Limit turn the camera and the Dynamic Island back on (the island
 *   with Live Activities, without its idle pill), but never the microphone or
 *   cellular status: those need a permission the user grants in Settings, and a
 *   preference written behind that grant would read as on while doing nothing.
 *
 * Bridges with no switch are not claimed: Bluetooth follows the guest's own switch
 * (BluetoothLink.supported), location is asked once (LocationLink), and the clipboard
 * moves on panel focus (GuestClipboard). A profile cannot turn those off, and the
 * home screen does not say it can.
 *
 * Changes apply at the next boot, as the settings they bundle do.
 */
final class FlipProfile {
    private static final String PREFS = "flip-profile";
    private static final String MODE = "mode";
    private static final String DECIDED = "decided";  // the first-run default was settled
    private static final String CONSECUTIVE = "consecutive-auto-downgrades";
    private static final String LAST_EXIT = "last-exit-seen";
    private static final String PANEL = "panel";

    enum Mode {
        STABLE(R.string.profile_stable, R.string.profile_stable_detail),
        BALANCED(R.string.profile_balanced, R.string.profile_balanced_detail),
        LIMIT(R.string.profile_limit, R.string.profile_limit_detail);

        final int label;
        final int detail;

        Mode(int label, int detail) {
            this.label = label;
            this.detail = detail;
        }

        /** One step safer, or null at the floor (Stable). */
        Mode steppedDown() {
            switch (this) {
                case LIMIT: return BALANCED;
                case BALANCED: return STABLE;
                default: return null;
            }
        }
    }

    /** What detection found, for the home screen to say plainly. */
    static final class Detection {
        final boolean flip2;      // the model, or the SoC with this much RAM
        final boolean byModel;    // Build.MODEL named a Flip 2
        final String model;       // Build.MODEL, as reported
        final String soc;         // Build.SOC_MODEL / HARDWARE, as reported
        final long totalMemory;   // Setup.totalMemory

        Detection(boolean flip2, boolean byModel, String model, String soc, long totalMemory) {
            this.flip2 = flip2;
            this.byModel = byModel;
            this.model = model;
            this.soc = soc;
            this.totalMemory = totalMemory;
        }
    }

    private FlipProfile() { }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * Is this a Flip 2? The model names it (A404ZT, NX732J); failing that, the
     * Dimensity 7300X's SoC (MT6878) with no more than this class of RAM is taken for
     * one, since the profile's point is the memory and GPU budget, not the badge.
     * Reads no socket and starts nothing; safe on any thread.
     */
    static Detection detect(Context c) {
        String model = Build.MODEL == null ? "" : Build.MODEL;
        String soc = "";
        if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL != null) soc = Build.SOC_MODEL;
        if (soc.isEmpty() && Build.HARDWARE != null) soc = Build.HARDWARE;
        boolean byModel = "A404ZT".equalsIgnoreCase(model) || "NX732J".equalsIgnoreCase(model);
        long total = Setup.totalMemory(c);
        boolean bySoc = "MT6878".equalsIgnoreCase(soc) && total <= 7L << 30;
        return new Detection(byModel || bySoc, byModel, model, soc, total);
    }

    /** The chosen mode, or null where none was ever chosen (a custom set of settings). */
    static Mode current(Context c) {
        String saved = prefs(c).getString(MODE, null);
        if (saved == null) return null;
        try {
            return Mode.valueOf(saved);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static int consecutiveDowngrades(Context c) {
        return prefs(c).getInt(CONSECUTIVE, 0);
    }

    /**
     * The first visit on a Flip 2 settles the default: Stable, applied at once —
     * unless the bundled settings were already changed by hand, in which case nothing
     * is overwritten and no mode is claimed. The mark is written either way, so this
     * runs once; a later choice in the toggle is the user's and stands.
     * Returns the mode in force afterwards, or null for a hand-set custom set.
     */
    static synchronized Mode ensureDefault(Context c) {
        SharedPreferences p = prefs(c);
        if (p.getBoolean(DECIDED, false)) return current(c);
        if (!detect(c).flip2) return current(c);  // not marked: another device may be this one later
        p.edit().putBoolean(DECIDED, true).apply();
        if (userChangedBundled(c)) return current(c);
        apply(c, Mode.STABLE);
        return Mode.STABLE;
    }

    /** Whether any setting a profile writes was already set by hand. */
    private static boolean userChangedBundled(Context c) {
        SharedPreferences panel = c.getSharedPreferences(PANEL, Context.MODE_PRIVATE);
        if (panel.contains("refresh_mode") || panel.contains(CameraLink.ENABLED)
                || panel.contains("guestMicrophone") || panel.contains("cellular-status")
                || panel.contains(Kernel.DYNAMIC_ISLAND) || panel.contains("gpu_driver_mode"))
            return true;
        return c.getSharedPreferences(PhoneDisplay.PREFS, Context.MODE_PRIVATE)
                .contains(PhoneDisplay.SCALE);
    }

    /**
     * Writes a mode's bundle (see the class comment for exactly what) and records it
     * as the chosen mode. A manual choice also clears the auto-downgrade count: the
     * user has taken the wheel again. Applies at the next boot.
     */
    static synchronized void apply(Context c, Mode mode) {
        apply(c, mode, true);
    }

    private static void apply(Context c, Mode mode, boolean manual) {
        SharedPreferences panel = c.getSharedPreferences(PANEL, Context.MODE_PRIVATE);
        SharedPreferences.Editor e = panel.edit();
        switch (mode) {
            case STABLE:
                Gpu.RefreshMode.HZ60.save(c);
                e.putBoolean(CameraLink.ENABLED, false);
                e.putBoolean("guestMicrophone", false);
                e.putBoolean("cellular-status", false);
                e.putString(Kernel.DYNAMIC_ISLAND, "off");
                break;
            case BALANCED:
                Gpu.RefreshMode.HZ60.save(c);
                e.putBoolean(CameraLink.ENABLED, true);
                e.putString(Kernel.DYNAMIC_ISLAND, "activities");
                break;
            case LIMIT:
                // No ceiling: the panel's own rate decides, 120 Hz on a Flip 2.
                Gpu.RefreshMode.AUTO.save(c);
                e.putBoolean(CameraLink.ENABLED, true);
                e.putString(Kernel.DYNAMIC_ISLAND, "activities");
                break;
        }
        e.apply();
        int quality = mode == Mode.STABLE ? 2 : mode == Mode.BALANCED ? PhoneDisplay.AUTO : 3;
        c.getSharedPreferences(PhoneDisplay.PREFS, Context.MODE_PRIVATE)
                .edit().putInt(PhoneDisplay.SCALE, quality).apply();
        // AUTO only where no driver was explicitly chosen: a Turnip/PanVK/system
        // choice is the user's and a profile (or an automatic step down) must not
        // silently return them to the boot's safe order.
        if (Gpu.DriverMode.current(c) == Gpu.DriverMode.AUTO) Gpu.DriverMode.AUTO.save(c);
        SharedPreferences.Editor own = prefs(c).edit()
                .putBoolean(DECIDED, true).putString(MODE, mode.name());
        if (manual) own.putInt(CONSECUTIVE, 0);
        own.apply();
    }

    /**
     * One step safer after an abnormal end (Limit to Balanced to Stable, the floor),
     * applied before the next start so the retry is not the same boot that just died.
     * Each automatic step is counted, so the home screen can say how many in a row
     * there have been; noteGuestReady clears the count once a boot reaches the Home
     * Screen. With no mode chosen there is nothing to step from and nothing is
     * overwritten — the count still records the end. Returns the new mode, or null
     * where no step was taken.
     */
    static synchronized Mode stepDown(Context c) {
        Mode mode = current(c);
        Mode next = mode == null ? null : mode.steppedDown();
        int count = consecutiveDowngrades(c) + 1;
        prefs(c).edit().putInt(CONSECUTIVE, count).apply();
        if (next == null) return null;
        apply(c, next, false);  // not manual: the incremented count stands
        return next;
    }

    /** A boot reached the guest Home Screen: the run of abnormal ends is over. */
    static void noteGuestReady(Context c) {
        SharedPreferences p = prefs(c);
        if (p.getInt(CONSECUTIVE, 0) != 0) p.edit().putInt(CONSECUTIVE, 0).apply();
    }

    /**
     * The last abnormal end (ExitReport's record) not yet answered with a step down,
     * or null. The record's id is remembered once answered, so one end steps down
     * once, however often home is opened. Reading the record here mirrors ExitReport,
     * which owns writing it; only its id and failure test are needed.
     */
    static synchronized String unansweredExit(Context c) {
        SharedPreferences exit = c.getSharedPreferences("guest-exit", Context.MODE_PRIVATE);
        String id = exit.getString("latest", null);
        if (id == null || !ExitReport.storedFailure(exit.getInt("code", 0))) return null;
        return id.equals(prefs(c).getString(LAST_EXIT, null)) ? null : id;
    }

    /** Marks an abnormal end answered, whether or not a step down was possible. */
    static synchronized void answerExit(Context c, String id) {
        if (id != null) prefs(c).edit().putString(LAST_EXIT, id).apply();
    }
}
