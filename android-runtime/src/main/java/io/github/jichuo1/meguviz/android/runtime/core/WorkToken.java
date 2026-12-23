// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.core;

/** Immutable lease token; validate only immediately before an owner-thread commit. */
public final class WorkToken {
    final LifecycleScope scope;
    final BindingLease lease;
    final int dependencies;
    final EpochDomain.Stamp attach;
    final EpochDomain.Stamp binding;
    final EpochDomain[] extraDomains;
    final EpochDomain.Stamp[] extraStamps;

    WorkToken(LifecycleScope scope, BindingLease lease, int dependencies,
              EpochDomain.Stamp attach, EpochDomain.Stamp binding,
              EpochDomain[] extraDomains, EpochDomain.Stamp[] extraStamps) {
        this.scope = scope;
        this.lease = lease;
        this.dependencies = dependencies;
        this.attach = attach;
        this.binding = binding;
        this.extraDomains = extraDomains;
        this.extraStamps = extraStamps;
    }

    public boolean isCurrent() { return scope.isCurrent(this); }
    public boolean canCommit() { return scope.isActive() && isCurrent(); }
}
