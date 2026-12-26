// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import android.app.Activity;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.slider.Slider;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

/**
 * The guest memory soft limit as one control, shared by the home screen's card and
 * Settings (Device) so the two can never drift: both build this, both read and write
 * the one preference behind {@link GuestMemoryLimit}, and {@link #refresh} re-reads
 * it whenever a screen comes back to the front.
 *
 * <p>Auto is its own switch, apart from the slider: on means no limit at all, and the
 * slider and the entry field stand disabled at the value turning it off would restore.
 * The slider steps in 0.5 GB; the entry field takes a decimal GB or MB figure outside
 * that range too, and the two stay in step while typing. A typed entry is only a
 * preview until it is confirmed (Done, or leaving the field): half-typed figures
 * ("2" on the way to "2.5", or "307" on the way to "3072") are never written, so
 * they can never become the limit a boot uses. Leaving the field with an invalid
 * entry restores the saved figure in its place. The auto switch is a single
 * gesture and writes at once; the slider previews while it is dragged (the
 * value, the entry field and the warning follow it) and writes only when it is
 * let go, so no intermediate figure is ever the saved limit. The figure Auto
 * was turned on from is kept in the preference too, so turning it off restores
 * that figure after a recreation, not the default. What the limit does, when
 * it applies, and what ikernel will
 * clamp an extreme entry to are said on the control itself, not left to a help page.
 */
final class GuestMemoryLimitControl {
    private final Activity activity;
    private final LinearLayout root;
    private final TextView value;
    private final MaterialSwitch autoSwitch;
    private final Slider slider;
    private final TextInputLayout inputLayout;
    private final TextInputEditText input;
    private final MaterialButtonToggleGroup unitToggle;
    private final int[] unitButtonIds = new int[GuestMemoryLimit.Unit.values().length];
    private final TextView warning;
    private final TextView defaultNote;
    private final TextView runningNote;

    private GuestMemoryLimit.Unit unit = GuestMemoryLimit.Unit.GB;
    private long currentBytes;   // the limit in force, AUTO included
    private long sliderBytes;    // what the slider stands at, kept while auto is on
    private long pendingBytes = -1;  // a valid typed entry not yet confirmed; -1: none
    private boolean dragging;        // the slider is held: its changes are a preview
    private boolean guestRunning;
    private boolean updating;    // a programmatic refresh, not the user's hand

    /**
     * Builds the control. {@code paddingDp} is the inset its host card does not
     * already give it: the home card pads its body, a Settings group item does not.
     */
    GuestMemoryLimitControl(Activity activity, int paddingDp) {
        this.activity = activity;
        root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(paddingDp), dp(paddingDp), dp(paddingDp), dp(paddingDp));
        // Settings search reveals a row by this tag; the home screen ignores it.
        root.setTag("setting:" + activity.getString(R.string.guest_memory_title));

        value = text(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium, "");
        root.addView(value);

        TextView detail = text(com.google.android.material.R.style.TextAppearance_Material3_BodySmall,
                activity.getString(R.string.guest_memory_detail));
        root.addView(detail, rowParams(6));

        // Auto, apart from the slider: a switch with its label, the whole row tappable.
        LinearLayout autoRow = new LinearLayout(activity);
        autoRow.setOrientation(LinearLayout.HORIZONTAL);
        autoRow.setGravity(Gravity.CENTER_VERTICAL);
        autoRow.setMinimumHeight(dp(52));
        TextView autoLabel = text(
                com.google.android.material.R.style.TextAppearance_Material3_BodyLarge,
                activity.getString(R.string.guest_memory_auto));
        autoRow.addView(autoLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        autoSwitch = new MaterialSwitch(activity);
        autoSwitch.setContentDescription(activity.getString(R.string.guest_memory_auto));
        autoRow.addView(autoSwitch);
        autoRow.setOnClickListener(v -> autoSwitch.toggle());
        root.addView(autoRow, rowParams(8));
        autoSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (updating) return;
            apply(checked ? GuestMemoryLimit.AUTO : sliderBytes);
        });

        slider = new Slider(activity);
        slider.setValueTo(GuestMemoryLimit.sliderValue(GuestMemoryLimit.SLIDER_MAX_BYTES));
        slider.setValueFrom(GuestMemoryLimit.sliderValue(GuestMemoryLimit.SLIDER_MIN_BYTES));
        slider.setStepSize(GuestMemoryLimit.SLIDER_STEP_BYTES / (float) GuestMemoryLimit.GIB);
        slider.setValue(GuestMemoryLimit.sliderValue(GuestMemoryLimit.DEFAULT_BYTES));
        slider.setContentDescription(activity.getString(R.string.guest_memory_title));
        slider.setLabelFormatter(v -> GuestMemoryLimit.label(activity,
                GuestMemoryLimit.sliderBytes(v)));
        slider.addOnChangeListener((s, v, fromUser) -> {
            if (!fromUser || updating) return;
            long bytes = GuestMemoryLimit.sliderBytes(v);
            if (!dragging) {
                // No touch tracking: a keyboard or accessibility step, which is
                // already a finished gesture, so it writes as one.
                apply(bytes);
                return;
            }
            // Held: preview only. The value, the entry field and the warning
            // follow the thumb, but nothing is written until it is let go.
            pendingBytes = bytes;
            showInput(bytes);
            showState();
        });
        slider.addOnSliderTouchListener(new Slider.OnSliderTouchListener() {
            @Override public void onStartTrackingTouch(Slider s) {
                dragging = true;
            }

            @Override public void onStopTrackingTouch(Slider s) {
                dragging = false;
                apply(pendingBytes >= 0 ? pendingBytes
                        : GuestMemoryLimit.sliderBytes(s.getValue()));
            }
        });
        root.addView(slider, rowParams(4));

        // Direct entry: a decimal figure and its unit, kept in step with the slider.
        LinearLayout entryRow = new LinearLayout(activity);
        entryRow.setOrientation(LinearLayout.HORIZONTAL);
        entryRow.setGravity(Gravity.CENTER_VERTICAL);
        inputLayout = new TextInputLayout(activity, null,
                com.google.android.material.R.attr.textInputOutlinedStyle);
        inputLayout.setHint(activity.getString(R.string.guest_memory_input_label));
        inputLayout.setErrorEnabled(true);
        input = new TextInputEditText(activity);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        input.setSingleLine(true);
        input.setSelectAllOnFocus(true);
        inputLayout.addView(input);
        entryRow.addView(inputLayout, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        unitToggle = new MaterialButtonToggleGroup(activity);
        unitToggle.setSingleSelection(true);
        unitToggle.setSelectionRequired(true);  // a unit is always chosen
        GuestMemoryLimit.Unit[] units = GuestMemoryLimit.Unit.values();
        for (int i = 0; i < units.length; i++) {
            MaterialButton choice = new MaterialButton(activity, null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle);
            choice.setText(activity.getString(units[i] == GuestMemoryLimit.Unit.GB
                    ? R.string.guest_memory_unit_gb : R.string.guest_memory_unit_mb));
            choice.setAllCaps(false);
            choice.setMinWidth(dp(52));
            choice.setId(View.generateViewId());
            unitButtonIds[i] = choice.getId();
            unitToggle.addView(choice, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        LinearLayout.LayoutParams toggleParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        toggleParams.leftMargin = dp(8);
        entryRow.addView(unitToggle, toggleParams);
        root.addView(entryRow, rowParams(8));
        unitToggle.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked || updating) return;
            for (int i = 0; i < unitButtonIds.length; i++) {
                if (unitButtonIds[i] == checkedId) unit = units[i];
            }
            // An unconfirmed entry crosses the toggle in the new unit; an invalid
            // one is not silently dropped either: the saved figure returns in the
            // new unit, which is the same resync leaving the field would do.
            showInput(pendingBytes >= 0 ? pendingBytes : sliderBytes);
        });
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                if (updating) return;
                long bytes = GuestMemoryLimit.parseInput(s.toString(), unit);
                if (bytes < 0) {
                    pendingBytes = -1;
                    updating = true;
                    slider.setValue(GuestMemoryLimit.sliderValue(sliderBytes));
                    updating = false;
                    inputLayout.setError(activity.getString(
                            R.string.guest_memory_error_invalid,
                            GuestMemoryLimit.label(activity, GuestMemoryLimit.MAX_INPUT_BYTES)));
                    showState();  // the preview falls back to the saved limit
                    return;  // nothing written: the saved limit stands
                }
                inputLayout.setError(null);
                pendingBytes = bytes;
                updating = true;
                slider.setValue(GuestMemoryLimit.sliderValue(bytes));
                updating = false;
                showState();  // preview only: written on Done or leaving the field
            }
        });
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId != EditorInfo.IME_ACTION_DONE) return false;
            commitInput();
            input.clearFocus();
            return true;
        });
        input.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus) commitInput();
        });

        warning = text(com.google.android.material.R.style.TextAppearance_Material3_BodySmall, "");
        warning.setTextColor(activity.getColor(R.color.warn));
        root.addView(warning, rowParams(8));

        defaultNote = text(com.google.android.material.R.style.TextAppearance_Material3_BodySmall, "");
        root.addView(defaultNote, rowParams(8));

        runningNote = text(com.google.android.material.R.style.TextAppearance_Material3_BodySmall,
                activity.getString(R.string.guest_memory_running));
        root.addView(runningNote, rowParams(8));

        sliderBytes = GuestMemoryLimit.DEFAULT_BYTES;
        refresh(false);
    }

    View view() {
        return root;
    }

    /**
     * Re-reads the preference and shows it: the selection restored after the other
     * screen changed it, after a re-render, or on returning here. A field being typed
     * in is left alone. {@code running} is the host screen's word on whether a guest
     * is up (checking that is not main-thread work), for the applies-next-start note.
     */
    void refresh(boolean running) {
        guestRunning = running;
        currentBytes = GuestMemoryLimit.get(activity);
        // Under auto the slider stands at the figure turning it off restores,
        // which is kept in the preference so a recreation restores it too.
        sliderBytes = currentBytes != GuestMemoryLimit.AUTO ? currentBytes
                : GuestMemoryLimit.beforeAuto(activity);
        if (!input.hasFocus()) pendingBytes = -1;  // a preview belongs to the typing
        updating = true;
        autoSwitch.setChecked(currentBytes == GuestMemoryLimit.AUTO);
        slider.setValue(GuestMemoryLimit.sliderValue(
                pendingBytes >= 0 ? pendingBytes : sliderBytes));
        unitToggle.check(unitButtonIds[unit.ordinal()]);
        if (!input.hasFocus()) showInput(sliderBytes);
        updating = false;
        showState();
    }

    /**
     * Confirms a typed entry from outside, for a host screen about to move on
     * (the setup guide's Next and Back): the same confirmation Done or leaving
     * the field would make, so a figure typed and then navigated away from is
     * written, not dropped with the screen. A no-op where nothing is pending.
     */
    void commitPending() {
        commitInput();
    }

    /**
     * Confirms the limit as it stands as an explicit choice, Auto included, for
     * a host screen moving on from it (the setup guide's Next): a typed entry is
     * confirmed first, and where nothing was touched the figure already shown —
     * the default included — is written as the user's own choice, so it stands
     * even where the default would later differ.
     */
    void confirmCurrent() {
        if (pendingBytes >= 0 && currentBytes != GuestMemoryLimit.AUTO) {
            apply(pendingBytes);
        } else {
            pendingBytes = -1;
            apply(currentBytes);
        }
    }

    /**
     * Confirms a typed entry: a valid preview is written; anything else (an
     * invalid entry, or no entry at all) puts the saved figure back in the field,
     * so what the field shows is always a limit that is actually in force. Under
     * auto the field is disabled and its figure is only what turning auto off
     * would restore, so confirming it must not turn auto off.
     */
    private void commitInput() {
        if (pendingBytes >= 0 && currentBytes != GuestMemoryLimit.AUTO) {
            apply(pendingBytes);
        } else {
            pendingBytes = -1;
            showInput(sliderBytes);
            showState();
        }
    }

    /**
     * Writes a choice and brings every part of the control in line with it. The
     * figure Auto would restore is written with it: the choice itself where it
     * is not auto, else the figure standing before Auto was turned on. Where
     * the commit does not land, the display goes back to the stored figure
     * instead of showing a choice that is not in force.
     */
    private void apply(long bytes) {
        long restore = bytes != GuestMemoryLimit.AUTO ? bytes : sliderBytes;
        if (!GuestMemoryLimit.set(activity, bytes, restore)) {
            pendingBytes = -1;
            refresh(guestRunning);
            return;
        }
        currentBytes = bytes;
        pendingBytes = -1;
        sliderBytes = restore;
        updating = true;
        autoSwitch.setChecked(bytes == GuestMemoryLimit.AUTO);
        slider.setValue(GuestMemoryLimit.sliderValue(sliderBytes));
        showInput(sliderBytes);
        updating = false;
        showState();
    }

    /** The entry field's figure, in the chosen unit, without re-entering the watcher. */
    private void showInput(long bytes) {
        boolean wasUpdating = updating;
        updating = true;
        input.setText(GuestMemoryLimit.formatInput(bytes, unit));
        inputLayout.setError(null);
        updating = wasUpdating;
    }

    /** Value, warning, default and running notes, and what stands enabled. */
    private void showState() {
        boolean auto = currentBytes == GuestMemoryLimit.AUTO;
        if (auto) inputLayout.setError(null);
        slider.setEnabled(!auto);
        inputLayout.setEnabled(!auto);
        input.setEnabled(!auto);
        for (int i = 0; i < unitToggle.getChildCount(); i++)
            unitToggle.getChildAt(i).setEnabled(!auto);
        float alpha = auto ? 0.5f : 1f;
        slider.setAlpha(alpha);
        inputLayout.setAlpha(alpha);
        unitToggle.setAlpha(alpha);

        // The value and its warning preview an unconfirmed entry or a held
        // slider; everything else (enabled, auto) still describes the saved limit.
        long shownBytes = pendingBytes >= 0 ? pendingBytes : currentBytes;
        value.setText(GuestMemoryLimit.label(activity, shownBytes));
        String warn = GuestMemoryLimit.warning(activity, shownBytes);
        warning.setText(warn == null ? "" : warn);
        warning.setVisibility(warn == null ? View.GONE : View.VISIBLE);

        if (GuestMemoryLimit.isExplicit(activity)) {
            defaultNote.setVisibility(View.GONE);
        } else {
            defaultNote.setText(activity.getString(R.string.guest_memory_default_note,
                    GuestMemoryLimit.label(activity, GuestMemoryLimit.defaultBytes(activity))));
            defaultNote.setVisibility(View.VISIBLE);
        }
        runningNote.setVisibility(guestRunning ? View.VISIBLE : View.GONE);
    }

    private int dp(float v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }

    private LinearLayout.LayoutParams rowParams(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(top);
        return p;
    }

    private TextView text(int appearance, CharSequence value) {
        TextView view = new TextView(activity);
        view.setTextAppearance(appearance);
        view.setText(value);
        return view;
    }
}
