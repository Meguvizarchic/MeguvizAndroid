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
            Class<?> holderClass = (enabled && android.os.Build.VERSION.SDK_INT >= 33)
                    ? BudgetFrameDriver.VsyncDriver.class
                    : ChoreographerDriver.class;
            java.lang.reflect.Field hubsField = holderClass.getDeclaredField("hubs");
            java.lang.reflect.Field mainHubField = holderClass.getDeclaredField("mainHub");
            hubsField.setAccessible(true);
            mainHubField.setAccessible(true);

            BudgetFrameDriver d1 = new BudgetFrameDriver(owner, enabled);
            BudgetFrameDriver d2 = new BudgetFrameDriver(owner, enabled);
            BudgetFrameDriver d3 = new BudgetFrameDriver(owner, enabled);

            // 1. Two active clients share the dedicated main-Looper hub; hubs map stays null and
            //    removing both clears all client references on the retained main-Looper slot.
            FrameDriver.Callback noop1 = t -> { };
            FrameDriver.Callback noop2 = t -> { };
            assertTrue(d1.request(noop1));
            Object hub = mainHubField.get(null);
            assertNotNull("active main-Looper client must populate mainHub", hub);
            assertNull("main Looper must use dedicated slot instead of hubs map", hubsField.get(null));
            assertTrue(d2.request(noop2));
            assertSame("clients on main Looper must share one hub", hub, mainHubField.get(null));
            d1.remove(noop1);
            assertEquals("hub must stay active while d2 is still pending", 1, readActiveCount(hub));
            d2.remove(noop2);
            assertSame("mainHub slot must remain reusable on idle", hub, mainHubField.get(null));
            assertHubIdleAndClean(hub);
            assertNull("non-main hubs map must remain null", hubsField.get(null));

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
            assertHubIdleAndClean(mainHubField.get(null));

            // 3. Fatal Error rethrows immediately while re-queueing undelivered siblings for the next frame.
            BudgetFrameDriver f1 = new BudgetFrameDriver(owner, enabled);
            BudgetFrameDriver f2 = new BudgetFrameDriver(owner, enabled);
            java.util.concurrent.atomic.AtomicInteger survivorCalls = new java.util.concurrent.atomic.AtomicInteger();
            assertTrue(f1.request(t -> { throw new LinkageError("hub fatal"); }));
            assertTrue(f2.request(t -> survivorCalls.incrementAndGet()));
            LinkageError fatal = assertThrows(LinkageError.class,
                    () -> org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                            .idleFor(java.time.Duration.ofMillis(20)));
            assertEquals("hub fatal", fatal.getMessage());
            assertEquals("sibling after fatal error must wait for next frame", 0, survivorCalls.get());
            assertEquals("hub must remain registered for re-queued sibling", 1, readActiveCount(mainHubField.get(null)));
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(20));
            assertEquals("re-queued sibling must execute on next frame", 1, survivorCalls.get());
            assertHubIdleAndClean(mainHubField.get(null));

            // 4. Reentrant cancel + re-request of sibling r2 inside r1's callback must wait for next frame.
            BudgetFrameDriver r1 = new BudgetFrameDriver(owner, enabled);
            BudgetFrameDriver r2 = new BudgetFrameDriver(owner, enabled);
            BudgetFrameDriver r3 = new BudgetFrameDriver(owner, enabled);
            java.util.concurrent.atomic.AtomicInteger staleCalls = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger nextFrameCalls = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger nextFrameCallsSeenByR3 = new java.util.concurrent.atomic.AtomicInteger(-1);
            java.util.concurrent.atomic.AtomicLong r1FrameTime = new java.util.concurrent.atomic.AtomicLong(-1L);
            java.util.concurrent.atomic.AtomicLong r3FrameTime = new java.util.concurrent.atomic.AtomicLong(-1L);
            java.util.concurrent.atomic.AtomicLong r2NewFrameTime = new java.util.concurrent.atomic.AtomicLong(-1L);
            FrameDriver.Callback r2Old = t -> staleCalls.incrementAndGet();
            FrameDriver.Callback r2New = t -> {
                nextFrameCalls.incrementAndGet();
                r2NewFrameTime.set(t);
            };
            assertTrue(r1.request(t -> {
                r1FrameTime.set(t);
                r2.remove(r2Old);
                assertTrue(r2.request(r2New));
            }));
            assertTrue(r2.request(r2Old));
            assertTrue(r3.request(t -> {
                r3FrameTime.set(t);
                nextFrameCallsSeenByR3.set(nextFrameCalls.get());
            }));
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(20));
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(20));
            assertEquals("cancelled sibling callback must not fire", 0, staleCalls.get());
            assertEquals("re-requested sibling must not run in the same frame before r3", 0, nextFrameCallsSeenByR3.get());
            assertEquals("r1 and r3 must run in the same frame", r1FrameTime.get(), r3FrameTime.get());
            assertEquals("re-requested sibling must fire once on the next frame", 1, nextFrameCalls.get());
            assertTrue("re-requested sibling must receive a later frame time", r2NewFrameTime.get() > r1FrameTime.get());
            assertHubIdleAndClean(mainHubField.get(null));
            assertNull("non-main hubs map must remain null after main-Looper dispatch", hubsField.get(null));
        }
    }

    @Test public void mainLooperHubReusesSlotNonMainLooperClearsOnIdleAndMultiClientRotatesFairly() throws Exception {
        OwnerDispatcher mainOwner = MainThreadDispatcher.shared();
        for (boolean enabled : new boolean[] {false, true}) {
            Class<?> holderClass = (enabled && android.os.Build.VERSION.SDK_INT >= 33)
                    ? BudgetFrameDriver.VsyncDriver.class
                    : ChoreographerDriver.class;
            java.lang.reflect.Field hubsField = holderClass.getDeclaredField("hubs");
            java.lang.reflect.Field mainHubField = holderClass.getDeclaredField("mainHub");
            hubsField.setAccessible(true);
            mainHubField.setAccessible(true);

            // 1. MainLooper reuses one dedicated hub and spare PlatformCallback across idle gaps
            //    while retaining zero business client references.
            BudgetFrameDriver steady = new BudgetFrameDriver(mainOwner, enabled);
            java.util.concurrent.atomic.AtomicInteger steadyCalls = new java.util.concurrent.atomic.AtomicInteger();
            assertTrue(steady.request(t -> steadyCalls.incrementAndGet()));
            Object firstMainHub = mainHubField.get(null);
            assertNotNull(firstMainHub);
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(20));
            assertEquals(1, steadyCalls.get());
            assertSame("mainHub must stay cached across frames", firstMainHub, mainHubField.get(null));
            assertHubIdleAndClean(firstMainHub);
            java.lang.reflect.Field spareField = firstMainHub.getClass().getDeclaredField("spare");
            spareField.setAccessible(true);
            Object firstSpare = spareField.get(firstMainHub);
            assertNotNull("mainHub must retain spare platform callback across idle", firstSpare);

            assertTrue(steady.request(t -> steadyCalls.incrementAndGet()));
            assertSame("second frame must reuse the exact same mainHub", firstMainHub, mainHubField.get(null));
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(20));
            assertEquals(2, steadyCalls.get());
            assertSame("second frame must reuse the spare platform callback", firstSpare, spareField.get(firstMainHub));
            assertHubIdleAndClean(firstMainHub);

            // 2. Non-main Looper (HandlerThread) must NOT retain a static hub entry when idle.
            android.os.HandlerThread bgThread = new android.os.HandlerThread("frame-driver-non-main-" + enabled);
            bgThread.start();
            try {
                android.os.Looper bgLooper = bgThread.getLooper();
                android.os.Handler bgHandler = new android.os.Handler(bgLooper);
                java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.atomic.AtomicReference<Throwable> bgFailure = new java.util.concurrent.atomic.AtomicReference<>();
                bgHandler.post(() -> {
                    try {
                        OwnerDispatcher bgOwner = new OwnerDispatcher() {
                            @Override public boolean isOwnerThread() { return Thread.currentThread() == bgThread; }
                            @Override public boolean post(Runnable callback) { return bgHandler.post(callback); }
                            @Override public void remove(Runnable callback) { bgHandler.removeCallbacks(callback); }
                        };
                        BudgetFrameDriver bg1 = new BudgetFrameDriver(bgOwner, enabled);
                        BudgetFrameDriver bg2 = new BudgetFrameDriver(bgOwner, enabled);
                        FrameDriver.Callback cb1 = t -> { };
                        FrameDriver.Callback cb2 = t -> { };
                        assertTrue(bg1.request(cb1));
                        assertTrue(bg2.request(cb2));
                        java.util.Map<?, ?> activeHubs = (java.util.Map<?, ?>) hubsField.get(null);
                        assertNotNull("non-main Looper must register in hubs map while active", activeHubs);
                        assertTrue("hubs map must key by non-main Looper", activeHubs.containsKey(bgLooper));
                        assertNotSame("non-main hub must be distinct from mainHub", firstMainHub, activeHubs.get(bgLooper));
                        bg1.remove(cb1);
                        assertNotNull("non-main hub must remain while bg2 is pending", hubsField.get(null));
                        bg2.remove(cb2);
                        assertNull("non-main Looper hub must be removed on idle to prevent HandlerThread leaks",
                                hubsField.get(null));
                    } catch (Throwable error) {
                        bgFailure.set(error);
                    } finally {
                        done.countDown();
                    }
                });
                assertTrue("background thread task timed out", done.await(5, java.util.concurrent.TimeUnit.SECONDS));
                if (bgFailure.get() != null) throw new AssertionError(bgFailure.get());
                assertNull("hubs map must stay null after non-main Looper idles", hubsField.get(null));
            } finally {
                bgThread.quitSafely();
                bgThread.join(5000);
            }

            // 3a. Multi-client fair rotation when clients continuously re-request inside callbacks.
            BudgetFrameDriver[] continuous = {
                    new BudgetFrameDriver(mainOwner, enabled),
                    new BudgetFrameDriver(mainOwner, enabled),
                    new BudgetFrameDriver(mainOwner, enabled)
            };
            java.util.List<java.util.List<Integer>> continuousFrames = new java.util.ArrayList<>();
            java.util.List<Integer> currentFrame = new java.util.ArrayList<>();
            int[] remainingPerClient = {3, 3, 3};
            FrameDriver.Callback[] continuousCallbacks = new FrameDriver.Callback[3];
            for (int i = 0; i < 3; i++) {
                final int id = i;
                continuousCallbacks[i] = t -> {
                    currentFrame.add(id);
                    if (currentFrame.size() == 3) {
                        continuousFrames.add(new java.util.ArrayList<>(currentFrame));
                        currentFrame.clear();
                    }
                    if (--remainingPerClient[id] > 0) {
                        assertTrue(continuous[id].request(continuousCallbacks[id]));
                    }
                };
                assertTrue(continuous[i].request(continuousCallbacks[i]));
            }
            for (int f = 0; f < 3; f++) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                        .idleFor(java.time.Duration.ofMillis(20));
            }
            assertEquals(java.util.Arrays.asList(
                    java.util.Arrays.asList(0, 1, 2),
                    java.util.Arrays.asList(1, 2, 0),
                    java.util.Arrays.asList(2, 0, 1)), continuousFrames);
            assertHubIdleAndClean(mainHubField.get(null));

            // 3b. Multi-client fair rotation when external code re-requests in fixed order across idle gaps.
            BudgetFrameDriver[] external = {
                    new BudgetFrameDriver(mainOwner, enabled),
                    new BudgetFrameDriver(mainOwner, enabled),
                    new BudgetFrameDriver(mainOwner, enabled)
            };
            java.util.List<java.util.List<Integer>> externalFrames = new java.util.ArrayList<>();
            for (int f = 0; f < 3; f++) {
                java.util.List<Integer> frameOrder = new java.util.ArrayList<>();
                for (int i = 0; i < 3; i++) {
                    final int id = i;
                    assertTrue(external[i].request(t -> frameOrder.add(id)));
                }
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                        .idleFor(java.time.Duration.ofMillis(20));
                externalFrames.add(frameOrder);
            }
            assertEquals(java.util.Arrays.asList(
                    java.util.Arrays.asList(0, 1, 2),
                    java.util.Arrays.asList(1, 2, 0),
                    java.util.Arrays.asList(2, 0, 1)), externalFrames);
            assertHubIdleAndClean(mainHubField.get(null));
        }
    }

    private static int readActiveCount(Object hub) throws Exception {
        java.lang.reflect.Field activeCount = hub.getClass().getDeclaredField("activeCount");
        activeCount.setAccessible(true);
        return activeCount.getInt(hub);
    }

    private static void assertHubIdleAndClean(Object hub) throws Exception {
        assertNotNull(hub);
        assertEquals("idle hub must have activeCount == 0", 0, readActiveCount(hub));
        for (String name : new String[] {"singleClient", "currentCallback"}) {
            java.lang.reflect.Field field = hub.getClass().getDeclaredField(name);
            field.setAccessible(true);
            assertNull("idle hub must clear " + name, field.get(hub));
        }
        for (String arrayName : new String[] {"clients", "snapshotBuffer"}) {
            java.lang.reflect.Field field = hub.getClass().getDeclaredField(arrayName);
            field.setAccessible(true);
            Object[] array = (Object[]) field.get(hub);
            if (array != null) {
                for (Object slot : array) {
                    assertNull("idle hub must clear every slot in " + arrayName, slot);
                }
            }
        }
    }
}
