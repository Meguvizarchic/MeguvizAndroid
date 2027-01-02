// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.runtime.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Explicit immutable provider snapshot. Validates SPI version compatibility, granted permissions,
 * required capabilities, acyclic dependencies, and unique winning priority (or explicit override)
 * once at construction so {@link #bind(String)} is a lock-free O(1) map lookup with no discovery,
 * fallback construction, or hot-path search.
 */
public final class AdapterRegistry<T> {
    public static final int SPI_MAJOR = 1;
    public static final int SPI_MINOR = 0;
    private final Map<String, Provider<T>> selected;
    private final List<Descriptor> descriptorList;
    private final long candidateChecks;

    /**
     * Validates and freezes a provider table.
     *
     * @throws IllegalArgumentException on duplicate provider IDs, unsupported SPI versions,
     *     ungranted permissions, missing capabilities/dependencies, dependency cycles, invalid
     *     overrides, or unresolved equal-priority conflicts.
     */
    public AdapterRegistry(Collection<Provider<T>> providers, Set<String> grantedPermissions,
                           Set<String> environmentCapabilities, Map<String, String> overrides) {
        Objects.requireNonNull(providers, "providers"); Objects.requireNonNull(grantedPermissions, "grantedPermissions");
        Objects.requireNonNull(environmentCapabilities, "environmentCapabilities"); Objects.requireNonNull(overrides, "overrides");
        for (Map.Entry<String, String> entry : overrides.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null)
                throw new IllegalArgumentException("Invalid override: " + entry.getKey());
        }
        Map<String, Provider<T>> byId = new LinkedHashMap<>();
        Set<String> available = new HashSet<>(environmentCapabilities);
        for (Provider<T> provider : providers) {
            Objects.requireNonNull(provider, "provider");
            Descriptor descriptor = provider.descriptor;
            if (byId.put(descriptor.id, provider) != null) throw new IllegalArgumentException("Duplicate provider: " + descriptor.id);
            if (descriptor.spiMajor != SPI_MAJOR || descriptor.minimumSpiMinor > SPI_MINOR)
                throw new IllegalArgumentException("Unsupported SPI: " + descriptor.id);
            if (!grantedPermissions.containsAll(descriptor.permissions))
                throw new IllegalArgumentException("Permission escalation: " + descriptor.id);
            available.addAll(descriptor.provides);
        }
        for (Provider<T> provider : byId.values()) {
            Descriptor descriptor = provider.descriptor;
            if (!available.containsAll(descriptor.requires)) throw new IllegalArgumentException("Missing capabilities: " + descriptor.id);
            if (!byId.keySet().containsAll(descriptor.dependencies)) throw new IllegalArgumentException("Missing dependency: " + descriptor.id);
        }
        checkAcyclic(byId);
        Map<String, List<Provider<T>>> choices = new HashMap<>();
        for (Provider<T> provider : byId.values()) {
            for (String capability : provider.descriptor.provides)
                choices.computeIfAbsent(capability, ignored -> new ArrayList<>()).add(provider);
        }
        long checks = 0L;
        Map<String, Provider<T>> resolved = new HashMap<>(choices.size() * 2);
        for (Map.Entry<String, List<Provider<T>>> entry : choices.entrySet()) {
            String capability = entry.getKey();
            List<Provider<T>> candidates = entry.getValue();
            checks += candidates.size();
            String override = overrides.get(capability);
            Provider<T> winner;
            if (override != null) {
                winner = byId.get(override);
                if (winner == null || !winner.descriptor.provides.contains(capability))
                    throw new IllegalArgumentException("Invalid override: " + capability);
            } else {
                winner = candidates.get(0);
                int bestPriority = winner.descriptor.priority;
                boolean tie = false;
                for (int i = 1, n = candidates.size(); i < n; i++) {
                    Provider<T> candidate = candidates.get(i);
                    int priority = candidate.descriptor.priority;
                    if (priority > bestPriority) {
                        winner = candidate;
                        bestPriority = priority;
                        tie = false;
                    } else if (priority == bestPriority) {
                        tie = true;
                    }
                }
                if (tie) throw new IllegalArgumentException("Equal-priority conflict: " + capability);
            }
            resolved.put(capability, winner);
        }
        if (!choices.keySet().containsAll(overrides.keySet())) throw new IllegalArgumentException("Override for unknown capability");
        List<Descriptor> allDescriptors = new ArrayList<>(byId.size());
        for (Provider<T> provider : byId.values()) allDescriptors.add(provider.descriptor);
        this.descriptorList = Collections.unmodifiableList(allDescriptors);
        this.selected = resolved;
        this.candidateChecks = checks;
    }

    /** Iterative 3-color DFS so deep provider graphs never overflow the call stack. */
    private static <T> void checkAcyclic(Map<String, Provider<T>> providers) {
        if (providers.isEmpty()) return;
        Map<String, Integer> color = new HashMap<>(providers.size() * 2);
        ArrayDeque<String> nodes = new ArrayDeque<>();
        ArrayDeque<Iterator<String>> edges = new ArrayDeque<>();
        for (String start : providers.keySet()) {
            if (color.containsKey(start)) continue;
            color.put(start, 1);
            nodes.push(start);
            edges.push(providers.get(start).descriptor.dependencies.iterator());
            while (!nodes.isEmpty()) {
                Iterator<String> nextDeps = edges.peek();
                if (nextDeps.hasNext()) {
                    String dependency = nextDeps.next();
                    Integer state = color.get(dependency);
                    if (state == null) {
                        color.put(dependency, 1);
                        nodes.push(dependency);
                        edges.push(providers.get(dependency).descriptor.dependencies.iterator());
                    } else if (state == 1) {
                        throw new IllegalArgumentException("Dependency cycle at " + dependency);
                    }
                } else {
                    color.put(nodes.pop(), 2);
                    edges.pop();
                }
            }
        }
    }

    public T bind(String capability) {
        Provider<T> provider = selected.get(capability);
        if (provider == null) throw new IllegalArgumentException("Unsupported capability: " + capability);
        return provider.implementation;
    }
    public Descriptor selectedDescriptor(String capability) {
        Provider<T> provider = selected.get(capability);
        if (provider == null) throw new IllegalArgumentException("Unsupported capability: " + capability);
        return provider.descriptor;
    }
    public Collection<Descriptor> descriptors() {
        return descriptorList;
    }
    public long candidateChecks() { return candidateChecks; }

    public static final class Provider<T> {
        public final Descriptor descriptor;
        public final T implementation;
        public Provider(Descriptor descriptor, T implementation) {
            this.descriptor = Objects.requireNonNull(descriptor, "descriptor"); this.implementation = Objects.requireNonNull(implementation, "implementation");
        }
    }
    public static final class Descriptor {
        public final String id;
        public final String implementationVersion;
        public final int spiMajor;
        public final int minimumSpiMinor;
        public final int priority;
        public final Set<String> provides;
        public final Set<String> requires;
        public final Set<String> dependencies;
        public final Set<String> permissions;
        public final String threadConstraint;
        public final String lifecycleOwner;
        public final String closeResponsibility;

        public Descriptor(String id, String implementationVersion, int spiMajor, int minimumSpiMinor, int priority,
                          Set<String> provides, Set<String> requires, Set<String> dependencies, Set<String> permissions,
                          String threadConstraint, String lifecycleOwner, String closeResponsibility) {
            this.id = text(id); this.implementationVersion = text(implementationVersion);
            if (spiMajor < 0 || minimumSpiMinor < 0) throw new IllegalArgumentException("Negative SPI version");
            this.spiMajor = spiMajor; this.minimumSpiMinor = minimumSpiMinor; this.priority = priority;
            this.provides = copy(provides); this.requires = copy(requires);
            this.dependencies = copy(dependencies); this.permissions = copy(permissions);
            this.threadConstraint = text(threadConstraint); this.lifecycleOwner = text(lifecycleOwner);
            this.closeResponsibility = text(closeResponsibility);
            if (this.provides.isEmpty()) throw new IllegalArgumentException("Provider has no capability");
        }
        private static String text(String value) {
            if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException("Empty descriptor field");
            return value;
        }
        private static Set<String> copy(Set<String> values) {
            Objects.requireNonNull(values, "values");
            if (values.isEmpty()) return Collections.emptySet();
            Set<String> copy = new HashSet<>();
            for (String value : values) copy.add(text(value));
            return Collections.unmodifiableSet(copy);
        }
    }
}
