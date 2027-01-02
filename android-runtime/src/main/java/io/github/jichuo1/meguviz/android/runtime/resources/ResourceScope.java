// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.resources;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Build;
import android.util.TypedValue;
import android.view.Display;
import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher;
import java.util.Objects;

/** Owns only the supplied local/window Context; it never substitutes the application theme. */
public final class ResourceScope implements AutoCloseable {
    private final OwnerDispatcher owner;
    private final ResourceState state;
    private final Configuration observedConfig;
    private int observedDisplayId;
    private Context context;
    private Resources.Theme observedTheme;

    public ResourceScope(OwnerDispatcher owner, Context context, String namespace, int capacity) {
        this.owner = Objects.requireNonNull(owner, "owner"); owner.checkOwner();
        this.context = Objects.requireNonNull(context, "context");
        observedTheme = context.getTheme();
        Configuration currentConfig = context.getResources().getConfiguration();
        observedConfig = new Configuration(currentConfig);
        observedDisplayId = captureDisplayId(context);
        state = new ResourceState(owner, namespace, captureSnapshot(currentConfig, observedDisplayId), capacity);
    }
    public ResourceState state() { owner.checkOwner(); return state; }
    /** Tests actual resource-object identity for adapters bound to this domain. */
    public boolean owns(Resources resources) {
        owner.checkOwner(); requireContext(); return context.getResources() == resources;
    }
    /**
     * Re-reads the context's {@link Configuration}, display ID, and {@link Resources.Theme}
     * identity on the owner thread, invalidating {@link #state()} epochs only when values changed.
     */
    public void refreshConfiguration() {
        owner.checkOwner(); requireContext();
        Configuration currentConfig = context.getResources().getConfiguration();
        int displayId = captureDisplayId(context);
        boolean configChanged = false;
        if (displayId != observedDisplayId || !observedConfig.equals(currentConfig)) {
            observedConfig.setTo(currentConfig);
            observedDisplayId = displayId;
            configChanged = state.updateAndReport(captureSnapshot(currentConfig, displayId));
        }
        Resources.Theme currentTheme = context.getTheme();
        if (observedTheme != currentTheme) {
            observedTheme = currentTheme;
            if (!configChanged) state.invalidateTheme();
        }
    }
    /** Manually invalidates the theme epoch; required if {@code Context.getTheme()} was mutated outside {@link #applyStyle}. */
    public void invalidateTheme() { owner.checkOwner(); requireContext(); state.invalidateTheme(); }
    /** Manually invalidates the resources epoch (e.g. after external {@code ResourcesLoader} changes). */
    public void invalidateResources() { owner.checkOwner(); requireContext(); state.invalidateResources(); }
    /**
     * Applies {@code styleId} to the owned context's {@link Resources.Theme} and automatically
     * calls {@link ResourceState#invalidateTheme()}. Prefer this over mutating
     * {@code context.getTheme().applyStyle(...)} directly so cached theme derivations never go stale.
     */
    public void applyStyle(int styleId, boolean force) {
        owner.checkOwner(); requireContext();
        Resources.Theme theme = context.getTheme();
        if (theme == null) throw new IllegalStateException("Context has no Theme");
        theme.applyStyle(styleId, force);
        observedTheme = theme;
        state.invalidateTheme();
    }
    /**
     * Converts {@code sp} to pixels using this scope's current {@link android.util.DisplayMetrics}
     * (preserving nonlinear font scaling). Rejects {@code NaN} and infinite values.
     */
    public float spToPixels(float sp) {
        owner.checkOwner(); requireContext();
        if (!Float.isFinite(sp)) throw new IllegalArgumentException("Finite sp required: " + sp);
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, context.getResources().getDisplayMetrics());
    }
    private void requireContext() {
        if (context == null) {
            throw new IllegalStateException("Closed resources: this ResourceScope is closed, so resource operations are refused. Obtain a ResourceScope from a live window or session.");
        }
    }
    /** Closes this scope and its {@link ResourceState} idempotently on the owner thread, releasing the {@link Context}. */
    @Override public void close() {
        owner.checkOwner(); state.close(); observedConfig.setToDefaults(); context = null; observedTheme = null;
    }
    public static ResourceSnapshot capture(Context context) {
        Objects.requireNonNull(context, "context");
        return captureSnapshot(context.getResources().getConfiguration(), captureDisplayId(context));
    }
    private static int captureDisplayId(Context context) {
        int displayId = -1;
        if (Build.VERSION.SDK_INT >= 30) {
            try { Display display = context.getDisplay(); if (display != null) displayId = display.getDisplayId(); }
            catch (UnsupportedOperationException ignored) { /* Non-visual contexts have no display. */ }
        }
        return displayId;
    }
    private static ResourceSnapshot captureSnapshot(Configuration c, int displayId) {
        return new ResourceSnapshot(c.densityDpi, c.fontScale, c.getLocales().toLanguageTags(),
                c.getLayoutDirection(), c.uiMode, c.screenWidthDp, c.screenHeightDp, displayId, c.toString());
    }
}
