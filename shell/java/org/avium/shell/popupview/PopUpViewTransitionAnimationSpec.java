/*
 * Copyright (C) 2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.shell.popupview;

import static android.view.WindowManager.TRANSIT_CHANGE;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityManager.RunningTaskInfo;
import android.app.WindowConfiguration;
import android.content.Context;
import android.graphics.Rect;
import android.util.Slog;
import android.view.SurfaceControl;
import android.view.animation.AlphaAnimation;
import android.view.animation.Animation;
import android.view.animation.AnimationSet;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.view.animation.ScaleAnimation;
import android.view.animation.TranslateAnimation;
import android.window.TransitionInfo;

import com.android.internal.policy.ScreenDecorationsUtils;
import com.android.wm.shell.shared.TransitionUtil;

import java.util.ArrayList;
import java.util.List;

/**
 * Builds synchronized scale, translation, alpha, clip-rect, and visual-space corner-radius
 * animation specs for Pop-Up View entry ({@code OPEN}/{@code TO_FRONT}), exit
 * ({@code CLOSE}/{@code TO_BACK}), mode switching ({@code CHANGE}: Mini <-> Pinned <-> Fullscreen),
 * launch-from-recents, and drag-to-fullscreen expansion.
 */
final class PopUpViewTransitionAnimationSpec {

    private static final String TAG = "PopUpViewTransitionAnimationSpec";

    static final long ANIMATION_DURATION_ENTRY = 340L;
    static final long ANIMATION_DURATION_TO_PINNED = 320L;
    static final long ANIMATION_DURATION_TO_MINI = 340L;
    static final long ANIMATION_DURATION_TO_FULLSCREEN = 340L;
    static final long ANIMATION_DURATION_EXIT = 220L;

    static final long CHANGE_ANIMATION_DURATION = 340L;
    static final long CHANGE_ANIMATION_FADE_DURATION = 115L;
    static final long CHANGE_ANIMATION_FADE_OFFSET = 12L;

    static final long LAUNCH_FROM_RECENTS_ANIMATION_DURATION = 150L;

    private static final float ENTRY_START_SCALE_RATIO = 0.86f;
    private static final float EXIT_END_SCALE_RATIO = 0.88f;
    private static final float EXIT_TRANSLATE_Y_DP = 10f;

    static final Interpolator INTERPOLATOR_EMPHASIZED_DECELERATE =
            new PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f);
    static final Interpolator INTERPOLATOR_FULLSCREEN_EXPAND =
            new PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f);
    static final Interpolator INTERPOLATOR_EXIT_SCALE =
            new PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f);
    static final Interpolator INTERPOLATOR_EXIT_ALPHA =
            new PathInterpolator(0.3f, 0.0f, 0.8f, 0.15f);
    static final Interpolator INTERPOLATOR_SNAPSHOT_FADE =
            new PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f);
    static final Interpolator INTERPOLATOR_LAUNCH_FROM_RECENTS =
            new PathInterpolator(0.18f, 0.0f, 0.12f, 1.0f);

    /** Silky near-critically-damped spring for Mini -> Pinned shrink-and-glide. */
    static final Interpolator INTERPOLATOR_SPRING_TO_PINNED =
            new SpringInterpolator(0.90f, 9.0f);
    /** Lively expressive spring (~1.9% gentle overshoot) for Pinned -> Mini restore pop-out. */
    static final Interpolator INTERPOLATOR_SPRING_TO_MINI =
            new SpringInterpolator(0.78f, 8.5f);

    private final Context mContext;
    private float mTransitionAnimationScaleSetting = 1.0f;

    /**
     * Analytical normalized damped harmonic oscillator interpolator ({@code g(0) = 0, g(1) = 1}).
     * Produces genuine spring physics while keeping deterministic duration aligned with
     * {@code transition_animation_scale}.
     */
    static final class SpringInterpolator implements Interpolator {
        private final double mZeta;
        private final double mOmega;
        private final double mOmegaD;
        private final double mZetaRatio;
        private final double mEndNorm;

        SpringInterpolator(float dampingRatio, float omega) {
            mZeta = Math.max(0.1, Math.min(0.995, dampingRatio));
            mOmega = Math.max(1.0, omega);
            final double oneMinusZ2 = Math.sqrt(1.0 - mZeta * mZeta);
            mOmegaD = mOmega * oneMinusZ2;
            mZetaRatio = mZeta / oneMinusZ2;
            final double rawEnd = evaluateRaw(1.0);
            mEndNorm = rawEnd > 1e-4 ? rawEnd : 1.0;
        }

        private double evaluateRaw(double t) {
            final double decay = Math.exp(-mZeta * mOmega * t);
            return 1.0 - decay * (Math.cos(mOmegaD * t) + mZetaRatio * Math.sin(mOmegaD * t));
        }

        @Override
        public float getInterpolation(float input) {
            if (input <= 0.0f) {
                return 0.0f;
            }
            if (input >= 1.0f) {
                return 1.0f;
            }
            return (float) (evaluateRaw(input) / mEndNorm);
        }
    }

    /** Bundles an {@link Animation} together with its synchronized corner-radius curve. */
    static final class BuiltAnimation {
        final Animation animation;
        final Interpolator cornerInterpolator;
        final long cornerDuration;
        final float startCornerRadius;
        final float endCornerRadius;
        final float startVisualScale;
        final float endVisualScale;
        final boolean scaleCompensateCornerRadius;

        BuiltAnimation(
                Animation animation,
                Interpolator cornerInterpolator,
                long cornerDuration,
                float startCornerRadius,
                float endCornerRadius) {
            this(animation, cornerInterpolator, cornerDuration, startCornerRadius, endCornerRadius,
                    1.0f, 1.0f, false);
        }

        BuiltAnimation(
                Animation animation,
                Interpolator cornerInterpolator,
                long cornerDuration,
                float startCornerRadius,
                float endCornerRadius,
                float startVisualScale,
                float endVisualScale,
                boolean scaleCompensateCornerRadius) {
            this.animation = animation;
            this.cornerInterpolator = cornerInterpolator;
            this.cornerDuration = cornerDuration;
            this.startCornerRadius = startCornerRadius;
            this.endCornerRadius = endCornerRadius;
            this.startVisualScale = startVisualScale;
            this.endVisualScale = endVisualScale;
            this.scaleCompensateCornerRadius = scaleCompensateCornerRadius;
        }
    }

    PopUpViewTransitionAnimationSpec(@NonNull Context context) {
        mContext = context;
    }

    void setAnimScaleSetting(float scale) {
        mTransitionAnimationScaleSetting = Math.max(0.0f, scale);
    }

    private float getDisplayCornerRadius() {
        return ScreenDecorationsUtils.getWindowCornerRadius(mContext);
    }

    private float dpToPx(float dp) {
        return dp * mContext.getResources().getDisplayMetrics().density;
    }

    private long scaledDuration(long baseMs) {
        return Math.max(0L, (long) (baseMs * mTransitionAnimationScaleSetting));
    }

    /**
     * Expressive entry animation for {@code TRANSIT_OPEN} / {@code TRANSIT_TO_FRONT}:
     * scales {@code 0.86 -> 1.0} (relative to target Pop-Up scale) around window center with
     * smooth alpha fade-in and synchronized corner radius.
     */
    BuiltAnimation createEntryAnimation(
            @NonNull TransitionInfo.Change change,
            @Nullable PopUpViewTransitionAnimationRunner.LiveFrame liveStart) {
        final long duration = scaledDuration(ANIMATION_DURATION_ENTRY);
        final AnimationSet set = new AnimationSet(false);

        final TransitionInfo.Change.PopUpView pv = change.mPopUpView;
        final float endScale = pv.mEndScale > 0f ? pv.mEndScale : 1.0f;
        final float startScale = liveStart != null && liveStart.scale > 0f
                ? liveStart.scale
                : endScale * ENTRY_START_SCALE_RATIO;

        final int cropW = pv.mWindowCrop.width() > 0
                ? pv.mWindowCrop.width() : change.getEndAbsBounds().width();
        final int cropH = pv.mWindowCrop.height() > 0
                ? pv.mWindowCrop.height() : change.getEndAbsBounds().height();

        final float endX = pv.mEndPos.x;
        final float endY = pv.mEndPos.y;
        final float startX = liveStart != null
                ? liveStart.pos.x
                : endX + (cropW * (endScale - startScale)) * 0.5f;
        final float startY = liveStart != null
                ? liveStart.pos.y
                : endY + (cropH * (endScale - startScale)) * 0.5f;

        final AlphaAnimation alpha = new AlphaAnimation(liveStart != null ? 0.65f : 0.0f, 1.0f);
        alpha.setInterpolator(INTERPOLATOR_EMPHASIZED_DECELERATE);
        alpha.setDuration(Math.max(1L, (long) (duration * 0.60f)));
        set.addAnimation(alpha);

        final ScaleAnimation scale = new ScaleAnimation(startScale, endScale, startScale, endScale);
        scale.setInterpolator(INTERPOLATOR_EMPHASIZED_DECELERATE);
        scale.setDuration(duration);
        set.addAnimation(scale);

        final TranslateAnimation translate = new TranslateAnimation(startX, endX, startY, endY);
        translate.setInterpolator(INTERPOLATOR_EMPHASIZED_DECELERATE);
        translate.setDuration(duration);
        set.addAnimation(translate);

        final int appW = pv.mAppBounds.width() > 0 ? pv.mAppBounds.width() : cropW;
        final int appH = pv.mAppBounds.height() > 0 ? pv.mAppBounds.height() : cropH;
        set.initialize(0, 0, appW, appH);

        final float endRadius = pv.mEndCornerRadius;
        final float startRadius = liveStart != null ? liveStart.cornerRadius : endRadius * 0.88f;
        return new BuiltAnimation(
                set, INTERPOLATOR_EMPHASIZED_DECELERATE, duration, startRadius, endRadius);
    }

    /**
     * Smooth shrink + gentle settle + accelerated fade-out exit animation for
     * {@code TRANSIT_CLOSE} / {@code TRANSIT_TO_BACK}.
     */
    BuiltAnimation createFadeOutAnimation(
            @NonNull TransitionInfo.Change change,
            @Nullable PopUpViewTransitionAnimationRunner.LiveFrame liveStart) {
        final long duration = scaledDuration(ANIMATION_DURATION_EXIT);
        final AnimationSet set = new AnimationSet(false);

        final TransitionInfo.Change.PopUpView pv = change.mPopUpView;
        final float startScale = liveStart != null && liveStart.scale > 0f
                ? liveStart.scale
                : (pv.mStartScale > 0f ? pv.mStartScale : 1.0f);
        final float endScale = startScale * EXIT_END_SCALE_RATIO;

        final int cropW = pv.mWindowCrop.width() > 0
                ? pv.mWindowCrop.width() : change.getStartAbsBounds().width();
        final int cropH = pv.mWindowCrop.height() > 0
                ? pv.mWindowCrop.height() : change.getStartAbsBounds().height();

        final float startX = liveStart != null ? liveStart.pos.x : pv.mStartPos.x;
        final float startY = liveStart != null ? liveStart.pos.y : pv.mStartPos.y;
        final float endX = startX + (cropW * (startScale - endScale)) * 0.5f;
        final float endY = startY + (cropH * (startScale - endScale)) * 0.5f
                + dpToPx(EXIT_TRANSLATE_Y_DP);

        final AlphaAnimation alpha = new AlphaAnimation(1.0f, 0.0f);
        alpha.setInterpolator(INTERPOLATOR_EXIT_ALPHA);
        alpha.setDuration(Math.max(1L, (long) (duration * 0.90f)));
        set.addAnimation(alpha);

        final ScaleAnimation scale = new ScaleAnimation(startScale, endScale, startScale, endScale);
        scale.setInterpolator(INTERPOLATOR_EXIT_SCALE);
        scale.setDuration(duration);
        set.addAnimation(scale);

        final TranslateAnimation translate = new TranslateAnimation(startX, endX, startY, endY);
        translate.setInterpolator(INTERPOLATOR_EXIT_SCALE);
        translate.setDuration(duration);
        set.addAnimation(translate);

        final int appW = pv.mAppBounds.width() > 0 ? pv.mAppBounds.width() : cropW;
        final int appH = pv.mAppBounds.height() > 0 ? pv.mAppBounds.height() : cropH;
        set.initialize(0, 0, appW, appH);

        final float radius = liveStart != null ? liveStart.cornerRadius : pv.mStartCornerRadius;
        return new BuiltAnimation(set, INTERPOLATOR_EXIT_SCALE, duration, radius, radius);
    }

    BuiltAnimation createLaunchFromRecentsAnimation(
            @NonNull TransitionInfo.Change change,
            @Nullable PopUpViewTransitionAnimationRunner.LiveFrame liveStart) {
        final long duration = scaledDuration(LAUNCH_FROM_RECENTS_ANIMATION_DURATION);
        final AnimationSet set = new AnimationSet(false);
        final TransitionInfo.Change.PopUpView pv = change.mPopUpView;

        final float endScale = pv.mEndScale > 0f ? pv.mEndScale : 1.0f;
        final float startScale = liveStart != null && liveStart.scale > 0f
                ? liveStart.scale : endScale * 0.96f;
        final ScaleAnimation scale = new ScaleAnimation(startScale, endScale, startScale, endScale);
        scale.setInterpolator(INTERPOLATOR_LAUNCH_FROM_RECENTS);
        scale.setDuration(duration);
        set.addAnimation(scale);

        final float contentW = !pv.mWindowCrop.isEmpty()
                ? pv.mWindowCrop.width() : pv.mAppBounds.width();
        final float contentH = !pv.mWindowCrop.isEmpty()
                ? pv.mWindowCrop.height() : pv.mAppBounds.height();
        final float startX = liveStart != null
                ? liveStart.pos.x
                : pv.mEndPos.x + (contentW * (endScale - startScale)) * 0.5f;
        final float startY = liveStart != null
                ? liveStart.pos.y
                : pv.mEndPos.y + (contentH * (endScale - startScale)) * 0.5f;
        final TranslateAnimation translate =
                new TranslateAnimation(startX, pv.mEndPos.x, startY, pv.mEndPos.y);
        translate.setInterpolator(INTERPOLATOR_LAUNCH_FROM_RECENTS);
        translate.setDuration(duration);
        set.addAnimation(translate);

        set.setDuration(duration);
        set.initialize(0, 0, pv.mAppBounds.width(), pv.mAppBounds.height());

        return new BuiltAnimation(
                set, INTERPOLATOR_LAUNCH_FROM_RECENTS, duration,
                pv.mEndCornerRadius, pv.mEndCornerRadius);
    }

    /**
     * Direction-aware mode-change animation (Mini -> Pinned, Pinned -> Mini, Pop-Up -> Fullscreen)
     * with tailored spring/decelerate curves and visual-space corner-radius compensation so
     * rounded corners stay razor-sharp across dramatic scale changes.
     */
    BuiltAnimation createModeChangeAnimation(
            @NonNull TransitionInfo.Change change,
            @Nullable PopUpViewTransitionAnimationRunner.LiveFrame liveStart) {
        final TransitionInfo.Change.PopUpView pv = change.mPopUpView;
        final float startScale = liveStart != null && liveStart.scale > 0f
                ? liveStart.scale
                : (pv.mStartScale > 0f ? pv.mStartScale : 1.0f);
        final float endScale = pv.mEndScale > 0f ? pv.mEndScale : 1.0f;
        final float startX = liveStart != null ? liveStart.pos.x : pv.mStartPos.x;
        final float startY = liveStart != null ? liveStart.pos.y : pv.mStartPos.y;
        final float startRadius = liveStart != null ? liveStart.cornerRadius : pv.mStartCornerRadius;

        final RunningTaskInfo taskInfo = change.getTaskInfo();
        final int targetMode = taskInfo != null ? taskInfo.getWindowingMode() : 0;
        final boolean isToPinned = WindowConfiguration.isPinnedExtWindowMode(targetMode);
        final boolean isToMini = WindowConfiguration.isMiniExtWindowMode(targetMode);
        final boolean isToFullscreen = !WindowConfiguration.isPopUpWindowMode(targetMode)
                || (pv.mEndCornerRadius == 0f && endScale >= 0.99f);

        final float endRadius = isToFullscreen && pv.mEndCornerRadius == 0f
                ? getDisplayCornerRadius() : pv.mEndCornerRadius;

        final Interpolator primaryCurve;
        final Interpolator cornerCurve;
        final long primaryDuration;
        if (isToFullscreen) {
            primaryCurve = INTERPOLATOR_FULLSCREEN_EXPAND;
            cornerCurve = INTERPOLATOR_FULLSCREEN_EXPAND;
            primaryDuration = scaledDuration(ANIMATION_DURATION_TO_FULLSCREEN);
        } else if (isToPinned) {
            primaryCurve = INTERPOLATOR_SPRING_TO_PINNED;
            cornerCurve = INTERPOLATOR_FULLSCREEN_EXPAND;
            primaryDuration = scaledDuration(ANIMATION_DURATION_TO_PINNED);
        } else if (isToMini && endScale > startScale) {
            // Pinned -> Mini restore: lively expressive spring pop-out.
            primaryCurve = INTERPOLATOR_SPRING_TO_MINI;
            cornerCurve = INTERPOLATOR_FULLSCREEN_EXPAND;
            primaryDuration = scaledDuration(ANIMATION_DURATION_TO_MINI);
        } else {
            primaryCurve = INTERPOLATOR_EMPHASIZED_DECELERATE;
            cornerCurve = INTERPOLATOR_EMPHASIZED_DECELERATE;
            primaryDuration = scaledDuration(ANIMATION_DURATION_TO_MINI);
        }

        final AnimationSet set = new AnimationSet(false);
        final ScaleAnimation scale = new ScaleAnimation(startScale, endScale, startScale, endScale);
        scale.setInterpolator(primaryCurve);
        scale.setDuration(primaryDuration);
        set.addAnimation(scale);

        final TranslateAnimation translate =
                new TranslateAnimation(startX, pv.mEndPos.x, startY, pv.mEndPos.y);
        translate.setInterpolator(primaryCurve);
        translate.setDuration(primaryDuration);
        set.addAnimation(translate);

        set.setDuration(primaryDuration);
        set.initialize(0, 0, pv.mAppBounds.width(), pv.mAppBounds.height());

        return new BuiltAnimation(
                set, cornerCurve, primaryDuration,
                startRadius, endRadius,
                startScale, endScale,
                /* scaleCompensateCornerRadius= */ true);
    }

    /**
     * Distortion-free drag-to-fullscreen expansion adapters with uniform cover scale, live crop,
     * visual-space corner-radius morph ({@code miniVisualRadius -> displayCornerRadius}), and
     * smooth snapshot cross-fade in the first ~35% of expansion.
     */
    List<PopUpViewTransitionAnimationAdapter> createChangeAnimationAdapters(
            @NonNull TransitionInfo info,
            @NonNull SurfaceControl.Transaction startT,
            @Nullable PopUpViewTransitionAnimationRunner.LiveFrame liveStart) {
        final List<PopUpViewTransitionAnimationAdapter> adapters = new ArrayList<>();
        final float displayCornerRadius = getDisplayCornerRadius();
        final long expandDuration = scaledDuration(CHANGE_ANIMATION_DURATION);
        final long fadeOffset = scaledDuration(CHANGE_ANIMATION_FADE_OFFSET);
        final long fadeDuration = scaledDuration(CHANGE_ANIMATION_FADE_DURATION);

        for (TransitionInfo.Change change : info.getChanges()) {
            if (change.getMode() == TRANSIT_CHANGE
                    && !change.getStartAbsBounds().equals(change.getEndAbsBounds())) {
                final Rect endAbsBounds = change.getEndAbsBounds();
                final Rect startDragBounds = new Rect(
                        (change.mPopUpView == null
                                || change.mPopUpView.mStartDragBounds.isEmpty())
                                ? change.getStartAbsBounds()
                                : change.mPopUpView.mStartDragBounds);
                if (liveStart != null && liveStart.scale > 0f && !change.getStartAbsBounds().isEmpty()) {
                    final int liveW = Math.max(1,
                            Math.round(change.getStartAbsBounds().width() * liveStart.scale));
                    final int liveH = Math.max(1,
                            Math.round(change.getStartAbsBounds().height() * liveStart.scale));
                    startDragBounds.set(
                            liveStart.pos.x, liveStart.pos.y,
                            liveStart.pos.x + liveW, liveStart.pos.y + liveH);
                }

                final float widthRatio = (float) startDragBounds.width()
                        / Math.max(1, endAbsBounds.width());
                final float heightRatio = (float) startDragBounds.height()
                        / Math.max(1, endAbsBounds.height());
                final float coverStartScale = Math.max(0.15f,
                        Math.min(1.0f, Math.max(widthRatio, heightRatio)));

                final SurfaceControl snapshotLeash = getOrCreateScreenshot(change, startT);
                final TransitionInfo.Root root = TransitionUtil.getRootFor(change, info);
                if (snapshotLeash != null) {
                    final Rect startTaskBounds = change.getStartAbsBounds();
                    final int snapW = !startTaskBounds.isEmpty()
                            ? startTaskBounds.width() : startDragBounds.width();
                    final int snapH = !startTaskBounds.isEmpty()
                            ? startTaskBounds.height() : startDragBounds.height();
                    adapters.add(new PopUpViewTransitionAnimationAdapter.SnapshotAdapter(
                            change, snapshotLeash, startDragBounds, endAbsBounds,
                            snapW, snapH, coverStartScale,
                            INTERPOLATOR_FULLSCREEN_EXPAND, expandDuration,
                            INTERPOLATOR_SNAPSHOT_FADE, fadeOffset, fadeDuration));
                } else {
                    Slog.w(TAG, "No snapshot leash for drag-exit change=" + change);
                }

                final float startLocalRadius = liveStart != null
                        ? liveStart.cornerRadius
                        : (change.mPopUpView != null ? change.mPopUpView.mStartCornerRadius : 0f);
                final float startMiniScale = liveStart != null && liveStart.scale > 0f
                        ? liveStart.scale
                        : (change.mPopUpView != null && change.mPopUpView.mStartScale > 0f
                                ? change.mPopUpView.mStartScale
                                : Math.min(widthRatio, heightRatio));
                final float startVisualRadius = Math.max(0f, startLocalRadius * startMiniScale);
                final float endRadius = (change.mPopUpView != null
                        && change.mPopUpView.mEndCornerRadius > 0f)
                        ? change.mPopUpView.mEndCornerRadius
                        : displayCornerRadius;

                adapters.add(new PopUpViewTransitionAnimationAdapter.BoundsChangeAdapter(
                        change, root, startDragBounds, coverStartScale,
                        INTERPOLATOR_FULLSCREEN_EXPAND, expandDuration,
                        startVisualRadius, endRadius, snapshotLeash != null));
            }
        }
        return adapters;
    }

    @Nullable
    private static SurfaceControl getOrCreateScreenshot(
            @NonNull TransitionInfo.Change change, @NonNull SurfaceControl.Transaction t) {
        final SurfaceControl snapshot = change.getSnapshot();
        if (snapshot != null && snapshot.isValid()) {
            t.reparent(snapshot, change.getLeash());
        }
        return snapshot;
    }
}
