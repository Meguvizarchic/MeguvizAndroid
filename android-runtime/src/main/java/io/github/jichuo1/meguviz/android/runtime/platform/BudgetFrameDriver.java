// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.platform;

import android.annotation.TargetApi;
import android.os.Build;
import android.os.Looper;
import android.view.Choreographer;
import io.github.jichuo1.meguviz.android.runtime.core.FrameDriver;
import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/** Deadline-aware frame metadata on API 33+, with the single-argument driver as fallback. */
public final class BudgetFrameDriver implements FrameDriver {
    private final FrameDriver delegate;

    public BudgetFrameDriver(OwnerDispatcher owner, boolean enabled) {
        Objects.requireNonNull(owner, "owner").checkOwner();
        delegate = enabled && Build.VERSION.SDK_INT >= 33 ? new VsyncDriver(owner) : new ChoreographerDriver(owner);
    }

    @Override public boolean request(Callback callback) { return delegate.request(callback); }
    @Override public void remove(Callback callback) { delegate.remove(callback); }

    /**
     * True when the platform actually supplied a deadline.
     *
     * <p>A non-positive value means the timeline could not provide one (for example after a
     * SurfaceFlinger restart). Reporting it as "unknown" keeps the consumer on its fixed work
     * budget; passing it through would let consumers derive a zero budget and stall the frame.
     * This mirrors {@code ChoreographerFrameDriver.VsyncDriver} in MeguvizUI, which applies the
     * same test before copying the deadline into its frame budget.
     */
    static boolean isUsableDeadline(long deadlineNanos) {
        return deadlineNanos > 0;
    }

    @TargetApi(33)
    static final class VsyncDriver implements FrameDriver {
        interface Queue {
            void post(Choreographer.VsyncCallback callback);
            void remove(Choreographer.VsyncCallback callback);
        }

        private static final Object HUBS_LOCK = new Object();
        private static final AtomicLong NEXT_CLIENT_ID = new AtomicLong();
        private static VsyncHub mainHub;
        private static IdentityHashMap<Looper, VsyncHub> hubs;

        private final long clientId = NEXT_CLIENT_ID.incrementAndGet();
        private final OwnerDispatcher owner;
        private final Queue directQueue;
        private final Looper hubLooper;
        private final Choreographer hubChoreographer;
        private Pending directPending;
        /** Recycled callback slot after normal delivery; cancelled/failed requests are never pooled. */
        private Pending directSpare;
        private Callback callback;
        private VsyncHub attachedHub;
        private boolean pending;
        private long requestGen;

        private final class Pending implements Choreographer.VsyncCallback {
            private Callback targetCallback;
            Pending(Callback targetCallback) { this.targetCallback = targetCallback; }
            @Override public void onVsync(Choreographer.FrameData data) {
                if (directPending != this) { targetCallback = null; return; }
                directPending = null;
                Callback target = targetCallback; targetCallback = null;
                if (target == null) return;
                // 0 is the "unknown frame time" sentinel; it is only observable when even the frame
                // time read fails, which on current platforms it does not.
                long frame = 0L;
                long deadline = 0L;
                long presentation = 0L;
                boolean hasBudget = false;
                try {
                    // The frame time is read here too: a metadata failure must never escape into the
                    // platform callback, where it would leave FrameScheduler.scheduled set and stall
                    // the scheduler. On failure the frame is reported as unknown.
                    frame = data.getFrameTimeNanos();
                    Choreographer.FrameTimeline timeline = data.getPreferredFrameTimeline();
                    deadline = timeline.getDeadlineNanos();
                    if (isUsableDeadline(deadline)) {
                        // The presentation time is copied through for consumers, but it is not a
                        // scheduling input: requiring it would throw away a perfectly usable deadline
                        // on a platform that reports no presentation time.
                        presentation = timeline.getExpectedPresentationTimeNanos();
                        hasBudget = true;
                    }
                } catch (RuntimeException failure) {
                    // The timeline can be unavailable (for example after a SurfaceFlinger restart) or
                    // no longer valid. Report the frame as unknown rather than letting a metadata
                    // failure drop the frame or stall the scheduler on a derived zero budget.
                    // Errors propagate, matching UiScheduler.apply/checkPending.
                    hasBudget = false;
                }
                // Always invoke target outside the metadata try/catch so consumer exceptions are
                // never swallowed or re-delivered.
                try {
                    if (hasBudget) target.onFrame(frame, deadline, presentation);
                    else target.onFrame(frame);
                } finally {
                    if (directPending != this && directSpare == null) directSpare = this;
                }
            }
        }

        VsyncDriver(OwnerDispatcher owner) {
            this.owner = Objects.requireNonNull(owner, "owner");
            owner.checkOwner();
            this.hubChoreographer = Choreographer.getInstance();
            this.hubLooper = Objects.requireNonNull(Looper.myLooper(), "Owner thread Looper unavailable");
            this.directQueue = null;
        }

        VsyncDriver(OwnerDispatcher owner, Queue queue) {
            this.owner = Objects.requireNonNull(owner, "owner");
            owner.checkOwner();
            this.directQueue = Objects.requireNonNull(queue, "queue");
            this.hubLooper = null;
            this.hubChoreographer = null;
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
            VsyncHub hub = acquireHub(hubLooper, hubChoreographer);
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
                VsyncHub hub = attachedHub;
                attachedHub = null;
                if (hub != null) {
                    hub.removeClient(this);
                } else {
                    pending = false;
                    this.callback = null;
                }
            }
        }

        private static VsyncHub acquireHub(Looper looper, Choreographer choreographer) {
            Looper mainLooper = Looper.getMainLooper();
            synchronized (HUBS_LOCK) {
                if (mainLooper != null && looper == mainLooper) {
                    VsyncHub hub = mainHub;
                    if (hub == null || hub.looper != looper || hub.choreographer != choreographer) {
                        hub = new VsyncHub(looper, choreographer, true);
                        mainHub = hub;
                    }
                    return hub;
                }
                if (hubs == null) hubs = new IdentityHashMap<>(2);
                VsyncHub hub = hubs.get(looper);
                if (hub == null) {
                    hub = new VsyncHub(looper, choreographer, false);
                    hubs.put(looper, hub);
                }
                return hub;
            }
        }

        private static void removeHub(Looper looper, VsyncHub hub) {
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

        @TargetApi(33)
        private static final class VsyncHub {
            private static final int IDLE_RETAIN_BUFFER_LIMIT = 16;

            private final Looper looper;
            private final Choreographer choreographer;
            private final boolean mainLooperSlot;
            private VsyncDriver singleClient;
            private VsyncDriver[] clients;
            private VsyncDriver[] snapshotBuffer;
            private long[] genSnapshotBuffer;
            private int activeCount;
            private long lastLeadClientId;
            private boolean dispatching;
            private PlatformCallback currentCallback;
            private PlatformCallback spare;

            VsyncHub(Looper looper, Choreographer choreographer, boolean mainLooperSlot) {
                this.looper = looper;
                this.choreographer = choreographer;
                this.mainLooperSlot = mainLooperSlot;
            }

            private final class PlatformCallback implements Choreographer.VsyncCallback {
                boolean cancelled;
                @Override public void onVsync(Choreographer.FrameData data) {
                    if (cancelled || currentCallback != this) return;
                    currentCallback = null;
                    onPlatformVsync(this, data);
                }
            }

            private void addClient(VsyncDriver client) {
                if (activeCount == 0) {
                    singleClient = client;
                    activeCount = 1;
                    return;
                }
                if (clients == null) {
                    clients = new VsyncDriver[4];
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
                    choreographer.postVsyncCallback(cb);
                } catch (RuntimeException | Error failure) {
                    cb.cancelled = true;
                    if (currentCallback == cb) currentCallback = null;
                    throw failure;
                }
            }

            void requestClient(VsyncDriver client) {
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

            private void removeEntryOnly(VsyncDriver client) {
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

            void removeClient(VsyncDriver client) {
                client.pending = false;
                client.callback = null;
                removeEntryOnly(client);
                if (activeCount == 0 && currentCallback != null) {
                    PlatformCallback cb = currentCallback;
                    currentCallback = null;
                    cb.cancelled = true;
                    try {
                        choreographer.removeVsyncCallback(cb);
                    } finally {
                        releaseIfIdle();
                    }
                } else {
                    releaseIfIdle();
                }
            }

            private void onPlatformVsync(PlatformCallback delivered, Choreographer.FrameData data) {
                long frame = 0L;
                long deadline = 0L;
                long presentation = 0L;
                boolean hasBudget = false;
                try {
                    frame = data.getFrameTimeNanos();
                    Choreographer.FrameTimeline timeline = data.getPreferredFrameTimeline();
                    deadline = timeline.getDeadlineNanos();
                    if (isUsableDeadline(deadline)) {
                        presentation = timeline.getExpectedPresentationTimeNanos();
                        hasBudget = true;
                    }
                } catch (RuntimeException failure) {
                    hasBudget = false;
                }

                boolean wasDispatching = dispatching;
                dispatching = true;
                if (!wasDispatching && activeCount == 1 && singleClient != null) {
                    VsyncDriver only = singleClient;
                    singleClient = null;
                    activeCount = 0;
                    lastLeadClientId = only.clientId;
                    only.pending = false;
                    only.attachedHub = null;
                    Callback target = only.callback;
                    only.callback = null;
                    try {
                        if (target != null) {
                            if (hasBudget) target.onFrame(frame, deadline, presentation);
                            else target.onFrame(frame);
                        }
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
                VsyncDriver[] snap;
                long[] genSnap;
                if (count == 0) {
                    snap = null;
                    genSnap = null;
                } else if (!wasDispatching) {
                    if (snapshotBuffer == null || snapshotBuffer.length < count) {
                        int cap = Math.max(4, count);
                        snapshotBuffer = new VsyncDriver[cap];
                        genSnapshotBuffer = new long[cap];
                    } else if (genSnapshotBuffer == null || genSnapshotBuffer.length < count) {
                        genSnapshotBuffer = new long[snapshotBuffer.length];
                    }
                    snap = snapshotBuffer;
                    genSnap = genSnapshotBuffer;
                } else {
                    snap = new VsyncDriver[count];
                    genSnap = new long[count];
                }
                if (count == 1 && singleClient != null) {
                    snap[0] = singleClient;
                    genSnap[0] = singleClient.requestGen;
                    singleClient = null;
                } else if (count > 0 && clients != null) {
                    int start = 0;
                    if (count > 1 && lastLeadClientId != 0L) {
                        for (int i = 0; i < count; i++) {
                            VsyncDriver c = clients[i];
                            if (c != null && c.clientId == lastLeadClientId) {
                                start = (i + 1) % count;
                                break;
                            }
                        }
                    }
                    for (int i = 0; i < count; i++) {
                        int src = start + i;
                        if (src >= count) src -= count;
                        VsyncDriver c = clients[src];
                        snap[i] = c;
                        genSnap[i] = c != null ? c.requestGen : 0L;
                        clients[src] = null;
                    }
                }
                activeCount = 0;

                Throwable first = null;
                Throwable fatal = null;
                boolean recordedLead = false;
                try {
                    for (int i = 0; i < count; i++) {
                        VsyncDriver client = snap[i];
                        long snapGen = genSnap[i];
                        snap[i] = null;
                        if (client == null || !client.pending || client.requestGen != snapGen) continue;
                        if (fatal != null) {
                            addClient(client);
                            continue;
                        }
                        if (!recordedLead) {
                            lastLeadClientId = client.clientId;
                            recordedLead = true;
                        }
                        client.pending = false;
                        client.attachedHub = null;
                        Callback target = client.callback;
                        client.callback = null;
                        if (target == null) continue;
                        try {
                            if (hasBudget) target.onFrame(frame, deadline, presentation);
                            else target.onFrame(frame);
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

            private void clearClientReferences() {
                singleClient = null;
                if (clients != null) {
                    if (clients.length > IDLE_RETAIN_BUFFER_LIMIT) clients = null;
                    else Arrays.fill(clients, null);
                }
                if (snapshotBuffer != null) {
                    if (snapshotBuffer.length > IDLE_RETAIN_BUFFER_LIMIT) {
                        snapshotBuffer = null;
                        genSnapshotBuffer = null;
                    } else {
                        Arrays.fill(snapshotBuffer, null);
                    }
                }
            }

            private void releaseIfIdle() {
                if (!dispatching && activeCount == 0 && currentCallback == null) {
                    clearClientReferences();
                    if (!mainLooperSlot) {
                        removeHub(looper, this);
                    }
                }
            }
        }
    }
}
