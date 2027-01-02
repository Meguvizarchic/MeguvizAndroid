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

/** One platform driver, stable batches and rotating service opportunities. */
public final class FrameScheduler implements AutoCloseable {
    @FunctionalInterface public interface FrameWork { int drain(FrameTick tick, int quota); }
    /** Aligned with UiScheduler's fixed 1ms platform tail reserve to avoid double deduction on nested loops. */
    private static final long DEADLINE_RESERVE_NANOS = 1_000_000L;
    private static final int SHRINK_MIN_LENGTH = 64;
    private static final int SHRINK_FLOOR_LENGTH = 16;
    private static final int SHRINK_HYSTERESIS_FRAMES = 8;

    private final OwnerDispatcher owner;
    private final FrameDriver driver;
    private final Failures failures;
    private final int globalQuota;
    private final List<FrameChannel> channels = new ArrayList<>();
    private final FrameDriver.Callback frameCallback = new FrameDriver.Callback() {
        @Override public void onFrame(long time) { FrameScheduler.this.onFrame(time, false, 0L, 0L); }
        @Override public void onFrame(long time, long deadline, long presentation) {
            FrameScheduler.this.onFrame(time, true, deadline, presentation);
        }
    };
    private boolean scheduled;
    private boolean draining;
    private boolean closed;
    private int pendingCount;
    /** Pending bitmask for channels at indices 0..63; enables O(pending) dispatch on the single-word fast path. */
    private long pendingBits;
    /** Lazily allocated overflow pending words for channels at indices >= 64. */
    private long[] extraPendingBits;
    private int lowWatermarkFrames;
    private int cursor;
    private long sequence;
    /** Reused per-frame snapshot buffer; grows with the channel count. Package-private for contract tests. */
    BatchEntry[] batchEntries = new BatchEntry[0];

    /** Creates an owner-thread frame scheduler backed by {@code driver} with a positive per-frame {@code globalQuota}. */
    public FrameScheduler(OwnerDispatcher owner, FrameDriver driver, ErrorSink sink, int globalQuota) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.driver = Objects.requireNonNull(driver, "driver");
        failures = new Failures(sink);
        if (globalQuota <= 0) throw new IllegalArgumentException("Positive global quota required, got " + globalQuota);
        this.globalQuota = globalQuota;
        owner.checkOwner();
    }

    /**
     * Opens a frame channel with a positive per-frame {@code quota} on the owner thread.
     * {@code identity} is compared by reference ({@code ==}) to prevent duplicate channels for the
     * same logical owner. Up to 64 channels use a single-word bitmask for O(pending) dispatch;
     * larger counts expand seamlessly to multi-word {@code long[]} bitsets.
     */
    public FrameChannel openChannel(Object identity, FrameWork callback, int quota) {
        owner.checkOwner();
        if (closed) throw new IllegalStateException("Scheduler closed: openChannel() was refused because this FrameScheduler is closed. A closed scheduler cannot be reopened; create a new one for the new owner.");
        if (quota <= 0) throw new IllegalArgumentException("Positive channel quota required, got " + quota);
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(callback, "callback");
        for (int i = 0, n = channels.size(); i < n; i++) {
            if (channels.get(i).identity == identity) throw new IllegalStateException("Owner already has a frame driver channel");
        }
        int index = channels.size();
        FrameChannel channel = new FrameChannel(this, owner, identity, callback, quota, index);
        channels.add(channel);
        return channel;
    }

    private long getPendingWord(int word) {
        if (word == 0) return pendingBits;
        int extraIndex = word - 1;
        return extraPendingBits != null && extraIndex < extraPendingBits.length ? extraPendingBits[extraIndex] : 0L;
    }

    private void setPendingWord(int word, long value) {
        if (word == 0) {
            pendingBits = value;
            return;
        }
        int extraIndex = word - 1;
        if (value == 0L && (extraPendingBits == null || extraIndex >= extraPendingBits.length)) return;
        ensureExtraWords(extraIndex + 1);
        extraPendingBits[extraIndex] = value;
    }

    private void ensureExtraWords(int needed) {
        if (extraPendingBits == null) {
            extraPendingBits = new long[Math.max(1, needed)];
        } else if (extraPendingBits.length < needed) {
            extraPendingBits = Arrays.copyOf(extraPendingBits, needed);
        }
    }

    private void markPending(FrameChannel channel) {
        if (!channel.pending) {
            channel.pending = true;
            pendingCount++;
            int idx = channel.index;
            if (idx >= 0 && idx < 64) {
                pendingBits |= (1L << idx);
            } else if (idx >= 64) {
                int extraIndex = (idx - 64) >>> 6;
                ensureExtraWords(extraIndex + 1);
                extraPendingBits[extraIndex] |= (1L << (idx & 63));
            }
        }
    }

    private void clearPending(FrameChannel channel) {
        if (channel.pending) {
            channel.pending = false;
            pendingCount--;
            int idx = channel.index;
            if (idx >= 0 && idx < 64) {
                pendingBits &= ~(1L << idx);
            } else if (idx >= 64 && extraPendingBits != null) {
                int extraIndex = (idx - 64) >>> 6;
                if (extraIndex < extraPendingBits.length) {
                    extraPendingBits[extraIndex] &= ~(1L << (idx & 63));
                }
            }
        }
    }

    private void removeChannel(FrameChannel channel) {
        int idx = channel.index;
        if (idx < 0 || idx >= channels.size() || channels.get(idx) != channel) return;
        channel.index = -1;
        channels.remove(idx);
        int remaining = channels.size();
        for (int i = idx; i < remaining; i++) channels.get(i).index = i;
        int maxWord = remaining == 0 ? 0 : (remaining >>> 6);
        if (extraPendingBits != null && maxWord < extraPendingBits.length) maxWord = extraPendingBits.length;
        int startWord = idx >>> 6;
        int bit = idx & 63;
        long current = getPendingWord(startWord);
        long lowMask = bit == 0 ? 0L : (1L << bit) - 1L;
        long nextBit0 = startWord + 1 <= maxWord ? (getPendingWord(startWord + 1) & 1L) : 0L;
        setPendingWord(startWord, (current & lowMask) | ((current >>> 1) & ~lowMask) | (nextBit0 << 63));
        for (int word = startWord + 1; word <= maxWord; word++) {
            long wordBits = getPendingWord(word);
            long carry = word + 1 <= maxWord ? (getPendingWord(word + 1) & 1L) : 0L;
            setPendingWord(word, (wordBits >>> 1) | (carry << 63));
        }
        if (remaining <= 64) {
            extraPendingBits = null;
        } else if (extraPendingBits != null) {
            int neededWords = (remaining - 1) >>> 6;
            if (neededWords < extraPendingBits.length) {
                extraPendingBits = Arrays.copyOf(extraPendingBits, neededWords);
            }
        }
    }

    private boolean hasPending() {
        return pendingCount > 0;
    }

    private void schedule() {
        if (closed || scheduled || draining || pendingCount == 0) return;
        scheduled = true;
        boolean accepted;
        try { accepted = driver.request(frameCallback); }
        catch (Throwable failure) {
            scheduled = false;
            ErrorSink sink = failures.sink();
            try { close(); }
            catch (Throwable cleanup) { failure = Failures.combine(failure, cleanup); }
            failures.reportTo(sink, failure);
            throw new IllegalStateException("Frame driver failed", failure);
        }
        if (!accepted) {
            scheduled = false;
            close();
            throw new IllegalStateException("Frame driver rejected request");
        }
    }

    private int snapshotWord(long bits, int wordBase, BatchEntry[] batch, int count) {
        while (bits != 0L) {
            int bit = Long.numberOfTrailingZeros(bits);
            bits &= bits - 1L;
            FrameChannel channel = channels.get(wordBase + bit);
            channel.pending = false;
            pendingCount--;
            BatchEntry entry = batch[count];
            if (entry == null) { entry = new BatchEntry(); batch[count] = entry; }
            entry.reset(channel, channel.cancellation);
            count++;
        }
        return count;
    }

    private void onFrame(long time, boolean hasDeadline, long deadline, long presentation) {
        owner.checkOwner();
        if (closed || !scheduled) return;
        scheduled = false;
        // Reentrancy is unreachable through the public contract (schedule never requests a frame
        // while one is draining), but a reentrant delivery must never share the instance snapshot
        // buffer, so it falls back to a private array. The flag is saved and restored, not cleared:
        // while any outer frame is still walking the instance buffer, a nested exit must leave
        // draining set, or a second nested delivery would reuse and overwrite the outer snapshot.
        boolean wasDraining = draining;
        boolean reusing = !draining;
        draining = true;
        int size = channels.size();
        int start = size == 0 ? 0 : cursor % size;
        BatchEntry[] batch = reusing ? batchEntries : new BatchEntry[0];
        if (batch.length < size) {
            BatchEntry[] grown = new BatchEntry[size];
            batch = grown;
            if (reusing) {
                batchEntries = grown;
                lowWatermarkFrames = 0;
            }
        }
        int count = 0;
        if (pendingCount > 0) {
            if (size <= 64) {
                long bits = pendingBits;
                pendingBits = 0L;
                long high = bits & (-1L << start);
                count = snapshotWord(high, 0, batch, count);
                long low = start == 0 ? 0L : (bits & ((1L << start) - 1L));
                count = snapshotWord(low, 0, batch, count);
            } else {
                int wordCount = (size + 63) >>> 6;
                int startWord = start >>> 6;
                int startBit = start & 63;
                long firstWordBits = getPendingWord(startWord);
                setPendingWord(startWord, 0L);
                long high = firstWordBits & (-1L << startBit);
                count = snapshotWord(high, startWord << 6, batch, count);
                for (int word = startWord + 1; word < wordCount && pendingCount > 0; word++) {
                    long bits = getPendingWord(word);
                    if (bits != 0L) {
                        setPendingWord(word, 0L);
                        count = snapshotWord(bits, word << 6, batch, count);
                    }
                }
                for (int word = 0; word < startWord && pendingCount > 0; word++) {
                    long bits = getPendingWord(word);
                    if (bits != 0L) {
                        setPendingWord(word, 0L);
                        count = snapshotWord(bits, word << 6, batch, count);
                    }
                }
                if (pendingCount > 0 && startBit != 0) {
                    long low = firstWordBits & ((1L << startBit) - 1L);
                    count = snapshotWord(low, startWord << 6, batch, count);
                }
            }
        }
        int firstDeferred = -1;
        Throwable primary = null;
        try {
            if (count > 0) {
                int remaining = globalQuota;
                boolean executed = false;
                boolean budgetExhausted = false;
                FrameTick tick = new FrameTick(++sequence, time, hasDeadline, deadline, presentation);
                for (int index = 0; index < count; index++) {
                    BatchEntry entry = batch[index];
                    FrameChannel channel = entry.channel;
                    if (closed) break;
                    entry.processed = true;
                    if (channel.callback == null || entry.cancellation != channel.cancellation) continue;
                    if (remaining == 0 || budgetExhausted) {
                        if (firstDeferred < 0) firstDeferred = channel.index;
                        markPending(channel);
                        continue;
                    }
                    if (executed && hasDeadline
                            && tick.workBudgetNanosOr(System.nanoTime(), DEADLINE_RESERVE_NANOS, 1L) == 0L) {
                        budgetExhausted = true;
                        if (firstDeferred < 0) firstDeferred = channel.index;
                        markPending(channel);
                        continue;
                    }
                    int quota = Math.min(remaining, channel.quota);
                    executed = true;
                    try {
                        int consumed = channel.callback.drain(tick, quota);
                        if (consumed < 0 || consumed > quota) throw new IllegalStateException("Frame callback violated quota");
                        remaining -= Math.max(1, consumed);
                    } catch (Throwable failure) {
                        remaining -= quota;
                        // A throwing close listener must not hide the original drain failure.
                        try { channel.close(); }
                        catch (Throwable cleanup) { failure = Failures.combine(failure, cleanup); }
                        failures.report(failure);
                    }
                }
            }
        } catch (Throwable error) {
            primary = error;
            throw error;
        } finally {
            draining = wasDraining;
            for (int index = 0; index < count; index++) {
                BatchEntry entry = batch[index];
                if (!entry.processed && entry.channel.callback != null && entry.cancellation == entry.channel.cancellation) {
                    if (firstDeferred < 0) firstDeferred = entry.channel.index;
                    markPending(entry.channel);
                }
                // Drop the channel reference so a closed or replaced channel is never retained.
                entry.channel = null;
            }
            int currentSize = channels.size();
            if (currentSize > 0) {
                cursor = firstDeferred >= 0 ? firstDeferred % currentSize : (start + 1) % currentSize;
            } else {
                cursor = 0;
            }
            if (reusing && !closed) {
                if (batchEntries.length >= SHRINK_MIN_LENGTH && channels.size() * 4 <= batchEntries.length) {
                    lowWatermarkFrames++;
                    if (lowWatermarkFrames >= SHRINK_HYSTERESIS_FRAMES) {
                        int target = Math.max(SHRINK_FLOOR_LENGTH, channels.size() * 2);
                        if (target < batchEntries.length) {
                            batchEntries = Arrays.copyOf(batchEntries, target);
                        }
                        lowWatermarkFrames = 0;
                    }
                } else {
                    lowWatermarkFrames = 0;
                }
            }
            if (primary == null) {
                schedule();
            } else {
                try { schedule(); }
                catch (Throwable secondary) {
                    if (secondary != primary && primary.getSuppressed().length < 8) primary.addSuppressed(secondary);
                }
            }
        }
    }

    public int channelCount() { owner.checkOwner(); return channels.size(); }
    public boolean hasScheduledFrame() { owner.checkOwner(); return scheduled; }
    public Throwable lastFailure() { return failures.last(); }

    @Override public void close() {
        owner.checkOwner();
        if (closed) return;
        closed = true;
        ErrorSink sink = failures.sink();
        Throwable first = null;
        try { if (scheduled) driver.remove(frameCallback); } catch (Throwable failure) { first = failure; }
        scheduled = false;
        if (!channels.isEmpty()) {
            for (FrameChannel channel : new ArrayList<>(channels)) {
                try { channel.close(); }
                catch (Throwable failure) {
                    first = Failures.combine(first, failure);
                }
            }
            channels.clear();
        }
        pendingCount = 0;
        pendingBits = 0L;
        extraPendingBits = null;
        lowWatermarkFrames = 0;
        // Replace the snapshot buffer wholesale; an in-flight onFrame keeps its own local array.
        batchEntries = new BatchEntry[0];
        failures.clearSink();
        if (first != null) failures.reportTo(sink, first);
    }

    private static final class BatchEntry {
        private FrameChannel channel;
        private long cancellation;
        private boolean processed;
        private void reset(FrameChannel channel, long cancellation) {
            this.channel = channel; this.cancellation = cancellation; this.processed = false;
        }
    }

    /** Owner-thread frame delivery channel belonging to a {@link FrameScheduler}. */
    public static final class FrameChannel implements AutoCloseable {
        private FrameScheduler scheduler;
        private final OwnerDispatcher owner;
        private Object identity;
        private FrameWork callback;
        private final int quota;
        private int index;
        private boolean pending;
        private long cancellation;
        private Runnable closeListener;
        private FrameChannel(FrameScheduler scheduler, OwnerDispatcher owner, Object identity, FrameWork callback, int quota, int index) {
            this.scheduler = scheduler; this.owner = owner;
            this.identity = identity; this.callback = callback; this.quota = quota; this.index = index;
        }
        /** Returns {@code true} once this channel or its scheduler has closed. Owner thread only. */
        public boolean isClosed() { owner.checkOwner(); return callback == null; }
        /** Registers a single owner-thread close listener invoked when this channel or its scheduler closes. */
        public void onClose(Runnable listener) {
            owner.checkOwner();
            if (callback == null) throw new IllegalStateException("Frame channel closed: the channel (or its scheduler) is already closed, so listeners and frame requests are refused. Open a new channel with openChannel().");
            if (closeListener != null) throw new IllegalStateException("Close listener already owned");
            closeListener = Objects.requireNonNull(listener, "listener");
        }
        /** Marks this channel dirty and schedules a platform frame if none is pending. Owner thread only. */
        public void requestFrame() {
            owner.checkOwner();
            if (callback == null || scheduler == null || scheduler.closed) throw new IllegalStateException("Frame channel closed: the channel (or its scheduler) is already closed, so listeners and frame requests are refused. Open a new channel with openChannel().");
            scheduler.markPending(this); scheduler.schedule();
        }
        /**
         * Marks this channel pending without invoking the driver when the scheduler already has a
         * frame scheduled or is currently draining on the owner thread.
         */
        boolean tryMarkPendingIfScheduled() {
            if (!owner.isOwnerThread() || callback == null || scheduler == null || scheduler.closed) return false;
            if (!scheduler.scheduled && !scheduler.draining) return false;
            scheduler.markPending(this);
            return true;
        }
        /** Clears any pending request on this channel and unregisters the driver callback if no channel remains dirty. */
        public void cancelPending() {
            owner.checkOwner();
            cancellation++;
            if (pending) {
                if (scheduler != null) scheduler.clearPending(this);
                else pending = false;
            }
            if (scheduler != null && scheduler.scheduled && !scheduler.hasPending()) {
                try { scheduler.driver.remove(scheduler.frameCallback); } finally { scheduler.scheduled = false; }
            }
        }
        /** Closes this channel idempotently on the owner thread and invokes any registered {@link #onClose} listener. */
        @Override public void close() {
            owner.checkOwner();
            if (callback == null) return;
            callback = null; identity = null;
            Runnable listener = closeListener; closeListener = null;
            Throwable first = null;
            try { cancelPending(); } catch (Throwable failure) { first = failure; }
            FrameScheduler previous = scheduler; scheduler = null;
            if (previous != null) previous.removeChannel(this);
            try { if (listener != null) listener.run(); }
            catch (Throwable failure) {
                first = Failures.combine(first, failure);
            }
            if (first != null) {
                Failures.rethrowFatal(first);
                if (first instanceof Error) throw (Error) first;
                if (first instanceof RuntimeException) throw (RuntimeException) first;
                throw new IllegalStateException("Frame channel cleanup failed", first);
            }
        }
    }
}
