/*
 * Copyright (C) 2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.shell.popupview;

import static android.view.WindowManager.TRANSIT_CHANGE;
import static android.window.TransitionInfo.FLAG_LAUNCH_POP_UP_VIEW_FROM_RECENTS;

import static org.avium.shell.popupview.PopUpViewTransitionHandler.DEBUG_POP_UP;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityManager.RunningTaskInfo;
import android.app.WindowConfiguration;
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
 * Applies per-frame surface matrix, alpha, clip-rect, and visual-space corner radius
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
    final float mStartVisualScale;
    final float mEndVisualScale;
    final boolean mScaleCompensateCornerRadius;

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
                cornerInterpolator, cornerDuration, startCornerRadius, endCornerRadius,
                1.0f, 1.0f, false);
    }

    PopUpViewTransitionAnimationAdapter(
            @NonNull Animation animation,
            @NonNull Change change,
            @Nullable Point rootOffset,
            @Nullable Interpolator cornerInterpolator,
            long cornerDuration,
            float startCornerRadius,
            float endCornerRadius,
            float startVisualScale,
            float endVisualScale,
            boolean scaleCompensateCornerRadius) {
        this(animation, change, change.getLeash(), false, rootOffset,
                cornerInterpolator, cornerDuration, startCornerRadius, endCornerRadius,
                startVisualScale, endVisualScale, scaleCompensateCornerRadius);
    }

    PopUpViewTransitionAnimationAdapter(
            @Nullable Animation animation,
            @NonNull Change change,
            @NonNull SurfaceControl leash,
            boolean hasSnapshot,
            @Nullable Point rootOffset,
            @Nullable Interpolator cornerInterpolator,
            long cornerDuration,
            float startCornerRadius,
            float endCornerRadius,
            float startVisualScale,
            float endVisualScale,
            boolean scaleCompensateCornerRadius) {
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
        mStartVisualScale = startVisualScale > 0f ? startVisualScale : 1.0f;
        mEndVisualScale = endVisualScale > 0f ? endVisualScale : 1.0f;
        mScaleCompensateCornerRadius = scaleCompensateCornerRadius;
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
        if (mAnimation != null) {
            mAnimation.getTransformation(0L, mTransformation);
        }
        onAnimationUpdateInner(t, 0L);
    }

    void onAnimationUpdate(@NonNull SurfaceControl.Transaction t, long currentPlayTime) {
        final long duration = getDurationHint();
        final long clampedTime = Math.min(currentPlayTime, duration);
        if (mAnimation != null) {
            mAnimation.getTransformation(clampedTime, mTransformation);
        }
        onAnimationUpdateInner(t, clampedTime);
    }

    protected static float clamp01(float value) {
        return Math.max(0.0f, Math.min(1.0f, value));
    }

    protected float computeCornerRadius(long currentPlayTime, float liveScale) {
        if (mChange.hasPopUpViewFlags(FLAG_LAUNCH_POP_UP_VIEW_FROM_RECENTS)) {
            return Math.max(0.0f, mEndCornerRadius);
        }
        final float safeScale = Math.max(0.05f, liveScale);
        if (mCornerDuration <= 0L) {
            return Math.max(0.0f, mEndCornerRadius);
        }
        final float rawFraction = clamp01((float) currentPlayTime / (float) mCornerDuration);
        final float interpolated = clamp01(mCornerInterpolator.getInterpolation(rawFraction));
        if (mScaleCompensateCornerRadius) {
            final float startVisual = mStartCornerRadius * mStartVisualScale;
            final float endVisual = mEndCornerRadius * mEndVisualScale;
            final float visualRadius = startVisual + (endVisual - startVisual) * interpolated;
            return Math.max(0.0f, visualRadius / safeScale);
        }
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

    protected void recordDirectLiveFrame(int posX, int posY, float scale, float cornerRadius) {
        mLastPosX = posX;
        mLastPosY = posY;
        mLastScale = scale;
        mLastCornerRadius = cornerRadius;
        mHasLiveFrame = true;
    }

    void onAnimationUpdateInner(@NonNull SurfaceControl.Transaction t, long currentPlayTime) {
        if (!mLeash.isValid()) {
            return;
        }
        mTransformation.getMatrix().getValues(mMatrix);
        final float liveScale = Math.max(0.05f, mMatrix[Matrix.MSCALE_X]);
        final float radius = computeCornerRadius(currentPlayTime, liveScale);
        recordLiveFrame(radius);

        // Compensate for TransitionInfo.Root offset while leash is reparented under transition root.
        if (mRootOffset.x != 0 || mRootOffset.y != 0) {
            mTransformation.getMatrix().postTranslate(-mRootOffset.x, -mRootOffset.y);
        }
        t.setMatrix(mLeash, mTransformation.getMatrix(), mMatrix);
        t.setAlpha(mLeash, clamp01(mTransformation.getAlpha()));
        t.setCornerRadius(mLeash, radius);
        if (mChange.mPopUpView != null && !mChange.mPopUpView.mWindowCrop.isEmpty()) {
            final Rect endCrop = mChange.mPopUpView.mWindowCrop;
            final Rect startBounds = mChange.mPopUpView.mStartDragBounds;
            if (!mChange.hasPopUpViewFlags(FLAG_LAUNCH_POP_UP_VIEW_FROM_RECENTS)
                    && startBounds != null && !startBounds.isEmpty()
                    && (startBounds.width() != endCrop.width()
                            || startBounds.height() != endCrop.height())) {
                final float frac = mCornerDuration > 0L
                        ? clamp01(mCornerInterpolator.getInterpolation(
                                clamp01((float) currentPlayTime / (float) mCornerDuration)))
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
            // The WM finish transaction has the final transform and crop after rotation/fullscreen.
            return;
        }
        mRootOffset.set(0, 0);
        onAnimationUpdate(t, getDurationHint());
    }

    long getDurationHint() {
        final long animDuration = mAnimation != null ? mAnimation.computeDurationHint() : 0L;
        return Math.max(animDuration, mCornerDuration);
    }

    /**
     * Cross-fading snapshot overlay reparented under {@code change.getLeash()} during
     * drag-to-fullscreen expansion. Uses uniform cover scale matching the parent leash's live
     * expanding screen rect so the snapshot starts pixel-identical to the dragged Pop-Up View
     * and dissolves cleanly in the first ~35% without stretching.
     */
    static final class SnapshotAdapter extends PopUpViewTransitionAnimationAdapter {

        private final Rect mStartScreenBounds = new Rect();
        private final Rect mEndScreenBounds = new Rect();
        private final int mSnapBufW;
        private final int mSnapBufH;
        private final float mCoverStartScale;
        private final Interpolator mExpandInterpolator;
        private final long mExpandDuration;
        private final Interpolator mFadeInterpolator;
        private final long mFadeOffset;
        private final long mFadeDuration;
        private final Matrix mLocalMatrix = new Matrix();

        SnapshotAdapter(
                @NonNull Change change,
                @NonNull SurfaceControl leash,
                @NonNull Rect startScreenBounds,
                @NonNull Rect endScreenBounds,
                int snapBufW,
                int snapBufH,
                float coverStartScale,
                @NonNull Interpolator expandInterpolator,
                long expandDuration,
                @NonNull Interpolator fadeInterpolator,
                long fadeOffset,
                long fadeDuration) {
            super(null, change, leash, true, null,
                    expandInterpolator, expandDuration, 0f, 0f, 1.0f, 1.0f, false);
            mStartScreenBounds.set(startScreenBounds);
            mEndScreenBounds.set(endScreenBounds);
            mSnapBufW = Math.max(1, snapBufW);
            mSnapBufH = Math.max(1, snapBufH);
            mCoverStartScale = Math.max(0.15f, Math.min(1.0f, coverStartScale));
            mExpandInterpolator = expandInterpolator;
            mExpandDuration = expandDuration;
            mFadeInterpolator = fadeInterpolator;
            mFadeOffset = Math.max(0L, fadeOffset);
            mFadeDuration = fadeDuration;
        }

        @Override
        void onAnimationUpdateInner(@NonNull SurfaceControl.Transaction t, long currentPlayTime) {
            if (!mLeash.isValid()) {
                return;
            }
            final float alpha;
            if (mFadeDuration <= 0L) {
                alpha = 0.0f;
            } else if (currentPlayTime <= mFadeOffset) {
                alpha = 1.0f;
            } else {
                final float fadeFrac = clamp01(
                        (float) (currentPlayTime - mFadeOffset) / (float) mFadeDuration);
                alpha = 1.0f - clamp01(mFadeInterpolator.getInterpolation(fadeFrac));
            }
            if (alpha <= 0.002f) {
                t.setAlpha(mLeash, 0.0f);
                t.hide(mLeash);
                return;
            }
            final float p = mExpandDuration > 0L
                    ? clamp01(mExpandInterpolator.getInterpolation(
                            clamp01((float) currentPlayTime / (float) mExpandDuration)))
                    : 1.0f;
            final float curW = mStartScreenBounds.width()
                    + (mEndScreenBounds.width() - mStartScreenBounds.width()) * p;
            final float curH = mStartScreenBounds.height()
                    + (mEndScreenBounds.height() - mStartScreenBounds.height()) * p;
            final float leashScale = mCoverStartScale + (1.0f - mCoverStartScale) * p;
            final float snapScreenScale = Math.max(curW / mSnapBufW, curH / mSnapBufH);
            final float relScale = Math.max(0.05f, snapScreenScale / Math.max(0.05f, leashScale));

            mLocalMatrix.reset();
            mLocalMatrix.setScale(relScale, relScale);
            t.show(mLeash);
            t.setMatrix(mLeash, mLocalMatrix, mMatrix);
            t.setAlpha(mLeash, alpha);
        }

        @Override
        void onAnimationEnd(@NonNull SurfaceControl.Transaction t) {
            if (mLeash.isValid()) {
                t.remove(mLeash);
            }
        }

        @Override
        long getDurationHint() {
            return Math.max(mExpandDuration, mFadeOffset + mFadeDuration);
        }
    }

    /**
     * Distortion-free bounds-change adapter for drag-to-fullscreen expansion.
     *
     * <p>Maintains uniform cover scaling ({@code s0 -> 1.0}) paired with a live expanding
     * local crop ({@code curW / s, curH / s}) and visual-space corner radius morph
     * ({@code startVisualRadius -> displayCornerRadius}) so app content never squishes or
     * stretches on phones or tablets.
     */
    static final class BoundsChangeAdapter extends PopUpViewTransitionAnimationAdapter {

        private final Rect mStartScreenBounds = new Rect();
        private final Rect mEndScreenBounds = new Rect();
        private final float mCoverStartScale;
        private final float mStartVisualRadius;
        private final Matrix mLocalMatrix = new Matrix();

        BoundsChangeAdapter(
                @NonNull Change change,
                @Nullable Root root,
                @NonNull Rect startScreenBounds,
                float coverStartScale,
                @NonNull Interpolator expandInterpolator,
                long duration,
                float startVisualRadius,
                float endDisplayCornerRadius,
                boolean hasSnapshot) {
            super(null, change, change.getLeash(), hasSnapshot, null,
                    expandInterpolator, duration, startVisualRadius, endDisplayCornerRadius,
                    1.0f, 1.0f, false);
            mStartScreenBounds.set(startScreenBounds);
            mEndScreenBounds.set(change.getEndAbsBounds());
            mCoverStartScale = Math.max(0.15f, Math.min(1.0f, coverStartScale));
            mStartVisualRadius = Math.max(0.0f, startVisualRadius);
            if (change.getParent() != null) {
                mContentRelOffset.set(change.getEndRelOffset());
            } else if (root != null) {
                final Point offset = root.getOffset();
                mContentRelOffset.set(
                        mEndScreenBounds.left - offset.x,
                        mEndScreenBounds.top - offset.y);
            } else {
                mContentRelOffset.set(mEndScreenBounds.left, mEndScreenBounds.top);
            }
        }

        @Override
        void onAnimationUpdateInner(@NonNull SurfaceControl.Transaction t, long currentPlayTime) {
            if (!mLeash.isValid()) {
                return;
            }
            final float p = mCornerDuration > 0L
                    ? clamp01(mCornerInterpolator.getInterpolation(
                            clamp01((float) currentPlayTime / (float) mCornerDuration)))
                    : 1.0f;

            final float curL = mStartScreenBounds.left
                    + (mEndScreenBounds.left - mStartScreenBounds.left) * p;
            final float curT = mStartScreenBounds.top
                    + (mEndScreenBounds.top - mStartScreenBounds.top) * p;
            final float curW = mStartScreenBounds.width()
                    + (mEndScreenBounds.width() - mStartScreenBounds.width()) * p;
            final float curH = mStartScreenBounds.height()
                    + (mEndScreenBounds.height() - mStartScreenBounds.height()) * p;

            final float scale = Math.max(0.05f, mCoverStartScale + (1.0f - mCoverStartScale) * p);
            final int endW = Math.max(1, mEndScreenBounds.width());
            final int endH = Math.max(1, mEndScreenBounds.height());
            final int cropW = Math.max(1, Math.min(endW, Math.round(curW / scale)));
            final int cropH = Math.max(1, Math.min(endH, Math.round(curH / scale)));

            final float visualRadius = mStartVisualRadius
                    + (mEndCornerRadius - mStartVisualRadius) * p;
            final float localRadius = Math.max(0.0f, visualRadius / scale);

            recordDirectLiveFrame(Math.round(curL), Math.round(curT), scale, localRadius);

            final float tx = mContentRelOffset.x + (curL - mEndScreenBounds.left);
            final float ty = mContentRelOffset.y + (curT - mEndScreenBounds.top);
            mLocalMatrix.reset();
            mLocalMatrix.setScale(scale, scale);
            mLocalMatrix.postTranslate(tx, ty);

            mRect.set(0, 0, cropW, cropH);
            t.setMatrix(mLeash, mLocalMatrix, mMatrix);
            t.setCrop(mLeash, mRect);
            t.setCornerRadius(mLeash, localRadius);
            t.setAlpha(mLeash, 1.0f);
        }
    }
}
