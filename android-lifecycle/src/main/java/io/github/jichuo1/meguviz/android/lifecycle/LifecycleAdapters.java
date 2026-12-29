// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.lifecycle;

import android.app.Activity;
import android.os.Looper;
import android.view.Window;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;
import androidx.lifecycle.LifecycleOwner;
import io.github.jichuo1.meguviz.android.runtime.core.LifecycleScope;
import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher;
import io.github.jichuo1.meguviz.android.runtime.core.Registration;
import io.github.jichuo1.meguviz.android.window.ViewScope;
import io.github.jichuo1.meguviz.android.window.WindowSession;
import java.util.Objects;

/** Explicit owner adapters; no application/provider initialization or Context type guessing. */
public final class LifecycleAdapters {
    private LifecycleAdapters() { }

    /**
     * One call for an Activity that is its own {@link LifecycleOwner} (ComponentActivity, AppCompatActivity):
     * {@link #openWindow(Activity, String, WindowSession.Permission)} with the Activity's package name
     * as the resource namespace.
     */
    public static <A extends Activity & LifecycleOwner> WindowSession openWindow(A activity, WindowSession.Permission permission) {
        return openWindow(activity, Objects.requireNonNull(activity, "activity").getPackageName(), permission);
    }

    /**
     * Opens a session on the Activity's window and hands it to the Activity's lifecycle. It is exactly
     * {@code WindowSession.open(activity.getWindow(), activity, namespace, permission)} followed by
     * {@link #bindWindow}: start/stop follow the lifecycle and the session closes on destroy, so the
     * Activity forwards nothing from onStart, onStop or onDestroy. Nothing is cached: every call opens
     * a new session, and a second {@code OWN_WINDOW} session on one window is refused as usual.
     *
     * <p>Owner (main) thread only. An already destroyed Activity is refused before anything is opened,
     * instead of handing back a session that is already closed.</p>
     */
    public static <A extends Activity & LifecycleOwner> WindowSession openWindow(A activity, String namespace, WindowSession.Permission permission) {
        Objects.requireNonNull(activity, "activity");
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("Main thread required: LifecycleAdapters.openWindow() may only be called on the main thread.");
        }
        if (activity.isDestroyed() || activity.getLifecycle().getCurrentState() == Lifecycle.State.DESTROYED)
            throw new IllegalStateException("Activity destroyed: " + activity.getClass().getName() + " is already destroyed, so no window session is opened for it. Open the session while the Activity is alive, usually in onCreate.");
        Window window = activity.getWindow();
        if (window == null) throw new IllegalStateException("Activity has no window: " + activity.getClass().getName());
        WindowSession session = WindowSession.open(window, activity, namespace, permission);
        try { bindWindow(activity, session); }
        catch (RuntimeException | Error failure) {
            try { session.close(); } catch (RuntimeException | Error cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
            throw failure;
        }
        return session;
    }

    public static Registration bindWindow(LifecycleOwner owner, WindowSession session) {
        Objects.requireNonNull(session, "session");
        session.dispatcher().checkOwner();
        Objects.requireNonNull(owner, "owner");
        LifecycleScope targetLifecycle = session.lifecycle();
        return bind(owner, targetLifecycle, new BindingTarget() {
            @Override public OwnerDispatcher dispatcher() { return session.dispatcher(); }
            @Override public boolean admissionOpen() { return !targetLifecycle.admissionClosed(); }
            @Override public void setStarted(boolean started) { session.setStarted(started); }
            @Override public void own(Registration registration) { session.own(registration); }
            @Override public void close() { session.close(); }
        });
    }

    public static Registration bindViewOwner(LifecycleOwner viewOwner, ViewScope scope) {
        Objects.requireNonNull(scope, "scope");
        scope.dispatcher().checkOwner();
        Objects.requireNonNull(viewOwner, "viewOwner");
        Lifecycle lifecycle = viewOwner.getLifecycle();
        if (lifecycle.getCurrentState() == Lifecycle.State.DESTROYED) {
            scope.close();
            Registration empty = new Registration(scope.dispatcher(), () -> { });
            empty.close();
            return empty;
        }
        LifecycleScope targetLifecycle = scope.lifecycle();
        LifecycleScope parentLifecycle = scope.session().lifecycle();
        return bind(viewOwner, targetLifecycle, new BindingTarget() {
            @Override public OwnerDispatcher dispatcher() { return scope.dispatcher(); }
            @Override public boolean admissionOpen() {
                return !targetLifecycle.admissionClosed() && !parentLifecycle.admissionClosed();
            }
            @Override public void setStarted(boolean started) { scope.setOwnerStarted(started); }
            @Override public void own(Registration registration) { scope.own(registration); }
            @Override public void close() { scope.close(); }
        });
    }

    /** Call after onCreateView; the Fragment's own lifetime is deliberately not used. */
    public static Registration bindFragmentView(Fragment fragment, ViewScope scope) {
        return bindViewOwner(Objects.requireNonNull(fragment, "fragment").getViewLifecycleOwner(), scope);
    }

    private static Registration bind(LifecycleOwner owner, LifecycleScope targetLifecycle, BindingTarget target) {
        Lifecycle lifecycle = owner.getLifecycle();
        if (lifecycle.getCurrentState() == Lifecycle.State.DESTROYED) {
            target.close();
            Registration empty = new Registration(target.dispatcher(), () -> { });
            empty.close();
            return empty;
        }
        LifecycleEventObserver observer = (source, event) -> {
            if (targetLifecycle.admissionClosed()) return;
            if (event == Lifecycle.Event.ON_DESTROY) target.close();
            else if (target.admissionOpen()) {
                target.setStarted(source.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED));
            }
        };
        Registration registration = new Registration(target.dispatcher(), () -> {
            lifecycle.removeObserver(observer);
            if (target.admissionOpen()) target.setStarted(false);
        });
        target.own(registration);
        try {
            lifecycle.addObserver(observer);
        } catch (RuntimeException | Error failure) {
            try { registration.close(); }
            catch (Throwable cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
            throw failure;
        }
        if (target.admissionOpen()) {
            target.setStarted(lifecycle.getCurrentState().isAtLeast(Lifecycle.State.STARTED));
        }
        return registration;
    }

    private interface BindingTarget {
        OwnerDispatcher dispatcher();
        boolean admissionOpen();
        void setStarted(boolean started);
        void own(Registration registration);
        void close();
    }
}
