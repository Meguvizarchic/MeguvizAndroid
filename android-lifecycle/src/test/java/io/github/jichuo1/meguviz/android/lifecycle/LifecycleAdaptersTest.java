// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.lifecycle;

import android.app.Activity;
import android.app.Dialog;
import android.view.View;
import android.widget.FrameLayout;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LifecycleRegistry;
import io.github.jichuo1.meguviz.android.runtime.core.BindingLease;
import io.github.jichuo1.meguviz.android.runtime.core.LifecycleScope;
import io.github.jichuo1.meguviz.android.window.ViewScope;
import io.github.jichuo1.meguviz.android.window.WindowSession;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {27, 29, 30, 37})
public class LifecycleAdaptersTest {
    static final class Owner implements LifecycleOwner {
        final LifecycleRegistry lifecycle = new LifecycleRegistry(this);
        @Override public Lifecycle getLifecycle() { return lifecycle; }
    }
    @Test public void stopStartViewDestroyAndDialogDismissHaveSeparateOwnership() {
        ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup().visible(); Activity activity = controller.get();
        FrameLayout root = new FrameLayout(activity); View view = new View(activity); root.addView(view); activity.setContentView(root);
        WindowSession session = WindowSession.open(activity.getWindow(), activity, "lifecycle", WindowSession.Permission.OBSERVE);
        try {
            Owner activityOwner = new Owner(); Owner viewOwner = new Owner();
            LifecycleAdapters.bindWindow(activityOwner, session); ViewScope scope = session.scope(view);
            LifecycleAdapters.bindViewOwner(viewOwner, scope);
            activityOwner.lifecycle.setCurrentState(Lifecycle.State.STARTED); viewOwner.lifecycle.setCurrentState(Lifecycle.State.STARTED);
            BindingLease binding = scope.binding(0); AtomicInteger commits = new AtomicInteger();
            assertEquals(LifecycleScope.CommitResult.COMPLETED, scope.commit(binding, commits::incrementAndGet));
            activityOwner.lifecycle.setCurrentState(Lifecycle.State.CREATED);
            assertEquals(LifecycleScope.CommitResult.INACTIVE, scope.commit(binding, commits::incrementAndGet));
            activityOwner.lifecycle.setCurrentState(Lifecycle.State.STARTED);
            assertEquals(LifecycleScope.CommitResult.COMPLETED, scope.commit(binding, commits::incrementAndGet));
            viewOwner.lifecycle.setCurrentState(Lifecycle.State.DESTROYED);
            assertTrue(scope.lifecycle().isClosed()); assertFalse(session.lifecycle().isClosed()); assertEquals(0, viewOwner.lifecycle.getObserverCount());
            assertEquals(LifecycleScope.CommitResult.STALE, scope.commit(binding, commits::incrementAndGet));
            activityOwner.lifecycle.setCurrentState(Lifecycle.State.DESTROYED); assertTrue(session.lifecycle().isClosed());
            assertEquals(0, activityOwner.lifecycle.getObserverCount()); assertEquals(2, commits.get());
        } finally { session.close(); controller.pause().stop().destroy(); }

        ActivityController<Activity> dialogController = Robolectric.buildActivity(Activity.class).setup().visible(); Activity dialogActivity = dialogController.get();
        WindowSession parent = WindowSession.open(dialogActivity.getWindow(), dialogActivity, "activity", WindowSession.Permission.OBSERVE);
        Dialog dialog = new Dialog(dialogActivity); dialog.show();
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        WindowSession child = WindowSession.open(dialog.getWindow(), dialog.getContext(), "dialog", WindowSession.Permission.OWN_WINDOW);
        ManualWindowOwner manual = new ManualWindowOwner(child);
        try {
            manual.onStart(); assertTrue(child.lifecycle().isActive());
            dialog.setOnDismissListener(value -> manual.onDismiss());
            dialog.dismiss(); org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            assertTrue(child.lifecycle().isClosed()); assertFalse(parent.lifecycle().isClosed());
        } finally { child.close(); parent.close(); dialogController.pause().stop().destroy(); }
    }

    @Test public void manualOwnerAfterCloseAndBindViewOwnerDuringParentClosingAreSafe() throws InterruptedException {
        ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup().visible();
        Activity activity = controller.get();
        FrameLayout root = new FrameLayout(activity);
        View view = new View(activity);
        root.addView(view);
        activity.setContentView(root);
        WindowSession session = WindowSession.open(activity.getWindow(), activity, "lifecycle-edge", WindowSession.Permission.OBSERVE);
        try {
            ManualWindowOwner manual = new ManualWindowOwner(session);
            manual.onStart();
            assertTrue(session.lifecycle().isActive());

            Owner viewOwner = new Owner();
            viewOwner.lifecycle.setCurrentState(Lifecycle.State.STARTED);
            ViewScope scope = session.scope(view);
            io.github.jichuo1.meguviz.android.runtime.core.Registration reg = LifecycleAdapters.bindViewOwner(viewOwner, scope);

            // Simulate background requestClose(): parent admission is closed before main-thread close runs.
            Thread closer = new Thread(session::requestClose);
            closer.start();
            closer.join();
            assertTrue(session.lifecycle().admissionClosed());

            // Late view lifecycle transitions and registration close must not throw on closing parent session.
            viewOwner.lifecycle.setCurrentState(Lifecycle.State.CREATED);
            reg.close();
            manual.onStop();
            manual.onStart();
            manual.onVisibilityChanged(false);
            manual.onDismiss();
            assertTrue(session.lifecycle().isClosed());
            manual.onStart();
            manual.onStop();
            manual.onVisibilityChanged(true);
        } finally {
            session.close();
            controller.pause().stop().destroy();
        }
    }

    @Test public void onDestroyClosesSynchronouslyEvenAfterBackgroundRequestClose() throws InterruptedException {
        ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup().visible();
        Activity activity = controller.get();
        WindowSession session = WindowSession.open(activity.getWindow(), activity, "destroy-race", WindowSession.Permission.OWN_WINDOW);
        try {
            Owner owner = new Owner();
            owner.lifecycle.setCurrentState(Lifecycle.State.STARTED);
            LifecycleAdapters.bindWindow(owner, session);

            // Background requestClose() flips admissionClosed() while the main-thread close task is still queued.
            Thread closer = new Thread(session::requestClose);
            closer.start();
            closer.join();
            assertTrue(session.lifecycle().admissionClosed());
            assertFalse("main-thread close callback has not run yet", session.lifecycle().isClosed());

            // ON_DESTROY arriving synchronously must still close the session immediately.
            owner.lifecycle.setCurrentState(Lifecycle.State.DESTROYED);
            assertTrue("ON_DESTROY must close synchronously even after background requestClose()",
                    session.lifecycle().isClosed());
            assertEquals(0, owner.lifecycle.getObserverCount());
        } finally {
            session.close();
            controller.pause().stop().destroy();
        }
    }

    @Test @android.annotation.SuppressLint("ThreadConstraint")
    public void plainActivityBindingSiblingIsolationAndDuplicateBindingRejection() throws Exception {
        // 1. Plain android.app.Activity (non-LifecycleOwner): openActivityWindow + sibling isolation (API 27-28 & 29+).
        ActivityController<Activity> primaryController = Robolectric.buildActivity(Activity.class).setup().visible();
        Activity primary = primaryController.get();
        WindowSession owned = LifecycleAdapters.openActivityWindow(primary, WindowSession.Permission.OWN_WINDOW);
        WindowSession observed = LifecycleAdapters.openActivityWindow(primary, "custom-ns", WindowSession.Permission.OBSERVE);
        try {
            assertEquals(primary.getPackageName(), owned.resources().state().namespace());
            assertEquals("custom-ns", observed.resources().state().namespace());
            assertTrue("visible plain Activity session must start active", owned.lifecycle().isActive());
            assertTrue(observed.lifecycle().isActive());

            // Sibling plain Activity lifecycle events must never affect primary Activity's session (API 27-28 filter check).
            ActivityController<Activity> siblingController = Robolectric.buildActivity(Activity.class).setup().visible();
            siblingController.pause().stop().destroy();
            assertFalse(owned.lifecycle().isClosed());
            assertTrue(owned.lifecycle().isActive());

            // Stop -> inactive, restart/start -> active, destroy -> synchronous close.
            primaryController.pause().stop();
            assertFalse(owned.lifecycle().isActive());
            assertFalse(observed.lifecycle().isActive());
            primaryController.restart().start().resume();
            assertTrue(owned.lifecycle().isActive());
            assertTrue(observed.lifecycle().isActive());

            // Off-main openActivityWindow must be refused.
            java.util.concurrent.atomic.AtomicReference<Throwable> offMain = new java.util.concurrent.atomic.AtomicReference<>();
            Thread worker = new Thread(() -> {
                try { LifecycleAdapters.openActivityWindow(primary, WindowSession.Permission.OBSERVE); }
                catch (Throwable error) { offMain.set(error); }
            });
            worker.start(); worker.join(5000);
            assertTrue(offMain.get() instanceof IllegalStateException);

            primaryController.pause().stop().destroy();
            assertTrue(owned.lifecycle().isClosed());
            assertTrue(observed.lifecycle().isClosed());

            // Already-destroyed plain Activity is refused by openActivityWindow and closed by bindActivityWindow.
            IllegalStateException destroyedErr = assertThrows(IllegalStateException.class,
                    () -> LifecycleAdapters.openActivityWindow(primary, WindowSession.Permission.OBSERVE));
            assertTrue(destroyedErr.getMessage(), destroyedErr.getMessage().startsWith("Activity destroyed: "));

            WindowSession lateSession = WindowSession.open(primary.getWindow(), primary, "late", WindowSession.Permission.OBSERVE);
            io.github.jichuo1.meguviz.android.runtime.core.Registration closedReg =
                    LifecycleAdapters.bindActivityWindow(primary, lateSession);
            assertTrue(lateSession.lifecycle().isClosed());
            assertTrue(closedReg.isClosed());
        } finally {
            owned.close();
            observed.close();
        }

        // 2. Duplicate binding on the same WindowSession or ViewScope is rejected until previous Registration closes.
        ActivityController<Activity> dupController = Robolectric.buildActivity(Activity.class).setup().visible();
        Activity dupActivity = dupController.get();
        FrameLayout root = new FrameLayout(dupActivity);
        View child = new View(dupActivity);
        root.addView(child);
        dupActivity.setContentView(root);
        WindowSession dupSession = WindowSession.open(dupActivity.getWindow(), dupActivity, "dup", WindowSession.Permission.OBSERVE);
        try {
            Owner owner1 = new Owner();
            owner1.lifecycle.setCurrentState(Lifecycle.State.STARTED);
            io.github.jichuo1.meguviz.android.runtime.core.Registration r1 = LifecycleAdapters.bindWindow(owner1, dupSession);
            assertThrows(IllegalStateException.class, () -> LifecycleAdapters.bindWindow(owner1, dupSession));
            assertThrows(IllegalStateException.class, () -> LifecycleAdapters.bindActivityWindow(dupActivity, dupSession));
            r1.close();
            // After closing previous binding, re-binding succeeds cleanly.
            io.github.jichuo1.meguviz.android.runtime.core.Registration r2 = LifecycleAdapters.bindActivityWindow(dupActivity, dupSession);
            assertFalse(r2.isClosed());

            ViewScope viewScope = dupSession.scope(child);
            Owner viewOwner = new Owner();
            viewOwner.lifecycle.setCurrentState(Lifecycle.State.STARTED);
            io.github.jichuo1.meguviz.android.runtime.core.Registration vr1 = LifecycleAdapters.bindViewOwner(viewOwner, viewScope);
            assertThrows(IllegalStateException.class, () -> LifecycleAdapters.bindViewOwner(viewOwner, viewScope));
            vr1.close();
            io.github.jichuo1.meguviz.android.runtime.core.Registration vr2 = LifecycleAdapters.bindViewOwner(viewOwner, viewScope);
            assertFalse(vr2.isClosed());
            vr2.close();
            r2.close();
        } finally {
            dupSession.close();
            dupController.pause().stop().destroy();
        }
    }

    @Test public void boundScopesUsesWeakReferenceAndReleasesUnclosedScope() throws Exception {
        java.lang.reflect.Field mapField = LifecycleAdapters.class.getDeclaredField("BOUND_SCOPES");
        mapField.setAccessible(true);
        java.util.Map<?, ?> boundScopes = (java.util.Map<?, ?>) mapField.get(null);

        // 1. Verify bindWindow stores a WeakReference<Registration> value.
        ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup().visible();
        Activity activity = controller.get();
        WindowSession session = WindowSession.open(activity.getWindow(), activity, "weak-scope", WindowSession.Permission.OBSERVE);
        try {
            Owner owner = new Owner();
            owner.lifecycle.setCurrentState(Lifecycle.State.STARTED);
            io.github.jichuo1.meguviz.android.runtime.core.Registration reg = LifecycleAdapters.bindWindow(owner, session);
            Object value;
            synchronized (boundScopes) {
                value = boundScopes.get(session.lifecycle());
            }
            assertTrue("BOUND_SCOPES must store WeakReference<Registration>, got: " + value,
                    value instanceof java.lang.ref.WeakReference);
            assertSame(reg, ((java.lang.ref.WeakReference<?>) value).get());
        } finally {
            session.close();
            controller.pause().stop().destroy();
        }

        // 2. Verify a dropped LifecycleScope + self-capturing Registration cycle (no Activity/WindowManagerGlobal root)
        //    is fully reclaimable by GC instead of being pinned by BOUND_SCOPES.
        java.lang.ref.WeakReference<?>[] refs = claimIsolatedCycle();
        for (int i = 0; i < 15 && (refs[0].get() != null || refs[1].get() != null); i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull("BOUND_SCOPES must not strongly retain dropped Registration", refs[1].get());
        assertNull("BOUND_SCOPES must not strongly retain dropped LifecycleScope", refs[0].get());
    }

    private static java.lang.ref.WeakReference<?>[] claimIsolatedCycle() throws Exception {
        io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher owner =
                io.github.jichuo1.meguviz.android.runtime.platform.MainThreadDispatcher.shared();
        LifecycleScope scope = new LifecycleScope(owner, error -> { });
        io.github.jichuo1.meguviz.android.runtime.core.Registration reg =
                new io.github.jichuo1.meguviz.android.runtime.core.Registration(owner, scope::admissionClosed);
        scope.own(reg);
        java.lang.reflect.Method claim = LifecycleAdapters.class.getDeclaredMethod(
                "claimBinding", LifecycleScope.class,
                io.github.jichuo1.meguviz.android.runtime.core.Registration.class, String.class);
        claim.setAccessible(true);
        claim.invoke(null, scope, reg, "WindowSession");
        return new java.lang.ref.WeakReference<?>[] {
                new java.lang.ref.WeakReference<>(scope),
                new java.lang.ref.WeakReference<>(reg)
        };
    }

    static final class OnStartOpenActivity extends Activity {
        WindowSession session;
        @Override protected void onStart() {
            super.onStart();
            session = LifecycleAdapters.openActivityWindow(this, WindowSession.Permission.OBSERVE);
        }
    }

    @Test public void bindActivityWindowHandlesOnStartBeforeAttachAndStoppedDecorTransition() {
        // 1. Plain Activity opening its session during onStart() before decor attachment becomes active once resumed/visible.
        ActivityController<OnStartOpenActivity> startController =
                Robolectric.buildActivity(OnStartOpenActivity.class).create().start();
        OnStartOpenActivity startActivity = startController.get();
        assertNotNull(startActivity.session);
        try {
            startController.resume().visible();
            assertTrue("session opened in onStart() must be active after resume/visible",
                    startActivity.session.lifecycle().isActive());
        } finally {
            startActivity.session.close();
            startController.pause().stop().destroy();
        }

        // 2. Plain Activity bound after start() returned (onActivityStarted missed, decor unattached) recovers on resume().
        ActivityController<Activity> betweenController = Robolectric.buildActivity(Activity.class).create().start();
        Activity betweenActivity = betweenController.get();
        WindowSession betweenSession = LifecycleAdapters.openActivityWindow(betweenActivity, WindowSession.Permission.OBSERVE);
        try {
            betweenController.resume().visible();
            assertTrue("onActivityResumed must recover started=true when decor was unattached during start()",
                    betweenSession.lifecycle().isActive());
        } finally {
            betweenSession.close();
            betweenController.pause().stop().destroy();
        }

        // 3. Finishing plain Activity with attached VISIBLE decor must not start active.
        ActivityController<Activity> finishingController = Robolectric.buildActivity(Activity.class).setup().visible();
        Activity finishingActivity = finishingController.get();
        finishingActivity.finish();
        WindowSession finishingSession = LifecycleAdapters.openActivityWindow(finishingActivity, WindowSession.Permission.OBSERVE);
        try {
            assertFalse("finishing Activity must not start active", finishingSession.lifecycle().isActive());
        } finally {
            finishingSession.close();
            finishingController.pause().stop().destroy();
        }

        // 4. ComponentActivity (LifecycleOwner) passed to bindActivityWindow uses exact Lifecycle.State even when stopped.
        ActivityController<androidx.activity.ComponentActivity> compatController =
                Robolectric.buildActivity(androidx.activity.ComponentActivity.class).setup().visible();
        androidx.activity.ComponentActivity compat = compatController.get();
        compatController.pause().stop();
        View compatDecor = compat.getWindow().peekDecorView();
        assertNotNull(compatDecor);
        compatDecor.setVisibility(View.VISIBLE);
        WindowSession compatSession = WindowSession.open(compat.getWindow(), compat, "compat-stop", WindowSession.Permission.OBSERVE);
        try {
            LifecycleAdapters.bindActivityWindow(compat, compatSession);
            assertFalse("stopped LifecycleOwner passed to bindActivityWindow must stay inactive",
                    compatSession.lifecycle().isActive());
            compatController.restart().start().resume();
            assertTrue(compatSession.lifecycle().isActive());
        } finally {
            compatSession.close();
            compatController.pause().stop().destroy();
        }
    }
}
