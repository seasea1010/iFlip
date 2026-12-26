// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import android.graphics.Canvas;
import android.graphics.Paint;

/**
 * What the panel shows while iOS is not there yet: iFlip's own mark. Two panels
 * open around their hinge, seen from the side, and the hinge settles into place
 * (the app's icon is this picture).
 *
 * The picture is a function of the time alone and is drawn in its own units: the
 * mark is WIDTH wide, its middle at x = 0, y grows downwards.
 */
final class BootAnimation {
    /** Seconds after which the story has been told; from then on the picture only idles. */
    static final float INTRO = 2.2f;
    /** The mark's width and how far it reaches above and below the origin. */
    static final float WIDTH = 160, TOP = -90, BOTTOM = 90;

    private static final int WHITE = 0xFFFFFFFF, MINT = 0xFF9FD8CB, CORAL = 0xFFE4573D;

    private static final float HINGE_X = -40, PANEL_LEN = 120, PANEL_W = 48, CORNER = 15;
    private static final float HINGE_R = 19, OPEN_DEG = 32;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Draws the picture at `t` seconds, its origin at (cx, cy), `unit` pixels to a unit. */
    void draw(Canvas c, float cx, float cy, float unit, float t) {
        c.save();
        c.translate(cx, cy);
        c.scale(unit, unit);
        float in = cubicOut(seg(t, 0, 0.5f));
        int alpha = (int) (255 * in);
        float open = backOut(seg(t, 0.25f, 1.1f));
        float breath = t < INTRO ? 0 : 0.5f - 0.5f * cos(TAU * (t - INTRO) / 2.8f);
        float deg = OPEN_DEG * open + 1.5f * breath;
        panel(c, -deg, WHITE, alpha);
        panel(c, deg, MINT, alpha);
        float pop = backOut(seg(t, 0.55f, 1.25f));
        float settle = 1 + 0.06f * ring(t - 1.25f, 6, 14);
        fill.setColor(CORAL);
        fill.setAlpha((int) (255 * smooth(seg(t, 0.55f, 0.8f))));
        c.drawCircle(HINGE_X, 0, HINGE_R * pop * settle, fill);
        c.restore();
    }

    /** One panel: a rounded bar from the hinge, turned `deg` degrees around it. */
    private void panel(Canvas c, float deg, int colour, int alpha) {
        c.save();
        c.translate(HINGE_X, 0);
        c.rotate(deg);
        fill.setColor(colour);
        fill.setAlpha(alpha);
        c.drawRoundRect(0, -PANEL_W / 2, PANEL_LEN, PANEL_W / 2, CORNER, CORNER, fill);
        c.restore();
    }

    private static final float TAU = (float) (2 * Math.PI);

    private static float cos(float a) {
        return (float) Math.cos(a);
    }

    private static float seg(float t, float from, float to) {
        return Math.max(0, Math.min(1, (t - from) / (to - from)));
    }

    private static float smooth(float u) {
        return u * u * (3 - 2 * u);
    }

    private static float cubicOut(float u) {
        return 1 - (1 - u) * (1 - u) * (1 - u);
    }

    private static float backOut(float u) {
        float v = u - 1;
        return 1 + v * v * (2.7f * v + 1.7f);
    }

    private static float ring(float dt, float damping, float speed) {
        return dt < 0 || dt > 0.8f ? 0 : (float) (Math.exp(-damping * dt) * Math.cos(speed * dt));
    }
}
