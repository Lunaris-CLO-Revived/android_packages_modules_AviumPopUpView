/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import static android.content.pm.ActivityInfo.CONFIG_DENSITY;
import static android.content.pm.ActivityInfo.CONFIG_ORIENTATION;
import static android.view.View.SYSTEM_UI_FLAG_FULLSCREEN;
import static android.view.WindowManager.LayoutParams.TYPE_MINI_WINDOW_DIMMER;

import static com.android.server.wm.PopUpViewManagerInternal.MOVE_TO_BACK_TOUCH_OUTSIDE;

import static org.avium.server.popupview.PopUpViewConstants.TAP_ACTION_EXIT;
import static org.avium.server.popupview.PopUpViewConstants.TAP_ACTION_PIN_WINDOW;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.Nullable;
import android.app.ActivityThread;
import android.app.WindowConfiguration;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;
import android.view.animation.PathInterpolator;

import com.android.server.UiThread;
import com.android.server.wm.PopUpViewWmBridge;

/**
 * Dimmer window placed directly beneath the active Mini Window.
 * Renders the bottom/side resize handle bar and handles outside single/double tap actions,
 * with smooth non-blocking fade-out synchronization on dismiss/pin/fullscreen and delayed chrome
 * reveal on Pinned -> Mini expansion.
 */
final class DimmerWindow {

    private static final String TAG = "DimmerWindow";
    static final String WIN_TITLE = "MiniWindowDimmer";

    private static final long FADE_IN_ANIMATION_DURATION_MS = 250L;
    private static final long DEFAULT_FADE_OUT_DURATION_MS = 180L;
    private static final int WIN_DIM_COLOR = Color.argb(102, 0, 0, 0);
    private static final int WIN_DIM_COLOR_LARGE_SCREEN = Color.argb(36, 0, 0, 0);

    private static final PathInterpolator DECELERATE_INTERPOLATOR =
            new PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f);
    private static final PathInterpolator CHROME_REVEAL_INTERPOLATOR =
            new PathInterpolator(0.1f, 0.8f, 0.2f, 1.0f);

    private final Context mUiContext = ActivityThread.currentActivityThread().getSystemUiContext();
    private final Handler mUiHandler = new Handler(UiThread.getHandler().getLooper());
    private final MiniWindowEdgeBarHelper mEdgeBarHelper = new MiniWindowEdgeBarHelper();
    private final LayoutParams mWindowParams = new LayoutParams();

    private PopUpViewWmBridge mBridge;
    private Configuration mOldConfig;
    private DimView mDimView;
    @Nullable private Object mLastDimmerTask;
    private WindowManager mWindowManager;

    private ValueAnimator mFadeInAnimator;
    private ValueAnimator mFadeOutAnimator;
    private ValueAnimator mChromeRevealAnimator;
    private ValueAnimator mDimFractionAnimator;
    private float mInteractiveDimFraction = 1.0f;

    private volatile boolean mIsWindowAdded = false;
    private volatile boolean mShowing = false;
    private volatile boolean mDismissing = false;
    private volatile boolean mSingleTapOnly = false;

    private static final class InstanceHolder {
        private static final DimmerWindow INSTANCE = new DimmerWindow();
    }

    static DimmerWindow getInstance() {
        return InstanceHolder.INSTANCE;
    }

    private DimmerWindow() {}

    void init(PopUpViewWmBridge bridge) {
        mBridge = bridge;
        mEdgeBarHelper.init(bridge);
    }

    private final class DimView extends View {

        private final GestureDetector mGestureDetector;

        DimView(Context context) {
            super(context);
            mEdgeBarHelper.setUp(this);
            mOldConfig = new Configuration(context.getResources().getConfiguration());
            mGestureDetector = new GestureDetector(context,
                    new GestureDetector.SimpleOnGestureListener() {
                        @Override
                        public boolean onSingleTapUp(MotionEvent event) {
                            if (!mSingleTapOnly || mDismissing) {
                                return true;
                            }
                            PopUpViewLogger.d(TAG, "onSingleTapUp: event=" + event);
                            if (!mEdgeBarHelper.isTouchInControls(event.getX(), event.getY())) {
                                dispatchTapAction(
                                        PopUpSettingsConfig.getInstance().getSingleTapAction());
                            }
                            return true;
                        }

                        @Override
                        public boolean onSingleTapConfirmed(MotionEvent event) {
                            if (mSingleTapOnly || mDismissing) {
                                return true;
                            }
                            PopUpViewLogger.d(TAG, "onSingleTapConfirmed: event=" + event);
                            if (!mEdgeBarHelper.isTouchInControls(event.getX(), event.getY())) {
                                dispatchTapAction(
                                        PopUpSettingsConfig.getInstance().getSingleTapAction());
                            }
                            return true;
                        }

                        @Override
                        public boolean onDoubleTap(MotionEvent event) {
                            if (mSingleTapOnly || mDismissing) {
                                return true;
                            }
                            PopUpViewLogger.d(TAG, "onDoubleTap: event=" + event);
                            if (!mEdgeBarHelper.isTouchInControls(event.getX(), event.getY())) {
                                dispatchTapAction(
                                        PopUpSettingsConfig.getInstance().getDoubleTapAction());
                            }
                            return true;
                        }

                        @Override
                        public boolean onScroll(MotionEvent e1, MotionEvent e2,
                                float distanceX, float distanceY) {
                            return mEdgeBarHelper.onScroll(e1, e2, distanceX, distanceY);
                        }
                    });
            mGestureDetector.setIsLongpressEnabled(false);
        }

        private void dispatchTapAction(int action) {
            if (mDismissing) {
                return;
            }
            switch (action) {
                case TAP_ACTION_PIN_WINDOW:
                    enterPinnedWindowingMode();
                    break;
                case TAP_ACTION_EXIT:
                    moveActivityTaskToBack();
                    break;
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (mDismissing) {
                return false;
            }
            boolean handled = mEdgeBarHelper.onTouchEvent(event);
            if (!handled) {
                handled = mGestureDetector.onTouchEvent(event);
            }
            return handled || super.onTouchEvent(event);
        }

        @Override
        protected void onVisibilityChanged(View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            if (changedView == this) {
                mEdgeBarHelper.onVisibilityChanged(visibility);
            }
        }

        @Override
        protected void onConfigurationChanged(Configuration newConfig) {
            super.onConfigurationChanged(newConfig);
            if ((newConfig.diff(mOldConfig) & CONFIG_DENSITY) != 0) {
                onDensityChanged();
            } else if ((newConfig.diff(mOldConfig) & CONFIG_ORIENTATION) != 0) {
                mEdgeBarHelper.onOrientationChanged();
            }
            mOldConfig.setTo(newConfig);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            mEdgeBarHelper.onDraw(canvas);
        }
    }

    @Nullable
    Object getTask() {
        return mLastDimmerTask;
    }

    void setTask(@Nullable Object task) {
        setTaskInternal(task, 0L, 0L, DEFAULT_FADE_OUT_DURATION_MS);
    }

    /**
     * Associates a Mini task and delays the handle-pill chrome reveal until the latter ~45% of
     * the Pinned -> Mini expansion so controls never look cramped while the window is still small.
     */
    void setTaskWithDelayedChrome(@Nullable Object task, long chromeDelayMs, long chromeDurationMs) {
        setTaskInternal(task, chromeDelayMs, chromeDurationMs, DEFAULT_FADE_OUT_DURATION_MS);
    }

    /**
     * Clears the active Mini task and smoothly fades out both scrim and handle chrome over
     * {@code fadeOutDurationMs} while immediately passing touches through to underlying windows.
     */
    void clearTaskWithFadeOut(long fadeOutDurationMs) {
        setTaskInternal(null, 0L, 0L, Math.max(0L, fadeOutDurationMs));
    }

    private void setTaskInternal(@Nullable Object task, long chromeDelayMs,
            long chromeDurationMs, long fadeOutDurationMs) {
        PopUpViewLogger.d(TAG, "setTask: " + (task != null ? task : "null")
                + " chromeDelay=" + chromeDelayMs + " fadeOut=" + fadeOutDurationMs);
        if (mLastDimmerTask == task) {
            if (task != null && mIsWindowAdded && (!mShowing || mDismissing)) {
                updateWindowState(true, chromeDelayMs, chromeDurationMs, 0L);
                mEdgeBarHelper.onResizeChanged();
            }
            return;
        }
        if (mIsWindowAdded && mLastDimmerTask != null && task != null) {
            mUiHandler.post(this::removeDimmerWin);
        }
        mLastDimmerTask = task;
        if (task != null) {
            mEdgeBarHelper.setTask(mLastDimmerTask);
            updateWindowState(true, chromeDelayMs, chromeDurationMs, 0L);
        } else {
            // Keep edge bar bounds intact during smooth fade-out; cleared once fade ends.
            updateWindowState(false, 0L, 0L, fadeOutDurationMs);
        }
    }

    private void cancelAllAnimatorsLocked() {
        if (mFadeInAnimator != null) {
            mFadeInAnimator.cancel();
            mFadeInAnimator = null;
        }
        if (mFadeOutAnimator != null) {
            mFadeOutAnimator.cancel();
            mFadeOutAnimator = null;
        }
        if (mChromeRevealAnimator != null) {
            mChromeRevealAnimator.cancel();
            mChromeRevealAnimator = null;
        }
        if (mDimFractionAnimator != null) {
            mDimFractionAnimator.cancel();
            mDimFractionAnimator = null;
        }
    }

    private void removeDimmerWin() {
        if (getWindowManager() == null || mDimView == null || !mIsWindowAdded) {
            return;
        }
        try {
            cancelAllAnimatorsLocked();
            mWindowManager.removeView(mDimView);
            mIsWindowAdded = false;
            mShowing = false;
            mDismissing = false;
            mDimView = null;
        } catch (Exception e) {
            PopUpViewLogger.e(TAG, "removeDimmerWin: failed to remove dimmer window", e);
        }
    }

    RectF getEdgeBarBounds() {
        return mEdgeBarHelper.getBarTouchBounds();
    }

    boolean canEnterPinnedWindowMode() {
        if (mLastDimmerTask == null || mBridge == null) {
            return false;
        }
        final Object rootTask = mBridge.getRootTask(mLastDimmerTask);
        return rootTask != null
                && WindowConfiguration.isMiniExtWindowMode(mBridge.getWindowingMode(rootTask));
    }

    boolean enterPinnedWindowingMode() {
        if (mLastDimmerTask == null || mBridge == null || mDismissing) {
            return false;
        }
        synchronized (mBridge.getGlobalLock()) {
            final Object rootTask = mBridge.getRootTask(mLastDimmerTask);
            if (rootTask == null
                    || !WindowConfiguration.isMiniExtWindowMode(mBridge.getWindowingMode(rootTask))) {
                return false;
            }
            PopUpViewLogger.d(TAG, "enterPinnedWindowingMode: task=" + rootTask);
            PopUpWindowController.getInstance().enterPinnedWindowingModeFromDimmer(rootTask);
            return true;
        }
    }

    void moveActivityTaskToBack() {
        if (mLastDimmerTask == null || mDismissing) {
            return;
        }
        PopUpWindowController.getInstance().moveActivityTaskToBack(
                mLastDimmerTask, MOVE_TO_BACK_TOUCH_OUTSIDE);
    }

    private void updateWindowState(boolean show, long chromeDelayMs,
            long chromeDurationMs, long fadeOutDurationMs) {
        mUiHandler.post(() -> {
            if (show) {
                if (!mIsWindowAdded) {
                    addDimmerWin(chromeDelayMs, chromeDurationMs);
                } else {
                    showDimmerWin(chromeDelayMs, chromeDurationMs);
                }
            } else {
                fadeOutDimmerWin(fadeOutDurationMs);
            }
        });
    }

    void setSingleTapOnly(boolean singleTapOnly) {
        mSingleTapOnly = singleTapOnly;
    }

    void onDensityChanged() {
        mEdgeBarHelper.updateResources();
        PopUpWindowController.getInstance().findAndExitAllPopUp();
    }

    void onDragResizeChanged(float scale, Rect taskWindowSurfaceBound, boolean isLandscape) {
        mEdgeBarHelper.onDragResizeChanged(scale, taskWindowSurfaceBound, isLandscape);
    }

    void onResizeChanged() {
        mEdgeBarHelper.onResizeChanged();
    }

    /**
     * Dynamically modulates only the backdrop scrim opacity (keeping the resize handle crisp)
     * as the user interactively drags Mini Window toward Pinned or Fullscreen thresholds.
     */
    void setInteractiveDimFraction(float fraction) {
        final float clamped = Math.max(0.35f, Math.min(1.0f, fraction));
        mUiHandler.post(() -> {
            if (mDimFractionAnimator != null) {
                mDimFractionAnimator.cancel();
                mDimFractionAnimator = null;
            }
            mInteractiveDimFraction = clamped;
            if (mDimView != null && mShowing && !mDismissing) {
                mDimView.setBackgroundColor(resolveDimColor(clamped));
            }
        });
    }

    void resetInteractiveDimFractionAnimated() {
        mUiHandler.post(() -> {
            if (mDimFractionAnimator != null) {
                mDimFractionAnimator.cancel();
                mDimFractionAnimator = null;
            }
            if (mDimView == null || !mShowing || mDismissing
                    || Math.abs(mInteractiveDimFraction - 1.0f) < 0.01f) {
                mInteractiveDimFraction = 1.0f;
                return;
            }
            final float start = mInteractiveDimFraction;
            final ValueAnimator anim = ValueAnimator.ofFloat(start, 1.0f);
            anim.setDuration(240L);
            anim.setInterpolator(DECELERATE_INTERPOLATOR);
            anim.addUpdateListener(a -> {
                mInteractiveDimFraction = (float) a.getAnimatedValue();
                if (mDimView != null && mShowing && !mDismissing) {
                    mDimView.setBackgroundColor(resolveDimColor(mInteractiveDimFraction));
                }
            });
            anim.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    if (mDimFractionAnimator == anim) {
                        mDimFractionAnimator = null;
                    }
                }
            });
            mDimFractionAnimator = anim;
            anim.start();
        });
    }

    private void setWindowTouchable(boolean touchable) {
        if (mDimView == null || !mIsWindowAdded || getWindowManager() == null) {
            return;
        }
        final int oldFlags = mWindowParams.flags;
        if (touchable) {
            mWindowParams.flags &= ~LayoutParams.FLAG_NOT_TOUCHABLE;
        } else {
            mWindowParams.flags |= LayoutParams.FLAG_NOT_TOUCHABLE;
        }
        if (mWindowParams.flags != oldFlags) {
            try {
                mWindowManager.updateViewLayout(mDimView, mWindowParams);
            } catch (Exception e) {
                PopUpViewLogger.w(TAG, "setWindowTouchable failed", e);
            }
        }
    }

    private void startChromeReveal(long delayMs, long durationMs) {
        if (mChromeRevealAnimator != null) {
            mChromeRevealAnimator.cancel();
            mChromeRevealAnimator = null;
        }
        if (mDimFractionAnimator != null) {
            mDimFractionAnimator.cancel();
            mDimFractionAnimator = null;
        }
        if (delayMs <= 0L && durationMs <= 0L) {
            mEdgeBarHelper.setChromeReveal(1.0f);
            return;
        }
        mEdgeBarHelper.setChromeReveal(0.0f);
        final ValueAnimator anim = ValueAnimator.ofFloat(0.0f, 1.0f);
        anim.setStartDelay(Math.max(0L, delayMs));
        anim.setDuration(Math.max(1L, durationMs));
        anim.setInterpolator(CHROME_REVEAL_INTERPOLATOR);
        anim.addUpdateListener(a -> mEdgeBarHelper.setChromeReveal((float) a.getAnimatedValue()));
        anim.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mChromeRevealAnimator == anim) {
                    mChromeRevealAnimator = null;
                    if (mShowing && !mDismissing) {
                        mEdgeBarHelper.setChromeReveal(1.0f);
                    }
                }
            }
        });
        mChromeRevealAnimator = anim;
        anim.start();
    }

    private void startFadeIn(float fromAlpha, long delayMs) {
        if (mFadeInAnimator != null) {
            mFadeInAnimator.cancel();
            mFadeInAnimator = null;
        }
        final ValueAnimator anim = ValueAnimator.ofFloat(fromAlpha, 1.0f);
        anim.setInterpolator(DECELERATE_INTERPOLATOR);
        anim.setStartDelay(Math.max(0L, delayMs));
        anim.setDuration(FADE_IN_ANIMATION_DURATION_MS);
        anim.addUpdateListener(a -> {
            if (mDimView != null) {
                mDimView.setAlpha((float) a.getAnimatedValue());
            }
        });
        anim.addListener(new AnimatorListenerAdapter() {
            private boolean mCanceled = false;

            @Override
            public void onAnimationCancel(Animator animation) {
                mCanceled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (mFadeInAnimator == anim) {
                    mFadeInAnimator = null;
                }
                if (!mCanceled && mDimView != null && mShowing && !mDismissing) {
                    mDimView.setAlpha(1.0f);
                }
            }
        });
        mFadeInAnimator = anim;
        anim.start();
    }

    private void addDimmerWin(long chromeDelayMs, long chromeDurationMs) {
        if (getWindowManager() == null) {
            return;
        }
        mWindowParams.type = TYPE_MINI_WINDOW_DIMMER;
        mWindowParams.format = PixelFormat.RGBA_8888;
        mWindowParams.flags = LayoutParams.FLAG_NOT_FOCUSABLE
                | LayoutParams.FLAG_FULLSCREEN;
        mWindowParams.privateFlags = LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS;
        mWindowParams.layoutInDisplayCutoutMode =
                LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        mWindowParams.setFitInsetsTypes(0);
        mWindowParams.gravity = Gravity.LEFT | Gravity.TOP;
        mWindowParams.x = 0;
        mWindowParams.y = 0;
        mWindowParams.setTitle(WIN_TITLE);
        mWindowParams.width = LayoutParams.MATCH_PARENT;
        mWindowParams.height = LayoutParams.MATCH_PARENT;
        mWindowParams.windowAnimations = 0;

        mDimView = new DimView(mUiContext);
        mInteractiveDimFraction = 1.0f;
        mDimView.setBackgroundColor(resolveDimColor(1.0f));
        mDimView.setAlpha(0.0f);

        try {
            mWindowManager.addView(mDimView, mWindowParams);
            mIsWindowAdded = true;
            mShowing = true;
            mDismissing = false;
            mDimView.setSystemUiVisibility(SYSTEM_UI_FLAG_FULLSCREEN);
            startChromeReveal(chromeDelayMs, chromeDurationMs);
            startFadeIn(0.0f, chromeDelayMs > 0L ? 25L : 0L);
            PopUpViewLogger.d(TAG, "addDimmerWin: dimmer window added");
        } catch (Exception e) {
            PopUpViewLogger.e(TAG, "addDimmerWin: failed to add dimmer window", e);
        }
    }

    private void showDimmerWin(long chromeDelayMs, long chromeDurationMs) {
        if (getWindowManager() == null || mDimView == null) {
            return;
        }
        try {
            cancelAllAnimatorsLocked();
            mDismissing = false;
            mShowing = true;
            mInteractiveDimFraction = 1.0f;
            setWindowTouchable(true);
            mDimView.setBackgroundColor(resolveDimColor(1.0f));
            final float startAlpha = mDimView.getVisibility() == View.VISIBLE
                    ? mDimView.getAlpha() : 0.0f;
            mDimView.setVisibility(View.VISIBLE);
            startChromeReveal(chromeDelayMs, chromeDurationMs);
            startFadeIn(startAlpha, chromeDelayMs > 0L ? 25L : 0L);
            PopUpViewLogger.d(TAG, "showDimmerWin: startAlpha=" + startAlpha);
        } catch (Exception e) {
            PopUpViewLogger.e(TAG, "showDimmerWin: failed to show dimmer window", e);
        }
    }

    private void fadeOutDimmerWin(long durationMs) {
        if (getWindowManager() == null || mDimView == null) {
            if (mLastDimmerTask == null) {
                mEdgeBarHelper.setTask(null);
            }
            return;
        }
        if (!mShowing && !mDismissing && mDimView.getVisibility() == View.GONE) {
            if (mLastDimmerTask == null) {
                mEdgeBarHelper.setTask(null);
            }
            return;
        }
        try {
            if (mFadeInAnimator != null) {
                mFadeInAnimator.cancel();
                mFadeInAnimator = null;
            }
            if (mChromeRevealAnimator != null) {
                mChromeRevealAnimator.cancel();
                mChromeRevealAnimator = null;
            }
            if (mFadeOutAnimator != null) {
                mFadeOutAnimator.cancel();
                mFadeOutAnimator = null;
            }

            mDismissing = true;
            mShowing = false;
            // Immediately stop intercepting touches so apps underneath respond right away.
            setWindowTouchable(false);

            final float startAlpha = mDimView.getAlpha();
            if (durationMs <= 0L || startAlpha <= 0.005f) {
                finishFadeOutLocked();
                return;
            }

            final ValueAnimator anim = ValueAnimator.ofFloat(startAlpha, 0.0f);
            anim.setDuration(durationMs);
            anim.setInterpolator(DECELERATE_INTERPOLATOR);
            anim.addUpdateListener(a -> {
                if (mDimView != null) {
                    mDimView.setAlpha((float) a.getAnimatedValue());
                }
            });
            anim.addListener(new AnimatorListenerAdapter() {
                private boolean mCanceled = false;

                @Override
                public void onAnimationCancel(Animator animation) {
                    mCanceled = true;
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    if (mFadeOutAnimator == anim) {
                        mFadeOutAnimator = null;
                    }
                    if (!mCanceled) {
                        finishFadeOutLocked();
                    }
                }
            });
            mFadeOutAnimator = anim;
            anim.start();
            PopUpViewLogger.d(TAG, "fadeOutDimmerWin: duration=" + durationMs);
        } catch (Exception e) {
            PopUpViewLogger.e(TAG, "fadeOutDimmerWin: failed to fade out dimmer window", e);
        }
    }

    private void finishFadeOutLocked() {
        mDismissing = false;
        if (mDimView != null) {
            mDimView.setAlpha(0.0f);
            mDimView.setVisibility(View.GONE);
        }
        if (mLastDimmerTask == null) {
            mEdgeBarHelper.setTask(null);
        }
    }

    private int resolveDimColor(float fraction) {
        final Configuration cfg = mUiContext != null
                ? mUiContext.getResources().getConfiguration() : null;
        final boolean largeScreen = cfg != null
                && cfg.smallestScreenWidthDp >= WindowResizingAlgorithm.LARGE_SCREEN_MIN_SW_DP;
        final int baseColor = largeScreen ? WIN_DIM_COLOR_LARGE_SCREEN : WIN_DIM_COLOR;
        final int alpha = Math.round(Color.alpha(baseColor) * Math.max(0f, Math.min(1f, fraction)));
        return Color.argb(alpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor));
    }

    private WindowManager getWindowManager() {
        if (mWindowManager == null) {
            mWindowManager = mUiContext.getSystemService(WindowManager.class);
        }
        return mWindowManager;
    }

    void hide() {
        fadeOutAndHide(DEFAULT_FADE_OUT_DURATION_MS);
    }

    void fadeOutAndHide(long durationMs) {
        updateWindowState(false, 0L, 0L, Math.max(0L, durationMs));
    }

    void notifyFocusChanged() {
        PopUpViewLogger.d(TAG, "notifyFocusChanged");
    }

    Rect getBounds() {
        if (mDimView != null) {
            return new Rect(mDimView.getLeft(), mDimView.getTop(),
                    mDimView.getRight(), mDimView.getBottom());
        }
        return new Rect();
    }

    void hideMenu() {
        PopUpViewLogger.d(TAG, "hideMenu");
    }
}
