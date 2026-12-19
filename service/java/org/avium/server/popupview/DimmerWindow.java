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
 * Renders the bottom/side resize handle bar and handles outside single/double tap actions.
 */
final class DimmerWindow {

    private static final String TAG = "DimmerWindow";
    static final String WIN_TITLE = "MiniWindowDimmer";

    private static final long FADE_IN_ANIMATION_DELAY_MS = 0L;
    private static final long FADE_IN_ANIMATION_DURATION_MS = 260L;
    private static final int WIN_DIM_COLOR = Color.argb(102, 0, 0, 0);
    private static final int WIN_DIM_COLOR_LARGE_SCREEN = Color.argb(36, 0, 0, 0);

    private final Context mUiContext = ActivityThread.currentActivityThread().getSystemUiContext();
    private final Handler mUiHandler = new Handler(UiThread.getHandler().getLooper());
    private final MiniWindowEdgeBarHelper mEdgeBarHelper = new MiniWindowEdgeBarHelper();
    private final LayoutParams mWindowParams = new LayoutParams();
    private final ValueAnimator mFadeInAnimator;

    private PopUpViewWmBridge mBridge;
    private Configuration mOldConfig;
    private DimView mDimView;
    @Nullable private Object mLastDimmerTask;
    private WindowManager mWindowManager;

    private volatile boolean mIsWindowAdded = false;
    private volatile boolean mShowing = false;
    private volatile boolean mSingleTapOnly = false;

    private static final class InstanceHolder {
        private static final DimmerWindow INSTANCE = new DimmerWindow();
    }

    static DimmerWindow getInstance() {
        return InstanceHolder.INSTANCE;
    }

    private DimmerWindow() {
        mFadeInAnimator = ValueAnimator.ofFloat(0.0f, 1.0f);
        mFadeInAnimator.setInterpolator(new PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f));
        mFadeInAnimator.addUpdateListener(valueAnimator -> {
            if (mDimView != null) {
                mDimView.setAlpha((float) valueAnimator.getAnimatedValue());
            }
        });
        mFadeInAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mDimView != null) {
                    mDimView.setAlpha(1.0f);
                }
            }
        });
        mFadeInAnimator.setDuration(FADE_IN_ANIMATION_DURATION_MS);
        mFadeInAnimator.setStartDelay(FADE_IN_ANIMATION_DELAY_MS);
    }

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
                            if (!mSingleTapOnly) {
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
                            if (mSingleTapOnly) {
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
                            if (mSingleTapOnly) {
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
        PopUpViewLogger.d(TAG, "setTask: " + (task != null ? task : "null"));
        if (mLastDimmerTask == task) {
            if (task != null && mIsWindowAdded && !mShowing) {
                updateWindowState(true);
                mEdgeBarHelper.onResizeChanged();
            }
            return;
        }
        if (mIsWindowAdded && mLastDimmerTask != null && task != null) {
            mUiHandler.post(this::removeDimmerWin);
        }
        mLastDimmerTask = task;
        mEdgeBarHelper.setTask(mLastDimmerTask);
        updateWindowState(task != null);
    }

    private void removeDimmerWin() {
        if (getWindowManager() == null || mDimView == null || !mIsWindowAdded) {
            return;
        }
        try {
            mFadeInAnimator.cancel();
            mWindowManager.removeView(mDimView);
            mIsWindowAdded = false;
            mShowing = false;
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
        if (mLastDimmerTask == null || mBridge == null) {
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
        if (mLastDimmerTask == null) {
            return;
        }
        PopUpWindowController.getInstance().moveActivityTaskToBack(
                mLastDimmerTask, MOVE_TO_BACK_TOUCH_OUTSIDE);
    }

    private void updateWindowState(boolean show) {
        mUiHandler.post(() -> {
            if (show) {
                if (!mIsWindowAdded) {
                    addDimmerWin();
                } else {
                    updateDimmerWin(true);
                }
            } else {
                updateDimmerWin(false);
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

    private void addDimmerWin() {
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
        mDimView.setBackgroundColor(resolveDimColor());
        mDimView.setAlpha(0.0f);

        try {
            mWindowManager.addView(mDimView, mWindowParams);
            mIsWindowAdded = true;
            mShowing = true;
            mDimView.setSystemUiVisibility(SYSTEM_UI_FLAG_FULLSCREEN);
            mFadeInAnimator.start();
            PopUpViewLogger.d(TAG, "addDimmerWin: dimmer window added");
        } catch (Exception e) {
            PopUpViewLogger.e(TAG, "addDimmerWin: failed to add dimmer window", e);
        }
    }

    private void updateDimmerWin(boolean show) {
        if (getWindowManager() == null || mDimView == null || mShowing == show) {
            return;
        }
        try {
            if (show) {
                mDimView.setBackgroundColor(resolveDimColor());
                mFadeInAnimator.cancel();
                mDimView.setAlpha(0.0f);
                mFadeInAnimator.start();
            } else {
                mFadeInAnimator.cancel();
                mDimView.setAlpha(0.0f);
            }
            mDimView.setVisibility(show ? View.VISIBLE : View.GONE);
            mShowing = show;
            PopUpViewLogger.d(TAG, "updateDimmerWin: show=" + show);
        } catch (Exception e) {
            PopUpViewLogger.e(TAG, "updateDimmerWin: failed to update dimmer window", e);
        }
    }

    private int resolveDimColor() {
        final Configuration cfg = mUiContext != null
                ? mUiContext.getResources().getConfiguration() : null;
        final boolean largeScreen = cfg != null
                && cfg.smallestScreenWidthDp >= WindowResizingAlgorithm.LARGE_SCREEN_MIN_SW_DP;
        return largeScreen ? WIN_DIM_COLOR_LARGE_SCREEN : WIN_DIM_COLOR;
    }

    private WindowManager getWindowManager() {
        if (mWindowManager == null) {
            mWindowManager = mUiContext.getSystemService(WindowManager.class);
        }
        return mWindowManager;
    }

    void hide() {
        updateWindowState(false);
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
