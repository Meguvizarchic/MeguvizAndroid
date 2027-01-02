// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.core;

import java.util.Objects;

/** An owner-thread registration. The release closure is cleared before it is invoked. */
public final class Registration implements AutoCloseable {
    private final OwnerDispatcher owner;
    private Runnable release;
    /** Owning scope; kept named {@code ownerRelease} for ownership-cleanup contract tests. */
    private LifecycleScope ownerRelease;
    Registration previousLink;
    Registration nextLink;

    public Registration(OwnerDispatcher owner, Runnable release) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.release = Objects.requireNonNull(release, "release");
        owner.checkOwner();
    }

    public boolean isClosed() { owner.checkOwner(); return release == null; }

    void ownedBy(LifecycleScope scope) {
        owner.checkOwner();
        if (release == null) throw new IllegalStateException("Registration closed: it was already released, so it cannot be handed to an owner. Register again to get a new one.");
        if (ownerRelease != null) throw new IllegalStateException("Registration already has an owner");
        ownerRelease = Objects.requireNonNull(scope, "scope");
    }

    void detachFromOwner() {
        ownerRelease = null;
        previousLink = null;
        nextLink = null;
    }

    boolean isOwnedBy(LifecycleScope scope) {
        return ownerRelease == scope;
    }

    @Override public void close() {
        owner.checkOwner();
        Runnable callback = release;
        if (callback == null) return;
        release = null;
        LifecycleScope scope = ownerRelease;
        if (scope != null) scope.unlink(this);
        Throwable first = null;
        try { callback.run(); } catch (Throwable failure) { first = failure; }
        if (first != null) {
            Failures.rethrowFatal(first);
            if (first instanceof Error) throw (Error) first;
            if (first instanceof RuntimeException) throw (RuntimeException) first;
            throw new IllegalStateException("Registration cleanup failed", first);
        }
    }
}
