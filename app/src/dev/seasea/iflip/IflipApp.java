// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import android.app.Application;
import android.content.Context;
import android.content.res.Resources;

import androidx.appcompat.app.AppCompatDelegate;

import com.google.android.material.color.DynamicColors;

/**
 * Gives the application context the language chosen in Settings (AppLanguage), applies the
 * stored appearance (night mode + dynamic colour), and starts the optional privilege
 * backend listener without blocking startup.
 */
public final class IflipApp extends Application {
    private volatile String localizedTag = "";
    private volatile Context localized;

    @Override
    public void onCreate() {
        super.onCreate();
        // First, so a crash in the setup below is recorded too: the next start
        // shows it whole from HomeActivity's crash card (JavaCrash).
        JavaCrash.install(this);
        // Night mode before any activity: AppCompatDelegate, ThemePrefs.wrap() and the
        // Material DayNight theme then all read the same choice (see ThemePrefs).
        AppCompatDelegate.setDefaultNightMode(ThemePrefs.nightMode(this));
        // Dynamic colour (Monet, on by default) as a theme overlay on every activity
        // except the iOS panel, which stays plain black. The precondition is re-checked
        // per activity, so toggling the setting and recreating is enough. On API < 31
        // DynamicColors is unavailable and this is a no-op.
        DynamicColors.applyToActivitiesIfAvailable(this,
                (activity, theme) -> ThemePrefs.monet(activity)
                        && !(activity instanceof MainActivity));
        HostPrivilege.init(this);
    }

    @Override
    public Resources getResources() {
        String tag = AppLanguage.saved(this);
        if (tag.isEmpty()) return super.getResources();
        Context c = localized;
        if (c == null || !tag.equals(localizedTag)) {
            synchronized (this) {
                if (localized == null || !tag.equals(localizedTag)) {
                    localized = AppLanguage.wrap(getBaseContext(), tag);
                    localizedTag = tag;
                }
                c = localized;
            }
        }
        return c.getResources();
    }
}
