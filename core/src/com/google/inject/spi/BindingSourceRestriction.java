package com.google.inject.spi;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Binding;
import com.google.inject.Key;
import com.google.inject.RestrictedBindingSource;
import com.google.inject.RestrictedBindingSource.RestrictionLevel;
import com.google.inject.internal.Errors;
import com.google.inject.internal.GuiceInternal;

import java.lang.annotation.Annotation;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Formatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toList;

/**
 * Contains abstractions for enforcing {@link RestrictedBindingSource}.
 *
 * <p>Enforcement happens in two phases:
 *
 * <ol>
 *   <li>Data structures for enforcement are built during Binder configuration. {@link
 *       PermitMapConstruction} encapsulates this process, and the {@link PermitMap} is the end
 *       result.
 *   <li>Restrictions are enforced by checking each binding for violations with {@link #check},
 *       which uses the {@link PermitMap}(s) built during Binder configuration.
 * </ol>
 *
 * <p>Note: None of this is thread-safe because it's only used while the Injector is being built,
 * which happens on a single thread.
 *
 * @since 5.0
 */
public final class BindingSourceRestriction
{
    private BindingSourceRestriction() {}

    private static final Logger logger = Logger.getLogger(RestrictedBindingSource.class.getName());

    /**
     * Mapping between an element source and its permit annotations.
     */
    interface PermitMap
    {
        ImmutableSet<Class<? extends Annotation>> getPermits(ElementSource elementSource);

        void clear();
    }

    /**
     * Returns a suggestion for how a restricted binding should be created in case it's missing.
     */
    public static Optional<String> getMissingImplementationSuggestion(
            GuiceInternal guiceInternal,
            Key<?> key)
    {
        requireNonNull(guiceInternal);
        RestrictedBindingSource restriction = getRestriction(key);
        if (restriction == null) {
            return Optional.empty();
        }
        return Optional.of(
                ("\nHint: This key is restricted and cannot be bound directly. Restriction explanation:"
                        + " %s")
                        .formatted(restriction.explanation()));
    }

    /**
     * Returns all the restriction violations found on the given Module Elements, as error messages.
     *
     * <p>Note: Intended to be used on Module Elements, not Injector Elements, ie. the result of
     * {@link Elements#getElements} not {@code Injector.getElements}. The Module Elements this check
     * cares about are:
     *
     * <ul>
     *   <li>Module Bindings, which are always explicit and always have an {@link ElementSource} (with
     *       a Module Stack), unlike Injector Bindings, which may be implicit and bereft of an
     *       ElementSource.
     *   <li>{@link PrivateElements}, which represent the recursive case of this check. They contain a
     *       list of elements that this check is recursively called on.
     * </ul>
     */
    public static ImmutableList<Message> check(GuiceInternal guiceInternal, List<Element> elements)
    {
        requireNonNull(guiceInternal);
        ImmutableList<Message> errorMessages = check(elements);
        // Clear all the permit maps after the checks are done.
        elements.forEach(BindingSourceRestriction::clear);
        return errorMessages;
    }

    private static ImmutableList<Message> check(List<Element> elements)
    {
        ImmutableList.Builder<Message> errorMessagesBuilder = ImmutableList.builder();
        for (Element element : elements) {
            errorMessagesBuilder.addAll(check(element));
        }
        return errorMessagesBuilder.build();
    }

    /**
     * Stateless, so one instance serves every element of every injector.
     */
    private static final DefaultElementVisitor<ImmutableList<Message>> CHECK_VISITOR =
            new DefaultElementVisitor<ImmutableList<Message>>()
            {
                // Base case.
                @Override
                protected ImmutableList<Message> visitOther(Element element)
                {
                    return ImmutableList.of();
                }

                // Base case.
                @Override
                public <T> ImmutableList<Message> visit(Binding<T> binding)
                {
                    Optional<Message> errorMessage = check(binding);
                    if (errorMessage.isPresent()) {
                        return ImmutableList.of(errorMessage.orElseThrow());
                    }
                    return ImmutableList.of();
                }

                // Recursive case.
                @Override
                public ImmutableList<Message> visit(PrivateElements privateElements)
                {
                    return check(privateElements.getElements());
                }
            };

    private static ImmutableList<Message> check(Element element)
    {
        return element.acceptVisitor(CHECK_VISITOR);
    }

    private static Optional<Message> check(Binding<?> binding)
    {
        Key<?> key = binding.getKey();
        // Module Bindings are all explicit and have an ElementSource.
        ElementSource elementSource = (ElementSource) binding.getSource();
        RestrictedBindingSource restriction = getRestriction(key);
        if (restriction == null) {
            return Optional.empty();
        }
        ImmutableSet<Class<? extends Annotation>> permits = getAllPermits(elementSource);
        ImmutableSet<Class<? extends Annotation>> acceptablePermits =
                ImmutableSet.copyOf(restriction.permits());
        boolean bindingPermitted = permits.stream().anyMatch(acceptablePermits::contains);
        if (bindingPermitted || isExempt(elementSource, restriction.exemptModules())) {
            return Optional.empty();
        }
        String violationMessage =
                getViolationMessage(
                        key, restriction.explanation(), acceptablePermits, key.getAnnotationType() != null);
        if (restriction.restrictionLevel() == RestrictionLevel.WARNING) {
            Formatter sourceFormatter = new Formatter();
            Errors.formatSource(sourceFormatter, elementSource);
            logger.log(Level.WARNING, violationMessage + "\n" + sourceFormatter);
            return Optional.empty();
        }
        return Optional.of(new Message(elementSource, violationMessage));
    }

    private static String getViolationMessage(
            Key<?> key,
            String explanation,
            ImmutableSet<Class<? extends Annotation>> acceptablePermits,
            boolean annotationRestricted)
    {
        return ("Unable to bind key: %s. One of the modules that created this binding has to be"
                + " annotated with one of %s, because the key's %s is annotated with"
                + " @RestrictedBindingSource. %s")
                .formatted(
                        key,
                        acceptablePermits.stream().map(a -> "@" + a.getName()).collect(toList()),
                        annotationRestricted ? "annotation" : "type",
                        explanation);
    }

    /**
     * Get all permits on the element source chain.
     */
    private static ImmutableSet<Class<? extends Annotation>> getAllPermits(
            ElementSource elementSource)
    {
        ImmutableSet.Builder<Class<? extends Annotation>> permitsBuilder = ImmutableSet.builder();
        permitsBuilder.addAll(elementSource.moduleSource.getPermitMap().getPermits(elementSource));
        if (elementSource.scanner != null) {
            permitsBuilder.addAll(getPermits(elementSource.scanner.getClass()));
        }
        if (elementSource.getOriginalElementSource() != null
                && elementSource.trustedOriginalElementSource) {
            permitsBuilder.addAll(getAllPermits(elementSource.getOriginalElementSource()));
        }
        return permitsBuilder.build();
    }

    private static boolean isExempt(ElementSource elementSource, String exemptModulesRegex)
    {
        if (exemptModulesRegex.isEmpty()) {
            return false;
        }
        Pattern exemptModulePattern = Pattern.compile(exemptModulesRegex);
        return getAllModules(elementSource)
                .anyMatch(moduleName -> exemptModulePattern.matcher(moduleName).matches());
    }

    private static Stream<String> getAllModules(ElementSource elementSource)
    {
        Stream<String> modules = elementSource.getModuleClassNames().stream();
        if (elementSource.getOriginalElementSource() == null
                || !elementSource.trustedOriginalElementSource) {
            return modules;
        }
        return Stream.concat(modules, getAllModules(elementSource.getOriginalElementSource()));
    }

    /**
     * Stateless, so one instance serves every element of every injector.
     */
    private static final DefaultElementVisitor<Void> CLEAR_VISITOR =
            new DefaultElementVisitor<Void>()
            {
                // Base case.
                @Override
                protected Void visitOther(Element element)
                {
                    Object source = element.getSource();
                    // Some Module Elements, like Message, don't always have an ElementSource.
                    if (source instanceof ElementSource) {
                        clear((ElementSource) source);
                    }
                    return null;
                }

                // Recursive case.
                @Override
                public Void visit(PrivateElements privateElements)
                {
                    privateElements.getElements().forEach(BindingSourceRestriction::clear);
                    return null;
                }
            };

    private static void clear(Element element)
    {
        element.acceptVisitor(CLEAR_VISITOR);
    }

    private static void clear(ElementSource elementSource)
    {
        while (elementSource != null) {
            elementSource.moduleSource.getPermitMap().clear();
            elementSource = elementSource.getOriginalElementSource();
        }
    }

    /*
     * Returns the restriction on the given key (null if there is none).
     *
     * If the key is annotated then only the annotation restriction matters, the type restriction is
     * ignored (an annotated type is essentially a new type).
     **/
    private static RestrictedBindingSource getRestriction(Key<?> key)
    {
        return RESTRICTIONS.get(
                key.getAnnotationType() == null
                        ? key.getTypeLiteral().getRawType()
                        : key.getAnnotationType());
    }

    /**
     * Almost no class carries the restriction, and this runs for every binding of every injector, so
     * the annotation lookup result is cached per class. ClassValue caches null values, which is the
     * overwhelmingly common answer.
     */
    private static final ClassValue<RestrictedBindingSource> RESTRICTIONS =
            new ClassValue<>()
            {
                @Override
                protected RestrictedBindingSource computeValue(Class<?> type)
                {
                    return type.getAnnotation(RestrictedBindingSource.class);
                }
            };

    /**
     * Builds the map from each module to all the permit annotations on its module stack.
     *
     * <p>Bindings refer to the module that created them via a {@link ModuleSource}. The map built
     * here maps a module's {@link ModuleSource} to all the {@link RestrictedBindingSource.Permit}
     * annotations found on the path from the root of the module hierarchy to it. This path contains
     * all the modules that transitively install the module (including the module itself). This path
     * is also known as the module stack.
     *
     * <p>The map is built by piggybacking on the depth-first traversal of the module hierarchy during
     * Binder configuration.
     */
    static final class PermitMapConstruction
    {
        private static final class PermitMapImpl
                implements PermitMap
        {
            Map<ModuleSource, ImmutableSet<Class<? extends Annotation>>> modulePermits;

            @Override
            public ImmutableSet<Class<? extends Annotation>> getPermits(ElementSource elementSource)
            {
                return modulePermits.getOrDefault(elementSource.moduleSource, ImmutableSet.of());
            }

            @Override
            public void clear()
            {
                modulePermits = null;
            }
        }

        // Lazily allocated only when a module carries permits, and nulled in finish() so a leaked
        // RecordingBinder cannot keep ModuleSource keys alive after PermitMap.clear().
        Map<ModuleSource, ImmutableSet<Class<? extends Annotation>>> modulePermits;
        // Maintains the permits on the current module installation path.
        ImmutableSet<Class<? extends Annotation>> currentModulePermits = ImmutableSet.of();
        // Stack tracking the currentModulePermits during module traversal.
        final Deque<ImmutableSet<Class<? extends Annotation>>> modulePermitsStack = new ArrayDeque<>();

        private PermitMapImpl permitMap = new PermitMapImpl();

        /**
         * Returns a possibly unfinished map. The map should only be used after the construction is
         * finished.
         */
        PermitMap getPermitMap()
        {
            return permitMap;
        }

        /**
         * Sets the permits on the current module installation path to the permits on the given module
         * source so that subsequently installed modules may inherit them. Used only for method
         * scanning, so that modules installed by scanners inherit permits from the method's module.
         */
        void restoreCurrentModulePermits(ModuleSource moduleSource)
        {
            currentModulePermits =
                    modulePermits == null
                            ? ImmutableSet.of()
                            : modulePermits.getOrDefault(moduleSource, ImmutableSet.of());
        }

        /**
         * Called by the Binder prior to entering a module's configure method.
         */
        void pushModule(Class<?> module, ModuleSource moduleSource)
        {
            // Save the parent module's permits so that they can be restored when the Binder exits this
            // new (child) module's configure method.
            modulePermitsStack.push(currentModulePermits);
            ImmutableSet<Class<? extends Annotation>> modulePermitAnnotations = getPermits(module);
            if (!modulePermitAnnotations.isEmpty()) {
                currentModulePermits =
                        ImmutableSet.<Class<? extends Annotation>>builder()
                                .addAll(currentModulePermits)
                                .addAll(modulePermitAnnotations)
                                .build();
            }
            if (!currentModulePermits.isEmpty()) {
                if (modulePermits == null) {
                    modulePermits = new HashMap<>();
                }
                modulePermits.put(moduleSource, currentModulePermits);
            }
        }

        /**
         * Called by the Binder when it exits a module's configure method.
         */
        void popModule()
        {
            // Restore the parent module's permits.
            currentModulePermits = modulePermitsStack.pop();
        }

        /**
         * Finishes the {@link PermitMap} and clears construction-time references so a leaked Binder
         * cannot retain {@link ModuleSource} entries after enforcement clears the map. Called by the
         * Binder when all modules are installed.
         */
        void finish()
        {
            permitMap.modulePermits = modulePermits == null ? ImmutableMap.of() : modulePermits;
            permitMap = null;
            modulePermits = null;
            currentModulePermits = null;
            modulePermitsStack.clear();
        }

        @VisibleForTesting
        static boolean isElementSourceCleared(ElementSource elementSource)
        {
            PermitMapImpl permitMap = (PermitMapImpl) elementSource.moduleSource.getPermitMap();
            return permitMap.modulePermits == null;
        }
    }

    /**
     * Permit annotations on a class are immutable class metadata, and almost no module carries any.
     * Caching them per class avoids reflection and stream pipelines on every module installation.
     */
    private static final ClassValue<ImmutableSet<Class<? extends Annotation>>> MODULE_PERMITS =
            new ClassValue<>()
            {
                @Override
                protected ImmutableSet<Class<? extends Annotation>> computeValue(Class<?> clazz)
                {
                    ImmutableSet.Builder<Class<? extends Annotation>> builder = ImmutableSet.builder();
                    for (Annotation annotation : clazz.getAnnotations()) {
                        Class<? extends Annotation> annotationType = annotation.annotationType();
                        if (annotationType.isAnnotationPresent(RestrictedBindingSource.Permit.class)) {
                            builder.add(annotationType);
                        }
                    }
                    // Pick up annotations on anonymous classes (e.g. new @Bar Foo() { ... }):
                    if (clazz.getAnnotatedSuperclass() != null) {
                        for (Annotation annotation : clazz.getAnnotatedSuperclass().getAnnotations()) {
                            Class<? extends Annotation> annotationType = annotation.annotationType();
                            if (annotationType.isAnnotationPresent(RestrictedBindingSource.Permit.class)) {
                                builder.add(annotationType);
                            }
                        }
                    }
                    return builder.build();
                }
            };

    private static ImmutableSet<Class<? extends Annotation>> getPermits(Class<?> clazz)
    {
        return MODULE_PERMITS.get(clazz);
    }
}
