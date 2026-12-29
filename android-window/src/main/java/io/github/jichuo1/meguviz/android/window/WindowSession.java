// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.window;

import android.content.Context;
import android.view.View;
import android.view.Window;
import androidx.annotation.NonNull;
import io.github.jichuo1.meguviz.android.runtime.core.*;
import io.github.jichuo1.meguviz.android.runtime.platform.BudgetFrameDriver;
import io.github.jichuo1.meguviz.android.runtime.platform.MainThreadDispatcher;
import io.github.jichuo1.meguviz.android.runtime.resources.ResourceScope;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.WeakHashMap;

/**
 * Scoped composition owner for one Android {@link Window}; opening a session never mutates system
 * bars or content views. All methods except {@link #requestClose()} must be called on the owner
 * (main) thread.
 */
public final class WindowSession implements AutoCloseable {
    /**
     * Capability tier granted to a session on its target {@link Window}:
     * <ul>
     *   <li>{@link #OBSERVE}: read-only observation (e.g. {@link InsetsSlot#observe}); multiple sessions may coexist.</li>
     *   <li>{@link #APPLY_LOCAL}: permits local view layout updates (e.g. {@link InsetsSlot#applyPaddingToOwnedContainer}).</li>
     *   <li>{@link #OWN_WINDOW}: exclusive window ownership (e.g. {@link WindowCallbackLease#install}); at most one live {@code OWN_WINDOW} session is allowed per {@link Window}.</li>
     * </ul>
     */
    public enum Permission { OBSERVE, APPLY_LOCAL, OWN_WINDOW }
    private static final WeakHashMap<Window, WeakReference<WindowSession>> WINDOW_OWNERS = new WeakHashMap<>();
    private static final ErrorSink DEFAULT_ERROR_SINK =
            error -> android.util.Log.e("MeguvizAndroid", "Window operation failed", error);
    private final OwnerDispatcher owner;
    private FrameScheduler scheduler;
    private final boolean ownsScheduler;
    private final Permission permission;
    private ErrorSink errorSink;
    private final LifecycleScope lifecycle;
    private final ResourceScope resources;
    private final IdentityHashMap<View, ViewScope> views = new IdentityHashMap<>();
    private ViewScope singleView;
    private final List<WindowFrameChannel> channels = new ArrayList<>();
    private Window window;
    private Context resourceContext;
    private View decor;
    private boolean started;
    private boolean visible = true;
    private final View.OnAttachStateChangeListener attachment = new View.OnAttachStateChangeListener() {
        @Override public void onViewAttachedToWindow(View view) {
            if (lifecycle.admissionClosed()) return;
            resources.refreshConfiguration(); lifecycle.setAttached(true); refreshActivity();
        }
        @Override public void onViewDetachedFromWindow(View view) {
            if (lifecycle.admissionClosed()) return;
            lifecycle.setAttached(false); refreshActivity();
        }
    };

    /**
     * Opens a window session on the main thread using {@link MainThreadDispatcher#shared()} and a
     * lazily created {@link FrameScheduler} backed by {@link BudgetFrameDriver} (deadline-aware on
     * API 33+, falling back to {@code Choreographer} on API 27–32).
     *
     * <p>For AndroidX {@code ComponentActivity}/{@code AppCompatActivity}, prefer
     * {@code LifecycleAdapters.openWindow(...)} so start/stop/destroy forward automatically.</p>
     */
    @NonNull public static WindowSession open(@NonNull Window window, @NonNull Context context, @NonNull String namespace, @NonNull Permission permission) {
        MainThreadDispatcher owner = MainThreadDispatcher.shared();
        owner.checkOwner();
        return new WindowSession(owner, null, true, window, context, namespace, permission, DEFAULT_ERROR_SINK);
    }

    /** A shared scheduler remains owned by its creator when this window closes. */
    @NonNull public static WindowSession open(@NonNull OwnerDispatcher owner, @NonNull FrameScheduler scheduler, @NonNull Window window,
                                              @NonNull Context context, @NonNull String namespace, @NonNull Permission permission, @NonNull ErrorSink errors) {
        return new WindowSession(owner, Objects.requireNonNull(scheduler), false, window, context, namespace, permission, errors);
    }

    private WindowSession(OwnerDispatcher owner, FrameScheduler scheduler, boolean ownsScheduler, Window window,
                          Context context, String namespace, Permission permission, ErrorSink errors) {
        this.owner = Objects.requireNonNull(owner); owner.checkOwner();
        this.scheduler = ownsScheduler ? scheduler : Objects.requireNonNull(scheduler);
        this.ownsScheduler = ownsScheduler;
        this.window = Objects.requireNonNull(window); this.permission = Objects.requireNonNull(permission);
        resourceContext = Objects.requireNonNull(context);
        errorSink = Objects.requireNonNull(errors);
        if (permission == Permission.OWN_WINDOW) {
            synchronized (WINDOW_OWNERS) {
                WeakReference<WindowSession> previous = WINDOW_OWNERS.get(window);
                if (previous != null && previous.get() != null) throw new IllegalStateException("Window already has an owner");
            }
        }
        lifecycle = new LifecycleScope(owner, errors);
        resources = new ResourceScope(owner, context, namespace, 128);
        boolean attachedListener = false;
        try {
            decor = window.getDecorView();
            if (decor == null) throw new IllegalStateException("Window has no decor view");
            lifecycle.onClose(this::releaseOwned);
            decor.addOnAttachStateChangeListener(attachment);
            attachedListener = true;
            lifecycle.setAttached(decor.isAttachedToWindow());
            if (permission == Permission.OWN_WINDOW) {
                synchronized (WINDOW_OWNERS) {
                    WeakReference<WindowSession> previous = WINDOW_OWNERS.get(window);
                    if (previous != null && previous.get() != null) throw new IllegalStateException("Window already has an owner");
                    WINDOW_OWNERS.put(window, new WeakReference<>(this));
                }
            }
        } catch (Throwable failure) {
            if (attachedListener && decor != null) {
                try { decor.removeOnAttachStateChangeListener(attachment); }
                catch (Throwable cleanup) { failure = Cleanup.combine(failure, cleanup); }
            }
            try { resources.close(); }
            catch (Throwable cleanup) { failure = Cleanup.combine(failure, cleanup); }
            Cleanup.rethrowFatal(failure);
            if (failure instanceof Error) throw (Error) failure;
            if (failure instanceof RuntimeException) throw (RuntimeException) failure;
            throw new IllegalStateException("Window session open failed", failure);
        }
    }

    private FrameScheduler ensureScheduler() {
        FrameScheduler current = scheduler;
        if (current == null) {
            // Default to the deadline-aware driver: API 33+ reads the preferred frame timeline, older
            // releases fall back to the single-argument Choreographer path inside BudgetFrameDriver.
            current = new FrameScheduler(owner, new BudgetFrameDriver(owner, true), errorSink, 64);
            scheduler = current;
        }
        return current;
    }

    @NonNull public OwnerDispatcher dispatcher() { return owner; }
    @NonNull public Permission permission() { return permission; }
    @NonNull public LifecycleScope lifecycle() { return lifecycle; }
    @NonNull public ResourceScope resources() { checkOpen(); return resources; }
    /** Cold-path access to an existing binding's authoritative domain, including local themes. */
    @NonNull public ResourceScope resourcesFor(@NonNull View view) {
        checkOpen(); Objects.requireNonNull(view);
        ViewScope scope = views.get(view);
        if (scope == null) throw new IllegalArgumentException("View is not scoped in this window session");
        return scope.resources();
    }
    @NonNull public FrameScheduler scheduler() { checkOpen(); return ensureScheduler(); }
    @NonNull public Window window() { checkOpen(); return window; }
    ErrorSink errors() { return errorSink; }
    void checkOpen() {
        owner.checkOwner();
        if (lifecycle.admissionClosed()) throw new IllegalStateException("Window session closed or closing: the session was closed or is being closed (for example its window was destroyed), so new work is refused. Use the session of the current window.");
    }
    public void requirePermission(@NonNull Permission required) {
        checkOpen();
        Objects.requireNonNull(required, "required");
        if (permission.ordinal() < required.ordinal()) throw new SecurityException("Requires " + required);
    }
    @NonNull public ViewScope scope(@NonNull View view) { return scope(view, resources.state().namespace()); }
    @NonNull public ViewScope scope(@NonNull View view, @NonNull String resourceNamespace) {
        checkOpen();
        Objects.requireNonNull(view); Objects.requireNonNull(resourceNamespace);
        if (views.containsKey(view)) throw new IllegalStateException("View already scoped in session");
        ViewScope result = new ViewScope(this, view, resourceNamespace);
        views.put(view, result);
        singleView = views.size() == 1 ? result : null;
        return result;
    }
    boolean sharesResources(Context context, String namespace) {
        return context == resourceContext && resources.state().namespace().equals(namespace);
    }
    void released(View view, ViewScope scope) {
        if (view != null && views.get(view) == scope) views.remove(view);
        if (singleView == scope) singleView = null;
        if (views.size() == 1 && singleView == null) singleView = views.values().iterator().next();
    }
    boolean started() { return started; }
    boolean visible() { return visible; }
    public void setStarted(boolean started) {
        checkOpen();
        if (this.started == started) return;
        this.started = started; lifecycle.setStarted(started); refreshActivity();
    }
    public void setVisible(boolean visible) {
        checkOpen();
        if (this.visible == visible) return;
        this.visible = visible; lifecycle.setVisible(visible); refreshActivity();
    }
    public void refreshConfiguration() {
        checkOpen(); resources.refreshConfiguration();
        int count = views.size();
        if (count == 0) return;
        if (count == 1) {
            ViewScope only = singleView != null ? singleView : views.values().iterator().next();
            only.refreshResources();
            return;
        }
        for (ViewScope scope : new ArrayList<>(views.values())) scope.refreshResources();
    }
    private void refreshActivity() {
        int viewCount = views.size();
        if (viewCount == 1) {
            ViewScope only = singleView != null ? singleView : views.values().iterator().next();
            only.refreshOwner();
        } else if (viewCount > 1) {
            for (ViewScope scope : new ArrayList<>(views.values())) scope.refreshOwner();
        }
        int channelCount = channels.size();
        if (channelCount == 1) {
            channels.get(0).refresh();
        } else if (channelCount > 1) {
            for (WindowFrameChannel channel : new ArrayList<>(channels)) channel.refresh();
        }
    }
    /** Registers a session-lifetime {@link Registration} closed when this session closes. */
    @NonNull public Registration own(@NonNull Registration registration) { return lifecycle.own(registration); }
    /**
     * Opens a window-scoped frame channel that automatically pauses frame delivery while the
     * session is inactive and closes when the session closes. Lazily creates the session's
     * {@link FrameScheduler} on first use.
     */
    @NonNull public WindowFrameChannel openFrameChannel(@NonNull Object identity, @NonNull FrameScheduler.FrameWork callback, int quota) {
        checkOpen();
        WindowFrameChannel result = new WindowFrameChannel(ensureScheduler(), identity, callback, quota);
        channels.add(result);
        return result;
    }
    /** Thread-safe close request; stops admission immediately and posts owner-thread teardown if off-main. */
    @NonNull public LifecycleScope.CloseRequest requestClose() { return lifecycle.requestClose(); }
    /** Closes this window session idempotently on the owner thread, releasing views, channels, resources, and owned scheduler. */
    @Override public void close() { lifecycle.close(); }
    private void releaseOwned() {
        List<AutoCloseable> releasing = new ArrayList<>(views.size() + channels.size() + 3);
        releasing.addAll(views.values()); views.clear(); singleView = null;
        releasing.addAll(channels); channels.clear();
        View oldDecor = decor; Window oldWindow = window;
        FrameScheduler ownedScheduler = ownsScheduler ? scheduler : null;
        decor = null; window = null; resourceContext = null; errorSink = null;
        if (ownsScheduler) scheduler = null;
        if (oldDecor != null) releasing.add(() -> oldDecor.removeOnAttachStateChangeListener(attachment));
        if (oldWindow != null && permission == Permission.OWN_WINDOW) {
            synchronized (WINDOW_OWNERS) {
                WeakReference<WindowSession> current = WINDOW_OWNERS.get(oldWindow);
                if (current != null && current.get() == this) WINDOW_OWNERS.remove(oldWindow);
            }
        }
        releasing.add(resources);
        if (ownedScheduler != null) releasing.add(ownedScheduler);
        Cleanup.closeAll(releasing);
    }

    /**
     * Activity-gated frame channel owned by a {@link WindowSession}. Requests made while the
     * session is suspended are retained and forwarded automatically once the session becomes active.
     */
    public final class WindowFrameChannel implements AutoCloseable {
        private final FrameScheduler.FrameChannel channel;
        private FrameScheduler.FrameWork work;
        private Runnable closeListener;
        private boolean requested;
        private boolean scheduledInUpstream;

        private WindowFrameChannel(FrameScheduler targetScheduler, Object identity, FrameScheduler.FrameWork work, int quota) {
            this.work = Objects.requireNonNull(work);
            channel = targetScheduler.openChannel(identity, (tick, allowance) -> {
                scheduledInUpstream = false;
                if (!lifecycle.isActive() || this.work == null) return 0;
                requested = false;
                return this.work.drain(tick, allowance);
            }, quota);
            channel.onClose(this::onUpstreamClosed);
        }

        /** Returns {@code true} once this channel has closed directly or via its upstream scheduler/session. Owner thread only. */
        public boolean isClosed() { owner.checkOwner(); return work == null; }

        /**
         * Registers a single owner-thread close listener invoked when this channel closes directly
         * or when its upstream {@link FrameScheduler} / {@link WindowSession} closes.
         */
        public void onClose(@NonNull Runnable listener) {
            owner.checkOwner();
            if (work == null) throw new IllegalStateException("Channel closed: this window frame channel was closed, so close listeners are refused. Open a new channel from the live session.");
            if (closeListener != null) throw new IllegalStateException("Close listener already owned");
            closeListener = Objects.requireNonNull(listener);
        }

        /** Requests a frame callback on the owner thread; deferred automatically until the session is active. */
        public void requestFrame() {
            checkOpen(); if (work == null) throw new IllegalStateException("Channel closed: this window frame channel was closed, so requestFrame() is refused. Open a new channel from the live session.");
            requested = true; refresh();
        }

        /** Cancels any pending frame request for this channel on the owner thread. */
        public void cancelPending() {
            owner.checkOwner();
            requested = false;
            if (scheduledInUpstream) {
                scheduledInUpstream = false;
                channel.cancelPending();
            }
        }

        private void refresh() {
            if (work == null) return;
            if (requested && lifecycle.isActive()) {
                if (!scheduledInUpstream) {
                    scheduledInUpstream = true;
                    try { channel.requestFrame(); }
                    catch (Throwable failure) { scheduledInUpstream = false; throw failure; }
                }
            } else if (scheduledInUpstream) {
                scheduledInUpstream = false;
                channel.cancelPending();
            }
        }

        private void onUpstreamClosed() {
            if (work == null) return;
            work = null;
            requested = false;
            scheduledInUpstream = false;
            channels.remove(this);
            Runnable listener = closeListener;
            closeListener = null;
            if (listener != null) listener.run();
        }

        /** Closes this channel idempotently on the owner thread and invokes any registered {@link #onClose} listener. */
        @Override public void close() {
            owner.checkOwner(); if (work == null) return;
            work = null;
            requested = false;
            scheduledInUpstream = false;
            channels.remove(this);
            Runnable listener = closeListener;
            closeListener = null;
            Throwable first = null;
            try { channel.close(); } catch (Throwable failure) { first = failure; }
            if (listener != null) {
                try { listener.run(); } catch (Throwable failure) { first = Cleanup.combine(first, failure); }
            }
            if (first != null) {
                Cleanup.rethrowFatal(first);
                if (first instanceof Error) throw (Error) first;
                if (first instanceof RuntimeException) throw (RuntimeException) first;
                throw new IllegalStateException("Frame channel cleanup failed", first);
            }
        }
    }
}
