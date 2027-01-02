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

    private volatile Looper looper;
    private volatile Handler handler;

    public MainThreadDispatcher() {
        this.looper = null;
        this.handler = null;
    }

    private MainThreadDispatcher(Looper looper) {
        this.looper = Objects.requireNonNull(looper, "Main Looper unavailable");
        this.handler = new Handler(this.looper);
    }

    private Looper requireLooper() {
        Looper current = looper;
        if (current != null) return current;
        synchronized (this) {
            current = looper;
            if (current == null) {
                current = Objects.requireNonNull(Looper.getMainLooper(), "Main Looper unavailable");
                looper = current;
            }
            return current;
        }
    }

    private Handler requireHandler() {
        Handler current = handler;
        if (current != null) return current;
        synchronized (this) {
            current = handler;
            if (current == null) {
                current = new Handler(requireLooper());
                handler = current;
            }
            return current;
        }
    }

    /**
     * Returns a process-shared dispatcher bound to the current main {@link Looper}, avoiding
     * redundant {@link Handler} allocations across independent owners.
     */
    public static MainThreadDispatcher shared() {
        Looper main = Looper.getMainLooper();
        MainThreadDispatcher current = sharedInstance;
        if (current != null && current.looper == main) return current;
        synchronized (MainThreadDispatcher.class) {
            current = sharedInstance;
            if (current != null && current.looper == main) return current;
            MainThreadDispatcher created = new MainThreadDispatcher(main);
            sharedInstance = created;
            return created;
        }
    }

    /** Runs {@code callback} inline on the main thread, or posts it when invoked from another thread. */
    public void dispatch(Runnable callback) {
        Objects.requireNonNull(callback, "callback");
        if (isOwnerThread()) {
            callback.run();
        } else if (!requireHandler().post(callback)) {
            throw new IllegalStateException("Main Handler rejected callback");
        }
    }

    @Override public boolean isOwnerThread() { return requireLooper().isCurrentThread(); }
    @Override public boolean post(Runnable callback) { return requireHandler().post(Objects.requireNonNull(callback, "callback")); }
    @Override public void remove(Runnable callback) {
        if (callback == null) return;
        Handler current = handler;
        if (current != null) current.removeCallbacks(callback);
    }
}
