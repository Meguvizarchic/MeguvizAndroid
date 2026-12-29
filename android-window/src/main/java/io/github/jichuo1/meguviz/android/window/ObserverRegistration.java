// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.window;

import android.view.View;
import android.view.ViewTreeObserver;
import androidx.annotation.NonNull;
import io.github.jichuo1.meguviz.android.runtime.core.ErrorSink;
import io.github.jichuo1.meguviz.android.runtime.core.Registration;
import java.util.Objects;

/** Scoped {@link ViewTreeObserver} registrations that survive attach/detach and observer merges. */
public final class ObserverRegistration {
    private ObserverRegistration() { }

    /**
     * Registers a pre-draw callback bound to {@code scope} on the owner thread. Automatically
     * tracks attach/detach and {@link ViewTreeObserver} merging, suppresses invocations while
     * {@code scope} is inactive or closing, and unregisters both listeners on close.
     */
    @NonNull public static Registration onPreDraw(@NonNull ViewScope scope, @NonNull Runnable callback) {
        Objects.requireNonNull(scope, "scope").checkOpen(); Objects.requireNonNull(callback, "callback");
        View view = scope.view();
        PreDrawBinding binding = new PreDrawBinding(scope, callback);
        Registration result = new Registration(scope.dispatcher(), () -> {
            try { binding.lease.close(); } finally { view.removeOnAttachStateChangeListener(binding); }
        });
        scope.own(result);
        try {
            view.addOnAttachStateChangeListener(binding);
            if (view.isAttachedToWindow()) binding.lease.attach(view.getViewTreeObserver());
        } catch (Throwable failure) {
            try { result.close(); }
            catch (Throwable cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
            throw failure;
        }
        return result;
    }

    private static final class PreDrawBinding
            implements ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener, ObserverLease.Access<ViewTreeObserver> {
        private final ViewScope scope;
        private final Runnable callback;
        final ObserverLease<ViewTreeObserver> lease;

        PreDrawBinding(ViewScope scope, Runnable callback) {
            this.scope = scope;
            this.callback = callback;
            this.lease = new ObserverLease<>(this);
        }

        @Override public boolean onPreDraw() {
            if (!lease.isClosed() && scope.lifecycle().isActive() && scope.parentAdmissionOpen()) {
                ErrorSink sink = scope.errors();
                try { callback.run(); } catch (Throwable failure) { scope.fail(failure, sink); }
            }
            return true;
        }

        @Override public void onViewAttachedToWindow(View attached) {
            if (lease.isClosed() || scope.lifecycle().admissionClosed() || !scope.parentAdmissionOpen()) return;
            lease.attach(attached.getViewTreeObserver());
        }

        @Override public void onViewDetachedFromWindow(View detached) {
            if (!lease.isClosed()) lease.detach();
        }

        @Override public boolean alive(ViewTreeObserver tree) { return tree.isAlive(); }
        @Override public void add(ViewTreeObserver tree) { tree.addOnPreDrawListener(this); }
        @Override public void remove(ViewTreeObserver tree) { tree.removeOnPreDrawListener(this); }
    }
}
