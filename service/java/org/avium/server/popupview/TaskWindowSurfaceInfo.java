/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import static android.app.WindowConfiguration.WINDOWING_MODE_UNDEFINED;

import static org.avium.server.popupview.WindowResizingAlgorithm.BOUNDARY_GAP;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.WindowConfiguration;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Point;
import android.graphics.PointF;
import android.graphics.Rect;
import android.os.SystemClock;
import android.os.UserHandle;
import android.view.DisplayInfo;
import android.view.MotionEvent;
import android.view.SurfaceControl;
import android.view.VelocityTracker;
import android.view.ViewConfiguration;

import com.android.server.wm.PopUpViewManagerInternal.TransitionData;
import com.android.server.wm.PopUpViewWmBridge;

import java.util.Collections;
import java.util.List;

/**
 * Per-task surface geometry, drag/fling state, Material 3 edge-docking state, and animation
 * coordinator for Avium Pop-Up View.
 */
final class TaskWindowSurfaceInfo {

    private static final String TAG = "TaskWindowSurfaceInfo";

    private static final int DENSITY_DEFAULT = 420;

    private static final float SLIDE_TO_EDGE_THRESHOLD_RATIO = 0.65f;
    private static final float DRAG_OVERHANG_DOCK_RATIO = 0.32f;
    private static final float NORMAL_ALPHA = 1.0f;
    private static final float EDGE_APPROACH_MIN_ALPHA = 0.68f;

    final PopUpViewWmBridge mBridge;
    final Object mTask;

    private final List<String> mForceUpdateDpiList;
    private final PopUpAnimationController mPopUpAnimationController;
    private final Configuration mConfiguration = new Configuration();
    private final TransitionData mTransitionData = new TransitionData();
    private final Point mWindowCenterPosition;
    private final PointF mPinnedWindowVerticalPosRatio;
    private final Rect mWindowBoundaryGap;

    private boolean mHasScheduledTransitionData = false;
    private boolean mMiniGeometryInitialized = false;
    private boolean mHasCustomMiniCenter = false;
    private float mMiniCenterRatioX = 0.5f;
    private float mMiniCenterRatioY = 0.5f;
    private boolean mImeOffsetApplied = false;
    private int mPreImeMiniCenterY = 0;

    private volatile boolean mIsExiting = false;

    // Live mid-flight geometry snapshot preserved across transitionFreeze
    private boolean mHasLiveFreezeSnapshot = false;
    private final Point mLiveFreezePos = new Point();
    private float mLiveFreezeScale = 1.0f;

    private float mCornerRadius;
    private final float mPinnedWindowCornerRadius;
    private final float mMiniWindowCornerRadius;
    private boolean mIsPinnedWindowSmall = true;
    private boolean mMute = false;

    private float mWindowSurfaceScale;
    private float mWindowSurfaceScaleFactor;

    int mFreezedWindowingMode = WINDOWING_MODE_UNDEFINED;

    // Edge-docked state
    private boolean mIsDockedToEdge = false;
    private boolean mIsDockedLeft = true;
    private int mDockedPillCenterY = 0;
    private final Rect mOriginalBoundsBeforeDock = new Rect();
    private float mOriginalScaleBeforeDock = 1.0f;
    private final Point mOriginalCenterPositionBeforeDock = new Point();
    private float mOriginalCornerRadiusBeforeDock = 0f;

    // Last applied surface tracking for Pinned mode
    private int mLastSurfaceX = Integer.MIN_VALUE;
    private int mLastSurfaceY = Integer.MIN_VALUE;
    private int mLastSurfaceWidth;
    private int mLastSurfaceHeight;
    private float mLastSurfaceScale = -1.0f;

    // Drag tracking state
    private boolean mIsDragging = false;
    private float mDragStartX;
    private float mDragStartY;
    private int mDragStartLeft;
    private int mDragStartTop;
    private Point mDragStartCenterPosition;
    private float mDragLastX;
    private float mDragLastY;
    private float mCurrentDragAlpha = NORMAL_ALPHA;
    private long mDragStartTime;
    private VelocityTracker mVelocityTracker;

    void invalidateSurfaceCache(String reason) {
        mLastSurfaceX = Integer.MIN_VALUE;
        mLastSurfaceY = Integer.MIN_VALUE;
        mLastSurfaceWidth = 0;
        mLastSurfaceHeight = 0;
        mLastSurfaceScale = -1.0f;
        PopUpViewLogger.d(TAG, "invalidateSurfaceCache: reason=" + reason + " task=" + mTask);
    }

    TaskWindowSurfaceInfo(@NonNull PopUpViewWmBridge bridge, @NonNull Object task) {
        mBridge = bridge;
        mTask = task;

        final Configuration cfg = bridge.getConfiguration(task);
        if (cfg != null) {
            mConfiguration.setTo(cfg);
        }

        final PopUpViewResources res = PopUpViewResources.get();
        mForceUpdateDpiList = res != null
                ? res.getForceUpdateDpiPackages()
                : Collections.emptyList();

        mWindowCenterPosition = new Point();
        mPinnedWindowVerticalPosRatio = new PointF(0.2f, 0.2f);
        mWindowSurfaceScale = 1.0f;
        mWindowSurfaceScaleFactor = 1.0f;
        mWindowBoundaryGap = new Rect(0, BOUNDARY_GAP, BOUNDARY_GAP, 0);

        mMiniWindowCornerRadius = res != null ? res.getMiniWindowCornerRadius() : 72f;
        mPinnedWindowCornerRadius = res != null ? res.getPinnedWindowCornerRadius() : 72f;
        mCornerRadius = mMiniWindowCornerRadius;

        mPopUpAnimationController = new PopUpAnimationController(bridge);
        mPopUpAnimationController.setTask(task);
    }

    /** Frozen snapshot copy constructor for transition start geometry. */
    TaskWindowSurfaceInfo(@NonNull TaskWindowSurfaceInfo other, int preFreezedWindowingMode) {
        mBridge = other.mBridge;
        mTask = other.mTask;
        mFreezedWindowingMode = preFreezedWindowingMode;

        final Configuration cfg = mBridge.getConfiguration(mTask);
        if (cfg != null) {
            mConfiguration.setTo(cfg);
        }
        mMute = other.getMute();
        mForceUpdateDpiList = other.mForceUpdateDpiList;

        mWindowCenterPosition = other.getWindowCenterPosition();
        mPinnedWindowVerticalPosRatio = other.getPinnedWindowVerticalPosRatioPointF();
        mWindowSurfaceScale = other.getWindowSurfaceScale();
        mWindowSurfaceScaleFactor = other.getWindowSurfaceScaleFactor();
        mWindowBoundaryGap = other.getWindowBoundaryGap();

        mMiniWindowCornerRadius = other.mMiniWindowCornerRadius;
        mPinnedWindowCornerRadius = other.mPinnedWindowCornerRadius;
        mCornerRadius = other.getCornerRadius();
        mIsPinnedWindowSmall = other.isPinnedWindowSmall();

        mHasLiveFreezeSnapshot = other.mHasLiveFreezeSnapshot;
        mLiveFreezePos.set(other.mLiveFreezePos.x, other.mLiveFreezePos.y);
        mLiveFreezeScale = other.mLiveFreezeScale;
        other.mHasLiveFreezeSnapshot = false;

        mPopUpAnimationController = other.mPopUpAnimationController;
    }

    boolean isExiting() {
        return mIsExiting;
    }

    void setExiting(boolean exiting) {
        mIsExiting = exiting;
    }

    /**
     * Captures exact live mid-flight surface coordinates and scale before cancelling an in-progress
     * animation and freezing for a Shell mode-change transition (Mini <-> Pinned).
     */
    void syncLiveAnimPositionIfNeeded() {
        final int[] animXY = new int[2];
        final float[] animScale = new float[1];
        if (mPopUpAnimationController.isAnimating()
                && mPopUpAnimationController.getCurrentAnimPosition(animXY, animScale)
                && animScale[0] > 0.05f) {
            mHasLiveFreezeSnapshot = true;
            mLiveFreezePos.set(animXY[0], animXY[1]);
            mLiveFreezeScale = animScale[0];
            final Rect content = WindowConfiguration.isPinnedExtWindowMode(
                    mBridge.getWindowingMode(mTask))
                    ? getTaskSurfaceContentBounds()
                    : getTaskBoundsSafe();
            if (!content.isEmpty()) {
                mWindowCenterPosition.set(
                        animXY[0] + Math.round(content.width() * animScale[0] * 0.5f),
                        animXY[1] + Math.round(content.height() * animScale[0] * 0.5f));
            }
            mPopUpAnimationController.clearAnimPosition();
        } else {
            mHasLiveFreezeSnapshot = false;
        }
    }

    private Rect getTaskBoundsSafe() {
        final Rect r = new Rect();
        mBridge.getBounds(mTask, r);
        return r;
    }

    void toggleMute() {
        mMute = !mMute;
    }

    boolean getMute() {
        return mMute;
    }

    void setWindowCenterPosition(Point pos) {
        mWindowCenterPosition.set(pos.x, pos.y);
        if (pos.x > 0 || pos.y > 0) {
            mMiniGeometryInitialized = true;
        }
    }

    boolean isMiniGeometryInitialized() {
        return mMiniGeometryInitialized
                && (mWindowCenterPosition.x > 0 || mWindowCenterPosition.y > 0);
    }

    @Nullable
    Point getRememberedMiniCenter(@Nullable Rect displayBound) {
        if (!mHasCustomMiniCenter || displayBound == null || displayBound.isEmpty()) {
            return null;
        }
        return new Point(
                displayBound.left + Math.round(displayBound.width() * mMiniCenterRatioX),
                displayBound.top + Math.round(displayBound.height() * mMiniCenterRatioY));
    }

    int getDisplayDensityDpi() {
        final Object dc = mBridge.getDisplayContent(mTask);
        if (dc != null) {
            final DisplayInfo di = mBridge.getDisplayInfo(dc);
            if (di != null && di.logicalDensityDpi > 0) {
                return di.logicalDensityDpi;
            }
            final int initDpi = mBridge.getInitialDisplayDensity(dc);
            if (initDpi > 0) {
                return initDpi;
            }
        }
        final Configuration cfg = mBridge.getConfiguration(mTask);
        if (cfg != null && cfg.densityDpi > 0) {
            return cfg.densityDpi;
        }
        return DENSITY_DEFAULT;
    }

    boolean isLargeScreen(@Nullable Rect displayBound) {
        return WindowResizingAlgorithm.isLargeScreen(displayBound, getDisplayDensityDpi());
    }

    void saveCustomMiniCenter(Point center, Rect displayBound) {
        if (displayBound == null || displayBound.isEmpty()) {
            return;
        }
        mHasCustomMiniCenter = true;
        mMiniCenterRatioX = (center.x - displayBound.left)
                / (float) Math.max(1, displayBound.width());
        mMiniCenterRatioY = (center.y - displayBound.top)
                / (float) Math.max(1, displayBound.height());
    }

    void clearImeOffsetIfNeeded() {
        if (!mImeOffsetApplied) {
            return;
        }
        mImeOffsetApplied = false;
        final int preImeY = mPreImeMiniCenterY;
        mPreImeMiniCenterY = 0;
        if (!WindowConfiguration.isMiniExtWindowMode(mBridge.getWindowingMode(mTask))) {
            return;
        }
        final Object dc = mBridge.getDisplayContent(mTask);
        if (dc == null) {
            return;
        }
        final Rect displayBound = new Rect();
        mBridge.getDisplayBounds(dc, displayBound);
        final Rect taskBounds = new Rect();
        mBridge.getBounds(mTask, taskBounds);
        if (displayBound.isEmpty() || taskBounds.isEmpty()) {
            return;
        }
        final Point restored = new Point(mWindowCenterPosition.x, preImeY);
        WindowResizingAlgorithm.clampCenterWithinSafeBounds(
                taskBounds, displayBound, getWindowSurfaceRealScale(),
                getDisplayDensityDpi(), restored);
        setWindowCenterPosition(restored);
        applyMiniSurfacePositionNow(displayBound, taskBounds);
    }

    void applyPadImeLiftIfNeeded(int imeTopPx) {
        if (!WindowConfiguration.isMiniExtWindowMode(mBridge.getWindowingMode(mTask))) {
            return;
        }
        final Object dc = mBridge.getDisplayContent(mTask);
        if (dc == null) {
            return;
        }
        final Rect displayBound = new Rect();
        mBridge.getDisplayBounds(dc, displayBound);
        final int dpi = getDisplayDensityDpi();
        if (!WindowResizingAlgorithm.isLargeScreen(displayBound, dpi)) {
            return;
        }
        final Rect taskBounds = new Rect();
        mBridge.getBounds(mTask, taskBounds);
        if (displayBound.isEmpty() || taskBounds.isEmpty()) {
            return;
        }
        final Rect surfaceRect = getTaskWindowSurfaceBounds();
        final int clearance = Math.round(16f * WindowResizingAlgorithm.getDensity(dpi));
        final int overlap = surfaceRect.bottom + clearance - imeTopPx;
        if (overlap <= 0) {
            return;
        }
        if (!mImeOffsetApplied) {
            mPreImeMiniCenterY = mWindowCenterPosition.y;
            mImeOffsetApplied = true;
        }
        final Rect safe = new Rect();
        WindowResizingAlgorithm.getSafeDisplayBounds(displayBound, dpi, safe);
        final int topHandleReserve =
                WindowResizingAlgorithm.getPadTopHandleReservePx(displayBound, dpi);
        final int halfH = Math.round(taskBounds.height() * getWindowSurfaceRealScale() * 0.5f);
        final int minCenterY = safe.top + topHandleReserve + halfH;
        final int targetY = Math.max(minCenterY, mWindowCenterPosition.y - overlap);
        if (targetY != mWindowCenterPosition.y) {
            mWindowCenterPosition.y = targetY;
            applyMiniSurfacePositionNow(displayBound, taskBounds);
        }
    }

    void applyMiniSurfacePositionNow(Rect displayBound, Rect taskBounds) {
        final SurfaceControl sc = mBridge.getSurfaceControl(mTask);
        if (sc == null || !sc.isValid() || displayBound.isEmpty() || taskBounds.isEmpty()) {
            return;
        }
        final int dpi = getDisplayDensityDpi();
        final Point pos = new Point();
        mWindowSurfaceScaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                taskBounds, displayBound, mWindowCenterPosition, mWindowSurfaceScale,
                false, dpi, pos);
        final float realScale = getWindowSurfaceRealScale();
        try (SurfaceControl.Transaction t = mBridge.createTransaction()) {
            t.setPosition(sc, pos.x, pos.y)
                    .setWindowCrop(sc, taskBounds.width(), taskBounds.height())
                    .setCornerRadius(sc, mCornerRadius)
                    .setScale(sc, realScale, realScale)
                    .show(sc)
                    .apply();
        }
        mLastSurfaceX = pos.x;
        mLastSurfaceY = pos.y;
        mLastSurfaceScale = realScale;
        DimmerWindow.getInstance().onResizeChanged();
    }

    void ensureMiniGeometryInitialized() {
        if (isMiniGeometryInitialized()) {
            return;
        }
        final Object dc = mBridge.getDisplayContent(mTask);
        if (dc == null) {
            return;
        }
        final Rect displayBound = new Rect();
        mBridge.getDisplayBounds(dc, displayBound);
        if (displayBound.isEmpty()) {
            return;
        }
        final int dpi = getDisplayDensityDpi();
        final Rect taskBounds = new Rect();
        mBridge.getBounds(mTask, taskBounds);
        final Configuration cfg = mBridge.getConfiguration(mTask);
        final int orientation = cfg != null ? cfg.orientation : Configuration.ORIENTATION_PORTRAIT;
        final float defaultScale = WindowResizingAlgorithm.getDefaultMiniWindowScale(
                orientation, displayBound, taskBounds, dpi);
        setWindowSurfaceScale(defaultScale);
        final Point pos = new Point();
        WindowResizingAlgorithm.getDefaultMiniWindowCenter(
                displayBound, taskBounds, defaultScale, dpi,
                getRememberedMiniCenter(displayBound), pos);
        setWindowCenterPosition(pos);
        mCornerRadius = mMiniWindowCornerRadius;
    }

    Point getWindowCenterPosition() {
        return new Point(mWindowCenterPosition.x, mWindowCenterPosition.y);
    }

    boolean hasScheduledTransitionData() {
        return mHasScheduledTransitionData;
    }

    TransitionData getTransitionData() {
        return mTransitionData;
    }

    void clearScheduledTransitionData() {
        mHasScheduledTransitionData = false;
    }

    void setWindowSurfaceScaleDrag(float scale, Rect displayBound, boolean isLandscape) {
        if (mWindowSurfaceScale != scale) {
            mWindowSurfaceScale = scale;
            if (WindowConfiguration.isPinnedExtWindowMode(mBridge.getWindowingMode(mTask))) {
                final Rect result = new Rect();
                final Point pos = new Point();
                final Rect bound = new Rect();
                mBridge.getBounds(mTask, bound);
                WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                        bound, displayBound, mWindowCenterPosition, mWindowSurfaceScale,
                        false, getDisplayDensityDpi(), pos);
                result.set(0, 0, bound.width(), bound.height());
                result.scale(getWindowSurfaceRealScale());
                result.offsetTo(pos.x, pos.y);
                DimmerWindow.getInstance().onDragResizeChanged(scale, result, isLandscape);
            } else {
                DimmerWindow.getInstance().onDragResizeChanged(
                        scale, getTaskWindowSurfaceBoundsOnDrag(displayBound), isLandscape);
            }
        }
    }

    void setWindowSurfaceScale(float scale) {
        if (scale == WindowResizingAlgorithm.PINNED_WINDOW_SCALE_SMALL_PORT
                || scale == WindowResizingAlgorithm.PINNED_WINDOW_SCALE_SMALL_LAND) {
            mIsPinnedWindowSmall = true;
        } else if (scale == WindowResizingAlgorithm.PINNED_WINDOW_SCALE_LARGE_PORT
                || scale == WindowResizingAlgorithm.PINNED_WINDOW_SCALE_LARGE_LAND) {
            mIsPinnedWindowSmall = false;
        }
        if (mWindowSurfaceScale != scale) {
            mWindowSurfaceScale = scale;
            DimmerWindow.getInstance().onResizeChanged();
        }
    }

    float getWindowSurfaceScale() {
        return mWindowSurfaceScale;
    }

    float getWindowSurfaceRealScale() {
        return mWindowSurfaceScale * mWindowSurfaceScaleFactor;
    }

    float getWindowSurfaceRealScale(float scale) {
        return scale * mWindowSurfaceScaleFactor;
    }

    void setWindowSurfaceScaleFactor(float factor) {
        mWindowSurfaceScaleFactor = factor;
    }

    float getWindowSurfaceScaleFactor() {
        return mWindowSurfaceScaleFactor;
    }

    void updatePinnedSurfaceScaleFactor(Rect bound, Rect displayBound) {
        if (bound == null || displayBound == null || bound.isEmpty() || displayBound.isEmpty()) {
            mWindowSurfaceScaleFactor = 1.0f;
            return;
        }
        final int availableWidth = Math.max(1,
                displayBound.width() - mWindowBoundaryGap.left - mWindowBoundaryGap.right);
        final int availableHeight = Math.max(1,
                displayBound.height() - mWindowBoundaryGap.top - mWindowBoundaryGap.bottom);
        final float widthFactor = availableWidth / (bound.width() * mWindowSurfaceScale);
        final float heightFactor = availableHeight / (bound.height() * mWindowSurfaceScale);
        mWindowSurfaceScaleFactor = Math.min(1.0f, Math.min(widthFactor, heightFactor));
    }

    Rect getTaskSurfaceContentBounds() {
        final Rect bounds = new Rect();
        mBridge.getBounds(mTask, bounds);
        final Object topMainWindow = mBridge.getTopVisibleAppMainWindow(mTask);
        final Rect windowFrame = new Rect();
        if (topMainWindow == null || !mBridge.getWindowFrameIfReady(topMainWindow, windowFrame)) {
            return bounds;
        }
        if ((bounds.width() > bounds.height() && windowFrame.width() < windowFrame.height())
                || (bounds.width() < bounds.height() && windowFrame.width() > windowFrame.height())) {
            return bounds;
        }
        bounds.right = bounds.left + Math.min(bounds.width(), windowFrame.width());
        bounds.bottom = bounds.top + Math.min(bounds.height(), windowFrame.height());
        return bounds;
    }

    void resetWindowBoundaryGap() {
        mWindowBoundaryGap.setEmpty();
    }

    float getCornerRadius() {
        return mCornerRadius;
    }

    void setCornerRadius(float cornerRadius) {
        mCornerRadius = cornerRadius;
    }

    float getMiniWindowCornerRadius() {
        return mMiniWindowCornerRadius;
    }

    void setPinnedWindowVerticalPosRatio(Point pos, Rect displayBound, boolean isDrag) {
        if (displayBound != null && displayBound.height() > 0) {
            final float ratio = (float) pos.y / displayBound.height();
            if (isDrag) {
                mPinnedWindowVerticalPosRatio.set(ratio, ratio);
            } else if (displayBound.height() > displayBound.width()) {
                mPinnedWindowVerticalPosRatio.x = ratio;
            } else {
                mPinnedWindowVerticalPosRatio.y = ratio;
            }
        }
    }

    float getPinnedWindowVerticalPosRatio(Rect displayBound) {
        return displayBound.height() > displayBound.width()
                ? mPinnedWindowVerticalPosRatio.x
                : mPinnedWindowVerticalPosRatio.y;
    }

    PointF getPinnedWindowVerticalPosRatioPointF() {
        return new PointF(mPinnedWindowVerticalPosRatio.x, mPinnedWindowVerticalPosRatio.y);
    }

    void resetWindowBoundaryGapToOrigin() {
        final Object dc = mBridge.getDisplayContent(mTask);
        final Rect displayBound = new Rect();
        if (dc != null) {
            mBridge.getDisplayBounds(dc, displayBound);
        }
        final int dpi = getDisplayDensityDpi();
        final int gap = WindowResizingAlgorithm.getBoundaryGapPx(displayBound, dpi);
        if (WindowResizingAlgorithm.isLargeScreen(displayBound, dpi)) {
            mWindowBoundaryGap.set(0, gap, gap, 0);
        } else {
            mWindowBoundaryGap.set(0, gap * 2, gap, 0);
        }
    }

    void setWindowBoundaryGap(int left, int top, int right, int bottom) {
        mWindowBoundaryGap.set(left, top, right, bottom);
    }

    Rect getWindowBoundaryGap() {
        return new Rect(mWindowBoundaryGap.left, mWindowBoundaryGap.top,
                mWindowBoundaryGap.right, mWindowBoundaryGap.bottom);
    }

    Rect getTaskWindowSurfaceBounds() {
        int windowingMode = mFreezedWindowingMode;
        if (windowingMode == WINDOWING_MODE_UNDEFINED) {
            windowingMode = mBridge.getWindowingMode(mTask);
        }
        final Rect result = new Rect();
        if (WindowConfiguration.isPopUpWindowMode(windowingMode)) {
            final Rect displayBound = new Rect();
            final Object dc = mBridge.getDisplayContent(mTask);
            mBridge.getDisplayBounds(dc, displayBound);
            final boolean isPinned = WindowConfiguration.isPinnedExtWindowMode(windowingMode);
            final Point pos = new Point();
            final Rect bound = new Rect();
            if (isPinned) {
                bound.set(getTaskSurfaceContentBounds());
                final float realScale = getWindowSurfaceRealScale();
                if (mIsDragging) {
                    final Point center = getWindowCenterPosition();
                    result.set(0, 0, bound.width(), bound.height());
                    result.scale(realScale);
                    result.offsetTo(center.x - result.width() / 2,
                            center.y - result.height() / 2);
                } else {
                    final float verticalPosRatio = getPinnedWindowVerticalPosRatio(displayBound);
                    WindowResizingAlgorithm.getCenterByBoundaryGap(bound, displayBound,
                            getWindowBoundaryGap(), verticalPosRatio, getWindowCenterPosition(),
                            realScale, getDisplayDensityDpi(), pos);
                    result.set(0, 0, bound.width(), bound.height());
                    result.scale(realScale);
                    result.offsetTo(pos.x - result.width() / 2, pos.y - result.height() / 2);
                }
            } else {
                ensureMiniGeometryInitialized();
                mBridge.getBounds(mTask, bound);
                mWindowSurfaceScaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                        bound, displayBound, mWindowCenterPosition, mWindowSurfaceScale,
                        false, getDisplayDensityDpi(), pos);
                result.set(0, 0, bound.width(), bound.height());
                result.scale(getWindowSurfaceRealScale());
                result.offsetTo(pos.x, pos.y);
            }
        }
        return result;
    }

    Rect getTaskWindowSurfaceBoundsOnDrag(Rect displayBound) {
        final Rect result = new Rect();
        final Point pos = new Point();
        final Rect bound = new Rect();
        mBridge.getBounds(mTask, bound);
        final boolean isPinned = WindowConfiguration.isPinnedExtWindowMode(
                mBridge.getWindowingMode(mTask));
        final int dpi = getDisplayDensityDpi();
        if (!isPinned) {
            mWindowSurfaceScaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                    bound, displayBound, mWindowCenterPosition, mWindowSurfaceScale,
                    false, dpi, pos);
        } else {
            WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                    bound, displayBound, mWindowCenterPosition, mWindowSurfaceScale,
                    false, dpi, pos);
        }
        result.set(0, 0, bound.width(), bound.height());
        result.scale(getWindowSurfaceRealScale());
        result.offsetTo(pos.x, pos.y);
        return result;
    }

    void onWindowingModeChanged(int preWindowMode) {
        final int curMode = mBridge.getWindowingMode(mTask);
        final boolean isMiniWindow = WindowConfiguration.isMiniExtWindowMode(curMode);
        final boolean isPinnedWindow = WindowConfiguration.isPinnedExtWindowMode(curMode);
        final boolean isPopUpWindow = WindowConfiguration.isPopUpWindowMode(curMode);
        final boolean isPrevMiniWindow = WindowConfiguration.isMiniExtWindowMode(preWindowMode);
        final boolean isPrevPopUpWindow = WindowConfiguration.isPopUpWindowMode(preWindowMode);
        PopUpViewLogger.d(TAG, "onWindowingModeChanged " + preWindowMode + "->" + curMode
                + " task=" + mTask);

        mIsExiting = false;
        if (!isMiniWindow) {
            mImeOffsetApplied = false;
            mPreImeMiniCenterY = 0;
        }

        if (!isPopUpWindow && isPrevPopUpWindow) {
            mMiniGeometryInitialized = false;
            mImeOffsetApplied = false;
            mPreImeMiniCenterY = 0;
            invalidateSurfaceCache("exit-popup-window");
            resetDraggingState();
            final boolean wasDocked = mIsDockedToEdge;
            if (mIsDockedToEdge) {
                mIsDockedToEdge = false;
                PinnedWindowOverlayController.getInstance().setDockedState(false);
            }
            if (cancelPopUpViewAnimation()) {
                PopUpViewLogger.d(TAG, "cancel PopUpViewAnimation when exit PopupView");
            }
            if (wasDocked) {
                // Ensure a stashed task exiting directly to fullscreen is never left at alpha 0.
                final SurfaceControl sc = mBridge.getSurfaceControl(mTask);
                if (sc != null && sc.isValid()) {
                    try (SurfaceControl.Transaction t = mBridge.createTransaction()) {
                        t.setAlpha(sc, NORMAL_ALPHA).show(sc).apply();
                    }
                }
            }
        }
        final Object dc = mBridge.getDisplayContent(mTask);
        final Configuration cfg = mBridge.getConfiguration(mTask);
        final int orientation = cfg != null ? cfg.orientation : Configuration.ORIENTATION_PORTRAIT;

        if (isMiniWindow) {
            resetDraggingState();
            if (mIsDockedToEdge) {
                mIsDockedToEdge = false;
                PinnedWindowOverlayController.getInstance().setDockedState(false);
            }
            if (!(isPrevPopUpWindow && !isPrevMiniWindow) && dc != null) {
                final Rect displayBound = new Rect();
                mBridge.getDisplayBounds(dc, displayBound);
                final Rect taskBounds = new Rect();
                mBridge.getBounds(mTask, taskBounds);
                final int dpi = getDisplayDensityDpi();
                final float miniScale = WindowResizingAlgorithm.getDefaultMiniWindowScale(
                        orientation, displayBound, taskBounds, dpi);
                setWindowSurfaceScale(miniScale);
                final Point pos = new Point();
                WindowResizingAlgorithm.getDefaultMiniWindowCenter(
                        displayBound, taskBounds, miniScale, dpi,
                        getRememberedMiniCenter(displayBound), pos);
                setWindowCenterPosition(pos);
            }
            mCornerRadius = mMiniWindowCornerRadius;
        } else if (isPinnedWindow) {
            mCornerRadius = mPinnedWindowCornerRadius;
            if (!isPrevPopUpWindow) {
                initializePinnedWindowGeometry();
            }
        }
        if (isPopUpWindow || isPrevPopUpWindow) {
            final SurfaceControl sc = mBridge.getSurfaceControl(mTask);
            if (sc != null && sc.isValid()) {
                try (SurfaceControl.Transaction t = mBridge.createTransaction()) {
                    t.setTrustedOverlay(sc, isPopUpWindow).apply();
                }
            }
            updateDensityIfNeed(isPrevPopUpWindow && !isPopUpWindow);
        }
    }

    void initializePinnedWindowGeometry() {
        resetWindowBoundaryGapToOrigin();
        final Rect displayBound = new Rect();
        mBridge.getDisplayBounds(mBridge.getDisplayContent(mTask), displayBound);
        if (displayBound.isEmpty()) {
            return;
        }
        final int dpi = getDisplayDensityDpi();
        final Configuration cfg = mBridge.getConfiguration(mTask);
        final int orientation = cfg != null ? cfg.orientation : Configuration.ORIENTATION_PORTRAIT;
        final Rect bounds = new Rect();
        mBridge.getBounds(mTask, bounds);
        setWindowSurfaceScale(WindowResizingAlgorithm.getDefaultPinnedWindowScale(
                orientation, mIsPinnedWindowSmall, displayBound, bounds, dpi));
        updatePinnedSurfaceScaleFactor(bounds, displayBound);
        final Point pos = new Point();
        WindowResizingAlgorithm.getCenterByBoundaryGap(
                bounds, displayBound, getWindowBoundaryGap(),
                getPinnedWindowVerticalPosRatio(displayBound), getWindowCenterPosition(),
                getWindowSurfaceRealScale(), dpi, pos);
        setWindowCenterPosition(pos);
        invalidateSurfaceCache("pinned-geometry-initialized");
    }

    private void updateDensityIfNeed(boolean isExitPopUpView) {
        final int curMode = mBridge.getWindowingMode(mTask);
        final Configuration cfg = mBridge.getConfiguration(mTask);
        final Configuration overrideCfg = mBridge.getRequestedOverrideConfiguration(mTask);
        if (cfg == null || overrideCfg == null) {
            return;
        }
        if (WindowConfiguration.isPopUpWindowMode(curMode)) {
            final Object dc = mBridge.getDisplayContent(mTask);
            final int dcDensity = mBridge.getInitialDisplayDensity(dc);
            final int initDensity = dcDensity > 0 ? dcDensity : DENSITY_DEFAULT;
            if (cfg.densityDpi < initDensity) {
                final Object topActivity = mBridge.getTopRunningActivityForTask(mTask);
                final String pkg = mBridge.getActivityPackageName(topActivity);
                if (pkg == null || !mForceUpdateDpiList.contains(pkg)) {
                    return;
                }
                PopUpViewLogger.d(TAG, "force update density for " + mTask
                        + " densityDpi=" + cfg.densityDpi);
                overrideCfg.densityDpi = initDensity;
                mBridge.onRequestedOverrideConfigurationChanged(mTask, overrideCfg);
            }
        } else if (isExitPopUpView && overrideCfg.densityDpi != 0) {
            PopUpViewLogger.d(TAG, "reset density for " + mTask
                    + " densityDpi=" + overrideCfg.densityDpi);
            overrideCfg.densityDpi = 0;
            mBridge.onRequestedOverrideConfigurationChanged(mTask, overrideCfg);
        }
    }

    /**
     * Smoothly animates position, scale, and corner radius to the new orientation's geometry
     * instead of teleporting on rotation.
     */
    void onRotationChanged() {
        if (mIsExiting) {
            return;
        }
        final Object dc = mBridge.getDisplayContent(mTask);
        if (dc == null) {
            return;
        }
        final Rect displayBound = new Rect();
        mBridge.getDisplayBounds(dc, displayBound);
        if (displayBound.isEmpty()) {
            return;
        }

        final int curMode = mBridge.getWindowingMode(mTask);
        final Configuration cfg = mBridge.getConfiguration(mTask);
        final int orientation = cfg != null ? cfg.orientation : Configuration.ORIENTATION_PORTRAIT;
        final Rect taskBounds = new Rect();
        mBridge.getBounds(mTask, taskBounds);

        if (WindowConfiguration.isMiniExtWindowMode(curMode)) {
            final float startScale = getWindowSurfaceRealScale();
            final Point startPos = new Point();
            if (mLastSurfaceX != Integer.MIN_VALUE && mLastSurfaceY != Integer.MIN_VALUE) {
                startPos.set(mLastSurfaceX, mLastSurfaceY);
            } else {
                final Rect prevBounds = getTaskWindowSurfaceBounds();
                startPos.set(prevBounds.left, prevBounds.top);
            }
            final float startRadius = mCornerRadius;

            final int dpi = getDisplayDensityDpi();
            final float miniScale = WindowResizingAlgorithm.getDefaultMiniWindowScale(
                    orientation, displayBound, taskBounds, dpi);
            setWindowSurfaceScale(miniScale);
            final Point newCenter = new Point();
            WindowResizingAlgorithm.getDefaultMiniWindowCenter(
                    displayBound, taskBounds, miniScale, dpi,
                    getRememberedMiniCenter(displayBound), newCenter);
            setWindowCenterPosition(newCenter);

            final Point endPos = new Point();
            final float scaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                    taskBounds, displayBound, newCenter, mWindowSurfaceScale, false, dpi, endPos);
            setWindowSurfaceScaleFactor(scaleFactor);
            final float endScale = getWindowSurfaceRealScale();
            mCornerRadius = mMiniWindowCornerRadius;

            mLastSurfaceX = endPos.x;
            mLastSurfaceY = endPos.y;
            mLastSurfaceScale = endScale;
            if (mBridge.isTransitionControllerCollecting()
                    || mBridge.isTransitionControllerPlaying()) {
                mPopUpAnimationController.cancelAnimation();
                DimmerWindow.getInstance().onResizeChanged();
            } else {
                mPopUpAnimationController.playRotationReflowAnimation(
                        startPos, endPos, startScale, endScale, startRadius, mCornerRadius,
                        taskBounds.width(), taskBounds.height(), false,
                        () -> DimmerWindow.getInstance().onResizeChanged());
            }
        } else if (WindowConfiguration.isPinnedExtWindowMode(curMode)) {
            if (mIsDockedToEdge) {
                updateDockedPositionAfterRotation(displayBound);
            } else {
                final float startScale = mLastSurfaceScale > 0f
                        ? mLastSurfaceScale : mWindowSurfaceScale;
                final Point startPos = new Point();
                if (mLastSurfaceX != Integer.MIN_VALUE && mLastSurfaceY != Integer.MIN_VALUE) {
                    startPos.set(mLastSurfaceX, mLastSurfaceY);
                } else {
                    final Rect prevBounds = getTaskWindowSurfaceBounds();
                    startPos.set(prevBounds.left, prevBounds.top);
                }
                final float startRadius = mCornerRadius;

                final int dpi = getDisplayDensityDpi();
                setWindowSurfaceScale(WindowResizingAlgorithm.getDefaultPinnedWindowScale(
                        orientation, mIsPinnedWindowSmall, displayBound, taskBounds, dpi));
                updatePinnedSurfaceScaleFactor(taskBounds, displayBound);
                final float realScale = getWindowSurfaceRealScale();
                final Point centerPos = new Point();
                WindowResizingAlgorithm.getCenterByBoundaryGap(
                        taskBounds, displayBound, getWindowBoundaryGap(),
                        getPinnedWindowVerticalPosRatio(displayBound),
                        getWindowCenterPosition(),
                        realScale, dpi, centerPos);
                setWindowCenterPosition(centerPos);

                final Rect contentBounds = getTaskSurfaceContentBounds();
                final Rect targetSurfaceBounds = getTaskWindowSurfaceBounds();
                final Point endPos = new Point(targetSurfaceBounds.left, targetSurfaceBounds.top);
                mCornerRadius = mPinnedWindowCornerRadius;

                invalidateSurfaceCache("rotation-changed");
                mLastSurfaceX = endPos.x;
                mLastSurfaceY = endPos.y;
                mLastSurfaceWidth = contentBounds.width();
                mLastSurfaceHeight = contentBounds.height();
                mLastSurfaceScale = realScale;

                if (mBridge.isTransitionControllerCollecting()
                        || mBridge.isTransitionControllerPlaying()) {
                    mPopUpAnimationController.cancelAnimation();
                    PinnedWindowOverlayController.getInstance().updateOverlayPosition(
                            endPos.x, endPos.y,
                            contentBounds.width(), contentBounds.height(), realScale);
                } else {
                    mPopUpAnimationController.playRotationReflowAnimation(
                            startPos, endPos, startScale, realScale,
                            startRadius, mCornerRadius,
                            contentBounds.width(), contentBounds.height(), true, null);
                }
            }
        }
    }

    private static final class DockPillLayout {
        int pillW;
        int pillH;
        int shadowPad;
        int cornerRadius;
        int iconSize;
        int overlayW;
        int overlayH;
        int overlayX;
        int overlayY;
        int pillCenterY;
    }

    private DockPillLayout computeDockPillLayout(Rect displayBound, boolean isLeft,
            int desiredCenterY) {
        final DockPillLayout layout = new DockPillLayout();
        final int dpi = getDisplayDensityDpi();
        final float density = WindowResizingAlgorithm.getDensity(dpi);
        final boolean largeScreen = WindowResizingAlgorithm.isLargeScreen(displayBound, dpi);
        final PopUpViewResources res = PopUpViewResources.get();

        layout.pillW = res != null ? res.getEdgeDockPillWidth()
                : Math.round((largeScreen ? 40f : 36f) * density);
        layout.pillH = res != null ? res.getEdgeDockPillHeight()
                : Math.round((largeScreen ? 90f : 80f) * density);
        layout.shadowPad = res != null ? res.getEdgeDockPillShadowPad()
                : Math.round((largeScreen ? 20f : 18f) * density);
        layout.cornerRadius = res != null ? res.getEdgeDockPillCornerRadius()
                : Math.round((largeScreen ? 20f : 18f) * density);
        layout.iconSize = res != null ? res.getEdgeDockPillIconSize()
                : Math.round((largeScreen ? 22f : 20f) * density);

        layout.overlayW = layout.pillW + layout.shadowPad;
        layout.overlayH = layout.pillH + layout.shadowPad * 2;

        final Rect safe = new Rect();
        WindowResizingAlgorithm.getSafeDisplayBounds(displayBound, dpi, safe);
        final int gap = WindowResizingAlgorithm.getBoundaryGapPx(displayBound, dpi);
        final int minCenterY = safe.top + gap + layout.pillH / 2;
        final int maxCenterY = safe.bottom - gap - layout.pillH / 2;
        layout.pillCenterY = minCenterY <= maxCenterY
                ? Math.max(minCenterY, Math.min(maxCenterY, desiredCenterY))
                : safe.centerY();

        layout.overlayX = isLeft ? 0 : Math.max(0, displayBound.width() - layout.overlayW);
        layout.overlayY = layout.pillCenterY - layout.overlayH / 2;
        return layout;
    }

    @Nullable
    private String resolveTaskPackageName() {
        if (mBridge == null || mTask == null) {
            return null;
        }
        final Object topActivity = mBridge.getTopRunningActivityForTask(mTask);
        return mBridge.getActivityPackageName(topActivity);
    }

    private void updateDockedPositionAfterRotation(Rect displayBound) {
        final int desiredCenterY = Math.round(
                displayBound.height() * getPinnedWindowVerticalPosRatio(displayBound));
        final DockPillLayout layout = computeDockPillLayout(
                displayBound, mIsDockedLeft, desiredCenterY);
        mDockedPillCenterY = layout.pillCenterY;
        mWindowCenterPosition.y = mDockedPillCenterY;

        PinnedWindowOverlayController.getInstance().enterDockedMode(
                mIsDockedLeft,
                layout.overlayX, layout.overlayY, layout.overlayW, layout.overlayH,
                layout.pillW, layout.pillH, layout.shadowPad,
                layout.cornerRadius, layout.iconSize,
                resolveTaskPackageName(), UserHandle.USER_CURRENT, /* animate= */ false);

        final SurfaceControl sc = mBridge.getSurfaceControl(mTask);
        if (sc != null && sc.isValid() && !mPopUpAnimationController.isAnimating()) {
            try (SurfaceControl.Transaction t = mBridge.createTransaction()) {
                applyDockedSurfaceState(t, sc);
                t.apply();
            }
        }
    }

    /**
     * Smoothly slides the docked pill vertically along the screen edge and persists the updated
     * vertical position ratio so un-tucking restores at the new height.
     */
    void updateDockedVerticalPosition(int requestedOverlayY) {
        if (!mIsDockedToEdge) {
            return;
        }
        final Object dc = mBridge.getDisplayContent(mTask);
        if (dc == null) {
            return;
        }
        final Rect displayBound = new Rect();
        mBridge.getDisplayBounds(dc, displayBound);
        if (displayBound.isEmpty()) {
            return;
        }
        final DockPillLayout probe = computeDockPillLayout(
                displayBound, mIsDockedLeft, mDockedPillCenterY);
        final int desiredCenterY = requestedOverlayY + probe.overlayH / 2;
        final DockPillLayout layout = computeDockPillLayout(
                displayBound, mIsDockedLeft, desiredCenterY);
        mDockedPillCenterY = layout.pillCenterY;
        mWindowCenterPosition.y = mDockedPillCenterY;
        mOriginalCenterPositionBeforeDock.y = mDockedPillCenterY;
        setPinnedWindowVerticalPosRatio(mWindowCenterPosition, displayBound, true);

        PinnedWindowOverlayController.getInstance().updateDockedOverlayPosition(
                layout.overlayX, layout.overlayY, layout.overlayW, layout.overlayH);
    }

    void onConfigurationChanged() {
        final Configuration newConfig = mBridge.getConfiguration(mTask);
        if (newConfig == null) {
            return;
        }
        final long diff = mConfiguration.windowConfiguration.diff(
                newConfig.windowConfiguration, false);
        if ((WindowConfiguration.WINDOW_CONFIG_BOUNDS & diff) != 0
                || (WindowConfiguration.WINDOW_CONFIG_ROTATION & diff) != 0) {
            final Object dc = mBridge.getDisplayContent(mTask);
            if (newConfig.windowConfiguration.isMiniExtWindowMode() && dc != null) {
                final Rect displayBound = new Rect();
                mBridge.getDisplayBounds(dc, displayBound);
                final Rect taskBounds = new Rect();
                mBridge.getBounds(mTask, taskBounds);
                setWindowSurfaceScale(WindowResizingAlgorithm.getDefaultMiniWindowScale(
                        newConfig.orientation, displayBound, taskBounds, getDisplayDensityDpi()));
            }
            DimmerWindow.getInstance().onResizeChanged();
        }
        if ((mConfiguration.diff(newConfig) & ActivityInfo.CONFIG_DENSITY) != 0) {
            updateDensityIfNeed(false);
        }
        mConfiguration.setTo(newConfig);
    }

    void onPrepareSurfaces(SurfaceControl.Transaction t) {
        if (mIsExiting) {
            // Keep dismissed surface at alpha 0 until moveActivityTaskToBackLocked finishes.
            return;
        }
        final int curMode = mBridge.getWindowingMode(mTask);
        final boolean isPinned = WindowConfiguration.isPinnedExtWindowMode(curMode);
        final boolean isPopUp = WindowConfiguration.isPopUpWindowMode(curMode);
        final boolean animating = mPopUpAnimationController.isAnimating();
        final Rect taskBounds = new Rect();
        mBridge.getBounds(mTask, taskBounds);

        if (isPinned && !mIsDragging && !mIsDockedToEdge) {
            final int[] xy = new int[2];
            final float[] scaleArr = new float[1];
            if (mPopUpAnimationController.getCurrentAnimPosition(xy, scaleArr)) {
                PinnedWindowOverlayController.getInstance().updateOverlayPosition(
                        xy[0], xy[1], taskBounds.width(), taskBounds.height(), scaleArr[0]);
                if (!animating) {
                    mPopUpAnimationController.clearAnimPosition();
                }
            }
        }

        final SurfaceControl sc = mBridge.getSurfaceControl(mTask);
        if (sc == null || !sc.isValid()) {
            return;
        }

        final boolean hasAnimationLeash = mBridge.hasSurfaceAnimationLeash(mTask)
                || animating
                || mBridge.isTransitionControllerPlaying();

        if (isPopUp && !hasAnimationLeash && !mIsDragging && !isPinned) {
            ensureMiniGeometryInitialized();
            final Rect displayBound = new Rect();
            mBridge.getDisplayBounds(mBridge.getDisplayContent(mTask), displayBound);
            if (displayBound.isEmpty() || taskBounds.isEmpty()) {
                return;
            }
            final Point pos = new Point();
            mWindowSurfaceScaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                    taskBounds, displayBound, mWindowCenterPosition, mWindowSurfaceScale,
                    false, getDisplayDensityDpi(), pos);
            final float realScale = getWindowSurfaceRealScale();
            t.setPosition(sc, pos.x, pos.y)
                    .setWindowCrop(sc, taskBounds.width(), taskBounds.height())
                    .setCornerRadius(sc, mCornerRadius)
                    .setScale(sc, realScale, realScale)
                    .setAlpha(sc, NORMAL_ALPHA)
                    .show(sc);
            mLastSurfaceX = pos.x;
            mLastSurfaceY = pos.y;
            mLastSurfaceScale = realScale;
        }

        if (isPinned && mIsDockedToEdge) {
            if (!animating && !hasAnimationLeash && !mIsDragging
                    && !mPopUpAnimationController.isAnimating()) {
                applyDockedSurfaceState(t, sc);
            }
            return;
        }

        if (isPinned && !hasAnimationLeash && !mIsDragging) {
            final Rect contentBounds = getTaskSurfaceContentBounds();
            final Rect surfaceBounds = getTaskWindowSurfaceBounds();
            final float realScale = getWindowSurfaceRealScale();
            if (contentBounds.isEmpty()) {
                return;
            }
            applyPinnedSurfaceGeometry(t, sc, surfaceBounds, contentBounds, realScale);
            if (surfaceBounds.left != mLastSurfaceX || surfaceBounds.top != mLastSurfaceY
                    || contentBounds.width() != mLastSurfaceWidth
                    || contentBounds.height() != mLastSurfaceHeight
                    || mLastSurfaceScale != realScale) {
                PinnedWindowOverlayController.getInstance().updateOverlayPosition(
                        surfaceBounds.left, surfaceBounds.top,
                        contentBounds.width(), contentBounds.height(), realScale);
                mLastSurfaceX = surfaceBounds.left;
                mLastSurfaceY = surfaceBounds.top;
                mLastSurfaceWidth = contentBounds.width();
                mLastSurfaceHeight = contentBounds.height();
                mLastSurfaceScale = realScale;
            }
        }
    }

    void applyPinnedSurfaceGeometryForTransition(SurfaceControl.Transaction t,
            SurfaceControl surface) {
        if (mIsDockedToEdge) {
            if (!mPopUpAnimationController.isAnimating()) {
                applyDockedSurfaceState(t, surface);
            }
            return;
        }
        applyPinnedSurfaceGeometry(t, surface, getTaskWindowSurfaceBounds(),
                getTaskSurfaceContentBounds(), getWindowSurfaceRealScale());
    }

    boolean applyPopUpSurfaceGeometryForTransition(SurfaceControl.Transaction t,
            SurfaceControl surface) {
        if (surface == null || !surface.isValid()) {
            return false;
        }
        mIsExiting = false;
        final int curMode = mBridge.getWindowingMode(mTask);
        if (WindowConfiguration.isPinnedExtWindowMode(curMode)) {
            applyPinnedSurfaceGeometryForTransition(t, surface);
            return true;
        }
        if (WindowConfiguration.isMiniExtWindowMode(curMode)) {
            ensureMiniGeometryInitialized();
            final Rect displayBound = new Rect();
            mBridge.getDisplayBounds(mBridge.getDisplayContent(mTask), displayBound);
            final Rect taskBounds = new Rect();
            mBridge.getBounds(mTask, taskBounds);
            if (displayBound.isEmpty() || taskBounds.isEmpty()) {
                return false;
            }
            final Point pos = new Point();
            mWindowSurfaceScaleFactor = WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                    taskBounds, displayBound, mWindowCenterPosition, mWindowSurfaceScale,
                    false, getDisplayDensityDpi(), pos);
            final float realScale = getWindowSurfaceRealScale();
            t.setPosition(surface, pos.x, pos.y)
                    .setWindowCrop(surface, taskBounds.width(), taskBounds.height())
                    .setCornerRadius(surface, mCornerRadius)
                    .setScale(surface, realScale, realScale)
                    .setAlpha(surface, NORMAL_ALPHA)
                    .show(surface);
            mLastSurfaceX = pos.x;
            mLastSurfaceY = pos.y;
            mLastSurfaceScale = realScale;
            return true;
        }
        return false;
    }

    private void applyPinnedSurfaceGeometry(SurfaceControl.Transaction t, SurfaceControl surface,
            Rect surfaceBounds, Rect contentBounds, float scale) {
        t.setPosition(surface, surfaceBounds.left, surfaceBounds.top)
                .setWindowCrop(surface, contentBounds.width(), contentBounds.height())
                .setCornerRadius(surface, mCornerRadius)
                .setScale(surface, scale, scale)
                .setAlpha(surface, NORMAL_ALPHA)
                .show(surface);
    }

    /**
     * Parks the stashed task surface invisibly ({@code alpha = 0}, 1x1 crop) at the bezel while
     * keeping the task visible/resumed in WM; visual representation is rendered by
     * {@link EdgeDockPillView}.
     */
    private void applyDockedSurfaceState(SurfaceControl.Transaction t, SurfaceControl sc) {
        final Rect displayBound = new Rect();
        mBridge.getDisplayBounds(mBridge.getDisplayContent(mTask), displayBound);
        if (displayBound.isEmpty()) {
            return;
        }
        final int parkedX = mIsDockedLeft ? 0 : Math.max(0, displayBound.width() - 1);
        final int parkedY = Math.max(0, Math.min(mDockedPillCenterY, displayBound.height() - 1));
        t.setPosition(sc, parkedX, parkedY)
                .setWindowCrop(sc, 1, 1)
                .setAlpha(sc, 0.0f)
                .show(sc);
    }

    private float computePositionAndScaleForTransition(
            TaskWindowSurfaceInfo info, Point outPos, @Nullable Rect frozenBounds) {
        outPos.set(0, 0);
        if (info.mHasLiveFreezeSnapshot && info.mLiveFreezeScale > 0.05f) {
            outPos.set(info.mLiveFreezePos.x, info.mLiveFreezePos.y);
            return info.mLiveFreezeScale;
        }
        final int windowingMode = info.mFreezedWindowingMode != WINDOWING_MODE_UNDEFINED
                ? info.mFreezedWindowingMode
                : mBridge.getWindowingMode(info.mTask);

        if (WindowConfiguration.isPopUpWindowMode(windowingMode)) {
            final Rect displayBound = new Rect();
            mBridge.getDisplayBounds(mBridge.getDisplayContent(info.mTask), displayBound);
            final Rect bound = new Rect();
            if (info.mFreezedWindowingMode != WINDOWING_MODE_UNDEFINED
                    && frozenBounds != null && !frozenBounds.isEmpty()) {
                bound.set(frozenBounds);
            } else {
                mBridge.getBounds(info.mTask, bound);
            }
            if (WindowConfiguration.isPinnedExtWindowMode(windowingMode)) {
                final Rect surfaceBounds = info.getTaskWindowSurfaceBounds();
                outPos.set(surfaceBounds.left, surfaceBounds.top);
                return info.getWindowSurfaceRealScale();
            } else {
                info.ensureMiniGeometryInitialized();
                info.setWindowSurfaceScaleFactor(
                        WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                                bound, displayBound, info.getWindowCenterPosition(),
                                info.getWindowSurfaceScale(), false, info.getDisplayDensityDpi(), outPos));
                return info.getWindowSurfaceRealScale();
            }
        }
        return 1.0f;
    }

    private float computeCornerRadiusForTransition(TaskWindowSurfaceInfo info) {
        final int windowingMode = info.mFreezedWindowingMode != WINDOWING_MODE_UNDEFINED
                ? info.mFreezedWindowingMode
                : mBridge.getWindowingMode(info.mTask);
        return WindowConfiguration.isPopUpWindowMode(windowingMode) ? info.getCornerRadius() : 0f;
    }

    /**
     * Populates {@link TransitionData} for a mode-change transition without reflection.
     */
    void scheduleTransition(
            @NonNull TaskWindowSurfaceInfo freezeInfo,
            @NonNull DisplayInfo displayInfo,
            @Nullable Rect freezeBounds) {
        mTransitionData.startScale =
                computePositionAndScaleForTransition(
                        freezeInfo, mTransitionData.startPos, freezeBounds);
        if (WindowConfiguration.isPinnedExtWindowMode(mBridge.getWindowingMode(mTask))) {
            final Rect surfaceBounds = getTaskWindowSurfaceBounds();
            final Rect contentBounds = getTaskSurfaceContentBounds();
            mTransitionData.endPos.set(surfaceBounds.left, surfaceBounds.top);
            mTransitionData.endScale = getWindowSurfaceRealScale();
            mTransitionData.windowCrop.set(0, 0, contentBounds.width(), contentBounds.height());
        } else {
            mTransitionData.endScale =
                    computePositionAndScaleForTransition(this, mTransitionData.endPos, null);
            mBridge.getBounds(mTask, mTransitionData.windowCrop);
        }
        mTransitionData.startCornerRadius = computeCornerRadiusForTransition(freezeInfo);
        mTransitionData.endCornerRadius = computeCornerRadiusForTransition(this);
        mTransitionData.appBounds.set(0, 0, displayInfo.appWidth, displayInfo.appHeight);
        if (freezeBounds != null && !freezeBounds.isEmpty()) {
            mTransitionData.startDragBounds.set(freezeBounds);
        } else {
            mTransitionData.startDragBounds.set(mTransitionData.windowCrop);
        }
        mHasScheduledTransitionData = true;
        PopUpViewLogger.d(TAG, "scheduleTransition: startPos=" + mTransitionData.startPos
                + " endPos=" + mTransitionData.endPos
                + " scale=" + mTransitionData.startScale + "->" + mTransitionData.endScale
                + " radius=" + mTransitionData.startCornerRadius
                + "->" + mTransitionData.endCornerRadius);
    }

    /**
     * Builds live Pop-Up View geometry for {@code TRANSIT_OPEN}, {@code TRANSIT_TO_FRONT},
     * {@code TRANSIT_CLOSE}, and {@code TRANSIT_TO_BACK} transitions.
     */
    @NonNull
    TransitionData buildCurrentTransitionData(@NonNull DisplayInfo displayInfo) {
        final TransitionData data = new TransitionData();
        if (mIsExiting || mIsDockedToEdge) {
            // Exit animation already faded the surface out or task is parked in edge dock;
            // suppress transition geometry so it never flashes fullscreen.
            data.startScale = -1.0f;
            data.endScale = -1.0f;
            return data;
        }
        final float scale = computePositionAndScaleForTransition(this, data.endPos, null);
        data.startPos.set(data.endPos);
        data.startScale = scale;
        data.endScale = scale;
        final float radius = computeCornerRadiusForTransition(this);
        data.startCornerRadius = radius;
        data.endCornerRadius = radius;
        data.appBounds.set(0, 0, displayInfo.appWidth, displayInfo.appHeight);
        if (WindowConfiguration.isPinnedExtWindowMode(mBridge.getWindowingMode(mTask))) {
            final Rect contentBounds = getTaskSurfaceContentBounds();
            data.windowCrop.set(0, 0, contentBounds.width(), contentBounds.height());
        } else {
            mBridge.getBounds(mTask, data.windowCrop);
        }
        data.startDragBounds.set(data.windowCrop);
        return data;
    }

    boolean isCrossOverAnimating() {
        return mPopUpAnimationController.isCrossOverAnimating();
    }

    void playExitAnimation(boolean isFromLeaveButton, float startScale,
            PopUpAnimationController.OnAnimationEndCallback callback) {
        mPopUpAnimationController.playExitAnimation(isFromLeaveButton, startScale, callback);
    }

    void resizeWindowWithAnimation(Point startPos, Point endPos, int boundWidth,
            int boundHeight, float startWinScale, float endWinScale,
            Rect displayBound, boolean isLandscape) {
        mPopUpAnimationController.playResizeAnimation(startPos, endPos,
                boundWidth, boundHeight, startWinScale, endWinScale,
                displayBound, isLandscape, this);
    }

    void flingWindowToEdge(Point startPos, Point endPos, int boundWidth, int boundHeight,
            float winScale, float velX, float velY) {
        mPopUpAnimationController.playSpringAnimation(
                startPos, endPos, boundWidth, boundHeight, winScale, velX, velY);
    }

    boolean cancelPopUpViewAnimation() {
        mIsExiting = false;
        return mPopUpAnimationController.cancelAnimation();
    }

    // ---- Dragging & Edge Docking ----

    void startMoving(float x, float y) {
        final Rect bounds = getTaskWindowSurfaceBounds();
        final int[] animXY = new int[2];
        final float[] animScale = new float[1];
        if (mPopUpAnimationController.getCurrentAnimPosition(animXY, animScale)) {
            bounds.offsetTo(animXY[0], animXY[1]);
            final Point pos = new Point(bounds.left + bounds.width() / 2,
                    bounds.top + bounds.height() / 2);
            setWindowCenterPosition(pos);
            if (WindowConfiguration.isPinnedExtWindowMode(mBridge.getWindowingMode(mTask))) {
                final Rect displayBound = new Rect();
                mBridge.getDisplayBounds(mBridge.getDisplayContent(mTask), displayBound);
                setPinnedWindowVerticalPosRatio(pos, displayBound, true);
            }
            mPopUpAnimationController.clearAnimPosition();
        }
        cancelPopUpViewAnimation();
        mIsDragging = true;
        mCurrentDragAlpha = NORMAL_ALPHA;
        mDragStartX = x;
        mDragStartY = y;
        mDragLastX = x;
        mDragLastY = y;
        mDragStartTime = SystemClock.uptimeMillis();
        mDragStartCenterPosition = getWindowCenterPosition();
        if (mVelocityTracker != null) {
            mVelocityTracker.recycle();
        }
        mVelocityTracker = VelocityTracker.obtain();
        final long now = SystemClock.uptimeMillis();
        final MotionEvent syntheticEvent = MotionEvent.obtain(
                now, now, MotionEvent.ACTION_DOWN, x, y, 0);
        mVelocityTracker.addMovement(syntheticEvent);
        syntheticEvent.recycle();
        mDragStartLeft = bounds.left;
        mDragStartTop = bounds.top;
        PopUpViewLogger.d(TAG, "startMoving: start=(" + x + "," + y + ") bounds=" + bounds);
    }

    void updateMoving(float x, float y) {
        mDragLastX = x;
        mDragLastY = y;
        if (mVelocityTracker != null) {
            final long now = SystemClock.uptimeMillis();
            final MotionEvent syntheticEvent = MotionEvent.obtain(
                    now, now, MotionEvent.ACTION_MOVE, x, y, 0);
            mVelocityTracker.addMovement(syntheticEvent);
            syntheticEvent.recycle();
        }
        moveTo(x, y);
    }

    private void moveTo(float x, float y) {
        if (!mIsDragging) {
            return;
        }
        final float dx = x - mDragStartX;
        final float dy = y - mDragStartY;
        final int newLeft = (int) (mDragStartLeft + dx);
        final int newTop = (int) (mDragStartTop + dy);
        final boolean isPinned = WindowConfiguration.isPinnedExtWindowMode(
                mBridge.getWindowingMode(mTask));
        final float scale = getWindowSurfaceRealScale();

        final Rect contentBounds = new Rect();
        if (isPinned) {
            contentBounds.set(getTaskSurfaceContentBounds());
        } else {
            mBridge.getBounds(mTask, contentBounds);
        }
        final int scaledWidth = Math.max(1, (int) (contentBounds.width() * scale));
        final int scaledHeight = Math.max(1, (int) (contentBounds.height() * scale));
        final Rect displayBound = new Rect();
        mBridge.getDisplayBounds(mBridge.getDisplayContent(mTask), displayBound);

        // Interactive edge-approach preview: gently attenuate alpha as a Pinned window pushes
        // past the left/right screen bezel so the user feels the magnetic edge-stash affordance.
        float dragAlpha = NORMAL_ALPHA;
        if (isPinned && !displayBound.isEmpty()) {
            final int leftOverhang = Math.max(0, -newLeft);
            final int rightOverhang = Math.max(0, (newLeft + scaledWidth) - displayBound.width());
            final int overhang = Math.max(leftOverhang, rightOverhang);
            if (overhang > 0) {
                final float ratio = Math.min(1.0f, overhang / (scaledWidth * 0.48f));
                dragAlpha = NORMAL_ALPHA - (NORMAL_ALPHA - EDGE_APPROACH_MIN_ALPHA) * ratio;
            }
        }
        mCurrentDragAlpha = dragAlpha;

        final SurfaceControl sc = mBridge.getSurfaceControl(mTask);
        if (sc != null && sc.isValid()) {
            try (SurfaceControl.Transaction t = mBridge.createTransaction()) {
                t.setPosition(sc, newLeft, newTop)
                        .setScale(sc, scale, scale)
                        .setAlpha(sc, dragAlpha)
                        .apply();
            }
        }
        mWindowCenterPosition.set(newLeft + scaledWidth / 2, newTop + scaledHeight / 2);
        if (isPinned) {
            setPinnedWindowVerticalPosRatio(mWindowCenterPosition, displayBound, true);
            PinnedWindowOverlayController.getInstance().updateOverlayPosition(
                    newLeft, newTop, contentBounds.width(), contentBounds.height(), scale);
        } else {
            saveCustomMiniCenter(mWindowCenterPosition, displayBound);
            final Rect liveRect = new Rect(newLeft, newTop,
                    newLeft + scaledWidth, newTop + scaledHeight);
            DimmerWindow.getInstance().onDragResizeChanged(
                    mWindowSurfaceScale, liveRect,
                    WindowResizingAlgorithm.isDisplayLandscape(displayBound));
        }
    }

    void finishMoving() {
        if (!mIsDragging) {
            return;
        }
        final Rect surfaceBounds = getTaskWindowSurfaceBounds();
        mIsDragging = false;

        if (mVelocityTracker != null) {
            mVelocityTracker.computeCurrentVelocity(1000,
                    ViewConfiguration.get(mBridge.getContext()).getScaledMaximumFlingVelocity());
        }
        final float xVelocity = mVelocityTracker != null ? mVelocityTracker.getXVelocity() : 0.0f;
        final float yVelocity = mVelocityTracker != null ? mVelocityTracker.getYVelocity() : 0.0f;
        if (mVelocityTracker != null) {
            mVelocityTracker.recycle();
            mVelocityTracker = null;
        }

        final Rect displayBound = new Rect();
        mBridge.getDisplayBounds(mBridge.getDisplayContent(mTask), displayBound);
        final Point startPos = new Point(surfaceBounds.left, surfaceBounds.top);
        final Point currentCenterPos = new Point(
                surfaceBounds.left + surfaceBounds.width() / 2,
                surfaceBounds.top + surfaceBounds.height() / 2);

        final boolean isPinned = WindowConfiguration.isPinnedExtWindowMode(
                mBridge.getWindowingMode(mTask));
        final Rect bounds = new Rect();
        if (isPinned) {
            bounds.set(getTaskSurfaceContentBounds());
        } else {
            mBridge.getBounds(mTask, bounds);
        }

        if (isPinned) {
            setPinnedWindowVerticalPosRatio(currentCenterPos, displayBound, true);
            if (shouldSlideToEdge(surfaceBounds, displayBound, xVelocity, yVelocity)) {
                dockToEdge(surfaceBounds, displayBound);
                return;
            }
            // Restore full opacity if user pulled back from the edge without docking.
            if (mCurrentDragAlpha < NORMAL_ALPHA) {
                mCurrentDragAlpha = NORMAL_ALPHA;
                final SurfaceControl sc = mBridge.getSurfaceControl(mTask);
                if (sc != null && sc.isValid()) {
                    try (SurfaceControl.Transaction t = mBridge.createTransaction()) {
                        t.setAlpha(sc, NORMAL_ALPHA).apply();
                    }
                }
            }
        }

        final int dpi = getDisplayDensityDpi();
        final Rect boundaryGap = isPinned
                ? WindowResizingAlgorithm.getPinnedBoundaryGapAfterMoving(
                        displayBound, surfaceBounds, xVelocity, yVelocity, dpi)
                : WindowResizingAlgorithm.getBoundaryGapAfterMoving(
                        displayBound.width(), displayBound, surfaceBounds,
                        currentCenterPos.x, currentCenterPos.y, xVelocity, yVelocity, dpi);

        setWindowBoundaryGap(
                boundaryGap.left, boundaryGap.top, boundaryGap.right, boundaryGap.bottom);

        final float realScale = getWindowSurfaceRealScale();
        final Point endPos = new Point();
        WindowResizingAlgorithm.getCenterByBoundaryGap(bounds, displayBound, boundaryGap,
                isPinned ? getPinnedWindowVerticalPosRatio(displayBound) : -1f,
                currentCenterPos, realScale, dpi, endPos);
        if (!isPinned && WindowResizingAlgorithm.isLargeScreen(displayBound, dpi)) {
            WindowResizingAlgorithm.clampCenterWithinSafeBounds(
                    bounds, displayBound, realScale, dpi, endPos);
        }

        setWindowCenterPosition(endPos);
        if (isPinned) {
            setPinnedWindowVerticalPosRatio(endPos, displayBound, true);
        } else {
            saveCustomMiniCenter(endPos, displayBound);
            DimmerWindow.getInstance().onResizeChanged();
        }
        endPos.x -= (int) (bounds.width() * realScale / 2);
        endPos.y -= (int) (bounds.height() * realScale / 2);

        flingWindowToEdge(startPos, endPos, bounds.width(), bounds.height(),
                realScale, xVelocity, yVelocity);

        PopUpViewLogger.d(TAG, "finishMoving: startPos=" + startPos + " endPos=" + endPos
                + " boundaryGap=" + boundaryGap + " vel=(" + xVelocity + "," + yVelocity + ")");
    }

    private boolean shouldSlideToEdge(Rect surfaceBounds, Rect displayBound,
            float xVelocity, float yVelocity) {
        if (mIsDockedToEdge || displayBound.isEmpty() || surfaceBounds.isEmpty()) {
            return false;
        }
        final int dpi = getDisplayDensityDpi();
        final float velThresh = WindowResizingAlgorithm.getVelocityThresholdPx(displayBound, dpi);
        final int gap = WindowResizingAlgorithm.getBoundaryGapPx(displayBound, dpi);

        // 1. Deliberate overhang drag past > 32% off the left or right screen bezel.
        final int overhangTrigger = Math.round(surfaceBounds.width() * DRAG_OVERHANG_DOCK_RATIO);
        final boolean draggedPastLeft = surfaceBounds.left <= -overhangTrigger
                && xVelocity <= velThresh * 0.35f;
        final boolean draggedPastRight = surfaceBounds.right >= displayBound.width() + overhangTrigger
                && xVelocity >= -velThresh * 0.35f;
        if (draggedPastLeft || draggedPastRight) {
            return true;
        }

        // 2. Crisp horizontal outward flick near the screen edge.
        final int threshold = (int) (displayBound.width() * SLIDE_TO_EDGE_THRESHOLD_RATIO);
        final boolean nearLeftEdge = surfaceBounds.left < threshold;
        final boolean nearRightEdge = surfaceBounds.right > displayBound.width() - threshold;
        final float flickThresh = velThresh * 0.72f;
        final boolean fastLeftSwipe = xVelocity < -flickThresh;
        final boolean fastRightSwipe = xVelocity > flickThresh;
        final boolean isHorizontalSwipe = Math.abs(xVelocity) > Math.abs(yVelocity) * 1.6f;
        final boolean isOutwardSwipe = (nearLeftEdge && fastLeftSwipe)
                || (nearRightEdge && fastRightSwipe);
        return isHorizontalSwipe && isOutwardSwipe
                && (surfaceBounds.left < gap || surfaceBounds.right > displayBound.width() - gap);
    }

    private void dockToEdge(Rect surfaceBounds, Rect displayBound) {
        cancelPopUpViewAnimation();
        mPopUpAnimationController.clearAnimPosition();

        final boolean toLeft = surfaceBounds.centerX() < displayBound.width() / 2;
        mIsDockedLeft = toLeft;
        mIsDockedToEdge = true;

        final Rect taskBounds = getTaskSurfaceContentBounds();
        mOriginalBoundsBeforeDock.set(taskBounds);
        mOriginalScaleBeforeDock = getWindowSurfaceRealScale();
        mOriginalCornerRadiusBeforeDock = getCornerRadius();

        final float realScale = mOriginalScaleBeforeDock;
        final int dpi = getDisplayDensityDpi();
        final int gap = WindowResizingAlgorithm.getBoundaryGapPx(displayBound, dpi);

        final DockPillLayout layout = computeDockPillLayout(
                displayBound, toLeft, surfaceBounds.centerY());
        mDockedPillCenterY = layout.pillCenterY;

        final int windowWidth = Math.round(taskBounds.width() * realScale);
        final int dockedCenterX = toLeft
                ? (gap + windowWidth / 2)
                : (displayBound.width() - gap - windowWidth / 2);
        final Point restoredCenterHint = new Point(dockedCenterX, mDockedPillCenterY);

        setWindowBoundaryGap(toLeft ? gap : 0, 0, toLeft ? 0 : gap, 0);
        setPinnedWindowVerticalPosRatio(restoredCenterHint, displayBound, true);
        mOriginalCenterPositionBeforeDock.set(restoredCenterHint);
        mWindowCenterPosition.set(restoredCenterHint);

        // Glide & shrink the Pinned surface seamlessly into the bezel at mDockedPillCenterY.
        final float endScale = Math.max(0.10f, realScale * 0.42f);
        final int endW = Math.round(taskBounds.width() * endScale);
        final int endH = Math.round(taskBounds.height() * endScale);
        final int endX = toLeft
                ? -Math.round(endW * 0.65f)
                : displayBound.width() - Math.round(endW * 0.35f);
        final int endY = mDockedPillCenterY - endH / 2;

        final float startAlpha = mCurrentDragAlpha;
        mCurrentDragAlpha = NORMAL_ALPHA;

        PopUpWindowController.getInstance().triggerVibrate();

        mPopUpAnimationController.playDockTuckInAnimation(
                surfaceBounds.left, surfaceBounds.top, endX, endY,
                realScale, endScale,
                taskBounds.width(), taskBounds.height(),
                mOriginalCornerRadiusBeforeDock, startAlpha,
                mTask, null);

        PinnedWindowOverlayController.getInstance().enterDockedMode(
                toLeft,
                layout.overlayX, layout.overlayY, layout.overlayW, layout.overlayH,
                layout.pillW, layout.pillH, layout.shadowPad,
                layout.cornerRadius, layout.iconSize,
                resolveTaskPackageName(), UserHandle.USER_CURRENT, /* animate= */ true);
    }

    /**
     * Restores the edge-docked Pinned Pop-Up View smoothly with a lively spring pop-out directly
     * from the docked pill's current edge position.
     */
    void restoreFromDocked() {
        if (!mIsDockedToEdge) {
            return;
        }
        mIsDockedToEdge = false;
        cancelPopUpViewAnimation();

        final Rect displayBound = new Rect();
        mBridge.getDisplayBounds(mBridge.getDisplayContent(mTask), displayBound);
        if (displayBound.isEmpty()) {
            PinnedWindowOverlayController.getInstance().setDockedState(false);
            return;
        }

        final float realScale = mOriginalScaleBeforeDock > 0f
                ? mOriginalScaleBeforeDock : getWindowSurfaceRealScale();
        final Rect bounds = !mOriginalBoundsBeforeDock.isEmpty()
                ? mOriginalBoundsBeforeDock : getTaskSurfaceContentBounds();
        final int dpi = getDisplayDensityDpi();
        final Point centerHint = new Point(
                mOriginalCenterPositionBeforeDock.x, mDockedPillCenterY);

        final Point endCenter = new Point();
        WindowResizingAlgorithm.getCenterByBoundaryGap(bounds, displayBound, getWindowBoundaryGap(),
                getPinnedWindowVerticalPosRatio(displayBound), centerHint, realScale, dpi, endCenter);

        setWindowCenterPosition(endCenter);
        setPinnedWindowVerticalPosRatio(endCenter, displayBound, true);

        final int endX = endCenter.x - Math.round(bounds.width() * realScale * 0.5f);
        final int endY = endCenter.y - Math.round(bounds.height() * realScale * 0.5f);

        // Launch smoothly from the exact docked pill edge position.
        final float startScale = Math.max(0.10f, realScale * 0.45f);
        final int startW = Math.round(bounds.width() * startScale);
        final int startH = Math.round(bounds.height() * startScale);
        final int startX = mIsDockedLeft
                ? -Math.round(startW * 0.45f)
                : displayBound.width() - Math.round(startW * 0.55f);
        final int startY = mDockedPillCenterY - startH / 2;

        final float targetCorner = mOriginalCornerRadiusBeforeDock > 0f
                ? mOriginalCornerRadiusBeforeDock : mPinnedWindowCornerRadius;
        mCornerRadius = targetCorner;

        PinnedWindowOverlayController.getInstance().exitDockedMode(
                /* animate= */ true, endX, endY, bounds.width(), bounds.height(), realScale);

        mPopUpAnimationController.playDockRestoreSpringAnimation(
                startX, startY, endX, endY,
                startScale, realScale,
                bounds.width(), bounds.height(),
                targetCorner, mTask,
                () -> PinnedWindowOverlayController.getInstance().updateOverlayPosition(
                        endX, endY, bounds.width(), bounds.height(), realScale));

        mLastSurfaceX = endX;
        mLastSurfaceY = endY;
        mLastSurfaceWidth = bounds.width();
        mLastSurfaceHeight = bounds.height();
        mLastSurfaceScale = realScale;

        PopUpViewLogger.d(TAG, "restoreFromDocked: endPos=(" + endX + "," + endY
                + ") realScale=" + realScale);
    }

    boolean isDockedToEdge() {
        return mIsDockedToEdge;
    }

    void cancelMoving() {
        if (!mIsDragging) {
            return;
        }
        mIsDragging = false;
        mCurrentDragAlpha = NORMAL_ALPHA;
        if (mVelocityTracker != null) {
            mVelocityTracker.recycle();
            mVelocityTracker = null;
        }
        if (mDragStartCenterPosition != null) {
            mWindowCenterPosition.set(mDragStartCenterPosition.x, mDragStartCenterPosition.y);
        }
        final SurfaceControl sc = mBridge.getSurfaceControl(mTask);
        if (sc != null && sc.isValid()) {
            try (SurfaceControl.Transaction t = mBridge.createTransaction()) {
                t.setPosition(sc, mDragStartLeft, mDragStartTop)
                        .setAlpha(sc, NORMAL_ALPHA)
                        .apply();
            }
        }
        PopUpViewLogger.d(TAG, "cancelMoving: restored to start position");
    }

    /**
     * Toggles Pinned Pop-Up View between small and large scales with spring overshoot animation
     * via {@link PopUpAnimationController#playToggleResizeWindowAnimation}.
     */
    void toggleResize() {
        final Rect startSurfaceBounds = getTaskWindowSurfaceBounds();
        final Point startPos = new Point(startSurfaceBounds.left, startSurfaceBounds.top);
        final float startScale = getWindowSurfaceRealScale();
        final boolean isCurrentlySmall = mIsPinnedWindowSmall;
        final boolean nextSmall = !isCurrentlySmall;

        final Configuration cfg = mBridge.getConfiguration(mTask);
        final int orientation = cfg != null ? cfg.orientation : Configuration.ORIENTATION_PORTRAIT;
        final Rect displayBound = new Rect();
        mBridge.getDisplayBounds(mBridge.getDisplayContent(mTask), displayBound);
        final int dpi = getDisplayDensityDpi();

        final boolean isPinned = WindowConfiguration.isPinnedExtWindowMode(
                mBridge.getWindowingMode(mTask));
        final Rect bounds = new Rect();
        mBridge.getBounds(mTask, bounds);

        mIsPinnedWindowSmall = nextSmall;
        final float newScale = WindowResizingAlgorithm.getDefaultPinnedWindowScale(
                orientation, nextSmall, displayBound, bounds, dpi);
        setWindowSurfaceScale(newScale);

        if (isPinned && !displayBound.isEmpty() && !bounds.isEmpty()) {
            updatePinnedSurfaceScaleFactor(bounds, displayBound);
            final Point pos = new Point();
            WindowResizingAlgorithm.getCenterByBoundaryGap(
                    bounds, displayBound, getWindowBoundaryGap(),
                    getPinnedWindowVerticalPosRatio(displayBound),
                    getWindowCenterPosition(), getWindowSurfaceRealScale(), dpi, pos);
            setWindowCenterPosition(pos);
            setPinnedWindowVerticalPosRatio(pos, displayBound, true);
        }

        final float endScale = isPinned ? getWindowSurfaceRealScale() : newScale;
        final Rect contentBounds = isPinned ? getTaskSurfaceContentBounds() : bounds;
        final Rect endSurfaceBounds = getTaskWindowSurfaceBounds();
        final Point endPos = new Point(endSurfaceBounds.left, endSurfaceBounds.top);
        mLastSurfaceX = endPos.x;
        mLastSurfaceY = endPos.y;
        mLastSurfaceWidth = contentBounds.width();
        mLastSurfaceHeight = contentBounds.height();
        mLastSurfaceScale = endScale;

        mPopUpAnimationController.playToggleResizeWindowAnimation(
                startPos, endPos, startScale, endScale, null);

        PopUpViewLogger.d(TAG, "toggleResize (animated): "
                + (isCurrentlySmall ? "small->large" : "large->small")
                + " scale=" + startScale + "->" + endScale
                + " pos=" + startPos + "->" + endPos);
    }

    boolean isPinnedWindowSmall() {
        return mIsPinnedWindowSmall;
    }

    void resetDraggingState() {
        if (mIsDragging) {
            mIsDragging = false;
            mCurrentDragAlpha = NORMAL_ALPHA;
            if (mVelocityTracker != null) {
                mVelocityTracker.recycle();
                mVelocityTracker = null;
            }
        }
    }

    @Override
    public String toString() {
        return "Task=" + mTask
                + " {mode=" + mBridge.getWindowingMode(mTask)
                + ", scale=" + mWindowSurfaceScale
                + ", factor=" + mWindowSurfaceScaleFactor
                + ", center=" + mWindowCenterPosition
                + ", docked=" + mIsDockedToEdge
                + "}";
    }
}
