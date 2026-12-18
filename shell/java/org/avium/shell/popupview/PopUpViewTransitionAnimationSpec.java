/*
 * Copyright (C) 2024 The Nameless-AOSP Project
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.shell.popupview;

import static android.view.WindowManager.TRANSIT_CHANGE;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.content.Context;
import android.graphics.Rect;
import android.util.Slog;
import android.view.SurfaceControl;
import android.view.animation.AlphaAnimation;
import android.view.animation.Animation;
import android.view.animation.AnimationSet;
import android.view.animation.ClipRectAnimation;
import android.view.animation.Interpolator;
import android.view.animation.LinearInterpolator;
import android.view.animation.PathInterpolator;
import android.view.animation.ScaleAnimation;
import android.view.animation.TranslateAnimation;
import android.window.TransitionInfo;

import com.android.internal.policy.ScreenDecorationsUtils;
import com.android.wm.shell.shared.TransitionUtil;

import java.util.ArrayList;
import java.util.List;

/**
 * Builds synchronized scale, translation, alpha, clip-rect, and corner-radius animation specs for
 * Pop-Up View entry ({@code OPEN}/{@code TO_FRONT}), exit ({@code CLOSE}/{@code TO_BACK}),
 * mode switching ({@code CHANGE}), launch-from-recents, and drag-to-fullscreen expansion.
 */
final class PopUpViewTransitionAnimationSpec {

    private static final String TAG = "PopUpViewTransitionAnimationSpec";

    static final long ANIMATION_DURATION_ENTRY = 340L;
    static final long ANIMATION_DURATION_MODE_CHANGING = 340L;
    static final long ANIMATION_DURATION_EXIT = 150L;

    static final long CHANGE_ANIMATION_DURATION = 360L;
    static final long CHANGE_ANIMATION_FADE_DURATION = 100L;
    static final long CHANGE_ANIMATION_FADE_OFFSET = 20L;

    static final long LAUNCH_FROM_RECENTS_ANIMATION_DURATION = 140L;

    private static final float ENTRY_START_SCALE_RATIO = 0.85f;
    private static final float EXIT_END_SCALE_RATIO = 0.94f;

    private final LinearInterpolator mLinearInterpolator = new LinearInterpolator();

    static final Interpolator INTERPOLATOR_EMPHASIZED_DECELERATE =
            new PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f);
    static final Interpolator INTERPOLATOR_EXIT =
            new PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f);
    static final Interpolator INTERPOLATOR_MODE_CHANGING =
            new PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f);
    static final Interpolator INTERPOLATOR_SCALE_SMOOTH =
            new PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f);
    static final Interpolator INTERPOLATOR_LAUNCH_FROM_RECENTS =
            new PathInterpolator(0.18f, 0.0f, 0.12f, 1.0f);

    private final Context mContext;
    private float mTransitionAnimationScaleSetting = 1.0f;

    /** Bundles an {@link Animation} together with its synchronized corner-radius curve. */
    static final class BuiltAnimation {
        final Animation animation;
        final Interpolator cornerInterpolator;
        final long cornerDuration;
        final float startCornerRadius;
        final float endCornerRadius;

        BuiltAnimation(
                Animation animation,
                Interpolator cornerInterpolator,
                long cornerDuration,
                float startCornerRadius,
                float endCornerRadius) {
            this.animation = animation;
            this.cornerInterpolator = cornerInterpolator;
            this.cornerDuration = cornerDuration;
            this.startCornerRadius = startCornerRadius;
            this.endCornerRadius = endCornerRadius;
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

    private long scaledDuration(long baseMs) {
        return Math.max(0L, (long) (baseMs * mTransitionAnimationScaleSetting));
    }

    /**
     * Elastic entry animation for {@code TRANSIT_OPEN} / {@code TRANSIT_TO_FRONT}:
     * scales {@code 0.85 -> 1.0} (relative to target Pop-Up scale) around window center with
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

        final AlphaAnimation alpha = new AlphaAnimation(liveStart != null ? 0.6f : 0.0f, 1.0f);
        alpha.setInterpolator(INTERPOLATOR_EMPHASIZED_DECELERATE);
        alpha.setDuration(Math.max(1L, (long) (duration * 0.65f)));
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
        final float startRadius = liveStart != null ? liveStart.cornerRadius : endRadius * 0.85f;
        return new BuiltAnimation(
                set, INTERPOLATOR_EMPHASIZED_DECELERATE, duration, startRadius, endRadius);
    }

    /**
     * Smooth shrink + fade-out exit animation for {@code TRANSIT_CLOSE} / {@code TRANSIT_TO_BACK}.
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
        final float endY = startY + (cropH * (startScale - endScale)) * 0.5f;

        final AlphaAnimation alpha = new AlphaAnimation(1.0f, 0.0f);
        alpha.setInterpolator(INTERPOLATOR_EXIT);
        alpha.setDuration(duration);
        set.addAnimation(alpha);

        final ScaleAnimation scale = new ScaleAnimation(startScale, endScale, startScale, endScale);
        scale.setInterpolator(INTERPOLATOR_EXIT);
        scale.setDuration(duration);
        set.addAnimation(scale);

        final TranslateAnimation translate = new TranslateAnimation(startX, endX, startY, endY);
        translate.setInterpolator(INTERPOLATOR_EXIT);
        translate.setDuration(duration);
        set.addAnimation(translate);

        final int appW = pv.mAppBounds.width() > 0 ? pv.mAppBounds.width() : cropW;
        final int appH = pv.mAppBounds.height() > 0 ? pv.mAppBounds.height() : cropH;
        set.initialize(0, 0, appW, appH);

        final float radius = liveStart != null ? liveStart.cornerRadius : pv.mStartCornerRadius;
        return new BuiltAnimation(set, INTERPOLATOR_EXIT, duration, radius, radius);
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
                set, INTERPOLATOR_LAUNCH_FROM_RECENTS, duration, pv.mEndCornerRadius, pv.mEndCornerRadius);
    }

    /**
     * Mode-change animation (Mini <-> Pinned <-> Fullscreen) with corner radius synchronized to
     * the exact same curve and duration as the scale animation.
     */
    BuiltAnimation createModeChangeAnimation(
            @NonNull TransitionInfo.Change change,
            @Nullable PopUpViewTransitionAnimationRunner.LiveFrame liveStart) {
        final TransitionInfo.Change.PopUpView pv = change.mPopUpView;
        final float startScale = liveStart != null && liveStart.scale > 0f
                ? liveStart.scale : pv.mStartScale;
        final float endScale = pv.mEndScale;
        final float startX = liveStart != null ? liveStart.pos.x : pv.mStartPos.x;
        final float startY = liveStart != null ? liveStart.pos.y : pv.mStartPos.y;
        final float startRadius = liveStart != null ? liveStart.cornerRadius : pv.mStartCornerRadius;
        final float endRadius = pv.mEndCornerRadius == 0f
                ? getDisplayCornerRadius() : pv.mEndCornerRadius;

        final AnimationSet set = new AnimationSet(false);
        final Interpolator primaryCurve = INTERPOLATOR_MODE_CHANGING;
        final long primaryDuration = scaledDuration(ANIMATION_DURATION_MODE_CHANGING);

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

        return new BuiltAnimation(set, primaryCurve, primaryDuration, startRadius, endRadius);
    }

    /**
     * Drag-to-fullscreen bounds change adapters with snapshot cross-fade AND synchronized
     * corner-radius interpolation from {@code miniCornerRadius -> displayCornerRadius}.
     */
    List<PopUpViewTransitionAnimationAdapter> createChangeAnimationAdapters(
            @NonNull TransitionInfo info,
            @NonNull SurfaceControl.Transaction startT,
            @Nullable PopUpViewTransitionAnimationRunner.LiveFrame liveStart) {
        final List<PopUpViewTransitionAnimationAdapter> adapters = new ArrayList<>();
        final Rect unionRect = new Rect();
        final float displayCornerRadius = getDisplayCornerRadius();

        for (TransitionInfo.Change change : info.getChanges()) {
            if (change.getMode() == TRANSIT_CHANGE
                    && !change.getStartAbsBounds().equals(change.getEndAbsBounds())) {
                unionRect.union(change.getStartAbsBounds());
                unionRect.union(change.getEndAbsBounds());
                final Animation[] animations = createChangeBoundsAnimations(change, unionRect);
                final SurfaceControl snapshotLeash = getOrCreateScreenshot(change, startT);
                final TransitionInfo.Root root = TransitionUtil.getRootFor(change, info);
                if (snapshotLeash != null) {
                    adapters.add(new PopUpViewTransitionAnimationAdapter.SnapshotAdapter(
                            animations[0], change, snapshotLeash));
                } else {
                    Slog.w(TAG, "No snapshot leash for drag-exit change=" + change);
                }

                final float startRadius = liveStart != null
                        ? liveStart.cornerRadius
                        : (change.mPopUpView != null ? change.mPopUpView.mStartCornerRadius : 0f);
                final float endRadius = (change.mPopUpView != null
                        && change.mPopUpView.mEndCornerRadius > 0f)
                        ? change.mPopUpView.mEndCornerRadius
                        : displayCornerRadius;
                final long radiusDuration = scaledDuration(CHANGE_ANIMATION_DURATION);

                adapters.add(new PopUpViewTransitionAnimationAdapter.BoundsChangeAdapter(
                        animations[1], change, root,
                        INTERPOLATOR_MODE_CHANGING, radiusDuration, startRadius, endRadius));
            }
        }
        return adapters;
    }

    private Animation[] createChangeBoundsAnimations(
            @NonNull TransitionInfo.Change change, @NonNull Rect unionRect) {
        final Rect endAbsBounds = change.getEndAbsBounds();
        final Rect startDragBounds = (change.mPopUpView == null
                || change.mPopUpView.mStartDragBounds.isEmpty())
                ? change.getStartAbsBounds()
                : change.mPopUpView.mStartDragBounds;

        final float widthRatio = Math.max(0.05f,
                (float) startDragBounds.width() / Math.max(1, endAbsBounds.width()));
        final float heightRatio = Math.max(0.05f,
                (float) startDragBounds.height() / Math.max(1, endAbsBounds.height()));
        final float invWidth = 1.0f / widthRatio;
        final float invHeight = 1.0f / heightRatio;

        final long duration = scaledDuration(CHANGE_ANIMATION_DURATION);

        // Snapshot fade-out
        final AnimationSet snapshotSet = new AnimationSet(false);
        final AlphaAnimation fadeOut = new AlphaAnimation(1.0f, 0.0f);
        fadeOut.setInterpolator(mLinearInterpolator);
        fadeOut.setDuration(scaledDuration(CHANGE_ANIMATION_FADE_DURATION));
        fadeOut.setStartOffset(scaledDuration(CHANGE_ANIMATION_FADE_OFFSET));
        snapshotSet.addAnimation(fadeOut);

        final ScaleAnimation snapScale =
                new ScaleAnimation(invWidth, invWidth, invHeight, invHeight);
        snapScale.setInterpolator(INTERPOLATOR_SCALE_SMOOTH);
        snapScale.setDuration(duration);
        snapshotSet.addAnimation(snapScale);
        snapshotSet.initialize(startDragBounds.width(), startDragBounds.height(),
                endAbsBounds.width(), endAbsBounds.height());

        // Target task bounds expansion
        final AnimationSet targetSet = new AnimationSet(false);
        final ScaleAnimation targetScale =
                new ScaleAnimation(widthRatio, 1.0f, heightRatio, 1.0f);
        targetScale.setInterpolator(INTERPOLATOR_EMPHASIZED_DECELERATE);
        targetScale.setDuration(duration);
        targetSet.addAnimation(targetScale);

        final TranslateAnimation translate = new TranslateAnimation(
                startDragBounds.left - endAbsBounds.left, 0.0f,
                startDragBounds.top - endAbsBounds.top, 0.0f);
        translate.setInterpolator(INTERPOLATOR_MODE_CHANGING);
        translate.setDuration(duration);
        targetSet.addAnimation(translate);

        final Rect startRect = new Rect(startDragBounds);
        final Rect endRect = new Rect(endAbsBounds);
        startRect.offsetTo(0, 0);
        endRect.offsetTo(0, 0);
        final ClipRectAnimation clipAnim = new ClipRectAnimation(startRect, endRect);
        clipAnim.setInterpolator(INTERPOLATOR_MODE_CHANGING);
        clipAnim.setDuration(duration);
        targetSet.addAnimation(clipAnim);

        targetSet.initialize(startDragBounds.width(), startDragBounds.height(),
                unionRect.width(), unionRect.height());

        return new Animation[] { snapshotSet, targetSet };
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
