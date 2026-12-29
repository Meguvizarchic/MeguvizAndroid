// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.lifecycle;

import androidx.annotation.NonNull;
import io.github.jichuo1.meguviz.android.window.WindowSession;
import java.util.Objects;

/**
 * Manual lifecycle bridge for dialogs, popup windows, or non-AndroidX hosts without a
 * {@link androidx.lifecycle.LifecycleOwner}. Callers forward real host callbacks on the session's
 * owner thread; forwarding after the session has begun closing is a safe no-op.
 */
public final class ManualWindowOwner implements AutoCloseable {
    private final WindowSession session;
    public ManualWindowOwner(@NonNull WindowSession session) { this.session = Objects.requireNonNull(session); }
    /** Marks the wrapped session started on the owner thread; no-op once close has been requested. */
    public void onStart() {
        session.dispatcher().checkOwner();
        if (!session.lifecycle().admissionClosed()) session.setStarted(true);
    }
    /** Marks the wrapped session stopped on the owner thread; no-op once close has been requested. */
    public void onStop() {
        session.dispatcher().checkOwner();
        if (!session.lifecycle().admissionClosed()) session.setStarted(false);
    }
    /** Updates window visibility on the owner thread; no-op once close has been requested. */
    public void onVisibilityChanged(boolean visible) {
        session.dispatcher().checkOwner();
        if (!session.lifecycle().admissionClosed()) session.setVisible(visible);
    }
    /** Closes the wrapped session idempotently on the owner thread when the host window dismisses. */
    public void onDismiss() { close(); }
    /** Closes the wrapped session idempotently on the owner thread. */
    @Override public void close() { session.close(); }
}
