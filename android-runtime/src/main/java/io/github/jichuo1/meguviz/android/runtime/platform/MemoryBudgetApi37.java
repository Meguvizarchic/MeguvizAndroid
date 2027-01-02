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
import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;

/** API 37.2 isolation; the public factory checks the complete minor version before loading this class. */
@TargetApi(37)
@SuppressLint("NewApi")
final class MemoryBudgetApi37 extends MemoryBudgetObserver {
    static final int MODE_PROCESS = 0;
    static final int MODE_PACKAGE = 1;
    static final int MODE_AUTO = 2;

    private final MemoryBudgetManager manager;
    private final Relay listener;
    private final boolean processRegistered;
    private final boolean packageRegistered;
    private final AtomicBoolean closed = new AtomicBoolean();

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

    private MemoryBudgetApi37(MemoryBudgetManager manager, Looper looper, LongConsumer callback,
                              boolean registerProcess, boolean registerPackage) {
        super(looper);
        this.manager = manager;
        this.listener = new Relay(callback);
        boolean procDone = false;
        boolean pkgDone = false;
        try {
            if (registerProcess) {
                manager.registerProcessOverBudgetListener(looper, listener);
                procDone = true;
            }
            if (registerPackage) {
                manager.registerPackageOverBudgetListener(looper, listener);
                pkgDone = true;
            }
        } catch (Throwable failure) {
            listener.detach();
            if (procDone) safeUnregister(manager, listener, false);
            if (pkgDone) safeUnregister(manager, listener, true);
            throw failure;
        }
        this.processRegistered = procDone;
        this.packageRegistered = pkgDone;
    }

    private static MemoryBudgetManager lookupManager(Context context) {
        Context app = context.getApplicationContext();
        Context lookup = app != null ? app : context;
        return lookup.getSystemService(MemoryBudgetManager.class);
    }

    static MemoryBudgetApi37 observe(Context context, Looper looper, LongConsumer callback, boolean packageScope) {
        MemoryBudgetManager manager = lookupManager(context);
        if (manager == null) return null;
        return new MemoryBudgetApi37(manager, looper, callback, !packageScope, packageScope);
    }

    static MemoryBudgetObserver observeShared(Context context, LongConsumer callback, int mode) {
        MemoryBudgetManager manager = lookupManager(context);
        if (manager == null) return null;
        boolean registerProcess;
        boolean registerPackage;
        if (mode == MODE_AUTO) {
            registerProcess = hasBudget(manager, false);
            registerPackage = hasBudget(manager, true);
            if (!registerProcess && !registerPackage) return null;
        } else {
            registerProcess = mode == MODE_PROCESS;
            registerPackage = mode == MODE_PACKAGE;
        }
        Looper looper = MemoryBudgetObserver.sharedObserverLooper();
        return new MemoryBudgetApi37(manager, looper, callback, registerProcess, registerPackage);
    }

    private static boolean hasBudget(MemoryBudgetManager manager, boolean packageScope) {
        try {
            return (packageScope ? manager.getPackageBudgetBytes() : manager.getProcessBudgetBytes()) != -1L;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static void safeUnregister(MemoryBudgetManager manager, Relay relay, boolean packageScope) {
        try {
            if (packageScope) manager.unregisterPackageOverBudgetListener(relay);
            else manager.unregisterProcessOverBudgetListener(relay);
        } catch (Throwable failure) {
            rethrowFatal(failure);
        }
    }

    private static void rethrowFatal(Throwable failure) {
        if (failure instanceof VirtualMachineError) throw (VirtualMachineError) failure;
        if (failure instanceof ThreadDeath) throw (ThreadDeath) failure;
        if (failure instanceof LinkageError) throw (LinkageError) failure;
    }

    @Override public Snapshot snapshot() {
        checkOwner();
        if (closed.get()) throw new IllegalStateException("Observer is closed");
        return new Snapshot(manager.getProcessBudgetBytes(), manager.getProcessCurrentUsageBytes(),
            manager.getPackageBudgetBytes(), manager.getPackageCurrentUsageBytes());
    }

    @TargetApi(37)
    private static final class UnregisterTask implements Runnable {
        private final MemoryBudgetManager manager;
        private final Relay listener;
        private final boolean processRegistered;
        private final boolean packageRegistered;

        UnregisterTask(MemoryBudgetManager manager, Relay listener,
                       boolean processRegistered, boolean packageRegistered) {
            this.manager = manager;
            this.listener = listener;
            this.processRegistered = processRegistered;
            this.packageRegistered = packageRegistered;
        }

        @Override public void run() {
            if (processRegistered) safeUnregister(manager, listener, false);
            if (packageRegistered) safeUnregister(manager, listener, true);
        }
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        listener.detach();
        Looper targetLooper = looper();
        boolean onOwner = Looper.myLooper() == targetLooper;
        Thread ownerThread = targetLooper.getThread();
        boolean ownerDead = !onOwner && (ownerThread == null || !ownerThread.isAlive());
        if (onOwner || ownerDead) {
            if (processRegistered) safeUnregister(manager, listener, false);
            if (packageRegistered) safeUnregister(manager, listener, true);
            return;
        }
        try {
            boolean posted = new Handler(targetLooper).post(
                    new UnregisterTask(manager, listener, processRegistered, packageRegistered));
            if (!posted) {
                Thread rechecked = targetLooper.getThread();
                if (rechecked == null || !rechecked.isAlive()) {
                    if (processRegistered) safeUnregister(manager, listener, false);
                    if (packageRegistered) safeUnregister(manager, listener, true);
                }
            }
        } catch (Throwable failure) {
            rethrowFatal(failure);
            Thread rechecked = targetLooper.getThread();
            if (rechecked == null || !rechecked.isAlive()) {
                if (processRegistered) safeUnregister(manager, listener, false);
                if (packageRegistered) safeUnregister(manager, listener, true);
            }
        }
    }
}
