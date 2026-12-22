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

import com.google.inject.TypeLiteral;
import com.google.inject.spi.InjectionPoint;
import org.junit.jupiter.api.Test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.classfile.Annotation;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.MethodSignature;
import java.lang.classfile.TypeAnnotation;
import java.lang.classfile.attribute.RuntimeVisibleTypeAnnotationsAttribute;
import java.lang.classfile.attribute.SignatureAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tests {@link InjectionPoint} bytecode edge cases for fresh reflection copies, including
 * return-type disambiguation when methods share a name and erased parameter types and {@link
 * LinkageError} fallback when unrelated non-public members reference absent optional types.
 */
public final class InjectionPointReturnTypeCollisionTest
{
    public static final class TypeUse
    {
        @Retention(RetentionPolicy.RUNTIME)
        @Target(ElementType.TYPE_USE)
        public @interface Nullable {}

        private TypeUse() {}
    }

    @Test
    public void genericMethodsSameErasedParametersDistinctReturnTypes_preservesPerMethodNullability()
            throws Exception
    {
        Class<?> targetClass = defineGenericReturnOverloadTarget();
        Method nullableMethod = null;
        Method nonNullMethod = null;
        for (Method m : targetClass.getDeclaredMethods()) {
            if (m.getName().equals("compute")) {
                if (m.getReturnType() == Object.class) {
                    nullableMethod = m;
                }
                else if (m.getReturnType() == String.class) {
                    nonNullMethod = m;
                }
            }
        }
        assertNotNull(nullableMethod);
        assertNotNull(nonNullMethod);

        InjectionPoint nullablePoint =
                InjectionPoint.forMethod(nullableMethod, TypeLiteral.get(targetClass));
        InjectionPoint nonNullPoint =
                InjectionPoint.forMethod(nonNullMethod, TypeLiteral.get(targetClass));

        assertThat(nullablePoint.getDependencies()).hasSize(1);
        assertThat(nullablePoint.getDependencies().get(0).isNullable()).isTrue();
        assertThat(nonNullPoint.getDependencies()).hasSize(1);
        assertThat(nonNullPoint.getDependencies().get(0).isNullable()).isFalse();
    }

    @Test
    public void publicGenericMethod_unrelatedPrivateMethodMissingClass_fallsBackAndDetectsNullable()
            throws Exception
    {
        Class<?> targetClass = defineClassWithUnresolvablePrivateMember();
        Method publicMethod = targetClass.getMethod("inject", List.class, List.class);
        assertThrows(
                NoClassDefFoundError.class,
                () -> targetClass.getDeclaredMethod("inject", List.class, List.class));

        InjectionPoint point = InjectionPoint.forMethod(publicMethod, TypeLiteral.get(targetClass));

        assertThat(point.getDependencies()).hasSize(2);
        assertThat(point.getDependencies().get(0).isNullable()).isTrue();
        assertThat(point.getDependencies().get(1).isNullable()).isFalse();
    }

    @Test
    public void publicGenericConstructor_unrelatedPrivateConstructorMissingClass_fallsBackAndDetectsNullable()
            throws Exception
    {
        Class<?> targetClass = defineClassWithUnresolvablePrivateMember();
        Constructor<?> publicCtor = targetClass.getConstructor(List.class, List.class);
        assertThrows(
                NoClassDefFoundError.class,
                () -> targetClass.getDeclaredConstructor(List.class, List.class));

        InjectionPoint point = InjectionPoint.forConstructor(publicCtor);

        assertThat(point.getDependencies()).hasSize(2);
        assertThat(point.getDependencies().get(0).isNullable()).isTrue();
        assertThat(point.getDependencies().get(1).isNullable()).isFalse();
    }

    private static RuntimeVisibleTypeAnnotationsAttribute firstParameterNullableTypeAnnotation()
    {
        return RuntimeVisibleTypeAnnotationsAttribute.of(
                TypeAnnotation.of(
                        TypeAnnotation.TargetInfo.ofMethodFormalParameter(0),
                        List.of(),
                        Annotation.of(ClassDesc.ofDescriptor(TypeUse.Nullable.class.descriptorString()))));
    }

    private static Class<?> defineClassWithUnresolvablePrivateMember()
    {
        String binaryName = "com.google.inject.internal.GeneratedMissingOptionalDepTarget";
        byte[] bytecode =
                ClassFile.of()
                        .build(
                                ClassDesc.of(binaryName),
                                classBuilder -> {
                                    classBuilder.withFlags(ClassFile.ACC_PUBLIC);
                                    classBuilder.withMethod(
                                            ConstantDescs.INIT_NAME,
                                            MethodTypeDesc.ofDescriptor("(Ljava/util/List;Ljava/util/List;)V"),
                                            ClassFile.ACC_PUBLIC,
                                            methodBuilder -> {
                                                methodBuilder.with(
                                                        SignatureAttribute.of(
                                                                MethodSignature.parseFrom(
                                                                        "(Ljava/util/List<Ljava/lang/String;>;Ljava/util/List<Ljava/lang/String;>;)V")));
                                                methodBuilder.with(firstParameterNullableTypeAnnotation());
                                                methodBuilder.withCode(
                                                        code ->
                                                                code.aload(0)
                                                                        .invokespecial(
                                                                                ConstantDescs.CD_Object,
                                                                                ConstantDescs.INIT_NAME,
                                                                                ConstantDescs.MTD_void)
                                                                        .return_());
                                            });
                                    classBuilder.withMethod(
                                            "inject",
                                            MethodTypeDesc.ofDescriptor("(Ljava/util/List;Ljava/util/List;)V"),
                                            ClassFile.ACC_PUBLIC,
                                            methodBuilder -> {
                                                methodBuilder.with(
                                                        SignatureAttribute.of(
                                                                MethodSignature.parseFrom(
                                                                        "(Ljava/util/List<Ljava/lang/String;>;Ljava/util/List<Ljava/lang/String;>;)V")));
                                                methodBuilder.with(firstParameterNullableTypeAnnotation());
                                                methodBuilder.withCode(CodeBuilder::return_);
                                            });
                                    // Private member referencing a missing optional type causes
                                    // getDeclaredMethod/Constructor to throw NoClassDefFoundError while public
                                    // getMethod/getConstructor still succeed.
                                    classBuilder.withMethod(
                                            "unusedOptional",
                                            MethodTypeDesc.ofDescriptor("(Lcom/google/inject/internal/MissingOptionalType;)V"),
                                            ClassFile.ACC_PRIVATE,
                                            methodBuilder -> methodBuilder.withCode(CodeBuilder::return_));
                                    // Private constructor referencing a missing optional type triggers the same
                                    // LinkageError on getDeclaredConstructor.
                                    classBuilder.withMethod(
                                            ConstantDescs.INIT_NAME,
                                            MethodTypeDesc.ofDescriptor("(Lcom/google/inject/internal/MissingOptionalType;)V"),
                                            ClassFile.ACC_PRIVATE,
                                            methodBuilder ->
                                                    methodBuilder.withCode(
                                                            code ->
                                                                    code.aload(0)
                                                                            .invokespecial(
                                                                                    ConstantDescs.CD_Object,
                                                                                    ConstantDescs.INIT_NAME,
                                                                                    ConstantDescs.MTD_void)
                                                                            .return_()));
                                });
        return define(binaryName, bytecode);
    }

    private static Class<?> defineGenericReturnOverloadTarget()
    {
        String binaryName = "com.google.inject.internal.GeneratedGenericReturnOverloadTarget";
        byte[] bytecode =
                ClassFile.of()
                        .build(
                                ClassDesc.of(binaryName),
                                classBuilder -> {
                                    classBuilder.withFlags(ClassFile.ACC_PUBLIC);
                                    classBuilder.withMethod(
                                            "compute",
                                            MethodTypeDesc.ofDescriptor("(Ljava/util/List;)Ljava/lang/Object;"),
                                            ClassFile.ACC_PUBLIC,
                                            methodBuilder -> {
                                                methodBuilder.with(
                                                        SignatureAttribute.of(
                                                                MethodSignature.parseFrom(
                                                                        "(Ljava/util/List<Ljava/lang/String;>;)Ljava/lang/Object;")));
                                                methodBuilder.with(firstParameterNullableTypeAnnotation());
                                                methodBuilder.withCode(code -> code.aconst_null().areturn());
                                            });
                                    classBuilder.withMethod(
                                            "compute",
                                            MethodTypeDesc.ofDescriptor("(Ljava/util/List;)Ljava/lang/String;"),
                                            ClassFile.ACC_PUBLIC,
                                            methodBuilder -> {
                                                methodBuilder.with(
                                                        SignatureAttribute.of(
                                                                MethodSignature.parseFrom(
                                                                        "(Ljava/util/List<Ljava/lang/String;>;)Ljava/lang/String;")));
                                                methodBuilder.withCode(code -> code.aconst_null().areturn());
                                            });
                                });
        return define(binaryName, bytecode);
    }

    private static Class<?> define(String binaryName, byte[] bytecode)
    {
        return new ClassLoader(InjectionPointReturnTypeCollisionTest.class.getClassLoader())
        {
            Class<?> define()
            {
                return defineClass(binaryName, bytecode, 0, bytecode.length);
            }
        }.define();
    }
}
