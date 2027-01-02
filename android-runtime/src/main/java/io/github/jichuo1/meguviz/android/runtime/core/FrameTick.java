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
    private final boolean hasPresentation;
    private final long deadlineNanos;
    private final long expectedPresentationNanos;

    FrameTick(long sequence, long frameTimeNanos, Long deadlineNanos, Long expectedPresentationNanos) {
        this.sequence = sequence;
        this.frameTimeNanos = frameTimeNanos;
        this.hasDeadline = deadlineNanos != null;
        this.hasPresentation = expectedPresentationNanos != null;
        this.deadlineNanos = this.hasDeadline ? deadlineNanos : 0L;
        this.expectedPresentationNanos = this.hasPresentation ? expectedPresentationNanos : 0L;
    }

    FrameTick(long sequence, long frameTimeNanos, boolean hasDeadline, long deadlineNanos, long expectedPresentationNanos) {
        this.sequence = sequence;
        this.frameTimeNanos = frameTimeNanos;
        this.hasDeadline = hasDeadline;
        this.hasPresentation = hasDeadline && expectedPresentationNanos > 0L;
        this.deadlineNanos = hasDeadline ? deadlineNanos : 0L;
        this.expectedPresentationNanos = this.hasPresentation ? expectedPresentationNanos : 0L;
    }

    public long sequence() { return sequence; }
    public long frameTimeNanos() { return frameTimeNanos; }
    /** True when the platform supplied a usable deadline for this frame. */
    public boolean hasDeadline() { return hasDeadline; }
    /** Unboxed deadline in nanoseconds, or {@code fallback} when no platform deadline was supplied. */
    public long deadlineNanosOr(long fallback) { return hasDeadline ? deadlineNanos : fallback; }
    /** Unboxed expected presentation time in nanoseconds, or {@code fallback} when unavailable. */
    public long expectedPresentationNanosOr(long fallback) { return hasPresentation ? expectedPresentationNanos : fallback; }
    /**
     * Boxed platform deadline in nanoseconds, or {@code null} when unknown. On per-frame hot paths
     * prefer {@link #hasDeadline()} and {@link #deadlineNanosOr(long)} to avoid {@link Long} boxing.
     */
    public Long deadlineNanos() { return hasDeadline ? deadlineNanos : null; }
    /**
     * Boxed expected presentation time in nanoseconds, or {@code null} when unavailable. On
     * per-frame hot paths prefer {@link #expectedPresentationNanosOr(long)} to avoid {@link Long} boxing.
     */
    public Long expectedPresentationNanos() { return hasPresentation ? expectedPresentationNanos : null; }
    /** {@code "platform-vsync"} when a usable platform deadline is present, otherwise {@code "unknown"}. */
    public String budgetSource() { return hasDeadline ? "platform-vsync" : "unknown"; }

    /**
     * Unboxed advisory work budget with an explicit positive reservation for platform work, or
     * {@code fallback} when no platform deadline was supplied. Preferred over
     * {@link #workBudgetNanos(long, long)} on per-frame hot paths to avoid {@link Long} boxing.
     */
    public long workBudgetNanosOr(long nowNanos, long reserveNanos, long fallback) {
        if (reserveNanos <= 0) throw new IllegalArgumentException("Positive platform reservation required");
        if (!hasDeadline) return fallback;
        if (deadlineNanos <= nowNanos) return 0L;
        long remaining = deadlineNanos - nowNanos;
        if (remaining < 0L) remaining = Long.MAX_VALUE;
        return remaining <= reserveNanos ? 0L : remaining - reserveNanos;
    }

    /**
     * Safe advisory budget with an explicit positive reservation for platform work, or {@code null}
     * if unknown. On per-frame hot paths prefer {@link #workBudgetNanosOr(long, long, long)} to
     * avoid {@link Long} boxing.
     */
    public Long workBudgetNanos(long nowNanos, long reserveNanos) {
        if (reserveNanos <= 0) throw new IllegalArgumentException("Positive platform reservation required");
        if (!hasDeadline) return null;
        return workBudgetNanosOr(nowNanos, reserveNanos, 0L);
    }
}
