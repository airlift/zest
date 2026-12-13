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

import com.google.common.collect.ImmutableSet;
import com.google.inject.Binder;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Module;
import com.google.inject.Provider;
import com.google.inject.Singleton;
import com.google.inject.Stage;
import com.google.inject.internal.InjectorImpl.InjectorOptions;
import com.google.inject.internal.util.ContinuousStopwatch;
import com.google.inject.internal.util.SourceProvider;
import com.google.inject.spi.BindingSourceRestriction;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.Element;
import com.google.inject.spi.Elements;
import com.google.inject.spi.InjectionPoint;
import com.google.inject.spi.ModuleAnnotatedMethodScannerBinding;
import com.google.inject.spi.PrivateElements;
import com.google.inject.spi.ProvisionListenerBinding;
import com.google.inject.spi.TypeListenerBinding;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;

import static com.google.common.base.Preconditions.checkState;
import static com.google.inject.Scopes.SINGLETON;
import static com.google.inject.internal.GuiceInternal.GUICE_INTERNAL;
import static com.google.inject.internal.InternalMethodHandles.castReturnToObject;
import static java.lang.invoke.MethodType.methodType;

/**
 * InjectorShell is used by {@link InternalInjectorCreator} to recursively create a tree of
 * uninitialized {@link Injector}s. Each InjectorShell corresponds to either the top-level root
 * injector, or a private child injector.
 *
 * <p>The root InjectorShell extracts elements from its list of modules and processes these elements
 * to aggregate data that is used to populate its injector's fields. Child injectors are constructed
 * similarly, but using {@link PrivateElements} instead of modules.
 *
 * <p>It is necessary to create the root and child injectors in a single batch because there can be
 * bidirectional parent &lt;-&gt; child injector dependencies that require the entire tree of
 * injectors to be initialized together in the {@link InternalInjectorCreator}.
 *
 * @author jessewilson@google.com (Jesse Wilson)
 */
final class InjectorShell
{
    private final List<Element> elements;
    private final InjectorImpl injector;

    private InjectorShell(List<Element> elements, InjectorImpl injector)
    {
        this.elements = elements;
        this.injector = injector;
    }

    InjectorImpl getInjector()
    {
        return injector;
    }

    List<Element> getElements()
    {
        return elements;
    }

    static class Builder
    {
        private final List<Element> elements = new ArrayList<>();
        private final List<Module> modules = new ArrayList<>();

        // lazily constructed fields
        private InjectorBindingData bindingData;
        private InjectorJitBindingData jitBindingData;

        private InjectorImpl parent;
        private InjectorOptions options;
        private Stage stage;

        /**
         * null unless this exists in a {@link Binder#newPrivateBinder private environment}
         */
        private PrivateElementsImpl privateElements;

        Builder stage(Stage stage)
        {
            this.stage = stage;
            return this;
        }

        Builder parent(InjectorImpl parent)
        {
            this.parent = parent;
            this.jitBindingData = new InjectorJitBindingData(Optional.of(parent.getJitBindingData()));
            this.bindingData = new InjectorBindingData(Optional.of(parent.getBindingData()));
            this.options = parent.options;
            this.stage = options.stage;
            return this;
        }

        Builder privateElements(PrivateElements privateElements)
        {
            this.privateElements = (PrivateElementsImpl) privateElements;
            this.elements.addAll(privateElements.getElements());
            return this;
        }

        void addModules(Iterable<? extends Module> modules)
        {
            for (Module module : modules) {
                this.modules.add(module);
            }
        }

        Stage getStage()
        {
            return options.stage;
        }

        /**
         * Synchronize on this before calling {@link #build}.
         */
        Object lock()
        {
            // Lazily initializes bindingData and jitBindingData, if they were not already
            // initialized with a parent injector by {@link #parent(InjectorImpl)}.
            if (bindingData == null) {
                int expectedBindings = elements.size() + 3;
                jitBindingData = new InjectorJitBindingData(Optional.empty(), expectedBindings / 2);
                bindingData = new InjectorBindingData(Optional.empty(), expectedBindings);
            }
            return jitBindingData.lock();
        }

        private boolean elementsRecorded;
        private int elementKindsMask;

        /**
         * Records the modules' elements. This is where user configure() methods run, and none of it
         * touches the injector family's shared state (a parent's scanner bindings are immutable
         * once the parent is built), so the creator calls this before taking the family creation
         * lock - child injectors of one parent can then record their modules in parallel instead of
         * serializing the whole creation. Idempotent: private-element child shells are built inside
         * the parent's locked build and record here inline.
         */
        void recordElements(Errors errors)
        {
            if (elementsRecorded) {
                return;
            }
            elementsRecorded = true;
            checkState(stage != null, "Stage not initialized");
            checkState(privateElements == null || parent != null, "PrivateElements with no parent");
            checkState(
                    (privateElements == null && elements.isEmpty()) || modules.isEmpty(),
                    "The shell is either built from modules (root) or from PrivateElements (children).");

            // bind Singleton if this is a top-level injector
            if (parent == null) {
                modules.add(0, new RootModule());
            }
            else {
                modules.add(0, new InheritedScannersModule(parent.getBindingData()));
            }
            elements.addAll(Elements.getElements(stage, modules));

            // Check binding source restrictions only for the root shell (note that the root shell
            // can have a parent Injector, when Injector.createChildInjector is called). It isn't
            // necessary to call this check on child PrivateElements shells because it walks the entire
            // tree of elements, recurring on PrivateElements.
            if (privateElements == null) {
                elements.addAll(BindingSourceRestriction.check(GUICE_INTERNAL, elements));
            }

            // Look for injector-changing options and classify remaining elements in one pass
            InjectorOptionsProcessor optionsProcessor = new InjectorOptionsProcessor(errors);
            optionsProcessor.process(null, elements);
            options = optionsProcessor.getOptions(stage, options);
            elementKindsMask = optionsProcessor.getElementKindsMask();
        }

        /**
         * Creates and returns the injector shells for the current modules. Multiple shells will be
         * returned if any modules contain {@link Binder#newPrivateBinder private environments}. The
         * primary injector will be first in the returned list.
         */
        List<InjectorShell> build(
                Initializer initializer,
                ProcessedBindingData processedBindingData,
                ContinuousStopwatch stopwatch,
                Errors errors)
        {
            checkState(bindingData != null, "no binding data. Did you remember to lock() ?");
            recordElements(errors);

            InjectorImpl injector = new InjectorImpl(parent, bindingData, jitBindingData, options);
            if (privateElements != null) {
                privateElements.initInjector(injector);
            }

            // add default type converters if this is a top-level injector
            if (parent == null) {
                TypeConverterBindingProcessor.prepareBuiltInConverters(injector);
            }

            stopwatch.resetAndLog("Module execution");

            if ((elementKindsMask & InjectorOptionsProcessor.HAS_MESSAGE) != 0) {
                new MessageProcessor(errors).process(injector, elements);
            }

            stopwatch.resetAndLog("Interceptors creation");

            if ((elementKindsMask & InjectorOptionsProcessor.HAS_LISTENER) != 0) {
                new ListenerBindingProcessor(errors).process(injector, elements);
            }
            List<TypeListenerBinding> typeListenerBindings =
                    injector.getBindingData().getTypeListenerBindings();
            injector.membersInjectorStore = new MembersInjectorStore(injector, typeListenerBindings);
            List<ProvisionListenerBinding> provisionListenerBindings =
                    injector.getBindingData().getProvisionListenerBindings();
            injector.provisionListenerStore =
                    new ProvisionListenerCallbackStore(provisionListenerBindings);
            stopwatch.resetAndLog("TypeListeners & ProvisionListener creation");

            if ((elementKindsMask & InjectorOptionsProcessor.HAS_SCOPE) != 0) {
                new ScopeBindingProcessor(errors).process(injector, elements);
            }
            stopwatch.resetAndLog("Scopes creation");

            if ((elementKindsMask & InjectorOptionsProcessor.HAS_CONVERTER) != 0) {
                new TypeConverterBindingProcessor(errors).process(injector, elements);
            }
            stopwatch.resetAndLog("Converters creation");

            bindStage(injector, stage);
            bindInjector(injector);
            bindLogger(injector);

            // Process all normal bindings, then UntargettedBindings.
            // This is necessary because UntargettedBindings can create JIT bindings
            // and need all their other dependencies set up ahead of time.
            if ((elementKindsMask & (InjectorOptionsProcessor.HAS_BINDING | InjectorOptionsProcessor.HAS_PRIVATE)) != 0) {
                new BindingProcessor(errors, initializer, processedBindingData).process(injector, elements);
            }
            if ((elementKindsMask & InjectorOptionsProcessor.HAS_BINDING) != 0) {
                new UntargettedBindingProcessor(errors, processedBindingData).process(injector, elements);
            }
            stopwatch.resetAndLog("Binding creation");
            // lookups can create jit bindings, so do that early, but after untargeted bindings so that
            // we leverage those bindings if they exist.
            if ((elementKindsMask & InjectorOptionsProcessor.HAS_LOOKUP) != 0) {
                new LookupBindingProcessor(errors).process(injector, elements);
            }
            stopwatch.resetAndLog("lookup binding creation");

            if ((elementKindsMask & InjectorOptionsProcessor.HAS_SCANNER) != 0) {
                new ModuleAnnotatedMethodScannerProcessor(errors).process(injector, elements);
            }
            stopwatch.resetAndLog("Module annotated method scanners creation");

            List<InjectorShell> injectorShells = new ArrayList<>();
            injectorShells.add(new InjectorShell(elements, injector));

            // recursively build child shells
            if ((elementKindsMask & InjectorOptionsProcessor.HAS_PRIVATE) != 0) {
                PrivateElementProcessor processor = new PrivateElementProcessor(errors);
                processor.process(injector, elements);
                for (Builder builder : processor.getInjectorShellBuilders()) {
                    injectorShells.addAll(builder.build(initializer, processedBindingData, stopwatch, errors));
                }
            }
            stopwatch.resetAndLog("Private environment creation");

            return injectorShells;
        }
    }

    /**
     * The Injector is a special case because we allow both parent and child injectors to both have a
     * binding for that key.
     */
    private static void bindInjector(InjectorImpl injector)
    {
        Key<Injector> key = Key.get(Injector.class);
        InjectorFactory injectorFactory = new InjectorFactory(injector);
        injector
                .getBindingData()
                .putBinding(
                        key,
                        new ProviderInstanceBindingImpl<Injector>(
                                injector,
                                key,
                                SourceProvider.UNKNOWN_SOURCE,
                                injectorFactory,
                                Scoping.UNSCOPED,
                                injectorFactory,
                                ImmutableSet.<InjectionPoint>of()));
    }

    private static class InjectorFactory
            extends InternalFactory<Injector>
            implements Provider<Injector>
    {
        private final Injector injector;

        private InjectorFactory(Injector injector)
        {
            this.injector = injector;
        }

        @Override
        public Injector get(InternalContext context, Dependency<?> dependency, boolean linked)
        {
            return injector;
        }

        @Override
        public Injector get()
        {
            return injector;
        }

        @Override
        public Provider<Injector> makeProvider(InjectorImpl injector, Dependency<?> dependency)
        {
            return InternalFactory.makeProviderFor(injector, this);
        }

        @Override
        MethodHandleResult makeHandle(LinkageContext context, boolean linked)
        {
            return makeCachable(InternalMethodHandles.constantFactoryGetHandle(injector));
        }

        @Override
        public String toString()
        {
            return "Provider<Injector>";
        }
    }

    /**
     * The Logger is a special case because it knows the injection point of the injected member. It's
     * the only binding that does this.
     */
    private static void bindLogger(InjectorImpl injector)
    {
        Key<Logger> key = Key.get(Logger.class);
        LoggerFactory loggerFactory = new LoggerFactory();
        injector
                .getBindingData()
                .putBinding(
                        key,
                        new ProviderInstanceBindingImpl<Logger>(
                                injector,
                                key,
                                SourceProvider.UNKNOWN_SOURCE,
                                loggerFactory,
                                Scoping.UNSCOPED,
                                loggerFactory,
                                ImmutableSet.<InjectionPoint>of()));
    }

    private static class LoggerFactory
            extends InternalFactory<Logger>
            implements Provider<Logger>
    {
        @Override
        public Logger get(InternalContext context, Dependency<?> dependency, boolean linked)
        {
            return makeLogger(dependency);
        }

        @Override
        public Logger get()
        {
            return Logger.getAnonymousLogger();
        }

        @Override
        public Provider<Logger> makeProvider(InjectorImpl injector, Dependency<?> dependency)
        {
            return InternalFactory.makeProviderFor(makeLogger(dependency), this);
        }

        @Override
        MethodHandleResult makeHandle(LinkageContext context, boolean linked)
        {
            return makeCachable(MakeLoggerHandle.HANDLE);
        }

        /**
         * Lazy holder: LoggerFactory itself is initialized by every injector creation (bindLogger),
         * and building this handle eagerly dragged InternalMethodHandles and the JDK's
         * method-handle compilation machinery onto the default cold path, where the handle is never
         * used. The holder initializes only when the method-handle factory path runs.
         */
        private static final class MakeLoggerHandle
        {
            static final MethodHandle HANDLE;

            static {
                try {
                    HANDLE =
                            castReturnToObject(
                                    MethodHandles.dropArguments(
                                            MethodHandles.lookup()
                                                    .findStatic(
                                                            LoggerFactory.class,
                                                            "makeLogger",
                                                            methodType(Logger.class, Dependency.class)),
                                            0,
                                            InternalContext.class));
                }
                catch (ReflectiveOperationException e) {
                    throw new LinkageError("Failed to find makeLogger function", e);
                }
            }
        }

        private static Logger makeLogger(Dependency<?> dependency)
        {
            InjectionPoint injectionPoint = dependency.getInjectionPoint();
            return injectionPoint == null
                    ? Logger.getAnonymousLogger()
                    : Logger.getLogger(injectionPoint.getMember().getDeclaringClass().getName());
        }

        @Override
        public String toString()
        {
            return "Provider<Logger>";
        }
    }

    private static void bindStage(InjectorImpl injector, Stage stage)
    {
        Key<Stage> key = Key.get(Stage.class);
        InstanceBindingImpl<Stage> stageBinding =
                new InstanceBindingImpl<>(
                        injector,
                        key,
                        SourceProvider.UNKNOWN_SOURCE,
                        ConstantFactory.create(stage, SourceProvider.UNKNOWN_SOURCE),
                        ImmutableSet.<InjectionPoint>of(),
                        stage);
        injector.getBindingData().putBinding(key, stageBinding);
    }

    private static class RootModule
            implements Module
    {
        @Override
        public void configure(Binder binder)
        {
            binder = binder.withSource(SourceProvider.UNKNOWN_SOURCE);
            binder.bindScope(Singleton.class, SINGLETON);
            binder.bindScope(jakarta.inject.Singleton.class, SINGLETON);
        }
    }

    private static class InheritedScannersModule
            implements Module
    {
        private final InjectorBindingData bindingData;

        InheritedScannersModule(InjectorBindingData bindingData)
        {
            this.bindingData = bindingData;
        }

        @Override
        public void configure(Binder binder)
        {
            for (ModuleAnnotatedMethodScannerBinding binding : bindingData.getScannerBindings()) {
                binding.applyTo(binder);
            }
        }
    }
}
