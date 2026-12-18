/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import static android.app.ActivityTaskManager.INVALID_TASK_ID;
import static android.os.Process.THREAD_PRIORITY_DEFAULT;

import android.annotation.Nullable;
import android.app.WindowConfiguration;
import android.content.ComponentName;
import android.os.Handler;

import com.android.server.ServiceThread;
import com.android.server.wm.PopUpViewManagerInternal;
import com.android.server.wm.PopUpViewWmBridge;

import java.util.ArrayList;

/**
 * Tracks the top fullscreen, mini-window, and pinned-window tasks/activities so coexistence,
 * focus guards, back-navigation pass-through, and in-app launch blocking stay accurate.
 */
final class TopActivityRecorder {

    private static final String TAG = "TopActivityRecorder";

    private static final class InstanceHolder {
        private static final TopActivityRecorder INSTANCE = new TopActivityRecorder();
    }

    static TopActivityRecorder getInstance() {
        return InstanceHolder.INSTANCE;
    }

    private final Object mFocusLock = new Object();
    private final Handler mHandler;
    private final ServiceThread mServiceThread;

    private ActivityInfo mTopFullscreenActivity = null;
    private final ArrayList<ActivityInfo> mTopMiniWindowActivity = new ArrayList<>();
    private ActivityInfo mTopPinnedWindowActivity = null;

    private PopUpViewWmBridge mBridge;

    private TopActivityRecorder() {
        mServiceThread = new ServiceThread(TAG, THREAD_PRIORITY_DEFAULT, false);
        mServiceThread.start();
        mHandler = new Handler(mServiceThread.getLooper());
    }

    void init(PopUpViewWmBridge bridge) {
        mBridge = bridge;
    }

    void onAppFocusChanged(@Nullable Object focus, @Nullable Object task) {
        synchronized (mFocusLock) {
            if (mBridge == null) {
                PopUpViewLogger.e(TAG, "onAppFocusChanged called before init - bridge is null");
                return;
            }
            final Object dc = mBridge.getDefaultDisplayContent();
            final Object newFocus = focus != null ? focus : mBridge.getTopRunningActivity(dc);
            if (newFocus == null) {
                return;
            }
            final Object rawTask = task != null ? task : mBridge.getTaskForActivity(newFocus);
            final Object newTask = rawTask != null ? mBridge.getRootTask(rawTask) : null;
            if (newTask == null) {
                return;
            }
            final int windowingMode = mBridge.getWindowingMode(newTask);
            final ComponentName newComponent = mBridge.getActivityComponent(newFocus);
            final String newPackage = mBridge.getActivityPackageName(newFocus);
            final boolean isHome = mBridge.isActivityTypeHome(newFocus);

            if (WindowConfiguration.isMiniExtWindowMode(windowingMode)) {
                boolean hasTask = false;
                for (ActivityInfo ai : mTopMiniWindowActivity) {
                    if (ai.task == newTask) {
                        hasTask = true;
                        ai.componentName = newComponent;
                        ai.packageName = newPackage;
                        break;
                    }
                }
                if (!hasTask) {
                    mTopMiniWindowActivity.add(
                            new ActivityInfo(newComponent, newPackage, newTask, isHome));
                }
                PopUpViewLogger.topD(TAG, "Top mini-window activity changed to " + newFocus
                        + ", addedTaskBefore=" + hasTask);
                DimmerWindow.getInstance().setTask(newTask);
            } else if (WindowConfiguration.isPinnedExtWindowMode(windowingMode)) {
                mTopPinnedWindowActivity =
                        new ActivityInfo(newComponent, newPackage, newTask, isHome);
                PopUpViewLogger.topD(TAG, "Top pinned-window activity changed to " + newFocus);
                PinnedWindowOverlayController.getInstance().setTask(newTask);
            } else if (windowingMode == WindowConfiguration.WINDOWING_MODE_UNDEFINED
                    || windowingMode == WindowConfiguration.WINDOWING_MODE_FULLSCREEN) {
                final ComponentName oldComponent = getTopFullscreenComponentLocked();
                if (newComponent != null && !newComponent.equals(oldComponent)) {
                    if (mTopFullscreenActivity != null && mTopFullscreenActivity.task == newTask) {
                        mTopFullscreenActivity.componentName = newComponent;
                        mTopFullscreenActivity.packageName = newPackage;
                    } else {
                        mTopFullscreenActivity =
                                new ActivityInfo(newComponent, newPackage, newTask, isHome);
                    }
                    PopUpViewLogger.topD(TAG,
                            "Top fullscreen window activity changed to " + newFocus);
                }
            }
        }
    }

    void updateTopPinnedWindowActivity(@Nullable Object newActivity) {
        synchronized (mFocusLock) {
            if (mBridge == null) {
                return;
            }
            if (newActivity != null) {
                final Object rawActTask = mBridge.getTaskForActivity(newActivity);
                final Object actTask = rawActTask != null ? mBridge.getRootTask(rawActTask) : null;
                final ComponentName comp = mBridge.getActivityComponent(newActivity);
                final String pkg = mBridge.getActivityPackageName(newActivity);
                final boolean isHome = mBridge.isActivityTypeHome(newActivity);
                if (mTopPinnedWindowActivity != null && mTopPinnedWindowActivity.task == actTask) {
                    mTopPinnedWindowActivity.componentName = comp;
                    mTopPinnedWindowActivity.packageName = pkg;
                } else {
                    mTopPinnedWindowActivity = new ActivityInfo(comp, pkg, actTask, isHome);
                }
            }
            if (mTopPinnedWindowActivity != null && mTopPinnedWindowActivity.task != null) {
                PinnedWindowOverlayController.getInstance().setTask(mTopPinnedWindowActivity.task);
                PopUpViewLogger.topD(TAG, "Top pinned-window activity changed to " + newActivity);
            } else {
                PinnedWindowOverlayController.getInstance().setTask(null);
                PopUpViewLogger.topD(TAG, "Top pinned-window activity changed to null");
            }
        }
    }

    @Nullable
    private ComponentName getTopFullscreenComponentLocked() {
        return mTopFullscreenActivity != null ? mTopFullscreenActivity.componentName : null;
    }

    String getTopFullscreenPackage() {
        synchronized (mFocusLock) {
            return mTopFullscreenActivity != null && mTopFullscreenActivity.packageName != null
                    ? mTopFullscreenActivity.packageName : "";
        }
    }

    @Nullable
    Object getTopFullscreenTask() {
        synchronized (mFocusLock) {
            return mTopFullscreenActivity != null ? mTopFullscreenActivity.task : null;
        }
    }

    int getTopFullscreenTaskId() {
        synchronized (mFocusLock) {
            if (mTopFullscreenActivity == null || mTopFullscreenActivity.task == null
                    || mBridge == null) {
                return INVALID_TASK_ID;
            }
            return mBridge.getTaskId(mTopFullscreenActivity.task);
        }
    }

    String getTopMiniWindowPackage() {
        synchronized (mFocusLock) {
            final int n = mTopMiniWindowActivity.size();
            if (n == 0) {
                return "";
            }
            final String pkg = mTopMiniWindowActivity.get(n - 1).packageName;
            return pkg != null ? pkg : "";
        }
    }

    @Nullable
    private Object getTopMiniWindowTaskLocked() {
        final int n = mTopMiniWindowActivity.size();
        if (n == 0) {
            return null;
        }
        return mTopMiniWindowActivity.get(n - 1).task;
    }

    boolean isTopFullscreenActivityHome() {
        synchronized (mFocusLock) {
            return mTopFullscreenActivity != null && mTopFullscreenActivity.isHome;
        }
    }

    /**
     * Checks fullscreen, mini, AND pinned windows (commit f07e67cb5f).
     */
    boolean isPackageAtTop(String packageName) {
        if (packageName == null) {
            return false;
        }
        return getTopFullscreenPackage().equals(packageName)
                || getTopMiniWindowPackage().equals(packageName)
                || getTopPinnedWindowPackage().equals(packageName);
    }

    boolean hasMiniWindow() {
        synchronized (mFocusLock) {
            return !mTopMiniWindowActivity.isEmpty();
        }
    }

    void removeMiniWindowTask(Object task) {
        synchronized (mFocusLock) {
            final int n = mTopMiniWindowActivity.size();
            for (int i = n - 1; i >= 0; --i) {
                if (mTopMiniWindowActivity.get(i).task == task) {
                    final ActivityInfo ai = mTopMiniWindowActivity.remove(i);
                    PopUpViewLogger.topD(TAG, "removeMiniWindowTask: " + ai);
                    if (n == 1) {
                        DimmerWindow.getInstance().setTask(null);
                    } else {
                        DimmerWindow.getInstance().setTask(mTopMiniWindowActivity.get(n - 2).task);
                    }
                    return;
                }
            }
            PopUpViewLogger.topD(TAG, "removeMiniWindowTask, unable to find task: " + task);
        }
    }

    void moveTopMiniToFull() {
        synchronized (mFocusLock) {
            PopUpViewLogger.topD(TAG, "moveTopMiniToFull");
            final int n = mTopMiniWindowActivity.size();
            if (n > 0) {
                mTopFullscreenActivity = new ActivityInfo(mTopMiniWindowActivity.get(n - 1));
                PopUpViewLogger.topD(TAG,
                        "Top fullscreen window activity changed to " + mTopFullscreenActivity);
            }
            mTopMiniWindowActivity.clear();
            DimmerWindow.getInstance().setTask(null);
        }
    }

    void clearMiniWindow() {
        synchronized (mFocusLock) {
            PopUpViewLogger.topD(TAG, "clearMiniWindow");
            mTopMiniWindowActivity.clear();
            DimmerWindow.getInstance().setTask(null);
        }
    }

    /**
     * Moves top mini-window task into pinned state, demoting any previous pinned task
     * (commit be457f85bd).
     */
    void moveTopMiniToPinned(Object task) {
        synchronized (mFocusLock) {
            final Object rootTask = (task != null && mBridge != null)
                    ? mBridge.getRootTask(task) : null;
            final Object targetRoot = rootTask != null ? rootTask : task;
            final int n = mTopMiniWindowActivity.size();
            if (n == 0 && targetRoot == null) {
                return;
            }
            final Object prevPinnedTask = PinnedWindowOverlayController.getInstance().getTask();
            if (prevPinnedTask != null && prevPinnedTask != targetRoot && mBridge != null) {
                mBridge.setAlwaysOnTop(prevPinnedTask, false);
            }
            if (n > 0) {
                int targetIndex = n - 1;
                for (int i = n - 1; i >= 0; --i) {
                    final Object miniTask = mTopMiniWindowActivity.get(i).task;
                    final Object miniRootTask = (miniTask != null && mBridge != null)
                            ? mBridge.getRootTask(miniTask) : null;
                    if (miniTask == task || (rootTask != null && miniRootTask == rootTask)) {
                        targetIndex = i;
                        break;
                    }
                }
                mTopPinnedWindowActivity = new ActivityInfo(mTopMiniWindowActivity.get(targetIndex));
                if (targetRoot != null) {
                    mTopPinnedWindowActivity.task = targetRoot;
                }
            } else if (mBridge != null) {
                final Object topAct = mBridge.getTopRunningActivityForTask(targetRoot);
                mTopPinnedWindowActivity = new ActivityInfo(
                        mBridge.getActivityComponent(topAct),
                        mBridge.getActivityPackageName(topAct),
                        targetRoot,
                        mBridge.isActivityTypeHome(topAct));
            }
            PopUpViewLogger.topD(TAG, "moveTopMiniToPinned: " + mTopPinnedWindowActivity);
            mTopMiniWindowActivity.clear();
            DimmerWindow.getInstance().setTask(null);
            mHandler.postDelayed(() -> {
                synchronized (mFocusLock) {
                    if (mBridge != null && targetRoot != null
                            && WindowConfiguration.isPinnedExtWindowMode(
                                    mBridge.getWindowingMode(targetRoot))
                            && mTopPinnedWindowActivity != null
                            && mTopPinnedWindowActivity.task == targetRoot) {
                        PinnedWindowOverlayController.getInstance().setTask(targetRoot);
                    }
                }
                if (prevPinnedTask != null && prevPinnedTask != targetRoot) {
                    PopUpWindowController.getInstance().moveActivityTaskToBack(
                            prevPinnedTask, PopUpViewManagerInternal.MOVE_TO_BACK_NEW_PIN);
                }
            }, PopUpViewConstants.ANIMATION_DURATION_MODE_CHANGING_MS);
        }
    }

    /**
     * Moves top pinned task into mini state and synchronously returns any previously-coexisting
     * mini task so the caller can animate it to back without losing the Pinned->Mini transition
     * (commit 95a1d4ff39).
     */
    @Nullable
    Object moveTopPinnedToMini() {
        synchronized (mFocusLock) {
            if (mTopPinnedWindowActivity == null) {
                return null;
            }
            final Object prevMiniTask = getTopMiniWindowTaskLocked();
            final Object pinnedTask = mTopPinnedWindowActivity.task;
            mTopMiniWindowActivity.clear();
            mTopMiniWindowActivity.add(new ActivityInfo(mTopPinnedWindowActivity));
            PopUpViewLogger.topD(TAG, "moveTopPinnedToMini: " + mTopPinnedWindowActivity);
            DimmerWindow.getInstance().setTask(pinnedTask);
            mTopPinnedWindowActivity = null;
            PinnedWindowOverlayController.getInstance().setTask(null);
            if (prevMiniTask == pinnedTask) {
                return null;
            }
            return prevMiniTask;
        }
    }

    void clearPinnedWindow() {
        synchronized (mFocusLock) {
            PopUpViewLogger.topD(TAG, "clearPinnedWindow");
            mTopPinnedWindowActivity = null;
            PinnedWindowOverlayController.getInstance().setTask(null);
        }
    }

    void moveTopPinnedToFull() {
        synchronized (mFocusLock) {
            PopUpViewLogger.topD(TAG, "moveTopPinnedToFull");
            if (mTopPinnedWindowActivity != null) {
                mTopFullscreenActivity = new ActivityInfo(mTopPinnedWindowActivity);
                PopUpViewLogger.topD(TAG,
                        "Top fullscreen window activity changed to " + mTopFullscreenActivity);
            }
            mTopPinnedWindowActivity = null;
            PinnedWindowOverlayController.getInstance().setTask(null);
        }
    }

    @Nullable
    Object getTopPinnedWindowTask() {
        synchronized (mFocusLock) {
            return mTopPinnedWindowActivity != null ? mTopPinnedWindowActivity.task : null;
        }
    }

    String getTopPinnedWindowPackage() {
        synchronized (mFocusLock) {
            return mTopPinnedWindowActivity != null && mTopPinnedWindowActivity.packageName != null
                    ? mTopPinnedWindowActivity.packageName : "";
        }
    }

    boolean isTaskTopMini(Object task) {
        synchronized (mFocusLock) {
            final int n = mTopMiniWindowActivity.size();
            return n > 0 && mTopMiniWindowActivity.get(n - 1).task == task;
        }
    }

    @Nullable
    Object getTopMiniWindowExceptTask(Object task) {
        synchronized (mFocusLock) {
            final int n = mTopMiniWindowActivity.size();
            for (int i = n - 1; i >= 0; --i) {
                if (mTopMiniWindowActivity.get(i).task != task) {
                    return mTopMiniWindowActivity.get(i).task;
                }
            }
            return null;
        }
    }

    void onForceStopPackage(String packageName) {
        if (packageName == null) {
            return;
        }
        synchronized (mFocusLock) {
            for (int i = mTopMiniWindowActivity.size() - 1; i >= 0; --i) {
                if (packageName.equals(mTopMiniWindowActivity.get(i).packageName)) {
                    mTopMiniWindowActivity.remove(i);
                }
            }
            if (mTopPinnedWindowActivity != null
                    && packageName.equals(mTopPinnedWindowActivity.packageName)) {
                mTopPinnedWindowActivity = null;
                PinnedWindowOverlayController.getInstance().setTask(null);
            }
            if (mTopMiniWindowActivity.isEmpty()) {
                DimmerWindow.getInstance().setTask(null);
            }
        }
    }

    private static final class ActivityInfo {
        ComponentName componentName;
        String packageName;
        Object task;
        boolean isHome;

        ActivityInfo(ComponentName componentName, String packageName, Object task, boolean isHome) {
            this.componentName = componentName;
            this.packageName = packageName;
            this.task = task;
            this.isHome = isHome;
        }

        ActivityInfo(ActivityInfo other) {
            this.componentName = other.componentName;
            this.packageName = other.packageName;
            this.task = other.task;
            this.isHome = other.isHome;
        }

        @Override
        public String toString() {
            return "componentName=" + componentName + ", task=" + task + ", isHome=" + isHome;
        }
    }
}
