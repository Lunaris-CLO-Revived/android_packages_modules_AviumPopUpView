/*
 * Copyright (C) 2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import android.os.SystemProperties;
import android.util.ArraySet;

/**
 * Shared constants for Avium Pop-Up View server engine.
 */
public final class PopUpViewConstants {

    public static final boolean FEATURE_SUPPORTED =
            SystemProperties.getBoolean("ro.avium.feature.pop_up_view", true);

    public static final String RES_PACKAGE_NAME = "org.avium.popupview.res";

    public static final String ACTION_START_MINI_WINDOW = "org.avium.intent.START_MINI_WINDOW";

    public static final String EXTRA_PACKAGE_NAME = "packageName";
    public static final String EXTRA_ACTIVITY_NAME = "activityName";
    public static final String EXTRA_SHORTCUT_ID = "shortcutId";
    public static final String EXTRA_SHORTCUT_USER_ID = "shortcutUserId";

    // Settings.System keys (kept aligned with Settings / FeatureSettings)
    public static final String SETTING_NOTIFICATION_JUMP_PORTRAIT =
            "pop_up_notification_jump_portrait";
    public static final String SETTING_NOTIFICATION_JUMP_LANDSCAPE =
            "pop_up_notification_jump_landscape";
    public static final String SETTING_NOTIFICATION_BLACKLIST =
            "pop_up_notification_blacklist";
    public static final String SETTING_SINGLE_TAP_ACTION =
            "pop_up_single_tap_action";
    public static final String SETTING_DOUBLE_TAP_ACTION =
            "pop_up_double_tap_action";
    public static final String SETTING_FREEFORM_BACKEND =
            "freeform_backend";

    // Freeform backend constants (shared with Singularity / Launcher3 / LMOFreeform)
    public static final int FREEFORM_BACKEND_LMO = 0;
    public static final int FREEFORM_BACKEND_AVIUM = 1;
    public static final int FREEFORM_BACKEND_NATIVE = 2;

    // Tap action constants for DimmerWindow
    public static final int TAP_ACTION_PIN_WINDOW = 0;
    public static final int TAP_ACTION_EXIT = 1;
    public static final int TAP_ACTION_NOTHING = 2;

    // Mode-changing transition duration (ms) used for overlay handoff timing
    public static final long ANIMATION_DURATION_MODE_CHANGING_MS = 340L;

    private static final ArraySet<String> SYSTEM_NOTIFICATION_BLACKLIST = new ArraySet<>();

    static {
        SYSTEM_NOTIFICATION_BLACKLIST.add("android");
        SYSTEM_NOTIFICATION_BLACKLIST.add("com.android.chrome");
        SYSTEM_NOTIFICATION_BLACKLIST.add("com.android.packageinstaller");
        SYSTEM_NOTIFICATION_BLACKLIST.add("com.google.android.gms");
        SYSTEM_NOTIFICATION_BLACKLIST.add("com.google.android.packageinstaller");
    }

    private PopUpViewConstants() {}

    public static boolean inSystemNotificationBlacklist(String packageName) {
        return packageName != null && SYSTEM_NOTIFICATION_BLACKLIST.contains(packageName);
    }
}
