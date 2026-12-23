// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.platform;

import io.github.jichuo1.meguviz.android.runtime.core.FrameDriver;
import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {27, 37})
public class BudgetFrameDriverPlatformTest {
    @Test public void nonPositiveDeadlineIsReportedAsUnknownSoConsumersKeepTheirBudget() {
        // A non-positive deadline means the platform could not supply one. Passing it through would
        // let a consumer derive a zero work budget and stall the frame, so the driver falls back to
        // the advisory one-argument callback (null deadline) instead.
        assertFalse(BudgetFrameDriver.isUsableDeadline(0L));
        assertFalse(BudgetFrameDriver.isUsableDeadline(-1L));
        assertFalse(BudgetFrameDriver.isUsableDeadline(Long.MIN_VALUE));
        assertTrue(BudgetFrameDriver.isUsableDeadline(1L));
        assertTrue(BudgetFrameDriver.isUsableDeadline(System.nanoTime()));
    }

    @Test public void disabledAndEnabledDriversCanCancelAndReleaseOwnership() {
        OwnerDispatcher owner = new OwnerDispatcher() {
            @Override public boolean isOwnerThread() { return true; }
            @Override public boolean post(Runnable callback) { return false; }
            @Override public void remove(Runnable callback) { }
        };
        for (boolean enabled : new boolean[] {false, true}) {
            BudgetFrameDriver driver = new BudgetFrameDriver(owner, enabled);
            FrameDriver.Callback first = time -> fail("removed callback invoked");
            FrameDriver.Callback second = time -> { };
            assertTrue(driver.request(first)); assertTrue(driver.request(first));
            assertThrows(IllegalStateException.class, () -> driver.request(second));
            driver.remove(first); assertTrue(driver.request(second)); driver.remove(second);
        }
    }
}
