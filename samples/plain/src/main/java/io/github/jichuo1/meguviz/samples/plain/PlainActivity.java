// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.samples.plain;

import android.app.Dialog;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.Fragment;
import io.github.jichuo1.meguviz.android.runtime.core.AdapterRegistry;
import io.github.jichuo1.meguviz.android.runtime.core.BindingLease;
import io.github.jichuo1.meguviz.android.runtime.core.BoundedMailbox;
import io.github.jichuo1.meguviz.android.runtime.core.FrameScheduler;
import io.github.jichuo1.meguviz.android.runtime.core.RetiringRegistry;
import io.github.jichuo1.meguviz.android.runtime.platform.MemoryBudgetObserver;
import io.github.jichuo1.meguviz.android.runtime.resources.ResourceState;
import io.github.jichuo1.meguviz.android.window.*;
import io.github.jichuo1.meguviz.android.lifecycle.LifecycleAdapters;
import java.util.Collections;

/** Actual XML, Fragment view, Dialog and rebound row consumers of the local Maven AARs. */
public class PlainActivity extends AppCompatActivity {
    private WindowSession session, dialogSession;
    private Dialog activeDialog;
    private ViewScope rootScope, row;
    private InsetsSlot rootInsets;
    private BoundedMailbox rowMailbox;
    private BoundedMailbox.Slot rowStateSlot;
    private WindowSession.WindowFrameChannel frameChannel;
    private RetiringRegistry<String> singlePermitRegistry, stripedRegistry;
    private MemoryBudgetObserver memoryBudgetObserver;
    private int generation;
    private volatile long lastBudgetBytes;

    private static AdapterRegistry<String> sampleRegistry(String id) {
        AdapterRegistry.Descriptor descriptor = new AdapterRegistry.Descriptor(
                id, "1", 1, 0, 0, Collections.singleton("render"),
                Collections.emptySet(), Collections.emptySet(), Collections.emptySet(),
                "sample", "plain", "activity");
        return new AdapterRegistry<>(
                Collections.singletonList(new AdapterRegistry.Provider<>(descriptor, id)),
                Collections.emptySet(), Collections.emptySet(), Collections.emptyMap());
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state); setContentView(R.layout.activity_plain);
        session = WindowSession.open(getWindow(), this, WindowSession.Permission.OWN_WINDOW);
        rootScope = session.scope(findViewById(R.id.root));
        rootInsets = InsetsSlot.claimExclusive(rootScope);
        rootInsets.observe(snapshot -> snapshot.combined(
                WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.systemOverlays()));
        rootInsets.applyPaddingToOwnedContainer(WindowInsetsCompat.Type.systemBars());

        row = session.scope(findViewById(R.id.status));
        openRowMailbox();
        FrameScheduler scheduler = session.scheduler();
        frameChannel = session.openFrameChannel(this, (tick, quota) -> scheduler.channelCount() > 0 ? 1 : 0, 4);
        frameChannel.requestFrame();

        // Exercise both single-permit and striped RetiringRegistry paths under R8 shrinking/obfuscation.
        singlePermitRegistry = new RetiringRegistry<>(sampleRegistry("v0"), 4, 4, () -> { });
        stripedRegistry = new RetiringRegistry<>(sampleRegistry("s0"), 20, 4, () -> { });
        try (RetiringRegistry.Lease<String> l1 = singlePermitRegistry.tryAcquire();
             RetiringRegistry.Lease<String> l2 = stripedRegistry.tryAcquire()) {
            if (l1 != null) l1.snapshot().bind("render");
            if (l2 != null) l2.snapshot().bind("render");
        }
        memoryBudgetObserver = MemoryBudgetObserver.observeAuto(this, budget -> lastBudgetBytes = budget);

        findViewById(R.id.rebind).setOnClickListener(v -> {
            BindingLease old = row.binding(ResourceState.ALL);
            row.rebind(); generation++;
            openRowMailbox();
            row.commit(old, () -> { throw new AssertionError("Old binding entered"); });
            BindingLease current = row.binding(ResourceState.ALL);
            String label = "Binding " + generation + (lastBudgetBytes > 0 ? " (" + lastBudgetBytes + ")" : "");
            rowMailbox.tryOfferState(rowStateSlot, current.token(),
                    () -> row.commit(current, () -> ((TextView) row.view()).setText(label)));
            row.commit(current, () -> ((TextView) row.view()).setText(label));
            RetiringRegistry.Retirement<String> r1 = singlePermitRegistry.replace(sampleRegistry("v" + generation), () -> { });
            r1.tryRelease();
            RetiringRegistry.Retirement<String> r2 = stripedRegistry.replace(sampleRegistry("s" + generation), () -> { });
            r2.tryRelease();
            frameChannel.requestFrame();
        });
        findViewById(R.id.dialog).setOnClickListener(v -> {
            if (activeDialog != null) activeDialog.dismiss();
            Dialog dialog = new Dialog(this);
            TextView text = new TextView(this); text.setText("Independent dialog lifecycle"); dialog.setContentView(text);
            if (dialogSession != null) dialogSession.close();
            WindowSession child = WindowSession.open(dialog.getWindow(), dialog.getContext(), getPackageName() + ":dialog", WindowSession.Permission.OWN_WINDOW);
            dialogSession = child; activeDialog = dialog; child.setStarted(true); child.scope(text);
            dialog.setOnDismissListener(ignored -> {
                child.close(); if (dialogSession == child) dialogSession = null;
                if (activeDialog == dialog) activeDialog = null;
            });
            dialog.show();
        });
        if (state == null) getSupportFragmentManager().beginTransaction().replace(R.id.fragment, new ContentFragment()).commit();
    }

    private void openRowMailbox() {
        rowMailbox = row.openMailbox(4, 8, 4);
        rowStateSlot = rowMailbox.newSlot();
        rowMailbox.onClose(() -> rowStateSlot = null);
    }

    @Override protected void onStart() { super.onStart(); session.setStarted(true); }
    @Override protected void onStop() { session.setStarted(false); super.onStop(); }
    @Override protected void onDestroy() {
        if (memoryBudgetObserver != null) { memoryBudgetObserver.close(); memoryBudgetObserver = null; }
        if (singlePermitRegistry != null) {
            RetiringRegistry.Retirement<String> retired = singlePermitRegistry.close();
            if (retired != null) retired.tryRelease();
            singlePermitRegistry = null;
        }
        if (stripedRegistry != null) {
            RetiringRegistry.Retirement<String> retired = stripedRegistry.close();
            if (retired != null) retired.tryRelease();
            stripedRegistry = null;
        }
        if (frameChannel != null) { frameChannel.close(); frameChannel = null; }
        if (rootInsets != null) { rootInsets.close(); rootInsets = null; }
        if (activeDialog != null) activeDialog.dismiss();
        if (dialogSession != null) dialogSession.close();
        if (session != null) session.close(); super.onDestroy();
    }
    public static class ContentFragment extends Fragment {
        private ViewScope scope;
        @Override public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle state) {
            TextView text = new TextView(requireContext()); text.setText("Fragment view owner"); return text;
        }
        @Override public void onViewCreated(View view, Bundle state) {
            scope = ((PlainActivity)requireActivity()).session.scope(view);
            LifecycleAdapters.bindFragmentView(this, scope);
        }
        @Override public void onDestroyView() { scope = null; super.onDestroyView(); }
    }
}
