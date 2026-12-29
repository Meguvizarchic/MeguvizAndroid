// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.platform;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.MemoryBudgetManager;
import android.content.Context;
import android.os.Looper;
import java.util.function.LongConsumer;

/** API 37.2 isolation; the public factory checks the complete minor version before loading this class. */
@TargetApi(37)
@SuppressLint("NewApi")
final class MemoryBudgetApi37 extends MemoryBudgetObserver {
    private final MemoryBudgetManager manager;
    private final Relay listener;
    private final boolean packageScope;
    private volatile boolean closed;

    /** Static relay so system/Binder retention of the listener never pins observer or caller closures after close. */
    @TargetApi(37)
    private static final class Relay implements MemoryBudgetManager.OnOverBudgetListener {
        private volatile LongConsumer callback;

        Relay(LongConsumer callback) { this.callback = callback; }

        void detach() { callback = null; }

        @Override public void onOverBudget(long budgetBytes) {
            LongConsumer target = callback;
            if (target != null) target.accept(budgetBytes);
        }
    }

    private MemoryBudgetApi37(MemoryBudgetManager manager, Looper looper, LongConsumer callback, boolean packageScope) {
        super(looper);
        this.manager = manager;
        this.packageScope = packageScope;
        this.listener = new Relay(callback);
        try {
            if (packageScope) manager.registerPackageOverBudgetListener(looper, listener);
            else manager.registerProcessOverBudgetListener(looper, listener);
        } catch (Throwable failure) {
            listener.detach();
            throw failure;
        }
    }

    static MemoryBudgetApi37 observe(Context context, Looper looper, LongConsumer callback, boolean packageScope) {
        Context app = context.getApplicationContext();
        Context lookup = app != null ? app : context;
        MemoryBudgetManager manager = lookup.getSystemService(MemoryBudgetManager.class);
        if (manager == null) return null;
        return new MemoryBudgetApi37(manager, looper, callback, packageScope);
    }

    @Override public Snapshot snapshot() {
        checkOwner();
        if (closed) throw new IllegalStateException("Observer is closed");
        return new Snapshot(manager.getProcessBudgetBytes(), manager.getProcessCurrentUsageBytes(),
            manager.getPackageBudgetBytes(), manager.getPackageCurrentUsageBytes());
    }

    @Override public void close() {
        checkOwner();
        if (closed) return;
        closed = true;
        listener.detach();
        if (packageScope) manager.unregisterPackageOverBudgetListener(listener);
        else manager.unregisterProcessOverBudgetListener(listener);
    }
}
