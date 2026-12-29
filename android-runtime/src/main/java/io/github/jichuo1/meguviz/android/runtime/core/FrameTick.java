// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.core;

/** Copied frame values; no platform frame object survives a callback. */
public final class FrameTick {
    private final long sequence;
    private final long frameTimeNanos;
    private final boolean hasDeadline;
    private final long deadlineNanos;
    private final long expectedPresentationNanos;

    FrameTick(long sequence, long frameTimeNanos, Long deadlineNanos, Long expectedPresentationNanos) {
        this.sequence = sequence;
        this.frameTimeNanos = frameTimeNanos;
        this.hasDeadline = deadlineNanos != null;
        this.deadlineNanos = this.hasDeadline ? deadlineNanos : 0L;
        this.expectedPresentationNanos = expectedPresentationNanos != null ? expectedPresentationNanos : 0L;
    }

    FrameTick(long sequence, long frameTimeNanos, boolean hasDeadline, long deadlineNanos, long expectedPresentationNanos) {
        this.sequence = sequence;
        this.frameTimeNanos = frameTimeNanos;
        this.hasDeadline = hasDeadline;
        this.deadlineNanos = hasDeadline ? deadlineNanos : 0L;
        this.expectedPresentationNanos = hasDeadline ? expectedPresentationNanos : 0L;
    }

    public long sequence() { return sequence; }
    public long frameTimeNanos() { return frameTimeNanos; }
    /** True when the platform supplied a usable deadline for this frame. */
    public boolean hasDeadline() { return hasDeadline; }
    /** Unboxed deadline in nanoseconds, or {@code fallback} when no platform deadline was supplied. */
    public long deadlineNanosOr(long fallback) { return hasDeadline ? deadlineNanos : fallback; }
    public Long deadlineNanos() { return hasDeadline ? deadlineNanos : null; }
    public Long expectedPresentationNanos() { return hasDeadline ? expectedPresentationNanos : null; }
    public String budgetSource() { return hasDeadline ? "platform-vsync" : "unknown"; }
    /** Safe advisory budget with an explicit positive reservation for platform work, or null if unknown. */
    public Long workBudgetNanos(long nowNanos, long reserveNanos) {
        if (reserveNanos <= 0) throw new IllegalArgumentException("Positive platform reservation required");
        if (!hasDeadline) return null;
        if (deadlineNanos <= nowNanos) return 0L;
        long remaining;
        try { remaining = Math.subtractExact(deadlineNanos, nowNanos); }
        catch (ArithmeticException overflow) { remaining = Long.MAX_VALUE; }
        return remaining <= reserveNanos ? 0L : remaining - reserveNanos;
    }
}
