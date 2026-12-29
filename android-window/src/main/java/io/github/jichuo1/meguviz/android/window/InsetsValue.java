// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.window;

import androidx.annotation.NonNull;
import java.util.Objects;

/** Immutable physical edges in pixels. */
public final class InsetsValue {
    @NonNull public static final InsetsValue ZERO = new InsetsValue(0, 0, 0, 0);
    public final int left, top, right, bottom;
    public InsetsValue(int left, int top, int right, int bottom) {
        this.left = left; this.top = top; this.right = right; this.bottom = bottom;
    }
    /**
     * Edge-wise sum using {@link Math#addExact(int, int)}. Reuses {@code this}, {@code other}, or
     * {@link #ZERO} without allocating when either operand or the result is all zeros.
     *
     * @throws ArithmeticException on 32-bit signed integer overflow.
     */
    @NonNull public InsetsValue plus(@NonNull InsetsValue other) {
        Objects.requireNonNull(other, "other");
        if (other.left == 0 && other.top == 0 && other.right == 0 && other.bottom == 0) return this;
        if (left == 0 && top == 0 && right == 0 && bottom == 0) return other;
        int l = Math.addExact(left, other.left);
        int t = Math.addExact(top, other.top);
        int r = Math.addExact(right, other.right);
        int b = Math.addExact(bottom, other.bottom);
        if (l == 0 && t == 0 && r == 0 && b == 0) return ZERO;
        return new InsetsValue(l, t, r, b);
    }

    /** Edge-wise maximum; reuses {@code this}, {@code other}, or {@link #ZERO} without allocating when dominated. */
    @NonNull public InsetsValue max(@NonNull InsetsValue other) {
        Objects.requireNonNull(other, "other");
        int l = Math.max(left, other.left);
        int t = Math.max(top, other.top);
        int r = Math.max(right, other.right);
        int b = Math.max(bottom, other.bottom);
        if (l == left && t == top && r == right && b == bottom) return this;
        if (l == other.left && t == other.top && r == other.right && b == other.bottom) return other;
        if (l == 0 && t == 0 && r == 0 && b == 0) return ZERO;
        return new InsetsValue(l, t, r, b);
    }
    @Override public boolean equals(Object other) {
        if (!(other instanceof InsetsValue)) return false;
        InsetsValue value = (InsetsValue) other;
        return left == value.left && top == value.top && right == value.right && bottom == value.bottom;
    }
    @Override public int hashCode() {
        int h = left;
        h = 31 * h + top;
        h = 31 * h + right;
        return 31 * h + bottom;
    }
}
