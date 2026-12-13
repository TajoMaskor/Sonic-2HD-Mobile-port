package com.sonicorca.s2hd;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import org.libsdl.app.SDLActivity;

import java.io.InputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * On-screen touch controls drawn over the SDL surface.
 *
 * The whole control pad is one View. Every finger is tracked by pointer id and
 * its virtual key state is pushed into SDL immediately through
 * {@link SDLActivity#onNativeKeyDown(int)} / {@link SDLActivity#onNativeKeyUp(int)}
 * (no Activity key-event round trip, no per-frame polling).
 *
 * Layout (matches the Sonic 2 mobile style):
 *  - large D-pad (round base + arrows + golden direction ring) bottom-left
 *  - jump button bottom-right, inset so it is never clipped by the screen edge
 *  - pause / start (||) in the top-right corner
 *
 * The D-pad is analogue: while a finger slides, its direction is recomputed
 * from the offset to the pad centre, so all eight directions (including
 * Down+Left and Down+Right) are produced by holding both arrow keys. Several
 * fingers can hold different controls at the same time (e.g. Left + Jump).
 */
public class TouchOverlayView extends View {

    private static final String TAG = "S2HD";

    // Virtual key codes fed to SDL. These are the scancodes the game's
    // Controller already reads for player 1 (arrows, S = jump, Enter = start).
    private static final int KEY_UP = KeyEvent.KEYCODE_DPAD_UP;
    private static final int KEY_DOWN = KeyEvent.KEYCODE_DPAD_DOWN;
    private static final int KEY_LEFT = KeyEvent.KEYCODE_DPAD_LEFT;
    private static final int KEY_RIGHT = KeyEvent.KEYCODE_DPAD_RIGHT;
    private static final int KEY_JUMP = KeyEvent.KEYCODE_S;
    private static final int KEY_START = KeyEvent.KEYCODE_ENTER;

    private static final int[] DIRECTIONS = {KEY_UP, KEY_DOWN, KEY_LEFT, KEY_RIGHT};

    private static final int CONTROL_NONE = 0;
    private static final int CONTROL_DPAD = 1;
    private static final int CONTROL_JUMP = 2;
    private static final int CONTROL_PAUSE = 3;

    // Sprite-sheet regions (the sheet is 512x512, white background).
    private static final Rect SHEET_DPAD = new Rect(0, 0, 254, 254);
    private static final Rect SHEET_JUMP = new Rect(256, 0, 512, 256);
    private static final Rect SHEET_RING = new Rect(256, 256, 512, 512);
    private static final Rect SHEET_PAUSE = new Rect(158, 257, 224, 323);
    private static final Rect SHEET_ARROW = new Rect(91, 256, 158, 323);

    private final Paint basePaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint spritePaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint glyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint highlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF dst = new RectF();
    private final Rect src = new Rect();

    private Bitmap dpadBase;
    private Bitmap jumpBase;
    private Bitmap ring;
    private Bitmap pauseIcon;
    private Bitmap arrow;

    private final Map<Integer, Pointer> pointers = new HashMap<>();
    // keycode -> number of pointers holding it
    private final Map<Integer, Integer> keyRefCount = new HashMap<>();

    private Layout layout = new Layout();

    private static final class Pointer {
        int control = CONTROL_NONE;
        final Set<Integer> keys = new HashSet<>();
    }

    private static final class Layout {
        float dpadCx, dpadCy, dpadR;
        float jumpCx, jumpCy, jumpR;
        final RectF pause = new RectF();

        boolean inDpad(float x, float y) {
            float dx = x - dpadCx, dy = y - dpadCy;
            float r = dpadR * 1.45f;
            return dx * dx + dy * dy <= r * r;
        }

        boolean inJump(float x, float y) {
            float dx = x - jumpCx, dy = y - jumpCy;
            return dx * dx + dy * dy <= jumpR * jumpR;
        }

        boolean inPause(float x, float y) {
            float m = pause.width() * 0.35f;
            return x >= pause.left - m && x <= pause.right + m
                    && y >= pause.top - m && y <= pause.bottom + m;
        }
    }

    public TouchOverlayView(Context context) {
        super(context);
        setFocusable(false);
        setClickable(false);
        setKeepScreenOn(true);
        basePaint.setAlpha(215);
        spritePaint.setAlpha(235);
        ringPaint.setAlpha(255);
        glyphPaint.setColor(0xFFFFFFFF);
        glyphPaint.setStyle(Paint.Style.FILL);
        highlightPaint.setStyle(Paint.Style.STROKE);
        highlightPaint.setStrokeWidth(3f);
        highlightPaint.setColor(0xFFFFD200);
        loadSpriteSheet(context);
    }

    // ---------------------------------------------------------------- sheet

    private void loadSpriteSheet(Context context) {
        Bitmap sheet = null;
        try (InputStream in = context.getAssets().open("touch_controls.png")) {
            sheet = BitmapFactory.decodeStream(in);
        } catch (Exception e) {
            Log.w(TAG, "Touch sprite sheet unavailable, using fallback", e);
        }
        if (sheet == null) return;

        dpadBase = cutKeyed(sheet, SHEET_DPAD);
        jumpBase = cutKeyed(sheet, SHEET_JUMP);
        ring = cutKeyed(sheet, SHEET_RING);
        pauseIcon = cutKeyed(sheet, SHEET_PAUSE);
        arrow = cutArrow(sheet, SHEET_ARROW);
    }

    /** Crop a region and make the white sheet background transparent. */
    private static Bitmap cutKeyed(Bitmap sheet, Rect region) {
        Bitmap bmp = Bitmap.createBitmap(sheet, region.left, region.top, region.width(), region.height())
                .copy(Bitmap.Config.ARGB_8888, true);
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] pixels = new int[w * h];
        bmp.getPixels(pixels, 0, w, 0, 0, w, h);
        for (int i = 0; i < pixels.length; i++) {
            int c = pixels[i];
            int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
            if (r > 235 && g > 235 && b > 235) pixels[i] = 0;
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h);
        return bmp;
    }

    /** Extract the blue chevron as a white glyph with an alpha mask. */
    private static Bitmap cutArrow(Bitmap sheet, Rect region) {
        Bitmap bmp = Bitmap.createBitmap(sheet, region.left, region.top, region.width(), region.height())
                .copy(Bitmap.Config.ARGB_8888, true);
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] pixels = new int[w * h];
        bmp.getPixels(pixels, 0, w, 0, 0, w, h);
        for (int i = 0; i < pixels.length; i++) {
            int c = pixels[i];
            int r = (c >> 16) & 0xFF, b = c & 0xFF;
            int a = Math.max(0, Math.min(255, (b - r) * 2));
            pixels[i] = a < 10 ? 0 : (a << 24) | 0x00FFFFFF;
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h);
        return bmp;
    }

    // --------------------------------------------------------------- layout

    private Layout computeLayout() {
        int w = getWidth(), h = getHeight();
        Layout l = new Layout();
        if (w <= 0 || h <= 0) return l;

        float min = Math.min(w, h);
        // Large D-pad, bottom-left.
        l.dpadR = min * 0.215f;
        float marginX = w * 0.035f;
        float marginY = h * 0.055f;
        l.dpadCx = marginX + l.dpadR;
        l.dpadCy = h - marginY - l.dpadR;

        // Jump button, bottom-right, fully on screen.
        l.jumpR = min * 0.175f;
        float jumpMarginX = Math.max(w * 0.04f, h * 0.05f);
        l.jumpCx = w - jumpMarginX - l.jumpR;
        l.jumpCy = h - marginY - l.jumpR;

        // Pause / start, top-right.
        float pauseSize = Math.min(h * 0.13f, w * 0.09f);
        float pauseMargin = Math.max(h * 0.02f, w * 0.012f);
        l.pause.set(w - pauseMargin - pauseSize, pauseMargin,
                w - pauseMargin, pauseMargin + pauseSize);
        return l;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        layout = computeLayout();
    }

    // ---------------------------------------------------------------- input

    private void pressKey(int key) {
        int count = keyRefCount.containsKey(key) ? keyRefCount.get(key) : 0;
        keyRefCount.put(key, count + 1);
        if (count != 0) return;
        try {
            SDLActivity.onNativeKeyDown(key);
        } catch (Throwable t) {
            Log.w(TAG, "SDL key down failed for " + key, t);
        }
    }

    private void releaseKey(int key) {
        Integer count = keyRefCount.get(key);
        if (count == null) return;
        if (count > 1) {
            keyRefCount.put(key, count - 1);
            return;
        }
        keyRefCount.remove(key);
        try {
            SDLActivity.onNativeKeyUp(key);
        } catch (Throwable t) {
            Log.w(TAG, "SDL key up failed for " + key, t);
        }
    }

    private void applyKeys(Set<Integer> before, Set<Integer> now) {
        for (int k : before) if (!now.contains(k)) releaseKey(k);
        for (int k : now) if (!before.contains(k)) pressKey(k);
    }

    private Set<Integer> directionKeys(float x, float y) {
        Set<Integer> keys = new HashSet<>();
        float r = layout.dpadR;
        if (r <= 0) return keys;
        float dx = (x - layout.dpadCx) / r;
        float dy = (y - layout.dpadCy) / r;
        float length = (float) Math.sqrt(dx * dx + dy * dy);
        if (length < 0.20f) return keys; // centre dead zone
        float nx = dx / length, ny = dy / length;
        // Normalised component > sin(22.5 deg) gives the eight sectors.
        if (nx < -0.40f) keys.add(KEY_LEFT);
        if (nx > 0.40f) keys.add(KEY_RIGHT);
        if (ny < -0.40f) keys.add(KEY_UP);
        if (ny > 0.40f) keys.add(KEY_DOWN);
        return keys;
    }

    private void updatePointer(Pointer p, float x, float y) {
        Set<Integer> now = new HashSet<>();
        if (p.control == CONTROL_DPAD) {
            now.addAll(directionKeys(x, y));
        } else if (p.control == CONTROL_JUMP) {
            now.add(KEY_JUMP);
        } else if (p.control == CONTROL_PAUSE) {
            now.add(KEY_START);
        }
        applyKeys(p.keys, now);
        p.keys.clear();
        p.keys.addAll(now);
    }

    private void releasePointer(int pointerId) {
        Pointer p = pointers.remove(pointerId);
        if (p != null) applyKeys(p.keys, new HashSet<Integer>());
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (layout.dpadR <= 0) layout = computeLayout();
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int index = event.getActionIndex();
                int id = event.getPointerId(index);
                float x = event.getX(index), y = event.getY(index);
                Pointer p = new Pointer();
                if (layout.inPause(x, y)) p.control = CONTROL_PAUSE;
                else if (layout.inJump(x, y)) p.control = CONTROL_JUMP;
                else if (layout.inDpad(x, y)) p.control = CONTROL_DPAD;
                pointers.put(id, p);
                updatePointer(p, x, y);
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                for (int i = 0; i < event.getPointerCount(); i++) {
                    Pointer p = pointers.get(event.getPointerId(i));
                    if (p != null) updatePointer(p, event.getX(i), event.getY(i));
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                releasePointer(event.getPointerId(event.getActionIndex()));
                break;
            }
            case MotionEvent.ACTION_CANCEL: {
                for (Integer id : new HashSet<>(pointers.keySet())) releasePointer(id);
                break;
            }
            default:
                break;
        }
        invalidate();
        return true;
    }

    @Override
    protected void onDetachedFromWindow() {
        for (Integer id : new HashSet<>(pointers.keySet())) releasePointer(id);
        super.onDetachedFromWindow();
    }

    // ---------------------------------------------------------------- draw

    private void drawSprite(Canvas canvas, Bitmap bmp, RectF destination, Paint paint) {
        if (bmp == null) return;
        src.set(0, 0, bmp.getWidth(), bmp.getHeight());
        canvas.drawBitmap(bmp, src, destination, paint);
    }

    private void drawArrow(Canvas canvas, float cx, float cy, float angle, float size, int color) {
        if (arrow == null) return;
        canvas.save();
        canvas.translate(cx, cy);
        canvas.rotate(angle);
        arrowPaint.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
        dst.set(-size / 2f, -size / 2f, size / 2f, size / 2f);
        drawSprite(canvas, arrow, dst, arrowPaint);
        canvas.restore();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (layout.dpadR <= 0) layout = computeLayout();
        int w = getWidth(), h = getHeight();
        if (w == 0 || h == 0) return;

        // --- D-pad ---------------------------------------------------------
        float r = layout.dpadR;
        dst.set(layout.dpadCx - r, layout.dpadCy - r, layout.dpadCx + r, layout.dpadCy + r);
        drawSprite(canvas, dpadBase, dst, basePaint);
        if (dpadBase == null) {
            basePaint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(layout.dpadCx, layout.dpadCy, r, basePaint);
        }

        boolean anyDirection = false;
        for (int k : DIRECTIONS) anyDirection |= keyRefCount.containsKey(k);
        if (ring != null) {
            ringPaint.setAlpha(anyDirection ? 255 : 46);
            drawSprite(canvas, ring, dst, ringPaint);
        }

        float arrowOffset = r * 0.55f;
        float arrowSize = r * 0.62f;
        drawArrow(canvas, layout.dpadCx - arrowOffset, layout.dpadCy, 0,
                arrowSize, keyRefCount.containsKey(KEY_LEFT) ? 0xFFFFD200 : 0xCCFFFFFF);
        drawArrow(canvas, layout.dpadCx, layout.dpadCy - arrowOffset, 90,
                arrowSize, keyRefCount.containsKey(KEY_UP) ? 0xFFFFD200 : 0xCCFFFFFF);
        drawArrow(canvas, layout.dpadCx + arrowOffset, layout.dpadCy, 180,
                arrowSize, keyRefCount.containsKey(KEY_RIGHT) ? 0xFFFFD200 : 0xCCFFFFFF);
        drawArrow(canvas, layout.dpadCx, layout.dpadCy + arrowOffset, 270,
                arrowSize, keyRefCount.containsKey(KEY_DOWN) ? 0xFFFFD200 : 0xCCFFFFFF);

        // --- jump ----------------------------------------------------------
        float jr = layout.jumpR;
        dst.set(layout.jumpCx - jr, layout.jumpCy - jr, layout.jumpCx + jr, layout.jumpCy + jr);
        drawSprite(canvas, jumpBase, dst, basePaint);
        if (jumpBase == null) {
            basePaint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(layout.jumpCx, layout.jumpCy, jr, basePaint);
        }
        boolean jumpHeld = keyRefCount.containsKey(KEY_JUMP);
        drawArrow(canvas, layout.jumpCx, layout.jumpCy, 90,
                jr * 0.95f, jumpHeld ? 0xFFFFD200 : 0xFFFFFFFF);
        if (jumpHeld) {
            highlightPaint.setColor(0xFFFFD200);
            canvas.drawCircle(layout.jumpCx, layout.jumpCy, jr * 0.92f, highlightPaint);
        }

        // --- pause / start -------------------------------------------------
        boolean pauseHeld = keyRefCount.containsKey(KEY_START);
        drawSprite(canvas, pauseIcon, layout.pause, spritePaint);
        if (pauseHeld) {
            highlightPaint.setColor(0xFFFFFFFF);
            RectF p = new RectF(layout.pause);
            p.inset(-4f, -4f);
            canvas.drawRoundRect(p, 12f, 12f, highlightPaint);
        }
    }
}
