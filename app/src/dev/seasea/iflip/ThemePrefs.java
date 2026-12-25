// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.util.TypedValue;

import androidx.appcompat.app.AppCompatDelegate;

/**
 * User-selected appearance: system/light/dark plus dynamic colour (Monet, on by default).
 *
 * <p>Night mode has three consumers that must agree, and this class keeps them in sync:
 * AppCompatDelegate (AppCompatActivity screens), the configuration override in
 * {@link #wrap(Context)} (plain activities such as the panel, resource qualifiers such as
 * values-notnight, and {@code getColor()} fallbacks), and the Material DayNight theme,
 * which simply reads the resulting uiMode. {@link #setMode} persists the choice and pushes
 * it into AppCompatDelegate; {@code IflipApp} re-applies it at process start. Because both
 * overrides then carry the same night bits, an AppCompatActivity wrapping an already
 * wrapped base context is a no-op rather than a fight.
 *
 * <p>Colours resolve from the Material 3 theme roles of the given context, so the
 * DynamicColors overlay (wallpaper palette) reaches hand-drawn UI too. A context without
 * a Material theme (the panel, the application) falls back to the static palette in
 * colors.xml / values-notnight/colors.xml.
 */
final class ThemePrefs {
    static final int SYSTEM = 0;
    static final int LIGHT = 1;
    static final int DARK = 2;

    private static final String PREFS = "panel";
    private static final String KEY = "ui_mode";
    private static final String KEY_MONET = "ui_monet";

    private ThemePrefs() {
    }

    static int mode(Context context) {
        return WatchSettings.mode(context, KEY, SYSTEM);
    }

    static void setMode(Context context, int mode) {
        prefs(context).edit().putInt(KEY, mode).apply();
        // Keep AppCompatDelegate on the same choice as wrap(). Note this recreates running
        // AppCompatActivities immediately when the mode actually changes, so callers do not
        // need their own recreate() for the theme change itself.
        AppCompatDelegate.setDefaultNightMode(nightMode(mode));
    }

    /** The stored choice as an AppCompatDelegate night mode, for IflipApp at startup. */
    static int nightMode(Context context) {
        return nightMode(mode(context));
    }

    private static int nightMode(int mode) {
        switch (mode) {
            case LIGHT:
                return AppCompatDelegate.MODE_NIGHT_NO;
            case DARK:
                return AppCompatDelegate.MODE_NIGHT_YES;
            default:
                return AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        }
    }

    /** Dynamic colour (Monet wallpaper palette): on by default, Android 12+ only. */
    static boolean monet(Context context) {
        return android.os.Build.VERSION.SDK_INT >= 31
                && WatchSettings.flag(context, KEY_MONET, true);
    }

    static void setMonet(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_MONET, enabled).apply();
    }

    /**
     * A Material colour role of {@code c}'s theme (dynamic colour included), or the static
     * palette colour when the theme has no such role.
     */
    private static int role(Context c, int attr, int fallbackRes) {
        TypedValue value = new TypedValue();
        if (c.getTheme().resolveAttribute(attr, value, true)) {
            if (value.type >= TypedValue.TYPE_FIRST_COLOR_INT
                    && value.type <= TypedValue.TYPE_LAST_COLOR_INT) {
                return value.data;
            }
            if (value.resourceId != 0) return c.getColor(value.resourceId);
        }
        return c.getColor(fallbackRes);
    }

    static int bg(Context c) {
        return role(c, com.google.android.material.R.attr.colorSurface, R.color.bg);
    }

    static int card(Context c) {
        return role(c, com.google.android.material.R.attr.colorSurfaceContainer, R.color.card);
    }

    static int line(Context c) {
        return role(c, com.google.android.material.R.attr.colorOutlineVariant, R.color.line);
    }

    static int textPrimary(Context c) {
        return role(c, com.google.android.material.R.attr.colorOnSurface, R.color.text_primary);
    }

    static int textSecondary(Context c) {
        return role(c, com.google.android.material.R.attr.colorOnSurfaceVariant,
                R.color.text_secondary);
    }

    static int accent(Context c) {
        return role(c, androidx.appcompat.R.attr.colorPrimary, R.color.accent);
    }

    static int onAccent(Context c) {
        return role(c, com.google.android.material.R.attr.colorOnPrimary, R.color.on_accent);
    }

    static int ok(Context c) {
        // Material 3 has no success role; ok/info have always shared the accent here.
        return role(c, androidx.appcompat.R.attr.colorPrimary, R.color.ok);
    }

    static int info(Context c) {
        return role(c, androidx.appcompat.R.attr.colorPrimary, R.color.info);
    }

    static int inputFill(Context c) {
        return role(c, com.google.android.material.R.attr.colorSurfaceContainerHighest,
                R.color.dialog_input_fill);
    }

    static boolean isDark(Context context) {
        int night = context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        if (mode(context) == LIGHT) return false;
        if (mode(context) == DARK) return true;
        return night == Configuration.UI_MODE_NIGHT_YES;
    }

    static Context wrap(Context base) {
        int mode = mode(base);
        if (mode == SYSTEM) return base;

        // Start from an empty override so density, screen size, keyboard and other
        // configuration changes keep propagating from the system/base context. This stays
        // even with AppCompatActivity screens: the panel and other plain activities, the
        // values-notnight qualifiers and getColor() fallbacks read uiMode from here, and
        // setMode keeps AppCompatDelegate on the identical value, so the delegate wrapping
        // this context again changes nothing.
        Configuration override = new Configuration();
        int baseUiMode = base.getResources().getConfiguration().uiMode;
        override.uiMode = (baseUiMode & Configuration.UI_MODE_TYPE_MASK)
                | (mode == LIGHT ? Configuration.UI_MODE_NIGHT_NO : Configuration.UI_MODE_NIGHT_YES);
        return base.createConfigurationContext(override);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
