/*
 * Copyright (C) 2010 Google Inc.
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

import com.google.inject.Binding;
import com.google.inject.Stage;
import com.google.inject.internal.InjectorImpl.InjectorOptions;
import com.google.inject.spi.DisableCircularProxiesOption;
import com.google.inject.spi.Element;
import com.google.inject.spi.MembersInjectorLookup;
import com.google.inject.spi.Message;
import com.google.inject.spi.ModuleAnnotatedMethodScannerBinding;
import com.google.inject.spi.PrivateElements;
import com.google.inject.spi.ProviderLookup;
import com.google.inject.spi.ProvisionListenerBinding;
import com.google.inject.spi.RequireAtInjectOnConstructorsOption;
import com.google.inject.spi.RequireExactBindingAnnotationsOption;
import com.google.inject.spi.RequireExplicitBindingsOption;
import com.google.inject.spi.ScopeBinding;
import com.google.inject.spi.TypeConverterBinding;
import com.google.inject.spi.TypeListenerBinding;

import static com.google.common.base.Preconditions.checkState;
import static java.util.Objects.requireNonNull;

/**
 * A processor to gather injector options.
 *
 * @author sameb@google.com (Sam Berlin)
 */
class InjectorOptionsProcessor
        extends AbstractProcessor
{
    static final int HAS_MESSAGE = 1;
    static final int HAS_LISTENER = 1 << 1;
    static final int HAS_SCOPE = 1 << 2;
    static final int HAS_CONVERTER = 1 << 3;
    static final int HAS_BINDING = 1 << 4;
    static final int HAS_LOOKUP = 1 << 5;
    static final int HAS_SCANNER = 1 << 6;
    static final int HAS_PRIVATE = 1 << 7;

    private boolean disableCircularProxies;
    private boolean jitDisabled;
    private boolean atInjectRequired;
    private boolean exactBindingAnnotationsRequired;
    private int elementKindsMask;

    InjectorOptionsProcessor(Errors errors)
    {
        super(errors);
    }

    @Override
    protected boolean handles(Element element)
    {
        if (element instanceof Binding) {
            elementKindsMask |= HAS_BINDING;
            return false;
        }
        if (element instanceof PrivateElements) {
            elementKindsMask |= HAS_PRIVATE;
            return false;
        }
        if (element instanceof ScopeBinding) {
            elementKindsMask |= HAS_SCOPE;
            return false;
        }
        if (element instanceof Message) {
            elementKindsMask |= HAS_MESSAGE;
            return false;
        }
        if (element instanceof TypeListenerBinding || element instanceof ProvisionListenerBinding) {
            elementKindsMask |= HAS_LISTENER;
            return false;
        }
        if (element instanceof TypeConverterBinding) {
            elementKindsMask |= HAS_CONVERTER;
            return false;
        }
        if (element instanceof MembersInjectorLookup || element instanceof ProviderLookup) {
            elementKindsMask |= HAS_LOOKUP;
            return false;
        }
        if (element instanceof ModuleAnnotatedMethodScannerBinding) {
            elementKindsMask |= HAS_SCANNER;
            return false;
        }
        return element instanceof DisableCircularProxiesOption
                || element instanceof RequireExplicitBindingsOption
                || element instanceof RequireAtInjectOnConstructorsOption
                || element instanceof RequireExactBindingAnnotationsOption;
    }

    int getElementKindsMask()
    {
        return elementKindsMask;
    }

    @Override
    public Boolean visit(DisableCircularProxiesOption option)
    {
        disableCircularProxies = true;
        return true;
    }

    @Override
    public Boolean visit(RequireExplicitBindingsOption option)
    {
        jitDisabled = true;
        return true;
    }

    @Override
    public Boolean visit(RequireAtInjectOnConstructorsOption option)
    {
        atInjectRequired = true;
        return true;
    }

    @Override
    public Boolean visit(RequireExactBindingAnnotationsOption option)
    {
        exactBindingAnnotationsRequired = true;
        return true;
    }

    InjectorOptions getOptions(Stage stage, InjectorOptions parentOptions)
    {
        requireNonNull(stage, "stage must be set");
        if (parentOptions == null) {
            return new InjectorOptions(
                    stage,
                    jitDisabled,
                    disableCircularProxies,
                    atInjectRequired,
                    exactBindingAnnotationsRequired);
        }
        else {
            checkState(stage == parentOptions.stage, "child & parent stage don't match");
            return new InjectorOptions(
                    stage,
                    jitDisabled || parentOptions.jitDisabled,
                    disableCircularProxies || parentOptions.disableCircularProxies,
                    atInjectRequired || parentOptions.atInjectRequired,
                    exactBindingAnnotationsRequired || parentOptions.exactBindingAnnotationsRequired);
        }
    }
}
