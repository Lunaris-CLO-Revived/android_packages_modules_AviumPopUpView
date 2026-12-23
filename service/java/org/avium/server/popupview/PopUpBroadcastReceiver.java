/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import static org.avium.server.popupview.PopUpViewConstants.ACTION_START_MINI_WINDOW;
import static org.avium.server.popupview.PopUpViewConstants.EXTRA_ACTIVITY_NAME;
import static org.avium.server.popupview.PopUpViewConstants.EXTRA_PACKAGE_NAME;
import static org.avium.server.popupview.PopUpViewConstants.EXTRA_SHORTCUT_ID;
import static org.avium.server.popupview.PopUpViewConstants.EXTRA_SHORTCUT_USER_ID;
import static org.avium.server.popupview.PopUpViewConstants.FEATURE_SUPPORTED;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.text.TextUtils;

/**
 * Listens for {@link PopUpViewConstants#ACTION_START_MINI_WINDOW} broadcasts to launch apps or
 * shortcuts into Pop-Up View.
 */
final class PopUpBroadcastReceiver extends BroadcastReceiver {

    private static final String TAG = "PopUpBroadcastReceiver";

    private static final boolean ALLOW_START_TOP = false;

    private static final class InstanceHolder {
        private static final PopUpBroadcastReceiver INSTANCE = new PopUpBroadcastReceiver();
    }

    static PopUpBroadcastReceiver getInstance() {
        return InstanceHolder.INSTANCE;
    }

    private boolean mRegistered = false;

    private PopUpBroadcastReceiver() {}

    void init(Context context, Handler handler) {
        if (mRegistered || !FEATURE_SUPPORTED || context == null) {
            return;
        }
        final IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_START_MINI_WINDOW);
        context.registerReceiverForAllUsers(this, filter,
                android.Manifest.permission.MANAGE_ACTIVITY_TASKS, handler,
                Context.RECEIVER_EXPORTED);
        mRegistered = true;
    }

    static boolean isPackageInstalled(Context context, String packageName, boolean ignoreState) {
        if (packageName == null || context == null) {
            return false;
        }
        try {
            final PackageInfo pi = context.getPackageManager().getPackageInfo(packageName, 0);
            return pi.applicationInfo.enabled || ignoreState;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        final String action = intent.getAction();
        if (action == null) {
            return;
        }
        if (!PopUpSettingsConfig.getInstance().isAviumFreeformSelected()) {
            PopUpViewLogger.d(TAG, "return: LMO Freeform backend is selected");
            return;
        }
        final String packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME);
        if (TextUtils.isEmpty(packageName)) {
            return;
        }
        if (!isPackageInstalled(context, packageName, false)) {
            PopUpViewLogger.d(TAG, "return: package " + packageName + " is not available");
            return;
        }
        if (TopActivityRecorder.getInstance().isPackageAtTop(packageName) && !ALLOW_START_TOP) {
            PopUpViewLogger.d(TAG, "return: package " + packageName + " already at top");
            return;
        }

        final String activityName = intent.getStringExtra(EXTRA_ACTIVITY_NAME);
        final String shortcutId = intent.getStringExtra(EXTRA_SHORTCUT_ID);
        final int shortcutUserId = intent.getIntExtra(EXTRA_SHORTCUT_USER_ID, Integer.MIN_VALUE);

        Bundle bundle = null;
        if (ACTION_START_MINI_WINDOW.equals(action)) {
            bundle = PopUpAppStarter.getMiniWindowBundle();
        }
        if (bundle != null) {
            PopUpAppStarter.getInstance().startActivity(
                    packageName,
                    activityName,
                    shortcutId,
                    shortcutUserId,
                    bundle);
        }
    }
}
