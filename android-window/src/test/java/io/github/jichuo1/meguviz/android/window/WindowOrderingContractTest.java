// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.window;

import android.app.Activity;
import android.content.res.Configuration;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.widget.FrameLayout;
import io.github.jichuo1.meguviz.android.runtime.core.BindingLease;
import io.github.jichuo1.meguviz.android.runtime.core.BoundedMailbox;
import io.github.jichuo1.meguviz.android.runtime.core.FrameDriver;
import io.github.jichuo1.meguviz.android.runtime.core.FrameScheduler;
import io.github.jichuo1.meguviz.android.runtime.core.LifecycleScope;
import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher;
import io.github.jichuo1.meguviz.android.runtime.resources.ResourceState;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {27, 29, 30, 37})
public class WindowOrderingContractTest {
    private ActivityController<Activity> controller;
    private Activity activity;
    private FrameLayout root;
    private Owner owner;
    private Driver driver;
    private FrameScheduler scheduler;
    private WindowSession session;
    private final List<Throwable> errors = new ArrayList<>();

    @Before public void setUp() {
        controller = Robolectric.buildActivity(Activity.class).setup().visible();
        activity = controller.get();
        root = new FrameLayout(activity);
        activity.setContentView(root);
        owner = new Owner();
        driver = new Driver();
        scheduler = new FrameScheduler(owner, driver, errors::add, 8);
        session = WindowSession.open(owner, scheduler, activity.getWindow(), activity,
                "ordering", WindowSession.Permission.OWN_WINDOW, errors::add);
    }

    @After public void tearDown() {
        if (session != null) session.close();
        if (scheduler != null) scheduler.close();
        if (controller != null) controller.pause().stop().destroy();
    }

    @Test public void windowAndViewObserveActiveSeeSynchronizedChildrenMailboxesAndChannels() throws Exception {
        View view = new View(activity);
        root.addView(view);
        ViewScope scope = session.scope(view);
        BindingLease lease = scope.binding(0);
        BoundedMailbox mailbox = scope.openMailbox(1, 2, 4);
        BoundedMailbox.Slot slot = mailbox.newSlot();
        AtomicInteger commits = new AtomicInteger();
        WindowSession.WindowFrameChannel channel = session.openFrameChannel(new Object(), (tick, quota) -> 1, 2);
        channel.requestFrame();
        assertNull(driver.pending);

        List<String> windowEvents = new ArrayList<>();
        Field pausedField = BoundedMailbox.class.getDeclaredField("paused");
        pausedField.setAccessible(true);
        Field scheduledField = WindowSession.WindowFrameChannel.class.getDeclaredField("scheduledInUpstream");
        scheduledField.setAccessible(true);

        AtomicBoolean verifyChildSync = new AtomicBoolean(true);
        session.lifecycle().observeActive(active -> {
            try {
                assertEquals("frame channel schedule must sync before window observeActive(" + active + ")",
                        active, scheduledField.getBoolean(channel));
                if (verifyChildSync.get()) {
                    assertEquals("child ViewScope must sync before window observeActive(" + active + ")",
                            active, scope.lifecycle().isActive());
                    assertEquals("mailbox pause must sync before window observeActive(" + active + ")",
                            !active, pausedField.getBoolean(mailbox));
                    if (active) {
                        assertEquals(LifecycleScope.CommitResult.COMPLETED, scope.commit(lease, commits::incrementAndGet));
                    } else {
                        assertEquals(LifecycleScope.CommitResult.INACTIVE, scope.commit(lease, commits::incrementAndGet));
                    }
                }
            } catch (IllegalAccessException failure) {
                throw new AssertionError(failure);
            }
            windowEvents.add("window:" + active);
        });

        List<String> viewEvents = new ArrayList<>();
        scope.lifecycle().observeActive(active -> {
            try {
                assertEquals("mailbox pause must sync before view observeActive(" + active + ")",
                        !active, pausedField.getBoolean(mailbox));
            } catch (IllegalAccessException failure) {
                throw new AssertionError(failure);
            }
            viewEvents.add("view:" + active);
        });

        mailbox.offerState(slot, lease.token(), () -> { });
        session.setStarted(true);
        assertNotNull(driver.pending);
        assertEquals(List.of("window:true"), windowEvents);
        assertEquals(List.of("view:true"), viewEvents);
        assertEquals(1, commits.get());

        assertTrue(session.trySetVisible(false));
        assertNull(driver.pending);
        assertEquals(List.of("window:true", "window:false"), windowEvents);
        assertEquals(List.of("view:true", "view:false"), viewEvents);

        assertTrue(session.trySetVisible(true));
        assertNotNull(driver.pending);
        session.setStarted(false);
        assertNull(driver.pending);
        assertTrue(session.trySetStarted(true));
        assertNotNull(driver.pending);

        // Detach/reattach on the child view syncs its mailbox before external view observers fire.
        viewEvents.clear();
        root.removeView(view);
        assertEquals(List.of("view:false"), viewEvents);
        root.addView(view);
        assertEquals(List.of("view:false", "view:true"), viewEvents);

        // Detach/reattach on decor syncs channel before external window observers fire.
        mailbox.close();
        verifyChildSync.set(false);
        windowEvents.clear();
        View decor = activity.getWindow().getDecorView();
        dispatchAttachChange(decor, false);
        assertFalse(scheduledField.getBoolean(channel));
        assertNull(driver.pending);
        assertEquals(List.of("window:false"), windowEvents);
        dispatchAttachChange(decor, true);
        assertTrue(scheduledField.getBoolean(channel));
        assertNotNull(driver.pending);
        assertEquals(List.of("window:false", "window:true"), windowEvents);
        assertEquals(3, commits.get());
        assertTrue("unexpected errors: " + errors, errors.isEmpty());
    }

    @Test public void trySetStartedAndTrySetVisibleReturnFalseAndClearTrueAfterExceptionClose() {
        // Case 1: exception during trySetStarted(true) closes session and must return false with started == false.
        session.lifecycle().observeActive(active -> {
            if (active) throw new IllegalStateException("boom on start");
        });
        assertFalse(session.trySetStarted(true));
        assertTrue(session.lifecycle().isClosed());
        assertFalse(session.started());
        assertEquals(1, errors.size());

        // Case 2: exception during trySetVisible(true) closes session and must return false with visible == false.
        errors.clear();
        WindowSession visSession = WindowSession.open(owner, scheduler, activity.getWindow(), activity,
                "vis-boom", WindowSession.Permission.OBSERVE, errors::add);
        try {
            visSession.setStarted(true);
            visSession.setVisible(false);
            visSession.lifecycle().observeActive(active -> {
                if (active) throw new IllegalStateException("boom on visible");
            });
            assertFalse(visSession.trySetVisible(true));
            assertTrue(visSession.lifecycle().isClosed());
            assertFalse(visSession.visible());
            assertEquals(1, errors.size());
        } finally {
            visSession.close();
        }
    }

    @Test public void refreshActivityCancelsSubsequentChannelsWhenEarlierChannelThrows() throws Exception {
        AtomicBoolean c1Threw = new AtomicBoolean();
        AtomicBoolean c2Removed = new AtomicBoolean();
        Driver failingDriver = new Driver() {
            @Override public void remove(Callback callback) {
                c1Threw.set(true);
                super.remove(callback);
                throw new IllegalStateException("c1 cancel boom");
            }
        };
        Driver okDriver = new Driver() {
            @Override public void remove(Callback callback) {
                c2Removed.set(true);
                super.remove(callback);
            }
        };
        FrameScheduler s1 = new FrameScheduler(owner, failingDriver, errors::add, 4);
        FrameScheduler s2 = new FrameScheduler(owner, okDriver, errors::add, 4);
        WindowSession localSession = WindowSession.open(owner, s1, activity.getWindow(), activity,
                "cancel-continue", WindowSession.Permission.OBSERVE, errors::add);
        FrameScheduler.FrameChannel originalC2Raw = null;
        try {
            localSession.setStarted(true);
            WindowSession.WindowFrameChannel c1 = localSession.openFrameChannel("c1", (tick, quota) -> 0, 1);
            WindowSession.WindowFrameChannel c2 = localSession.openFrameChannel("c2", (tick, quota) -> 0, 1);
            // Put c2 onto s2 so c1.cancelPending() throws on failingDriver before c2.refresh() runs.
            Field rawField = WindowSession.WindowFrameChannel.class.getDeclaredField("channel");
            rawField.setAccessible(true);
            originalC2Raw = (FrameScheduler.FrameChannel) rawField.get(c2);
            FrameScheduler.FrameChannel c2Other = s2.openChannel("c2-other", (tick, quota) -> 0, 1);
            rawField.set(c2, c2Other);
            c1.requestFrame();
            c2.requestFrame();
            assertNotNull(failingDriver.pending);
            assertNotNull(okDriver.pending);

            localSession.setStarted(false);

            Field scheduledField = WindowSession.WindowFrameChannel.class.getDeclaredField("scheduledInUpstream");
            scheduledField.setAccessible(true);
            assertTrue("c1 cancel must have thrown", c1Threw.get());
            assertTrue("c2 must still cancel even after c1 threw", c2Removed.get());
            assertFalse("c1 must clear scheduledInUpstream", scheduledField.getBoolean(c1));
            assertFalse("c2 must clear scheduledInUpstream", scheduledField.getBoolean(c2));
            assertNull(okDriver.pending);
            assertTrue("session closes on uncaught driver failure", localSession.lifecycle().isClosed());
            assertEquals(1, errors.size());
            assertEquals("c1 cancel boom", errors.get(0).getMessage());
        } finally {
            localSession.close();
            if (originalC2Raw != null) originalC2Raw.close();
            s1.close();
            s2.close();
        }
    }

    @Test public void decorAttachRefreshesOwnedChildViewScopeResources() {
        Configuration localConfig = new Configuration(activity.getResources().getConfiguration());
        localConfig.fontScale = 1.0f;
        ContextThemeWrapper local = new ContextThemeWrapper(activity, android.R.style.Theme_Material_Light);
        local.applyOverrideConfiguration(localConfig);
        View child = new View(local);
        root.addView(child);
        ViewScope scope = session.scope(child, "owned-child");
        assertNotSame(session.resources(), scope.resources());
        ResourceState.Token beforeToken = scope.resources().state().token(ResourceState.RESOURCES);

        View decor = activity.getWindow().getDecorView();
        dispatchAttachChange(decor, false);
        local.getResources().getConfiguration().fontScale = 1.5f;
        dispatchAttachChange(decor, true);

        assertFalse("decor re-attach must refresh ownsResources child ViewScope",
                scope.resources().state().isCurrent(beforeToken));
        assertEquals(1.5f, scope.resources().state().snapshot().fontScale, 0.001f);
        scope.close();
        root.removeView(child);
    }

    @Test public void viewScopeRefreshOwnerDoesNotFlickerActiveWhenParentHidden() {
        session.setVisible(false);
        View view = new View(activity);
        root.addView(view);
        ViewScope scope = session.scope(view);
        List<Boolean> transitions = new ArrayList<>();
        scope.lifecycle().observeActive(transitions::add);
        session.setStarted(true);
        assertTrue("hidden parent must not cause spurious active flicker: " + transitions, transitions.isEmpty());
        assertFalse(scope.lifecycle().isActive());
        session.setVisible(true);
        assertEquals(List.of(Boolean.TRUE), transitions);
        scope.close();
        root.removeView(view);
    }

    @SuppressWarnings("unchecked")
    private static void dispatchAttachChange(View decor, boolean attached) {
        try {
            Field listenerInfoField = View.class.getDeclaredField("mListenerInfo");
            listenerInfoField.setAccessible(true);
            Object listenerInfo = listenerInfoField.get(decor);
            assertNotNull(listenerInfo);
            Field listenersField = listenerInfo.getClass().getDeclaredField("mOnAttachStateChangeListeners");
            listenersField.setAccessible(true);
            List<View.OnAttachStateChangeListener> listeners =
                    new ArrayList<>((List<View.OnAttachStateChangeListener>) listenersField.get(listenerInfo));
            for (View.OnAttachStateChangeListener listener : listeners) {
                if (attached) listener.onViewAttachedToWindow(decor);
                else listener.onViewDetachedFromWindow(decor);
            }
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    static final class Owner implements OwnerDispatcher {
        final Thread thread = Thread.currentThread();
        final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        @Override public boolean isOwnerThread() { return Thread.currentThread() == thread; }
        @Override public boolean post(Runnable callback) { tasks.add(callback); return true; }
        @Override public void remove(Runnable callback) { tasks.remove(callback); }
    }

    static class Driver implements FrameDriver {
        Callback pending;
        @Override public boolean request(Callback callback) { assertNull(pending); pending = callback; return true; }
        @Override public void remove(Callback callback) { if (pending == callback) pending = null; }
        void fire() { Callback frame = pending; pending = null; assertNotNull(frame); frame.onFrame(16_000_000L); }
    }
}
