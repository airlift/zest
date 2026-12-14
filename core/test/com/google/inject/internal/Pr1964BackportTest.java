/*
 * Copyright (C) 2026 Google Inc.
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

import com.google.inject.AbstractModule;
import com.google.inject.Binder;
import com.google.inject.Guice;
import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.PrivateModule;
import com.google.inject.Provider;
import com.google.inject.Provides;
import com.google.inject.ProvisionException;
import com.google.inject.Scope;
import com.google.inject.Scopes;
import com.google.inject.Singleton;
import com.google.inject.TypeLiteral;
import com.google.inject.matcher.Matchers;
import com.google.inject.multibindings.MapBinder;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.multibindings.OptionalBinder;
import com.google.inject.name.Named;
import com.google.inject.name.Names;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.Element;
import com.google.inject.spi.Elements;
import com.google.inject.spi.ProviderInstanceBinding;
import com.google.inject.spi.ProviderLookup;
import com.google.inject.spi.ProvisionListener;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tests covering the backported performance, caching, fused singleton, and memory-retention
 * improvements from google/guice#1964.
 */
public final class Pr1964BackportTest
{
    @Retention(RetentionPolicy.RUNTIME)
    @jakarta.inject.Scope
    @interface CustomScoped {}

    static final class MapScope
            implements Scope
    {
        final Map<Key<?>, Object> values = new HashMap<>();
        int getCount;

        @Override
        public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped)
        {
            return () -> {
                getCount++;
                @SuppressWarnings("unchecked")
                T existing = (T) values.get(key);
                if (existing != null) {
                    return existing;
                }
                T created = unscoped.get();
                values.put(key, created);
                return created;
            };
        }
    }

    @Singleton
    static class SimpleSingleton
    {
        static final AtomicInteger CONSTRUCTIONS = new AtomicInteger();

        @Inject
        SimpleSingleton()
        {
            CONSTRUCTIONS.incrementAndGet();
        }
    }

    static class UnscopedFieldInjectedWithSingleton
    {
        @Inject
        SimpleSingleton singleton;
    }

    static class NonNullStringConsumer
    {
        @Inject
        NonNullStringConsumer(String value) {}
    }

    static class NullableStringConsumer
    {
        final @Nullable String value;

        @Inject
        NullableStringConsumer(@Nullable String value)
        {
            this.value = value;
        }
    }

    static class OneShotMemberInjected
    {
        @Inject
        @Named("val")
        String fieldValue;

        String methodValue;

        @Inject
        void setMethodValue(@Named("val") String v)
        {
            this.methodValue = v;
        }
    }

    static class UnscopedWithParamCache
    {
        final SimpleSingleton singleton;
        final String constant;
        final int dynamic;

        @Inject
        UnscopedWithParamCache(
                SimpleSingleton singleton,
                @Named("const") String constant,
                @Named("dyn") int dynamic)
        {
            this.singleton = singleton;
            this.constant = constant;
            this.dynamic = dynamic;
        }
    }

    interface CircularA
    {
        CircularB getB();
    }

    interface CircularB
    {
        CircularA getA();
    }

    @Singleton
    static class CircularAImpl
            implements CircularA
    {
        private final CircularB b;

        @Inject
        CircularAImpl(CircularB b)
        {
            this.b = b;
        }

        @Override
        public CircularB getB()
        {
            return b;
        }
    }

    @Singleton
    static class CircularBImpl
            implements CircularB
    {
        private final CircularA a;

        @Inject
        CircularBImpl(CircularA a)
        {
            this.a = a;
        }

        @Override
        public CircularA getA()
        {
            return a;
        }
    }

    @Test
    public void testFusedSingleton_basicAndMethodHandleMemberInjection()
    {
        SimpleSingleton.CONSTRUCTIONS.set(0);
        Injector injector = Guice.createInjector(new AbstractModule()
        {
            @Override
            protected void configure()
            {
                bind(SimpleSingleton.class);
                bind(UnscopedFieldInjectedWithSingleton.class);
            }
        });

        BindingImpl<SimpleSingleton> binding =
                (BindingImpl<SimpleSingleton>) injector.getBinding(SimpleSingleton.class);
        assertThat(binding.getInternalFactory())
                .isInstanceOf(InternalFactoryToScopedProviderAdapter.FusedSingletonFactory.class);

        // Exercises both direct path (< METHOD_HANDLE_THRESHOLD) and FusedSingletonFactory.makeHandle()
        // via MethodHandleMembersInjectorImpl once promoted.
        UnscopedFieldInjectedWithSingleton first =
                injector.getInstance(UnscopedFieldInjectedWithSingleton.class);
        assertThat(first.singleton).isNotNull();
        for (int i = 0; i < 20; i++) {
            UnscopedFieldInjectedWithSingleton next =
                    injector.getInstance(UnscopedFieldInjectedWithSingleton.class);
            assertThat(next.singleton).isSameInstanceAs(first.singleton);
        }
        assertThat(SimpleSingleton.CONSTRUCTIONS.get()).isEqualTo(1);
    }

    @Test
    public void testFusedSingleton_nullValueRespectsNullability()
    {
        Injector injector = Guice.createInjector(new AbstractModule()
        {
            @Provides
            @Singleton
            @Nullable
            String provideNull()
            {
                return null;
            }
        });

        assertThat(injector.getInstance(String.class)).isNull();
        assertThat(injector.getProvider(String.class).get()).isNull();
        assertThat(injector.getInstance(NullableStringConsumer.class).value).isNull();
        assertThrows(ProvisionException.class, () -> injector.getInstance(NonNullStringConsumer.class));
    }

    @Test
    public void testPlainToInstanceSkipsSingletonScopeWrapper()
    {
        Injector injector = Guice.createInjector(new AbstractModule()
        {
            @Override
            protected void configure()
            {
                bind(String.class).annotatedWith(Names.named("plain")).toInstance("hello");
            }
        });

        BindingImpl<String> binding =
                (BindingImpl<String>) injector.getBinding(Key.get(String.class, Names.named("plain")));
        assertThat(binding.getInternalFactory()).isInstanceOf(ConstantFactory.class);
        assertThat(binding.getScoping()).isEqualTo(Scoping.EAGER_SINGLETON);
        assertThat(injector.getInstance(Key.get(String.class, Names.named("plain"))))
                .isEqualTo("hello");
    }

    @Test
    public void testSingleParameterInjector_cachesConstantsAndNotDynamicOrProxies()
    {
        AtomicInteger counter = new AtomicInteger();
        Injector injector = Guice.createInjector(new AbstractModule()
        {
            @Override
            protected void configure()
            {
                bind(String.class).annotatedWith(Names.named("const")).toInstance("fixed");
                bind(SimpleSingleton.class);
                bind(UnscopedWithParamCache.class);
            }

            @Provides
            @Named("dyn")
            int provideDyn()
            {
                return counter.incrementAndGet();
            }
        });

        UnscopedWithParamCache first = injector.getInstance(UnscopedWithParamCache.class);
        UnscopedWithParamCache second = injector.getInstance(UnscopedWithParamCache.class);
        assertThat(first.singleton).isSameInstanceAs(second.singleton);
        assertThat(first.constant).isEqualTo("fixed");
        assertThat(second.constant).isEqualTo("fixed");
        assertThat(first.dynamic).isEqualTo(1);
        assertThat(second.dynamic).isEqualTo(2);
    }

    @Test
    public void testCircularProxyIsNotCachedInParameterOrCollections()
    {
        Injector injector = Guice.createInjector(new AbstractModule()
        {
            @Override
            protected void configure()
            {
                bind(CircularA.class).to(CircularAImpl.class);
                bind(CircularB.class).to(CircularBImpl.class);
            }
        });

        CircularA a = injector.getInstance(CircularA.class);
        CircularB b = injector.getInstance(CircularB.class);
        assertThat(a.getB()).isSameInstanceAs(b);
        assertThat(b.getA().getB()).isSameInstanceAs(b);
    }

    @Test
    public void testInvariantCachingForMultibinderMapBinderAndOptionalBinder()
    {
        AtomicInteger dynamicCount = new AtomicInteger();
        Injector injector = Guice.createInjector(new AbstractModule()
        {
            @Override
            protected void configure()
            {
                Multibinder<String> invSet =
                        Multibinder.newSetBinder(binder(), String.class, Names.named("inv"));
                invSet.addBinding().toInstance("a");
                invSet.addBinding().toInstance("b");

                Multibinder<Integer> dynSet =
                        Multibinder.newSetBinder(binder(), Integer.class, Names.named("dyn"));
                dynSet.addBinding().toProvider(dynamicCount::incrementAndGet);

                MapBinder<String, String> invMap =
                        MapBinder.newMapBinder(binder(), String.class, String.class, Names.named("inv"));
                invMap.permitDuplicates();
                invMap.addBinding("k1").toInstance("v1");
                invMap.addBinding("k2").toInstance("v2");

                MapBinder<String, Integer> dynMap =
                        MapBinder.newMapBinder(binder(), String.class, Integer.class, Names.named("dyn"));
                dynMap.addBinding("k").toProvider(dynamicCount::incrementAndGet);

                OptionalBinder.newOptionalBinder(binder(), Key.get(String.class, Names.named("optInv")))
                        .setBinding()
                        .toInstance("present");
                OptionalBinder.newOptionalBinder(binder(), Key.get(Integer.class, Names.named("optDyn")))
                        .setBinding()
                        .toProvider(dynamicCount::incrementAndGet);
            }
        });

        // Invariant Set returns the exact same cached ImmutableSet instance.
        Provider<Set<String>> invSetProv =
                injector.getProvider(Key.get(new TypeLiteral<Set<String>>() {}, Names.named("inv")));
        Set<String> set1 = invSetProv.get();
        Set<String> set2 = invSetProv.get();
        assertThat(set1).containsExactly("a", "b");
        assertThat(set2).isSameInstanceAs(set1);

        // Dynamic Set does not cache.
        Provider<Set<Integer>> dynSetProv =
                injector.getProvider(Key.get(new TypeLiteral<Set<Integer>>() {}, Names.named("dyn")));
        assertThat(dynSetProv.get()).isNotEqualTo(dynSetProv.get());

        // Invariant Map and Multimap return exact same cached ImmutableMap instances.
        Provider<Map<String, String>> invMapProv =
                injector.getProvider(
                        Key.get(new TypeLiteral<Map<String, String>>() {}, Names.named("inv")));
        Map<String, String> map1 = invMapProv.get();
        Map<String, String> map2 = invMapProv.get();
        assertThat(map1).containsExactly("k1", "v1", "k2", "v2");
        assertThat(map2).isSameInstanceAs(map1);

        Provider<Map<String, Set<String>>> invMultimapProv =
                injector.getProvider(
                        Key.get(new TypeLiteral<Map<String, Set<String>>>() {}, Names.named("inv")));
        Map<String, Set<String>> mm1 = invMultimapProv.get();
        Map<String, Set<String>> mm2 = invMultimapProv.get();
        assertThat(mm2).isSameInstanceAs(mm1);

        // Dynamic Map does not cache.
        Provider<Map<String, Integer>> dynMapProv =
                injector.getProvider(
                        Key.get(new TypeLiteral<Map<String, Integer>>() {}, Names.named("dyn")));
        assertThat(dynMapProv.get()).isNotEqualTo(dynMapProv.get());

        // Invariant Optional returns exact same cached Optional instance.
        Provider<Optional<String>> invOptProv =
                injector.getProvider(Key.get(new TypeLiteral<Optional<String>>() {}, Names.named("optInv")));
        Optional<String> opt1 = invOptProv.get();
        Optional<String> opt2 = invOptProv.get();
        assertThat(opt1).hasValue("present");
        assertThat(opt2).isSameInstanceAs(opt1);

        // Dynamic Optional does not cache.
        Provider<Optional<Integer>> dynOptProv =
                injector.getProvider(
                        Key.get(new TypeLiteral<Optional<Integer>>() {}, Names.named("optDyn")));
        assertThat(dynOptProv.get()).isNotEqualTo(dynOptProv.get());
    }

    @Test
    public void testInvariantCachingDisabledWhenProvisionListenerRegistered()
    {
        AtomicInteger notifications = new AtomicInteger();
        Injector injector = Guice.createInjector(new AbstractModule()
        {
            @Override
            protected void configure()
            {
                bindListener(
                        Matchers.any(),
                        new ProvisionListener()
                        {
                            @Override
                            public <T> void onProvision(ProvisionInvocation<T> provision)
                            {
                                notifications.incrementAndGet();
                                provision.provision();
                            }
                        });
                Multibinder<String> mb = Multibinder.newSetBinder(binder(), String.class);
                mb.addBinding().toInstance("x");
            }
        });

        Provider<Set<String>> setProv = injector.getProvider(new Key<Set<String>>() {});
        setProv.get();
        int afterFirst = notifications.get();
        setProv.get();
        assertThat(notifications.get()).isGreaterThan(afterFirst);
    }

    @Test
    public void testCustomScopeDirectProviderAndErrorAttribution()
    {
        MapScope scope = new MapScope();
        Injector injector = Guice.createInjector(new AbstractModule()
        {
            @Override
            protected void configure()
            {
                binder().disableCircularProxies();
                bindScope(CustomScoped.class, scope);
                bind(String.class).annotatedWith(Names.named("scoped"))
                        .toProvider(() -> "scoped-value")
                        .in(CustomScoped.class);
                bind(String.class).annotatedWith(Names.named("linked"))
                        .to(Key.get(String.class, Names.named("scoped")));
                bind(String.class).annotatedWith(Names.named("failing"))
                        .toProvider(() -> {
                            throw new IllegalStateException("boom");
                        })
                        .in(CustomScoped.class);
                bind(String.class).annotatedWith(Names.named("linkedFailing"))
                        .to(Key.get(String.class, Names.named("failing")));
                OptionalBinder.newOptionalBinder(binder(), Key.get(String.class, Names.named("scoped")));
            }
        });

        Provider<String> directProv = injector.getProvider(Key.get(String.class, Names.named("scoped")));
        Provider<String> linkedProv = injector.getProvider(Key.get(String.class, Names.named("linked")));
        Provider<Optional<String>> optProv =
                injector.getProvider(Key.get(new TypeLiteral<Optional<String>>() {}, Names.named("scoped")));

        assertThat(directProv.get()).isEqualTo("scoped-value");
        assertThat(linkedProv.get()).isEqualTo("scoped-value");
        assertThat(optProv.get()).hasValue("scoped-value");
        assertThat(scope.getCount).isEqualTo(3);

        ProvisionException ex = assertThrows(
                ProvisionException.class,
                () -> injector.getProvider(Key.get(String.class, Names.named("linkedFailing"))).get());
        assertThat(ex).hasMessageThat().contains("boom");
    }

    @Test
    public void testDelegatingProviderAcrossLinkedAndExposedSingletons()
    {
        Injector injector = Guice.createInjector(
                new PrivateModule()
                {
                    @Override
                    protected void configure()
                    {
                        bind(SimpleSingleton.class);
                        expose(SimpleSingleton.class);
                    }
                },
                new AbstractModule()
                {
                    @Override
                    protected void configure()
                    {
                        bind(Object.class).annotatedWith(Names.named("alias")).to(SimpleSingleton.class);
                    }
                });

        Provider<Object> aliasProv = injector.getProvider(Key.get(Object.class, Names.named("alias")));
        Object first = aliasProv.get();
        Object second = aliasProv.get();
        assertThat(first).isInstanceOf(SimpleSingleton.class);
        assertThat(second).isSameInstanceAs(first);
    }

    @Test
    public void testProviderMethodDependenciesReconstructedAfterInitialize()
    {
        Injector injector = Guice.createInjector(new AbstractModule()
        {
            @Override
            protected void configure()
            {
                bind(String.class).annotatedWith(Names.named("dep")).toInstance("abc");
            }

            @Provides
            Integer provideLength(@Named("dep") String dep)
            {
                return dep.length();
            }
        });

        assertThat(injector.getInstance(Integer.class)).isEqualTo(3);
        ProviderInstanceBinding<Integer> binding =
                (ProviderInstanceBinding<Integer>) injector.getBinding(Integer.class);
        Set<Dependency<?>> deps = binding.getDependencies();
        assertThat(deps).hasSize(1);
        assertThat(deps.iterator().next().getKey()).isEqualTo(Key.get(String.class, Names.named("dep")));
    }

    @Test
    public void testElementsReleasesRecordingBinderState()
    {
        Binder[] leaked = new Binder[1];

        class MarkerModule
                extends AbstractModule
        {
            @Override
            protected void configure()
            {
                leaked[0] = binder();
                bind(String.class).toInstance("x");
            }
        }

        MarkerModule module = new MarkerModule();
        WeakReference<MarkerModule> ref = new WeakReference<>(module);
        List<Element> elements = Elements.getElements(module);
        assertThat(elements).isNotEmpty();
        module = null;

        for (int i = 0; i < 10 && ref.get() != null; i++) {
            System.gc();
            try {
                Thread.sleep(10);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        assertThat(leaked[0]).isNotNull();
        assertThat(ref.get()).isNull();
    }

    @Test
    public void testProviderLookupStaticProviderDoesNotRetainLookupAndEqualsMatches()
    {
        Key<String> key = Key.get(String.class);
        ProviderLookup<String> byKey = new ProviderLookup<>("src", key);
        ProviderLookup<String> byDep = new ProviderLookup<>("src", Dependency.get(key));
        assertThat(byKey).isEqualTo(byDep);
        assertThat(byKey.hashCode()).isEqualTo(byDep.hashCode());

        Provider<String> provider = byKey.getProvider();
        byKey.initializeDelegate(() -> "ok");
        assertThat(provider.get()).isEqualTo("ok");

        WeakReference<ProviderLookup<String>> ref = new WeakReference<>(byKey);
        byKey = null;
        for (int i = 0; i < 10 && ref.get() != null; i++) {
            System.gc();
            try {
                Thread.sleep(10);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        assertThat(provider.get()).isEqualTo("ok");
        assertThat(ref.get()).isNull();
    }

    @Test
    public void testSingleUseMemberInjectionSkipsMethodHandleCompilation()
            throws Exception
    {
        Injector injector = Guice.createInjector(new AbstractModule()
        {
            @Override
            protected void configure()
            {
                bind(String.class).annotatedWith(Names.named("val")).toInstance("injected");
                bind(OneShotMemberInjected.class).in(Scopes.SINGLETON);
            }
        });

        OneShotMemberInjected instance = injector.getInstance(OneShotMemberInjected.class);
        assertThat(instance.fieldValue).isEqualTo("injected");
        assertThat(instance.methodValue).isEqualTo("injected");

        MembersInjectorImpl<OneShotMemberInjected> mi =
                ((InjectorImpl) injector).membersInjectorStore.get(
                        TypeLiteral.get(OneShotMemberInjected.class), new Errors());
        if (mi instanceof MembersInjectorImpl.MethodHandleMembersInjectorImpl) {
            Field doInjectHandle =
                    MembersInjectorImpl.MethodHandleMembersInjectorImpl.class.getDeclaredField(
                            "doInjectHandle");
            doInjectHandle.setAccessible(true);
            assertThat(doInjectHandle.get(mi)).isNull();
        }
    }
}
