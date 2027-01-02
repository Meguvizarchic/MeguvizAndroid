// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.core;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/**
 * Optional bounded publication and cooperative retirement for immutable {@link AdapterRegistry}
 * snapshots.
 *
 * <p>Steady-state reads via {@link #tryAcquire()}, {@link Lease#snapshot()}, and {@link Lease#close()}
 * are lock-free: when {@code maxLeases <= 16}, each cache-line-padded stripe owns a single permit
 * (1 L1-local CAS + Dekker check on acquire, {@code lazySet} on release); larger bounds partition
 * across 16 padded stripes. Publication ({@link #replace}) and retirement ({@link #close}) never
 * block on active readers.</p>
 */
public final class RetiringRegistry<T> {
    /** Sign bit set on each stripe's slot refcount once retired; blocks new lock-free leases. */
    private static final int RETIRED_BIT = Integer.MIN_VALUE;
    /** Cap stripe count so large maxLeases stays compact while eliminating cross-core false sharing. */
    private static final int MAX_STRIPES = 16;

    private final State<T> state;

    /**
     * Creates a retiring registry with at most {@code maxLeases} concurrent reader leases and at
     * most {@code maxSnapshots} live+retiring snapshots ({@code >= 2}).
     */
    public RetiringRegistry(AdapterRegistry<T> initial, int maxLeases, int maxSnapshots, Runnable releaseInitial) {
        if (maxLeases <= 0) throw new IllegalArgumentException("maxLeases must be positive");
        if (maxSnapshots < 2) throw new IllegalArgumentException("maxSnapshots must be at least two");
        boolean singlePermit = maxLeases <= MAX_STRIPES;
        int stripeCount = singlePermit ? maxLeases : MAX_STRIPES;
        state = new State<>(maxLeases, maxSnapshots, stripeCount, singlePermit,
                new Slot<>(initial, releaseInitial, singlePermit ? 0 : stripeCount));
    }

    /**
     * Lock-free acquisition of a reader {@link Lease} on the current snapshot. Returns {@code null}
     * when closed or when the {@code maxLeases} bound is exhausted. Callers must close every
     * returned lease so retired snapshots can drain.
     */
    public Lease<T> tryAcquire() {
        State<T> owner = state;
        return owner.singlePermit ? tryAcquireSinglePermit(owner) : tryAcquireStriped(owner);
    }

    /**
     * Fast path for {@code maxLeases <= MAX_STRIPES}: each padded stripe owns exactly 1 permit
     * via its {@link AtomicReference} holder. Acquisition takes 1 L1-local CAS + a Dekker volatile
     * read of {@code slot.retired}; release clears the holder with release semantics ({@code lazySet}).
     */
    private Lease<T> tryAcquireSinglePermit(State<T> owner) {
        PermitStripe[] permits = owner.permits;
        int stripeCount = permits.length;
        int hash = threadHash();
        int start = stripeIndex(hash, stripeCount);
        int step = probeStep(hash, stripeCount);
        while (true) {
            Slot<T> slot = owner.current;
            if (slot == null) return null;
            int index = start;
            for (int probe = 0; probe < stripeCount; probe++) {
                PermitStripe permit = permits[index];
                if (permit.get() == null && permit.compareAndSet(null, slot)) {
                    // Dekker check: CAS full-fences before reading slot.retired, while retireSlot
                    // writes slot.retired = true before slotDrained reads permit.get().
                    if (slot.retired) {
                        permit.set(null);
                        break; // Re-read owner.current.
                    }
                    return new Lease<>(owner, slot, permit);
                }
                index += step;
                if (index >= stripeCount) index -= stripeCount;
            }
            if (!slot.retired) return null;
        }
    }

    private Lease<T> tryAcquireStriped(State<T> owner) {
        PermitStripe[] permits = owner.permits;
        int stripeCount = permits.length;
        int hash = threadHash();
        int start = stripeIndex(hash, stripeCount);
        int step = probeStep(hash, stripeCount);
        while (true) {
            Slot<T> slot = owner.current;
            if (slot == null) return null;
            int chosen = -1;
            PermitStripe chosenPermit = null;
            int index = start;
            for (int probe = 0; probe < stripeCount; probe++) {
                PermitStripe permit = permits[index];
                if (permit.tryClaim()) {
                    chosen = index;
                    chosenPermit = permit;
                    break;
                }
                index += step;
                if (index >= stripeCount) index -= stripeCount;
            }
            if (chosen < 0) return null;
            SlotStripe slotStripe = slot.stripes[chosen];
            if (slotStripe.tryAcquire()) {
                return new Lease<>(owner, slot, chosenPermit);
            }
            chosenPermit.release();
        }
    }

    @SuppressWarnings("deprecation")
    private static int threadHash() {
        long id = Thread.currentThread().getId();
        return (int) ((id ^ (id >>> 16)) * 0x9E3779B9);
    }

    private static int stripeIndex(int hash, int stripeCount) {
        if (stripeCount == 1) return 0;
        if ((stripeCount & (stripeCount - 1)) == 0) return hash & (stripeCount - 1);
        return Integer.remainderUnsigned(hash, stripeCount);
    }

    private static int probeStep(int hash, int stripeCount) {
        if (stripeCount <= 2) return 1;
        if ((stripeCount & (stripeCount - 1)) == 0) return ((hash >>> 16) | 1) & (stripeCount - 1);
        int step = 1 + Integer.remainderUnsigned(hash >>> 16, stripeCount - 1);
        while (gcd(step, stripeCount) != 1) {
            step++;
            if (step >= stripeCount) step = 1;
        }
        return step;
    }

    private static int gcd(int a, int b) {
        while (b != 0) {
            int t = a % b;
            a = b;
            b = t;
        }
        return a;
    }

    public boolean isClosed() {
        return state.current == null;
    }

    /** Publishes a validated replacement and returns the retired snapshot's release ticket. */
    public Retirement<T> replace(AdapterRegistry<T> replacement, Runnable releaseReplacement) {
        Objects.requireNonNull(replacement, "replacement");
        Objects.requireNonNull(releaseReplacement, "releaseReplacement");
        synchronized (state) {
            if (state.current == null) throw new IllegalStateException("Registry is closed: replace() was refused because this RetiringRegistry is closed and cannot be reopened.");
            if (state.snapshots.containsKey(replacement)) throw new IllegalArgumentException("Snapshot is current or retiring");
            if (state.snapshots.size() == state.maxSnapshots) throw new IllegalStateException("Snapshot capacity exhausted");
            Slot<T> next = new Slot<>(replacement, releaseReplacement, state.singlePermit ? 0 : state.permits.length);
            Slot<T> previous = state.current;
            state.snapshots.put(replacement, next);
            state.current = next;
            retireSlot(state, previous);
            return new Retirement<>(state, previous);
        }
    }

    /** Stops new leases; a repeated close returns null. This method does not wait for leases. */
    public Retirement<T> close() {
        synchronized (state) {
            if (state.current == null) return null;
            Slot<T> previous = state.current;
            state.current = null;
            retireSlot(state, previous);
            return new Retirement<>(state, previous);
        }
    }

    private static <T> void retireSlot(State<T> owner, Slot<T> slot) {
        slot.retired = true;
        if (owner.singlePermit) return;
        for (SlotStripe stripe : slot.stripes) stripe.retire();
    }

    private static boolean slotDrained(State<?> owner, Slot<?> slot) {
        if (owner.singlePermit) {
            for (PermitStripe permit : owner.permits) {
                if (permit.get() == slot) return false;
            }
            return true;
        }
        for (SlotStripe stripe : slot.stripes) {
            if (stripe.leases != RETIRED_BIT) return false;
        }
        return true;
    }

    public static final class Lease<T> implements AutoCloseable {
        @SuppressWarnings("rawtypes")
        private static final AtomicReferenceFieldUpdater<Lease, AdapterRegistry> SNAPSHOT =
                AtomicReferenceFieldUpdater.newUpdater(Lease.class, AdapterRegistry.class, "snapshot");

        /**
         * Immutable snapshot and open/closed sentinel in one volatile reference. Close clears it
         * atomically via {@link #SNAPSHOT}, so a retained closed lease pins neither the snapshot
         * nor its providers.
         */
        private volatile AdapterRegistry<T> snapshot;
        private State<T> state;
        private Slot<T> slot;
        private PermitStripe permit;

        private Lease(State<T> state, Slot<T> slot, PermitStripe permit) {
            this.slot = slot;
            this.state = state;
            this.permit = permit;
            // Volatile write last safely publishes slot, state and permit to any reader of snapshot.
            this.snapshot = slot.snapshot;
        }

        public AdapterRegistry<T> snapshot() {
            AdapterRegistry<T> current = snapshot;
            if (current == null) throw new IllegalStateException("Lease is closed: snapshot() was refused because this lease was already released. Acquire a new lease for the current snapshot.");
            return current;
        }

        @Override public void close() {
            AdapterRegistry<T> current = snapshot;
            if (current == null || !SNAPSHOT.compareAndSet(this, current, null)) return;
            Slot<T> owned = this.slot;
            State<T> owner = this.state;
            PermitStripe ownedPermit = this.permit;
            this.slot = null;
            this.state = null;
            this.permit = null;
            if (owner.singlePermit) {
                // Release-ordered clear orders all snapshot reads before the permit becomes free
                // without issuing an extra StoreLoad barrier on the hot path.
                ownedPermit.lazySet(null);
            } else {
                owned.stripes[ownedPermit.index].release();
                ownedPermit.release();
            }
        }
    }

    /** A caller-owned ticket: polling never waits and the release callback runs outside the lock. */
    public static final class Retirement<T> {
        private volatile State<T> state;
        private volatile Slot<T> slot;
        private boolean releasing;
        private boolean releaseFailed;

        private Retirement(State<T> state, Slot<T> slot) { this.state = state; this.slot = slot; }

        public boolean isDrained() {
            State<T> owner = state;
            Slot<T> current = slot;
            return owner == null || current == null || slotDrained(owner, current);
        }

        /** Claims release once after drain. The caller chooses a suitable thread for its callback. */
        public boolean tryRelease() {
            State<T> owner = state;
            if (owner == null) return false;
            Runnable action;
            synchronized (owner) {
                if (slot == null || !slotDrained(owner, slot) || releasing || releaseFailed) return false;
                action = slot.release;
                releasing = true;
            }
            boolean succeeded = false;
            try { action.run(); succeeded = true; }
            finally {
                synchronized (owner) {
                    releasing = false;
                    if (succeeded) forget(owner);
                    else { releaseFailed = true; slot.release = null; }
                }
            }
            return true;
        }

        /** Call only after independently completing or taking ownership of a failed cleanup. */
        public boolean completeAfterFailure() {
            State<T> owner = state;
            if (owner == null) return false;
            synchronized (owner) {
                if (!releaseFailed || releasing) return false;
                forget(owner);
                return true;
            }
        }

        private void forget(State<T> owner) {
            Slot<T> current = slot;
            owner.snapshots.remove(current.snapshot);
            current.snapshot = null;
            current.release = null;
            slot = null;
            state = null;
        }
    }

    /** Cache-line-padded lease permit partition to prevent false sharing between reader cores. */
    private static final class PermitStripe extends AtomicReference<Slot<?>> {
        private static final AtomicIntegerFieldUpdater<PermitStripe> ACTIVE =
                AtomicIntegerFieldUpdater.newUpdater(PermitStripe.class, "active");
        long p0, p1, p2, p3, p4, p5, p6;
        final int index;
        final int limit;
        volatile int active;
        long q0, q1, q2, q3, q4, q5, q6;
        PermitStripe(int index, int limit) { this.index = index; this.limit = limit; }
        boolean tryClaim() {
            while (true) {
                int current = active;
                if (current >= limit) return false;
                if (ACTIVE.compareAndSet(this, current, current + 1)) return true;
            }
        }
        void release() { ACTIVE.decrementAndGet(this); }
    }

    /** Cache-line-padded per-slot lease counter aligned with {@link PermitStripe}. */
    private static final class SlotStripe {
        private static final AtomicIntegerFieldUpdater<SlotStripe> LEASES =
                AtomicIntegerFieldUpdater.newUpdater(SlotStripe.class, "leases");
        long p0, p1, p2, p3, p4, p5, p6;
        volatile int leases;
        long q0, q1, q2, q3, q4, q5, q6;
        boolean tryAcquire() {
            while (true) {
                int count = leases;
                if (count < 0) return false;
                if (LEASES.compareAndSet(this, count, count + 1)) return true;
            }
        }
        void release() { LEASES.decrementAndGet(this); }
        void retire() {
            while (true) {
                int count = leases;
                if (count < 0) return;
                if (LEASES.compareAndSet(this, count, count | RETIRED_BIT)) return;
            }
        }
    }

    private static final class State<T> {
        final int maxLeases;
        final int maxSnapshots;
        final boolean singlePermit;
        final Map<AdapterRegistry<T>, Slot<T>> snapshots = new IdentityHashMap<>();
        final PermitStripe[] permits;
        volatile Slot<T> current;
        State(int maxLeases, int maxSnapshots, int stripeCount, boolean singlePermit, Slot<T> current) {
            this.maxLeases = maxLeases;
            this.maxSnapshots = maxSnapshots;
            this.singlePermit = singlePermit;
            this.permits = new PermitStripe[stripeCount];
            int base = maxLeases / stripeCount;
            int remainder = maxLeases % stripeCount;
            for (int i = 0; i < stripeCount; i++) {
                this.permits[i] = new PermitStripe(i, base + (i < remainder ? 1 : 0));
            }
            this.current = current;
            snapshots.put(current.snapshot, current);
        }
    }

    private static final class Slot<T> {
        AdapterRegistry<T> snapshot;
        Runnable release;
        volatile boolean retired;
        final SlotStripe[] stripes;
        Slot(AdapterRegistry<T> snapshot, Runnable release, int stripeCount) {
            this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
            this.release = Objects.requireNonNull(release, "release");
            if (stripeCount == 0) {
                this.stripes = null;
            } else {
                this.stripes = new SlotStripe[stripeCount];
                for (int i = 0; i < stripeCount; i++) this.stripes[i] = new SlotStripe();
            }
        }
    }
}
