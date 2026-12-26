/*
 * Copyright (C) 2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.shell.popupview;

import static android.view.WindowManager.TRANSIT_CHANGE;
import static android.view.WindowManager.TRANSIT_CLOSE;
import static android.view.WindowManager.TRANSIT_OPEN;
import static android.view.WindowManager.TRANSIT_TO_BACK;
import static android.view.WindowManager.TRANSIT_TO_FRONT;
import static android.window.TransitionInfo.FLAG_EXIT_POP_UP_VIEW_BY_DRAG;
import static android.window.TransitionInfo.FLAG_LAUNCH_POP_UP_VIEW_FROM_RECENTS;
import static android.window.TransitionInfo.FLAG_POP_UP_VIEW;

import static org.avium.shell.popupview.PopUpViewTransitionHandler.DEBUG_POP_UP;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityManager;
import android.app.WindowConfiguration;
import android.content.Context;
import android.graphics.Point;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.ArrayMap;
import android.util.Slog;
import android.view.Choreographer;
import android.view.SurfaceControl;
import android.window.TransitionInfo;

import com.android.wm.shell.shared.TransitionUtil;

import java.util.ArrayList;
import java.util.List;

/**
 * Runs {@link android.animation.ValueAnimator}-driven surface animations for Pop-Up View
 * transitions and captures live mid-flight geometry when interrupted by {@code mergeAnimation}.
 */
final class PopUpViewTransitionAnimationRunner {

    private static final String TAG = "PopUpViewTransitionAnimationRunner";

    /** Maximum age (ms) of an interrupted frame snapshot to seamlessly continue from. */
    private static final long MAX_LIVE_HANDOFF_AGE_MS = 300L;

    private final PopUpViewTransitionAnimationSpec mAnimationSpec;
    private final PopUpViewTransitionHandler mController;

    private final ArrayMap<IBinder, ActiveTransition> mActiveTransitions = new ArrayMap<>();
    private final ArrayMap<Integer, LiveFrame> mInterruptedFrames = new ArrayMap<>();

    static final class LiveFrame {
        final Point pos = new Point();
        float scale;
        float cornerRadius;
        long timestampMs;
    }

    private static final class ActiveTransition {
        final android.animation.ValueAnimator animator;
        final List<PopUpViewTransitionAnimationAdapter> adapters;
        boolean interruptedForMerge = false;

        ActiveTransition(
                android.animation.ValueAnimator animator,
                List<PopUpViewTransitionAnimationAdapter> adapters) {
            this.animator = animator;
            this.adapters = adapters;
        }
    }

    PopUpViewTransitionAnimationRunner(
            @NonNull Context context, @NonNull PopUpViewTransitionHandler controller) {
        mAnimationSpec = new PopUpViewTransitionAnimationSpec(context);
        mController = controller;
    }

    void setAnimScaleSetting(float scale) {
        mAnimationSpec.setAnimScaleSetting(scale);
    }

    void startAnimation(
            @NonNull IBinder transition,
            @NonNull TransitionInfo info,
            @NonNull SurfaceControl.Transaction startT,
            @NonNull SurfaceControl.Transaction endT) {
        final List<PopUpViewTransitionAnimationAdapter> adapters =
                createAnimationAdapters(info, startT);
        final android.animation.ValueAnimator valueAnimator =
                android.animation.ValueAnimator.ofFloat(0.0f, 1.0f);
        long maxDurationHint = 0L;

        if (!adapters.isEmpty()) {
            for (PopUpViewTransitionAnimationAdapter adapter : adapters) {
                maxDurationHint = Math.max(maxDurationHint, adapter.getDurationHint());
            }
            final boolean[] skipInitialZeroFrame = new boolean[] { true };
            valueAnimator.addUpdateListener(anim -> {
                final long playTime = valueAnimator.getCurrentPlayTime();
                if (skipInitialZeroFrame[0] && playTime == 0L) {
                    skipInitialZeroFrame[0] = false;
                    return;
                }
                skipInitialZeroFrame[0] = false;
                try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
                    t.setFrameTimelineVsync(Choreographer.getInstance().getVsyncId());
                    for (PopUpViewTransitionAnimationAdapter adapter : adapters) {
                        adapter.onAnimationUpdate(t, playTime);
                    }
                    t.apply();
                }
            });
            prepareForFirstFrame(startT, adapters);
        }

        final ActiveTransition active = new ActiveTransition(valueAnimator, adapters);
        mActiveTransitions.put(transition, active);

        valueAnimator.setDuration(maxDurationHint);
        valueAnimator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animator) {
                mActiveTransitions.remove(transition);
                if (!active.interruptedForMerge) {
                    for (PopUpViewTransitionAnimationAdapter adapter : adapters) {
                        adapter.onAnimationEnd(endT);
                    }
                } else {
                    for (PopUpViewTransitionAnimationAdapter adapter : adapters) {
                        if (adapter instanceof PopUpViewTransitionAnimationAdapter.SnapshotAdapter
                                && adapter.mLeash.isValid()) {
                            endT.remove(adapter.mLeash);
                        }
                    }
                }
                mController.onAnimationFinished(transition);
            }
        });

        startT.apply();
        valueAnimator.start();
    }

    /**
     * Captures live mid-flight geometry for every animating task in {@code mergeTarget} and
     * cancels its animator cleanly so the incoming transition starts from the exact live frame.
     */
    void interruptForMerge(@NonNull IBinder mergeTarget) {
        final ActiveTransition active = mActiveTransitions.get(mergeTarget);
        if (active == null) {
            return;
        }
        active.interruptedForMerge = true;
        final long now = SystemClock.uptimeMillis();
        for (PopUpViewTransitionAnimationAdapter adapter : active.adapters) {
            final ActivityManager.RunningTaskInfo taskInfo = adapter.mChange.getTaskInfo();
            if (taskInfo != null && adapter.hasLiveFrame()) {
                final LiveFrame frame = new LiveFrame();
                frame.pos.set(adapter.getLastPosX(), adapter.getLastPosY());
                frame.scale = adapter.getLastScale();
                frame.cornerRadius = adapter.getLastCornerRadius();
                frame.timestampMs = now;
                mInterruptedFrames.put(taskInfo.taskId, frame);
                if (DEBUG_POP_UP) {
                    Slog.d(TAG, "Captured live merge frame for task " + taskInfo.taskId
                            + ": pos=" + frame.pos + " scale=" + frame.scale
                            + " radius=" + frame.cornerRadius);
                }
            }
        }
        active.animator.cancel();
    }

    @Nullable
    private LiveFrame consumeInterruptedFrame(@NonNull TransitionInfo.Change change) {
        final ActivityManager.RunningTaskInfo taskInfo = change.getTaskInfo();
        if (taskInfo == null) {
            return null;
        }
        final LiveFrame frame = mInterruptedFrames.remove(taskInfo.taskId);
        if (frame == null) {
            return null;
        }
        if (SystemClock.uptimeMillis() - frame.timestampMs > MAX_LIVE_HANDOFF_AGE_MS) {
            return null;
        }
        return frame;
    }

    private List<PopUpViewTransitionAnimationAdapter> createAnimationAdapters(
            @NonNull TransitionInfo info, @NonNull SurfaceControl.Transaction startT) {
        final List<PopUpViewTransitionAnimationAdapter> adapters = new ArrayList<>();
        for (TransitionInfo.Change change : info.getChanges()) {
            final int popUpFlags = change.getPopUpViewFlags();
            final boolean hasPopUpFlag = (popUpFlags & FLAG_POP_UP_VIEW) != 0;
            final boolean isPopUpTask = change.getTaskInfo() != null
                    && WindowConfiguration.isPopUpWindowMode(
                            change.getTaskInfo().getWindowingMode());
            if (!hasPopUpFlag && !isPopUpTask) {
                continue;
            }

            final int mode = change.getMode();
            final LiveFrame liveStart = consumeInterruptedFrame(change);
            final TransitionInfo.Root root = TransitionUtil.getRootFor(change, info);
            final Point rootOffset = root != null ? root.getOffset() : null;

            final TransitionInfo.Change.PopUpView pv = change.mPopUpView;
            if (pv != null && pv.mEndScale < 0f) {
                if (change.getLeash().isValid()) {
                    startT.setAlpha(change.getLeash(), 0.0f);
                }
                continue;
            }
            final boolean hasPopUpGeometry =
                    pv != null && (pv.mStartScale > 0f || pv.mEndScale > 0f);

            final boolean isLaunchFromRecents =
                    (popUpFlags & FLAG_LAUNCH_POP_UP_VIEW_FROM_RECENTS) != 0
                            && (mode == TRANSIT_CHANGE
                                    || mode == TRANSIT_TO_FRONT
                                    || mode == TRANSIT_OPEN)
                            && pv != null
                            && pv.mEndScale > 0.0f;
            if (isLaunchFromRecents) {
                if (DEBUG_POP_UP) {
                    Slog.d(TAG, "createAnimationAdapters: launch from recents mode=" + mode);
                }
                final PopUpViewTransitionAnimationSpec.BuiltAnimation built =
                        mAnimationSpec.createLaunchFromRecentsAnimation(change, liveStart);
                adapters.add(buildAdapter(built, change, rootOffset));
            } else if (mode == TRANSIT_OPEN || mode == TRANSIT_TO_FRONT) {
                if (pv == null || (!hasPopUpGeometry && liveStart == null)) {
                    continue;
                }
                if (DEBUG_POP_UP) {
                    Slog.d(TAG, "createAnimationAdapters: entry animation mode=" + mode);
                }
                final PopUpViewTransitionAnimationSpec.BuiltAnimation built =
                        mAnimationSpec.createEntryAnimation(change, liveStart);
                adapters.add(buildAdapter(built, change, rootOffset));
            } else if (mode == TRANSIT_CLOSE || mode == TRANSIT_TO_BACK) {
                if (pv == null || (!hasPopUpGeometry && liveStart == null)) {
                    continue;
                }
                if (DEBUG_POP_UP) {
                    Slog.d(TAG, "createAnimationAdapters: exit animation mode=" + mode);
                }
                final PopUpViewTransitionAnimationSpec.BuiltAnimation built =
                        mAnimationSpec.createFadeOutAnimation(change, liveStart);
                adapters.add(buildAdapter(built, change, rootOffset));
            } else if (mode == TRANSIT_CHANGE) {
                if ((popUpFlags & FLAG_EXIT_POP_UP_VIEW_BY_DRAG) != 0) {
                    if (DEBUG_POP_UP) {
                        Slog.d(TAG, "createAnimationAdapters: exit by drag");
                    }
                    adapters.addAll(
                            mAnimationSpec.createChangeAnimationAdapters(info, startT, liveStart));
                } else {
                    if (pv == null || (!hasPopUpGeometry && liveStart == null)) {
                        continue;
                    }
                    if (DEBUG_POP_UP) {
                        Slog.d(TAG, "createAnimationAdapters: mode change");
                    }
                    final PopUpViewTransitionAnimationSpec.BuiltAnimation built =
                            mAnimationSpec.createModeChangeAnimation(change, liveStart);
                    adapters.add(buildAdapter(built, change, rootOffset));
                }
            }
        }
        return adapters;
    }

    private static PopUpViewTransitionAnimationAdapter buildAdapter(
            @NonNull PopUpViewTransitionAnimationSpec.BuiltAnimation built,
            @NonNull TransitionInfo.Change change,
            @Nullable Point rootOffset) {
        return new PopUpViewTransitionAnimationAdapter(
                built.animation, change, rootOffset,
                built.cornerInterpolator, built.cornerDuration,
                built.startCornerRadius, built.endCornerRadius,
                built.startVisualScale, built.endVisualScale,
                built.scaleCompensateCornerRadius);
    }

    private static void prepareForFirstFrame(
            @NonNull SurfaceControl.Transaction t,
            @NonNull List<PopUpViewTransitionAnimationAdapter> adapters) {
        t.setFrameTimelineVsync(Choreographer.getInstance().getVsyncId());
        for (PopUpViewTransitionAnimationAdapter adapter : adapters) {
            adapter.prepareForFirstFrame(t);
        }
    }
}
