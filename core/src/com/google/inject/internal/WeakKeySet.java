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

import com.google.common.collect.LinkedHashMultiset;
import com.google.common.collect.Multiset;
import com.google.inject.Key;
import com.google.inject.internal.util.SourceProvider;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Minimal set that doesn't hold strong references to the contained keys.
 */
final class WeakKeySet
{
    private Map<Key<?>, Multiset<Object>> backingMap;

    /**
     * Tracks child injector lifetimes and evicts banned keys/sources after the child injector is
     * garbage collected. Created on first use: only keys banned by a child injector land here, and
     * a root injector with no children never bans any. Uses a plain ReferenceQueue rather than a
     * Guava Cache because operations on live injectors are guarded by the injector family's lock
     * (and writes via {@code banKeyLocally}/{@code banKeyInParentOrDefer} to injector levels still
     * being built are single-threaded), so polling for GC'd children on the hot contains/getSources
     * paths is a single volatile read.
     */
    private ReferenceQueue<InjectorBindingData> queue;
    private WeakHashMap<InjectorBindingData, WeakEntry> stateToEntry;
    private Set<WeakEntry> activeEntries;

    WeakKeySet() {}

    private void drainQueue()
    {
        if (queue == null) {
            return;
        }
        Reference<? extends InjectorBindingData> ref;
        while ((ref = queue.poll()) != null) {
            WeakEntry entry = (WeakEntry) ref;
            if (activeEntries.remove(entry)) {
                Set<KeyAndSource> keyAndSources = entry.keyAndSources;
                entry.keyAndSources = null;
                if (keyAndSources != null) {
                    for (KeyAndSource keyAndSource : keyAndSources) {
                        Multiset<Object> set = backingMap.get(keyAndSource.key);
                        if (set != null) {
                            set.remove(keyAndSource.source);
                            if (set.isEmpty()) {
                                backingMap.remove(keyAndSource.key);
                            }
                        }
                    }
                }
            }
        }
    }

    public void add(Key<?> key, InjectorBindingData state, Object source)
    {
        drainQueue();
        if (backingMap == null) {
            backingMap = new HashMap<>();
        }
        // if it's an instanceof Class, it was a JIT binding, which we don't
        // want to retain.
        if (source instanceof Class || source == SourceProvider.UNKNOWN_SOURCE) {
            source = null;
        }
        // The source is stored raw and only converted to its display form if the ban is ever
        // reported (ChildBindingAlreadySetError). Converting here formatted the module stack into a
        // string for every binding of every child injector; the raw source is already retained by
        // the binding itself, so this holds no extra memory.
        backingMap.computeIfAbsent(key, _ -> LinkedHashMultiset.create()).add(source);

        // Avoid all the extra work if we can.
        if (state.parent().isPresent()) {
            if (queue == null) {
                queue = new ReferenceQueue<>();
                stateToEntry = new WeakHashMap<>();
                activeEntries = new HashSet<>();
            }
            WeakEntry entry = stateToEntry.get(state);
            if (entry == null) {
                entry = new WeakEntry(state, queue);
                stateToEntry.put(state, entry);
                activeEntries.add(entry);
            }
            entry.keyAndSources.add(new KeyAndSource(key, source));
        }
    }

    public boolean contains(Key<?> key)
    {
        drainQueue();
        return backingMap != null && backingMap.containsKey(key);
    }

    public Set<Object> getSources(Key<?> key)
    {
        drainQueue();
        Multiset<Object> sources = (backingMap == null) ? null : backingMap.get(key);
        return (sources == null) ? null : sources.elementSet();
    }

    private static final class WeakEntry
            extends WeakReference<InjectorBindingData>
    {
        Set<KeyAndSource> keyAndSources = new HashSet<>();

        WeakEntry(InjectorBindingData referent, ReferenceQueue<InjectorBindingData> queue)
        {
            super(referent, queue);
        }
    }

    private static final class KeyAndSource
    {
        final Key<?> key;
        final Object source;

        KeyAndSource(Key<?> key, Object source)
        {
            this.key = key;
            this.source = source;
        }

        @Override
        public int hashCode()
        {
            return Objects.hash(key, source);
        }

        @Override
        public boolean equals(Object obj)
        {
            if (this == obj) {
                return true;
            }

            if (!(obj instanceof KeyAndSource other)) {
                return false;
            }

            return Objects.equals(key, other.key) && Objects.equals(source, other.source);
        }
    }
}
