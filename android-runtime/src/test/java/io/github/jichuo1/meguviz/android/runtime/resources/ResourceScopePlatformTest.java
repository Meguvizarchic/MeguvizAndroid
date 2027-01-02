// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.resources;

import android.app.Activity;
import android.util.TypedValue;
import io.github.jichuo1.meguviz.android.runtime.platform.MainThreadDispatcher;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {27, 29, 30, 37})
public class ResourceScopePlatformTest {
    @Test public void sameThemeApplyStyleRequiresExplicitEpochInvalidation() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            ResourceScope scope = new ResourceScope(new MainThreadDispatcher(), activity, "host", 4);
            assertTrue(scope.owns(activity.getResources()));
            assertFalse(scope.owns(android.content.res.Resources.getSystem()));
            Object sameTheme = activity.getTheme();
            ResourceState.Token token = scope.state().token(ResourceState.THEME);
            activity.getTheme().applyStyle(android.R.style.Theme_Material, true);
            assertSame(sameTheme, activity.getTheme());
            scope.invalidateTheme();
            assertFalse(scope.state().isCurrent(token));
            assertEquals(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 18,
                    activity.getResources().getDisplayMetrics()), scope.spToPixels(18), 0f);
            scope.close(); assertFalse(scope.state().isCurrent(token));
            assertThrows(IllegalStateException.class, () -> scope.owns(activity.getResources()));
        }
    }

    @Test public void unchangedRefreshPreservesTokenAndMainThreadDispatcherGuardsNulls() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            MainThreadDispatcher shared = MainThreadDispatcher.shared();
            assertSame(shared, MainThreadDispatcher.shared());
            assertTrue(shared.isOwnerThread());
            assertThrows(NullPointerException.class, () -> shared.post(null));
            boolean[] ran = {false};
            assertTrue(shared.post(() -> ran[0] = true));
            shared.remove(null); // Must be a no-op and never wipe unrelated queued callbacks.
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            assertTrue("remove(null) must not clear unrelated posted callbacks", ran[0]);

            ResourceScope scope = new ResourceScope(shared, activity, "host", 4);
            ResourceState.Token all = scope.state().token(ResourceState.ALL);
            ResourceSnapshot before = scope.state().snapshot();
            scope.refreshConfiguration();
            assertTrue("unchanged refresh must keep tokens current", scope.state().isCurrent(all));
            assertSame("unchanged refresh must keep the existing snapshot instance", before, scope.state().snapshot());
            scope.close();
        }
    }

    @Test public void spToPixelsRejectsNonFiniteInputs() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            ResourceScope scope = new ResourceScope(MainThreadDispatcher.shared(), activity, "host", 4);
            try {
                assertThrows(IllegalArgumentException.class, () -> scope.spToPixels(Float.NaN));
                assertThrows(IllegalArgumentException.class, () -> scope.spToPixels(Float.POSITIVE_INFINITY));
                assertThrows(IllegalArgumentException.class, () -> scope.spToPixels(Float.NEGATIVE_INFINITY));
            } finally {
                scope.close();
            }
        }
    }

    @Test public void mainThreadDispatcherDclDispatchAndInstanceRemoveIsolation() throws Exception {
        // Concurrent shared() calls from multiple threads must converge on the same instance.
        MainThreadDispatcher expected = MainThreadDispatcher.shared();
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        Thread[] threads = new Thread[6];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> {
                try {
                    start.await();
                    for (int n = 0; n < 20; n++) {
                        assertSame(expected, MainThreadDispatcher.shared());
                    }
                } catch (Throwable thrown) {
                    failure.compareAndSet(null, thrown);
                }
            }, "mtd-dcl-" + i);
            threads[i].start();
        }
        start.countDown();
        for (Thread t : threads) t.join(5000);
        if (failure.get() != null) throw new AssertionError(failure.get());

        // dispatch() runs inline on main thread and posts when called off-main.
        assertThrows(NullPointerException.class, () -> expected.dispatch(null));
        boolean[] inlineRan = {false};
        expected.dispatch(() -> inlineRan[0] = true);
        assertTrue("dispatch() on main thread must execute synchronously", inlineRan[0]);

        boolean[] postedRan = {false};
        Thread bg = new Thread(() -> expected.dispatch(() -> postedRan[0] = true), "mtd-bg-dispatch");
        bg.start();
        bg.join(5000);
        assertFalse("off-main dispatch() must not run before main Looper drains", postedRan[0]);
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertTrue("off-main dispatch() must run when main Looper idles", postedRan[0]);

        // Separate instances lazily allocate distinct Handlers so remove() stays instance-isolated.
        MainThreadDispatcher first = new MainThreadDispatcher();
        MainThreadDispatcher second = new MainThreadDispatcher();
        boolean[] firstRan = {false};
        Runnable sharedTask = () -> firstRan[0] = true;
        assertTrue(first.post(sharedTask));
        second.remove(sharedTask);
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertTrue("remove() on another MainThreadDispatcher instance must not cancel first's callback", firstRan[0]);
    }

    @Test public void closedScopeOperationsReportAccurateClosedMessage() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            ResourceScope scope = new ResourceScope(MainThreadDispatcher.shared(), activity, "host", 4);
            scope.close();
            IllegalStateException ownsError = assertThrows(IllegalStateException.class,
                    () -> scope.owns(activity.getResources()));
            IllegalStateException refreshError = assertThrows(IllegalStateException.class,
                    scope::refreshConfiguration);
            IllegalStateException spError = assertThrows(IllegalStateException.class,
                    () -> scope.spToPixels(14f));
            for (IllegalStateException error : new IllegalStateException[] {ownsError, refreshError, spError}) {
                assertTrue("message must identify closed ResourceScope: " + error.getMessage(),
                        error.getMessage().contains("ResourceScope is closed"));
                assertFalse("message must not falsely mention unit conversions for non-conversion ops: " + error.getMessage(),
                        error.getMessage().contains("unit conversions"));
            }
        }
    }
}
