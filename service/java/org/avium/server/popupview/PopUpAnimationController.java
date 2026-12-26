/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.Nullable;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Handler;
import android.view.Choreographer;
import android.view.SurfaceControl;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;

import com.android.internal.dynamicanimation.animation.FloatValueHolder;
import com.android.internal.dynamicanimation.animation.SpringAnimation;
import com.android.internal.dynamicanimation.animation.SpringForce;
import com.android.server.wm.PopUpViewWmBridge;

/**
 * Drives surface-level spring, drag-resize, toggle-resize, side-dock tuck-in / spring un-tuck,
 * dismiss exit, and rotation reflow animations on {@code SurfaceAnimationThread}'s SF
 * {@link Choreographer} with vsync-aligned transactions and generation-guarded cancellation.
 */
final class PopUpAnimationController {

    private static final String TAG = "PopUpAnimationController";

    private static final long ANIMATION_SCALE_DURATION = 300L;
    private static final long ANIMATION_TOGGLE_RESIZE_DURATION = 300L;
    private static final long ANIMATION_ROTATION_REFLOW_DURATION = 300L;
    static final long ANIMATION_CROSS_OVER_EXIT_DURATION = 180L;
    static final long ANIMATION_TOUCH_OUTSIDE_EXIT_DURATION = 220L;
    static final long ANIMATION_DOCK_TUCK_IN_DURATION = 270L;
    static final long ANIMATION_DOCK_RESTORE_DURATION = 340L;

    private static final float DAMPING_RATIO = 0.78f;
    private static final float SPRING_STIFFNESS = 260.0f;

    private static final PathInterpolator EMPHASIZED_DECELERATE =
            new PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f);
    private static final PathInterpolator STANDARD_DECELERATE =
            new PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f);
    private static final PathInterpolator EXIT_ALPHA_ACCELERATE =
            new PathInterpolator(0.3f, 0.0f, 0.8f, 0.15f);

    private final PopUpViewWmBridge mBridge;
    private final Handler mSurfaceAnimationHandler;

    private final Choreographer.FrameCallback mFrameSpringCallback;
    private final Choreographer.FrameCallback mFrameCancelCallback;
    private final Choreographer.FrameCallback mFrameCrossOverCallback;
    private final Choreographer.FrameCallback mFrameToggleResizeCallback;
    private final Choreographer.FrameCallback mFrameRotationReflowCallback;

    private final Object mLock = new Object();

    private boolean mApplyScheduled;
    private int mBoundHeight;
    private int mBoundWidth;
    private final Rect mBounds = new Rect();

    private volatile int mCurrentAnimX;
    private volatile int mCurrentAnimY;
    private volatile float mCurrentAnimScale;
    private volatile boolean mHasAnimPosition;

    private OnAnimationEndCallback mCallback;
    private Choreographer mChoreographer;
    private SurfaceControl.Transaction mFrameTransaction;
    private Object mTask;

    private ValueAnimator mCrossOverAnimator;
    private ValueAnimator mToggleResizeAnimator;
    private ValueAnimator mWindowExitAnimator;
    private ValueAnimator mDockAnimator;
    private ValueAnimator mResizeAnimator;
    private ValueAnimator mRotationReflowAnimator;

    private Point mStartPos;
    private float mStartScale;
    private Point mEndPos;
    private float mEndScale;
    private float mStartCornerRadius;
    private float mEndCornerRadius;
    private boolean mReflowIsPinned;
    private float mWindowScale;
    private float mVelX;
    private float mVelY;

    private boolean mIsAnimating;
    private boolean mIsCancelling;
    private boolean mIsFromLeaveButton;
    private float mExitDropPx;
    private float mLastAnimatingScale = -1.0f;
    private int mRunningSpringAnimations;
    private int mAnimGeneration = 0;

    private SpringAnimation mSpringAnimationX;
    private SpringAnimation mSpringAnimationY;

    private FloatValueHolder mValueHolderX;
    private FloatValueHolder mValueHolderY;

    interface OnAnimationEndCallback {
        void onAnimationEnded();
    }

    PopUpAnimationController(PopUpViewWmBridge bridge) {
        mBridge = bridge;
        mSurfaceAnimationHandler = bridge.getSurfaceAnimationHandler();

        mFrameSpringCallback = frameTimeNanos -> startSpringAnimations();
        mFrameToggleResizeCallback = frameTimeNanos -> startToggleResizeAnimation();
        mFrameCrossOverCallback = frameTimeNanos -> startCrossOverAnimation();
        mFrameRotationReflowCallback = frameTimeNanos -> startRotationReflowAnimation();
        mFrameCancelCallback = frameTimeNanos -> cancelAllRunningAnimatorsOnSfThread();

        mSurfaceAnimationHandler.runWithScissors(() -> {
            mChoreographer = Choreographer.getSfInstance();
        }, 0L);
    }

    private void cancelAllRunningAnimatorsOnSfThread() {
        final boolean shouldCancel;
        synchronized (mLock) {
            shouldCancel = mIsCancelling || isAnimatingLocked();
        }
        if (shouldCancel) {
            PopUpViewLogger.d(TAG, "cancelAnimation()");
            cancelRunningInstances();
            synchronized (mLock) {
                mIsCancelling = false;
                mIsAnimating = false;
            }
        }
    }

    private void cancelRunningInstances() {
        if (mSpringAnimationX != null) {
            mSpringAnimationX.cancel();
            mSpringAnimationX = null;
        }
        if (mSpringAnimationY != null) {
            mSpringAnimationY.cancel();
            mSpringAnimationY = null;
        }
        if (mWindowExitAnimator != null) {
            mWindowExitAnimator.cancel();
            mWindowExitAnimator = null;
        }
        if (mToggleResizeAnimator != null) {
            mToggleResizeAnimator.cancel();
            mToggleResizeAnimator = null;
        }
        if (mCrossOverAnimator != null) {
            mCrossOverAnimator.cancel();
            mCrossOverAnimator = null;
        }
        if (mDockAnimator != null) {
            mDockAnimator.cancel();
            mDockAnimator = null;
        }
        if (mResizeAnimator != null) {
            mResizeAnimator.cancel();
            mResizeAnimator = null;
        }
        if (mRotationReflowAnimator != null) {
            mRotationReflowAnimator.cancel();
            mRotationReflowAnimator = null;
        }
    }

    void setTask(Object task) {
        synchronized (mLock) {
            if (mFrameTransaction != null) {
                mFrameTransaction.close();
                mFrameTransaction = null;
            }
            mTask = task;
            if (mTask != null) {
                mFrameTransaction = mBridge.createTransaction();
            }
        }
    }

    private float getTaskCornerRadius() {
        final TaskPopUpState state = TaskPopUpState.get(mBridge, mTask);
        final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
        return info != null ? info.getCornerRadius() : 0f;
    }

    private Point getTaskWindowCenterPosition() {
        final TaskPopUpState state = TaskPopUpState.get(mBridge, mTask);
        final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
        return info != null ? info.getWindowCenterPosition() : new Point();
    }

    private void setTaskPosition(int x, int y, float scale, int boundWidth, int boundHeight) {
        if (mTask != null && mFrameTransaction != null) {
            final SurfaceControl leash = mBridge.getSurfaceControl(mTask);
            if (leash != null && leash.isValid()) {
                final float cornerRadius = getTaskCornerRadius();
                mFrameTransaction.setPosition(leash, x, y)
                        .setWindowCrop(leash, boundWidth, boundHeight)
                        .setScale(leash, scale, scale)
                        .setCornerRadius(leash, cornerRadius)
                        .show(leash);
            }
            mCurrentAnimX = x;
            mCurrentAnimY = y;
            mCurrentAnimScale = scale;
            mHasAnimPosition = true;
        }
    }

    private void scheduleApplyTransaction() {
        synchronized (mLock) {
            if (!mApplyScheduled && mFrameTransaction != null && mChoreographer != null) {
                mChoreographer.postCallback(Choreographer.CALLBACK_TRAVERSAL,
                        () -> {
                            synchronized (mLock) {
                                if (mFrameTransaction != null) {
                                    if (mChoreographer != null) {
                                        mFrameTransaction.setFrameTimelineVsync(
                                                mChoreographer.getVsyncId());
                                    }
                                    mFrameTransaction.apply();
                                }
                                mApplyScheduled = false;
                            }
                        }, null);
                mApplyScheduled = true;
            }
        }
    }

    private static float clamp01(float v) {
        return Math.max(0.0f, Math.min(1.0f, v));
    }

    /**
     * Normalized underdamped harmonic oscillator ({@code g(0) = 0, g(1) = 1}).
     */
    private static float evaluateSpring(float t, double zeta, double omega) {
        if (t <= 0.0f) {
            return 0.0f;
        }
        if (t >= 1.0f) {
            return 1.0f;
        }
        final double sqrtTerm = Math.sqrt(1.0 - zeta * zeta);
        final double omegaD = omega * sqrtTerm;
        final double ratio = zeta / sqrtTerm;
        final double raw = 1.0 - Math.exp(-zeta * omega * t)
                * (Math.cos(omegaD * t) + ratio * Math.sin(omegaD * t));
        final double end = 1.0 - Math.exp(-zeta * omega)
                * (Math.cos(omegaD) + ratio * Math.sin(omegaD));
        return (float) (raw / (end > 1e-4 ? end : 1.0));
    }

    private Point getCrossOverPosition(float scale) {
        final Point pos = new Point();
        if (mTask != null) {
            final Point center = getTaskWindowCenterPosition();
            final float s = scale / 2.0f;
            pos.set(center.x - (int) (mBounds.width() * s),
                    center.y - (int) (mBounds.height() * s));
        }
        return pos;
    }

    private void startCrossOverAnimation() {
        cancelRunningInstances();
        final float startScale = mStartScale;
        final float endScale = mEndScale;
        final int gen;
        synchronized (mLock) {
            mIsCancelling = false;
            gen = mAnimGeneration;
        }
        final ValueAnimator anim = ValueAnimator.ofFloat(0.0f, 1.0f);
        mCrossOverAnimator = anim;
        anim.addUpdateListener(animation -> {
            synchronized (mLock) {
                if (mIsCancelling || gen != mAnimGeneration) {
                    return;
                }
                final float progress = (float) animation.getAnimatedValue();
                final float currentScale = startScale + ((endScale - startScale) * progress);
                if (mTask != null && mFrameTransaction != null) {
                    final SurfaceControl leash = mBridge.getSurfaceControl(mTask);
                    if (leash != null && leash.isValid()) {
                        final Point pos = getCrossOverPosition(currentScale);
                        final float cornerRadius = getTaskCornerRadius();
                        mFrameTransaction.setPosition(leash, pos.x, pos.y);
                        mFrameTransaction.setScale(leash, currentScale, currentScale);
                        mFrameTransaction.setCornerRadius(leash, cornerRadius);
                    }
                    mLastAnimatingScale = currentScale;
                }
                scheduleApplyTransaction();
            }
        });
        anim.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationStart(Animator animation) {
                PopUpViewLogger.d(TAG, "startCrossOverAnimation: onAnimationStart");
                synchronized (mLock) {
                    if (gen == mAnimGeneration) {
                        mIsAnimating = true;
                    }
                }
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                PopUpViewLogger.d(TAG, "startCrossOverAnimation: onAnimationEnd");
                synchronized (mLock) {
                    if (!mIsCancelling && gen == mAnimGeneration
                            && mTask != null && mFrameTransaction != null) {
                        final SurfaceControl leash = mBridge.getSurfaceControl(mTask);
                        if (leash != null && leash.isValid()) {
                            final Point pos = getCrossOverPosition(endScale);
                            final float cornerRadius = getTaskCornerRadius();
                            mFrameTransaction.setPosition(leash, pos.x, pos.y);
                            mFrameTransaction.setScale(leash, endScale, endScale);
                            mFrameTransaction.setCornerRadius(leash, cornerRadius);
                        }
                        mLastAnimatingScale = -1.0f;
                    }
                    if (mCrossOverAnimator == anim) {
                        mCrossOverAnimator = null;
                        mIsAnimating = false;
                    }
                    scheduleApplyTransaction();
                }
            }
        });
        anim.setDuration(ANIMATION_CROSS_OVER_EXIT_DURATION);
        anim.setInterpolator(STANDARD_DECELERATE);
        anim.start();
    }

    /**
     * Plays a smooth, responsive exit animation:
     * <ul>
     *   <li>Click-outside dismiss ({@code isFromLeaveButton == false}): gentle scale-down
     *       ({@code 1.0 -> 0.88}) around window center with subtle {@code 10dp} downward settle,
     *       accelerated alpha fade-out ({@code 1.0 -> 0.0}), and preserved corner radius + crop on
     *       every frame (~220ms).</li>
     *   <li>Top dismiss zone release ({@code isFromLeaveButton == true}): quick shrink to 0 +
     *       fade-out (~180ms).</li>
     * </ul>
     */
    void playExitAnimation(boolean isFromLeaveButton, float startScale,
            OnAnimationEndCallback callback) {
        final int gen;
        final Object task;
        synchronized (mLock) {
            mAnimGeneration++;
            mIsCancelling = true;
            mIsAnimating = true;
            gen = mAnimGeneration;
            task = mTask;
            mIsFromLeaveButton = isFromLeaveButton;
            if (mTask != null) {
                mBridge.getBounds(mTask, mBounds);
            }
            mStartScale = startScale;
            final TaskPopUpState state = TaskPopUpState.get(mBridge, mTask);
            final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
            final int dpi = info != null ? info.getDisplayDensityDpi()
                    : WindowResizingAlgorithm.DEFAULT_DENSITY_DPI;
            mExitDropPx = isFromLeaveButton ? 0f : 10f * WindowResizingAlgorithm.getDensity(dpi);
            mCallback = callback;
        }
        final Runnable startTask = () -> startExitAnimation(gen, task, callback);
        if (mChoreographer != null) {
            mChoreographer.postFrameCallback(frameTimeNanos -> startTask.run());
        } else {
            startTask.run();
        }
    }

    private void clearTaskExitingFlag(@Nullable Object task) {
        if (task == null || mBridge == null) {
            return;
        }
        final TaskPopUpState state = TaskPopUpState.get(mBridge, task);
        final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
        if (info != null) {
            info.setExiting(false);
        }
    }

    private Point getPosition(float scale, float dropOffsetY) {
        final Point pos = new Point();
        if (mTask != null) {
            final Point center = getTaskWindowCenterPosition();
            final float s = scale / 2.0f;
            pos.set(center.x - Math.round(mBounds.width() * s),
                    center.y - Math.round(mBounds.height() * s) + Math.round(dropOffsetY));
        }
        return pos;
    }

    private void startExitAnimation(int gen, @Nullable Object task,
            @Nullable OnAnimationEndCallback callback) {
        cancelRunningInstances();
        final boolean fromLeave;
        final float startAlpha;
        final float startScale;
        final float endScale;
        final float dropPx;
        final float cornerRadius;
        final int boundW;
        final int boundH;
        synchronized (mLock) {
            if (gen != mAnimGeneration) {
                clearTaskExitingFlag(task);
                return;
            }
            mIsCancelling = false;
            mIsAnimating = true;
            fromLeave = mIsFromLeaveButton;
            startAlpha = fromLeave ? 0.65f : 1.0f;
            startScale = Math.max(0.05f, mStartScale);
            endScale = fromLeave ? 0.0f : startScale * 0.88f;
            dropPx = mExitDropPx;
            cornerRadius = getTaskCornerRadius();
            boundW = mBounds.width();
            boundH = mBounds.height();
        }
        final long duration = fromLeave
                ? ANIMATION_CROSS_OVER_EXIT_DURATION
                : ANIMATION_TOUCH_OUTSIDE_EXIT_DURATION;

        final ValueAnimator anim = ValueAnimator.ofFloat(0.0f, 1.0f);
        mWindowExitAnimator = anim;
        anim.addUpdateListener(animation -> {
            synchronized (mLock) {
                if (mIsCancelling || gen != mAnimGeneration) {
                    return;
                }
                final float raw = (float) animation.getAnimatedValue();
                final float motionProgress = STANDARD_DECELERATE.getInterpolation(raw);
                final float alphaRaw = clamp01(raw / 0.90f);
                final float alphaProgress = EXIT_ALPHA_ACCELERATE.getInterpolation(alphaRaw);

                final float currentAlpha = clamp01(startAlpha * (1.0f - alphaProgress));
                final float currentScale = Math.max(0.001f,
                        startScale + (endScale - startScale) * motionProgress);
                final float currentDrop = dropPx * motionProgress;

                if (task != null && mFrameTransaction != null) {
                    final SurfaceControl leash = mBridge.getSurfaceControl(task);
                    if (leash != null && leash.isValid()) {
                        final Point pos = getPosition(currentScale, currentDrop);
                        mFrameTransaction.setPosition(leash, pos.x, pos.y)
                                .setScale(leash, currentScale, currentScale)
                                .setAlpha(leash, currentAlpha)
                                .setCornerRadius(leash, cornerRadius);
                        if (boundW > 0 && boundH > 0) {
                            mFrameTransaction.setWindowCrop(leash, boundW, boundH);
                        }
                    }
                }
                scheduleApplyTransaction();
            }
        });
        anim.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationStart(Animator animation) {
                PopUpViewLogger.d(TAG, "startExitAnimation: onAnimationStart");
                synchronized (mLock) {
                    if (gen == mAnimGeneration) {
                        mIsAnimating = true;
                    }
                }
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                PopUpViewLogger.d(TAG, "startExitAnimation: onAnimationEnd");
                synchronized (mLock) {
                    if (!mIsCancelling && gen == mAnimGeneration) {
                        if (task != null && mFrameTransaction != null) {
                            final SurfaceControl leash = mBridge.getSurfaceControl(task);
                            if (leash != null && leash.isValid()) {
                                final Point pos = getPosition(Math.max(0.001f, endScale), dropPx);
                                mFrameTransaction.setPosition(leash, pos.x, pos.y)
                                        .setAlpha(leash, 0.0f)
                                        .setScale(leash, Math.max(0.001f, endScale),
                                                Math.max(0.001f, endScale))
                                        .setCornerRadius(leash, cornerRadius);
                            }
                        }
                        if (callback != null) {
                            mBridge.getAnimationHandler().post(callback::onAnimationEnded);
                        }
                    } else {
                        // Exit animation was cancelled or superseded before completion:
                        // always release mIsExiting so onPrepareSurfaces is never stuck blocked.
                        clearTaskExitingFlag(task);
                    }
                    if (mWindowExitAnimator == anim) {
                        mWindowExitAnimator = null;
                        mIsAnimating = false;
                    }
                    scheduleApplyTransaction();
                }
            }
        });
        anim.setDuration(duration);
        // Use linear on ValueAnimator so motion & alpha curves evaluate independently per frame.
        anim.setInterpolator(null);
        anim.start();
    }

    /**
     * Smoothly animates Pinned Pop-Up View between small and large scales with visual-space corner
     * radius compensation and lively spring overshoot.
     */
    void playToggleResizeWindowAnimation(Point startPos, Point endPos,
            float startWinScale, float endWinScale, OnAnimationEndCallback callback) {
        synchronized (mLock) {
            mAnimGeneration++;
            mIsCancelling = true;
            mIsAnimating = true;
            if (mTask != null) {
                mBridge.getBounds(mTask, mBounds);
            }
            mStartPos = new Point(startPos);
            mEndPos = new Point(endPos);
            mStartScale = startWinScale;
            mEndScale = endWinScale;
            mCallback = callback;
        }
        PopUpViewLogger.d(TAG, "playToggleResizeWindowAnimation: startPos=" + startPos
                + " endPos=" + endPos + " scale=" + startWinScale + "->" + endWinScale);
        mChoreographer.postFrameCallback(mFrameToggleResizeCallback);
    }

    private void startToggleResizeAnimation() {
        cancelRunningInstances();
        final Point startPos;
        final Point endPos;
        final float startScale;
        final float endScale;
        final int boundW;
        final int boundH;
        final int gen;
        synchronized (mLock) {
            mIsCancelling = false;
            gen = mAnimGeneration;
            startPos = mStartPos;
            endPos = mEndPos;
            startScale = mStartScale;
            endScale = mEndScale;
            boundW = mBounds.width();
            boundH = mBounds.height();
        }
        final ValueAnimator anim = ValueAnimator.ofFloat(0.0f, 1.0f);
        mToggleResizeAnimator = anim;
        anim.addUpdateListener(animation -> {
            final int x;
            final int y;
            final float currentScale;
            synchronized (mLock) {
                if (mIsCancelling || gen != mAnimGeneration
                        || mTask == null || mFrameTransaction == null) {
                    return;
                }
                final float progress = (float) animation.getAnimatedValue();
                x = Math.round(startPos.x + (endPos.x - startPos.x) * progress);
                y = Math.round(startPos.y + (endPos.y - startPos.y) * progress);
                currentScale = Math.max(0.05f, startScale + ((endScale - startScale) * progress));
                setTaskPosition(x, y, currentScale, boundW, boundH);
                scheduleApplyTransaction();
            }
            PinnedWindowOverlayController.getInstance().updateOverlayPosition(
                    x, y, boundW, boundH, currentScale);
        });
        anim.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationStart(Animator animation) {
                PopUpViewLogger.d(TAG, "startToggleResizeAnimation: onAnimationStart");
                synchronized (mLock) {
                    if (gen == mAnimGeneration) {
                        mIsAnimating = true;
                    }
                }
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                PopUpViewLogger.d(TAG, "startToggleResizeAnimation: onAnimationEnd");
                final boolean shouldUpdateOverlay;
                synchronized (mLock) {
                    shouldUpdateOverlay = !mIsCancelling && gen == mAnimGeneration;
                    if (shouldUpdateOverlay) {
                        if (mTask != null && mFrameTransaction != null) {
                            setTaskPosition(endPos.x, endPos.y, endScale, boundW, boundH);
                        }
                        final OnAnimationEndCallback cb = mCallback;
                        if (cb != null) {
                            mBridge.getAnimationHandler().post(cb::onAnimationEnded);
                        }
                    }
                    if (mToggleResizeAnimator == anim) {
                        mToggleResizeAnimator = null;
                        mIsAnimating = false;
                    }
                    scheduleApplyTransaction();
                }
                if (shouldUpdateOverlay) {
                    PinnedWindowOverlayController.getInstance().updateOverlayPosition(
                            endPos.x, endPos.y, boundW, boundH, endScale);
                }
            }
        });
        anim.setDuration(ANIMATION_TOGGLE_RESIZE_DURATION);
        anim.setInterpolator(new OvershootInterpolator(0.95f));
        anim.start();
    }

    /**
     * Smoothly interpolates position, scale, and corner radius when the display rotates instead
     * of teleporting the Pop-Up View to the new orientation's coordinates.
     */
    void playRotationReflowAnimation(
            Point startPos, Point endPos,
            float startScale, float endScale,
            float startCornerRadius, float endCornerRadius,
            int boundWidth, int boundHeight,
            boolean isPinned, OnAnimationEndCallback callback) {
        synchronized (mLock) {
            mAnimGeneration++;
            mIsCancelling = true;
            mIsAnimating = true;
            mStartPos = new Point(startPos);
            mEndPos = new Point(endPos);
            mStartScale = startScale;
            mEndScale = endScale;
            mStartCornerRadius = startCornerRadius;
            mEndCornerRadius = endCornerRadius;
            mBoundWidth = boundWidth;
            mBoundHeight = boundHeight;
            mReflowIsPinned = isPinned;
            mCallback = callback;
        }
        PopUpViewLogger.d(TAG, "playRotationReflowAnimation: " + startPos + "->" + endPos
                + " scale=" + startScale + "->" + endScale);
        mChoreographer.postFrameCallback(mFrameRotationReflowCallback);
    }

    private void startRotationReflowAnimation() {
        cancelRunningInstances();
        final Point startPos;
        final Point endPos;
        final float startScale;
        final float endScale;
        final float startRadius;
        final float endRadius;
        final int boundW;
        final int boundH;
        final boolean isPinned;
        final int gen;
        synchronized (mLock) {
            mIsCancelling = false;
            gen = mAnimGeneration;
            startPos = mStartPos;
            endPos = mEndPos;
            startScale = mStartScale;
            endScale = mEndScale;
            startRadius = mStartCornerRadius;
            endRadius = mEndCornerRadius;
            boundW = mBoundWidth;
            boundH = mBoundHeight;
            isPinned = mReflowIsPinned;
        }

        final ValueAnimator anim = ValueAnimator.ofFloat(0.0f, 1.0f);
        mRotationReflowAnimator = anim;
        anim.addUpdateListener(animation -> {
            final int x;
            final int y;
            final float scale;
            synchronized (mLock) {
                if (mIsCancelling || gen != mAnimGeneration
                        || mTask == null || mFrameTransaction == null) {
                    return;
                }
                final float t = (float) animation.getAnimatedValue();
                x = Math.round(startPos.x + (endPos.x - startPos.x) * t);
                y = Math.round(startPos.y + (endPos.y - startPos.y) * t);
                scale = Math.max(0.05f, startScale + (endScale - startScale) * t);
                final float radius = startRadius + (endRadius - startRadius) * t;
                final SurfaceControl leash = mBridge.getSurfaceControl(mTask);
                if (leash != null && leash.isValid()) {
                    mFrameTransaction.setPosition(leash, x, y)
                            .setWindowCrop(leash, boundW, boundH)
                            .setScale(leash, scale, scale)
                            .setCornerRadius(leash, radius)
                            .show(leash);
                }
                mCurrentAnimX = x;
                mCurrentAnimY = y;
                mCurrentAnimScale = scale;
                mHasAnimPosition = true;
                scheduleApplyTransaction();
            }
            if (isPinned) {
                PinnedWindowOverlayController.getInstance().updateOverlayPosition(
                        x, y, boundW, boundH, scale);
            }
        });
        anim.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationStart(Animator animation) {
                synchronized (mLock) {
                    if (gen == mAnimGeneration) {
                        mIsAnimating = true;
                    }
                }
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                final boolean shouldUpdateOverlay;
                synchronized (mLock) {
                    final boolean active = !mIsCancelling && gen == mAnimGeneration;
                    shouldUpdateOverlay = active && isPinned;
                    if (active && mTask != null && mFrameTransaction != null) {
                        final SurfaceControl leash = mBridge.getSurfaceControl(mTask);
                        if (leash != null && leash.isValid()) {
                            mFrameTransaction.setPosition(leash, endPos.x, endPos.y)
                                    .setWindowCrop(leash, boundW, boundH)
                                    .setScale(leash, endScale, endScale)
                                    .setCornerRadius(leash, endRadius)
                                    .show(leash);
                        }
                        mCurrentAnimX = endPos.x;
                        mCurrentAnimY = endPos.y;
                        mCurrentAnimScale = endScale;
                        mHasAnimPosition = true;
                        final OnAnimationEndCallback cb = mCallback;
                        if (cb != null) {
                            mBridge.getAnimationHandler().post(cb::onAnimationEnded);
                        }
                    }
                    if (mRotationReflowAnimator == anim) {
                        mRotationReflowAnimator = null;
                        mIsAnimating = false;
                    }
                    scheduleApplyTransaction();
                }
                if (shouldUpdateOverlay) {
                    PinnedWindowOverlayController.getInstance().updateOverlayPosition(
                            endPos.x, endPos.y, boundW, boundH, endScale);
                }
            }
        });
        anim.setDuration(ANIMATION_ROTATION_REFLOW_DURATION);
        anim.setInterpolator(EMPHASIZED_DECELERATE);
        anim.start();
    }

    void playResizeAnimation(Point startPos, Point endPos,
            int boundWidth, int boundHeight,
            float startWinScale, float endWinScale,
            Rect displayBound, boolean isLandscape, TaskWindowSurfaceInfo info) {
        final int gen;
        synchronized (mLock) {
            mAnimGeneration++;
            mIsCancelling = true;
            mIsAnimating = true;
            gen = mAnimGeneration;
        }
        final Runnable startTask = () -> {
            cancelRunningInstances();
            synchronized (mLock) {
                if (gen != mAnimGeneration) {
                    return;
                }
                mIsCancelling = false;
            }
            final ValueAnimator windowScaleAnimator = ValueAnimator.ofFloat(0.0f, 1.0f);
            mResizeAnimator = windowScaleAnimator;
            windowScaleAnimator.addUpdateListener(animation -> {
                synchronized (mLock) {
                    if (mIsCancelling || gen != mAnimGeneration) {
                        return;
                    }
                }
                final float progress = (float) animation.getAnimatedValue();
                final float currentScale = startWinScale + (endWinScale - startWinScale) * progress;
                final int x = Math.round(startPos.x + (endPos.x - startPos.x) * progress);
                final int y = Math.round(startPos.y + (endPos.y - startPos.y) * progress);
                final float factor = info.getWindowSurfaceScaleFactor();
                if (factor > 0f) {
                    info.setWindowSurfaceScaleDrag(currentScale / factor, displayBound, isLandscape);
                }
                synchronized (mLock) {
                    setTaskPosition(x, y, currentScale, boundWidth, boundHeight);
                    scheduleApplyTransaction();
                }
            });
            windowScaleAnimator.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationStart(Animator animation) {
                    PopUpViewLogger.d(TAG, "playResizeAnimation: onAnimationStart");
                    synchronized (mLock) {
                        if (gen == mAnimGeneration) {
                            mIsAnimating = true;
                        }
                    }
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    PopUpViewLogger.d(TAG, "playResizeAnimation: onAnimationEnd");
                    final boolean shouldFinish;
                    synchronized (mLock) {
                        shouldFinish = gen == mAnimGeneration && !mIsCancelling;
                        if (mResizeAnimator == windowScaleAnimator) {
                            mResizeAnimator = null;
                            mIsAnimating = false;
                        }
                    }
                    if (shouldFinish) {
                        final float factor = info.getWindowSurfaceScaleFactor();
                        if (factor > 0f) {
                            info.setWindowSurfaceScaleDrag(
                                    endWinScale / factor, displayBound, isLandscape);
                        }
                        synchronized (mLock) {
                            setTaskPosition(endPos.x, endPos.y, endWinScale, boundWidth, boundHeight);
                            scheduleApplyTransaction();
                        }
                    }
                }
            });
            windowScaleAnimator.setDuration(ANIMATION_SCALE_DURATION);
            windowScaleAnimator.setInterpolator(EMPHASIZED_DECELERATE);
            windowScaleAnimator.start();
        };
        if (mChoreographer != null) {
            mChoreographer.postFrameCallback(frameTimeNanos -> startTask.run());
        } else {
            startTask.run();
        }
    }

    void playSpringAnimation(Point startPos, Point endPos,
            int boundWidth, int boundHeight, float winScale, float velX, float velY) {
        playSpringAnimation(startPos, endPos, boundWidth, boundHeight, winScale, velX, velY, null);
    }

    void playSpringAnimation(Point startPos, Point endPos,
            int boundWidth, int boundHeight, float winScale, float velX, float velY,
            OnAnimationEndCallback callback) {
        PopUpViewLogger.d(TAG, "playSpringAnimation");
        synchronized (mLock) {
            mAnimGeneration++;
            mIsCancelling = true;
            mIsAnimating = true;
            mCallback = callback;
            updateValueHolder(startPos.x, startPos.y);
            mStartPos = new Point(startPos);
            mEndPos = new Point(endPos);
            mBoundWidth = boundWidth;
            mBoundHeight = boundHeight;
            mWindowScale = winScale;
            mVelX = velX;
            mVelY = velY;
        }
        mChoreographer.postFrameCallback(mFrameSpringCallback);
    }

    private void startSpringAnimations() {
        cancelRunningInstances();
        final int gen;
        synchronized (mLock) {
            mIsCancelling = false;
            mIsAnimating = true;
            gen = mAnimGeneration;
            mRunningSpringAnimations = 2;
        }
        mSpringAnimationX = startSpringAnimation(mValueHolderX, mEndPos.x, mVelX, gen);
        mSpringAnimationY = startSpringAnimation(mValueHolderY, mEndPos.y, mVelY, gen);
    }

    private void updateValueHolder(float valueX, float valueY) {
        if (mValueHolderX == null || mValueHolderY == null) {
            mValueHolderX = new FloatValueHolder(valueX);
            mValueHolderY = new FloatValueHolder(valueY);
            return;
        }
        mValueHolderX.setValue(valueX);
        mValueHolderY.setValue(valueY);
    }

    /**
     * Accurate spring position tracking and synchronized overlay updates on every frame and at
     * animation completion.
     */
    private SpringAnimation startSpringAnimation(FloatValueHolder valueHolder, float endValue,
            float velocity, int gen) {
        final SpringForce springForce = new SpringForce();
        springForce.setStiffness(SPRING_STIFFNESS);
        springForce.setDampingRatio(DAMPING_RATIO);
        springForce.setFinalPosition(endValue);

        final SpringAnimation springAnimation = new SpringAnimation(valueHolder, endValue);
        springAnimation.setStartVelocity(velocity).setSpring(springForce)
                .addUpdateListener((anim, val, vel) -> {
                    final int x;
                    final int y;
                    final int boundWidth;
                    final int boundHeight;
                    final float windowScale;
                    synchronized (mLock) {
                        if (mIsCancelling || gen != mAnimGeneration) {
                            return;
                        }
                        x = Math.round(mValueHolderX.getValue());
                        y = Math.round(mValueHolderY.getValue());
                        boundWidth = mBoundWidth;
                        boundHeight = mBoundHeight;
                        windowScale = mWindowScale;
                        setTaskPosition(x, y, windowScale, boundWidth, boundHeight);
                        scheduleApplyTransaction();
                    }
                    if (mTask != null && mTask == DimmerWindow.getInstance().getTask()) {
                        final Rect liveRect = new Rect(x, y,
                                x + Math.round(boundWidth * windowScale),
                                y + Math.round(boundHeight * windowScale));
                        final Object dc = mBridge.getDisplayContent(mTask);
                        final Rect displayBound = new Rect();
                        if (dc != null) {
                            mBridge.getDisplayBounds(dc, displayBound);
                        }
                        DimmerWindow.getInstance().onDragResizeChanged(
                                windowScale, liveRect,
                                WindowResizingAlgorithm.isDisplayLandscape(displayBound));
                    } else {
                        PinnedWindowOverlayController.getInstance().updateOverlayPosition(
                                x, y, boundWidth, boundHeight, windowScale);
                    }
                })
                .addEndListener((anim, canceled, val, vel) -> {
                    final boolean finished;
                    synchronized (mLock) {
                        if (gen != mAnimGeneration) {
                            return;
                        }
                        if (mRunningSpringAnimations > 0) {
                            mRunningSpringAnimations--;
                        }
                        finished = mRunningSpringAnimations == 0;
                        if (!finished) {
                            return;
                        }
                        final int x = mEndPos.x;
                        final int y = mEndPos.y;
                        PopUpViewLogger.d(TAG, "SpringAnimation: onAnimationEnd");
                        final boolean shouldUpdateOverlay = !mIsCancelling && !canceled;
                        if (shouldUpdateOverlay) {
                            setTaskPosition(x, y, mWindowScale, mBoundWidth, mBoundHeight);
                        }
                        if (!canceled && mFrameTransaction != null) {
                            if (mChoreographer != null) {
                                mFrameTransaction.setFrameTimelineVsync(
                                        mChoreographer.getVsyncId());
                            }
                            mFrameTransaction.apply();
                        }
                        final OnAnimationEndCallback cb = mCallback;
                        mSpringAnimationX = null;
                        mSpringAnimationY = null;
                        mIsAnimating = false;
                        if (shouldUpdateOverlay && cb != null) {
                            mBridge.getAnimationHandler().post(cb::onAnimationEnded);
                        }
                        if (!shouldUpdateOverlay) {
                            return;
                        }
                    }
                    PinnedWindowOverlayController.getInstance().updateOverlayPosition(
                            mEndPos.x, mEndPos.y, mBoundWidth, mBoundHeight, mWindowScale);
                });
        springAnimation.start();
        return springAnimation;
    }

    /**
     * Smoothly tucks a Pinned Pop-Up View into the left or right screen bezel while shrinking
     * uniformly, preserving visual corner radius, and fading seamlessly into the side-dock pill.
     */
    void playDockTuckInAnimation(
            int startX, int startY, int endX, int endY,
            float startScale, float endScale,
            int cropW, int cropH,
            float startLocalCornerRadius, float startAlpha,
            Object task, @Nullable OnAnimationEndCallback callback) {
        final int gen;
        synchronized (mLock) {
            mAnimGeneration++;
            mIsCancelling = true;
            mIsAnimating = true;
            gen = mAnimGeneration;
        }
        final float startVisualRadius = Math.max(0f, startLocalCornerRadius * startScale);
        final float safeStartScale = Math.max(0.05f, startScale);
        final float safeEndScale = Math.max(0.05f, endScale);

        final Runnable startTask = () -> {
            cancelRunningInstances();
            synchronized (mLock) {
                if (gen != mAnimGeneration) {
                    return;
                }
                mIsCancelling = false;
                mIsAnimating = true;
            }
            final ValueAnimator anim = ValueAnimator.ofFloat(0.0f, 1.0f);
            mDockAnimator = anim;
            anim.addUpdateListener(animation -> {
                synchronized (mLock) {
                    if (mIsCancelling || gen != mAnimGeneration) {
                        return;
                    }
                    final float raw = (float) animation.getAnimatedValue();
                    final float p = STANDARD_DECELERATE.getInterpolation(raw);
                    final int x = Math.round(startX + (endX - startX) * p);
                    final int y = Math.round(startY + (endY - startY) * p);
                    final float scale = Math.max(0.05f,
                            safeStartScale + (safeEndScale - safeStartScale) * p);
                    // Fade alpha cleanly after the initial glide starts so the handoff to the
                    // emerging edge pill feels continuous without an abrupt pop-swap.
                    final float alphaRaw = clamp01((raw - 0.12f) / 0.80f);
                    final float alpha = clamp01(
                            startAlpha * (1.0f - EXIT_ALPHA_ACCELERATE.getInterpolation(alphaRaw)));
                    final float localRadius = Math.max(0f, startVisualRadius / scale);

                    if (task != null && mFrameTransaction != null) {
                        final SurfaceControl leash = mBridge.getSurfaceControl(task);
                        if (leash != null && leash.isValid()) {
                            mFrameTransaction.setPosition(leash, x, y)
                                    .setWindowCrop(leash, cropW, cropH)
                                    .setScale(leash, scale, scale)
                                    .setAlpha(leash, alpha)
                                    .setCornerRadius(leash, localRadius)
                                    .show(leash);
                        }
                    }
                    mCurrentAnimX = x;
                    mCurrentAnimY = y;
                    mCurrentAnimScale = scale;
                    mHasAnimPosition = true;
                    scheduleApplyTransaction();
                }
            });
            anim.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationStart(Animator animation) {
                    synchronized (mLock) {
                        if (gen == mAnimGeneration) {
                            mIsAnimating = true;
                        }
                    }
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    synchronized (mLock) {
                        final boolean completed = !mIsCancelling && gen == mAnimGeneration;
                        if (completed && task != null && mFrameTransaction != null) {
                            final SurfaceControl leash = mBridge.getSurfaceControl(task);
                            if (leash != null && leash.isValid()) {
                                mFrameTransaction.setPosition(leash, endX, endY)
                                        .setWindowCrop(leash, 1, 1)
                                        .setScale(leash, safeEndScale, safeEndScale)
                                        .setAlpha(leash, 0.0f)
                                        .show(leash);
                            }
                        }
                        if (mDockAnimator == anim) {
                            mDockAnimator = null;
                            mIsAnimating = false;
                            mHasAnimPosition = false;
                        }
                        scheduleApplyTransaction();
                        if (completed && callback != null) {
                            mBridge.getAnimationHandler().post(callback::onAnimationEnded);
                        }
                    }
                }
            });
            anim.setDuration(ANIMATION_DOCK_TUCK_IN_DURATION);
            anim.setInterpolator(null);
            anim.start();
        };
        if (mChoreographer != null) {
            mChoreographer.postFrameCallback(frameTimeNanos -> startTask.run());
        } else {
            startTask.run();
        }
    }

    /**
     * Springs a stashed Pinned Pop-Up View smoothly back out from the screen edge pill to its
     * restored floating position with a lively ~2.5% spring settle, crisp alpha reveal, and
     * visual-space corner-radius continuity.
     */
    void playDockRestoreSpringAnimation(
            int startX, int startY, int endX, int endY,
            float startScale, float endScale,
            int cropW, int cropH,
            float endLocalCornerRadius,
            Object task, @Nullable OnAnimationEndCallback callback) {
        final int gen;
        synchronized (mLock) {
            mAnimGeneration++;
            mIsCancelling = true;
            mIsAnimating = true;
            gen = mAnimGeneration;
        }
        final float safeStartScale = Math.max(0.05f, startScale);
        final float safeEndScale = Math.max(0.05f, endScale);
        final float endVisualRadius = Math.max(0f, endLocalCornerRadius * safeEndScale);

        final Runnable startTask = () -> {
            cancelRunningInstances();
            synchronized (mLock) {
                if (gen != mAnimGeneration) {
                    return;
                }
                mIsCancelling = false;
                mIsAnimating = true;
            }
            final ValueAnimator anim = ValueAnimator.ofFloat(0.0f, 1.0f);
            mDockAnimator = anim;
            anim.addUpdateListener(animation -> {
                synchronized (mLock) {
                    if (mIsCancelling || gen != mAnimGeneration) {
                        return;
                    }
                    final float raw = (float) animation.getAnimatedValue();
                    final float springP = evaluateSpring(raw, 0.76, 8.8);
                    final int x = Math.round(startX + (endX - startX) * springP);
                    final int y = Math.round(startY + (endY - startY) * springP);
                    final float scale = Math.max(0.05f,
                            safeStartScale + (safeEndScale - safeStartScale) * springP);
                    final float alphaRaw = clamp01(raw / 0.36f);
                    final float alpha = STANDARD_DECELERATE.getInterpolation(alphaRaw);
                    final float localRadius = Math.max(0f, endVisualRadius / scale);

                    if (task != null && mFrameTransaction != null) {
                        final SurfaceControl leash = mBridge.getSurfaceControl(task);
                        if (leash != null && leash.isValid()) {
                            mFrameTransaction.setPosition(leash, x, y)
                                    .setWindowCrop(leash, cropW, cropH)
                                    .setScale(leash, scale, scale)
                                    .setAlpha(leash, alpha)
                                    .setCornerRadius(leash, localRadius)
                                    .show(leash);
                        }
                    }
                    mCurrentAnimX = x;
                    mCurrentAnimY = y;
                    mCurrentAnimScale = scale;
                    mHasAnimPosition = true;
                    scheduleApplyTransaction();
                }
            });
            anim.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationStart(Animator animation) {
                    synchronized (mLock) {
                        if (gen == mAnimGeneration) {
                            mIsAnimating = true;
                        }
                    }
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    synchronized (mLock) {
                        final boolean completed = !mIsCancelling && gen == mAnimGeneration;
                        if (completed && task != null && mFrameTransaction != null) {
                            final SurfaceControl leash = mBridge.getSurfaceControl(task);
                            if (leash != null && leash.isValid()) {
                                mFrameTransaction.setPosition(leash, endX, endY)
                                        .setWindowCrop(leash, cropW, cropH)
                                        .setScale(leash, safeEndScale, safeEndScale)
                                        .setAlpha(leash, 1.0f)
                                        .setCornerRadius(leash, endLocalCornerRadius)
                                        .show(leash);
                            }
                            mCurrentAnimX = endX;
                            mCurrentAnimY = endY;
                            mCurrentAnimScale = safeEndScale;
                            mHasAnimPosition = true;
                        }
                        if (mDockAnimator == anim) {
                            mDockAnimator = null;
                            mIsAnimating = false;
                            mHasAnimPosition = false;
                        }
                        scheduleApplyTransaction();
                        if (completed && callback != null) {
                            mBridge.getAnimationHandler().post(callback::onAnimationEnded);
                        }
                    }
                }
            });
            anim.setDuration(ANIMATION_DOCK_RESTORE_DURATION);
            anim.setInterpolator(null);
            anim.start();
        };
        if (mChoreographer != null) {
            mChoreographer.postFrameCallback(frameTimeNanos -> startTask.run());
        } else {
            startTask.run();
        }
    }

    boolean isCrossOverAnimating() {
        synchronized (mLock) {
            return isAnimating() || (mCrossOverAnimator != null && mCrossOverAnimator.isRunning());
        }
    }

    boolean getCurrentAnimPosition(int[] outXY, float[] outScale) {
        if (!mHasAnimPosition) {
            return false;
        }
        outXY[0] = mCurrentAnimX;
        outXY[1] = mCurrentAnimY;
        outScale[0] = mCurrentAnimScale;
        return true;
    }

    void clearAnimPosition() {
        mHasAnimPosition = false;
    }

    boolean isAnimating() {
        synchronized (mLock) {
            return isAnimatingLocked();
        }
    }

    private boolean isAnimatingLocked() {
        if (mIsAnimating || mIsCancelling) {
            return true;
        }
        if (mSpringAnimationX != null && mSpringAnimationX.isRunning()) {
            return true;
        }
        if (mSpringAnimationY != null && mSpringAnimationY.isRunning()) {
            return true;
        }
        if (mWindowExitAnimator != null && mWindowExitAnimator.isRunning()) {
            return true;
        }
        if (mToggleResizeAnimator != null && mToggleResizeAnimator.isRunning()) {
            return true;
        }
        if (mCrossOverAnimator != null && mCrossOverAnimator.isRunning()) {
            return true;
        }
        if (mDockAnimator != null && mDockAnimator.isRunning()) {
            return true;
        }
        if (mResizeAnimator != null && mResizeAnimator.isRunning()) {
            return true;
        }
        if (mRotationReflowAnimator != null && mRotationReflowAnimator.isRunning()) {
            return true;
        }
        return false;
    }

    boolean cancelAnimation() {
        synchronized (mLock) {
            mAnimGeneration++;
            if (!isAnimatingLocked()) {
                return false;
            }
            mIsAnimating = false;
            mIsCancelling = true;
            if (mChoreographer != null) {
                mChoreographer.postFrameCallback(mFrameCancelCallback);
            }
            return true;
        }
    }
}
