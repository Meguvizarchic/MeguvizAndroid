// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.core;

/** The owning thread's non-blocking, removable event entry point. */
public interface OwnerDispatcher {
    boolean isOwnerThread();
    boolean post(Runnable callback);
    void remove(Runnable callback);

    default void checkOwner() {
        if (!isOwnerThread()) throw new IllegalStateException("Operation requires the owner thread, got: " + Thread.currentThread().getName());
    }
}
