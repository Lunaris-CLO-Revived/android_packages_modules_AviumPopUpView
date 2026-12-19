/*
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import static android.content.res.Configuration.ORIENTATION_LANDSCAPE;
import static android.content.res.Configuration.ORIENTATION_PORTRAIT;

import android.annotation.Nullable;
import android.content.res.Configuration;
import android.graphics.Point;
import android.graphics.Rect;
import android.view.Surface;

/**
 * Layout, scaling, aspect-ratio, and spring-boundary calculations for Pop-Up View windows.
 *
 * <p>Adapts natively to large-screen / tablet displays ({@code sw >= 600dp}):
 * <ul>
 *   <li>Uses display geometry ({@code width > height}) instead of {@code Surface.ROTATION_*} so
 *       landscape-native tablets never invert portrait/landscape behavior.</li>
 *   <li>Computes dp-capped logical task bounds and ergonomic visual scales instead of treating
 *       tablets like oversized phones.</li>
 *   <li>Supports free interior placement with magnetic bezel snap and tablet-safe system bar /
 *       taskbar insets.</li>
 * </ul>
 */
final class WindowResizingAlgorithm {

    private static final String TAG = "WindowResizingAlgorithm";

    static final int BOUNDARY_GAP = 44;
    static final float LARGE_SCREEN_MIN_SW_DP = 600f;
    static final int DEFAULT_DENSITY_DPI = 420;

    private static final int POPUP_VIEW_DEFAULT_RATIO_HEIGHT = 16;
    private static final int POPUP_VIEW_DEFAULT_RATIO_WIDTH = 9;
    private static final float POPUP_VIEW_DEFAULT_RATIO =
            (float) POPUP_VIEW_DEFAULT_RATIO_HEIGHT / POPUP_VIEW_DEFAULT_RATIO_WIDTH;

    // Phone Mini / Pinned scale constants (sw < 600dp, unchanged)
    static final float MINI_WINDOW_SCALE_EXIT_MAX = 0.86f;
    static final float MINI_WINDOW_SCALE_EXIT_MIN = 0.6f;
    static final float MINI_WINDOW_SCALE_REVERSE_ORIENTATION_EXIT_MAX = 1.0f;
    static final float MINI_WINDOW_SCALE_REVERSE_ORIENTATION_EXIT_MIN = 0.66f;
    private static final float MINI_WINDOW_SCALE_LAND_DISPLAY_LAND = 0.68f;
    private static final float MINI_WINDOW_SCALE_LAND_DISPLAY_PORT = 0.9f;
    private static final float MINI_WINDOW_SCALE_PORT_DISPLAY_LAND = 0.9f;
    private static final float MINI_WINDOW_SCALE_PORT_DISPLAY_PORT = 0.75f;

    static final float PINNED_WINDOW_SCALE_LARGE_LAND = 0.517f;
    static final float PINNED_WINDOW_SCALE_LARGE_PORT = 0.43f;
    static final float PINNED_WINDOW_SCALE_SMALL_LAND = 0.28f;
    static final float PINNED_WINDOW_SCALE_SMALL_PORT = 0.28f;

    // Large-screen (Pad / unfolded foldable, sw >= 600dp) ergonomic dp targets
    private static final float PAD_PORTRAIT_LOGICAL_WIDTH_DP = 412f;
    private static final float PAD_LANDSCAPE_LOGICAL_WIDTH_DP = 720f;
    private static final float PAD_PINNED_SMALL_PORT_WIDTH_DP = 220f;
    private static final float PAD_PINNED_LARGE_PORT_WIDTH_DP = 300f;
    private static final float PAD_PINNED_SMALL_LAND_WIDTH_DP = 340f;
    private static final float PAD_PINNED_LARGE_LAND_WIDTH_DP = 480f;

    private static final float PAD_BOUNDARY_GAP_DP = 24f;
    private static final float PAD_TOP_SAFE_INSET_DP = 32f;
    // Top drag handle bar height (5dp) + margin (14dp) on sw600dp tablets.
    private static final float PAD_TOP_HANDLE_RESERVE_DP = 19f;
    private static final float PAD_BOTTOM_SAFE_INSET_DP = 52f;
    private static final float PAD_MAGNETIC_EDGE_ZONE_DP = 64f;
    private static final float PAD_DOCKED_TAB_WIDTH_DP = 34f;
    private static final float PHONE_DOCKED_MAX_WIDTH_DP = 44f;
    private static final float DOCKED_WIDTH_RATIO = 0.1f;

    private static final float VELOCITY_X_SPEED_THRESHOLD = 3000f;
    private static final float VELOCITY_Y_SPEED_THRESHOLD = 3000f;
    private static final float PAD_VELOCITY_DP_PER_SEC = 1100f;

    private WindowResizingAlgorithm() {}

    static float getDensity(int densityDpi) {
        final int effectiveDpi = densityDpi > 0 ? densityDpi : DEFAULT_DENSITY_DPI;
        return effectiveDpi / 160f;
    }

    static boolean isDisplayLandscape(@Nullable Rect displayBound) {
        return displayBound != null && displayBound.width() > displayBound.height();
    }

    static boolean isLargeScreen(@Nullable Rect displayBound, int densityDpi) {
        if (displayBound == null || displayBound.isEmpty()) {
            return false;
        }
        final int minEdgePx = Math.min(displayBound.width(), displayBound.height());
        return (minEdgePx / getDensity(densityDpi)) >= LARGE_SCREEN_MIN_SW_DP;
    }

    static int getBoundaryGapPx(@Nullable Rect displayBound, int densityDpi) {
        if (!isLargeScreen(displayBound, densityDpi)) {
            return BOUNDARY_GAP;
        }
        return Math.max(BOUNDARY_GAP / 2, Math.round(PAD_BOUNDARY_GAP_DP * getDensity(densityDpi)));
    }

    static float getVelocityThresholdPx(@Nullable Rect displayBound, int densityDpi) {
        if (!isLargeScreen(displayBound, densityDpi)) {
            return VELOCITY_X_SPEED_THRESHOLD;
        }
        return Math.max(1800f, PAD_VELOCITY_DP_PER_SEC * getDensity(densityDpi));
    }

    static void getSafeDisplayBounds(
            @Nullable Rect displayBound, int densityDpi, Rect outSafe) {
        if (displayBound == null || displayBound.isEmpty()) {
            outSafe.setEmpty();
            return;
        }
        if (!isLargeScreen(displayBound, densityDpi)) {
            outSafe.set(displayBound);
            return;
        }
        final float density = getDensity(densityDpi);
        final int topInset = Math.round(PAD_TOP_SAFE_INSET_DP * density);
        final int bottomInset = Math.round(PAD_BOTTOM_SAFE_INSET_DP * density);
        if (displayBound.height() > topInset + bottomInset + 200) {
            outSafe.set(displayBound.left, displayBound.top + topInset,
                    displayBound.right, displayBound.bottom - bottomInset);
        } else {
            outSafe.set(displayBound);
        }
    }

    static int getDockedVisibleWidthPx(@Nullable Rect displayBound, int densityDpi) {
        if (displayBound == null || displayBound.isEmpty()) {
            return Math.max(1, Math.round(PAD_DOCKED_TAB_WIDTH_DP * getDensity(densityDpi)));
        }
        final float density = getDensity(densityDpi);
        if (isLargeScreen(displayBound, densityDpi)) {
            return Math.max(1, Math.min(
                    Math.round(displayBound.width() * 0.08f),
                    Math.round(PAD_DOCKED_TAB_WIDTH_DP * density)));
        }
        return Math.max(1, Math.min(
                (int) (displayBound.width() * DOCKED_WIDTH_RATIO),
                Math.round(PHONE_DOCKED_MAX_WIDTH_DP * density)));
    }

    static float getDefaultMiniWindowScale(int orientation, int displayRotation) {
        final boolean isPortrait = displayRotation == Surface.ROTATION_0
                || displayRotation == Surface.ROTATION_180;
        return getDefaultMiniWindowScale(orientation, isPortrait);
    }

    static float getDefaultMiniWindowScale(int orientation, boolean isPortrait) {
        if (orientation == ORIENTATION_LANDSCAPE) {
            return isPortrait
                    ? MINI_WINDOW_SCALE_LAND_DISPLAY_PORT
                    : MINI_WINDOW_SCALE_LAND_DISPLAY_LAND;
        }
        return isPortrait
                ? MINI_WINDOW_SCALE_PORT_DISPLAY_PORT
                : MINI_WINDOW_SCALE_PORT_DISPLAY_LAND;
    }

    static float getDefaultMiniWindowScale(
            int taskOrientation, @Nullable Rect displayBound,
            @Nullable Rect taskBounds, int densityDpi) {
        if (displayBound == null || displayBound.isEmpty()) {
            return getDefaultMiniWindowScale(taskOrientation, true);
        }
        if (!isLargeScreen(displayBound, densityDpi)) {
            return getDefaultMiniWindowScale(taskOrientation, !isDisplayLandscape(displayBound));
        }
        final Rect safe = new Rect();
        getSafeDisplayBounds(displayBound, densityDpi, safe);
        final int tbW = (taskBounds != null && taskBounds.width() > 0)
                ? taskBounds.width()
                : Math.round((taskOrientation == ORIENTATION_LANDSCAPE
                        ? PAD_LANDSCAPE_LOGICAL_WIDTH_DP : PAD_PORTRAIT_LOGICAL_WIDTH_DP)
                        * getDensity(densityDpi));
        final int tbH = (taskBounds != null && taskBounds.height() > 0)
                ? taskBounds.height()
                : (taskOrientation == ORIENTATION_LANDSCAPE
                        ? Math.round(tbW / POPUP_VIEW_DEFAULT_RATIO)
                        : Math.round(tbW * POPUP_VIEW_DEFAULT_RATIO));

        final boolean taskIsLand = tbW > tbH;
        // Leave breathing room around the floating window so the tablet workspace stays visible
        // and both top drag handle + bottom resize pill fit comfortably inside safe bounds.
        final float maxVisualW = safe.width() * (taskIsLand ? 0.62f : 0.46f);
        final float maxVisualH = safe.height() * (taskIsLand ? 0.62f : 0.78f);
        final float fitScale = Math.min(maxVisualW / Math.max(1f, tbW),
                maxVisualH / Math.max(1f, tbH));
        // Render close to 1:1 native DPI (0.72..0.95) for ultra-crisp tablet text & layout.
        return Math.max(0.65f, Math.min(0.95f, fitScale));
    }

    static float getMiniWindowExitMinScale(float defaultScale, boolean isLargeScreen) {
        if (!isLargeScreen) {
            return MINI_WINDOW_SCALE_EXIT_MIN;
        }
        return Math.max(0.45f, defaultScale * 0.68f);
    }

    static float getMiniWindowExitMaxScale(float defaultScale, boolean isLargeScreen) {
        if (!isLargeScreen) {
            return MINI_WINDOW_SCALE_EXIT_MAX;
        }
        return Math.min(1.22f, defaultScale * 1.18f);
    }

    static float getDefaultPinnedWindowScale(int orientation, boolean isResizeSmall) {
        if (orientation == ORIENTATION_LANDSCAPE) {
            return isResizeSmall ? PINNED_WINDOW_SCALE_SMALL_LAND : PINNED_WINDOW_SCALE_LARGE_LAND;
        }
        return isResizeSmall ? PINNED_WINDOW_SCALE_SMALL_PORT : PINNED_WINDOW_SCALE_LARGE_PORT;
    }

    static float getDefaultPinnedWindowScale(
            int taskOrientation, boolean isResizeSmall,
            @Nullable Rect displayBound, @Nullable Rect taskBounds, int densityDpi) {
        if (displayBound == null || displayBound.isEmpty()
                || !isLargeScreen(displayBound, densityDpi)) {
            return getDefaultPinnedWindowScale(taskOrientation, isResizeSmall);
        }
        final float density = getDensity(densityDpi);
        final boolean taskIsLand = (taskBounds != null && !taskBounds.isEmpty())
                ? (taskBounds.width() > taskBounds.height())
                : (taskOrientation == ORIENTATION_LANDSCAPE);
        final float targetWidthDp = taskIsLand
                ? (isResizeSmall ? PAD_PINNED_SMALL_LAND_WIDTH_DP : PAD_PINNED_LARGE_LAND_WIDTH_DP)
                : (isResizeSmall ? PAD_PINNED_SMALL_PORT_WIDTH_DP : PAD_PINNED_LARGE_PORT_WIDTH_DP);
        final float targetWidthPx = targetWidthDp * density;

        final float tbW = (taskBounds != null && taskBounds.width() > 0)
                ? taskBounds.width()
                : (taskIsLand ? PAD_LANDSCAPE_LOGICAL_WIDTH_DP : PAD_PORTRAIT_LOGICAL_WIDTH_DP)
                        * density;
        final float tbH = (taskBounds != null && taskBounds.height() > 0)
                ? taskBounds.height()
                : (taskIsLand ? tbW / POPUP_VIEW_DEFAULT_RATIO : tbW * POPUP_VIEW_DEFAULT_RATIO);

        final Rect safe = new Rect();
        getSafeDisplayBounds(displayBound, densityDpi, safe);
        final float maxScaleByW = (safe.width() * 0.42f) / Math.max(1f, tbW);
        final float maxScaleByH = (safe.height() * 0.56f) / Math.max(1f, tbH);
        final float rawScale = targetWidthPx / Math.max(1f, tbW);
        return Math.max(0.32f, Math.min(0.85f, Math.min(rawScale, Math.min(maxScaleByW, maxScaleByH))));
    }

    static void getDefaultMiniWindowCenter(
            @Nullable Rect displayBound, @Nullable Rect taskBounds,
            float realScale, int densityDpi, @Nullable Point rememberedCenter, Point outCenter) {
        if (displayBound == null || displayBound.isEmpty()) {
            outCenter.set(0, 0);
            return;
        }
        if (!isLargeScreen(displayBound, densityDpi)) {
            outCenter.set(displayBound.centerX(), displayBound.centerY());
            return;
        }
        final Rect safe = new Rect();
        getSafeDisplayBounds(displayBound, densityDpi, safe);
        final int cx;
        final int cy;
        if (rememberedCenter != null && (rememberedCenter.x > 0 || rememberedCenter.y > 0)) {
            cx = rememberedCenter.x;
            cy = rememberedCenter.y;
        } else if (isDisplayLandscape(displayBound)) {
            // Slide-Over style right-of-center placement on landscape tablets leaves the main
            // left/center workspace readable right away.
            cx = Math.round(safe.left + safe.width() * 0.64f);
            cy = safe.centerY();
        } else {
            cx = safe.centerX();
            cy = safe.centerY();
        }
        outCenter.set(cx, cy);
        clampCenterWithinSafeBounds(taskBounds, displayBound, realScale, densityDpi, outCenter);
    }

    static int getPadTopHandleReservePx(@Nullable Rect displayBound, int densityDpi) {
        return isLargeScreen(displayBound, densityDpi)
                ? Math.round(PAD_TOP_HANDLE_RESERVE_DP * getDensity(densityDpi))
                : 0;
    }

    static void clampCenterWithinSafeBounds(
            @Nullable Rect taskBounds, @Nullable Rect displayBound,
            float realScale, int densityDpi, Point inOutCenter) {
        if (displayBound == null || displayBound.isEmpty() || taskBounds == null
                || taskBounds.isEmpty()) {
            return;
        }
        final Rect safe = new Rect();
        getSafeDisplayBounds(displayBound, densityDpi, safe);
        final int gap = getBoundaryGapPx(displayBound, densityDpi);
        final int topHandleReserve = getPadTopHandleReservePx(displayBound, densityDpi);
        final int halfW = Math.round(taskBounds.width() * realScale * 0.5f);
        final int halfH = Math.round(taskBounds.height() * realScale * 0.5f);

        final int minX = safe.left + gap + halfW;
        final int maxX = safe.right - gap - halfW;
        final int minY = safe.top + topHandleReserve + halfH;
        final int maxY = safe.bottom - halfH;

        inOutCenter.x = minX <= maxX
                ? Math.max(minX, Math.min(maxX, inOutCenter.x))
                : safe.centerX();
        inOutCenter.y = minY <= maxY
                ? Math.max(minY, Math.min(maxY, inOutCenter.y))
                : safe.centerY();
    }

    static Rect getBoundaryGapAfterMoving(int displayWidth, Rect displayBound,
            Rect windowBound, float x, float y, float velX, float velY) {
        return getBoundaryGapAfterMoving(
                displayWidth, displayBound, windowBound, x, y, velX, velY, DEFAULT_DENSITY_DPI);
    }

    static Rect getBoundaryGapAfterMoving(int displayWidth, Rect displayBound,
            Rect windowBound, float x, float y, float velX, float velY, int densityDpi) {
        final Rect out = new Rect();
        final boolean largeScreen = isLargeScreen(displayBound, densityDpi);
        final int gap = getBoundaryGapPx(displayBound, densityDpi);
        final float velThresh = getVelocityThresholdPx(displayBound, densityDpi);
        final Rect safe = new Rect();
        getSafeDisplayBounds(displayBound, densityDpi, safe);

        if (largeScreen) {
            final int magneticPx = Math.round(PAD_MAGNETIC_EDGE_ZONE_DP * getDensity(densityDpi));
            if (velX < -velThresh || windowBound.left <= safe.left + magneticPx) {
                out.left = gap;
            } else if (velX > velThresh || windowBound.right >= safe.right - magneticPx) {
                out.right = gap;
            }
            if (velY < -velThresh || windowBound.top <= safe.top + gap) {
                out.top = gap;
            } else if (velY > velThresh || windowBound.bottom >= safe.bottom - gap) {
                out.bottom = gap;
            }
            PopUpViewLogger.d(TAG, "padBoundaryGap: " + out + ", vel=(" + velX + "," + velY + ")");
            return out;
        }

        final boolean isWindowOnLeftSide = x < (float) (displayWidth / 2);
        final boolean shouldSpringLeft = isWindowOnLeftSide
                ? velX < velThresh
                : velX < -velThresh;

        if (Math.abs(velX) <= velThresh && Math.abs(velY) <= velThresh) {
            out.top = windowBound.top <= displayBound.top + gap ? gap : 0;
            out.bottom = windowBound.bottom >= displayBound.bottom - gap ? gap : 0;
            out.left = shouldSpringLeft ? gap : 0;
            out.right = shouldSpringLeft ? 0 : gap;
            PopUpViewLogger.d(TAG, "outBoundaryGap: " + out + ", vel=(" + velX + "," + velY + ")");
            return out;
        }
        if (velY < -velThresh) {
            out.top = gap;
        } else {
            out.top = windowBound.top <= displayBound.top + gap ? gap : 0;
        }
        if (velY > velThresh) {
            out.bottom = gap;
        } else {
            out.bottom = windowBound.bottom >= displayBound.bottom - gap ? gap : 0;
        }
        out.left = shouldSpringLeft ? gap : 0;
        out.right = shouldSpringLeft ? 0 : gap;
        PopUpViewLogger.d(TAG, "outBoundaryGap: " + out + ", vel=(" + velX + "," + velY + ")");
        return out;
    }

    /**
     * Preserves exact Y positioning for Pinned Pop-Up View (commit 24db0e62f8), and allows free
     * interior placement with magnetic edge snap on large screens ({@code sw >= 600dp}).
     */
    static Rect getPinnedBoundaryGapAfterMoving(Rect displayBound,
            Rect windowBound, float velX, float velY) {
        return getPinnedBoundaryGapAfterMoving(
                displayBound, windowBound, velX, velY, DEFAULT_DENSITY_DPI);
    }

    static Rect getPinnedBoundaryGapAfterMoving(Rect displayBound,
            Rect windowBound, float velX, float velY, int densityDpi) {
        final Rect out = new Rect();
        if (displayBound == null || displayBound.isEmpty()
                || windowBound == null || windowBound.isEmpty()) {
            return out;
        }
        final boolean largeScreen = isLargeScreen(displayBound, densityDpi);
        final int gap = getBoundaryGapPx(displayBound, densityDpi);
        final float velThresh = getVelocityThresholdPx(displayBound, densityDpi);
        final Rect safe = new Rect();
        getSafeDisplayBounds(displayBound, densityDpi, safe);

        if (largeScreen) {
            final int magneticPx = Math.round(PAD_MAGNETIC_EDGE_ZONE_DP * getDensity(densityDpi));
            if (velX < -velThresh || windowBound.left <= safe.left + magneticPx) {
                out.left = gap;
            } else if (velX > velThresh || windowBound.right >= safe.right - magneticPx) {
                out.right = gap;
            }
            if (velY < -velThresh || windowBound.top <= safe.top + gap) {
                out.top = gap;
            } else if (velY > velThresh || windowBound.bottom >= safe.bottom - gap) {
                out.bottom = gap;
            }
            PopUpViewLogger.d(TAG, "padPinnedBoundaryGap: " + out + ", vel=(" + velX + "," + velY
                    + "), windowBound=" + windowBound + ", safe=" + safe);
            return out;
        }

        final boolean isWindowOnLeftSide = windowBound.centerX() < displayBound.centerX();
        final boolean shouldSpringLeft = isWindowOnLeftSide
                ? velX < velThresh
                : velX < -velThresh;
        if (shouldSpringLeft) {
            out.left = gap;
        } else {
            out.right = gap;
        }

        if (velY < -velThresh || windowBound.top <= displayBound.top + gap) {
            out.top = gap;
        } else if (velY > velThresh || windowBound.bottom >= displayBound.bottom - gap) {
            out.bottom = gap;
        }

        PopUpViewLogger.d(TAG, "pinnedBoundaryGap: " + out + ", vel=(" + velX + "," + velY
                + "), windowBound=" + windowBound + ", displayBound=" + displayBound);
        return out;
    }

    static void getCenterByBoundaryGap(Rect bound, Rect displayBound, Rect boundaryGap,
            float verticalPosRatio, Point center, float scale, Point outPos) {
        getCenterByBoundaryGap(bound, displayBound, boundaryGap, verticalPosRatio, center, scale,
                DEFAULT_DENSITY_DPI, outPos);
    }

    static void getCenterByBoundaryGap(Rect bound, Rect displayBound, Rect boundaryGap,
            float verticalPosRatio, Point center, float scale, int densityDpi, Point outPos) {
        outPos.set(center);
        final int w = bound.width();
        final int h = bound.height();
        final float s = scale / 2.0f;
        final Rect safe = new Rect();
        getSafeDisplayBounds(displayBound, densityDpi, safe);
        final boolean largeScreen = isLargeScreen(displayBound, densityDpi);

        if (verticalPosRatio >= 0f) {
            outPos.y = (int) (displayBound.height() * verticalPosRatio);
        }
        if (boundaryGap.left > 0) {
            outPos.x = safe.left + boundaryGap.left + (int) (w * s);
        }
        if (boundaryGap.top > 0) {
            outPos.y = safe.top + boundaryGap.top + (int) (h * s);
        }
        if (boundaryGap.right > 0) {
            outPos.x = (safe.right - boundaryGap.right) - (int) (w * s);
        }
        if (boundaryGap.bottom > 0) {
            outPos.y = (safe.bottom - boundaryGap.bottom) - (int) (h * s);
        }
        if (largeScreen) {
            final int gap = getBoundaryGapPx(displayBound, densityDpi);
            final int halfW = (int) (w * s);
            final int halfH = (int) (h * s);
            final int minX = safe.left + gap + halfW;
            final int maxX = safe.right - gap - halfW;
            final int minY = safe.top + halfH;
            final int maxY = safe.bottom - halfH;
            outPos.x = minX <= maxX
                    ? Math.max(minX, Math.min(maxX, outPos.x))
                    : safe.centerX();
            outPos.y = minY <= maxY
                    ? Math.max(minY, Math.min(maxY, outPos.y))
                    : safe.centerY();
        }
    }

    static float getPositionAndScaleFactorForTask(Rect bound, Rect displayBound, Point center,
            float scale, boolean preservedScale, Point outPos) {
        return getPositionAndScaleFactorForTask(
                bound, displayBound, center, scale, preservedScale, DEFAULT_DENSITY_DPI, outPos);
    }

    static float getPositionAndScaleFactorForTask(Rect bound, Rect displayBound, Point center,
            float scale, boolean preservedScale, int densityDpi, Point outPos) {
        final int w = bound.width();
        final int h = bound.height();
        final int disW = displayBound.width();
        final int disH = displayBound.height();
        int newW = w;
        int newH = h;
        float outFactor = 1.0f;
        // On tablets, portrait floating apps intentionally live inside a landscape display with
        // compact dp logical bounds, so do NOT shrink them by the phone cross-orientation ratio.
        if (!preservedScale && !isLargeScreen(displayBound, densityDpi)
                && ((w > h && disW < disH) || (w < h && disW > disH))) {
            final int shortEdge = Math.min(w, h);
            final int longEdge = Math.max(w, h);
            if (longEdge > 0) {
                final float r = (float) shortEdge / longEdge;
                newW = (int) (w * r);
                newH = (int) (h * r);
                outFactor = r;
            }
        }
        final float s = scale / 2.0f;
        outPos.set(center.x - (int) (newW * s), center.y - (int) (newH * s));
        return outFactor;
    }

    static float getScaleForTask(Rect bound, Rect displayBound, Point center, float x, float y) {
        final int w = bound.width();
        final int h = bound.height();
        final int disW = displayBound.width();
        final int disH = displayBound.height();
        final float delta;
        final float ratio;

        if (disW > disH) {
            delta = x - center.x;
            ratio = (w > h) ? w : (disH / POPUP_VIEW_DEFAULT_RATIO);
        } else {
            delta = y - center.y;
            ratio = (w < h) ? h : (disW / POPUP_VIEW_DEFAULT_RATIO);
        }
        return ratio > 0f ? (delta >= 0.0f ? delta : 0.0f) / (ratio / 2.0f) : 1.0f;
    }

    static void getPopUpViewDefaultBounds(Rect outBounds) {
        getPopUpViewDefaultBounds(outBounds, null, DEFAULT_DENSITY_DPI,
                Configuration.ORIENTATION_UNDEFINED);
    }

    static void getPopUpViewDefaultBounds(
            Rect outBounds, @Nullable Rect displayBound, int densityDpi, int requestedOrientation) {
        if (outBounds == null || outBounds.isEmpty()) {
            return;
        }
        final int x = outBounds.left;
        final int y = outBounds.top;

        if (displayBound != null && !displayBound.isEmpty()
                && isLargeScreen(displayBound, densityDpi)) {
            final float density = getDensity(densityDpi);
            final boolean useLandscape = requestedOrientation == ORIENTATION_LANDSCAPE;
            int targetW;
            int targetH;
            if (useLandscape) {
                targetW = Math.round(PAD_LANDSCAPE_LOGICAL_WIDTH_DP * density);
                targetH = Math.round(targetW / POPUP_VIEW_DEFAULT_RATIO);
                final int maxW = Math.round(displayBound.width() * 0.80f);
                final int maxH = Math.round(displayBound.height() * 0.72f);
                if (targetW > maxW) {
                    targetW = maxW;
                    targetH = Math.round(targetW / POPUP_VIEW_DEFAULT_RATIO);
                }
                if (targetH > maxH) {
                    targetH = maxH;
                    targetW = Math.round(targetH * POPUP_VIEW_DEFAULT_RATIO);
                }
            } else {
                // Sleek phone-width single-column floating window on Pad (Slide-Over proportion).
                targetW = Math.round(PAD_PORTRAIT_LOGICAL_WIDTH_DP * density);
                targetH = Math.round(targetW * POPUP_VIEW_DEFAULT_RATIO);
                final int maxH = Math.round(displayBound.height() * 0.84f);
                final int maxW = Math.round(displayBound.width() * 0.62f);
                if (targetH > maxH) {
                    targetH = maxH;
                    targetW = Math.round(targetH / POPUP_VIEW_DEFAULT_RATIO);
                }
                if (targetW > maxW) {
                    targetW = maxW;
                    targetH = Math.round(targetW * POPUP_VIEW_DEFAULT_RATIO);
                }
            }
            outBounds.set(0, 0, Math.max(1, targetW), Math.max(1, targetH));
            outBounds.offsetTo(x, y);
            return;
        }

        final int h = outBounds.height();
        final int w = outBounds.width();
        final int minEdge = Math.min(h, w);
        if (minEdge <= 0) {
            return;
        }
        final float oriRatio = (float) Math.max(h, w) / minEdge;
        if (Math.abs(oriRatio - POPUP_VIEW_DEFAULT_RATIO) > 0.01f) {
            if (h > w) {
                int newW = w;
                int newH = (int) (w * POPUP_VIEW_DEFAULT_RATIO);
                if (displayBound != null && !displayBound.isEmpty()
                        && newH > displayBound.height()) {
                    newH = displayBound.height();
                    newW = Math.round(newH / POPUP_VIEW_DEFAULT_RATIO);
                }
                outBounds.set(0, 0, Math.max(1, newW), Math.max(1, newH));
            } else {
                int newH = h;
                int newW = (int) (h * POPUP_VIEW_DEFAULT_RATIO);
                if (displayBound != null && !displayBound.isEmpty()
                        && newW > displayBound.width()) {
                    newW = displayBound.width();
                    newH = Math.round(newW / POPUP_VIEW_DEFAULT_RATIO);
                }
                outBounds.set(0, 0, Math.max(1, newW), Math.max(1, newH));
            }
            outBounds.offsetTo(x, y);
        }
    }
}
