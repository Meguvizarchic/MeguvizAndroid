// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.platform;

import io.github.jichuo1.meguviz.android.runtime.core.FrameDriver;
import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {27, 37})
public class BudgetFrameDriverPlatformTest {
    @Test public void nonPositiveDeadlineIsReportedAsUnknownSoConsumersKeepTheirBudget() {
        // A non-positive deadline means the platform could not supply one. Passing it through would
        // let a consumer derive a zero work budget and stall the frame, so the driver falls back to
        // the advisory one-argument callback (null deadline) instead.
        assertFalse(BudgetFrameDriver.isUsableDeadline(0L));
        assertFalse(BudgetFrameDriver.isUsableDeadline(-1L));
        assertFalse(BudgetFrameDriver.isUsableDeadline(Long.MIN_VALUE));
        assertTrue(BudgetFrameDriver.isUsableDeadline(1L));
        assertTrue(BudgetFrameDriver.isUsableDeadline(System.nanoTime()));
    }

    @Test public void disabledAndEnabledDriversCanCancelAndReleaseOwnership() {
        OwnerDispatcher owner = new OwnerDispatcher() {
            @Override public boolean isOwnerThread() { return true; }
            @Override public boolean post(Runnable callback) { return false; }
            @Override public void remove(Runnable callback) { }
        };
        for (boolean enabled : new boolean[] {false, true}) {
            BudgetFrameDriver driver = new BudgetFrameDriver(owner, enabled);
            FrameDriver.Callback first = time -> fail("removed callback invoked");
            FrameDriver.Callback second = time -> { };
            assertTrue(driver.request(first)); assertTrue(driver.request(first));
            assertThrows(IllegalStateException.class, () -> driver.request(second));
            driver.remove(first); assertTrue(driver.request(second)); driver.remove(second);
        }
    }

    @Test public void mainThreadHubSharesPlatformCallbackIsolatesFailuresAndClearsWhenIdle() throws Exception {
        OwnerDispatcher owner = MainThreadDispatcher.shared();
        for (boolean enabled : new boolean[] {false, true}) {
            java.lang.reflect.Field hubsField = (enabled && android.os.Build.VERSION.SDK_INT >= 33)
                    ? BudgetFrameDriver.VsyncDriver.class.getDeclaredField("hubs")
                    : ChoreographerDriver.class.getDeclaredField("hubs");
            hubsField.setAccessible(true);

            BudgetFrameDriver d1 = new BudgetFrameDriver(owner, enabled);
            BudgetFrameDriver d2 = new BudgetFrameDriver(owner, enabled);
            BudgetFrameDriver d3 = new BudgetFrameDriver(owner, enabled);

            // 1. Two active clients share one per-Looper hub; removing both clears static hubs map to null.
            FrameDriver.Callback noop1 = t -> { };
            FrameDriver.Callback noop2 = t -> { };
            assertTrue(d1.request(noop1));
            assertTrue(d2.request(noop2));
            java.util.Map<?, ?> activeHubs = (java.util.Map<?, ?>) hubsField.get(null);
            assertNotNull("active clients must populate per-Looper hub", activeHubs);
            assertEquals("clients on same Looper must share one hub", 1, activeHubs.size());
            d1.remove(noop1);
            assertNotNull("hub must stay alive while d2 is still pending", hubsField.get(null));
            d2.remove(noop2);
            assertNull("static hubs map must clear to null when client count reaches zero", hubsField.get(null));

            // 2. Multi-client delivery isolates non-fatal exceptions so healthy siblings still run in the same frame.
            java.util.concurrent.atomic.AtomicInteger firstCalls = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger thirdCalls = new java.util.concurrent.atomic.AtomicInteger();
            assertTrue(d1.request(t -> firstCalls.incrementAndGet()));
            assertTrue(d2.request(t -> { throw new IllegalStateException("hub client 2 boom"); }));
            assertTrue(d3.request(t -> thirdCalls.incrementAndGet()));
            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                    () -> org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                            .idleFor(java.time.Duration.ofMillis(20)));
            assertEquals("hub client 2 boom", thrown.getMessage());
            assertEquals(1, firstCalls.get());
            assertEquals("healthy sibling after failing client must still run", 1, thirdCalls.get());
            assertNull("static hubs map must clear after frame dispatch finishes", hubsField.get(null));

            // 3. Fatal Error rethrows immediately while re-queueing undelivered siblings for the next frame.
            java.util.concurrent.atomic.AtomicInteger survivorCalls = new java.util.concurrent.atomic.AtomicInteger();
            assertTrue(d1.request(t -> { throw new LinkageError("hub fatal"); }));
            assertTrue(d2.request(t -> survivorCalls.incrementAndGet()));
            LinkageError fatal = assertThrows(LinkageError.class,
                    () -> org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                            .idleFor(java.time.Duration.ofMillis(20)));
            assertEquals("hub fatal", fatal.getMessage());
            assertEquals("sibling after fatal error must wait for next frame", 0, survivorCalls.get());
            assertNotNull("hub must remain registered for re-queued sibling", hubsField.get(null));
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(20));
            assertEquals("re-queued sibling must execute on next frame", 1, survivorCalls.get());
            assertNull("static hubs map must clear once re-queued sibling drains", hubsField.get(null));

            // 4. Reentrant cancel + re-request of sibling d2 inside d1's callback must wait for next frame.
            java.util.concurrent.atomic.AtomicInteger staleCalls = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger nextFrameCalls = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger nextFrameCallsSeenByD3 = new java.util.concurrent.atomic.AtomicInteger(-1);
            java.util.concurrent.atomic.AtomicLong d1FrameTime = new java.util.concurrent.atomic.AtomicLong(-1L);
            java.util.concurrent.atomic.AtomicLong d3FrameTime = new java.util.concurrent.atomic.AtomicLong(-1L);
            java.util.concurrent.atomic.AtomicLong d2NewFrameTime = new java.util.concurrent.atomic.AtomicLong(-1L);
            FrameDriver.Callback d2Old = t -> staleCalls.incrementAndGet();
            FrameDriver.Callback d2New = t -> {
                nextFrameCalls.incrementAndGet();
                d2NewFrameTime.set(t);
            };
            assertTrue(d1.request(t -> {
                d1FrameTime.set(t);
                d2.remove(d2Old);
                assertTrue(d2.request(d2New));
            }));
            assertTrue(d2.request(d2Old));
            assertTrue(d3.request(t -> {
                d3FrameTime.set(t);
                nextFrameCallsSeenByD3.set(nextFrameCalls.get());
            }));
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(20));
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(20));
            assertEquals("cancelled sibling callback must not fire", 0, staleCalls.get());
            assertEquals("re-requested sibling must not run in the same frame before d3", 0, nextFrameCallsSeenByD3.get());
            assertEquals("d1 and d3 must run in the same frame", d1FrameTime.get(), d3FrameTime.get());
            assertEquals("re-requested sibling must fire once on the next frame", 1, nextFrameCalls.get());
            assertTrue("re-requested sibling must receive a later frame time", d2NewFrameTime.get() > d1FrameTime.get());
            assertNull("static hubs map must clear after next-frame dispatch", hubsField.get(null));
        }
    }
}
