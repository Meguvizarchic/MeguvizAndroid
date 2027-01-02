// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.platform;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import java.util.Objects;
import java.util.function.LongConsumer;

/** Observation-only API 37.2 memory-budget bridge. It never chooses or changes a process/package budget. */
public abstract class MemoryBudgetObserver implements AutoCloseable {
    private static final Object SHARED_LOCK = new Object();
    private static HandlerThread sharedThread;
    private static Looper sharedLooper;
    private static Handler sharedHandler;
    private static int sharedSubscribers;

    private final Looper looper;

    MemoryBudgetObserver(Looper looper) { this.looper = looper; }

    final Looper looper() { return looper; }

    static final class SharedLooperLease {
        final HandlerThread thread;
        final Looper looper;
        final Handler handler;

        SharedLooperLease(HandlerThread thread, Looper looper, Handler handler) {
            this.thread = thread;
            this.looper = looper;
            this.handler = handler;
        }
    }

    /**
     * Registers a process over-budget listener on the process-shared background daemon observer
     * thread (lazily created only on API 37.2+ when {@code MemoryBudgetManager} is available), or
     * returns {@code null} otherwise. Safe to call {@link #close()} from any thread.
     */
    public static MemoryBudgetObserver observeProcess(Context context, LongConsumer callback) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(callback, "callback");
        if (!isSupported()) return null;
        return MemoryBudgetApi37.observeShared(context, callback, MemoryBudgetApi37.MODE_PROCESS);
    }

    /**
     * Registers a package over-budget listener on the process-shared background daemon observer
     * thread (lazily created only on API 37.2+ when {@code MemoryBudgetManager} is available), or
     * returns {@code null} otherwise. Safe to call {@link #close()} from any thread.
     */
    public static MemoryBudgetObserver observePackage(Context context, LongConsumer callback) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(callback, "callback");
        if (!isSupported()) return null;
        return MemoryBudgetApi37.observeShared(context, callback, MemoryBudgetApi37.MODE_PACKAGE);
    }

    /**
     * Auto-detects configured process and/or package memory budgets on API 37.2+
     * ({@code budgetBytes != -1L}) and observes every available domain on the process-shared
     * background daemon thread, or returns {@code null} when unsupported or neither budget exists.
     */
    public static MemoryBudgetObserver observeAuto(Context context, LongConsumer callback) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(callback, "callback");
        if (!isSupported()) return null;
        return MemoryBudgetApi37.observeShared(context, callback, MemoryBudgetApi37.MODE_AUTO);
    }

    /**
     * Registers a process over-budget listener on {@code looper}, or returns {@code null} before
     * API 37.2 or when {@code MemoryBudgetManager} is unavailable.
     *
     * <p>The {@code callback} receives the platform's exceeded budget threshold ({@code budgetBytes}),
     * not current memory usage; call {@link #snapshot()} on {@code looper} for current usage and
     * budget values ({@code processUsageBytes} / {@code processBudgetBytes}). Prefer a dedicated
     * background {@link android.os.HandlerThread} {@code looper} over the main looper to avoid
     * blocking the UI thread during memory reclaim; {@link #snapshot()} must be called on that
     * same {@code looper}. No thread is created. Callback work must be short, idempotent and
     * limited to resources owned by the caller.</p>
     */
    public static MemoryBudgetObserver observeProcess(Context context, Looper looper, LongConsumer callback) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(looper, "looper");
        Objects.requireNonNull(callback, "callback");
        if (!isSupported()) return null;
        return MemoryBudgetApi37.observe(context, looper, callback, false);
    }

    /**
     * Registers a package over-budget listener on {@code looper} (for
     * {@code <application><memory-budget>}), or returns {@code null} before API 37.2 or when
     * {@code MemoryBudgetManager} is unavailable.
     *
     * <p>The {@code callback} receives the exceeded package budget threshold ({@code budgetBytes}),
     * not current usage; read {@link #snapshot()} on {@code looper} for {@code packageUsageBytes}
     * and {@code packageBudgetBytes}. Prefer a dedicated background
     * {@link android.os.HandlerThread} {@code looper}; {@link #snapshot()} must be called on that
     * same {@code looper}.</p>
     */
    public static MemoryBudgetObserver observePackage(Context context, Looper looper, LongConsumer callback) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(looper, "looper");
        Objects.requireNonNull(callback, "callback");
        if (!isSupported()) return null;
        return MemoryBudgetApi37.observe(context, looper, callback, true);
    }

    static SharedLooperLease acquireSharedLooper() {
        synchronized (SHARED_LOCK) {
            if (sharedThread != null && sharedThread.isAlive() && sharedLooper != null && sharedHandler != null) {
                sharedSubscribers++;
                return new SharedLooperLease(sharedThread, sharedLooper, sharedHandler);
            }
            HandlerThread thread = new HandlerThread("meguviz-memory-budget", Process.THREAD_PRIORITY_BACKGROUND);
            thread.setDaemon(true);
            thread.start();
            Looper created = thread.getLooper();
            if (created == null) {
                thread.quit();
                throw new IllegalStateException("Shared memory-budget HandlerThread failed to prepare a Looper");
            }
            Handler handler = new Handler(created);
            sharedThread = thread;
            sharedLooper = created;
            sharedHandler = handler;
            sharedSubscribers = 1;
            return new SharedLooperLease(thread, created, handler);
        }
    }

    static void releaseSharedLooper(SharedLooperLease lease) {
        if (lease == null) return;
        HandlerThread toQuit = null;
        synchronized (SHARED_LOCK) {
            if (sharedThread == lease.thread) {
                if (sharedSubscribers > 0) sharedSubscribers--;
                if (sharedSubscribers == 0) {
                    toQuit = sharedThread;
                    sharedThread = null;
                    sharedLooper = null;
                    sharedHandler = null;
                }
            }
        }
        if (toQuit != null) {
            toQuit.quitSafely();
        }
    }

    private static boolean isSupported() {
        return Build.VERSION.SDK_INT >= 36 && versionSupported(Build.VERSION.SDK_INT, Build.VERSION.SDK_INT_FULL);
    }

    static boolean versionSupported(int sdk, int sdkFull) { return sdk >= 37 && sdkFull >= 3_700_002; }

    /** Reads process and package values independently; neither includes native graphics/DMA-BUF ownership. */
    public abstract Snapshot snapshot();

    /** Detaches immediately from any thread and safely unregisters without crashing teardown. Repeated calls are harmless. */
    @Override public abstract void close();

    final void checkOwner() {
        if (Looper.myLooper() != looper) {
            Thread ownerThread = looper.getThread();
            String ownerName = ownerThread != null ? ownerThread.getName() : "unknown";
            throw new IllegalStateException("Use the observer Looper (thread: " + ownerName
                    + "), got: " + Thread.currentThread().getName());
        }
    }

    public static final class Snapshot {
        public final long processBudgetBytes, processUsageBytes, packageBudgetBytes, packageUsageBytes;

        Snapshot(long processBudgetBytes, long processUsageBytes, long packageBudgetBytes, long packageUsageBytes) {
            this.processBudgetBytes = processBudgetBytes;
            this.processUsageBytes = processUsageBytes;
            this.packageBudgetBytes = packageBudgetBytes;
            this.packageUsageBytes = packageUsageBytes;
        }
    }
}
