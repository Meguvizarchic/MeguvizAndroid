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

    @Test public void quittingLooperPostFalseAndThrowingHandlerStillUnregister() throws Exception {
        // 1. Live HandlerThread blocked inside a task while quitSafely() is active:
        //    isAlive() == true AND post() == false. Must still unregister both scopes immediately.
        HandlerThread quitting = new HandlerThread("budget-quitting-owner");
        quitting.start();
        Looper quittingLooper = quitting.getLooper();
        assertNotNull(quittingLooper);
        Handler cachedHandler = new Handler(quittingLooper);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        assertTrue(cachedHandler.post(() -> {
            entered.countDown();
            try { release.await(5, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        quitting.quitSafely();
        assertTrue("quitting thread must still be alive while blocked", quitting.isAlive());
        assertFalse("quitting Looper must reject posts", cachedHandler.post(() -> { }));

        List<Boolean> unregistered = Collections.synchronizedList(new ArrayList<>());
        try {
            MemoryBudgetApi37.scheduleUnregister(null, cachedHandler, quittingLooper, null,
                    true, true, unregistered::add);
            assertEquals("post()==false on live quitting thread must unregister both domains",
                    java.util.Arrays.asList(Boolean.FALSE, Boolean.TRUE), unregistered);
        } finally {
            release.countDown();
            quitting.join(5000);
        }

        // 2. Non-fatal exception thrown by Handler.post() must also fall back to immediate unregister.
        HandlerThread alive = new HandlerThread("budget-throwing-owner");
        alive.start();
        try {
            Looper aliveLooper = alive.getLooper();
            Handler throwingHandler = new Handler(aliveLooper) {
                @Override public boolean sendMessageAtTime(android.os.Message msg, long uptimeMillis) {
                    throw new IllegalStateException("queue unavailable");
                }
            };
            unregistered.clear();
            MemoryBudgetApi37.scheduleUnregister(null, throwingHandler, aliveLooper, null,
                    true, true, unregistered::add);
            assertEquals(java.util.Arrays.asList(Boolean.FALSE, Boolean.TRUE), unregistered);
        } finally {
            alive.quitSafely();
            alive.join(5000);
        }
    }

    @Test public void hubFanoutReentrancyAndSharedLooperTeardownWorkCleanly() throws Exception {
        // 1. SharedLooperLease reuses one daemon thread and handler across subscribers, then quits at 0.
        MemoryBudgetObserver.SharedLooperLease first = MemoryBudgetObserver.acquireSharedLooper();
        MemoryBudgetObserver.SharedLooperLease second = MemoryBudgetObserver.acquireSharedLooper();
        try {
            assertSame(first.thread, second.thread);
            assertSame(first.looper, second.looper);
            assertSame(first.handler, second.handler);
            assertTrue(first.thread.isDaemon());
            assertTrue(first.thread.isAlive());
        } finally {
            MemoryBudgetObserver.releaseSharedLooper(first);
            assertTrue("thread must stay alive while second subscriber remains", second.thread.isAlive());
            MemoryBudgetObserver.releaseSharedLooper(second);
        }
        second.thread.join(5000);
        assertFalse("shared daemon thread must exit after last subscriber releases", second.thread.isAlive());

        // Re-acquiring after 0 subscribers starts a fresh healthy thread.
        MemoryBudgetObserver.SharedLooperLease third = MemoryBudgetObserver.acquireSharedLooper();
        try {
            assertNotSame(first.thread, third.thread);
            assertTrue(third.thread.isAlive());
        } finally {
            MemoryBudgetObserver.releaseSharedLooper(third);
        }
        third.thread.join(5000);
        assertFalse(third.thread.isAlive());

        // 2. HubSlot fanout: reentrant removal suppresses cancelled sibling, non-fatal throw keeps delivering,
        //    and Relay.detach() clears hub/callback references.
        Class<?> subClass = Class.forName(MemoryBudgetApi37.class.getName() + "$Subscriber");
        Constructor<?> subCtor = subClass.getDeclaredConstructor(LongConsumer.class);
        subCtor.setAccessible(true);
        Field callbackField = subClass.getDeclaredField("callback");
        callbackField.setAccessible(true);

        Class<?> hubClass = Class.forName(MemoryBudgetApi37.class.getName() + "$HubSlot");
        Constructor<?> hubCtor = hubClass.getDeclaredConstructor(
                MemoryBudgetManager.class, boolean.class, Looper.class, Handler.class, subClass);
        hubCtor.setAccessible(true);
        Method addMethod = hubClass.getDeclaredMethod("add", subClass);
        addMethod.setAccessible(true);
        Method removeMethod = hubClass.getDeclaredMethod("remove", subClass);
        removeMethod.setAccessible(true);
        Field relayField = hubClass.getDeclaredField("relay");
        relayField.setAccessible(true);

        List<String> events = new ArrayList<>();
        Object[] sub2Holder = new Object[1];
        Object sub1 = subCtor.newInstance((LongConsumer) value -> {
            events.add("sub1:" + value);
            try { callbackField.set(sub2Holder[0], null); }
            catch (IllegalAccessException failure) { throw new AssertionError(failure); }
            throw new IllegalStateException("sub1 boom");
        });
        Object sub2 = subCtor.newInstance((LongConsumer) value -> events.add("sub2:" + value));
        Object sub3 = subCtor.newInstance((LongConsumer) value -> events.add("sub3:" + value));
        sub2Holder[0] = sub2;

        Object hub = hubCtor.newInstance(null, false, Looper.getMainLooper(), new Handler(Looper.getMainLooper()), sub1);
        addMethod.invoke(hub, sub2);
        addMethod.invoke(hub, sub3);
        Object relay = relayField.get(hub);
        Method onOverBudget = relay.getClass().getDeclaredMethod("onOverBudget", long.class);
        onOverBudget.setAccessible(true);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> {
            try { onOverBudget.invoke(relay, 4096L); }
            catch (java.lang.reflect.InvocationTargetException wrapped) {
                Throwable cause = wrapped.getCause();
                if (cause instanceof RuntimeException) throw (RuntimeException) cause;
                throw new AssertionError(cause);
            }
        });
        assertEquals("sub1 boom", thrown.getMessage());
        assertEquals("cancelled sub2 skipped, sub3 still notified despite sub1 throw",
                java.util.Arrays.asList("sub1:4096", "sub3:4096"), events);

        assertFalse((Boolean) removeMethod.invoke(hub, sub1));
        assertFalse((Boolean) removeMethod.invoke(hub, sub2));
        assertTrue((Boolean) removeMethod.invoke(hub, sub3));

        Method detach = relay.getClass().getDeclaredMethod("detach");
        detach.setAccessible(true);
        detach.invoke(relay);
        Field hubField = relay.getClass().getDeclaredField("hub");
        hubField.setAccessible(true);
        assertNull("detached relay must drop hub reference", hubField.get(relay));
    }
}
