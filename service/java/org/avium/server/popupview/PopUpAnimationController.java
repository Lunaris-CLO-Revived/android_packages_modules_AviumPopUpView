/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Handler;
import android.view.Choreographer;
import android.view.SurfaceControl;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;

import com.android.internal.dynamicanimation.animation.FloatValueHolder;
import com.android.internal.dynamicanimation.animation.SpringAnimation;
import com.android.internal.dynamicanimation.animation.SpringForce;
import com.android.server.wm.PopUpViewWmBridge;

/**
 * Drives surface-level spring, drag-resize, toggle-resize, dock/restore, exit, and rotation reflow
 * animations on {@code SurfaceAnimationThread}'s SF {@link Choreographer}.
 */
final class PopUpAnimationController {

    private static final String TAG = "PopUpAnimationController";

    private static final long ANIMATION_SCALE_DURATION = 336L;
    private static final long ANIMATION_TOGGLE_RESIZE_DURATION = 260L;
    private static final long ANIMATION_ROTATION_REFLOW_DURATION = 300L;
    static final long ANIMATION_CROSS_OVER_EXIT_DURATION = 150L;

    private static final float DAMPING_RATIO = 0.75f;
    private static final float SPRING_STIFFNESS = 200.0f;

    private static final PathInterpolator EMPHASIZED_DECELERATE =
            new PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f);

    private final PopUpViewWmBridge mBridge;
    private final Handler mSurfaceAnimationHandler;

    private final Choreographer.FrameCallback mFrameSpringCallback;
    private final Choreographer.FrameCallback mFrameCancelCallback;
    private final Choreographer.FrameCallback mFrameCrossOverCallback;
    private final Choreographer.FrameCallback mFrameExitCallback;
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
    private float mLastAnimatingScale = -1.0f;
    private int mRunningSpringAnimations;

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
        mFrameExitCallback = frameTimeNanos -> startExitAnimation();
        mFrameToggleResizeCallback = frameTimeNanos -> startToggleResizeAnimation();
        mFrameCrossOverCallback = frameTimeNanos -> startCrossOverAnimation();
        mFrameRotationReflowCallback = frameTimeNanos -> startRotationReflowAnimation();
        mFrameCancelCallback = frameTimeNanos -> {
            final boolean shouldCancel;
            synchronized (mLock) {
                shouldCancel = mIsCancelling || isAnimatingLocked();
            }
            if (shouldCancel) {
                PopUpViewLogger.d(TAG, "cancelAnimation()");
                if (mSpringAnimationX != null) {
                    mSpringAnimationX.cancel();
                }
                if (mSpringAnimationY != null) {
                    mSpringAnimationY.cancel();
                }
                if (mWindowExitAnimator != null) {
                    mWindowExitAnimator.cancel();
                }
                if (mToggleResizeAnimator != null) {
                    mToggleResizeAnimator.cancel();
                }
                if (mCrossOverAnimator != null) {
                    mCrossOverAnimator.cancel();
                }
                if (mDockAnimator != null) {
                    mDockAnimator.cancel();
                }
                if (mResizeAnimator != null) {
                    mResizeAnimator.cancel();
                }
                if (mRotationReflowAnimator != null) {
                    mRotationReflowAnimator.cancel();
                }
                synchronized (mLock) {
                    mIsCancelling = false;
                    mIsAnimating = false;
                }
            }
        };

        mSurfaceAnimationHandler.runWithScissors(() -> {
            mChoreographer = Choreographer.getSfInstance();
        }, 0L);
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
                                    mFrameTransaction.apply();
                                }
                                mApplyScheduled = false;
                            }
                        }, null);
                mApplyScheduled = true;
            }
        }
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
        final float startScale = mStartScale;
        final float endScale = mEndScale;
        mCrossOverAnimator = ValueAnimator.ofFloat(0.0f, 1.0f);
        mCrossOverAnimator.addUpdateListener(animation -> {
            synchronized (mLock) {
                final float progress = (float) animation.getAnimatedValue();
                final float currentScale = startScale + ((endScale - startScale) * progress);
                if (!mIsCancelling && mTask != null && mFrameTransaction != null) {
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
        mCrossOverAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationStart(Animator animation) {
                PopUpViewLogger.d(TAG, "startCrossOverAnimation: onAnimationStart");
                mIsAnimating = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                PopUpViewLogger.d(TAG, "startCrossOverAnimation: onAnimationEnd");
                synchronized (mLock) {
                    if (!mIsCancelling && mTask != null && mFrameTransaction != null) {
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
                    scheduleApplyTransaction();
                    mIsAnimating = false;
                }
            }
        });
        mCrossOverAnimator.setDuration(ANIMATION_CROSS_OVER_EXIT_DURATION);
        mCrossOverAnimator.setInterpolator(new PathInterpolator(0.17f, 0.0f, 0.83f, 1.0f));
        mCrossOverAnimator.start();
    }

    void playExitAnimation(boolean isFromLeaveButton, float startScale,
            OnAnimationEndCallback callback) {
        cancelAnimation();
        PopUpViewLogger.d(TAG, "playExitAnimation");
        mIsFromLeaveButton = isFromLeaveButton;
        if (mTask != null) {
            mBridge.getBounds(mTask, mBounds);
        }
        mStartScale = startScale;
        mCallback = callback;
        mChoreographer.postFrameCallback(mFrameExitCallback);
    }

    private Point getPosition(float scale) {
        final Point pos = new Point();
        if (mTask != null) {
            final Point center = getTaskWindowCenterPosition();
            final float s = scale / 2.0f;
            pos.set(center.x - (int) (mBounds.width() * s),
                    center.y - (int) (mBounds.height() * s));
        }
        return pos;
    }

    private void startExitAnimation() {
        final float startAlpha = mIsFromLeaveButton ? 0.5f : 1.0f;
        final float startScale = mStartScale;
        final float endScale = mIsFromLeaveButton ? 0.0f : mStartScale * 0.92f;
        mWindowExitAnimator = ValueAnimator.ofFloat(0.0f, 1.0f);
        mWindowExitAnimator.addUpdateListener(animation -> {
            synchronized (mLock) {
                final float progress = (float) animation.getAnimatedValue();
                final float currentAlpha = startAlpha + (0.0f - startAlpha) * progress;
                final float currentScale = startScale + (endScale - startScale) * progress;
                if (!mIsCancelling && mTask != null && mFrameTransaction != null) {
                    final SurfaceControl leash = mBridge.getSurfaceControl(mTask);
                    if (leash != null && leash.isValid()) {
                        final Point pos = getPosition(currentScale);
                        mFrameTransaction.setPosition(leash, pos.x, pos.y);
                        mFrameTransaction.setAlpha(leash, currentAlpha);
                        mFrameTransaction.setScale(leash, currentScale, currentScale);
                    }
                }
                scheduleApplyTransaction();
            }
        });
        mWindowExitAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationStart(Animator animation) {
                PopUpViewLogger.d(TAG, "startExitAnimation: onAnimationStart");
                mIsAnimating = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                PopUpViewLogger.d(TAG, "startExitAnimation: onAnimationEnd");
                synchronized (mLock) {
                    if (!mIsCancelling) {
                        if (mTask != null && mFrameTransaction != null) {
                            final SurfaceControl leash = mBridge.getSurfaceControl(mTask);
                            if (leash != null && leash.isValid()) {
                                final Point pos = getPosition(endScale);
                                mFrameTransaction.setPosition(leash, pos.x, pos.y);
                                mFrameTransaction.setAlpha(leash, 0.0f);
                                mFrameTransaction.setScale(leash, endScale, endScale);
                            }
                        }
                        final OnAnimationEndCallback cb = mCallback;
                        if (cb != null) {
                            mBridge.getAnimationHandler().post(cb::onAnimationEnded);
                        }
                    }
                    scheduleApplyTransaction();
                    mIsAnimating = false;
                }
            }
        });
        mWindowExitAnimator.setDuration(ANIMATION_CROSS_OVER_EXIT_DURATION);
        mWindowExitAnimator.setInterpolator(new PathInterpolator(0.17f, 0.0f, 0.83f, 1.0f));
        mWindowExitAnimator.start();
    }

    /**
     * Smoothly animates Pinned Pop-Up View between small and large scales (upgraded from the
     * original instant snap in {@code TaskWindowSurfaceInfo.toggleResize()}).
     */
    void playToggleResizeWindowAnimation(Point startPos, Point endPos,
            float startWinScale, float endWinScale, OnAnimationEndCallback callback) {
        cancelAnimation();
        PopUpViewLogger.d(TAG, "playToggleResizeWindowAnimation: startPos=" + startPos
                + " endPos=" + endPos + " scale=" + startWinScale + "->" + endWinScale);
        if (mTask != null) {
            mBridge.getBounds(mTask, mBounds);
        }
        mIsAnimating = true;
        mStartPos = new Point(startPos);
        mEndPos = new Point(endPos);
        mStartScale = startWinScale;
        mEndScale = endWinScale;
        mCallback = callback;
        mChoreographer.postFrameCallback(mFrameToggleResizeCallback);
    }

    private void startToggleResizeAnimation() {
        final Point startPos = mStartPos;
        final Point endPos = mEndPos;
        final float startScale = mStartScale;
        final float endScale = mEndScale;
        final int boundW = mBounds.width();
        final int boundH = mBounds.height();

        mToggleResizeAnimator = ValueAnimator.ofFloat(0.0f, 1.0f);
        mToggleResizeAnimator.addUpdateListener(animation -> {
            final int x;
            final int y;
            final float currentScale;
            synchronized (mLock) {
                final float progress = (float) animation.getAnimatedValue();
                x = Math.round(startPos.x + (endPos.x - startPos.x) * progress);
                y = Math.round(startPos.y + (endPos.y - startPos.y) * progress);
                currentScale = Math.max(0.05f, startScale + ((endScale - startScale) * progress));
                if (mIsCancelling || mTask == null || mFrameTransaction == null) {
                    return;
                }
                setTaskPosition(x, y, currentScale, boundW, boundH);
                scheduleApplyTransaction();
            }
            PinnedWindowOverlayController.getInstance().updateOverlayPosition(
                    x, y, boundW, boundH, currentScale);
        });
        mToggleResizeAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationStart(Animator animation) {
                PopUpViewLogger.d(TAG, "startToggleResizeAnimation: onAnimationStart");
                mIsAnimating = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                PopUpViewLogger.d(TAG, "startToggleResizeAnimation: onAnimationEnd");
                final boolean shouldUpdateOverlay;
                synchronized (mLock) {
                    shouldUpdateOverlay = !mIsCancelling;
                    if (!mIsCancelling) {
                        if (mTask != null && mFrameTransaction != null) {
                            setTaskPosition(endPos.x, endPos.y, endScale, boundW, boundH);
                        }
                        final OnAnimationEndCallback cb = mCallback;
                        if (cb != null) {
                            mBridge.getAnimationHandler().post(cb::onAnimationEnded);
                        }
                    }
                    scheduleApplyTransaction();
                    mIsAnimating = false;
                }
                if (shouldUpdateOverlay) {
                    PinnedWindowOverlayController.getInstance().updateOverlayPosition(
                            endPos.x, endPos.y, boundW, boundH, endScale);
                }
            }
        });
        mToggleResizeAnimator.setDuration(ANIMATION_TOGGLE_RESIZE_DURATION);
        mToggleResizeAnimator.setInterpolator(new OvershootInterpolator(1.2f));
        mToggleResizeAnimator.start();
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
        cancelAnimation();
        PopUpViewLogger.d(TAG, "playRotationReflowAnimation: " + startPos + "->" + endPos
                + " scale=" + startScale + "->" + endScale);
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
        mChoreographer.postFrameCallback(mFrameRotationReflowCallback);
    }

    private void startRotationReflowAnimation() {
        final Point startPos = mStartPos;
        final Point endPos = mEndPos;
        final float startScale = mStartScale;
        final float endScale = mEndScale;
        final float startRadius = mStartCornerRadius;
        final float endRadius = mEndCornerRadius;
        final int boundW = mBoundWidth;
        final int boundH = mBoundHeight;
        final boolean isPinned = mReflowIsPinned;

        mRotationReflowAnimator = ValueAnimator.ofFloat(0.0f, 1.0f);
        mRotationReflowAnimator.addUpdateListener(animation -> {
            final int x;
            final int y;
            final float scale;
            synchronized (mLock) {
                final float t = (float) animation.getAnimatedValue();
                x = Math.round(startPos.x + (endPos.x - startPos.x) * t);
                y = Math.round(startPos.y + (endPos.y - startPos.y) * t);
                scale = Math.max(0.05f, startScale + (endScale - startScale) * t);
                final float radius = startRadius + (endRadius - startRadius) * t;
                if (mIsCancelling || mTask == null || mFrameTransaction == null) {
                    return;
                }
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
        mRotationReflowAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationStart(Animator animation) {
                mIsAnimating = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                final boolean shouldUpdateOverlay;
                synchronized (mLock) {
                    shouldUpdateOverlay = !mIsCancelling && isPinned;
                    if (!mIsCancelling && mTask != null && mFrameTransaction != null) {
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
                    scheduleApplyTransaction();
                    mIsAnimating = false;
                }
                if (shouldUpdateOverlay) {
                    PinnedWindowOverlayController.getInstance().updateOverlayPosition(
                            endPos.x, endPos.y, boundW, boundH, endScale);
                }
            }
        });
        mRotationReflowAnimator.setDuration(ANIMATION_ROTATION_REFLOW_DURATION);
        mRotationReflowAnimator.setInterpolator(EMPHASIZED_DECELERATE);
        mRotationReflowAnimator.start();
    }

    void playResizeAnimation(Point startPos, Point endPos,
            int boundWidth, int boundHeight,
            float startWinScale, float endWinScale,
            Rect displayBound, boolean isLandscape, TaskWindowSurfaceInfo info) {
        cancelAnimation();
        final ValueAnimator windowScaleAnimator = ValueAnimator.ofFloat(0.0f, 1.0f);
        windowScaleAnimator.addUpdateListener(animation -> {
            synchronized (mLock) {
                if (mIsCancelling) {
                    return;
                }
            }
            final float progress = (float) animation.getAnimatedValue();
            final float currentScale = startWinScale + (endWinScale - startWinScale) * progress;
            final int x = (int) (startPos.x + (endPos.x - startPos.x) * progress);
            final int y = (int) (startPos.y + (endPos.y - startPos.y) * progress);
            final float factor = info.getWindowSurfaceScaleFactor();
            if (factor > 0f) {
                info.setWindowSurfaceScaleDrag(currentScale / factor, displayBound, isLandscape);
            }
            doWindowTransition(x, y, currentScale, boundWidth, boundHeight);
        });
        windowScaleAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationStart(Animator animation) {
                PopUpViewLogger.d(TAG, "playResizeAnimation: onAnimationStart");
                synchronized (mLock) {
                    mIsAnimating = true;
                }
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                PopUpViewLogger.d(TAG, "playResizeAnimation: onAnimationEnd");
                final boolean shouldFinish;
                synchronized (mLock) {
                    shouldFinish = mIsAnimating && !mIsCancelling;
                    mIsAnimating = false;
                }
                if (shouldFinish) {
                    final float factor = info.getWindowSurfaceScaleFactor();
                    if (factor > 0f) {
                        info.setWindowSurfaceScaleDrag(
                                endWinScale / factor, displayBound, isLandscape);
                    }
                    doWindowTransition(endPos.x, endPos.y, endWinScale, boundWidth, boundHeight);
                }
            }
        });
        windowScaleAnimator.setDuration(ANIMATION_SCALE_DURATION);
        windowScaleAnimator.setInterpolator(new AccelerateDecelerateInterpolator());
        if (mChoreographer != null) {
            mChoreographer.postFrameCallback(frameTimeNanos -> {
                mResizeAnimator = windowScaleAnimator;
                windowScaleAnimator.start();
            });
        } else {
            mResizeAnimator = windowScaleAnimator;
            windowScaleAnimator.start();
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
        mIsAnimating = true;
        mCallback = callback;
        updateValueHolder(startPos.x, startPos.y);
        mStartPos = startPos;
        mEndPos = endPos;
        mBoundWidth = boundWidth;
        mBoundHeight = boundHeight;
        mWindowScale = winScale;
        mVelX = velX;
        mVelY = velY;
        mChoreographer.postFrameCallback(mFrameSpringCallback);
    }

    private void startSpringAnimations() {
        mRunningSpringAnimations = 2;
        mSpringAnimationX = startSpringAnimation(mValueHolderX, mEndPos.x, mVelX);
        mSpringAnimationY = startSpringAnimation(mValueHolderY, mEndPos.y, mVelY);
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
     * Preserves commit 0f49f7e7d8 (accurate spring position tracking and synchronized overlay
     * updates on every frame and at animation completion).
     */
    private SpringAnimation startSpringAnimation(FloatValueHolder valueHolder, float endValue,
            float velocity) {
        final SpringForce springForce = new SpringForce();
        springForce.setStiffness(SPRING_STIFFNESS);
        springForce.setDampingRatio(DAMPING_RATIO);
        springForce.setFinalPosition(endValue);

        final SpringAnimation springAnimation = new SpringAnimation(valueHolder, velocity);
        springAnimation.setStartVelocity(velocity).setSpring(springForce)
                .addUpdateListener((anim, val, vel) -> {
                    final int x;
                    final int y;
                    final int boundWidth;
                    final int boundHeight;
                    final float windowScale;
                    synchronized (mLock) {
                        if (mIsCancelling) {
                            return;
                        }
                        x = (int) mValueHolderX.getValue();
                        y = (int) mValueHolderY.getValue();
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
                            mFrameTransaction.apply();
                        }
                        final OnAnimationEndCallback cb = mCallback;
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

    void playDockAnimation(int startX, int startY, int endX, int endY,
            int startCropW, int startCropH, int endCropW, int endCropH,
            float startAlpha, float endAlpha, float scale, Object task) {
        mIsAnimating = true;
        mDockAnimator = ValueAnimator.ofFloat(0.0f, 1.0f);
        mDockAnimator.addUpdateListener(animation -> {
            synchronized (mLock) {
                final float progress = (float) animation.getAnimatedValue();
                final float easeProgress = 1.0f - (1.0f - progress) * (1.0f - progress);
                final int x = (int) (startX + (endX - startX) * easeProgress);
                final int y = (int) (startY + (endY - startY) * easeProgress);
                final int cropW = (int) (startCropW + (endCropW - startCropW) * easeProgress);
                final int cropH = (int) (startCropH + (endCropH - startCropH) * easeProgress);
                final float alpha = startAlpha + (endAlpha - startAlpha) * easeProgress;
                if (!mIsCancelling && task != null && mFrameTransaction != null) {
                    final SurfaceControl leash = mBridge.getSurfaceControl(task);
                    if (leash != null && leash.isValid()) {
                        mFrameTransaction.setPosition(leash, x, y)
                                .setWindowCrop(leash, cropW, cropH)
                                .setScale(leash, scale, scale)
                                .setAlpha(leash, alpha)
                                .setCornerRadius(leash, 28f)
                                .show(leash);
                    }
                }
                scheduleApplyTransaction();
            }
        });
        mDockAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                synchronized (mLock) {
                    if (!mIsCancelling && task != null && mFrameTransaction != null) {
                        final SurfaceControl leash = mBridge.getSurfaceControl(task);
                        if (leash != null && leash.isValid()) {
                            mFrameTransaction.setPosition(leash, endX, endY)
                                    .setWindowCrop(leash, endCropW, endCropH)
                                    .setScale(leash, scale, scale)
                                    .setAlpha(leash, endAlpha)
                                    .setCornerRadius(leash, 28f)
                                    .show(leash);
                        }
                    }
                    scheduleApplyTransaction();
                    mIsAnimating = false;
                }
            }
        });
        mDockAnimator.setDuration(250L);
        mDockAnimator.setInterpolator(new AccelerateDecelerateInterpolator());
        final ValueAnimator dockAnim = mDockAnimator;
        if (mChoreographer != null) {
            mChoreographer.postFrameCallback(frameTimeNanos -> dockAnim.start());
        } else {
            dockAnim.start();
        }
    }

    void playRestoreAnimation(int startX, int startY, int endX, int endY,
            int startCropW, int startCropH, int endCropW, int endCropH,
            float startAlpha, float endAlpha, float scale, float cornerRadius,
            Object task) {
        mIsAnimating = true;
        mDockAnimator = ValueAnimator.ofFloat(0.0f, 1.0f);
        mDockAnimator.addUpdateListener(animation -> {
            synchronized (mLock) {
                final float progress = (float) animation.getAnimatedValue();
                final float easeProgress = progress * progress * (3.0f - 2.0f * progress);
                final int x = (int) (startX + (endX - startX) * easeProgress);
                final int y = (int) (startY + (endY - startY) * easeProgress);
                final int cropW = (int) (startCropW + (endCropW - startCropW) * easeProgress);
                final int cropH = (int) (startCropH + (endCropH - startCropH) * easeProgress);
                final float alpha = startAlpha + (endAlpha - startAlpha) * easeProgress;
                if (!mIsCancelling && task != null && mFrameTransaction != null) {
                    final SurfaceControl leash = mBridge.getSurfaceControl(task);
                    if (leash != null && leash.isValid()) {
                        mFrameTransaction.setPosition(leash, x, y)
                                .setWindowCrop(leash, cropW, cropH)
                                .setScale(leash, scale, scale)
                                .setAlpha(leash, alpha)
                                .setCornerRadius(leash, cornerRadius * easeProgress)
                                .show(leash);
                    }
                }
                scheduleApplyTransaction();
            }
        });
        mDockAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                synchronized (mLock) {
                    if (!mIsCancelling && task != null && mFrameTransaction != null) {
                        final SurfaceControl leash = mBridge.getSurfaceControl(task);
                        if (leash != null && leash.isValid()) {
                            mFrameTransaction.setPosition(leash, endX, endY)
                                    .setWindowCrop(leash, endCropW, endCropH)
                                    .setScale(leash, scale, scale)
                                    .setAlpha(leash, endAlpha)
                                    .setCornerRadius(leash, cornerRadius)
                                    .show(leash);
                        }
                    }
                    scheduleApplyTransaction();
                    mIsAnimating = false;
                }
            }
        });
        mDockAnimator.setDuration(300L);
        mDockAnimator.setInterpolator(new OvershootInterpolator(0.8f));
        final ValueAnimator restoreAnim = mDockAnimator;
        if (mChoreographer != null) {
            mChoreographer.postFrameCallback(frameTimeNanos -> restoreAnim.start());
        } else {
            restoreAnim.start();
        }
    }

    boolean cancelAnimation() {
        synchronized (mLock) {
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

    private void doWindowTransition(int x, int y, float scale, int boundWidth, int boundHeight) {
        final SurfaceControl leash = mBridge.getSurfaceControl(mTask);
        if (leash != null && leash.isValid()) {
            final float cornerRadius = getTaskCornerRadius();
            try (SurfaceControl.Transaction t = mBridge.createTransaction()) {
                t.setPosition(leash, x, y)
                        .setWindowCrop(leash, boundWidth, boundHeight)
                        .setScale(leash, scale, scale)
                        .setCornerRadius(leash, cornerRadius)
                        .show(leash)
                        .apply();
            }
        }
    }
}
