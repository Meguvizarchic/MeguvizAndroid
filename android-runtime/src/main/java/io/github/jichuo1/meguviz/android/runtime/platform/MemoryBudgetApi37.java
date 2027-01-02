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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;

/** API 37.2 isolation; the public factory checks the complete minor version before loading this class. */
@TargetApi(37)
@SuppressLint("NewApi")
final class MemoryBudgetApi37 extends MemoryBudgetObserver {
    static final int MODE_PROCESS = 0;
    static final int MODE_PACKAGE = 1;
    static final int MODE_AUTO = 2;

    private static final Subscriber[] EMPTY_SUBSCRIBERS = new Subscriber[0];
    private static final Object HUBS_LOCK = new Object();
    private static final List<HubSlot> HUBS = new ArrayList<>(2);

    private final MemoryBudgetManager manager;
    private final Handler handler;
    private final Relay listener;
    private final boolean processRegistered;
    private final boolean packageRegistered;
    private final HubSlot processHub;
    private final Subscriber processSub;
    private final HubSlot packageHub;
    private final Subscriber packageSub;
    private final SharedLooperLease sharedLease;
    private final AtomicBoolean closed = new AtomicBoolean();

    private static final class Subscriber {
        volatile LongConsumer callback;

        Subscriber(LongConsumer callback) { this.callback = callback; }
    }

    @TargetApi(37)
    private static final class HubSlot {
        final MemoryBudgetManager manager;
        final boolean packageScope;
        final Looper looper;
        final Handler handler;
        final Relay relay;
        volatile Subscriber[] subscribers;
        boolean closed;

        HubSlot(MemoryBudgetManager manager, boolean packageScope, Looper looper, Handler handler, Subscriber initial) {
            this.manager = manager;
            this.packageScope = packageScope;
            this.looper = looper;
            this.handler = handler;
            this.relay = new Relay(this);
            this.subscribers = new Subscriber[] { initial };
        }

        void add(Subscriber subscriber) {
            Subscriber[] current = subscribers;
            Subscriber[] next = new Subscriber[current.length + 1];
            System.arraycopy(current, 0, next, 0, current.length);
            next[current.length] = subscriber;
            subscribers = next;
        }

        boolean remove(Subscriber subscriber) {
            Subscriber[] current = subscribers;
            int len = current.length;
            int index = -1;
            for (int i = 0; i < len; i++) {
                if (current[i] == subscriber) {
                    index = i;
                    break;
                }
            }
            if (index < 0) return len == 0;
            if (len == 1) {
                subscribers = EMPTY_SUBSCRIBERS;
                return true;
            }
            Subscriber[] next = new Subscriber[len - 1];
            if (index > 0) System.arraycopy(current, 0, next, 0, index);
            if (index < len - 1) System.arraycopy(current, index + 1, next, index, len - 1 - index);
            subscribers = next;
            return false;
        }

        void dispatch(long budgetBytes) {
            Subscriber[] snapshot = subscribers;
            Throwable first = null;
            for (int i = 0; i < snapshot.length; i++) {
                LongConsumer target = snapshot[i].callback;
                if (target == null) continue;
                try {
                    target.accept(budgetBytes);
                } catch (Throwable failure) {
                    if (isFatal(failure)) {
                        if (first != null && failure != first && failure.getSuppressed().length < 8) {
                            failure.addSuppressed(first);
                        }
                        rethrow(failure);
                    }
                    first = combineFailure(first, failure);
                }
            }
            if (first != null) rethrow(first);
        }
    }

    /** Static relay so system/Binder retention of the listener never pins hub, observer, or caller closures after close. */
    @TargetApi(37)
    private static final class Relay implements MemoryBudgetManager.OnOverBudgetListener {
        private volatile HubSlot hub;
        private volatile LongConsumer callback;

        Relay(LongConsumer callback) { this.callback = callback; }

        Relay(HubSlot hub) { this.hub = hub; }

        void detach() {
            hub = null;
            callback = null;
        }

        @Override public void onOverBudget(long budgetBytes) {
            HubSlot activeHub = hub;
            if (activeHub != null) {
                activeHub.dispatch(budgetBytes);
                return;
            }
            LongConsumer target = callback;
            if (target != null) target.accept(budgetBytes);
        }
    }

    private MemoryBudgetApi37(MemoryBudgetManager manager, Looper looper, LongConsumer callback,
                              boolean registerProcess, boolean registerPackage) {
        super(looper);
        this.manager = manager;
        this.handler = looper != null ? new Handler(looper) : null;
        this.listener = new Relay(callback);
        this.processHub = null;
        this.processSub = null;
        this.packageHub = null;
        this.packageSub = null;
        this.sharedLease = null;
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

    private MemoryBudgetApi37(MemoryBudgetManager manager, Looper looper, SharedLooperLease sharedLease,
                              HubSlot processHub, Subscriber processSub,
                              HubSlot packageHub, Subscriber packageSub) {
        super(looper);
        this.manager = manager;
        this.handler = null;
        this.listener = null;
        this.processRegistered = processHub != null;
        this.packageRegistered = packageHub != null;
        this.processHub = processHub;
        this.processSub = processSub;
        this.packageHub = packageHub;
        this.packageSub = packageSub;
        this.sharedLease = sharedLease;
    }

    private static MemoryBudgetManager lookupManager(Context context) {
        Context app = context.getApplicationContext();
        Context lookup = app != null ? app : context;
        return lookup.getSystemService(MemoryBudgetManager.class);
    }

    static MemoryBudgetApi37 observe(Context context, Looper looper, LongConsumer callback, boolean packageScope) {
        MemoryBudgetManager manager = lookupManager(context);
        if (manager == null) return null;
        return observeOnLooper(manager, looper, null, callback, !packageScope, packageScope);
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
        SharedLooperLease lease = MemoryBudgetObserver.acquireSharedLooper();
        try {
            return observeOnLooper(manager, lease.looper, lease, callback, registerProcess, registerPackage);
        } catch (Throwable failure) {
            MemoryBudgetObserver.releaseSharedLooper(lease);
            throw failure;
        }
    }

    private static MemoryBudgetApi37 observeOnLooper(MemoryBudgetManager manager, Looper looper,
                                                     SharedLooperLease sharedLease, LongConsumer callback,
                                                     boolean registerProcess, boolean registerPackage) {
        Handler cachedHandler = sharedLease != null ? sharedLease.handler : null;
        HubSlot procHub = null;
        Subscriber procSub = null;
        HubSlot pkgHub = null;
        Subscriber pkgSub = null;
        try {
            if (registerProcess) {
                procSub = new Subscriber(callback);
                procHub = subscribe(manager, false, looper, cachedHandler, procSub);
            }
            if (registerPackage) {
                pkgSub = new Subscriber(callback);
                pkgHub = subscribe(manager, true, looper, cachedHandler, pkgSub);
            }
            return new MemoryBudgetApi37(manager, looper, sharedLease, procHub, procSub, pkgHub, pkgSub);
        } catch (Throwable failure) {
            if (procHub != null) {
                try { unsubscribe(procHub, procSub); }
                catch (Throwable cleanup) { failure = combineFailure(failure, cleanup); }
            }
            if (pkgHub != null) {
                try { unsubscribe(pkgHub, pkgSub); }
                catch (Throwable cleanup) { failure = combineFailure(failure, cleanup); }
            }
            rethrow(failure);
            throw new IllegalStateException("Memory budget subscription failed", failure);
        }
    }

    private static HubSlot findActiveHubLocked(MemoryBudgetManager manager, boolean packageScope, Looper looper) {
        for (int i = 0, size = HUBS.size(); i < size; i++) {
            HubSlot slot = HUBS.get(i);
            if (!slot.closed && slot.manager == manager && slot.packageScope == packageScope && slot.looper == looper) {
                return slot;
            }
        }
        return null;
    }

    private static HubSlot subscribe(MemoryBudgetManager manager, boolean packageScope, Looper looper,
                                     Handler cachedHandler, Subscriber subscriber) {
        synchronized (HUBS_LOCK) {
            HubSlot existing = findActiveHubLocked(manager, packageScope, looper);
            if (existing != null) {
                existing.add(subscriber);
                return existing;
            }
        }
        Handler slotHandler = cachedHandler != null ? cachedHandler : new Handler(looper);
        HubSlot candidate = new HubSlot(manager, packageScope, looper, slotHandler, subscriber);
        try {
            if (packageScope) manager.registerPackageOverBudgetListener(looper, candidate.relay);
            else manager.registerProcessOverBudgetListener(looper, candidate.relay);
        } catch (Throwable failure) {
            candidate.relay.detach();
            throw failure;
        }
        HubSlot installed;
        boolean lostRace = false;
        synchronized (HUBS_LOCK) {
            HubSlot existing = findActiveHubLocked(manager, packageScope, looper);
            if (existing != null) {
                existing.add(subscriber);
                installed = existing;
                lostRace = true;
            } else {
                HUBS.add(candidate);
                installed = candidate;
            }
        }
        if (lostRace) {
            candidate.relay.detach();
            scheduleUnregister(manager, slotHandler, looper, candidate.relay, !packageScope, packageScope);
        }
        return installed;
    }

    private static void unsubscribe(HubSlot slot, Subscriber subscriber) {
        subscriber.callback = null;
        boolean shouldUnregister = false;
        synchronized (HUBS_LOCK) {
            boolean empty = slot.remove(subscriber);
            if (empty && !slot.closed) {
                slot.closed = true;
                for (int i = 0, size = HUBS.size(); i < size; i++) {
                    if (HUBS.get(i) == slot) {
                        HUBS.remove(i);
                        break;
                    }
                }
                shouldUnregister = true;
            }
        }
        if (shouldUnregister) {
            slot.relay.detach();
            scheduleUnregister(slot.manager, slot.handler, slot.looper, slot.relay,
                    !slot.packageScope, slot.packageScope);
        }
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

    private static void scheduleUnregister(MemoryBudgetManager manager, Handler handler, Looper targetLooper,
                                           Relay listener, boolean processRegistered, boolean packageRegistered) {
        scheduleUnregister(manager, handler, targetLooper, listener, processRegistered, packageRegistered, null);
    }

    static void scheduleUnregister(MemoryBudgetManager manager, Handler handler, Looper targetLooper,
                                   Relay listener, boolean processRegistered, boolean packageRegistered,
                                   java.util.function.Consumer<Boolean> unregisterHook) {
        if (!processRegistered && !packageRegistered) return;
        boolean onOwner = Looper.myLooper() == targetLooper;
        Thread ownerThread = targetLooper.getThread();
        boolean ownerDead = !onOwner && (ownerThread == null || !ownerThread.isAlive());
        if (onOwner || ownerDead) {
            if (processRegistered) runUnregister(manager, listener, false, unregisterHook);
            if (packageRegistered) runUnregister(manager, listener, true, unregisterHook);
            return;
        }
        try {
            Handler target = handler != null ? handler : new Handler(targetLooper);
            boolean posted = target.post(
                    new UnregisterTask(manager, listener, processRegistered, packageRegistered));
            // A quitting Looper rejects posts while its thread is still alive; unregister immediately.
            if (!posted) {
                if (processRegistered) runUnregister(manager, listener, false, unregisterHook);
                if (packageRegistered) runUnregister(manager, listener, true, unregisterHook);
            }
        } catch (Throwable failure) {
            rethrowFatal(failure);
            if (processRegistered) runUnregister(manager, listener, false, unregisterHook);
            if (packageRegistered) runUnregister(manager, listener, true, unregisterHook);
        }
    }

    private static void runUnregister(MemoryBudgetManager manager, Relay relay, boolean packageScope,
                                      java.util.function.Consumer<Boolean> unregisterHook) {
        if (unregisterHook != null) unregisterHook.accept(packageScope);
        else safeUnregister(manager, relay, packageScope);
    }

    private static boolean isFatal(Throwable failure) {
        return failure instanceof VirtualMachineError
                || failure instanceof ThreadDeath
                || failure instanceof LinkageError;
    }

    private static void rethrowFatal(Throwable failure) {
        if (failure instanceof VirtualMachineError) throw (VirtualMachineError) failure;
        if (failure instanceof ThreadDeath) throw (ThreadDeath) failure;
        if (failure instanceof LinkageError) throw (LinkageError) failure;
    }

    private static Throwable combineFailure(Throwable first, Throwable next) {
        if (first == null) return next;
        if (next == null || first == next) return first;
        if (isFatal(next) && !isFatal(first)) {
            if (next.getSuppressed().length < 8) next.addSuppressed(first);
            return next;
        }
        if (first.getSuppressed().length < 8) first.addSuppressed(next);
        return first;
    }

    private static void rethrow(Throwable failure) {
        if (failure instanceof Error) throw (Error) failure;
        if (failure instanceof RuntimeException) throw (RuntimeException) failure;
        throw new IllegalStateException("Memory budget callback failed", failure);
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
        if (listener != null) {
            listener.detach();
            scheduleUnregister(manager, handler, looper(), listener, processRegistered, packageRegistered);
            return;
        }
        // Detach both domains synchronously before unregistering either.
        if (processSub != null) processSub.callback = null;
        if (packageSub != null) packageSub.callback = null;
        Throwable first = null;
        try {
            if (processHub != null) {
                try { unsubscribe(processHub, processSub); }
                catch (Throwable failure) { first = combineFailure(first, failure); }
            }
            if (packageHub != null) {
                try { unsubscribe(packageHub, packageSub); }
                catch (Throwable failure) { first = combineFailure(first, failure); }
            }
        } finally {
            if (sharedLease != null) {
                try { MemoryBudgetObserver.releaseSharedLooper(sharedLease); }
                catch (Throwable failure) { first = combineFailure(first, failure); }
            }
        }
        if (first != null) rethrow(first);
    }
}
