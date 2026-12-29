// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.core;

import org.junit.Test;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;
import static io.github.jichuo1.meguviz.android.runtime.core.BoundedMailbox.*;

/**
 * Contract for the handle-is-the-item representation: the {@link WorkHandle} returned to the caller
 * is the same object the mailbox queues, so no second per-offer item allocation exists. These tests
 * pin the representation and the termination invariants the representation relies on: the release
 * callback survives on the handle until it runs exactly once, and the payload is detached afterwards.
 */
public class MailboxHandleItemContractTest {
    private final ControlledRuntime runtime = new ControlledRuntime();
    private final LifecycleScope scope = runtime.activeScope();
    private final FrameScheduler scheduler = runtime.scheduler(64);
    private final WorkToken token = scope.lease(LifecycleScope.ALL).token();
    private final AtomicInteger releases = new AtomicInteger();

    private BoundedMailbox mailbox(int states, int commands, int quota) {
        return new BoundedMailbox(scope, scheduler, runtime.errors::add, states, commands, quota);
    }

    @Test public void returnedHandleIsTheQueuedItem() throws Exception {
        BoundedMailbox box = mailbox(2, 2, 8);
        BoundedMailbox.Slot slot = box.newSlot();
        WorkHandle state = box.offerState(slot, token, () -> { }, releases::incrementAndGet).handle();
        assertSame("the returned handle must be the latest-state entry itself", state, reflect(slot, "latest"));

        WorkHandle command = box.offerCommand(token, () -> { }, releases::incrementAndGet).handle();
        BoundedMailbox.HandleQueue commands = reflect(box, "commands");
        assertSame("the returned handle must be the queued command itself", command, commands.peekLast());
        box.close();
    }

    @Test public void terminationClearsPayloadAndRunsReleaseExactlyOnce() throws Exception {
        BoundedMailbox box = mailbox(1, 1, 1);
        BoundedMailbox.Slot slot = box.newSlot();
        WorkHandle handle = box.offerState(slot, token, () -> { }, releases::incrementAndGet).handle();
        runtime.frame();
        assertEquals(Outcome.COMPLETED, handle.outcome());
        assertEquals(1, releases.get());
        assertNull("slotOrPrev must be detached", field(handle, "slotOrPrev"));
        assertNull("nextLink must be detached", field(handle, "nextLink"));
        assertNull("token must be detached", field(handle, "token"));
        assertNull("action must be detached", field(handle, "action"));
        assertNull("release must be consumed", field(handle, "release"));
        assertNull("mailboxOrFailure must be detached", field(handle, "mailboxOrFailure"));
        assertEquals(Cancellation.ALREADY_TERMINAL, handle.cancel());
        assertEquals("a terminal handle must not run the release again", 1, releases.get());
        box.close();
    }

    @Test public void supersededHandleCarriesReleaseAndIsDetached() throws Exception {
        BoundedMailbox box = mailbox(1, 1, 1);
        BoundedMailbox.Slot slot = box.newSlot();
        WorkHandle first = box.offerState(slot, token, () -> fail("superseded"), releases::incrementAndGet).handle();
        WorkHandle second = box.offerState(slot, token, () -> { }, releases::incrementAndGet).handle();
        assertEquals(Outcome.SUPERSEDED, first.outcome());
        assertEquals(1, releases.get());
        assertNull("superseded slotOrPrev must be detached", field(first, "slotOrPrev"));
        assertNull("superseded mailboxOrFailure must be detached", field(first, "mailboxOrFailure"));
        assertEquals(Cancellation.ALREADY_TERMINAL, first.cancel());
        assertEquals(1, releases.get());

        runtime.frame();
        assertEquals(Outcome.COMPLETED, second.outcome());
        assertEquals(2, releases.get());
        box.close();
    }

    @Test public void cancelledHandleCarriesReleaseAndIsDetached() throws Exception {
        BoundedMailbox box = mailbox(1, 1, 1);
        BoundedMailbox.Slot slot = box.newSlot();
        WorkHandle handle = box.offerState(slot, token, () -> fail("cancelled"), releases::incrementAndGet).handle();
        assertEquals(Cancellation.CANCELLED, handle.cancel());
        assertEquals(Outcome.CANCELLED, handle.outcome());
        assertEquals(1, releases.get());
        assertNull("cancelled slotOrPrev must be detached", field(handle, "slotOrPrev"));
        assertNull("cancelled release must be consumed", field(handle, "release"));
        assertEquals(Cancellation.ALREADY_TERMINAL, handle.cancel());
        assertEquals(1, releases.get());
        box.close();
    }

    @Test public void handlelessFastPathsPoolSafelyAcrossPauseSupersedeAndClose() throws Exception {
        BoundedMailbox box = mailbox(4, 8, 8);
        BoundedMailbox.Slot slot = box.newSlot();
        AtomicInteger runs = new AtomicInteger();

        // Foreign / null slot answers UNSUPPORTED before examining callback/token.
        assertEquals(Admission.UNSUPPORTED, box.tryOfferState(null, token, () -> fail("unsupported")));
        assertEquals(Admission.ACCEPTED, box.tryOfferState(slot, token, runs::incrementAndGet));
        Object firstNode = reflect(slot, "latest");
        assertEquals(Admission.REPLACED, box.tryOfferState(slot, token, runs::incrementAndGet));
        assertSame("superseded no-cleanup state handle must recycle and be reused in place", firstNode, reflect(slot, "latest"));
        assertEquals(Admission.ACCEPTED, box.tryOfferCommand(token, runs::incrementAndGet));
        runtime.frame();
        assertEquals(2, runs.get());
        assertTrue("completed unexposed handles must recycle after drain", ((Integer) field(box, "freeCount")).intValue() >= 2);

        // Offers.submitWithoutHandles() populates admissions without exposing handles and recycles nodes.
        BoundedMailbox.Offers offers = box.offers();
        offers.state(slot, token, runs::incrementAndGet).command(token, runs::incrementAndGet);
        assertEquals(2, offers.submitWithoutHandles());
        assertEquals(Admission.ACCEPTED, offers.admission(0));
        assertEquals(Admission.ACCEPTED, offers.admission(1));
        assertNull(offers.handle(0));
        assertNull(offers.handle(1));
        runtime.frame();
        assertEquals(4, runs.get());

        // Mid-drain setPaused(true) re-queues an extracted unexposed state item without prematurely recycling it.
        AtomicInteger pausedStateRuns = new AtomicInteger();
        assertEquals(Admission.ACCEPTED, box.tryOfferCommand(token, () -> box.setPaused(true)));
        assertEquals(Admission.ACCEPTED, box.tryOfferState(slot, token, pausedStateRuns::incrementAndGet));
        runtime.frame();
        assertEquals("paused state must not run yet", 0, pausedStateRuns.get());
        assertEquals("paused state must remain queued", 1, box.pendingStateCount());
        box.setPaused(false);
        runtime.frame();
        assertEquals("re-queued state must execute once after resume", 1, pausedStateRuns.get());

        // Custom-release unexposed offers still run their release callback and are never pooled.
        int freeBeforeCustom = ((Integer) field(box, "freeCount")).intValue();
        AtomicInteger customReleases = new AtomicInteger();
        assertEquals(Admission.ACCEPTED, box.tryOfferCommand(token, runs::incrementAndGet, customReleases::incrementAndGet));
        runtime.frame();
        assertEquals(1, customReleases.get());
        assertEquals(freeBeforeCustom, ((Integer) field(box, "freeCount")).intValue());

        // Close clears the free pool so no pooled handles remain retained.
        box.close();
        assertEquals(0, ((Integer) field(box, "freeCount")).intValue());
        assertNull(field(box, "freeHead"));
        assertEquals(Admission.REJECTED_CLOSED, box.tryOfferCommand(token, () -> {}));
    }

    @SuppressWarnings("unchecked")
    private static <T> T reflect(Object target, String name) throws Exception {
        return (T) field(target, name);
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
