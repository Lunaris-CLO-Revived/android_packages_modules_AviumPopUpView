/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import static org.avium.server.popupview.PopUpViewConstants.FREEFORM_BACKEND_AVIUM;
import static org.avium.server.popupview.PopUpViewConstants.FREEFORM_BACKEND_LMO;
import static org.avium.server.popupview.PopUpViewConstants.SETTING_DOUBLE_TAP_ACTION;
import static org.avium.server.popupview.PopUpViewConstants.SETTING_FREEFORM_BACKEND;
import static org.avium.server.popupview.PopUpViewConstants.SETTING_NOTIFICATION_BLACKLIST;
import static org.avium.server.popupview.PopUpViewConstants.SETTING_SINGLE_TAP_ACTION;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.ArraySet;

/**
 * Observes {@link Settings.System} configuration for Pop-Up View (notification blacklist and
 * outside single/double tap actions).
 */
final class PopUpSettingsConfig {

    private static final String TAG = "PopUpSettingsConfig";

    private static final class InstanceHolder {
        private static final PopUpSettingsConfig INSTANCE = new PopUpSettingsConfig();
    }

    static PopUpSettingsConfig getInstance() {
        return InstanceHolder.INSTANCE;
    }

    private final ArraySet<String> mUserNotificationBlacklist = new ArraySet<>();

    private Context mContext;
    private Handler mHandler;
    private SettingsObserver mObserver;

    private volatile int mSingleTapAction = PopUpViewConstants.TAP_ACTION_PIN_WINDOW;
    private volatile int mDoubleTapAction = PopUpViewConstants.TAP_ACTION_EXIT;
    private volatile int mFreeformBackend = FREEFORM_BACKEND_LMO;

    boolean isAviumFreeformSelected() {
        return mFreeformBackend == FREEFORM_BACKEND_AVIUM;
    }

    private void updateFreeformBackend() {
        if (mContext == null) {
            return;
        }
        mFreeformBackend = Settings.System.getIntForUser(
                mContext.getContentResolver(),
                SETTING_FREEFORM_BACKEND,
                FREEFORM_BACKEND_LMO,
                UserHandle.USER_CURRENT);
    }

    private PopUpSettingsConfig() {}

    void init(Context context, Handler handler) {
        mContext = context;
        mHandler = handler;
        mObserver = new SettingsObserver(handler);
        mObserver.observe();
        updateAll();
    }

    private void updateNotificationBlacklist() {
        synchronized (mUserNotificationBlacklist) {
            mUserNotificationBlacklist.clear();
            if (mContext == null) {
                PopUpViewLogger.w(TAG, "Context is null, cannot update notification blacklist");
                return;
            }
            final String blacklist = Settings.System.getStringForUser(
                    mContext.getContentResolver(),
                    SETTING_NOTIFICATION_BLACKLIST,
                    UserHandle.USER_CURRENT);
            if (TextUtils.isEmpty(blacklist)) {
                return;
            }
            final String[] apps = blacklist.split(";");
            for (String app : apps) {
                if (!TextUtils.isEmpty(app)) {
                    mUserNotificationBlacklist.add(app);
                }
            }
        }
    }

    boolean inNotificationBlacklist(String packageName) {
        if (PopUpViewConstants.inSystemNotificationBlacklist(packageName)) {
            return true;
        }
        synchronized (mUserNotificationBlacklist) {
            return packageName != null && mUserNotificationBlacklist.contains(packageName);
        }
    }

    int getSingleTapAction() {
        return mSingleTapAction;
    }

    int getDoubleTapAction() {
        return mDoubleTapAction;
    }

    private void updateTapActions() {
        if (mContext == null) {
            PopUpViewLogger.w(TAG, "Context is null, cannot update tap actions");
            return;
        }
        final PopUpViewResources res = PopUpViewResources.get();
        final int defaultSingle = res != null
                ? res.getDefaultSingleTapAction()
                : PopUpViewConstants.TAP_ACTION_PIN_WINDOW;
        final int defaultDouble = res != null
                ? res.getDefaultDoubleTapAction()
                : PopUpViewConstants.TAP_ACTION_EXIT;

        mSingleTapAction = Settings.System.getIntForUser(
                mContext.getContentResolver(),
                SETTING_SINGLE_TAP_ACTION,
                defaultSingle,
                UserHandle.USER_CURRENT);
        mDoubleTapAction = Settings.System.getIntForUser(
                mContext.getContentResolver(),
                SETTING_DOUBLE_TAP_ACTION,
                defaultDouble,
                UserHandle.USER_CURRENT);
        DimmerWindow.getInstance().setSingleTapOnly(
                mDoubleTapAction == PopUpViewConstants.TAP_ACTION_NOTHING);
    }

    void updateAll() {
        if (mHandler != null) {
            mHandler.post(() -> {
                updateNotificationBlacklist();
                updateTapActions();
                updateFreeformBackend();
            });
        } else {
            updateNotificationBlacklist();
            updateTapActions();
            updateFreeformBackend();
        }
    }

    private final class SettingsObserver extends ContentObserver {

        SettingsObserver(Handler handler) {
            super(handler);
        }

        void observe() {
            if (mContext == null) {
                PopUpViewLogger.e(TAG, "Context is null, cannot register content observer");
                return;
            }
            final ContentResolver resolver = mContext.getContentResolver();
            resolver.registerContentObserver(
                    Settings.System.getUriFor(SETTING_NOTIFICATION_BLACKLIST),
                    false, this, UserHandle.USER_ALL);
            resolver.registerContentObserver(
                    Settings.System.getUriFor(SETTING_SINGLE_TAP_ACTION),
                    false, this, UserHandle.USER_ALL);
            resolver.registerContentObserver(
                    Settings.System.getUriFor(SETTING_DOUBLE_TAP_ACTION),
                    false, this, UserHandle.USER_ALL);
            resolver.registerContentObserver(
                    Settings.System.getUriFor(SETTING_FREEFORM_BACKEND),
                    false, this, UserHandle.USER_ALL);
        }

        @Override
        public void onChange(boolean selfChange, Uri uri) {
            if (uri == null || uri.getLastPathSegment() == null) {
                return;
            }
            switch (uri.getLastPathSegment()) {
                case SETTING_NOTIFICATION_BLACKLIST:
                    updateNotificationBlacklist();
                    break;
                case SETTING_SINGLE_TAP_ACTION:
                case SETTING_DOUBLE_TAP_ACTION:
                    updateTapActions();
                    break;
                case SETTING_FREEFORM_BACKEND:
                    updateFreeformBackend();
                    break;
            }
        }
    }
}
