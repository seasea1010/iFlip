// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.net.Uri;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.widget.Toast;

import java.io.IOException;

/**
 * The firmware's download (FirmwareDownload) and then its install (FirmwareInstall), in the
 * foreground with a notification, so that they go on while the user is elsewhere and the
 * screen is off: they take a while. Neither the guide nor the home screen owns the work:
 * both only read its status and ask for a start or a pause, so leaving either screen —
 * the guide for the home screen included — never stops it.
 */
public final class DownloadService extends Service {
    static final String START = "dev.seasea.iflip.download.START", PAUSE = "dev.seasea.iflip.download.PAUSE";
    private static final String CLEAN = "dev.seasea.iflip.download.CLEAN";
    private static final String CHANNEL = "download";
    private static final int NOTIFICATION = 1;

    // Written on the main thread, read from the guide, Home and the worker: volatile.
    private static volatile FirmwareDownload running;  // also while the install runs
    private static volatile FirmwareInstall installing;
    private static volatile boolean localRun;
    private static volatile boolean cancelled;
    private static volatile boolean cleaning;
    // A request sent from the guide, before onStartCommand has been dispatched.
    private static volatile long cleanupRequestedUntil;
    static boolean cleaning() {
        return cleaning || android.os.SystemClock.uptimeMillis() < cleanupRequestedUntil;
    }
    static void clean(Context c, Device device) {
        if (running != null || cleaning()) return;
        cleanupRequestedUntil = android.os.SystemClock.uptimeMillis() + 2000;
        try {
            if (c.startService(new Intent(c, DownloadService.class).setAction(CLEAN)
                    .putExtra("model", device.model)) != null) return;
        } catch (RuntimeException e) {
            Log.w("iFlip", "Could not request unfinished install cleanup", e);
        }
        cleanupRequestedUntil = 0;
        Toast.makeText(c, R.string.staging_failed, Toast.LENGTH_LONG).show();
    }
    static boolean localRunning() { return localRun; }

    private static void toast(Context c, String text) {
        Context app = c.getApplicationContext();
        new Handler(Looper.getMainLooper()).post(
                () -> Toast.makeText(app, text, Toast.LENGTH_LONG).show());
    }

    private static String reason(Throwable e) {
        String message = e.getMessage();
        return message != null && !message.isEmpty() ? message : e.toString();
    }

    /**
     * Sends one start request. A refusal (background-start limits and the
     * like) is told to the user and left in the status the guide reads,
     * never thrown into the guide's click handler or lost in the log.
     */
    private static boolean request(Context c, Intent intent, String what) {
        try {
            if (c.startService(intent) != null) return true;
            throw new IllegalStateException("service not found");
        } catch (RuntimeException e) {
            Log.e("iFlip", "could not " + what + " the firmware download service", e);
            toast(c, c.getString(R.string.firmware_error, reason(e)));
            return false;
        }
    }

    // Started from the guide on screen, so a plain start is allowed; the service then puts itself
    // in the foreground, and a phone that refuses that leaves no foreground owed (see onStartCommand).
    static void startLocal(Context c, Uri uri) {
        if (!request(c, new Intent(c, DownloadService.class).setAction(START).setData(uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "start")) {
            FirmwareInstall.status.error = c.getString(R.string.install_failed, "service not started");
            FirmwareInstall.status.phase = FirmwareInstall.Phase.FAILED;
        }
    }
    private final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    static void start(Context c) {
        // Already running (a double tap, or the guide and the home screen both
        // asking): the one worker goes on, and no second start is sent. A start
        // sent before onStartCommand has run is likewise folded into that
        // worker there, so a download is never begun twice.
        if (running != null) return;
        if (!request(c, new Intent(c, DownloadService.class).setAction(START), "start")) {
            FirmwareDownload.status.error = "service not started";
            FirmwareDownload.status.noSpace = false;
            FirmwareDownload.status.phase = FirmwareDownload.Phase.FAILED;
        }
    }

    static void pause(Context c) {
        // No status change: the download may well still be running, and the
        // toast says the pause did not reach it.
        request(c, new Intent(c, DownloadService.class).setAction(PAUSE), "pause");
    }

    static boolean running() {
        return running != null;
    }

    static boolean installing() {
        return installing != null;
    }

    /** The connection a download would start over, as the guide and the home screen judge it. */
    enum Connection { READY, METERED_WIFI, CELLULAR, OTHER, OFFLINE }

    /**
     * Whether the download may start over the connection as it stands, and if
     * not, why: unmetered Wi-Fi only. Mobile data never starts it, however the
     * plan is marked, and neither does metered Wi-Fi — tethering included —
     * nor any other transport, nor no internet at all. Metered is judged both
     * ways Android reports it (isActiveNetworkMetered, which follows the
     * user's own metered marking, and the NOT_METERED capability), so a
     * tethered network marked either way is stopped. A connection that cannot
     * be read is treated as offline: where the cost is the user's data, not
     * knowing is not permission. This gates starting only; a download already
     * running is the worker's, and is not paused by a network change here.
     * One judgment for every screen that offers a start, so resuming from the
     * home screen is stopped on mobile data exactly as in the guide.
     */
    static Connection connection(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        Network network = cm == null ? null : cm.getActiveNetwork();
        NetworkCapabilities caps = network == null ? null : cm.getNetworkCapabilities(network);
        if (caps == null
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
            return Connection.OFFLINE;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
            return Connection.CELLULAR;
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
            return Connection.OTHER;
        boolean metered = cm.isActiveNetworkMetered()
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        return metered ? Connection.METERED_WIFI : Connection.READY;
    }

    static boolean canStartDownload(Context c) {
        return connection(c) == Connection.READY;
    }

    /** The connection and whether it may start the download, in one line. */
    static String connectionText(Context c) {
        switch (connection(c)) {
            case READY: return c.getString(R.string.firmware_connection_ready);
            case METERED_WIFI: return c.getString(R.string.firmware_connection_metered_wifi);
            case CELLULAR: return c.getString(R.string.firmware_connection_cellular);
            case OTHER: return c.getString(R.string.firmware_connection_other);
            default: return c.getString(R.string.firmware_connection_offline);
        }
    }

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (PAUSE.equals(action)) {
            if (cleaning) return START_NOT_STICKY;
            if (localRun) { cancelled = true; if (installing != null) installing.stop(); return START_NOT_STICKY; }
            if (installing != null) return START_NOT_STICKY;  // it would start over: it goes on
            if (running != null) running.stop();
            else stopSelf(startId);
            return START_NOT_STICKY;
        }
        final Uri local = intent == null ? null : intent.getData();
        final boolean cleanup = CLEAN.equals(action);
        if (cleanup) cleanupRequestedUntil = 0;
        // The first foreground notification is built before the worker starts.
        if (running == null) {
            cleaning = cleanup;
            localRun = !cleanup && local != null;
        }
        try {
            // Name the manifest's type: some Android 17 phones take a foreground service started
            // without one as of type "none" and refuse it (InvalidForegroundServiceTypeException).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else
                startForeground(NOTIFICATION, notification());
        } catch (RuntimeException e) {
            // Refused all the same: rather than the app ending, the work goes on as a plain
            // service, so best with iFlip open.
            Log.w("iFlip", "firmware download: not let into the foreground", e);
        }
        if (running != null) return START_NOT_STICKY;
        final FirmwareDownload d;
        try {
            d = new FirmwareDownload(this);
            running = d;
            cancelled = false;
            wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iFlip:download");
            wake.acquire();
            wifi = getSystemService(WifiManager.class).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "iFlip:download");
            if (local == null && !cleanup) wifi.acquire();
        } catch (Throwable e) {
            // Nothing is running, whatever the guide was told: say so in the
            // status it reads and do not leave the slot claimed.
            fail(cleanup, local, e);
            running = null;
            installing = null;
            localRun = false;
            cleaning = false;
            releaseLocks();
            stopForeground(STOP_FOREGROUND_REMOVE);
            getSystemService(NotificationManager.class).cancel(NOTIFICATION);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        new Thread(() -> {
            try {
                if (cleanup) {
                    int notice = clearStaging(intent.getStringExtra("model"));
                    main.post(() -> Toast.makeText(this, notice, Toast.LENGTH_LONG).show());
                } else if (local != null) {
                    installing = new FirmwareInstall(this, local);
                    if (!cancelled && !Kernel.hasFirmware(this)) installing.run();
                } else {
                    if (!FirmwareDownload.downloaded(this)) d.run();
                    else FirmwareDownload.status.phase = FirmwareDownload.Phase.DONE;
                    if (!cancelled && FirmwareDownload.status.phase == FirmwareDownload.Phase.DONE && !Kernel.hasFirmware(this)) {
                        installing = new FirmwareInstall(this);
                        if (!cancelled) installing.run();
                    }
                }
            } catch (Throwable e) {
                // An uncaught worker exception used to end the process with
                // the guide still showing progress. It is a failed download
                // or install, with the reason where the guide reads it.
                fail(cleanup, local, e);
            } finally {
                main.post(() -> {
                    main.removeCallbacks(update);
                    running = null;
                    installing = null;
                    localRun = false;
                    cleaning = false;
                    releaseLocks();
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    // Refused the foreground, the progress was a plain notification: remove it too.
                    getSystemService(NotificationManager.class).cancel(NOTIFICATION);
                    // A download paused by a metered turn keeps its reason where the
                    // user can see it, until they resume it by hand on unmetered Wi-Fi.
                    if (!cleanup && local == null && FirmwareDownload.status.meteredPaused
                            && FirmwareDownload.status.phase == FirmwareDownload.Phase.PAUSED)
                        getSystemService(NotificationManager.class)
                                .notify(NOTIFICATION, meteredNotification());
                    // Only this start: a newer request queued behind the
                    // worker must not be stopped by its cleanup.
                    stopSelf(startId);
                });
            }
        }, "firmware download").start();
        if (!cleanup) main.postDelayed(update, 1000);
        return START_NOT_STICKY;
    }

    /**
     * Records an unexpected failure in the status of the stage that was under
     * way (install where one had begun or a local file was chosen, download
     * otherwise), with its reason. Cleanup has no such status: its toast is
     * the report.
     */
    private void fail(boolean cleanup, Uri local, Throwable e) {
        Log.e("iFlip", "firmware download/install failed unexpectedly", e);
        if (cleanup) {
            main.post(() -> Toast.makeText(this, R.string.staging_failed, Toast.LENGTH_LONG).show());
        } else if (local != null || installing != null
                || FirmwareDownload.status.phase == FirmwareDownload.Phase.DONE) {
            FirmwareInstall.status.error = getString(R.string.install_failed, reason(e));
            FirmwareInstall.status.phase = FirmwareInstall.Phase.FAILED;
        } else {
            FirmwareDownload.status.error = reason(e);
            FirmwareDownload.status.noSpace = false;
            FirmwareDownload.status.phase = FirmwareDownload.Phase.FAILED;
        }
    }

    private void releaseLocks() {
        try {
            if (wake != null && wake.isHeld()) wake.release();
        } catch (RuntimeException ignored) { }
        try {
            if (wifi != null && wifi.isHeld()) wifi.release();
        } catch (RuntimeException ignored) { }
    }

    // Android 15+ limits background dataSync time. End the service promptly;
    // the worker retains completed download chunks and releases its locks in finally.
    @Override
    public void onTimeout(int startId, int fgsType) {
        cancelled = true;
        FirmwareDownload download = running;
        FirmwareInstall install = installing;
        main.removeCallbacks(update);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf(startId);
        if (install != null) install.stop();
        if (download != null) download.stop();
    }

    // 清理和安装共用服务的任务槽。确认后设备可能已改变，须在切换锁内重新核对。
    private int clearStaging(String model) {
        synchronized (Kernel.class) {
            Device device = Device.current(this);
            if (!device.model.equals(model) || Kernel.hasFirmware(this)) return R.string.staging_changed;
            try {
                FirmwareStaging.clear(device.home(this));
                return R.string.staging_cleared;
            } catch (IOException | RuntimeException e) {
                Log.w("iFlip", "Could not clean unfinished install", e);
                return R.string.staging_failed;
            }
        }
    }
    private final Runnable update = new Runnable() {
        @Override
        public void run() {
            if (running == null) return;
            getSystemService(NotificationManager.class).notify(NOTIFICATION, notification());
            main.postDelayed(this, 1000);
        }
    };

    /** Progress in permille, clamped: a stray count never shows past 100 %. */
    private static int permille(long done, long total) {
        if (total <= 0 || done <= 0) return 0;
        if (done >= total) return 1000;
        return (int) (done * 1000 / total);
    }

    private Notification notification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_LOW));
        FirmwareDownload.Status s = FirmwareDownload.status;
        boolean install = installing != null;
        String text;
        int permille;
        if (cleaning) {
            text = getString(R.string.staging_working);
            permille = 0;
        } else if (install) {
            FirmwareInstall.Status i = FirmwareInstall.status;
            permille = permille(i.done, FirmwareInstall.total());
            text = SetupActivity.installStep(this) + " · " + permille / 10 + " % · " + FirmwareInstall.progressDetail(this);
        } else if (localRun) {
            permille = 0;
            text = Device.current(this).words(getString(R.string.local_install)).toString();
        } else {
            permille = permille(s.done, FirmwareDownload.total(this));
            text = getString(R.string.firmware_progress, Setup.bytes(s.done), Setup.bytes(FirmwareDownload.total(this)));
            switch (s.phase) {
                case DOWNLOADING:
                    if (s.speed > 0)
                        text += " · " + getString(R.string.firmware_speed, Setup.bytes((long) s.speed),
                                Setup.duration(this, s.etaSeconds >= 0 ? s.etaSeconds
                                        : (long) ((FirmwareDownload.total(this) - s.done) / s.speed)));
                    break;
                case RECONNECTING:
                    text += " · " + getString(R.string.firmware_reconnecting);
                    if (s.retryIn > 0) text += " · " + getString(R.string.firmware_waiting, s.retryIn);
                    break;
                case WAITING:
                    text += " · " + getString(R.string.firmware_waiting, s.retryIn);
                    break;
                case CONNECTING:
                    text += " · " + getString(R.string.firmware_connecting);
                    break;
                case VERIFYING:
                    text += " · " + getString(R.string.firmware_verifying);
                    break;
                case PAUSED:
                    if (s.meteredPaused) text += " · " + getString(R.string.firmware_paused_metered);
                    break;
                default:
                    break;
            }
        }
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, SetupActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent pause = PendingIntent.getService(this, 1,
                new Intent(this, DownloadService.class).setAction(PAUSE), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(Device.current(this).words(getString(cleaning ? R.string.firmware_title
                        : install || localRun ? R.string.notification_title_install : R.string.notification_title)))
                .setContentText(text)
                .setProgress(1000, permille, cleaning)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open);
        if (!cleaning && (!install || localRun))
            b.addAction(new Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_launcher_monochrome),
                    getString(localRun ? R.string.local_cancel : R.string.firmware_pause), pause).build());
        return b.build();
    }

    /** The reason a metered turn paused the download, left standing after the service ends. */
    private Notification meteredNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_LOW));
        FirmwareDownload.Status s = FirmwareDownload.status;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, SetupActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(Device.current(this).words(getString(R.string.notification_title)))
                .setContentText(getString(R.string.firmware_progress, Setup.bytes(s.done),
                        Setup.bytes(FirmwareDownload.total(this)))
                        + " · " + getString(R.string.firmware_paused_metered))
                .setProgress(1000, permille(s.done, FirmwareDownload.total(this)), false)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
