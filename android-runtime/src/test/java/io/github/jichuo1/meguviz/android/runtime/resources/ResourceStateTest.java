// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.resources;

import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher;
import org.junit.Test;
import static org.junit.Assert.*;

public class ResourceStateTest {
    private final OwnerDispatcher owner = new OwnerDispatcher() {
        public boolean isOwnerThread() { return true; }
        public boolean post(Runnable r) { throw new AssertionError("Unexpected post"); }
        public void remove(Runnable r) { }
    };
    private ResourceSnapshot snapshot(int display) {
        return new ResourceSnapshot(320, 1f, "en-US", 0, 16, 360, 640, display, "fixed");
    }
    private ResourceState scope(String namespace) { return new ResourceState(owner, namespace, snapshot(0), 2); }
    private static final class Value implements ResourceState.DerivedValue {
        final int value; Value(int value) { this.value = value; }
    }
    private Value resolve(ResourceState s, String name, int mask, int value) {
        return s.resolve(s.namespace(), "colors", 1, name, mask, Value.class, () -> new Value(value));
    }
    @Test public void themeInvalidationIsIndependentAndReentrantInvalidationCannotCache() {
        ResourceState s = scope("host"), other = scope("host");
        ResourceState.Token resources = s.token(ResourceState.RESOURCES), theme = s.token(ResourceState.THEME);
        ResourceState.Token otherTheme = other.token(ResourceState.THEME);
        Value size = resolve(s, "size", ResourceState.RESOURCES, 2);
        resolve(s, "color", ResourceState.THEME, 3);
        s.invalidateTheme();
        assertTrue(s.isCurrent(resources)); assertFalse(s.isCurrent(theme)); assertTrue(other.isCurrent(otherTheme));
        assertSame(size, resolve(s, "size", ResourceState.RESOURCES, 99));
        assertEquals(4, resolve(s, "color", ResourceState.THEME, 4).value);

        ResourceState reentrant = scope("host");
        assertThrows(IllegalStateException.class, () -> reentrant.resolve("host", "x", 1, "x", 3, Value.class,
                () -> { reentrant.invalidateTheme(); return new Value(1); }));
        assertEquals(0, reentrant.cachedCount());
    }
    @Test public void namespaceDisplayAliasAndLruBoundAreReal() {
        ResourceState host = scope("host"), module = scope("module");
        assertEquals(1, resolve(host, "123", ResourceState.ALL, 1).value);
        assertEquals(2, resolve(module, "123", ResourceState.ALL, 2).value);
        assertThrows(IllegalArgumentException.class, () -> host.resolve("module", "x", 1, "123", 3, Value.class, () -> new Value(9)));
        ResourceState.Token token = host.token(ResourceState.ALL);
        host.update(snapshot(2)); assertFalse(host.isCurrent(token)); assertEquals(0, host.cachedCount());
        assertFalse(host.isCurrent(module.token(ResourceState.ALL)));

        ResourceState lru = scope("host");
        Value a = resolve(lru, "a", 3, 1);
        resolve(lru, "b", 3, 2); assertSame(a, resolve(lru, "a", 3, 9));
        resolve(lru, "c", 3, 3); assertEquals(2, lru.cachedCount());
        assertEquals(4, resolve(lru, "b", 3, 4).value);
        assertEquals(8, lru.resolve("host", "colors", 2, "b", 3, Value.class, () -> new Value(8)).value);
        assertEquals(2, lru.cachedCount());
    }
    @Test public void closeClearsCacheAndRejectsOldTokens() {
        ResourceState s = scope("host"); ResourceState.Token token = s.token(3);
        resolve(s, "a", 3, 1); s.close(); s.close();
        assertEquals(0, s.cachedCount()); assertFalse(s.isCurrent(token));
        assertThrows(IllegalStateException.class, () -> resolve(s, "a", 3, 2));
    }
    @Test public void resolveValidatesSupplierOnHitAndHandlesReentrantSameKeyWithoutOverEvicting() {
        ResourceState s = scope("host");
        Value first = resolve(s, "a", ResourceState.ALL, 1);
        assertSame(first, resolve(s, "a", ResourceState.ALL, 99));
        assertThrows(NullPointerException.class, () -> s.resolve("host", "colors", 1, "a", ResourceState.ALL, Value.class, null));

        // Reentrantly populating the same key while at capacity must not over-evict below capacity.
        ResourceState reentrant = scope("host");
        resolve(reentrant, "a", ResourceState.ALL, 1);
        Value b = reentrant.resolve("host", "colors", 1, "b", ResourceState.ALL, Value.class, () -> {
            resolve(reentrant, "b", ResourceState.ALL, 2);
            return new Value(3);
        });
        assertEquals(3, b.value);
        assertEquals(2, reentrant.cachedCount());
        assertEquals(1, resolve(reentrant, "a", ResourceState.ALL, 99).value);
    }
    @Test public void trimCacheAndClearCacheEvictWithoutInvalidatingTokens() {
        ResourceState state = new ResourceState(owner, "host", snapshot(0), 4);
        ResourceState.Token resToken = state.token(ResourceState.RESOURCES);
        ResourceState.Token themeToken = state.token(ResourceState.THEME);
        ResourceState.Token allToken = state.token(ResourceState.ALL);

        Value a = resolve(state, "a", ResourceState.ALL, 1);
        resolve(state, "b", ResourceState.RESOURCES, 2);
        resolve(state, "c", ResourceState.THEME, 3);
        Value d = resolve(state, "d", ResourceState.ALL, 4);
        // Touch "a" so LRU order is b, c, d, a.
        assertSame(a, resolve(state, "a", ResourceState.ALL, 99));
        assertEquals(4, state.cachedCount());

        assertThrows(IllegalArgumentException.class, () -> state.trimCache(-1));
        state.trimCache(10);
        assertEquals(4, state.cachedCount());

        // Trim to 2: evicts oldest (b, c), keeps (d, a) and keeps every epoch token current.
        state.trimCache(2);
        assertEquals(2, state.cachedCount());
        assertTrue(state.isCurrent(resToken));
        assertTrue(state.isCurrent(themeToken));
        assertTrue(state.isCurrent(allToken));
        assertSame("MRU entry a must survive trimCache(2)", a, resolve(state, "a", ResourceState.ALL, 100));
        assertSame("MRU entry d must survive trimCache(2)", d, resolve(state, "d", ResourceState.ALL, 101));
        assertEquals("evicted entry b must recompute", 20, resolve(state, "b", ResourceState.RESOURCES, 20).value);

        // clearCache() empties cache without invalidating tokens.
        state.clearCache();
        assertEquals(0, state.cachedCount());
        assertTrue(state.isCurrent(resToken));
        assertTrue(state.isCurrent(themeToken));
        assertTrue(state.isCurrent(allToken));

        // trimCache(0) also clears without invalidating tokens.
        resolve(state, "x", ResourceState.ALL, 7);
        assertEquals(1, state.cachedCount());
        state.trimCache(0);
        assertEquals(0, state.cachedCount());
        assertTrue(state.isCurrent(allToken));

        state.close();
        assertThrows(IllegalStateException.class, () -> state.trimCache(0));
        assertThrows(IllegalStateException.class, state::clearCache);
    }

    @Test public void mismatchErrorIncludesNamespacesAndDeadCapacityFieldIsAbsent() {
        for (java.lang.reflect.Field field : ResourceState.class.getDeclaredFields()) {
            assertNotEquals("unused capacity field must stay removed", "capacity", field.getName());
        }
        ResourceState host = scope("host");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> host.resolve("module", "colors", 1, "accent", ResourceState.ALL, Value.class, () -> new Value(1)));
        assertTrue("mismatch message must include expected namespace: " + error.getMessage(),
                error.getMessage().contains("host"));
        assertTrue("mismatch message must include requested namespace: " + error.getMessage(),
                error.getMessage().contains("module"));
        host.close();
    }
}
