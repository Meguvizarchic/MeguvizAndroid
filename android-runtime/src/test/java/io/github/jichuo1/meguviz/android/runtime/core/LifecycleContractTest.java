// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.core;

import org.junit.Test;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public class LifecycleContractTest {
    @Test public void detachRebindAndExternalDomainsInvalidateOnlyTheirOwners() {
        ControlledRuntime runtime = new ControlledRuntime();
        LifecycleScope scope = runtime.activeScope();
        WorkToken old = scope.lease(LifecycleScope.ALL).token();
        scope.setAttached(false);
        assertEquals(LifecycleScope.State.SUSPENDED, scope.state());
        assertFalse(old.isCurrent());
        scope.setAttached(true);
        assertTrue(scope.isActive()); assertFalse(old.isCurrent());
        scope.close();
        assertEquals(LifecycleScope.State.CLOSED, scope.state());
        assertThrows(IllegalStateException.class, () -> scope.setAttached(true));

        ControlledRuntime rebindRuntime = new ControlledRuntime(); LifecycleScope rebindScope = rebindRuntime.activeScope();
        WorkToken binding = rebindScope.lease(LifecycleScope.BINDING).token();
        WorkToken attach = rebindScope.lease(LifecycleScope.ATTACH).token();
        rebindScope.rebind();
        assertFalse(binding.isCurrent()); assertTrue(attach.isCurrent());
        AtomicInteger commits = new AtomicInteger();
        assertEquals(LifecycleScope.CommitResult.STALE, rebindScope.commit(binding, commits::incrementAndGet));
        assertEquals(0, commits.get());

        ControlledRuntime domainRuntime = new ControlledRuntime(); LifecycleScope domainScope = domainRuntime.activeScope();
        EpochDomain theme = new EpochDomain(domainRuntime); EpochDomain resources = new EpochDomain(domainRuntime);
        WorkToken themed = domainScope.lease(0, theme).token();
        WorkToken resourceOnly = domainScope.lease(0, resources).token();
        theme.invalidate();
        assertFalse(themed.isCurrent()); assertTrue(resourceOnly.isCurrent());
    }

    @Test public void closeAdmissionCompletionAndRejectionAreObservable() {
        ControlledRuntime runtime = new ControlledRuntime(); LifecycleScope scope = runtime.activeScope();
        WorkToken token = scope.lease(LifecycleScope.ALL).token();
        AtomicReference<LifecycleScope.CloseRequest> result = new AtomicReference<>();
        ControlledRuntime.background(() -> result.set(scope.requestClose()));
        assertTrue(result.get().accepted()); assertFalse(result.get().completed());
        assertTrue(scope.admissionClosed()); assertFalse(scope.isClosed()); assertFalse(token.isCurrent());
        assertEquals(1, runtime.queuedSignals());
        ControlledRuntime.background(scope::requestClose);
        assertEquals(1, runtime.queuedSignals());
        runtime.pumpSignals();
        assertTrue(result.get().completed()); assertTrue(scope.isClosed());

        ControlledRuntime rejectedRuntime = new ControlledRuntime(); LifecycleScope rejectedScope = rejectedRuntime.activeScope();
        rejectedRuntime.rejectPost = true;
        AtomicReference<LifecycleScope.CloseRequest> rejected = new AtomicReference<>();
        ControlledRuntime.background(() -> rejected.set(rejectedScope.requestClose()));
        assertTrue(rejected.get().accepted()); assertFalse(rejected.get().completed()); assertNotNull(rejected.get().failure());
        rejectedScope.close(); assertTrue(rejected.get().completed());
    }

    @Test public void closeReleasesEveryRegistrationAndDoesNotAffectOtherScopes() {
        ControlledRuntime runtime = new ControlledRuntime();
        LifecycleScope scope = new LifecycleScope(runtime, error -> { throw new IllegalArgumentException("sink"); });
        AtomicInteger releases = new AtomicInteger();
        scope.own(new Registration(runtime, () -> { releases.incrementAndGet(); throw new IllegalStateException("cleanup"); }));
        scope.own(new Registration(runtime, releases::incrementAndGet));
        scope.close(); scope.close();
        assertEquals(2, releases.get()); assertEquals(0, scope.registrationCount());
        assertEquals("cleanup", scope.lastFailure().getMessage());
        assertEquals("sink", scope.lastFailure().getSuppressed()[0].getMessage());

        ControlledRuntime twoRuntime = new ControlledRuntime();
        LifecycleScope left = twoRuntime.activeScope(); LifecycleScope right = twoRuntime.activeScope();
        WorkToken token = right.lease(LifecycleScope.ALL).token(); left.close();
        assertTrue(right.isActive()); assertTrue(token.isCurrent());
    }

    @Test public void commitRevalidatesOnOwnerThreadAndCallbackCloseIsFinal() {
        ControlledRuntime runtime = new ControlledRuntime(); LifecycleScope scope = runtime.activeScope();
        WorkToken token = scope.lease(LifecycleScope.ALL).token(); AtomicInteger count = new AtomicInteger();
        assertEquals(LifecycleScope.CommitResult.COMPLETED, scope.commit(token, () -> { scope.close(); count.incrementAndGet(); }));
        assertEquals(LifecycleScope.CommitResult.STALE, scope.commit(token, count::incrementAndGet));
        assertEquals(1, count.get());

        ControlledRuntime ownerRuntime = new ControlledRuntime(); LifecycleScope ownerScope = ownerRuntime.activeScope();
        WorkToken ownerToken = ownerScope.lease(0).token();
        ControlledRuntime.background(() -> assertThrows(IllegalStateException.class, ownerToken::isCurrent));
        ownerScope.setStarted(false);
        assertEquals(LifecycleScope.CommitResult.INACTIVE, ownerScope.commit(ownerToken, () -> fail("inactive commit")));
    }

    @Test public void leaseCloseAndEpochOverflowInvalidateStamps() {
        ControlledRuntime runtime = new ControlledRuntime(); BindingLease lease = runtime.activeScope().lease(0);
        lease.close(); lease.close(); assertFalse(lease.token().isCurrent());

        ControlledRuntime epochRuntime = new ControlledRuntime(); EpochDomain domain = new EpochDomain(epochRuntime, Long.MAX_VALUE);
        EpochDomain.Stamp old = domain.stamp(); domain.invalidate();
        assertEquals(0, domain.stamp().epoch()); assertFalse(domain.matches(old));
        domain.close(); assertFalse(domain.matches(old));
    }

    @Test public void callbackAndCleanupFailuresCloseScopeAfterEveryRelease() {
        ControlledRuntime runtime = new ControlledRuntime(); LifecycleScope scope = runtime.activeScope();
        AtomicInteger released = new AtomicInteger(); scope.own(new Registration(runtime, released::incrementAndGet));
        assertEquals(LifecycleScope.CommitResult.FAILED, scope.commit(scope.lease(0).token(), () -> { throw new IllegalStateException("callback"); }));
        assertTrue(scope.isClosed()); assertEquals(1, released.get()); assertEquals(1, runtime.errors.size());

        ControlledRuntime fatalRuntime = new ControlledRuntime(); LifecycleScope fatalScope = fatalRuntime.activeScope();
        AtomicInteger releases = new AtomicInteger();
        for (int i = 0; i < 12; i++) fatalScope.own(new Registration(fatalRuntime, () -> { releases.incrementAndGet(); throw new IllegalStateException("ordinary"); }));
        fatalScope.own(new Registration(fatalRuntime, () -> { releases.incrementAndGet(); throw new OutOfMemoryError("injected fatal"); }));
        fatalScope.own(new Registration(fatalRuntime, releases::incrementAndGet));
        assertThrows(OutOfMemoryError.class, fatalScope::close);
        assertEquals(14, releases.get()); assertEquals(0, fatalScope.registrationCount());
        assertTrue(fatalScope.requestClose().completed());
        assertTrue(fatalScope.lastFailure().getSuppressed().length <= 8);
    }

    @Test public void registrationCloseUnlinksOwnerEvenWhenCleanupFails() throws Exception {
        ControlledRuntime runtime = new ControlledRuntime(); LifecycleScope scope = runtime.activeScope();
        AtomicInteger count = new AtomicInteger();
        for (int i = 0; i < 1000; i++) {
            Registration registration = scope.own(new Registration(runtime, count::incrementAndGet));
            assertEquals(1, scope.registrationCount()); registration.close();
            assertEquals(0, scope.registrationCount());
        }
        assertEquals(1000, count.get());

        ControlledRuntime failingRuntime = new ControlledRuntime(); LifecycleScope failingScope = failingRuntime.activeScope();
        Registration registration = failingScope.own(new Registration(failingRuntime, () -> { throw new IllegalStateException("cleanup"); }));
        assertThrows(IllegalStateException.class, () -> failingScope.own(registration));
        assertThrows(IllegalStateException.class, registration::close); assertEquals(0, failingScope.registrationCount());
        java.lang.reflect.Field field = Registration.class.getDeclaredField("ownerRelease"); field.setAccessible(true);
        assertNull(field.get(registration));
    }

    @Test public void bindingCloseHookIsSingleOwnerAndClearedBeforeReentry() throws Exception {
        ControlledRuntime runtime = new ControlledRuntime(); BindingLease lease = runtime.activeScope().lease(0);
        AtomicInteger closed = new AtomicInteger(); lease.onClose(() -> { closed.incrementAndGet(); lease.close(); });
        assertThrows(IllegalStateException.class, () -> lease.onClose(() -> {}));
        lease.close(); lease.close(); assertEquals(1, closed.get());
        java.lang.reflect.Field field = BindingLease.class.getDeclaredField("closeListener"); field.setAccessible(true);
        assertNull(field.get(lease));
    }

    @Test public void onCloseRunsAfterOwnedRegistrationsInFifoOrder() throws Exception {
        ControlledRuntime runtime = new ControlledRuntime();
        LifecycleScope scope = runtime.activeScope();
        java.util.List<String> order = new java.util.ArrayList<>();
        scope.onClose(() -> order.add("owner"));
        assertThrows(IllegalStateException.class, () -> scope.onClose(() -> {}));
        scope.own(new Registration(runtime, () -> order.add("first")));
        scope.own(new Registration(runtime, () -> order.add("second")));
        scope.close();
        assertEquals(java.util.Arrays.asList("first", "second", "owner"), order);
        assertEquals(0, scope.registrationCount());
        java.lang.reflect.Field field = LifecycleScope.class.getDeclaredField("closeListener"); field.setAccessible(true);
        assertNull(field.get(scope));

        // observeActive: fires only on actual isActive() flips, never on registration or close, and is reentrancy-safe.
        ControlledRuntime activeRuntime = new ControlledRuntime();
        LifecycleScope observed = new LifecycleScope(activeRuntime, activeRuntime.errors::add);
        java.util.List<Boolean> events = new java.util.ArrayList<>();
        Registration reg1 = observed.own(observed.observeActive(events::add));
        assertTrue("registration alone must not notify", events.isEmpty());
        observed.setAttached(true);
        assertTrue("still inactive until started", events.isEmpty());
        observed.setStarted(true);
        assertEquals(java.util.Arrays.asList(Boolean.TRUE), events);
        observed.setStarted(true); // idempotent: no duplicate callback
        assertEquals(java.util.Arrays.asList(Boolean.TRUE), events);
        observed.setVisible(false);
        observed.setVisible(true);
        observed.setAttached(false);
        observed.setAttached(true);
        assertEquals(java.util.Arrays.asList(Boolean.TRUE, Boolean.FALSE, Boolean.TRUE, Boolean.FALSE, Boolean.TRUE), events);

        // Reentrant unregister of sibling + reentrant state flip must suppress stale outer notification.
        java.util.List<String> reentrantLog = new java.util.ArrayList<>();
        Registration[] siblingHolder = new Registration[1];
        Registration regUnregister = observed.observeActive(active -> {
            reentrantLog.add("first:" + active);
            if (!active) siblingHolder[0].close();
        });
        siblingHolder[0] = observed.observeActive(active -> reentrantLog.add("second:" + active));
        observed.setVisible(false);
        assertEquals(java.util.Arrays.asList("first:false"), reentrantLog);
        regUnregister.close();

        reentrantLog.clear();
        Registration regFlipper = observed.observeActive(active -> {
            reentrantLog.add("flipper:" + active);
            if (active) observed.setStarted(false);
        });
        Registration regTrailing = observed.observeActive(active -> reentrantLog.add("trailing:" + active));
        observed.setVisible(true); // flips false->true, flipper synchronously flips back true->false
        assertEquals(java.util.Arrays.asList("flipper:true", "flipper:false", "trailing:false"), reentrantLog);
        regFlipper.close(); regTrailing.close();

        // close() must not invoke active observers and clears references; closed scope refuses observeActive.
        observed.setStarted(true);
        events.clear();
        observed.close();
        assertTrue("close must not deliver active callback", events.isEmpty());
        assertTrue(reg1.isClosed());
        assertThrows(IllegalStateException.class, () -> observed.observeActive(active -> {}));

        // Throwing observer fails-closed and reports to ErrorSink.
        ControlledRuntime failRuntime = new ControlledRuntime();
        LifecycleScope failing = new LifecycleScope(failRuntime, failRuntime.errors::add);
        failing.observeActive(active -> { throw new IllegalStateException("observer boom"); });
        failing.setAttached(true);
        failing.setStarted(true);
        assertTrue(failing.isClosed());
        assertEquals(1, failRuntime.errors.size());
        assertEquals("observer boom", failRuntime.errors.get(0).getMessage());
    }

    @Test public void commitCallbackClosingScopeBeforeThrowingStillReportsToErrorSink() {
        ControlledRuntime runtime = new ControlledRuntime();
        LifecycleScope scope = runtime.activeScope();
        WorkToken token = scope.lease(LifecycleScope.ALL).token();
        LifecycleScope.CommitResult result = scope.commit(token, () -> {
            scope.close();
            throw new IllegalStateException("commit after close");
        });
        assertEquals(LifecycleScope.CommitResult.FAILED, result);
        assertTrue(scope.isClosed());
        assertEquals(1, runtime.errors.size());
        assertEquals("commit after close", runtime.errors.get(0).getMessage());
    }

    @Test public void requestClosePostFailureDoesNotOverwriteCompletedOwnerClose() {
        ControlledRuntime runtime = new ControlledRuntime();
        AtomicReference<LifecycleScope> holder = new AtomicReference<>();
        OwnerDispatcher racingDispatcher = new OwnerDispatcher() {
            private final Thread owner = Thread.currentThread();
            @Override public boolean isOwnerThread() { return Thread.currentThread() == owner; }
            @Override public boolean post(Runnable callback) {
                // Simulate owner completing close() before rejected post returns.
                holder.get().close();
                return false;
            }
            @Override public void remove(Runnable callback) { }
        };
        LifecycleScope scope = new LifecycleScope(racingDispatcher, runtime.errors::add);
        holder.set(scope);
        // Close runs synchronously via test hook on owner thread when post is called from owner;
        // verify completed request cannot be overwritten by recordPostFailure.
        scope.close();
        LifecycleScope.CloseRequest request = scope.requestClose();
        assertTrue(request.accepted());
        assertTrue(request.completed());
        assertNull(request.failure());
        request.recordPostFailure(new IllegalStateException("late failure"));
        assertNull("late post failure must not overwrite completed close", request.failure());
    }

    @Test public void registrationClosePropagatesNonFatalErrorAndSameOwnerExtraDomainsWork() {
        ControlledRuntime runtime = new ControlledRuntime();
        LifecycleScope scope = runtime.activeScope();
        Registration reg = new Registration(runtime, () -> { throw new AssertionError("non-fatal reg error"); });
        AssertionError thrown = assertThrows(AssertionError.class, reg::close);
        assertEquals("non-fatal reg error", thrown.getMessage());

        assertThrows(NullPointerException.class, () -> scope.lease(LifecycleScope.ALL, (EpochDomain[]) null));
        assertThrows(NullPointerException.class, () -> scope.lease(LifecycleScope.ALL, new EpochDomain[]{null}));

        EpochDomain extra = new EpochDomain(runtime);
        WorkToken token = scope.lease(LifecycleScope.ALL, extra).token();
        assertTrue(scope.isCurrent(token));
        extra.invalidate();
        assertFalse(scope.isCurrent(token));
        extra.close();
        scope.close();
    }

    @Test public void trySetHelpersExtraDomainOwnerCheckAndBindingLeaseOwnerCloseListener() throws Exception {
        ControlledRuntime runtime = new ControlledRuntime();
        LifecycleScope scope = new LifecycleScope(runtime, runtime.errors::add);
        assertTrue(scope.trySetAttached(true));
        assertTrue(scope.trySetStarted(true));
        assertTrue(scope.trySetVisible(true));
        assertTrue(scope.isActive());

        // Foreign OwnerDispatcher EpochDomain must be rejected.
        ControlledRuntime foreignRuntime = new ControlledRuntime();
        EpochDomain foreignDomain = new EpochDomain(foreignRuntime);
        assertThrows(IllegalArgumentException.class, () -> scope.lease(LifecycleScope.ALL, foreignDomain));
        foreignDomain.close();

        // BindingLease.setOwnerCloseListener coexists with public onClose, propagates combined/fatal failures, and clears refs.
        BindingLease lease = scope.lease(LifecycleScope.ALL);
        java.util.List<String> order = new java.util.ArrayList<>();
        lease.setOwnerCloseListener(() -> {
            order.add("owner");
            throw new IllegalStateException("owner cleanup");
        });
        assertThrows(IllegalStateException.class, () -> lease.setOwnerCloseListener(() -> { }));
        lease.onClose(() -> {
            order.add("public");
            throw new OutOfMemoryError("fatal public");
        });
        OutOfMemoryError fatal = assertThrows(OutOfMemoryError.class, lease::close);
        assertEquals("fatal public", fatal.getMessage());
        assertEquals(1, fatal.getSuppressed().length);
        assertEquals("owner cleanup", fatal.getSuppressed()[0].getMessage());
        assertEquals(java.util.Arrays.asList("owner", "public"), order);
        java.lang.reflect.Field ownerField = BindingLease.class.getDeclaredField("ownerCloseListener");
        ownerField.setAccessible(true);
        assertNull(ownerField.get(lease));

        // After background requestClose() flips admissionClosed(), trySet* return false silently while set* still throw.
        ControlledRuntime.background(scope::requestClose);
        assertTrue(scope.admissionClosed());
        assertFalse(scope.trySetAttached(false));
        assertFalse(scope.trySetStarted(false));
        assertFalse(scope.trySetVisible(false));
        assertThrows(IllegalStateException.class, () -> scope.setAttached(false));
        assertThrows(IllegalStateException.class, () -> scope.setStarted(false));
        assertThrows(IllegalStateException.class, () -> scope.setVisible(false));
        scope.close();
        assertFalse(scope.trySetStarted(true));
    }
}
