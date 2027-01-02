// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.android.resourcesloader;

import android.annotation.TargetApi;
import android.content.res.Resources;
import android.content.res.loader.ResourcesLoader;
import android.content.res.loader.ResourcesProvider;
import android.os.Build;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import io.github.jichuo1.meguviz.android.runtime.resources.ResourceScope;
import io.github.jichuo1.meguviz.android.runtime.resources.ResourceState;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** Optional owner of one ResourcesLoader and providers it creates from APK descriptors. */
public final class ScopedResourceLoader implements AutoCloseable {
    public enum Status { OPENED, UNSUPPORTED }
    public static final class OpenResult {
        public final Status status;
        /** Null on API 27–29; use the supplied ResourceScope without a loader. */
        public final ScopedResourceLoader loader;
        private OpenResult(Status status, ScopedResourceLoader loader) { this.status = status; this.loader = loader; }
    }
    /** An attach failure whose cleanup also failed; close recovery until cleanup succeeds. */
    public static final class OpenFailure extends IllegalStateException {
        public final ScopedResourceLoader recovery;
        private OpenFailure(RuntimeException cause, ScopedResourceLoader recovery) {
            super("Loader attach failed and cleanup requires retry", cause); this.recovery = recovery;
        }
    }

    interface ProviderFactory {
        Object fromApk(ParcelFileDescriptor descriptor) throws IOException;
        void closeProvider(Object provider);
    }

    interface Backend extends ProviderFactory {
        void attach();
        @Override Object fromApk(ParcelFileDescriptor descriptor) throws IOException;
        void setProviders(List<Object> ordered);
        void detach();
        @Override void closeProvider(Object provider);
    }

    /**
     * A provider loaded by {@link #prepareApk}. The caller owns it until {@link #putPrepared}
     * installs it; {@link #close()} from any thread releases it if it was not installed.
     */
    public static final class PreparedApk implements AutoCloseable {
        private final ScopedResourceLoader loader;
        private final AtomicReference<Object> provider;
        private PreparedApk(ScopedResourceLoader loader, Object provider) {
            this.loader = loader; this.provider = new AtomicReference<>(Objects.requireNonNull(provider, "provider"));
        }
        /** True until it is installed or closed. */
        public boolean isPending() { return provider.get() != null; }
        /** Closes the provider unless a loader already took ownership of it; repeated calls are harmless. */
        @Override public void close() {
            Object owned = provider.getAndSet(null);
            if (owned != null) loader.providerFactory.closeProvider(owned);
        }
    }

    private ResourceScope scope;
    private Backend backend;
    /** Stateless provider factory; never holds Resources or ResourcesLoader so close() releases them. */
    private final ProviderFactory providerFactory;
    private final LinkedHashMap<String, Object> providers = new LinkedHashMap<>();
    private final ArrayList<Object> owned = new ArrayList<>();
    private volatile boolean closed, faulted;

    /**
     * Opens a scoped {@code ResourcesLoader} on API 30+ for {@code resources}, which must be the
     * exact instance owned by {@code scope} ({@code scope.owns(resources)}). Main thread only.
     *
     * <p>On API 27–29, returns {@link Status#UNSUPPORTED} with {@code loader == null} so callers
     * can gracefully fall back to {@code scope} without dynamic APK overlays. If attaching fails
     * and rollback also fails, throws {@link OpenFailure} carrying a {@code recovery} loader whose
     * {@link #close()} may be retried.</p>
     */
    public static OpenResult open(ResourceScope scope, Resources resources) {
        checkMain(); Objects.requireNonNull(scope, "scope"); Objects.requireNonNull(resources, "resources");
        if (!scope.owns(resources)) {
            throw new IllegalArgumentException(
                    "Resources do not belong to scope: pass the exact Resources instance owned by ResourceScope (scope.owns(resources) == true).");
        }
        if (Build.VERSION.SDK_INT < 30) return new OpenResult(Status.UNSUPPORTED, null);
        return new OpenResult(Status.OPENED, openInternal(scope, new Api30(resources), Api30Providers.INSTANCE));
    }

    static ScopedResourceLoader openWithBackend(ResourceScope scope, Backend backend) {
        return openInternal(scope, backend, backend);
    }

    private static ScopedResourceLoader openInternal(ResourceScope scope, Backend backend, ProviderFactory factory) {
        checkMain();
        Objects.requireNonNull(scope, "scope").state();
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(factory, "factory");
        ScopedResourceLoader result = new ScopedResourceLoader(scope, backend, factory);
        result.invalidateRequired();
        try { backend.attach(); }
        catch (RuntimeException failure) {
            try { backend.detach(); }
            catch (RuntimeException | Error cleanup) {
                result.faulted = true;
                if (isFatal(cleanup)) {
                    if (cleanup != failure && cleanup.getSuppressed().length < 8) cleanup.addSuppressed(failure);
                    throw (Error) cleanup;
                }
                OpenFailure recoverable = new OpenFailure(failure, result);
                recoverable.addSuppressed(cleanup);
                throw recoverable;
            }
            throw failure;
        } catch (Error failure) {
            Throwable combined = failure;
            try { backend.detach(); }
            catch (Throwable cleanup) {
                result.faulted = true;
                combined = combine(failure, cleanup);
            }
            if (combined instanceof Error) throw (Error) combined;
            throw failure;
        }
        return result;
    }

    private ScopedResourceLoader(ResourceScope scope, Backend backend, ProviderFactory providerFactory) {
        this.scope = scope; this.backend = backend; this.providerFactory = providerFactory;
    }
    private static void checkMain() {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Main thread required: ScopedResourceLoader may only be used on the main thread.");
    }
    private void requireOpen() {
        checkMain(); if (closed) throw new IllegalStateException("Closed loader: this ScopedResourceLoader is closed (close() was called), so the call is refused. Open a new loader for the live scope.");
        scope.state().snapshot();
        if (faulted) throw new IllegalStateException("Loader faulted: a previous operation failed on this ScopedResourceLoader; call close() to release it before opening a new loader.");
    }
    private void invalidateRequired() {
        ResourceState state = scope.state(); state.invalidateResources(); state.invalidateTheme();
    }
    private void invalidateIfAlive() {
        // state() checks the scope owner first; a subsequent IllegalStateException means the domain closed.
        ResourceState state = scope.state();
        try { state.invalidateResources(); state.invalidateTheme(); }
        catch (IllegalStateException alreadyClosed) { /* Closed domains already reject all tokens. */ }
    }

    /** Adds or reloads a slot. Replacing an existing slot preserves its provider precedence. */
    public void putApk(String slot, ParcelFileDescriptor descriptor) throws IOException {
        requireOpen(); Objects.requireNonNull(slot, "slot"); Objects.requireNonNull(descriptor, "descriptor");
        if (slot.isEmpty()) throw new IllegalArgumentException("Nonempty slot required");
        install(slot, backend.fromApk(descriptor));
    }

    /**
     * Loads an APK into a provider on the calling thread, which may be any thread, without touching
     * this loader, its Resources or the resource domain. The APK parsing is the expensive part of
     * {@link #putApk}; doing it here keeps it off the main thread. Hand the result to
     * {@link #putPrepared} on the main thread. Until then the caller owns it and must close it if
     * it is not installed (for example because the loader closed in the meantime).
     */
    public PreparedApk prepareApk(ParcelFileDescriptor descriptor) throws IOException {
        Objects.requireNonNull(descriptor, "descriptor");
        if (closed) {
            throw new IllegalStateException(
                    "Closed loader: this ScopedResourceLoader is already closed, so prepareApk() is refused before loading the APK.");
        }
        if (faulted) {
            throw new IllegalStateException(
                    "Loader faulted: this ScopedResourceLoader is faulted and must be closed before calling prepareApk().");
        }
        return new PreparedApk(this, providerFactory.fromApk(descriptor));
    }

    /**
     * {@link #putApk} with a provider from {@link #prepareApk}: the same checks, invalidation,
     * provider order, replacement and failure behavior, minus the APK load. On success, and after a
     * failure past the argument checks, the loader owns the provider; if the checks reject the call
     * the caller still owns it.
     */
    public void putPrepared(String slot, PreparedApk prepared) {
        requireOpen(); Objects.requireNonNull(slot, "slot"); Objects.requireNonNull(prepared, "prepared");
        if (slot.isEmpty()) throw new IllegalArgumentException("Nonempty slot required");
        if (prepared.loader != this) throw new IllegalArgumentException("Prepared by another loader");
        Object provider = prepared.provider.getAndSet(null);
        if (provider == null) throw new IllegalStateException("Prepared APK already installed or closed");
        install(slot, provider);
    }

    private void install(String slot, Object replacement) {
        owned.add(replacement);
        Object previous = providers.get(slot);
        ArrayList<Object> ordered = new ArrayList<>(providers.size() + (previous == null ? 1 : 0));
        if (previous == null) {
            ordered.addAll(providers.values());
            ordered.add(replacement);
        } else {
            for (java.util.Map.Entry<String, Object> entry : providers.entrySet()) {
                ordered.add(entry.getKey().equals(slot) ? replacement : entry.getValue());
            }
        }
        try {
            invalidateRequired();
            backend.setProviders(ordered);
            providers.put(slot, replacement);
            if (previous != null) { backend.closeProvider(previous); owned.remove(previous); }
        } catch (RuntimeException | Error failure) { faulted = true; throw failure; }
    }

    /** Removes and closes only a provider created by this session. */
    public boolean remove(String slot) {
        requireOpen(); Objects.requireNonNull(slot, "slot");
        Object previous = providers.get(slot);
        if (previous == null) return false;
        ArrayList<Object> ordered = new ArrayList<>(providers.size() - 1);
        for (java.util.Map.Entry<String, Object> entry : providers.entrySet()) {
            if (!entry.getKey().equals(slot)) ordered.add(entry.getValue());
        }
        try {
            invalidateRequired();
            backend.setProviders(ordered);
            providers.remove(slot);
            backend.closeProvider(previous); owned.remove(previous);
            return true;
        } catch (RuntimeException | Error failure) { faulted = true; throw failure; }
    }

    /** Host notification for changes outside this session; does not enumerate foreign loaders. */
    public void invalidateExternalChange() { requireOpen(); invalidateRequired(); }
    /** Returns the number of providers currently owned by this open loader. Main thread only. */
    public int ownedProviderCount() { requireOpen(); return owned.size(); }

    /**
     * Detaches this loader from {@link Resources}, clears and closes all owned providers, and
     * releases strong references to {@link ResourceScope} and {@link Resources}. Main thread only
     * and idempotent once succeeded. If cleanup fails, the loader remains faulted so {@code close()}
     * can be retried; any uninstalled {@link PreparedApk} can still be closed safely from any thread.
     */
    @Override public void close() {
        checkMain(); if (closed) return;
        invalidateIfAlive();
        Throwable failure = null;
        try { backend.detach(); } catch (Throwable error) { failure = error; }
        try { backend.setProviders(Collections.emptyList()); }
        catch (Throwable error) { failure = combine(failure, error); }
        providers.clear();
        for (Object provider : new ArrayList<>(owned)) {
            try { backend.closeProvider(provider); owned.remove(provider); }
            catch (Throwable error) { failure = combine(failure, error); }
        }
        if (failure != null) {
            faulted = true;
            if (failure instanceof Error) throw (Error) failure;
            if (failure instanceof RuntimeException) throw (RuntimeException) failure;
            throw new IllegalStateException("Loader cleanup failed", failure);
        }
        closed = true; scope = null; backend = null;
    }

    @SuppressWarnings("removal")
    private static boolean isFatal(Throwable failure) {
        return failure instanceof VirtualMachineError
                || failure instanceof ThreadDeath
                || failure instanceof LinkageError;
    }

    private static Throwable combine(Throwable first, Throwable next) {
        if (first == null) return next;
        if (next == null || first == next) return first;
        if (isFatal(next) && !isFatal(first)) {
            if (next.getSuppressed().length < 8) next.addSuppressed(first);
            return next;
        }
        if (first.getSuppressed().length < 8) first.addSuppressed(next);
        return first;
    }

    @TargetApi(30)
    private static final class Api30Providers implements ProviderFactory {
        static final Api30Providers INSTANCE = new Api30Providers();
        @Override public Object fromApk(ParcelFileDescriptor descriptor) throws IOException {
            return ResourcesProvider.loadFromApk(descriptor);
        }
        @Override public void closeProvider(Object provider) {
            ((ResourcesProvider) provider).close();
        }
    }

    @TargetApi(30)
    private static final class Api30 implements Backend {
        private final Resources resources;
        private final ResourcesLoader loader = new ResourcesLoader();
        Api30(Resources resources) { this.resources = resources; }
        @Override public void attach() { resources.addLoaders(loader); }
        @Override public Object fromApk(ParcelFileDescriptor descriptor) throws IOException {
            return Api30Providers.INSTANCE.fromApk(descriptor);
        }
        @Override public void setProviders(List<Object> ordered) {
            int size = ordered.size();
            if (size == 0) {
                loader.setProviders(Collections.emptyList());
                return;
            }
            for (int i = 0; i < size; i++) {
                Object entry = ordered.get(i);
                if (!(entry instanceof ResourcesProvider)) {
                    throw new ClassCastException("Expected ResourcesProvider at index " + i + ", got "
                            + (entry == null ? "null" : entry.getClass().getName()));
                }
            }
            @SuppressWarnings("unchecked")
            List<ResourcesProvider> typed = (List<ResourcesProvider>) (List<?>) ordered;
            loader.setProviders(typed);
        }
        @Override public void detach() { resources.removeLoaders(loader); }
        @Override public void closeProvider(Object provider) { Api30Providers.INSTANCE.closeProvider(provider); }
    }
}
