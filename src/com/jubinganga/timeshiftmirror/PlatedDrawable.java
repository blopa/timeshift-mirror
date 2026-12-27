package com.jubinganga.timeshiftmirror;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.CornerPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

/**
 * A "plated" surface: an outlined face sitting on a hard offset plate that peeks out
 * below and to the right. A pressable surface sinks onto its plate while pressed.
 *
 * The drawable's bounds include the plate, so the face is smaller than the bounds by
 * `plate` on the right and bottom; views using it add that to their padding.
 */
final class PlatedDrawable extends Drawable {
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint plateFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path face = new Path();

    private final float plate;
    private final float outline;
    private final float radius;
    private final float cut;
    private final int seed;
    private final boolean pressable;
    private final int intrinsicW, intrinsicH;

    private float press;            // 0 = resting, 1 = sunk onto the plate
    private ValueAnimator animator;

    /**
     * @param radius corner rounding, px
     * @param cut    chamfer size, px; 0 draws a plain rounded rectangle
     * @param seed   varies which corners get the big cuts, so neighbours don't all match
     */
    PlatedDrawable(Scope.Tone tone, float plate, float outline, float radius, float cut,
                   String seed, boolean pressable, int intrinsicW, int intrinsicH) {
        this.plate = plate;
        this.outline = outline;
        this.radius = radius;
        this.cut = cut;
        this.seed = seed == null ? 0 : seed.hashCode();
        this.pressable = pressable;
        this.intrinsicW = intrinsicW;
        this.intrinsicH = intrinsicH;

        fill.setStyle(Paint.Style.FILL);
        fill.setColor(tone.fill);
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeWidth(outline);
        edge.setStrokeJoin(Paint.Join.ROUND);
        edge.setColor(tone.outline);
        plateFill.setStyle(Paint.Style.FILL_AND_STROKE);
        plateFill.setStrokeWidth(outline);
        plateFill.setStrokeJoin(Paint.Join.ROUND);
        plateFill.setColor(tone.plate);
        if (cut > 0) {
            CornerPathEffect soften = new CornerPathEffect(radius);
            fill.setPathEffect(soften);
            edge.setPathEffect(soften);
            plateFill.setPathEffect(soften);
        }
    }

    /** How far the face (and the content on it) is currently shifted, px. */
    float travel() {
        return plate * press;
    }

    @Override
    protected void onBoundsChange(Rect b) {
        face.reset();
        float half = outline / 2f;
        float l = b.left + half, t = b.top + half;
        float r = b.right - plate - half, bot = b.bottom - plate - half;
        if (r <= l || bot <= t) return;

        if (cut <= 0) {
            face.addRoundRect(l, t, r, bot, radius, radius, Path.Direction.CW);
            return;
        }

        // Chamfered corners: one diagonal pair gets the big cut, the other a small one.
        float max = Math.min(r - l, bot - t) / 3f;
        float big = Math.min(cut, max), small = big * 0.35f;
        boolean flip = (seed & 1) != 0;
        float tl = flip ? small : big, tr = flip ? big : small;
        float br = flip ? small : big, bl = flip ? big : small;
        face.moveTo(l + tl, t);
        face.lineTo(r - tr, t);
        face.lineTo(r, t + tr);
        face.lineTo(r, bot - br);
        face.lineTo(r - br, bot);
        face.lineTo(l + bl, bot);
        face.lineTo(l, bot - bl);
        face.lineTo(l, t + tl);
        face.close();
    }

    @Override
    public void draw(Canvas canvas) {
        if (face.isEmpty()) return;
        if (plate > 0) {
            int s = canvas.save();
            canvas.translate(plate, plate);
            canvas.drawPath(face, plateFill);
            canvas.restoreToCount(s);
        }
        int s = canvas.save();
        float d = travel();
        canvas.translate(d, d);
        canvas.drawPath(face, fill);
        if (outline > 0) canvas.drawPath(face, edge);
        canvas.restoreToCount(s);
    }

    @Override
    public boolean isStateful() {
        return pressable;
    }

    @Override
    protected boolean onStateChange(int[] state) {
        if (!pressable) return false;
        boolean pressed = false;
        for (int s : state) {
            if (s == android.R.attr.state_pressed) pressed = true;
        }
        float target = pressed ? 1f : 0f;
        if (target == press && animator == null) return false;

        if (animator != null) animator.cancel();
        animator = ValueAnimator.ofFloat(press, target);
        animator.setDuration(70);
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) {
                press = (Float) a.getAnimatedValue();
                invalidateSelf();
            }
        });
        animator.start();
        return true;
    }

    @Override public int getIntrinsicWidth()  { return intrinsicW; }
    @Override public int getIntrinsicHeight() { return intrinsicH; }
    @Override public void setAlpha(int alpha) {}
    @Override public void setColorFilter(ColorFilter cf) {}
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
