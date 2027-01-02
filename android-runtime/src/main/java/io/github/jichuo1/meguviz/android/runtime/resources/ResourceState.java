// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.resources;

import io.github.jichuo1.meguviz.android.runtime.core.EpochDomain;
import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/** Per-domain bounded cache of application-declared immutable derived values. */
public final class ResourceState implements AutoCloseable {
    public static final int RESOURCES = 1, THEME = 2, ALL = RESOURCES | THEME;
    /** Implementations must be immutable and must not retain platform objects or owned resources. */
    public interface DerivedValue { }
    private final OwnerDispatcher owner;
    private final String namespace;
    private final int capacity;
    private final EpochDomain resources, theme;
    private final BoundedLru cache;
    /** Owner-thread lookup probe; cleared immediately after lookup so reentrant resolvers stay safe. */
    private final Key lookupKey = new Key();
    private ResourceSnapshot snapshot;
    private boolean closed;

    public ResourceState(OwnerDispatcher owner, String namespace, ResourceSnapshot snapshot, int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("Capacity must be positive, got " + capacity);
        this.owner = Objects.requireNonNull(owner, "owner"); owner.checkOwner();
        this.namespace = Objects.requireNonNull(namespace, "namespace"); this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
        this.capacity = capacity;
        this.cache = new BoundedLru(capacity);
        resources = new EpochDomain(owner); theme = new EpochDomain(owner);
    }
    private void requireOpen() { owner.checkOwner(); if (closed) throw new IllegalStateException("Closed resources: this ResourceState is closed, so the call is refused. A closed state cannot be reopened; create a new ResourceState."); }
    private static void checkMask(int mask) {
        if (mask == 0 || (mask & ~ALL) != 0) throw new IllegalArgumentException("Explicit resource dependencies required, got mask " + mask);
    }
    public ResourceSnapshot snapshot() { requireOpen(); return snapshot; }
    public String namespace() { return namespace; }
    /** Returns the {@link EpochDomain} array for {@code mask} ({@link #RESOURCES}, {@link #THEME}, or {@link #ALL}). */
    public EpochDomain[] dependencies(int mask) {
        requireOpen(); checkMask(mask);
        return mask == ALL ? new EpochDomain[]{resources, theme}
                : new EpochDomain[]{mask == RESOURCES ? resources : theme};
    }
    /** Captures a validation {@link Token} for the selected resource/theme dependency mask. Owner thread only. */
    public Token token(int mask) {
        requireOpen(); checkMask(mask);
        EpochDomain.Stamp resourcesStamp = (mask & RESOURCES) != 0 ? resources.stamp() : null;
        EpochDomain.Stamp themeStamp = (mask & THEME) != 0 ? theme.stamp() : null;
        return new Token(this, mask, resourcesStamp, themeStamp);
    }
    /** Returns {@code true} if this state is open and every epoch captured by {@code token} still matches. */
    public boolean isCurrent(Token token) {
        owner.checkOwner();
        return !closed && token != null && token.domain == this
                && ((token.mask & RESOURCES) == 0 || resources.matches(token.resources))
                && ((token.mask & THEME) == 0 || theme.matches(token.theme));
    }
    /** Replaces the snapshot and invalidates both epochs and cache entries when {@code next} differs. */
    public void update(ResourceSnapshot next) {
        updateAndReport(next);
    }
    boolean updateAndReport(ResourceSnapshot next) {
        requireOpen(); Objects.requireNonNull(next, "next");
        if (snapshot.equals(next)) return false;
        snapshot = next;
        resources.invalidate();
        theme.invalidate();
        cache.clear();
        return true;
    }
    /** Advances the resources epoch and evicts cached values dependent on {@link #RESOURCES}. */
    public void invalidateResources() { requireOpen(); resources.invalidate(); evict(RESOURCES); }
    /** Advances the theme epoch and evicts cached values dependent on {@link #THEME}. */
    public void invalidateTheme() { requireOpen(); theme.invalidate(); evict(THEME); }
    /**
     * Trims the derived-value LRU cache down to at most {@code maxEntries} least-recently-used
     * survivors without advancing either {@link EpochDomain} or invalidating outstanding tokens.
     */
    public void trimCache(int maxEntries) {
        requireOpen();
        if (maxEntries < 0) throw new IllegalArgumentException("maxEntries must be >= 0, got " + maxEntries);
        if (maxEntries == 0) {
            cache.clear();
            return;
        }
        if (cache.size() <= maxEntries) return;
        Iterator<Map.Entry<Key, DerivedValue>> iterator = cache.entrySet().iterator();
        while (cache.size() > maxEntries && iterator.hasNext()) {
            iterator.next();
            iterator.remove();
        }
    }
    /**
     * Clears all cached derived values without advancing either {@link EpochDomain} or invalidating
     * outstanding tokens. Subsequent {@link #resolve} calls recompute values on demand.
     */
    public void clearCache() {
        requireOpen();
        cache.clear();
    }
    private void evict(int mask) {
        if (cache.isEmpty()) return;
        Iterator<Key> iterator = cache.keySet().iterator();
        while (iterator.hasNext()) if ((iterator.next().mask & mask) != 0) iterator.remove();
    }
    /**
     * Looks up or computes a bounded-LRU derived value on the owner thread. Cache hits perform a
     * zero-allocation probe. If resources or theme epochs change or this state closes while
     * {@code resolve} runs, throws {@link IllegalStateException} without caching the stale result.
     */
    public <T extends DerivedValue> T resolve(String requestedNamespace, String resolver, int version,
                                            String descriptor, int mask, Class<T> type, Supplier<T> resolve) {
        requireOpen(); checkMask(mask);
        if (!namespace.equals(requestedNamespace)) throw new IllegalArgumentException("Namespace mismatch: resolve() was called with a namespace other than the one this ResourceState was created for. Use the ResourceState of that namespace.");
        if (version < 1) throw new IllegalArgumentException("Resolver version must be positive, got " + version);
        Objects.requireNonNull(resolver, "resolver");
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(resolve, "resolve");
        DerivedValue existing;
        lookupKey.set(resolver, version, descriptor, mask, type);
        try { existing = cache.get(lookupKey); }
        finally { lookupKey.clear(); }
        if (existing != null) return type.cast(existing);
        EpochDomain.Stamp resourcesBefore = (mask & RESOURCES) != 0 ? resources.stamp() : null;
        EpochDomain.Stamp themeBefore = (mask & THEME) != 0 ? theme.stamp() : null;
        T value = Objects.requireNonNull(resolve.get(), "resolved value");
        // Resolver code can reenter or close the scope; never cache its obsolete result.
        if (closed
                || (resourcesBefore != null && !resources.matches(resourcesBefore))
                || (themeBefore != null && !theme.matches(themeBefore))) {
            throw new IllegalStateException("Resources changed during resolution");
        }
        cache.put(new Key(resolver, version, descriptor, mask, type), value);
        return value;
    }
    public int cachedCount() { owner.checkOwner(); return cache.size(); }
    /** Closes this state idempotently on the owner thread, clearing the cache and closing its epoch domains. */
    @Override public void close() {
        owner.checkOwner(); if (closed) return;
        closed = true; cache.clear(); lookupKey.clear(); resources.close(); theme.close(); snapshot = null;
    }
    public static final class Token {
        private final ResourceState domain;
        private final int mask;
        private final EpochDomain.Stamp resources, theme;
        private Token(ResourceState domain, int mask, EpochDomain.Stamp resources, EpochDomain.Stamp theme) {
            this.domain = domain; this.mask = mask; this.resources = resources; this.theme = theme;
        }
    }
    private static final class BoundedLru extends LinkedHashMap<Key, DerivedValue> {
        private final int maxEntries;
        BoundedLru(int maxEntries) {
            super(16, .75f, true);
            this.maxEntries = maxEntries;
        }
        @Override protected boolean removeEldestEntry(Map.Entry<Key, DerivedValue> eldest) {
            return size() > maxEntries;
        }
    }
    private static final class Key {
        String resolver, descriptor; int version, mask, hash; Class<?> type;
        Key() { }
        Key(String resolver, int version, String descriptor, int mask, Class<?> type) {
            this.resolver = resolver; this.version = version;
            this.descriptor = descriptor; this.mask = mask; this.type = type;
            this.hash = computeHash(resolver, version, descriptor, mask, type);
        }
        void set(String resolver, int version, String descriptor, int mask, Class<?> type) {
            this.resolver = resolver; this.version = version;
            this.descriptor = descriptor; this.mask = mask; this.type = type;
            this.hash = computeHash(resolver, version, descriptor, mask, type);
        }
        void clear() { resolver = null; descriptor = null; type = null; }
        private static int computeHash(String resolver, int version, String descriptor, int mask, Class<?> type) {
            int h = resolver.hashCode();
            h = 31 * h + version;
            h = 31 * h + descriptor.hashCode();
            h = 31 * h + mask;
            h = 31 * h + type.hashCode();
            return h;
        }
        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Key)) return false;
            Key k = (Key) other;
            return hash == k.hash && version == k.version && mask == k.mask && type == k.type
                    && resolver.equals(k.resolver) && descriptor.equals(k.descriptor);
        }
        @Override public int hashCode() { return hash; }
    }
}
