// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.core;

/** A short lived token owner. Closing it invalidates every token issued by it. */
public final class BindingLease implements AutoCloseable {
    private static final EpochDomain[] EMPTY_DOMAINS = new EpochDomain[0];
    private static final EpochDomain.Stamp[] EMPTY_STAMPS = new EpochDomain.Stamp[0];

    private final LifecycleScope scope;
    private final WorkToken token;
    private boolean closed;
    private Runnable closeListener;
    private Runnable ownerCloseListener;

    BindingLease(LifecycleScope scope, int dependencies, EpochDomain... extra) {
        this.scope = scope;
        EpochDomain[] domains;
        EpochDomain.Stamp[] stamps;
        java.util.Objects.requireNonNull(extra, "extraDomains");
        if (extra.length == 0) {
            domains = EMPTY_DOMAINS;
            stamps = EMPTY_STAMPS;
        } else {
            domains = extra.clone();
            stamps = new EpochDomain.Stamp[domains.length];
            OwnerDispatcher owner = scope.dispatcher();
            for (int i = 0; i < domains.length; i++) {
                EpochDomain domain = domains[i];
                if (domain == null) throw new NullPointerException("extraDomain[" + i + "]");
                if (domain.owner() != owner) {
                    throw new IllegalArgumentException("extraDomain[" + i + "] must use the same OwnerDispatcher as this LifecycleScope");
                }
                stamps[i] = domain.stamp();
            }
        }
        EpochDomain.Stamp attach = (dependencies & LifecycleScope.ATTACH) != 0 ? scope.attachStamp() : null;
        EpochDomain.Stamp binding = (dependencies & LifecycleScope.BINDING) != 0 ? scope.bindingStamp() : null;
        token = new WorkToken(scope, this, dependencies, attach, binding, domains, stamps);
    }

    public WorkToken token() { return token; }
    public boolean isClosed() { scope.dispatcher().checkOwner(); return closed; }
    boolean closedUnchecked() { return closed; }
    public void onClose(Runnable listener) {
        scope.dispatcher().checkOwner();
        if (closed) throw new IllegalStateException("Binding lease closed: onClose() was refused because the lease is already closed. Check isClosed() first, or register the listener before the lease can close.");
        if (closeListener != null) throw new IllegalStateException("Binding lease already has a close owner");
        closeListener = java.util.Objects.requireNonNull(listener, "listener");
    }
    /** Registers a single owner-level teardown listener independent of the public {@link #onClose(Runnable)} slot. */
    public void setOwnerCloseListener(Runnable listener) {
        scope.dispatcher().checkOwner();
        if (closed) throw new IllegalStateException("Binding lease closed: setOwnerCloseListener() was refused because the lease is already closed.");
        if (ownerCloseListener != null) throw new IllegalStateException("Binding lease already has an owner close listener");
        ownerCloseListener = java.util.Objects.requireNonNull(listener, "listener");
    }
    @Override public void close() {
        scope.dispatcher().checkOwner();
        if (closed) return;
        closed = true;
        Runnable ownerListener = ownerCloseListener; ownerCloseListener = null;
        Runnable listener = closeListener; closeListener = null;
        Throwable first = null;
        if (ownerListener != null) {
            try { ownerListener.run(); } catch (Throwable failure) { first = failure; }
        }
        if (listener != null) {
            try { listener.run(); } catch (Throwable failure) { first = Failures.combine(first, failure); }
        }
        if (first != null) {
            Failures.rethrowFatal(first);
            if (first instanceof Error) throw (Error) first;
            if (first instanceof RuntimeException) throw (RuntimeException) first;
            throw new IllegalStateException("Binding lease cleanup failed", first);
        }
    }
}
