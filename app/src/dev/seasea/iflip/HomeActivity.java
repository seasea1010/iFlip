// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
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
import com.google.android.material.progressindicator.LinearProgressIndicator;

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
 * re-read every few seconds, and only while the screen is in front. A firmware
 * download or install under way — or paused, failed or downloaded and waiting
 * to be prepared — stands in the status card with its progress and the
 * pause/resume entry, kept current twice a second while it is shown: the work
 * is DownloadService's, so this screen and the guide can be left and returned
 * to without stopping it, and either shows the progress as it then stands.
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
    // The firmware download/install in the status card (updateDownload).
    private LinearProgressIndicator downloadProgress;
    private TextView downloadDetail;
    private MaterialButton downloadActionButton;
    private boolean downloadShown;  // the section stands: downloadTick keeps it current
    private boolean downloadWasRunning;  // at the last snapshot/tick: a change refreshes the screen
    private boolean downloadFirmware;  // cached from the snapshot, with the two below
    private boolean downloadDownloaded;
    private long downloadHave;
    private int downloadPending;  // 0 none, 1 a pause asked for, 2 a start asked for
    private long downloadPendingSince;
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

    // While the download section stands: its progress follows the worker, a
    // paused download's resume entry follows the connection (joining
    // unmetered Wi-Fi enables it in place), and a start or end beside this
    // screen refreshes the whole screen once (title, primary button, checks).
    private final Runnable downloadTick = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            if (DownloadService.running() != downloadWasRunning) refresh(false);
            updateDownload();
            if (downloadShown || DownloadService.running())
                main.postDelayed(this, 500);
        }
    };

    private void scheduleDownloadTick() {
        main.removeCallbacks(downloadTick);
        if (resumed) main.postDelayed(downloadTick, 500);
    }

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
        main.removeCallbacks(downloadTick);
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
        // The firmware download/install, where there is one to show: its
        // progress and the pause/resume entry (updateDownload decides).
        downloadProgress = new LinearProgressIndicator(this);
        downloadProgress.setMax(1000);
        downloadProgress.setVisibility(View.GONE);
        statusBody.addView(downloadProgress, rowParams(12));
        downloadDetail = text(
                com.google.android.material.R.style.TextAppearance_Material3_BodyMedium, "");
        downloadDetail.setVisibility(View.GONE);
        statusBody.addView(downloadDetail, rowParams(8));
        downloadActionButton = button("", true);
        downloadActionButton.setVisibility(View.GONE);
        downloadActionButton.setOnClickListener(v -> downloadAction());
        statusBody.addView(downloadActionButton, rowParams(12));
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
        boolean downloading;  // DownloadService was running when the refresh began
        boolean downloaded;  // the firmware is down, not yet installed
        long downloadHave;  // how much of it is on the device
    }

    /** Whether a refresh was begun (one already out answers false). */
    private boolean refresh(boolean forceProbe) {
        if (refreshing) return false;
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
            s.downloading = downloading;
            s.downloaded = !s.firmware && FirmwareDownload.downloaded(app);
            s.downloadHave = s.firmware ? 0 : FirmwareDownload.have(app);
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
        return true;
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
        downloadFirmware = s.firmware;
        downloadDownloaded = s.downloaded;
        downloadHave = s.downloadHave;
        downloadWasRunning = s.downloading;
        updateDownload();
        if (downloadShown || DownloadService.running()) scheduleDownloadTick();
        schedulePoll();
    }

    /** Progress in permille, clamped: a stray count never shows past 100 %. */
    private static int permille(long done, long total) {
        if (total <= 0 || done <= 0) return 0;
        if (done >= total) return 1000;
        return (int) (done * 1000 / total);
    }

    /** What the download is doing, in words: the guide's own lines for it. */
    private String downloadPhaseDetail(FirmwareDownload.Status s, long done, long total) {
        switch (s.phase) {
            case CONNECTING: return getString(R.string.firmware_connecting);
            case DOWNLOADING:
                return s.speed > 0 ? getString(R.string.firmware_speed,
                        Setup.bytes((long) s.speed),
                        Setup.duration(this, s.etaSeconds >= 0 ? s.etaSeconds
                                : (long) ((total - done) / s.speed))) : "";
            case RECONNECTING:
                return getString(R.string.firmware_reconnecting)
                        + (s.retryIn > 0 ? " " + getString(R.string.firmware_waiting, s.retryIn) : "");
            case WAITING: return getString(R.string.firmware_waiting, s.retryIn);
            case VERIFYING: return getString(R.string.firmware_verifying);
            case PAUSED:
                return getString(s.meteredPaused
                        ? R.string.firmware_paused_metered : R.string.firmware_paused);
            case FAILED:
                return getString(R.string.firmware_error,
                        s.noSpace ? getString(R.string.firmware_no_space) : s.error);
            default: return "";
        }
    }

    /**
     * The download section of the status card, from the worker's status as it
     * stands: under way (download, install, a local IPSW, a cleanup), paused
     * or failed with some of it here, or downloaded and waiting to be
     * prepared. Hidden where there is nothing of the kind — not begun, or the
     * firmware installed. The action is the one that fits: Pause while it
     * runs, Resume (or Download) while it stands, Prepare once it is down;
     * an install has no pause anywhere, so none is offered for it. A resume
     * that may not start — mobile data, metered Wi-Fi, too little room —
     * stands disabled with the reason in the detail, and downloadTick keeps
     * both current, so joining unmetered Wi-Fi enables it in place.
     */
    private void updateDownload() {
        boolean running = DownloadService.running();
        boolean cleaning = DownloadService.cleaning();
        boolean local = DownloadService.localRunning();
        boolean installing = DownloadService.installing();
        FirmwareDownload.Status s = FirmwareDownload.status;
        FirmwareInstall.Status install = FirmwareInstall.status;
        boolean downloaded = downloadDownloaded;
        boolean show = !downloadFirmware && (running || cleaning || downloaded
                || downloadHave > 0
                || s.phase == FirmwareDownload.Phase.PAUSED
                || s.phase == FirmwareDownload.Phase.FAILED
                || install.phase == FirmwareInstall.Phase.FAILED);
        downloadShown = show;
        int visibility = show ? View.VISIBLE : View.GONE;
        downloadProgress.setVisibility(visibility);
        downloadDetail.setVisibility(visibility);
        if (!show) {
            downloadActionButton.setVisibility(View.GONE);
            downloadPending = 0;
            return;
        }
        // A pause or start asked for has landed, or has had long enough:
        // the button answers again either way, never silently dead.
        if ((downloadPending == 1 && !running) || (downloadPending == 2 && running)
                || (downloadPending != 0
                        && SystemClock.uptimeMillis() - downloadPendingSince > 10000))
            downloadPending = 0;

        long total = FirmwareDownload.total(this);
        String detail;
        String action = null;
        boolean actionEnabled = true;
        boolean indeterminate = false;
        int progress = 0;
        if (cleaning) {
            indeterminate = true;
            detail = getString(R.string.staging_working);
        } else if (local || installing) {
            if (installing) {
                progress = permille(install.done, FirmwareInstall.total());
                detail = SetupActivity.installStep(this) + " · " + progress / 10 + " % · "
                        + FirmwareInstall.progressDetail(this);
            } else {
                indeterminate = true;
                detail = getString(R.string.local_install);
            }
            if (local) {
                action = getString(R.string.local_cancel);
                actionEnabled = downloadPending == 0;
            }
        } else if (running) {
            progress = permille(s.done, total);
            detail = getString(R.string.firmware_progress,
                    Setup.bytes(s.done), Setup.bytes(total));
            String phase = downloadPhaseDetail(s, s.done, total);
            if (!phase.isEmpty()) detail += " · " + phase;
            action = getString(downloadPending == 1
                    ? R.string.firmware_pausing : R.string.firmware_pause);
            actionEnabled = downloadPending == 0;
        } else if (downloaded) {
            progress = 1000;
            detail = install.phase == FirmwareInstall.Phase.FAILED && install.error != null
                    ? install.error : getString(R.string.firmware_downloaded);
            if (downloadPending == 2)
                detail += " · " + getString(R.string.install_starting);
            action = getString(R.string.install_start);
            actionEnabled = downloadPending == 0;
        } else {
            long done = Math.max(downloadHave, 0);
            progress = permille(done, total);
            detail = getString(R.string.firmware_progress,
                    Setup.bytes(done), Setup.bytes(total));
            String phase = downloadPhaseDetail(s, done, total);
            if (!phase.isEmpty()) detail += " · " + phase;
            else if (done > 0) detail += " · " + getString(R.string.firmware_paused);
            if (install.phase == FirmwareInstall.Phase.FAILED && install.error != null)
                detail = install.error + "\n" + detail;
            boolean room = Setup.storageOk(this);
            boolean canStart = DownloadService.canStartDownload(this);
            if (!room)
                detail += "\n" + getString(R.string.device_storage_low,
                        Setup.bytes(Setup.freeStorage(this)),
                        Setup.bytes(Setup.storageNeeded(this)));
            else if (!canStart)
                detail += "\n" + DownloadService.connectionText(this);
            action = getString(done > 0 ? R.string.firmware_resume : R.string.firmware_download);
            actionEnabled = room && canStart && downloadPending == 0;
        }
        downloadProgress.setIndeterminate(indeterminate);
        if (!indeterminate) downloadProgress.setProgress(progress);
        downloadDetail.setText(detail);
        downloadProgress.setContentDescription(detail);
        if (action == null) {
            downloadActionButton.setVisibility(View.GONE);
        } else {
            downloadActionButton.setVisibility(View.VISIBLE);
            downloadActionButton.setText(action);
            downloadActionButton.setEnabled(actionEnabled);
        }
    }

    /**
     * The download section's button, judged again at the tap rather than by
     * the label drawn: pause what runs, prepare what is downloaded, resume
     * what stands — the last under the guide's own connection judgment
     * (DownloadService.canStartDownload), so mobile data stops a resume
     * here exactly as in the guide, with the reason said aloud.
     */
    private void downloadAction() {
        if (downloadPending != 0 || DownloadService.cleaning()) return;
        if (DownloadService.localRunning()
                || (DownloadService.running() && !DownloadService.installing())) {
            downloadPending = 1;
            downloadPendingSince = SystemClock.uptimeMillis();
            DownloadService.pause(this);
            updateDownload();
            scheduleDownloadTick();
            return;
        }
        if (DownloadService.running()) return;  // installing: no pause to offer
        if (downloadDownloaded) {
            downloadPending = 2;
            downloadPendingSince = SystemClock.uptimeMillis();
            FirmwareInstall.status.phase = FirmwareInstall.Phase.RUNNING;
            DownloadService.start(this);
            updateDownload();
            scheduleDownloadTick();
            return;
        }
        if (!Setup.storageOk(this)) {
            Toast.makeText(this, getString(R.string.device_storage_low,
                    Setup.bytes(Setup.freeStorage(this)),
                    Setup.bytes(Setup.storageNeeded(this))), Toast.LENGTH_LONG).show();
            updateDownload();
            return;
        }
        if (!DownloadService.canStartDownload(this)) {
            Toast.makeText(this, DownloadService.connectionText(this),
                    Toast.LENGTH_LONG).show();
            updateDownload();
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 1);
        downloadPending = 2;
        downloadPendingSince = SystemClock.uptimeMillis();
        // Connecting first, so a start the system refuses leaves its failure
        // standing in the status instead of being overwritten by this.
        FirmwareDownload.status.phase = FirmwareDownload.Phase.CONNECTING;
        FirmwareInstall.status.phase = FirmwareInstall.Phase.IDLE;
        DownloadService.start(this);
        updateDownload();
        scheduleDownloadTick();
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
