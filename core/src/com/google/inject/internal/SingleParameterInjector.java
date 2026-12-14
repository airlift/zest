/*
 * Copyright (C) 2008 Google Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.inject.internal;

import com.google.errorprone.annotations.Keep;
import com.google.inject.spi.Dependency;
import org.jspecify.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * Resolves a single parameter, to be used in a constructor or method invocation.
 */
final class SingleParameterInjector<T>
{
    private static final Object[] NO_ARGUMENTS = {};
    private static final MethodHandle[] NO_ARGUMENTS_HANDLES = {};
    private static final int MAX_CONSTANT_HOPS = 16;

    /**
     * Private sentinel wrapper stored in {@link #cachedValueOrHandle} so the hot path distinguishes
     * cached constant values from non-cacheable bindings or compiled {@link MethodHandle}s in a
     * single exact-class pointer check, with zero collision even for user-bound {@link
     * MethodHandle}s.
     */
    private static final class NonConstantOrHandle
    {
        @Nullable
        final MethodHandle handle;

        NonConstantOrHandle(@Nullable MethodHandle handle)
        {
            this.handle = handle;
        }
    }

    private static final NonConstantOrHandle NOT_CACHEABLE = new NonConstantOrHandle(null);

    private static final VarHandle CACHED_VALUE_OR_HANDLE;

    static {
        try {
            CACHED_VALUE_OR_HANDLE =
                    MethodHandles.lookup()
                            .findVarHandle(SingleParameterInjector.class, "cachedValueOrHandle", Object.class);
        }
        catch (ReflectiveOperationException e) {
            throw new LinkageError("Failed to find cachedValueOrHandle field", e);
        }
    }

    private final Dependency<T> dependency;

    private final InternalFactory<? extends T> factory;

    // Reuses the existing single lazy slot with zero extra object footprint:
    // lazily caches a non-null immutable constant value (published with setRelease/getAcquire for
    // JMM safe publication on x86 and ARM64), NOT_CACHEABLE once proven non-constant, or a
    // NonConstantOrHandle wrapping a compiled MethodHandle.
    @Keep
    private Object cachedValueOrHandle;

    SingleParameterInjector(Dependency<T> dependency, BindingImpl<? extends T> binding)
    {
        this.dependency = dependency;
        this.factory = binding.getInternalFactory();
    }

    /**
     * Returns the dependency resolved by this parameter injector.
     */
    Dependency<T> getDependency()
    {
        return dependency;
    }

    /**
     * Returns the underlying factory for this parameter dependency.
     */
    InternalFactory<? extends T> getFactory()
    {
        return factory;
    }

    @SuppressWarnings("unchecked") // Cached non-sentinel value was produced by factory for T.
    T inject(InternalContext context)
            throws InternalProvisionException
    {
        Object cached = CACHED_VALUE_OR_HANDLE.getAcquire(this);
        if (cached != null && cached.getClass() != NonConstantOrHandle.class) {
            return (T) cached;
        }
        else {
            return injectUncached(context, cached);
        }
    }

    private T injectUncached(InternalContext context, @Nullable Object cached)
            throws InternalProvisionException
    {
        if (cached != null) {
            // Already proven non-constant (NOT_CACHEABLE) or holds a compiled MethodHandle wrapper.
            Dependency<T> localDependency = dependency;
            try {
                return factory.get(context, localDependency, false);
            }
            catch (InternalProvisionException ipe) {
                throw ipe.addSource(localDependency);
            }
        }
        else {
            return injectSlow(context);
        }
    }

    @SuppressWarnings("ReferenceEquality") // Sentinel and exact-instance identity checks.
    private T injectSlow(InternalContext context)
            throws InternalProvisionException
    {
        Dependency<T> localDependency = dependency;
        T value;
        try {
            value = factory.get(context, localDependency, false);
        }
        catch (InternalProvisionException ipe) {
            throw ipe.addSource(localDependency);
        }
        if (value == null) {
            CACHED_VALUE_OR_HANDLE.setRelease(this, NOT_CACHEABLE);
        }
        else {
            Object constant = factory.getConstantValueIfAvailable(MAX_CONSTANT_HOPS);
            if (constant == InternalFactory.NOT_CONSTANT) {
                CACHED_VALUE_OR_HANDLE.setRelease(this, NOT_CACHEABLE);
            }
            else if (constant != null && constant == value) {
                // Only cache when the factory confirms the exact returned reference is an initialized
                // non-proxy constant, preventing circular proxies from ever being cached.
                CACHED_VALUE_OR_HANDLE.setRelease(this, constant);
            }
        }
        return value;
    }

    /**
     * Returns a method handle for the injection.
     *
     * <p>The returned handle has the type `(InternalContext)->Object`
     */
    MethodHandle getInjectHandle(LinkageContext context)
    {
        Object cached = CACHED_VALUE_OR_HANDLE.getAcquire(this);
        if (cached instanceof NonConstantOrHandle) {
            MethodHandle existing = ((NonConstantOrHandle) cached).handle;
            if (existing != null) {
                return existing;
            }
        }
        MethodHandle handle =
                InternalMethodHandles.catchInternalProvisionExceptionAndRethrowWithSource(
                        MethodHandles.insertArguments(
                                factory.getHandle(context, /* linked= */ false), 1, dependency),
                        dependency);
        CACHED_VALUE_OR_HANDLE.setRelease(this, new NonConstantOrHandle(handle));
        return handle;
    }

    // TODO(lukes): inline into callers to decrease stack depth

    /**
     * Returns an array of parameter values.
     */
    static Object[] getAll(InternalContext context, SingleParameterInjector<?>[] parameterInjectors)
            throws InternalProvisionException
    {
        if (parameterInjectors == null || parameterInjectors.length == 0) {
            return NO_ARGUMENTS;
        }

        int size = parameterInjectors.length;
        Object[] parameters = new Object[size];

        // optimization: use manual for/each to save allocating an iterator here
        for (int i = 0; i < size; i++) {
            parameters[i] = parameterInjectors[i].inject(context);
        }
        return parameters;
    }

    /**
     * Returns an array of handles for all parameters.
     */
    static MethodHandle[] getAllHandles(
            LinkageContext context,
            SingleParameterInjector<?>[] parameterInjectors)
    {
        if (parameterInjectors == null) {
            return NO_ARGUMENTS_HANDLES;
        }
        MethodHandle[] parameters = new MethodHandle[parameterInjectors.length];
        for (int i = 0; i < parameterInjectors.length; i++) {
            parameters[i] = parameterInjectors[i].getInjectHandle(context);
        }
        return parameters;
    }
}
