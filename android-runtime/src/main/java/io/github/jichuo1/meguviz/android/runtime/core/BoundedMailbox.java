// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** Bounded, multi-producer latest-state and FIFO-command mailbox. */
public final class BoundedMailbox implements AutoCloseable {
    public enum Admission { ACCEPTED, REPLACED, REJECTED_CAPACITY, REJECTED_CLOSED, UNSUPPORTED }
    public enum Outcome { PENDING, RUNNING, COMPLETED, CANCELLED, SUPERSEDED, STALE, INACTIVE, FAILED, CLOSED }
    public enum Cancellation { CANCELLED, ALREADY_RUNNING, ALREADY_TERMINAL }

    private static final Outcome[] OUTCOMES = Outcome.values();
    private static final byte OUTCOME_PENDING = (byte) Outcome.PENDING.ordinal();
    private static final byte OUTCOME_RUNNING = (byte) Outcome.RUNNING.ordinal();
    private static final byte OUTCOME_COMPLETED = (byte) Outcome.COMPLETED.ordinal();
    private static final byte OUTCOME_CANCELLED = (byte) Outcome.CANCELLED.ordinal();
    private static final byte OUTCOME_SUPERSEDED = (byte) Outcome.SUPERSEDED.ordinal();
    private static final byte OUTCOME_STALE = (byte) Outcome.STALE.ordinal();
    private static final byte OUTCOME_INACTIVE = (byte) Outcome.INACTIVE.ordinal();
    private static final byte OUTCOME_FAILED = (byte) Outcome.FAILED.ordinal();
    private static final byte OUTCOME_CLOSED = (byte) Outcome.CLOSED.ordinal();

    private static final byte FLAG_STATE = 1;
    private static final byte FLAG_EXTRACTED = 2;
    private static final byte FLAG_REPLACED = 4;
    private static final byte FLAG_IN_BATCH = 8;
    /** Set only for unexposed (handle-less) items with {@link #NOOP_RELEASE}; never escapes the mailbox. */
    private static final byte FLAG_POOLABLE = 16;

    /** Cap recycled unexposed handles to keep steady-state memory bounded. */
    private static final int MAX_FREE_POOL = 64;
    /** Aligned with FrameScheduler and UiScheduler fixed 1ms platform tail reserve. */
    private static final long DEADLINE_RESERVE_NANOS = 1_000_000L;
    private static final long ADAPTIVE_FAST_STEP_NANOS = 16_000L;
    private static final long ADAPTIVE_NEAR_DEADLINE_NANOS = 256_000L;
    private static final int ADAPTIVE_MAX_STRIDE = 4;
    private static final int SHRINK_HIGH_WATERMARK = 256;
    private static final int SHRINK_TARGET_CAPACITY = 64;

    /** Shared release for the no-cleanup shorthand overloads; never null, never observable. */
    private static final Runnable NOOP_RELEASE = () -> {};

    private final Object lock = new Object();
    private final Object identity = new Object();
    private final LifecycleScope scope;
    private final LifecycleScope parentScope;
    private final OwnerDispatcher owner;
    private final Failures failures;
    private final int stateCapacity;
    private final int commandCapacity;
    private final int maxFreePool;
    /** Drain order of state slots; a slot appears at most once, marked by Slot.queued. */
    private final SlotQueue stateQueue = new SlotQueue();
    /**
     * Pending commands as an intrusive FIFO so cancel can unlink in O(1) while holding the lock.
     * In-flight extracted work lives in {@link #drainBatch} (plus {@link #nestedBatches} only during
     * reentrant drains) and is tracked in O(1) via {@link #extractedCount} and {@link #FLAG_EXTRACTED}.
     * Latest state handles live intrusively on {@link Slot#latest}.
     */
    private final HandleQueue commands = new HandleQueue();
    private final FrameScheduler.FrameChannel channel;
    private final Registration registration;
    private Signal signal;
    /** True while a wakeup is posted (or about to be) and not yet consumed by a drain. */
    private boolean signalPending;
    private boolean paused;
    private volatile boolean closed;
    private boolean ownerCleanupDone;
    private boolean draining;
    private Runnable closeListener;
    private Runnable ownerCloseListener;
    private boolean commandTurn = true;
    private int pendingStates;
    private int pendingCommands;
    private int extractedCount;
    private long sequence;
    /** Intrusive singly-linked pool of recycled unexposed handles; guarded by lock and dropped on close. */
    private WorkHandle freeHead;
    private int freeCount;
    private int drainBatchCapacity = 10;
    Runnable afterExtract;
    Runnable beforeFinish;
    /** Reused per-frame extraction batch; package-private for contract tests, mutated only under lock. */
    final ArrayList<WorkHandle> drainBatch = new ArrayList<>();
    /** Lazily allocated stack of reentrant drain batches; always null outside reentrant drains. */
    private List<List<WorkHandle>> nestedBatches;

    /**
     * Opens a bounded mailbox owned by {@code scope} and drained through {@code scheduler}.
     * Owner thread only; automatically closes when {@code scope} closes.
     */
    public BoundedMailbox(LifecycleScope scope, FrameScheduler scheduler, ErrorSink sink,
                          int stateCapacity, int commandCapacity, int perFrameQuota) {
        this(scope, null, scheduler, sink, stateCapacity, commandCapacity, perFrameQuota);
    }

    /**
     * Opens a bounded mailbox owned by {@code scope} with optional {@code parentScope} admission
     * gating (same {@link OwnerDispatcher}); once {@code parentScope.admissionClosed()} turns true,
     * offers are rejected, wakeups stop, and extracted work terminates as {@link Outcome#STALE}.
     */
    public BoundedMailbox(LifecycleScope scope, LifecycleScope parentScope, FrameScheduler scheduler,
                          ErrorSink sink, int stateCapacity, int commandCapacity, int perFrameQuota) {
        this.scope = Objects.requireNonNull(scope, "scope");
        owner = scope.dispatcher(); owner.checkOwner();
        if (parentScope != null && parentScope.dispatcher() != owner) {
            throw new IllegalArgumentException("parentScope must use the same OwnerDispatcher as scope");
        }
        this.parentScope = parentScope;
        Objects.requireNonNull(scheduler, "scheduler");
        failures = new Failures(sink);
        if (stateCapacity <= 0 || commandCapacity <= 0) {
            throw new IllegalArgumentException("Positive capacities required, got stateCapacity="
                    + stateCapacity + ", commandCapacity=" + commandCapacity);
        }
        this.stateCapacity = stateCapacity; this.commandCapacity = commandCapacity;
        long totalCapacity = (long) stateCapacity + (long) commandCapacity;
        this.maxFreePool = (int) Math.min(MAX_FREE_POOL, totalCapacity);
        channel = scheduler.openChannel(identity, this::drain, perFrameQuota);
        Registration owned = null;
        try { owned = scope.own(new Registration(owner, this::close)); }
        catch (Throwable failure) {
            try { channel.close(); } catch (Throwable cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
            throw failure;
        }
        registration = owned;
        channel.onClose(() -> { if (!isClosed()) failClosed(new IllegalStateException("Frame channel closed")); });
    }

    private boolean admissionClosedByScopeOrParent() {
        return scope.admissionClosed() || (parentScope != null && parentScope.admissionClosed());
    }

    /** Allocates a coalescing state slot bound to this mailbox. Owner thread only. */
    public Slot newSlot() { owner.checkOwner(); synchronized (lock) { if (closed) throw new IllegalStateException("Mailbox closed: it was closed directly, or together with its scope or frame channel, and a closed mailbox cannot be reopened. Create a new mailbox from the live scope instead of keeping this reference."); } return new Slot(identity); }

    /**
     * Thread-safe latest-state offer with caller-owned cleanup. If rejected
     * ({@code !submission.accepted()}), {@code release} is <strong>not</strong> invoked and the
     * caller must clean up immediately; once admitted, {@code release} runs exactly once on
     * terminal outcome (possibly on a producer thread when superseded). When no {@link WorkHandle}
     * is needed, prefer {@link #tryOfferState(Slot, WorkToken, Runnable, Runnable)} or {@link #offers()}.
     */
    public Submission offerState(Slot slot, WorkToken token, Runnable callback, Runnable release) {
        if (slot == null || slot.mailboxIdentity != identity) return UNSUPPORTED;
        Object result = offerInternal(slot, token, callback, release);
        if (result instanceof WorkHandle) {
            WorkHandle handle = (WorkHandle) result;
            return new Submission((handle.flags & FLAG_REPLACED) != 0 ? Admission.REPLACED : Admission.ACCEPTED, handle);
        }
        return (Submission) result;
    }

    /**
     * State offer without a caller-owned cleanup: admission, coalescing and token checks are identical.
     * Prefer {@link #tryOfferState(Slot, WorkToken, Runnable)} when no {@link WorkHandle} is needed.
     */
    public Submission offerState(Slot slot, WorkToken token, Runnable callback) {
        if (slot == null || slot.mailboxIdentity != identity) return UNSUPPORTED;
        Object result = offerInternal(slot, token, callback, NOOP_RELEASE);
        if (result instanceof WorkHandle) {
            WorkHandle handle = (WorkHandle) result;
            return new Submission((handle.flags & FLAG_REPLACED) != 0 ? Admission.REPLACED : Admission.ACCEPTED, handle);
        }
        return (Submission) result;
    }

    /**
     * Thread-safe FIFO command offer with caller-owned cleanup. Rejected offers do not invoke
     * {@code release}. When no {@link WorkHandle} is needed, prefer
     * {@link #tryOfferCommand(WorkToken, Runnable, Runnable)} or {@link #offers()}.
     */
    public Submission offerCommand(WorkToken token, Runnable callback, Runnable release) {
        Object result = offerInternal(null, token, callback, release);
        return result instanceof WorkHandle ? new Submission(Admission.ACCEPTED, (WorkHandle) result) : (Submission) result;
    }

    /**
     * Command offer without a caller-owned cleanup: FIFO admission and token checks are identical.
     * Prefer {@link #tryOfferCommand(WorkToken, Runnable)} when no {@link WorkHandle} is needed.
     */
    public Submission offerCommand(WorkToken token, Runnable callback) {
        Object result = offerInternal(null, token, callback, NOOP_RELEASE);
        return result instanceof WorkHandle ? new Submission(Admission.ACCEPTED, (WorkHandle) result) : (Submission) result;
    }

    /**
     * Fire-and-forget state offer returning only {@link Admission}. Because no {@link WorkHandle}
     * escapes to the caller, no-cleanup offers recycle internal queue nodes for zero steady-state
     * mailbox allocation on both JVM and ART.
     */
    public Admission tryOfferState(Slot slot, WorkToken token, Runnable callback, Runnable release) {
        if (slot == null || slot.mailboxIdentity != identity) return Admission.UNSUPPORTED;
        return tryOfferInternal(slot, token, callback, release);
    }

    /** Fire-and-forget state offer without a caller-owned cleanup; zero steady-state mailbox allocation. */
    public Admission tryOfferState(Slot slot, WorkToken token, Runnable callback) {
        if (slot == null || slot.mailboxIdentity != identity) return Admission.UNSUPPORTED;
        return tryOfferInternal(slot, token, callback, NOOP_RELEASE);
    }

    /**
     * Fire-and-forget FIFO command offer returning only {@link Admission}. Because no
     * {@link WorkHandle} escapes to the caller, no-cleanup offers recycle internal queue nodes for
     * zero steady-state mailbox allocation on both JVM and ART.
     */
    public Admission tryOfferCommand(WorkToken token, Runnable callback, Runnable release) {
        return tryOfferInternal(null, token, callback, release);
    }

    /** Fire-and-forget FIFO command offer without a caller-owned cleanup; zero steady-state mailbox allocation. */
    public Admission tryOfferCommand(WorkToken token, Runnable callback) {
        return tryOfferInternal(null, token, callback, NOOP_RELEASE);
    }

    /**
     * Thread-safe atomic FIFO batch offer: snapshots {@code callbacks} at offer time and runs them
     * sequentially as one command entry. Rejected offers do not invoke {@code release}.
     */
    public Submission offerBatch(WorkToken token, List<Runnable> callbacks, Runnable release) {
        final Runnable[] copy = Objects.requireNonNull(callbacks, "callbacks").toArray(new Runnable[0]);
        for (int i = 0; i < copy.length; i++) {
            if (copy[i] == null) throw new NullPointerException("callbacks[" + i + "]");
        }
        if (copy.length == 0) throw new IllegalArgumentException("Empty batch: offer at least one state or command before submitting a batch.");
        if (copy.length == 1) return offerCommand(token, copy[0], release);
        return offerCommand(token, () -> { for (Runnable callback : copy) callback.run(); }, release);
    }
    /** Batch offer without a caller-owned cleanup: same snapshot, order and token checks. */
    public Submission offerBatch(WorkToken token, List<Runnable> callbacks) {
        return offerBatch(token, callbacks, NOOP_RELEASE);
    }

    /**
     * Rejections carry no handle and no mutable state, so one immutable instance per admission is
     * shared: a producer spinning against backpressure or a closed mailbox allocates nothing.
     */
    private static final Submission REJECTED_CAPACITY = new Submission(Admission.REJECTED_CAPACITY, null);
    private static final Submission REJECTED_CLOSED = new Submission(Admission.REJECTED_CLOSED, null);
    private static final Submission UNSUPPORTED = new Submission(Admission.UNSUPPORTED, null);

    private static Submission rejection(Admission admission) {
        switch (admission) {
            case REJECTED_CAPACITY: return REJECTED_CAPACITY;
            case REJECTED_CLOSED: return REJECTED_CLOSED;
            default: return UNSUPPORTED;
        }
    }

    /*
     * Out-parameters of admitLocked. They are written and read only while holding lock and are
     * cleared before the lock is released, so they never retain a handle or a release closure.
     */
    private WorkHandle admittedHandle;
    private WorkHandle admittedReplaced;
    private Signal admittedDispatch;

    private Object offerInternal(Slot slot, WorkToken token, Runnable callback, Runnable release) {
        Objects.requireNonNull(token, "token");
        Objects.requireNonNull(callback, "callback");
        Objects.requireNonNull(release, "release");
        if (token.scope != scope) return UNSUPPORTED;
        if (closed || admissionClosedByScopeOrParent()) return REJECTED_CLOSED;
        Admission admission;
        WorkHandle handle;
        WorkHandle replaced;
        Signal dispatch;
        synchronized (lock) {
            admission = admitLocked(slot, token, callback, release, false);
            handle = admittedHandle; replaced = admittedReplaced; dispatch = admittedDispatch;
            admittedHandle = null; admittedReplaced = null; admittedDispatch = null;
        }
        if (handle == null) return rejection(admission);
        Throwable failure = release(replaced);
        if (failure != null) failClosed(failure);
        else if (dispatch != null) {
            if (replaced == null && owner.isOwnerThread()) requestFrameInline();
            else post(dispatch);
        }
        return handle;
    }

    private Admission tryOfferInternal(Slot slot, WorkToken token, Runnable callback, Runnable release) {
        Objects.requireNonNull(token, "token");
        Objects.requireNonNull(callback, "callback");
        Objects.requireNonNull(release, "release");
        if (token.scope != scope) return Admission.UNSUPPORTED;
        if (closed || admissionClosedByScopeOrParent()) return Admission.REJECTED_CLOSED;
        Admission admission;
        WorkHandle replaced;
        Signal dispatch;
        synchronized (lock) {
            admission = admitLocked(slot, token, callback, release, true);
            replaced = admittedReplaced; dispatch = admittedDispatch;
            admittedHandle = null; admittedReplaced = null; admittedDispatch = null;
        }
        if (admission != Admission.ACCEPTED && admission != Admission.REPLACED) return admission;
        Throwable failure = release(replaced);
        if (failure != null) failClosed(failure);
        else if (dispatch != null) {
            if (replaced == null && owner.isOwnerThread()) requestFrameInline();
            else post(dispatch);
        }
        return admission;
    }

    private WorkHandle obtainHandleLocked(long seq, Slot slot, WorkToken token, Runnable callback,
                                          Runnable release, boolean replaced, boolean unexposed) {
        boolean poolable = unexposed && release == NOOP_RELEASE;
        byte flags = (byte) ((slot != null ? FLAG_STATE : 0)
                | (replaced ? FLAG_REPLACED : 0)
                | (poolable ? FLAG_POOLABLE : 0));
        if (poolable && freeHead != null) {
            WorkHandle recycled = freeHead;
            freeHead = recycled.nextLink;
            freeCount--;
            recycled.reset(seq, this, slot, token, callback, release, flags);
            return recycled;
        }
        return new WorkHandle(seq, this, slot, token, callback, release, flags);
    }

    /**
     * Returns an unexposed, no-cleanup, terminal, off-batch handle to the bounded free list while
     * holding {@link #lock}. Every payload reference is cleared before reuse or retention.
     */
    private void recycleLocked(WorkHandle item) {
        if ((item.flags & (FLAG_POOLABLE | FLAG_IN_BATCH)) != FLAG_POOLABLE
                || closed
                || freeCount >= maxFreePool
                || item.outcome == OUTCOME_PENDING
                || item.outcome == OUTCOME_RUNNING) {
            return;
        }
        item.mailboxOrFailure = null;
        item.slotOrPrev = null;
        item.token = null;
        item.action = null;
        item.release = null;
        item.nextLink = freeHead;
        freeHead = item;
        freeCount++;
    }

    /**
     * The single admission step shared by {@link #offerInternal}, {@link #tryOfferInternal} and
     * {@link Offers#submit()}, so the batched and handle-less paths cannot drift from the per-item
     * one. On acceptance it leaves the new handle, the handle it terminated (superseded state or an
     * inactive command, still carrying its release) and the wakeup to post in the out-parameters; on
     * rejection it leaves them null and changes nothing.
     */
    private Admission admitLocked(Slot slot, WorkToken token, Runnable callback, Runnable release, boolean unexposed) {
        if (closed || admissionClosedByScopeOrParent()) return Admission.REJECTED_CLOSED;
        WorkHandle previous = slot == null ? null : slot.latest;
        if (slot == null ? pendingCommands >= commandCapacity : previous == null && pendingStates >= stateCapacity)
            return Admission.REJECTED_CAPACITY;
        WorkHandle replaced = null;
        if (previous != null) {
            replaced = terminateLocked(previous, OUTCOME_SUPERSEDED, null, false);
            if (replaced != null && replaced.release == NOOP_RELEASE) {
                replaced.release = null;
                recycleLocked(replaced);
                replaced = null;
            }
        }
        WorkHandle item = obtainHandleLocked(++sequence, slot, token, callback, release, previous != null, unexposed);
        if (slot == null) {
            if (paused) {
                item.mailboxOrFailure = null;
                item.outcome = OUTCOME_INACTIVE;
                item.action = null; item.token = null;
                if (item.release == NOOP_RELEASE) {
                    item.release = null;
                    recycleLocked(item);
                } else {
                    replaced = item;
                }
            } else {
                commands.addLast(item);
                pendingCommands++;
            }
        } else {
            // A replacement inherits the queued slot position, so drain order never moves;
            // only a first offer (or one after the previous item left the queue) appends.
            // The flag lives on the slot, not on the terminated previous handle.
            if (!slot.queued) { stateQueue.addLast(slot); slot.queued = true; }
            slot.latest = item;
            pendingStates++;
        }
        admittedHandle = item; admittedReplaced = replaced; admittedDispatch = requestSignalLocked();
        return previous == null ? Admission.ACCEPTED : Admission.REPLACED;
    }

    /**
     * Creates a staging buffer for admitting several offers at once. The buffer is confined to the
     * calling thread and is meant to be kept and reused by one producer; see {@link Offers}.
     */
    public Offers offers() { return new Offers(this, 8); }

    /**
     * A producer-confined, reusable batch of state and command offers.
     *
     * <p>{@link #submit()} admits the staged offers in staging order with exactly the results of
     * calling {@code offerState}/{@code offerCommand} for each of them, in that order, on the calling
     * thread: the same admissions, sequence numbers, coalescing, queue positions, capacity and close
     * rejections, release callbacks (same order, same thread), and at most the one wakeup the first
     * admitted offer would have posted. The difference is that other producers cannot interleave:
     * the offers are admitted under one lock acquisition, which is left only where the per-item path
     * runs caller code (a caller-supplied release of a superseded state or of a command offered while
     * paused) and, on the owner thread, where the inline wakeup requests the frame. That code then
     * runs at the same point in the sequence and never under the mailbox lock; only there can another
     * producer's offers fall between two offers of the batch. Results are read with
     * {@link #admission(int)} and {@link #handle(int)}; no {@link Submission} is allocated per offer.</p>
     *
     * <p>Arguments the single offer would reject with an exception are rejected when staged, so a
     * bad argument never leaves half a batch admitted. A batch is not thread-safe and throws if used
     * from a thread other than the one that created it. Staging after {@code submit()} starts a new
     * batch and discards the previous results.</p>
     */
    public static final class Offers {
        private static final int MAX_ARRAY_SIZE = Integer.MAX_VALUE - 8;
        private final BoundedMailbox mailbox;
        private final Thread producer = Thread.currentThread();
        private Slot[] slots;
        private boolean[] states;
        private WorkToken[] tokens;
        private Runnable[] callbacks;
        private Runnable[] releases;
        private Admission[] admissions;
        private WorkHandle[] handles;
        private int size;
        private boolean submitted;
        private boolean inSubmit;

        private Offers(BoundedMailbox mailbox, int capacity) {
            this.mailbox = mailbox;
            slots = new Slot[capacity]; states = new boolean[capacity]; tokens = new WorkToken[capacity];
            callbacks = new Runnable[capacity]; releases = new Runnable[capacity];
            admissions = new Admission[capacity];
        }

        /** Stages {@code offerState(slot, token, callback)}. */
        public Offers state(Slot slot, WorkToken token, Runnable callback) {
            return state(slot, token, callback, NOOP_RELEASE);
        }

        /** Stages {@code offerState(slot, token, callback, release)}. */
        public Offers state(Slot slot, WorkToken token, Runnable callback, Runnable release) {
            // offerState answers a null or foreign slot with UNSUPPORTED before looking at the rest.
            if (slot != null && slot.mailboxIdentity == mailbox.identity) {
                Objects.requireNonNull(token, "token");
                Objects.requireNonNull(callback, "callback");
                Objects.requireNonNull(release, "release");
            }
            stage(true, slot, token, callback, release);
            return this;
        }

        /** Stages {@code offerCommand(token, callback)}. */
        public Offers command(WorkToken token, Runnable callback) {
            return command(token, callback, NOOP_RELEASE);
        }

        /** Stages {@code offerCommand(token, callback, release)}. */
        public Offers command(WorkToken token, Runnable callback, Runnable release) {
            Objects.requireNonNull(token, "token");
            Objects.requireNonNull(callback, "callback");
            Objects.requireNonNull(release, "release");
            stage(false, null, token, callback, release);
            return this;
        }

        /** Number of offers in the current batch. */
        public int size() { checkProducer(); return size; }

        /** Drops the current batch and its results without admitting anything. */
        public void clear() { checkProducer(); checkNotSubmitting(); reset(true); }

        /**
         * Admits the staged offers; returns how many were accepted or replaced. A batch is submitted
         * at most once. If a fatal error escapes (as it would from the per-item offer), the offers
         * after it were not offered and report a null admission.
         */
        public int submit() {
            return submitInternal(false);
        }

        /**
         * Admits the staged offers like {@link #submit()} without exposing {@link WorkHandle}
         * instances: {@link #admission(int)} reports every offer's admission and {@link #handle(int)}
         * returns {@code null}. No-cleanup offers recycle internal queue nodes for zero steady-state
         * mailbox allocation.
         */
        public int submitWithoutHandles() {
            return submitInternal(true);
        }

        private int submitInternal(boolean unexposed) {
            checkProducer();
            checkNotSubmitting();
            if (submitted) throw new IllegalStateException("Batch already submitted");
            submitted = true;
            inSubmit = true;
            if (!unexposed) {
                if (handles == null || handles.length < slots.length) {
                    handles = new WorkHandle[slots.length];
                }
            } else if (handles != null) {
                Arrays.fill(handles, 0, Math.min(size, handles.length), null);
                handles = null;
            }
            int accepted;
            try { accepted = mailbox.admitAll(this, unexposed); }
            finally {
                inSubmit = false;
                // Drop the payload; the handles keep what the mailbox needs.
                Arrays.fill(slots, 0, size, null); Arrays.fill(tokens, 0, size, null);
                Arrays.fill(callbacks, 0, size, null); Arrays.fill(releases, 0, size, null);
            }
            return accepted;
        }

        /** Admission of the offer at {@code index} in the submitted batch. */
        public Admission admission(int index) { return result(index, admissions)[index]; }

        /** Handle of the offer at {@code index}, or null when not admitted or submitted without handles. */
        public WorkHandle handle(int index) {
            checkProducer();
            if (!submitted) throw new IllegalStateException("Batch not submitted");
            if (index < 0 || index >= size) throw new IndexOutOfBoundsException("Index " + index + " out of bounds for length " + size);
            return handles == null ? null : handles[index];
        }

        private <T> T[] result(int index, T[] values) {
            checkProducer();
            if (!submitted) throw new IllegalStateException("Batch not submitted");
            if (index < 0 || index >= size) throw new IndexOutOfBoundsException("Index " + index + " out of bounds for length " + size);
            return values;
        }

        private void stage(boolean state, Slot slot, WorkToken token, Runnable callback, Runnable release) {
            checkProducer();
            checkNotSubmitting();
            if (submitted) reset(false);
            if (size == slots.length) grow();
            states[size] = state; slots[size] = slot; tokens[size] = token;
            callbacks[size] = callback; releases[size] = release;
            size++;
        }

        private void reset(boolean clearPayloads) {
            if (slots.length > SHRINK_HIGH_WATERMARK) {
                slots = new Slot[SHRINK_TARGET_CAPACITY];
                states = new boolean[SHRINK_TARGET_CAPACITY];
                tokens = new WorkToken[SHRINK_TARGET_CAPACITY];
                callbacks = new Runnable[SHRINK_TARGET_CAPACITY];
                releases = new Runnable[SHRINK_TARGET_CAPACITY];
                admissions = new Admission[SHRINK_TARGET_CAPACITY];
                handles = null;
            } else {
                if (clearPayloads) {
                    Arrays.fill(slots, 0, size, null); Arrays.fill(tokens, 0, size, null);
                    Arrays.fill(callbacks, 0, size, null); Arrays.fill(releases, 0, size, null);
                }
                Arrays.fill(admissions, 0, size, null);
                if (handles != null) Arrays.fill(handles, 0, size, null);
            }
            size = 0; submitted = false;
        }

        private void grow() {
            int current = slots.length;
            if (current >= MAX_ARRAY_SIZE) throw new OutOfMemoryError("Offers batch capacity overflow");
            int capacity = current > (MAX_ARRAY_SIZE >>> 1) ? MAX_ARRAY_SIZE : current << 1;
            Slot[] nextSlots = Arrays.copyOf(slots, capacity);
            boolean[] nextStates = Arrays.copyOf(states, capacity);
            WorkToken[] nextTokens = Arrays.copyOf(tokens, capacity);
            Runnable[] nextCallbacks = Arrays.copyOf(callbacks, capacity);
            Runnable[] nextReleases = Arrays.copyOf(releases, capacity);
            Admission[] nextAdmissions = Arrays.copyOf(admissions, capacity);
            WorkHandle[] nextHandles = handles == null ? null : Arrays.copyOf(handles, capacity);
            slots = nextSlots; states = nextStates; tokens = nextTokens;
            callbacks = nextCallbacks; releases = nextReleases;
            admissions = nextAdmissions; handles = nextHandles;
        }

        private void checkProducer() {
            if (Thread.currentThread() != producer) throw new IllegalStateException("Offers batch used outside its producer thread");
        }

        private void checkNotSubmitting() {
            if (inSubmit) throw new IllegalStateException("Offers batch cannot be mutated during submit");
        }
    }

    /**
     * Batched admission. Each offer goes through {@link #admitLocked} exactly as per-item offers do;
     * the lock is left only where the per-item path runs code outside it: a caller-supplied release
     * of the item an offer terminated, and posting a wakeup. Both then run at the same position in
     * the sequence as they would per item, so failures close the mailbox before the next offer.
     */
    private int admitAll(Offers batch, boolean unexposed) {
        // On the owner thread a posted wakeup runs inline (it requests the frame), so it must run
        // right after the offer that armed it. When the scheduler is already scheduled or draining,
        // marking the channel pending needs no driver call and stays inside the current lock.
        boolean inline = owner.isOwnerThread();
        int size = batch.size;
        if (closed || admissionClosedByScopeOrParent()) {
            rejectClosedRemaining(batch, 0, size);
            return 0;
        }
        int index = 0;
        int accepted = 0;
        Signal deferred = null;
        while (index < size) {
            WorkHandle replaced = null;
            Signal dispatch = null;
            synchronized (lock) {
                while (index < size) {
                    int current = index++;
                    Slot slot = batch.slots[current];
                    WorkToken token = batch.tokens[current];
                    if ((batch.states[current] && (slot == null || slot.mailboxIdentity != identity)) || token.scope != scope) {
                        batch.admissions[current] = Admission.UNSUPPORTED;
                        continue;
                    }
                    Admission admission = admitLocked(batch.states[current] ? slot : null, token,
                            batch.callbacks[current], batch.releases[current], unexposed);
                    batch.admissions[current] = admission;
                    WorkHandle admitted = admittedHandle;
                    WorkHandle terminated = admittedReplaced;
                    Signal wake = admittedDispatch;
                    admittedHandle = null; admittedReplaced = null; admittedDispatch = null;
                    if (admitted != null) {
                        accepted++;
                        if (!unexposed) batch.handles[current] = admitted;
                    }
                    if (terminated != null) {
                        replaced = terminated;
                        dispatch = wake;
                        break;
                    }
                    if (wake != null) {
                        if (inline) {
                            if (!channel.tryMarkPendingIfScheduled()) {
                                dispatch = wake;
                                break;
                            }
                        } else {
                            deferred = wake;
                        }
                    }
                }
            }
            if (deferred != null) {
                post(deferred);
                deferred = null;
            }
            Throwable failure = release(replaced);
            if (failure != null) {
                failClosed(failure);
            } else if (dispatch != null) {
                if (inline && replaced == null) requestFrameInline();
                else post(dispatch);
            }
            if (index < size && (closed || admissionClosedByScopeOrParent())) {
                rejectClosedRemaining(batch, index, size);
                break;
            }
        }
        return accepted;
    }

    private void rejectClosedRemaining(Offers batch, int start, int size) {
        for (int current = start; current < size; current++) {
            Slot slot = batch.slots[current];
            WorkToken token = batch.tokens[current];
            batch.admissions[current] = ((batch.states[current] && (slot == null || slot.mailboxIdentity != identity))
                    || token.scope != scope)
                    ? Admission.UNSUPPORTED
                    : Admission.REJECTED_CLOSED;
        }
    }

    private void requestFrameInline() {
        if (closed || admissionClosedByScopeOrParent()) return;
        try { channel.requestFrame(); }
        catch (Throwable failure) { failClosed(failure); }
    }

    private boolean hasWorkLocked() { return !stateQueue.isEmpty() || !commands.isEmpty(); }
    private Signal requestSignalLocked() {
        if (signalPending || paused || closed || admissionClosedByScopeOrParent() || !hasWorkLocked()) return null;
        signalPending = true;
        if (signal == null) signal = new Signal();
        return signal;
    }
    private void post(Signal pending) {
        if (pending == null) return;
        if (owner.isOwnerThread()) { pending.run(); return; }
        boolean accepted;
        try { accepted = owner.post(pending); }
        catch (Throwable failure) { failClosed(failure); return; }
        if (!accepted) { failClosed(new IllegalStateException("Owner dispatcher rejected mailbox wakeup")); return; }
        // Do not owner.remove(pending) here: the signal instance is shared, so a producer that
        // re-arms it between this post and the check would lose its wakeup. Signal.run re-checks
        // signalPending/paused/closed and exits without requesting a frame, so a stale wakeup is
        // only one wasted runnable, never a lost wakeup.
    }

    private final class Signal implements Runnable {
        @Override public void run() {
            owner.checkOwner();
            synchronized (lock) {
                if (closed || paused || !signalPending || admissionClosedByScopeOrParent()) return;
            }
            try { channel.requestFrame(); }
            catch (Throwable failure) { failClosed(failure); }
        }
    }

    private int drain(FrameTick tick, int quota) {
        owner.checkOwner();
        // Reentrancy is unreachable through the public contract (FrameScheduler.schedule never
        // requests a frame while one is draining, and every delivery is owner-thread checked), but
        // a reentrant drain must never touch the instance buffer, so it falls back to a local list.
        // The flag is saved and restored, not cleared: while any outer drain is still iterating the
        // instance buffer, a nested exit must leave draining set, or a second nested call would
        // reuse and clear the list the outer loop is still walking.
        boolean wasDraining = draining;
        boolean reusing = !draining;
        List<WorkHandle> batch = reusing ? drainBatch : new ArrayList<>(quota);
        draining = true;
        int drained = 0;
        int executedCount = 0;
        boolean batchCleared = false;
        try {
            synchronized (lock) {
                if (reusing) batch.clear();
                else {
                    if (nestedBatches == null) nestedBatches = new ArrayList<>(2);
                    nestedBatches.add(batch);
                }
                if (closed || paused || admissionClosedByScopeOrParent()) {
                    if (admissionClosedByScopeOrParent()) signalPending = false;
                    if (!reusing && nestedBatches != null) nestedBatches.remove(batch);
                    batchCleared = true;
                    return 0;
                }
                if (!hasWorkLocked() && afterExtract == null && beforeFinish == null) {
                    signalPending = false;
                    if (!reusing && nestedBatches != null) nestedBatches.remove(batch);
                    batchCleared = true;
                    return 0;
                }
                while (batch.size() < quota && hasWorkLocked()) {
                    WorkHandle item;
                    if (!commands.isEmpty() && (commandTurn || stateQueue.isEmpty())) item = commands.removeFirst();
                    else {
                        Slot slot = stateQueue.removeFirst();
                        slot.queued = false;
                        item = slot.latest;
                    }
                    commandTurn = !commandTurn;
                    item.flags |= (FLAG_EXTRACTED | FLAG_IN_BATCH);
                    extractedCount++;
                    batch.add(item);
                }
                drained = batch.size();
                if (reusing && drained > drainBatchCapacity) drainBatchCapacity = drained;
            }
            try {
                if (afterExtract != null) afterExtract.run();
                boolean deadlineActive = tick != null && tick.hasDeadline();
                boolean ranCommand = false;
                int clockStride = 1;
                int clockCountdown = 0;
                long lastClockSample = 0L;
                boolean hasClockSample = false;
                for (int i = 0; i < drained; i++) {
                    WorkHandle item = batch.get(i);
                    if (closed) break;
                    if (i > 0 && deadlineActive) {
                        // Guarantee states never starve commands: allow at least one pending command
                        // to advance even after the frame budget expires.
                        boolean allowFirstCommand = !ranCommand && (item.flags & FLAG_STATE) == 0;
                        if (allowFirstCommand) {
                            if (clockCountdown > 0) clockCountdown--;
                        } else if (clockCountdown > 0) {
                            clockCountdown--;
                        } else {
                            long now = System.nanoTime();
                            long remaining = tick.workBudgetNanosOr(now, DEADLINE_RESERVE_NANOS, 1L);
                            if (remaining == 0L) {
                                synchronized (lock) {
                                    requeueRemainingLocked(batch, i, drained);
                                }
                                break;
                            }
                            long prevStep = hasClockSample ? Math.max(0L, now - lastClockSample) : Long.MAX_VALUE;
                            lastClockSample = now;
                            hasClockSample = true;
                            if (prevStep < ADAPTIVE_FAST_STEP_NANOS && remaining > ADAPTIVE_NEAR_DEADLINE_NANOS) {
                                if (clockStride < ADAPTIVE_MAX_STRIDE) clockStride++;
                                clockCountdown = clockStride - 1;
                            } else {
                                clockStride = 1;
                                clockCountdown = 0;
                            }
                        }
                    }
                    if ((item.flags & FLAG_STATE) == 0) ranCommand = true;
                    executedCount++;
                    execute(item);
                }
            } finally {
                if (beforeFinish != null) beforeFinish.run();
                boolean again;
                synchronized (lock) {
                    finishBatchLocked(batch, reusing);
                    batchCleared = true;
                    again = !closed && !paused && !admissionClosedByScopeOrParent() && hasWorkLocked();
                    if (!again) signalPending = false;
                }
                if (again) {
                    try { channel.requestFrame(); }
                    catch (Throwable failure) { failClosed(failure); }
                }
            }
        } finally {
            draining = wasDraining;
            if (!batchCleared) {
                synchronized (lock) {
                    finishBatchLocked(batch, reusing);
                }
            }
        }
        return executedCount;
    }

    /** Re-queues unexecuted extracted items at the head of their respective queues under {@link #lock}. */
    private void requeueRemainingLocked(List<WorkHandle> batch, int start, int end) {
        if (closed) return;
        for (int j = end - 1; j >= start; j--) {
            WorkHandle item = batch.get(j);
            if (item.outcome != OUTCOME_PENDING) continue;
            if ((item.flags & FLAG_EXTRACTED) != 0) {
                item.flags &= ~FLAG_EXTRACTED;
                extractedCount--;
            }
            if ((item.flags & FLAG_STATE) == 0) {
                if (!paused) commands.addFirst(item);
            } else {
                Slot slot = (Slot) item.slotOrPrev;
                if (slot != null && slot.latest == item && !slot.queued) {
                    stateQueue.addFirst(slot);
                    slot.queued = true;
                }
            }
        }
    }

    /** Clears batch references and recycles terminal poolable handles strictly under {@link #lock}. */
    private void finishBatchLocked(List<WorkHandle> batch, boolean reusing) {
        for (int i = 0, n = batch.size(); i < n; i++) {
            WorkHandle item = batch.get(i);
            item.flags &= ~FLAG_IN_BATCH;
            if (!closed && item.outcome != OUTCOME_PENDING && item.outcome != OUTCOME_RUNNING) {
                recycleLocked(item);
            }
        }
        batch.clear();
        if (reusing) {
            if (drainBatchCapacity > SHRINK_HIGH_WATERMARK && !hasWorkLocked()) {
                drainBatch.trimToSize();
                drainBatch.ensureCapacity(SHRINK_TARGET_CAPACITY);
                drainBatchCapacity = SHRINK_TARGET_CAPACITY;
            }
        } else if (nestedBatches != null) {
            nestedBatches.remove(batch);
        }
    }

    private void execute(WorkHandle item) {
        Runnable action = null;
        WorkHandle terminated = null;
        ErrorSink capturedSink = failures.sink();
        synchronized (lock) {
            if (item.outcome != OUTCOME_PENDING) return;
            if (closed) terminated = terminateLocked(item, OUTCOME_CLOSED, null, true);
            else if (!scope.isCurrentUnchecked(item.token)
                    || (parentScope != null && parentScope.admissionClosed())) {
                terminated = terminateLocked(item, OUTCOME_STALE, null, true);
            } else if (paused && (item.flags & FLAG_STATE) != 0) {
                if ((item.flags & FLAG_EXTRACTED) != 0) {
                    item.flags &= ~FLAG_EXTRACTED;
                    extractedCount--;
                }
                Slot slot = (Slot) item.slotOrPrev;
                if (slot.latest == item && !slot.queued) {
                    stateQueue.addLast(slot);
                    slot.queued = true;
                }
                return;
            }
            else if (paused || !scope.isActiveUnchecked()) terminated = terminateLocked(item, OUTCOME_INACTIVE, null, true);
            else {
                if ((item.flags & FLAG_EXTRACTED) != 0) {
                    item.flags &= ~FLAG_EXTRACTED;
                    extractedCount--;
                }
                if ((item.flags & FLAG_STATE) == 0) pendingCommands--;
                else {
                    Slot slot = (Slot) item.slotOrPrev;
                    if (slot.latest == item) { slot.latest = null; pendingStates--; }
                }
                item.outcome = OUTCOME_RUNNING;
                action = item.action;
                item.slotOrPrev = null; item.action = null; item.token = null;
            }
        }
        if (terminated != null) {
            Throwable failure = release(terminated);
            if (failure != null) failClosed(failure, capturedSink);
            return;
        }
        // Once RUNNING and detached from all queues, only the owner thread mutates item;
        // cancel() sees RUNNING and returns ALREADY_RUNNING without modifying item.
        Throwable failure = null;
        try { action.run(); } catch (Throwable error) { failure = error; }
        Runnable rel = item.release;
        item.release = null;
        if (rel != null && rel != NOOP_RELEASE) {
            try { rel.run(); }
            catch (Throwable releaseFailure) { failure = Failures.combine(failure, releaseFailure); }
        }
        item.mailboxOrFailure = failure;
        item.outcome = failure == null ? OUTCOME_COMPLETED : OUTCOME_FAILED;
        if (failure != null) failClosed(failure, capturedSink);
    }

    /**
     * Terminates one handle and returns it carrying its release callback, or null when the handle
     * was already terminal. The handle is the queued item, so no per-termination wrapper is
     * allocated and the release callback survives on the handle until {@link #release} runs it.
     */
    private WorkHandle terminateLocked(WorkHandle item, byte result, Throwable failure, boolean removeStatePosition) {
        byte previous = item.outcome;
        if (previous != OUTCOME_PENDING && previous != OUTCOME_RUNNING) return null;
        if (previous == OUTCOME_PENDING) {
            // Unlink in O(1) while holding the lock. Commands live either in the intrusive FIFO
            // (commands) or in the active drain batch (FLAG_EXTRACTED); states live on Slot.latest.
            boolean wasExtracted = (item.flags & FLAG_EXTRACTED) != 0;
            if (wasExtracted) {
                item.flags &= ~FLAG_EXTRACTED;
                extractedCount--;
            }
            if ((item.flags & FLAG_STATE) == 0) {
                if (!wasExtracted) commands.remove(item);
                pendingCommands--;
            } else {
                Slot slot = (Slot) item.slotOrPrev;
                if (slot.queued && removeStatePosition && slot.latest == item) {
                    stateQueue.remove(slot);
                    slot.queued = false;
                }
                if (slot.latest == item) {
                    slot.latest = null;
                    pendingStates--;
                }
            }
        }
        // Detach from the mailbox and publish failure before outcome flips terminal; release stays until release(handle) runs it.
        item.slotOrPrev = null; item.nextLink = null; item.action = null; item.token = null;
        item.mailboxOrFailure = failure;
        item.outcome = result;
        return item;
    }

    /** Test-only seam invoked between the idle decision and the wake cancellation. */
    Runnable idleWakeProbe;

    private Throwable release(WorkHandle handle) {
        if (handle == null) return null;
        Runnable callback = handle.release;
        handle.release = null;
        if (callback == null || callback == NOOP_RELEASE) return null;
        try { callback.run(); return null; }
        catch (Throwable failure) {
            handle.mailboxOrFailure = Failures.combine(handle.failure(), failure);
            handle.outcome = OUTCOME_FAILED;
            return failure;
        }
    }

    private Cancellation cancel(WorkHandle item) {
        WorkHandle terminated;
        boolean cancelFrame = false;
        boolean needsIdleWake = false;
        synchronized (lock) {
            if (item.outcome == OUTCOME_RUNNING) return Cancellation.ALREADY_RUNNING;
            if (item.outcome != OUTCOME_PENDING) return Cancellation.ALREADY_TERMINAL;
            terminated = terminateLocked(item, OUTCOME_CANCELLED, null, true);
            if (terminated != null && terminated.release == NOOP_RELEASE && idleWakeProbe == null) {
                terminated.release = null;
                terminated = null;
                if (!hasWorkLocked() && extractedCount == 0) {
                    signalPending = false;
                    cancelFrame = owner.isOwnerThread();
                }
            } else {
                needsIdleWake = true;
            }
        }
        Throwable failure = terminated != null ? release(terminated) : null;
        if (failure != null) {
            failClosed(failure);
        } else if (needsIdleWake) {
            cancelIdleWake();
        } else if (cancelFrame) {
            try { channel.cancelPending(); }
            catch (Throwable error) { failClosed(error); }
        }
        return Cancellation.CANCELLED;
    }

    private void cancelIdleWake() {
        boolean ownerThread = owner.isOwnerThread();
        boolean idle;
        synchronized (lock) {
            if (hasWorkLocked() || extractedCount > 0) return;
            // Clearing the flag is enough: the shared Signal instance may already have been
            // re-armed by a concurrent producer, and removing it by identity would delete that
            // new wakeup and stall the mailbox permanently. A stale run exits on the flag.
            signalPending = false;
            idle = ownerThread;
        }
        // Test seam: runs after the idle decision and before any further action, so a test can
        // deterministically interleave a producer re-arming the shared wakeup here.
        Runnable probe = idleWakeProbe;
        if (probe != null) {
            probe.run();
            // Re-check: a producer that re-armed the wakeup (or an inline dispatcher that already ran
            // it) may have requested a frame; cancelling here would drop that fresh request.
            if (ownerThread) {
                synchronized (lock) { idle = !signalPending && !hasWorkLocked() && extractedCount == 0; }
            }
        }
        if (idle) {
            try { channel.cancelPending(); }
            catch (Throwable failure) { failClosed(failure); }
        }
    }

    /**
     * Pauses or resumes draining on the owner thread (idempotent when unchanged). Pausing keeps
     * queued latest-state entries for delivery on resume, terminates pending commands as
     * {@link Outcome#INACTIVE}, and cancels any pending frame request.
     */
    public void setPaused(boolean value) {
        owner.checkOwner();
        Signal wake = null;
        Signal dispatch = null;
        List<WorkHandle> cancelled = null;
        synchronized (lock) {
            if (closed || paused == value) return;
            paused = value;
            if (paused) {
                wake = signalPending ? signal : null;
                signalPending = false;
                while (commands.head != null) {
                    WorkHandle terminal = terminateLocked(commands.head, OUTCOME_INACTIVE, null, true);
                    if (terminal != null) {
                        if (terminal.release == NOOP_RELEASE) {
                            terminal.release = null;
                            recycleLocked(terminal);
                        } else {
                            if (cancelled == null) cancelled = new ArrayList<>();
                            cancelled.add(terminal);
                        }
                    }
                }
                if (extractedCount > 0) {
                    cancelled = pauseExtractedCommandsLocked(drainBatch, cancelled);
                    if (nestedBatches != null) {
                        for (int b = 0, nb = nestedBatches.size(); b < nb; b++) {
                            cancelled = pauseExtractedCommandsLocked(nestedBatches.get(b), cancelled);
                        }
                    }
                }
            } else dispatch = requestSignalLocked();
        }
        Throwable failure = null;
        if (paused) {
            if (wake != null) {
                try { owner.remove(wake); } catch (Throwable error) { failure = Failures.combine(failure, error); }
            }
            try { channel.cancelPending(); } catch (Throwable error) { failure = Failures.combine(failure, error); }
        }
        failure = Failures.combine(failure, releaseAll(cancelled));
        if (failure != null) failClosed(failure);
        else post(dispatch);
    }

    private List<WorkHandle> pauseExtractedCommandsLocked(List<WorkHandle> batch, List<WorkHandle> cancelled) {
        for (int i = 0, n = batch.size(); i < n; i++) {
            WorkHandle item = batch.get(i);
            if ((item.flags & (FLAG_EXTRACTED | FLAG_STATE)) == FLAG_EXTRACTED) {
                WorkHandle terminal = terminateLocked(item, OUTCOME_INACTIVE, null, true);
                if (terminal != null) {
                    if (terminal.release == NOOP_RELEASE) {
                        terminal.release = null;
                        // Still has FLAG_IN_BATCH; drain's finishBatchLocked will recycle it safely.
                    } else {
                        if (cancelled == null) cancelled = new ArrayList<>();
                        cancelled.add(terminal);
                    }
                }
            }
        }
        return cancelled;
    }

    /** Returns the current number of queued state slots. Thread-safe; callable from any thread. */
    public int pendingStateCount() { synchronized (lock) { return pendingStates; } }
    /** Returns the current number of queued commands. Thread-safe; callable from any thread. */
    public int pendingCommandCount() { synchronized (lock) { return pendingCommands; } }
    /** Returns {@code true} once this mailbox has closed or faulted. Thread-safe; callable from any thread. */
    public boolean isClosed() { return closed; }
    public Throwable lastFailure() { return failures.last(); }
    /** Registers a single owner-thread close listener invoked during owner-thread cleanup. */
    public void onClose(Runnable listener) {
        owner.checkOwner();
        synchronized (lock) {
            if (closed) throw new IllegalStateException("Mailbox closed: it was closed directly, or together with its scope or frame channel, and a closed mailbox cannot be reopened. Create a new mailbox from the live scope instead of keeping this reference.");
            if (closeListener != null) throw new IllegalStateException("Mailbox already has a close owner");
            closeListener = Objects.requireNonNull(listener, "listener");
        }
    }
    /** Registers a single owner-level teardown listener independent of the public {@link #onClose(Runnable)} slot. */
    public void setOwnerCloseListener(Runnable listener) {
        owner.checkOwner();
        synchronized (lock) {
            if (closed) throw new IllegalStateException("Mailbox closed: it was closed directly, or together with its scope or frame channel, and a closed mailbox cannot be reopened. Create a new mailbox from the live scope instead of keeping this reference.");
            if (ownerCloseListener != null) throw new IllegalStateException("Mailbox already has an owner close listener");
            ownerCloseListener = Objects.requireNonNull(listener, "listener");
        }
    }

    private Throwable releaseAll(List<WorkHandle> terminals) {
        if (terminals == null) return null;
        Throwable first = null;
        for (int i = 0, n = terminals.size(); i < n; i++) {
            Throwable failure = release(terminals.get(i));
            if (failure != null) {
                first = Failures.combine(first, failure);
            }
        }
        return first;
    }

    private void failClosed(Throwable failure) {
        failClosed(failure, null);
    }

    private void failClosed(Throwable failure, ErrorSink fallbackSink) {
        ErrorSink sink = failures.sink();
        if (sink == null) sink = fallbackSink;
        terminateAll(OUTCOME_FAILED, failure);
        failures.reportTo(sink, failure);
    }

    private void terminateAll(byte outcome, Throwable reason) {
        ErrorSink sink = failures.sink();
        Signal wake;
        List<WorkHandle> terminals = null;
        synchronized (lock) {
            wake = signalPending ? signal : null; signalPending = false;
            closed = true;
            freeHead = null;
            freeCount = 0;
            // Preserve the deterministic drain order (stateQueue -> commands -> extracted).
            // All three sets are mutually disjoint, so no deduplicating set is needed.
            while (stateQueue.head != null) {
                Slot slot = stateQueue.removeFirst();
                slot.queued = false;
                WorkHandle queued = slot.latest;
                if (queued != null) {
                    slot.latest = null;
                    pendingStates--;
                    queued.slotOrPrev = null; queued.nextLink = null; queued.action = null; queued.token = null;
                    queued.mailboxOrFailure = reason;
                    queued.outcome = outcome;
                    if (terminals == null) terminals = new ArrayList<>();
                    terminals.add(queued);
                }
            }
            while (commands.head != null) {
                WorkHandle terminal = terminateLocked(commands.head, outcome, reason, true);
                if (terminal != null) {
                    if (terminals == null) terminals = new ArrayList<>();
                    terminals.add(terminal);
                }
            }
            if (extractedCount > 0) {
                terminals = terminateBatchLocked(drainBatch, outcome, reason, terminals);
                if (nestedBatches != null) {
                    for (int b = 0, nb = nestedBatches.size(); b < nb; b++) {
                        terminals = terminateBatchLocked(nestedBatches.get(b), outcome, reason, terminals);
                    }
                }
            }
            pendingStates = 0;
            pendingCommands = 0;
            extractedCount = 0;
        }
        Throwable cleanup = null;
        try { if (wake != null) owner.remove(wake); } catch (Throwable failure) { cleanup = failure; }
        Throwable payload = releaseAll(terminals);
        cleanup = Failures.combine(cleanup, payload);
        if (owner.isOwnerThread()) {
            cleanup = Failures.combine(cleanup, ownerCleanup());
        } else {
            // A producer thread can reach failClosed (release, dispatcher rejection, cancel). The
            // channel and registration must still be released on the owner; the cleanup result is
            // reported through the captured sink because the field is cleared below.
            ErrorSink deferredSink = sink;
            try {
                boolean accepted = owner.post(() -> {
                    Throwable deferred = ownerCleanup();
                    if (deferred != null) failures.reportTo(deferredSink, deferred);
                });
                if (!accepted) {
                    cleanup = Failures.combine(cleanup,
                            new IllegalStateException("Owner dispatcher rejected deferred mailbox cleanup"));
                }
            } catch (Throwable failure) {
                cleanup = Failures.combine(cleanup, failure);
            }
        }
        failures.clearSink();
        if (cleanup != null) failures.reportTo(sink, cleanup);
    }

    private List<WorkHandle> terminateBatchLocked(List<WorkHandle> batch, byte outcome, Throwable reason, List<WorkHandle> terminals) {
        for (int i = 0, n = batch.size(); i < n; i++) {
            WorkHandle item = batch.get(i);
            if ((item.flags & FLAG_EXTRACTED) != 0) {
                WorkHandle terminal = terminateLocked(item, outcome, reason, true);
                if (terminal != null) {
                    if (terminals == null) terminals = new ArrayList<>();
                    terminals.add(terminal);
                }
            }
        }
        return terminals;
    }

    @Override public void close() { owner.checkOwner(); terminateAll(OUTCOME_CLOSED, null); }

    /** Owner-thread release of the frame channel, lifecycle registration and close listeners. */
    private Throwable ownerCleanup() {
        boolean clean;
        Runnable ownerListener;
        Runnable listener;
        synchronized (lock) {
            clean = !ownerCleanupDone; ownerCleanupDone = true;
            ownerListener = ownerCloseListener; ownerCloseListener = null;
            listener = closeListener; closeListener = null;
        }
        if (!clean) return null;
        Throwable cleanup = null;
        try { channel.close(); } catch (Throwable failure) { cleanup = Failures.combine(cleanup, failure); }
        if (registration != null) {
            try { scope.release(registration); } catch (Throwable failure) { cleanup = Failures.combine(cleanup, failure); }
        }
        try { if (ownerListener != null) ownerListener.run(); }
        catch (Throwable failure) { cleanup = Failures.combine(cleanup, failure); }
        try { if (listener != null) listener.run(); }
        catch (Throwable failure) { cleanup = Failures.combine(cleanup, failure); }
        return cleanup;
    }

    public static final class Slot {
        private final Object mailboxIdentity;
        /** Latest pending or extracted state handle for this slot; guarded by the mailbox lock. */
        WorkHandle latest;
        /** True while this slot occupies a position in the state drain queue; drain order marker. */
        boolean queued;
        /** Intrusive stateQueue links; membership is tracked by {@link #queued}. */
        private Slot previousLink;
        private Slot nextLink;
        private Slot(Object identity) { mailboxIdentity = identity; }
    }
    public static final class Submission {
        private final Admission admission;
        private final WorkHandle handle;
        Submission(Admission admission, WorkHandle handle) { this.admission = admission; this.handle = handle; }
        public Admission admission() { return admission; }
        public WorkHandle handle() { return handle; }
        public boolean accepted() { return handle != null; }
    }
    /**
     * One queued work item and its public handle. The handle is the item: it carries the slot/link,
     * token, action and release payload while queued, compacted to 48 bytes (CompressedOops) by
     * sharing strictly disjoint fields across lifecycle phases. Payload fields are private and are
     * cleared on termination.
     */
    public static final class WorkHandle {
        private long sequence;
        private volatile byte outcome;
        private byte flags;
        /** {@link BoundedMailbox} while live (PENDING/RUNNING); {@link Throwable} or null once terminal. */
        private volatile Object mailboxOrFailure;
        /** {@link Slot} for state handles; previous {@link WorkHandle} link for queued commands. */
        private Object slotOrPrev;
        /** Next {@link WorkHandle} link in {@link #commands} or in {@link #freeHead} when recycled. */
        private WorkHandle nextLink;
        private WorkToken token;
        private Runnable action;
        /** Release callback carried from termination until it runs; never exposed to callers. */
        private Runnable release;

        private WorkHandle(long sequence, BoundedMailbox mailbox, Slot slot, WorkToken token,
                           Runnable action, Runnable release, byte flags) {
            this.sequence = sequence;
            this.flags = flags;
            this.slotOrPrev = slot;
            this.token = token;
            this.action = action;
            this.release = release;
            this.mailboxOrFailure = mailbox;
            this.outcome = OUTCOME_PENDING;
        }

        void reset(long sequence, BoundedMailbox mailbox, Slot slot, WorkToken token,
                   Runnable action, Runnable release, byte flags) {
            this.sequence = sequence;
            this.flags = flags;
            this.slotOrPrev = slot;
            this.nextLink = null;
            this.token = token;
            this.action = action;
            this.release = release;
            this.mailboxOrFailure = mailbox;
            this.outcome = OUTCOME_PENDING;
        }

        public long sequence() { return sequence; }
        public Outcome outcome() { return OUTCOMES[outcome]; }
        public Throwable failure() {
            Object current = mailboxOrFailure;
            return current instanceof Throwable ? (Throwable) current : null;
        }
        public Cancellation cancel() {
            Object current = mailboxOrFailure;
            if (!(current instanceof BoundedMailbox)) return Cancellation.ALREADY_TERMINAL;
            return ((BoundedMailbox) current).cancel(this);
        }
    }

    /**
     * Intrusive doubly-linked FIFO of command {@link WorkHandle}s. Add, poll and arbitrary remove
     * are all O(1) and allocation-free, so a producer thread never scans a queue while holding the
     * lock. Command handles never carry a {@link Slot}, so {@link WorkHandle#slotOrPrev} holds the
     * previous link.
     */
    static final class HandleQueue {
        WorkHandle head;
        WorkHandle tail;

        boolean isEmpty() { return head == null; }
        WorkHandle peekLast() { return tail; }

        void addFirst(WorkHandle node) {
            node.slotOrPrev = null;
            node.nextLink = head;
            if (head == null) tail = node; else head.slotOrPrev = node;
            head = node;
        }

        void addLast(WorkHandle node) {
            node.slotOrPrev = tail;
            node.nextLink = null;
            if (tail == null) head = node; else tail.nextLink = node;
            tail = node;
        }

        WorkHandle removeFirst() {
            WorkHandle node = head;
            if (node == null) return null;
            head = node.nextLink;
            if (head == null) tail = null; else head.slotOrPrev = null;
            node.slotOrPrev = null; node.nextLink = null;
            return node;
        }

        void remove(WorkHandle node) {
            WorkHandle prev = (WorkHandle) node.slotOrPrev;
            WorkHandle next = node.nextLink;
            if (prev == null) head = next; else prev.nextLink = next;
            if (next == null) tail = prev; else next.slotOrPrev = prev;
            node.slotOrPrev = null; node.nextLink = null;
        }

        void clear() { head = null; tail = null; }
    }

    /**
     * Intrusive doubly-linked FIFO of {@link Slot}, used for the state drain order. A slot belongs to
     * the queue exactly while {@link Slot#queued} is set, so removal needs no separate membership tag.
     */
    static final class SlotQueue {
        Slot head;
        Slot tail;

        boolean isEmpty() { return head == null; }

        void addFirst(Slot node) {
            node.previousLink = null;
            node.nextLink = head;
            if (head == null) tail = node; else head.previousLink = node;
            head = node;
        }

        void addLast(Slot node) {
            node.previousLink = tail;
            node.nextLink = null;
            if (tail == null) head = node; else tail.nextLink = node;
            tail = node;
        }

        Slot removeFirst() {
            Slot node = head;
            if (node == null) return null;
            head = node.nextLink;
            if (head == null) tail = null; else head.previousLink = null;
            node.previousLink = null; node.nextLink = null;
            return node;
        }

        void remove(Slot node) {
            if (node.previousLink == null) head = node.nextLink;
            else node.previousLink.nextLink = node.nextLink;
            if (node.nextLink == null) tail = node.previousLink;
            else node.nextLink.previousLink = node.previousLink;
            node.previousLink = null; node.nextLink = null;
        }

        void clear() { head = null; tail = null; }
    }
}
