package com.sonicorca.s2hd;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.Log;
import android.util.SparseArray;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import org.libsdl.app.SDLActivity;

import java.io.InputStream;

/**
 * On-screen touch controls drawn over the SDL surface.
 *
 * Architecture adapted from open-source Android Sonic ports:
 *  - sonicmania-mobile (RSDKv5 TouchControlsView / TouchPadInputDevice):
 *    every finger is captured by pointer id, each finger owns one control and
 *    produces a button bitmask. After each event the masks of all fingers are
 *    OR-ed; only the difference with the previous aggregate mask is sent to
 *    the game. Releasing a finger therefore always releases exactly the bits
 *    it held (no stuck keys), and the D-pad is a 45-degree sector wheel with a
 *    dead zone, giving the eight directions including the diagonals.
 *  - sonic-r-android (TouchControlsEditView): normalised control positions,
 *    per-control scale, opacity and visibility settings.
 *
 * For this port the aggregate mask is translated into SDL key events
 * (SDLActivity.onNativeKeyDown/Up) - the same scancodes SonicOrca.Controller
 * reads for player 1 - which is immediate and needs no Activity round trip.
 *
 * Sprites are cut from android/touch_controls.png (round pad bases, golden
 * direction ring, pause icon and arrow glyph).
 *
 * Button semantics: D-pad = navigation/movement, A = jump + menu confirm,
 * B = secondary action + menu back, pause = pause + menu select, gear =
 * HUD settings. Android Back is forwarded as Escape by MainActivity.
 */
public class TouchOverlayView extends View {

    private static final String TAG = "S2HD";
    private static final String PREFS = "s2hd_touch_controls";

    // Virtual pad bits (same layout as TouchPadButtons in sonicmania-mobile).
    private static final int B_UP = 1 << 0;
    private static final int B_DOWN = 1 << 1;
    private static final int B_LEFT = 1 << 2;
    private static final int B_RIGHT = 1 << 3;
    private static final int B_JUMP = 1 << 4;
    private static final int B_ACTION = 1 << 5;
    private static final int B_START = 1 << 6;

    private static final int[] BITS = {B_UP, B_DOWN, B_LEFT, B_RIGHT, B_JUMP, B_ACTION, B_START};
    // Scancodes read by SonicOrca.Controller for player 1 and by the menus:
    // arrows navigate, A = jump / confirm, S = secondary action / menu back,
    // Enter = pause / menu select.
    private static final int[] KEYS = {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_ENTER
    };

    private static final int CTRL_NONE = 0;
    private static final int CTRL_DPAD = 1;
    private static final int CTRL_JUMP = 2;
    private static final int CTRL_ACTION = 3;
    private static final int CTRL_START = 4;

    // Sprite-sheet regions (512x512 sheet, white background), measured from
    // the actual element bounds in android/touch_controls.png.
    private static final Rect SHEET_DPAD = new Rect(1, 2, 253, 253);
    private static final Rect SHEET_JUMP = new Rect(258, 2, 510, 254);
    private static final Rect SHEET_ACTION = new Rect(16, 328, 184, 496);
    private static final Rect SHEET_RING = new Rect(257, 257, 511, 511);
    private static final Rect SHEET_PAUSE = new Rect(160, 258, 224, 322);
    private static final Rect SHEET_ARROW = new Rect(93, 258, 158, 322);

    private static final int GOLD = 0xFFFFD200;
    private static final int WHITE = 0xFFFFFFFF;

    private final Paint basePaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint spritePaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint panelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint uiPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF dst = new RectF();
    private final Rect src = new Rect();

    private Bitmap dpadBase;
    private Bitmap jumpBase;
    private Bitmap actionBase;
    private Bitmap ring;
    private Bitmap pauseIcon;
    private Bitmap arrow;

    private final SharedPreferences prefs;
    private float scale = 1f;
    private float opacity = 1f;
    private boolean hudVisible = true;
    private boolean settingsOpen;

    // pointer id -> {control, current button mask}
    private final SparseArray<int[]> pointers = new SparseArray<>();
    private int mask;

    private Layout layout = new Layout();

    private static final class Layout {
        float u;
        float dpadCx, dpadCy, dpadR, dpadDead;
        float jumpCx, jumpCy, jumpR;
        float actionCx, actionCy, actionR;
        final RectF pause = new RectF();
        float gearCx, gearCy, gearR;
        final RectF panel = new RectF();
        final RectF[] cells = new RectF[6];

        boolean inDpad(float x, float y) {
            float dx = x - dpadCx, dy = y - dpadCy, r = dpadR * 1.35f;
            return dx * dx + dy * dy <= r * r;
        }

        boolean inJump(float x, float y) {
            float dx = x - jumpCx, dy = y - jumpCy, r = jumpR * 1.3f;
            return dx * dx + dy * dy <= r * r;
        }

        boolean inAction(float x, float y) {
            float dx = x - actionCx, dy = y - actionCy, r = actionR * 1.45f;
            return dx * dx + dy * dy <= r * r;
        }

        boolean inPause(float x, float y) {
            float pad = pause.height() * 0.5f;
            return x >= pause.left - pad && x <= pause.right + pad
                    && y >= pause.top - pad && y <= pause.bottom + pad;
        }

        boolean inGear(float x, float y) {
            return Math.hypot(x - gearCx, y - gearCy) <= gearR * 1.5f;
        }
    }

    public TouchOverlayView(Context context) {
        super(context);
        setFocusable(false);
        setClickable(false);
        setKeepScreenOn(true);
        setHapticFeedbackEnabled(true);
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        scale = prefs.getFloat("scale", 1f);
        opacity = prefs.getFloat("opacity", 1f);
        hudVisible = prefs.getBoolean("visible", true);

        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(Typeface.DEFAULT_BOLD);
        panelPaint.setColor(0xCC101018);
        arrowPaint.setColorFilter(null);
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
        dpadBase = cutKeyed(sheet, SHEET_DPAD, true);
        jumpBase = cutKeyed(sheet, SHEET_JUMP, true);
        actionBase = cutKeyed(sheet, SHEET_ACTION, true);
        // The ring is an outline: its enclosed centre must be transparent so
        // the pad underneath stays visible.
        ring = cutKeyed(sheet, SHEET_RING, false);
        pauseIcon = cutKeyed(sheet, SHEET_PAUSE, true);
        arrow = cutArrow(sheet, SHEET_ARROW);
    }

    /**
     * Crop a region and make the white sheet background transparent.
     *
     * Only the white area connected to the border is keyed out (flood fill),
     * so white details enclosed inside a sprite (the arrow glyphs of the
     * D-pad, the pause bars, highlights) stay opaque instead of becoming
     * holes that let the game show through.
     */
    private static Bitmap cutKeyed(Bitmap sheet, Rect region, boolean keepInteriorWhite) {
        Bitmap bmp = Bitmap.createBitmap(sheet, region.left, region.top, region.width(), region.height())
                .copy(Bitmap.Config.ARGB_8888, true);
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] pixels = new int[w * h];
        bmp.getPixels(pixels, 0, w, 0, 0, w, h);
        if (!keepInteriorWhite) {
            for (int i = 0; i < pixels.length; i++) {
                if (isSheetWhite(pixels[i])) pixels[i] = 0;
            }
            bmp.setPixels(pixels, 0, w, 0, 0, w, h);
            return bmp;
        }
        boolean[] outside = new boolean[pixels.length];
        int[] queue = new int[pixels.length];
        int head = 0, tail = 0;
        // Seed the flood fill with every white pixel on the region border.
        for (int x = 0; x < w; x++) {
            tail = seed(pixels, outside, queue, tail, x);
            tail = seed(pixels, outside, queue, tail, (h - 1) * w + x);
        }
        for (int y = 0; y < h; y++) {
            tail = seed(pixels, outside, queue, tail, y * w);
            tail = seed(pixels, outside, queue, tail, y * w + w - 1);
        }
        while (head < tail) {
            int index = queue[head++];
            int x = index % w, y = index / w;
            if (x > 0) tail = seed(pixels, outside, queue, tail, index - 1);
            if (x + 1 < w) tail = seed(pixels, outside, queue, tail, index + 1);
            if (y > 0) tail = seed(pixels, outside, queue, tail, index - w);
            if (y + 1 < h) tail = seed(pixels, outside, queue, tail, index + w);
        }
        for (int i = 0; i < pixels.length; i++) {
            if (outside[i]) pixels[i] = 0;
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h);
        return bmp;
    }

    private static int seed(int[] pixels, boolean[] outside, int[] queue, int tail, int index) {
        if (outside[index] || !isSheetWhite(pixels[index])) return tail;
        outside[index] = true;
        queue[tail++] = index;
        return tail;
    }

    private static boolean isSheetWhite(int c) {
        int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
        return ((c >>> 24) != 0) && r > 235 && g > 235 && b > 235;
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
        Layout l = new Layout();
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return l;
        float u = Math.min(w, h);
        l.u = u;
        float marginX = w * 0.03f, marginY = h * 0.05f;

        // D-pad: big, bottom-left.
        l.dpadR = u * 0.185f * scale;
        l.dpadCx = marginX + l.dpadR;
        l.dpadCy = h - marginY - l.dpadR;
        l.dpadDead = l.dpadR * 0.22f;

        // Jump: bottom-right, inset from the screen edge.
        l.jumpR = u * 0.135f * scale;
        l.jumpCx = w - marginX - l.jumpR;
        l.jumpCy = h - marginY - l.jumpR;

        // Secondary action button, above-left of jump.
        l.actionR = u * 0.095f * scale;
        l.actionCx = l.jumpCx - l.jumpR - l.actionR - u * 0.035f;
        l.actionCy = h - marginY - l.actionR;
        if (l.actionCx - l.actionR < l.dpadCx + l.dpadR)
            l.actionCx = Math.min(w - marginX - l.actionR, l.dpadCx + l.dpadR + l.actionR);
        if (l.actionCx + l.actionR > l.jumpCx - l.jumpR)
            l.actionCy = l.jumpCy - l.jumpR - l.actionR - u * 0.02f;

        // Pause / start: top-right corner.
        float pauseSize = u * 0.13f * scale;
        l.pause.set(w - marginX - pauseSize, marginY,
                w - marginX, marginY + pauseSize);

        // Settings gear just left of the pause icon.
        l.gearR = pauseSize * 0.26f;
        l.gearCx = l.pause.left - l.gearR * 1.9f;
        l.gearCy = l.pause.centerY();

        // Settings panel under the pause button (3 x 2 cells).
        float pw = Math.min(w * 0.52f, u * 1.15f);
        float ph = u * 0.30f;
        float px = w - marginX - pw, py = l.pause.bottom + marginY;
        l.panel.set(px, py, px + pw, py + ph);
        float cw = pw / 3f, ch = ph / 2f;
        for (int row = 0; row < 2; row++) {
            for (int col = 0; col < 3; col++) {
                l.cells[row * 3 + col] = new RectF(
                        px + col * cw, py + row * ch,
                        px + (col + 1) * cw, py + (row + 1) * ch);
            }
        }
        return l;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        layout = computeLayout();
    }

    // ---------------------------------------------------------------- input

    /** Send only the bits that changed to SDL (adapted from TouchPadInputDevice). */
    private void applyMask() {
        int newMask = 0;
        for (int i = 0; i < pointers.size(); i++) newMask |= pointers.valueAt(i)[1];
        if (newMask == mask) return;
        int changed = mask ^ newMask;
        for (int i = 0; i < BITS.length; i++) {
            int bit = BITS[i];
            if ((changed & bit) == 0) continue;
            try {
                if ((newMask & bit) != 0) SDLActivity.onNativeKeyDown(KEYS[i]);
                else SDLActivity.onNativeKeyUp(KEYS[i]);
            } catch (Throwable t) {
                Log.w(TAG, "SDL key dispatch failed for bit " + bit, t);
            }
        }
        boolean pressed = (newMask & ~mask & (B_JUMP | B_ACTION | B_START)) != 0;
        mask = newMask;
        if (pressed) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        invalidate();
    }

    /** Eight-way sector wheel with a dead zone (from sonicmania-mobile). */
    private int dpadMask(float x, float y) {
        float dx = x - layout.dpadCx, dy = y - layout.dpadCy;
        if (dx * dx + dy * dy < layout.dpadDead * layout.dpadDead) return 0;
        double ang = Math.toDegrees(Math.atan2(-dy, dx)); // 0 = right, 90 = up
        if (ang < 0) ang += 360;
        int sector = (int) Math.floor(((ang + 22.5) % 360) / 45);
        switch (sector) {
            case 0: return B_RIGHT;
            case 1: return B_RIGHT | B_UP;
            case 2: return B_UP;
            case 3: return B_UP | B_LEFT;
            case 4: return B_LEFT;
            case 5: return B_LEFT | B_DOWN;
            case 6: return B_DOWN;
            default: return B_DOWN | B_RIGHT;
        }
    }

    private int[] capture(float x, float y) {
        if (layout.inPause(x, y)) return new int[]{CTRL_START, B_START};
        if (layout.inJump(x, y)) return new int[]{CTRL_JUMP, B_JUMP};
        if (layout.inAction(x, y)) return new int[]{CTRL_ACTION, B_ACTION};
        if (layout.inDpad(x, y)) return new int[]{CTRL_DPAD, dpadMask(x, y)};
        return new int[]{CTRL_NONE, 0};
    }

    private void updatePointer(int[] p, float x, float y) {
        if (p[0] == CTRL_DPAD) p[1] = dpadMask(x, y);
    }

    private void toggleSettings(boolean open) {
        settingsOpen = open;
        pointers.clear();
        applyMask();
        invalidate();
    }

    private void handleSettingsTap(float x, float y) {
        int index = -1;
        for (int i = 0; i < layout.cells.length; i++) {
            if (layout.cells[i] != null && layout.cells[i].contains(x, y)) { index = i; break; }
        }
        switch (index) {
            case 0: scale = Math.max(0.7f, Math.round((scale - 0.1f) * 10f) / 10f); break;
            case 1: scale = Math.min(1.4f, Math.round((scale + 0.1f) * 10f) / 10f); break;
            case 2: hudVisible = !hudVisible; if (!hudVisible) settingsOpen = false; break;
            case 3: opacity = Math.max(0.3f, Math.round((opacity - 0.1f) * 10f) / 10f); break;
            case 4: opacity = Math.min(1.0f, Math.round((opacity + 0.1f) * 10f) / 10f); break;
            case 5: settingsOpen = false; break;
            default: return;
        }
        prefs.edit().putFloat("scale", scale).putFloat("opacity", opacity)
                .putBoolean("visible", hudVisible).apply();
        layout = computeLayout();
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (layout.u <= 0) layout = computeLayout();
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int index = event.getActionIndex();
                int id = event.getPointerId(index);
                float x = event.getX(index), y = event.getY(index);
                if (layout.inGear(x, y)) {
                    toggleSettings(!settingsOpen);
                    pointers.put(id, new int[]{CTRL_NONE, 0});
                    break;
                }
                if (settingsOpen) {
                    if (layout.panel.contains(x, y)) handleSettingsTap(x, y);
                    else if (!layout.inPause(x, y)) settingsOpen = false;
                    pointers.put(id, new int[]{CTRL_NONE, 0});
                    invalidate();
                    break;
                }
                if (!hudVisible) {
                    pointers.put(id, new int[]{CTRL_NONE, 0});
                    break;
                }
                pointers.put(id, capture(x, y));
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                for (int i = 0; i < event.getPointerCount(); i++) {
                    int[] p = pointers.get(event.getPointerId(i));
                    if (p != null) updatePointer(p, event.getX(i), event.getY(i));
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                pointers.remove(event.getPointerId(event.getActionIndex()));
                break;
            case MotionEvent.ACTION_CANCEL:
                pointers.clear();
                break;
            default:
                break;
        }
        applyMask();
        return true;
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE) {
            pointers.clear();
            applyMask();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        pointers.clear();
        applyMask();
        super.onDetachedFromWindow();
    }

    // ---------------------------------------------------------------- draw

    private int alpha(float value) {
        return Math.max(0, Math.min(255, (int) (value * opacity)));
    }

    private void drawSprite(Canvas canvas, Bitmap bmp, RectF destination, Paint paint) {
        if (bmp == null) return;
        src.set(0, 0, bmp.getWidth(), bmp.getHeight());
        canvas.drawBitmap(bmp, src, destination, paint);
    }

    private void drawArrow(Canvas canvas, float cx, float cy, float angle, float size, int color, int a) {
        if (arrow == null) return;
        canvas.save();
        canvas.translate(cx, cy);
        canvas.rotate(angle);
        arrowPaint.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
        arrowPaint.setAlpha(a);
        dst.set(-size / 2f, -size / 2f, size / 2f, size / 2f);
        drawSprite(canvas, arrow, dst, arrowPaint);
        canvas.restore();
    }

    private void drawCircleBase(Canvas canvas, Bitmap bmp, float cx, float cy, float r) {
        dst.set(cx - r, cy - r, cx + r, cy + r);
        basePaint.setAlpha(alpha(215));
        drawSprite(canvas, bmp, dst, basePaint);
        if (bmp == null) {
            basePaint.setStyle(Paint.Style.FILL);
            basePaint.setColor(0x66808080);
            canvas.drawCircle(cx, cy, r, basePaint);
        }
    }

    private void drawGear(Canvas canvas) {
        int a = alpha(settingsOpen ? 235 : 150);
        uiPaint.setStyle(Paint.Style.FILL);
        uiPaint.setColor(settingsOpen ? GOLD : WHITE);
        uiPaint.setAlpha(a);
        float g = layout.gearR;
        for (int i = 0; i < 3; i++) {
            float y = layout.gearCy + (i - 1) * g * 0.75f;
            canvas.drawRoundRect(layout.gearCx - g, y - g * 0.12f,
                    layout.gearCx + g, y + g * 0.12f, g * 0.12f, g * 0.12f, uiPaint);
            float knob = layout.gearCx + (i == 0 ? -g * 0.45f : i == 1 ? g * 0.45f : 0f);
            canvas.drawCircle(knob, y, g * 0.28f, uiPaint);
        }
    }

    private void drawSettingsPanel(Canvas canvas) {
        panelPaint.setAlpha(alpha(205));
        canvas.drawRoundRect(layout.panel, layout.u * 0.02f, layout.u * 0.02f, panelPaint);
        String[] labels = {
                "SIZE -", "SIZE +", hudVisible ? "HIDE" : "SHOW",
                "ALPHA -", "ALPHA +", "CLOSE"
        };
        textPaint.setTextSize(layout.u * 0.036f);
        for (int i = 0; i < layout.cells.length; i++) {
            RectF cell = layout.cells[i];
            uiPaint.setStyle(Paint.Style.STROKE);
            uiPaint.setStrokeWidth(Math.max(1.5f, layout.u * 0.002f));
            uiPaint.setColor(WHITE);
            uiPaint.setAlpha(alpha(70));
            canvas.drawRoundRect(new RectF(cell.left + 4, cell.top + 4, cell.right - 4, cell.bottom - 4),
                    layout.u * 0.012f, layout.u * 0.012f, uiPaint);
            textPaint.setColor(WHITE);
            textPaint.setAlpha(alpha(230));
            canvas.drawText(labels[i], cell.centerX(),
                    cell.centerY() - (textPaint.ascent() + textPaint.descent()) / 2f, textPaint);
        }
        textPaint.setTextSize(layout.u * 0.026f);
        textPaint.setAlpha(alpha(180));
        textPaint.setColor(WHITE);
        canvas.drawText(String.format("size %.1fx   alpha %d%%", scale, Math.round(opacity * 100)),
                layout.panel.centerX(), layout.panel.top - layout.u * 0.012f, textPaint);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (layout.u <= 0) layout = computeLayout();
        if (getWidth() == 0 || getHeight() == 0) return;

        drawGear(canvas);
        if (settingsOpen) drawSettingsPanel(canvas);

        if (!hudVisible) return;

        // --- D-pad ---------------------------------------------------------
        float r = layout.dpadR;
        drawCircleBase(canvas, dpadBase, layout.dpadCx, layout.dpadCy, r);
        dst.set(layout.dpadCx - r, layout.dpadCy - r, layout.dpadCx + r, layout.dpadCy + r);
        if (ring != null) {
            boolean any = (mask & (B_UP | B_DOWN | B_LEFT | B_RIGHT)) != 0;
            ringPaint.setAlpha(alpha(any ? 255 : 46));
            drawSprite(canvas, ring, dst, ringPaint);
        }
        float offset = r * 0.55f, arrowSize = r * 0.62f;
        drawArrow(canvas, layout.dpadCx - offset, layout.dpadCy, 0, arrowSize,
                (mask & B_LEFT) != 0 ? GOLD : WHITE, alpha((mask & B_LEFT) != 0 ? 255 : 200));
        drawArrow(canvas, layout.dpadCx, layout.dpadCy - offset, 90, arrowSize,
                (mask & B_UP) != 0 ? GOLD : WHITE, alpha((mask & B_UP) != 0 ? 255 : 200));
        drawArrow(canvas, layout.dpadCx + offset, layout.dpadCy, 180, arrowSize,
                (mask & B_RIGHT) != 0 ? GOLD : WHITE, alpha((mask & B_RIGHT) != 0 ? 255 : 200));
        drawArrow(canvas, layout.dpadCx, layout.dpadCy + offset, 270, arrowSize,
                (mask & B_DOWN) != 0 ? GOLD : WHITE, alpha((mask & B_DOWN) != 0 ? 255 : 200));

        // --- A: jump in game, confirm in menus ------------------------------
        drawCircleBase(canvas, jumpBase, layout.jumpCx, layout.jumpCy, layout.jumpR);
        boolean jumpHeld = (mask & B_JUMP) != 0;
        textPaint.setColor(jumpHeld ? GOLD : WHITE);
        textPaint.setAlpha(alpha(jumpHeld ? 255 : 235));
        textPaint.setTextSize(layout.jumpR * 1.15f);
        canvas.drawText("A", layout.jumpCx,
                layout.jumpCy - (textPaint.ascent() + textPaint.descent()) / 2f, textPaint);
        if (jumpHeld) drawHeldRing(canvas, layout.jumpCx, layout.jumpCy, layout.jumpR * 0.9f);

        // --- B: secondary action in game, back in menus ---------------------
        drawCircleBase(canvas, actionBase, layout.actionCx, layout.actionCy, layout.actionR);
        boolean actionHeld = (mask & B_ACTION) != 0;
        textPaint.setColor(actionHeld ? GOLD : WHITE);
        textPaint.setAlpha(alpha(actionHeld ? 255 : 220));
        textPaint.setTextSize(layout.actionR * 1.1f);
        canvas.drawText("B", layout.actionCx,
                layout.actionCy - (textPaint.ascent() + textPaint.descent()) / 2f, textPaint);
        // Small left chevron: B doubles as "back" in the menus.
        drawArrow(canvas, layout.actionCx, layout.actionCy + layout.actionR * 0.62f, 180,
                layout.actionR * 0.45f, actionHeld ? GOLD : WHITE,
                alpha(actionHeld ? 255 : 170));
        if (actionHeld) drawHeldRing(canvas, layout.actionCx, layout.actionCy, layout.actionR * 0.9f);

        // --- pause / start -------------------------------------------------
        spritePaint.setAlpha(alpha(235));
        drawSprite(canvas, pauseIcon, layout.pause, spritePaint);
        if ((mask & B_START) != 0) {
            uiPaint.setStyle(Paint.Style.STROKE);
            uiPaint.setStrokeWidth(Math.max(2f, layout.u * 0.004f));
            uiPaint.setColor(WHITE);
            uiPaint.setAlpha(alpha(255));
            RectF p = new RectF(layout.pause);
            p.inset(-4f, -4f);
            canvas.drawRoundRect(p, layout.u * 0.02f, layout.u * 0.02f, uiPaint);
        }
    }

    private void drawHeldRing(Canvas canvas, float cx, float cy, float r) {
        uiPaint.setStyle(Paint.Style.STROKE);
        uiPaint.setStrokeWidth(Math.max(2f, layout.u * 0.004f));
        uiPaint.setColor(GOLD);
        uiPaint.setAlpha(alpha(255));
        canvas.drawCircle(cx, cy, r, uiPaint);
    }
}
