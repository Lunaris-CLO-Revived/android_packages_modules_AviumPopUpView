/*
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.util.TypedValue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Loads resources from the APEX-bundled {@code AviumPopUpViewRes} APK
 * ({@code org.avium.popupview.res}), falling back gracefully to sensible dp/config defaults
 * if the resource package is not yet mounted or accessible.
 */
final class PopUpViewResources {

    private static final String TAG = "PopUpViewResources";

    private static volatile PopUpViewResources sInstance;

    private final Context mHostContext;
    @Nullable private volatile Context mResContext;

    private PopUpViewResources(@NonNull Context hostContext) {
        mHostContext = hostContext;
        refreshResContext();
    }

    static void init(@NonNull Context hostContext) {
        if (sInstance == null) {
            synchronized (PopUpViewResources.class) {
                if (sInstance == null) {
                    sInstance = new PopUpViewResources(hostContext);
                }
            }
        }
    }

    @Nullable
    static PopUpViewResources get() {
        return sInstance;
    }

    private synchronized void refreshResContext() {
        if (mResContext != null) {
            return;
        }
        try {
            mResContext = mHostContext.createPackageContext(
                    PopUpViewConstants.RES_PACKAGE_NAME, 0);
        } catch (PackageManager.NameNotFoundException e) {
            PopUpViewLogger.w(TAG, "AviumPopUpViewRes package not found yet, using defaults", e);
            mResContext = null;
        }
    }

    @Nullable
    Context getResContext() {
        Context ctx = mResContext;
        if (ctx == null) {
            refreshResContext();
            ctx = mResContext;
        }
        return ctx;
    }

    @NonNull
    private Resources getFallbackResources() {
        return mHostContext.getResources();
    }

    private int dpToPx(float dp) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dp, getFallbackResources().getDisplayMetrics()));
    }

    int getDimenPx(@NonNull String name, float fallbackDp) {
        final Context ctx = getResContext();
        if (ctx != null) {
            final Resources res = ctx.getResources();
            final int id = res.getIdentifier(name, "dimen", PopUpViewConstants.RES_PACKAGE_NAME);
            if (id != 0) {
                return res.getDimensionPixelSize(id);
            }
        }
        return dpToPx(fallbackDp);
    }

    int getInteger(@NonNull String name, int fallback) {
        final Context ctx = getResContext();
        if (ctx != null) {
            final Resources res = ctx.getResources();
            final int id = res.getIdentifier(name, "integer", PopUpViewConstants.RES_PACKAGE_NAME);
            if (id != 0) {
                return res.getInteger(id);
            }
        }
        return fallback;
    }

    boolean getBoolean(@NonNull String name, boolean fallback) {
        final Context ctx = getResContext();
        if (ctx != null) {
            final Resources res = ctx.getResources();
            final int id = res.getIdentifier(name, "bool", PopUpViewConstants.RES_PACKAGE_NAME);
            if (id != 0) {
                return res.getBoolean(id);
            }
        }
        return fallback;
    }

    @NonNull
    List<String> getStringArray(@NonNull String name) {
        final Context ctx = getResContext();
        if (ctx != null) {
            final Resources res = ctx.getResources();
            final int id = res.getIdentifier(name, "array", PopUpViewConstants.RES_PACKAGE_NAME);
            if (id != 0) {
                final String[] arr = res.getStringArray(id);
                if (arr != null) {
                    return Arrays.asList(arr);
                }
            }
        }
        return Collections.emptyList();
    }

    int getLayoutId(@NonNull String name) {
        final Context ctx = getResContext();
        if (ctx == null) {
            return 0;
        }
        return ctx.getResources().getIdentifier(
                name, "layout", PopUpViewConstants.RES_PACKAGE_NAME);
    }

    int getId(@NonNull String name) {
        final Context ctx = getResContext();
        if (ctx == null) {
            return 0;
        }
        return ctx.getResources().getIdentifier(
                name, "id", PopUpViewConstants.RES_PACKAGE_NAME);
    }

    int getDrawableId(@NonNull String name) {
        final Context ctx = getResContext();
        if (ctx == null) {
            return 0;
        }
        return ctx.getResources().getIdentifier(
                name, "drawable", PopUpViewConstants.RES_PACKAGE_NAME);
    }

    // ---- Typed convenience getters ----

    int getMiniWindowBarWidth() {
        return getDimenPx("mini_window_bar_width", 114f);
    }

    int getMiniWindowBarHeight() {
        return getDimenPx("mini_window_bar_height", 4.8f);
    }

    int getMiniWindowBarRadius() {
        return getDimenPx("mini_window_bar_radius", 2.4f);
    }

    int getMiniWindowBarMargin() {
        return getDimenPx("mini_window_bar_margin", 16f);
    }

    int getMiniWindowCornerRadius() {
        return getDimenPx("mini_window_corner_radius", 28f);
    }

    int getPinnedWindowCornerRadius() {
        return getDimenPx("pinned_window_corner_radius", 50f);
    }

    int getPinnedWindowDismissHeight() {
        return getDimenPx("pinned_window_dismiss_gradient_bg_height", 80f);
    }

    int getEdgeDockPillWidth() {
        return getDimenPx("edge_dock_pill_width", 36f);
    }

    int getEdgeDockPillHeight() {
        return getDimenPx("edge_dock_pill_height", 80f);
    }

    int getEdgeDockPillCornerRadius() {
        return getDimenPx("edge_dock_pill_corner_radius", 18f);
    }

    int getEdgeDockPillShadowPad() {
        return getDimenPx("edge_dock_pill_shadow_pad", 18f);
    }

    int getEdgeDockPillIconSize() {
        return getDimenPx("edge_dock_pill_icon_size", 20f);
    }

    int getDefaultSingleTapAction() {
        return getInteger("config_popUpView_defaultSingleTapAction",
                PopUpViewConstants.TAP_ACTION_PIN_WINDOW);
    }

    int getDefaultDoubleTapAction() {
        return getInteger("config_popUpView_defaultDoubleTapAction",
                PopUpViewConstants.TAP_ACTION_EXIT);
    }

    @NonNull
    List<String> getForceUpdateDpiPackages() {
        return getStringArray("config_popUpView_forceUpdateDpiPackages");
    }
}
