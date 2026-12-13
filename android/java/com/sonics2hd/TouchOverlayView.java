package com.sonicorca.s2hd;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * On-screen touch controls drawn over the SDL surface.
 *
 * Layout (fractions of view size, landscape):
 *  - floating D-pad, anchor-based, in the bottom-left quadrant
 *  - A (jump) at (0.86, 0.72), B at (0.70, 0.86), C at (0.70, 0.58)
 *  - Start pill at the top centre (0.50, 0.07)
 *
 * Button presses are dispatched to the activity as key events, which
 * SDLActivity turns into SDL keyboard scancodes and SDL game-controller
 * buttons. The same zones are also recognised by the managed input layer
 * (SDL2InputContext) for touches that reach the SDL surface directly.
 */
public class TouchOverlayView extends View {

    private static final float AX = 0.86f, AY = 0.72f;
    private static final float BX = 0.70f, BY = 0.86f;
    private static final float CX = 0.70f, CY = 0.58f;
    private static final float SX = 0.50f, SY = 0.07f;

    private final Paint buttonPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    // pointerId -> keycodes currently held down for that pointer
    private final Map<Integer, Set<Integer>> heldByPointer = new HashMap<>();

    public TouchOverlayView(Context context) {
        super(context);
        setFocusable(false);
        setClickable(false);
        buttonPaint.setColor(Color.argb(70, 255, 255, 255));
        borderPaint.setColor(Color.argb(160, 255, 255, 255));
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(3f);
        textPaint.setColor(Color.argb(220, 255, 255, 255));
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        arrowPaint.setColor(Color.argb(180, 255, 255, 255));
    }

    private float radius() {
        return Math.min(getWidth(), getHeight()) * 0.085f;
    }

    private boolean inButton(float nx, float ny, float cx, float cy, float r) {
        float aspect = getHeight() > 0 ? (float) getWidth() / getHeight() : 1.6f;
        float dx = (nx - cx) * aspect;
        float dy = ny - cy;
        return dx * dx + dy * dy <= r * r;
    }

    /** Returns the keycodes for a touch at normalized position, or null if none. */
    private int[] keysAt(float x, float y) {
        if (getWidth() == 0 || getHeight() == 0) return null;
        float nx = x / getWidth();
        float ny = y / getHeight();
        float r = radius() / Math.min(getWidth(), getHeight()) * (getWidth() > getHeight() ? (float) getHeight() / getWidth() : 1f);
        // inButton() works in height-normalized units (x scaled by aspect).
        float rr = radius() / getHeight();
        if (inButton(nx, ny, AX, AY, rr)) return new int[]{KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_BUTTON_A};
        if (inButton(nx, ny, BX, BY, rr)) return new int[]{KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_BUTTON_B};
        if (inButton(nx, ny, CX, CY, rr)) return new int[]{KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_BUTTON_X};
        if (inButton(nx, ny, SX, SY, rr * 0.8f)) return new int[]{KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BUTTON_START};
        if (nx < 0.35f && ny > 0.45f) {
            // Anchor-relative D-pad is handled by SDL2InputContext for surface
            // touches; here discrete zone hits keep the overlay self-contained.
            float cx = 0.17f, cy = 0.74f;
            if (inButton(nx, ny, cx, cy, rr * 1.6f)) {
                float dx = nx - cx;
                float dy = ny - cy;
                float adx = Math.abs(dx), ady = Math.abs(dy);
                if (adx > ady) return new int[]{dx < 0 ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT};
                return new int[]{dy < 0 ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN};
            }
        }
        return null;
    }

    private void dispatchKey(int keyCode, boolean down) {
        Context ctx = getContext();
        if (!(ctx instanceof Activity)) return;
        long now = SystemClock.uptimeMillis();
        KeyEvent ev = new KeyEvent(now, now, down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, keyCode, 0);
        ((Activity) ctx).dispatchKeyEvent(ev);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        int pointerId = event.getPointerId(event.getActionIndex());
        float x = event.getX(event.getActionIndex());
        float y = event.getY(event.getActionIndex());

        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
                || action == MotionEvent.ACTION_MOVE) {
            // For ACTION_MOVE, recompute for every active pointer.
            boolean consumed = action != MotionEvent.ACTION_MOVE;
            int count = action == MotionEvent.ACTION_MOVE ? event.getPointerCount() : 1;
            for (int i = 0; i < count; i++) {
                int pid = event.getPointerId(i);
                float px = event.getX(i);
                float py = event.getY(i);
                Set<Integer> now = new HashSet<>();
                int[] hit = keysAt(px, py);
                if (hit != null) {
                    consumed = true;
                    for (int k : hit) now.add(k);
                }
                Set<Integer> before = heldByPointer.getOrDefault(pid, new HashSet<>());
                for (int k : now) if (!before.contains(k)) dispatchKey(k, true);
                for (int k : before) if (!now.contains(k)) dispatchKey(k, false);
                if (now.isEmpty()) heldByPointer.remove(pid); else heldByPointer.put(pid, now);
            }
            return consumed;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP
                || action == MotionEvent.ACTION_CANCEL) {
            Set<Integer> before = heldByPointer.remove(pointerId);
            if (before != null) {
                for (int k : before) dispatchKey(k, false);
                return true;
            }
            return false;
        }
        return false;
    }

    private void drawButton(Canvas canvas, float cx, float cy, String label) {
        float r = radius();
        canvas.drawCircle(cx, cy, r, buttonPaint);
        canvas.drawCircle(cx, cy, r, borderPaint);
        textPaint.setTextSize(r * 0.9f);
        canvas.drawText(label, cx, cy + r * 0.32f, textPaint);
    }

    private void drawArrow(Canvas canvas, float cx, float cy, float angleDeg) {
        float r = radius() * 0.45f;
        Path path = new Path();
        double a = Math.toRadians(angleDeg);
        float tipX = cx + (float) Math.cos(a) * r;
        float tipY = cy + (float) Math.sin(a) * r;
        float perpX = (float) -Math.sin(a) * r * 0.55f;
        float perpY = (float) Math.cos(a) * r * 0.55f;
        path.moveTo(tipX, tipY);
        path.lineTo(cx - (float) Math.cos(a) * r * 0.4f + perpX, cy - (float) Math.sin(a) * r * 0.4f + perpY);
        path.lineTo(cx - (float) Math.cos(a) * r * 0.4f - perpX, cy - (float) Math.sin(a) * r * 0.4f - perpY);
        path.close();
        canvas.drawPath(path, arrowPaint);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth(), h = getHeight();
        if (w == 0 || h == 0) return;
        // D-pad (left)
        float dpadX = w * 0.17f, dpadY = h * 0.74f, dpadR = radius() * 1.6f;
        canvas.drawCircle(dpadX, dpadY, dpadR, buttonPaint);
        canvas.drawCircle(dpadX, dpadY, dpadR, borderPaint);
        drawArrow(canvas, dpadX, dpadY - dpadR * 0.55f, -90);
        drawArrow(canvas, dpadX, dpadY + dpadR * 0.55f, 90);
        drawArrow(canvas, dpadX - dpadR * 0.55f, dpadY, 180);
        drawArrow(canvas, dpadX + dpadR * 0.55f, dpadY, 0);
        // Action buttons (right)
        drawButton(canvas, w * AX, h * AY, "A");
        drawButton(canvas, w * BX, h * BY, "B");
        drawButton(canvas, w * CX, h * CY, "C");
        // Start pill (top centre)
        float sx = w * SX, sy = h * SY;
        float pw = radius() * 1.5f, ph = radius() * 0.42f;
        canvas.drawRoundRect(sx - pw, sy - ph, sx + pw, sy + ph, ph, ph, buttonPaint);
        canvas.drawRoundRect(sx - pw, sy - ph, sx + pw, sy + ph, ph, ph, borderPaint);
        textPaint.setTextSize(ph * 0.95f);
        canvas.drawText("START", sx, sy + ph * 0.34f, textPaint);
    }
}
