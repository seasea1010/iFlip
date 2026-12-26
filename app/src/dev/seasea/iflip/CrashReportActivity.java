// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;

/**
 * The last crash in full, from HomeActivity's card: ExitReport's record of the
 * guest's abnormal end, JavaCrash's record of this app's own last uncaught
 * exception, and the guest app crashes AppCrashes finds in the log.
 * Shown on this device only — nothing is sent anywhere; the copy button puts the
 * text on the clipboard for the user to paste where they choose, and closing with
 * delete removes the stored record so the card goes away.
 */
public final class CrashReportActivity extends AppCompatActivity {
    private TextView body;
    private MaterialButton copyButton;
    private MaterialButton closeButton;
    private String report = "";
    private String exitId;
    private String javaCrash;  // the JavaCrash text shown, deleted with the record

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(AppLanguage.wrap(ThemePrefs.wrap(base)));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(build());
        load();
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private LinearLayout.LayoutParams rowParams(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(top);
        return p;
    }

    private View build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(20), dp(20), dp(24));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            root.setPadding(dp(20), dp(20) + insets.getSystemWindowInsetTop(),
                    dp(20), dp(24) + insets.getSystemWindowInsetBottom());
            return insets;
        });

        TextView title = new TextView(this);
        title.setTextAppearance(
                com.google.android.material.R.style.TextAppearance_Material3_HeadlineSmall);
        title.setText(R.string.home_crash_title);
        root.addView(title);

        TextView noSend = new TextView(this);
        noSend.setTextAppearance(
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall);
        noSend.setText(R.string.crash_no_send);
        root.addView(noSend, rowParams(6));

        body = new TextView(this);
        body.setTextAppearance(
                com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        body.setText(R.string.crashes_reading);
        body.setTextIsSelectable(true);
        root.addView(body, rowParams(16));

        MaterialButton copy = copyButton = new MaterialButton(this);
        copy.setText(R.string.crash_copy);
        copy.setAllCaps(false);
        copy.setMinHeight(dp(52));
        copy.setOnClickListener(v -> {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            clipboard.setPrimaryClip(ClipData.newPlainText(
                    getString(R.string.home_crash_title), report));
            Toast.makeText(this, R.string.crash_copied, Toast.LENGTH_SHORT).show();
        });
        root.addView(copy, rowParams(20));

        MaterialButton close = closeButton = new MaterialButton(this, null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        close.setText(R.string.crash_close_clear);
        close.setAllCaps(false);
        close.setMinHeight(dp(52));
        close.setOnClickListener(v -> {
            clearRecord();
            finish();
        });
        root.addView(close, rowParams(8));
        // Until the record is read, there is nothing to copy and nothing known to
        // delete: closing early must not leave the card behind by accident.
        copyButton.setEnabled(false);
        closeButton.setEnabled(false);
        return scroll;
    }

    /** Deletes the stored records, each only if it is still the one shown. */
    private void clearRecord() {
        synchronized (ExitReport.class) {
            SharedPreferences exit = getSharedPreferences("guest-exit", MODE_PRIVATE);
            if (exitId != null && exitId.equals(exit.getString("latest", null)))
                exit.edit().clear().apply();
        }
        JavaCrash.clearIfUnchanged(this, javaCrash);
    }

    private void load() {
        final Context app = getApplicationContext();
        new Thread(() -> {
            String text = read(app);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                report = text;
                body.setText(text);
                copyButton.setEnabled(true);
                closeButton.setEnabled(true);
            });
        }, "crash-report").start();
    }

    /**
     * The full text: the abnormal end as ExitReport recorded it (mirroring its
     * format, since the record is read here), the host app's own last Java
     * crash whole (JavaCrash), then the guest app crashes. The copied text is
     * this same text, whole.
     */
    private String read(Context app) {
        StringBuilder text = new StringBuilder();
        javaCrash = JavaCrash.read(app);
        synchronized (ExitReport.class) {
            SharedPreferences exit = app.getSharedPreferences("guest-exit", MODE_PRIVATE);
            exitId = exit.getString("latest", null);
            if (exitId == null || !ExitReport.storedFailure(exit.getInt("code", 0))) {
                exitId = null;
                if (javaCrash == null) text.append(getString(R.string.exit_empty));
            } else {
                int code = exit.getInt("code", 0);
                String detail = code == 0 ? getString(R.string.exit_launch)
                        : getString(R.string.exit_status, exit.getLong("seconds", 0), code,
                                getResources().getStringArray(R.array.exit_categories)
                                        [Math.max(0, Math.min(4, exit.getInt("category", 0)))]);
                text.append(getString(R.string.exit_title)).append("\n")
                        .append("iFlip ").append(exit.getString("version", ""))
                        .append(" / Android API ").append(exit.getInt("api", 0))
                        .append(" / ").append(exit.getString("system", "iOS"))
                        .append("\n").append(exit.getString("time", ""))
                        .append("\n").append(detail);
            }
        }
        if (javaCrash != null) {
            if (text.length() > 0) text.append("\n\n");
            text.append(javaCrash);
        }
        Device device = Device.current(app);
        if (device.ios()) {
            text.append("\n\n").append(getString(R.string.crashes_title));
            try {
                java.util.List<AppCrashes.Entry> entries =
                        AppCrashes.read(new java.io.File(device.home(app), "ikernel.log"));
                text.append("\n").append(getString(R.string.crashes_scope,
                        AppCrashes.GROUPS, AppCrashes.LIMIT / 1024));
                if (entries.isEmpty())
                    text.append("\n\n").append(getString(R.string.crashes_empty));
                for (AppCrashes.Entry e : entries) {
                    text.append("\n\n").append(getString(
                            e.extension ? R.string.crashes_extension : R.string.crashes_app,
                            e.process, e.signal, e.count));
                }
            } catch (java.io.IOException | SecurityException | UnsupportedOperationException e) {
                text.append("\n").append(getString(R.string.crashes_failed));
            }
        }
        return text.toString();
    }
}
