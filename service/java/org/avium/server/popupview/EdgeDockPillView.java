/*
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.Nullable;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.util.TypedValue;
import android.view.View;
import android.view.animation.PathInterpolator;

/**
 * Modern Material 3 / AviumUI edge-attached side-dock pill tab for stashed Pinned Pop-Up Views.
 *
 * <p>Features:
 * <ul>
 *   <li>Flush flat outer edge attached to the left or right screen bezel with generous rounded
 *       inner corners ({@code 18–20dp}), soft unclipped drop shadow, and subtle {@code 1dp}
 *       inner contour hairline border.</li>
 *   <li>Live DayNight and Material You tonal surface adaptation (updates immediately on
 *       configuration / theme changes).</li>
 *   <li>Miniature rounded app icon badge stacked neatly with a crisp directional chevron
 *       ({@code >} on left edge, {@code <} on right edge), or an accent grip pill fallback.</li>
 *   <li>Spring-driven tuck-in entrance, tactile press/peek feedback, interactive horizontal
 *       pull-out stretch, and swift un-tuck retraction.</li>
 * </ul>
 */
final class EdgeDockPillView extends View {

    private static final long TUCK_IN_DURATION_MS = 320L;
    private static final long TUCK_IN_DELAY_MS = 65L;
    private static final long UN_TUCK_DURATION_MS = 135L;
    private static final long PRESS_FEEDBACK_DURATION_MS = 110L;

    private static final PathInterpolator RETRACT_INTERPOLATOR =
            new PathInterpolator(0.3f, 0.0f, 0.8f, 0.15f);
    private static final PathInterpolator PRESS_INTERPOLATOR =
            new PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f);

    private final Paint mSurfacePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mChevronPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGripPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mIconBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path mPillPath = new Path();
    private final Path mChevronPath = new Path();
    private final Path mIconClipPath = new Path();
    private final RectF mPillRect = new RectF();
    private final RectF mStrokeRect = new RectF();
    private final RectF mIconRect = new RectF();
    private final RectF mGripRect = new RectF();
    private final float[] mRadii = new float[8];

    private boolean mIsLeft = true;
    private int mPillWidthPx;
    private int mPillHeightPx;
    private int mShadowPadPx;
    private int mIconSizePx;
    private float mCornerRadiusPx;

    @Nullable private Drawable mAppIcon;
    @Nullable private ValueAnimator mTransitionAnimator;
    @Nullable private ValueAnimator mPressAnimator;
    @Nullable private ValueAnimator mPullResetAnimator;

    private float mSlideFraction = 1.0f; // 0 = tucked into edge, 1 = resting visible
    private float mPressFraction = 0.0f; // 0 = released, 1 = pressed
    private float mInteractivePullPx = 0.0f; // >= 0 pulling away from screen edge

    EdgeDockPillView(Context context) {
        super(context);
        mSurfacePaint.setStyle(Paint.Style.FILL);
        mStrokePaint.setStyle(Paint.Style.STROKE);
        mChevronPaint.setStyle(Paint.Style.STROKE);
        mChevronPaint.setStrokeCap(Paint.Cap.ROUND);
        mChevronPaint.setStrokeJoin(Paint.Join.ROUND);
        mGripPaint.setStyle(Paint.Style.FILL);
        mIconBgPaint.setStyle(Paint.Style.FILL);

        setWillNotDraw(false);
        refreshColors();
    }

    void configure(boolean isLeft, int pillWidthPx, int pillHeightPx,
            int shadowPadPx, int cornerRadiusPx, int iconSizePx,
            @Nullable Drawable appIcon) {
        mIsLeft = isLeft;
        mPillWidthPx = Math.max(1, pillWidthPx);
        mPillHeightPx = Math.max(1, pillHeightPx);
        mShadowPadPx = Math.max(0, shadowPadPx);
        mCornerRadiusPx = Math.max(4f, cornerRadiusPx);
        mIconSizePx = Math.max(1, iconSizePx);
        mAppIcon = appIcon;
        mInteractivePullPx = 0.0f;
        mPressFraction = 0.0f;
        refreshColors();
        invalidate();
    }

    void setAppIcon(@Nullable Drawable appIcon) {
        mAppIcon = appIcon;
        invalidate();
    }

    boolean isLeft() {
        return mIsLeft;
    }

    void setPressedState(boolean pressed) {
        if (mPressAnimator != null) {
            mPressAnimator.cancel();
            mPressAnimator = null;
        }
        final float target = pressed ? 1.0f : 0.0f;
        if (Math.abs(mPressFraction - target) < 0.005f) {
            mPressFraction = target;
            invalidate();
            return;
        }
        mPressAnimator = ValueAnimator.ofFloat(mPressFraction, target);
        mPressAnimator.setDuration(PRESS_FEEDBACK_DURATION_MS);
        mPressAnimator.setInterpolator(PRESS_INTERPOLATOR);
        mPressAnimator.addUpdateListener(anim -> {
            mPressFraction = (float) anim.getAnimatedValue();
            invalidate();
        });
        mPressAnimator.start();
    }

    void setInteractivePull(float pullPx) {
        if (mPullResetAnimator != null) {
            mPullResetAnimator.cancel();
            mPullResetAnimator = null;
        }
        final float maxPull = mShadowPadPx > 0
                ? Math.max(0.0f, mShadowPadPx - dp(2.5f))
                : dp(15.5f);
        final float clamped = Math.max(0.0f, Math.min(maxPull, pullPx));
        if (Math.abs(clamped - mInteractivePullPx) > 0.25f) {
            mInteractivePullPx = clamped;
            invalidate();
        }
    }

    void resetInteractivePullAnimated() {
        if (mPullResetAnimator != null) {
            mPullResetAnimator.cancel();
            mPullResetAnimator = null;
        }
        if (mInteractivePullPx <= 0.25f) {
            mInteractivePullPx = 0.0f;
            invalidate();
            return;
        }
        final float start = mInteractivePullPx;
        mPullResetAnimator = ValueAnimator.ofFloat(start, 0.0f);
        mPullResetAnimator.setDuration(180L);
        mPullResetAnimator.setInterpolator(PRESS_INTERPOLATOR);
        mPullResetAnimator.addUpdateListener(a -> {
            mInteractivePullPx = (float) a.getAnimatedValue();
            invalidate();
        });
        mPullResetAnimator.start();
    }

    void cancelAnimations() {
        if (mTransitionAnimator != null) {
            mTransitionAnimator.cancel();
            mTransitionAnimator = null;
        }
        if (mPressAnimator != null) {
            mPressAnimator.cancel();
            mPressAnimator = null;
        }
        if (mPullResetAnimator != null) {
            mPullResetAnimator.cancel();
            mPullResetAnimator = null;
        }
        mInteractivePullPx = 0.0f;
        mPressFraction = 0.0f;
    }

    /**
     * Smoothly slides the pill out from the screen bezel with an expressive spring settle
     * synchronized with the Pinned window's tuck-in animation.
     */
    void animateTuckIn() {
        cancelAnimations();
        mSlideFraction = 0.0f;
        setAlpha(0.0f);
        setVisibility(VISIBLE);
        invalidate();

        final ValueAnimator anim = ValueAnimator.ofFloat(0.0f, 1.0f);
        anim.setStartDelay(TUCK_IN_DELAY_MS);
        anim.setDuration(TUCK_IN_DURATION_MS);
        anim.addUpdateListener(a -> {
            final float raw = (float) a.getAnimatedValue();
            mSlideFraction = evaluateSpringSettle(raw);
            final float alphaFrac = Math.min(1.0f, raw / 0.42f);
            setAlpha(alphaFrac * alphaFrac * (3.0f - 2.0f * alphaFrac));
            invalidate();
        });
        anim.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mTransitionAnimator == anim) {
                    mTransitionAnimator = null;
                    mSlideFraction = 1.0f;
                    setAlpha(1.0f);
                    invalidate();
                }
            }
        });
        mTransitionAnimator = anim;
        anim.start();
    }

    /** Shows the pill immediately at resting state (e.g. after display rotation while docked). */
    void showImmediate() {
        cancelAnimations();
        mSlideFraction = 1.0f;
        setAlpha(1.0f);
        setVisibility(VISIBLE);
        invalidate();
    }

    /**
     * Swiftly retracts the pill back into the screen bezel as the Pinned window springs back out.
     */
    void animateUnTuck(@Nullable Runnable onEnd) {
        cancelAnimations();
        final float startSlide = mSlideFraction;
        final float startAlpha = getAlpha();
        final ValueAnimator anim = ValueAnimator.ofFloat(0.0f, 1.0f);
        anim.setDuration(UN_TUCK_DURATION_MS);
        anim.setInterpolator(RETRACT_INTERPOLATOR);
        anim.addUpdateListener(a -> {
            final float p = (float) a.getAnimatedValue();
            mSlideFraction = startSlide * (1.0f - p);
            setAlpha(startAlpha * (1.0f - p));
            invalidate();
        });
        anim.addListener(new AnimatorListenerAdapter() {
            private boolean mCanceled = false;

            @Override
            public void onAnimationCancel(Animator animation) {
                mCanceled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (mTransitionAnimator == anim) {
                    mTransitionAnimator = null;
                }
                if (!mCanceled) {
                    setVisibility(GONE);
                    mSlideFraction = 0.0f;
                    setAlpha(0.0f);
                    if (onEnd != null) {
                        onEnd.run();
                    }
                }
            }
        });
        mTransitionAnimator = anim;
        anim.start();
    }

    void hideImmediate() {
        cancelAnimations();
        mSlideFraction = 0.0f;
        setAlpha(0.0f);
        setVisibility(GONE);
    }

    @Override
    protected void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        refreshColors();
        invalidate();
    }

    private void refreshColors() {
        final Configuration cfg = getResources().getConfiguration();
        final boolean isNight = cfg != null
                && (cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;

        final int surfaceColor;
        final int strokeColor;
        final int chevronColor;
        final int gripColor;
        final int shadowColor;
        final int iconBgColor;

        if (isNight) {
            final int neutral = resolveSystemColor(
                    android.R.color.system_neutral1_800, Color.rgb(29, 33, 39));
            surfaceColor = withAlpha(neutral, 238);
            strokeColor = Color.argb(46, 255, 255, 255);
            chevronColor = withAlpha(resolveSystemColor(
                    android.R.color.system_neutral1_100, Color.rgb(241, 244, 248)), 235);
            gripColor = withAlpha(resolveSystemColor(
                    android.R.color.system_accent1_200, Color.rgb(168, 199, 250)), 220);
            shadowColor = Color.argb(120, 0, 0, 0);
            iconBgColor = Color.argb(30, 255, 255, 255);
        } else {
            final int neutral = resolveSystemColor(
                    android.R.color.system_neutral1_50, Color.rgb(245, 247, 250));
            surfaceColor = withAlpha(neutral, 244);
            strokeColor = Color.argb(34, 0, 0, 0);
            chevronColor = withAlpha(resolveSystemColor(
                    android.R.color.system_neutral1_800, Color.rgb(26, 30, 36)), 225);
            gripColor = withAlpha(resolveSystemColor(
                    android.R.color.system_accent1_600, Color.rgb(45, 98, 184)), 210);
            shadowColor = Color.argb(72, 0, 0, 0);
            iconBgColor = Color.argb(18, 0, 0, 0);
        }

        mSurfacePaint.setColor(surfaceColor);
        mSurfacePaint.setShadowLayer(dp(6f), mIsLeft ? dp(2f) : -dp(2f), dp(2f), shadowColor);

        mStrokePaint.setColor(strokeColor);
        mStrokePaint.setStrokeWidth(Math.max(1f, dp(1f)));

        mChevronPaint.setColor(chevronColor);
        mChevronPaint.setStrokeWidth(dp(2.0f));

        mGripPaint.setColor(gripColor);
        mIconBgPaint.setColor(iconBgColor);
    }

    private int resolveSystemColor(int resId, int fallback) {
        try {
            return getContext().getColor(resId);
        } catch (Exception e) {
            return fallback;
        }
    }

    private static int withAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }

    private float dp(float value) {
        return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    /**
     * Normalized underdamped spring curve ({@code zeta = 0.72, omega = 9.2}) yielding a subtle
     * ~3.8% lively settle bounce when the pill docks to the screen edge.
     */
    private static float evaluateSpringSettle(float t) {
        if (t <= 0.0f) {
            return 0.0f;
        }
        if (t >= 1.0f) {
            return 1.0f;
        }
        final double zeta = 0.72;
        final double omega = 9.2;
        final double sqrtTerm = Math.sqrt(1.0 - zeta * zeta);
        final double omegaD = omega * sqrtTerm;
        final double ratio = zeta / sqrtTerm;
        final double raw = 1.0 - Math.exp(-zeta * omega * t)
                * (Math.cos(omegaD * t) + ratio * Math.sin(omegaD * t));
        final double end = 1.0 - Math.exp(-zeta * omega)
                * (Math.cos(omegaD) + ratio * Math.sin(omegaD));
        return (float) (raw / (end > 1e-4 ? end : 1.0));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (mPillWidthPx <= 0 || mPillHeightPx <= 0 || mSlideFraction <= 0.001f) {
            return;
        }

        final int viewW = getWidth();
        final int viewH = getHeight();
        if (viewW <= 0 || viewH <= 0) {
            return;
        }

        final float extraStretch = mInteractivePullPx + mPressFraction * dp(2.5f);
        final float effectiveW = mPillWidthPx + extraStretch;
        final float pressScaleY = 1.0f - 0.04f * mPressFraction;
        final float effectiveH = mPillHeightPx * pressScaleY;
        final float top = (viewH - effectiveH) * 0.5f;
        final float bottom = top + effectiveH;

        // Slide offset: at slideFraction=0 the pill hides completely behind the screen bezel;
        // slight spring overshoot (>1.0) extends width seamlessly from the bezel with zero gap.
        final float visibleSlideW = effectiveW * mSlideFraction;
        final float left;
        final float right;
        if (mIsLeft) {
            left = -dp(2f); // slight bleed past x=0 keeps flat bezel seam razor clean
            right = Math.max(0f, visibleSlideW);
        } else {
            right = viewW + dp(2f);
            left = Math.min(viewW, viewW - visibleSlideW);
        }
        if (right <= left + 1f) {
            return;
        }

        mPillRect.set(left, top, right, bottom);
        final float r = Math.min(mCornerRadiusPx, Math.min((right - left) * 0.55f, effectiveH * 0.5f));
        if (mIsLeft) {
            mRadii[0] = 0f;
            mRadii[1] = 0f;
            mRadii[2] = r;
            mRadii[3] = r;
            mRadii[4] = r;
            mRadii[5] = r;
            mRadii[6] = 0f;
            mRadii[7] = 0f;
        } else {
            mRadii[0] = r;
            mRadii[1] = r;
            mRadii[2] = 0f;
            mRadii[3] = 0f;
            mRadii[4] = 0f;
            mRadii[5] = 0f;
            mRadii[6] = r;
            mRadii[7] = r;
        }

        // 1. Pill tonal surface + soft drop shadow
        mPillPath.reset();
        mPillPath.addRoundRect(mPillRect, mRadii, Path.Direction.CW);
        canvas.drawPath(mPillPath, mSurfacePaint);

        // 2. Subtle 1dp inner contour hairline stroke
        final float halfStroke = mStrokePaint.getStrokeWidth() * 0.5f;
        mStrokeRect.set(
                mIsLeft ? left - halfStroke : left + halfStroke,
                top + halfStroke,
                mIsLeft ? right - halfStroke : right + halfStroke,
                bottom - halfStroke);
        mPillPath.reset();
        mPillPath.addRoundRect(mStrokeRect, mRadii, Path.Direction.CW);
        canvas.drawPath(mPillPath, mStrokePaint);

        // Compute content center inside the visible portion of the pill.
        final float contentLeft = mIsLeft ? 0f : left;
        final float contentRight = mIsLeft ? right : viewW;
        final float centerX = (contentLeft + contentRight) * 0.5f;
        final float centerY = (top + bottom) * 0.5f;

        if (mAppIcon != null) {
            // Miniature rounded app icon badge in upper slot + crisp directional chevron below
            final float iconSize = Math.min(mIconSizePx, (contentRight - contentLeft) - dp(10f));
            if (iconSize >= dp(4f)) {
                final float gap = dp(6f);
                final float chevronH = dp(9f);
                final float totalContentH = iconSize + gap + chevronH;
                final float iconTop = centerY - totalContentH * 0.5f;
                final float iconLeft = centerX - iconSize * 0.5f;

                mIconRect.set(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize);
                final float iconCorner = iconSize * 0.30f;
                canvas.drawRoundRect(mIconRect, iconCorner, iconCorner, mIconBgPaint);

                final int saveCount = canvas.save();
                mIconClipPath.reset();
                mIconClipPath.addRoundRect(mIconRect, iconCorner, iconCorner, Path.Direction.CW);
                canvas.clipPath(mIconClipPath);
                mAppIcon.setBounds(
                        Math.round(mIconRect.left), Math.round(mIconRect.top),
                        Math.round(mIconRect.right), Math.round(mIconRect.bottom));
                mAppIcon.draw(canvas);
                canvas.restoreToCount(saveCount);

                final float chevronCenterY = mIconRect.bottom + gap + chevronH * 0.5f;
                drawChevron(canvas, centerX, chevronCenterY, dp(4.2f), chevronH * 0.5f);
            }
        } else {
            // Fallback: sleek Material 3 accent grip capsule + directional chevron
            final float gripW = dp(3f);
            final float gripH = dp(18f);
            final float gripX = mIsLeft ? (centerX - dp(4.5f)) : (centerX + dp(4.5f));
            mGripRect.set(
                    gripX - gripW * 0.5f, centerY - gripH * 0.5f,
                    gripX + gripW * 0.5f, centerY + gripH * 0.5f);
            canvas.drawRoundRect(mGripRect, gripW * 0.5f, gripW * 0.5f, mGripPaint);

            final float chevronX = mIsLeft ? (centerX + dp(3.5f)) : (centerX - dp(3.5f));
            drawChevron(canvas, chevronX, centerY, dp(4.5f), dp(5.5f));
        }
    }

    private void drawChevron(Canvas canvas, float cx, float cy, float halfW, float halfH) {
        mChevronPath.reset();
        if (mIsLeft) {
            // Pointing right (>) to pull out from left screen edge
            mChevronPath.moveTo(cx - halfW * 0.55f, cy - halfH);
            mChevronPath.lineTo(cx + halfW * 0.65f, cy);
            mChevronPath.lineTo(cx - halfW * 0.55f, cy + halfH);
        } else {
            // Pointing left (<) to pull out from right screen edge
            mChevronPath.moveTo(cx + halfW * 0.55f, cy - halfH);
            mChevronPath.lineTo(cx - halfW * 0.65f, cy);
            mChevronPath.lineTo(cx + halfW * 0.55f, cy + halfH);
        }
        canvas.drawPath(mChevronPath, mChevronPaint);
    }
}
