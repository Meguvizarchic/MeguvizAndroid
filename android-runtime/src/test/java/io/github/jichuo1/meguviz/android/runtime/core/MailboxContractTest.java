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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;
import static io.github.jichuo1.meguviz.android.runtime.core.BoundedMailbox.*;

public class MailboxContractTest {
    private final ControlledRuntime runtime = new ControlledRuntime();
    private final LifecycleScope scope = runtime.activeScope();
    private final FrameScheduler scheduler = runtime.scheduler(64);
    private final WorkToken token = scope.lease(LifecycleScope.ALL).token();
    private final AtomicInteger releases = new AtomicInteger();
    private final List<Integer> commits = new ArrayList<>();

    private BoundedMailbox mailbox(int states, int commands, int quota) {
        return new BoundedMailbox(scope, scheduler, runtime.errors::add, states, commands, quota);
    }

    @Test public void statesCoalesceCommandsKeepFifoAndBatchesKeepOrder() {
        BoundedMailbox box = mailbox(2, 3, 16); Slot slot = box.newSlot();
        WorkHandle old = box.offerState(slot, token, () -> commits.add(1), releases::incrementAndGet).handle();
        box.offerCommand(token, () -> commits.add(10), releases::incrementAndGet);
        Submission newest = box.offerState(slot, token, () -> commits.add(2), releases::incrementAndGet);
        box.offerCommand(token, () -> commits.add(20), releases::incrementAndGet);
        assertEquals(Admission.REPLACED, newest.admission()); assertEquals(Outcome.SUPERSEDED, old.outcome());
        runtime.drain();
        assertFalse(commits.contains(1)); assertTrue(commits.contains(2));
        assertTrue(commits.indexOf(10) < commits.indexOf(20)); assertEquals(4, releases.get());
        assertEquals(0, box.pendingStateCount()); assertFalse(runtime.hasFrame());

        commits.clear(); releases.set(0);
        BoundedMailbox batch = mailbox(1, 1, 1);
        WorkHandle handle = batch.offerBatch(token, Arrays.asList(() -> commits.add(1),
                () -> { throw new IllegalStateException("partial"); }, () -> commits.add(3)), releases::incrementAndGet).handle();
        runtime.drain(); assertEquals(Arrays.asList(1), commits);
        assertEquals(Outcome.FAILED, handle.outcome()); assertEquals(1, releases.get());
    }

    @Test public void capacityAdmissionAndBackgroundStormStayBounded() {
        BoundedMailbox box = mailbox(1, 1, 1); Slot slot = box.newSlot();
        box.offerState(slot, token, () -> {}, releases::incrementAndGet);
        assertEquals(Admission.REJECTED_CAPACITY, box.offerState(box.newSlot(), token, () -> {}, releases::incrementAndGet).admission());
        assertEquals(Admission.REPLACED, box.offerState(slot, token, () -> {}, releases::incrementAndGet).admission());
        box.offerCommand(token, () -> {}, releases::incrementAndGet);
        assertEquals(Admission.REJECTED_CAPACITY, box.offerCommand(token, () -> {}, releases::incrementAndGet).admission());
        assertEquals(1, box.pendingStateCount()); assertEquals(1, box.pendingCommandCount());
        box.close(); assertEquals(3, releases.get());

        releases.set(0);
        BoundedMailbox storm = mailbox(2, 2, 2); Slot stormSlot = storm.newSlot();
        ControlledRuntime.background(() -> {
            for (int i = 0; i < 10_000; i++) {
                final int value = i;
                assertTrue(storm.offerState(stormSlot, token, () -> commits.add(value), releases::incrementAndGet).accepted());
                assertEquals(1, storm.pendingStateCount());
            }
        });
        assertEquals(1, runtime.posts); assertEquals(1, runtime.queuedSignals());
        runtime.drain(); assertEquals(Arrays.asList(9999), commits); assertEquals(10_000, releases.get());
        assertFalse(runtime.hasFrame());
    }

    /**
     * Deterministic regression for the shared-Signal stall. The seam runs after the owner's idle
     * decision and before the wake cancellation, which is exactly the window where a producer can
     * re-arm the same Signal instance. Removing that instance by identity would delete the fresh
     * wakeup and leave the mailbox permanently unable to request a frame.
     */
    @Test public void idleWakeCancellationKeepsAConcurrentProducerWakeup() {
        BoundedMailbox box = mailbox(1, 4, 4); Slot slot = box.newSlot();
        WorkHandle first = box.offerCommand(token, () -> fail("cancelled"), () -> { }).handle();
        // The producer re-arms the shared wakeup inside the race window. It must run on a
        // producer thread so the wakeup is queued (not delivered inline on the owner).
        box.idleWakeProbe = () -> ControlledRuntime.background(
                () -> box.offerCommand(token, () -> commits.add(7), () -> { }));
        assertEquals(Cancellation.CANCELLED, first.cancel());
        box.idleWakeProbe = null;

        // The producer's fresh wakeup must still be queued: deleting the shared Signal by identity
        // would leave signalPending set with no runnable, and every later offer would be ignored.
        assertEquals("the re-armed wakeup must survive the idle-wake cancellation",
                1, runtime.queuedSignals());

        // The re-armed wakeup must still be able to request a frame and deliver the new command.
        runtime.drain();
        assertEquals(Arrays.asList(7), commits);
        assertFalse(box.isClosed());
        assertEquals(0, box.pendingCommandCount());
    }

    /**
     * The idle-wake cancel must re-check before cancelling: an inline dispatcher may already have
     * run the re-armed wakeup and requested a frame, and cancelling it would drop a live request
     * with no queued runnable left to recover it.
     */
    @Test public void idleWakeCancelDoesNotDropAFrameRequestedByAnInlineWakeup() {
        BoundedMailbox box = mailbox(1, 4, 4); Slot slot = box.newSlot();
        WorkHandle first = box.offerCommand(token, () -> fail("cancelled"), () -> { }).handle();
        // Inline: the re-armed Signal runs immediately on the owner and requests a frame.
        box.idleWakeProbe = () -> box.offerCommand(token, () -> commits.add(9), () -> { });
        assertEquals(Cancellation.CANCELLED, first.cancel());
        box.idleWakeProbe = null;

        // Without the re-check the fresh frame request would be cancelled here.
        assertTrue("the inline wakeup's frame request must survive", runtime.hasFrame());
        runtime.drain();
        assertEquals(Arrays.asList(9), commits);
    }

    @Test public void cancellationReleasesCapacityAndPreventsLateCallback() {
        BoundedMailbox box = mailbox(1, 1, 1);
        WorkHandle first = box.offerCommand(token, () -> fail("cancelled"), releases::incrementAndGet).handle();
        assertEquals(Cancellation.CANCELLED, first.cancel());
        assertEquals(Cancellation.ALREADY_TERMINAL, first.cancel());
        assertEquals(1, releases.get()); assertEquals(0, box.pendingCommandCount());
        assertFalse(runtime.hasFrame());
        assertTrue(box.offerCommand(token, () -> commits.add(2), releases::incrementAndGet).accepted());
        runtime.drain(); assertEquals(Arrays.asList(2), commits); assertEquals(2, releases.get());

        // Cancelling the idle wake must not delete a wakeup that a concurrent producer re-armed
        // on the shared Signal instance; the mailbox must keep requesting frames afterwards.
        releases.set(0); commits.clear();
        BoundedMailbox reused = mailbox(1, 1, 1);
        WorkHandle cancelled = reused.offerCommand(token, () -> fail("cancelled"), releases::incrementAndGet).handle();
        assertEquals(Cancellation.CANCELLED, cancelled.cancel());
        assertFalse(runtime.hasFrame());
        assertTrue(reused.offerCommand(token, () -> commits.add(3), releases::incrementAndGet).accepted());
        runtime.drain();
        assertEquals(Arrays.asList(3), commits);

        releases.set(0);
        BoundedMailbox extracted = mailbox(1, 1, 1);
        WorkHandle handle = extracted.offerCommand(token, () -> fail("cancelled extracted"), releases::incrementAndGet).handle();
        extracted.afterExtract = () -> ControlledRuntime.background(() -> assertEquals(Cancellation.CANCELLED, handle.cancel()));
        runtime.frame(); assertEquals(Outcome.CANCELLED, handle.outcome());
        assertEquals(1, releases.get()); assertFalse(runtime.hasFrame());
    }

    @Test public void runningCancelIsNotPreemptiveAndPausedSubmitTerminatesInactive() {
        BoundedMailbox box = mailbox(1, 1, 1); AtomicReference<WorkHandle> handle = new AtomicReference<>();
        handle.set(box.offerCommand(token, () -> {
            ControlledRuntime.background(() -> assertEquals(Cancellation.ALREADY_RUNNING, handle.get().cancel()));
            commits.add(1);
        }, releases::incrementAndGet).handle());
        runtime.drain(); assertEquals(Outcome.COMPLETED, handle.get().outcome()); assertEquals(Arrays.asList(1), commits);

        BoundedMailbox paused = mailbox(1, 1, 1); paused.setPaused(true);
        AtomicReference<Submission> result = new AtomicReference<>();
        ControlledRuntime.background(() -> result.set(paused.offerCommand(token, () -> fail("paused command"), releases::incrementAndGet)));
        assertTrue(result.get().accepted()); assertEquals(Outcome.INACTIVE, result.get().handle().outcome());
        assertEquals(2, releases.get()); assertEquals(0, paused.pendingCommandCount());
        assertEquals(0, runtime.queuedSignals()); paused.setPaused(false); assertFalse(runtime.hasFrame());
    }

    @Test public void rebindAndExtractionTimeSupersessionReleasePayloads() {
        BoundedMailbox box = mailbox(1, 2, 2);
        WorkHandle old = box.offerCommand(token, () -> fail("stale"), releases::incrementAndGet).handle();
        scope.rebind(); runtime.drain();
        assertEquals(Outcome.STALE, old.outcome()); assertEquals(1, releases.get());

        releases.set(0);
        LifecycleScope extractScope = runtime.activeScope();
        WorkToken extractToken = extractScope.lease(LifecycleScope.ALL).token();
        BoundedMailbox extracted = new BoundedMailbox(extractScope, scheduler, runtime.errors::add, 1, 2, 2);
        Slot slot = extracted.newSlot();
        WorkHandle superseded = extracted.offerState(slot, extractToken, () -> fail("superseded extracted"), releases::incrementAndGet).handle();
        extracted.afterExtract = () -> {
            extracted.afterExtract = null;
            ControlledRuntime.background(() -> assertEquals(Admission.REPLACED,
                    extracted.offerState(slot, extractToken, () -> commits.add(2), releases::incrementAndGet).admission()));
        };
        runtime.frame();
        assertEquals(Outcome.SUPERSEDED, superseded.outcome()); assertTrue(commits.isEmpty());
        runtime.frame(); assertEquals(Arrays.asList(2), commits); assertEquals(2, releases.get());
    }

    @Test public void scopeCloseClearsStateAndCloseHookRunsAfterOwnerCleanup() {
        BoundedMailbox box = mailbox(1, 2, 2);
        WorkHandle old = box.offerCommand(token, () -> fail("closed"), releases::incrementAndGet).handle();
        assertEquals(1, scope.registrationCount()); scope.close();
        assertEquals(Outcome.CLOSED, old.outcome()); assertEquals(1, releases.get());
        assertEquals(0, scope.registrationCount()); assertEquals(0, scheduler.channelCount()); assertFalse(runtime.hasFrame());
        assertEquals(Admission.REJECTED_CLOSED, box.offerCommand(token, () -> {}, releases::incrementAndGet).admission());
        assertEquals(1, releases.get()); assertTrue(runtime.errors.isEmpty());

        LifecycleScope hookScope = runtime.activeScope();
        WorkToken hookToken = hookScope.lease(LifecycleScope.ALL).token();
        BoundedMailbox rejected = new BoundedMailbox(hookScope, scheduler, runtime.errors::add, 1, 1, 1);
        AtomicInteger closed = new AtomicInteger();
        rejected.onClose(closed::incrementAndGet); runtime.rejectPost = true;
        ControlledRuntime.background(() -> rejected.offerCommand(hookToken, () -> {}, releases::incrementAndGet));
        assertTrue(rejected.isClosed()); assertEquals(0, closed.get());
        rejected.close(); assertEquals(1, closed.get()); rejected.close(); assertEquals(1, closed.get());
        runtime.rejectPost = false;
    }

    @Test public void closedScopeConstructorReleasesOpenedChannel() {
        LifecycleScope closed = runtime.activeScope();
        closed.close();
        assertThrows(IllegalStateException.class,
                () -> new BoundedMailbox(closed, scheduler, runtime.errors::add, 1, 1, 1));
        assertEquals(0, scheduler.channelCount());
        assertTrue(runtime.errors.isEmpty());
    }

    @Test public void frameBoundaryReentryAndPublicationKeepWakeup() {
        BoundedMailbox box = mailbox(1, 4, 4);
        box.offerCommand(token, () -> {
            commits.add(1); box.offerCommand(token, () -> commits.add(2), releases::incrementAndGet);
        }, releases::incrementAndGet);
        runtime.frame(); assertEquals(Arrays.asList(1), commits); assertTrue(runtime.hasFrame());
        runtime.frame(); assertEquals(Arrays.asList(1, 2), commits); assertFalse(runtime.hasFrame());

        commits.clear();
        BoundedMailbox boundary = mailbox(1, 2, 2);
        boundary.offerCommand(token, () -> commits.add(1), releases::incrementAndGet);
        boundary.beforeFinish = () -> {
            boundary.beforeFinish = null;
            ControlledRuntime.background(() -> boundary.offerCommand(token, () -> commits.add(2), releases::incrementAndGet));
        };
        runtime.frame(); assertTrue(runtime.hasFrame()); runtime.frame();
        assertEquals(Arrays.asList(1, 2), commits); assertFalse(runtime.hasFrame());
        ControlledRuntime.background(() -> boundary.offerCommand(token, () -> commits.add(3), releases::incrementAndGet));
        assertEquals(1, runtime.queuedSignals()); runtime.drain();
        assertEquals(Arrays.asList(1, 2, 3), commits); assertFalse(runtime.hasFrame());
    }

    @Test public void platformAndDispatcherRejectionsTerminateOwnedWork() {
        BoundedMailbox box = mailbox(1, 1, 1); runtime.rejectPost = true;
        AtomicReference<Submission> offered = new AtomicReference<>();
        ControlledRuntime.background(() -> offered.set(box.offerCommand(token, () -> fail("no dispatcher"), releases::incrementAndGet)));
        assertTrue(offered.get().accepted()); assertEquals(Outcome.FAILED, offered.get().handle().outcome());
        assertEquals(1, releases.get()); assertTrue(box.isClosed());
        // rejectPost is still true here, so the deferred owner cleanup cannot be posted and the
        // scope close path remains the fallback; close() releases the channel explicitly.
        box.close(); assertEquals(0, scheduler.channelCount()); assertEquals(0, scope.registrationCount());
        runtime.rejectPost = false;

        // A producer-thread failure with a working dispatcher releases the channel and
        // registration from the posted owner cleanup, without an explicit close(). A release
        // that throws while superseding an item is the producer-side failure path.
        releases.set(0);
        BoundedMailbox deferred = mailbox(1, 1, 1); Slot deferredSlot = deferred.newSlot();
        deferred.offerState(deferredSlot, token, () -> { }, () -> { throw new IllegalStateException("release failed"); });
        AtomicReference<Submission> deferredOffered = new AtomicReference<>();
        ControlledRuntime.background(() -> deferredOffered.set(
                deferred.offerState(deferredSlot, token, () -> { }, releases::incrementAndGet)));
        assertTrue(deferred.isClosed());
        runtime.pumpSignals();
        assertEquals(0, scheduler.channelCount()); assertEquals(0, scope.registrationCount());
        runtime.rejectPost = false;

        releases.set(0);
        BoundedMailbox rejected = mailbox(1, 1, 1); runtime.rejectFrame = true;
        WorkHandle handle = rejected.offerCommand(token, () -> fail("rejected frame"), releases::incrementAndGet).handle();
        assertEquals(Outcome.FAILED, handle.outcome()); assertEquals(1, releases.get()); assertTrue(rejected.isClosed());
        assertEquals(0, scheduler.channelCount());
        runtime.rejectFrame = false;
    }

    @Test public void failuresCloseOnlyTheAffectedMailboxAndKeepOtherReleases() {
        BoundedMailbox left = mailbox(1, 3, 3);
        LifecycleScope rightScope = runtime.activeScope();
        BoundedMailbox right = new BoundedMailbox(rightScope, scheduler, runtime.errors::add, 1, 2, 2);
        WorkHandle bad = left.offerCommand(token, () -> { throw new IllegalStateException("bad"); }, releases::incrementAndGet).handle();
        WorkHandle queued = left.offerCommand(token, () -> fail("after failure"), releases::incrementAndGet).handle();
        right.offerCommand(rightScope.lease(0).token(), () -> commits.add(2), releases::incrementAndGet);
        runtime.drain();
        assertEquals(Outcome.FAILED, bad.outcome()); assertEquals(Outcome.FAILED, queued.outcome());
        assertTrue(left.isClosed()); assertFalse(right.isClosed()); assertEquals(Arrays.asList(2), commits); assertEquals(3, releases.get());

        BoundedMailbox failing = mailbox(1, 3, 3);
        failing.offerCommand(token, () -> {}, () -> { releases.incrementAndGet(); throw new IllegalArgumentException("release"); });
        failing.offerCommand(token, () -> fail("closed by release"), releases::incrementAndGet);
        failing.offerCommand(token, () -> fail("closed by release"), releases::incrementAndGet);
        runtime.drain(); assertEquals(6, releases.get()); assertTrue(failing.isClosed());
        assertEquals("release", failing.lastFailure().getMessage());
    }

    @Test public void sinkAndFatalFailuresAreRecordedWithoutLosingReleases() {
        AtomicInteger reports = new AtomicInteger();
        BoundedMailbox box = new BoundedMailbox(scope, scheduler, failure -> { reports.incrementAndGet(); throw new IllegalStateException("sink"); }, 1, 1, 1);
        box.offerCommand(token, () -> { throw new IllegalArgumentException("work"); }, releases::incrementAndGet);
        runtime.drain(); assertEquals(1, reports.get()); assertEquals("work", box.lastFailure().getMessage());
        assertEquals("sink", box.lastFailure().getSuppressed()[0].getMessage());

        BoundedMailbox fatal = mailbox(1, 16, 1);
        for (int i = 0; i < 12; i++) fatal.offerCommand(token, () -> {}, () -> { releases.incrementAndGet(); throw new IllegalStateException("ordinary"); });
        fatal.offerCommand(token, () -> {}, () -> { releases.incrementAndGet(); throw new LinkageError("injected fatal"); });
        fatal.offerCommand(token, () -> {}, releases::incrementAndGet);
        assertThrows(LinkageError.class, fatal::close);
        assertEquals(15, releases.get()); assertEquals(0, fatal.pendingCommandCount());
        assertEquals(0, scheduler.channelCount()); assertEquals(0, scope.registrationCount());
        assertTrue(fatal.lastFailure().getSuppressed().length <= 8);
    }

    @Test public void pauseKeepsLatestStateAndResumesWithoutDiscardingExtractedWork() {
        BoundedMailbox box = mailbox(1, 2, 2); Slot slot = box.newSlot();
        box.offerState(slot, token, () -> commits.add(1), releases::incrementAndGet);
        WorkHandle command = box.offerCommand(token, () -> fail("paused command"), releases::incrementAndGet).handle();
        box.setPaused(true); assertEquals(Outcome.INACTIVE, command.outcome()); assertFalse(runtime.hasFrame());
        ControlledRuntime.background(() -> box.offerState(slot, token, () -> commits.add(2), releases::incrementAndGet));
        assertEquals(0, runtime.queuedSignals()); assertFalse(runtime.hasFrame());
        box.setPaused(false); runtime.drain(); assertEquals(Arrays.asList(2), commits); assertEquals(3, releases.get());

        BoundedMailbox batched = mailbox(1, 1, 2); Slot batchedSlot = batched.newSlot();
        batched.offerCommand(token, () -> batched.setPaused(true), releases::incrementAndGet);
        WorkHandle state = batched.offerState(batchedSlot, token, () -> commits.add(2), releases::incrementAndGet).handle();
        runtime.frame(); assertEquals(Outcome.PENDING, state.outcome()); assertFalse(runtime.hasFrame());
        batched.setPaused(false); runtime.drain(); assertEquals(Outcome.COMPLETED, state.outcome());
        assertEquals(Arrays.asList(2, 2), commits);
    }

    /**
     * The intrusive FIFOs must unlink a middle node without disturbing the order of the survivors.
     * Every removal here is neither the head nor the tail, which is exactly the case the old
     * {@code ArrayDeque.remove(Object)} scanned for while holding the lock.
     */
    @Test public void middleUnlinkKeepsFifoOrderAndCapacityAccounting() {
        BoundedMailbox box = mailbox(4, 4, 2);
        Slot[] slots = { box.newSlot(), box.newSlot(), box.newSlot(), box.newSlot() };
        WorkHandle[] states = new WorkHandle[4];
        for (int i = 0; i < states.length; i++) {
            final int value = i;
            states[i] = box.offerState(slots[i], token, () -> commits.add(value), releases::incrementAndGet).handle();
        }
        WorkHandle[] commands = new WorkHandle[4];
        for (int i = 0; i < commands.length; i++) {
            final int value = 10 + i;
            commands[i] = box.offerCommand(token, () -> commits.add(value), releases::incrementAndGet).handle();
        }

        assertEquals(Cancellation.CANCELLED, commands[1].cancel());
        assertEquals(Cancellation.CANCELLED, states[2].cancel());
        assertEquals(Cancellation.CANCELLED, commands[2].cancel());
        assertEquals(Cancellation.CANCELLED, states[1].cancel());
        assertEquals(2, box.pendingStateCount());
        assertEquals(2, box.pendingCommandCount());
        assertEquals(4, releases.get());
        assertEquals(Outcome.CANCELLED, commands[1].outcome());
        assertEquals(Outcome.CANCELLED, states[2].outcome());

        runtime.drain();
        assertEquals("survivors must keep admission order across both queues",
                Arrays.asList(10, 0, 13, 3), commits);
        assertEquals(0, box.pendingStateCount());
        assertEquals(0, box.pendingCommandCount());
        assertEquals(8, releases.get());
        assertFalse(runtime.hasFrame());
        box.close();
    }

    /** Concurrent producers cancel arbitrary queued commands while the owner is idle; the intrusive
     * links must stay consistent so the survivors drain exactly once and capacity is exact. */
    @Test public void concurrentMiddleCancelKeepsQueuesConsistent() throws Exception {
        BoundedMailbox box = mailbox(64, 4096, 32);
        int producers = 4, perProducer = 500;
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int producer = 0; producer < producers; producer++) {
            threads.add(new Thread(() -> {
                try { start.await(); } catch (InterruptedException error) { throw new AssertionError(error); }
                for (int i = 0; i < perProducer; i++) {
                    WorkHandle command = box.offerCommand(token, () -> { }, releases::incrementAndGet).handle();
                    if ((i & 1) == 0) assertEquals(Cancellation.CANCELLED, command.cancel());
                }
            }, "mailbox-middle-cancel-" + producer));
        }
        threads.forEach(Thread::start);
        start.countDown();
        for (Thread thread : threads) { thread.join(10_000); assertFalse("producer hung", thread.isAlive()); }

        assertEquals(producers * perProducer / 2, box.pendingCommandCount());
        runtime.drain();
        assertEquals(0, box.pendingCommandCount());
        assertEquals(producers * perProducer, releases.get());
        assertFalse(runtime.hasFrame());
        assertTrue(runtime.errors.isEmpty());
        box.close();
    }

    @Test public void foreignSlotAndForeignTokenAreRejectedWithoutOwnershipTransfer() {
        BoundedMailbox left = mailbox(1, 1, 1); BoundedMailbox right = mailbox(1, 1, 1);
        assertEquals(Admission.UNSUPPORTED, left.offerState(right.newSlot(), token, () -> {}, releases::incrementAndGet).admission());
        WorkToken foreign = runtime.activeScope().lease(0).token();
        assertEquals(Admission.UNSUPPORTED, left.offerCommand(foreign, () -> {}, releases::incrementAndGet).admission());
        assertEquals(0, releases.get());
    }

    @Test public void extractedCommandTerminationRestoresCommandCapacity() {
        // Terminating extracted commands via STALE, CANCELLED, and INACTIVE must decrement pendingCommands.
        BoundedMailbox box = mailbox(1, 2, 2);
        WorkToken staleToken = scope.lease(LifecycleScope.BINDING).token();
        WorkHandle stale1 = box.offerCommand(staleToken, () -> fail("stale1"), releases::incrementAndGet).handle();
        WorkHandle stale2 = box.offerCommand(staleToken, () -> fail("stale2"), releases::incrementAndGet).handle();
        box.afterExtract = () -> { box.afterExtract = null; scope.rebind(); };
        runtime.frame();
        assertEquals(Outcome.STALE, stale1.outcome());
        assertEquals(Outcome.STALE, stale2.outcome());
        assertEquals(0, box.pendingCommandCount());

        WorkToken fresh = scope.lease(LifecycleScope.BINDING).token();
        WorkHandle cancel1 = box.offerCommand(fresh, () -> fail("cancel1"), releases::incrementAndGet).handle();
        WorkHandle cancel2 = box.offerCommand(fresh, () -> fail("cancel2"), releases::incrementAndGet).handle();
        box.afterExtract = () -> {
            box.afterExtract = null;
            ControlledRuntime.background(() -> {
                assertEquals(Cancellation.CANCELLED, cancel1.cancel());
                assertEquals(Cancellation.CANCELLED, cancel2.cancel());
            });
        };
        runtime.frame();
        assertEquals(0, box.pendingCommandCount());

        // Subsequent commands up to full capacity must still be admitted and executed.
        assertEquals(Admission.ACCEPTED, box.offerCommand(fresh, () -> commits.add(1), releases::incrementAndGet).admission());
        assertEquals(Admission.ACCEPTED, box.offerCommand(fresh, () -> commits.add(2), releases::incrementAndGet).admission());
        runtime.drain();
        assertEquals(Arrays.asList(1, 2), commits);
        assertEquals(0, box.pendingCommandCount());
        assertEquals(6, releases.get());
        box.close();
    }

    @Test public void setPausedCleanupFailureStillReleasesCancelledCommandsAndCloses() {
        List<Throwable> errors = new ArrayList<>();
        ControlledRuntime local = new ControlledRuntime();
        LifecycleScope localScope = local.activeScope();
        WorkToken localToken = localScope.lease(LifecycleScope.ALL).token();
        boolean[] failRemove = {false};
        FrameDriver throwingDriver = new FrameDriver() {
            FrameDriver.Callback pending;
            @Override public boolean request(FrameDriver.Callback callback) { pending = callback; return true; }
            @Override public void remove(FrameDriver.Callback callback) {
                if (pending == callback) pending = null;
                if (failRemove[0]) { failRemove[0] = false; throw new IllegalStateException("remove failed"); }
            }
        };
        FrameScheduler localScheduler = new FrameScheduler(local, throwingDriver, errors::add, 4);
        BoundedMailbox box = new BoundedMailbox(localScope, localScheduler, errors::add, 2, 4, 4);
        box.offerCommand(localToken, () -> fail("paused"), releases::incrementAndGet);
        box.offerCommand(localToken, () -> fail("paused"), releases::incrementAndGet);
        failRemove[0] = true;
        box.setPaused(true);
        assertEquals("all cancelled command releases must still run", 2, releases.get());
        assertTrue(box.isClosed());
        assertEquals(0, box.pendingCommandCount());
        assertEquals(1, errors.size());
        assertEquals("remove failed", errors.get(0).getMessage());
        localScheduler.close(); localScope.close();
    }

    @Test public void callbackClosingMailboxBeforeThrowingStillReportsToErrorSink() {
        List<Throwable> errors = new ArrayList<>();
        BoundedMailbox box = new BoundedMailbox(scope, scheduler, errors::add, 1, 2, 2);
        box.offerCommand(token, () -> {
            box.close();
            throw new IllegalStateException("after close");
        }, releases::incrementAndGet);
        runtime.drain();
        assertTrue(box.isClosed());
        assertEquals(1, releases.get());
        assertEquals(1, errors.size());
        assertEquals("after close", errors.get(0).getMessage());

        errors.clear(); releases.set(0);
        BoundedMailbox releaseFails = new BoundedMailbox(scope, scheduler, errors::add, 1, 2, 2);
        releaseFails.offerCommand(token, releaseFails::close, () -> {
            releases.incrementAndGet();
            throw new IllegalArgumentException("release after close");
        });
        runtime.drain();
        assertTrue(releaseFails.isClosed());
        assertEquals(1, releases.get());
        assertEquals(1, errors.size());
        assertEquals("release after close", errors.get(0).getMessage());
    }

    @Test public void offersBatchRejectsReentrantMutationDuringSubmit() {
        BoundedMailbox box = mailbox(2, 4, 4);
        Slot slot = box.newSlot();
        Offers offers = box.offers();
        offers.state(slot, token, () -> {}, () -> offers.clear());
        offers.state(slot, token, () -> {});
        offers.command(token, () -> fail("should fail closed after reentrant clear"));
        offers.submit();
        assertTrue(box.isClosed());
        assertNotNull(box.lastFailure());
        assertTrue(box.lastFailure() instanceof IllegalStateException);
        assertEquals(1, runtime.errors.size());
    }

    @Test public void lockFreeRejectSingleBatchDeadlineFairnessParentGateAndOwnerCloseListener() throws Exception {
        // 1. Lock-free fast rejection after scope.requestClose() and mailbox.close().
        ControlledRuntime fastRuntime = new ControlledRuntime();
        LifecycleScope fastScope = fastRuntime.activeScope();
        FrameScheduler fastScheduler = fastRuntime.scheduler(16);
        WorkToken fastToken = fastScope.lease(LifecycleScope.ALL).token();
        BoundedMailbox fastBox = new BoundedMailbox(fastScope, fastScheduler, fastRuntime.errors::add, 2, 2, 4);
        Slot fastSlot = fastBox.newSlot();
        ControlledRuntime.background(fastScope::requestClose);
        assertTrue(fastScope.admissionClosed());
        assertEquals(Admission.REJECTED_CLOSED, fastBox.offerState(fastSlot, fastToken, () -> fail("closed")).admission());
        assertEquals(Admission.REJECTED_CLOSED, fastBox.tryOfferState(fastSlot, fastToken, () -> fail("closed")));
        assertEquals(Admission.REJECTED_CLOSED, fastBox.offerCommand(fastToken, () -> fail("closed")).admission());
        assertEquals(Admission.REJECTED_CLOSED, fastBox.tryOfferCommand(fastToken, () -> fail("closed")));
        fastBox.close();
        assertEquals(Admission.REJECTED_CLOSED, fastBox.tryOfferCommand(fastToken, () -> fail("closed")));
        fastScheduler.close();
        fastScope.close();

        // 2. Single-element offerBatch passes action directly without wrapping lambda.
        BoundedMailbox singleBatchBox = mailbox(2, 4, 4);
        Runnable rawAction = () -> commits.add(42);
        WorkHandle singleHandle = singleBatchBox.offerBatch(token, java.util.Collections.singletonList(rawAction), releases::incrementAndGet).handle();
        java.lang.reflect.Field actionField = WorkHandle.class.getDeclaredField("action");
        actionField.setAccessible(true);
        assertSame("single-element offerBatch must avoid wrapper lambda", rawAction, actionField.get(singleHandle));
        runtime.frame();
        assertEquals(Arrays.asList(42), commits);
        assertEquals(1, releases.get());
        singleBatchBox.close();

        // 3. Deadline-aware drain guarantees states never starve commands and preserves FIFO on requeue.
        commits.clear();
        releases.set(0);
        ControlledRuntime deadlineRuntime = new ControlledRuntime();
        LifecycleScope deadlineScope = deadlineRuntime.activeScope();
        WorkToken deadlineToken = deadlineScope.lease(LifecycleScope.ALL).token();
        FrameDriver.Callback[] pendingFrame = new FrameDriver.Callback[1];
        FrameDriver deadlineDriver = new FrameDriver() {
            @Override public boolean request(FrameDriver.Callback callback) { pendingFrame[0] = callback; return true; }
            @Override public void remove(FrameDriver.Callback callback) { if (pendingFrame[0] == callback) pendingFrame[0] = null; }
        };
        FrameScheduler deadlineScheduler = new FrameScheduler(deadlineRuntime, deadlineDriver, deadlineRuntime.errors::add, 8);
        BoundedMailbox fairBox = new BoundedMailbox(deadlineScope, deadlineScheduler, deadlineRuntime.errors::add, 4, 4, 4);
        Slot s1 = fairBox.newSlot();
        Slot s2 = fairBox.newSlot();
        // Run one command so commandTurn flips to false (next batch starts with state).
        fairBox.offerCommand(deadlineToken, () -> commits.add(0), releases::incrementAndGet);
        FrameDriver.Callback warmup = pendingFrame[0];
        pendingFrame[0] = null;
        warmup.onFrame(System.nanoTime());
        assertEquals(Arrays.asList(0), commits);

        fairBox.offerState(s1, deadlineToken, () -> commits.add(10), releases::incrementAndGet);
        fairBox.offerState(s2, deadlineToken, () -> commits.add(20), releases::incrementAndGet);
        fairBox.offerCommand(deadlineToken, () -> commits.add(100), releases::incrementAndGet);
        fairBox.offerCommand(deadlineToken, () -> commits.add(200), releases::incrementAndGet);
        FrameDriver.Callback expiredCb = pendingFrame[0];
        pendingFrame[0] = null;
        long now = System.nanoTime();
        // Expired deadline: batch is [s1, c1, s2, c2]. s1 runs (i==0), c1 runs (!ranCommand), s2+c2 requeue in order.
        expiredCb.onFrame(now, now - 1L, now + 16_000_000L);
        assertEquals("state must not starve first pending command under expired deadline", Arrays.asList(0, 10, 100), commits);
        assertNotNull("requeued items must keep frame scheduled", pendingFrame[0]);
        FrameDriver.Callback nextCb = pendingFrame[0];
        pendingFrame[0] = null;
        nextCb.onFrame(System.nanoTime());
        assertEquals("requeued items must drain in FIFO order", Arrays.asList(0, 10, 100, 20, 200), commits);
        assertEquals(5, releases.get());
        fairBox.close();
        deadlineScheduler.close();
        deadlineScope.close();

        // 4. parentScope admission gating (7-arg constructor): foreign dispatcher rejected, parent requestClose gates offers & execution.
        ControlledRuntime foreignRuntime = new ControlledRuntime();
        LifecycleScope foreignParent = foreignRuntime.activeScope();
        assertThrows(IllegalArgumentException.class,
                () -> new BoundedMailbox(scope, foreignParent, scheduler, runtime.errors::add, 2, 2, 2));
        foreignParent.close();

        ControlledRuntime parentRuntime = new ControlledRuntime();
        LifecycleScope parentScope = parentRuntime.activeScope();
        LifecycleScope childScope = parentRuntime.activeScope();
        FrameScheduler parentScheduler = parentRuntime.scheduler(8);
        WorkToken childToken = childScope.lease(LifecycleScope.ALL).token();
        BoundedMailbox gatedBox = new BoundedMailbox(childScope, parentScope, parentScheduler, parentRuntime.errors::add, 2, 2, 4);
        AtomicInteger gatedReleases = new AtomicInteger();
        WorkHandle extractedCmd = gatedBox.offerCommand(childToken, () -> fail("parent admission closed"), gatedReleases::incrementAndGet).handle();
        gatedBox.afterExtract = () -> {
            gatedBox.afterExtract = null;
            ControlledRuntime.background(parentScope::requestClose);
        };
        parentRuntime.frame();
        assertEquals(Outcome.STALE, extractedCmd.outcome());
        assertEquals(1, gatedReleases.get());
        assertEquals(Admission.REJECTED_CLOSED, gatedBox.offerCommand(childToken, () -> fail("closed")).admission());
        assertEquals(Admission.REJECTED_CLOSED, gatedBox.tryOfferCommand(childToken, () -> fail("closed")));
        gatedBox.close();
        parentScheduler.close();
        childScope.close();
        parentScope.close();

        // 5. setOwnerCloseListener coexists with public onClose, and freeCount stays bounded by min(64, stateCap+cmdCap).
        BoundedMailbox hookBox = mailbox(2, 2, 4);
        for (int i = 0; i < 12; i++) {
            assertEquals(Admission.ACCEPTED, hookBox.tryOfferCommand(token, () -> { }));
            runtime.frame();
        }
        java.lang.reflect.Field freeCountField = BoundedMailbox.class.getDeclaredField("freeCount");
        freeCountField.setAccessible(true);
        int pooled = freeCountField.getInt(hookBox);
        assertTrue("freeCount must be capped at min(64, stateCap + cmdCap) = 4, got " + pooled, pooled <= 4);

        List<String> hookOrder = new ArrayList<>();
        hookBox.setOwnerCloseListener(() -> {
            hookOrder.add("owner");
            throw new IllegalStateException("owner hook boom");
        });
        assertThrows(IllegalStateException.class, () -> hookBox.setOwnerCloseListener(() -> { }));
        hookBox.onClose(() -> hookOrder.add("public"));
        hookBox.close();
        assertEquals(Arrays.asList("owner", "public"), hookOrder);
        assertEquals("owner hook boom", hookBox.lastFailure().getMessage());

        // 6. cancel() / cancelIdleWake() catches channel.cancelPending() failure and calls failClosed.
        List<Throwable> cancelErrors = new ArrayList<>();
        ControlledRuntime cancelRuntime = new ControlledRuntime();
        LifecycleScope cancelScope = cancelRuntime.activeScope();
        WorkToken cancelToken = cancelScope.lease(LifecycleScope.ALL).token();
        boolean[] failRemove = {false};
        FrameDriver failingRemoveDriver = new FrameDriver() {
            FrameDriver.Callback pending;
            @Override public boolean request(FrameDriver.Callback callback) { pending = callback; return true; }
            @Override public void remove(FrameDriver.Callback callback) {
                if (pending == callback) pending = null;
                if (failRemove[0]) { failRemove[0] = false; throw new IllegalStateException("cancel remove boom"); }
            }
        };
        FrameScheduler cancelScheduler = new FrameScheduler(cancelRuntime, failingRemoveDriver, cancelErrors::add, 4);
        BoundedMailbox cancelBox = new BoundedMailbox(cancelScope, cancelScheduler, cancelErrors::add, 2, 2, 2);
        WorkHandle handle = cancelBox.offerCommand(cancelToken, () -> fail("cancelled")).handle();
        failRemove[0] = true;
        assertEquals(Cancellation.CANCELLED, handle.cancel());
        assertTrue(cancelBox.isClosed());
        assertEquals("cancel remove boom", cancelBox.lastFailure().getMessage());
        assertEquals(1, cancelErrors.size());
        cancelScheduler.close();
        cancelScope.close();
    }

    @Test public void adaptiveDeadlineDrainAndInlineScheduledBatchAdmissionPreserveContract() throws Exception {
        // 1. Adaptive deadline stride drains fast batches completely when budget is ample and
        //    preserves per-item locking (allowing concurrent background cancel during drain).
        ControlledRuntime adaptiveRuntime = new ControlledRuntime();
        LifecycleScope adaptiveScope = adaptiveRuntime.activeScope();
        WorkToken adaptiveToken = adaptiveScope.lease(LifecycleScope.ALL).token();
        FrameDriver.Callback[] pendingFrame = new FrameDriver.Callback[1];
        FrameDriver manualDriver = new FrameDriver() {
            @Override public boolean request(FrameDriver.Callback callback) { pendingFrame[0] = callback; return true; }
            @Override public void remove(FrameDriver.Callback callback) { if (pendingFrame[0] == callback) pendingFrame[0] = null; }
        };
        FrameScheduler adaptiveScheduler = new FrameScheduler(adaptiveRuntime, manualDriver, adaptiveRuntime.errors::add, 32);
        BoundedMailbox box = new BoundedMailbox(adaptiveScope, adaptiveScheduler, adaptiveRuntime.errors::add, 4, 24, 24);
        List<Integer> ran = new ArrayList<>();
        WorkHandle[] handles = new WorkHandle[16];
        for (int i = 0; i < handles.length; i++) {
            final int id = i;
            handles[i] = box.offerCommand(adaptiveToken, () -> {
                ran.add(id);
                if (id == 0) {
                    // Per-item lock must not be held across action.run(): a background thread
                    // cancels item 1 before execute() claims it.
                    ControlledRuntime.background(() -> assertEquals(Cancellation.CANCELLED, handles[1].cancel()));
                }
            }).handle();
        }
        FrameDriver.Callback cb = pendingFrame[0];
        pendingFrame[0] = null;
        long now = System.nanoTime();
        cb.onFrame(now, now + 60_000_000L, now + 70_000_000L);
        assertEquals(15, ran.size());
        assertFalse("cancelled item 1 must not execute", ran.contains(1));
        assertEquals(Outcome.CANCELLED, handles[1].outcome());
        assertEquals(0, box.pendingCommandCount());

        // 2. Owner-thread inline admitAll() when scheduler is already scheduled avoids driver re-request
        //    and preserves order across states, commands, and closed fast-path rejections.
        ran.clear();
        AtomicInteger otherRan = new AtomicInteger();
        FrameScheduler.FrameChannel otherChannel = adaptiveScheduler.openChannel(new Object(), (t, q) -> {
            otherRan.incrementAndGet();
            return 1;
        }, 1);
        otherChannel.requestFrame();
        assertNotNull("scheduler already has a frame scheduled", pendingFrame[0]);
        Slot slot = box.newSlot();
        Offers offers = box.offers();
        offers.state(slot, adaptiveToken, () -> ran.add(100));
        offers.command(adaptiveToken, () -> ran.add(101));
        offers.command(adaptiveToken, () -> ran.add(102));
        assertEquals(3, offers.submitWithoutHandles());
        assertEquals(Admission.ACCEPTED, offers.admission(0));
        assertEquals(Admission.ACCEPTED, offers.admission(1));
        assertEquals(Admission.ACCEPTED, offers.admission(2));
        FrameDriver.Callback batchCb = pendingFrame[0];
        pendingFrame[0] = null;
        batchCb.onFrame(System.nanoTime());
        assertEquals(1, otherRan.get());
        assertEquals(Arrays.asList(101, 100, 102), ran);

        // Lock-free closed fast path in admitAll() still distinguishes UNSUPPORTED from REJECTED_CLOSED.
        LifecycleScope foreignScope = adaptiveRuntime.activeScope();
        WorkToken foreignToken = foreignScope.lease(LifecycleScope.ALL).token();
        box.close();
        offers.state(null, adaptiveToken, () -> fail("unsupported"));
        offers.command(foreignToken, () -> fail("foreign"));
        offers.command(adaptiveToken, () -> fail("closed"));
        assertEquals(0, offers.submit());
        assertEquals(Admission.UNSUPPORTED, offers.admission(0));
        assertEquals(Admission.UNSUPPORTED, offers.admission(1));
        assertEquals(Admission.REJECTED_CLOSED, offers.admission(2));

        otherChannel.close();
        foreignScope.close();
        adaptiveScheduler.close();
        adaptiveScope.close();
    }
}
