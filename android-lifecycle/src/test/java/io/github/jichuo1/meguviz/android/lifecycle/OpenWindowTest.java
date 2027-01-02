// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.lifecycle;

import android.annotation.SuppressLint;
import android.view.View;
import android.widget.FrameLayout;
import androidx.activity.ComponentActivity;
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
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

/** The one-call entry must be indistinguishable from WindowSession.open followed by bindWindow. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {27, 29, 30, 37})
public class OpenWindowTest {
    private static int observers(ComponentActivity activity) { return ((LifecycleRegistry) activity.getLifecycle()).getObserverCount(); }

    @Test public void oneCallMatchesOpenThenBindThroughStopStartAndDestroy() {
        ActivityController<ComponentActivity> controller = Robolectric.buildActivity(ComponentActivity.class).setup().visible();
        ComponentActivity activity = controller.get();
        FrameLayout root = new FrameLayout(activity); View first = new View(activity); View second = new View(activity);
        root.addView(first); root.addView(second); activity.setContentView(root);
        int before = observers(activity);
        WindowSession oneCall = LifecycleAdapters.openWindow(activity, WindowSession.Permission.OBSERVE);
        int afterOneCall = observers(activity);
        WindowSession manual = WindowSession.open(activity.getWindow(), activity, activity.getPackageName(), WindowSession.Permission.OBSERVE);
        LifecycleAdapters.bindWindow(activity, manual);
        try {
            // Same construction: one lifecycle observer each, same window, namespace and permission.
            assertEquals(1, afterOneCall - before); assertEquals(1, observers(activity) - afterOneCall);
            assertSame(activity.getWindow(), oneCall.window()); assertSame(manual.window(), oneCall.window());
            assertEquals(activity.getPackageName(), oneCall.resources().state().namespace());
            assertEquals(manual.resources().state().namespace(), oneCall.resources().state().namespace());
            assertEquals(manual.permission(), oneCall.permission());
            ViewScope oneCallScope = oneCall.scope(first); ViewScope manualScope = manual.scope(second);
            BindingLease oneCallLease = oneCallScope.binding(0); BindingLease manualLease = manualScope.binding(0);
            AtomicInteger oneCallCommits = new AtomicInteger(); AtomicInteger manualCommits = new AtomicInteger();
            // Resumed: both sessions were started by the lifecycle, with no onStart forwarding.
            assertTrue(oneCall.lifecycle().isActive()); assertTrue(manual.lifecycle().isActive());
            assertEquals(LifecycleScope.CommitResult.COMPLETED, oneCallScope.commit(oneCallLease, oneCallCommits::incrementAndGet));
            assertEquals(LifecycleScope.CommitResult.COMPLETED, manualScope.commit(manualLease, manualCommits::incrementAndGet));
            controller.pause().stop();
            assertFalse(oneCall.lifecycle().isActive()); assertFalse(manual.lifecycle().isActive());
            assertEquals(LifecycleScope.CommitResult.INACTIVE, oneCallScope.commit(oneCallLease, oneCallCommits::incrementAndGet));
            assertEquals(LifecycleScope.CommitResult.INACTIVE, manualScope.commit(manualLease, manualCommits::incrementAndGet));
            controller.restart().start().resume();
            assertTrue(oneCall.lifecycle().isActive()); assertEquals(manual.lifecycle().isActive(), oneCall.lifecycle().isActive());
            assertEquals(LifecycleScope.CommitResult.COMPLETED, oneCallScope.commit(oneCallLease, oneCallCommits::incrementAndGet));
            assertEquals(LifecycleScope.CommitResult.COMPLETED, manualScope.commit(manualLease, manualCommits::incrementAndGet));
            assertEquals(2, oneCallCommits.get()); assertEquals(manualCommits.get(), oneCallCommits.get());
            controller.pause().stop().destroy();
            // Destroy closes both with no onDestroy forwarding. The Activity drops some of its own
            // observers on destroy too, so only "neither of ours is left" can be asserted here; the
            // exact one-observer release is pinned in refusedSecondOwnerLeavesTheFirstSession...
            assertTrue(oneCall.lifecycle().isClosed()); assertTrue(manual.lifecycle().isClosed());
            assertTrue(observers(activity) <= before);
        } finally { oneCall.close(); manual.close(); }
    }

    @Test public void destroyedActivityIsRefusedBeforeAnythingIsOpened() {
        ActivityController<ComponentActivity> controller = Robolectric.buildActivity(ComponentActivity.class).setup().visible();
        ComponentActivity activity = controller.get();
        controller.pause().stop().destroy();
        int before = observers(activity);
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> LifecycleAdapters.openWindow(activity, WindowSession.Permission.OWN_WINDOW));
        assertTrue(refused.getMessage(), refused.getMessage().startsWith("Activity destroyed: " + ComponentActivity.class.getName()));
        assertEquals(before, observers(activity));
        // No session was opened, so the window has no owner left behind.
        WindowSession.open(activity.getWindow(), activity, "probe", WindowSession.Permission.OWN_WINDOW).close();
    }

    @Test public void refusedSecondOwnerLeavesTheFirstSessionAndTheLifecycleUntouched() {
        ActivityController<ComponentActivity> controller = Robolectric.buildActivity(ComponentActivity.class).setup().visible();
        ComponentActivity activity = controller.get();
        WindowSession owner = LifecycleAdapters.openWindow(activity, WindowSession.Permission.OWN_WINDOW);
        try {
            int bound = observers(activity);
            assertThrows(IllegalStateException.class, () -> LifecycleAdapters.openWindow(activity, WindowSession.Permission.OWN_WINDOW));
            assertEquals(bound, observers(activity));
            assertFalse(owner.lifecycle().isClosed()); assertTrue(owner.lifecycle().isActive());
            // Sessions that do not own the window still stack, exactly as with WindowSession.open.
            WindowSession observer = LifecycleAdapters.openWindow(activity, WindowSession.Permission.OBSERVE);
            assertNotSame(owner, observer); assertEquals(bound + 1, observers(activity));
            observer.close(); assertEquals(bound, observers(activity));
        } finally { owner.close(); controller.pause().stop().destroy(); }
    }

    @Test @SuppressLint("ThreadConstraint")
    public void explicitNamespaceIsKeptAndOtherThreadsAreRefused() throws Exception {
        ActivityController<ComponentActivity> controller = Robolectric.buildActivity(ComponentActivity.class).setup().visible();
        ComponentActivity activity = controller.get();
        WindowSession session = LifecycleAdapters.openWindow(activity, "module", WindowSession.Permission.APPLY_LOCAL);
        try {
            assertEquals("module", session.resources().state().namespace());
            assertEquals(WindowSession.Permission.APPLY_LOCAL, session.permission());
            int bound = observers(activity);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try { LifecycleAdapters.openWindow(activity, WindowSession.Permission.OBSERVE); }
                catch (Throwable thrown) { failure.set(thrown); }
            });
            worker.start(); worker.join();
            assertTrue(String.valueOf(failure.get()), failure.get() instanceof IllegalStateException);
            assertEquals(bound, observers(activity));
            assertThrows(NullPointerException.class, () -> LifecycleAdapters.openWindow((ComponentActivity) null, WindowSession.Permission.OBSERVE));
        } finally { session.close(); controller.pause().stop().destroy(); }
    }

    @Test public void openWindowAndBindWindowAutoForwardConfigurationChangesAndUnregisterOnClose() {
        ActivityController<ComponentActivity> controller = Robolectric.buildActivity(ComponentActivity.class).setup().visible();
        ComponentActivity activity = controller.get();
        FrameLayout root = new FrameLayout(activity);
        android.content.res.Configuration localConfig = new android.content.res.Configuration(activity.getResources().getConfiguration());
        localConfig.fontScale = 1.0f;
        android.view.ContextThemeWrapper local = new android.view.ContextThemeWrapper(activity, android.R.style.Theme_Material_Light);
        local.applyOverrideConfiguration(localConfig);
        View child = new View(local);
        root.addView(child);
        activity.setContentView(root);

        WindowSession session = LifecycleAdapters.openWindow(activity, WindowSession.Permission.OBSERVE);
        WindowSession manualSession = WindowSession.open(activity.getWindow(), activity, "manual-cfg", WindowSession.Permission.OBSERVE);
        io.github.jichuo1.meguviz.android.runtime.core.Registration manualReg = LifecycleAdapters.bindWindow(activity, manualSession);
        try {
            ViewScope childScope = session.scope(child, "child-cfg");
            io.github.jichuo1.meguviz.android.runtime.resources.ResourceState.Token sessionBefore =
                    session.resources().state().token(io.github.jichuo1.meguviz.android.runtime.resources.ResourceState.RESOURCES);
            io.github.jichuo1.meguviz.android.runtime.resources.ResourceState.Token childBefore =
                    childScope.resources().state().token(io.github.jichuo1.meguviz.android.runtime.resources.ResourceState.RESOURCES);
            io.github.jichuo1.meguviz.android.runtime.resources.ResourceState.Token manualBefore =
                    manualSession.resources().state().token(io.github.jichuo1.meguviz.android.runtime.resources.ResourceState.RESOURCES);

            android.content.res.Configuration updated = new android.content.res.Configuration(activity.getResources().getConfiguration());
            updated.fontScale = 1.75f;
            activity.getResources().getConfiguration().fontScale = 1.75f;
            local.getResources().getConfiguration().fontScale = 1.75f;
            activity.onConfigurationChanged(updated);

            assertFalse("openWindow must refresh window resources on configuration change",
                    session.resources().state().isCurrent(sessionBefore));
            assertFalse("openWindow must refresh ownsResources child ViewScope on configuration change",
                    childScope.resources().state().isCurrent(childBefore));
            assertFalse("bindWindow must refresh window resources on configuration change",
                    manualSession.resources().state().isCurrent(manualBefore));

            // Closing the registration removes the config listener so later changes are ignored.
            io.github.jichuo1.meguviz.android.runtime.resources.ResourceState.Token afterUnbind =
                    manualSession.resources().state().token(io.github.jichuo1.meguviz.android.runtime.resources.ResourceState.RESOURCES);
            manualReg.close();
            android.content.res.Configuration updatedAgain = new android.content.res.Configuration(activity.getResources().getConfiguration());
            updatedAgain.fontScale = 2.0f;
            activity.getResources().getConfiguration().fontScale = 2.0f;
            activity.onConfigurationChanged(updatedAgain);
            assertTrue("closed bindWindow registration must stop forwarding configuration changes",
                    manualSession.resources().state().isCurrent(afterUnbind));
            assertEquals(2.0f, session.resources().state().snapshot().fontScale, 0.001f);

            controller.pause().stop().destroy();
            assertTrue(session.lifecycle().isClosed());
            // Dispatching after destroy must be a safe no-op.
            updatedAgain.fontScale = 2.25f;
            activity.onConfigurationChanged(updatedAgain);
        } finally {
            manualSession.close();
            session.close();
        }
    }
}
