/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;

/**
 * Transparent touch overlay positioned directly above the Pinned Pop-Up View to intercept taps,
 * drags, flings, and optional menu actions (mute/scale toggle).
 */
final class PinnedWindowOverlayView extends FrameLayout {

    private PinnedWindowOverlayController mController;
    private Object mTask;

    private ImageView mMuteButton;
    private ImageView mScaleButton;
    private View mMenuContainer;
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
        hideMenu();
    }

    void setController(PinnedWindowOverlayController controller) {
        mController = controller;
    }

    void setTask(Object task) {
        mTask = task;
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
            mMenuContainer.setVisibility(View.VISIBLE);
            mIsMenuVisible = true;
        }
    }

    void hideMenu() {
        if (mMenuContainer != null) {
            mMenuContainer.setVisibility(View.GONE);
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
