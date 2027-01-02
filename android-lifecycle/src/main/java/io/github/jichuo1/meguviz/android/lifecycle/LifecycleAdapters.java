// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.lifecycle;

import android.app.Activity;
import android.app.Application;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.view.View;
import android.view.Window;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.content.OnConfigurationChangedProvider;
import androidx.core.util.Consumer;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;
import androidx.lifecycle.LifecycleOwner;
import io.github.jichuo1.meguviz.android.runtime.core.LifecycleScope;
import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher;
import io.github.jichuo1.meguviz.android.runtime.core.Registration;
import io.github.jichuo1.meguviz.android.window.ViewScope;
import io.github.jichuo1.meguviz.android.window.WindowSession;
import java.lang.ref.WeakReference;
import java.util.Objects;
import java.util.WeakHashMap;

/** Explicit owner adapters; no application/provider initialization or Context type guessing. */
public final class LifecycleAdapters {
    private static final WeakHashMap<LifecycleScope, WeakReference<Registration>> BOUND_SCOPES = new WeakHashMap<>();

    private LifecycleAdapters() { }

    /**
     * One call for an Activity that is its own {@link LifecycleOwner} (ComponentActivity, AppCompatActivity):
     * {@link #openWindow(Activity, String, WindowSession.Permission)} with the Activity's package name
     * as the resource namespace.
     */
    @MainThread @NonNull
    public static <A extends Activity & LifecycleOwner> WindowSession openWindow(@NonNull A activity, @NonNull WindowSession.Permission permission) {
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
    @MainThread @NonNull
    public static <A extends Activity & LifecycleOwner> WindowSession openWindow(@NonNull A activity, @NonNull String namespace, @NonNull WindowSession.Permission permission) {
        Objects.requireNonNull(activity, "activity");
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(permission, "permission");
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("Main thread required: LifecycleAdapters.openWindow() may only be called on the main thread.");
        }
        if (activity.isDestroyed() || activity.getLifecycle().getCurrentState() == Lifecycle.State.DESTROYED) {
            throw new IllegalStateException("Activity destroyed: " + activity.getClass().getName()
                    + " is already destroyed, so no window session is opened for it. Open the session while the Activity is alive, usually in onCreate.");
        }
        Window window = activity.getWindow();
        if (window == null) {
            throw new IllegalStateException("Activity has no window: " + activity.getClass().getName());
        }
        WindowSession session = WindowSession.open(window, activity, namespace, permission);
        try { bindWindow(activity, session); }
        catch (Throwable failure) {
            try { session.close(); }
            catch (Throwable cleanup) { failure = combine(failure, cleanup); }
            throw rethrow(failure);
        }
        return session;
    }

    /**
     * One call for a plain {@link Activity} that does not implement {@link LifecycleOwner}:
     * {@link #openActivityWindow(Activity, String, WindowSession.Permission)} with the Activity's
     * package name as the resource namespace.
     */
    @MainThread @NonNull
    public static WindowSession openActivityWindow(@NonNull Activity activity, @NonNull WindowSession.Permission permission) {
        return openActivityWindow(activity, Objects.requireNonNull(activity, "activity").getPackageName(), permission);
    }

    /**
     * Opens a {@link WindowSession} on a plain {@link Activity} (including non-AndroidX hosts) and
     * binds it via {@link #bindActivityWindow(Activity, WindowSession)}.
     *
     * <p>Owner (main) thread only. An already destroyed Activity is refused before anything is opened.</p>
     */
    @MainThread @NonNull
    public static WindowSession openActivityWindow(@NonNull Activity activity, @NonNull String namespace, @NonNull WindowSession.Permission permission) {
        Objects.requireNonNull(activity, "activity");
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(permission, "permission");
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("Main thread required: LifecycleAdapters.openActivityWindow() may only be called on the main thread.");
        }
        if (activity.isDestroyed()) {
            throw new IllegalStateException("Activity destroyed: " + activity.getClass().getName()
                    + " is already destroyed, so no window session is opened for it. Open the session while the Activity is alive, usually in onCreate.");
        }
        Window window = activity.getWindow();
        if (window == null) {
            throw new IllegalStateException("Activity has no window: " + activity.getClass().getName());
        }
        WindowSession session = WindowSession.open(window, activity, namespace, permission);
        try { bindActivityWindow(activity, session); }
        catch (Throwable failure) {
            try { session.close(); }
            catch (Throwable cleanup) { failure = combine(failure, cleanup); }
            throw rethrow(failure);
        }
        return session;
    }

    /**
     * Binds an open {@link WindowSession} to an AndroidX {@link LifecycleOwner}: start/stop follow
     * {@code STARTED} state transitions and {@code ON_DESTROY} synchronously closes the session.
     *
     * <p>Owner thread only. A session may hold at most one active lifecycle adapter binding at a
     * time. If {@code owner} is already {@code DESTROYED}, the session is closed immediately and an
     * already-closed {@link Registration} is returned. Closing the returned registration detaches
     * the observer and marks the session stopped while admission stays open.</p>
     */
    @MainThread @NonNull
    public static Registration bindWindow(@NonNull LifecycleOwner owner, @NonNull WindowSession session) {
        Objects.requireNonNull(session, "session");
        session.dispatcher().checkOwner();
        Objects.requireNonNull(owner, "owner");
        LifecycleScope targetLifecycle = session.lifecycle();
        OnConfigurationChangedProvider configProvider =
                owner instanceof OnConfigurationChangedProvider ? (OnConfigurationChangedProvider) owner : null;
        Consumer<Configuration> configListener = configProvider != null ? config -> {
            if (!targetLifecycle.admissionClosed()) {
                session.refreshConfiguration();
            }
        } : null;
        return bind(owner, targetLifecycle, "WindowSession", new BindingTarget() {
            private boolean configAttached;
            @Override public OwnerDispatcher dispatcher() { return session.dispatcher(); }
            @Override public boolean admissionOpen() { return !targetLifecycle.admissionClosed(); }
            @Override public boolean trySetStarted(boolean started) { return session.trySetStarted(started); }
            @Override public void own(Registration registration) { session.own(registration); }
            @Override public void close() { session.close(); }
            @Override public void attachExtras() {
                if (configProvider != null) {
                    configProvider.addOnConfigurationChangedListener(configListener);
                    configAttached = true;
                }
            }
            @Override public void detachExtras() {
                if (configAttached) {
                    configAttached = false;
                    configProvider.removeOnConfigurationChangedListener(configListener);
                }
            }
        });
    }

    /**
     * Binds an open {@link WindowSession} to a plain {@link Activity} without requiring
     * {@link LifecycleOwner}. Uses per-activity {@code Activity.registerActivityLifecycleCallbacks}
     * on API 29+ and falls back to {@code Application.registerActivityLifecycleCallbacks} filtered
     * by activity reference identity on API 27–28.
     *
     * <p>Owner thread only. A session may hold at most one active lifecycle adapter binding at a
     * time. If {@code activity} is already destroyed, the session is closed immediately and an
     * already-closed {@link Registration} is returned.</p>
     */
    @MainThread @NonNull
    public static Registration bindActivityWindow(@NonNull Activity activity, @NonNull WindowSession session) {
        Objects.requireNonNull(session, "session");
        session.dispatcher().checkOwner();
        Objects.requireNonNull(activity, "activity");
        LifecycleScope targetLifecycle = session.lifecycle();
        checkNotBound(targetLifecycle, "WindowSession");
        if (activity.isDestroyed()) {
            session.close();
            return closedRegistration(session.dispatcher());
        }
        final boolean useActivityLocal = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
        final Application application = useActivityLocal ? null : activity.getApplication();
        if (!useActivityLocal && application == null) {
            throw new IllegalStateException("Activity has no Application: " + activity.getClass().getName()
                    + " cannot register ActivityLifecycleCallbacks on API " + Build.VERSION.SDK_INT
                    + ". Call bindActivityWindow() after Activity attachment or use ManualWindowOwner.");
        }
        ActivityWindowCallback callback = new ActivityWindowCallback(activity, session);
        final Registration[] holder = new Registration[1];
        Registration registration = new Registration(session.dispatcher(), () -> {
            releaseBinding(targetLifecycle, holder[0]);
            Activity detached = callback.detach();
            Throwable cleanupFailure = null;
            if (detached != null) {
                try {
                    if (useActivityLocal) ActivityCallbacksApi29.unregister(detached, callback);
                    else application.unregisterActivityLifecycleCallbacks(callback);
                } catch (Throwable error) {
                    cleanupFailure = combine(cleanupFailure, error);
                }
            }
            try { session.trySetStarted(false); }
            catch (Throwable error) { cleanupFailure = combine(cleanupFailure, error); }
            if (cleanupFailure != null) throw rethrow(cleanupFailure);
        });
        holder[0] = registration;
        claimBinding(targetLifecycle, registration, "WindowSession");
        try {
            session.own(registration);
            if (useActivityLocal) ActivityCallbacksApi29.register(activity, callback);
            else application.registerActivityLifecycleCallbacks(callback);
        } catch (Throwable failure) {
            try { registration.close(); }
            catch (Throwable cleanup) { failure = combine(failure, cleanup); }
            releaseBinding(targetLifecycle, registration);
            throw rethrow(failure);
        }
        boolean initialStarted;
        if (activity instanceof LifecycleOwner) {
            initialStarted = ((LifecycleOwner) activity).getLifecycle().getCurrentState()
                    .isAtLeast(Lifecycle.State.STARTED);
        } else {
            Window window = activity.getWindow();
            View decor = window != null ? window.peekDecorView() : null;
            // Plain Activity exposes no public isStarted(); skip windowVisibility because View.AttachInfo
            // initializes it to GONE until the first traversal completes.
            initialStarted = decor != null
                    && decor.isAttachedToWindow()
                    && decor.getVisibility() == View.VISIBLE
                    && !activity.isFinishing()
                    && !activity.isChangingConfigurations();
        }
        if (initialStarted) {
            session.trySetStarted(true);
        }
        return registration;
    }

    /**
     * Binds a {@link ViewScope} to a view-scoped {@link LifecycleOwner} (typically a Fragment's
     * {@code viewLifecycleOwner}): {@link ViewScope#setOwnerStarted(boolean)} tracks {@code STARTED}
     * state and {@code ON_DESTROY} closes only this {@link ViewScope} without closing its parent
     * {@link WindowSession}.
     *
     * <p>Owner thread only. A {@link ViewScope} may hold at most one active lifecycle adapter
     * binding at a time. If {@code viewOwner} is already {@code DESTROYED}, the scope is closed
     * immediately and an already-closed {@link Registration} is returned.</p>
     */
    @MainThread @NonNull
    public static Registration bindViewOwner(@NonNull LifecycleOwner viewOwner, @NonNull ViewScope scope) {
        Objects.requireNonNull(scope, "scope");
        scope.dispatcher().checkOwner();
        Objects.requireNonNull(viewOwner, "viewOwner");
        LifecycleScope targetLifecycle = scope.lifecycle();
        checkNotBound(targetLifecycle, "ViewScope");
        Lifecycle lifecycle = viewOwner.getLifecycle();
        // Check DESTROYED before scope.session(), which throws if scope is already closed.
        if (lifecycle.getCurrentState() == Lifecycle.State.DESTROYED) {
            scope.close();
            return closedRegistration(scope.dispatcher());
        }
        LifecycleScope parentLifecycle = scope.session().lifecycle();
        return bind(viewOwner, targetLifecycle, "ViewScope", new BindingTarget() {
            @Override public OwnerDispatcher dispatcher() { return scope.dispatcher(); }
            @Override public boolean admissionOpen() {
                return !targetLifecycle.admissionClosed() && !parentLifecycle.admissionClosed();
            }
            @Override public boolean trySetStarted(boolean started) { return scope.trySetOwnerStarted(started); }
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
    @MainThread @NonNull
    public static Registration bindFragmentView(@NonNull Fragment fragment, @NonNull ViewScope scope) {
        return bindViewOwner(Objects.requireNonNull(fragment, "fragment").getViewLifecycleOwner(), scope);
    }

    private static Registration bind(LifecycleOwner owner, LifecycleScope targetLifecycle, String targetKind, BindingTarget target) {
        checkNotBound(targetLifecycle, targetKind);
        Lifecycle lifecycle = owner.getLifecycle();
        if (lifecycle.getCurrentState() == Lifecycle.State.DESTROYED) {
            target.close();
            return closedRegistration(target.dispatcher());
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
                target.trySetStarted(source.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED));
            }
        };
        final Registration[] holder = new Registration[1];
        Registration registration = new Registration(target.dispatcher(), () -> {
            releaseBinding(targetLifecycle, holder[0]);
            Throwable cleanupFailure = null;
            try { target.detachExtras(); }
            catch (Throwable error) { cleanupFailure = combine(cleanupFailure, error); }
            try { lifecycle.removeObserver(observer); }
            catch (Throwable error) { cleanupFailure = combine(cleanupFailure, error); }
            try { if (target.admissionOpen()) target.trySetStarted(false); }
            catch (Throwable error) { cleanupFailure = combine(cleanupFailure, error); }
            if (cleanupFailure != null) throw rethrow(cleanupFailure);
        });
        holder[0] = registration;
        claimBinding(targetLifecycle, registration, targetKind);
        try {
            target.own(registration);
            lifecycle.addObserver(observer);
            target.attachExtras();
        } catch (Throwable failure) {
            try { registration.close(); }
            catch (Throwable cleanup) { failure = combine(failure, cleanup); }
            releaseBinding(targetLifecycle, registration);
            throw rethrow(failure);
        }
        if (target.admissionOpen()) {
            target.trySetStarted(lifecycle.getCurrentState().isAtLeast(Lifecycle.State.STARTED));
        }
        return registration;
    }

    private static Registration closedRegistration(OwnerDispatcher dispatcher) {
        Registration empty = new Registration(dispatcher, () -> { });
        empty.close();
        return empty;
    }

    private static void checkNotBound(LifecycleScope targetLifecycle, String targetKind) {
        synchronized (BOUND_SCOPES) {
            WeakReference<Registration> existing = BOUND_SCOPES.get(targetLifecycle);
            if (existing != null) {
                if (existing.get() != null) {
                    throw new IllegalStateException("Lifecycle already bound: this " + targetKind
                            + " already has an active lifecycle binding. Close the existing Registration before binding again.");
                }
                BOUND_SCOPES.remove(targetLifecycle);
            }
        }
    }

    private static void claimBinding(LifecycleScope targetLifecycle, Registration registration, String targetKind) {
        synchronized (BOUND_SCOPES) {
            WeakReference<Registration> existing = BOUND_SCOPES.get(targetLifecycle);
            if (existing != null) {
                if (existing.get() != null) {
                    throw new IllegalStateException("Lifecycle already bound: this " + targetKind
                            + " already has an active lifecycle binding. Close the existing Registration before binding again.");
                }
                BOUND_SCOPES.remove(targetLifecycle);
            }
            BOUND_SCOPES.put(targetLifecycle, new WeakReference<>(registration));
        }
    }

    private static void releaseBinding(LifecycleScope targetLifecycle, Registration registration) {
        synchronized (BOUND_SCOPES) {
            WeakReference<Registration> existing = BOUND_SCOPES.get(targetLifecycle);
            if (existing != null) {
                Registration live = existing.get();
                if (live == null || live == registration) {
                    BOUND_SCOPES.remove(targetLifecycle);
                }
            }
        }
    }

    @SuppressWarnings("removal")
    private static boolean isFatal(Throwable failure) {
        return failure instanceof VirtualMachineError
                || failure instanceof ThreadDeath
                || failure instanceof LinkageError;
    }

    private static Throwable combine(Throwable first, Throwable next) {
        if (first == null) return next;
        if (next == null || first == next) return first;
        if (isFatal(next) && !isFatal(first)) {
            if (next.getSuppressed().length < 8) next.addSuppressed(first);
            return next;
        }
        if (first.getSuppressed().length < 8) first.addSuppressed(next);
        return first;
    }

    private static RuntimeException rethrow(Throwable failure) {
        if (failure instanceof Error) throw (Error) failure;
        if (failure instanceof RuntimeException) throw (RuntimeException) failure;
        throw new IllegalStateException("Lifecycle adapter operation failed", failure);
    }

    private static final class ActivityWindowCallback implements Application.ActivityLifecycleCallbacks {
        private Activity watched;
        private final WindowSession session;

        ActivityWindowCallback(Activity watched, WindowSession session) {
            this.watched = watched;
            this.session = session;
        }

        Activity detach() {
            Activity current = watched;
            watched = null;
            return current;
        }

        @Override public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) { }
        @Override public void onActivityStarted(@NonNull Activity activity) {
            if (activity == watched) session.trySetStarted(true);
        }
        @Override public void onActivityResumed(@NonNull Activity activity) {
            // Covers bindings created during onStart()/onResume() before the decor view attached.
            if (activity == watched) session.trySetStarted(true);
        }
        @Override public void onActivityPaused(@NonNull Activity activity) { }
        @Override public void onActivityStopped(@NonNull Activity activity) {
            if (activity == watched) session.trySetStarted(false);
        }
        @Override public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) { }
        @Override public void onActivityDestroyed(@NonNull Activity activity) {
            if (activity == watched) session.close();
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private static final class ActivityCallbacksApi29 {
        private ActivityCallbacksApi29() { }
        static void register(@NonNull Activity activity, @NonNull Application.ActivityLifecycleCallbacks callbacks) {
            activity.registerActivityLifecycleCallbacks(callbacks);
        }
        static void unregister(@NonNull Activity activity, @NonNull Application.ActivityLifecycleCallbacks callbacks) {
            activity.unregisterActivityLifecycleCallbacks(callbacks);
        }
    }

    private interface BindingTarget {
        OwnerDispatcher dispatcher();
        boolean admissionOpen();
        boolean trySetStarted(boolean started);
        void own(Registration registration);
        void close();
        default void attachExtras() { }
        default void detachExtras() { }
    }
}
