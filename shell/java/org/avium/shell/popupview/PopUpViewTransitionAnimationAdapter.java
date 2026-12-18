/*
 * Copyright (C) 2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.shell.popupview;

import static android.view.WindowManager.TRANSIT_CHANGE;
import static android.window.TransitionInfo.FLAG_LAUNCH_POP_UP_VIEW_FROM_RECENTS;

import static org.avium.shell.popupview.PopUpViewTransitionHandler.DEBUG_POP_UP;

import android.app.ActivityManager.RunningTaskInfo;
import android.app.WindowConfiguration;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.graphics.Matrix;
import android.graphics.Point;
import android.graphics.Rect;
import android.util.Slog;
import android.view.SurfaceControl;
import android.view.animation.Animation;
import android.view.animation.Interpolator;
import android.view.animation.LinearInterpolator;
import android.view.animation.Transformation;
import android.window.TransitionInfo.Change;
import android.window.TransitionInfo.Root;

/**
 * Applies per-frame surface matrix, alpha, clip-rect, and curve-synchronized corner radius
 * updates for Pop-Up View transitions, and records the latest applied frame for smooth
 * {@code mergeAnimation} interruption handoff.
 */
class PopUpViewTransitionAnimationAdapter {

    private static final String TAG = "PopUpViewTransitionAnimationAdapter";
    private static final Interpolator FALLBACK_INTERPOLATOR = new LinearInterpolator();

    final Point mContentRelOffset = new Point();
    final Point mRootOffset = new Point();
    final Rect mRect = new Rect();
    final Transformation mTransformation = new Transformation();
    final float[] mMatrix = new float[9];
    final float[] mVecs = new float[4];

    final Animation mAnimation;
    final Change mChange;
    final SurfaceControl mLeash;

    final Interpolator mCornerInterpolator;
    final long mCornerDuration;
    final float mStartCornerRadius;
    final float mEndCornerRadius;

    private final boolean mHasSnapshot;

    private boolean mHasLiveFrame = false;
    private int mLastPosX;
    private int mLastPosY;
    private float mLastScale = 1.0f;
    private float mLastCornerRadius;

    PopUpViewTransitionAnimationAdapter(
            @NonNull Animation animation,
            @NonNull Change change,
            @Nullable Point rootOffset,
            @Nullable Interpolator cornerInterpolator,
            long cornerDuration,
            float startCornerRadius,
            float endCornerRadius) {
        this(animation, change, change.getLeash(), false, rootOffset,
                cornerInterpolator, cornerDuration, startCornerRadius, endCornerRadius);
    }

    PopUpViewTransitionAnimationAdapter(
            @NonNull Animation animation,
            @NonNull Change change,
            @NonNull SurfaceControl leash,
            boolean hasSnapshot,
            @Nullable Interpolator cornerInterpolator,
            long cornerDuration,
            float startCornerRadius,
            float endCornerRadius) {
        this(animation, change, leash, hasSnapshot, null,
                cornerInterpolator, cornerDuration, startCornerRadius, endCornerRadius);
    }

    PopUpViewTransitionAnimationAdapter(
            @NonNull Animation animation,
            @NonNull Change change,
            @NonNull SurfaceControl leash,
            boolean hasSnapshot,
            @Nullable Point rootOffset,
            @Nullable Interpolator cornerInterpolator,
            long cornerDuration,
            float startCornerRadius,
            float endCornerRadius) {
        mAnimation = animation;
        mChange = change;
        mLeash = leash;
        mHasSnapshot = hasSnapshot;
        if (rootOffset != null) {
            mRootOffset.set(rootOffset.x, rootOffset.y);
        }
        mCornerInterpolator =
                cornerInterpolator != null ? cornerInterpolator : FALLBACK_INTERPOLATOR;
        mCornerDuration = cornerDuration;
        mStartCornerRadius = startCornerRadius;
        mEndCornerRadius = endCornerRadius;
    }

    boolean hasLiveFrame() {
        return mHasLiveFrame;
    }

    int getLastPosX() {
        return mLastPosX;
    }

    int getLastPosY() {
        return mLastPosY;
    }

    float getLastScale() {
        return mLastScale;
    }

    float getLastCornerRadius() {
        return mLastCornerRadius;
    }

    void prepareForFirstFrame(@NonNull SurfaceControl.Transaction t) {
        if (DEBUG_POP_UP) {
            Slog.d(TAG, "prepareForFirstFrame: leash=" + mLeash);
        }
        if (!mHasSnapshot && mChange.getSnapshot() != null && mChange.getSnapshot().isValid()) {
            t.reparent(mChange.getSnapshot(), null);
        }
        if (mLeash.isValid()) {
            t.show(mLeash);
        }
        mAnimation.getTransformation(0L, mTransformation);
        onAnimationUpdateInner(t, 0L);
    }

    void onAnimationUpdate(@NonNull SurfaceControl.Transaction t, long currentPlayTime) {
        final long duration = getDurationHint();
        final long clampedTime = Math.min(currentPlayTime, duration);
        mAnimation.getTransformation(clampedTime, mTransformation);
        onAnimationUpdateInner(t, clampedTime);
    }

    protected float computeCornerRadius(long currentPlayTime) {
        if (mChange.hasPopUpViewFlags(FLAG_LAUNCH_POP_UP_VIEW_FROM_RECENTS)) {
            return Math.max(0.0f, mEndCornerRadius);
        }
        if (mCornerDuration <= 0L) {
            return mEndCornerRadius;
        }
        final float rawFraction = Math.max(0.0f,
                Math.min(1.0f, (float) currentPlayTime / (float) mCornerDuration));
        final float interpolated = mCornerInterpolator.getInterpolation(rawFraction);
        return Math.max(0.0f,
                mStartCornerRadius + (mEndCornerRadius - mStartCornerRadius) * interpolated);
    }

    protected void recordLiveFrame(float cornerRadius) {
        recordLiveFrameWithOffset(cornerRadius, 0, 0);
    }

    protected void recordLiveFrameWithOffset(float cornerRadius, int offsetX, int offsetY) {
        mTransformation.getMatrix().getValues(mMatrix);
        mLastPosX = Math.round(mMatrix[Matrix.MTRANS_X] + offsetX);
        mLastPosY = Math.round(mMatrix[Matrix.MTRANS_Y] + offsetY);
        mLastScale = mMatrix[Matrix.MSCALE_X];
        mLastCornerRadius = cornerRadius;
        mHasLiveFrame = true;
    }

    void onAnimationUpdateInner(@NonNull SurfaceControl.Transaction t, long currentPlayTime) {
        if (!mLeash.isValid()) {
            return;
        }
        final float radius = computeCornerRadius(currentPlayTime);
        recordLiveFrame(radius);
        // Compensate for TransitionInfo.Root offset while leash is reparented under transition root.
        if (mRootOffset.x != 0 || mRootOffset.y != 0) {
            mTransformation.getMatrix().postTranslate(-mRootOffset.x, -mRootOffset.y);
        }
        t.setMatrix(mLeash, mTransformation.getMatrix(), mMatrix);
        t.setAlpha(mLeash, mTransformation.getAlpha());
        t.setCornerRadius(mLeash, radius);
        if (mChange.mPopUpView != null && !mChange.mPopUpView.mWindowCrop.isEmpty()) {
            final Rect endCrop = mChange.mPopUpView.mWindowCrop;
            final Rect startBounds = mChange.mPopUpView.mStartDragBounds;
            if (!mChange.hasPopUpViewFlags(FLAG_LAUNCH_POP_UP_VIEW_FROM_RECENTS)
                    && startBounds != null && !startBounds.isEmpty()
                    && (startBounds.width() != endCrop.width()
                            || startBounds.height() != endCrop.height())) {
                final float frac = mCornerDuration > 0L
                        ? mCornerInterpolator.getInterpolation(Math.max(0.0f,
                                Math.min(1.0f, (float) currentPlayTime / (float) mCornerDuration)))
                        : 1.0f;
                final int cropW = Math.max(1, Math.round(
                        startBounds.width() + (endCrop.width() - startBounds.width()) * frac));
                final int cropH = Math.max(1, Math.round(
                        startBounds.height() + (endCrop.height() - startBounds.height()) * frac));
                mRect.set(0, 0, cropW, cropH);
                t.setWindowCrop(mLeash, mRect);
            } else {
                t.setWindowCrop(mLeash, endCrop);
            }
        }
    }

    void onAnimationEnd(@NonNull SurfaceControl.Transaction t) {
        final RunningTaskInfo task = mChange.getTaskInfo();
        if (task != null && WindowConfiguration.isPopUpWindowMode(task.getWindowingMode())) {
            // Transition.buildFinishTransaction() reparents targetLeash back to origParent
            // and applies exact live Pop-Up View geometry via applyPopUpSurfaceGeometryForTransition().
            return;
        }
        if (mChange.getMode() == TRANSIT_CHANGE && task != null
                && !WindowConfiguration.isPopUpWindowMode(task.getWindowingMode())) {
            // The WM finish transaction has the final transform and crop after rotation.
            return;
        }
        mRootOffset.set(0, 0);
        onAnimationUpdate(t, getDurationHint());
    }

    long getDurationHint() {
        return Math.max(mAnimation.computeDurationHint(), mCornerDuration);
    }

    static final class SnapshotAdapter extends PopUpViewTransitionAnimationAdapter {

        SnapshotAdapter(
                @NonNull Animation animation,
                @NonNull Change change,
                @NonNull SurfaceControl leash) {
            super(animation, change, leash, true, null, 0L, 0f, 0f);
        }

        @Override
        void onAnimationUpdateInner(@NonNull SurfaceControl.Transaction t, long currentPlayTime) {
            if (!mLeash.isValid()) {
                return;
            }
            mTransformation.getMatrix().postTranslate(0.0f, 0.0f);
            t.setMatrix(mLeash, mTransformation.getMatrix(), mMatrix);
            t.setAlpha(mLeash, mTransformation.getAlpha());
        }

        @Override
        void onAnimationEnd(@NonNull SurfaceControl.Transaction t) {
            super.onAnimationEnd(t);
            if (mLeash.isValid()) {
                t.remove(mLeash);
            }
        }
    }

    /**
     * Bounds-change adapter for drag-to-fullscreen transitions, including live corner-radius
     * interpolation from {@code miniCornerRadius -> displayCornerRadius}.
     */
    static final class BoundsChangeAdapter extends PopUpViewTransitionAnimationAdapter {

        BoundsChangeAdapter(
                @NonNull Animation animation,
                @NonNull Change change,
                @NonNull Root root,
                @Nullable Interpolator cornerInterpolator,
                long cornerDuration,
                float startCornerRadius,
                float endCornerRadius) {
            super(animation, change, change.getLeash(), false,
                    cornerInterpolator, cornerDuration, startCornerRadius, endCornerRadius);
            final Rect endAbsBounds = change.getEndAbsBounds();
            if (change.getParent() != null) {
                mContentRelOffset.set(change.getEndRelOffset());
            } else {
                final Point offset = root.getOffset();
                mContentRelOffset.set(endAbsBounds.left - offset.x, endAbsBounds.top - offset.y);
            }
        }

        @Override
        void onAnimationUpdateInner(@NonNull SurfaceControl.Transaction t, long currentPlayTime) {
            if (!mLeash.isValid()) {
                return;
            }
            final float radius = computeCornerRadius(currentPlayTime);
            final Rect endAbsBounds = mChange.getEndAbsBounds();
            recordLiveFrameWithOffset(radius, endAbsBounds.left, endAbsBounds.top);

            mTransformation.getMatrix().postTranslate(mContentRelOffset.x, mContentRelOffset.y);
            t.setMatrix(mLeash, mTransformation.getMatrix(), mMatrix);
            t.setAlpha(mLeash, mTransformation.getAlpha());

            mVecs[0] = 1.0f;
            mVecs[1] = 0.0f;
            mVecs[2] = 0.0f;
            mVecs[3] = 1.0f;
            mTransformation.getMatrix().mapVectors(mVecs);
            mVecs[0] = mVecs[0] != 0f ? 1.0f / mVecs[0] : 1.0f;
            mVecs[3] = mVecs[3] != 0f ? 1.0f / mVecs[3] : 1.0f;

            final Rect clipRect = mTransformation.getClipRect();
            mRect.left = (int) (clipRect.left * mVecs[0] + 0.5f);
            mRect.right = (int) (clipRect.right * mVecs[0] + 0.5f);
            mRect.top = (int) (clipRect.top * mVecs[3] + 0.5f);
            mRect.bottom = (int) (clipRect.bottom * mVecs[3] + 0.5f);
            t.setCrop(mLeash, mRect);
            t.setCornerRadius(mLeash, radius);
        }
    }
}
