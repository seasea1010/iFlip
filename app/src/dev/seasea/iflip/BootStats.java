// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

/** One local boot. All timestamps are elapsedRealtime milliseconds. */
final class BootStats {
    final long start;
    long launched = -1, connected = -1, ready = -1, first = -1, last = -1;
    long sampled = -1, fps = -1;
    int displayHz;
    boolean failed, gpu, serviceGpu;
    Process child;

    // A long boot is a reason to offer help, never to decide the guest has hung.
    // First boot builds the LaunchServices database and Home Screen layout.
    enum Waiting { PREPARATION, PANEL, FRAME, HOME }
    private long offerAt = -1;
    private boolean restarting;

    synchronized void watchPhone(boolean firstBoot) {
        offerAt = start + (firstBoot ? 180_000 : 60_000);
    }

    synchronized void dismissHelp() {
        offerAt = -1;
    }

    synchronized Waiting waiting(long now) {
        if (offerAt < 0 || now < offerAt || ready >= 0 || ended()) return null;
        if (launched < 0) return Waiting.PREPARATION;
        if (connected < 0) return Waiting.PANEL;
        return first < 0 ? Waiting.FRAME : Waiting.HOME;
    }

    // A restart may still be in the worker while its replacement is preparing the next boot.
    synchronized Waiting help(long now) {
        return restarting ? null : waiting(now);
    }

    synchronized boolean beginRestart(long now) {
        Waiting stage = help(now);
        if (stage == null || stage == Waiting.PREPARATION) return false;
        restarting = true;
        return true;
    }

    synchronized void endRestart() { restarting = false; }

    static boolean decoderFlag(String option) {
        return "--avc-decoder".equals(option) || "--hevc-decoder".equals(option)
                || "--vp9-decoder".equals(option) || "--av1-decoder".equals(option);
    }

    // Option widths from kernel/main.cpp: the number of argv entries an option and its
    // values take. The input-device options (--keyboard, --mouse, --gamepad) take six values.
    static int optionWidth(String arg) {
        if ("--keyboard".equals(arg) || "--mouse".equals(arg) || "--gamepad".equals(arg)) return 7;
        if ("--direct-lookup".equals(arg) || "--carplay-bluetooth".equals(arg) || "--carplay".equals(arg)
                || "--no-carplay".equals(arg)) return 1;
        return "--no-qos-nice".equals(arg) || "--sileo".equals(arg)
                || "--tweaks".equals(arg) || decoderFlag(arg) || "--pacga-trap".equals(arg)
                || "--home-cores".equals(arg) || "--adaptive-phase".equals(arg)
                || "--no-frame-pace".equals(arg) ? 1 : 2;
    }

    enum CarPlayMode { OFF, BLUETOOTH, DISPLAY }

    /**
     * Takes the CarPlay options out of ikernel.args. Wireless CarPlay is on without any:
     * --no-carplay turns it off, and --carplay-bluetooth without --carplay leaves the
     * display out. It stays off beside a guest program. An option's value and that
     * program's arguments are opaque.
     */
    static CarPlayMode takeCarPlay(java.util.List<String> args) {
        boolean off = takeFlag(args, "--no-carplay");
        boolean bluetooth = takeFlag(args, "--carplay-bluetooth");
        boolean display = takeFlag(args, "--carplay");
        if (off || guestProgram(args)) return CarPlayMode.OFF;
        return bluetooth && !display ? CarPlayMode.BLUETOOTH : CarPlayMode.DISPLAY;
    }

    private static boolean guestProgram(java.util.List<String> args) {
        int i = 0;
        while (i < args.size()) {
            String option = args.get(i);
            if (!option.startsWith("-") || "--".equals(option)) return true;
            i += optionWidth(option);
        }
        return i != args.size();
    }

    private static boolean takeFlag(java.util.List<String> args, String flag) {
        boolean enabled = false;
        int i = 0;
        while (i < args.size()) {
            String option = args.get(i);
            if (!option.startsWith("-") || "--".equals(option)) return false;
            if (flag.equals(option)) {
                args.remove(i);
                enabled = true;
            } else i += optionWidth(option);
        }
        return enabled && i == args.size();
    }

    /** Keep developer arguments intact while excluding iPhone-only flags on other guests. */
    static java.util.List<String> withoutPhonePackageFlags(java.util.List<String> args) {
        java.util.List<String> result = new java.util.ArrayList<>();
        for (int i = 0; i < args.size(); ) {
            String option = args.get(i++);
            if (!option.startsWith("-")) {
                result.add(option);
                result.addAll(args.subList(i, args.size()));
                break;
            }
            if ("--sileo".equals(option) || "--tweaks".equals(option)) continue;
            result.add(option);
            int width = optionWidth(option);
            for (int n = 1; n < width && i < args.size(); ++n) result.add(args.get(i++));
        }
        return result;
    }

    private static int[] parsePanelSpec(String spec) {
        if (spec == null) return null;
        int n = spec.length();
        int i = 0;
        while (i < n && Character.isWhitespace(spec.charAt(i))) i++;
        long w = 0;
        int start = i;
        while (i < n && spec.charAt(i) >= '0' && spec.charAt(i) <= '9') {
            w = Math.min(1_000_001, w * 10 + (spec.charAt(i++) - '0'));
        }
        if (i == start || i >= n || spec.charAt(i) != 'x') return null;
        i++;
        long h = 0;
        start = i;
        while (i < n && spec.charAt(i) >= '0' && spec.charAt(i) <= '9') {
            h = Math.min(1_000_001, h * 10 + (spec.charAt(i++) - '0'));
        }
        if (i == start || w < 320 || w > 4096 || h < 320 || h > 4096) return null;
        long ppi = 0;
        if (i < n && spec.charAt(i) == '@') {
            i++;
            start = i;
            while (i < n && spec.charAt(i) >= '0' && spec.charAt(i) <= '9') {
                ppi = Math.min(1_000_001, ppi * 10 + (spec.charAt(i++) - '0'));
            }
            if (i == start) ppi = 0;
        }
        return new int[] {(int) w, (int) h, (int) ppi};
    }

    /**
     * Resolves the macOS panel spec ikernel actually boots with: the app's default
     * "WxH@PPI" followed by the last valid --panel in ikernel.args, matching
     * kernel/main.cpp (options stop at the guest executable; a valid width/height
     * overrides the dimensions, a valid PPI in 120..1000 overrides the PPI, and an
     * omitted or invalid PPI keeps the previous one). fwprep generates the macOS display
     * override from this spec before GuestFiles.install, so a developer --panel whose
     * aspect differs from the Android display gets the matching override.
     */
    static String resolvePanelSpec(String defaultSpec, java.util.List<String> extra) {
        int[] spec = parsePanelSpec(defaultSpec);
        if (spec == null) return defaultSpec;
        if (extra != null) {
            for (int i = 0; i < extra.size(); ) {
                String option = extra.get(i++);
                if (option == null || !option.startsWith("-")) break;
                int width = optionWidth(option);
                if (width == 1) continue;
                if (i + width - 1 > extra.size()) break;
                if (width > 2) {
                    i += width - 1;
                    continue;
                }
                String value = extra.get(i++);
                if (!"--panel".equals(option)) continue;
                int[] next = parsePanelSpec(value);
                if (next == null) continue;
                spec[0] = next[0];
                spec[1] = next[1];
                if (next[2] >= 120 && next[2] <= 1000) spec[2] = next[2];
            }
        }
        return spec[0] + "x" + spec[1] + "@" + spec[2];
    }

    /** Portrait state of the effective panel, or null until its geometry is known. */
    static Boolean macPanelPortrait(String panelSpec) {
        int[] dimensions = parsePanelSpec(panelSpec);
        return dimensions == null ? null : dimensions[1] > dimensions[0];
    }

    /** Whether macOS is running with a known panel spec different from the next boot's. */
    static boolean macDesktopRestartNeeded(String runningSpec, String effectiveSpec) {
        return runningSpec != null && !runningSpec.equals(effectiveSpec);
    }

    // ikernel takes options up to the guest executable (kernel/main.cpp), each taking the
    // width optionWidth gives.
    static boolean requestsGpu(java.util.List<String> command) {
        boolean gpu = false;
        for (int i = 1; i < command.size(); ) {
            String option = command.get(i++);
            if (!option.startsWith("-")) break;
            int width = optionWidth(option);
            if (width == 1) continue;
            if (i + width - 1 > command.size()) break;
            if (width == 2 && "--gpu".equals(option)) gpu = !command.get(i).isEmpty();
            i += width - 1;
        }
        return gpu;
    }

    /** Last --dynamic-island mode in extra ikernel arguments, or null when not overridden. */
    static String dynamicIslandOverride(java.util.List<String> extra) {
        String mode = null;
        for (int i = 0; i < extra.size(); ) {
            String option = extra.get(i++);
            if (!option.startsWith("-")) break;
            int width = optionWidth(option);
            if (width == 1) continue;
            if (i + width - 1 > extra.size()) break;
            if (width == 2 && "--dynamic-island".equals(option)) mode = extra.get(i);
            i += width - 1;
        }
        return mode;
    }

    /** Effective Dynamic Island mode from the Settings value and any ikernel.args override. */
    static String resolveDynamicIslandMode(String configured, java.util.List<String> extra) {
        String override = dynamicIslandOverride(extra);
        String mode = override != null ? override : configured;
        return "activities".equals(mode) || "always".equals(mode) ? mode : "off";
    }

    synchronized boolean ended() {
        return failed || (child != null && !child.isAlive());
    }
    private long frames, since;

    BootStats(long now, long baseline) {
        start = since = now;
        frames = baseline;
    }

    synchronized void sample(long now, long count, int hz) {
        if (now <= since) return;
        if (count > frames) {
            if (first < 0) first = now;
            last = now;
        }
        if (now - since >= 500 && count >= frames) {
            fps = Math.round((count - frames) * 1000.0 / (now - since));
            sampled = now;
            displayHz = hz;
        }
        frames = count;
        since = now;
    }

    synchronized void resume(long now, long count) {
        // Never pair frames from before a background interval with a new display.
        sampled = fps = -1;
        displayHz = 0;
        since = now;
        frames = count;
    }

    synchronized void connection(long now) {
        if (connected < 0) connected = now;
    }

    synchronized void home(long now) {
        if (ready < 0) ready = now;
    }

    private boolean homeLineTaken;

    /**
     * The one line for the log when Home is reached, once per boot: the summary below, or
     * null before Home and after it has been taken (an activity recreated over a running
     * guest asks again, and must not log the boot twice).
     */
    synchronized String takeHomeLine() {
        if (ready < 0 || homeLineTaken) return null;
        homeLineTaken = true;
        return summaryLine();
    }

    /**
     * This boot in one line, for the log at Home and for the shared logs' device.txt:
     * seconds from the boot's start to launch, panel, first frame and Home, the last
     * sampled frame rate, and how it draws. A stage not reached is "-".
     */
    synchronized String summaryLine() {
        return "boot stats: launched " + seconds(launched) + ", panel " + seconds(connected)
                + ", first frame " + seconds(first) + ", home " + seconds(ready)
                + ", fps " + (fps < 0 ? "-" : Long.toString(fps))
                + (displayHz > 0 ? " at " + displayHz + " Hz" : "")
                + ", " + (launched < 0 ? "-" : serviceGpu ? "service GPU" : gpu ? "GPU" : "CPU")
                + (failed ? ", failed" : "");
    }

    private String seconds(long stamp) {
        return stamp < 0 ? "-"
                : String.format(java.util.Locale.ROOT, "%.1f s", Math.max(0, stamp - start) / 1000.0);
    }

    /** Whether ikernel.args already carries a value-less flag as an option (not as a value). */
    static boolean hasFlag(java.util.List<String> args, String flag) {
        for (int i = 0; i < args.size(); ) {
            String option = args.get(i);
            if (!option.startsWith("-") || "--".equals(option)) return false;
            if (flag.equals(option)) return true;
            i += optionWidth(option);
        }
        return false;
    }

    /** CPUs named by a sysfs list ("0-3,5" or cpufreq's "0 1 2 3"), or 0 if unreadable. */
    static int countCpus(String list) {
        int count = 0;
        for (String part : list.trim().split("[,\\s]+")) {
            if (part.isEmpty()) continue;
            int dash = part.indexOf('-');
            try {
                if (dash < 0) {
                    Integer.parseInt(part);
                    ++count;
                } else {
                    int from = Integer.parseInt(part.substring(0, dash));
                    int to = Integer.parseInt(part.substring(dash + 1));
                    if (to < from) return 0;
                    count += to - from + 1;
                }
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return count;
    }

    /**
     * The performance and efficiency core counts of the CPU's cpufreq policies, each row
     * {top kHz, CPUs}, or null where they do not describe a heterogeneous CPU: fewer than
     * two readable policies, one speed within a tenth of the other (a symmetric CPU), or
     * no core on either side. Efficiency is within a twentieth of the slowest cluster, as
     * gpu/host/gpu_perf.hpp reads it.
     */
    static int[] homeCoresCounts(long[][] policies) {
        long min = 0, max = 0;
        int total = 0, valid = 0;
        for (long[] policy : policies) {
            if (policy == null || policy.length < 2 || policy[0] <= 0 || policy[1] <= 0) continue;
            ++valid;
            total += (int) policy[1];
            if (min == 0 || policy[0] < min) min = policy[0];
            if (policy[0] > max) max = policy[0];
        }
        if (valid < 2 || max <= min + min / 10) return null;
        int p = 0;
        for (long[] policy : policies) {
            if (policy == null || policy.length < 2 || policy[0] <= 0 || policy[1] <= 0) continue;
            if (policy[0] > min + min / 20) p += (int) policy[1];
        }
        int e = total - p;
        return p == 0 || e == 0 ? null : new int[] {p, e};
    }

    /**
     * Whether --home-cores is worth passing by default: SpringBoard's main thread is pinned
     * to the performance cores for the first 80 ms after a touch (kernel/home_cores.h), which
     * matters where there are few of them to contend for — a Flip 2 class 4P+4E and below —
     * and is left off where performance cores are plentiful. The kernel side still refuses
     * a pin that would leave fewer than two cores or change nothing.
     */
    static boolean homeCoresWanted(long[][] policies) {
        int[] counts = homeCoresCounts(policies);
        return counts != null && counts[0] >= 2 && counts[0] <= 4 && counts[1] >= 2;
    }
}
