package com.google.inject.internal;

import com.google.inject.Key;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A container for most just-in-time (JIT) binding data corresponding to an Injector. It
 * includes @Inject constructor bindings. It does not include {@link MembersInjectorStore} or {@link
 * ProvisionListenerCallbackStore}, which are still stored in {@link InjectorImpl}.
 */
final class InjectorJitBindingData
{
    /**
     * Just-in-time binding cache. Guarded by {@link #lock}.
     */
    // ConcurrentHashMap so that element processing, which runs outside the family creation lock,
    // can read the family's JIT bindings safely; writes remain serialized by the creation lock.
    private final Map<Key<?>, BindingImpl<?>> jitBindings;
    /**
     * Cache of Keys that we were unable to create JIT bindings for, so we don't keep trying. Guarded
     * by {@link #lock}.
     */
    private final Set<Key<?>> failedJitBindings = new HashSet<>();

    // The set of JIT binding keys that are banned for this particular injector, because a binding
    // already exists in a child injector. Guarded by {@link #lock}.
    private final WeakKeySet bannedKeys;

    // The InjectorJitBindingData corresponding to the Injector's parent, if it exists.
    private final Optional<InjectorJitBindingData> parent;

    /**
     * This lock is needed for threadsafe InjectorJitBindingData accesses. It corresponds to this
     * InjectorJitBindingData's highest ancestor.
     */
    private final Object lock;

    InjectorJitBindingData(Optional<InjectorJitBindingData> parent)
    {
        this(parent, 16);
    }

    InjectorJitBindingData(Optional<InjectorJitBindingData> parent, int expectedBindings)
    {
        this.parent = parent;
        this.lock = parent.isPresent() ? parent.orElseThrow().lock() : this;
        this.bannedKeys = new WeakKeySet(lock);
        this.jitBindings = new ConcurrentHashMap<>(Math.max(16, expectedBindings));
    }

    boolean hasJitBindings()
    {
        return !jitBindings.isEmpty();
    }

    Map<Key<?>, BindingImpl<?>> getJitBindings()
    {
        return Collections.unmodifiableMap(jitBindings);
    }

    <T> BindingImpl<T> getJitBinding(Key<T> key)
    {
        @SuppressWarnings("unchecked") // safe because putJitBinding maintains this relationship
        BindingImpl<T> binding = (BindingImpl<T>) jitBindings.get(key);
        return binding;
    }

    <T> void putJitBinding(Key<T> key, BindingImpl<T> binding)
    {
        jitBindings.put(key, binding);
    }

    void removeJitBinding(Key<?> key)
    {
        jitBindings.remove(key);
    }

    boolean isFailedJitBinding(Key<?> key)
    {
        return failedJitBindings.contains(key);
    }

    void addFailedJitBinding(Key<?> key)
    {
        failedJitBindings.add(key);
    }

    /**
     * Forbids the corresponding injector and its ancestors from creating a binding to {@code key}.
     * Child injectors ban their bound keys on their parent injectors to prevent just-in-time bindings
     * on the parent injector that would conflict, and pass along their InjectorBindingData to control
     * the banned key's lifetime.
     */
    void banKey(Key<?> key, InjectorBindingData injectorBindingData, Object source)
    {
        banKeyInParent(key, injectorBindingData, source);
        banKeyLocally(key, injectorBindingData, source);
    }

    /**
     * Similar to {@link #banKey(Key, InjectorBindingData, Object)} but we only begin banning the
     * binding at the parent level. This is used to prevent JIT bindings in the parent injector from
     * overriding explicit bindings declared in a child injector.
     */
    void banKeyInParent(Key<?> key, InjectorBindingData injectorBindingData, Object source)
    {
        if (parent.isPresent()) {
            parent.orElseThrow().banKey(key, injectorBindingData, source);
        }
    }

    /**
     * Bans the key at this level only, without walking further ancestors. Callers own the walk and
     * the locking discipline: creation-local levels are thread-confined, completed levels require
     * the family creation lock.
     */
    void banKeyLocally(Key<?> key, InjectorBindingData injectorBindingData, Object source)
    {
        bannedKeys.add(key, injectorBindingData, source);
    }

    /**
     * True once the creation that built this injector has finished. Bans recorded while processing
     * a new injector family may be applied immediately to ancestors still under construction (their
     * state is local to the creating thread) but must be deferred and applied under the family
     * creation lock for completed ancestors, whose banned-key set is shared. Volatile because other
     * creations read it outside the lock.
     */
    private volatile boolean creationComplete;

    void markCreationComplete()
    {
        creationComplete = true;
    }

    boolean isCreationComplete()
    {
        return creationComplete;
    }

    Optional<InjectorJitBindingData> parentJitData()
    {
        return parent;
    }

    /**
     * Returns true if {@code key} is forbidden from being bound in the injector corresponding to this
     * data object. This indicates that one of the injector's children has bound the key.
     */
    boolean isBannedKey(Key<?> key)
    {
        return bannedKeys.contains(key);
    }

    /**
     * Returns the source of a banned key.
     */
    Set<Object> getSourcesForBannedKey(Key<?> key)
    {
        return bannedKeys.getSources(key);
    }

    Object lock()
    {
        return lock;
    }
}
