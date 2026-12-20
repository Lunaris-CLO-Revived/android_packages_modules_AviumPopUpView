/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import android.app.WindowConfiguration;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Paint.Style;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewConfiguration;

import com.android.server.wm.PopUpViewWmBridge;

/**
 * Renders and handles Mini Window chrome handles inside {@link DimmerWindow}:
 * <ul>
 *   <li>Bottom (or phone landscape side) resize pill: drag to resize, shrink to pin, or expand to
 *       fullscreen. On large screens ({@code sw >= 600dp}), always placed cleanly at the bottom
 *       and supports continuous free resizing without snapping back to a single default size.</li>
 *   <li>Large-screen top drag pill ({@code sw >= 600dp}): drag to freely reposition the Mini
 *       Window anywhere across the tablet workspace with magnetic left/right bezel snap.</li>
 * </ul>
 */
final class MiniWindowEdgeBarHelper {

    private static final String TAG = "MiniWindowEdgeBarHelper";

    private static final int EDGE_BAR_COLOR = Color.parseColor("#FFF0F2F2");
    private static final int TOP_HANDLE_COLOR = Color.parseColor("#E6F0F2F2");
    private static final int HANDLE_SHADOW_COLOR = Color.argb(72, 0, 0, 0);
    private static final int ACCENT_FALLBACK_COLOR = Color.parseColor("#FFA8C7FA");

    private static final int DRAG_SCALE_TYPE_NONE = 0;
    private static final int DRAG_SCALE_TYPE_TO_PINNED = 1;
    private static final int DRAG_SCALE_TYPE_TO_FULL = 2;

    private static final float MIN_SCALE = 0.35f;
    private static final float MAX_SCALE_PHONE = 0.98f;
    private static final float MAX_SCALE_PAD = 1.25f;

    private final RectF mBarBounds = new RectF();
    private final RectF mBarTouchBounds = new RectF();
    private final RectF mTopBarBounds = new RectF();
    private final RectF mTopBarTouchBounds = new RectF();
    private final RectF mDrawRect = new RectF();

    private PopUpViewWmBridge mBridge;
    private Paint mPaint;
    private Paint mTopPaint;
    private Object mTask;
    private TaskWindowSurfaceInfo mTaskWindowSurfaceInfo;
    private View mView;

    private int mBarHeight;
    private int mBarMargin;
    private int mBarRadius;
    private int mBarWidth;

    private float mDragSlop;
    private float mChromeReveal = 1.0f;
    private boolean mScrolling = false;
    private boolean mListening = false;

    private int mDragScaleType = DRAG_SCALE_TYPE_NONE;
    private float mStartScale = 1.0f;
    private Point mStartCenterPos = new Point();
    private float mStartX = 0f;
    private float mStartY = 0f;
    private boolean mDragUsesSideBar = false;
    private boolean mDragIsLargeScreen = false;
    private boolean mDragActive = false;
    private boolean mMoveDragActive = false;
    private boolean mMoveScrolling = false;
    private float mCurrentScale = 1.0f;

    void init(PopUpViewWmBridge bridge) {
        mBridge = bridge;
    }

    /**
     * Controls graceful fade & bloom reveal of Mini Window chrome handles (0 = hidden, 1 = full),
     * used during the latter 45% of Pinned -> Mini expansion so handles never appear cramped.
     */
    void setChromeReveal(float progress) {
        final float clamped = Math.max(0.0f, Math.min(1.0f, progress));
        if (Math.abs(mChromeReveal - clamped) > 0.002f) {
            mChromeReveal = clamped;
            if (mView != null) {
                mView.invalidate();
            }
        }
    }

    void onDragResizeChanged(float scale, Rect windowSurfaceBounds, boolean isLandscape) {
        if (mListening && mView != null) {
            mView.postOnAnimation(() -> {
                updateBoundsOnDrag(scale, windowSurfaceBounds, isLandscape);
                mView.invalidate();
            });
        }
    }

    void onResizeChanged() {
        if (mView != null) {
            mView.postOnAnimation(() -> {
                updateBounds();
                mView.invalidate();
            });
        }
    }

    void onVisibilityChanged(int visibility) {
        if (visibility == View.VISIBLE) {
            mListening = true;
            updateBounds();
        } else {
            mScrolling = false;
            mMoveScrolling = false;
            mDragActive = false;
            mMoveDragActive = false;
            mListening = false;
        }
    }

    void onOrientationChanged() {
        if (mListening && mView != null) {
            mView.postOnAnimation(() -> {
                updateBounds();
                mView.invalidate();
            });
        }
    }

    void onDraw(Canvas canvas) {
        if (mChromeReveal <= 0.005f) {
            return;
        }
        final float lengthScale = 0.78f + 0.22f * mChromeReveal;
        if (!mBarBounds.isEmpty() && mPaint != null) {
            final boolean thresholdReached = mScrolling && mDragScaleType != DRAG_SCALE_TYPE_NONE;
            final int baseColor = thresholdReached ? resolveAccentColor() : EDGE_BAR_COLOR;
            mPaint.setColor(baseColor);
            mPaint.setAlpha(Math.round(Color.alpha(baseColor) * mChromeReveal));
            final float interactiveLength = thresholdReached
                    ? lengthScale * 1.12f
                    : (mDragActive ? lengthScale * 1.05f : lengthScale);
            computeRevealedRect(mBarBounds, interactiveLength, mDrawRect);
            if (mDragActive || thresholdReached) {
                final float expandThickness = thresholdReached ? 1.30f : 1.15f;
                expandCrossAxis(mDrawRect, expandThickness);
            }
            final float radius = Math.min(mDrawRect.width(), mDrawRect.height()) * 0.5f;
            canvas.drawRoundRect(mDrawRect, Math.max(mBarRadius, radius),
                    Math.max(mBarRadius, radius), mPaint);
        }
        if (!mTopBarBounds.isEmpty() && mTopPaint != null) {
            final int topColor = mMoveDragActive ? resolveAccentColor() : TOP_HANDLE_COLOR;
            mTopPaint.setColor(topColor);
            mTopPaint.setAlpha(Math.round(Color.alpha(topColor) * mChromeReveal));
            final float interactiveTopLen = mMoveDragActive ? lengthScale * 1.10f : lengthScale;
            computeRevealedRect(mTopBarBounds, interactiveTopLen, mDrawRect);
            if (mMoveDragActive) {
                expandCrossAxis(mDrawRect, 1.20f);
            }
            final float radius = Math.min(mDrawRect.width(), mDrawRect.height()) * 0.5f;
            canvas.drawRoundRect(mDrawRect, Math.max(mBarRadius, radius),
                    Math.max(mBarRadius, radius), mTopPaint);
        }
    }

    private int resolveAccentColor() {
        final Context ctx = getContext();
        if (ctx != null) {
            try {
                return ctx.getColor(android.R.color.system_accent1_200);
            } catch (Exception ignored) {
            }
        }
        return ACCENT_FALLBACK_COLOR;
    }

    private static void expandCrossAxis(RectF rect, float factor) {
        if (rect.width() >= rect.height()) {
            final float halfH = rect.height() * 0.5f * factor;
            final float cy = rect.centerY();
            rect.top = cy - halfH;
            rect.bottom = cy + halfH;
        } else {
            final float halfW = rect.width() * 0.5f * factor;
            final float cx = rect.centerX();
            rect.left = cx - halfW;
            rect.right = cx + halfW;
        }
    }

    private static void computeRevealedRect(RectF src, float lengthScale, RectF out) {
        if (Math.abs(lengthScale - 1.0f) < 0.001f) {
            out.set(src);
            return;
        }
        if (src.width() >= src.height()) {
            final float halfW = src.width() * 0.5f * lengthScale;
            final float cx = src.centerX();
            out.set(cx - halfW, src.top, cx + halfW, src.bottom);
        } else {
            final float halfH = src.height() * 0.5f * lengthScale;
            final float cy = src.centerY();
            out.set(src.left, cy - halfH, src.right, cy + halfH);
        }
    }

    boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
        return true;
    }

    boolean isTouchInControls(float x, float y) {
        return mBarTouchBounds.contains(x, y) || mTopBarTouchBounds.contains(x, y);
    }

    private Rect getCurrentDisplayBounds() {
        final Rect displayBound = new Rect();
        if (mBridge != null && mTask != null) {
            final Object dc = mBridge.getDisplayContent(mTask);
            if (dc != null) {
                mBridge.getDisplayBounds(dc, displayBound);
            }
        }
        return displayBound;
    }

    private int getCurrentDensityDpi() {
        if (mTaskWindowSurfaceInfo != null) {
            return mTaskWindowSurfaceInfo.getDisplayDensityDpi();
        }
        final Context ctx = getContext();
        return ctx != null ? ctx.getResources().getDisplayMetrics().densityDpi
                : WindowResizingAlgorithm.DEFAULT_DENSITY_DPI;
    }

    private boolean isLargeScreenNow(Rect displayBound) {
        return WindowResizingAlgorithm.isLargeScreen(displayBound, getCurrentDensityDpi());
    }

    private boolean isDisplayLandscape(Rect displayBound) {
        return WindowResizingAlgorithm.isDisplayLandscape(displayBound);
    }

    private float getDefaultScaleForTask(Rect displayBound) {
        final Rect bounds = new Rect();
        if (mBridge != null && mTask != null) {
            mBridge.getBounds(mTask, bounds);
        }
        final Configuration cfg = mBridge != null && mTask != null
                ? mBridge.getConfiguration(mTask) : null;
        final int orientation = cfg != null ? cfg.orientation : Configuration.ORIENTATION_PORTRAIT;
        return WindowResizingAlgorithm.getDefaultMiniWindowScale(
                orientation, displayBound, bounds, getCurrentDensityDpi());
    }

    private void handleActionDown(MotionEvent event) {
        final float rawX = event.getRawX();
        final float rawY = event.getRawY();
        if (!mTopBarTouchBounds.isEmpty() && mTopBarTouchBounds.contains(rawX, rawY)) {
            mMoveDragActive = true;
            mMoveScrolling = false;
            mDragActive = false;
            mStartX = rawX;
            mStartY = rawY;
            if (mView != null) {
                mView.invalidate();
            }
            return;
        }
        if (!mBarTouchBounds.contains(rawX, rawY)) {
            mDragActive = false;
            mMoveDragActive = false;
            mStartX = 0f;
            mStartY = 0f;
            return;
        }
        mDragActive = true;
        mMoveDragActive = false;
        mStartX = rawX;
        mStartY = rawY;
        if (mView != null) {
            mView.invalidate();
        }
        final Rect displayBound = getCurrentDisplayBounds();
        mDragIsLargeScreen = isLargeScreenNow(displayBound);
        mDragUsesSideBar = !mDragIsLargeScreen && isDisplayLandscape(displayBound);
        if (mTaskWindowSurfaceInfo != null) {
            mStartScale = mTaskWindowSurfaceInfo.getWindowSurfaceScale();
            mCurrentScale = mStartScale;
            mStartCenterPos = mTaskWindowSurfaceInfo.getWindowCenterPosition();
        }
    }

    private void handleActionMove(MotionEvent event) {
        if (mMoveDragActive && mTask != null) {
            final float dx = event.getRawX() - mStartX;
            final float dy = event.getRawY() - mStartY;
            if (!mMoveScrolling) {
                if (Math.hypot(dx, dy) > mDragSlop) {
                    mMoveScrolling = true;
                    PopUpWindowController.getInstance().startMovingTask(
                            mTask, mStartX, mStartY);
                } else {
                    return;
                }
            }
            PopUpWindowController.getInstance().updateMovingTask(
                    mTask, event.getRawX(), event.getRawY());
            return;
        }
        if (!mDragActive || mTaskWindowSurfaceInfo == null || mTask == null || mView == null) {
            return;
        }
        final float dragDistance = mDragUsesSideBar
                ? (event.getRawX() - mStartX)
                : (event.getRawY() - mStartY);
        if (!mScrolling) {
            if (Math.abs(dragDistance) > mDragSlop) {
                mScrolling = true;
            } else {
                return;
            }
        }

        final Rect displayBound = getCurrentDisplayBounds();
        final float axisLength = mDragUsesSideBar
                ? displayBound.width()
                : displayBound.height();
        if (axisLength <= 0f) {
            return;
        }

        final float maxScale = mDragIsLargeScreen ? MAX_SCALE_PAD : MAX_SCALE_PHONE;
        final float scaleDelta = (dragDistance / axisLength) * 1.2f;
        final float newScale = Math.max(MIN_SCALE, Math.min(maxScale, mStartScale + scaleDelta));
        mCurrentScale = newScale;

        final float defaultScale = getDefaultScaleForTask(displayBound);
        final float exitMin = WindowResizingAlgorithm.getMiniWindowExitMinScale(
                defaultScale, mDragIsLargeScreen);
        final float exitMax = WindowResizingAlgorithm.getMiniWindowExitMaxScale(
                defaultScale, mDragIsLargeScreen);

        int newDragScaleType = DRAG_SCALE_TYPE_NONE;
        if (newScale <= exitMin) {
            newDragScaleType = DRAG_SCALE_TYPE_TO_PINNED;
        } else if (newScale >= exitMax) {
            newDragScaleType = DRAG_SCALE_TYPE_TO_FULL;
        }

        if (newDragScaleType != mDragScaleType) {
            mDragScaleType = newDragScaleType;
            if (mDragScaleType != DRAG_SCALE_TYPE_NONE) {
                PopUpWindowController.getInstance().triggerVibrate();
            }
        }

        // Finger-tracking scrim modulation: gently lighten the backdrop as the user approaches
        // either the Pinned or Fullscreen threshold for responsive interactive continuity.
        if (newScale < defaultScale) {
            final float denom = Math.max(0.05f, defaultScale - exitMin);
            final float t = Math.max(0.0f, Math.min(1.0f, (defaultScale - newScale) / denom));
            DimmerWindow.getInstance().setInteractiveDimFraction(1.0f - 0.55f * t);
        } else if (newScale > defaultScale) {
            final float denom = Math.max(0.05f, exitMax - defaultScale);
            final float t = Math.max(0.0f, Math.min(1.0f, (newScale - defaultScale) / denom));
            DimmerWindow.getInstance().setInteractiveDimFraction(1.0f - 0.35f * t);
        } else {
            DimmerWindow.getInstance().setInteractiveDimFraction(1.0f);
        }

        applyWindowScale(newScale);
    }

    private void applyWindowScale(float scale) {
        if (mBridge == null || mTask == null || mTaskWindowSurfaceInfo == null) {
            return;
        }
        final SurfaceControl leash = mBridge.getSurfaceControl(mTask);
        if (leash == null || !leash.isValid()) {
            return;
        }

        mTaskWindowSurfaceInfo.cancelPopUpViewAnimation();

        final Rect displayBound = getCurrentDisplayBounds();
        final int dpi = getCurrentDensityDpi();
        final Point pos = new Point();
        final Rect bounds = new Rect();
        mBridge.getBounds(mTask, bounds);
        final float scaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                bounds, displayBound, mStartCenterPos, scale, false, dpi, pos);

        mTaskWindowSurfaceInfo.setWindowSurfaceScale(scale);
        mTaskWindowSurfaceInfo.setWindowSurfaceScaleFactor(scaleFactor);

        final float realScale = mTaskWindowSurfaceInfo.getWindowSurfaceRealScale();
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            t.setPosition(leash, pos.x, pos.y)
                    .setScale(leash, realScale, realScale)
                    .apply();
        }

        DimmerWindow.getInstance().onDragResizeChanged(
                scale,
                mTaskWindowSurfaceInfo.getTaskWindowSurfaceBoundsOnDrag(displayBound),
                isDisplayLandscape(displayBound));
    }

    boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                handleActionDown(event);
                return mMoveDragActive || mDragActive;

            case MotionEvent.ACTION_MOVE:
                handleActionMove(event);
                return mMoveScrolling || mScrolling;

            case MotionEvent.ACTION_UP:
                if (mMoveDragActive) {
                    mMoveDragActive = false;
                    mStartX = 0f;
                    mStartY = 0f;
                    if (mView != null) {
                        mView.invalidate();
                    }
                    if (mMoveScrolling) {
                        mMoveScrolling = false;
                        PopUpWindowController.getInstance().finishMovingTask(mTask);
                        return true;
                    }
                    return true;
                }
                mDragActive = false;
                mStartX = 0f;
                mStartY = 0f;
                if (mView != null) {
                    mView.invalidate();
                }
                if (mScrolling) {
                    mScrolling = false;
                    handleDragEnd();
                    return true;
                }
                break;

            case MotionEvent.ACTION_CANCEL:
                if (mMoveDragActive) {
                    mMoveDragActive = false;
                    if (mView != null) {
                        mView.invalidate();
                    }
                    if (mMoveScrolling) {
                        mMoveScrolling = false;
                        PopUpWindowController.getInstance().finishMovingTask(mTask);
                        return true;
                    }
                }
                mDragActive = false;
                mStartX = 0f;
                mStartY = 0f;
                if (mView != null) {
                    mView.invalidate();
                }
                if (mScrolling) {
                    mScrolling = false;
                    restoreOriginalState();
                    return true;
                }
                break;
        }
        return false;
    }

    private void handleDragEnd() {
        if (mTask == null) {
            return;
        }
        switch (mDragScaleType) {
            case DRAG_SCALE_TYPE_TO_PINNED:
                PopUpWindowController.getInstance().enterPinnedWindowingMode(mTask);
                break;

            case DRAG_SCALE_TYPE_TO_FULL:
                PopUpWindowController.getInstance().setTryExitWindowingModeByDrag(true);
                PopUpWindowController.getInstance().exitMiniWindowingMode();
                break;

            case DRAG_SCALE_TYPE_NONE:
            default:
                DimmerWindow.getInstance().resetInteractiveDimFractionAnimated();
                if (mDragIsLargeScreen) {
                    settleFreeResizeOnLargeScreen();
                } else {
                    restoreOriginalState();
                }
                break;
        }
        mDragScaleType = DRAG_SCALE_TYPE_NONE;
    }

    /**
     * On large screens ({@code sw >= 600dp}), preserves the user's chosen floating window scale
     * inside comfortable bounds instead of snapping back to a single phone default.
     */
    private void settleFreeResizeOnLargeScreen() {
        if (mBridge == null || mTaskWindowSurfaceInfo == null || mTask == null) {
            return;
        }
        final Rect displayBound = getCurrentDisplayBounds();
        if (displayBound.isEmpty()) {
            return;
        }
        final int dpi = getCurrentDensityDpi();
        final Rect bounds = new Rect();
        mBridge.getBounds(mTask, bounds);
        final float defaultScale = getDefaultScaleForTask(displayBound);
        final float minKeep = Math.max(0.55f, defaultScale * 0.72f);
        final float maxKeep = Math.min(1.15f, defaultScale * 1.12f);
        final float targetScale = Math.max(minKeep, Math.min(maxKeep, mCurrentScale));

        final Point currentCenterPos = mTaskWindowSurfaceInfo.getWindowCenterPosition();
        final Point clampedCenter = new Point(currentCenterPos);
        WindowResizingAlgorithm.clampCenterWithinSafeBounds(
                bounds, displayBound, targetScale, dpi, clampedCenter);
        mTaskWindowSurfaceInfo.setWindowCenterPosition(clampedCenter);
        mTaskWindowSurfaceInfo.saveCustomMiniCenter(clampedCenter, displayBound);

        final Point startPos = new Point();
        final float startScale = mTaskWindowSurfaceInfo.getWindowSurfaceScale();
        final float startScaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                bounds, displayBound, currentCenterPos, startScale, false, dpi, startPos);

        final Point endPos = new Point();
        final float endScaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                bounds, displayBound, clampedCenter, targetScale, false, dpi, endPos);

        mTaskWindowSurfaceInfo.setWindowSurfaceScale(targetScale);
        mTaskWindowSurfaceInfo.setWindowSurfaceScaleFactor(endScaleFactor);

        mTaskWindowSurfaceInfo.resizeWindowWithAnimation(
                startPos, endPos, bounds.width(), bounds.height(),
                startScale * startScaleFactor, targetScale * endScaleFactor,
                displayBound, isDisplayLandscape(displayBound));
    }

    private void restoreOriginalState() {
        DimmerWindow.getInstance().resetInteractiveDimFractionAnimated();
        if (mBridge == null || mTaskWindowSurfaceInfo == null || mTask == null) {
            return;
        }
        final Rect displayBound = getCurrentDisplayBounds();
        if (displayBound.isEmpty()) {
            return;
        }
        final int dpi = getCurrentDensityDpi();
        final boolean isLandscape = isDisplayLandscape(displayBound);

        final Point currentCenterPos = mTaskWindowSurfaceInfo.getWindowCenterPosition();
        final Point startPos = new Point();
        final Rect bounds = new Rect();
        mBridge.getBounds(mTask, bounds);
        final float startScale = mTaskWindowSurfaceInfo.getWindowSurfaceScale();
        final float startScaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                bounds, displayBound, currentCenterPos, startScale, false, dpi, startPos);

        final float defaultScale = getDefaultScaleForTask(displayBound);
        final Point endPos = new Point();
        final float endScaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                bounds, displayBound, currentCenterPos, defaultScale, false, dpi, endPos);

        final float startWinScale = startScale * startScaleFactor;
        final float endWinScale = defaultScale * endScaleFactor;

        mTaskWindowSurfaceInfo.setWindowSurfaceScale(defaultScale);
        mTaskWindowSurfaceInfo.setWindowSurfaceScaleFactor(endScaleFactor);

        mTaskWindowSurfaceInfo.resizeWindowWithAnimation(
                startPos, endPos, bounds.width(), bounds.height(),
                startWinScale, endWinScale, displayBound, isLandscape);
    }

    void updateResources() {
        final PopUpViewResources res = PopUpViewResources.get();
        if (res != null) {
            mBarWidth = res.getMiniWindowBarWidth();
            mBarHeight = res.getMiniWindowBarHeight();
            mBarRadius = res.getMiniWindowBarRadius();
            mBarMargin = res.getMiniWindowBarMargin();
        }
    }

    RectF getBarTouchBounds() {
        return new RectF(mBarTouchBounds);
    }

    void setUp(View view) {
        mView = view;
        updateResources();

        final Context ctx = getContext();
        final float density = ctx != null ? ctx.getResources().getDisplayMetrics().density : 2.6f;

        mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        mPaint.setColor(EDGE_BAR_COLOR);
        mPaint.setStyle(Style.FILL);
        mPaint.setShadowLayer(2.5f * density, 0f, 1.0f * density, HANDLE_SHADOW_COLOR);

        mTopPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        mTopPaint.setColor(TOP_HANDLE_COLOR);
        mTopPaint.setStyle(Style.FILL);
        mTopPaint.setShadowLayer(2.5f * density, 0f, 1.0f * density, HANDLE_SHADOW_COLOR);

        if (ctx != null) {
            mDragSlop = (float) ViewConfiguration.get(ctx).getScaledTouchSlop();
        }
        updateBounds();
    }

    void setTask(Object task) {
        mTask = task;
        PopUpViewLogger.d(TAG, "setTask: " + (task != null));
        if (mTask != null && mBridge != null) {
            final TaskPopUpState state = TaskPopUpState.getOrCreate(mBridge, mTask);
            mTaskWindowSurfaceInfo = state != null ? state.getSurfaceInfo() : null;
        } else {
            mTaskWindowSurfaceInfo = null;
        }
        mScrolling = false;
        mMoveScrolling = false;
        mDragActive = false;
        mMoveDragActive = false;
        mStartX = 0f;
        mStartY = 0f;
        mDragUsesSideBar = false;
        mDragIsLargeScreen = false;
        mDragScaleType = DRAG_SCALE_TYPE_NONE;
        onResizeChanged();
    }

    private void updateBoundsOnDrag(float scale, Rect bounds, boolean isLandscape) {
        final Rect displayBound = getCurrentDisplayBounds();
        final boolean largeScreen = isLargeScreenNow(displayBound);
        final boolean useSideBar = !largeScreen && isLandscape;

        final RectF barBounds = new RectF();
        final float clampedScale = Math.max(0.6f, Math.min(1.1f, scale));
        final float height = mBarHeight * clampedScale;
        final float margin = mBarMargin * clampedScale;
        final float width = mBarWidth * clampedScale;
        if (useSideBar) {
            barBounds.left = bounds.right + margin;
            barBounds.top = bounds.top + ((bounds.height() - width) / 2);
            barBounds.right = barBounds.left + height;
            barBounds.bottom = barBounds.top + width;

            mBarTouchBounds.left = bounds.right;
            mBarTouchBounds.top = barBounds.top - margin * 3;
            mBarTouchBounds.right = barBounds.right + margin * 4;
            mBarTouchBounds.bottom = barBounds.bottom + margin * 3;
        } else {
            barBounds.left = bounds.left + ((bounds.width() - width) / 2);
            barBounds.top = bounds.bottom + margin;
            barBounds.right = barBounds.left + width;
            barBounds.bottom = barBounds.top + height;

            mBarTouchBounds.left = bounds.left - margin * 3;
            mBarTouchBounds.top = bounds.bottom;
            mBarTouchBounds.right = bounds.right + margin * 3;
            mBarTouchBounds.bottom = barBounds.bottom + margin * 4;
        }
        mBarBounds.set(barBounds);

        // On tablets/large screens, show a sleek top drag handle pill for free window movement.
        if (largeScreen && !bounds.isEmpty()) {
            final float topW = width * 0.68f;
            final float topLeft = bounds.left + ((bounds.width() - topW) / 2f);
            final float topBottom = bounds.top - margin;
            final float topTop = topBottom - height;
            mTopBarBounds.set(topLeft, topTop, topLeft + topW, topBottom);
            mTopBarTouchBounds.set(
                    bounds.left,
                    topTop - margin * 2.5f,
                    bounds.right,
                    bounds.top);
        } else {
            mTopBarBounds.setEmpty();
            mTopBarTouchBounds.setEmpty();
        }
    }

    private void updateBounds() {
        if (mBridge == null || mTask == null || mTaskWindowSurfaceInfo == null || mView == null) {
            return;
        }
        final Object rootTask = mBridge.getRootTask(mTask);
        if (rootTask == null
                || !WindowConfiguration.isMiniExtWindowMode(mBridge.getWindowingMode(rootTask))) {
            return;
        }
        final Rect displayBound = getCurrentDisplayBounds();
        if (displayBound.isEmpty()) {
            return;
        }
        final int dpi = getCurrentDensityDpi();
        final Point pos = new Point();
        final Rect bound = new Rect();
        mBridge.getBounds(rootTask, bound);
        final float scale = mTaskWindowSurfaceInfo.getWindowSurfaceScale();
        final float scaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                bound, displayBound, mTaskWindowSurfaceInfo.getWindowCenterPosition(),
                scale, false, dpi, pos);
        final float realScale = scale * scaleFactor;
        final Rect bounds = new Rect(0, 0, bound.width(), bound.height());
        bounds.scale(realScale);
        bounds.offsetTo(pos.x, pos.y);

        updateBoundsOnDrag(scale, bounds, isDisplayLandscape(displayBound));
    }

    private Context getContext() {
        return mView != null ? mView.getContext() : null;
    }
}
