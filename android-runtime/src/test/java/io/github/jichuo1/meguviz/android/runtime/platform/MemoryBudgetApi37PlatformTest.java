// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.platform;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.MemoryBudgetManager;
import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
@TargetApi(37)
@SuppressLint({"UseRequiresApi", "NewApi"})
public class MemoryBudgetApi37PlatformTest {
    @Test public void defaultOverloadsReturnNullWithoutSpawningThreadBeforeApi37Minor2() {
        Context app = RuntimeEnvironment.getApplication();
        assertNull(MemoryBudgetObserver.observeProcess(app, budget -> { }));
        assertNull(MemoryBudgetObserver.observePackage(app, budget -> { }));
        assertNull(MemoryBudgetObserver.observeAuto(app, budget -> { }));
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            assertNotEquals("API 37.0 must not spawn shared observer thread", "meguviz-memory-budget", thread.getName());
        }
    }

    @Test public void closeDetachesImmediatelyAndSurvivesDeadOrLiveForeignObserverThread() throws Exception {
        Constructor<MemoryBudgetApi37> ctor = MemoryBudgetApi37.class.getDeclaredConstructor(
                MemoryBudgetManager.class, Looper.class, LongConsumer.class, boolean.class, boolean.class);
        ctor.setAccessible(true);
        Field listenerField = MemoryBudgetApi37.class.getDeclaredField("listener");
        listenerField.setAccessible(true);
        Field processRegField = MemoryBudgetApi37.class.getDeclaredField("processRegistered");
        processRegField.setAccessible(true);
        Field packageRegField = MemoryBudgetApi37.class.getDeclaredField("packageRegistered");
        packageRegField.setAccessible(true);

        // 1. Dead observer thread: close() detaches relay unconditionally and unregisters safely without hanging/throwing.
        HandlerThread deadThread = new HandlerThread("budget-dead-owner");
        deadThread.start();
        Looper deadLooper = deadThread.getLooper();
        assertNotNull(deadLooper);
        deadThread.quit();
        deadThread.join(5000);
        assertFalse("observer thread must be dead before close()", deadThread.isAlive());

        List<Long> deadReceived = Collections.synchronizedList(new ArrayList<>());
        MemoryBudgetApi37 deadObserver = ctor.newInstance(null, deadLooper, (LongConsumer) deadReceived::add, false, false);
        processRegField.setBoolean(deadObserver, true);
        packageRegField.setBoolean(deadObserver, true);
        Object deadRelay = listenerField.get(deadObserver);
        Method onOverBudget = deadRelay.getClass().getDeclaredMethod("onOverBudget", long.class);
        onOverBudget.setAccessible(true);
        onOverBudget.invoke(deadRelay, 111L);
        assertEquals(Collections.singletonList(111L), deadReceived);

        // Wrong-thread snapshot must include thread names in diagnostic message.
        IllegalStateException wrongThread = assertThrows(IllegalStateException.class, deadObserver::snapshot);
        assertTrue(wrongThread.getMessage(), wrongThread.getMessage().contains("budget-dead-owner"));

        // Close from main thread while owner thread is dead: must succeed cleanly and detach callback.
        deadObserver.close();
        deadObserver.close();
        onOverBudget.invoke(deadRelay, 222L);
        assertEquals("detached relay must ignore post-close callbacks", Collections.singletonList(111L), deadReceived);

        // 2. Live foreign observer thread: close() detaches synchronously and posts safe unregister to owner Looper.
        HandlerThread liveThread = new HandlerThread("budget-live-owner");
        liveThread.start();
        try {
            Looper liveLooper = liveThread.getLooper();
            assertNotNull(liveLooper);
            List<Long> liveReceived = Collections.synchronizedList(new ArrayList<>());
            MemoryBudgetApi37 liveObserver = ctor.newInstance(null, liveLooper, (LongConsumer) liveReceived::add, false, false);
            processRegField.setBoolean(liveObserver, true);
            Object liveRelay = listenerField.get(liveObserver);

            liveObserver.close();
            // Detach happened synchronously on caller thread before background Looper processed unregister.
            onOverBudget.invoke(liveRelay, 333L);
            assertTrue("relay must be detached synchronously before posted unregister runs", liveReceived.isEmpty());

            // Drain liveLooper and verify snapshot() on owner thread reports closed.
            CountDownLatch drained = new CountDownLatch(1);
            AtomicReference<Throwable> snapshotError = new AtomicReference<>();
            assertTrue(new Handler(liveLooper).post(() -> {
                try { liveObserver.snapshot(); }
                catch (Throwable error) { snapshotError.set(error); }
                finally { drained.countDown(); }
            }));
            assertTrue("live observer Looper must remain responsive after close()", drained.await(5, TimeUnit.SECONDS));
            assertTrue(snapshotError.get() instanceof IllegalStateException);
            assertEquals("Observer is closed", snapshotError.get().getMessage());
        } finally {
            liveThread.quitSafely();
            liveThread.join(5000);
        }
    }
}
