// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.progressindicator.LinearProgressIndicator;

/**
 * The one card-and-row kit the settings and the first-run guide are built from, so that a
 * new setting or a new step looks like every other. Widgets are real Material 3 components
 * (MaterialButton, MaterialSwitch, LinearProgressIndicator, MaterialAlertDialog) and every
 * colour resolves from the Material theme roles through ThemePrefs, so dynamic colour
 * (Monet) and dark/light both reach the hand-drawn rows too; nothing here draws a fixed
 * colour of its own except where a comment says why.
 *
 * The pieces the two screens share: a card of rows ({@link #card}), a row ({@link #row}),
 * a line of a check ({@link #check}), a block of code ({@link #code}), a button
 * ({@link #button}), and a bar of progress ({@link #progress}). The first-run guide's own
 * layout helpers ({@link #text}, {@link #paragraph}, {@link #label}) ride along, because the
 * guide is nothing but these.
 */
final class Ui {
    final Activity a;
    /** Context the widgets are created with: the activity itself on Material screens
     *  (keeping its DynamicColors overlay), a Theme.Iflip wrapper on the black panel. */
    final Context ctx;
    final int bg, card, line, textPrimary, textSecondary, accent, onAccent, ok, info, warn, error;
    /** The card's corner, and how tall a row stands. */
    private final int radius, rowHeight;

    Ui(Activity a) {
        this.a = a;
        ctx = Dialogs.materialContext(a);
        bg = ThemePrefs.bg(ctx);
        card = ThemePrefs.card(ctx);
        line = ThemePrefs.line(ctx);
        textPrimary = ThemePrefs.textPrimary(ctx);
        textSecondary = ThemePrefs.textSecondary(ctx);
        accent = ThemePrefs.accent(ctx);
        onAccent = ThemePrefs.onAccent(ctx);
        ok = ThemePrefs.ok(ctx);
        info = ThemePrefs.info(ctx);
        // Fixed semantic colours on purpose: warnings/errors must not turn
        // wallpaper-coloured under dynamic colour.
        warn = a.getColor(R.color.warn);
        error = a.getColor(R.color.error);
        radius = dp(16);
        rowHeight = dp(56);
    }

    int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, a.getResources().getDisplayMetrics()));
    }

    /**
     * Keeps a page's single column to a comfortable width on a large screen: a list stretched
     * over a tablet reads worse than one with margins. Below that width nothing changes.
     */
    void column(LinearLayout body) {
        if (a.getResources().getConfiguration().screenWidthDp <= 600) return;
        int width = dp(600);
        ViewGroup.LayoutParams existing = body.getLayoutParams();
        if (existing instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) existing;
            p.width = width;
            p.gravity = Gravity.CENTER_HORIZONTAL;
            body.setLayoutParams(p);
        } else if (existing instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams p = (LinearLayout.LayoutParams) existing;
            p.width = width;
            p.gravity = Gravity.CENTER_HORIZONTAL;
            body.setLayoutParams(p);
        } else {
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(
                    width, ViewGroup.LayoutParams.WRAP_CONTENT);
            p.gravity = Gravity.CENTER_HORIZONTAL;
            body.setLayoutParams(p);
        }
    }

    /** The guide's words, for the device the app is now (Device.words). */
    CharSequence words(CharSequence s) {
        return Device.current(a).words(s);
    }

    // ---- text ----

    /** A plain label in the given size and colour. */
    TextView label(LinearLayout parent, CharSequence s, float sp, int color) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setLineSpacing(0, 1.15f);
        parent.addView(t);
        return t;
    }

    /** A line of the guide's prose, spaced from what is above it by {@code top}. */
    TextView text(LinearLayout parent, CharSequence s, float sp, int color, int top) {
        TextView t = new TextView(ctx);
        t.setText(words(s));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setLineSpacing(0, 1.2f);
        parent.addView(t, wrap(top));
        return t;
    }

    /** A grey paragraph under a card (the about and license pages). */
    void paragraph(LinearLayout parent, CharSequence s) {
        TextView t = label(parent, s, 14, textSecondary);
        t.setPadding(dp(4), dp(16), dp(4), 0);
    }

    // ---- cards and rows ----

    /** A card of rows, with a heading above it if one is given. Added to {@code body}. */
    LinearLayout card(LinearLayout body, String heading) {
        return card(body, heading, 0);
    }

    /**
     * A grouped container of M3E segmented items: each row has its own rounded surface with a
     * 2dp gap showing the canvas between items (16dp outer corners, 4dp inner corners).
     * When {@code stroke} is non-zero (e.g. a framed warning), the group stays one single card.
     */
    LinearLayout card(LinearLayout body, String heading, int stroke) {
        if (heading != null) {
            TextView h = label(body, heading, 12.5f, accent);
            h.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            h.setPadding(dp(16), dp(18), dp(16), dp(4));
            h.setTag("setting:" + heading);
        }
        LinearLayout g = new LinearLayout(ctx);
        g.setOrientation(LinearLayout.VERTICAL);
        if (stroke != 0) {
            g.setTag("framed_card");
            GradientDrawable bgDrawable = new GradientDrawable();
            bgDrawable.setColor(card);
            bgDrawable.setCornerRadius(radius);
            bgDrawable.setStroke(dp(2), stroke);
            g.setBackground(bgDrawable);
            g.setClipToOutline(true);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(heading != null ? 4 : 12);
        body.addView(g, lp);
        return g;
    }

    /** Add a custom composite block (such as the theme selector or brightness slider) as one segmented item. */
    void addGroupItem(LinearLayout group, View item) {
        item.setTag(item.getTag() != null ? item.getTag() : "group_item");
        group.addView(item);
        scheduleGroupShapes(group);
    }

    /** Mark a view as a segmented group item; its corner radii follow once the group settles. */
    private void addRowToGroup(LinearLayout group, View row) {
        if ("framed_card".equals(group.getTag())) {
            if (group.getChildCount() > 0) separator(group);
            group.addView(row);
            return;
        }
        if (row.getTag() == null) row.setTag("group_item");
        group.addView(row);
        scheduleGroupShapes(group);
    }

    /**
     * Defer the corner recompute to the next layout pass instead of rebuilding every preceding
     * row's background on each insertion. Live search adds up to 80 rows per keystroke: running
     * the full walk per insert is O(n²) drawable allocations on the UI thread; posting one
     * coalesced update per group makes the whole page build O(n).
     */
    private void scheduleGroupShapes(LinearLayout group) {
        if (Boolean.TRUE.equals(group.getTag(R.id.tag_group_shapes))) return;
        group.setTag(R.id.tag_group_shapes, Boolean.TRUE);
        group.post(() -> {
            group.setTag(R.id.tag_group_shapes, null);
            updateGroupShapes(group);
        });
    }

    private boolean isGroupItem(View v) {
        return !"footer".equals(v.getTag()) && !"home_separator".equals(v.getTag());
    }

    void updateGroupShapes(LinearLayout group) {
        if ("framed_card".equals(group.getTag())) return;
        int total = 0;
        for (int i = 0; i < group.getChildCount(); i++) {
            if (isGroupItem(group.getChildAt(i))) total++;
        }
        int idx = 0;
        float outer = dp(16), inner = dp(4);
        int rippleColor = (textPrimary & 0x00FFFFFF) | 0x22000000;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (!isGroupItem(child)) continue;
            float topR = (idx == 0) ? outer : inner;
            float botR = (idx == total - 1) ? outer : inner;
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(card);
            bg.setCornerRadii(new float[] {topR, topR, topR, topR, botR, botR, botR, botR});
            boolean clickable = child.isClickable();
            if (clickable) {
                GradientDrawable mask = new GradientDrawable();
                mask.setColor(Color.WHITE); // ripple mask: only its alpha/shape matter
                mask.setCornerRadii(new float[] {topR, topR, topR, topR, botR, botR, botR, botR});
                child.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), bg, mask));
            } else {
                child.setBackground(bg);
            }
            ViewGroup.LayoutParams rawLp = child.getLayoutParams();
            if (rawLp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) rawLp;
                lp.topMargin = idx == 0 ? 0 : dp(2);
                child.setLayoutParams(lp);
            }
            idx++;
        }
    }

    /**
     * A native Android row: label, optional detail, optional info button. No trailing chevron.
     */
    TextView row(LinearLayout group, String label, String detail, View.OnClickListener click) {
        return row(group, label, detail, 0, click);
    }

    /** An optional help message, opened independently of the row's action. */
    TextView row(LinearLayout group, String label, String detail, int help, View.OnClickListener click) {
        LinearLayout r = createRow(label, detail, null, dp(12), dp(16), click);
        TextView d = detail != null ? (TextView) ((LinearLayout) r.getChildAt(0)).getChildAt(1) : null;
        if (help == 0) {
            addRowToGroup(group, r);
        } else {
            LinearLayout actions = new LinearLayout(ctx);
            if (label != null) actions.setTag("setting:" + label);
            actions.setGravity(Gravity.CENTER_VERTICAL);
            actions.addView(r, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
            ImageButton info = new ImageButton(ctx);
            info.setBackground(ripple());
            info.setImageResource(R.drawable.ic_ui_info);
            info.setScaleType(ImageButton.ScaleType.CENTER_INSIDE);
            info.setColorFilter(textSecondary);
            info.setContentDescription(a.getString(R.string.settings_help_button, label));
            info.setTooltipText(info.getContentDescription());
            info.setOnClickListener(v -> Dialogs.builder(a)
                    .setTitle(label).setMessage(help).setPositiveButton(android.R.string.ok, null).show());
            actions.addView(info, new LinearLayout.LayoutParams(dp(48), dp(48)));
            // Clip the inner row ripple cleanly against the group item's rounded background.
            actions.setClipToOutline(true);
            addRowToGroup(group, actions);
        }
        return d;
    }

    /**
     * A row that carries a view on its right (a switch, a value): the label on the left, the
     * control on the right, the whole row tappable if asked.
     */
    void controlRow(LinearLayout group, String label, String detail, View control,
                    View.OnClickListener click) {
        addRowToGroup(group, createRow(label, detail, control, dp(10), dp(16), click));
    }

    /** Native Android home row: monochrome icon aligned to keyline, no trailing chevron. */
    TextView leadingRow(LinearLayout group, int iconRes, int color,
                        String title, String detail, String value, View.OnClickListener click) {
        LinearLayout trailing = null;
        if (value != null && !value.isEmpty()) {
            trailing = new LinearLayout(ctx);
            trailing.setGravity(Gravity.CENTER_VERTICAL);
            TextView valueView = label(trailing, value, 14, textSecondary);
            valueView.setMaxWidth(dp(168));
            valueView.setSingleLine(true);
            valueView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        }
        LinearLayout row = createRow(title, detail, trailing, dp(13), dp(16), click);
        ImageView leading = new ImageView(ctx);
        leading.setImageResource(iconRes);
        // 0xFFFF3B30 is the fixed iOS red some callers pass for destructive rows.
        boolean destructive = color == error || color == 0xFFFF3B30;
        leading.setColorFilter(destructive ? error : textSecondary);
        leading.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(24), dp(24));
        iconParams.rightMargin = dp(20);
        row.addView(leading, 0, iconParams);
        addRowToGroup(group, row);
        return detail != null
                ? (TextView) ((LinearLayout) row.getChildAt(1)).getChildAt(1)
                : null;
    }

    LinearLayout createRow(String label, String detail, View trailing,
                           int padV, int padRight, View.OnClickListener click) {
        LinearLayout r = new LinearLayout(ctx);
        if (label != null) r.setTag("setting:" + label);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), padV, padRight, padV);
        r.setMinimumHeight(rowHeight);
        if (click != null) {
            r.setBackground(ripple());
            r.setOnClickListener(click);
        }
        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView titleView = label(texts, label, 16, textPrimary);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        if (detail != null) {
            TextView detailView = label(texts, detail, 12.5f, textSecondary);
            detailView.setLineSpacing(0, 1.2f);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            dlp.topMargin = dp(2);
            detailView.setLayoutParams(dlp);
        }
        r.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        if (trailing != null) r.addView(trailing);
        return r;
    }

    /**
     * A row that is on or off: the label and its explanation on the left, a switch on the
     * right, and a tap anywhere on the row flipping it. What the settings use for a choice
     * with two states, instead of a row whose detail words change.
     */
    CompoundButton switchRow(LinearLayout group, String label, String detail, boolean on,
                     CompoundButton.OnCheckedChangeListener changed) {
        MaterialSwitch toggle = new MaterialSwitch(ctx);
        toggle.setChecked(on);
        toggle.setOnCheckedChangeListener(changed);
        controlRow(group, label, detail, toggle, v -> toggle.toggle());
        return toggle;
    }

    /** A grey note at the foot of a group: sits cleanly on the canvas below the items. */
    void footer(LinearLayout card, CharSequence note) {
        TextView t = label(card, note, 12, textSecondary);
        t.setLineSpacing(0, 1.3f);
        t.setTag("footer");
        t.setPadding(dp(16), dp(6), dp(16), dp(4));
    }

    /** The verdict of a check row, named independently of any palette colour. */
    enum Verdict { OK, WARN, ERROR, INFO }

    /**
     * A line of a check: a typographic mark for the verdict, the label, and the finding.
     * The glyph follows {@code verdict}, never the colour: info and ok share a palette
     * value, so deriving the mark from the colour would show a success tick for a step
     * that is still to do.
     */
    void check(LinearLayout body, CharSequence label, String finding, int color, Verdict verdict) {
        LinearLayout row = new LinearLayout(ctx);
        row.setTag("setting:" + label);
        TextView mark = new TextView(ctx);
        mark.setText(verdict == Verdict.OK ? "✓" : verdict == Verdict.ERROR ? "✕"
                : verdict == Verdict.WARN ? "!" : "i");
        mark.setTextColor(color);
        mark.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        mark.setTypeface(Typeface.DEFAULT_BOLD);
        mark.setMinWidth(dp(28));
        row.addView(mark);
        LinearLayout words = new LinearLayout(ctx);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView l = new TextView(ctx);
        l.setText(words(label));
        l.setTextColor(textPrimary);
        l.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        l.setTypeface(Typeface.DEFAULT_BOLD);
        words.addView(l);
        TextView f = new TextView(ctx);
        f.setText(words(finding));
        f.setTextColor(verdict == Verdict.OK ? textSecondary : color);
        f.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        words.addView(f);
        row.addView(words, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        body.addView(row, wrap(dp(16)));
    }

    /** Colour-only overload, kept for callers that pass a verdict colour: the glyph
     *  follows the colour exactly as before (ok/error are unambiguous), and every other
     *  colour reads as a warning. New callers should pass an explicit {@link Verdict}. */
    void check(LinearLayout body, CharSequence label, String finding, int color) {
        check(body, label, finding, color,
                color == ok ? Verdict.OK : color == error ? Verdict.ERROR : Verdict.WARN);
    }

    /**
     * A row of a card that says something rather than going somewhere: its label and a line
     * under it, with no chevron and nothing to tap (the start notice's "what to expect").
     */
    void noteRow(LinearLayout group, CharSequence title, CharSequence detail) {
        LinearLayout r = new LinearLayout(ctx);
        r.setOrientation(LinearLayout.VERTICAL);
        r.setPadding(dp(16), dp(12), dp(16), dp(12));
        TextView l = label(r, title, 16, textPrimary);
        l.setTypeface(Typeface.DEFAULT_BOLD);
        l.setText(words(title));
        if (detail != null) {
            TextView d = label(r, detail, 14, warn);
            d.setText(words(detail));
        }
        addRowToGroup(group, r);
    }

    /** A block of code: monospaced, selectable, on the card's own colour. */
    TextView code(LinearLayout parent, String s) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        t.setTextColor(textPrimary);
        t.setLineSpacing(0, 1.2f);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        GradientDrawable bgDrawable = new GradientDrawable();
        bgDrawable.setColor(card);
        bgDrawable.setCornerRadius(dp(8));
        t.setBackground(bgDrawable);
        t.setPadding(dp(12), dp(10), dp(12), dp(10));
        parent.addView(t, wrap(dp(12)));
        return t;
    }

    /** A bar of progress, from 0 to 1000 (a permille), added to {@code parent}. */
    LinearProgressIndicator progress(LinearLayout parent, int top) {
        LinearProgressIndicator p = new LinearProgressIndicator(ctx);
        p.setMax(1000);
        p.setIndicatorColor(accent);
        p.setTrackColor(line);
        parent.addView(p, wrap(top));
        return p;
    }

    // ---- buttons (the guide's own) ----

    /** A secondary button: a Material tonal button (secondaryContainer, dynamic-aware). */
    Button button(LinearLayout parent, String label, View.OnClickListener click) {
        MaterialButton b = new MaterialButton(ctx, null,
                com.google.android.material.R.attr.materialButtonTonalStyle);
        b.setText(words(label));
        b.setAllCaps(false);
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        lp.rightMargin = dp(8);
        parent.addView(b, lp);
        return b;
    }

    /** The guide's forward button: filled with the accent (colorPrimary). */
    void primary(Button b) {
        b.setAllCaps(false);
        b.setBackgroundTintList(ColorStateList.valueOf(accent));
        b.setTextColor(onAccent);
        if (b instanceof MaterialButton) ((MaterialButton) b).setStrokeWidth(0);
        b.setMinWidth(dp(120));
    }

    /** The guide's back button: flat text button in the secondary grey. */
    void flat(Button b) {
        b.setAllCaps(false);
        b.setBackgroundTintList(ColorStateList.valueOf(Color.TRANSPARENT));
        b.setTextColor(textSecondary);
        if (b instanceof MaterialButton) ((MaterialButton) b).setStrokeWidth(0);
    }

    // ---- the pieces both screens reach for ----

    /** A full-width layout parameter with a top margin. */
    LinearLayout.LayoutParams wrap(int top) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = top;
        return lp;
    }

    /** The hairline above a row, inset from the card's edge, when the card already has one. */
    private void separator(LinearLayout group) {
        separator(group, dp(16));
    }

    private void separator(LinearLayout group, int leftMarginPx) {
        if (group.getChildCount() == 0) return;
        View v = new View(ctx);
        v.setTag("home_separator");
        v.setBackgroundColor(line);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1);
        lp.leftMargin = leftMarginPx;
        group.addView(v, lp);
    }

    private Drawable ripple() {
        int rippleColor = (textPrimary & 0x00FFFFFF) | 0x22000000;
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), null,
                new ColorDrawable(textPrimary));
    }

    // ---- the glass sheet (the install history, the guest quick actions) ----

    /**
     * The rounded sheet a dialog floats on: the palette's glass, a hairline round it. The
     * install history and the guest quick actions both use this one, so the two read alike.
     * Fixed glass colours on purpose: these float over the iOS screen, not over the app's
     * own surfaces, so they must not follow dynamic colour.
     */
    GradientDrawable sheet(int radius) {
        return glass(radius, a.getColor(R.color.glass_top), a.getColor(R.color.glass_bottom),
                a.getColor(R.color.glass_line));
    }

    /**
     * A rounded sheet of the two colours (top then bottom): a tile, a card, a dialog's back.
     */
    static GradientDrawable glass(int radius, int top, int bottom) {
        // Fixed white hairline: part of the glass-over-iOS look above.
        return glass(radius, top, bottom, 0x77ffffff);
    }

    private static GradientDrawable glass(int radius, int top, int bottom, int stroke) {
        GradientDrawable bgDrawable = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] {top, bottom});
        bgDrawable.setCornerRadius(radius);
        bgDrawable.setStroke(1, stroke);
        return bgDrawable;
    }

    /**
     * Single-choice dialog: a real Material alert dialog with radio rows (native
     * single-choice semantics for screen readers) and a cancel action. Picking a row
     * dismisses and reports the index, as the hand-drawn version did.
     */
    android.app.Dialog choose(CharSequence title, String[] labels, int checked, ChoiceChoice picked) {
        final androidx.appcompat.app.AlertDialog[] holder = new androidx.appcompat.app.AlertDialog[1];
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(ctx)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    if (holder[0] != null && holder[0].isShowing()) holder[0].dismiss();
                    picked.onChoice(which);
                })
                .setNegativeButton(android.R.string.cancel, null);
        if (title != null && title.length() > 0) builder.setTitle(title);
        holder[0] = builder.show();
        return holder[0];
    }

    interface ChoiceChoice {
        void onChoice(int which);
    }
}
