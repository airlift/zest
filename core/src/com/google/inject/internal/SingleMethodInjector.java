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

import com.google.inject.spi.InjectionPoint;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;

import static com.google.inject.internal.InternalMethodHandles.castReturnTo;
import static java.lang.invoke.MethodType.methodType;

/**
 * Invokes an injectable method.
 */
final class SingleMethodInjector
        implements SingleMemberInjector
{
    private final Method method;
    private final SingleParameterInjector<?>[] parameterInjectors;
    private final InjectionPoint injectionPoint;

    SingleMethodInjector(InjectorImpl injector, InjectionPoint injectionPoint, Errors errors)
            throws ErrorsException
    {
        this.injectionPoint = injectionPoint;
        this.method = (Method) injectionPoint.getMember();
        int modifiers = method.getModifiers();
        if (!Modifier.isPublic(modifiers)
                || !Modifier.isPublic(method.getDeclaringClass().getModifiers())) {
            method.setAccessible(true);
        }
        parameterInjectors = injector.getParametersInjectors(injectionPoint.getDependencies(), errors);
    }

    @Override
    public InjectionPoint getInjectionPoint()
    {
        return injectionPoint;
    }

    @Override
    public void inject(InternalContext context, Object o)
            throws InternalProvisionException
    {
        Object[] parameters = SingleParameterInjector.getAll(context, parameterInjectors);

        try {
            method.invoke(o, parameters);
        }
        catch (IllegalAccessException e) {
            throw new AssertionError(e); // a security manager is blocking us, we're hosed
        }
        catch (InvocationTargetException userException) {
            Throwable cause = userException.getCause() != null ? userException.getCause() : userException;
            throw InternalProvisionException.errorInjectingMethod(cause).addSource(injectionPoint);
        }
    }

    @Override
    public MethodHandle getInjectHandle(LinkageContext linkageContext)
    {
        MethodHandle[] parameterHandles =
                SingleParameterInjector.getAllHandles(linkageContext, this.parameterInjectors);
        if (InternalFlags.getUseMethodHandlesForMemberInjectionOption()) {
            MethodHandle methodHandle = InternalMethodHandles.unreflect(method);
            if (methodHandle != null) {
                methodHandle = InternalMethodHandles.dropReturn(methodHandle);
                if ((method.getModifiers() & Modifier.STATIC) != 0) {
                    // insert a fake ignored receiver
                    methodHandle = MethodHandles.dropArguments(methodHandle, 0, Object.class);
                }
                // Catch and propagate exceptions from the method directly.
                var handle =
                        InternalMethodHandles.catchErrorInMethodAndRethrowWithSource(
                                methodHandle, injectionPoint);
                var methodType = handle.type();
                // Cast each parameterHandle to the type of the parameter it is bound to.
                // This addresses generics, unboxing, and other tiny type differences that Java usually
                // handles for us.
                for (int i = 0; i < parameterHandles.length; i++) {
                    parameterHandles[i] =
                            castReturnTo(parameterHandles[i], methodType.parameterType(i + 1));
                }
                // Invoke the handle with the parameters.
                // The signature is now:
                // (Object, InternalContext,InternalContext,InternalContext,InternalContext)-R
                // With one internalContext per parameter.
                handle = MethodHandles.filterArguments(handle, 1, parameterHandles);
                // Cast the receiver to Object.
                handle = handle.asType(handle.type().changeParameterType(0, Object.class));
                // Merge all the internalcontext parameters, since all the parameters should share it.
                int[] permutations = new int[parameterHandles.length + 1];
                Arrays.fill(permutations, 1);
                permutations[0] = 0;
                return MethodHandles.permuteArguments(
                        handle,
                        methodType(void.class, Object.class, InternalContext.class),
                        permutations);
            }
        }

        // See comments in ProviderMethod on why we use reflection here and how rarely this happens.
        // bind to the `Method` object
        // (Object, Object[])->Object
        var handle = InternalMethodHandles.invokeHandle(method);
        handle = InternalMethodHandles.dropReturn(handle); // we never care about return values.
        handle = InternalMethodHandles.catchErrorInMethodAndRethrowWithSource(handle, injectionPoint);
        // (Object, InternalContext)->void
        return MethodHandles.filterArguments(
                handle, 1, InternalMethodHandles.buildObjectArrayFactory(parameterHandles));
    }
}
