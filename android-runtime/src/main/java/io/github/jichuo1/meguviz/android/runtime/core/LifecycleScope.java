// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.core;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Owner-thread state with a thread-safe admission barrier for close requests. */
public final class LifecycleScope implements AutoCloseable {
    public static final int ATTACH = 1;
    public static final int BINDING = 2;
    public static final int ALL = ATTACH | BINDING;
    public enum State { CREATED, SUSPENDED, ACTIVE, CLOSED }
    public enum CommitResult { COMPLETED, STALE, INACTIVE, FAILED }

    private static final ActiveObserver[] EMPTY_ACTIVE_OBSERVERS = new ActiveObserver[0];

    private final OwnerDispatcher owner;
    private final Failures failures;
    private final EpochDomain attach;
    private final EpochDomain binding;
    private final AtomicBoolean admissionClosed = new AtomicBoolean();
    private final CloseRequest closeRequest = new CloseRequest();
    private final Runnable closeCallback = this::close;
    private Registration registrationsHead;
    private Registration registrationsTail;
    private int registrationCount;
    private ActiveObserver[] activeObservers = EMPTY_ACTIVE_OBSERVERS;
    private long activeTransitionSequence;
    private Runnable closeListener;
    private boolean attached;
    private boolean started;
    private boolean visible = true;
    private boolean touched;
    private boolean closed;

    public LifecycleScope(OwnerDispatcher owner, ErrorSink sink) {
        this.owner = Objects.requireNonNull(owner, "owner");
        failures = new Failures(sink);
        attach = new EpochDomain(owner);
        binding = new EpochDomain(owner);
    }

    public OwnerDispatcher dispatcher() { return owner; }
    public boolean admissionClosed() { return admissionClosed.get(); }
    public boolean isClosed() { owner.checkOwner(); return closed; }
    public boolean isActive() {
        owner.checkOwner();
        return isActiveUnchecked();
    }
    boolean isActiveUnchecked() {
        return !admissionClosed.get() && !closed && attached && started && visible;
    }
    public State state() {
        owner.checkOwner();
        if (closed) return State.CLOSED;
        return isActiveUnchecked() ? State.ACTIVE : touched ? State.SUSPENDED : State.CREATED;
    }
    private boolean isClosingOrClosed() {
        return admissionClosed.get() || closed;
    }
    private void requireOpen() {
        owner.checkOwner();
        if (isClosingOrClosed()) throw new IllegalStateException("Scope is closing or closed: no new leases or registrations are admitted once close has been requested. Create a new LifecycleScope for the next owner instance.");
    }
    public void setAttached(boolean value) {
        requireOpen();
        applyAttached(value);
    }
    /** Updates attached state on the owner thread, returning {@code false} instead of throwing once closing or closed. */
    public boolean trySetAttached(boolean value) {
        owner.checkOwner();
        if (isClosingOrClosed()) return false;
        applyAttached(value);
        return true;
    }
    private void applyAttached(boolean value) {
        touched = true;
        if (attached == value) return;
        boolean wasActive = isActiveUnchecked();
        attached = value;
        attach.invalidate();
        boolean nowActive = isActiveUnchecked();
        if (wasActive != nowActive) notifyActiveChanged(nowActive);
    }
    public void setStarted(boolean value) {
        requireOpen();
        applyStarted(value);
    }
    /** Updates started state on the owner thread, returning {@code false} instead of throwing once closing or closed. */
    public boolean trySetStarted(boolean value) {
        owner.checkOwner();
        if (isClosingOrClosed()) return false;
        applyStarted(value);
        return true;
    }
    private void applyStarted(boolean value) {
        touched = true;
        if (started == value) return;
        boolean wasActive = isActiveUnchecked();
        started = value;
        boolean nowActive = isActiveUnchecked();
        if (wasActive != nowActive) notifyActiveChanged(nowActive);
    }
    public void setVisible(boolean value) {
        requireOpen();
        applyVisible(value);
    }
    /** Updates visible state on the owner thread, returning {@code false} instead of throwing once closing or closed. */
    public boolean trySetVisible(boolean value) {
        owner.checkOwner();
        if (isClosingOrClosed()) return false;
        applyVisible(value);
        return true;
    }
    private void applyVisible(boolean value) {
        touched = true;
        if (visible == value) return;
        boolean wasActive = isActiveUnchecked();
        visible = value;
        boolean nowActive = isActiveUnchecked();
        if (wasActive != nowActive) notifyActiveChanged(nowActive);
    }
    /** Advances the {@link #BINDING} epoch on the owner thread, immediately invalidating older binding tokens. */
    public void rebind() { requireOpen(); binding.invalidate(); }
    /**
     * Issues a {@link BindingLease} whose {@link WorkToken} tracks the selected lifecycle
     * {@code dependencies} ({@code 0}, {@link #ATTACH}, {@link #BINDING}, or {@link #ALL}) plus
     * any {@code extraDomains} (such as {@link io.github.jichuo1.meguviz.android.runtime.resources.ResourceState#dependencies(int)}).
     * Owner thread only.
     */
    public BindingLease lease(int dependencies, EpochDomain... extraDomains) {
        requireOpen();
        if ((dependencies & ~ALL) != 0) throw new IllegalArgumentException("Unknown dependencies: " + dependencies);
        return new BindingLease(this, dependencies, extraDomains);
    }
    EpochDomain.Stamp attachStamp() { return attach.stampUnchecked(); }
    EpochDomain.Stamp bindingStamp() { return binding.stampUnchecked(); }

    public boolean isCurrent(WorkToken token) {
        owner.checkOwner();
        return isCurrentUnchecked(token);
    }

    boolean isCurrentUnchecked(WorkToken token) {
        if (token == null || token.scope != this || admissionClosed.get() || closed || token.lease.closedUnchecked()) return false;
        if ((token.dependencies & ATTACH) != 0 && !attach.matchesUnchecked(token.attach)) return false;
        if ((token.dependencies & BINDING) != 0 && !binding.matchesUnchecked(token.binding)) return false;
        for (int i = 0; i < token.extraDomains.length; i++) {
            if (!token.extraDomains[i].matchesForOwner(owner, token.extraStamps[i])) return false;
        }
        return true;
    }

    boolean canCommit(WorkToken token) {
        owner.checkOwner();
        return isActiveUnchecked() && isCurrentUnchecked(token);
    }

    /**
     * Runs {@code callback} on the owner thread only when {@code token} is still current and this
     * scope is active. Returns {@link CommitResult#STALE} or {@link CommitResult#INACTIVE} without
     * running {@code callback} otherwise; if {@code callback} throws, closes this scope, reports
     * the failure to {@link ErrorSink}, and returns {@link CommitResult#FAILED}.
     */
    public CommitResult commit(WorkToken token, Runnable callback) {
        owner.checkOwner(); Objects.requireNonNull(callback, "callback");
        if (!isCurrentUnchecked(token)) return CommitResult.STALE;
        if (!isActiveUnchecked()) return CommitResult.INACTIVE;
        ErrorSink sink = failures.sink();
        try { callback.run(); return CommitResult.COMPLETED; }
        catch (Throwable failure) {
            Throwable closeFailure = null;
            try { close(); }
            catch (Throwable error) { closeFailure = error; }
            failures.reportTo(sink, Failures.combine(failure, closeFailure));
            return CommitResult.FAILED;
        }
    }

    /** Takes ownership of {@code registration} on the owner thread; automatically closed during {@link #close()}. */
    public Registration own(Registration registration) {
        requireOpen(); Objects.requireNonNull(registration, "registration");
        registration.ownedBy(this);
        registration.previousLink = registrationsTail;
        registration.nextLink = null;
        if (registrationsTail == null) registrationsHead = registration;
        else registrationsTail.nextLink = registration;
        registrationsTail = registration;
        registrationCount++;
        return registration;
    }

    void unlink(Registration registration) {
        if (!registration.isOwnedBy(this)) return;
        if (registration.previousLink == null) registrationsHead = registration.nextLink;
        else registration.previousLink.nextLink = registration.nextLink;
        if (registration.nextLink == null) registrationsTail = registration.previousLink;
        else registration.nextLink.previousLink = registration.previousLink;
        registration.detachFromOwner();
        registrationCount--;
    }

    /** Detaches {@code registration} from this scope (if owned) and closes it on the owner thread. */
    public void release(Registration registration) {
        owner.checkOwner();
        Objects.requireNonNull(registration, "registration");
        if (registration.isOwnedBy(this)) unlink(registration);
        registration.close();
    }

    /**
     * Observes transitions of {@link #isActive()} caused by {@link #setAttached}, {@link #setStarted},
     * or {@link #setVisible}. Callbacks run synchronously on the owner thread only when the active
     * state actually flips, never on registration and never during or after {@link #close()}. The
     * returned {@link Registration} is unowned so callers may close it directly or hand it to
     * {@link #own(Registration)}; closing this scope also detaches every observer.
     */
    public Registration observeActive(Consumer<Boolean> observer) {
        requireOpen();
        Objects.requireNonNull(observer, "observer");
        ActiveObserver entry = new ActiveObserver(observer);
        ActiveObserver[] current = activeObservers;
        ActiveObserver[] next = new ActiveObserver[current.length + 1];
        System.arraycopy(current, 0, next, 0, current.length);
        next[current.length] = entry;
        activeObservers = next;
        return new Registration(owner, () -> removeActiveObserver(entry));
    }

    private void removeActiveObserver(ActiveObserver entry) {
        entry.callback = null;
        ActiveObserver[] current = activeObservers;
        int len = current.length;
        int index = -1;
        for (int i = 0; i < len; i++) {
            if (current[i] == entry) { index = i; break; }
        }
        if (index < 0) return;
        if (len == 1) {
            activeObservers = EMPTY_ACTIVE_OBSERVERS;
            return;
        }
        ActiveObserver[] next = new ActiveObserver[len - 1];
        if (index > 0) System.arraycopy(current, 0, next, 0, index);
        if (index < len - 1) System.arraycopy(current, index + 1, next, index, len - 1 - index);
        activeObservers = next;
    }

    private void notifyActiveChanged(boolean active) {
        long sequence = ++activeTransitionSequence;
        ActiveObserver[] snapshot = activeObservers;
        if (snapshot.length == 0) return;
        Boolean boxed = active;
        for (int i = 0; i < snapshot.length; i++) {
            if (closed || admissionClosed.get() || activeTransitionSequence != sequence) return;
            Consumer<Boolean> callback = snapshot[i].callback;
            if (callback == null) continue;
            ErrorSink sink = failures.sink();
            try { callback.accept(boxed); }
            catch (Throwable failure) {
                Throwable closeFailure = null;
                try { close(); }
                catch (Throwable error) { closeFailure = error; }
                failures.reportTo(sink, Failures.combine(failure, closeFailure));
                return;
            }
        }
    }

    /**
     * Registers a single owner-level teardown hook that runs during {@link #close()} after all
     * owned {@link Registration} instances have closed, so child registrations still see live
     * owner resources while cleaning up.
     */
    public void onClose(Runnable listener) {
        requireOpen();
        if (closeListener != null) throw new IllegalStateException("Scope already has a close owner");
        closeListener = Objects.requireNonNull(listener, "listener");
    }

    public int registrationCount() { owner.checkOwner(); return registrationCount; }
    public Throwable lastFailure() { return failures.last(); }

    /**
     * Thread-safe close request callable from any thread. Immediately flips {@link #admissionClosed()}
     * to stop new leases/registrations; runs {@link #close()} inline on the owner thread or posts it
     * to the {@link OwnerDispatcher} when called off-owner.
     */
    public CloseRequest requestClose() {
        closeRequest.accepted = true;
        if (admissionClosed.compareAndSet(false, true)) {
            if (owner.isOwnerThread()) close();
            else {
                boolean posted;
                try { posted = owner.post(closeCallback); }
                catch (Throwable failure) {
                    closeRequest.recordPostFailure(failure);
                    Failures.rethrowFatal(failure);
                    return closeRequest;
                }
                if (!posted) {
                    closeRequest.recordPostFailure(new IllegalStateException("Owner dispatcher rejected close; owner must close explicitly"));
                }
            }
        }
        return closeRequest;
    }

    /**
     * Closes this scope idempotently on the owner thread: closes attach/binding domains, detaches
     * active observers, closes every owned {@link Registration}, and finally invokes the
     * {@link #onClose(Runnable)} owner teardown hook.
     */
    @Override public void close() {
        owner.checkOwner();
        admissionClosed.set(true);
        closeRequest.accepted = true;
        if (closed) return;
        closed = true;
        attach.close(); binding.close();
        ActiveObserver[] clearing = activeObservers;
        activeObservers = EMPTY_ACTIVE_OBSERVERS;
        for (int i = 0; i < clearing.length; i++) clearing[i].callback = null;
        Runnable ownerClose = closeListener;
        closeListener = null;
        Throwable first = null;
        ErrorSink sink = failures.sink();
        try {
            try { owner.remove(closeCallback); } catch (Throwable failure) { first = failure; }
            while (registrationsHead != null) {
                Registration registration = registrationsHead;
                unlink(registration);
                try { registration.close(); }
                catch (Throwable failure) {
                    first = Failures.combine(first, failure);
                }
            }
            if (ownerClose != null) {
                try { ownerClose.run(); }
                catch (Throwable failure) {
                    first = Failures.combine(first, failure);
                }
            }
        } finally {
            closeRequest.complete(first);
            failures.clearSink();
        }
        if (first != null) failures.reportTo(sink, first);
    }

    private static final class ActiveObserver {
        Consumer<Boolean> callback;
        ActiveObserver(Consumer<Boolean> callback) { this.callback = callback; }
    }

    public static final class CloseRequest {
        private volatile boolean accepted;
        private volatile boolean completed;
        private volatile Throwable failure;
        synchronized void recordPostFailure(Throwable error) {
            if (!completed) failure = error;
        }
        synchronized void complete(Throwable error) {
            failure = error;
            completed = true;
        }
        public boolean accepted() { return accepted; }
        public boolean completed() { return completed; }
        public Throwable failure() { return failure; }
    }
}
