// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.window;

import android.app.Activity;
import android.view.View;
import android.view.Window;
import android.widget.FrameLayout;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import io.github.jichuo1.meguviz.android.runtime.core.*;
import io.github.jichuo1.meguviz.android.runtime.resources.ResourceState;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {27, 29, 30, 37})
public class WindowPlatformTest {
    private ActivityController<Activity> controller;
    private Activity activity;
    private FrameLayout root;
    private Owner owner;
    private Driver driver;
    private FrameScheduler scheduler;
    private WindowSession session;
    private final List<Throwable> errors = new ArrayList<>();
    @Before public void setUp() {
        controller = Robolectric.buildActivity(Activity.class).setup().visible(); activity = controller.get();
        root = new FrameLayout(activity); activity.setContentView(root);
        owner = new Owner(); driver = new Driver(); scheduler = new FrameScheduler(owner, driver, errors::add, 4);
        session = WindowSession.open(owner, scheduler, activity.getWindow(), activity, "test", WindowSession.Permission.OWN_WINDOW, errors::add);
        session.setStarted(true); assertTrue(root.isAttachedToWindow());
    }
    @After public void tearDown() { if (session != null) session.close(); if (scheduler != null) scheduler.close(); if (controller != null) controller.pause().stop().destroy(); }
    @Test public void rebindDetachPreDrawAndCloseRejectOldResults() {
        View view = new View(activity); root.addView(view); ViewScope scope = session.scope(view);
        BindingLease first = scope.binding(ResourceState.ALL); AtomicInteger commits = new AtomicInteger();
        assertEquals(LifecycleScope.CommitResult.COMPLETED, scope.commit(first, commits::incrementAndGet));
        scope.rebind(); assertTrue(first.isClosed()); assertEquals(LifecycleScope.CommitResult.STALE, scope.commit(first, commits::incrementAndGet));
        BindingLease attached = scope.binding(0); root.removeView(view);
        assertEquals(LifecycleScope.State.SUSPENDED, scope.lifecycle().state());
        assertEquals(LifecycleScope.CommitResult.STALE, scope.commit(attached, commits::incrementAndGet));
        root.addView(view); assertEquals(LifecycleScope.State.ACTIVE, scope.lifecycle().state());
        BindingLease current = scope.binding(0); scope.close();
        assertEquals(LifecycleScope.CommitResult.STALE, scope.commit(current, commits::incrementAndGet)); assertEquals(1, commits.get());

        View preDrawView = new View(activity); root.addView(preDrawView); ViewScope preDrawScope = session.scope(preDrawView);
        AtomicInteger calls = new AtomicInteger(); Registration lease = ObserverRegistration.onPreDraw(preDrawScope, calls::incrementAndGet);
        root.getViewTreeObserver().dispatchOnPreDraw(); assertEquals(1, calls.get());
        root.removeView(preDrawView); root.getViewTreeObserver().dispatchOnPreDraw(); assertEquals(1, calls.get());
        root.addView(preDrawView); root.getViewTreeObserver().dispatchOnPreDraw(); assertEquals(2, calls.get());
        lease.close(); preDrawScope.close(); root.getViewTreeObserver().dispatchOnPreDraw(); assertEquals(2, calls.get());
        assertEquals(0, preDrawScope.lifecycle().registrationCount());
    }
    @Test public void callbackLeaseAndSharedSchedulerSurviveSessionClose() {
        Window window = activity.getWindow(); Window.Callback original = window.getCallback();
        WindowCallbackLease lease = WindowCallbackLease.install(session, WindowPlatformTest::wrapper);
        Window.Callback installed = window.getCallback(); assertNotSame(original, installed);
        Window.Callback later = wrapper(installed); window.setCallback(later); lease.close(); assertSame(later, window.getCallback());
        window.setCallback(original);
        WindowCallbackLease own = WindowCallbackLease.install(session, WindowPlatformTest::wrapper); own.close(); assertSame(original, window.getCallback());

        AtomicInteger calls = new AtomicInteger();
        WindowSession.WindowFrameChannel channel = session.openFrameChannel(new Object(), (tick, quota) -> { calls.incrementAndGet(); return 1; }, 1);
        session.setStarted(false); channel.requestFrame(); assertNull(driver.pending);
        session.setStarted(true); assertNotNull(driver.pending); driver.fire(); assertEquals(1, calls.get()); assertNull(driver.pending);
        FrameScheduler.FrameChannel unrelated = scheduler.openChannel(new Object(), (tick, quota) -> { calls.incrementAndGet(); return 1; }, 1);
        unrelated.requestFrame(); session.close(); driver.fire(); assertEquals(2, calls.get());
    }
    @Test public void insetsApplicationAndLocalObserverDoNotConsumeOrAccumulate() {
        View view = new View(activity); root.addView(view); view.setPaddingRelative(1, 2, 3, 4);
        ViewScope scope = session.scope(view); InsetsSlot slot = InsetsSlot.claimExclusive(scope);
        assertThrows(IllegalStateException.class, () -> InsetsSlot.claimExclusive(scope));
        InsetsSlot.LocalLayout padding = slot.applyPaddingToOwnedContainer(WindowInsetsCompat.Type.systemBars());
        AtomicInteger observed = new AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<InsetsValue> delivered = new java.util.concurrent.atomic.AtomicReference<>();
        slot.observe(snapshot -> {
            assertEquals(activity.getApplicationInfo().targetSdkVersion, snapshot.hostTargetSdk);
            delivered.set(snapshot.combined(WindowInsetsCompat.Type.systemBars())); observed.incrementAndGet();
        });
        WindowInsetsCompat insets = new WindowInsetsCompat.Builder(attachedRootInsets())
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(4, 5, 6, 7)).build();
        assertFalse("Fixture must provide unconsumed input", insets.isConsumed());
        WindowInsetsCompat returned = ViewCompat.dispatchApplyWindowInsets(view, insets);
        assertFalse(returned.isConsumed()); assertNotNull(delivered.get());
        assertEquals(2 + delivered.get().top, view.getPaddingTop());
        assertEquals(4 + delivered.get().bottom, view.getPaddingBottom()); assertTrue(delivered.get().top > 0);
        ViewCompat.dispatchApplyWindowInsets(view, insets); assertEquals(2 + delivered.get().top, view.getPaddingTop());
        view.setPaddingRelative(10, 20, 30, 40); padding.rebaseBaseline(); ViewCompat.dispatchApplyWindowInsets(view, insets);
        assertEquals(20 + delivered.get().top, view.getPaddingTop()); assertTrue(observed.get() >= 3);
        slot.handOffToExternalOwner(); assertEquals(20, view.getPaddingTop());
        AtomicInteger external = new AtomicInteger(); ViewCompat.setOnApplyWindowInsetsListener(view, (target, value) -> { external.incrementAndGet(); return value; });
        scope.close(); ViewCompat.dispatchApplyWindowInsets(view, insets); assertEquals(1, external.get());
        root.removeView(view);

        View first = new View(activity); View sibling = new View(activity); root.addView(first); root.addView(sibling);
        InsetsSlot siblingSlot = InsetsSlot.claimExclusive(session.scope(first));
        AtomicInteger firstCalls = new AtomicInteger(); AtomicInteger siblingCalls = new AtomicInteger();
        siblingSlot.observe(snapshot -> firstCalls.incrementAndGet());
        ViewCompat.setOnApplyWindowInsetsListener(sibling, (target, value) -> { assertFalse(value.isConsumed()); siblingCalls.incrementAndGet(); return value; });
        WindowInsetsCompat input = new WindowInsetsCompat.Builder(attachedRootInsets())
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(2, 3, 4, 5)).build();
        firstCalls.set(0); siblingCalls.set(0); // Discard the real window's initial dispatch during seed acquisition.
        assertFalse(input.isConsumed()); ViewCompat.dispatchApplyWindowInsets(root, input);
        assertEquals(1, firstCalls.get()); assertEquals(1, siblingCalls.get());
    }
    @Test public void closedScopeClaimFailsAndSameViewIsClaimableAgain() {
        View view = new View(activity); root.addView(view);
        ViewScope closed = session.scope(view);
        closed.close();
        assertThrows(IllegalStateException.class, () -> InsetsSlot.claimExclusive(closed));
        ViewScope reopened = session.scope(view);
        InsetsSlot slot = InsetsSlot.claimExclusive(reopened);
        assertNotNull(slot);
        slot.close(); reopened.close();
    }

    @Test public void observePermissionAndFailuresCloseOnlyAffectedScope() {
        WindowSession observed = WindowSession.open(owner, scheduler, activity.getWindow(), activity, "observe", WindowSession.Permission.OBSERVE, errors::add);
        try {
            View view = new View(activity); root.addView(view); InsetsSlot slot = InsetsSlot.claimExclusive(observed.scope(view));
            assertThrows(SecurityException.class, () -> slot.applyPaddingToOwnedContainer(WindowInsetsCompat.Type.systemBars()));
            assertThrows(SecurityException.class, () -> WindowCallbackLease.install(observed, WindowPlatformTest::wrapper));
            assertThrows(IllegalStateException.class, () -> WindowSession.open(owner, scheduler, activity.getWindow(), activity, "duplicate", WindowSession.Permission.OWN_WINDOW, errors::add));
        } finally { observed.close(); }

        View callbackView = new View(activity); root.addView(callbackView); ViewScope callbackScope = session.scope(callbackView);
        AtomicInteger released = new AtomicInteger(); callbackScope.own(new Registration(owner, released::incrementAndGet));
        ObserverRegistration.onPreDraw(callbackScope, () -> { throw new IllegalStateException("callback failure"); });
        root.getViewTreeObserver().dispatchOnPreDraw();
        assertTrue(callbackScope.lifecycle().isClosed()); assertFalse(session.lifecycle().isClosed());
        assertEquals(1, released.get()); assertEquals(1, errors.size()); assertEquals(0, callbackScope.lifecycle().registrationCount());
        root.getViewTreeObserver().dispatchOnPreDraw(); assertEquals(1, errors.size());

        errors.clear();
        View cleanupView = new View(activity); root.addView(cleanupView); ViewScope cleanupScope = session.scope(cleanupView);
        AtomicInteger cleanupReleased = new AtomicInteger();
        cleanupScope.ownBinding(() -> { throw new IllegalStateException("cleanup failure"); });
        cleanupScope.ownBinding((AutoCloseable) cleanupReleased::incrementAndGet);
        cleanupScope.rebind(); assertEquals(1, cleanupReleased.get()); assertTrue(cleanupScope.lifecycle().isClosed()); assertEquals(1, errors.size());
    }
    @Test public void viewMailboxAndRepeatedLeaseCloseDoNotAccumulate() {
        View view = new View(activity); root.addView(view); ViewScope scope = session.scope(view);
        BoundedMailbox mailbox = scope.openMailbox(1, 1, 1); BoundedMailbox.Slot slot = mailbox.newSlot();
        BindingLease binding = scope.binding(0); AtomicInteger commits = new AtomicInteger(); AtomicInteger releases = new AtomicInteger();
        session.setStarted(false);
        BoundedMailbox.Submission queued = mailbox.offerState(slot, binding.token(), commits::incrementAndGet, releases::incrementAndGet);
        assertEquals(BoundedMailbox.Outcome.PENDING, queued.handle().outcome()); assertNull(driver.pending);
        session.setStarted(true); driver.fire(); assertEquals(1, commits.get()); assertEquals(1, releases.get());
        mailbox.offerState(slot, binding.token(), commits::incrementAndGet, releases::incrementAndGet);
        scope.rebind(); assertTrue(mailbox.isClosed()); assertEquals(2, releases.get()); assertNull(driver.pending);

        View leaseView = new View(activity); root.addView(leaseView); ViewScope leaseScope = session.scope(leaseView);
        int registrations = leaseScope.lifecycle().registrationCount();
        for (int i = 0; i < 1000; i++) {
            leaseScope.binding(ResourceState.ALL).close();
            leaseScope.openMailbox(1, 1, 1).close();
        }
        assertEquals(0, leaseScope.ownedBindingCount());
        assertEquals(registrations, leaseScope.lifecycle().registrationCount());
        assertEquals(0, scheduler.channelCount()); assertNull(driver.pending);
        leaseScope.close(); assertEquals(0, leaseScope.lifecycle().registrationCount());
    }
    @Test public void localThemeNamespaceAndWindowOwnerResourceAuthority() {
        android.view.ContextThemeWrapper local = new android.view.ContextThemeWrapper(activity, android.R.style.Theme_Material_Light);
        View moduleView = new View(local); View hostView = new View(activity); root.addView(moduleView); root.addView(hostView);
        ViewScope module = session.scope(moduleView, "module"); ViewScope host = session.scope(hostView);
        assertNotSame(session.resources(), module.resources()); assertSame(session.resources(), host.resources());
        assertEquals("module", module.resources().state().namespace());
        BindingLease moduleBinding = module.binding(ResourceState.THEME); BindingLease hostBinding = host.binding(ResourceState.THEME);
        Object sameTheme = local.getTheme(); local.getTheme().applyStyle(android.R.style.Theme_Material, true);
        assertSame(sameTheme, local.getTheme()); module.resources().invalidateTheme();
        assertEquals(LifecycleScope.CommitResult.STALE, module.commit(moduleBinding, () -> fail("old local theme")));
        assertEquals(LifecycleScope.CommitResult.COMPLETED, host.commit(hostBinding, () -> {}));
        session.refreshConfiguration();
        module.close(); assertEquals(LifecycleScope.CommitResult.COMPLETED, host.commit(hostBinding, () -> {}));

        android.view.ContextThemeWrapper ownerLocal = new android.view.ContextThemeWrapper(activity, android.R.style.Theme_Material_Light);
        View ownerView = new View(ownerLocal); root.addView(ownerView);
        assertThrows(IllegalArgumentException.class, () -> session.resourcesFor(ownerView));
        ViewScope bound = session.scope(ownerView, "local");
        assertSame(bound.resources(), session.resourcesFor(ownerView));
        assertNotSame(session.resources(), session.resourcesFor(ownerView));
        BindingLease previous = bound.binding(ResourceState.THEME);
        ResourceState.Token windowToken = session.resources().state().token(ResourceState.THEME);
        Object theme = ownerLocal.getTheme(); ownerLocal.getTheme().applyStyle(android.R.style.Theme_Material, true);
        assertSame(theme, ownerLocal.getTheme()); session.resourcesFor(ownerView).invalidateTheme();
        assertEquals(LifecycleScope.CommitResult.STALE, bound.commit(previous, () -> fail("stale local resource")));
        assertTrue(session.resources().state().isCurrent(windowToken));
        assertThrows(IllegalStateException.class, () -> session.scope(ownerView));
        bound.close(); assertThrows(IllegalArgumentException.class, () -> session.resourcesFor(ownerView));
        session.close(); assertThrows(IllegalStateException.class, () -> session.resourcesFor(ownerView));
    }
    @Test public void snapshotAcceptsCurrentSystemBarsUnionIncludingSystemOverlays() {
        WindowInsetsCompat insets = new WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 3, 0, 0))
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 5))
                .setInsets(WindowInsetsCompat.Type.systemOverlays(), Insets.of(1, 2, 4, 6)).build();
        InsetsSnapshot snapshot = InsetsSnapshot.copy(insets, android.os.Build.VERSION.SDK_INT, 37);
        assertEquals(9, snapshot.types().size());
        assertEquals(WindowInsetsCompat.Type.systemOverlays(), snapshot.types().get(8).type);
        Insets platformUnion = insets.getInsets(WindowInsetsCompat.Type.systemBars());
        assertEquals(new InsetsValue(platformUnion.left, platformUnion.top, platformUnion.right, platformUnion.bottom),
                snapshot.combined(WindowInsetsCompat.Type.systemBars()));
        // types() is materialized lazily on first use and then cached: same instance, same order.
        assertSame(snapshot.types(), snapshot.types());
        // combined() must not depend on whether types() was materialized.
        InsetsSnapshot fresh = InsetsSnapshot.copy(insets, android.os.Build.VERSION.SDK_INT, 37);
        assertEquals(snapshot.combined(WindowInsetsCompat.Type.systemBars()),
                fresh.combined(WindowInsetsCompat.Type.systemBars()));
        assertEquals(snapshot.types().get(8).edges, fresh.types().get(8).edges);
        assertEquals(snapshot.types().get(8).visible, fresh.types().get(8).visible);
    }
    @Test public void acceptedBackgroundCloseRejectsCallbacksBeforeOwnerCleanupWithoutThrowing() throws InterruptedException {
        View view = new View(activity); root.addView(view); ViewScope scope = session.scope(view);
        AtomicInteger callbacks = new AtomicInteger(); ObserverRegistration.onPreDraw(scope, callbacks::incrementAndGet);
        InsetsSlot slot = InsetsSlot.claimExclusive(scope); slot.observe(snapshot -> callbacks.incrementAndGet());
        java.util.concurrent.atomic.AtomicReference<LifecycleScope.CloseRequest> close = new java.util.concurrent.atomic.AtomicReference<>();
        Thread requester = new Thread(() -> close.set(session.requestClose())); requester.start(); requester.join();
        assertTrue(close.get().accepted()); assertFalse(close.get().completed());
        root.getViewTreeObserver().dispatchOnPreDraw();
        ViewCompat.dispatchApplyWindowInsets(view, new WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 2, 0, 3)).build());
        assertEquals(0, callbacks.get());
        assertFalse(owner.tasks.isEmpty()); owner.tasks.removeFirst().run(); assertTrue(close.get().completed());
        assertEquals(0, scope.lifecycle().registrationCount());
    }
    @Test public void outOfOrderCallbackLeasesAndNullCallbackAreHandledSafely() {
        Window window = activity.getWindow();
        Window.Callback original = window.getCallback();
        assertNotNull(original);
        WindowCallbackLease first = WindowCallbackLease.install(session, WindowPlatformTest::wrapper);
        Window.Callback firstInstalled = window.getCallback();
        WindowCallbackLease second = WindowCallbackLease.install(session, WindowPlatformTest::wrapper);
        Window.Callback secondInstalled = window.getCallback();
        assertNotSame(original, firstInstalled);
        assertNotSame(firstInstalled, secondInstalled);
        // Closing the inner lease first must not let closing the outer lease resurrect it.
        first.close();
        assertSame(secondInstalled, window.getCallback());
        second.close();
        assertSame(original, window.getCallback());

        try {
            window.setCallback(null);
            assertThrows(IllegalStateException.class, () -> WindowCallbackLease.install(session, WindowPlatformTest::wrapper));
        } finally {
            window.setCallback(original);
        }

        // Verify chain nodes hold callbacks via WeakReference so leaked leases cannot pin Activity/PhoneWindow.
        try {
            Class<?> nodeClass = Class.forName(WindowCallbackLease.class.getName() + "$Node");
            assertEquals(java.lang.ref.WeakReference.class, nodeClass.getDeclaredField("installed").getType());
            assertEquals(java.lang.ref.WeakReference.class, nodeClass.getDeclaredField("previous").getType());
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    @Test public void closeOrderChannelHooksAttachRaceAndLocalLayoutRecoveryHold() {
        // Child registrations run before owner resources close.
        View orderView = new View(activity); root.addView(orderView);
        ViewScope orderScope = session.scope(orderView, "child-order");
        io.github.jichuo1.meguviz.android.runtime.resources.ResourceScope localResources = orderScope.resources();
        AtomicInteger sawLiveResources = new AtomicInteger();
        orderScope.own(new Registration(owner, () -> {
            assertNotNull(localResources.state().snapshot());
            sawLiveResources.incrementAndGet();
        }));
        orderScope.close();
        assertEquals(1, sawLiveResources.get());
        assertThrows(IllegalStateException.class, () -> localResources.state().snapshot());
        root.removeView(orderView);

        // WindowFrameChannel onClose / isClosed contracts.
        AtomicInteger closeHooks = new AtomicInteger();
        WindowSession.WindowFrameChannel channel = session.openFrameChannel(new Object(), (tick, quota) -> 0, 1);
        assertFalse(channel.isClosed());
        channel.onClose(closeHooks::incrementAndGet);
        channel.close(); channel.close();
        assertTrue(channel.isClosed());
        assertEquals(1, closeHooks.get());
        assertThrows(IllegalStateException.class, () -> channel.onClose(() -> {}));

        // Attach snapshot race: an earlier attach listener closing the scope must not crash ObserverRegistration.
        View raceView = new View(activity);
        ViewScope raceScope = session.scope(raceView);
        raceView.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { raceScope.close(); }
            @Override public void onViewDetachedFromWindow(View v) { }
        });
        ObserverRegistration.onPreDraw(raceScope, () -> fail("closed scope preDraw must not run"));
        root.addView(raceView);
        assertTrue(raceScope.lifecycle().isClosed());
        root.removeView(raceView);

        // Callback that closes its own scope before throwing must still report to ErrorSink.
        errors.clear();
        View selfCloseView = new View(activity); root.addView(selfCloseView);
        ViewScope selfCloseScope = session.scope(selfCloseView);
        ObserverRegistration.onPreDraw(selfCloseScope, () -> {
            selfCloseScope.close();
            throw new IllegalStateException("thrown after self-close");
        });
        root.getViewTreeObserver().dispatchOnPreDraw();
        assertEquals(1, errors.size());
        assertEquals("thrown after self-close", errors.get(0).getMessage());
        root.removeView(selfCloseView);

        // LocalLayout margin close tolerates external LayoutParams replacement and RTL unresolved baseline.
        View marginView = new View(activity);
        root.addView(marginView, new FrameLayout.LayoutParams(20, 20));
        ViewScope marginScope = session.scope(marginView);
        InsetsSlot marginSlot = InsetsSlot.claimExclusive(marginScope);
        InsetsSlot.LocalLayout marginLease = marginSlot.applyMarginsToOwnedContainer(WindowInsetsCompat.Type.systemBars());
        marginView.setLayoutParams(new android.view.ViewGroup.LayoutParams(20, 20));
        marginLease.close();
        marginSlot.close(); marginScope.close(); root.removeView(marginView);

        int previousFlags = activity.getApplicationInfo().flags;
        activity.getApplicationInfo().flags |= android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL;
        FrameLayout rtlContainer = new FrameLayout(activity);
        try {
            rtlContainer.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
            root.addView(rtlContainer);
            View rtlView = new View(activity);
            rtlView.setPadding(1, 2, 3, 4);
            ViewScope rtlScope = session.scope(rtlView);
            InsetsSlot rtlSlot = InsetsSlot.claimExclusive(rtlScope);
            rtlSlot.applyPaddingToOwnedContainer(WindowInsetsCompat.Type.systemBars());
            java.util.concurrent.atomic.AtomicReference<InsetsValue> rtlDelivered = new java.util.concurrent.atomic.AtomicReference<>();
            rtlSlot.observe(snapshot -> rtlDelivered.set(snapshot.combined(WindowInsetsCompat.Type.systemBars())));
            rtlContainer.addView(rtlView);
            rtlContainer.measure(View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY));
            assertEquals(View.LAYOUT_DIRECTION_RTL, rtlView.getLayoutDirection());
            WindowInsetsCompat rtlInsets = new WindowInsetsCompat.Builder(attachedRootInsets())
                    .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(4, 5, 6, 7)).build();
            errors.clear();
            ViewCompat.dispatchApplyWindowInsets(rtlView, rtlInsets);
            assertTrue("Unexpected RTL baseline errors: " + errors, errors.isEmpty());
            assertFalse(rtlScope.lifecycle().isClosed());
            assertNotNull(rtlDelivered.get());
            assertEquals(3 + rtlDelivered.get().right, rtlView.getPaddingStart());
            assertEquals(1 + rtlDelivered.get().left, rtlView.getPaddingEnd());
            rtlSlot.close();
            assertEquals(1, rtlView.getPaddingLeft());
            assertEquals(3, rtlView.getPaddingRight());
            rtlScope.close();
        } finally {
            root.removeView(rtlContainer);
            activity.getApplicationInfo().flags = previousFlags;
        }

        // InsetsSlot dispatch stops iterating observers once parent session admission closes mid-dispatch.
        View stopView = new View(activity);
        root.addView(stopView);
        WindowSession observeSession = WindowSession.open(owner, scheduler, activity.getWindow(), activity,
                "insets-stop", WindowSession.Permission.OBSERVE, errors::add);
        try {
            observeSession.setStarted(true);
            ViewScope stopScope = observeSession.scope(stopView);
            InsetsSlot stopSlot = InsetsSlot.claimExclusive(stopScope);
            AtomicInteger firstCalls = new AtomicInteger();
            AtomicInteger secondCalls = new AtomicInteger();
            stopSlot.observe(snapshot -> {
                firstCalls.incrementAndGet();
                Thread bg = new Thread(observeSession::requestClose);
                bg.start();
                try { bg.join(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            });
            stopSlot.observe(snapshot -> secondCalls.incrementAndGet());
            ViewCompat.dispatchApplyWindowInsets(stopView, attachedRootInsets());
            assertEquals(1, firstCalls.get());
            assertEquals(0, secondCalls.get());
        } finally {
            observeSession.close();
            root.removeView(stopView);
        }
    }

    @Test public void childTargetInsetsLayoutsEnforceMutualExclusionClearTargetOnCloseAndSurviveDynamicRtlFlip() throws Exception {
        FrameLayout scrimFrame = new FrameLayout(activity);
        View card = new View(activity);
        FrameLayout.LayoutParams cardParams = new FrameLayout.LayoutParams(40, 40);
        cardParams.setMargins(2, 4, 6, 8);
        scrimFrame.addView(card, cardParams);
        root.addView(scrimFrame);
        ViewScope scope = session.scope(scrimFrame);
        InsetsSlot slot = InsetsSlot.claimExclusive(scope);
        try {
            InsetsSlot.LocalLayout cardMargins = slot.applyMarginsToOwnedContainer(card, WindowInsetsCompat.Type.systemBars());
            // Mutual exclusion per (target, property): duplicate margin lease on same target is refused,
            // while padding on the same target or margins on the frame itself remain independent.
            assertThrows(IllegalStateException.class,
                    () -> slot.applyMarginsToOwnedContainer(card, WindowInsetsCompat.Type.systemBars()));
            InsetsSlot.LocalLayout cardPadding = slot.applyPaddingToOwnedContainer(card, WindowInsetsCompat.Type.systemBars());
            assertThrows(IllegalStateException.class,
                    () -> slot.applyPaddingToOwnedContainer(card, WindowInsetsCompat.Type.systemBars()));
            assertThrows(NullPointerException.class,
                    () -> slot.applyMarginsToOwnedContainer(null, WindowInsetsCompat.Type.systemBars()));

            java.util.concurrent.atomic.AtomicReference<InsetsValue> delivered = new java.util.concurrent.atomic.AtomicReference<>();
            slot.observe(snapshot -> delivered.set(snapshot.combined(WindowInsetsCompat.Type.systemBars())));
            WindowInsetsCompat insets = new WindowInsetsCompat.Builder(attachedRootInsets())
                    .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(10, 12, 14, 16)).build();
            ViewCompat.dispatchApplyWindowInsets(scrimFrame, insets);
            assertNotNull(delivered.get());
            assertTrue(delivered.get().top > 0);
            FrameLayout.LayoutParams applied = (FrameLayout.LayoutParams) card.getLayoutParams();
            assertEquals(4 + delivered.get().top, applied.topMargin);
            assertEquals(8 + delivered.get().bottom, applied.bottomMargin);
            assertEquals(delivered.get().top, card.getPaddingTop());
            assertEquals(delivered.get().bottom, card.getPaddingBottom());

            // Closing LocalLayout restores baseline and clears its target reference to prevent leaks.
            cardMargins.close();
            cardPadding.close();
            assertEquals(4, ((FrameLayout.LayoutParams) card.getLayoutParams()).topMargin);
            assertEquals(8, ((FrameLayout.LayoutParams) card.getLayoutParams()).bottomMargin);
            assertEquals(0, card.getPaddingTop());
            java.lang.reflect.Field targetField = InsetsSlot.LocalLayout.class.getDeclaredField("target");
            targetField.setAccessible(true);
            assertNull("closed LocalLayout must release its target View", targetField.get(cardMargins));
            assertNull("closed LocalLayout must release its target View", targetField.get(cardPadding));
        } finally {
            slot.close();
            scope.close();
            root.removeView(scrimFrame);
        }

        // Dynamic LTR -> RTL flip after initial layout resolution on a non-relative baseline must rebase cleanly.
        int previousFlags = activity.getApplicationInfo().flags;
        activity.getApplicationInfo().flags |= android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL;
        FrameLayout dynamicContainer = new FrameLayout(activity);
        try {
            dynamicContainer.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
            View rtlView = new View(activity);
            rtlView.setPadding(3, 5, 11, 13);
            dynamicContainer.addView(rtlView);
            root.addView(dynamicContainer);
            dynamicContainer.measure(View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY));
            assertTrue(rtlView.isLayoutDirectionResolved());
            assertEquals(View.LAYOUT_DIRECTION_LTR, rtlView.getLayoutDirection());

            ViewScope rtlScope = session.scope(rtlView);
            InsetsSlot rtlSlot = InsetsSlot.claimExclusive(rtlScope);
            rtlSlot.applyPaddingToOwnedContainer(WindowInsetsCompat.Type.systemBars());
            java.util.concurrent.atomic.AtomicReference<InsetsValue> rtlDelivered = new java.util.concurrent.atomic.AtomicReference<>();
            rtlSlot.observe(snapshot -> rtlDelivered.set(snapshot.combined(WindowInsetsCompat.Type.systemBars())));
            // Switch to RTL before first insets dispatch (baseline was already resolved as LTR!).
            dynamicContainer.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
            dynamicContainer.measure(View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY));
            assertEquals(View.LAYOUT_DIRECTION_RTL, rtlView.getLayoutDirection());

            errors.clear();
            WindowInsetsCompat rtlInsets = new WindowInsetsCompat.Builder(attachedRootInsets())
                    .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(4, 6, 8, 10)).build();
            ViewCompat.dispatchApplyWindowInsets(rtlView, rtlInsets);
            assertTrue("Dynamic LTR->RTL flip must not fail ViewScope: " + errors, errors.isEmpty());
            assertFalse(rtlScope.lifecycle().isClosed());
            assertNotNull(rtlDelivered.get());
            assertEquals(11 + rtlDelivered.get().right, rtlView.getPaddingStart());
            assertEquals(3 + rtlDelivered.get().left, rtlView.getPaddingEnd());
            rtlSlot.close();
            rtlScope.close();
        } finally {
            root.removeView(dynamicContainer);
            activity.getApplicationInfo().flags = previousFlags;
        }
    }

    @Test public void viewScopeRefreshReentryParentGateOwnerHooksVtoCleanupAndInsetsReplayHold() {
        // 1. 3-arg WindowSession.open + 0-arg ViewScope.binding() + public onClose() returned to caller.
        WindowSession convenience = WindowSession.open(activity.getWindow(), activity, WindowSession.Permission.OBSERVE);
        try {
            assertEquals(activity.getPackageName(), convenience.resources().state().namespace());
            convenience.setStarted(true);
            View v = new View(activity);
            root.addView(v);
            try {
                ViewScope scope = convenience.scope(v);
                BindingLease lease = scope.binding();
                assertEquals(1, scope.ownedBindingCount());
                AtomicInteger callerLeaseClosed = new AtomicInteger();
                lease.onClose(callerLeaseClosed::incrementAndGet);
                lease.close();
                assertEquals(1, callerLeaseClosed.get());
                assertEquals("early lease close must unlink from ViewScope", 0, scope.ownedBindingCount());

                BoundedMailbox box = scope.openMailbox(2, 2, 4);
                assertEquals(1, scope.ownedBindingCount());
                AtomicInteger callerBoxClosed = new AtomicInteger();
                box.onClose(callerBoxClosed::incrementAndGet);
                box.close();
                assertEquals(1, callerBoxClosed.get());
                assertEquals("early mailbox close must unlink from ViewScope", 0, scope.ownedBindingCount());

                // ownBinding rejects self/parent cycles and deduplicates repeated registration.
                assertThrows(IllegalArgumentException.class, () -> scope.ownBinding(scope));
                assertThrows(IllegalArgumentException.class, () -> scope.ownBinding(scope.lifecycle()));
                assertThrows(IllegalArgumentException.class, () -> scope.ownBinding(convenience));
                assertThrows(IllegalArgumentException.class, () -> scope.ownBinding(convenience.lifecycle()));
                assertThrows(IllegalArgumentException.class, () -> scope.ownBinding(scope.resources()));
                assertThrows(IllegalArgumentException.class, () -> scope.ownBinding(convenience.resources()));
                AutoCloseable custom = () -> { };
                scope.ownBinding(custom);
                scope.ownBinding(custom);
                assertEquals(1, scope.ownedBindingCount());
                scope.close();
            } finally {
                root.removeView(v);
            }
        } finally {
            convenience.close();
        }

        // 2. ViewScope.openMailbox() parent session requestClose() gating stops admission and marks queued work STALE.
        View gatedView = new View(activity);
        root.addView(gatedView);
        WindowSession gatedSession = WindowSession.open(owner, scheduler, activity.getWindow(), activity,
                "parent-gate", WindowSession.Permission.OBSERVE, errors::add);
        try {
            gatedSession.setStarted(true);
            ViewScope gatedScope = gatedSession.scope(gatedView);
            BindingLease gatedLease = gatedScope.binding();
            BoundedMailbox gatedBox = gatedScope.openMailbox(2, 2, 4);
            BoundedMailbox.Slot slot = gatedBox.newSlot();
            AtomicInteger releases = new AtomicInteger();
            BoundedMailbox.WorkHandle queued = gatedBox.offerCommand(gatedLease.token(),
                    () -> fail("parent session requestClose must block mailbox execution"),
                    releases::incrementAndGet).handle();
            Thread closer = new Thread(gatedSession::requestClose);
            closer.start();
            try { closer.join(5000); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            assertTrue(gatedSession.lifecycle().admissionClosed());
            assertEquals(BoundedMailbox.Admission.REJECTED_CLOSED,
                    gatedBox.offerCommand(gatedLease.token(), () -> fail("closed")).admission());
            assertEquals(BoundedMailbox.Admission.REJECTED_CLOSED,
                    gatedBox.tryOfferState(slot, gatedLease.token(), () -> fail("closed")));
            if (driver.pending != null) driver.fire();
            assertNotEquals(BoundedMailbox.Outcome.COMPLETED, queued.outcome());
            gatedSession.close();
            assertEquals(1, releases.get());
        } finally {
            gatedSession.close();
            root.removeView(gatedView);
        }

        // 3. ViewScope.refreshOwner() reentrancy and multi-view COW snapshot safety.
        View v1 = new View(activity);
        View v2 = new View(activity);
        View v3 = new View(activity);
        root.addView(v1); root.addView(v2); root.addView(v3);
        try {
            ViewScope s1 = session.scope(v1);
            ViewScope s2 = session.scope(v2);
            ViewScope s3 = session.scope(v3);
            s1.openMailbox(2, 2, 2);
            s1.openMailbox(2, 2, 2);
            s1.lifecycle().observeActive(active -> {
                if (!active) {
                    s2.close();
                    s1.close();
                }
            });
            session.setStarted(false);
            assertTrue(s1.lifecycle().isClosed());
            assertTrue(s2.lifecycle().isClosed());
            assertFalse(s3.lifecycle().isClosed());
            session.setStarted(true);
            session.refreshConfiguration();
            s3.close();
        } finally {
            root.removeView(v1); root.removeView(v2); root.removeView(v3);
        }

        // 4. ObserverRegistration merged VTO cleanup removes listener from live VTO and clears callback reference.
        View vtoView = new View(activity);
        root.addView(vtoView);
        try {
            ViewScope vtoScope = session.scope(vtoView);
            AtomicInteger preDraws = new AtomicInteger();
            Registration reg = ObserverRegistration.onPreDraw(vtoScope, preDraws::incrementAndGet);
            vtoView.getViewTreeObserver().dispatchOnPreDraw();
            assertEquals(1, preDraws.get());
            reg.close();
            vtoView.getViewTreeObserver().dispatchOnPreDraw();
            assertEquals("closed preDraw observer must not run again", 1, preDraws.get());
            vtoScope.close();
        } finally {
            root.removeView(vtoView);
        }

        // 5. InsetsSnapshot supports systemOverlays() (9 types) and InsetsSlot replays latest snapshot to late subscribers.
        assertTrue((InsetsSnapshot.SUPPORTED_TYPES & WindowInsetsCompat.Type.systemOverlays()) != 0);
        View insetsView = new View(activity);
        root.addView(insetsView);
        try {
            ViewScope insetsScope = session.scope(insetsView);
            InsetsSlot slot = InsetsSlot.claimExclusive(insetsScope);
            WindowInsetsCompat dispatched = new WindowInsetsCompat.Builder(attachedRootInsets())
                    .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(2, 14, 4, 18))
                    .setInsets(WindowInsetsCompat.Type.systemOverlays(), Insets.of(1, 3, 5, 7))
                    .build();
            ViewCompat.dispatchApplyWindowInsets(insetsView, dispatched);

            java.util.concurrent.atomic.AtomicReference<InsetsSnapshot> replayed = new java.util.concurrent.atomic.AtomicReference<>();
            Registration lateObs = slot.observe(replayed::set);
            assertNotNull("late InsetsSlot.observe() must immediately replay cached snapshot", replayed.get());
            assertEquals(9, replayed.get().types().size());
            assertNotNull(replayed.get().combined(WindowInsetsCompat.Type.systemOverlays()));
            InsetsValue expectedBars = replayed.get().combined(WindowInsetsCompat.Type.systemBars());
            assertEquals(14, expectedBars.top);
            if (android.os.Build.VERSION.SDK_INT >= 30) assertEquals(18, expectedBars.bottom);

            InsetsSlot.LocalLayout latePadding = slot.applyPaddingToOwnedContainer(WindowInsetsCompat.Type.systemBars());
            assertEquals("late applyPadding must immediately apply cached snapshot", expectedBars.top, insetsView.getPaddingTop());
            assertEquals(expectedBars.bottom, insetsView.getPaddingBottom());
            latePadding.close();
            lateObs.close();
            slot.close();
            insetsScope.close();
        } finally {
            root.removeView(insetsView);
        }
    }

    private static Window.Callback wrapper(Window.Callback delegate) {
        return (Window.Callback) Proxy.newProxyInstance(Window.Callback.class.getClassLoader(), new Class<?>[]{Window.Callback.class},
                (proxy, method, args) -> method.invoke(delegate, args));
    }
    private WindowInsetsCompat attachedRootInsets() {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertTrue(root.isAttachedToWindow());
        android.view.WindowInsets platform = root.getRootWindowInsets();
        assertNotNull("Attached window must have dispatched real platform insets", platform);
        WindowInsetsCompat seed = WindowInsetsCompat.toWindowInsetsCompat(platform, root);
        assertFalse("Root insets seed must be unconsumed", seed.isConsumed());
        return seed;
    }
    static final class Owner implements OwnerDispatcher {
        final Thread thread = Thread.currentThread(); final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        public boolean isOwnerThread() { return Thread.currentThread() == thread; }
        public boolean post(Runnable callback) { tasks.add(callback); return true; }
        public void remove(Runnable callback) { tasks.remove(callback); }
    }
    static final class Driver implements FrameDriver {
        Callback pending;
        public boolean request(Callback callback) { assertNull(pending); pending = callback; return true; }
        public void remove(Callback callback) { if (pending == callback) pending = null; }
        void fire() { Callback frame = pending; pending = null; assertNotNull(frame); frame.onFrame(16_000_000L); }
    }
}
