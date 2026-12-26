/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import android.annotation.Nullable;
import android.app.ActivityManager;
import android.app.ActivityThread;
import android.app.WindowConfiguration;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Message;
import android.os.UserHandle;
import android.text.TextUtils;
import android.util.TypedValue;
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

import com.android.internal.os.BackgroundThread;
import com.android.server.wm.PopUpViewManagerInternal;
import com.android.server.wm.PopUpViewWmBridge;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages the touch overlay window, top dismiss-zone hint, and edge-docked Material 3 pill tab
 * for the active Pinned Pop-Up View.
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
    private static final int MSG_ENTER_DOCKED_PILL = 7;
    private static final int MSG_EXIT_DOCKED_PILL = 8;

    private static final float PULL_OUT_TRIGGER_DP = 24f;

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

    // Interactive docked-pill touch tracking
    private boolean mDockedTouchActive = false;
    private boolean mDockedVerticalDrag = false;
    private boolean mDockedPullTriggered = false;
    private float mDockedDownRawX;
    private float mDockedDownRawY;
    private int mDockedStartOverlayY;

    private VelocityTracker mVelocityTracker;
    private PinnedWindowOverlayView mView;
    private WindowManager mWindowManager;
    private PopUpViewWmBridge mBridge;
    private Context mContext;

    @Nullable private Object mTask;
    @Nullable private TaskWindowSurfaceInfo mTaskWindowSurfaceInfo;
    private PinnedWindowDismissView mDismissView;
    private boolean mIsInRemoveBound = false;
    private volatile boolean mIsDockedToEdge = false;
    private volatile boolean mIsDockedLeft = true;
    private volatile int mOverlayGeneration;
    private final AtomicInteger mDockIconLoadGen = new AtomicInteger(0);

    private static final class OverlayPosition {
        int generation;
        int left;
        int top;
        int taskWidth;
        int taskHeight;
        float scale;
        boolean forDockedPill;
    }

    private static final class DockedPillSpec {
        int generation;
        boolean isLeft;
        int overlayX;
        int overlayY;
        int overlayW;
        int overlayH;
        int pillW;
        int pillH;
        int shadowPad;
        int cornerRadius;
        int iconSize;
        boolean animate;
    }

    private static final class ExitDockedSpec {
        int generation;
        boolean animate;
        int targetLeft;
        int targetTop;
        int targetTaskW;
        int targetTaskH;
        float targetScale;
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
                        mView.hideEdgeDockPill(false, null);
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
                case MSG_ENTER_DOCKED_PILL:
                    enterDockedPillInternal((DockedPillSpec) msg.obj);
                    break;
                case MSG_EXIT_DOCKED_PILL:
                    exitDockedPillInternal((ExitDockedSpec) msg.obj);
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
        if (mTask == task && (task != null || mView == null)) {
            return;
        }
        mOverlayGeneration++;
        mHandler.removeMessages(MSG_UPDATE_OVERLAY_POSITION);
        mHandler.removeMessages(MSG_ENTER_DOCKED_PILL);
        mHandler.removeMessages(MSG_EXIT_DOCKED_PILL);
        if (task == null) {
            mHandler.removeMessages(MSG_ADD_OVERLAY_WINDOW);
            mHandler.removeMessages(MSG_UPDATE_OVERLAY_WINDOW);
            mHandler.removeMessages(MSG_HIDE_OVERLAY_WINDOW);
            mHandler.sendEmptyMessage(MSG_REMOVE_OVERLAY_WINDOW);
            hideDismissView(false);
        } else {
            mHandler.removeMessages(MSG_REMOVE_OVERLAY_WINDOW);
            mHandler.removeMessages(MSG_HIDE_OVERLAY_WINDOW);
        }
        mTask = task;
        mTaskWindowSurfaceInfo = getTaskWindowSurfaceInfo();
        mBound.setEmpty();
        mIsDockedToEdge = false;
        mSuppressMouseRightClick = false;
        mDockedTouchActive = false;
        mDockedVerticalDrag = false;
        mDockedPullTriggered = false;
        mDockIconLoadGen.incrementAndGet();
        if (task != null) {
            updateWindowState(true);
        }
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
            return handleDockedPillTouch(event);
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

        if (mGestureDetector != null && !mDragging && !mIsInRemoveBound) {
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
                        checkRemoveBound(event.getRawX(), event.getRawY());
                        final IWindow window = getIWindow();
                        if (window != null) {
                            if (mIsInRemoveBound) {
                                dismissed = true;
                                moveActivityTaskToBack();
                                mHandler.removeMessages(MSG_HIDE_DISMISS_VIEW);
                                hideDismissView(true);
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

    /**
     * Handles rich interactive gestures on the edge-docked pill:
     * <ul>
     *   <li>Press down: tactile spring press + inward peek.</li>
     *   <li>Horizontal pull toward center: interactive rubber-band stretch, triggering smooth
     *       spring un-tuck past {@code 24dp}.</li>
     *   <li>Vertical drag along bezel: slides the docked pill smoothly up/down and persists the
     *       vertical position ratio.</li>
     *   <li>Tap release: crisp spring un-tuck restoring the Pinned window.</li>
     * </ul>
     */
    private boolean handleDockedPillTouch(MotionEvent event) {
        final EdgeDockPillView pill = mView != null ? mView.getEdgeDockPillView() : null;
        final float pullTriggerPx = mContext != null
                ? TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, PULL_OUT_TRIGGER_DP,
                        mContext.getResources().getDisplayMetrics())
                : 64f;

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mDockedTouchActive = true;
                mDockedVerticalDrag = false;
                mDockedPullTriggered = false;
                mDockedDownRawX = event.getRawX();
                mDockedDownRawY = event.getRawY();
                mDockedStartOverlayY = mParams != null ? mParams.y : 0;
                if (pill != null) {
                    pill.setPressedState(true);
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                if (!mDockedTouchActive || mDockedPullTriggered) {
                    return true;
                }
                final float dx = event.getRawX() - mDockedDownRawX;
                final float dy = event.getRawY() - mDockedDownRawY;
                final float inwardDx = mIsDockedLeft ? dx : -dx;

                if (!mDockedVerticalDrag && Math.abs(dy) > mDragSlop
                        && Math.abs(dy) > Math.abs(dx) * 1.3f) {
                    mDockedVerticalDrag = true;
                    if (pill != null) {
                        pill.setInteractivePull(0f);
                    }
                }
                if (mDockedVerticalDrag) {
                    if (mTaskWindowSurfaceInfo != null && mBridge != null) {
                        synchronized (mBridge.getGlobalLock()) {
                            mTaskWindowSurfaceInfo.updateDockedVerticalPosition(
                                    mDockedStartOverlayY + Math.round(dy));
                        }
                    }
                    return true;
                }
                if (inwardDx > 0f && pill != null) {
                    pill.setInteractivePull(inwardDx * 0.55f);
                }
                if (inwardDx >= pullTriggerPx) {
                    mDockedPullTriggered = true;
                    mDockedTouchActive = false;
                    if (pill != null) {
                        pill.setPressedState(false);
                    }
                    PopUpWindowController.getInstance().triggerVibrate();
                    restoreDockedTask();
                }
                return true;

            case MotionEvent.ACTION_UP:
                if (!mDockedTouchActive) {
                    return true;
                }
                mDockedTouchActive = false;
                if (pill != null) {
                    pill.setPressedState(false);
                    pill.resetInteractivePullAnimated();
                }
                if (!mDockedVerticalDrag && !mDockedPullTriggered) {
                    restoreDockedTask();
                }
                mDockedVerticalDrag = false;
                return true;

            case MotionEvent.ACTION_CANCEL:
                mDockedTouchActive = false;
                mDockedVerticalDrag = false;
                mDockedPullTriggered = false;
                if (pill != null) {
                    pill.setPressedState(false);
                    pill.resetInteractivePullAnimated();
                }
                return true;
        }
        return true;
    }

    private void restoreDockedTask() {
        final TaskWindowSurfaceInfo info = mTaskWindowSurfaceInfo;
        if (info == null || mBridge == null) {
            return;
        }
        synchronized (mBridge.getGlobalLock()) {
            info.restoreFromDocked();
        }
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
        if (mTask == null || mTaskWindowSurfaceInfo == null) {
            removeOverlayViewInternal();
            return;
        }
        if (mView == null) {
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
                | LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | LayoutParams.FLAG_LAYOUT_NO_LIMITS;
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
        if (mTask == null || mTaskWindowSurfaceInfo == null) {
            removeOverlayViewInternal();
            return;
        }
        if (mParams == null) {
            return;
        }
        if (mView != null) {
            mView.setTask(mTask);
        }
        if (mIsDockedToEdge) {
            if (mView != null) {
                mView.setVisibility(View.VISIBLE);
            }
            return;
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
        mHandler.removeMessages(MSG_ENTER_DOCKED_PILL);
        mHandler.removeMessages(MSG_EXIT_DOCKED_PILL);
        if (view != null && mWindowManager != null) {
            if (view instanceof PinnedWindowOverlayView) {
                ((PinnedWindowOverlayView) view).hideEdgeDockPill(false, null);
            }
            try {
                mWindowManager.removeViewImmediate(view);
            } catch (Exception e) {
                PopUpViewLogger.w(TAG, "removeOverlayViewInternal failed", e);
            }
        }
        mBound.setEmpty();
    }

    void updateOverlayPosition(int left, int top, int taskWidth, int taskHeight, float scale) {
        if (mTask == null || mIsDockedToEdge) {
            return;
        }
        sendOverlayPosition(left, top, taskWidth, taskHeight, scale, /* forDockedPill= */ false);
    }

    void updateDockedOverlayPosition(int left, int top, int width, int height) {
        if (mTask == null || !mIsDockedToEdge) {
            return;
        }
        sendOverlayPosition(left, top, width, height, 1.0f, /* forDockedPill= */ true);
    }

    private void sendOverlayPosition(int left, int top, int taskWidth, int taskHeight,
            float scale, boolean forDockedPill) {
        final OverlayPosition position = new OverlayPosition();
        position.generation = mOverlayGeneration;
        position.left = left;
        position.top = top;
        position.taskWidth = taskWidth;
        position.taskHeight = taskHeight;
        position.scale = scale;
        position.forDockedPill = forDockedPill;
        mHandler.removeMessages(MSG_UPDATE_OVERLAY_POSITION);
        mHandler.obtainMessage(MSG_UPDATE_OVERLAY_POSITION, position).sendToTarget();
    }

    private void updateOverlayPositionInternal(OverlayPosition position) {
        if (position == null || position.generation != mOverlayGeneration
                || mView == null || mParams == null || mWindowManager == null
                || !mView.isAttachedToWindow()) {
            return;
        }
        if (mIsDockedToEdge && !position.forDockedPill) {
            return;
        }
        if (!mIsDockedToEdge && position.forDockedPill) {
            return;
        }
        final int newWidth = Math.max(1, Math.round(position.taskWidth * position.scale));
        final int newHeight = Math.max(1, Math.round(position.taskHeight * position.scale));
        if (mParams.x == position.left && mParams.y == position.top
                && mParams.width == newWidth && mParams.height == newHeight) {
            return;
        }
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

    /**
     * Transitions the overlay into side-dock pill mode with Material 3 visuals and optional
     * spring tuck-in animation.
     */
    void enterDockedMode(boolean isLeft, int overlayX, int overlayY, int overlayW, int overlayH,
            int pillW, int pillH, int shadowPad, int cornerRadius, int iconSize,
            @Nullable String packageName, int userId, boolean animate) {
        if (mTask == null) {
            return;
        }
        mIsDockedToEdge = true;
        mIsDockedLeft = isLeft;
        final int overlayGen = mOverlayGeneration;
        final int iconGen = mDockIconLoadGen.incrementAndGet();
        final DockedPillSpec spec = new DockedPillSpec();
        spec.generation = overlayGen;
        spec.isLeft = isLeft;
        spec.overlayX = overlayX;
        spec.overlayY = overlayY;
        spec.overlayW = overlayW;
        spec.overlayH = overlayH;
        spec.pillW = pillW;
        spec.pillH = pillH;
        spec.shadowPad = shadowPad;
        spec.cornerRadius = cornerRadius;
        spec.iconSize = iconSize;
        spec.animate = animate;
        mHandler.removeMessages(MSG_UPDATE_OVERLAY_POSITION);
        mHandler.removeMessages(MSG_EXIT_DOCKED_PILL);
        mHandler.removeMessages(MSG_ENTER_DOCKED_PILL);
        mHandler.obtainMessage(MSG_ENTER_DOCKED_PILL, spec).sendToTarget();
        loadDockAppIconAsync(packageName, userId, overlayGen, iconGen);
    }

    private void loadDockAppIconAsync(@Nullable String packageName, int userId,
            int overlayGen, int iconGen) {
        if (TextUtils.isEmpty(packageName) || mContext == null) {
            return;
        }
        final Context baseContext = mContext;
        BackgroundThread.getHandler().post(() -> {
            if (overlayGen != mOverlayGeneration || iconGen != mDockIconLoadGen.get()
                    || !mIsDockedToEdge) {
                return;
            }
            Drawable loadedIcon = null;
            try {
                final int effectiveUserId = userId >= 0
                        ? userId
                        : ActivityManager.getCurrentUser();
                final Context userCtx = baseContext.createContextAsUser(
                        UserHandle.of(effectiveUserId), 0);
                final PackageManager pm = userCtx.getPackageManager();
                if (pm != null) {
                    loadedIcon = pm.getApplicationIcon(packageName);
                }
            } catch (Exception e) {
                try {
                    final PackageManager pm = baseContext.getPackageManager();
                    if (pm != null) {
                        loadedIcon = pm.getApplicationIcon(packageName);
                    }
                } catch (Exception fallbackEx) {
                    PopUpViewLogger.d(TAG, "loadDockAppIconAsync fallback: "
                            + fallbackEx.getMessage());
                }
            }
            if (loadedIcon == null || overlayGen != mOverlayGeneration
                    || iconGen != mDockIconLoadGen.get() || !mIsDockedToEdge) {
                return;
            }
            final Drawable iconToApply = loadedIcon;
            mHandler.post(() -> {
                if (overlayGen != mOverlayGeneration || iconGen != mDockIconLoadGen.get()
                        || !mIsDockedToEdge || mView == null) {
                    return;
                }
                final EdgeDockPillView pill = mView.getEdgeDockPillView();
                if (pill != null) {
                    pill.setAppIcon(iconToApply);
                }
            });
        });
    }

    private void enterDockedPillInternal(DockedPillSpec spec) {
        if (spec == null || spec.generation != mOverlayGeneration) {
            return;
        }
        if (mView == null) {
            addView();
        }
        if (mView == null || mParams == null || mWindowManager == null) {
            return;
        }
        mParams.x = spec.overlayX;
        mParams.y = spec.overlayY;
        mParams.width = Math.max(1, spec.overlayW);
        mParams.height = Math.max(1, spec.overlayH);
        mBound.set(spec.overlayX, spec.overlayY,
                spec.overlayX + mParams.width, spec.overlayY + mParams.height);
        try {
            mWindowManager.updateViewLayout(mView, mParams);
        } catch (Exception e) {
            PopUpViewLogger.w(TAG, "enterDockedPillInternal updateViewLayout failed", e);
        }
        mView.setVisibility(View.VISIBLE);
        mView.showEdgeDockPill(spec.isLeft, spec.pillW, spec.pillH,
                spec.shadowPad, spec.cornerRadius, spec.iconSize, null, spec.animate);
    }

    /**
     * Retracts the side-dock pill smoothly and repositions the touch overlay back onto the
     * restored Pinned Pop-Up View.
     */
    void exitDockedMode(boolean animate, int targetLeft, int targetTop,
            int targetTaskW, int targetTaskH, float targetScale) {
        mIsDockedToEdge = false;
        mDockedTouchActive = false;
        mDockedVerticalDrag = false;
        mDockedPullTriggered = false;
        mDockIconLoadGen.incrementAndGet();
        final ExitDockedSpec spec = new ExitDockedSpec();
        spec.generation = mOverlayGeneration;
        spec.animate = animate;
        spec.targetLeft = targetLeft;
        spec.targetTop = targetTop;
        spec.targetTaskW = targetTaskW;
        spec.targetTaskH = targetTaskH;
        spec.targetScale = targetScale;
        mHandler.removeMessages(MSG_UPDATE_OVERLAY_POSITION);
        mHandler.removeMessages(MSG_ENTER_DOCKED_PILL);
        mHandler.removeMessages(MSG_EXIT_DOCKED_PILL);
        mHandler.obtainMessage(MSG_EXIT_DOCKED_PILL, spec).sendToTarget();
    }

    private void exitDockedPillInternal(ExitDockedSpec spec) {
        if (spec == null || spec.generation != mOverlayGeneration || mView == null) {
            return;
        }
        final Runnable reposition = () -> {
            if (spec.generation != mOverlayGeneration || mIsDockedToEdge
                    || mView == null || mParams == null || mWindowManager == null
                    || !mView.isAttachedToWindow()) {
                return;
            }
            if (spec.targetTaskW > 0 && spec.targetTaskH > 0 && spec.targetScale > 0f) {
                final int newW = Math.max(1, Math.round(spec.targetTaskW * spec.targetScale));
                final int newH = Math.max(1, Math.round(spec.targetTaskH * spec.targetScale));
                mParams.x = spec.targetLeft;
                mParams.y = spec.targetTop;
                mParams.width = newW;
                mParams.height = newH;
                mBound.set(spec.targetLeft, spec.targetTop,
                        spec.targetLeft + newW, spec.targetTop + newH);
                try {
                    mWindowManager.updateViewLayout(mView, mParams);
                } catch (Exception e) {
                    PopUpViewLogger.w(TAG, "exitDockedPillInternal reposition failed", e);
                }
            }
        };
        mView.hideEdgeDockPill(spec.animate, reposition);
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
        if (!docked && mTask != null) {
            exitDockedMode(false, 0, 0, 0, 0, 0f);
        }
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
        if (mTask == null) {
            return;
        }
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
        boolean inThreshold = mDismissView != null && mDismissView.isInRemoveThreshold(x, y);
        if (!inThreshold && mTaskWindowSurfaceInfo != null) {
            final Rect bounds = mTaskWindowSurfaceInfo.getTaskWindowSurfaceBounds();
            if (!bounds.isEmpty() && bounds.top <= -Math.round(bounds.height() * 0.25f)) {
                inThreshold = true;
            }
        }
        if (mDismissView != null) {
            mDismissView.setButtonSelected(inThreshold);
        }
        mIsInRemoveBound = inThreshold;
    }

    private void moveActivityTaskToBack() {
        final Object task = mTask;
        if (task != null) {
            PopUpWindowController.getInstance().moveActivityTaskToBack(
                    task, PopUpViewManagerInternal.MOVE_TO_BACK_FROM_LEAVE_BUTTON);
            setTask(null);
        }
    }
}
