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
import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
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
    private static final ViewScope[] EMPTY_VIEWS = new ViewScope[0];
    private static final WindowFrameChannel[] EMPTY_CHANNELS = new WindowFrameChannel[0];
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
    private ViewScope[] viewSnapshot = EMPTY_VIEWS;
    private final List<WindowFrameChannel> channels = new ArrayList<>();
    private WindowFrameChannel[] channelSnapshot = EMPTY_CHANNELS;
    private Window window;
    private Context resourceContext;
    private View decor;
    private boolean started;
    private boolean visible = true;
    private long activeNotificationCount;
    private final View.OnAttachStateChangeListener attachment = new View.OnAttachStateChangeListener() {
        @Override public void onViewAttachedToWindow(View view) {
            if (lifecycle.admissionClosed()) return;
            refreshConfiguration();
            if (lifecycle.admissionClosed()) return;
            long before = activeNotificationCount;
            if (!lifecycle.trySetAttached(true)) return;
            if (activeNotificationCount == before) refreshActivity();
        }
        @Override public void onViewDetachedFromWindow(View view) {
            long before = activeNotificationCount;
            if (!lifecycle.trySetAttached(false)) return;
            if (activeNotificationCount == before) refreshActivity();
        }
    };

    /**
     * Opens a window session on the main thread using {@code context.getPackageName()} as the
     * resource namespace; equivalent to
     * {@link #open(Window, Context, String, Permission) open(window, context, context.getPackageName(), permission)}.
     */
    @MainThread @NonNull
    public static WindowSession open(@NonNull Window window, @NonNull Context context, @NonNull Permission permission) {
        Objects.requireNonNull(context, "context");
        return open(window, context, context.getPackageName(), permission);
    }

    /**
     * Opens a window session on the main thread using {@link MainThreadDispatcher#shared()} and a
     * lazily created {@link FrameScheduler} backed by {@link BudgetFrameDriver} (deadline-aware on
     * API 33+, falling back to {@code Choreographer} on API 27–32).
     *
     * <p>For AndroidX {@code ComponentActivity}/{@code AppCompatActivity}, prefer
     * {@code LifecycleAdapters.openWindow(...)} so start/stop/destroy forward automatically.</p>
     */
    @MainThread @NonNull
    public static WindowSession open(@NonNull Window window, @NonNull Context context, @NonNull String namespace, @NonNull Permission permission) {
        MainThreadDispatcher owner = MainThreadDispatcher.shared();
        owner.checkOwner();
        return new WindowSession(owner, null, true, window, context, namespace, permission, DEFAULT_ERROR_SINK);
    }

    /** A shared scheduler remains owned by its creator when this window closes. */
    @NonNull public static WindowSession open(@NonNull OwnerDispatcher owner, @NonNull FrameScheduler scheduler, @NonNull Window window,
                                              @NonNull Context context, @NonNull String namespace, @NonNull Permission permission, @NonNull ErrorSink errors) {
        return new WindowSession(owner, Objects.requireNonNull(scheduler, "scheduler"), false, window, context, namespace, permission, errors);
    }

    private WindowSession(OwnerDispatcher owner, FrameScheduler scheduler, boolean ownsScheduler, Window window,
                          Context context, String namespace, Permission permission, ErrorSink errors) {
        this.owner = Objects.requireNonNull(owner, "owner"); owner.checkOwner();
        this.scheduler = ownsScheduler ? scheduler : Objects.requireNonNull(scheduler, "scheduler");
        this.ownsScheduler = ownsScheduler;
        this.window = Objects.requireNonNull(window, "window");
        this.permission = Objects.requireNonNull(permission, "permission");
        resourceContext = Objects.requireNonNull(context, "context");
        Objects.requireNonNull(namespace, "namespace");
        errorSink = Objects.requireNonNull(errors, "errors");
        if (permission == Permission.OWN_WINDOW) {
            synchronized (WINDOW_OWNERS) {
                WeakReference<WindowSession> previous = WINDOW_OWNERS.get(window);
                if (previous != null && previous.get() != null) {
                    throw new IllegalStateException(
                            "Window already has an OWN_WINDOW owner: at most one live OWN_WINDOW WindowSession is allowed per Window. Close the existing owner session first, or open an OBSERVE/APPLY_LOCAL session instead.");
                }
            }
        }
        lifecycle = new LifecycleScope(owner, errors);
        resources = new ResourceScope(owner, context, namespace, 128);
        boolean attachedListener = false;
        try {
            decor = window.getDecorView();
            if (decor == null) {
                throw new IllegalStateException(
                        "Window has no decor view: Window.getDecorView() returned null. Open the WindowSession after the Window has been initialized.");
            }
            lifecycle.onClose(this::releaseOwned);
            // Registered before any caller can obtain lifecycle() so children and channels sync before external observers.
            lifecycle.observeActive(active -> {
                activeNotificationCount++;
                refreshActivity();
            });
            decor.addOnAttachStateChangeListener(attachment);
            attachedListener = true;
            lifecycle.setAttached(decor.isAttachedToWindow());
            if (permission == Permission.OWN_WINDOW) {
                synchronized (WINDOW_OWNERS) {
                    WeakReference<WindowSession> previous = WINDOW_OWNERS.get(window);
                    if (previous != null && previous.get() != null) {
                        throw new IllegalStateException(
                                "Window already has an OWN_WINDOW owner: at most one live OWN_WINDOW WindowSession is allowed per Window. Close the existing owner session first, or open an OBSERVE/APPLY_LOCAL session instead.");
                    }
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

    @AnyThread @NonNull public OwnerDispatcher dispatcher() { return owner; }
    @AnyThread @NonNull public Permission permission() { return permission; }
    @AnyThread @NonNull public LifecycleScope lifecycle() { return lifecycle; }
    @MainThread @NonNull public ResourceScope resources() { checkOpen(); return resources; }
    /** Cold-path access to an existing binding's authoritative domain, including local themes. */
    @MainThread @NonNull public ResourceScope resourcesFor(@NonNull View view) {
        checkOpen(); Objects.requireNonNull(view, "view");
        ViewScope scope = views.get(view);
        if (scope == null) {
            throw new IllegalArgumentException(
                    "View is not scoped in this window session: call session.scope(view) before requesting resourcesFor(view) for "
                            + view.getClass().getName() + ".");
        }
        return scope.resources();
    }
    @MainThread @NonNull public FrameScheduler scheduler() { checkOpen(); return ensureScheduler(); }
    @MainThread @NonNull public Window window() { checkOpen(); return window; }
    ErrorSink errors() { return errorSink; }
    void checkOpen() {
        owner.checkOwner();
        if (lifecycle.admissionClosed()) throw new IllegalStateException("Window session closed or closing: the session was closed or is being closed (for example its window was destroyed), so new work is refused. Use the session of the current window.");
    }
    @MainThread public void requirePermission(@NonNull Permission required) {
        checkOpen();
        Objects.requireNonNull(required, "required");
        if (permission.ordinal() < required.ordinal()) {
            throw new SecurityException("Insufficient window permission: requires " + required
                    + ", but this WindowSession was opened with " + permission
                    + ". Reopen the session with Permission." + required + " or higher.");
        }
    }
    @MainThread @NonNull public ViewScope scope(@NonNull View view) { return scope(view, resources.state().namespace()); }
    @MainThread @NonNull public ViewScope scope(@NonNull View view, @NonNull String resourceNamespace) {
        checkOpen();
        Objects.requireNonNull(view, "view"); Objects.requireNonNull(resourceNamespace, "resourceNamespace");
        if (views.containsKey(view)) {
            throw new IllegalStateException("View already scoped in this window session: "
                    + view.getClass().getName()
                    + " already has an active ViewScope. Reuse the existing ViewScope or close it before scoping again.");
        }
        ViewScope result = new ViewScope(this, view, resourceNamespace);
        views.put(view, result);
        singleView = views.size() == 1 ? result : null;
        viewSnapshot = null;
        return result;
    }
    boolean sharesResources(Context context, String namespace) {
        return context == resourceContext && resources.state().namespace().equals(namespace);
    }
    void released(View view, ViewScope scope) {
        if (view != null && views.get(view) == scope) {
            views.remove(view);
            viewSnapshot = null;
        }
        if (singleView == scope) singleView = null;
        if (views.size() == 1 && singleView == null) singleView = views.values().iterator().next();
    }
    private ViewScope[] snapshotViews() {
        ViewScope[] current = viewSnapshot;
        if (current == null) {
            current = views.isEmpty() ? EMPTY_VIEWS : views.values().toArray(EMPTY_VIEWS);
            viewSnapshot = current;
        }
        return current;
    }
    private WindowFrameChannel[] snapshotChannels() {
        WindowFrameChannel[] current = channelSnapshot;
        if (current == null) {
            current = channels.isEmpty() ? EMPTY_CHANNELS : channels.toArray(EMPTY_CHANNELS);
            channelSnapshot = current;
        }
        return current;
    }
    boolean started() { return started; }
    boolean visible() { return visible; }
    @MainThread public void setStarted(boolean started) {
        checkOpen();
        if (this.started == started) return;
        boolean previous = this.started;
        this.started = started;
        long before = activeNotificationCount;
        try { lifecycle.setStarted(started); }
        catch (Throwable failure) { this.started = previous; throw failure; }
        if (lifecycle.admissionClosed()) {
            if (started) this.started = previous;
            return;
        }
        if (activeNotificationCount == before) refreshActivity();
    }
    /**
     * Owner-thread safe state sync: updates started state and returns {@code true} while admission
     * is open, or returns {@code false} without throwing if close has already been requested.
     */
    @MainThread public boolean trySetStarted(boolean started) {
        owner.checkOwner();
        if (lifecycle.admissionClosed()) return false;
        if (this.started == started) return !lifecycle.admissionClosed();
        boolean previous = this.started;
        this.started = started;
        long before = activeNotificationCount;
        if (!lifecycle.trySetStarted(started)) {
            this.started = previous;
            return false;
        }
        if (lifecycle.admissionClosed()) {
            if (started) this.started = previous;
            return false;
        }
        if (activeNotificationCount == before) refreshActivity();
        if (lifecycle.admissionClosed()) {
            if (started) this.started = previous;
            return false;
        }
        return true;
    }
    @MainThread public void setVisible(boolean visible) {
        checkOpen();
        if (this.visible == visible) return;
        boolean previous = this.visible;
        this.visible = visible;
        long before = activeNotificationCount;
        try { lifecycle.setVisible(visible); }
        catch (Throwable failure) { this.visible = previous; throw failure; }
        if (lifecycle.admissionClosed()) {
            if (visible) this.visible = previous;
            return;
        }
        if (activeNotificationCount == before) refreshActivity();
    }
    /**
     * Owner-thread safe state sync: updates visibility state and returns {@code true} while
     * admission is open, or returns {@code false} without throwing if close has already been requested.
     */
    @MainThread public boolean trySetVisible(boolean visible) {
        owner.checkOwner();
        if (lifecycle.admissionClosed()) return false;
        if (this.visible == visible) return !lifecycle.admissionClosed();
        boolean previous = this.visible;
        this.visible = visible;
        long before = activeNotificationCount;
        if (!lifecycle.trySetVisible(visible)) {
            this.visible = previous;
            return false;
        }
        if (lifecycle.admissionClosed()) {
            if (visible) this.visible = previous;
            return false;
        }
        if (activeNotificationCount == before) refreshActivity();
        if (lifecycle.admissionClosed()) {
            if (visible) this.visible = previous;
            return false;
        }
        return true;
    }
    @MainThread public void refreshConfiguration() {
        checkOpen(); resources.refreshConfiguration();
        int count = views.size();
        if (count == 0) return;
        if (count == 1) {
            ViewScope only = singleView != null ? singleView : views.values().iterator().next();
            only.refreshResources();
            return;
        }
        ViewScope[] snapshot = snapshotViews();
        for (int i = 0, len = snapshot.length; i < len; i++) {
            if (lifecycle.admissionClosed()) return;
            snapshot[i].refreshResources();
        }
    }
    private void refreshActivity() {
        if (lifecycle.admissionClosed()) return;
        Throwable first = null;
        int viewCount = views.size();
        if (viewCount == 1) {
            ViewScope only = singleView != null ? singleView : views.values().iterator().next();
            if (!lifecycle.admissionClosed()) {
                try { only.refreshOwner(); }
                catch (Throwable failure) { first = Cleanup.combine(first, failure); }
            }
        } else if (viewCount > 1) {
            ViewScope[] snapshot = snapshotViews();
            for (int i = 0, len = snapshot.length; i < len; i++) {
                if (lifecycle.admissionClosed()) break;
                try { snapshot[i].refreshOwner(); }
                catch (Throwable failure) { first = Cleanup.combine(first, failure); }
            }
        }
        if (!lifecycle.admissionClosed()) {
            int channelCount = channels.size();
            if (channelCount == 1) {
                try { channels.get(0).refresh(); }
                catch (Throwable failure) { first = Cleanup.combine(first, failure); }
            } else if (channelCount > 1) {
                WindowFrameChannel[] snapshot = snapshotChannels();
                for (int i = 0, len = snapshot.length; i < len; i++) {
                    if (lifecycle.admissionClosed()) break;
                    try { snapshot[i].refresh(); }
                    catch (Throwable failure) { first = Cleanup.combine(first, failure); }
                }
            }
        }
        if (first != null) {
            Cleanup.rethrowFatal(first);
            if (first instanceof Error) throw (Error) first;
            if (first instanceof RuntimeException) throw (RuntimeException) first;
            throw new IllegalStateException("Window activity refresh failed", first);
        }
    }
    /** Registers a session-lifetime {@link Registration} closed when this session closes. */
    @MainThread @NonNull public Registration own(@NonNull Registration registration) {
        return lifecycle.own(Objects.requireNonNull(registration, "registration"));
    }
    /**
     * Opens a window-scoped frame channel that automatically pauses frame delivery while the
     * session is inactive and closes when the session closes. Lazily creates the session's
     * {@link FrameScheduler} on first use.
     */
    @MainThread @NonNull public WindowFrameChannel openFrameChannel(@NonNull Object identity, @NonNull FrameScheduler.FrameWork callback, int quota) {
        checkOpen();
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(callback, "callback");
        WindowFrameChannel result = new WindowFrameChannel(ensureScheduler(), identity, callback, quota);
        channels.add(result);
        channelSnapshot = null;
        return result;
    }
    /** Thread-safe close request; stops admission immediately and posts owner-thread teardown if off-main. */
    @AnyThread @NonNull public LifecycleScope.CloseRequest requestClose() { return lifecycle.requestClose(); }
    /** Closes this window session idempotently on the owner thread, releasing views, channels, resources, and owned scheduler. */
    @MainThread @Override public void close() { lifecycle.close(); }
    private void releaseOwned() {
        List<AutoCloseable> releasing = new ArrayList<>(views.size() + channels.size() + 3);
        releasing.addAll(views.values()); views.clear(); singleView = null; viewSnapshot = EMPTY_VIEWS;
        releasing.addAll(channels); channels.clear(); channelSnapshot = EMPTY_CHANNELS;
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
            this.work = Objects.requireNonNull(work, "work");
            channel = targetScheduler.openChannel(identity, (tick, allowance) -> {
                scheduledInUpstream = false;
                if (!lifecycle.isActive() || this.work == null) return 0;
                requested = false;
                return this.work.drain(tick, allowance);
            }, quota);
            channel.onClose(this::onUpstreamClosed);
        }

        /** Returns {@code true} once this channel has closed directly or via its upstream scheduler/session. Owner thread only. */
        @MainThread public boolean isClosed() { owner.checkOwner(); return work == null; }

        /**
         * Registers a single owner-thread close listener invoked when this channel closes directly
         * or when its upstream {@link FrameScheduler} / {@link WindowSession} closes.
         */
        @MainThread public void onClose(@NonNull Runnable listener) {
            owner.checkOwner();
            if (work == null) throw new IllegalStateException("Channel closed: this window frame channel was closed, so close listeners are refused. Open a new channel from the live session.");
            if (closeListener != null) {
                throw new IllegalStateException(
                        "Close listener already owned: WindowFrameChannel supports a single onClose() listener. Compose multiple teardown actions before calling onClose().");
            }
            closeListener = Objects.requireNonNull(listener, "listener");
        }

        /** Requests a frame callback on the owner thread; deferred automatically until the session is active. */
        @MainThread public void requestFrame() {
            checkOpen(); if (work == null) throw new IllegalStateException("Channel closed: this window frame channel was closed, so requestFrame() is refused. Open a new channel from the live session.");
            requested = true; refresh();
        }

        /** Cancels any pending frame request for this channel on the owner thread. */
        @MainThread public void cancelPending() {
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
            if (channels.remove(this)) channelSnapshot = null;
            Runnable listener = closeListener;
            closeListener = null;
            if (listener != null) listener.run();
        }

        /** Closes this channel idempotently on the owner thread and invokes any registered {@link #onClose} listener. */
        @MainThread @Override public void close() {
            owner.checkOwner(); if (work == null) return;
            work = null;
            requested = false;
            scheduledInUpstream = false;
            if (channels.remove(this)) channelSnapshot = null;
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
