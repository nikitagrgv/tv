package com.tvspam.agent;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.view.Surface;
import android.view.SurfaceControl;

/**
 * Draws the phone pointer's cursor and calibration targets on top of everything.
 *
 * These are plain SurfaceFlinger layers, which the adb shell user may create without an app
 * or a window. Moving the cursor only moves its layer, nothing is redrawn. The system removes
 * the layers when this process ends, so nothing stays on screen after a disconnect.
 *
 * Written for the projector's Android 11 (hidden setPosition, buffer queue layers).
 */
final class Overlay {

    private static final int CURSOR_SIZE = 52;
    /** Where the arrow's tip is in its layer; that is the point the cursor points at. */
    private static final int CURSOR_TIP = 4;

    private final int width;
    private final int height;
    private SurfaceControl cursor;
    private SurfaceControl targets;
    private boolean cursorShown;

    Overlay(int width, int height) {
        this.width = width;
        this.height = height;
    }

    void moveCursor(float x, float y) {
        if (cursor == null) {
            cursor = layer("tvspam cursor", CURSOR_SIZE, CURSOR_SIZE, 2);
            draw(cursor, Overlay::paintCursor);
        }
        SurfaceControl.Transaction t = new SurfaceControl.Transaction();
        t.setPosition(cursor, x - CURSOR_TIP, y - CURSOR_TIP);
        if (!cursorShown) t.setVisibility(cursor, true);
        t.apply();
        cursorShown = true;
    }

    void hideCursor() {
        if (cursorShown) new SurfaceControl.Transaction().setVisibility(cursor, false).apply();
        cursorShown = false;
    }

    /** Show the points in {@code xy} (x, y pairs) with one of them active, and a line of text. */
    void showTargets(int active, float[] xy, String text) {
        if (targets == null) targets = layer("tvspam targets", width, height, 1);
        draw(targets, c -> paintTargets(c, active, xy, text));
        new SurfaceControl.Transaction().setVisibility(targets, true).apply();
    }

    void hideTargets() {
        if (targets == null) return;
        new SurfaceControl.Transaction().setVisibility(targets, false).apply();
        targets.release();   // a full-screen buffer, don't keep it around
        targets = null;
    }

    private static SurfaceControl layer(String name, int w, int h, int order) {
        SurfaceControl sc = new SurfaceControl.Builder()
                .setName(name)
                .setBufferSize(w, h)
                .setFormat(PixelFormat.TRANSLUCENT)
                .build();
        new SurfaceControl.Transaction().setLayer(sc, Integer.MAX_VALUE - 10 + order).apply();
        return sc;
    }

    private interface Painter {
        void paint(Canvas c);
    }

    private static void draw(SurfaceControl sc, Painter painter) {
        Surface surface = new Surface(sc);
        Canvas c = surface.lockCanvas(null);
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
        painter.paint(c);
        surface.unlockCanvasAndPost(c);
        surface.release();
    }

    /** The usual arrow: white with a dark outline, so it shows on any background. */
    private static void paintCursor(Canvas c) {
        float[] xy = {0, 0, 0, 34, 8, 26.5f, 13.5f, 39.5f, 19.5f, 37, 14, 24.5f, 24.5f, 24.5f};
        Path arrow = new Path();
        arrow.moveTo(CURSOR_TIP, CURSOR_TIP);
        for (int i = 2; i < xy.length; i += 2) arrow.lineTo(CURSOR_TIP + xy[i], CURSOR_TIP + xy[i + 1]);
        arrow.close();
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(5);
        p.setColor(0xE6101418);
        c.drawPath(arrow, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.WHITE);
        c.drawPath(arrow, p);
    }

    private void paintTargets(Canvas c, int active, float[] xy, String text) {
        c.drawColor(0xB0000000);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        for (int i = 0; i * 2 + 1 < xy.length; i++) {
            float x = xy[i * 2], y = xy[i * 2 + 1];
            boolean on = i == active;
            int color = on ? 0xFFFFD54F : i < active ? 0xFF66BB6A : 0xFF78909C;
            float r = on ? 38 : 18;
            p.setColor(color);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(on ? 5 : 3);
            c.drawCircle(x, y, r, p);
            if (on) {
                c.drawLine(x - r - 14, y, x - 10, y, p);
                c.drawLine(x + 10, y, x + r + 14, y, p);
                c.drawLine(x, y - r - 14, x, y - 10, p);
                c.drawLine(x, y + 10, x, y + r + 14, p);
            }
            p.setStyle(Paint.Style.FILL);
            c.drawCircle(x, y, 5, p);
        }
        p.setColor(Color.WHITE);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTextSize(30);
        p.setTypeface(Typeface.DEFAULT);   // app_process has no fonts until this class is loaded
        c.drawText(text, width / 2f, height * 0.33f, p);
    }
}
