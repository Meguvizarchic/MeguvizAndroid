// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.window;

import android.view.Window;
import io.github.jichuo1.meguviz.android.runtime.core.Registration;
import java.util.Objects;
import java.util.function.UnaryOperator;

public final class WindowCallbackLease implements AutoCloseable {
    private final Registration registration;
    private WindowCallbackLease(Registration registration) { this.registration = registration; }
    public static WindowCallbackLease install(WindowSession session, UnaryOperator<Window.Callback> wrapper) {
        session.requirePermission(WindowSession.Permission.OWN_WINDOW);
        Window window = session.window(); Window.Callback previous = window.getCallback();
        Window.Callback installed = Objects.requireNonNull(wrapper.apply(previous));
        session.checkOpen();
        if (window.getCallback() != previous) throw new IllegalStateException("Callback changed during wrapper creation");
        window.setCallback(installed);
        Registration registration = new Registration(session.dispatcher(), () -> {
            if (window.getCallback() == installed) window.setCallback(previous);
        });
        try { session.own(registration); }
        catch (Throwable failure) {
            try { if (window.getCallback() == installed) window.setCallback(previous); }
            catch (Throwable cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
            throw failure;
        }
        return new WindowCallbackLease(registration);
    }
    @Override public void close() { registration.close(); }
}
