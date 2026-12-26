// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * The front door. Opening the app lands here and starts nothing: the guest's state,
 * the Flip 2 profile, a device check, and the way in — start, return, stop, safe
 * mode, settings, logs. Starting is the button's explicit act, carried to the panel
 * as MainActivity.EXTRA_BOOT; a guest already running is returned to, not restarted.
 *
 * Material You throughout (Material Components, the Theme.Iflip Material 3 theme and
 * its dynamic colour where the system offers it), built in code like the rest of the
 * app. While this screen waits it does no periodic work: state is read once on
 * resume, on a background thread, and only a running or downloading guest is
 * re-read every few seconds, and only while the screen is in front.
 */
public final class HomeActivity extends AppCompatActivity {
    private enum Status { CHECKING, NOT_SETUP, DOWNLOADING, READY, RUNNING, CRASHED }

    private static final long POLL_MS = 3000;

    // The GPU probe starts the GPU host: once per process is enough for a status
    // card, and never while the guest is running or the firmware is downloading.
    private static Gpu.Probe cachedProbe;
    private static Device cachedProbeFor;

    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean resumed;
    private boolean refreshing;
    private boolean busy;  // a stop, a safe boot or a log collection is out
    private Status status = Status.CHECKING;
    private int appliedThemeMode = ThemePrefs.SYSTEM;
    private boolean appliedMonet;

    private TextView subtitle;
    private MaterialCardView crashCard;
    private TextView statusTitle;
    private TextView statusDetail;
    private MaterialButton primaryButton;
    private MaterialButton stopButton;
    private TextView profileDetected;
    private MaterialButtonToggleGroup profileToggle;
    private final int[] profileButtonIds = new int[FlipProfile.Mode.values().length];
    private boolean settingToggle;
    private TextView profileDetail;
    private TextView profileNote;
    private GuestMemoryLimitControl memoryLimit;
    private LinearLayout checks;
    private MaterialButton safeButton;
    private MaterialButton logsButton;

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            refreshLight();
        }
    };

    @Override
    protected void attachBaseContext(Context base) {
        appliedThemeMode = ThemePrefs.mode(base);
        appliedMonet = ThemePrefs.monet(base);
        super.attachBaseContext(AppLanguage.wrap(ThemePrefs.wrap(base)));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(build());
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!isFinishing() && (AppLanguage.needsRefresh(this)
                || appliedThemeMode != ThemePrefs.mode(this)
                || appliedMonet != ThemePrefs.monet(this))) {
            recreate();
            return;
        }
        resumed = true;
        refresh(false);
    }

    @Override
    protected void onPause() {
        resumed = false;
        main.removeCallbacks(poll);
        super.onPause();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // Shed what is only display cache: the check rows are rebuilt on the next
        // resume. The guest, the profile and the probe result are not caches.
        if (level >= TRIM_MEMORY_UI_HIDDEN && checks != null) checks.removeAllViews();
    }

    // ---- the screen ----

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private LinearLayout column(int padding) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(padding), dp(padding), dp(padding), dp(padding));
        return layout;
    }

    private LinearLayout.LayoutParams rowParams(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(top);
        return p;
    }

    private TextView text(int appearance, CharSequence value) {
        TextView view = new TextView(this);
        view.setTextAppearance(appearance);
        view.setText(value);
        return view;
    }

    private MaterialCardView card(LinearLayout parent, int top) {
        MaterialCardView card = new MaterialCardView(this);
        card.setRadius(dp(20));
        card.setCardElevation(dp(1));
        parent.addView(card, rowParams(top));
        return card;
    }

    private MaterialButton button(CharSequence label, boolean outlined) {
        MaterialButton button = outlined
                ? new MaterialButton(this, null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle)
                : new MaterialButton(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setMinHeight(dp(52));
        return button;
    }

    private View build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout root = column(20);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // Keep the content clear of the system bars, whatever the theme draws under.
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            root.setPadding(dp(20), dp(20) + top, dp(20), dp(24) + bottom);
            return insets;
        });

        root.addView(text(com.google.android.material.R.style.TextAppearance_Material3_HeadlineLarge,
                getString(R.string.home_title)));
        subtitle = text(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge, "");
        root.addView(subtitle, rowParams(4));

        // The last crash, above everything, where there is one.
        crashCard = card(root, 20);
        LinearLayout crashBody = column(16);
        crashCard.addView(crashBody);
        crashBody.addView(text(
                com.google.android.material.R.style.TextAppearance_Material3_TitleMedium,
                getString(R.string.home_crash_card_title)));
        TextView crashDetail = text(
                com.google.android.material.R.style.TextAppearance_Material3_BodyMedium,
                getString(R.string.home_crash_card_detail));
        crashBody.addView(crashDetail, rowParams(4));
        crashCard.setClickable(true);
        crashCard.setFocusable(true);
        crashCard.setOnClickListener(v ->
                startActivity(new Intent(this, CrashReportActivity.class)));
        crashCard.setVisibility(View.GONE);

        // The guest's state and the way in.
        MaterialCardView statusCard = card(root, 16);
        LinearLayout statusBody = column(20);
        statusCard.addView(statusBody);
        statusTitle = text(com.google.android.material.R.style.TextAppearance_Material3_HeadlineSmall,
                getString(R.string.home_status_checking));
        statusBody.addView(statusTitle);
        statusDetail = text(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium, "");
        statusBody.addView(statusDetail, rowParams(6));
        primaryButton = button("", false);
        primaryButton.setEnabled(false);
        primaryButton.setOnClickListener(v -> primary());
        statusBody.addView(primaryButton, rowParams(16));
        stopButton = button(getString(R.string.home_stop), true);
        stopButton.setVisibility(View.GONE);
        stopButton.setOnClickListener(v -> confirmStop());
        statusBody.addView(stopButton, rowParams(8));

        // The Flip 2 profile.
        MaterialCardView profileCard = card(root, 16);
        LinearLayout profileBody = column(20);
        profileCard.addView(profileBody);
        profileBody.addView(text(
                com.google.android.material.R.style.TextAppearance_Material3_TitleLarge,
                getString(R.string.profile_title)));
        profileDetected = text(
                com.google.android.material.R.style.TextAppearance_Material3_BodyMedium, "");
        profileBody.addView(profileDetected, rowParams(6));
        profileToggle = new MaterialButtonToggleGroup(this);
        profileToggle.setSingleSelection(true);
        profileToggle.setSelectionRequired(true);  // tapping the chosen profile keeps it
        FlipProfile.Mode[] modes = FlipProfile.Mode.values();
        for (int i = 0; i < modes.length; i++) {
            MaterialButton choice = button(getString(modes[i].label), true);
            choice.setId(View.generateViewId());
            profileButtonIds[i] = choice.getId();
            profileToggle.addView(choice, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        profileToggle.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked || settingToggle) return;
            for (int i = 0; i < profileButtonIds.length; i++) {
                if (profileButtonIds[i] == checkedId) chooseProfile(modes[i]);
            }
        });
        profileBody.addView(profileToggle, rowParams(12));
        profileDetail = text(
                com.google.android.material.R.style.TextAppearance_Material3_BodyMedium, "");
        profileBody.addView(profileDetail, rowParams(10));
        profileNote = text(
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall,
                getString(R.string.profile_note));
        profileBody.addView(profileNote, rowParams(8));

        // The guest memory soft limit, beside the profile it complements: the same
        // control Settings shows, over the same preference.
        MaterialCardView memoryCard = card(root, 16);
        LinearLayout memoryBody = column(20);
        memoryCard.addView(memoryBody);
        memoryBody.addView(text(
                com.google.android.material.R.style.TextAppearance_Material3_TitleLarge,
                getString(R.string.guest_memory_title)));
        memoryLimit = new GuestMemoryLimitControl(this, 0);
        memoryBody.addView(memoryLimit.view(), rowParams(10));

        // The device check.
        MaterialCardView checksCard = card(root, 16);
        LinearLayout checksBody = column(20);
        checksCard.addView(checksBody);
        checksBody.addView(text(
                com.google.android.material.R.style.TextAppearance_Material3_TitleLarge,
                getString(R.string.home_checks_title)));
        checks = new LinearLayout(this);
        checks.setOrientation(LinearLayout.VERTICAL);
        checksBody.addView(checks, rowParams(8));
        MaterialButton recheck = button(getString(R.string.retry), true);
        recheck.setOnClickListener(v -> refresh(true));
        checksBody.addView(recheck, rowParams(12));

        // Safe mode, settings, logs.
        MaterialCardView actionsCard = card(root, 16);
        LinearLayout actionsBody = column(20);
        actionsCard.addView(actionsBody);
        actionsBody.addView(text(
                com.google.android.material.R.style.TextAppearance_Material3_TitleLarge,
                getString(R.string.home_more)));
        safeButton = button(getString(R.string.safe_start), true);
        safeButton.setOnClickListener(v -> confirmSafeStart());
        actionsBody.addView(safeButton, rowParams(12));
        actionsBody.addView(text(
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall,
                getString(R.string.safe_detail)), rowParams(6));
        MaterialButton settings = button(getString(R.string.settings_title), true);
        settings.setOnClickListener(v ->
                startActivity(new Intent(this, SettingsActivity.class)));
        actionsBody.addView(settings, rowParams(16));
        actionsBody.addView(text(
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall,
                getString(R.string.home_settings_detail)), rowParams(6));
        logsButton = button(getString(R.string.settings_logs), true);
        logsButton.setOnClickListener(v -> shareLogs());
        actionsBody.addView(logsButton, rowParams(16));
        actionsBody.addView(text(
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall,
                getString(R.string.settings_logs_detail)), rowParams(6));

        TextView basedOn = text(
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall,
                getString(R.string.home_based_on));
        root.addView(basedOn, rowParams(20));
        return scroll;
    }

    // ---- state ----

    /** Everything one refresh read, off the main thread, for the screen to show. */
    private static final class Snapshot {
        Device device;
        Status status;
        FlipProfile.Detection detection;
        FlipProfile.Mode mode;
        FlipProfile.Mode steppedDownTo;
        boolean exitAnswered;
        int downgrades;
        boolean hasExit;
        boolean hasJavaCrash;  // this app's own last uncaught exception (JavaCrash)
        Setup.CpuCheck cpu;
        boolean kernelOk;
        String kernelRelease;
        long totalMemory;
        long memoryLimit;
        long freeStorage;
        boolean firmware;
        boolean storageOk;
        boolean storageLocal;
        Setup.Phantom phantom;
        boolean batteryUnrestricted;
        Gpu.Probe probe;  // null: not probed this time
        boolean cpuAllowed;
    }

    private void refresh(boolean forceProbe) {
        if (refreshing) return;
        refreshing = true;
        final boolean downloading = DownloadService.running();
        final Context app = getApplicationContext();
        new Thread(() -> {
            Snapshot s = new Snapshot();
            s.device = Device.current(app);
            FlipProfile.ensureDefault(app);
            s.detection = FlipProfile.detect(app);
            boolean running = Kernel.isRunning(app);
            s.firmware = Kernel.hasFirmware(app);
            boolean setupNeeded = Setup.needed(app);
            // An abnormal end not yet answered steps the profile down once, before
            // the next start, while there is no guest running to disturb.
            String exit = FlipProfile.unansweredExit(app);
            if (exit != null && !running) {
                s.steppedDownTo = FlipProfile.stepDown(app);
                FlipProfile.answerExit(app, exit);
                s.exitAnswered = true;
            }
            s.mode = FlipProfile.current(app);
            s.downgrades = FlipProfile.consecutiveDowngrades(app);
            s.hasExit = hasExitRecord(app);
            s.hasJavaCrash = JavaCrash.exists(app);
            s.status = running ? Status.RUNNING
                    : downloading ? Status.DOWNLOADING
                    : setupNeeded || !s.firmware ? Status.NOT_SETUP
                    : s.hasExit ? Status.CRASHED
                    : Status.READY;
            s.cpu = Setup.checkCpu();
            s.kernelOk = Setup.kernelOk(s.cpu.pauth);
            s.kernelRelease = Setup.kernelRelease();
            s.totalMemory = Setup.totalMemory(app);
            s.memoryLimit = GuestMemoryLimit.get(app);
            s.freeStorage = Setup.freeStorage(app);
            s.storageOk = Setup.storageOk(app);
            s.storageLocal = Setup.storageOkLocal(app);
            s.phantom = Setup.phantom(app);
            s.batteryUnrestricted = Setup.batteryUnrestricted(app);
            s.cpuAllowed = Gpu.cpuAllowed(app, Kernel.home(app));
            if (cachedProbe != null && cachedProbeFor == s.device && !forceProbe) {
                s.probe = cachedProbe;
            } else if (!running && !downloading) {
                s.probe = Gpu.probe(app);
                cachedProbe = s.probe;
                cachedProbeFor = s.device;
            }
            main.post(() -> {
                refreshing = false;
                if (isFinishing() || isDestroyed()) return;
                apply(s);
            });
        }, "home-refresh").start();
    }

    /** While a guest runs or downloads: only whether that is still so, every few seconds. */
    private void refreshLight() {
        if (refreshing) {
            schedulePoll();
            return;
        }
        final boolean downloading = DownloadService.running();
        final Context app = getApplicationContext();
        new Thread(() -> {
            boolean running = Kernel.isRunning(app);
            main.post(() -> {
                if (!resumed || isFinishing() || isDestroyed()) return;
                Status now = running ? Status.RUNNING
                        : downloading ? Status.DOWNLOADING : Status.READY;
                if (now != status) refresh(false);
                else schedulePoll();
            });
        }, "home-poll").start();
    }

    private void schedulePoll() {
        main.removeCallbacks(poll);
        if (resumed && (status == Status.RUNNING || status == Status.DOWNLOADING))
            main.postDelayed(poll, POLL_MS);
    }

    private static boolean hasExitRecord(Context c) {
        android.content.SharedPreferences exit =
                c.getSharedPreferences("guest-exit", Context.MODE_PRIVATE);
        return exit.getString("latest", null) != null
                && ExitReport.storedFailure(exit.getInt("code", 0));
    }

    private void apply(Snapshot s) {
        status = s.status;
        String system = s.device.system;
        subtitle.setText(getString(R.string.home_subtitle, system));
        crashCard.setVisibility(s.hasExit || s.hasJavaCrash ? View.VISIBLE : View.GONE);
        switch (s.status) {
            case RUNNING:
                statusTitle.setText(R.string.home_status_running);
                statusDetail.setText(getString(R.string.home_status_running_detail, system));
                primaryButton.setText(getString(R.string.home_return, system));
                break;
            case DOWNLOADING:
                statusTitle.setText(R.string.home_status_downloading);
                statusDetail.setText(R.string.home_status_downloading_detail);
                primaryButton.setText(R.string.home_open_setup);
                break;
            case NOT_SETUP:
                statusTitle.setText(R.string.home_status_not_setup);
                statusDetail.setText(R.string.home_status_not_setup_detail);
                primaryButton.setText(R.string.home_open_setup);
                break;
            case CRASHED:
                statusTitle.setText(R.string.home_status_crashed);
                statusDetail.setText(getString(R.string.home_status_crashed_detail, system));
                primaryButton.setText(getString(R.string.home_boot, system));
                break;
            default:
                statusTitle.setText(R.string.home_status_ready);
                statusDetail.setText(getString(R.string.home_status_ready_detail, system));
                primaryButton.setText(getString(R.string.home_boot, system));
                break;
        }
        primaryButton.setEnabled(!busy);
        stopButton.setVisibility(s.status == Status.RUNNING ? View.VISIBLE : View.GONE);
        stopButton.setEnabled(!busy);
        safeButton.setEnabled(!busy && s.status != Status.RUNNING
                && s.status != Status.DOWNLOADING);

        if (s.detection.flip2) {
            profileDetected.setText(getString(R.string.profile_detected,
                    s.detection.model, s.detection.soc, Setup.bytes(s.detection.totalMemory)));
        } else {
            profileDetected.setText(getString(R.string.profile_not_detected, s.detection.model));
        }
        settingToggle = true;
        if (s.mode == null) profileToggle.clearChecked();
        else profileToggle.check(profileButtonIds[s.mode.ordinal()]);
        settingToggle = false;
        StringBuilder detail = new StringBuilder();
        if (s.exitAnswered) {
            detail.append(s.steppedDownTo != null
                    ? getString(R.string.profile_downgraded, getString(s.steppedDownTo.label))
                    : getString(R.string.profile_at_floor)).append("\n\n");
        }
        detail.append(s.mode == null ? getString(R.string.profile_custom)
                : getString(s.mode.detail));
        if (s.downgrades > 0) {
            detail.append("\n").append(getString(R.string.profile_downgrade_count, s.downgrades));
        }
        profileDetail.setText(detail);

        // Re-read the limit (Settings may have changed it) and whether a change
        // now would only apply at the next start.
        memoryLimit.refresh(s.status == Status.RUNNING);

        buildChecks(s);
        schedulePoll();
    }

    private void checkRow(String title, String detail, String guide) {
        TextView name = text(
                com.google.android.material.R.style.TextAppearance_Material3_TitleSmall, title);
        checks.addView(name, rowParams(10));
        TextView value = text(
                com.google.android.material.R.style.TextAppearance_Material3_BodyMedium, detail);
        checks.addView(value, rowParams(2));
        if (guide != null) {
            TextView help = text(
                    com.google.android.material.R.style.TextAppearance_Material3_BodySmall, guide);
            checks.addView(help, rowParams(2));
        }
    }

    /** The device's memory as sold, as the guide rounds it. */
    private static int soldMemory(long total) {
        for (int gb : new int[] {2, 3, 4, 6, 8, 10, 12, 16, 18, 20, 24})
            if (total <= ((long) gb << 30)) return gb;
        return 32;
    }

    private void buildChecks(Snapshot s) {
        checks.removeAllViews();
        String missing = s.cpu.missingRequired;
        checkRow(getString(R.string.device_cpu),
                missing != null
                        ? missing.isEmpty() ? getString(R.string.device_cpu_not64)
                                : getString(R.string.device_cpu_bad, missing)
                        : s.cpu.emulated != null
                                ? getString(R.string.device_cpu_emulated, s.cpu.emulated)
                                : getString(R.string.device_cpu_ok),
                null);
        String release = s.kernelRelease.split("-")[0];
        checkRow(getString(R.string.device_kernel),
                s.kernelOk ? getString(R.string.device_kernel_ok, release)
                        : Boolean.TRUE.equals(s.cpu.pauth)
                                ? getString(R.string.device_kernel_bad_pac)
                                : getString(R.string.device_kernel_bad, release,
                                        Setup.kernelMinVersion(s.cpu.pauth)),
                null);
        int sold = soldMemory(s.totalMemory);
        String size = sold + " GB";
        boolean phone = s.device == Device.PHONE;
        // As the guide judges it: a guest limit below this device's memory
        // answers the low-memory warning (the guest trims before Android has
        // to stop the app), so the warning and its guide go and the limit is
        // shown instead. Auto keeps the warning, and so does a limit at or
        // above the device's memory, which protects nothing; that one says why.
        boolean limitProtects = s.memoryLimit != GuestMemoryLimit.AUTO
                && (s.totalMemory <= 0 || s.memoryLimit < s.totalMemory);
        boolean limitTooHigh = s.memoryLimit != GuestMemoryLimit.AUTO
                && s.totalMemory > 0 && s.memoryLimit >= s.totalMemory
                && sold < 8 && !(phone && sold == 6);
        String memory = s.memoryLimit != GuestMemoryLimit.AUTO
                ? getString(limitTooHigh ? R.string.device_memory_limit_too_high
                                : R.string.device_memory_limit,
                        size, GuestMemoryLimit.label(this, s.memoryLimit))
                : sold >= 8 ? size
                        : phone && sold == 6 ? getString(R.string.device_memory_supported, size)
                        : getString(phone && sold == 4 ? R.string.device_memory_experimental
                                : R.string.device_memory_low, size);
        checkRow(getString(R.string.device_memory), memory,
                sold <= 6 && !limitProtects ? getString(R.string.home_memory_guide) : null);
        String free = Setup.bytes(s.freeStorage);
        checkRow(getString(R.string.device_storage),
                s.firmware ? getString(R.string.device_storage_installed, free)
                        : s.storageOk ? getString(R.string.device_storage_ok, free)
                        : s.storageLocal
                                ? getString(R.string.device_storage_local, free,
                                        Setup.bytes(Setup.storageNeeded(this)))
                                : getString(R.string.device_storage_low, free,
                                        Setup.bytes(Setup.storageNeededLocal(this))),
                null);
        checkRow(getString(R.string.gpu_title),
                s.probe != null ? getString(s.probe.message(s.device, s.cpuAllowed))
                        : getString(s.status == Status.RUNNING
                                ? R.string.home_check_gpu_running
                                : R.string.home_check_gpu_unchecked),
                null);
        String phantom;
        switch (s.phantom) {
            case NONE: phantom = getString(R.string.phantom_not_needed); break;
            case OFF: phantom = getString(R.string.phantom_off); break;
            case ADB: phantom = getString(R.string.phantom_adb_confirmed); break;
            default: phantom = getString(R.string.phantom_on); break;
        }
        checkRow(getString(R.string.phantom_item), phantom,
                s.phantom == Setup.Phantom.ON ? getString(R.string.home_phantom_guide) : null);
        checkRow(getString(R.string.battery_item),
                getString(s.batteryUnrestricted ? R.string.battery_off : R.string.battery_on),
                s.batteryUnrestricted ? null : getString(R.string.home_battery_guide));
    }

    // ---- actions ----

    private void primary() {
        if (status == Status.NOT_SETUP || status == Status.DOWNLOADING) {
            startActivity(new Intent(this, SetupActivity.class));
            return;
        }
        // Start, or return to the running guest: the same explicit signal either way.
        startActivity(new Intent(this, MainActivity.class)
                .putExtra(MainActivity.EXTRA_BOOT, true));
    }

    private void confirmStop() {
        String system = Device.current(this).system;
        new MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.home_stop_title, system))
                .setMessage(R.string.home_stop_detail)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.home_stop, (dialog, which) -> stopGuest())
                .show();
    }

    private void stopGuest() {
        if (busy) return;
        busy = true;
        stopButton.setEnabled(false);
        stopButton.setText(R.string.home_stopping);
        final Context app = getApplicationContext();
        new Thread(() -> {
            Kernel.shutdown(app);
            main.post(() -> {
                busy = false;
                stopButton.setText(R.string.home_stop);
                if (!isFinishing() && !isDestroyed()) refresh(false);
            });
        }, "home-stop").start();
    }

    private void chooseProfile(FlipProfile.Mode mode) {
        FlipProfile.apply(this, mode);
        profileDetail.setText(getString(mode.detail));
    }

    private void confirmSafeStart() {
        if (busy) return;
        if (Device.current(this) != Device.PHONE) {
            Toast.makeText(this, R.string.home_safe_unavailable, Toast.LENGTH_LONG).show();
            return;
        }
        if (DownloadService.running()) {
            Toast.makeText(this, R.string.settings_device_busy, Toast.LENGTH_LONG).show();
            return;
        }
        if (Installer.busy()) {
            Toast.makeText(this, Installer.busyMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        if (Setup.needed(this)) {
            startActivity(new Intent(this, SetupActivity.class));
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.safe_start)
                .setMessage(R.string.safe_detail)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> safeStart())
                .show();
    }

    private void safeStart() {
        if (busy) return;
        busy = true;
        safeButton.setEnabled(false);
        final Context app = getApplicationContext();
        // Hold the process through the boot, as MainActivity does; a failed
        // safe boot stops it again below.
        BackgroundService.start(app);
        new Thread(() -> {
            String failure = null;
            try {
                if (Kernel.safeBoot(app) != Kernel.State.RUNNING)
                    failure = getString(R.string.safe_failed);
            } catch (java.io.IOException | RuntimeException e) {
                failure = getString(R.string.safe_failed) + " " + e.getMessage();
            }
            if (failure != null) BackgroundService.stop();
            final String error = failure;
            main.post(() -> {
                busy = false;
                safeButton.setEnabled(true);
                if (isFinishing() || isDestroyed()) return;
                if (error == null) {
                    startActivity(new Intent(this, MainActivity.class)
                            .putExtra(MainActivity.EXTRA_BOOT, true));
                } else {
                    Toast.makeText(this, error, Toast.LENGTH_LONG).show();
                }
            });
        }, "home-safe-boot").start();
    }

    private void shareLogs() {
        if (busy) return;
        busy = true;
        logsButton.setEnabled(false);
        logsButton.setText(R.string.logs_collecting);
        final Context app = getApplicationContext();
        new Thread(() -> {
            java.io.File zip = null;
            String error = null;
            try {
                zip = LogShare.collect(app);
            } catch (java.io.IOException | RuntimeException e) {
                error = String.valueOf(e.getMessage());
            }
            final java.io.File archive = zip;
            final String failure = error;
            main.post(() -> {
                busy = false;
                logsButton.setEnabled(true);
                logsButton.setText(R.string.settings_logs);
                if (isFinishing() || isDestroyed()) return;
                if (archive != null) LogShare.share(this, archive);
                else Toast.makeText(this, getString(R.string.logs_failed, failure),
                        Toast.LENGTH_LONG).show();
            });
        }, "home-logs").start();
    }
}
