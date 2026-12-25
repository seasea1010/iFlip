// SPDX-License-Identifier: GPL-3.0-or-later
package dev.seasea.iflip;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.DialogInterface;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.view.ContextThemeWrapper;

import com.google.android.material.color.DynamicColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * App-wide modal dialogs: real Material 3 alert dialogs (MaterialAlertDialogBuilder)
 * behind the builder/modal signatures the rest of the app already uses, so callers did
 * not have to change. No hand-drawn card, no blur backdrop: the stock dialog handles
 * large fonts, long translations, rotation and button stacking itself, and stays cheap
 * to draw.
 */
final class Dialogs {
    static void blurBackdrop(View view, int radius) {
        // No-op: Material dialogs dim the backdrop; blurring it is exactly the heavy
        // drawing the lightweight-UI rule avoids. Kept for existing callers.
    }

    static void unblurBackdrop(View view) {
        // No-op, see blurBackdrop.
    }

    private Dialogs() {
    }

    static Builder builder(Context context) {
        return new Builder(context);
    }

    /** Colour the positive button for an action that deletes data or stops a running system. */
    static Modal danger(Modal dialog) {
        return tint(dialog, DialogInterface.BUTTON_POSITIVE, R.color.error);
    }

    /** Recolour one of the dialog's buttons, e.g. a neutral "clear" action. */
    static Modal tint(Modal dialog, int whichButton, int colorRes) {
        if (dialog == null) return null;
        // Fixed semantic colour on purpose: a destructive action stays red even when the
        // wallpaper palette is not.
        dialog.tintButton(whichButton, dialog.getContext().getColor(colorRes));
        return dialog;
    }

    /**
     * A context whose theme Material components accept. Screens already on Theme.Iflip
     * pass through untouched (keeping the DynamicColors overlay IflipApp applied); the
     * black panel theme gets wrapped in Theme.Iflip, with dynamic colour re-applied when
     * the user has it on, so panel dialogs match the settings ones.
     */
    static Context materialContext(Context context) {
        TypedValue value = new TypedValue();
        if (context.getTheme().resolveAttribute(
                androidx.appcompat.R.attr.colorPrimary, value, true)) {
            return context;
        }
        Context wrapped = new ContextThemeWrapper(context, R.style.Theme_Iflip);
        return ThemePrefs.monet(context)
                ? DynamicColors.wrapContextIfAvailable(wrapped)
                : wrapped;
    }

    static final class Builder {
        private final Context context;
        private CharSequence title;
        private CharSequence message;
        private CharSequence[] items;
        private DialogInterface.OnClickListener itemsListener;
        private View view;
        private ButtonSpec positive, negative, neutral;
        private DialogInterface.OnCancelListener cancelListener;
        private boolean cancelable = true;

        private static final class ButtonSpec {
            final CharSequence text;
            final DialogInterface.OnClickListener listener;
            ButtonSpec(CharSequence text, DialogInterface.OnClickListener listener) {
                this.text = text;
                this.listener = listener;
            }
        }

        Builder(Context context) {
            this.context = context;
        }

        Builder setTitle(int res) { title = context.getString(res); return this; }
        Builder setTitle(CharSequence value) { title = value; return this; }
        Builder setMessage(int res) { message = context.getString(res); return this; }
        Builder setMessage(CharSequence value) { message = value; return this; }
        Builder setView(View value) { view = value; return this; }
        Builder setCancelable(boolean value) { cancelable = value; return this; }
        Builder setOnCancelListener(DialogInterface.OnCancelListener listener) { cancelListener = listener; return this; }
        Builder setItems(CharSequence[] values, DialogInterface.OnClickListener listener) {
            items = values;
            itemsListener = listener;
            return this;
        }
        Builder setPositiveButton(int res, DialogInterface.OnClickListener listener) {
            positive = new ButtonSpec(context.getString(res), listener); return this;
        }
        Builder setPositiveButton(CharSequence text, DialogInterface.OnClickListener listener) {
            positive = new ButtonSpec(text, listener); return this;
        }
        Builder setNegativeButton(int res, DialogInterface.OnClickListener listener) {
            negative = new ButtonSpec(context.getString(res), listener); return this;
        }
        Builder setNegativeButton(CharSequence text, DialogInterface.OnClickListener listener) {
            negative = new ButtonSpec(text, listener); return this;
        }
        Builder setNeutralButton(int res, DialogInterface.OnClickListener listener) {
            neutral = new ButtonSpec(context.getString(res), listener); return this;
        }
        Builder setNeutralButton(CharSequence text, DialogInterface.OnClickListener listener) {
            neutral = new ButtonSpec(text, listener); return this;
        }

        Modal create() {
            return new Modal(context, this);
        }

        Modal show() {
            Modal modal = create();
            modal.show();
            return modal;
        }
    }

    /**
     * The dialog callers hold onto. It delegates to the Material AlertDialog inside;
     * extending Dialog keeps every existing call site (show/dismiss/isShowing,
     * setOnDismissListener, getWindow, findViewById(android.R.id.message), ...) working
     * with the same types as before.
     */
    static final class Modal extends Dialog {
        private final AlertDialog dialog;

        Modal(Context context, Builder b) {
            super(context);
            MaterialAlertDialogBuilder builder =
                    new MaterialAlertDialogBuilder(materialContext(context));
            if (b.title != null && b.title.length() > 0) builder.setTitle(b.title);
            if (b.message != null && b.message.length() > 0) builder.setMessage(b.message);
            if (b.view != null) {
                if (b.view.getParent() instanceof ViewGroup) {
                    ((ViewGroup) b.view.getParent()).removeView(b.view);
                }
                builder.setView(b.view);
            }
            if (b.items != null) {
                // The listener receives this Modal, as it did with the hand-drawn dialog.
                builder.setItems(b.items, (d, which) -> {
                    if (b.itemsListener != null) b.itemsListener.onClick(Modal.this, which);
                });
            }
            if (b.positive != null) {
                builder.setPositiveButton(b.positive.text, (d, which) -> {
                    if (b.positive.listener != null) {
                        b.positive.listener.onClick(Modal.this, which);
                    }
                });
            }
            if (b.negative != null) {
                builder.setNegativeButton(b.negative.text, (d, which) -> {
                    if (b.negative.listener != null) {
                        b.negative.listener.onClick(Modal.this, which);
                    }
                });
            }
            if (b.neutral != null) {
                builder.setNeutralButton(b.neutral.text, (d, which) -> {
                    if (b.neutral.listener != null) {
                        b.neutral.listener.onClick(Modal.this, which);
                    }
                });
            }
            builder.setCancelable(b.cancelable);
            if (b.cancelListener != null) builder.setOnCancelListener(b.cancelListener);
            dialog = builder.create();
            Activity owner = activityOf(context);
            if (owner != null) {
                dialog.setOwnerActivity(owner);
                setOwnerActivity(owner);
            }
        }

        @Override
        public void show() {
            dialog.show();
        }

        @Override
        public void dismiss() {
            dialog.dismiss();
        }

        @Override
        public void cancel() {
            dialog.cancel();
        }

        @Override
        public boolean isShowing() {
            return dialog.isShowing();
        }

        @Override
        public void setCancelable(boolean cancelable) {
            dialog.setCancelable(cancelable);
        }

        @Override
        public void setCanceledOnTouchOutside(boolean cancel) {
            dialog.setCanceledOnTouchOutside(cancel);
        }

        @Override
        public void setOnCancelListener(OnCancelListener listener) {
            dialog.setOnCancelListener(listener);
        }

        @Override
        public void setOnDismissListener(OnDismissListener listener) {
            dialog.setOnDismissListener(listener);
        }

        @Override
        public void setOnShowListener(OnShowListener listener) {
            dialog.setOnShowListener(listener);
        }

        @Override
        public Window getWindow() {
            return dialog.getWindow();
        }

        @Override
        public <T extends View> T findViewById(int id) {
            return dialog.findViewById(id);
        }

        /** The action button, once shown (null before, as with any AlertDialog). */
        Button getButton(int whichButton) {
            return dialog.getButton(whichButton);
        }

        void tintButton(int whichButton, int color) {
            Button button = getButton(whichButton);
            if (button != null) button.setTextColor(color);
        }

        @Override
        public void setTitle(CharSequence value) {
            dialog.setTitle(value);
        }

        void setMessage(CharSequence value) {
            dialog.setMessage(value);
        }

        private static Activity activityOf(Context context) {
            Context c = context;
            while (c instanceof ContextWrapper) {
                if (c instanceof Activity) return (Activity) c;
                c = ((ContextWrapper) c).getBaseContext();
            }
            return null;
        }
    }
}
