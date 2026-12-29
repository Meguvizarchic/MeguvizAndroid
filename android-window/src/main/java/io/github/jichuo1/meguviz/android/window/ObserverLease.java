// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.window;

import java.util.Objects;

/** Tracks the actual tree carrying one listener, including attach-time observer merging. */
final class ObserverLease<T> implements AutoCloseable {
    interface Access<T> { boolean alive(T tree); void add(T tree); void remove(T tree); }
    private Access<T> access;
    private T installed;
    ObserverLease(Access<T> access) { this.access = Objects.requireNonNull(access); }
    boolean isClosed() { return access == null; }
    void attach(T current) {
        if (access == null) throw new IllegalStateException("Observer lease closed: attach() was refused because the lease was already released. Take a new lease.");
        if (current == null) { detach(); return; }
        if (current == installed) return;
        T previous = installed; installed = null;
        if (previous != null) {
            if (access.alive(previous)) access.remove(previous);
            else if (access.alive(current)) access.remove(current); // Old floating observer merged into this tree.
        }
        if (access.alive(current)) { access.add(current); installed = current; }
    }
    void detach() {
        T previous = installed; installed = null;
        if (previous != null && access.alive(previous)) access.remove(previous);
    }
    @Override public void close() {
        if (access == null) return;
        try { detach(); } finally { access = null; }
    }
}
