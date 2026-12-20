/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import static android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN;
import static android.app.WindowConfiguration.WINDOWING_MODE_MINI_WINDOW_EXT;
import static android.app.WindowConfiguration.WINDOWING_MODE_PINNED_WINDOW_EXT;
import static android.app.WindowConfiguration.WINDOWING_MODE_UNDEFINED;
import static android.content.res.Configuration.ORIENTATION_LANDSCAPE;
import static android.content.res.Configuration.ORIENTATION_PORTRAIT;
import static android.os.Process.THREAD_PRIORITY_DEFAULT;
import static android.view.Display.DEFAULT_DISPLAY;
import static android.view.WindowManager.LayoutParams.TYPE_MINI_WINDOW_DIMMER;
import static android.view.WindowManager.LayoutParams.TYPE_PINNED_WINDOW_DISMISS_HINT;
import static android.window.TransitionInfo.FLAG_EXIT_POP_UP_VIEW_BY_DRAG;
import static android.window.TransitionInfo.FLAG_EXIT_POP_UP_VIEW_DISPLAY_ROTATION;
import static android.window.TransitionInfo.FLAG_LAUNCH_POP_UP_VIEW_FROM_RECENTS;
import static android.window.TransitionInfo.FLAG_SCHEDULE_POP_UP_VIEW;

import static com.android.server.wm.PopUpViewManagerInternal.MOVE_TO_BACK_FROM_LEAVE_BUTTON;
import static com.android.server.wm.PopUpViewManagerInternal.MOVE_TO_BACK_NEW_MINI;
import static com.android.server.wm.PopUpViewManagerInternal.MOVE_TO_BACK_NEW_PIN;
import static com.android.server.wm.PopUpViewManagerInternal.MOVE_TO_BACK_NON_USER;
import static com.android.server.wm.PopUpViewManagerInternal.MOVE_TO_BACK_TOUCH_OUTSIDE;

import static org.avium.server.popupview.PopUpViewConstants.FEATURE_SUPPORTED;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityOptions;
import android.app.WindowConfiguration;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Binder;
import android.os.Handler;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.text.TextUtils;
import android.view.IWindow;
import android.view.InsetsSource;
import android.view.InsetsState;
import android.view.MotionEvent;
import android.view.SurfaceControl;
import android.view.WindowInsets.Type;
import android.view.WindowManagerPolicyConstants.PointerEventListener;
import android.window.TransitionInfo;
import android.window.TransitionInfo.Change;

import com.android.server.ServiceThread;
import com.android.server.wm.PopUpViewManagerInternal.ActivityStartRequestData;
import com.android.server.wm.PopUpViewManagerInternal.ChangeFlagsResult;
import com.android.server.wm.PopUpViewWmBridge;

import java.util.List;

/**
 * Central state machine and coordinator for Avium Pop-Up View (Mini `102`, Pinned `101`,
 * and Edge-Docked sub-state). Runs inside the {@code com.avium.popupview} platform APEX and
 * communicates with {@code com.android.server.wm} exclusively through {@link PopUpViewWmBridge}.
 */
final class PopUpWindowController {

    private static final String TAG = "PopUpWindowController";

    private static final long EXIT_POP_UP_DELAY = 200L;
    private static final long DIMMER_FADE_OUT_TOUCH_OUTSIDE_MS = 210L;
    private static final long DIMMER_FADE_OUT_FULLSCREEN_MS = 120L;
    private static final long DIMMER_FADE_OUT_TO_PINNED_MS = 140L;
    private static final long PINNED_TO_MINI_CHROME_DELAY_MS = 180L;
    private static final long PINNED_TO_MINI_CHROME_REVEAL_MS = 160L;

    private static final int ID_DISPLAY_CUTOUT_LEFT =
            InsetsSource.createId(null, 0, Type.displayCutout());
    private static final int ID_DISPLAY_CUTOUT_TOP =
            InsetsSource.createId(null, 1, Type.displayCutout());
    private static final int ID_DISPLAY_CUTOUT_RIGHT =
            InsetsSource.createId(null, 2, Type.displayCutout());
    private static final int ID_DISPLAY_CUTOUT_BOTTOM =
            InsetsSource.createId(null, 3, Type.displayCutout());

    private final Handler mHandler;
    private final ServiceThread mServiceThread;

    private PopUpViewWmBridge mBridge;
    private Context mContext;
    private Vibrator mVibrator;
    private SurfaceControl.Transaction mTransaction;

    private boolean mSystemReadyDone = false;
    private boolean mTryExitWindowingMode;
    private boolean mTryExitWindowingModeByDrag;
    private boolean mLaunchPopUpViewFromRecents;
    private boolean mNextRecentIsPin;
    private boolean mMiniWindowHasInputFocus = false;

    @Nullable private Object mDimWinState;
    private PointerEventListener mMiniWindowPointerListener;

    private static final class InstanceHolder {
        private static final PopUpWindowController INSTANCE = new PopUpWindowController();
    }

    static PopUpWindowController getInstance() {
        return InstanceHolder.INSTANCE;
    }

    private PopUpWindowController() {
        mServiceThread = new ServiceThread(TAG, THREAD_PRIORITY_DEFAULT, false);
        mServiceThread.start();
        mHandler = new Handler(mServiceThread.getLooper());
    }

    Handler getHandler() {
        return mHandler;
    }

    void init(@NonNull Context context, @NonNull PopUpViewWmBridge bridge) {
        mContext = context;
        mBridge = bridge;
        mTransaction = bridge.createTransaction();
        mVibrator = context.getSystemService(Vibrator.class);
        TopActivityRecorder.getInstance().init(bridge);
        DimmerWindow.getInstance().init(bridge);
    }

    synchronized void systemReady() {
        if (mSystemReadyDone || mBridge == null || mContext == null) {
            return;
        }
        mSystemReadyDone = true;
        PopUpSettingsConfig.getInstance().init(mContext, mHandler);
        PopUpAppStarter.getInstance().init(mContext);
        PinnedWindowOverlayController.getInstance().init(mContext, mBridge);
        PinnedWindowOverlayController.getInstance().systemReady();
        setupMiniWindowPointerListener();
    }

    void onBootCompleted() {
        if (mContext != null) {
            PopUpBroadcastReceiver.getInstance().init(mContext, mHandler);
        }
    }

    // ---- Window / Layer / Insets ----

    void onWindowAdd(@Nullable Object newParent, @NonNull Object win) {
        if (newParent == null || mBridge == null) {
            return;
        }
        final Object dc = mBridge.getDisplayContent(win);
        if (mBridge.getDisplayId(dc) == DEFAULT_DISPLAY
                && mBridge.getWindowType(win) == TYPE_MINI_WINDOW_DIMMER) {
            mDimWinState = win;
            mBridge.assignWindowLayers(dc, false);
        }
    }

    void onWindowRemove(@NonNull Object win) {
        if (mBridge != null && mBridge.getWindowType(win) == TYPE_MINI_WINDOW_DIMMER) {
            mDimWinState = null;
        }
    }

    boolean onWindowTokenAssignLayer(
            @NonNull Object token, @NonNull SurfaceControl.Transaction t, int layer) {
        if (mBridge == null) {
            return false;
        }
        final int tokenType = mBridge.getWindowTokenType(token);
        if (tokenType != TYPE_MINI_WINDOW_DIMMER && tokenType != TYPE_PINNED_WINDOW_DISMISS_HINT) {
            return false;
        }
        final SurfaceControl tokenSc = mBridge.getSurfaceControl(token);
        if (tokenSc == null) {
            return true;
        }
        if (mBridge.isSleepingOrShuttingDownLocked()) {
            t.hide(tokenSc);
        } else {
            t.show(tokenSc);
            final Object dc = mBridge.getDisplayContent(token);
            if (dc != null) {
                final Object targetTask = tokenType == TYPE_PINNED_WINDOW_DISMISS_HINT
                        ? PinnedWindowOverlayController.getInstance().getTask()
                        : DimmerWindow.getInstance().getTask();
                final SurfaceControl taskSc = mBridge.getSurfaceControl(targetTask);
                if (targetTask != null && taskSc != null) {
                    final TaskPopUpState state = TaskPopUpState.get(mBridge, targetTask);
                    final boolean finishTopTask = state != null && state.isFinishTopTask();
                    if ((tokenType == TYPE_PINNED_WINDOW_DISMISS_HINT || !finishTopTask)
                            && mBridge.isAlwaysOnTop(targetTask)) {
                        t.setRelativeLayer(tokenSc, taskSc, -1);
                    } else if (mTransaction != null) {
                        mTransaction.setLayer(tokenSc, 1);
                        mTransaction.apply();
                    }
                }
            }
        }
        return true;
    }

    void onRotationChanged(@NonNull Object task) {
        final TaskPopUpState state = TaskPopUpState.get(mBridge, task);
        final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
        if (info != null && !info.isExiting()) {
            info.onRotationChanged();
        }
    }

    void onPrepareSurfaces(@NonNull Object task, @NonNull SurfaceControl.Transaction t) {
        final TaskPopUpState state = TaskPopUpState.get(mBridge, task);
        final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
        if (info != null) {
            info.onPrepareSurfaces(t);
        }
    }

    void onUserSwitched() {
        PopUpSettingsConfig.getInstance().updateAll();
        if (mBridge != null && mBridge.isSystemReady()) {
            findAndExitAllPopUp();
        }
    }

    @Nullable
    Object getDimWinState() {
        return mDimWinState;
    }

    void getPopUpViewTouchOffset(
            @NonNull Object session, @NonNull IWindow window, @Nullable float[] offsets) {
        if (mBridge == null || offsets == null || offsets.length < 4) {
            return;
        }
        synchronized (mBridge.getGlobalLock()) {
            final long ident = Binder.clearCallingIdentity();
            try {
                offsets[0] = 0.0f;
                offsets[1] = 0.0f;
                offsets[2] = 1.0f;
                offsets[3] = 1.0f;
                final Object win = mBridge.windowForClientLocked(session, window);
                if (win != null
                        && WindowConfiguration.isPopUpWindowMode(mBridge.getWindowingMode(win))
                        && mBridge.getActivityRecordForWindowState(win) != null) {
                    final Object rootTask = mBridge.getRootTaskForWindowState(win);
                    final TaskPopUpState state = TaskPopUpState.get(mBridge, rootTask);
                    final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
                    if (info != null) {
                        final Rect rect = info.getTaskWindowSurfaceBounds();
                        offsets[0] = rect.left;
                        offsets[1] = rect.top;
                        final float scale = info.getWindowSurfaceRealScale();
                        offsets[2] = scale;
                        offsets[3] = scale;
                    }
                }
            } catch (IllegalStateException | NullPointerException e) {
                PopUpViewLogger.e(TAG, "Failed to get popup-view touch offset", e);
            } finally {
                Binder.restoreCallingIdentity(ident);
            }
        }
    }

    void resetBounds(@NonNull Object task, int currentWindowingMode, int preferredWindowingMode) {
        if (mBridge == null) {
            return;
        }
        if (WindowConfiguration.isPopUpWindowMode(currentWindowingMode)
                && !WindowConfiguration.isPopUpWindowMode(preferredWindowingMode)) {
            mBridge.setBounds(task, null);
            PopUpViewLogger.d(TAG, "setBounds to null for windowing mode change: "
                    + currentWindowingMode + "->" + preferredWindowingMode);
        }
    }

    void removeChild(@NonNull Object task) {
        if (tryExitPopUpView(task, true, true, true)) {
            PopUpViewLogger.d(TAG, "removeChild: exit PopUpView window");
        }
    }

    // ---- Focus ----

    boolean shouldSkipAppFocusChanged(@Nullable Object newTask) {
        if (newTask == null || mBridge == null) {
            return false;
        }
        final int mode = mBridge.getWindowingMode(newTask);
        if (!WindowConfiguration.isPopUpWindowMode(mode)
                && TopActivityRecorder.getInstance().hasMiniWindow()) {
            PopUpViewLogger.d(TAG, "skip fullscreen app focus change due to mini-window showing");
            return true;
        }
        if (WindowConfiguration.isPinnedExtWindowMode(mode)) {
            PopUpViewLogger.d(TAG, "pinned window should not be focusable");
            return true;
        }
        final TaskPopUpState state = TaskPopUpState.get(mBridge, newTask);
        if (state != null && state.isSkipAnim()) {
            PopUpViewLogger.d(TAG, "task is under NoWindowModeAnim, should not be focusable");
            return true;
        }
        return false;
    }

    boolean shouldSkipRemoteAnimation(boolean isChanging) {
        return isChanging && mTryExitWindowingMode;
    }

    void onAppFocusChanged(@Nullable Object newFocus, @Nullable Object newTask) {
        if (mBridge == null) {
            return;
        }
        PopUpViewLogger.d(TAG, "onAppFocusChanged: newTask=" + newTask);
        if (newFocus != null && newTask != null
                && WindowConfiguration.isPopUpWindowMode(mBridge.getWindowingMode(newTask))) {
            final Object rootTask = mBridge.getRootTask(newTask);
            if (rootTask != null) {
                final TaskPopUpState focusState = TaskPopUpState.getOrCreate(mBridge, newFocus);
                if (focusState != null) {
                    focusState.setOrientation(rootTask);
                }
            }
        }
        if (newTask != null
                && WindowConfiguration.isMiniExtWindowMode(mBridge.getWindowingMode(newTask))) {
            final TaskPopUpState taskState = TaskPopUpState.getOrCreate(mBridge, newTask);
            if (taskState != null) {
                taskState.setFinishTopTask(false);
            }
        }
    }

    void findAndExitAllPopUp() {
        final Object miniWinTask = DimmerWindow.getInstance().getTask();
        if (miniWinTask != null) {
            moveActivityTaskToBack(miniWinTask, MOVE_TO_BACK_TOUCH_OUTSIDE);
        }
    }

    // ---- Move to Back / Exit / Enter Modes ----

    void moveActivityTaskToBack(@Nullable Object task, int reason) {
        if (mBridge == null || task == null) {
            return;
        }
        synchronized (mBridge.getGlobalLock()) {
            final Object rootTask = mBridge.getRootTask(task);
            if (rootTask == null) {
                return;
            }
            PopUpViewLogger.d(TAG, "moveActivityTaskToBack, rootTask=" + rootTask
                    + ", reason=" + reasonToString(reason));
            final TaskPopUpState state = TaskPopUpState.get(mBridge, rootTask);
            final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
            if (info == null || info.isExiting()) {
                return;
            }
            info.setExiting(true);

            if (reason == MOVE_TO_BACK_TOUCH_OUTSIDE) {
                // Fade out dimmer scrim & edge handle in lockstep with the 220ms exit animation.
                DimmerWindow.getInstance().clearTaskWithFadeOut(DIMMER_FADE_OUT_TOUCH_OUTSIDE_MS);
                TopActivityRecorder.getInstance().clearMiniWindow();
            } else if (reason == MOVE_TO_BACK_FROM_LEAVE_BUTTON) {
                TopActivityRecorder.getInstance().clearPinnedWindow();
                DimmerWindow.getInstance().clearTaskWithFadeOut(DIMMER_FADE_OUT_FULLSCREEN_MS);
            }
            info.playExitAnimation(
                    reason == MOVE_TO_BACK_FROM_LEAVE_BUTTON,
                    info.getWindowSurfaceRealScale(),
                    () -> {
                        synchronized (mBridge.getGlobalLock()) {
                            mBridge.ensureTaskDisplayContent(rootTask);
                            final Object fullTask =
                                    TopActivityRecorder.getInstance().getTopFullscreenTask();
                            mBridge.setAlwaysOnTop(rootTask, false);
                            mBridge.assignWindowLayers(mBridge.getDisplayContent(rootTask), true);
                            mBridge.moveActivityTaskToBackLocked(rootTask, fullTask);
                            mHandler.postDelayed(() -> {
                                tryExitPopUpView(
                                        rootTask, true,
                                        reason != MOVE_TO_BACK_NEW_MINI,
                                        reason != MOVE_TO_BACK_NEW_PIN);
                                info.setExiting(false);
                            }, EXIT_POP_UP_DELAY);
                        }
                    });
        }
    }

    boolean getOrCreateRootTask(
            @NonNull Object candidateTask, @Nullable Object displayContent, int windowingMode) {
        if (!WindowConfiguration.isPopUpWindowMode(windowingMode)) {
            return false;
        }
        setWindowingModePopUpView(candidateTask, windowingMode);
        return true;
    }

    void setUpRootTask(
            @NonNull Object rootTask, @Nullable Object displayContent, int windowingMode) {
        if (!WindowConfiguration.isPopUpWindowMode(windowingMode)) {
            return;
        }
        setWindowingModePopUpView(rootTask, windowingMode);
    }

    boolean startActivityFromRecents(@NonNull Object task, @Nullable ActivityOptions options) {
        if (tryExitPinnedWindow(task, options, true)) {
            if (options == null) {
                return true;
            }
            try {
                if (options.getRemoteAnimationAdapter() != null) {
                    options.getRemoteAnimationAdapter().getRunner().onAnimationCancelled();
                }
            } catch (Exception e) {
                PopUpViewLogger.e(TAG, "startActivityFromRecents failed cancel task=" + task, e);
            }
            return true;
        }
        return false;
    }

    void startLockTaskMode(@NonNull Object task) {
        if (mBridge != null
                && WindowConfiguration.isPopUpWindowMode(mBridge.getWindowingMode(task))) {
            tryExitPopUpView(task, false, true, true);
        }
    }

    void notifyNextRecentIsPin() {
        mNextRecentIsPin = true;
    }

    private boolean tryExitPinnedWindow(
            @Nullable Object task, @Nullable ActivityOptions activityOptions, boolean isFromRecents) {
        if (mBridge == null || task == null) {
            return false;
        }
        if (isFromRecents && activityOptions == null) {
            PopUpViewLogger.d(TAG, "tryExitPinnedWindow skip exit for null options task: " + task);
            return false;
        }
        final int taskMode = mBridge.getWindowingMode(task);
        if (WindowConfiguration.isPinnedExtWindowMode(taskMode)
                && (activityOptions == null
                        || activityOptions.getLaunchWindowingMode() == WINDOWING_MODE_UNDEFINED)) {
            final Object rootTask = mBridge.getRootTask(task);
            if (rootTask != null) {
                mBridge.abortCollectingTransition();
                mTryExitWindowingMode = true;
                tryExitPopUpView(rootTask, false, false, true);
                PopUpViewLogger.d(TAG, "tryExitPinnedWindow targetTask=" + rootTask);
                return true;
            }
        } else if (isFromRecents && WindowConfiguration.isMiniExtWindowMode(taskMode)) {
            try {
                if (activityOptions != null && activityOptions.getRemoteAnimationAdapter() != null) {
                    activityOptions.getRemoteAnimationAdapter().getRunner().onAnimationCancelled();
                }
            } catch (Exception e) {
                PopUpViewLogger.w(TAG, "startActivityFromRecents failed cancel task=" + task, e);
            }
        } else if (isFromRecents && activityOptions != null
                && activityOptions.getLaunchWindowingMode() == WINDOWING_MODE_PINNED_WINDOW_EXT) {
            if (mNextRecentIsPin) {
                mNextRecentIsPin = false;
                mBridge.focusTopTask(DEFAULT_DISPLAY);
            } else {
                mLaunchPopUpViewFromRecents = true;
            }
        }
        return false;
    }

    boolean tryExitPopUpView(
            @Nullable Object task, boolean skipAnim, boolean removeMini, boolean removePin) {
        if (mBridge == null || task == null
                || !WindowConfiguration.isPopUpWindowMode(mBridge.getWindowingMode(task))) {
            return false;
        }
        synchronized (mBridge.getGlobalLock()) {
            mBridge.deferWindowLayout();
            try {
                final boolean wasMiniWindow =
                        WindowConfiguration.isMiniExtWindowMode(mBridge.getWindowingMode(task));
                final Object rootTask = mBridge.getRootTask(task);
                if (rootTask == null) {
                    return false;
                }
                PopUpViewLogger.d(TAG, "tryExitPopUpView task=" + task
                        + " skipAnim=" + skipAnim + " removeMini=" + removeMini
                        + " removePin=" + removePin + " wasMiniWindow=" + wasMiniWindow);
                final TaskPopUpState state = TaskPopUpState.getOrCreate(mBridge, rootTask);
                if (state != null) {
                    state.setSkipAnim(skipAnim);
                    if (!skipAnim) {
                        state.prepareTransition();
                    }
                }
                mBridge.setAlwaysOnTop(rootTask, false);
                mBridge.setWindowingMode(rootTask, WINDOWING_MODE_UNDEFINED);
                mBridge.setBounds(rootTask, null);
                if (state != null) {
                    state.setSkipAnim(false);
                }
                if (skipAnim) {
                    mBridge.clearNoAnimActivities(rootTask);
                    final TaskWindowSurfaceInfo info =
                            state != null ? state.getSurfaceInfo() : null;
                    if (info != null) {
                        info.cancelPopUpViewAnimation();
                    }
                    mBridge.resetSurfaceControlTransforms(rootTask);
                }
                if (removeMini && wasMiniWindow) {
                    TopActivityRecorder.getInstance().removeMiniWindowTask(task);
                }
                if (removePin && !wasMiniWindow) {
                    TopActivityRecorder.getInstance().clearPinnedWindow();
                    DimmerWindow.getInstance().setTask(null);
                }
                if (!skipAnim && state != null) {
                    state.scheduleTransition();
                }
                return true;
            } catch (IllegalStateException | NullPointerException e) {
                PopUpViewLogger.e(TAG, "Failed exit pop-up window", e);
                return false;
            } finally {
                mBridge.continueWindowLayout();
            }
        }
    }

    void enterPinnedWindowingMode(@Nullable Object task) {
        enterPinnedWindowingModeInternal(task, false);
    }

    void enterPinnedWindowingModeFromDimmer(@Nullable Object rootTask) {
        enterPinnedWindowingModeInternal(rootTask, true);
    }

    private void enterPinnedWindowingModeInternal(
            @Nullable Object taskOrRootTask, boolean isFromDimmer) {
        if (mBridge == null || taskOrRootTask == null) {
            return;
        }
        synchronized (mBridge.getGlobalLock()) {
            final Object rootTask =
                    isFromDimmer ? taskOrRootTask : mBridge.getRootTask(taskOrRootTask);
            if (rootTask == null) {
                PopUpViewLogger.e(TAG, "enterPinnedWindowingModeInternal: rootTask is null");
                return;
            }
            final TaskPopUpState state = TaskPopUpState.getOrCreate(mBridge, rootTask);
            final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
            if (info != null) {
                info.syncLiveAnimPositionIfNeeded();
                info.cancelPopUpViewAnimation();
            }
            if (!isFromDimmer) {
                final Object existingPinnedTask =
                        TopActivityRecorder.getInstance().getTopPinnedWindowTask();
                if (existingPinnedTask != null && existingPinnedTask != taskOrRootTask) {
                    TopActivityRecorder.getInstance().clearPinnedWindow();
                    PinnedWindowOverlayController.getInstance().setTask(null);
                    if (mBridge.getRootTask(existingPinnedTask) != null) {
                        mBridge.removeTaskIfPossible(existingPinnedTask, "replace-pinned-window");
                    }
                }
            }
            // Smoothly fade out the Mini Window dimmer scrim & handle pills during the first ~40%
            // of the Mini -> Pinned glide instead of snapping them off abruptly.
            DimmerWindow.getInstance().clearTaskWithFadeOut(DIMMER_FADE_OUT_TO_PINNED_MS);
            if (WindowConfiguration.isMiniExtWindowMode(mBridge.getWindowingMode(rootTask))) {
                TopActivityRecorder.getInstance().moveTopMiniToPinned(
                        isFromDimmer ? rootTask : taskOrRootTask);
            }
            PinnedWindowOverlayController.getInstance().setTask(null);

            final Rect startBounds = new Rect();
            mBridge.getBounds(rootTask, startBounds);
            if (state != null) {
                state.prepareTransition();
                state.setPreFreezedWindowingMode(mBridge.getWindowingMode(rootTask));
                state.transitionFreeze(startBounds, info);
            }
            enterPinnedModeAndConfigureSurface(rootTask, rootTask, info);
            final Object topActivity = mBridge.getTopRunningActivityForTask(rootTask);
            if (topActivity != null) {
                TopActivityRecorder.getInstance().updateTopPinnedWindowActivity(topActivity);
            }
            mBridge.updateFocusedAppOnDefaultDisplay();
            if (state != null) {
                state.scheduleTransition();
            }
            PinnedWindowOverlayController.getInstance().setTask(rootTask);
        }
    }

    /**
     * Switches {@code task} into {@code WINDOWING_MODE_PINNED_WINDOW_EXT} BEFORE applying its
     * 16:9 / orientation-adjusted bounds (Task.setBounds drops non-null bounds while still
     * fullscreen), then computes the Pinned surface scale and edge-aligned center position.
     */
    private void enterPinnedModeAndConfigureSurface(
            @NonNull Object task,
            @NonNull Object rootTask,
            @Nullable TaskWindowSurfaceInfo info) {
        final Object dc = mBridge.getDisplayContent(rootTask);
        final Rect displayBound = new Rect();
        if (dc != null) {
            mBridge.getDisplayBounds(dc, displayBound);
        }
        final int dpi = info != null ? info.getDisplayDensityDpi()
                : WindowResizingAlgorithm.DEFAULT_DENSITY_DPI;
        final Object topActivity = mBridge.getTopRunningActivityForTask(rootTask);
        final int reqOrientation = topActivity != null
                ? mBridge.getRequestedConfigurationOrientation(topActivity)
                : Configuration.ORIENTATION_UNDEFINED;

        final Rect targetBounds = new Rect();
        mBridge.getBounds(rootTask, targetBounds);
        WindowResizingAlgorithm.getPopUpViewDefaultBounds(
                targetBounds, displayBound, dpi, reqOrientation);
        if (!WindowResizingAlgorithm.isLargeScreen(displayBound, dpi)
                && mBridge.isRootTask(rootTask)
                && mBridge.getWindowingMode(rootTask) == WINDOWING_MODE_FULLSCREEN
                && !targetBounds.isEmpty()
                && topActivity != null) {
            if ((reqOrientation == ORIENTATION_LANDSCAPE
                            && targetBounds.width() < targetBounds.height())
                    || (reqOrientation == ORIENTATION_PORTRAIT
                            && targetBounds.width() > targetBounds.height())) {
                targetBounds.set(targetBounds.left, targetBounds.top,
                        targetBounds.left + targetBounds.height(),
                        targetBounds.top + targetBounds.width());
            }
        }

        mBridge.setWindowingMode(task, WINDOWING_MODE_PINNED_WINDOW_EXT);
        mBridge.setAlwaysOnTop(rootTask, true);
        if (!targetBounds.isEmpty()) {
            mBridge.setBounds(rootTask, targetBounds);
        }

        if (info == null) {
            return;
        }
        info.resetWindowBoundaryGapToOrigin();
        final Configuration cfg = mBridge.getConfiguration(rootTask);
        final int orientation =
                cfg != null ? cfg.orientation : Configuration.ORIENTATION_PORTRAIT;
        if (displayBound.isEmpty()) {
            return;
        }
        final Rect appliedBounds = new Rect();
        mBridge.getBounds(rootTask, appliedBounds);
        if (appliedBounds.isEmpty()) {
            appliedBounds.set(targetBounds);
        }
        info.setWindowSurfaceScale(WindowResizingAlgorithm.getDefaultPinnedWindowScale(
                orientation, info.isPinnedWindowSmall(), displayBound, appliedBounds, dpi));
        info.updatePinnedSurfaceScaleFactor(appliedBounds, displayBound);
        final Point pos = new Point();
        WindowResizingAlgorithm.getCenterByBoundaryGap(
                appliedBounds, displayBound, info.getWindowBoundaryGap(),
                info.getPinnedWindowVerticalPosRatio(displayBound),
                info.getWindowCenterPosition(),
                info.getWindowSurfaceRealScale(), dpi, pos);
        info.setWindowCenterPosition(pos);
        info.invalidateSurfaceCache("pinned-entry-configured");
    }

    void startMovingTask(@Nullable Object task, float x, float y) {
        if (mBridge == null || task == null) {
            return;
        }
        synchronized (mBridge.getGlobalLock()) {
            final TaskPopUpState state = TaskPopUpState.get(mBridge, task);
            final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
            if (info != null && !info.isExiting()) {
                info.startMoving(x, y);
            }
        }
    }

    void updateMovingTask(@Nullable Object task, float x, float y) {
        if (mBridge == null || task == null) {
            return;
        }
        synchronized (mBridge.getGlobalLock()) {
            final TaskPopUpState state = TaskPopUpState.get(mBridge, task);
            final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
            if (info != null && !info.isExiting()) {
                info.updateMoving(x, y);
            }
        }
    }

    void finishMovingTask(@Nullable Object task) {
        if (mBridge == null || task == null) {
            return;
        }
        synchronized (mBridge.getGlobalLock()) {
            final TaskPopUpState state = TaskPopUpState.get(mBridge, task);
            final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
            if (info != null && !info.isExiting()) {
                info.finishMoving();
            }
        }
    }

    void triggerPinnedWindowMute(@Nullable Object task) {
        if (mBridge == null || task == null) {
            return;
        }
        synchronized (mBridge.getGlobalLock()) {
            final Object rootTask = mBridge.getRootTask(task);
            final TaskPopUpState state = TaskPopUpState.get(mBridge, rootTask);
            final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
            if (info != null && !info.isExiting()) {
                info.toggleMute();
            }
        }
    }

    void triggerPinnedWindowResize(@Nullable Object task) {
        if (mBridge == null || task == null) {
            return;
        }
        synchronized (mBridge.getGlobalLock()) {
            final Object rootTask = mBridge.getRootTask(task);
            final TaskPopUpState state = TaskPopUpState.get(mBridge, rootTask);
            final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
            if (info != null && !info.isExiting()) {
                info.toggleResize();
            }
        }
    }

    private void setWindowingModePopUpView(@Nullable Object task, int windowingMode) {
        if (mBridge == null || task == null) {
            return;
        }
        final Object rootTask = mBridge.getRootTask(task);
        if (WindowConfiguration.isMiniExtWindowMode(windowingMode)) {
            final Object existingPinnedTask =
                    TopActivityRecorder.getInstance().getTopPinnedWindowTask();
            final Object existingPinnedRootTask = existingPinnedTask != null
                    ? mBridge.getRootTask(existingPinnedTask) : null;
            if (existingPinnedTask != null
                    && (existingPinnedTask == task
                            || (rootTask != null && existingPinnedRootTask == rootTask))) {
                final Object prevMiniTask =
                        TopActivityRecorder.getInstance().moveTopPinnedToMini();
                if (prevMiniTask != null) {
                    moveActivityTaskToBack(prevMiniTask, MOVE_TO_BACK_NEW_MINI);
                }
                PinnedWindowOverlayController.getInstance().setTask(null);
            } else {
                final Object existingMiniTask =
                        TopActivityRecorder.getInstance().getTopMiniWindowExceptTask(task);
                if (existingMiniTask != null) {
                    moveActivityTaskToBack(existingMiniTask, MOVE_TO_BACK_NEW_MINI);
                }
            }
        } else if (WindowConfiguration.isPinnedExtWindowMode(windowingMode)) {
            final Object existingPinnedTask =
                    TopActivityRecorder.getInstance().getTopPinnedWindowTask();
            if (existingPinnedTask != null && existingPinnedTask != task) {
                TopActivityRecorder.getInstance().clearPinnedWindow();
                PinnedWindowOverlayController.getInstance().setTask(null);
                if (mBridge.getRootTask(existingPinnedTask) != null) {
                    mBridge.removeTaskIfPossible(existingPinnedTask, "replace-pinned-window");
                }
            }
        }

        final int currentMode = mBridge.getWindowingMode(task);
        if (rootTask != null && !WindowConfiguration.isPopUpWindowMode(currentMode)) {
            final TaskPopUpState rootState = TaskPopUpState.getOrCreate(mBridge, rootTask);
            final TaskWindowSurfaceInfo surfaceInfo =
                    rootState != null ? rootState.getSurfaceInfo() : null;
            final Object dc = mBridge.getDisplayContent(rootTask);
            if (surfaceInfo != null && dc != null
                    && WindowConfiguration.isMiniExtWindowMode(windowingMode)) {
                applyDefaultMiniGeometry(rootTask, dc, surfaceInfo);
                surfaceInfo.setCornerRadius(surfaceInfo.getMiniWindowCornerRadius());
            }
        }

        final TaskPopUpState taskState = TaskPopUpState.getOrCreate(mBridge, task);
        if (!WindowConfiguration.isPopUpWindowMode(currentMode) || currentMode != windowingMode) {
            if (!WindowConfiguration.isPopUpWindowMode(currentMode)) {
                mBridge.snapshotTask(task);
            }
            if (WindowConfiguration.isPinnedExtWindowMode(windowingMode) && rootTask != null) {
                final TaskPopUpState rootState = TaskPopUpState.getOrCreate(mBridge, rootTask);
                final TaskWindowSurfaceInfo surfaceInfo =
                        rootState != null ? rootState.getSurfaceInfo() : null;
                if (surfaceInfo != null) {
                    surfaceInfo.syncLiveAnimPositionIfNeeded();
                    surfaceInfo.cancelPopUpViewAnimation();
                }
                DimmerWindow.getInstance().clearTaskWithFadeOut(DIMMER_FADE_OUT_TO_PINNED_MS);
                PinnedWindowOverlayController.getInstance().setTask(null);
                if (rootState != null) {
                    rootState.prepareTransition();
                    rootState.setPreFreezedWindowingMode(mBridge.getWindowingMode(rootTask));
                    final Rect startBounds = new Rect();
                    mBridge.getBounds(rootTask, startBounds);
                    rootState.transitionFreeze(startBounds, surfaceInfo);
                }
                enterPinnedModeAndConfigureSurface(task, rootTask, surfaceInfo);
                final Object topActivity = mBridge.getTopRunningActivityForTask(rootTask);
                if (topActivity != null) {
                    TopActivityRecorder.getInstance().updateTopPinnedWindowActivity(topActivity);
                }
                mBridge.updateFocusedAppOnDefaultDisplay();
                PinnedWindowOverlayController.getInstance().setTask(rootTask);
                if (rootState != null) {
                    rootState.scheduleTransition();
                }
                return;
            }
            if (taskState != null) {
                taskState.prepareTransition();
            }
            mBridge.setWindowingMode(task, windowingMode);
        }

        if (rootTask != null) {
            final Rect bounds = new Rect();
            final TaskPopUpState rootState = TaskPopUpState.getOrCreate(mBridge, rootTask);
            final TaskWindowSurfaceInfo surfaceInfo =
                    rootState != null ? rootState.getSurfaceInfo() : null;
            if (surfaceInfo != null) {
                if (WindowConfiguration.isMiniExtWindowMode(windowingMode)) {
                    surfaceInfo.resetWindowBoundaryGap();
                } else {
                    surfaceInfo.resetWindowBoundaryGapToOrigin();
                }
            }
            final Object dcForBounds = mBridge.getDisplayContent(rootTask);
            final Rect displayBoundForSize = new Rect();
            if (dcForBounds != null) {
                mBridge.getDisplayBounds(dcForBounds, displayBoundForSize);
            }
            final int boundsDpi = surfaceInfo != null ? surfaceInfo.getDisplayDensityDpi()
                    : WindowResizingAlgorithm.DEFAULT_DENSITY_DPI;
            final Object topActForBounds = mBridge.getTopRunningActivityForTask(rootTask);
            final int reqOriForBounds = topActForBounds != null
                    ? mBridge.getRequestedConfigurationOrientation(topActForBounds)
                    : Configuration.ORIENTATION_UNDEFINED;
            mBridge.getBounds(rootTask, bounds);
            WindowResizingAlgorithm.getPopUpViewDefaultBounds(
                    bounds, displayBoundForSize, boundsDpi, reqOriForBounds);
            mBridge.setAlwaysOnTop(rootTask, true);
            mBridge.setBounds(rootTask, bounds);

            if (WindowConfiguration.isMiniExtWindowMode(windowingMode)) {
                DimmerWindow.getInstance().setTask(rootTask);
                final Object dc = mBridge.getDisplayContent(rootTask);
                if (dc != null && surfaceInfo != null) {
                    applyDefaultMiniGeometry(rootTask, dc, surfaceInfo);
                    surfaceInfo.setCornerRadius(surfaceInfo.getMiniWindowCornerRadius());
                    final SurfaceControl sc = mBridge.getSurfaceControl(rootTask);
                    if (sc != null && sc.isValid()) {
                        final Rect displayBound = new Rect();
                        mBridge.getDisplayBounds(dc, displayBound);
                        final Point windowPos = new Point();
                        final float scaleFactor =
                                WindowResizingAlgorithm.getPositionAndScaleFactorForTask(
                                        bounds, displayBound, surfaceInfo.getWindowCenterPosition(),
                                        surfaceInfo.getWindowSurfaceScale(), false,
                                        surfaceInfo.getDisplayDensityDpi(), windowPos);
                        surfaceInfo.setWindowSurfaceScaleFactor(scaleFactor);
                        final float realScale = surfaceInfo.getWindowSurfaceRealScale();
                        PopUpViewLogger.d(TAG, "Force update mini window surface: pos=" + windowPos
                                + " scale=" + realScale + " bounds=" + bounds);
                        try (SurfaceControl.Transaction t = mBridge.createTransaction()) {
                            t.setPosition(sc, windowPos.x, windowPos.y)
                                    .setWindowCrop(sc, bounds.width(), bounds.height())
                                    .setScale(sc, realScale, realScale)
                                    .setCornerRadius(sc, surfaceInfo.getCornerRadius())
                                    .setAlpha(sc, 1.0f)
                                    .show(sc)
                                    .apply();
                        }
                    }
                }
            } else if (WindowConfiguration.isPinnedExtWindowMode(windowingMode)) {
                DimmerWindow.getInstance().setTask(null);
                final Object topActivity = mBridge.getTopRunningActivityForTask(rootTask);
                if (topActivity != null) {
                    TopActivityRecorder.getInstance().updateTopPinnedWindowActivity(topActivity);
                }
                PinnedWindowOverlayController.getInstance().setTask(rootTask);
            }
        }
        if (taskState != null) {
            taskState.scheduleTransition();
        }
    }

    private void applyDefaultMiniGeometry(
            @NonNull Object rootTask, @NonNull Object dc, @NonNull TaskWindowSurfaceInfo info) {
        final Rect displayBound = new Rect();
        mBridge.getDisplayBounds(dc, displayBound);
        final Rect taskBounds = new Rect();
        mBridge.getBounds(rootTask, taskBounds);
        final int dpi = info.getDisplayDensityDpi();
        final Configuration cfg = mBridge.getConfiguration(rootTask);
        final int orientation =
                cfg != null ? cfg.orientation : Configuration.ORIENTATION_PORTRAIT;
        final float miniScale = WindowResizingAlgorithm.getDefaultMiniWindowScale(
                orientation, displayBound, taskBounds, dpi);
        final Point pos = new Point();
        WindowResizingAlgorithm.getDefaultMiniWindowCenter(
                displayBound, taskBounds, miniScale, dpi,
                info.getRememberedMiniCenter(displayBound), pos);
        info.resetWindowBoundaryGap();
        info.setWindowSurfaceScale(miniScale);
        info.setWindowCenterPosition(pos);
    }

    void exitMiniWindowingMode() {
        final Object task = DimmerWindow.getInstance().getTask();
        if (task != null) {
            // Gracefully dissolve Mini Window scrim & handles during the first ~35% of fullscreen
            // expansion so the app content expands cleanly without an abrupt chrome snap.
            DimmerWindow.getInstance().clearTaskWithFadeOut(DIMMER_FADE_OUT_FULLSCREEN_MS);
            TopActivityRecorder.getInstance().moveTopMiniToFull();
            setTryExitWindowingMode(true);
            tryExitPopUpView(task, false, true, true);
            setTryExitWindowingMode(false);
        }
    }

    void exitPinnedWindowingMode(@Nullable Object win) {
        if (mBridge == null || win == null) {
            return;
        }
        synchronized (mBridge.getGlobalLock()) {
            final Object task = mBridge.getTaskForWindowState(win);
            final Object rootTask = mBridge.getRootTask(task);
            if (rootTask == null
                    || !WindowConfiguration.isPinnedExtWindowMode(mBridge.getWindowingMode(rootTask))) {
                return;
            }
            PopUpViewLogger.d(TAG, "exitPinnedWindowingMode: task=" + task);
            TopActivityRecorder.getInstance().moveTopPinnedToFull();
            DimmerWindow.getInstance().setTask(null);
            setTryExitWindowingMode(true);
            tryExitPopUpView(rootTask, false, false, true);
            setTryExitWindowingMode(false);
        }
    }

    /**
     * Switches Pinned Pop-Up View back into Mini mode with seamless start-frame continuity and
     * delayed Mini chrome reveal (fading handles in during the latter ~45% of expansion).
     */
    void enterMiniWindowingModeFromPinned(@Nullable Object win) {
        if (mBridge == null || win == null) {
            return;
        }
        synchronized (mBridge.getGlobalLock()) {
            final Object task = mBridge.getTaskForWindowState(win);
            final Object rootTask = mBridge.getRootTask(task);
            if (rootTask == null
                    || !WindowConfiguration.isPinnedExtWindowMode(mBridge.getWindowingMode(rootTask))) {
                return;
            }
            PopUpViewLogger.d(TAG, "enterMiniWindowingModeFromPinned: task=" + task);
            final TaskPopUpState state = TaskPopUpState.getOrCreate(mBridge, rootTask);
            final TaskWindowSurfaceInfo surfaceInfo = state != null ? state.getSurfaceInfo() : null;
            if (surfaceInfo != null) {
                surfaceInfo.syncLiveAnimPositionIfNeeded();
                surfaceInfo.cancelPopUpViewAnimation();
            }

            final Object prevMiniTask =
                    TopActivityRecorder.getInstance().moveTopPinnedToMini(/* showDimmerNow= */ false);
            if (prevMiniTask != null) {
                moveActivityTaskToBack(prevMiniTask, MOVE_TO_BACK_NEW_MINI);
            }

            final Rect startBounds = surfaceInfo != null
                    ? surfaceInfo.getTaskSurfaceContentBounds()
                    : new Rect();
            if (startBounds.isEmpty()) {
                mBridge.getBounds(rootTask, startBounds);
            }
            if (state != null) {
                state.prepareTransition();
                state.setPreFreezedWindowingMode(mBridge.getWindowingMode(rootTask));
                state.transitionFreeze(startBounds, surfaceInfo);
            }
            final Object dc = mBridge.getDisplayContent(rootTask);
            if (dc != null && surfaceInfo != null) {
                applyDefaultMiniGeometry(rootTask, dc, surfaceInfo);
                surfaceInfo.setCornerRadius(surfaceInfo.getMiniWindowCornerRadius());
            }

            mBridge.setWindowingMode(rootTask, WINDOWING_MODE_MINI_WINDOW_EXT);
            mBridge.setFocusedTask(mBridge.getTaskId(rootTask));

            // Reveal dimmer scrim smoothly while delaying handle pills until the latter 45% of
            // expansion, after Mini geometry and windowing mode are already committed.
            DimmerWindow.getInstance().setTaskWithDelayedChrome(
                    rootTask, PINNED_TO_MINI_CHROME_DELAY_MS, PINNED_TO_MINI_CHROME_REVEAL_MS);

            if (state != null) {
                state.scheduleTransition();
            }
        }
    }

    void triggerVibrate() {
        mHandler.post(() -> {
            if (mVibrator != null) {
                VibrationEffect effect =
                        VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK);
                effect = effect.applyEffectStrength(VibrationEffect.EFFECT_STRENGTH_STRONG);
                mVibrator.vibrate(effect);
            }
        });
    }

    // ---- Transitions & Flags ----

    boolean isTryExitWindowingModeByDrag() {
        return mTryExitWindowingModeByDrag;
    }

    void setTryExitWindowingModeByDrag(boolean isExit) {
        if (mBridge != null && mBridge.isShellTransitionsEnabled() && !isExit) {
            return;
        }
        mTryExitWindowingModeByDrag = isExit;
    }

    boolean isTryExitWindowingMode() {
        return mTryExitWindowingMode;
    }

    void setTryExitWindowingMode(boolean isExit) {
        mTryExitWindowingMode = isExit;
    }

    boolean isLaunchPopUpViewFromRecents() {
        return mLaunchPopUpViewFromRecents;
    }

    boolean shouldInitializeChangeTransition(@NonNull Object task, int prevWinMode) {
        final TaskPopUpState state = TaskPopUpState.getOrCreate(mBridge, task);
        if (state == null) {
            return false;
        }
        state.setPreFreezedWindowingMode(prevWinMode);
        if (state.isSkipAnim()) {
            return false;
        }
        if (mTryExitWindowingModeByDrag && state.getSurfaceInfo() != null) {
            final TaskWindowSurfaceInfo frozenCopy =
                    new TaskWindowSurfaceInfo(state.getSurfaceInfo(), prevWinMode);
            mBridge.setTmpPrevBounds(task, frozenCopy.getTaskWindowSurfaceBounds());
        }
        return true;
    }

    boolean shouldStartChangeTransition(int prevWinMode, int newWinMode) {
        return WindowConfiguration.isMiniExtWindowMode(prevWinMode)
                        != WindowConfiguration.isMiniExtWindowMode(newWinMode)
                || WindowConfiguration.isPinnedExtWindowMode(prevWinMode)
                        != WindowConfiguration.isPinnedExtWindowMode(newWinMode);
    }

    void computeChangeFlags(
            int prevWindowingMode,
            int currentWindowingMode,
            boolean isKeyguardGoingAway,
            boolean isMoveTaskToBack,
            int initialFlags,
            @NonNull ChangeFlagsResult outResult) {
        int popUpFlags = 0;
        if (shouldStartChangeTransition(prevWindowingMode, currentWindowingMode)) {
            popUpFlags |= FLAG_SCHEDULE_POP_UP_VIEW;
            if (mLaunchPopUpViewFromRecents) {
                popUpFlags |= FLAG_LAUNCH_POP_UP_VIEW_FROM_RECENTS;
            }
            if (mTryExitWindowingModeByDrag) {
                popUpFlags |= FLAG_EXIT_POP_UP_VIEW_BY_DRAG;
            }
        }
        outResult.flags = initialFlags;
        outResult.popUpFlags = popUpFlags;
        outResult.shouldSkipTransition = WindowConfiguration.isPopUpWindowMode(currentWindowingMode)
                && (isKeyguardGoingAway || isMoveTaskToBack);
    }

    void onCalculateTransitionInfo(
            @NonNull List<Object> sortedTargetContainers,
            @NonNull int[] sortedTargetStartRotations,
            @NonNull List<Object> sortedTargetChangeInfos,
            @NonNull TransitionInfo out) {
        if (mBridge == null) {
            return;
        }
        boolean rotated = false;
        final int count = Math.min(sortedTargetContainers.size(), sortedTargetStartRotations.length);
        for (int i = 0; i < count; i++) {
            final Object container = sortedTargetContainers.get(i);
            if (mBridge.isDisplayContent(container)
                    && sortedTargetStartRotations[i] != mBridge.getContainerRotation(container)) {
                rotated = true;
                break;
            }
        }
        if (!rotated) {
            return;
        }
        PopUpViewLogger.d(TAG, "Abort pop-up view flags for display rotated");
        for (int i = 0; i < out.getChanges().size(); i++) {
            final Change change = out.getChanges().get(i);
            change.addPopUpViewFlags(FLAG_EXIT_POP_UP_VIEW_DISPLAY_ROTATION);
        }
    }

    void notifyFinishTransition() {
        mTryExitWindowingModeByDrag = false;
        mLaunchPopUpViewFromRecents = false;
    }

    // ---- Insets Adjustment (Cutout removal + IME inverse scaling) ----

    @NonNull
    InsetsState adjustInsetsForWindow(@Nullable Object target, @NonNull InsetsState state) {
        if (mBridge == null || target == null) {
            return state;
        }
        final Object ar = mBridge.getActivityRecordForWindowState(target);
        if (ar != null && WindowConfiguration.isPopUpWindowMode(mBridge.getWindowingMode(ar))) {
            final InsetsState adjusted = new InsetsState(state);
            adjusted.removeSource(ID_DISPLAY_CUTOUT_LEFT);
            adjusted.removeSource(ID_DISPLAY_CUTOUT_TOP);
            adjusted.removeSource(ID_DISPLAY_CUTOUT_RIGHT);
            adjusted.removeSource(ID_DISPLAY_CUTOUT_BOTTOM);
            handleImeInsetsForPopUpView(target, adjusted);
            return adjusted;
        }
        return state;
    }

    private void handleImeInsetsForPopUpView(@NonNull Object target, @NonNull InsetsState state) {
        final InsetsSource imeSource = state.peekSource(InsetsSource.ID_IME);
        if (imeSource == null) {
            return;
        }
        final Object task = mBridge.getTaskForWindowState(target);
        final Object rootTask = mBridge.getRootTask(task);
        final TaskPopUpState popUpState = TaskPopUpState.get(mBridge, rootTask);
        final TaskWindowSurfaceInfo windowInfo =
                popUpState != null ? popUpState.getSurfaceInfo() : null;
        final InsetsSource newImeSource = new InsetsSource(imeSource);
        if (windowInfo != null) {
            final Rect imeFrame = newImeSource.getFrame();
            if (newImeSource.isVisible() && imeFrame != null && !imeFrame.isEmpty()) {
                windowInfo.applyPadImeLiftIfNeeded(imeFrame.top);
            } else if (!newImeSource.isVisible()) {
                windowInfo.clearImeOffsetIfNeeded();
            }
            final Rect displayFrame = new Rect();
            mBridge.getWindowDisplayFrame(target, displayFrame);
            final Rect displayRect = windowInfo.getTaskWindowSurfaceBounds();
            final Rect frame = newImeSource.getFrame();
            final Rect visibleFrame = newImeSource.getVisibleFrame();
            final float scale = windowInfo.getWindowSurfaceRealScale();
            if (scale > 0f) {
                if (frame != null && !frame.isEmpty()) {
                    final int frameHeight = Math.max(0, displayRect.bottom - frame.top);
                    newImeSource.setFrame(
                            displayFrame.left,
                            displayFrame.bottom - Math.round(frameHeight / scale),
                            displayFrame.right,
                            displayFrame.bottom);
                }
                if (visibleFrame != null && !visibleFrame.isEmpty()) {
                    final int vfHeight = Math.max(0, displayRect.bottom - visibleFrame.top);
                    newImeSource.setVisibleFrame(new Rect(
                            displayFrame.left,
                            displayFrame.bottom - Math.round(vfHeight / scale),
                            displayFrame.right,
                            displayFrame.bottom));
                }
            }
        } else {
            newImeSource.setVisible(false);
            newImeSource.setFrame(0, 0, 0, 0);
        }
        state.addSource(newImeSource);
    }

    // ---- Activity Start & Launch Params ----

    boolean computeLaunchParams(
            int paramsWindowingMode, @Nullable ActivityOptions options, @Nullable Object task) {
        return !WindowConfiguration.isPinnedExtWindowMode(paramsWindowingMode)
                && tryExitPinnedWindow(task, options, false);
    }

    void computeBeforeExecuteRequest(@NonNull ActivityStartRequestData req) {
        final boolean isPopUp = req.hasOptions
                && WindowConfiguration.isPopUpWindowMode(req.launchWindowingMode);
        if (!FEATURE_SUPPORTED) {
            if (isPopUp) {
                req.overrideLaunchWindowingMode = true;
                req.newLaunchWindowingMode = WINDOWING_MODE_UNDEFINED;
            }
            return;
        }

        PopUpViewLogger.d(TAG, "computeBeforeExecuteRequest, caller=" + req.callingPackage
                + ", intent=" + req.intent);

        if (req.intent == null || (req.intent.getFlags() & Intent.FLAG_ACTIVITY_CLEAR_TASK) != 0) {
            return;
        }

        final String callerPackage = req.callingPackage;
        final ComponentName component = req.intent.getComponent();
        final String targetPackage = component != null ? component.getPackageName() : "";

        final String currentTopFullscreenPackage =
                TopActivityRecorder.getInstance().getTopFullscreenPackage();
        final String currentTopMiniPackage =
                TopActivityRecorder.getInstance().getTopMiniWindowPackage();
        final String currentTopPinnedPackage =
                TopActivityRecorder.getInstance().getTopPinnedWindowPackage();

        if (!TextUtils.isEmpty(targetPackage)
                && isPopUp
                && !req.isFromNotification
                && (targetPackage.equals(currentTopFullscreenPackage)
                        || targetPackage.equals(currentTopMiniPackage)
                        || targetPackage.equals(currentTopPinnedPackage))) {
            PopUpViewLogger.d(TAG, "computeBeforeExecuteRequest, skip: " + targetPackage
                    + " already visible, refusing to open itself in pop-up");
            req.overrideLaunchWindowingMode = true;
            req.newLaunchWindowingMode = WINDOWING_MODE_UNDEFINED;
            return;
        }

        if (req.hasOptions && req.isFromNotification
                && WindowConfiguration.isMiniExtWindowMode(req.launchWindowingMode)) {
            if (currentTopMiniPackage.equals(targetPackage)) {
                return;
            }
            if (currentTopFullscreenPackage.equals(targetPackage)
                    || currentTopPinnedPackage.equals(targetPackage)) {
                req.overrideLaunchWindowingMode = true;
                req.newLaunchWindowingMode = WINDOWING_MODE_UNDEFINED;
                return;
            }
            if (PopUpSettingsConfig.getInstance().inNotificationBlacklist(targetPackage)) {
                PopUpViewLogger.d(TAG,
                        "computeBeforeExecuteRequest, skip: in Notification target blacklist");
                req.overrideLaunchWindowingMode = true;
                req.newLaunchWindowingMode = WINDOWING_MODE_FULLSCREEN;
                return;
            }
            PopUpViewLogger.d(TAG, "computeBeforeExecuteRequest, configure: enter Notification");
            return;
        }

        if (!TextUtils.isEmpty(currentTopMiniPackage)
                && currentTopMiniPackage.equals(callerPackage)) {
            if (!TextUtils.isEmpty(targetPackage) && targetPackage.equals(callerPackage)) {
                PopUpViewLogger.d(TAG, "computeBeforeExecuteRequest, skip: in-mini caller "
                        + callerPackage + " launching itself");
                if (isPopUp) {
                    req.overrideLaunchWindowingMode = true;
                    req.newLaunchWindowingMode = WINDOWING_MODE_UNDEFINED;
                }
                return;
            }
            PopUpViewLogger.d(TAG,
                    "computeBeforeExecuteRequest, configure: starting outside activity from mini");
            req.createOptionsIfNull = true;
            req.overrideLaunchWindowingMode = true;
            req.newLaunchWindowingMode = WINDOWING_MODE_MINI_WINDOW_EXT;
        }
    }

    // ---- Mini Window Input Focus & Back Navigation ----

    boolean shouldMiniWindowHandleInput() {
        final Object miniTask = DimmerWindow.getInstance().getTask();
        if (mBridge == null || miniTask == null
                || !WindowConfiguration.isMiniExtWindowMode(mBridge.getWindowingMode(miniTask))) {
            return false;
        }
        return mMiniWindowHasInputFocus;
    }

    @Nullable
    Object getTopFullscreenTaskBelowMini() {
        if (mBridge == null) {
            return null;
        }
        synchronized (mBridge.getGlobalLock()) {
            return TopActivityRecorder.getInstance().getTopFullscreenTask();
        }
    }

    private void setMiniWindowInputFocus(boolean hasFocus) {
        if (mMiniWindowHasInputFocus != hasFocus) {
            mMiniWindowHasInputFocus = hasFocus;
            PopUpViewLogger.d(TAG, "Mini window input focus changed: " + hasFocus);
            DimmerWindow.getInstance().notifyFocusChanged();
        }
    }

    private void setupMiniWindowPointerListener() {
        mMiniWindowPointerListener = event -> {
            if (event.getActionMasked() != MotionEvent.ACTION_DOWN || mBridge == null) {
                return;
            }
            final Object miniTask = DimmerWindow.getInstance().getTask();
            if (miniTask == null
                    || !WindowConfiguration.isMiniExtWindowMode(mBridge.getWindowingMode(miniTask))) {
                return;
            }
            final Object dc = mBridge.getDisplayContent(miniTask);
            if (dc == null) {
                return;
            }

            final int x = (int) event.getRawX();
            final int y = (int) event.getRawY();

            final int leftGestureInset = mBridge.getLeftGestureInset(dc);
            final int rightGestureInset = mBridge.getRightGestureInset(dc);
            final android.view.DisplayInfo dispInfo = mBridge.getDisplayInfo(dc);
            final int displayWidth = (dispInfo != null && dispInfo.logicalWidth > 0)
                    ? dispInfo.logicalWidth : mBridge.getBaseDisplayWidth(dc);
            if (x < leftGestureInset || x > (displayWidth - rightGestureInset)) {
                return;
            }
            if (mBridge.isNotificationShadeVisible(dc)) {
                return;
            }
            if (mBridge.isPointInSystemBars(dc, x, y)) {
                return;
            }

            final TaskPopUpState state = TaskPopUpState.get(mBridge, miniTask);
            final TaskWindowSurfaceInfo info = state != null ? state.getSurfaceInfo() : null;
            final Rect miniBounds = info != null ? info.getTaskWindowSurfaceBounds() : null;
            final boolean inMiniWindow = miniBounds != null && miniBounds.contains(x, y);
            DimmerWindow.getInstance().hideMenu();
            setMiniWindowInputFocus(inMiniWindow);
        };

        mBridge.registerPointerEventListener(mMiniWindowPointerListener, DEFAULT_DISPLAY);
        PopUpViewLogger.d(TAG, "Registered mini window pointer listener");
    }

    private static String reasonToString(int reason) {
        switch (reason) {
            case MOVE_TO_BACK_TOUCH_OUTSIDE:
                return "TOUCH_OUTSIDE";
            case MOVE_TO_BACK_FROM_LEAVE_BUTTON:
                return "FROM_LEAVE_BUTTON";
            case MOVE_TO_BACK_NEW_MINI:
                return "NEW_MINI";
            case MOVE_TO_BACK_NEW_PIN:
                return "NEW_PIN";
            case MOVE_TO_BACK_NON_USER:
                return "NON_USER";
            default:
                return "UNKNOWN";
        }
    }
}
