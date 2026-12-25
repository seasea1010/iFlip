// SPDX-License-Identifier: GPL-3.0-or-later

package dev.seasea.iflip;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;

/**
 * What the panel shows while iOS is not there yet: iFlip's own mark. A flip phone
 * opens around its hinge and an apple settles on its lower half, where it stays
 * (the app's icon is this picture).
 *
 * The picture is a function of the time alone and is drawn in its own units: the
 * phone is WIDTH wide, its middle at x = 0, y grows downwards.
 */
final class BootAnimation {
    /** Seconds after which the story has been told; from then on the picture only idles. */
    static final float INTRO = 2.2f;
    /** The phone's width and how far it reaches above and below the origin. */
    static final float WIDTH = 160, TOP = -120, BOTTOM = 110;

    private static final int WHITE = 0xFFF5F5F7, PALE = 0xFFD8E6E2, TEAL = 0xFF0B3B39;
    private static final int RED = 0xFFE5484D, LEAF = 0xFF2E9E5B;

    private static final float HALF_W = 62, TOP_Y = -104, HINGE_Y = -6, BOTTOM_Y = 104, CORNER = 18;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path apple = new Path(), leaf = new Path();

    BootAnimation() {
        apple.moveTo(0, -16);
        apple.cubicTo(8, -26, 24, -28, 34, -18);
        apple.cubicTo(48, -4, 44, 24, 30, 40);
        apple.cubicTo(20, 52, 8, 54, 0, 48);
        apple.cubicTo(-8, 54, -20, 52, -30, 40);
        apple.cubicTo(-44, 24, -48, -4, -34, -18);
        apple.cubicTo(-24, -28, -8, -26, 0, -16);
        apple.close();
        leaf.moveTo(2, -20);
        leaf.cubicTo(6, -38, 20, -48, 36, -48);
        leaf.cubicTo(34, -32, 20, -20, 2, -20);
        leaf.close();
    }

    /** Draws the picture at `t` seconds, its origin at (cx, cy), `unit` pixels to a unit. */
    void draw(Canvas c, float cx, float cy, float unit, float t) {
        c.save();
        c.translate(cx, cy);
        c.scale(unit, unit);
        float in = cubicOut(seg(t, 0, 0.5f));
        int alpha = (int) (255 * in);
        float open = backOut(seg(t, 0.25f, 1.1f));
        float squash = 0.25f + 0.75f * open;
        c.save();
        c.translate(0, HINGE_Y);
        c.scale(1, squash);
        fill.setColor(WHITE);
        fill.setAlpha(alpha);
        c.drawRoundRect(-HALF_W, TOP_Y - HINGE_Y, HALF_W, 2, CORNER, CORNER, fill);
        fill.setColor(TEAL);
        fill.setAlpha((int) (70 * in));
        c.drawRoundRect(-HALF_W + 18, TOP_Y - HINGE_Y + 22, HALF_W - 18, TOP_Y - HINGE_Y + 34, 6, 6, fill);
        c.restore();
        fill.setColor(PALE);
        fill.setAlpha(alpha);
        c.drawRoundRect(-HALF_W, HINGE_Y + 8, HALF_W, BOTTOM_Y, CORNER, CORNER, fill);
        fill.setColor(TEAL);
        fill.setAlpha(alpha);
        c.drawRect(-HALF_W, HINGE_Y, HALF_W, HINGE_Y + 8, fill);
        float drop = seg(t, 0.7f, 1.6f);
        float y = lerp(-190, 52, drop * drop * (3 - 2 * drop));
        float settle = 1 + 0.06f * ring(t - 1.6f, 6, 14);
        float breath = t < INTRO ? 0 : 0.5f - 0.5f * cos(TAU * (t - INTRO) / 2.8f);
        c.save();
        c.translate(0, y);
        c.scale(0.72f * settle, 0.72f * (2 - settle), 0, 48);
        fill.setColor(RED);
        fill.setAlpha((int) (255 * smooth(seg(t, 0.7f, 0.95f)) * (1 - 0.15f * breath)));
        c.drawPath(apple, fill);
        fill.setColor(LEAF);
        fill.setAlpha((int) (255 * smooth(seg(t, 0.7f, 0.95f))));
        c.drawPath(leaf, fill);
        c.restore();
        c.restore();
    }

    private static final float TAU = (float) (2 * Math.PI);

    private static float cos(float a) {
        return (float) Math.cos(a);
    }

    private static float lerp(float a, float b, float u) {
        return a + (b - a) * u;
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
