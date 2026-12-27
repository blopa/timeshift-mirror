package com.jubinganga.timeshiftmirror;

import android.content.Context;
import android.graphics.Canvas;
import android.widget.LinearLayout;

/**
 * A LinearLayout whose background is a {@link PlatedDrawable}. While the face sinks onto
 * its plate the content sinks with it, like Musclog's plated buttons.
 */
final class PlatedLayout extends LinearLayout {
    private PlatedDrawable face;
    private final int plate;

    PlatedLayout(Context ctx, int plate) {
        super(ctx);
        this.plate = plate;
        setOrientation(VERTICAL);
    }

    void setFace(PlatedDrawable d) {
        face = d;
        setBackground(d);
    }

    /** Padding of the face's content; the plate's width is added on the right and bottom. */
    void padFace(int l, int t, int r, int b) {
        setPadding(l, t, r + plate, b + plate);
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        float d = face == null ? 0f : face.travel();
        if (d == 0f) {
            super.dispatchDraw(canvas);
            return;
        }
        int s = canvas.save();
        canvas.translate(d, d);
        super.dispatchDraw(canvas);
        canvas.restoreToCount(s);
    }
}
