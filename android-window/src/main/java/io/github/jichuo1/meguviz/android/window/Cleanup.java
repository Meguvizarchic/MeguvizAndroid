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
    static void closeAll(List<? extends AutoCloseable> owned) {
        Throwable first = null;
        for (AutoCloseable item : owned) {
            try { item.close(); }
            catch (Throwable failure) {
                if (first == null) first = failure;
                else if (first != failure) {
                    if (failure instanceof VirtualMachineError || failure instanceof ThreadDeath || failure instanceof LinkageError) {
                        failure.addSuppressed(first); first = failure;
                    } else first.addSuppressed(failure);
                }
            }
        }
        if (first instanceof Error) throw (Error) first;
        if (first instanceof RuntimeException) throw (RuntimeException) first;
        if (first != null) throw new IllegalStateException("Owned cleanup failed", first);
    }
}
