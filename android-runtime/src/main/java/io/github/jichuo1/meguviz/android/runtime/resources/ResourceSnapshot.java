// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.resources;

import java.util.Objects;

/** Immutable values only. It deliberately contains no Configuration or Context. */
public final class ResourceSnapshot {
    public final int densityDpi, layoutDirection, uiMode, widthDp, heightDp, displayId;
    public final float fontScale;
    public final String locales, configuration;

    public ResourceSnapshot(int densityDpi, float fontScale, String locales, int layoutDirection,
                            int uiMode, int widthDp, int heightDp, int displayId, String configuration) {
        this.densityDpi = densityDpi; this.fontScale = fontScale;
        this.locales = Objects.requireNonNull(locales, "locales"); this.layoutDirection = layoutDirection;
        this.uiMode = uiMode; this.widthDp = widthDp; this.heightDp = heightDp;
        this.displayId = displayId; this.configuration = Objects.requireNonNull(configuration, "configuration");
    }
    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof ResourceSnapshot)) return false;
        ResourceSnapshot s = (ResourceSnapshot) other;
        return densityDpi == s.densityDpi && Float.compare(fontScale, s.fontScale) == 0
                && layoutDirection == s.layoutDirection && uiMode == s.uiMode
                && widthDp == s.widthDp && heightDp == s.heightDp && displayId == s.displayId
                && locales.equals(s.locales) && configuration.equals(s.configuration);
    }
    @Override public int hashCode() {
        int h = 1;
        h = 31 * h + densityDpi;
        h = 31 * h + Float.hashCode(fontScale);
        h = 31 * h + locales.hashCode();
        h = 31 * h + layoutDirection;
        h = 31 * h + uiMode;
        h = 31 * h + widthDp;
        h = 31 * h + heightDp;
        h = 31 * h + displayId;
        h = 31 * h + configuration.hashCode();
        return h;
    }
}
