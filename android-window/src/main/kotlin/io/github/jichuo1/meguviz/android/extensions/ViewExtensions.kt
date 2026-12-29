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

var TextView.textColor: Int
    get() = currentTextColor
    set(value) {
        val colors = textColors
        if (colors != null && !colors.isStateful && currentTextColor == value) return
        setTextColor(value)
    }

fun TextView.textToString(): String = text?.toString() ?: ""

@JvmName("typedChild")
inline fun <reified V : View> ViewGroup.child(index: Int): V =
    getChildAt(index) as? V ?: error("Child at $index is absent or has the wrong type.")

fun ViewGroup.child(index: Int): View = child<View>(index)

@JvmName("typedChildOrNull")
inline fun <reified V : View> ViewGroup.childOrNull(index: Int): V? = getChildAt(index) as? V

fun ViewGroup.childOrNull(index: Int): View? = childOrNull<View>(index)

inline fun <reified V : View> ViewGroup.firstChildOrNull(): V? = childOrNull<V>(0)

val ViewGroup.firstChildOrNull: View? get() = getChildAt(0)

@JvmName("typedParentOrNull")
inline fun <reified V : ViewGroup> View.parentOrNull(): V? = parent as? V

fun View.parentOrNull(): ViewGroup? = parent as? ViewGroup

fun View.removeSelf() { (parent as? ViewGroup)?.removeView(this) }

/** Negative axes retain their existing absolute edges. Values are pixels. */
fun View.updatePadding(horizontal: Int = -1, vertical: Int = -1) {
    if (horizontal < 0 && vertical < 0) return
    setPadding(
        if (horizontal >= 0) horizontal else paddingLeft,
        if (vertical >= 0) vertical else paddingTop,
        if (horizontal >= 0) horizontal else paddingRight,
        if (vertical >= 0) vertical else paddingBottom
    )
}

/** Mutates parameters only; their owner decides when to request layout. */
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

/** Wrong or missing LayoutParams are a no-op, matching the migrated entry. */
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

fun View.setMargins(size: Int) = setMargins(size, size, size, size)
