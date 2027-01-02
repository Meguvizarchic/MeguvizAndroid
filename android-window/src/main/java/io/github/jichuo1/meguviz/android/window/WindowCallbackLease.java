// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.window;

import android.view.Window;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import io.github.jichuo1.meguviz.android.runtime.core.Registration;
import java.lang.ref.WeakReference;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.UnaryOperator;

/**
 * Scoped lease for wrapping a {@link Window.Callback} without clobbering successor wrappers or
 * retaining the {@link Window} strongly. Chain nodes hold callbacks via {@link WeakReference}, and
 * {@link #close()} restores the previous live callback only when the window's current callback is
 * still the one installed by this lease (unwinding any already-closed intermediate leases).
 */
public final class WindowCallbackLease implements AutoCloseable {
    private static final WeakHashMap<Window, Node> CHAINS = new WeakHashMap<>();
    private final Registration registration;
    private WindowCallbackLease(Registration registration) { this.registration = registration; }

    /**
     * Wraps the session window's current {@link Window.Callback} and registers automatic teardown
     * with {@code session}. Requires {@link WindowSession.Permission#OWN_WINDOW} on the owner thread.
     *
     * @throws SecurityException if {@code session} lacks {@code OWN_WINDOW} permission.
     * @throws IllegalStateException if the window has no callback or its callback changed during
     *     {@code wrapper.apply(previous)}.
     */
    @MainThread @NonNull
    public static WindowCallbackLease install(@NonNull WindowSession session, @NonNull UnaryOperator<Window.Callback> wrapper) {
        Objects.requireNonNull(session, "session").requirePermission(WindowSession.Permission.OWN_WINDOW);
        Objects.requireNonNull(wrapper, "wrapper");
        Window window = session.window();
        Window.Callback previous = window.getCallback();
        if (previous == null) {
            throw new IllegalStateException(
                    "Window has no callback: Window.getCallback() returned null, so WindowCallbackLease.install() cannot wrap it. Install the lease after the Window has a host callback.");
        }
        Window.Callback installed = Objects.requireNonNull(wrapper.apply(previous), "wrapper.apply(previous)");
        session.checkOpen();
        if (window.getCallback() != previous) {
            throw new IllegalStateException(
                    "Callback changed during wrapper creation: another caller replaced Window.getCallback() while wrapper.apply(previous) was running. Avoid mutating Window.setCallback() inside the wrapper factory.");
        }
        if (installed == previous) {
            Registration noop = new Registration(session.dispatcher(), () -> { });
            session.own(noop);
            return new WindowCallbackLease(noop);
        }
        window.setCallback(installed);
        Node node = new Node(installed, previous);
        synchronized (CHAINS) {
            pruneCollected(window);
            node.next = CHAINS.get(window);
            CHAINS.put(window, node);
        }
        Registration registration = new Registration(session.dispatcher(), () -> release(window, node));
        try { session.own(registration); }
        catch (Throwable failure) {
            try { release(window, node); }
            catch (Throwable cleanup) { failure = Cleanup.combine(failure, cleanup); }
            Cleanup.rethrowFatal(failure);
            if (failure instanceof Error) throw (Error) failure;
            if (failure instanceof RuntimeException) throw (RuntimeException) failure;
            throw new IllegalStateException("Window callback lease registration failed", failure);
        }
        return new WindowCallbackLease(registration);
    }

    private static void release(Window window, Node target) {
        Window.Callback restore = null;
        boolean shouldRestore = false;
        synchronized (CHAINS) {
            if (target.closed) return;
            target.closed = true;
            Window.Callback current = window.getCallback();
            Window.Callback installed = target.installedCallback();
            if (current != null && current == installed) {
                Window.Callback candidate = target.previousCallback();
                unlink(window, target);
                while (candidate != null) {
                    Node closedNode = findClosedByInstalled(window, candidate);
                    if (closedNode == null) break;
                    candidate = closedNode.previousCallback();
                    unlink(window, closedNode);
                }
                if (candidate != null) {
                    restore = candidate;
                    shouldRestore = true;
                }
                pruneCollected(window);
            } else {
                pruneIfAllClosedAndDetached(window, current);
            }
        }
        if (shouldRestore) window.setCallback(restore);
    }

    private static Node findClosedByInstalled(Window window, Window.Callback callback) {
        Node head = CHAINS.get(window);
        Node prev = null;
        for (Node cursor = head; cursor != null; ) {
            Node next = cursor.next;
            Window.Callback installed = cursor.installedCallback();
            if (installed == null) {
                removeLink(window, prev, cursor, next);
                cursor = next;
                continue;
            }
            if (cursor.closed && installed == callback) return cursor;
            prev = cursor;
            cursor = next;
        }
        return null;
    }

    private static void unlink(Window window, Node node) {
        Node prev = null;
        for (Node cursor = CHAINS.get(window); cursor != null; cursor = cursor.next) {
            if (cursor == node) {
                removeLink(window, prev, cursor, cursor.next);
                return;
            }
            prev = cursor;
        }
    }

    private static void pruneCollected(Window window) {
        Node prev = null;
        for (Node cursor = CHAINS.get(window); cursor != null; ) {
            Node next = cursor.next;
            if (cursor.installedCallback() == null) {
                removeLink(window, prev, cursor, next);
            } else {
                prev = cursor;
            }
            cursor = next;
        }
    }

    private static void pruneIfAllClosedAndDetached(Window window, Window.Callback current) {
        pruneCollected(window);
        Node head = CHAINS.get(window);
        if (head == null) return;
        for (Node cursor = head; cursor != null; cursor = cursor.next) {
            Window.Callback installed = cursor.installedCallback();
            if (!cursor.closed || installed == current) return;
        }
        CHAINS.remove(window);
        for (Node cursor = head; cursor != null; ) {
            Node next = cursor.next;
            cursor.clear();
            cursor = next;
        }
    }

    private static void removeLink(Window window, Node prev, Node node, Node next) {
        if (prev == null) {
            if (next == null) CHAINS.remove(window);
            else CHAINS.put(window, next);
        } else {
            prev.next = next;
        }
        node.clear();
    }

    @MainThread @Override public void close() { registration.close(); }

    private static final class Node {
        WeakReference<Window.Callback> installed;
        WeakReference<Window.Callback> previous;
        boolean closed;
        Node next;

        Node(Window.Callback installed, Window.Callback previous) {
            this.installed = new WeakReference<>(installed);
            this.previous = new WeakReference<>(previous);
        }

        Window.Callback installedCallback() {
            WeakReference<Window.Callback> ref = installed;
            return ref != null ? ref.get() : null;
        }

        Window.Callback previousCallback() {
            WeakReference<Window.Callback> ref = previous;
            return ref != null ? ref.get() : null;
        }

        void clear() {
            next = null;
            installed = null;
            previous = null;
        }
    }
}
