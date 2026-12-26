/*
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityOptions;
import android.app.WindowConfiguration;
import android.view.IWindow;
import android.view.InsetsState;
import static android.view.WindowManager.TRANSIT_TO_FRONT;

import android.view.SurfaceControl;
import android.window.TransitionInfo;

import com.android.server.wm.PopUpViewManagerInternal;
import com.android.server.wm.PopUpViewWmBridge;

import java.util.List;

/**
 * Implementation of {@link PopUpViewManagerInternal} registered into {@code LocalServices} by
 * {@link PopUpViewSystemService}.
 */
final class PopUpViewManagerImpl implements PopUpViewManagerInternal {

    private final PopUpViewWmBridge mBridge;
    private final PopUpWindowController mController;
    private final TopActivityRecorder mRecorder;

    PopUpViewManagerImpl(@NonNull PopUpViewWmBridge bridge) {
        mBridge = bridge;
        mController = PopUpWindowController.getInstance();
        mRecorder = TopActivityRecorder.getInstance();
    }

    @Override
    public void onSystemReady() {
        mController.systemReady();
    }

    @Override
    public void onUserSwitched() {
        mController.onUserSwitched();
    }

    @Override
    public void onForceStopPackage(@NonNull String packageName) {
        mRecorder.onForceStopPackage(packageName);
    }

    @Override
    public void onTaskCreated(@NonNull Object task) {
        TaskPopUpState.getOrCreate(mBridge, task);
    }

    @Override
    public void onTaskConfigurationChanged(@NonNull Object container) {
        if (!mBridge.isRootTask(container)) {
            return;
        }
        final TaskPopUpState state = TaskPopUpState.get(mBridge, container);
        final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
        if (info != null) {
            info.onConfigurationChanged();
        }
    }

    @Override
    public void onTaskWindowingModeChanged(@NonNull Object task, int prevWindowingMode) {
        if (!mBridge.isRootTask(task)) {
            return;
        }
        final TaskPopUpState state = TaskPopUpState.getOrCreate(mBridge, task);
        final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
        if (info != null) {
            info.onWindowingModeChanged(prevWindowingMode);
        }
    }

    @Override
    public void onTaskRotationChanged(@NonNull Object task) {
        if (!mBridge.isRootTask(task)) {
            return;
        }
        mController.onRotationChanged(task);
    }

    @Override
    public void onTaskPrepareSurfaces(
            @NonNull Object task, @NonNull SurfaceControl.Transaction t) {
        if (!mBridge.isRootTask(task)) {
            return;
        }
        mController.onPrepareSurfaces(task, t);
    }

    @Override
    public void onTaskRemoveChild(@NonNull Object task) {
        mController.removeChild(task);
    }

    @Override
    public void onTaskResetBounds(@NonNull Object task, int currentMode, int preferredMode) {
        mController.resetBounds(task, currentMode, preferredMode);
    }

    @Override
    public void onTaskSetFinishTopTask(@NonNull Object task, boolean finishTopTask) {
        final TaskPopUpState state = TaskPopUpState.getOrCreate(mBridge, task);
        if (state != null) {
            state.setFinishTopTask(finishTopTask);
        }
    }

    @Override
    public boolean setOrientationForPopUp(@NonNull Object container, @NonNull Object parent) {
        final TaskPopUpState state = TaskPopUpState.getOrCreate(mBridge, container);
        return state != null && state.setOrientation(parent);
    }

    @Override
    public void onWindowAdd(@Nullable Object newParent, @NonNull Object windowState) {
        mController.onWindowAdd(newParent, windowState);
    }

    @Override
    public void onWindowRemove(@NonNull Object windowState) {
        mController.onWindowRemove(windowState);
    }

    @Override
    public boolean onWindowTokenAssignLayer(
            @NonNull Object windowToken, @NonNull SurfaceControl.Transaction t, int layer) {
        return mController.onWindowTokenAssignLayer(windowToken, t, layer);
    }

    @Override
    @Nullable
    public Object getDimWinState() {
        return mController.getDimWinState();
    }

    @Override
    public boolean hasMiniWindow() {
        return mRecorder.hasMiniWindow();
    }

    @Override
    @NonNull
    public InsetsState adjustInsetsForWindow(
            @Nullable Object windowState, @NonNull InsetsState state) {
        return mController.adjustInsetsForWindow(windowState, state);
    }

    @Override
    public void getPopUpViewTouchOffset(
            @NonNull Object session, @NonNull IWindow window, @Nullable float[] offsets) {
        mController.getPopUpViewTouchOffset(session, window, offsets);
    }

    @Override
    public void onTopAppFocusChanged(@Nullable Object newFocus, @Nullable Object newTask) {
        mRecorder.onAppFocusChanged(newFocus, newTask);
    }

    @Override
    public boolean shouldSkipAppFocusChanged(@Nullable Object newTask) {
        return mController.shouldSkipAppFocusChanged(newTask);
    }

    @Override
    public void onAppFocusChanged(@Nullable Object newFocus, @Nullable Object newTask) {
        mController.onAppFocusChanged(newFocus, newTask);
    }

    @Override
    public boolean shouldMiniWindowHandleInput() {
        return mController.shouldMiniWindowHandleInput();
    }

    @Override
    @Nullable
    public Object getTopFullscreenTaskBelowMini() {
        return mController.getTopFullscreenTaskBelowMini();
    }

    @Override
    public void computeBeforeExecuteRequest(@NonNull ActivityStartRequestData requestData) {
        mController.computeBeforeExecuteRequest(requestData);
    }

    @Override
    public boolean computeLaunchParams(
            int paramsWindowingMode, @Nullable ActivityOptions options, @Nullable Object task) {
        return mController.computeLaunchParams(paramsWindowingMode, options, task);
    }

    @Override
    public boolean getOrCreateRootTask(
            @NonNull Object candidateTask, @Nullable Object displayContent, int windowingMode) {
        return mController.getOrCreateRootTask(candidateTask, displayContent, windowingMode);
    }

    @Override
    public void setUpRootTask(
            @NonNull Object rootTask, @Nullable Object displayContent, int windowingMode) {
        mController.setUpRootTask(rootTask, displayContent, windowingMode);
    }

    @Override
    public boolean startActivityFromRecents(
            @NonNull Object task, @Nullable ActivityOptions options) {
        return mController.startActivityFromRecents(task, options);
    }

    @Override
    public void startLockTaskMode(@NonNull Object task) {
        mController.startLockTaskMode(task);
    }

    @Override
    public void moveActivityTaskToBack(@NonNull Object task, int reason) {
        mController.moveActivityTaskToBack(task, reason);
    }

    @Override
    public void onTaskTransitionFreeze(@NonNull Object task) {
        if (!mBridge.isRootTask(task)) {
            return;
        }
        final TaskPopUpState state = TaskPopUpState.get(mBridge, task);
        if (state != null) {
            state.onTaskTransitionFreeze();
        }
    }

    @Override
    public boolean shouldInitializeChangeTransition(@NonNull Object task, int prevWinMode) {
        return mController.shouldInitializeChangeTransition(task, prevWinMode);
    }

    @Override
    public boolean shouldStartChangeTransition(int prevWinMode, int newWinMode) {
        return mController.shouldStartChangeTransition(prevWinMode, newWinMode);
    }

    @Override
    public boolean isTryExitWindowingMode() {
        return mController.isTryExitWindowingMode();
    }

    @Override
    public void setTryExitWindowingMode(boolean isExit) {
        mController.setTryExitWindowingMode(isExit);
    }

    @Override
    public boolean isLaunchPopUpViewFromRecents() {
        return mController.isLaunchPopUpViewFromRecents();
    }

    @Override
    public boolean shouldSkipRemoteAnimation(boolean isChanging) {
        return mController.shouldSkipRemoteAnimation(isChanging);
    }

    @Override
    public void computeChangeFlags(
            int prevWindowingMode,
            int currentWindowingMode,
            boolean isKeyguardGoingAway,
            boolean isMoveTaskToBack,
            int initialFlags,
            @NonNull ChangeFlagsResult outResult) {
        mController.computeChangeFlags(
                prevWindowingMode, currentWindowingMode,
                isKeyguardGoingAway, isMoveTaskToBack, initialFlags, outResult);
    }

    @Override
    @Nullable
    public TransitionData getPopUpViewTransitionData(@NonNull Object container) {
        if (!mBridge.isTask(container)) {
            return null;
        }
        if (mBridge.isRootTask(container)) {
            final TaskPopUpState state = TaskPopUpState.get(mBridge, container);
            return state != null ? state.getPopUpViewTransitionData() : null;
        }
        // Child leaf tasks can be promoted directly into a shell transition while still
        // parented under a Pop-Up root task; mirror the root task's live geometry so
        // WMShell never animates the child leash at fullscreen (0,0) scale 1.0.
        final Object rootTask = mBridge.getRootTask(container);
        if (rootTask == null || rootTask == container
                || !WindowConfiguration.isPopUpWindowMode(mBridge.getWindowingMode(rootTask))) {
            return null;
        }
        final TaskPopUpState state = TaskPopUpState.get(mBridge, rootTask);
        return state != null ? state.peekPopUpViewTransitionData() : null;
    }

    @Override
    public void onCalculateTransitionInfo(
            @NonNull List<Object> sortedTargetContainers,
            @NonNull int[] sortedTargetStartRotations,
            @NonNull List<Object> sortedTargetChangeInfos,
            @NonNull TransitionInfo out) {
        mController.onCalculateTransitionInfo(
                sortedTargetContainers, sortedTargetStartRotations, sortedTargetChangeInfos, out);
    }

    @Override
    public void onFinishTransition() {
        mController.notifyFinishTransition();
    }

    @Override
    public boolean applyPinnedSurfaceGeometryForTransition(
            @NonNull Object task,
            int prevWindowingMode,
            int changeMode,
            @NonNull SurfaceControl.Transaction t,
            @NonNull SurfaceControl targetLeash) {
        if (changeMode != TRANSIT_TO_FRONT) {
            return false;
        }
        final TaskPopUpState state = TaskPopUpState.get(mBridge, task);
        final TaskWindowSurfaceInfo surfaceInfo = state != null ? state.getSurfaceInfo() : null;
        if (surfaceInfo == null) {
            return false;
        }
        surfaceInfo.applyPinnedSurfaceGeometryForTransition(t, targetLeash);
        return true;
    }

    @Override
    public boolean applyPopUpSurfaceGeometryForTransition(
            @NonNull Object task,
            int prevWindowingMode,
            int changeMode,
            @NonNull SurfaceControl.Transaction t,
            @NonNull SurfaceControl targetLeash) {
        if (!mBridge.isRootTask(task)) {
            return false;
        }
        final TaskPopUpState state = TaskPopUpState.get(mBridge, task);
        final TaskWindowSurfaceInfo surfaceInfo = state != null ? state.getSurfaceInfo() : null;
        if (surfaceInfo == null) {
            return false;
        }
        return surfaceInfo.applyPopUpSurfaceGeometryForTransition(t, targetLeash);
    }
}
