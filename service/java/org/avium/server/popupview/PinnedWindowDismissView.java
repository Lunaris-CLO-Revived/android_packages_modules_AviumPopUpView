/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import static android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
import static android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
import static android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
import static android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
import static android.view.WindowManager.LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS;
import static android.view.WindowManager.LayoutParams.TYPE_PINNED_WINDOW_DISMISS_HINT;

import android.animation.TimeInterpolator;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewPropertyAnimator;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;

/**
 * Dismiss-zone hint view shown while dragging a Pinned Pop-Up View, with interactive scale pop
 * feedback when the dragged window enters or leaves the top dismiss target.
 */
final class PinnedWindowDismissView extends FrameLayout {

    private static final String TAG = "PinnedWindowDismissView";

    private static final long ANIMATION_START_DELAY_SHOW = 70L;
    private static final long ANIMATION_START_DELAY_HIDE = 0L;
    private static final long DEFAULT_FADE_DURATION = 240L;
    private static final long DEFAULT_FADE_DURATION_DISMISS = 160L;
    private static final float ALPHA_CUTOFF_THRESHOLD = 0.001f;
    private static final float BUTTON_SIZE_DP = 48f;
    private static final float BUTTON_PADDING_DP = 12f;
    private static final float COMPACT_BUTTON_SIZE_DP = 38f;
    private static final float COMPACT_BUTTON_PADDING_DP = 9.5f;
    private static final float DEFAULT_TOP_MARGIN_DP = 10f;
    private static final float CUTOUT_CLEARANCE_TOP_DP = 8f;
    private static final float THRESHOLD_BELOW_BUTTON_DP = 20f;
    private static final float CENTER_CUTOUT_HALF_ZONE_DP = 32f;

    private static final TimeInterpolator DEFAULT_INTERPOLATOR =
            new PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f);
    private static final TimeInterpolator TARGET_POP_INTERPOLATOR =
            new OvershootInterpolator(1.6f);

    private final WindowManager mWindowManager;
    private final Runnable mFadeAnimationEndRunnable;
    private final int mBaseDismissThresholdY;
    private int mDismissThresholdY;

    private ImageView mButtonView;
    private boolean mAddedToWm = false;
    private boolean mIsVisible = false;
    private boolean mButtonSelected = false;
    private Handler mHandler;
    private ViewPropertyAnimator mCurrentAnimation;
    private WindowManager.LayoutParams mWmLayoutParams;

    PinnedWindowDismissView(Context uiContext) {
        super(uiContext);
        mFadeAnimationEndRunnable = () -> {
            updateVisibility();
            if (!mIsVisible) {
                dismiss();
            }
        };
        mWindowManager = uiContext.getSystemService(WindowManager.class);

        final PopUpViewResources res = PopUpViewResources.get();
        mBaseDismissThresholdY = res != null ? res.getPinnedWindowDismissHeight() : 200;
        mDismissThresholdY = mBaseDismissThresholdY;

        if (res != null) {
            final Context resCtx = res.getResContext();
            final int layoutId = res.getLayoutId("pinned_window_dismiss");
            if (resCtx != null && layoutId != 0) {
                LayoutInflater.from(resCtx).inflate(layoutId, this, true);
                final int btnId = res.getId("pinned_window_dismiss_button");
                if (btnId != 0) {
                    mButtonView = findViewById(btnId);
                }
            }
        }
        setAlpha(0.0f);
    }

    void showOnScreen(Looper looper) {
        if (mWindowManager == null) {
            return;
        }
        if (mHandler == null || mHandler.getLooper() != looper) {
            mHandler = new Handler(looper);
        }
        if (Looper.myLooper() != looper) {
            mHandler.post(() -> showOnScreenInternal());
        } else {
            showOnScreenInternal();
        }
    }

    private void showOnScreenInternal() {
        updateLayoutForDisplayCutout();
        if (!mAddedToWm) {
            mWmLayoutParams = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    mDismissThresholdY,
                    TYPE_PINNED_WINDOW_DISMISS_HINT,
                    FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL | FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.RGBA_8888);
            mWmLayoutParams.setTrustedOverlay();
            mWmLayoutParams.layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            mWmLayoutParams.setTitle(TAG);
            mWmLayoutParams.privateFlags |= SYSTEM_FLAG_SHOW_FOR_ALL_USERS;
            mWmLayoutParams.gravity = Gravity.AXIS_SPECIFIED | Gravity.TOP;
            mWmLayoutParams.setFitInsetsTypes(0);
            mWmLayoutParams.x = 0;
            mWmLayoutParams.y = 0;
            try {
                PopUpViewLogger.d(TAG, "start showOnScreen");
                mWindowManager.addView(this, mWmLayoutParams);
                mAddedToWm = true;
            } catch (Exception e) {
                PopUpViewLogger.e(TAG, "addView failed", e);
                mAddedToWm = false;
                return;
            }
        } else if (mWmLayoutParams != null && mWmLayoutParams.height != mDismissThresholdY) {
            mWmLayoutParams.height = mDismissThresholdY;
            try {
                mWindowManager.updateViewLayout(this, mWmLayoutParams);
            } catch (Exception e) {
                PopUpViewLogger.w(TAG, "updateViewLayout failed", e);
            }
        }
        if (mButtonView != null) {
            mButtonView.animate().cancel();
            mButtonView.setScaleX(0.82f);
            mButtonView.setScaleY(0.82f);
            mButtonView.setTranslationY(-16f);
            mButtonView.animate()
                    .scaleX(1.0f)
                    .scaleY(1.0f)
                    .translationY(0f)
                    .setStartDelay(ANIMATION_START_DELAY_SHOW)
                    .setDuration(DEFAULT_FADE_DURATION)
                    .setInterpolator(DEFAULT_INTERPOLATOR)
                    .start();
        }
        animateToVisibility(true, ANIMATION_START_DELAY_SHOW, DEFAULT_FADE_DURATION);
    }

    void hideOnScreen(boolean isDismiss) {
        if (mHandler != null && Looper.myLooper() != mHandler.getLooper()) {
            mHandler.post(() -> hideOnScreenInternal(isDismiss));
        } else {
            hideOnScreenInternal(isDismiss);
        }
    }

    private void hideOnScreenInternal(boolean isDismiss) {
        if (!mAddedToWm) {
            return;
        }
        PopUpViewLogger.d(TAG, "start hideOnScreen isDismiss=" + isDismiss);
        mButtonSelected = false;
        if (mButtonView != null) {
            mButtonView.setSelected(false);
            mButtonView.animate().cancel();
            mButtonView.animate()
                    .scaleX(0.84f)
                    .scaleY(0.84f)
                    .translationY(0f)
                    .setStartDelay(0L)
                    .setDuration(isDismiss ? DEFAULT_FADE_DURATION_DISMISS : DEFAULT_FADE_DURATION)
                    .setInterpolator(DEFAULT_INTERPOLATOR)
                    .start();
        }
        animateToVisibility(false,
                isDismiss ? ANIMATION_START_DELAY_HIDE : 0L,
                isDismiss ? DEFAULT_FADE_DURATION_DISMISS : DEFAULT_FADE_DURATION);
    }

    private void updateLayoutForDisplayCutout() {
        final DisplayMetrics dm = getResources().getDisplayMetrics();
        final float density = dm.density > 0f ? dm.density : 1f;
        int displayW = dm.widthPixels;
        DisplayCutout cutout = null;
        if (mWindowManager != null) {
            final WindowMetrics metrics = mWindowManager.getCurrentWindowMetrics();
            if (metrics != null) {
                if (metrics.getBounds().width() > 0) {
                    displayW = metrics.getBounds().width();
                }
                final WindowInsets insets = metrics.getWindowInsets();
                if (insets != null) {
                    cutout = insets.getDisplayCutout();
                }
            }
        }
        if (cutout == null) {
            final Display display = getDisplay() != null ? getDisplay() : getContext().getDisplay();
            if (display != null) {
                cutout = display.getCutout();
            }
        }
        final Rect topCutout = cutout != null ? cutout.getBoundingRectTop() : null;
        final int centerHalfBand = Math.round(CENTER_CUTOUT_HALF_ZONE_DP * density);
        final int centerX = displayW / 2;
        final boolean hasCenterCutout = topCutout != null && !topCutout.isEmpty()
                && topCutout.right > (centerX - centerHalfBand)
                && topCutout.left < (centerX + centerHalfBand);

        final int buttonSizePx = Math.round(
                (hasCenterCutout ? COMPACT_BUTTON_SIZE_DP : BUTTON_SIZE_DP) * density);
        final int buttonPadPx = Math.round(
                (hasCenterCutout ? COMPACT_BUTTON_PADDING_DP : BUTTON_PADDING_DP) * density);
        final int topMarginPx = hasCenterCutout
                ? topCutout.bottom + Math.round(CUTOUT_CLEARANCE_TOP_DP * density)
                : Math.round(DEFAULT_TOP_MARGIN_DP * density);

        mDismissThresholdY = Math.max(
                mBaseDismissThresholdY,
                topMarginPx + buttonSizePx + Math.round(THRESHOLD_BELOW_BUTTON_DP * density));

        if (mButtonView != null) {
            final FrameLayout.LayoutParams lp =
                    (FrameLayout.LayoutParams) mButtonView.getLayoutParams();
            if (lp != null) {
                lp.width = buttonSizePx;
                lp.height = buttonSizePx;
                lp.topMargin = topMarginPx;
                lp.gravity = Gravity.CENTER_HORIZONTAL | Gravity.TOP;
                mButtonView.setLayoutParams(lp);
            }
            mButtonView.setPadding(buttonPadPx, buttonPadPx, buttonPadPx, buttonPadPx);
        }
    }

    boolean isInRemoveThreshold(float y) {
        return y < mDismissThresholdY;
    }

    boolean isInRemoveThreshold(float x, float y) {
        if (y <= 0f) {
            return true;
        }
        if (y >= mDismissThresholdY) {
            return false;
        }
        final android.content.res.Configuration cfg = getResources().getConfiguration();
        if (cfg != null && cfg.smallestScreenWidthDp >= WindowResizingAlgorithm.LARGE_SCREEN_MIN_SW_DP) {
            final int viewW = getWidth() > 0
                    ? getWidth() : getResources().getDisplayMetrics().widthPixels;
            final float halfZonePx = 140f * getResources().getDisplayMetrics().density;
            return Math.abs(x - viewW * 0.5f) <= halfZonePx;
        }
        return true;
    }

    void setButtonSelected(boolean selected) {
        if (mButtonView != null && mButtonSelected != selected) {
            mButtonSelected = selected;
            mButtonView.setSelected(selected);
            if (selected) {
                PopUpWindowController.getInstance().triggerVibrate();
            }
            mButtonView.animate().cancel();
            final float targetScale = selected ? 1.18f : 1.0f;
            mButtonView.animate()
                    .scaleX(targetScale)
                    .scaleY(targetScale)
                    .translationY(0f)
                    .setStartDelay(0L)
                    .setDuration(selected ? 210L : 170L)
                    .setInterpolator(selected ? TARGET_POP_INTERPOLATOR : DEFAULT_INTERPOLATOR)
                    .start();
        }
    }

    void reset() {
        mIsVisible = false;
        mButtonSelected = false;
        if (mCurrentAnimation != null) {
            mCurrentAnimation.cancel();
            mCurrentAnimation = null;
        }
        setAlpha(0.0f);
        dismiss();
    }

    private void dismiss() {
        if (!mAddedToWm || mWindowManager == null) {
            return;
        }
        if (mHandler != null && Looper.myLooper() != mHandler.getLooper()) {
            mHandler.post(this::dismissInternal);
        } else {
            dismissInternal();
        }
    }

    private void dismissInternal() {
        if (!mAddedToWm || mWindowManager == null) {
            return;
        }
        PopUpViewLogger.d(TAG, "start dismiss");
        mAddedToWm = false;
        try {
            mWindowManager.removeViewImmediate(this);
        } catch (Exception e) {
            PopUpViewLogger.w(TAG, "removeView failed", e);
        }
    }

    private void animateToVisibility(boolean isVisible, long startDelay, long duration) {
        if (mIsVisible != isVisible) {
            mIsVisible = isVisible;
            PopUpViewLogger.d(TAG, "animateToVisibility: isVisible=" + isVisible);
            if (mCurrentAnimation != null) {
                mCurrentAnimation.cancel();
                mCurrentAnimation = null;
            }
            final float finalAlpha = mIsVisible ? 1.0f : 0.0f;
            if (Float.compare(getAlpha(), finalAlpha) != 0) {
                setVisibility(View.VISIBLE);
                mCurrentAnimation = animate().alpha(finalAlpha)
                        .setStartDelay(startDelay)
                        .setInterpolator(DEFAULT_INTERPOLATOR)
                        .setDuration(duration)
                        .withEndAction(mFadeAnimationEndRunnable);
            } else if (!mIsVisible) {
                dismiss();
            }
        }
    }

    private void updateVisibility() {
        if (getAlpha() < ALPHA_CUTOFF_THRESHOLD && getVisibility() != View.INVISIBLE) {
            setVisibility(View.INVISIBLE);
        } else if (getAlpha() > ALPHA_CUTOFF_THRESHOLD && getVisibility() != View.VISIBLE) {
            final int oldFocusability = getDescendantFocusability();
            setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
            setVisibility(View.VISIBLE);
            setDescendantFocusability(oldFocusability);
        }
    }
}
