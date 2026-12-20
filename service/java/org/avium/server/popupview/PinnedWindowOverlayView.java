/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import android.annotation.Nullable;
import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;

/**
 * Overlay positioned above the active Pinned Pop-Up View to intercept taps, drags, flings,
 * animated long-press quick actions (mute / scale toggle), and the Material 3 edge-docked pill
 * tab when stashed against the left or right screen bezel.
 */
final class PinnedWindowOverlayView extends FrameLayout {

    private static final long MENU_SHOW_DURATION_MS = 180L;
    private static final long MENU_HIDE_DURATION_MS = 130L;
    private static final PathInterpolator MENU_SHOW_INTERPOLATOR =
            new PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f);
    private static final PathInterpolator MENU_HIDE_INTERPOLATOR =
            new PathInterpolator(0.3f, 0.0f, 0.8f, 0.15f);

    private PinnedWindowOverlayController mController;
    private Object mTask;

    private ImageView mMuteButton;
    private ImageView mScaleButton;
    private View mMenuContainer;
    private final EdgeDockPillView mEdgeDockPillView;
    private boolean mIsMenuVisible = false;

    PinnedWindowOverlayView(Context uiContext) {
        super(uiContext);
        final PopUpViewResources res = PopUpViewResources.get();
        if (res != null) {
            final Context resCtx = res.getResContext();
            final int layoutId = res.getLayoutId("pinned_window_overlay");
            if (resCtx != null && layoutId != 0) {
                LayoutInflater.from(resCtx).inflate(layoutId, this, true);
                final int muteId = res.getId("pinned_window_menu_mute_button");
                final int scaleId = res.getId("pinned_window_menu_scale_button");
                final int containerId = res.getId("pinned_window_menu_container");
                if (muteId != 0) {
                    mMuteButton = findViewById(muteId);
                }
                if (scaleId != 0) {
                    mScaleButton = findViewById(scaleId);
                }
                if (containerId != 0) {
                    mMenuContainer = findViewById(containerId);
                }
            }
        }
        if (mMuteButton != null) {
            mMuteButton.setOnClickListener(v -> toggleMute());
        }
        if (mScaleButton != null) {
            mScaleButton.setOnClickListener(v -> toggleScale());
        }

        mEdgeDockPillView = new EdgeDockPillView(uiContext);
        mEdgeDockPillView.setVisibility(GONE);
        addView(mEdgeDockPillView, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        hideMenuImmediate();
    }

    void setController(PinnedWindowOverlayController controller) {
        mController = controller;
    }

    void setTask(Object task) {
        mTask = task;
    }

    EdgeDockPillView getEdgeDockPillView() {
        return mEdgeDockPillView;
    }

    void showEdgeDockPill(boolean isLeft, int pillWidthPx, int pillHeightPx,
            int shadowPadPx, int cornerRadiusPx, int iconSizePx,
            @Nullable Drawable appIcon, boolean animate) {
        hideMenuImmediate();
        mEdgeDockPillView.configure(isLeft, pillWidthPx, pillHeightPx,
                shadowPadPx, cornerRadiusPx, iconSizePx, appIcon);
        if (animate) {
            mEdgeDockPillView.animateTuckIn();
        } else {
            mEdgeDockPillView.showImmediate();
        }
    }

    void hideEdgeDockPill(boolean animate, @Nullable Runnable onEnd) {
        if (animate && mEdgeDockPillView.getVisibility() == VISIBLE) {
            mEdgeDockPillView.animateUnTuck(onEnd);
        } else {
            mEdgeDockPillView.hideImmediate();
            if (onEnd != null) {
                onEnd.run();
            }
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (mController != null) {
            mController.onTouchEvent(event);
        } else {
            PinnedWindowOverlayController.getInstance().onTouchEvent(event);
        }
        return true;
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent event) {
        if (mEdgeDockPillView.getVisibility() == VISIBLE) {
            return true;
        }
        return !isTouchOnButton(event);
    }

    private boolean isTouchOnButton(MotionEvent event) {
        return mMenuContainer != null
                && mMenuContainer.getVisibility() == View.VISIBLE
                && isTouchOnView(event, mMenuContainer);
    }

    private boolean isTouchOnView(MotionEvent event, View view) {
        final int[] location = new int[2];
        view.getLocationOnScreen(location);
        final float x = event.getRawX();
        final float y = event.getRawY();
        return x >= location[0] && x <= location[0] + view.getWidth()
                && y >= location[1] && y <= location[1] + view.getHeight();
    }

    void showMenu() {
        if (mMenuContainer != null) {
            mMenuContainer.animate().cancel();
            mMenuContainer.setVisibility(View.VISIBLE);
            mMenuContainer.setAlpha(0.0f);
            mMenuContainer.setScaleX(0.88f);
            mMenuContainer.setScaleY(0.88f);
            mMenuContainer.animate()
                    .alpha(1.0f)
                    .scaleX(1.0f)
                    .scaleY(1.0f)
                    .setDuration(MENU_SHOW_DURATION_MS)
                    .setInterpolator(MENU_SHOW_INTERPOLATOR)
                    .withEndAction(null)
                    .start();
            mIsMenuVisible = true;
        }
    }

    void hideMenu() {
        if (mMenuContainer != null && mIsMenuVisible) {
            mIsMenuVisible = false;
            mMenuContainer.animate().cancel();
            mMenuContainer.animate()
                    .alpha(0.0f)
                    .scaleX(0.90f)
                    .scaleY(0.90f)
                    .setDuration(MENU_HIDE_DURATION_MS)
                    .setInterpolator(MENU_HIDE_INTERPOLATOR)
                    .withEndAction(() -> {
                        if (!mIsMenuVisible && mMenuContainer != null) {
                            mMenuContainer.setVisibility(View.GONE);
                        }
                    })
                    .start();
        }
    }

    void hideMenuImmediate() {
        if (mMenuContainer != null) {
            mMenuContainer.animate().cancel();
            mMenuContainer.setVisibility(View.GONE);
            mMenuContainer.setAlpha(0.0f);
            mIsMenuVisible = false;
        }
    }

    void toggleMenu() {
        if (mIsMenuVisible) {
            hideMenu();
        } else {
            showMenu();
        }
    }

    private void toggleMute() {
        if (mTask != null) {
            PopUpWindowController.getInstance().triggerPinnedWindowMute(mTask);
        }
    }

    private void toggleScale() {
        if (mTask != null) {
            PopUpWindowController.getInstance().triggerPinnedWindowResize(mTask);
        }
    }
}
