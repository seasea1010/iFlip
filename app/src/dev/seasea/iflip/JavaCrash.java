// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The last uncaught Java/Kotlin-style exception in this app process, kept in a
 * plain file beside the other logs. It is deliberately not an ExitReport: that
 * record means the guest ended abnormally and drives HomeActivity's crashed
 * state and FlipProfile's automatic step-down, neither of which a host-side
 * crash should trigger. CrashReportActivity shows this text whole, with its
 * copy button, and deleting there removes the file.
 *
 * Nothing is sent anywhere. The write is synchronous (flushed and synced
 * before the previous handler runs) because the process is about to die.
 */
final class JavaCrash {
    private static final String TAG = "iFlip";
    private static final String NAME = "java-crash.txt";
    /** A stack trace is normally a few KiB; cap a pathological cause chain. */
    private static final int LIMIT = 512 * 1024;
    private static final AtomicBoolean INSTALLED = new AtomicBoolean();
    private static final AtomicBoolean RECORDING = new AtomicBoolean();

    private JavaCrash() { }

    private static File file(Context c) {
        return new File(c.getFilesDir(), NAME);
    }

    /** Installs the recording handler once, delegating to whatever was there. */
    static void install(Context context) {
        if (!INSTALLED.compareAndSet(false, true)) return;
        final Context app = context.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            // A crash inside recording must not recurse into recording again.
            if (RECORDING.compareAndSet(false, true)) {
                try {
                    record(app, thread, error);
                } catch (Throwable ignored) {
                    // The original crash matters more than its record.
                } finally {
                    RECORDING.set(false);
                }
            }
            if (previous != null) previous.uncaughtException(thread, error);
            else {
                // No platform handler to end the process: do not leave a
                // half-dead process behind with no window and no guest held.
                Log.e(TAG, "uncaught exception with no previous handler", error);
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        });
    }

    private static void record(Context app, Thread thread, Throwable error) throws IOException {
        StringWriter trace = new StringWriter();
        error.printStackTrace(new PrintWriter(trace));
        String text = "iFlip Java crash\n"
                + "iFlip " + UpdateCheck.currentVersion(app)
                + " / Android API " + Build.VERSION.SDK_INT + "\n"
                + java.time.Instant.now() + "\n"
                + "Thread: " + thread.getName() + " (" + thread.getId() + ")\n\n"
                + trace;
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > LIMIT) {
            byte[] cut = new byte[LIMIT];
            System.arraycopy(bytes, 0, cut, 0, LIMIT);
            bytes = (new String(cut, StandardCharsets.UTF_8)
                    + "\n[truncated at " + LIMIT + " bytes]\n").getBytes(StandardCharsets.UTF_8);
        }
        File target = file(app);
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        File fresh = new File(target.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(fresh)) {
            out.write(bytes);
            out.flush();
            out.getFD().sync();
        }
        if (!fresh.renameTo(target)) {
            // Renaming over an existing file can fail on some filesystems;
            // a direct synchronous write still beats losing the record.
            try (FileOutputStream out = new FileOutputStream(target)) {
                out.write(bytes);
                out.flush();
                out.getFD().sync();
            }
            fresh.delete();
        }
    }

    static boolean exists(Context c) {
        File f = file(c);
        return f.isFile() && f.length() > 0;
    }

    /** The whole recorded text, or null where there is none to show. */
    static String read(Context c) {
        try {
            File f = file(c);
            if (!f.isFile() || f.length() == 0) return null;
            byte[] bytes = Files.readAllBytes(f.toPath());
            int length = Math.min(bytes.length, LIMIT + 64);
            String text = new String(bytes, 0, length, StandardCharsets.UTF_8).trim();
            return text.isEmpty() ? null : text;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "cannot read the Java crash record", e);
            return null;
        }
    }

    /** Deletes the record only if it is still the one that was shown. */
    static void clearIfUnchanged(Context c, String shown) {
        if (shown == null) return;
        String now = read(c);
        if (shown.equals(now)) file(c).delete();
    }
}
