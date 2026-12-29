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
import androidx.annotation.NonNull;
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
    @NonNull public static <A extends Activity & LifecycleOwner> WindowSession openWindow(@NonNull A activity, @NonNull WindowSession.Permission permission) {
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
    @NonNull public static <A extends Activity & LifecycleOwner> WindowSession openWindow(@NonNull A activity, @NonNull String namespace, @NonNull WindowSession.Permission permission) {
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

    /**
     * Binds an open {@link WindowSession} to an AndroidX {@link LifecycleOwner}: start/stop follow
     * {@code STARTED} state transitions and {@code ON_DESTROY} synchronously closes the session.
     *
     * <p>Owner thread only. If {@code owner} is already {@code DESTROYED}, the session is closed
     * immediately and an already-closed {@link Registration} is returned. Closing the returned
     * registration detaches the observer and marks the session stopped while admission stays open.</p>
     */
    @NonNull public static Registration bindWindow(@NonNull LifecycleOwner owner, @NonNull WindowSession session) {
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

    /**
     * Binds a {@link ViewScope} to a view-scoped {@link LifecycleOwner} (typically a Fragment's
     * {@code viewLifecycleOwner}): {@link ViewScope#setOwnerStarted(boolean)} tracks {@code STARTED}
     * state and {@code ON_DESTROY} closes only this {@link ViewScope} without closing its parent
     * {@link WindowSession}.
     *
     * <p>Owner thread only. If {@code viewOwner} is already {@code DESTROYED}, the scope is closed
     * immediately and an already-closed {@link Registration} is returned.</p>
     */
    @NonNull public static Registration bindViewOwner(@NonNull LifecycleOwner viewOwner, @NonNull ViewScope scope) {
        Objects.requireNonNull(scope, "scope");
        scope.dispatcher().checkOwner();
        Objects.requireNonNull(viewOwner, "viewOwner");
        Lifecycle lifecycle = viewOwner.getLifecycle();
        // Check DESTROYED before scope.session(), which throws if scope is already closed.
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

    /**
     * Binds a {@link ViewScope} to {@code fragment.getViewLifecycleOwner()}.
     *
     * <p>Must be called on the owner (main) thread between {@code onCreateView} and
     * {@code onDestroyView} (calling outside that window throws {@link IllegalStateException} from
     * {@code getViewLifecycleOwner()}). The Fragment's own lifecycle is deliberately not used so
     * back-stack view destruction always closes view-owned work.</p>
     */
    @NonNull public static Registration bindFragmentView(@NonNull Fragment fragment, @NonNull ViewScope scope) {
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
            // Always close synchronously on ON_DESTROY even if a background requestClose() already
            // flipped admissionClosed() ahead of the posted main-thread close callback.
            if (event == Lifecycle.Event.ON_DESTROY) {
                target.close();
                return;
            }
            if (targetLifecycle.admissionClosed()) return;
            if (target.admissionOpen()) {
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
