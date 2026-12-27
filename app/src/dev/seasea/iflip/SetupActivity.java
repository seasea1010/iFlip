// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import android.Manifest;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import com.google.android.material.radiobutton.MaterialRadioButton;

import java.util.Locale;

/**
 * The first-run guide: what a user who has only this app needs before iOS starts. This
 * device (can it run iOS at all), its GPU, Android's limits on an app's processes, the
 * guest memory limit (chosen before the download, so the first start already runs under
 * it), the firmware (downloaded from Apple's servers, DownloadService) and what the
 * first start is like. HomeActivity and MainActivity open it while Setup.needed says
 * so, and finishing it returns to HomeActivity: the guest starts from there, not from
 * here. Opened again later it walks the same steps, the memory limit included, so the
 * choice can be revisited here as well as on the home screen and in Settings. A download
 * or install under way does not hold the user here: Back walks the steps and the home
 * button leaves for HomeActivity while DownloadService goes on in the background, and
 * coming back to the firmware step shows the progress as it then stands.
 */
public final class SetupActivity extends AppCompatActivity {
    private enum Step { WELCOME, DEVICE, GPU, BACKGROUND, MEMORY, FIRMWARE, FIRST_BOOT }

    /** An extra: the guide starts at the firmware step (a device whose system Settings deleted). */
    static final String FIRMWARE_STEP = "dev.seasea.iflip.setup.FIRMWARE";
    /** Opens at the GPU step after a host startup failure (Kernel.gpuRequired). */
    static final String GPU_STEP = "dev.seasea.iflip.setup.GPU";

    private Ui ui;
    private int WHITE, GREY, GREEN, BLUE, AMBER, RED, CARD;  // the palette (Ui), under the names the code reads

    private Step step = Step.WELCOME;
    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView stepLabel, title;
    private LinearLayout body;
    private ScrollView scroll;
    private Button back, home, next;

    // A new guide after a failed boot must not reuse an earlier guide's verdict.
    private Gpu.Probe gpu;
    private Device gpuFor;
    private boolean probing;

    /** The memory step's control, while that step is shown (null on every other step). */
    private GuestMemoryLimitControl memoryLimit;

    // The firmware step's moving parts, updated in place while a download runs.
    private ProgressBar progress;
    private TextView progressText, progressDetail;
    private String firmwareShape;
    private boolean shownCleaning, shownStaging;
    /** Whether the home button is shown for a download or install under way (tick keeps it current). */
    private boolean shownRunning;
    /** A device chosen on the welcome step is being made the app's (Kernel.switchTo takes a moment). */
    private boolean switching;
    /** 向导页同样使用粘性全屏；null 仅在 attach 前。 */
    private ImmersiveMode immersive;
    private int appliedThemeMode = ThemePrefs.SYSTEM;

    @Override
    protected void attachBaseContext(android.content.Context base) {
        appliedThemeMode = ThemePrefs.mode(base);
        super.attachBaseContext(AppLanguage.wrap(ThemePrefs.wrap(base)));
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        ui = new Ui(this);
        WHITE = ui.textPrimary;
        GREY = ui.textSecondary;
        GREEN = ui.ok;
        BLUE = ui.info;
        AMBER = ui.warn;
        RED = ui.error;
        CARD = ui.card;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.bg);
        int pad = dp(24);
        root.setPadding(pad, dp(32), pad, dp(16));

        stepLabel = text(root, "", 13, GREY);
        title = text(root, "", 28, WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(0, dp(4), 0, dp(16));

        scroll = new ScrollView(this);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body);
        ui.column(body);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(0, dp(12), 0, 0);
        back = new Button(this);
        back.setText(R.string.back);
        back.setOnClickListener(v -> goBack());
        flat(back);
        bar.addView(back);
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        // The way out while a download or install runs in the background
        // (render shows it only then): to the home screen, which shows the
        // same progress and the pause/resume entry. The work is
        // DownloadService's, so leaving stops nothing.
        home = new Button(this);
        home.setText(R.string.firmware_back_home);
        home.setOnClickListener(v -> goHome());
        flat(home);
        home.setVisibility(View.GONE);
        bar.addView(home);
        next = new Button(this);
        primary(next);
        bar.addView(next);
        root.addView(bar);
        setContentView(root);
        // 下载 / 初始化向导也隐藏状态栏与导航栏；root 自身的内边距会叠加刘海安全区。
        immersive = ImmersiveMode.attach(this, root);
        // System back walks the guide backwards, as the Back button does; only
        // the first step leaves. A download or install under way is no bar to
        // either: it runs in DownloadService, behind whichever step or screen
        // the user is on. A dialog open over the guide takes back first
        // (it cancels), so this is not reached while one is showing.
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (steps().indexOf(step) <= 0) finish();
                else if (!shownCleaning) goBack();
                // While a cleanup runs the Back button stands disabled too:
                // back does nothing rather than leave mid-work.
            }
        });

        opened = Device.current(this);
        if (saved != null) {
            step = Step.valueOf(saved.getString("step", Step.WELCOME.name()));
            phantomCommands = saved.getBoolean("phantomCommands");
        }
        else if (DownloadService.cleaning())
            step = getIntent().getBooleanExtra(FIRMWARE_STEP, false) ? Step.FIRMWARE : Step.DEVICE;
        else if (DownloadService.running() || getIntent().getBooleanExtra(FIRMWARE_STEP, false)) step = Step.FIRMWARE;
        else if (Kernel.hasFirmware(this) && Setup.phantom(this) == Setup.Phantom.ON) step = Step.BACKGROUND;
        else if (bootRefused()) step = Step.GPU;
        else if (!Kernel.hasFirmware(this) && downloadStands()) step = Step.FIRMWARE;
        else if (Kernel.hasFirmware(this) && Setup.needed(this)) step = Step.FIRST_BOOT;
        else if (Setup.needsMacGuide(this)) step = Step.FIRST_BOOT;
        UpdateCheck.onLaunch(this);  // a newer release on GitHub: offered in a dialog
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // Brought to the front again (the download notification) while a
        // download or install runs: the
        // firmware step, at the progress as it now stands, rather than
        // whichever step was left open. A guide opened for the GPU step
        // after a refused boot keeps that step.
        if (DownloadService.running() && !DownloadService.cleaning()
                && !intent.getBooleanExtra(GPU_STEP, false) && step != Step.FIRMWARE) {
            if (memoryLimit != null) memoryLimit.commitPending();
            step = Step.FIRMWARE;
            render();
            scroll.scrollTo(0, 0);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("step", step.name());
        out.putBoolean("phantomCommands", phantomCommands);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!isFinishing() && (AppLanguage.needsRefresh(this)
                || appliedThemeMode != ThemePrefs.mode(this))) {
            recreate();
            return;
        }
        if (immersive != null) immersive.apply();  // 从系统权限/设置页返回后重新隐藏系统栏
        render();  // what the user did elsewhere (Settings) shows on coming back
        main.post(tick);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (immersive == null) return;
        if (hasFocus) immersive.apply();
        else immersive.cancel();
    }

    @Override
    protected void onPause() {
        main.removeCallbacks(tick);
        if (immersive != null) immersive.cancel();
        super.onPause();
    }

    private int ticks;
    private Setup.Phantom shownPhantom;
    private PhantomGuide shownGuide;
    private boolean phantomCommands;  // the user asked for the way with a computer

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (shownCleaning != DownloadService.cleaning()
                    || (!shownCleaning && step == Step.DEVICE && shownStaging != hasStaging())) {
                render();
            } else if (step == Step.FIRMWARE && !shownCleaning) {
                if (!firmwareShape().equals(firmwareShape)) render();
                else updateProgress();
            } else if (shownRunning != DownloadService.running()) {
                // A download started or ended beside another step: only the
                // home button follows it. The step itself is not rebuilt —
                // a typed memory figure on it, say, is not lost — and
                // walking forward reaches the firmware step as it then
                // stands (installed, paused or failed).
                shownRunning = DownloadService.running();
                home.setVisibility(shownRunning && !shownCleaning ? View.VISIBLE : View.GONE);
            } else if (step == Step.BACKGROUND && ++ticks % 2 == 0) {
                // Lifted with ADB, or a step done beside the app (split screen), while the page
                // is open: it says so without a round trip.
                Setup.Phantom p = Setup.phantom(SetupActivity.this);
                if (p != shownPhantom || PhantomGuide.of(p == Setup.Phantom.ON,
                        Setup.developerOptions(SetupActivity.this), Build.VERSION.SDK_INT) != shownGuide) render();
            }
            main.postDelayed(this, 500);
        }
    };

    /**
     * Back, from the button or the system: the previous step. Going back drops
     * a pending return to the firmware step (firmwareNext), so walking forward
     * again passes every step in between — the background and memory steps
     * included — instead of skipping to the download. Leaving the memory step
     * this way confirms its typed entry, through go.
     */
    private void goBack() {
        firmwareNext = false;
        java.util.List<Step> steps = steps();
        int at = steps.indexOf(step);
        if (at > 0) go(steps.get(at - 1));
    }

    /**
     * Leaves the guide for the home screen, a download or install under way
     * left running in DownloadService: the home screen shows its progress
     * and the pause/resume entry, and opening the guide again lands on the
     * firmware step at the progress as it then stands. A typed memory
     * figure is confirmed on the way out, as leaving that step confirms it.
     */
    private void goHome() {
        if (memoryLimit != null) memoryLimit.commitPending();
        startActivity(new Intent(this, HomeActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    private void go(Step s) {
        // Leaving the memory step confirms a typed entry first: tapping Next or Back
        // is the user saying the figure stands, and it must not be lost to the move.
        if (memoryLimit != null) memoryLimit.commitPending();
        step = s;
        render();
        scroll.scrollTo(0, 0);
    }

    private void render() {
        body.removeAllViews();
        progress = null;
        memoryLimit = null;
        // 解包已经占用空间，返回向导时直接显示进度，不再要求第二份安装空间。
        shownCleaning = DownloadService.cleaning();
        // A download or install under way does not pin the guide to the
        // firmware step: the user may walk the steps or leave for the home
        // screen while it runs behind them. Only a guide freshly opened
        // (onCreate, onNewIntent) lands on the firmware step for it.
        shownRunning = DownloadService.running();
        // No firmware is fetched for a device iOS would not start on: a guide opened at the
        // firmware's step (Settings, after a system is deleted) has the GPU answer first,
        // and comes back here where it can draw.
        if (step == Step.FIRMWARE && !shownCleaning && !DownloadService.running() && !Kernel.hasFirmware(this)
                && !cpuAllowed() && !Boolean.FALSE.equals(cpuRendering())) {
            step = Step.GPU;
            firmwareNext = true;
        }
        java.util.List<Step> steps = steps();
        int n = steps.indexOf(step), of = steps.size() - 1;
        stepLabel.setText(n <= 0 ? "" : getString(R.string.setup_step, n, of));
        stepLabel.setVisibility(n <= 0 ? View.GONE : View.VISIBLE);  // the welcome step has none: no empty line
        back.setVisibility(n <= 0 ? View.INVISIBLE : View.VISIBLE);
        back.setEnabled(!shownCleaning);
        home.setVisibility(shownRunning && !shownCleaning ? View.VISIBLE : View.GONE);
        next.setText(R.string.next);
        next.setEnabled(!shownCleaning);
        next.setOnClickListener(v -> {
            java.util.List<Step> now = steps();
            int at = now.indexOf(step);
            if (at >= 0 && at + 1 < now.size()) go(now.get(at + 1));
        });
        if (shownCleaning) {
            title.setText(words(getText(R.string.firmware_title)));
            text(body, getText(R.string.staging_working), 16, WHITE);
            ui.progress(body, dp(12)).setIndeterminate(true);
        } else switch (step) {
            case WELCOME: welcome(); break;
            case DEVICE: device(); break;
            case GPU: gpu(); break;
            case BACKGROUND: background(); break;
            case MEMORY: memoryLimitStep(); break;
            case FIRMWARE: firmware(); break;
            case FIRST_BOOT: firstBoot(); break;
        }
        next.setAlpha(next.isEnabled() ? 1 : 0.4f);
    }

    // ---- the steps ----

    private void welcome() {
        title.setText(words(getText(R.string.welcome_title)));
        // One line of what this is, the choice, then the small print: the page is the
        // choice's, and fits a phone's screen without scrolling.
        text(body, getText(R.string.welcome_body), 16, WHITE);
        next.setText(R.string.welcome_start);
        // Which device: the one the app is now is marked, and another is a tap away. The
        // words around, the checks and the firmware that follow are the chosen one's.
        TextView choose = text(body, getString(R.string.welcome_choose), 13, GREY);
        choose.setPadding(0, dp(4), 0, 0);
        Device current = Device.current(this);
        for (Device d : Device.listed()) deviceRow(d, d == current);
        // What Start leads to and under whose license (each row says how much it downloads).
        text(body, getText(R.string.welcome_note), 13, GREY);
        // Until the switch is made the app is still the device before: Start waits for it, or
        // the steps that follow would be that one's.
        next.setEnabled(!switching);
    }

    /** One device of the welcome step's choice: its system, then its name and what it costs to have. */
    private void deviceRow(Device d, boolean chosen) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(12));
        if (chosen) bg.setStroke(dp(2), GREEN);
        row.setBackground(bg);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(this);
        name.setText(d.system + " " + d.version);
        name.setTextColor(WHITE);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        words.addView(name);
        TextView detail = new TextView(this);
        detail.setText(d.name + " · " + (d.installed(this) ? getString(R.string.welcome_installed)
                : getString(R.string.welcome_download, Setup.bytes(d.downloadTotal()))));
        detail.setTextColor(GREY);
        detail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        words.addView(detail);
        row.addView(words, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView mark = new TextView(this);
        mark.setText(chosen ? "✓" : "");
        mark.setTextColor(GREEN);
        mark.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        mark.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(mark);
        row.setContentDescription(name.getText() + ", " + detail.getText());
        row.setSelected(chosen);
        if (!chosen && !switching) row.setOnClickListener(v -> choose(d));
        if (switching) row.setAlpha(0.5f);
        body.addView(row, wrap(dp(8)));
    }

    /**
     * A device chosen on the welcome step. Where the current device has its
     * firmware installed, switching powers its guest off, so it is asked first
     * exactly as Settings asks (the same words); with nothing installed yet
     * there is nothing to stop, and the choice is made at once. Not while a
     * firmware is downloaded or installed: that is the current device's.
     */
    private void choose(Device d) {
        if (DownloadService.running()) {
            android.widget.Toast.makeText(this, R.string.settings_device_busy, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        if (switching) return;
        if (!Kernel.hasFirmware(this)) {
            switchTo(d);
            return;
        }
        Dialogs.builder(this)
                .setTitle(getString(R.string.settings_device_switch, d.name))
                .setMessage(Kernel.companionRunning(this) ? getString(R.string.companion_switch)
                        : getString(R.string.settings_device_switch_detail, Device.current(this).name))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> switchTo(d))
                .show();
    }

    /**
     * Makes the app the device chosen on the welcome step, as Settings does: the guide goes
     * on for it, or, where its firmware is installed already, the app opens as it.
     */
    private void switchTo(Device d) {
        if (DownloadService.running()) {
            android.widget.Toast.makeText(this, R.string.settings_device_busy, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        if (switching) return;
        switching = true;
        render();  // Start and the rows wait
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            Kernel.switchTo(app, d);
            runOnUiThread(() -> {
                switching = false;
                if (isFinishing() || isDestroyed()) return;
                if (!Setup.needed(app)) {  // set up already: the app opens as it
                    startActivity(new Intent(app, HomeActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
                    finish();
                } else {
                    render();
                }
            });
        }, "choose device").start();
    }

    private void device() {
        title.setText(words(getText(R.string.device_title)));
        text(body, getText(R.string.device_body), 16, WHITE);
        boolean ok = true;

        Setup.CpuCheck cpu = Setup.checkCpu();
        String missing = cpu.missingRequired;
        ok &= missing == null;
        if (missing != null) {
            item(R.string.device_cpu, missing.isEmpty() ? getString(R.string.device_cpu_not64)
                    : getString(R.string.device_cpu_bad, missing), RED);
        } else if (cpu.emulated != null) {
            item(R.string.device_cpu, getString(R.string.device_cpu_emulated, cpu.emulated), AMBER);
        } else {
            item(R.string.device_cpu, getString(R.string.device_cpu_ok), GREEN);
        }

        boolean kernel = Setup.kernelOk(cpu.pauth);
        ok &= kernel;
        String release = Setup.kernelRelease();
        String shortRelease = release.split("-")[0];
        String kernelText;
        if (kernel)
            kernelText = getString(R.string.device_kernel_ok, shortRelease);
        else if (Boolean.TRUE.equals(cpu.pauth))
            kernelText = getString(R.string.device_kernel_bad_pac);
        else
            kernelText = getString(R.string.device_kernel_bad, shortRelease,
                    Setup.kernelMinVersion(cpu.pauth));
        item(R.string.device_kernel, kernelText, kernel ? GREEN : RED);

        memory();

        // Enough for a download, or only for an IPSW already on the phone (amber), or neither.
        boolean storage = Setup.storageOk(this), storageLocal = Setup.storageOkLocal(this);
        ok &= storageLocal;
        String free = Setup.bytes(Setup.freeStorage(this));
        item(R.string.device_storage, Kernel.hasFirmware(this) ? getString(R.string.device_storage_installed, free)
                : storage ? getString(R.string.device_storage_ok, free)
                : storageLocal ? getString(R.string.device_storage_local, free, Setup.bytes(Setup.storageNeeded(this)))
                : getString(R.string.device_storage_low, free, Setup.bytes(Setup.storageNeededLocal(this))),
                storage ? GREEN : storageLocal ? AMBER : RED);
        offerCleanup();

        if (!ok) {
            boolean onlySpace = missing == null && kernel;
            if (onlySpace) button(body, getString(R.string.retry), v -> render());
            else text(body, getString(R.string.device_unsupported), 16, RED);
            // A download given up on may be what takes the room: it can go from here, as the
            // firmware's step, which this one keeps the user from, would let it.
            if (onlySpace && !DownloadService.running() && !Kernel.hasFirmware(this)
                    && FirmwareDownload.have(this) > 0)
                button(body, getString(R.string.firmware_cancel), v -> cancelDownload());
        }
        next.setEnabled(ok);
    }

    /** The device's memory as sold: what Android reports, rounded up to the nearest size sold. */
    private int soldMemory() {
        long total = Setup.totalMemory(this);
        for (int gb : new int[] {2, 3, 4, 6, 8, 10, 12, 16, 18, 20, 24})
            if (total <= ((long) gb << 30)) return gb;
        return 32;
    }

    /**
     * Whether memory is at what the guide recommends: 8 GB (6 GB is supported on the
     * iPhone). A guest memory limit below the host's memory also answers it: the guest
     * then trims before Android has to stop the app, which is what the 8 GB advice is
     * guarding against, so the warning goes. Auto (no limit) keeps the warning, and so
     * does a limit at or above the host's memory, which protects nothing.
     */
    private boolean memoryOk() {
        int sold = soldMemory();
        if (sold >= 8 || (sold == 6 && Device.current(this) == Device.PHONE)) return true;
        long limit = GuestMemoryLimit.get(this);
        long total = Setup.totalMemory(this);
        return limit != GuestMemoryLimit.AUTO && (total <= 0 || limit < total);
    }

    /** The device step's memory line, with the guest limit where one is in force. A
     *  limit at or above the device's memory keeps the warning (memoryOk), and
     *  the line then says that is why, instead of leaving an unexplained amber. */
    private String memoryText() {
        int sold = soldMemory();
        String size = sold + " GB";
        long limit = GuestMemoryLimit.get(this);
        if (limit != GuestMemoryLimit.AUTO) {
            long total = Setup.totalMemory(this);
            boolean tooHigh = total > 0 && limit >= total && sold < 8
                    && !(sold == 6 && Device.current(this) == Device.PHONE);
            return getString(tooHigh ? R.string.device_memory_limit_too_high
                            : R.string.device_memory_limit,
                    size, GuestMemoryLimit.label(this, limit));
        }
        boolean phone = Device.current(this) == Device.PHONE;
        if (sold >= 8) return size;
        if (phone && sold == 6) return getString(R.string.device_memory_supported, size);
        return getString(phone && sold == 4 ? R.string.device_memory_experimental : R.string.device_memory_low, size);
    }

    /** Memory is advisory. Android reports less than the capacity sold, so use the same
     * rounded size for the check and its label. Only the iPhone has been tested at 6 GB. */
    private void memory() {
        item(R.string.device_memory, memoryText(), memoryOk() ? GREEN : AMBER);
    }

    private java.util.List<Step> steps() {
        return java.util.Arrays.asList(Step.values());
    }

    /** Whether iOS will draw on the CPU; null while the GPU has not answered for this device. */
    private Boolean cpuRendering() {
        if (gpu == null || gpuFor != Device.current(this)) return null;
        return gpu.cpuRendering();
    }

    /** The GPU step was come to from the firmware's, which is gone back to once the GPU can draw. */
    private boolean firmwareNext;

    /**
     * On a step that goes no further: a download from before can be given up from here, as
     * the firmware's step, which this one keeps the user from, would let it.
     */
    private void offerCancelDownload() {
        if (!DownloadService.running() && !Kernel.hasFirmware(this) && FirmwareDownload.have(this) > 0)
            button(body, getString(R.string.firmware_cancel), v -> cancelDownload());
    }

    /** A failed boot can be retried directly if this device passes the independent check. */
    private boolean bootRefused() {
        return getIntent().getBooleanExtra(GPU_STEP, false) && Device.current(this) == opened;
    }

    /** The device the guide was opened for: a refused boot is that one's, not of one chosen since. */
    private Device opened;

    /** CPU rendering was chosen (Gpu.cpuAllowed): the guide stops at the GPU step otherwise. */
    private boolean cpuAllowed() {
        return Gpu.cpuAllowed(this, Kernel.home(this));
    }

    /**
     * The way to chooseCpu, as the page's last and least word: a small line under all the
     * step says, not a button beside its verdict. There for who looks for it, and nothing
     * that reads as the next thing to press.
     */
    private void offerCpu() {
        TextView link = text(body, getString(R.string.gpu_cpu_anyway), 13, GREY);
        link.setPaintFlags(link.getPaintFlags() | android.graphics.Paint.UNDERLINE_TEXT_FLAG);
        link.setAlpha(0.7f);
        link.setPadding(0, dp(32), 0, dp(16));  // apart from what is above, and tall enough to touch
        link.setOnClickListener(v -> chooseCpu());
    }

    /**
     * To who had iOS running here before: why it does not start now. Versions before drew on
     * the CPU without asking, and the system that worked yesterday is refused today.
     */
    private void sayWhatChanged() {
        if (Kernel.hasFirmware(this)) text(body, words(getText(R.string.gpu_required_before)), 15, WHITE);
    }

    /** Seconds before CPU rendering can be confirmed: the time its dialog takes to read. */
    private static final int CPU_CONFIRM_SECONDS = 8;

    /**
     * The way past a GPU that cannot draw for iOS, for who knows what it means: asked for,
     * not offered, and confirmed only after the time it takes to read what to expect, so
     * that the stutter that follows is known for the device's and not taken for a bug.
     */
    private void chooseCpu() {
        Dialogs.Modal dialog = Dialogs.builder(this)
                .setTitle(R.string.gpu_cpu_title)
                .setMessage(words(getText(R.string.gpu_cpu_detail)))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.gpu_cpu_confirm, (d, which) -> {
                    Gpu.chooseCpu(this, true);
                    if (bootRefused()) {
                        // A system that was set up and in use: home, to start it there, with
                        // no more of the guide to go through, which was gone through when
                        // it was installed.
                        startActivity(new Intent(this, HomeActivity.class)
                                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                                        | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                        finish();
                        return;
                    }
                    if (!probing) gpu = null;  // asked again: a host for the wallpapers alone now counts
                    render();
                })
                .show();
        Dialogs.danger(dialog);
        Button confirm = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE);
        confirm.setEnabled(false);
        confirm.setAlpha(0.4f);
        new Runnable() {
            int left = CPU_CONFIRM_SECONDS;

            @Override
            public void run() {
                if (!dialog.isShowing()) return;
                if (left == 0) {
                    confirm.setText(R.string.gpu_cpu_confirm);
                    confirm.setEnabled(true);
                    confirm.setAlpha(1);
                    return;
                }
                confirm.setText(getString(R.string.gpu_cpu_wait, left--));
                main.postDelayed(this, 1000);
            }
        }.run();
    }

    /** Asks the GPU for its answer, as the GPU step does, where it has not been asked for this device. */
    private void askGpu() {
        if (gpuFor != Device.current(this) && !probing) gpu = null;
        if (gpu != null || probing) return;
        probing = true;
        final android.content.Context app = getApplicationContext();
        final Device asked = Device.current(this);
        new Thread(() -> {
            Gpu.Probe p = Gpu.probe(app);
            main.post(() -> {
                gpu = p;
                gpuFor = asked;
                probing = false;
                if (!isFinishing() && !isDestroyed()
                        && (step == Step.GPU || step == Step.FIRMWARE))
                    render();
            });
        }, "gpu probe").start();
    }

    private void gpu() {
        title.setText(words(getText(R.string.gpu_title)));
        if (bootRefused()) text(body, words(getText(R.string.gpu_start_failed)), 16, WHITE);
        else if (gpu != Gpu.Probe.FAILED) text(body, getString(R.string.gpu_body), 16, WHITE);
        boolean allowed = cpuAllowed();
        if (!Gpu.supportsHost()) {
            if (allowed) {
                item(R.string.gpu_title, getString(R.string.gpu_old_android), AMBER);
                if (Device.current(this) == Device.PHONE) text(body, getString(R.string.gpu_camera_unavailable), 14, GREY);
            } else {
                item(R.string.gpu_title, getString(R.string.gpu_required_android), RED);
                sayWhatChanged();
                offerCancelDownload();
                offerCpu();
                next.setEnabled(false);
            }
            return;
        }
        askGpu();
        if (gpu == null || gpuFor != Device.current(this)) {
            ProgressBar spinner = new ProgressBar(this);
            spinner.setIndeterminateTintList(ColorStateList.valueOf(GREEN));
            body.addView(spinner, wrap(dp(16)));
            text(body, getString(R.string.gpu_checking), 15, GREY);
            next.setEnabled(false);
            return;
        }
        // Require a working GPU or explicit CPU consent, including after an inconclusive check.
        boolean blocked = gpu.cpuRendering() && !allowed;
        if (firmwareNext && !blocked) {
            firmwareNext = false;
            go(Step.FIRMWARE);
            return;
        }
        int what = gpu.message(Device.current(this), allowed);
        int color = blocked ? RED : gpu == Gpu.Probe.YES || gpu == Gpu.Probe.APPS ? GREEN
                : gpu == Gpu.Probe.EXPERIMENTAL ? BLUE : AMBER;
        item(R.string.gpu_title, getString(what), color,
                gpu == Gpu.Probe.EXPERIMENTAL ? Ui.Verdict.INFO
                        : color == GREEN ? Ui.Verdict.OK
                        : color == RED ? Ui.Verdict.ERROR : Ui.Verdict.WARN);
        boolean unsupported = blocked && gpu != Gpu.Probe.FAILED;
        if (unsupported) sayWhatChanged();
        if (gpu == Gpu.Probe.NO_HOST || gpu == Gpu.Probe.REFUSED || gpu == Gpu.Probe.FAILED) {
            if (unsupported) text(body, getString(R.string.gpu_required_report), 14, GREY);
            else if (allowed && Device.current(this) == Device.PHONE)
                text(body, getString(R.string.gpu_camera_unavailable), 14, GREY);
            String detail = Gpu.probeDetail(this, gpu);
            text(body, detail, 14, GREY);
            Button copy = button(body, getString(R.string.gpu_copy), null);
            copy.setOnClickListener(v -> {
                getSystemService(ClipboardManager.class).setPrimaryClip(
                        ClipData.newPlainText(getString(R.string.gpu_title), detail));
                copy.setText(R.string.phantom_copied);
            });
        }
        if (gpu == Gpu.Probe.FAILED) {
            View.OnClickListener retry = v -> {
                gpu = null;
                render();
            };
            if (allowed) button(body, getString(R.string.retry), retry);
            else {
                next.setText(R.string.retry);
                next.setOnClickListener(retry);
            }
        }
        if (blocked) {
            offerCancelDownload();
            offerCpu();
            if (unsupported) next.setEnabled(false);
        } else if (bootRefused() && Kernel.hasFirmware(this)) {
            next.setText(words(getText(R.string.first_boot_start)));
            next.setOnClickListener(v -> {
                startActivity(new Intent(this, HomeActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                                | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                finish();
            });
            // The check runs without a display. Keep a way out if full boots keep failing.
            if (!allowed) offerCpu();
        }
    }

    private void background() {
        title.setText(words(getText(R.string.background_title)));
        text(body, getString(R.string.background_body), 16, WHITE);

        Setup.Phantom p = Setup.phantom(this);
        shownPhantom = p;
        switch (p) {
            case NONE: item(R.string.phantom_item, getString(R.string.phantom_not_needed), GREEN); break;
            case OFF: item(R.string.phantom_item, getString(R.string.phantom_off), GREEN); break;
            case ADB: item(R.string.phantom_item, getString(R.string.phantom_adb_confirmed), GREEN); break;
            case ON: item(R.string.phantom_item, getString(R.string.phantom_on), RED); break;
        }
        PhantomGuide guide = PhantomGuide.of(p == Setup.Phantom.ON, Setup.developerOptions(this), Build.VERSION.SDK_INT);
        shownGuide = guide;
        if (guide.steps()) {
            boolean step1 = guide.showStep1();
            text(body, getString(R.string.phantom_steps), 15, WHITE);
            item(R.string.phantom_step1, getString(step1 ? R.string.phantom_step_skip : R.string.phantom_step_done),
                    step1 ? BLUE : GREEN, step1 ? Ui.Verdict.INFO : Ui.Verdict.OK);
            if (step1) {
                text(body, getText(R.string.phantom_how_devoptions), 15, WHITE);
                button(body, getString(R.string.phantom_open_about), v -> open(Settings.ACTION_DEVICE_INFO_SETTINGS, "build_number"));
            }
            item(R.string.phantom_step2, getString(R.string.phantom_step_next), AMBER);
            if (guide.showStep2()) {
                text(body, getText(R.string.phantom_how_settings), 15, WHITE);
                button(body, getString(R.string.phantom_open_devoptions),
                        v -> open(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, "disable_phantom_process_monitor"));
            }
            if (!phantomCommands)
                button(body, getString(R.string.phantom_other_way), v -> {
                    phantomCommands = true;
                    render();
                    scroll.post(() -> scroll.smoothScrollBy(0, dp(240)));  // the commands are below
                });
        }
        if (guide.commands(phantomCommands)) {
            text(body, getString(guide.steps() ? R.string.phantom_how_adb_fallback : R.string.phantom_how_adb), 15, WHITE);
            String maker = Build.MANUFACTURER.toLowerCase(Locale.ROOT);
            if (maker.contains("xiaomi") || maker.contains("redmi") || maker.contains("poco"))
                text(body, getText(R.string.phantom_adb_xiaomi), 15, AMBER);
            code(Setup.PHANTOM_ADB_COMMANDS);
            LinearLayout row = new LinearLayout(this);
            Button copy = button(row, getString(R.string.phantom_copy), null);
            copy.setOnClickListener(v -> {
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("adb", Setup.PHANTOM_ADB_COMMANDS));
                copy.setText(R.string.phantom_copied);
            });
            body.addView(row);
            // Android 12: the monitor flag cannot distinguish a stock cap from one raised via
            // device_config, so the user checks and tells. From 13 on the commands turn the flag
            // off, and this page turns green by itself.
            if (guide.takesWord()) {
                text(body, getString(R.string.phantom_adb_verify, getString(R.string.phantom_did_adb)), 15, WHITE);
                code("adb shell \"dumpsys activity settings | grep max_phantom_processes\"");
                button(body, getString(R.string.phantom_did_adb), v -> {
                    Setup.phantomLiftedWithAdb(this);
                    render();
                });
                text(body, getString(R.string.phantom_adb_note), 13, GREY);
            }
        }

        boolean battery = Setup.batteryUnrestricted(this);
        item(R.string.battery_item, getString(battery ? R.string.battery_off : R.string.battery_on), battery ? GREEN : AMBER);
        if (!battery)
            button(body, getString(R.string.battery_allow), v -> {
                try {
                    startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName())));
                } catch (RuntimeException e) {
                    open(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                }
            });
        String vendor = Build.MANUFACTURER.toLowerCase(Locale.ROOT);
        for (String m : new String[] {"xiaomi", "redmi", "huawei", "honor", "oppo", "vivo", "realme", "oneplus", "meizu"})
            if (vendor.contains(m)) {
                text(body, getString(R.string.vendor_hint), 13, GREY);
                break;
            }
        next.setEnabled(p != Setup.Phantom.ON);
    }

    /**
     * The guest memory limit, decided before the firmware download so the first start
     * already runs under it. The same control as the home screen's card and Settings,
     * over the same preference: the current setting (the default, 3 GB on a Flip 2,
     * where none was chosen) stands already chosen, so Next alone keeps it, and the
     * slider, the typed entry and Auto all work here. Nothing blocks Next: even an
     * invalid typed entry only falls back to the saved figure. Next confirms the
     * figure as an explicit choice and, where a download is what comes next, asks
     * before starting it (memoryNext).
     */
    private void memoryLimitStep() {
        title.setText(words(getText(R.string.guest_memory_title)));
        text(body, getText(R.string.setup_memory_body), 16, WHITE);
        LinearLayout card = ui.card(body, null);
        memoryLimit = new GuestMemoryLimitControl(this, 16);
        ui.addGroupItem(card, memoryLimit.view());
        next.setOnClickListener(v -> memoryNext());
        // A guest can be running when the guide is opened again later; the control's
        // own note says a change then applies at the next start. Checking is not
        // main-thread work, so it is asked aside and the note follows when it answers.
        final GuestMemoryLimitControl control = memoryLimit;
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            boolean running = Kernel.isRunning(app);
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed() && memoryLimit == control)
                    control.refresh(running);
            });
        }, "memory limit running").start();
    }

    /**
     * Next on the memory step: the limit as it stands (Auto included) is saved
     * as an explicit choice, then what comes next depends on the firmware.
     * Installed, already downloaded, or a download already running: straight
     * to the firmware step, no dialog. Not enough room: also straight there,
     * where the step itself says how much is free and how much is needed, and
     * no dialog is offered for a download that cannot start. Otherwise a
     * dialog asks before the download starts, with the connection count to
     * choose in it; on mobile data or metered Wi-Fi the dialog still opens,
     * showing the connection and why starting is stopped there. Cancelling
     * it leaves the guide on this step.
     */
    private void memoryNext() {
        if (memoryLimit != null) memoryLimit.confirmCurrent();
        if (Kernel.hasFirmware(this) || FirmwareDownload.downloaded(this)
                || DownloadService.running() || !Setup.storageOk(this)) {
            go(Step.FIRMWARE);
            return;
        }
        confirmDownload();
    }

    /**
     * The download asked about before it starts, from the memory step: how much
     * comes down, the connection and whether it may start (unmetered Wi-Fi
     * only, downloadConnection), and the parallel
     * connection count (the same preference Settings and the firmware step
     * choose, FirmwareConnectionChooser) as radio rows standing at the saved
     * choice. The chosen count is saved only where the download is started,
     * before it starts, so the download runs with it; cancelling saves
     * nothing and stays on the memory step.
     */
    private void confirmDownload() {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(24), dp(8), dp(24), dp(4));
        String total = Setup.bytes(FirmwareDownload.total(this));
        long have = FirmwareDownload.have(this);
        text(content, have > 0
                ? getString(R.string.setup_download_confirm_detail_resume,
                        Setup.bytes(have), total)
                : getString(R.string.setup_download_confirm_detail, total), 15, WHITE);
        // The connection as it stands, and whether it may start the download:
        // kept current while the dialog stands (below), so connecting to
        // unmetered Wi-Fi with the dialog open enables starting in place.
        TextView connection = text(content, downloadConnectionText(), 15,
                canStartDownload() ? GREY : AMBER);
        connection.setPadding(0, dp(8), 0, 0);
        TextView connectionsLabel = text(content,
                getString(R.string.settings_download_connections), 15, WHITE);
        connectionsLabel.setTypeface(Typeface.DEFAULT_BOLD);
        connectionsLabel.setPadding(0, dp(16), 0, dp(4));
        RadioGroup connections = new RadioGroup(this);
        connections.setOrientation(LinearLayout.VERTICAL);
        int current = FirmwareConnectionChooser.get(this);
        int[] choices = FirmwareConnections.CHOICES;
        int[] ids = new int[choices.length];
        for (int i = 0; i < choices.length; i++) {
            MaterialRadioButton choice = new MaterialRadioButton(this);
            choice.setId(View.generateViewId());
            ids[i] = choice.getId();
            choice.setText(FirmwareConnectionChooser.label(this, choices[i]));
            choice.setTextColor(WHITE);
            choice.setMinHeight(dp(48));
            connections.addView(choice);
            if (choices[i] == current) connections.check(ids[i]);
        }
        content.addView(connections);
        TextView help = text(content,
                getString(R.string.settings_download_connections_help), 13, GREY);
        help.setPadding(0, dp(8), 0, 0);
        Dialogs.Modal dialog = Dialogs.builder(this)
                .setTitle(R.string.setup_download_confirm_title)
                .setView(content)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(have > 0 ? R.string.firmware_resume : R.string.firmware_download,
                        null)
                .create();
        // While the dialog stands, the connection line and the start button
        // follow the connection: on mobile data or metered Wi-Fi the button
        // stands disabled with the reason above it, and joining unmetered
        // Wi-Fi enables it without leaving the dialog.
        Runnable[] poll = new Runnable[1];
        poll[0] = () -> {
            if (!dialog.isShowing()) return;
            boolean can = canStartDownload();
            connection.setText(downloadConnectionText());
            connection.setTextColor(can ? GREY : AMBER);
            Button start = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE);
            if (start != null) {
                start.setEnabled(can);
                start.setAlpha(can ? 1 : 0.4f);
            }
            main.postDelayed(poll[0], 500);
        };
        dialog.setOnDismissListener(d -> main.removeCallbacks(poll[0]));
        dialog.setOnShowListener(d -> {
            // The start button's own listener, so a connection that turned
            // metered since the last poll keeps the dialog (and its reason)
            // instead of dismissing into a download that must not start.
            Button start = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE);
            if (start != null) start.setOnClickListener(v -> {
                if (!canStartDownload()) {
                    main.removeCallbacks(poll[0]);
                    poll[0].run();
                    return;
                }
                int picked = current;
                for (int i = 0; i < ids.length; i++)
                    if (ids[i] == connections.getCheckedRadioButtonId())
                        picked = choices[i];
                // Asked again at the start, as the state may have moved while
                // the dialog stood: where the download can no longer start,
                // the firmware step says why.
                if (Kernel.hasFirmware(this) || FirmwareDownload.downloaded(this)
                        || DownloadService.running() || !Setup.storageOk(this)) {
                    dialog.dismiss();
                    go(Step.FIRMWARE);
                    return;
                }
                if (!canStartDownload()) {
                    main.removeCallbacks(poll[0]);
                    poll[0].run();
                    return;
                }
                FirmwareConnectionChooser.set(this, picked);
                if (!startDownload()) {  // turned metered at the last moment
                    main.removeCallbacks(poll[0]);
                    poll[0].run();
                    return;
                }
                dialog.dismiss();
                go(Step.FIRMWARE);
            });
            poll[0].run();
        });
        dialog.show();
    }

    // The connection judgment is DownloadService's, shared with the home
    // screen's resume entry: unmetered Wi-Fi only, mobile data never.
    private DownloadService.Connection downloadConnection() {
        return DownloadService.connection(this);
    }

    private boolean canStartDownload() {
        return DownloadService.canStartDownload(this);
    }

    /** The connection and whether it may start the download, in one line. */
    private String downloadConnectionText() {
        return DownloadService.connectionText(this);
    }

    /** A download stands unfinished: some of it here, or paused or failed. */
    private boolean downloadStands() {
        FirmwareDownload.Phase phase = FirmwareDownload.status.phase;
        return FirmwareDownload.have(this) > 0
                || phase == FirmwareDownload.Phase.PAUSED
                || phase == FirmwareDownload.Phase.FAILED;
    }

    /**
     * Starts (or resumes) the firmware download, from the firmware step's
     * button and the memory step's dialog alike, under the same connection
     * judgment: where it may not start, nothing is started and false says so,
     * for the caller to show the reason. The notification permission is asked
     * for the same way from both, and the download starts either way.
     */
    private boolean startDownload() {
        // Already under way (a double tap, or resumed from the home screen
        // beside the guide): nothing is started twice, and the step simply
        // shows the download as it stands.
        if (DownloadService.running()) {
            main.postDelayed(this::render, 100);
            return true;
        }
        if (!canStartDownload()) return false;
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 1);
        // Connecting first, so a start the system refuses leaves its failure
        // standing in the status instead of being overwritten by this.
        FirmwareDownload.status.phase = FirmwareDownload.Phase.CONNECTING;
        // The last install's failure is acted on now: do not show it beside the download.
        FirmwareInstall.status.phase = FirmwareInstall.Phase.IDLE;
        DownloadService.start(this);
        main.postDelayed(this::render, 100);
        return true;
    }

    /** What the firmware step looks like, other than its numbers: rebuilt when this changes. */
    private String firmwareShape() {
        FirmwareDownload.Status s = FirmwareDownload.status;
        return Kernel.hasFirmware(this) + "/" + FirmwareDownload.downloaded(this) + "/" + DownloadService.running()
                + "/" + (s.phase == FirmwareDownload.Phase.FAILED) + "/" + DownloadService.installing()
                + "/" + FirmwareInstall.status.phase + "/" + DownloadService.localRunning()
                + "/" + (FirmwareDownload.have(this) == 0) + "/" + hasStaging()
                // The connection too, so joining unmetered Wi-Fi (or leaving
                // it) redraws the step's connection line and start button.
                + "/" + downloadConnection();
    }

    private boolean hasStaging() {
        return !DownloadService.running() && !Kernel.hasFirmware(this) && FirmwareStaging.exists(Kernel.home(this));
    }

    private void offerCleanup() {
        shownStaging = hasStaging();
        if (!shownStaging) return;
        Device device = Device.current(this);
        button(body, getString(R.string.staging_clean), v -> Dialogs.builder(this)
                .setTitle(getString(R.string.staging_title, device.name))
                .setMessage(words(getText(R.string.staging_detail)))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.staging_clean, (dialog, which) -> {
                    if (device == Device.current(this) && hasStaging()) DownloadService.clean(this, device);
                    render();  // show the pending request immediately, before the service starts
                }).show());
    }

    /** The install's step, in words (the notification shows it too). */
    static String installStep(android.content.Context c) {
        String step = FirmwareInstall.stepName();
        if (step == null) return c.getString(R.string.install_starting);
        switch (step) {
            case "system": return c.getString(R.string.install_system);
            case "cryptex": return c.getString(R.string.install_cryptex);
            case "cache": return c.getString(R.string.install_cache);
            case "registry": return c.getString(R.string.install_registry);
            default: return c.getString(R.string.install_data);
        }
    }

    private void firmware() {
        title.setText(words(getText(R.string.firmware_title)));
        firmwareShape = firmwareShape();
        if (Kernel.hasFirmware(this)) {
            item(R.string.firmware_title, getString(R.string.firmware_installed), GREEN);
            return;
        }
        next.setEnabled(false);
        String total = Setup.bytes(FirmwareDownload.total(this));
        Device device = Device.current(this);
        text(body, getString(R.string.firmware_body, device.version, device.build, device.name, total, device.system), 16, WHITE);
        offerCleanup();
        if (DownloadService.localRunning()) {
            text(body, getString(R.string.local_install), 15, WHITE);
            progress = ui.progress(body, dp(20));
            progressText = text(body, "", 15, WHITE);
            progressDetail = text(body, "", 14, GREY);
            Button cancel = button(body, getString(R.string.local_cancel), null);
            cancel.setOnClickListener(v -> {
                cancel.setEnabled(false);
                cancel.setAlpha(0.4f);
                DownloadService.pause(this);
                main.postDelayed(() -> {
                    if (DownloadService.localRunning()) {
                        cancel.setEnabled(true);
                        cancel.setAlpha(1);
                    }
                }, 3000);
            });
            text(body, getText(R.string.install_body), 14, GREY);
            button(body, getString(R.string.firmware_back_home), v -> goHome());
            updateProgress();
            return;
        }
        if (!DownloadService.running() && FirmwareInstall.status.phase == FirmwareInstall.Phase.FAILED)
            text(body, FirmwareInstall.status.error, 15, RED);
        if (!DownloadService.running() && !FirmwareDownload.downloaded(this)
                && FirmwareDownload.have(this) == 0 && Setup.storageOkLocal(this)) {
            button(body, getString(R.string.local_open), v -> {
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
                pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivityForResult(pick, 42);
            });
            text(body, getString(R.string.local_hint), 14, GREY);
        }
        if (DownloadService.installing() || FirmwareDownload.downloaded(this)) {
            // Downloaded: made into the root on this device (FirmwareInstall), which takes minutes.
            item(R.string.firmware_title, getString(R.string.firmware_downloaded), GREEN);
            text(body, getString(R.string.install_body), 15, WHITE);
            if (DownloadService.installing() || DownloadService.running()) {
                progress = ui.progress(body, dp(20));
                progressText = text(body, "", 15, WHITE);
                progressDetail = text(body, "", 14, GREY);
                // install_body above already says the app may be left; this
                // is the way to the home screen, where the same progress
                // stands. The install itself goes on in DownloadService.
                button(body, getString(R.string.firmware_back_home), v -> goHome());
                updateProgress();
            } else {
                Button prepare = button(body, getString(R.string.install_start), null);
                prepare.setOnClickListener(v -> {
                    prepare.setEnabled(false);
                    prepare.setAlpha(0.4f);
                    DownloadService.start(this);
                    FirmwareInstall.status.phase = FirmwareInstall.Phase.RUNNING;
                    main.postDelayed(this::render, 100);
                });
                button(body, getString(R.string.firmware_delete), v -> confirmDeleteDownload());
                button(body, getString(R.string.firmware_back_home), v -> goHome());
            }
            return;
        }
        boolean running = DownloadService.running();
        // The connection and whether it may start the download, the same line
        // the memory step's dialog shows; the shape carries it, so it follows
        // a network change while the step stands.
        if (!running)
            text(body, downloadConnectionText(), 15, canStartDownload() ? GREY : AMBER);

        progress = ui.progress(body, dp(20));
        progressText = text(body, "", 15, WHITE);
        progressDetail = text(body, "", 14, GREY);
        updateProgress();
        LinearLayout connections = ui.card(body, null);
        ui.row(connections, getString(R.string.settings_download_connections),
                FirmwareConnectionChooser.label(this, FirmwareConnectionChooser.get(this)),
                v -> FirmwareConnectionChooser.show(this, ui, this::render));
        ui.footer(connections, getString(R.string.settings_download_connections_help));

        if (running) {
            Button pause = button(body, getString(R.string.firmware_pause), null);
            pause.setOnClickListener(v -> {
                // The pause takes a moment to reach the worker: the button
                // says so at once, and the shape change re-renders the step
                // with Resume when it has landed.
                pause.setText(R.string.firmware_pausing);
                pause.setEnabled(false);
                pause.setAlpha(0.4f);
                DownloadService.pause(this);
                main.postDelayed(() -> {
                    if (DownloadService.running() && !DownloadService.installing()) {
                        pause.setText(R.string.firmware_pause);
                        pause.setEnabled(true);
                        pause.setAlpha(1);
                    }
                }, 3000);
            });
            text(body, getText(R.string.firmware_background_note), 14, GREY);
            button(body, getString(R.string.firmware_back_home), v -> goHome());
            return;
        }
        boolean started = FirmwareDownload.have(this) > 0;
        if (!Setup.storageOk(this)) {
            text(body, getString(R.string.device_storage_low, Setup.bytes(Setup.freeStorage(this)),
                    Setup.bytes(Setup.storageNeeded(this))), 15, RED);
            button(body, getString(R.string.retry), v -> render());
        } else {
            // The same judgment as the memory step's dialog: on mobile data or
            // metered Wi-Fi the button stands disabled, with the reason in the
            // connection line above, until unmetered Wi-Fi is joined.
            Button download = button(body,
                    getString(started ? R.string.firmware_resume : R.string.firmware_download),
                    null);
            download.setOnClickListener(v -> {
                download.setEnabled(false);
                download.setAlpha(0.4f);
                if (!startDownload()) render();  // turned metered: say why
            });
            download.setEnabled(canStartDownload());
            download.setAlpha(download.isEnabled() ? 1 : 0.4f);
        }
        // Whatever the room: where it is too little, this is what frees it.
        if (started) button(body, getString(R.string.firmware_cancel), v -> cancelDownload());
        // Paused, failed or not begun: the home screen is a step away too,
        // and its resume entry stands there beside this one.
        button(body, getString(R.string.firmware_back_home), v -> goHome());
    }

    /**
     * Deletes a finished download instead of installing it, once the user says
     * so: the whole firmware would have to come down again. Not while anything
     * runs, and only while it is still the downloaded firmware the dialog named.
     */
    private void confirmDeleteDownload() {
        Dialogs.danger(Dialogs.builder(this)
                .setTitle(getString(R.string.firmware_delete))
                .setMessage(getString(R.string.firmware_delete_detail,
                        Setup.bytes(FirmwareDownload.total(this))))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.firmware_cancel_confirm, (dialog, which) -> {
                    if (!DownloadService.running() && FirmwareDownload.downloaded(this))
                        FirmwareDownload.delete(this);
                    render();
                })
                .show());
    }

    /**
     * Gives up a paused or failed download: what has come so far is deleted, once the user says
     * so, and the download starts from nothing next time. Not while it runs: pause it first.
     */
    private void cancelDownload() {
        Dialogs.danger(Dialogs.builder(this)
                .setTitle(getString(R.string.firmware_cancel))
                .setMessage(getString(R.string.firmware_cancel_detail, Setup.bytes(FirmwareDownload.have(this))))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.firmware_cancel_confirm, (dialog, which) -> {
                    if (!DownloadService.running()) FirmwareDownload.delete(this);
                    render();
                })
                .show());
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == 42 && result == RESULT_OK && data != null && data.getData() != null
                && !DownloadService.running() && !Kernel.hasFirmware(this)
                && !FirmwareDownload.downloaded(this) && FirmwareDownload.have(this) == 0
                && Setup.storageOkLocal(this)) {
            DownloadService.startLocal(this, data.getData());
            main.postDelayed(this::render, 100);
        }
    }

    private void updateProgress() {
        if (progress == null) return;
        if (DownloadService.installing() || FirmwareDownload.downloaded(this) || DownloadService.localRunning()) {
            FirmwareInstall.Status i = FirmwareInstall.status;
            boolean on = DownloadService.installing();
            int permille = on ? (int) (i.done * 1000 / FirmwareInstall.total()) : 0;
            progress.setProgress(permille);
            progressText.setText(on ? installStep(this) + " · " + permille / 10 + " %" : "");
            progressDetail.setText(on ? FirmwareInstall.progressDetail(this) : "");
            progressDetail.setTextColor(GREY);
            return;
        }
        FirmwareDownload.Status s = FirmwareDownload.status;
        boolean running = DownloadService.running();
        long done = running ? s.done : FirmwareDownload.have(this);
        progress.setProgress((int) (done * 1000 / FirmwareDownload.total(this)));
        progressText.setText(getString(R.string.firmware_progress, Setup.bytes(done), Setup.bytes(FirmwareDownload.total(this))));
        String detail = "";
        int color = GREY;
        switch (s.phase) {
            case CONNECTING: detail = getString(R.string.firmware_connecting); break;
            case DOWNLOADING:
                if (s.speed > 0) detail = getString(R.string.firmware_speed, Setup.bytes((long) s.speed),
                        Setup.duration(this, s.etaSeconds >= 0 ? s.etaSeconds
                                : (long) ((FirmwareDownload.total(this) - done) / s.speed)));
                if (s.connectionLimit > 0)
                    detail += (detail.isEmpty() ? "" : " · ") + getString(
                            R.string.firmware_connections_active, s.activeConnections, s.connectionLimit);
                break;
            case RECONNECTING:
                detail = getString(R.string.firmware_reconnecting)
                        + (s.retryIn > 0 ? " " + getString(R.string.firmware_waiting, s.retryIn) : "");
                color = AMBER;
                break;
            case WAITING: detail = getString(R.string.firmware_waiting, s.retryIn); color = AMBER; break;
            case VERIFYING: detail = getString(R.string.firmware_verifying); break;
            case PAUSED:
                detail = getString(s.meteredPaused ? R.string.firmware_paused_metered : R.string.firmware_paused);
                if (s.meteredPaused) color = AMBER;
                break;
            case FAILED:
                detail = getString(R.string.firmware_error, s.noSpace ? getString(R.string.firmware_no_space) : s.error);
                color = RED;
                break;
            default: break;
        }
        progressDetail.setText(words(detail));
        progressDetail.setTextColor(color);
    }

    private void firstBoot() {
        title.setText(words(getText(R.string.first_boot_title)));
        boolean mac = Device.current(this) == Device.MAC;
        text(body, getText(mac ? R.string.first_boot_body_mac : R.string.first_boot_body), 16, WHITE);
        boolean firmware = Kernel.hasFirmware(this);
        if (!firmware) text(body, getString(R.string.first_boot_no_firmware), 15, RED);
        next.setText(words(getText(R.string.first_boot_start)));
        next.setEnabled(firmware);
        next.setOnClickListener(v -> {
            Setup.markDone(this);
            startActivity(new Intent(this, HomeActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                                | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            finish();
        });
    }

    // ---- views ----

    private void open(String action) {
        open(action, null);
    }

    /**
     * @param key the entry that AOSP's Settings scrolls to and highlights, or null. Not a public
     *            API: a Settings app that does not know the key opens the page at its top.
     */
    private void open(String action, String key) {
        try {
            Intent page = new Intent(action);
            if (key != null) page.putExtra(":settings:fragment_args_key", key);
            startActivity(page);
        } catch (RuntimeException e) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    private int dp(float v) {
        return ui.dp(v);
    }

    private LinearLayout.LayoutParams wrap(int top) {
        return ui.wrap(top);
    }

    /** The guide's words, for the device the app is now (Device.words). */
    private CharSequence words(CharSequence s) {
        return ui.words(s);
    }

    private TextView text(LinearLayout parent, CharSequence s, float sp, int color) {
        TextView t = ui.text(parent, s, sp, color, parent == body ? dp(12) : 0);
        return t;
    }

    /** A line of the checks: a mark in the colour of the verdict, what was checked, the finding. */
    private void item(int label, String finding, int color) {
        ui.check(body, getText(label), finding, color);
    }

    /** As {@link #item(int, String, int)}, with the verdict named so the mark never follows colour. */
    private void item(int label, String finding, int color, Ui.Verdict verdict) {
        ui.check(body, getText(label), finding, color, verdict);
    }

    private void code(String s) {
        ui.code(body, s);
    }

    private Button button(LinearLayout parent, String label, View.OnClickListener click) {
        return ui.button(parent, label, click);
    }

    private void primary(Button b) {
        ui.primary(b);
    }

    private void flat(Button b) {
        ui.flat(b);
    }
}
