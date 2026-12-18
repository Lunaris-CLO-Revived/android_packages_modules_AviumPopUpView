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
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewConfiguration;

import com.android.server.wm.PopUpViewWmBridge;

/**
 * Renders and handles drag-to-resize / drag-to-pin / drag-to-fullscreen gestures on the
 * Mini Window's bottom (portrait) or right-edge (landscape) pill bar.
 */
final class MiniWindowEdgeBarHelper {

    private static final String TAG = "MiniWindowEdgeBarHelper";

    private static final int EDGE_BAR_COLOR = Color.parseColor("#FFF0F2F2");

    private static final float MINI_WINDOW_SCALE_EXIT_MAX =
            WindowResizingAlgorithm.MINI_WINDOW_SCALE_EXIT_MAX;
    private static final float MINI_WINDOW_SCALE_EXIT_MIN =
            WindowResizingAlgorithm.MINI_WINDOW_SCALE_EXIT_MIN;

    private static final int DRAG_SCALE_TYPE_NONE = 0;
    private static final int DRAG_SCALE_TYPE_TO_PINNED = 1;
    private static final int DRAG_SCALE_TYPE_TO_FULL = 2;

    private static final float MIN_SCALE = 0.35f;
    private static final float MAX_SCALE = 0.98f;

    private final RectF mBarBounds = new RectF();
    private final RectF mBarTouchBounds = new RectF();

    private PopUpViewWmBridge mBridge;
    private Paint mPaint;
    private Object mTask;
    private TaskWindowSurfaceInfo mTaskWindowSurfaceInfo;
    private View mView;

    private int mBarHeight;
    private int mBarMargin;
    private int mBarRadius;
    private int mBarWidth;

    private float mDragSlop;
    private boolean mScrolling = false;
    private boolean mListening = false;

    private int mDragScaleType = DRAG_SCALE_TYPE_NONE;
    private float mStartScale = 1.0f;
    private Point mStartCenterPos = new Point();
    private float mStartX = 0f;
    private float mStartY = 0f;
    private boolean mDragIsLandscape = false;
    private boolean mDragActive = false;
    private float mCurrentScale = 1.0f;

    void init(PopUpViewWmBridge bridge) {
        mBridge = bridge;
    }

    void onDragResizeChanged(float scale, Rect displayBound, boolean isLandscape) {
        if (mListening && mView != null) {
            mView.postOnAnimation(() -> {
                updateBoundsOnDrag(scale, displayBound, isLandscape);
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
        if (!mBarBounds.isEmpty() && mPaint != null) {
            canvas.drawRoundRect(mBarBounds, mBarRadius, mBarRadius, mPaint);
        }
    }

    boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
        return true;
    }

    private boolean isDisplayLandscape() {
        if (mBridge != null && mTask != null) {
            final Object dc = mBridge.getDisplayContent(mTask);
            if (dc != null) {
                final int rot = mBridge.getDisplayRotation(dc);
                return rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270;
            }
        }
        return false;
    }

    private void handleActionDown(MotionEvent event) {
        if (!mBarTouchBounds.contains(event.getRawX(), event.getRawY())) {
            mDragActive = false;
            mStartX = 0f;
            mStartY = 0f;
            return;
        }
        mDragActive = true;
        mStartX = event.getRawX();
        mStartY = event.getRawY();
        mDragIsLandscape = isDisplayLandscape();
        if (mTaskWindowSurfaceInfo != null) {
            mStartScale = mTaskWindowSurfaceInfo.getWindowSurfaceScale();
            mCurrentScale = mStartScale;
            mStartCenterPos = mTaskWindowSurfaceInfo.getWindowCenterPosition();
        }
    }

    private void handleActionMove(MotionEvent event) {
        if (!mDragActive || mTaskWindowSurfaceInfo == null || mTask == null || mView == null) {
            return;
        }
        final float dragDistance = mDragIsLandscape
                ? (event.getRawX() - mStartX)
                : (event.getRawY() - mStartY);
        if (!mScrolling) {
            if (Math.abs(dragDistance) > mDragSlop) {
                mScrolling = true;
            } else {
                return;
            }
        }

        final float axisLength = mDragIsLandscape
                ? mView.getContext().getResources().getDisplayMetrics().widthPixels
                : mView.getContext().getResources().getDisplayMetrics().heightPixels;
        if (axisLength <= 0f) {
            return;
        }

        final float scaleDelta = (dragDistance / axisLength) * 1.2f;
        final float newScale = Math.max(MIN_SCALE, Math.min(MAX_SCALE, mStartScale + scaleDelta));
        mCurrentScale = newScale;

        int newDragScaleType = DRAG_SCALE_TYPE_NONE;
        if (newScale <= MINI_WINDOW_SCALE_EXIT_MIN) {
            newDragScaleType = DRAG_SCALE_TYPE_TO_PINNED;
        } else if (newScale >= MINI_WINDOW_SCALE_EXIT_MAX) {
            newDragScaleType = DRAG_SCALE_TYPE_TO_FULL;
        }

        if (newDragScaleType != mDragScaleType) {
            mDragScaleType = newDragScaleType;
            if (mDragScaleType != DRAG_SCALE_TYPE_NONE) {
                PopUpWindowController.getInstance().triggerVibrate();
            }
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

        final Object dc = mBridge.getDisplayContent(mTask);
        final Rect displayBound = new Rect();
        mBridge.getDisplayBounds(dc, displayBound);

        final Point pos = new Point();
        final Rect bounds = new Rect();
        mBridge.getBounds(mTask, bounds);
        final float scaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                bounds, displayBound, mStartCenterPos, scale, false, pos);

        mTaskWindowSurfaceInfo.setWindowSurfaceScale(scale);
        mTaskWindowSurfaceInfo.setWindowSurfaceScaleFactor(scaleFactor);

        final float realScale = mTaskWindowSurfaceInfo.getWindowSurfaceRealScale();
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            t.setPosition(leash, pos.x, pos.y)
                    .setScale(leash, realScale, realScale)
                    .apply();
        }

        final int displayRotation = mBridge.getDisplayRotation(dc);
        final boolean isLandscape = displayRotation == Surface.ROTATION_90
                || displayRotation == Surface.ROTATION_270;
        DimmerWindow.getInstance().onDragResizeChanged(
                scale,
                mTaskWindowSurfaceInfo.getTaskWindowSurfaceBoundsOnDrag(displayBound),
                isLandscape);
    }

    boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                handleActionDown(event);
                return mBarTouchBounds.contains(event.getRawX(), event.getRawY());

            case MotionEvent.ACTION_MOVE:
                handleActionMove(event);
                return mScrolling;

            case MotionEvent.ACTION_UP:
                mDragActive = false;
                mStartX = 0f;
                mStartY = 0f;
                if (mScrolling) {
                    mScrolling = false;
                    handleDragEnd();
                    return true;
                }
                break;

            case MotionEvent.ACTION_CANCEL:
                mDragActive = false;
                mStartX = 0f;
                mStartY = 0f;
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
                restoreOriginalState();
                break;
        }
        mDragScaleType = DRAG_SCALE_TYPE_NONE;
    }

    private void restoreOriginalState() {
        if (mBridge == null || mTaskWindowSurfaceInfo == null || mTask == null) {
            return;
        }
        final Object dc = mBridge.getDisplayContent(mTask);
        if (dc == null) {
            return;
        }
        final Rect displayBound = new Rect();
        mBridge.getDisplayBounds(dc, displayBound);

        final int displayRotation = mBridge.getDisplayRotation(dc);
        final boolean isLandscape = displayRotation == Surface.ROTATION_90
                || displayRotation == Surface.ROTATION_270;
        final boolean isPortrait = !isLandscape;

        final Point currentCenterPos = mTaskWindowSurfaceInfo.getWindowCenterPosition();
        final Point startPos = new Point();
        final Rect bounds = new Rect();
        mBridge.getBounds(mTask, bounds);
        final float startScale = mTaskWindowSurfaceInfo.getWindowSurfaceScale();
        final float startScaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                bounds, displayBound, currentCenterPos, startScale, false, startPos);

        final Configuration cfg = mBridge.getConfiguration(mTask);
        final int orientation = cfg != null ? cfg.orientation : Configuration.ORIENTATION_PORTRAIT;
        final float defaultScale = WindowResizingAlgorithm.getDefaultMiniWindowScale(
                orientation, isPortrait);
        final Point endPos = new Point();
        final float endScaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                bounds, displayBound, currentCenterPos, defaultScale, false, endPos);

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

        mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        mPaint.setColor(EDGE_BAR_COLOR);
        mPaint.setStyle(Style.FILL);

        final Context ctx = getContext();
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
        mDragActive = false;
        mStartX = 0f;
        mStartY = 0f;
        mDragIsLandscape = false;
        mDragScaleType = DRAG_SCALE_TYPE_NONE;
        onResizeChanged();
    }

    private void updateBoundsOnDrag(float scale, Rect bounds, boolean isLandscape) {
        final RectF barBounds = new RectF();
        final float height = mBarHeight * scale;
        final float margin = mBarMargin * scale;
        final float width = mBarWidth * scale;
        if (isLandscape) {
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
        final Object dc = mBridge.getDisplayContent(rootTask);
        final Rect displayBound = new Rect();
        mBridge.getDisplayBounds(dc, displayBound);
        if (displayBound.isEmpty()) {
            return;
        }
        final Point pos = new Point();
        final Rect bound = new Rect();
        mBridge.getBounds(rootTask, bound);
        final float scale = mTaskWindowSurfaceInfo.getWindowSurfaceScale();
        final float scaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                bound, displayBound, mTaskWindowSurfaceInfo.getWindowCenterPosition(),
                scale, false, pos);
        final float realScale = scale * scaleFactor;
        final Rect bounds = new Rect(0, 0, bound.width(), bound.height());
        bounds.scale(realScale);
        bounds.offsetTo(pos.x, pos.y);

        final int displayRotation = mBridge.getContainerRotation(rootTask);
        final boolean isLandscape = displayRotation == Surface.ROTATION_90
                || displayRotation == Surface.ROTATION_270;

        updateBoundsOnDrag(scale, bounds, isLandscape);
    }

    private Context getContext() {
        return mView != null ? mView.getContext() : null;
    }
}
