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
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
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
    /** Most recent insets snapshot observed by this slot, replayed to late subscribers. */
    private InsetsSnapshot latestSnapshot;
    private View view;
    private Registration animation;

    /** Caller guarantees this listener slot is unused or has been handed over by its previous owner. */
    @MainThread @NonNull
    public static InsetsSlot claimExclusive(@NonNull ViewScope scope) {
        Objects.requireNonNull(scope, "scope").checkOpen(); View view = scope.view();
        synchronized (OWNERS) {
            WeakReference<InsetsSlot> current = OWNERS.get(view);
            if (current != null && current.get() != null) {
                throw new IllegalStateException(
                        "Insets listener slot already owned on " + view.getClass().getName()
                                + ": only one live InsetsSlot may own a View's OnApplyWindowInsetsListener at a time. Share the existing InsetsSlot or call handOffToExternalOwner()/close() first.");
            }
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
                if (current != null && current.get() != null) {
                    throw new IllegalStateException(
                            "Insets listener slot already owned on " + view.getClass().getName()
                                    + ": only one live InsetsSlot may own a View's OnApplyWindowInsetsListener at a time. Share the existing InsetsSlot or call handOffToExternalOwner()/close() first.");
                }
                OWNERS.put(view, new WeakReference<>(this));
            }
            ViewCompat.setOnApplyWindowInsetsListener(view, (target, insets) -> {
                dispatchSnapshot(insets);
                return insets; // Observe and local application never consume siblings' input.
            });
            ViewCompat.requestApplyInsets(view);
        } catch (Throwable failure) {
            try { registration.close(); }
            catch (Throwable cleanup) { failure = Cleanup.combine(failure, cleanup); }
            Cleanup.rethrowFatal(failure);
            if (failure instanceof Error) throw (Error) failure;
            if (failure instanceof RuntimeException) throw (RuntimeException) failure;
            throw new IllegalStateException("Insets slot claim failed", failure);
        }
    }

    private void refreshSnapshot() {
        observerSnapshot = observers.isEmpty() ? EMPTY_OBSERVERS : observers.toArray(EMPTY_OBSERVERS);
    }

    private boolean deliverToObserver(Observer observer, InsetsSnapshot snapshot) {
        if (view == null || scope.lifecycle().admissionClosed() || !scope.parentAdmissionOpen()) return false;
        Consumer<InsetsSnapshot> callback = observer.callback;
        if (callback == null) return true;
        ErrorSink sink = scope.errors();
        try {
            callback.accept(snapshot);
            return true;
        } catch (Throwable failure) {
            scope.fail(failure, sink);
            return false;
        }
    }

    private void dispatchSnapshot(WindowInsetsCompat insets) {
        if (insets == null || view == null || scope.lifecycle().admissionClosed() || !scope.parentAdmissionOpen()) return;
        InsetsSnapshot snapshot = InsetsSnapshot.copy(insets, Build.VERSION.SDK_INT, hostTargetSdk);
        latestSnapshot = snapshot;
        Observer[] snapshotObservers = observerSnapshot;
        if (snapshotObservers.length == 0) return;
        for (Observer observer : snapshotObservers) {
            if (!deliverToObserver(observer, snapshot)) break;
        }
    }

    /** Caller also transfers ownership of the animation callback's setter-only slot. */
    @MainThread @NonNull
    public Registration enableAnimationUpdatesInOwnedSlot() {
        requireOpen();
        if (animation != null) {
            throw new IllegalStateException(
                    "Animation callback already owned on this InsetsSlot: call enableAnimationUpdatesInOwnedSlot() at most once, or close the previous Registration before enabling again.");
        }
        View target = view;
        ViewCompat.setWindowInsetsAnimationCallback(target,
                new WindowInsetsAnimationCompat.Callback(WindowInsetsAnimationCompat.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                    @Override public WindowInsetsCompat onProgress(WindowInsetsCompat insets,
                            List<WindowInsetsAnimationCompat> runningAnimations) {
                        dispatchSnapshot(insets); return insets;
                    }
                });
        animation = new Registration(scope.dispatcher(), () -> {
            animation = null;
            ViewCompat.setWindowInsetsAnimationCallback(target, null);
        });
        return animation;
    }

    /**
     * Subscribes to copied {@link InsetsSnapshot} updates on the owner thread. Prefer querying
     * {@link InsetsSnapshot#combined(int)} inside {@code callback} to avoid materializing all types.
     * If this slot has already received insets, the latest snapshot is pushed immediately.
     * Closing the returned {@link Registration} unregisters only this observer.
     */
    @MainThread @NonNull
    public Registration observe(@NonNull Consumer<InsetsSnapshot> callback) {
        requireOpen();
        Observer entry = new Observer(Objects.requireNonNull(callback, "callback"));
        observers.add(entry);
        refreshSnapshot();
        Registration handle = new Registration(scope.dispatcher(), () -> {
            entry.callback = null;
            observers.remove(entry);
            refreshSnapshot();
        });
        InsetsSnapshot cached = latestSnapshot;
        if (cached != null) deliverToObserver(entry, cached);
        return handle;
    }

    /**
     * Applies insets matching {@code typeMask} to this slot's owned view padding with RTL mapping
     * and baseline restoration on {@link LocalLayout#close()}. Requires at least
     * {@link WindowSession.Permission#APPLY_LOCAL}.
     */
    @MainThread @NonNull
    public LocalLayout applyPaddingToOwnedContainer(int typeMask) {
        requireOpen();
        return applyLayout(view, typeMask, false);
    }

    /**
     * Applies insets observed on this slot to an owned child/target container's padding, preserving
     * baseline restoration and mutual exclusion per {@code (target, property)}.
     */
    @MainThread @NonNull
    public LocalLayout applyPaddingToOwnedContainer(@NonNull View target, int typeMask) {
        requireOpen();
        return applyLayout(Objects.requireNonNull(target, "target"), typeMask, false);
    }

    /**
     * Applies insets matching {@code typeMask} to this slot's owned view margins (requires
     * {@link ViewGroup.MarginLayoutParams}) with RTL mapping and baseline restoration on
     * {@link LocalLayout#close()}. Requires at least {@link WindowSession.Permission#APPLY_LOCAL}.
     */
    @MainThread @NonNull
    public LocalLayout applyMarginsToOwnedContainer(int typeMask) {
        requireOpen();
        return applyLayout(view, typeMask, true);
    }

    /**
     * Applies insets observed on this slot to an owned child/target container's margins (for
     * example receiving insets on a full-screen scrim frame while offsetting its inner card),
     * preserving baseline restoration and mutual exclusion per {@code (target, property)}.
     */
    @MainThread @NonNull
    public LocalLayout applyMarginsToOwnedContainer(@NonNull View target, int typeMask) {
        requireOpen();
        return applyLayout(Objects.requireNonNull(target, "target"), typeMask, true);
    }

    private LocalLayout applyLayout(View target, int typeMask, boolean margins) {
        scope.session().requirePermission(WindowSession.Permission.APPLY_LOCAL);
        if (typeMask == 0 || (typeMask & ~InsetsSnapshot.SUPPORTED_TYPES) != 0) {
            throw new IllegalArgumentException(
                    "Unsupported inset types: typeMask=0x" + Integer.toHexString(typeMask)
                            + " must be non-zero and contain only bits in InsetsSnapshot.SUPPORTED_TYPES (0x"
                            + Integer.toHexString(InsetsSnapshot.SUPPORTED_TYPES) + ").");
        }
        for (int i = 0, size = observers.size(); i < size; i++) {
            LocalLayout existing = observers.get(i).layout;
            if (existing != null && existing.target == target && existing.margins == margins) {
                throw new IllegalStateException(
                        "Layout property already owned: " + (margins ? "margins" : "padding") + " on "
                                + target.getClass().getName()
                                + " is already managed by an active LocalLayout on this InsetsSlot. Close the existing LocalLayout first.");
            }
        }
        LocalLayout layout = new LocalLayout(target, typeMask, margins);
        InsetsSnapshot cached = latestSnapshot;
        if (cached != null) deliverToObserver(layout.observer, cached);
        return layout;
    }

    private void requireOpen() { scope.checkOpen(); if (view == null) throw new IllegalStateException("Insets slot closed: its view was released (the slot, its view scope or its window session is closed), so the call is refused. Open a new slot from a live scope."); }
    /** Close before the next owner calls setOnApplyWindowInsetsListener; no hidden getter is used. */
    @MainThread public void handOffToExternalOwner() { close(); }
    @MainThread @Override public void close() { registration.close(); }

    private void releaseOwned() {
        View target = view;
        if (target == null) return;
        List<AutoCloseable> releasing = null;
        if (animation != null) {
            releasing = new ArrayList<>();
            releasing.add(animation);
        }
        for (int i = 0, size = observers.size(); i < size; i++) {
            LocalLayout layout = observers.get(i).layout;
            if (layout != null) {
                if (releasing == null) releasing = new ArrayList<>();
                releasing.add(layout);
            }
        }
        // LocalLayout needs its target view until it has conditionally restored its writes.
        try { if (releasing != null) Cleanup.closeAll(releasing); }
        finally {
            view = null;
            latestSnapshot = null;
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

    private static InsetsValue horizontalFlip(InsetsValue value) {
        return new InsetsValue(value.right, value.top, value.left, value.bottom);
    }

    private static final class Observer {
        Consumer<InsetsSnapshot> callback;
        LocalLayout layout;
        Observer(Consumer<InsetsSnapshot> callback) { this.callback = callback; }
    }

    public final class LocalLayout implements AutoCloseable {
        private final boolean margins;
        private final InsetsBaseline baseline;
        private final Observer observer;
        private View target;
        private InsetsValue initialBaseline;
        private InsetsValue lastWritten;
        private int baselineLayoutDirection;
        private boolean baselineRelative;
        private boolean closed;

        private LocalLayout(View target, int mask, boolean margins) {
            this.target = target;
            this.margins = margins;
            InsetsValue initial = read(target);
            baseline = new InsetsBaseline(initial);
            recordBaselineOrigin(target, initial);
            observer = new Observer(snapshot -> {
                View ownedTarget = this.target;
                if (ownedTarget == null) return;
                InsetsValue current = read(ownedTarget);
                InsetsValue applyCurrent = current;
                if (!baselineRelative && ownedTarget.isLayoutDirectionResolved()) {
                    int direction = ownedTarget.getLayoutDirection();
                    if (direction != baselineLayoutDirection) {
                        if (lastWritten == null) {
                            if (isHorizontalFlip(current, initialBaseline)) {
                                baselineLayoutDirection = direction;
                                initialBaseline = current;
                                baseline.rebase(current);
                            }
                        } else if (current.equals(lastWritten)) {
                            // Once write() switched the target to relative edges, Android keeps
                            // start/end unchanged across direction flips, so flip the physical
                            // baseline in relative coordinates before re-applying.
                            InsetsValue flipped = horizontalFlip(initialBaseline);
                            baselineLayoutDirection = direction;
                            initialBaseline = flipped;
                            baseline.rebase(flipped);
                            applyCurrent = flipped;
                        }
                    }
                }
                InsetsValue next = baseline.apply(applyCurrent, toRelative(ownedTarget, snapshot.combined(mask)));
                if (!current.equals(next)) {
                    write(ownedTarget, next);
                    lastWritten = next;
                } else if (lastWritten != null) {
                    lastWritten = next;
                }
            });
            observer.layout = this; observers.add(observer);
            refreshSnapshot();
        }

        private void recordBaselineOrigin(View ownedTarget, InsetsValue origin) {
            initialBaseline = origin;
            lastWritten = null;
            baselineLayoutDirection = ownedTarget.getLayoutDirection();
            baselineRelative = margins
                    ? ((ViewGroup.MarginLayoutParams) ownedTarget.getLayoutParams()).isMarginRelative()
                    : ownedTarget.isPaddingRelative();
        }

        /** Current padding/margin is the new baseline, not a delta from the last insets. */
        @MainThread public void rebaseBaseline() {
            requireOpen();
            if (closed || target == null) {
                throw new IllegalStateException(
                        "Layout lease closed: rebaseBaseline() was refused because this LocalLayout ("
                                + (margins ? "margins" : "padding")
                                + ") has already been closed. Open a new LocalLayout from the live InsetsSlot.");
            }
            InsetsValue next = read(target);
            baseline.rebase(next);
            recordBaselineOrigin(target, next);
        }

        private InsetsValue toRelative(View ownedTarget, InsetsValue physical) {
            return ownedTarget.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL
                    ? new InsetsValue(physical.right, physical.top, physical.left, physical.bottom) : physical;
        }

        private InsetsValue read(View ownedTarget) {
            if (margins) {
                ViewGroup.LayoutParams lp = ownedTarget.getLayoutParams();
                if (!(lp instanceof ViewGroup.MarginLayoutParams)) {
                    throw new IllegalStateException(
                            "Owned container needs ViewGroup.MarginLayoutParams for margin insets on "
                                    + ownedTarget.getClass().getName() + ", but found "
                                    + (lp == null ? "null" : lp.getClass().getName())
                                    + ". Assign MarginLayoutParams before calling applyMarginsToOwnedContainer().");
                }
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                return new InsetsValue(mlp.getMarginStart(), mlp.topMargin, mlp.getMarginEnd(), mlp.bottomMargin);
            }
            return new InsetsValue(ownedTarget.getPaddingStart(), ownedTarget.getPaddingTop(), ownedTarget.getPaddingEnd(), ownedTarget.getPaddingBottom());
        }

        private void write(View ownedTarget, InsetsValue edges) {
            if (margins) {
                ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) ownedTarget.getLayoutParams();
                lp.setMarginStart(edges.left); lp.topMargin = edges.top; lp.setMarginEnd(edges.right); lp.bottomMargin = edges.bottom;
                ownedTarget.setLayoutParams(lp);
            } else ownedTarget.setPaddingRelative(edges.left, edges.top, edges.right, edges.bottom);
        }

        @MainThread @Override public void close() {
            scope.dispatcher().checkOwner(); if (closed) return; closed = true;
            observer.callback = null; observer.layout = null; observers.remove(observer);
            refreshSnapshot();
            View ownedTarget = target;
            target = null;
            if (ownedTarget != null && (!margins || ownedTarget.getLayoutParams() instanceof ViewGroup.MarginLayoutParams)) {
                InsetsValue current = read(ownedTarget);
                if (!baselineRelative && lastWritten != null
                        && ownedTarget.isLayoutDirectionResolved()
                        && ownedTarget.getLayoutDirection() != baselineLayoutDirection
                        && current.equals(lastWritten)) {
                    InsetsValue flipped = horizontalFlip(initialBaseline);
                    if (!current.equals(flipped)) write(ownedTarget, flipped);
                } else {
                    InsetsValue restore = baseline.restoreIfOwned(current);
                    if (!current.equals(restore)) write(ownedTarget, restore);
                }
            }
        }
    }
}
