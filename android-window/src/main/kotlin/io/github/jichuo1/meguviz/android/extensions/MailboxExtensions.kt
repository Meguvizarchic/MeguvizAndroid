// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.extensions

import io.github.jichuo1.meguviz.android.runtime.core.BoundedMailbox

/**
 * Stages the offers written in [block] and submits them as one batch; returns how many were
 * accepted or replaced. Per-offer results stay readable through [BoundedMailbox.Offers.admission]
 * and [BoundedMailbox.Offers.handle].
 *
 * ```
 * val accepted = offers.submitBatch {
 *     state(slot, token) { applyLatest(value) }
 *     command(token) { log("applied") }
 * }
 * ```
 *
 * The function is inline: [block] is compiled into the caller, so the call itself allocates
 * nothing beyond the Runnables the staged offers need anyway. If [block] throws, nothing is
 * submitted and the partly staged batch is cleared.
 *
 * [block] is `crossinline`: a non-local `return` out of it would skip the submit and leave the
 * staged offers in the buffer for the next batch to pick up, so the compiler rejects it. To stop
 * staging early write `return@submitBatch`; what was staged so far is then submitted.
 *
 * Kotlin only. From Java the extension is visible as a static method taking a `Function1`, which
 * would allocate a function object per call; stage offers with `offers.state(...)` /
 * `offers.command(...)` and call `offers.submit()` directly instead. That path has identical
 * admission and release semantics and needs no wrapper object.
 */
inline fun BoundedMailbox.Offers.submitBatch(crossinline block: BoundedMailbox.Offers.() -> Unit): Int {
    clear()
    try {
        block()
    } catch (failure: Throwable) {
        try {
            clear()
        } catch (cleanup: Throwable) {
            if (cleanup !== failure) failure.addSuppressed(cleanup)
        }
        throw failure
    }
    return submit()
}
