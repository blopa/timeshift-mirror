package com.jubinganga.timeshiftmirror;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Scope's "background pattern": a near-black surface with faint grain and a sparse scatter
 * of lime line art (zigzags, arcs, rings, dots). It shows wherever the camera picture
 * doesn't, i.e. before the first frame and in the bars around a "Fit" picture.
 *
 * Marks are placed one per grid cell from a fixed seed, so the pattern is evenly spread
 * and identical on every launch.
 */
final class BackdropPattern {
    private static final int BASE = 0xFF0A0A0A;

    // Musclog's Scope background palette (dark): brand tints at 18-20 % opacity.
    private static final int ZIGZAG = 0x33C8F736;
    private static final int ARC    = 0x2E8FB41F;
    private static final int RING   = 0x339A9A9A;
    private static final int DOT    = 0x33D6FA5E;
    private static final int GRAIN  = 0x17EFEFEF;

    private final float cell, stroke;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final List<Path> paths = new ArrayList<Path>();
    private final List<Integer> colors = new ArrayList<Integer>();
    private final List<Boolean> filled = new ArrayList<Boolean>();
    private float[] grain = new float[0];
    private final Paint grainPaint = new Paint();

    BackdropPattern(Context ctx) {
        cell = Scope.dp(ctx, 110);
        stroke = Scope.dp(ctx, 2);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        grainPaint.setColor(GRAIN);
        grainPaint.setStrokeWidth(Scope.dp(ctx, 1.5f));
        grainPaint.setStrokeCap(Paint.Cap.ROUND);
    }

    void build(int w, int h) {
        paths.clear();
        colors.clear();
        filled.clear();
        Random rnd = new Random(7);

        int cols = Math.max(1, (int) (w / cell)), rows = Math.max(1, (int) (h / cell));
        float cw = w / (float) cols, ch = h / (float) rows;
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                if (rnd.nextFloat() < 0.4f) continue;           // leave some cells empty
                float x = c * cw + cw * (0.2f + 0.6f * rnd.nextFloat());
                float y = r * ch + ch * (0.2f + 0.6f * rnd.nextFloat());
                Path p = new Path();
                int kind = rnd.nextInt(4);
                if (kind == 0) {                                // zigzag
                    float seg = stroke * 4, amp = stroke * 2.5f;
                    p.moveTo(x, y);
                    for (int i = 1; i <= 5; i++) p.lineTo(x + i * seg, y + (i % 2 == 0 ? 0 : -amp * 2));
                    add(p, ZIGZAG, false);
                } else if (kind == 1) {                         // arc
                    float rad = stroke * 12;
                    p.addArc(new RectF(x - rad, y - rad, x + rad, y + rad), rnd.nextInt(360), 140);
                    add(p, ARC, false);
                } else if (kind == 2) {                         // ring
                    p.addCircle(x, y, stroke * 3, Path.Direction.CW);
                    add(p, RING, false);
                } else {                                        // dots
                    for (int i = 0; i < 3; i++) p.addCircle(x + i * stroke * 5, y, stroke * 1.2f, Path.Direction.CW);
                    add(p, DOT, true);
                }
            }
        }

        int n = Math.max(0, (int) (w * h / (cell * cell) * 14));
        grain = new float[n * 2];
        for (int i = 0; i < n; i++) {
            grain[i * 2] = rnd.nextFloat() * w;
            grain[i * 2 + 1] = rnd.nextFloat() * h;
        }
    }

    private void add(Path p, int color, boolean fill) {
        paths.add(p);
        colors.add(color);
        filled.add(fill);
    }

    void draw(Canvas canvas) {
        canvas.drawColor(BASE);
        if (grain.length > 0) canvas.drawPoints(grain, grainPaint);
        paint.setStrokeWidth(stroke);
        for (int i = 0; i < paths.size(); i++) {
            paint.setColor(colors.get(i));
            paint.setStyle(filled.get(i) ? Paint.Style.FILL : Paint.Style.STROKE);
            canvas.drawPath(paths.get(i), paint);
        }
    }
}
