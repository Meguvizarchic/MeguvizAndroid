// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.window;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsAnimationCompat;
import androidx.core.view.WindowInsetsCompat;
import io.github.jichuo1.meguviz.android.runtime.core.ErrorSink;
import io.github.jichuo1.meguviz.android.runtime.core.Registration;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.Consumer;

/** Explicit ownership of a setter-only listener slot; direct writes while leased violate the contract. */
public final class InsetsSlot implements AutoCloseable {
    private static final WeakHashMap<View, WeakReference<InsetsSlot>> OWNERS = new WeakHashMap<>();
    private static final Observer[] EMPTY_OBSERVERS = new Observer[0];
    private final ViewScope scope;
    private final Registration registration;
    private final int hostTargetSdk;
    private final List<Observer> observers = new ArrayList<>();
    /** Immutable dispatch snapshot; replaced wholesale whenever observers changes. */
    private volatile Observer[] observerSnapshot = EMPTY_OBSERVERS;
    private View view;
    private boolean paddingOwned, marginsOwned;
    private Registration animation;

    /** Caller guarantees this listener slot is unused or has been handed over by its previous owner. */
    public static InsetsSlot claimExclusive(ViewScope scope) {
        scope.checkOpen(); View view = scope.view();
        synchronized (OWNERS) {
            WeakReference<InsetsSlot> current = OWNERS.get(view);
            if (current != null && current.get() != null) throw new IllegalStateException("Insets listener slot already owned");
        }
        return new InsetsSlot(scope, view);
    }

    private static int resolveTargetSdk(View view) {
        Context context = view.getContext();
        ApplicationInfo info = context != null ? context.getApplicationInfo() : null;
        return info != null ? info.targetSdkVersion : Build.VERSION.SDK_INT;
    }

    private InsetsSlot(ViewScope scope, View view) {
        this.scope = scope; this.view = view;
        this.hostTargetSdk = resolveTargetSdk(view);
        registration = new Registration(scope.dispatcher(), this::releaseOwned);
        scope.own(registration);
        try {
            synchronized (OWNERS) {
                WeakReference<InsetsSlot> current = OWNERS.get(view);
                if (current != null && current.get() != null) throw new IllegalStateException("Insets listener slot already owned");
                OWNERS.put(view, new WeakReference<>(this));
            }
            ViewCompat.setOnApplyWindowInsetsListener(view, (target, insets) -> {
                dispatchSnapshot(insets);
                return insets; // Observe and local application never consume siblings' input.
            });
            ViewCompat.requestApplyInsets(view);
        } catch (Throwable failure) {
            try { registration.close(); }
            catch (Throwable cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private void refreshSnapshot() {
        observerSnapshot = observers.isEmpty() ? EMPTY_OBSERVERS : observers.toArray(EMPTY_OBSERVERS);
    }

    private void dispatchSnapshot(WindowInsetsCompat insets) {
        if (view == null || scope.lifecycle().admissionClosed() || !scope.parentAdmissionOpen()) return;
        Observer[] snapshotObservers = observerSnapshot;
        if (snapshotObservers.length == 0) return;
        InsetsSnapshot snapshot = InsetsSnapshot.copy(insets, Build.VERSION.SDK_INT, hostTargetSdk);
        for (Observer observer : snapshotObservers) {
            if (view == null || scope.lifecycle().admissionClosed() || !scope.parentAdmissionOpen()) break;
            Consumer<InsetsSnapshot> callback = observer.callback;
            if (callback != null) {
                ErrorSink sink = scope.errors();
                try { callback.accept(snapshot); }
                catch (Throwable failure) { scope.fail(failure, sink); break; }
            }
        }
    }

    /** Caller also transfers ownership of the animation callback's setter-only slot. */
    public Registration enableAnimationUpdatesInOwnedSlot() {
        requireOpen(); if (animation != null) throw new IllegalStateException("Animation callback already owned");
        View target = view;
        ViewCompat.setWindowInsetsAnimationCallback(target,
                new WindowInsetsAnimationCompat.Callback(WindowInsetsAnimationCompat.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                    @Override public WindowInsetsCompat onProgress(WindowInsetsCompat insets,
                            List<WindowInsetsAnimationCompat> runningAnimations) {
                        dispatchSnapshot(insets); return insets;
                    }
                });
        animation = new Registration(scope.dispatcher(), () -> {
            ViewCompat.setWindowInsetsAnimationCallback(target, null); animation = null;
        });
        return animation;
    }

    public Registration observe(Consumer<InsetsSnapshot> callback) {
        requireOpen(); Observer entry = new Observer(Objects.requireNonNull(callback)); observers.add(entry);
        refreshSnapshot();
        return new Registration(scope.dispatcher(), () -> { entry.callback = null; observers.remove(entry); refreshSnapshot(); });
    }

    public LocalLayout applyPaddingToOwnedContainer(int typeMask) { return applyLayout(typeMask, false); }
    public LocalLayout applyMarginsToOwnedContainer(int typeMask) { return applyLayout(typeMask, true); }

    private LocalLayout applyLayout(int typeMask, boolean margins) {
        requireOpen(); scope.session().requirePermission(WindowSession.Permission.APPLY_LOCAL);
        if (typeMask == 0 || (typeMask & ~InsetsSnapshot.SUPPORTED_TYPES) != 0)
            throw new IllegalArgumentException("Unsupported inset types");
        if (margins ? marginsOwned : paddingOwned) throw new IllegalStateException("Layout property already owned");
        LocalLayout result = new LocalLayout(typeMask, margins);
        if (margins) marginsOwned = true; else paddingOwned = true;
        return result;
    }

    private void requireOpen() { scope.checkOpen(); if (view == null) throw new IllegalStateException("Insets slot closed: its view was released (the slot, its view scope or its window session is closed), so the call is refused. Open a new slot from a live scope."); }
    /** Close before the next owner calls setOnApplyWindowInsetsListener; no hidden getter is used. */
    public void handOffToExternalOwner() { close(); }
    @Override public void close() { registration.close(); }

    private void releaseOwned() {
        View target = view;
        if (target == null) return;
        List<AutoCloseable> releasing = null;
        if (animation != null) {
            releasing = new ArrayList<>();
            releasing.add(animation);
        }
        for (int i = 0, size = observers.size(); i < size; i++) {
            AutoCloseable layout = observers.get(i).layout;
            if (layout != null) {
                if (releasing == null) releasing = new ArrayList<>();
                releasing.add(layout);
            }
        }
        // LocalLayout needs its view until it has conditionally restored its writes.
        try { if (releasing != null) Cleanup.closeAll(releasing); }
        finally {
            view = null;
            for (int i = 0, size = observers.size(); i < size; i++) observers.get(i).callback = null;
            observers.clear();
            observerSnapshot = EMPTY_OBSERVERS;
            boolean ownedByThis;
            synchronized (OWNERS) {
                WeakReference<InsetsSlot> current = OWNERS.get(target);
                ownedByThis = current != null && current.get() == this;
                if (ownedByThis) OWNERS.remove(target);
            }
            if (ownedByThis) ViewCompat.setOnApplyWindowInsetsListener(target, null);
        }
    }

    private static boolean isHorizontalFlip(InsetsValue current, InsetsValue initial) {
        return current.left == initial.right && current.right == initial.left
                && current.top == initial.top && current.bottom == initial.bottom;
    }

    private static final class Observer {
        Consumer<InsetsSnapshot> callback;
        AutoCloseable layout;
        Observer(Consumer<InsetsSnapshot> callback) { this.callback = callback; }
    }

    public final class LocalLayout implements AutoCloseable {
        private final boolean margins;
        private final InsetsBaseline baseline;
        private final Observer observer;
        private InsetsValue initialBaseline;
        private int baselineLayoutDirection;
        private boolean baselineResolved;
        private boolean baselineRelative;
        private boolean appliedOnce;
        private boolean closed;

        private LocalLayout(int mask, boolean margins) {
            this.margins = margins;
            InsetsValue initial = read();
            baseline = new InsetsBaseline(initial);
            recordBaselineOrigin(initial);
            observer = new Observer(snapshot -> {
                InsetsValue current = read();
                if (!appliedOnce && !baselineResolved && !baselineRelative && view.isLayoutDirectionResolved()) {
                    baselineResolved = true;
                    int direction = view.getLayoutDirection();
                    if (direction != baselineLayoutDirection && isHorizontalFlip(current, initialBaseline)) {
                        baselineLayoutDirection = direction;
                        initialBaseline = current;
                        baseline.rebase(current);
                    }
                }
                InsetsValue next = baseline.apply(current, toRelative(snapshot.combined(mask)));
                appliedOnce = true;
                if (!current.equals(next)) write(next);
            });
            observer.layout = this; observers.add(observer);
            refreshSnapshot();
        }

        private void recordBaselineOrigin(InsetsValue origin) {
            initialBaseline = origin;
            baselineLayoutDirection = view.getLayoutDirection();
            baselineResolved = view.isLayoutDirectionResolved();
            baselineRelative = margins
                    ? ((ViewGroup.MarginLayoutParams) view.getLayoutParams()).isMarginRelative()
                    : view.isPaddingRelative();
            appliedOnce = false;
        }

        /** Current padding/margin is the new baseline, not a delta from the last insets. */
        public void rebaseBaseline() {
            requireOpen(); if (closed) throw new IllegalStateException("Layout lease closed");
            InsetsValue next = read();
            baseline.rebase(next);
            recordBaselineOrigin(next);
        }

        private InsetsValue toRelative(InsetsValue physical) {
            return view.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL
                    ? new InsetsValue(physical.right, physical.top, physical.left, physical.bottom) : physical;
        }

        private InsetsValue read() {
            if (margins) {
                if (!(view.getLayoutParams() instanceof ViewGroup.MarginLayoutParams))
                    throw new IllegalStateException("Owned container needs MarginLayoutParams");
                ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) view.getLayoutParams();
                return new InsetsValue(lp.getMarginStart(), lp.topMargin, lp.getMarginEnd(), lp.bottomMargin);
            }
            return new InsetsValue(view.getPaddingStart(), view.getPaddingTop(), view.getPaddingEnd(), view.getPaddingBottom());
        }

        private void write(InsetsValue edges) {
            if (margins) {
                ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) view.getLayoutParams();
                lp.setMarginStart(edges.left); lp.topMargin = edges.top; lp.setMarginEnd(edges.right); lp.bottomMargin = edges.bottom;
                view.setLayoutParams(lp);
            } else view.setPaddingRelative(edges.left, edges.top, edges.right, edges.bottom);
        }

        @Override public void close() {
            scope.dispatcher().checkOwner(); if (closed) return; closed = true;
            observer.callback = null; observer.layout = null; observers.remove(observer);
            refreshSnapshot();
            try {
                if (view != null && (!margins || view.getLayoutParams() instanceof ViewGroup.MarginLayoutParams)) {
                    InsetsValue current = read();
                    InsetsValue restore = baseline.restoreIfOwned(current);
                    if (!current.equals(restore)) write(restore);
                }
            } finally {
                if (margins) marginsOwned = false; else paddingOwned = false;
            }
        }
    }
}
