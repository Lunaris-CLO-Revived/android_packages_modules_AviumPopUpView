/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import android.annotation.Nullable;
import android.app.ActivityThread;
import android.app.WindowConfiguration;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Message;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.IWindow;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;

import com.android.server.wm.PopUpViewManagerInternal;
import com.android.server.wm.PopUpViewWmBridge;

/**
 * Manages the touch overlay window and top dismiss-zone hint for the active Pinned Pop-Up View.
 */
final class PinnedWindowOverlayController {

    private static final String TAG = "PinnedWindowOverlayController";
    static final String WIN_TITLE = "PinnedWindowOverlayView";

    private static final int MSG_ADD_OVERLAY_WINDOW = 0;
    private static final int MSG_UPDATE_OVERLAY_WINDOW = 1;
    private static final int MSG_HIDE_OVERLAY_WINDOW = 2;
    private static final int MSG_REMOVE_OVERLAY_WINDOW = 3;
    private static final int MSG_SHOW_DISMISS_VIEW = 4;
    private static final int MSG_HIDE_DISMISS_VIEW = 5;
    private static final int MSG_UPDATE_OVERLAY_POSITION = 6;

    private final Rect mBound = new Rect();
    private final Rect mRemoveBound = new Rect();
    private final float[] mVels = new float[2];

    private final H mHandler;
    private final HandlerThread mHandlerThread;

    private GestureDetector mGestureDetector;
    private LayoutParams mParams;

    private int mDragSlop;
    private boolean mCheckForDragging;
    private boolean mDragging = false;
    private boolean mSuppressMouseRightClick = false;
    private boolean mIsTouchInWindow = false;
    private int mTouchDownX;
    private int mTouchDownY;

    private VelocityTracker mVelocityTracker;
    private PinnedWindowOverlayView mView;
    private WindowManager mWindowManager;
    private PopUpViewWmBridge mBridge;
    private Context mContext;

    @Nullable private Object mTask;
    @Nullable private TaskWindowSurfaceInfo mTaskWindowSurfaceInfo;
    private PinnedWindowDismissView mDismissView;
    private boolean mIsInRemoveBound = false;
    private boolean mIsDockedToEdge = false;
    private volatile int mOverlayGeneration;

    private static final class OverlayPosition {
        int generation;
        int left;
        int top;
        int taskWidth;
        int taskHeight;
        float scale;
    }

    private static final class InstanceHolder {
        private static final PinnedWindowOverlayController INSTANCE =
                new PinnedWindowOverlayController();
    }

    private final class H extends Handler {
        H(Looper looper) {
            super(looper);
        }

        @Override
        public void handleMessage(Message msg) {
            switch (msg.what) {
                case MSG_ADD_OVERLAY_WINDOW:
                    PopUpViewLogger.d(TAG, "updateWindowState: handle add");
                    addView();
                    break;
                case MSG_UPDATE_OVERLAY_WINDOW:
                    updateView();
                    break;
                case MSG_HIDE_OVERLAY_WINDOW:
                    PopUpViewLogger.d(TAG, "hide overlay window view");
                    if (mView != null) {
                        mView.setVisibility(View.GONE);
                    }
                    break;
                case MSG_REMOVE_OVERLAY_WINDOW:
                    PopUpViewLogger.d(TAG, "remove overlay window view");
                    removeOverlayViewInternal();
                    break;
                case MSG_SHOW_DISMISS_VIEW:
                    showDismissViewInternal();
                    break;
                case MSG_HIDE_DISMISS_VIEW:
                    hideDismissViewInternal(msg.arg1 == 1);
                    break;
                case MSG_UPDATE_OVERLAY_POSITION:
                    updateOverlayPositionInternal((OverlayPosition) msg.obj);
                    break;
            }
        }
    }

    static PinnedWindowOverlayController getInstance() {
        return InstanceHolder.INSTANCE;
    }

    private PinnedWindowOverlayController() {
        mHandlerThread = new HandlerThread("PinnedWindowOverlayHandler");
        mHandlerThread.start();
        mHandler = new H(mHandlerThread.getLooper());
        mContext = ActivityThread.currentActivityThread().getSystemUiContext();
    }

    void init(Context context, PopUpViewWmBridge bridge) {
        if (mContext == null && context != null) {
            mContext = context;
        }
        mBridge = bridge;
        mWindowManager = mContext.getSystemService(WindowManager.class);
        mDragSlop = ViewConfiguration.get(mContext).getScaledTouchSlop();
    }

    void systemReady() {
        mHandler.post(() -> {
            mGestureDetector = new GestureDetector(mContext,
                    new GestureDetector.SimpleOnGestureListener() {
                        @Override
                        public void onLongPress(MotionEvent event) {
                            if (!mDragging && !mIsDockedToEdge && mView != null) {
                                PopUpWindowController.getInstance().triggerVibrate();
                                mView.toggleMenu();
                            }
                        }

                        @Override
                        public boolean onSingleTapConfirmed(MotionEvent event) {
                            PopUpViewLogger.d(TAG, "onSingleTapConfirmed: event=" + event);
                            enterMiniWindowingMode();
                            return true;
                        }

                        @Override
                        public boolean onDoubleTap(MotionEvent event) {
                            PopUpViewLogger.d(TAG, "onDoubleTap: event=" + event);
                            exitPinnedWindowingMode();
                            return true;
                        }
                    });
        });
    }

    @Nullable
    Object getTask() {
        return mTask;
    }

    void setTask(@Nullable Object task) {
        PopUpViewLogger.d(TAG, "setTask: " + (task != null ? task : "null"));
        if (mTask == task) {
            return;
        }
        mOverlayGeneration++;
        mHandler.removeMessages(MSG_UPDATE_OVERLAY_POSITION);
        if (task == null && mTask != null) {
            mHandler.removeMessages(MSG_ADD_OVERLAY_WINDOW);
            mHandler.removeMessages(MSG_UPDATE_OVERLAY_WINDOW);
            mHandler.removeMessages(MSG_HIDE_OVERLAY_WINDOW);
            mHandler.sendEmptyMessage(MSG_REMOVE_OVERLAY_WINDOW);
            hideDismissView(false);
        } else if (task != null) {
            mHandler.removeMessages(MSG_REMOVE_OVERLAY_WINDOW);
            mHandler.removeMessages(MSG_HIDE_OVERLAY_WINDOW);
        }
        mTask = task;
        mTaskWindowSurfaceInfo = getTaskWindowSurfaceInfo();
        mBound.setEmpty();
        mIsDockedToEdge = false;
        mSuppressMouseRightClick = false;
        updateWindowState(mTask != null);
    }

    void show(Object task) {
        setTask(task);
    }

    void hide() {
        setTask(null);
    }

    boolean onTouchEvent(MotionEvent event) {
        final int x = (int) event.getX();
        final int y = (int) event.getY();
        final boolean fromMouse =
                event.getToolType(event.getActionIndex()) == MotionEvent.TOOL_TYPE_MOUSE;
        final int actionMasked = event.getActionMasked();

        if (mIsDockedToEdge && mTaskWindowSurfaceInfo != null) {
            if (actionMasked == MotionEvent.ACTION_UP) {
                mTaskWindowSurfaceInfo.restoreFromDocked();
            }
            return true;
        }

        if (actionMasked == MotionEvent.ACTION_DOWN) {
            final boolean isSecondaryMouseClick = fromMouse
                    && ((event.getButtonState() & MotionEvent.BUTTON_SECONDARY) != 0
                            || event.getActionButton() == MotionEvent.BUTTON_SECONDARY);
            if (isSecondaryMouseClick) {
                mSuppressMouseRightClick = true;
                mCheckForDragging = false;
                if (mView != null) {
                    mView.toggleMenu();
                }
                return true;
            }
            mSuppressMouseRightClick = false;
        } else if (mSuppressMouseRightClick && actionMasked != MotionEvent.ACTION_OUTSIDE) {
            if (actionMasked == MotionEvent.ACTION_UP
                    || actionMasked == MotionEvent.ACTION_CANCEL) {
                mSuppressMouseRightClick = false;
            }
            return true;
        }

        if (mGestureDetector != null) {
            mGestureDetector.onTouchEvent(event);
        }

        switch (actionMasked) {
            case MotionEvent.ACTION_DOWN:
                PopUpViewLogger.d(TAG, "onTouchEvent: Down: " + event);
                mCheckForDragging = true;
                mTouchDownX = x;
                mTouchDownY = y;
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (mDragging) {
                    boolean dismissed = false;
                    if (actionMasked == MotionEvent.ACTION_UP && mBridge != null) {
                        final IWindow window = getIWindow();
                        if (window != null) {
                            if (mIsInRemoveBound) {
                                dismissed = true;
                                hideDismissView(true);
                                moveActivityTaskToBack();
                            } else {
                                finishTaskPositioning();
                            }
                        }
                    }
                    mDragging = false;
                    if (!dismissed) {
                        hideDismissView(false);
                    }
                }
                mCheckForDragging = false;
                mIsInRemoveBound = false;
                return true;

            case MotionEvent.ACTION_MOVE:
                if (!mDragging && mCheckForDragging && passedSlop(x, y)) {
                    mCheckForDragging = false;
                    mDragging = true;
                    if (mView != null) {
                        mView.hideMenu();
                    }
                    if (mBridge != null && getIWindow() != null) {
                        startMovingTask(event.getRawX(), event.getRawY());
                    }
                    if (mTaskWindowSurfaceInfo != null) {
                        mTaskWindowSurfaceInfo.cancelPopUpViewAnimation();
                    }
                    showDismissView();
                }
                if (mDragging) {
                    updateMovingTask(event.getRawX(), event.getRawY());
                    checkRemoveBound(event.getRawX(), event.getRawY());
                }
                if (mTask != null && mBridge != null) {
                    synchronized (mBridge.getGlobalLock()) {
                        if (WindowConfiguration.isPinnedExtWindowMode(
                                mBridge.getWindowingMode(mTask))
                                && mBridge.hasSurfaceAnimationLeash(mTask)) {
                            mBridge.cancelAnimation(mTask);
                        }
                    }
                }
                return true;

            case MotionEvent.ACTION_OUTSIDE:
                if (mView != null) {
                    mHandler.post(() -> {
                        if (mView != null) {
                            mView.hideMenu();
                        }
                    });
                }
                return true;
        }
        return true;
    }

    private void startMovingTask(float rawX, float rawY) {
        try {
            PopUpWindowController.getInstance().startMovingTask(mTask, rawX, rawY);
        } catch (Exception e) {
            PopUpViewLogger.e(TAG, "startMovingTask failed", e);
        }
    }

    private void finishTaskPositioning() {
        try {
            PopUpWindowController.getInstance().finishMovingTask(mTask);
        } catch (Exception e) {
            PopUpViewLogger.e(TAG, "finishTaskPositioning failed", e);
        }
    }

    private void updateMovingTask(float rawX, float rawY) {
        try {
            PopUpWindowController.getInstance().updateMovingTask(mTask, rawX, rawY);
        } catch (Exception e) {
            PopUpViewLogger.e(TAG, "updateMovingTask failed", e);
        }
    }

    void updateWindowState(boolean show) {
        if (show && mView == null) {
            mHandler.sendEmptyMessage(MSG_ADD_OVERLAY_WINDOW);
        } else if (!show) {
            mHandler.sendEmptyMessage(MSG_HIDE_OVERLAY_WINDOW);
        } else {
            mHandler.sendEmptyMessage(MSG_UPDATE_OVERLAY_WINDOW);
        }
    }

    @Nullable
    private TaskWindowSurfaceInfo getTaskWindowSurfaceInfo() {
        if (mTask == null || mBridge == null) {
            return null;
        }
        final TaskPopUpState state = TaskPopUpState.getOrCreate(mBridge, mTask);
        return state != null ? state.getSurfaceInfo() : null;
    }

    private void addView() {
        if (mContext == null) {
            return;
        }
        if (mTaskWindowSurfaceInfo != null && mView == null) {
            final PinnedWindowOverlayView view = new PinnedWindowOverlayView(mContext);
            view.setController(this);
            view.setTask(mTask);
            final Rect taskBound = mTaskWindowSurfaceInfo.getTaskWindowSurfaceBounds();
            setUpWindow(view, taskBound);
            mView = view;
            mBound.set(taskBound);
        }
        if (mView != null) {
            mView.setVisibility(View.VISIBLE);
        }
    }

    private void setUpWindow(PinnedWindowOverlayView view, Rect taskBound) {
        final LayoutParams params = new LayoutParams();
        params.type = LayoutParams.TYPE_APPLICATION_OVERLAY;
        params.format = PixelFormat.RGBA_8888;
        params.flags = LayoutParams.FLAG_NOT_FOCUSABLE
                | LayoutParams.FLAG_NOT_TOUCH_MODAL
                | LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                | LayoutParams.FLAG_SHOW_WHEN_LOCKED;
        params.privateFlags = LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS
                | LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY;
        params.layoutInDisplayCutoutMode =
                LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        params.setFitInsetsTypes(0);
        params.gravity = Gravity.LEFT | Gravity.TOP;
        params.setTitle(WIN_TITLE);

        if (mWindowManager != null) {
            params.x = taskBound.left;
            params.y = taskBound.top;
            params.width = Math.max(1, taskBound.width());
            params.height = Math.max(1, taskBound.height());
            PopUpViewLogger.d(TAG, "addView: bound=" + taskBound);
            try {
                mWindowManager.addView(view, params);
                mParams = params;
                final WindowInsetsController insetsController = view.getWindowInsetsController();
                if (insetsController != null) {
                    insetsController.hide(WindowInsets.Type.statusBars());
                    insetsController.hide(WindowInsets.Type.navigationBars());
                }
            } catch (Exception e) {
                PopUpViewLogger.e(TAG, "setUpWindow addView failed", e);
            }
        }
    }

    private void updateView() {
        if (mTaskWindowSurfaceInfo == null || mParams == null) {
            return;
        }
        if (mView != null) {
            mView.setTask(mTask);
        }
        final Rect taskBound = mTaskWindowSurfaceInfo.getTaskWindowSurfaceBounds();
        if (mView != null && mView.isAttachedToWindow() && !mBound.equals(taskBound)
                && mWindowManager != null) {
            mBound.set(taskBound);
            mParams.x = taskBound.left;
            mParams.y = taskBound.top;
            mParams.width = Math.max(1, taskBound.width());
            mParams.height = Math.max(1, taskBound.height());
            try {
                mWindowManager.updateViewLayout(mView, mParams);
            } catch (Exception e) {
                PopUpViewLogger.w(TAG, "updateView failed", e);
            }
        }
        if (mView != null) {
            mView.setVisibility(View.VISIBLE);
        }
    }

    private void removeOverlayViewInternal() {
        final View view = mView;
        mView = null;
        mParams = null;
        mHandler.removeMessages(MSG_UPDATE_OVERLAY_POSITION);
        if (view != null && mWindowManager != null) {
            try {
                mWindowManager.removeViewImmediate(view);
            } catch (Exception e) {
                PopUpViewLogger.w(TAG, "removeOverlayViewInternal failed", e);
            }
        }
        mBound.setEmpty();
    }

    void updateOverlayPosition(int left, int top, int taskWidth, int taskHeight, float scale) {
        if (mTask == null) {
            return;
        }
        final OverlayPosition position = new OverlayPosition();
        position.generation = mOverlayGeneration;
        position.left = left;
        position.top = top;
        position.taskWidth = taskWidth;
        position.taskHeight = taskHeight;
        position.scale = scale;
        mHandler.removeMessages(MSG_UPDATE_OVERLAY_POSITION);
        mHandler.obtainMessage(MSG_UPDATE_OVERLAY_POSITION, position).sendToTarget();
    }

    private void updateOverlayPositionInternal(OverlayPosition position) {
        if (position == null || position.generation != mOverlayGeneration
                || mView == null || mParams == null || mWindowManager == null
                || !mView.isAttachedToWindow()) {
            return;
        }
        final int newWidth = Math.max(1, (int) (position.taskWidth * position.scale));
        final int newHeight = Math.max(1, (int) (position.taskHeight * position.scale));
        mParams.x = position.left;
        mParams.y = position.top;
        mParams.width = newWidth;
        mParams.height = newHeight;
        mBound.set(position.left, position.top,
                position.left + newWidth, position.top + newHeight);
        try {
            mWindowManager.updateViewLayout(mView, mParams);
        } catch (Exception e) {
            PopUpViewLogger.w(TAG, "updateOverlayPosition failed", e);
        }
    }

    @Nullable
    private IWindow getIWindow() {
        if (mBridge == null || mTask == null) {
            return null;
        }
        synchronized (mBridge.getGlobalLock()) {
            final Object mainWin = mBridge.getTopVisibleAppMainWindow(mTask);
            return mBridge.getIWindow(mainWin);
        }
    }

    private void exitPinnedWindowingMode() {
        if (mTask != null && mBridge != null) {
            final Object mainWin;
            synchronized (mBridge.getGlobalLock()) {
                mainWin = mBridge.getTopVisibleAppMainWindow(mTask);
            }
            PopUpWindowController.getInstance().exitPinnedWindowingMode(mainWin);
        }
    }

    private void enterMiniWindowingMode() {
        if (mTask != null && mBridge != null) {
            final Object mainWin;
            synchronized (mBridge.getGlobalLock()) {
                mainWin = mBridge.getTopVisibleAppMainWindow(mTask);
            }
            PopUpWindowController.getInstance().enterMiniWindowingModeFromPinned(mainWin);
        }
    }

    float[] computeCurrentVelocity() {
        synchronized (this) {
            if (mVelocityTracker != null && mIsTouchInWindow && mBridge != null) {
                mVelocityTracker.computeCurrentVelocity(1000,
                        ViewConfiguration.get(mBridge.getContext())
                                .getScaledMaximumFlingVelocity());
                mVels[0] = mVelocityTracker.getXVelocity();
                mVels[1] = mVelocityTracker.getYVelocity();
            }
            mIsTouchInWindow = false;
        }
        return mVels;
    }

    private boolean passedSlop(int x, int y) {
        return Math.abs(x - mTouchDownX) > mDragSlop || Math.abs(y - mTouchDownY) > mDragSlop;
    }

    boolean isOverlayViewShowing() {
        return mView != null && mView.getVisibility() == View.VISIBLE;
    }

    void setRemoveBound(Rect rect) {
        mRemoveBound.set(rect);
    }

    void setDockedState(boolean docked) {
        mIsDockedToEdge = docked;
    }

    void showDismissView() {
        mHandler.sendEmptyMessage(MSG_SHOW_DISMISS_VIEW);
    }

    void hideDismissView(boolean isDismiss) {
        final Message msg = mHandler.obtainMessage(MSG_HIDE_DISMISS_VIEW);
        msg.arg1 = isDismiss ? 1 : 0;
        mHandler.sendMessage(msg);
    }

    private void showDismissViewInternal() {
        if (mDismissView == null && mContext != null) {
            mDismissView = new PinnedWindowDismissView(mContext);
        }
        if (mDismissView != null) {
            mDismissView.showOnScreen(mHandlerThread.getLooper());
        }
    }

    private void hideDismissViewInternal(boolean isDismiss) {
        if (mDismissView != null) {
            mDismissView.hideOnScreen(isDismiss);
        }
    }

    private void checkRemoveBound(float x, float y) {
        if (mDismissView != null) {
            final boolean inThreshold = mDismissView.isInRemoveThreshold(x, y);
            mDismissView.setButtonSelected(inThreshold);
            mIsInRemoveBound = inThreshold;
        }
    }

    private void moveActivityTaskToBack() {
        if (mTask != null) {
            PopUpWindowController.getInstance().moveActivityTaskToBack(
                    mTask, PopUpViewManagerInternal.MOVE_TO_BACK_FROM_LEAVE_BUTTON);
        }
    }
}
