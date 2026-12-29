// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.lifecycle;

import io.github.jichuo1.meguviz.android.window.WindowSession;
import java.util.Objects;

/** For dialogs or embedded hosts without an AndroidX owner; callers forward their real events. */
public final class ManualWindowOwner implements AutoCloseable {
    private final WindowSession session;
    public ManualWindowOwner(WindowSession session) { this.session = Objects.requireNonNull(session); }
    public void onStart() {
        session.dispatcher().checkOwner();
        if (!session.lifecycle().admissionClosed()) session.setStarted(true);
    }
    public void onStop() {
        session.dispatcher().checkOwner();
        if (!session.lifecycle().admissionClosed()) session.setStarted(false);
    }
    public void onVisibilityChanged(boolean visible) {
        session.dispatcher().checkOwner();
        if (!session.lifecycle().admissionClosed()) session.setVisible(visible);
    }
    public void onDismiss() { close(); }
    @Override public void close() { session.close(); }
}
