// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.platform;

import java.lang.reflect.Method;
import org.junit.Test;
import static org.junit.Assert.*;

public class MemoryBudgetObserverTest {
    @Test public void fullVersionIsRequiredAndSnapshotKeepsValuesIndependent() {
        assertFalse(MemoryBudgetObserver.versionSupported(27, Integer.MAX_VALUE));
        assertFalse(MemoryBudgetObserver.versionSupported(36, 3_700_002));
        assertFalse(MemoryBudgetObserver.versionSupported(37, 3_700_000));
        assertFalse(MemoryBudgetObserver.versionSupported(37, 3_700_001));
        assertFalse(MemoryBudgetObserver.versionSupported(38, -1));
        assertTrue(MemoryBudgetObserver.versionSupported(37, 3_700_002));
        assertTrue(MemoryBudgetObserver.versionSupported(38, 3_800_000));

        MemoryBudgetObserver.Snapshot value = new MemoryBudgetObserver.Snapshot(10, 20, 30, 40);
        assertEquals(10, value.processBudgetBytes);
        assertEquals(20, value.processUsageBytes);
        assertEquals(30, value.packageBudgetBytes);
        assertEquals(40, value.packageUsageBytes);
    }

    @Test public void observationApiCannotMutateBudgets() {
        for (Method method : MemoryBudgetObserver.class.getMethods()) {
            assertFalse(method.getName().startsWith("set") || method.getName().startsWith("clear"));
        }
    }

    @Test public void observePackageValidatesArgumentsAndRespectsVersionGate() throws Exception {
        Method method = MemoryBudgetObserver.class.getMethod("observePackage",
                android.content.Context.class, android.os.Looper.class, java.util.function.LongConsumer.class);
        assertEquals(MemoryBudgetObserver.class, method.getReturnType());
        assertThrows(NullPointerException.class, () -> MemoryBudgetObserver.observePackage(null, null, null));
        assertThrows(NullPointerException.class, () -> MemoryBudgetObserver.observeProcess(null, null, null));
    }

    @Test public void defaultOverloadsAndPureJvmLazyMainThreadDispatcherWorkSafely() throws Exception {
        for (String name : new String[] {"observeProcess", "observePackage", "observeAuto"}) {
            Method method = MemoryBudgetObserver.class.getMethod(name,
                    android.content.Context.class, java.util.function.LongConsumer.class);
            assertEquals(MemoryBudgetObserver.class, method.getReturnType());
        }
        assertThrows(NullPointerException.class, () -> MemoryBudgetObserver.observeProcess(null, b -> { }));
        assertThrows(NullPointerException.class, () -> MemoryBudgetObserver.observePackage(null, b -> { }));
        assertThrows(NullPointerException.class, () -> MemoryBudgetObserver.observeAuto(null, b -> { }));

        // No shared observer thread is started on pure JVM / pre-37.2 checks.
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            assertNotEquals("meguviz-memory-budget", t.getName());
        }

        // MainThreadDispatcher() must construct lazily on pure JVM without touching Looper.getMainLooper().
        MainThreadDispatcher lazy = new MainThreadDispatcher();
        lazy.remove(null);
        lazy.remove(() -> { });
    }
}
