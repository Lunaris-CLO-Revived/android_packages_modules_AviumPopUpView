/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import static android.app.WindowConfiguration.WINDOWING_MODE_UNDEFINED;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.WindowConfiguration;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Debug;
import android.view.DisplayInfo;

import com.android.server.wm.PopUpViewManagerInternal.TransitionData;
import com.android.server.wm.PopUpViewWmBridge;

/**
 * Per-{@code WindowContainer}/{@code Task} Pop-Up View state stored in
 * {@code WindowContainer.mPopUpState}.
 *
 * <p>Replaces the legacy {@code WindowContainerExt} and {@code SurfaceFreezerExt} classes without
 * reflection or deprecated A12/13 {@code SurfaceAnimator} code.
 */
final class TaskPopUpState {

    private static final String TAG = "TaskPopUpState";

    private final PopUpViewWmBridge mBridge;
    private final Object mContainer;
    private final Rect mPrevBounds = new Rect();
    private final Rect mFreezeBounds = new Rect();

    @Nullable private TaskWindowSurfaceInfo mSurfaceInfo;
    @Nullable private TaskWindowSurfaceInfo mFrozenSurfaceInfo;
    @Nullable private Object mPendingTransition;

    private int mPreFreezedWindowingMode = WINDOWING_MODE_UNDEFINED;
    private int mTransitionStartWindowingMode = WINDOWING_MODE_UNDEFINED;
    private boolean mNoWindowModeAnim = false;
    private boolean mFinishTopTask = false;

    private TaskPopUpState(@NonNull PopUpViewWmBridge bridge, @NonNull Object container) {
        mBridge = bridge;
        mContainer = container;
        if (bridge.isTask(container)) {
            mSurfaceInfo = new TaskWindowSurfaceInfo(bridge, container);
        }
    }

    @Nullable
    static TaskPopUpState get(@Nullable PopUpViewWmBridge bridge, @Nullable Object container) {
        if (bridge == null || container == null) {
            return null;
        }
        final Object raw = bridge.getPopUpState(container);
        return raw instanceof TaskPopUpState ? (TaskPopUpState) raw : null;
    }

    @Nullable
    static TaskPopUpState getOrCreate(
            @Nullable PopUpViewWmBridge bridge, @Nullable Object container) {
        if (bridge == null || container == null) {
            return null;
        }
        TaskPopUpState state = get(bridge, container);
        if (state == null) {
            state = new TaskPopUpState(bridge, container);
            bridge.setPopUpState(container, state);
        }
        return state;
    }

    @Nullable
    TaskWindowSurfaceInfo getSurfaceInfo() {
        if (mSurfaceInfo == null && mBridge.isTask(mContainer)) {
            mSurfaceInfo = new TaskWindowSurfaceInfo(mBridge, mContainer);
        }
        return mSurfaceInfo;
    }

    boolean isSkipAnim() {
        return mNoWindowModeAnim;
    }

    void setSkipAnim(boolean skip) {
        mNoWindowModeAnim = skip;
    }

    boolean isFinishTopTask() {
        return mFinishTopTask;
    }

    void setFinishTopTask(boolean finishTopTask) {
        mFinishTopTask = finishTopTask;
    }

    void setPreFreezedWindowingMode(int windowingMode) {
        mPreFreezedWindowingMode = windowingMode;
    }

    void transitionFreeze(@Nullable Rect startBounds, @Nullable TaskWindowSurfaceInfo sourceInfo) {
        if (mNoWindowModeAnim || sourceInfo == null) {
            return;
        }
        final int preMode = mPreFreezedWindowingMode != WINDOWING_MODE_UNDEFINED
                ? mPreFreezedWindowingMode
                : mBridge.getWindowingMode(mContainer);
        mFrozenSurfaceInfo = new TaskWindowSurfaceInfo(sourceInfo, preMode);
        if (startBounds != null && !startBounds.isEmpty()) {
            mFreezeBounds.set(startBounds);
        } else {
            mBridge.getBounds(mContainer, mFreezeBounds);
        }
        PopUpViewLogger.d(TAG, "transitionFreeze: container=" + mContainer
                + " preMode=" + preMode + " freezeBounds=" + mFreezeBounds);
    }

    boolean hasFrozenSurfaceInfo() {
        return mFrozenSurfaceInfo != null;
    }

    @Nullable
    TaskWindowSurfaceInfo takeFrozenSurfaceInfo() {
        final TaskWindowSurfaceInfo info = mFrozenSurfaceInfo;
        mFrozenSurfaceInfo = null;
        mPreFreezedWindowingMode = WINDOWING_MODE_UNDEFINED;
        return info;
    }

    void prepareTransition() {
        if (!mBridge.isShellTransitionsEnabled()) {
            return;
        }
        if (mBridge.isTransitionControllerCollecting()) {
            PopUpViewLogger.d(TAG, "prepareTransition(), already collecting, return");
            return;
        }
        final Object transition = mBridge.prepareChangeTransition(mContainer);
        if (transition != null) {
            mPendingTransition = transition;
            mBridge.getBounds(mContainer, mPrevBounds);
            mTransitionStartWindowingMode = mBridge.getWindowingMode(mContainer);
        }
    }

    void onTaskTransitionFreeze() {
        if (mPendingTransition == null || mSurfaceInfo == null || mFrozenSurfaceInfo != null) {
            return;
        }
        final int currentMode = mBridge.getWindowingMode(mContainer);
        if (!PopUpWindowController.getInstance().shouldStartChangeTransition(
                mTransitionStartWindowingMode, currentMode)) {
            return;
        }
        if (!PopUpWindowController.getInstance().shouldInitializeChangeTransition(
                mContainer, mTransitionStartWindowingMode)) {
            return;
        }
        final Rect tmpPrevBounds = new Rect();
        mBridge.getTmpPrevBounds(mContainer, tmpPrevBounds);
        transitionFreeze(tmpPrevBounds, mSurfaceInfo);
    }

    void scheduleTransition() {
        final int winMode = mBridge.getWindowingMode(mContainer);
        if (WindowConfiguration.isPopUpWindowMode(winMode)
                || PopUpWindowController.getInstance().isTryExitWindowingMode()
                || hasFrozenSurfaceInfo()) {
            final TaskWindowSurfaceInfo frozen = takeFrozenSurfaceInfo();
            final TaskWindowSurfaceInfo current = getSurfaceInfo();
            final Object dc = mBridge.getDisplayContent(mContainer);
            final DisplayInfo displayInfo = mBridge.getDisplayInfo(dc);
            if (frozen != null && current != null && displayInfo != null) {
                current.scheduleTransition(frozen, displayInfo, mFreezeBounds);
            }
        }
        if (mPendingTransition == null) {
            return;
        }
        PopUpViewLogger.d(TAG, "scheduleTransition(), requestStartTransition");
        mBridge.requestStartChangeTransition(mPendingTransition, mContainer);
        mPendingTransition = null;
    }

    @Nullable
    TransitionData getPopUpViewTransitionData() {
        final TaskWindowSurfaceInfo info = getSurfaceInfo();
        if (info == null) {
            return null;
        }
        if (info.hasScheduledTransitionData()) {
            final TransitionData scheduled = info.getTransitionData();
            info.clearScheduledTransitionData();
            return scheduled;
        }
        // Populate live Pop-Up View geometry for TRANSIT_OPEN / TO_FRONT / CLOSE / TO_BACK
        // so WMShell PopUpViewTransitionHandler can animate entry/exit smoothly.
        return peekPopUpViewTransitionData();
    }

    @Nullable
    TransitionData peekPopUpViewTransitionData() {
        final TaskWindowSurfaceInfo info = getSurfaceInfo();
        if (info == null) {
            return null;
        }
        final int winMode = mBridge.getWindowingMode(mContainer);
        if (WindowConfiguration.isPopUpWindowMode(winMode)) {
            final Object dc = mBridge.getDisplayContent(mContainer);
            final DisplayInfo displayInfo = mBridge.getDisplayInfo(dc);
            if (displayInfo != null) {
                return info.buildCurrentTransitionData(displayInfo);
            }
        }
        return null;
    }

    boolean setOrientation(@NonNull Object parent) {
        final int selfMode = mBridge.getWindowingMode(mContainer);
        final int parentMode = mBridge.getWindowingMode(parent);
        if (!WindowConfiguration.isPopUpWindowMode(selfMode)
                && !WindowConfiguration.isPopUpWindowMode(parentMode)) {
            return false;
        }
        final int requestedOrientation = mBridge.getRequestedConfigurationOrientation(mContainer);
        final int systemOrientation = mBridge.getRootConfigurationOrientation();
        final Configuration overrideConfig = mBridge.getRequestedOverrideConfiguration(parent);
        final Configuration parentConfig = mBridge.getConfiguration(parent);
        if (overrideConfig == null || parentConfig == null) {
            return false;
        }
        final Rect tmpBounds = parentConfig.windowConfiguration.getBounds();
        final int height = Math.max(tmpBounds.height(), tmpBounds.width());
        final int width = Math.min(tmpBounds.height(), tmpBounds.width());
        final Rect newBounds = requestedOrientation == Configuration.ORIENTATION_LANDSCAPE
                ? new Rect(0, 0, height, width)
                : new Rect(0, 0, width, height);
        newBounds.offsetTo(tmpBounds.left, tmpBounds.top);
        overrideConfig.windowConfiguration.setBounds(newBounds);
        PopUpViewLogger.d(TAG, "setOrientation: requestedOrientation=" + requestedOrientation
                + ", systemOrientation=" + systemOrientation + " tmpBounds=" + tmpBounds
                + " newBounds=" + newBounds + " container=" + mContainer
                + " callers=" + Debug.getCallers(2));
        if (!tmpBounds.equals(newBounds)) {
            mBridge.onRequestedOverrideConfigurationChanged(parent, overrideConfig);
        }
        if (WindowConfiguration.isPinnedExtWindowMode(selfMode)
                && mBridge.isActivityRecord(mContainer)) {
            TopActivityRecorder.getInstance().updateTopPinnedWindowActivity(mContainer);
        }
        return true;
    }
}
