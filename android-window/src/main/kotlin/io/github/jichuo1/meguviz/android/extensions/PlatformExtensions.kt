// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.extensions

import android.annotation.TargetApi
import android.app.Dialog
import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.view.Window
import android.widget.Toast
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Android API level constants and version checks, including Android 16+ (API 36+) full minor
 * version checks via [isAtLeastFull].
 */
object AndroidVersion {
    const val P = 28
    const val Q = 29
    const val R = 30
    const val S = 31
    const val S_V2 = 32
    const val T = 33
    const val U = 34
    const val V = 35
    const val BAKLAVA = 36
    /** Current runtime [Build.VERSION.SDK_INT]. */
    val code: Int get() = Build.VERSION.SDK_INT

    /** Returns `true` when `Build.VERSION.SDK_INT >= target`. */
    @ChecksSdkIntAtLeast(parameter = 0)
    fun isAtLeast(target: Int): Boolean = Build.VERSION.SDK_INT >= target
    /** Returns `true` when `Build.VERSION.SDK_INT < target`. */
    fun isLessThan(target: Int): Boolean = Build.VERSION.SDK_INT < target
    /** Returns `true` when `Build.VERSION.SDK_INT <= target`. */
    fun isAtMost(target: Int): Boolean = Build.VERSION.SDK_INT <= target

    /**
     * Checks whether the runtime SDK is at least `major.minor` without touching
     * `Build.VERSION.SDK_INT_FULL` on devices below API 36 (for example
     * `AndroidVersion.isAtLeastFull(37, 2)` for API 37.2).
     *
     * @throws IllegalArgumentException if `major < 0` or `minor` is outside `0..99_999`.
     */
    fun isAtLeastFull(major: Int, minor: Int): Boolean {
        require(major >= 0 && minor in 0 until 100_000) { "Invalid SDK version: $major.$minor" }
        if (Build.VERSION.SDK_INT > major) return true
        if (Build.VERSION.SDK_INT < major) return false
        if (minor == 0) return true
        return Build.VERSION.SDK_INT >= 36 &&
            Build.VERSION.SDK_INT_FULL.toLong() >= major.toLong() * 100_000L + minor.toLong()
    }
}

/** Package version code as a [Long] (`longVersionCode` on API 28+, `versionCode` on API 27). */
val PackageInfo.versionCodeCompat: Long
    @Suppress("DEPRECATION")
    get() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

/** Returns `true` when this [Configuration] has night mode active (`UI_MODE_NIGHT_YES`). */
val Configuration.isUiInNightMode: Boolean
    get() = uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

/** Zero-boxing dp-to-px conversion for [Int]; preserves negative layout sentinels and truncates toward zero. */
fun Int.toPx(context: Context): Int = toPx(context.resources)

/** Zero-boxing dp-to-px conversion for [Int]; preserves negative layout sentinels and truncates toward zero. */
fun Int.toPx(resources: Resources): Int = if (this >= 0) (this * resources.displayMetrics.density).toInt() else this

/** Zero-boxing dp-to-px conversion for [Float]; preserves negative layout sentinels. */
fun Float.toPx(context: Context): Float = toPx(context.resources)

/** Zero-boxing dp-to-px conversion for [Float]; preserves negative layout sentinels. */
fun Float.toPx(resources: Resources): Float = if (this >= 0f) this * resources.displayMetrics.density else this

/** Generic dp-to-px conversion for [Long]/[Double]; prefer primitive [Int]/[Float] overloads on hot paths. */
fun <N : Number> N.toPx(context: Context): N = toPx(context.resources)

/** Generic dp-to-px conversion for [Long]/[Double]; prefer primitive [Int]/[Float] overloads on hot paths. */
fun <N : Number> N.toPx(resources: Resources): N = dpToPixels(this, resources.displayMetrics.density)

@Suppress("UNCHECKED_CAST")
internal fun <N : Number> dpToPixels(value: N, density: Float): N {
    return when (value) {
        is Int -> if (value >= 0) (value * density).toInt() else value
        is Long -> if (value >= 0L) (value.toDouble() * density.toDouble()).toLong() else value
        is Float -> if (value >= 0f) value * density else value
        is Double -> if (value >= 0.0) value * density.toDouble() else value
        else -> error("Supported dimension types: Int, Long, Float, Double.")
    } as N
}

/** Platform sp-to-px conversion retaining modern nonlinear font scaling. Negative sp is not a sentinel. */
fun Float.spToPx(resources: Resources): Float =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, this, resources.displayMetrics)

/** Shows a toast on the main thread only; no background queue is created. Off-main callers must use their owned scheduler. */
fun Context.toast(message: CharSequence, duration: Int = Toast.LENGTH_SHORT) {
    check(Looper.myLooper() === Looper.getMainLooper()) { "Toast must be shown on the main thread." }
    Toast.makeText(this, message, duration).show()
}

/** Shows a toast using `view.context`; main thread only. */
fun View.toast(message: CharSequence, duration: Int = Toast.LENGTH_SHORT) = context.toast(message, duration)
/** Shows a toast using `window.context`; main thread only. */
fun Window.toast(message: CharSequence, duration: Int = Toast.LENGTH_SHORT) = context.toast(message, duration)
/** Shows a toast using `dialog.context`; main thread only. */
fun Dialog.toast(message: CharSequence, duration: Int = Toast.LENGTH_SHORT) = context.toast(message, duration)

/** Enables [component], always folding [PackageManager.DONT_KILL_APP] into any extra [flags]. */
fun PackageManager.enableComponent(component: ComponentName, vararg flags: Int) {
    setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
        flags.fold(PackageManager.DONT_KILL_APP) { result, flag -> result or flag })
}

/** Disables [component], always folding [PackageManager.DONT_KILL_APP] into any extra [flags]. */
fun PackageManager.disableComponent(component: ComponentName, vararg flags: Int) {
    setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        flags.fold(PackageManager.DONT_KILL_APP) { result, flag -> result or flag })
}

/**
 * Effective activity/alias availability, including the application's enabled state.
 * DEFAULT consults manifest information; disabled states are never reported enabled.
 * Missing activity/alias propagates PackageManager.NameNotFoundException.
 */
fun PackageManager.isActivityComponentEnabled(component: ComponentName): Boolean {
    val info = if (Build.VERSION.SDK_INT >= 33) {
        try {
            PackageManagerApi33.getActivityInfo(this, component)
        } catch (_: UnsupportedOperationException) {
            @Suppress("DEPRECATION")
            getActivityInfo(component, PackageManager.MATCH_DISABLED_COMPONENTS)
        }
    } else {
        @Suppress("DEPRECATION")
        getActivityInfo(component, PackageManager.MATCH_DISABLED_COMPONENTS)
    }
    val applicationEnabled = effectiveEnabled(
        getApplicationEnabledSetting(component.packageName), info.applicationInfo.enabled
    )
    return applicationEnabled && effectiveEnabled(getComponentEnabledSetting(component), info.enabled)
}

@TargetApi(33)
private object PackageManagerApi33 {
    fun getActivityInfo(packageManager: PackageManager, component: ComponentName): ActivityInfo =
        packageManager.getActivityInfo(
            component,
            PackageManager.ComponentInfoFlags.of(PackageManager.MATCH_DISABLED_COMPONENTS.toLong())
        )
}

internal fun effectiveEnabled(setting: Int, manifestEnabled: Boolean): Boolean = when (setting) {
    PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> manifestEnabled
    PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
    else -> false
}

/** Observe only: never installs a listener or consumes host insets. Null means unavailable. */
fun View.rootStatusBarInsetTopOrNull(): Int? =
    ViewCompat.getRootWindowInsets(this)?.getInsets(WindowInsetsCompat.Type.statusBars())?.top
