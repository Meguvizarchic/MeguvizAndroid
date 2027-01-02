// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.core;

import org.junit.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class FrameSchedulerContractTest {
    @Test public void registrationCoalescingAndIndependentOwnerCancellation() {
        ControlledRuntime runtime = new ControlledRuntime(); FrameScheduler scheduler = runtime.scheduler(64);
        AtomicInteger callbacks = new AtomicInteger();
        FrameScheduler.FrameChannel channel = scheduler.openChannel(new Object(), (tick, quota) -> { callbacks.incrementAndGet(); return 1; }, 16);
        assertFalse(runtime.hasFrame());
        for (int i = 0; i < 10_000; i++) channel.requestFrame();
        assertEquals(1, runtime.frameRequests); runtime.frame();
        assertEquals(1, callbacks.get()); assertFalse(runtime.hasFrame());

        ControlledRuntime cancelRuntime = new ControlledRuntime(); FrameScheduler cancelScheduler = cancelRuntime.scheduler(64);
        List<Integer> calls = new ArrayList<>();
        FrameScheduler.FrameChannel left = cancelScheduler.openChannel(new Object(), (tick, quota) -> { calls.add(1); return 1; }, 16);
        FrameScheduler.FrameChannel right = cancelScheduler.openChannel(new Object(), (tick, quota) -> { calls.add(2); return 1; }, 16);
        left.requestFrame(); right.requestFrame(); left.close();
        assertTrue(cancelRuntime.hasFrame()); cancelRuntime.frame(); assertEquals(Arrays.asList(2), calls);
        assertFalse(cancelRuntime.hasFrame());
    }

    @Test public void batchSnapshotCancellationAndReentryCreateOneLaterBatch() {
        ControlledRuntime runtime = new ControlledRuntime(); FrameScheduler scheduler = runtime.scheduler(64);
        FrameScheduler.FrameChannel[] second = new FrameScheduler.FrameChannel[1];
        FrameScheduler.FrameChannel first = scheduler.openChannel(new Object(), (tick, quota) -> { second[0].cancelPending(); return 1; }, 16);
        second[0] = scheduler.openChannel(new Object(), (tick, quota) -> { fail("cancelled selected channel"); return 1; }, 16);
        first.requestFrame(); second[0].requestFrame(); runtime.frame(); assertFalse(runtime.hasFrame());

        ControlledRuntime reentryRuntime = new ControlledRuntime(); FrameScheduler reentryScheduler = reentryRuntime.scheduler(64);
        List<Long> frames = new ArrayList<>(); FrameScheduler.FrameChannel[] channel = new FrameScheduler.FrameChannel[1];
        channel[0] = reentryScheduler.openChannel(new Object(), (tick, quota) -> {
            frames.add(tick.sequence());
            if (frames.size() < 3) { channel[0].requestFrame(); channel[0].requestFrame(); }
            return 1;
        }, 1);
        channel[0].requestFrame(); reentryRuntime.frame(); assertEquals(Arrays.asList(1L), frames);
        reentryRuntime.drain(); assertEquals(Arrays.asList(1L, 2L, 3L), frames); assertEquals(3, reentryRuntime.frameRequests);
    }

    @Test public void sameOwnerSingleChannelAndGlobalQuotaRotation() {
        ControlledRuntime runtime = new ControlledRuntime(); FrameScheduler scheduler = runtime.scheduler(64); Object owner = new Object();
        FrameScheduler.FrameChannel channel = scheduler.openChannel(owner, (tick, quota) -> 1, 1);
        assertThrows(IllegalStateException.class, () -> scheduler.openChannel(owner, (tick, quota) -> 1, 1));
        channel.close(); scheduler.openChannel(owner, (tick, quota) -> 1, 1);

        ControlledRuntime quotaRuntime = new ControlledRuntime(); FrameScheduler quotaScheduler = quotaRuntime.scheduler(1);
        int[] counts = new int[3]; FrameScheduler.FrameChannel[] channels = new FrameScheduler.FrameChannel[3];
        for (int i = 0; i < channels.length; i++) {
            final int index = i;
            channels[i] = quotaScheduler.openChannel(new Object(), (tick, quota) -> {
                assertEquals(1, quota); counts[index]++; channels[index].requestFrame(); return 1;
            }, 16);
            channels[i].requestFrame();
        }
        for (int i = 0; i < 12; i++) quotaRuntime.frame();
        assertArrayEquals(new int[] {4, 4, 4}, counts);
        quotaScheduler.close(); assertFalse(quotaRuntime.hasFrame());
    }

    @Test public void mailboxAlternationAndCallbackFailureKeepOtherOwners() {
        ControlledRuntime runtime = new ControlledRuntime(); FrameScheduler scheduler = runtime.scheduler(2);
        LifecycleScope scope = runtime.activeScope(); WorkToken token = scope.lease(0).token();
        BoundedMailbox box = new BoundedMailbox(scope, scheduler, runtime.errors::add, 2, 32, 2);
        AtomicInteger states = new AtomicInteger(); AtomicInteger commands = new AtomicInteger();
        for (int i = 0; i < 32; i++) box.offerCommand(token, commands::incrementAndGet, () -> {});
        box.offerState(box.newSlot(), token, states::incrementAndGet, () -> {});
        runtime.frame(); assertEquals(1, states.get()); assertEquals(1, commands.get());
        box.close();

        ControlledRuntime failureRuntime = new ControlledRuntime(); FrameScheduler failureScheduler = failureRuntime.scheduler(2);
        AtomicInteger healthy = new AtomicInteger();
        FrameScheduler.FrameChannel bad = failureScheduler.openChannel(new Object(), (tick, quota) -> { throw new IllegalStateException("bad"); }, 1);
        FrameScheduler.FrameChannel good = failureScheduler.openChannel(new Object(), (tick, quota) -> { healthy.incrementAndGet(); return 1; }, 1);
        bad.requestFrame(); good.requestFrame(); failureRuntime.drain();
        assertTrue(bad.isClosed()); assertEquals(1, healthy.get()); assertEquals(1, failureRuntime.errors.size());

        // A throwing close listener must not hide the original drain failure.
        ControlledRuntime closeRuntime = new ControlledRuntime(); FrameScheduler closeScheduler = closeRuntime.scheduler(2);
        FrameScheduler.FrameChannel badClose = closeScheduler.openChannel(new Object(),
                (tick, quota) -> { throw new IllegalStateException("drain failure"); }, 1);
        badClose.onClose(() -> { throw new IllegalStateException("close failure"); });
        badClose.requestFrame();
        closeRuntime.frame();
        assertEquals(1, closeRuntime.errors.size());
        assertEquals("drain failure", closeRuntime.errors.get(0).getMessage());
        assertNotNull(closeRuntime.errors.get(0).getSuppressed());
        assertEquals("close failure", closeRuntime.errors.get(0).getSuppressed()[0].getMessage());
    }

    @Test public void fatalErrorPropagatesAndInjectedBrokenFixtureIsDetected() {
        ControlledRuntime runtime = new ControlledRuntime(); FrameScheduler scheduler = runtime.scheduler(2);
        AtomicInteger healthy = new AtomicInteger();
        FrameScheduler.FrameChannel bad = scheduler.openChannel(new Object(), (tick, quota) -> { throw new OutOfMemoryError("injected"); }, 1);
        FrameScheduler.FrameChannel good = scheduler.openChannel(new Object(), (tick, quota) -> { healthy.incrementAndGet(); return 1; }, 1);
        bad.requestFrame(); good.requestFrame();
        assertThrows(OutOfMemoryError.class, runtime::frame); assertTrue(runtime.hasFrame());
        runtime.frame(); assertEquals(1, healthy.get()); assertFalse(runtime.hasFrame());

        ControlledRuntime fixtureRuntime = new ControlledRuntime(); FrameDriver.Callback callback = nanos -> {};
        fixtureRuntime.request(callback);
        assertThrows(AssertionError.class, () -> fixtureRuntime.request(callback));
        fixtureRuntime.remove(callback); assertThrows(AssertionError.class, fixtureRuntime::frame);
    }

    @Test public void closedChannelRetainsNeitherSharedSchedulerNorCallbacks() throws Exception {
        ControlledRuntime runtime = new ControlledRuntime(); FrameScheduler scheduler = runtime.scheduler(2);
        FrameScheduler.FrameChannel channel = scheduler.openChannel(new Object(), (tick, quota) -> 1, 1);
        AtomicInteger closed = new AtomicInteger(); channel.onClose(closed::incrementAndGet); channel.close();
        for (String name : Arrays.asList("scheduler", "identity", "callback", "closeListener")) {
            java.lang.reflect.Field field = channel.getClass().getDeclaredField(name); field.setAccessible(true);
            assertNull("Owned reference " + name, field.get(channel));
        }
        assertEquals(1, closed.get()); channel.close(); assertEquals(1, closed.get());
    }

    @Test public void fatalErrorInChannelIsNotMaskedByFinallyScheduleFailure() {
        ControlledRuntime runtime = new ControlledRuntime();
        FrameScheduler scheduler = runtime.scheduler(2);
        FrameScheduler.FrameChannel bad = scheduler.openChannel(new Object(), (tick, quota) -> {
            runtime.rejectFrame = true;
            throw new OutOfMemoryError("primary fatal");
        }, 1);
        FrameScheduler.FrameChannel good = scheduler.openChannel(new Object(), (tick, quota) -> 1, 1);
        bad.requestFrame(); good.requestFrame();
        OutOfMemoryError thrown = assertThrows(OutOfMemoryError.class, runtime::frame);
        assertEquals("primary fatal", thrown.getMessage());
        assertEquals(1, thrown.getSuppressed().length);
        assertTrue(thrown.getSuppressed()[0] instanceof IllegalStateException);
        runtime.rejectFrame = false;
        scheduler.close();

        // Driver request failure must still reach ErrorSink even when channel.onClose throws during cleanup.
        ControlledRuntime scheduleRuntime = new ControlledRuntime();
        FrameDriver throwingRequestDriver = new FrameDriver() {
            @Override public boolean request(FrameDriver.Callback callback) {
                throw new IllegalArgumentException("driver boom");
            }
            @Override public void remove(FrameDriver.Callback callback) { }
        };
        FrameScheduler failingScheduler = new FrameScheduler(scheduleRuntime, throwingRequestDriver, scheduleRuntime.errors::add, 2);
        FrameScheduler.FrameChannel ch = failingScheduler.openChannel(new Object(), (tick, quota) -> 1, 1);
        ch.onClose(() -> { throw new IllegalStateException("close boom"); });
        IllegalStateException wrapped = assertThrows(IllegalStateException.class, ch::requestFrame);
        assertEquals("Frame driver failed", wrapped.getMessage());
        assertTrue(wrapped.getCause() instanceof IllegalArgumentException);
        assertEquals("driver boom", wrapped.getCause().getMessage());
        assertEquals(2, scheduleRuntime.errors.size());
        assertEquals("close boom", scheduleRuntime.errors.get(0).getMessage());
        assertEquals("driver boom", scheduleRuntime.errors.get(1).getMessage());

        // A Fatal Error thrown from channel.onClose during schedule() rollback must preserve the driver failure.
        ControlledRuntime fatalCleanupRuntime = new ControlledRuntime();
        FrameScheduler fatalCleanupScheduler = new FrameScheduler(fatalCleanupRuntime, throwingRequestDriver, fatalCleanupRuntime.errors::add, 2);
        FrameScheduler.FrameChannel fatalCh = fatalCleanupScheduler.openChannel(new Object(), (tick, quota) -> 1, 1);
        fatalCh.onClose(() -> { throw new OutOfMemoryError("cleanup oom"); });
        OutOfMemoryError cleanupFatal = assertThrows(OutOfMemoryError.class, fatalCh::requestFrame);
        assertEquals("cleanup oom", cleanupFatal.getMessage());
        assertEquals(1, cleanupFatal.getSuppressed().length);
        assertEquals("driver boom", cleanupFatal.getSuppressed()[0].getMessage());

        // A primary Fatal Error from driver.request() must never be masked by a secondary Fatal Error from close().
        ControlledRuntime fatalDriverRuntime = new ControlledRuntime();
        FrameDriver fatalRequestDriver = new FrameDriver() {
            @Override public boolean request(FrameDriver.Callback callback) {
                throw new LinkageError("driver fatal");
            }
            @Override public void remove(FrameDriver.Callback callback) { }
        };
        FrameScheduler fatalDriverScheduler = new FrameScheduler(fatalDriverRuntime, fatalRequestDriver, fatalDriverRuntime.errors::add, 2);
        FrameScheduler.FrameChannel fatalDriverCh = fatalDriverScheduler.openChannel(new Object(), (tick, quota) -> 1, 1);
        fatalDriverCh.onClose(() -> { throw new OutOfMemoryError("cleanup oom"); });
        LinkageError primaryFatal = assertThrows(LinkageError.class, fatalDriverCh::requestFrame);
        assertEquals("driver fatal", primaryFatal.getMessage());
        assertEquals(1, primaryFatal.getSuppressed().length);
        assertEquals("cleanup oom", primaryFatal.getSuppressed()[0].getMessage());
    }

    @Test public void bitmapRotationAndOver64ChannelsPreserveOrderAndNonFatalErrorPropagates() {
        ControlledRuntime runtime = new ControlledRuntime();
        FrameScheduler scheduler = runtime.scheduler(128);
        List<Integer> order = new ArrayList<>();
        FrameScheduler.FrameChannel[] channels = new FrameScheduler.FrameChannel[66];
        for (int i = 0; i < channels.length; i++) {
            final int id = i;
            channels[i] = scheduler.openChannel(new Object(), (tick, quota) -> { order.add(id); return 1; }, 1);
        }
        // Mark channel 64 pending, then close channel 5 so channel 64 shifts into bitmap slot 63.
        channels[64].requestFrame();
        channels[5].close();
        // Close one more channel (6) so total channels drops to 64 (bitmap path active!).
        channels[6].close();
        channels[2].requestFrame();
        runtime.frame();
        assertEquals(Arrays.asList(2, 64), order);

        // Next frame cursor rotates past index 0; channels [1, 63] must fire in rotated order.
        order.clear();
        channels[0].requestFrame();
        channels[64].requestFrame();
        runtime.frame();
        assertEquals(Arrays.asList(64, 0), order);

        // Non-fatal Error in FrameChannel.onClose must propagate directly, not wrapped in IllegalStateException.
        FrameScheduler.FrameChannel errorCh = scheduler.openChannel(new Object(), (tick, quota) -> 0, 1);
        errorCh.onClose(() -> { throw new AssertionError("non-fatal channel error"); });
        AssertionError thrown = assertThrows(AssertionError.class, errorCh::close);
        assertEquals("non-fatal channel error", thrown.getMessage());
        scheduler.close();
    }

    @Test public void deadlineSlicingOver64MultiWordRemovalAndBatchShrinkHold() throws Exception {
        // 1. API 33+ deadline slicing: expired deadline still runs at least 1 channel per frame
        //    and defers remaining channels to subsequent frames without starvation.
        ControlledRuntime deadlineRuntime = new ControlledRuntime();
        FrameDriver.Callback[] pendingCallback = new FrameDriver.Callback[1];
        FrameDriver deadlineDriver = new FrameDriver() {
            @Override public boolean request(FrameDriver.Callback callback) {
                assertNull(pendingCallback[0]);
                pendingCallback[0] = callback;
                return true;
            }
            @Override public void remove(FrameDriver.Callback callback) {
                if (pendingCallback[0] == callback) pendingCallback[0] = null;
            }
        };
        FrameScheduler deadlineScheduler = new FrameScheduler(deadlineRuntime, deadlineDriver, deadlineRuntime.errors::add, 10);
        List<Integer> ran = new ArrayList<>();
        FrameScheduler.FrameChannel[] dChannels = new FrameScheduler.FrameChannel[3];
        for (int i = 0; i < dChannels.length; i++) {
            final int id = i;
            dChannels[i] = deadlineScheduler.openChannel(new Object(), (tick, quota) -> { ran.add(id); return 1; }, 4);
            dChannels[i].requestFrame();
        }
        for (int frame = 0; frame < 3; frame++) {
            assertNotNull("remaining channels must stay scheduled", pendingCallback[0]);
            FrameDriver.Callback cb = pendingCallback[0];
            pendingCallback[0] = null;
            long now = System.nanoTime();
            // Deadline within 1ms reserve => workBudgetNanosOr == 0 after first channel executes.
            cb.onFrame(now, now + 50_000L, now + 16_000_000L);
            assertEquals("expired deadline must run exactly one channel per frame", frame + 1, ran.size());
        }
        assertEquals(Arrays.asList(0, 1, 2), ran);
        assertNull("all channels drained", pendingCallback[0]);

        // Legacy hasDeadline == false keeps deterministic globalQuota behavior across all 3 channels in 1 frame.
        ran.clear();
        for (FrameScheduler.FrameChannel ch : dChannels) ch.requestFrame();
        FrameDriver.Callback legacyCb = pendingCallback[0];
        pendingCallback[0] = null;
        legacyCb.onFrame(System.nanoTime());
        assertEquals(3, ran.size());
        deadlineScheduler.close();

        // 2. >64 channels spanning 3 words (135 channels) with cross-word removal shifts.
        ControlledRuntime multiRuntime = new ControlledRuntime();
        FrameScheduler multiScheduler = multiRuntime.scheduler(256);
        List<Integer> fired = new ArrayList<>();
        FrameScheduler.FrameChannel[] channels = new FrameScheduler.FrameChannel[135];
        for (int i = 0; i < channels.length; i++) {
            final int id = i;
            channels[i] = multiScheduler.openChannel(new Object(), (tick, quota) -> { fired.add(id); return 1; }, 1);
        }
        int[] pendingIds = {0, 62, 63, 64, 65, 126, 127, 128, 134};
        for (int id : pendingIds) channels[id].requestFrame();
        // Close boundary channels across words 0, 1, and 2 before frame fires.
        channels[10].close();
        channels[63].close();
        channels[64].close();
        channels[127].close();
        multiRuntime.frame();
        assertEquals(Arrays.asList(0, 62, 65, 126, 128, 134), fired);
        assertFalse(multiRuntime.hasFrame());

        // Close down below 64 channels and verify extraPendingBits is cleared and single-word fast path works.
        for (int i = 60; i < channels.length; i++) channels[i].close();
        java.lang.reflect.Field extraBitsField = FrameScheduler.class.getDeclaredField("extraPendingBits");
        extraBitsField.setAccessible(true);
        assertNull("extraPendingBits must clear once channels <= 64", extraBitsField.get(multiScheduler));
        fired.clear();
        channels[0].requestFrame();
        channels[59].requestFrame();
        multiRuntime.frame();
        assertEquals(Arrays.asList(59, 0), fired);
        multiScheduler.close();

        // 3. batchEntries high-watermark hysteresis shrink (>=64 length, 8 consecutive low frames).
        ControlledRuntime shrinkRuntime = new ControlledRuntime();
        FrameScheduler shrinkScheduler = shrinkRuntime.scheduler(128);
        FrameScheduler.FrameChannel[] shrinkChannels = new FrameScheduler.FrameChannel[80];
        for (int i = 0; i < shrinkChannels.length; i++) {
            shrinkChannels[i] = shrinkScheduler.openChannel(new Object(), (tick, quota) -> 1, 1);
        }
        shrinkChannels[0].requestFrame();
        shrinkRuntime.frame();
        java.lang.reflect.Field batchField = FrameScheduler.class.getDeclaredField("batchEntries");
        batchField.setAccessible(true);
        assertTrue(((Object[]) batchField.get(shrinkScheduler)).length >= 80);
        for (int i = 5; i < shrinkChannels.length; i++) shrinkChannels[i].close();
        // First 7 low-watermark frames must not shrink (hysteresis).
        for (int f = 0; f < 7; f++) {
            shrinkChannels[0].requestFrame();
            shrinkRuntime.frame();
            assertTrue("hysteresis must keep buffer before frame 8", ((Object[]) batchField.get(shrinkScheduler)).length >= 80);
        }
        // 8th consecutive low-watermark frame shrinks batchEntries to max(16, 5 * 2) = 16.
        shrinkChannels[0].requestFrame();
        shrinkRuntime.frame();
        assertEquals(16, ((Object[]) batchField.get(shrinkScheduler)).length);
        shrinkScheduler.close();
    }

    @Test public void sparseChannelDeferredCursorEliminatesStarvationAndBudgetLatchHolds() {
        // 1. 10 channels with globalQuota=1 where only indices 0 and 9 stay active must alternate
        //    strictly 1:1 rather than starving channel 0 for N-1 frames.
        ControlledRuntime quotaRuntime = new ControlledRuntime();
        FrameScheduler quotaScheduler = quotaRuntime.scheduler(1);
        List<Integer> order = new ArrayList<>();
        int[] counts = new int[10];
        FrameScheduler.FrameChannel[] channels = new FrameScheduler.FrameChannel[10];
        for (int i = 0; i < channels.length; i++) {
            final int id = i;
            channels[i] = quotaScheduler.openChannel(new Object(), (tick, quota) -> {
                order.add(id);
                counts[id]++;
                if (id == 0 || id == 9) channels[id].requestFrame();
                return 1;
            }, 1);
        }
        channels[0].requestFrame();
        channels[9].requestFrame();
        for (int frame = 0; frame < 10; frame++) quotaRuntime.frame();
        assertEquals(Arrays.asList(0, 9, 0, 9, 0, 9, 0, 9, 0, 9), order);
        assertEquals(5, counts[0]);
        assertEquals(5, counts[9]);
        quotaScheduler.close();

        // 2. 10 channels under expired deadline with sparse active set {0, 4, 9} rotates cleanly
        //    without N-1 starvation while latching budgetExhausted for remaining entries.
        ControlledRuntime deadlineRuntime = new ControlledRuntime();
        FrameDriver.Callback[] pending = new FrameDriver.Callback[1];
        FrameDriver deadlineDriver = new FrameDriver() {
            @Override public boolean request(FrameDriver.Callback callback) {
                assertNull(pending[0]);
                pending[0] = callback;
                return true;
            }
            @Override public void remove(FrameDriver.Callback callback) {
                if (pending[0] == callback) pending[0] = null;
            }
        };
        FrameScheduler deadlineScheduler = new FrameScheduler(deadlineRuntime, deadlineDriver, deadlineRuntime.errors::add, 10);
        List<Integer> deadlineOrder = new ArrayList<>();
        FrameScheduler.FrameChannel[] sparse = new FrameScheduler.FrameChannel[10];
        for (int i = 0; i < sparse.length; i++) {
            final int id = i;
            sparse[i] = deadlineScheduler.openChannel(new Object(), (tick, quota) -> {
                deadlineOrder.add(id);
                if (id == 0 || id == 4 || id == 9) sparse[id].requestFrame();
                return 1;
            }, 1);
        }
        sparse[0].requestFrame();
        sparse[4].requestFrame();
        sparse[9].requestFrame();
        for (int frame = 0; frame < 9; frame++) {
            assertNotNull(pending[0]);
            FrameDriver.Callback cb = pending[0];
            pending[0] = null;
            long now = System.nanoTime();
            cb.onFrame(now, now + 50_000L, now + 16_000_000L);
        }
        assertEquals(Arrays.asList(0, 4, 9, 0, 4, 9, 0, 4, 9), deadlineOrder);
        deadlineScheduler.close();
    }
}
