// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.window;

import java.util.List;

final class Cleanup {
    private Cleanup() { }

    @SuppressWarnings("removal")
    static boolean isFatal(Throwable failure) {
        return failure instanceof VirtualMachineError
                || failure instanceof ThreadDeath
                || failure instanceof LinkageError;
    }

    static Throwable combine(Throwable first, Throwable next) {
        if (first == null) return next;
        if (next == null || first == next) return first;
        if (isFatal(next) && !isFatal(first)) {
            if (next.getSuppressed().length < 8) next.addSuppressed(first);
            return next;
        }
        if (first.getSuppressed().length < 8) first.addSuppressed(next);
        return first;
    }

    @SuppressWarnings("removal")
    static void rethrowFatal(Throwable failure) {
        if (failure instanceof VirtualMachineError) throw (VirtualMachineError) failure;
        if (failure instanceof ThreadDeath) throw (ThreadDeath) failure;
        if (failure instanceof LinkageError) throw (LinkageError) failure;
        for (Throwable suppressed : failure.getSuppressed()) {
            if (suppressed instanceof VirtualMachineError) throw (VirtualMachineError) suppressed;
            if (suppressed instanceof ThreadDeath) throw (ThreadDeath) suppressed;
            if (suppressed instanceof LinkageError) throw (LinkageError) suppressed;
        }
    }

    static void closeAll(List<? extends AutoCloseable> owned) {
        if (owned.isEmpty()) return;
        Throwable first = null;
        for (AutoCloseable item : owned) {
            try { item.close(); }
            catch (Throwable failure) { first = combine(first, failure); }
        }
        if (first != null) {
            rethrowFatal(first);
            if (first instanceof Error) throw (Error) first;
            if (first instanceof RuntimeException) throw (RuntimeException) first;
            throw new IllegalStateException("Owned cleanup failed", first);
        }
    }
}
