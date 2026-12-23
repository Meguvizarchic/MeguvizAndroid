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
import io.github.jichuo1.meguviz.android.runtime.core.Registration;
import java.util.Objects;

public final class ObserverRegistration {
    private ObserverRegistration() { }
    public static Registration onPreDraw(ViewScope scope, Runnable callback) {
        scope.checkOpen(); Objects.requireNonNull(callback);
        View view = scope.view();
        ViewTreeObserver.OnPreDrawListener listener = () -> {
            if (scope.lifecycle().isActive() && scope.parentAdmissionOpen()) {
                try { callback.run(); } catch (Throwable failure) { scope.fail(failure); }
            }
            return true;
        };
        ObserverLease<ViewTreeObserver> lease = new ObserverLease<>(new ObserverLease.Access<>() {
            @Override public boolean alive(ViewTreeObserver tree) { return tree.isAlive(); }
            @Override public void add(ViewTreeObserver tree) { tree.addOnPreDrawListener(listener); }
            @Override public void remove(ViewTreeObserver tree) { tree.removeOnPreDrawListener(listener); }
        });
        View.OnAttachStateChangeListener attach = new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View attached) { lease.attach(attached.getViewTreeObserver()); }
            @Override public void onViewDetachedFromWindow(View detached) { lease.detach(); }
        };
        Registration result = new Registration(scope.dispatcher(), () -> {
            try { lease.close(); } finally { view.removeOnAttachStateChangeListener(attach); }
        });
        scope.own(result);
        try {
            view.addOnAttachStateChangeListener(attach);
            if (view.isAttachedToWindow()) lease.attach(view.getViewTreeObserver());
        } catch (Throwable failure) {
            try { result.close(); }
            catch (Throwable cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
            throw failure;
        }
        return result;
    }
}
