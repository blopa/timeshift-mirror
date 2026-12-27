package com.jubinganga.timeshiftmirror;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/** A bold rounded chevron, pointing up or down; the icon of the show/hide handle. */
final class Chevron extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private boolean up;

    Chevron(Context ctx) {
        super(ctx);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Scope.dp(ctx, 3));
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setColor(Scope.TEXT_PRIMARY);
    }

    void setPointsUp(boolean up) {
        if (this.up != up) {
            this.up = up;
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float s = paint.getStrokeWidth() / 2f;
        float w = getWidth(), h = getHeight();
        path.reset();
        if (up) {
            path.moveTo(s, h - s);
            path.lineTo(w / 2f, s);
            path.lineTo(w - s, h - s);
        } else {
            path.moveTo(s, s);
            path.lineTo(w / 2f, h - s);
            path.lineTo(w - s, s);
        }
        canvas.drawPath(path, paint);
    }
}
