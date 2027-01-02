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
import static org.junit.Assert.*;

public class FrameBudgetContractTest {
    private static final class BudgetDriver implements FrameDriver {
        Callback pending;
        int requests;
        int removals;
        @Override public boolean request(Callback callback) {
            if (pending != null) throw new AssertionError("duplicate frame");
            pending = callback; requests++; return true;
        }
        @Override public void remove(Callback callback) {
            if (pending == callback) { pending = null; removals++; }
        }
        void frame(long time, long deadline, long presentation) {
            Callback callback = pending; assertNotNull(callback); pending = null;
            callback.onFrame(time, deadline, presentation);
        }
    }

    @Test public void legacyAndCopiedBudgetValuesWorkAcrossRefreshRatesAndLateFrames() {
        long[] value = {0};
        FrameDriver.Callback legacy = time -> value[0] = time;
        legacy.onFrame(7L, 8L, 9L);
        assertEquals(7L, value[0]);
        ControlledRuntime owner = new ControlledRuntime();
        FrameScheduler scheduler = owner.scheduler(2);
        scheduler.openChannel(new Object(), (tick, quota) -> {
            assertEquals("unknown", tick.budgetSource());
            assertNull(tick.deadlineNanos());
            assertNull(tick.expectedPresentationNanos());
            assertNull(tick.workBudgetNanos(tick.frameTimeNanos(), 1));
            return 1;
        }, 1).requestFrame();
        owner.frame(); scheduler.close();

        ControlledRuntime copiedOwner = new ControlledRuntime(); BudgetDriver driver = new BudgetDriver();
        FrameScheduler copiedScheduler = new FrameScheduler(copiedOwner, driver, copiedOwner.errors::add, 4);
        List<FrameTick> captured = new ArrayList<>();
        FrameScheduler.FrameChannel channel = copiedScheduler.openChannel(new Object(), (tick, quota) -> {
            captured.add(tick); return 1;
        }, 1);
        long time = 1_000_000_000L;
        long[] periods = {16_666_667L, 11_111_111L, 8_333_333L};
        for (long period : periods) {
            channel.requestFrame(); driver.frame(time, time + period, time + period + 4);
            time += period;
        }
        assertEquals(3, captured.size());
        for (int i = 0; i < periods.length; i++) {
            FrameTick tick = captured.get(i);
            assertEquals(i + 1, tick.sequence());
            assertEquals("platform-vsync", tick.budgetSource());
            assertEquals(Long.valueOf(tick.frameTimeNanos() + periods[i]), tick.deadlineNanos());
            assertEquals(Long.valueOf(tick.frameTimeNanos() + periods[i] + 4), tick.expectedPresentationNanos());
            assertEquals(Long.valueOf(periods[i] - 1_000_000L), tick.workBudgetNanos(tick.frameTimeNanos(), 1_000_000L));
            assertEquals(Long.valueOf(0), tick.workBudgetNanos(tick.deadlineNanos() + 1, 1_000_000L));
            assertThrows(IllegalArgumentException.class, () -> tick.workBudgetNanos(tick.frameTimeNanos(), 0));
        }
        assertEquals(Long.valueOf(Long.MAX_VALUE - 1),
                new FrameTick(1, 0, Long.MAX_VALUE, Long.MAX_VALUE).workBudgetNanos(Long.MIN_VALUE, 1));
        copiedScheduler.close();
    }

    @Test public void oneDriverKeepsReentryCancellationAndOwnerIsolation() {
        ControlledRuntime owner = new ControlledRuntime(); BudgetDriver driver = new BudgetDriver();
        FrameScheduler scheduler = new FrameScheduler(owner, driver, owner.errors::add, 4);
        List<Long> values = new ArrayList<>(); FrameScheduler.FrameChannel[] first = new FrameScheduler.FrameChannel[1];
        first[0] = scheduler.openChannel(new Object(), (tick, quota) -> {
            values.add(tick.sequence()); if (values.size() == 1) first[0].requestFrame(); return 1;
        }, 1);
        FrameScheduler.FrameChannel second = scheduler.openChannel(new Object(), (tick, quota) -> { fail("cancelled channel"); return 1; }, 1);
        first[0].requestFrame(); second.requestFrame(); second.close();
        assertEquals(1, driver.requests); driver.frame(10, 20, 30);
        assertEquals(2, driver.requests); driver.frame(40, 50, 60);
        assertEquals(Arrays.asList(1L, 2L), values); assertNull(driver.pending);
        first[0].requestFrame(); scheduler.close();
        assertNull(driver.pending); assertEquals(1, driver.removals);
    }

    @Test public void primitiveDeadlineAccessorsMatchBoxedValues() {
        FrameTick unknown = new FrameTick(1L, 100L, false, 0L, 0L);
        assertFalse(unknown.hasDeadline());
        assertEquals(-1L, unknown.deadlineNanosOr(-1L));
        assertNull(unknown.deadlineNanos());
        assertNull(unknown.expectedPresentationNanos());

        FrameTick known = new FrameTick(2L, 100L, true, 200L, 250L);
        assertTrue(known.hasDeadline());
        assertEquals(200L, known.deadlineNanosOr(-1L));
        assertEquals(Long.valueOf(200L), known.deadlineNanos());
        assertEquals(Long.valueOf(250L), known.expectedPresentationNanos());
    }

    @Test public void unboxedWorkBudgetAndPresentationAccessorsHandleNullAndOverflow() {
        FrameTick unknown = new FrameTick(1L, 100L, false, 0L, 0L);
        assertEquals(-9L, unknown.expectedPresentationNanosOr(-9L));
        assertEquals(-7L, unknown.workBudgetNanosOr(100L, 10L, -7L));
        assertThrows(IllegalArgumentException.class, () -> unknown.workBudgetNanosOr(100L, 0L, -1L));

        FrameTick deadlineOnly = new FrameTick(2L, 100L, 500L, null);
        assertTrue(deadlineOnly.hasDeadline());
        assertEquals(500L, deadlineOnly.deadlineNanosOr(-1L));
        assertNull(deadlineOnly.expectedPresentationNanos());
        assertEquals(-5L, deadlineOnly.expectedPresentationNanosOr(-5L));
        assertEquals(350L, deadlineOnly.workBudgetNanosOr(100L, 50L, -1L));
        assertEquals(0L, deadlineOnly.workBudgetNanosOr(480L, 50L, -1L));
        assertEquals(0L, deadlineOnly.workBudgetNanosOr(600L, 50L, -1L));

        FrameTick overflow = new FrameTick(3L, 0L, true, Long.MAX_VALUE, Long.MAX_VALUE);
        assertEquals(Long.MAX_VALUE, overflow.expectedPresentationNanosOr(-1L));
        assertEquals(Long.MAX_VALUE - 5L, overflow.workBudgetNanosOr(Long.MIN_VALUE, 5L, -1L));
        assertEquals(Long.valueOf(Long.MAX_VALUE - 5L), overflow.workBudgetNanos(Long.MIN_VALUE, 5L));
    }

    @Test public void nonPositivePresentationWithUsableDeadlineReportsNullPresentation() {
        FrameTick negativePresentation = new FrameTick(4L, 100L, true, 500L, -1L);
        assertTrue(negativePresentation.hasDeadline());
        assertEquals("platform-vsync", negativePresentation.budgetSource());
        assertEquals(500L, negativePresentation.deadlineNanosOr(-1L));
        assertEquals(Long.valueOf(500L), negativePresentation.deadlineNanos());
        assertNull(negativePresentation.expectedPresentationNanos());
        assertEquals(-7L, negativePresentation.expectedPresentationNanosOr(-7L));

        FrameTick zeroPresentation = new FrameTick(5L, 100L, true, 500L, 0L);
        assertTrue(zeroPresentation.hasDeadline());
        assertNull(zeroPresentation.expectedPresentationNanos());
        assertEquals(-9L, zeroPresentation.expectedPresentationNanosOr(-9L));

        ControlledRuntime owner = new ControlledRuntime();
        BudgetDriver driver = new BudgetDriver();
        FrameScheduler scheduler = new FrameScheduler(owner, driver, owner.errors::add, 4);
        FrameTick[] captured = new FrameTick[1];
        scheduler.openChannel(new Object(), (tick, quota) -> { captured[0] = tick; return 1; }, 1).requestFrame();
        driver.frame(1_000L, 5_000L, -1L);
        assertNotNull(captured[0]);
        assertTrue(captured[0].hasDeadline());
        assertEquals(5_000L, captured[0].deadlineNanosOr(-1L));
        assertNull(captured[0].expectedPresentationNanos());
        assertEquals(-3L, captured[0].expectedPresentationNanosOr(-3L));
        scheduler.close();
    }
}
