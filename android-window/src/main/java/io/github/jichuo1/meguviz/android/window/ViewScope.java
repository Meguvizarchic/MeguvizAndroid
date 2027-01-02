// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.window;

import android.view.View;
import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import io.github.jichuo1.meguviz.android.runtime.core.*;
import io.github.jichuo1.meguviz.android.runtime.resources.ResourceScope;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Detach is reversible. Rebind invalidates before disposing the previous binding. */
public final class ViewScope implements AutoCloseable {
    private static final BoundedMailbox[] EMPTY_MAILBOXES = new BoundedMailbox[0];
    private WindowSession session;
    private View view;
    private final OwnerDispatcher owner;
    private final LifecycleScope lifecycle;
    private final ResourceScope resources;
    private final boolean ownsResources;
    private ErrorSink errors;
    private boolean ownerStarted = true;
    private boolean locallyVisible = true;
    private long activeNotificationCount;
    private final List<AutoCloseable> bindings = new ArrayList<>();
    private final List<BoundedMailbox> mailboxes = new ArrayList<>();
    private BoundedMailbox[] mailboxSnapshot = EMPTY_MAILBOXES;
    private final View.OnAttachStateChangeListener attachment = new View.OnAttachStateChangeListener() {
        @Override public void onViewAttachedToWindow(View target) {
            if (!lifecycle.admissionClosed() && parentAdmissionOpen()) {
                if (ownsResources) resources.refreshConfiguration();
                if (lifecycle.admissionClosed() || !parentAdmissionOpen()) return;
                long before = activeNotificationCount;
                if (!lifecycle.trySetAttached(true)) return;
                if (activeNotificationCount == before) refreshOwner();
            }
        }
        @Override public void onViewDetachedFromWindow(View target) {
            long before = activeNotificationCount;
            if (!lifecycle.trySetAttached(false)) return;
            if (activeNotificationCount == before) refreshOwner();
        }
    };
    ViewScope(WindowSession session, View view, String namespace) {
        this.session = session; this.view = view; owner = session.dispatcher();
        errors = session.errors(); lifecycle = new LifecycleScope(owner, errors);
        ownsResources = !session.sharesResources(view.getContext(), namespace);
        resources = ownsResources ? new ResourceScope(owner, view.getContext(), namespace, 128) : session.resources();
        boolean attachedListener = false;
        try {
            lifecycle.onClose(this::releaseOwned);
            // Registered before any caller can obtain lifecycle() so mailboxes sync before external observers.
            lifecycle.observeActive(active -> {
                activeNotificationCount++;
                syncMailboxes();
            });
            view.addOnAttachStateChangeListener(attachment);
            attachedListener = true;
            lifecycle.setAttached(view.isAttachedToWindow()); refreshOwner();
        } catch (Throwable failure) {
            if (attachedListener) {
                try { view.removeOnAttachStateChangeListener(attachment); }
                catch (Throwable cleanup) { failure = Cleanup.combine(failure, cleanup); }
            }
            if (ownsResources) {
                try { resources.close(); }
                catch (Throwable cleanup) { failure = Cleanup.combine(failure, cleanup); }
            }
            Cleanup.rethrowFatal(failure);
            if (failure instanceof Error) throw (Error) failure;
            if (failure instanceof RuntimeException) throw (RuntimeException) failure;
            throw new IllegalStateException("View scope open failed", failure);
        }
    }
    @MainThread @NonNull public WindowSession session() { checkOpen(); return session; }
    @AnyThread @NonNull public OwnerDispatcher dispatcher() { return owner; }
    @AnyThread @NonNull public LifecycleScope lifecycle() { return lifecycle; }
    @MainThread @NonNull public ResourceScope resources() { checkOpen(); return resources; }
    ErrorSink errors() { return errors; }
    void refreshResources() { if (ownsResources && !lifecycle.admissionClosed()) resources.refreshConfiguration(); }
    @MainThread @NonNull public View view() { checkOpen(); return view; }
    boolean parentAdmissionOpen() { return session != null && !session.lifecycle().admissionClosed(); }
    void checkOpen() {
        owner.checkOwner();
        if (lifecycle.admissionClosed() || session == null || session.lifecycle().admissionClosed())
            throw new IllegalStateException("View scope closed or closing: the view scope, or the window session it belongs to, is closed or closing, so the call is refused. Scope the view again in the live session.");
    }
    private BoundedMailbox[] snapshotMailboxes() {
        BoundedMailbox[] current = mailboxSnapshot;
        if (current == null) {
            current = mailboxes.isEmpty() ? EMPTY_MAILBOXES : mailboxes.toArray(EMPTY_MAILBOXES);
            mailboxSnapshot = current;
        }
        return current;
    }
    void refreshOwner() {
        if (lifecycle.admissionClosed()) return;
        boolean parentOpen = parentAdmissionOpen();
        boolean targetStarted = parentOpen && session.started() && ownerStarted;
        boolean targetVisible = parentOpen && session.visible() && locallyVisible;
        long before = activeNotificationCount;
        // Apply false before true so an inactive target never flashes active between the two calls.
        if (!targetVisible) {
            if (!lifecycle.trySetVisible(false)) return;
            if (lifecycle.admissionClosed()) return;
            parentOpen = parentAdmissionOpen();
            targetStarted = parentOpen && session.started() && ownerStarted;
            if (!lifecycle.trySetStarted(targetStarted)) return;
        } else {
            if (!lifecycle.trySetStarted(targetStarted)) return;
            if (lifecycle.admissionClosed()) return;
            parentOpen = parentAdmissionOpen();
            targetVisible = parentOpen && session.visible() && locallyVisible;
            if (!lifecycle.trySetVisible(targetVisible)) return;
        }
        if (lifecycle.admissionClosed()) return;
        if (activeNotificationCount == before) syncMailboxes();
    }
    private void syncMailboxes() {
        if (lifecycle.admissionClosed()) return;
        int count = mailboxes.size();
        if (count == 0) return;
        if (count == 1) {
            BoundedMailbox only = mailboxes.get(0);
            if (!lifecycle.admissionClosed()) {
                only.setPaused(!lifecycle.isActive() || !parentAdmissionOpen());
            }
            return;
        }
        BoundedMailbox[] snapshot = snapshotMailboxes();
        for (int i = 0, len = snapshot.length; i < len; i++) {
            if (lifecycle.admissionClosed()) return;
            snapshot[i].setPaused(!lifecycle.isActive() || !parentAdmissionOpen());
        }
    }
    @MainThread public void setOwnerStarted(boolean started) {
        checkOpen();
        if (ownerStarted == started) return;
        ownerStarted = started; refreshOwner();
    }
    /**
     * Owner-thread safe state sync: updates owner-started state and returns {@code true} while
     * both this scope and its parent {@link WindowSession} remain open, or returns {@code false}
     * without throwing if either has begun closing.
     */
    @MainThread public boolean trySetOwnerStarted(boolean started) {
        owner.checkOwner();
        if (lifecycle.admissionClosed() || !parentAdmissionOpen()) return false;
        if (ownerStarted == started) return !lifecycle.admissionClosed() && parentAdmissionOpen();
        ownerStarted = started;
        refreshOwner();
        return !lifecycle.admissionClosed() && parentAdmissionOpen();
    }
    @MainThread public void setVisible(boolean visible) {
        checkOpen();
        if (locallyVisible == visible) return;
        locallyVisible = visible; refreshOwner();
    }
    /**
     * Issues a {@link BindingLease} tied to this view's attach and binding epochs without resource
     * dependencies; equivalent to {@link #binding(int) binding(0)}.
     */
    @MainThread @NonNull public BindingLease binding() { return binding(0); }
    /**
     * Issues a {@link BindingLease} tied to this view's attach and binding epochs plus optional
     * {@link io.github.jichuo1.meguviz.android.runtime.resources.ResourceState} dependencies
     * ({@code 0}, {@code RESOURCES}, {@code THEME}, or {@code ALL}). Automatically closed on
     * {@link #rebind()} or {@link #close()}.
     */
    @MainThread @NonNull public BindingLease binding(int resourceDependencies) {
        checkOpen();
        BindingLease lease = resourceDependencies == 0 ? lifecycle.lease(LifecycleScope.ALL)
                : lifecycle.lease(LifecycleScope.ALL, resources.state().dependencies(resourceDependencies));
        bindings.add(lease);
        lease.setOwnerCloseListener(() -> removeIdentity(bindings, lease));
        return lease;
    }
    /** Registration and queue cleanup belonging to the current binding must be registered here. */
    @MainThread @NonNull public <T extends AutoCloseable> T ownBinding(@NonNull T registration) {
        checkOpen();
        Objects.requireNonNull(registration, "registration");
        if (registration == this || registration == lifecycle || registration == session
                || (session != null && registration == session.lifecycle())
                || registration == resources
                || (session != null && registration == session.resources())) {
            throw new IllegalArgumentException(
                    "Cannot own self or parent owner in ViewScope.ownBinding(): "
                            + registration.getClass().getName()
                            + ". Register only binding-scoped closeables that belong to the current binding.");
        }
        if (containsIdentity(bindings, registration)) return registration;
        if (registration instanceof BindingLease) {
            BindingLease lease = (BindingLease) registration;
            if (lease.isClosed()) return registration;
            lease.setOwnerCloseListener(() -> removeIdentity(bindings, lease));
        } else if (registration instanceof BoundedMailbox) {
            BoundedMailbox mailbox = (BoundedMailbox) registration;
            if (mailbox.isClosed()) return registration;
            mailbox.setOwnerCloseListener(() -> removeIdentity(bindings, mailbox));
        } else if (registration instanceof Registration) {
            if (((Registration) registration).isClosed()) return registration;
        }
        bindings.add(registration);
        return registration;
    }
    /** Registers a view-lifetime {@link Registration} closed only when this {@link ViewScope} closes (survives {@link #rebind()}). */
    @MainThread @NonNull public Registration own(@NonNull Registration registration) {
        checkOpen();
        return lifecycle.own(Objects.requireNonNull(registration, "registration"));
    }
    /**
     * Opens a {@link BoundedMailbox} bound to this view's current binding and parent window
     * scheduler, gated on both this scope and its parent {@link WindowSession} admission barriers.
     * Automatically pauses while inactive and closes on {@link #rebind()} or {@link #close()}.
     */
    @MainThread @NonNull public BoundedMailbox openMailbox(int stateCapacity, int commandCapacity, int quota) {
        checkOpen();
        BoundedMailbox mailbox = new BoundedMailbox(lifecycle, session.lifecycle(), session.scheduler(), errors,
                stateCapacity, commandCapacity, quota);
        mailboxes.add(mailbox);
        mailboxSnapshot = null;
        bindings.add(mailbox);
        mailbox.setOwnerCloseListener(() -> {
            if (removeIdentity(mailboxes, mailbox)) mailboxSnapshot = null;
            removeIdentity(bindings, mailbox);
        });
        mailbox.setPaused(!lifecycle.isActive() || !parentAdmissionOpen());
        return mailbox;
    }
    @MainThread public int ownedBindingCount() { owner.checkOwner(); return bindings.size(); }
    /**
     * Advances the {@code BINDING} epoch before closing every binding-owned lease, mailbox, and
     * resource registered via {@link #ownBinding}. Stale async results from the previous binding
     * are immediately rejected even if callbacks execute during teardown.
     */
    @MainThread public void rebind() {
        checkOpen(); lifecycle.rebind();
        if (bindings.isEmpty()) { mailboxes.clear(); mailboxSnapshot = EMPTY_MAILBOXES; return; }
        ErrorSink sink = errors;
        List<AutoCloseable> old = new ArrayList<>(bindings);
        bindings.clear(); mailboxes.clear(); mailboxSnapshot = EMPTY_MAILBOXES;
        try { Cleanup.closeAll(old); } catch (Throwable failure) { fail(failure, sink); }
    }
    /**
     * Runs {@code callback} on the owner thread only if {@code binding} is still current and both
     * this scope and its parent {@link WindowSession} are active; returns {@code STALE} or
     * {@code INACTIVE} otherwise.
     */
    @MainThread @NonNull public LifecycleScope.CommitResult commit(@NonNull BindingLease binding, @NonNull Runnable callback) {
        owner.checkOwner();
        Objects.requireNonNull(binding, "binding");
        Objects.requireNonNull(callback, "callback");
        if (session == null || session.lifecycle().admissionClosed()) return LifecycleScope.CommitResult.STALE;
        return lifecycle.commit(binding.token(), callback);
    }
    /** Thread-safe close request; immediately stops new admission and schedules owner-thread teardown. */
    @AnyThread @NonNull public LifecycleScope.CloseRequest requestClose() { return lifecycle.requestClose(); }
    /** Closes this view scope idempotently on the owner thread, detaching listeners and closing owned bindings. */
    @MainThread @Override public void close() { lifecycle.close(); }
    private void releaseOwned() {
        List<AutoCloseable> old = new ArrayList<>(bindings.size() + 2);
        old.addAll(bindings); bindings.clear(); mailboxes.clear(); mailboxSnapshot = EMPTY_MAILBOXES;
        View previous = view; WindowSession parent = session; view = null; session = null;
        errors = null;
        if (previous != null) old.add(() -> previous.removeOnAttachStateChangeListener(attachment));
        if (ownsResources) old.add(resources);
        if (parent != null) parent.released(previous, this);
        Cleanup.closeAll(old);
    }
    void fail(Throwable failure) { fail(failure, errors); }
    void fail(Throwable failure, ErrorSink fallback) {
        ErrorSink reporter = errors != null ? errors : fallback;
        try { close(); } catch (Throwable cleanup) { failure = Cleanup.combine(failure, cleanup); }
        try { if (reporter != null) reporter.onError(failure); }
        catch (Throwable logging) { failure = Cleanup.combine(failure, logging); }
        Cleanup.rethrowFatal(failure);
    }

    private static boolean containsIdentity(List<?> list, Object target) {
        for (int i = 0, size = list.size(); i < size; i++) {
            if (list.get(i) == target) return true;
        }
        return false;
    }

    private static boolean removeIdentity(List<?> list, Object target) {
        for (int i = 0, size = list.size(); i < size; i++) {
            if (list.get(i) == target) {
                list.remove(i);
                return true;
            }
        }
        return false;
    }
}
