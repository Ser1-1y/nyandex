/*
 * Copyright 2026 Nyandex contributors.
 *
 * Nyandex: Yandex Music patches for Morphe Patcher.
 * Licensed under the GNU General Public License v3.0; see LICENSE and NOTICE.
 */

package app.nyandex.extension.yandexmusic.glow;

import android.content.Context;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

/**
 * The glow itself: soft rounded rings in the cover's colour that spread out from behind the cover
 * and get brighter on each beat.
 *
 * <p>Compose lays the view out at the top left corner of the cover carousel, as wide as the
 * carousel, and draws it before the carousel, that is, behind the cover. The rings are larger
 * than the view, so its parent must not clip it.
 *
 * <p>The view redraws itself only while it is on the screen, the glow is turned on and music plays
 * on this device; otherwise it shows a still halo and costs nothing.
 */
final class GlowView extends View {
    private static final int RINGS = 4;
    /** Each ring repeats the one inside it this many 10 ms blocks later, so a beat runs outwards. */
    private static final int RING_DELAY = 5;
    /** At most about 60 redraws a second, also on a 120 Hz screen. */
    private static final long FRAME_NANOS = 14_000_000L;
    private static final long CHECK_NANOS = 1_000_000_000L;
    /** A change smaller than this is not worth a redraw. */
    private static final float STEP = 0.004f;
    /** The level of the still halo. */
    private static final float REST = 0.45f;
    private static final float EASE = 0.12f;
    private static final float COVER_CORNER_DP = 8f;
    private static final int NO_COVER_COLOR = 0xFFD8DCE6;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Rect visible = new Rect();
    private final float density;
    private final float[] rings = new float[RINGS];
    private final float[] drawn = new float[RINGS + 1];
    private float body = REST;
    private float blurRadius;
    private int color;
    private boolean colorSet;

    private boolean attached;
    private boolean windowVisible;
    /** The switch of the settings page, and the system setting that removes animations. */
    private boolean enabled = true;
    private boolean motion = true;
    private boolean ticking;
    private long sampledNanos;
    private long checkedNanos;

    private final Runnable tick = this::tick;
    private final Runnable start = this::start;

    GlowView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        paint.setStyle(Paint.Style.FILL);
        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    /** As wide as allowed and as high as the cover, which is a square between the side paddings. */
    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED ? 0 : MeasureSpec.getSize(widthSpec);
        int height = Math.max(0, Math.round(width - 2 * CoverGlow.coverPadding() * density));
        int heightMode = MeasureSpec.getMode(heightSpec);
        if (heightMode == MeasureSpec.EXACTLY) {
            height = MeasureSpec.getSize(heightSpec);
        } else if (heightMode == MeasureSpec.AT_MOST) {
            height = Math.min(height, MeasureSpec.getSize(heightSpec));
        }
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        windowVisible = getWindowVisibility() == VISIBLE;
        // The rings are drawn outside the view's bounds.
        ViewParent parent = getParent();
        for (int level = 0; level < 2 && parent instanceof ViewGroup; level++) {
            ((ViewGroup) parent).setClipChildren(false);
            ((ViewGroup) parent).setClipToPadding(false);
            parent = parent.getParent();
        }
        start();
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        stop();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = visibility == VISIBLE;
        if (windowVisible) start(); else stop();
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        // Back from the settings page, where the switch may have changed.
        if (hasWindowFocus) start();
    }

    /** Another cover: a new colour, or a new padding and so a new size. */
    void coverChanged() {
        colorSet = false;
        requestLayout();
        invalidate();
    }

    /** Called from the playback thread when sound is written while the view sleeps. */
    void wake() {
        post(start);
    }

    private boolean onScreen() {
        return attached && windowVisible && isShown();
    }

    private void start() {
        if (!onScreen()) return;
        readSettings();
        CoverGlow.listen(this, enabled && motion);
        invalidate();
        if (!ticking && enabled && motion) {
            ticking = true;
            postOnAnimation(tick);
        }
    }

    private void stop() {
        ticking = false;
        removeCallbacks(tick);
        removeCallbacks(start);
        CoverGlow.listen(this, false);
    }

    private void readSettings() {
        enabled = CoverGlow.enabled(getContext());
        try {
            motion = Settings.Global.getFloat(getContext().getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f;
        } catch (Throwable throwable) {
            motion = true;
        }
    }

    /** Once per screen frame while animating: take the new levels and redraw if they changed. */
    private void tick() {
        if (!ticking) return;
        if (!onScreen()) {
            stop();
            return;
        }
        long now = System.nanoTime();
        if (now - checkedNanos > CHECK_NANOS) {
            checkedNanos = now;
            readSettings();
            if (!enabled || !motion) {
                stop();
                invalidate();
                return;
            }
            // Composed but moved off the screen (a collapsed player): look again in a second.
            if (!getGlobalVisibleRect(visible)) {
                postDelayed(tick, 1000);
                return;
            }
        }
        if (now - sampledNanos < FRAME_NANOS) {
            postOnAnimation(tick);
            return;
        }
        sampledNanos = now;
        boolean playing = CoverGlow.follow(now);
        boolean moving = false;
        for (int ring = 0; ring < RINGS; ring++) {
            float target = playing ? CoverGlow.pulse(ring * RING_DELAY) : 0f;
            rings[ring] = playing ? target : rings[ring] + (target - rings[ring]) * EASE;
            if (Math.abs(rings[ring] - drawn[ring]) > STEP) moving = true;
        }
        body = playing ? CoverGlow.body() : body + (REST - body) * EASE;
        if (Math.abs(body - drawn[RINGS]) > STEP) moving = true;

        if (moving) invalidate();
        if (playing || moving) {
            postOnAnimation(tick);
        } else {
            // A still halo until sound is written again.
            ticking = false;
            CoverGlow.sleep(this);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!enabled || !motion) return;
        float left = CoverGlow.coverPadding() * density;
        float side = getWidth() - 2 * left;
        if (side <= 0) return;

        if (!colorSet) {
            color = glowColor(CoverGlow.coverColor());
            colorSet = true;
        }
        float blur = Math.max(1f, side * 0.035f);
        if (blur != blurRadius) {
            blurRadius = blur;
            paint.setMaskFilter(new BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL));
        }
        paint.setColor(color);
        float corner = COVER_CORNER_DP * density;
        for (int ring = RINGS - 1; ring >= 0; ring--) {
            float pulse = rings[ring];
            float reach = side * (0.085f + 0.105f * ring);
            float grow = reach * (0.78f + 0.12f * body + 0.38f * pulse);
            float alpha = (0.20f - 0.035f * ring) * (0.40f + 0.20f * body + 0.75f * pulse);
            paint.setAlpha(Math.round(255 * Math.min(1f, alpha)));
            rect.set(left - grow, -grow, left + side + grow, side + grow);
            // The corner does not change with the pulse, so the blurred corner is drawn once and reused.
            float radius = corner + reach * 0.45f;
            canvas.drawRoundRect(rect, radius, radius, paint);
            drawn[ring] = pulse;
        }
        drawn[RINGS] = body;
    }

    /** The cover's colour made bright and vivid enough to read as light on a dark player. */
    static int glowColor(int cover) {
        if (cover == 0) return NO_COVER_COLOR;
        float[] hsv = new float[3];
        Color.colorToHSV(cover, hsv);
        if (hsv[1] > 0.08f) hsv[1] = Math.min(1f, hsv[1] * 1.25f + 0.05f);
        hsv[2] = Math.max(hsv[2], 0.85f);
        return Color.HSVToColor(hsv);
    }
}
