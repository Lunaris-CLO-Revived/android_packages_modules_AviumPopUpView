/*
 * Copyright (C) 2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.shell.popupview;

import static android.view.WindowManager.TRANSIT_CHANGE;
import static android.view.WindowManager.TRANSIT_CLOSE;
import static android.view.WindowManager.TRANSIT_FLAG_IS_RECENTS;
import static android.view.WindowManager.TRANSIT_FLAG_KEYGUARD_GOING_AWAY;
import static android.view.WindowManager.TRANSIT_FLAG_KEYGUARD_LOCKED;
import static android.view.WindowManager.TRANSIT_OPEN;
import static android.view.WindowManager.TRANSIT_TO_BACK;
import static android.view.WindowManager.TRANSIT_TO_FRONT;
import static android.window.TransitionInfo.FLAG_EXIT_POP_UP_VIEW_DISPLAY_ROTATION;
import static android.window.TransitionInfo.FLAG_POP_UP_VIEW;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityManager;
import android.app.WindowConfiguration;
import android.content.Context;
import android.os.IBinder;
import android.os.SystemProperties;
import android.util.ArrayMap;
import android.util.Slog;
import android.view.SurfaceControl;
import android.window.TransitionInfo;
import android.window.TransitionRequestInfo;
import android.window.WindowContainerTransaction;

import com.android.wm.shell.sysui.ShellInit;
import com.android.wm.shell.transition.Transitions;

/**
 * Unified WMShell {@link Transitions.TransitionHandler} for Avium Pop-Up View.
 *
 * <p>Handles {@code TRANSIT_OPEN}, {@code TRANSIT_TO_FRONT}, {@code TRANSIT_CLOSE},
 * {@code TRANSIT_TO_BACK}, and {@code TRANSIT_CHANGE} for Pop-Up View tasks, and supports
 * seamless mid-flight interruption via {@link #mergeAnimation}.
 */
public class PopUpViewTransitionHandler implements Transitions.TransitionHandler {

    private static final String TAG = "PopUpViewTransitionHandler";

    static final boolean DEBUG_POP_UP =
            SystemProperties.getBoolean("persist.sys.avium.popup.debug", false);

    private static final boolean FEATURE_SUPPORTED =
            SystemProperties.getBoolean("ro.avium.feature.pop_up_view", true);

    private final ArrayMap<IBinder, Transitions.TransitionFinishCallback> mTransitionCallbacks =
            new ArrayMap<>();

    private final Transitions mTransitions;
    private final PopUpViewTransitionAnimationRunner mAnimationRunner;

    /** Constructor for WMShell Dagger integration (registers via {@link ShellInit}). */
    public PopUpViewTransitionHandler(
            @NonNull Context context,
            @NonNull ShellInit shellInit,
            @NonNull Transitions transitions) {
        mTransitions = transitions;
        mAnimationRunner = new PopUpViewTransitionAnimationRunner(context, this);
        if (FEATURE_SUPPORTED && Transitions.ENABLE_SHELL_TRANSITIONS) {
            shellInit.addInitCallback(this::register, this);
        }
    }

    /** Constructor for direct registration from SystemUI {@code WMShell}. */
    public PopUpViewTransitionHandler(
            @NonNull Context context,
            @NonNull Transitions transitions) {
        mTransitions = transitions;
        mAnimationRunner = new PopUpViewTransitionAnimationRunner(context, this);
    }

    /** Registers this handler with {@link Transitions}. */
    public void register() {
        if (FEATURE_SUPPORTED && Transitions.ENABLE_SHELL_TRANSITIONS) {
            mTransitions.addHandler(this);
        }
    }

    @Override
    public boolean startAnimation(
            @NonNull IBinder transition,
            @NonNull TransitionInfo info,
            @NonNull SurfaceControl.Transaction startT,
            @NonNull SurfaceControl.Transaction finishT,
            @NonNull Transitions.TransitionFinishCallback finishCallback) {
        if (!FEATURE_SUPPORTED || !shouldHandleTransition(info)) {
            return false;
        }
        if (DEBUG_POP_UP) {
            Slog.d(TAG, "startAnimation handled: transition=" + transition + ", info=" + info);
        }
        mTransitionCallbacks.put(transition, finishCallback);
        mAnimationRunner.startAnimation(transition, info, startT, finishT);
        return true;
    }

    @Override
    public void mergeAnimation(
            @NonNull IBinder transition,
            @NonNull TransitionInfo info,
            @NonNull SurfaceControl.Transaction startT,
            @NonNull SurfaceControl.Transaction finishT,
            @NonNull IBinder mergeTarget,
            @NonNull Transitions.TransitionFinishCallback finishCallback) {
        if (!mTransitionCallbacks.containsKey(mergeTarget)) {
            return;
        }
        if (DEBUG_POP_UP) {
            Slog.d(TAG, "mergeAnimation: interrupting mergeTarget=" + mergeTarget
                    + " for incoming transition=" + transition);
        }
        // Snapshot the current interpolated frame (pos/scale/cornerRadius) of the in-flight
        // transition and finish mergeTarget immediately without flashing to its stale end state.
        // Do NOT consume incoming transition's finishCallback here so Transitions immediately
        // dispatches startAnimation(transition, ...) starting seamlessly from the live frame.
        mAnimationRunner.interruptForMerge(mergeTarget);
    }

    @Override
    @Nullable
    public WindowContainerTransaction handleRequest(
            @NonNull IBinder transition, @NonNull TransitionRequestInfo request) {
        if (!FEATURE_SUPPORTED) {
            return null;
        }
        if (request.getRemoteTransition() != null
                || (request.getDisplayChanges() != null
                        && !request.getDisplayChanges().isEmpty())) {
            return null;
        }
        final int type = request.getType();
        if (type != TRANSIT_CHANGE
                && type != TRANSIT_OPEN
                && type != TRANSIT_TO_FRONT
                && type != TRANSIT_CLOSE
                && type != TRANSIT_TO_BACK) {
            return null;
        }
        final int flags = request.getFlags();
        if ((flags & (TRANSIT_FLAG_IS_RECENTS
                | TRANSIT_FLAG_KEYGUARD_GOING_AWAY
                | TRANSIT_FLAG_KEYGUARD_LOCKED)) != 0) {
            return null;
        }
        final ActivityManager.RunningTaskInfo taskInfo = request.getTriggerTask();
        if (taskInfo == null
                || !WindowConfiguration.isPopUpWindowMode(taskInfo.getWindowingMode())) {
            return null;
        }
        return new WindowContainerTransaction();
    }

    @Override
    public void setAnimScaleSetting(float scale) {
        mAnimationRunner.setAnimScaleSetting(scale);
    }

    void onAnimationFinished(@NonNull IBinder transition) {
        final Transitions.TransitionFinishCallback callback =
                mTransitionCallbacks.remove(transition);
        if (callback == null) {
            if (DEBUG_POP_UP) {
                Slog.w(TAG, "onAnimationFinished: callback already removed for " + transition);
            }
            return;
        }
        if (DEBUG_POP_UP) {
            Slog.d(TAG, "onAnimationFinished: transition=" + transition);
        }
        callback.onTransitionFinished(null);
    }

    static boolean shouldHandleTransition(@NonNull TransitionInfo info) {
        final int type = info.getType();
        if (type != TRANSIT_CHANGE
                && type != TRANSIT_OPEN
                && type != TRANSIT_TO_FRONT
                && type != TRANSIT_CLOSE
                && type != TRANSIT_TO_BACK) {
            return false;
        }
        final int flags = info.getFlags();
        if ((flags & (TRANSIT_FLAG_IS_RECENTS
                | TRANSIT_FLAG_KEYGUARD_GOING_AWAY
                | TRANSIT_FLAG_KEYGUARD_LOCKED)) != 0) {
            return false;
        }

        boolean hasPopUpTarget = false;
        for (TransitionInfo.Change change : info.getChanges()) {
            final int popUpFlags = change.getPopUpViewFlags();
            if ((popUpFlags & FLAG_EXIT_POP_UP_VIEW_DISPLAY_ROTATION) != 0) {
                return false;
            }
            if ((popUpFlags & FLAG_POP_UP_VIEW) != 0) {
                hasPopUpTarget = true;
            } else if (change.getTaskInfo() != null
                    && WindowConfiguration.isPopUpWindowMode(
                            change.getTaskInfo().getWindowingMode())) {
                hasPopUpTarget = true;
            }
        }
        return hasPopUpTarget;
    }
}
