// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.extensions

import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/**
 * Solid text color shortcut. Setting skips [TextView.setTextColor] when the existing
 * `textColors` is non-stateful and already matches `value`.
 */
var TextView.textColor: Int
    get() = currentTextColor
    set(value) {
        val colors = textColors
        if (colors != null && !colors.isStateful && currentTextColor == value) return
        setTextColor(value)
    }

/** Returns `text.toString()`, or `""` when `text` is `null`. */
fun TextView.textToString(): String = text?.toString() ?: ""

/** Returns the child at [index] cast to [V], throwing [IllegalStateException] if absent or of another type. */
@JvmName("typedChild")
inline fun <reified V : View> ViewGroup.child(index: Int): V =
    getChildAt(index) as? V ?: error("Child at $index is absent or has the wrong type.")

/** Returns the child at [index], throwing [IllegalStateException] if absent. */
fun ViewGroup.child(index: Int): View = child<View>(index)

/** Returns the child at [index] cast to [V], or `null` if absent or of another type. */
@JvmName("typedChildOrNull")
inline fun <reified V : View> ViewGroup.childOrNull(index: Int): V? = getChildAt(index) as? V

/** Returns the child at [index], or `null` if absent. */
fun ViewGroup.childOrNull(index: Int): View? = childOrNull<View>(index)

/** Returns the first child cast to [V], or `null` if absent or of another type. */
inline fun <reified V : View> ViewGroup.firstChildOrNull(): V? = childOrNull<V>(0)

/** Returns the first child, or `null` when this [ViewGroup] has no children. */
val ViewGroup.firstChildOrNull: View? get() = getChildAt(0)

/** Returns `parent` cast to [V], or `null` if detached or of another type. */
@JvmName("typedParentOrNull")
inline fun <reified V : ViewGroup> View.parentOrNull(): V? = parent as? V

/** Returns `parent` as a [ViewGroup], or `null` if detached or non-[ViewGroup]. */
fun View.parentOrNull(): ViewGroup? = parent as? ViewGroup

/** Removes this view from its parent [ViewGroup] if attached to one; otherwise no-op. */
fun View.removeSelf() { (parent as? ViewGroup)?.removeView(this) }

/** Updates symmetric horizontal/vertical padding in pixels; negative axes retain existing absolute edges. */
fun View.updatePadding(horizontal: Int = -1, vertical: Int = -1) {
    if (horizontal < 0 && vertical < 0) return
    setPadding(
        if (horizontal >= 0) horizontal else paddingLeft,
        if (vertical >= 0) vertical else paddingTop,
        if (horizontal >= 0) horizontal else paddingRight,
        if (vertical >= 0) vertical else paddingBottom
    )
}

/**
 * Updates symmetric horizontal/vertical margins in pixels on these params only; the owner decides
 * when to request layout. Updating `horizontal >= 0` clears AOSP relative margins
 * (`marginStart`/`marginEnd`) so RTL layout resolution does not overwrite absolute edges.
 */
fun ViewGroup.MarginLayoutParams.updateMargins(horizontal: Int = -1, vertical: Int = -1) {
    if (horizontal < 0 && vertical < 0) return
    val nextLeft = if (horizontal >= 0) horizontal else leftMargin
    val nextTop = if (vertical >= 0) vertical else topMargin
    val nextRight = if (horizontal >= 0) horizontal else rightMargin
    val nextBottom = if (vertical >= 0) vertical else bottomMargin
    if (horizontal >= 0 && isMarginRelative) {
        marginStart = Int.MIN_VALUE
        marginEnd = Int.MIN_VALUE
        setMargins(nextLeft, nextTop, nextRight, nextBottom)
    } else {
        leftMargin = nextLeft
        topMargin = nextTop
        rightMargin = nextRight
        bottomMargin = nextBottom
    }
}

/**
 * Updates symmetric horizontal/vertical margins in pixels on this view's
 * [ViewGroup.MarginLayoutParams]. Clears AOSP relative margins when updating `horizontal >= 0`,
 * skips reassigning `layoutParams` when values are unchanged (avoiding redundant `requestLayout()`),
 * and is a no-op if `layoutParams` is missing or not a [ViewGroup.MarginLayoutParams].
 */
fun View.updateMargins(horizontal: Int = -1, vertical: Int = -1) {
    if (horizontal < 0 && vertical < 0) return
    val params = layoutParams as? ViewGroup.MarginLayoutParams ?: return
    val nextLeft = if (horizontal >= 0) horizontal else params.leftMargin
    val nextTop = if (vertical >= 0) vertical else params.topMargin
    val nextRight = if (horizontal >= 0) horizontal else params.rightMargin
    val nextBottom = if (vertical >= 0) vertical else params.bottomMargin
    val clearRelative = horizontal >= 0 && params.isMarginRelative
    if (!clearRelative && params.leftMargin == nextLeft && params.topMargin == nextTop &&
        params.rightMargin == nextRight && params.bottomMargin == nextBottom) return
    if (clearRelative) {
        params.marginStart = Int.MIN_VALUE
        params.marginEnd = Int.MIN_VALUE
        params.setMargins(nextLeft, nextTop, nextRight, nextBottom)
    } else {
        params.leftMargin = nextLeft
        params.topMargin = nextTop
        params.rightMargin = nextRight
        params.bottomMargin = nextBottom
    }
    layoutParams = params
}

/**
 * Sets all four absolute margins in pixels. Clears AOSP relative margins if present, skips
 * reassigning `layoutParams` when unchanged (avoiding redundant `requestLayout()`), and is a no-op
 * when `layoutParams` is missing or not a [ViewGroup.MarginLayoutParams].
 */
fun View.setMargins(left: Int, top: Int, right: Int, bottom: Int) {
    val params = layoutParams as? ViewGroup.MarginLayoutParams ?: return
    val clearRelative = params.isMarginRelative
    if (!clearRelative && params.leftMargin == left && params.topMargin == top &&
        params.rightMargin == right && params.bottomMargin == bottom) return
    if (clearRelative) {
        params.marginStart = Int.MIN_VALUE
        params.marginEnd = Int.MIN_VALUE
    }
    params.setMargins(left, top, right, bottom)
    layoutParams = params
}

/** Sets uniform margins in pixels on all four sides; see [setMargins]. */
fun View.setMargins(size: Int) = setMargins(size, size, size, size)
