// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.platform;

import android.os.Handler;
import android.os.Looper;
import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher;
import java.util.Objects;

/** A normal synchronous main Handler; it does not bypass traversal barriers. */
public final class MainThreadDispatcher implements OwnerDispatcher {
    private static volatile MainThreadDispatcher sharedInstance;

    private final Looper looper;
    private final Handler handler;

    public MainThreadDispatcher() {
        this(Looper.getMainLooper());
    }

    private MainThreadDispatcher(Looper looper) {
        this.looper = Objects.requireNonNull(looper, "Main Looper unavailable");
        this.handler = new Handler(this.looper);
    }

    /**
     * Returns a process-shared dispatcher bound to the current main {@link Looper}, avoiding
     * redundant {@link Handler} allocations across independent owners.
     */
    public static MainThreadDispatcher shared() {
        Looper main = Looper.getMainLooper();
        MainThreadDispatcher current = sharedInstance;
        if (current != null && current.looper == main) return current;
        MainThreadDispatcher created = new MainThreadDispatcher(main);
        sharedInstance = created;
        return created;
    }

    @Override public boolean isOwnerThread() { return looper.isCurrentThread(); }
    @Override public boolean post(Runnable callback) { return handler.post(Objects.requireNonNull(callback)); }
    @Override public void remove(Runnable callback) {
        if (callback == null) return;
        handler.removeCallbacks(callback);
    }
}
