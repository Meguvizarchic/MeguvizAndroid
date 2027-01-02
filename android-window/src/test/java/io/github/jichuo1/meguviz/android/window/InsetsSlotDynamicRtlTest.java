// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.window;

import android.app.Activity;
import android.content.pm.ApplicationInfo;
import android.os.Looper;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import io.github.jichuo1.meguviz.android.runtime.core.FrameDriver;
import io.github.jichuo1.meguviz.android.runtime.core.FrameScheduler;
import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {27, 29, 30, 37})
public class InsetsSlotDynamicRtlTest {
    private ActivityController<Activity> controller;
    private Activity activity;
    private FrameLayout root;
    private FrameScheduler scheduler;
    private WindowSession session;
    private final List<Throwable> errors = new ArrayList<>();
    private int previousFlags;

    @Before public void setUp() {
        controller = Robolectric.buildActivity(Activity.class).setup().visible();
        activity = controller.get();
        previousFlags = activity.getApplicationInfo().flags;
        activity.getApplicationInfo().flags |= ApplicationInfo.FLAG_SUPPORTS_RTL;
        root = new FrameLayout(activity);
        activity.setContentView(root);
        OwnerDispatcher owner = new OwnerDispatcher() {
            private final Thread thread = Thread.currentThread();
            @Override public boolean isOwnerThread() { return Thread.currentThread() == thread; }
            @Override public boolean post(Runnable callback) { callback.run(); return true; }
            @Override public void remove(Runnable callback) { }
        };
        FrameDriver driver = new FrameDriver() {
            @Override public boolean request(Callback callback) { return true; }
            @Override public void remove(Callback callback) { }
        };
        scheduler = new FrameScheduler(owner, driver, errors::add, 4);
        session = WindowSession.open(owner, scheduler, activity.getWindow(), activity,
                "rtl-rebase", WindowSession.Permission.APPLY_LOCAL, errors::add);
        session.setStarted(true);
        assertTrue(root.isAttachedToWindow());
    }

    @After public void tearDown() {
        if (session != null) session.close();
        if (scheduler != null) scheduler.close();
        if (activity != null) activity.getApplicationInfo().flags = previousFlags;
        if (controller != null) controller.pause().stop().destroy();
    }

    @Test public void postFirstApplyDynamicRtlFlipAndRoundTripRebaseWithoutDrift() {
        // 1. Non-relative padding: apply non-zero insets in LTR, then flip LTR -> RTL -> LTR,
        //    and finally flip to RTL and close without another insets dispatch.
        FrameLayout container = new FrameLayout(activity);
        container.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        View target = new View(activity);
        target.setPadding(3, 5, 11, 13);
        container.addView(target);
        root.addView(container);
        measureContainer(container);
        assertTrue(target.isLayoutDirectionResolved());
        assertEquals(View.LAYOUT_DIRECTION_LTR, target.getLayoutDirection());

        ViewScope scope = session.scope(target);
        InsetsSlot slot = InsetsSlot.claimExclusive(scope);
        InsetsSlot.LocalLayout padding = slot.applyPaddingToOwnedContainer(WindowInsetsCompat.Type.systemBars());
        AtomicReference<InsetsValue> delivered = new AtomicReference<>();
        slot.observe(snapshot -> delivered.set(snapshot.combined(WindowInsetsCompat.Type.systemBars())));

        WindowInsetsCompat nonZeroInsets = new WindowInsetsCompat.Builder(attachedRootInsets())
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(4, 6, 8, 10)).build();
        ViewCompat.dispatchApplyWindowInsets(target, nonZeroInsets);
        assertTrue("initial LTR dispatch must succeed: " + errors, errors.isEmpty());
        InsetsValue bars = delivered.get();
        assertNotNull(bars);
        assertEquals(3 + bars.left, target.getPaddingStart());
        assertEquals(11 + bars.right, target.getPaddingEnd());
        assertEquals(3 + bars.left, target.getPaddingLeft());
        assertEquals(11 + bars.right, target.getPaddingRight());

        // Dynamic LTR -> RTL flip AFTER first apply: physical baseline (left=3, right=11) must
        // rebase cleanly in relative coordinates without drifting or throwing.
        container.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        measureContainer(container);
        assertEquals(View.LAYOUT_DIRECTION_RTL, target.getLayoutDirection());
        ViewCompat.dispatchApplyWindowInsets(target, nonZeroInsets);
        assertTrue("post-apply LTR->RTL flip must not fail ViewScope: " + errors, errors.isEmpty());
        assertFalse(scope.lifecycle().isClosed());
        assertEquals(11 + bars.right, target.getPaddingStart());
        assertEquals(3 + bars.left, target.getPaddingEnd());
        assertEquals(3 + bars.left, target.getPaddingLeft());
        assertEquals(11 + bars.right, target.getPaddingRight());

        // Flip back RTL -> LTR and re-apply.
        container.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        measureContainer(container);
        assertEquals(View.LAYOUT_DIRECTION_LTR, target.getLayoutDirection());
        ViewCompat.dispatchApplyWindowInsets(target, nonZeroInsets);
        assertTrue("RTL->LTR round-trip must not fail ViewScope: " + errors, errors.isEmpty());
        assertEquals(3 + bars.left, target.getPaddingStart());
        assertEquals(11 + bars.right, target.getPaddingEnd());

        // Flip LTR -> RTL and close directly without an intervening insets dispatch:
        // original physical edges (left=3, top=5, right=11, bottom=13) must be restored.
        container.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        measureContainer(container);
        padding.close();
        assertEquals(11, target.getPaddingStart());
        assertEquals(3, target.getPaddingEnd());
        assertEquals(3, target.getPaddingLeft());
        assertEquals(11, target.getPaddingRight());
        assertEquals(5, target.getPaddingTop());
        assertEquals(13, target.getPaddingBottom());
        slot.close();
        scope.close();
        root.removeView(container);

        // 2. Non-relative padding with initial zero-inset dispatch (no write() yet), followed by
        //    dynamic LTR -> RTL flip and non-zero insets dispatch.
        FrameLayout zeroContainer = new FrameLayout(activity);
        zeroContainer.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        View zeroTarget = new View(activity);
        zeroTarget.setPadding(3, 5, 11, 13);
        zeroContainer.addView(zeroTarget);
        root.addView(zeroContainer);
        measureContainer(zeroContainer);

        ViewScope zeroScope = session.scope(zeroTarget);
        InsetsSlot zeroSlot = InsetsSlot.claimExclusive(zeroScope);
        zeroSlot.applyPaddingToOwnedContainer(WindowInsetsCompat.Type.systemBars());
        AtomicReference<InsetsValue> zeroDelivered = new AtomicReference<>();
        zeroSlot.observe(snapshot -> zeroDelivered.set(snapshot.combined(WindowInsetsCompat.Type.systemBars())));

        WindowInsetsCompat zeroInsets = new WindowInsetsCompat.Builder(attachedRootInsets())
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.NONE).build();
        ViewCompat.dispatchApplyWindowInsets(zeroTarget, zeroInsets);
        assertTrue(errors.isEmpty());

        zeroContainer.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        measureContainer(zeroContainer);
        ViewCompat.dispatchApplyWindowInsets(zeroTarget, nonZeroInsets);
        assertTrue("LTR->RTL flip after zero-inset first dispatch must succeed: " + errors, errors.isEmpty());
        InsetsValue afterZeroBars = zeroDelivered.get();
        assertEquals(11 + afterZeroBars.right, zeroTarget.getPaddingStart());
        assertEquals(3 + afterZeroBars.left, zeroTarget.getPaddingEnd());
        zeroSlot.close();
        zeroScope.close();
        root.removeView(zeroContainer);

        // 3. Relative baseline (setPaddingRelative) must preserve logical start/end across LTR -> RTL.
        FrameLayout relContainer = new FrameLayout(activity);
        relContainer.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        View relTarget = new View(activity);
        relTarget.setPaddingRelative(3, 5, 11, 13);
        relContainer.addView(relTarget);
        root.addView(relContainer);
        measureContainer(relContainer);

        ViewScope relScope = session.scope(relTarget);
        InsetsSlot relSlot = InsetsSlot.claimExclusive(relScope);
        relSlot.applyPaddingToOwnedContainer(WindowInsetsCompat.Type.systemBars());
        ViewCompat.dispatchApplyWindowInsets(relTarget, nonZeroInsets);
        assertEquals(3 + bars.left, relTarget.getPaddingStart());
        assertEquals(11 + bars.right, relTarget.getPaddingEnd());

        relContainer.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        measureContainer(relContainer);
        ViewCompat.dispatchApplyWindowInsets(relTarget, nonZeroInsets);
        assertTrue("relative baseline across RTL flip must succeed: " + errors, errors.isEmpty());
        assertEquals(3 + bars.right, relTarget.getPaddingStart());
        assertEquals(11 + bars.left, relTarget.getPaddingEnd());
        relSlot.close();
        relScope.close();
        root.removeView(relContainer);

        // 4. Non-relative margins also rebase cleanly on post-apply LTR -> RTL flip.
        FrameLayout marginContainer = new FrameLayout(activity);
        marginContainer.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        View marginTarget = new View(activity);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(40, 40);
        lp.setMargins(3, 5, 11, 13);
        marginTarget.setLayoutParams(lp);
        marginContainer.addView(marginTarget);
        root.addView(marginContainer);
        measureContainer(marginContainer);

        ViewScope marginScope = session.scope(marginTarget);
        InsetsSlot marginSlot = InsetsSlot.claimExclusive(marginScope);
        InsetsSlot.LocalLayout margins = marginSlot.applyMarginsToOwnedContainer(WindowInsetsCompat.Type.systemBars());
        ViewCompat.dispatchApplyWindowInsets(marginTarget, nonZeroInsets);
        assertEquals(3 + bars.left, ((FrameLayout.LayoutParams) marginTarget.getLayoutParams()).getMarginStart());
        assertEquals(11 + bars.right, ((FrameLayout.LayoutParams) marginTarget.getLayoutParams()).getMarginEnd());

        marginContainer.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        measureContainer(marginContainer);
        ViewCompat.dispatchApplyWindowInsets(marginTarget, nonZeroInsets);
        assertTrue("post-apply margin LTR->RTL flip must succeed: " + errors, errors.isEmpty());
        assertEquals(11 + bars.right, ((FrameLayout.LayoutParams) marginTarget.getLayoutParams()).getMarginStart());
        assertEquals(3 + bars.left, ((FrameLayout.LayoutParams) marginTarget.getLayoutParams()).getMarginEnd());
        margins.close();
        assertEquals(11, ((FrameLayout.LayoutParams) marginTarget.getLayoutParams()).getMarginStart());
        assertEquals(3, ((FrameLayout.LayoutParams) marginTarget.getLayoutParams()).getMarginEnd());
        marginSlot.close();
        marginScope.close();
        root.removeView(marginContainer);

        // 5. External write before RTL flip must still be detected and rejected instead of silently rebased.
        FrameLayout extContainer = new FrameLayout(activity);
        extContainer.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        View extTarget = new View(activity);
        extTarget.setPadding(3, 5, 11, 13);
        extContainer.addView(extTarget);
        root.addView(extContainer);
        measureContainer(extContainer);

        ViewScope extScope = session.scope(extTarget);
        InsetsSlot extSlot = InsetsSlot.claimExclusive(extScope);
        extSlot.applyPaddingToOwnedContainer(WindowInsetsCompat.Type.systemBars());
        ViewCompat.dispatchApplyWindowInsets(extTarget, nonZeroInsets);
        assertTrue(errors.isEmpty());

        extTarget.setPadding(99, 99, 99, 99);
        extContainer.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        measureContainer(extContainer);
        ViewCompat.dispatchApplyWindowInsets(extTarget, nonZeroInsets);
        assertEquals("external padding change before RTL flip must still fail fast", 1, errors.size());
        assertTrue(errors.get(0) instanceof IllegalStateException);
        extSlot.close();
        extScope.close();
        root.removeView(extContainer);
    }

    private static void measureContainer(FrameLayout container) {
        container.measure(View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY));
        container.layout(0, 0, 100, 100);
    }

    private WindowInsetsCompat attachedRootInsets() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue(root.isAttachedToWindow());
        WindowInsets platform = root.getRootWindowInsets();
        assertNotNull("Attached window must have dispatched real platform insets", platform);
        return WindowInsetsCompat.toWindowInsetsCompat(platform, root);
    }
}
