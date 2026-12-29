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
}
