// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.samples.embedded;

import android.app.Activity;
import android.os.Bundle;
import android.view.ContextThemeWrapper;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.view.WindowInsetsCompat;
import io.github.jichuo1.meguviz.android.runtime.core.BindingLease;
import io.github.jichuo1.meguviz.android.runtime.core.BoundedMailbox;
import io.github.jichuo1.meguviz.android.runtime.platform.MemoryBudgetObserver;
import io.github.jichuo1.meguviz.android.runtime.resources.ResourceScope;
import io.github.jichuo1.meguviz.android.window.InsetsSlot;
import io.github.jichuo1.meguviz.android.window.ViewScope;
import io.github.jichuo1.meguviz.android.window.WindowSession;

/** Separate target29 process. Host and module have explicit resource namespaces. */
public class EmbeddedActivity extends Activity {
    private WindowSession host;
    private ResourceScope module;
    private InsetsSlot insets;
    private WindowSession.WindowFrameChannel frameChannel;
    private MemoryBudgetObserver processBudget, packageBudget;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        TextView sibling = new TextView(this); sibling.setText("Host-owned sibling"); root.addView(sibling);
        ContextThemeWrapper local = new ContextThemeWrapper(this, android.R.style.Theme_Material_Light);
        TextView child = new TextView(local); child.setText("Local theme; target29; observe-only window"); root.addView(child);
        setContentView(root);
        host = WindowSession.open(getWindow(), this, "host", WindowSession.Permission.OBSERVE);
        ViewScope childScope = host.scope(child, "module");
        module = childScope.resources();
        insets = InsetsSlot.claimExclusive(childScope);
        insets.observe(snap -> snap.combined(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.systemOverlays()));
        BoundedMailbox mailbox = childScope.openMailbox(2, 4, 2);
        BindingLease lease = childScope.binding();
        mailbox.tryOfferCommand(lease.token(), () -> childScope.commit(lease, () -> { }));
        frameChannel = host.openFrameChannel(this, (tick, quota) -> 0, 2);
        frameChannel.requestFrame();
        processBudget = MemoryBudgetObserver.observeProcess(this, budget -> { });
        packageBudget = MemoryBudgetObserver.observePackage(this, budget -> { });
    }
    @Override protected void onStart() { super.onStart(); host.setStarted(true); }
    @Override protected void onStop() { host.setStarted(false); super.onStop(); }
    @Override protected void onDestroy() {
        if (processBudget != null) { processBudget.close(); processBudget = null; }
        if (packageBudget != null) { packageBudget.close(); packageBudget = null; }
        if (frameChannel != null) { frameChannel.close(); frameChannel = null; }
        if (insets != null) { insets.close(); insets = null; }
        host.close(); module = null; super.onDestroy();
    }
}
