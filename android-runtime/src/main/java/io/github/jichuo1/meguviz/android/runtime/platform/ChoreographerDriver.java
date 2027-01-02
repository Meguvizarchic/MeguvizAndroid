// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.platform;

import android.os.Looper;
import android.view.Choreographer;
import io.github.jichuo1.meguviz.android.runtime.core.FrameDriver;
import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Objects;

/**
 * Per-{@link Looper} reference-counted {@link Choreographer.FrameCallback} hub, registering only
 * while dirty work exists and clearing all static references as soon as active clients reach zero.
 */
public final class ChoreographerDriver implements FrameDriver {
    interface Queue {
        void post(Choreographer.FrameCallback callback);
        void remove(Choreographer.FrameCallback callback);
    }

    private static final Object HUBS_LOCK = new Object();
    private static IdentityHashMap<Looper, FrameHub> hubs;

    private final OwnerDispatcher owner;
    private final Queue directQueue;
    private final Looper hubLooper;
    private final Choreographer hubChoreographer;
    private Pending directPending;
    /** Recycled callback slot after normal delivery; cancelled/failed requests are never pooled. */
    private Pending directSpare;
    private Callback callback;
    private FrameHub attachedHub;
    private boolean pending;
    private long requestGen;

    public ChoreographerDriver(OwnerDispatcher owner) {
        this.owner = Objects.requireNonNull(owner, "owner");
        owner.checkOwner();
        this.hubChoreographer = Choreographer.getInstance();
        this.hubLooper = Objects.requireNonNull(Looper.myLooper(), "Owner thread Looper unavailable");
        this.directQueue = null;
    }

    ChoreographerDriver(OwnerDispatcher owner, Queue queue) {
        this.owner = Objects.requireNonNull(owner, "owner");
        owner.checkOwner();
        this.directQueue = Objects.requireNonNull(queue, "queue");
        this.hubLooper = null;
        this.hubChoreographer = null;
    }

    private final class Pending implements Choreographer.FrameCallback {
        private Callback targetCallback;
        Pending(Callback targetCallback) { this.targetCallback = targetCallback; }
        @Override public void doFrame(long frameTimeNanos) {
            if (directPending != this) { targetCallback = null; return; }
            directPending = null;
            Callback target = targetCallback; targetCallback = null;
            if (target == null) return;
            try { target.onFrame(frameTimeNanos); }
            finally { if (directPending != this && directSpare == null) directSpare = this; }
        }
    }

    @Override public boolean request(Callback callback) {
        owner.checkOwner();
        Objects.requireNonNull(callback, "callback");
        if (directQueue != null) {
            return requestDirect(callback);
        }
        if (pending) {
            if (this.callback != callback) throw new IllegalStateException("Driver already owned by another scheduler");
            return true;
        }
        FrameHub hub = acquireHub(hubLooper, hubChoreographer);
        this.callback = callback;
        this.pending = true;
        this.requestGen++;
        this.attachedHub = hub;
        hub.requestClient(this);
        return true;
    }

    private boolean requestDirect(Callback callback) {
        if (directPending != null) {
            if (directPending.targetCallback != callback) throw new IllegalStateException("Driver already owned by another scheduler");
            return true;
        }
        Pending request = directSpare;
        if (request != null) {
            directSpare = null;
            request.targetCallback = callback;
        } else {
            request = new Pending(callback);
        }
        directPending = request;
        try { directQueue.post(request); }
        catch (RuntimeException | Error failure) {
            if (directPending == request) directPending = null;
            request.targetCallback = null;
            throw failure;
        }
        return true;
    }

    @Override public void remove(Callback callback) {
        owner.checkOwner();
        if (directQueue != null) {
            Pending request = directPending;
            if (request != null && request.targetCallback == callback) {
                directPending = null;
                request.targetCallback = null;
                directQueue.remove(request);
            }
            return;
        }
        if (pending && this.callback == callback) {
            FrameHub hub = attachedHub;
            attachedHub = null;
            if (hub != null) {
                hub.removeClient(this);
            } else {
                pending = false;
                this.callback = null;
            }
        }
    }

    private static FrameHub acquireHub(Looper looper, Choreographer choreographer) {
        synchronized (HUBS_LOCK) {
            if (hubs == null) hubs = new IdentityHashMap<>(2);
            FrameHub hub = hubs.get(looper);
            if (hub == null) {
                hub = new FrameHub(looper, choreographer);
                hubs.put(looper, hub);
            }
            return hub;
        }
    }

    private static void removeHub(Looper looper, FrameHub hub) {
        synchronized (HUBS_LOCK) {
            if (hubs != null && hubs.get(looper) == hub) {
                hubs.remove(looper);
                if (hubs.isEmpty()) hubs = null;
            }
        }
    }

    private static boolean isFatal(Throwable failure) {
        return failure instanceof VirtualMachineError
                || failure instanceof ThreadDeath
                || failure instanceof LinkageError;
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
        throw new IllegalStateException("Frame callback failed", failure);
    }

    private static final class FrameHub {
        private final Looper looper;
        private final Choreographer choreographer;
        private ChoreographerDriver singleClient;
        private ChoreographerDriver[] clients;
        private ChoreographerDriver[] snapshotBuffer;
        private long[] genSnapshotBuffer;
        private int activeCount;
        private boolean dispatching;
        private PlatformCallback currentCallback;
        private PlatformCallback spare;

        FrameHub(Looper looper, Choreographer choreographer) {
            this.looper = looper;
            this.choreographer = choreographer;
        }

        private final class PlatformCallback implements Choreographer.FrameCallback {
            boolean cancelled;
            @Override public void doFrame(long frameTimeNanos) {
                if (cancelled || currentCallback != this) return;
                currentCallback = null;
                onPlatformFrame(this, frameTimeNanos);
            }
        }

        private void addClient(ChoreographerDriver client) {
            if (activeCount == 0) {
                singleClient = client;
                activeCount = 1;
                return;
            }
            if (clients == null) {
                clients = new ChoreographerDriver[4];
                clients[0] = singleClient;
                singleClient = null;
            } else if (activeCount == 1 && singleClient != null) {
                clients[0] = singleClient;
                singleClient = null;
            } else if (activeCount == clients.length) {
                clients = Arrays.copyOf(clients, clients.length << 1);
            }
            clients[activeCount++] = client;
        }

        private void ensurePosted() {
            if (currentCallback != null || activeCount == 0) return;
            PlatformCallback cb = spare;
            if (cb != null) {
                spare = null;
                cb.cancelled = false;
            } else {
                cb = new PlatformCallback();
            }
            currentCallback = cb;
            try {
                choreographer.postFrameCallback(cb);
            } catch (RuntimeException | Error failure) {
                cb.cancelled = true;
                if (currentCallback == cb) currentCallback = null;
                throw failure;
            }
        }

        void requestClient(ChoreographerDriver client) {
            addClient(client);
            try {
                ensurePosted();
            } catch (RuntimeException | Error failure) {
                removeEntryOnly(client);
                client.pending = false;
                client.callback = null;
                client.attachedHub = null;
                releaseIfIdle();
                throw failure;
            }
        }

        private void removeEntryOnly(ChoreographerDriver client) {
            if (activeCount == 0) return;
            if (activeCount == 1) {
                if (singleClient == client) {
                    singleClient = null;
                    activeCount = 0;
                } else if (clients != null && clients[0] == client) {
                    clients[0] = null;
                    activeCount = 0;
                }
                return;
            }
            if (clients == null) return;
            for (int i = 0; i < activeCount; i++) {
                if (clients[i] == client) {
                    int moved = activeCount - i - 1;
                    if (moved > 0) System.arraycopy(clients, i + 1, clients, i, moved);
                    clients[--activeCount] = null;
                    if (activeCount == 1) {
                        singleClient = clients[0];
                        clients[0] = null;
                    }
                    return;
                }
            }
        }

        void removeClient(ChoreographerDriver client) {
            client.pending = false;
            client.callback = null;
            removeEntryOnly(client);
            if (activeCount == 0 && currentCallback != null) {
                PlatformCallback cb = currentCallback;
                currentCallback = null;
                cb.cancelled = true;
                try {
                    choreographer.removeFrameCallback(cb);
                } finally {
                    releaseIfIdle();
                }
            } else {
                releaseIfIdle();
            }
        }

        private void onPlatformFrame(PlatformCallback delivered, long frameTimeNanos) {
            boolean wasDispatching = dispatching;
            dispatching = true;
            if (!wasDispatching && activeCount == 1 && singleClient != null) {
                ChoreographerDriver only = singleClient;
                singleClient = null;
                activeCount = 0;
                only.pending = false;
                only.attachedHub = null;
                Callback target = only.callback;
                only.callback = null;
                try {
                    if (target != null) target.onFrame(frameTimeNanos);
                } finally {
                    dispatching = wasDispatching;
                    if (currentCallback != delivered && !delivered.cancelled && spare == null) {
                        spare = delivered;
                    }
                    releaseIfIdle();
                }
                return;
            }
            int count = activeCount;
            ChoreographerDriver[] snap;
            long[] genSnap;
            if (count == 0) {
                snap = null;
                genSnap = null;
            } else if (!wasDispatching) {
                if (snapshotBuffer == null || snapshotBuffer.length < count) {
                    int cap = Math.max(4, count);
                    snapshotBuffer = new ChoreographerDriver[cap];
                    genSnapshotBuffer = new long[cap];
                } else if (genSnapshotBuffer == null || genSnapshotBuffer.length < count) {
                    genSnapshotBuffer = new long[snapshotBuffer.length];
                }
                snap = snapshotBuffer;
                genSnap = genSnapshotBuffer;
            } else {
                snap = new ChoreographerDriver[count];
                genSnap = new long[count];
            }
            if (count == 1 && singleClient != null) {
                snap[0] = singleClient;
                genSnap[0] = singleClient.requestGen;
                singleClient = null;
            } else if (count > 0 && clients != null) {
                for (int i = 0; i < count; i++) {
                    ChoreographerDriver c = clients[i];
                    snap[i] = c;
                    genSnap[i] = c != null ? c.requestGen : 0L;
                    clients[i] = null;
                }
            }
            activeCount = 0;

            Throwable first = null;
            Throwable fatal = null;
            try {
                for (int i = 0; i < count; i++) {
                    ChoreographerDriver client = snap[i];
                    long snapGen = genSnap[i];
                    snap[i] = null;
                    if (client == null || !client.pending || client.requestGen != snapGen) continue;
                    if (fatal != null) {
                        addClient(client);
                        continue;
                    }
                    client.pending = false;
                    client.attachedHub = null;
                    Callback target = client.callback;
                    client.callback = null;
                    if (target == null) continue;
                    try {
                        target.onFrame(frameTimeNanos);
                    } catch (Throwable failure) {
                        if (isFatal(failure)) fatal = failure;
                        else first = combineFailure(first, failure);
                    }
                }
            } finally {
                dispatching = wasDispatching;
                if (currentCallback != delivered && !delivered.cancelled && spare == null) {
                    spare = delivered;
                }
                if (fatal != null && activeCount > 0 && currentCallback == null) {
                    try {
                        ensurePosted();
                    } catch (Throwable secondary) {
                        if (secondary != fatal && fatal.getSuppressed().length < 8) {
                            fatal.addSuppressed(secondary);
                        }
                    }
                }
                releaseIfIdle();
            }
            if (fatal != null) rethrow(fatal);
            if (first != null) rethrow(first);
        }

        private void releaseIfIdle() {
            if (!dispatching && activeCount == 0 && currentCallback == null) {
                removeHub(looper, this);
            }
        }
    }
}
