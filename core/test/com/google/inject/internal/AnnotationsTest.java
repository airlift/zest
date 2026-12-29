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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import java.lang.annotation.Annotation;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.ref.WeakReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;

import static com.google.inject.Asserts.awaitClear;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class AnnotationsTest
{
    public enum Color
    {
        RED,
        BLUE,
    }

    @Retention(RetentionPolicy.RUNTIME)
    public @interface Nested
    {
        int x() default 5;
    }

    @Retention(RetentionPolicy.RUNTIME)
    public @interface AllDefaults
    {
        boolean b() default true;

        byte by() default 1;

        short s() default 2;

        char c() default 'a';

        int i() default 42;

        long l() default 100L;

        float f() default Float.NaN;

        double d() default -0.0;

        String str() default "hello";

        Class<?> cls() default String.class;

        Color color() default Color.RED;

        Nested nested() default @Nested;

        String[] tags() default {"a", "b"};

        int[] nums() default {1, 2, 3};

        float[] floats() default {Float.NaN, -0.0f};

        double[] doubles() default {Double.NaN, -0.0d};
    }

    @Retention(RetentionPolicy.RUNTIME)
    @interface PackagePrivateDefaults
    {
        int value() default 7;

        String[] tags() default {"x", "y"};
    }

    @AllDefaults
    @PackagePrivateDefaults
    private static class DefaultHolder {}

    @AllDefaults(i = 99)
    private static class DifferentIntHolder {}

    @AllDefaults(d = 0.0)
    private static class PositiveZeroHolder {}

    @AllDefaults(tags = {"a", "c"})
    private static class DifferentArrayHolder {}

    @Test
    public void testGeneratedAnnotationMatchesRealAnnotation()
    {
        AllDefaults proxy = Annotations.generateAnnotation(AllDefaults.class);
        AllDefaults real = DefaultHolder.class.getAnnotation(AllDefaults.class);

        assertSame(proxy, Annotations.generateAnnotation(AllDefaults.class));
        assertEquals(AllDefaults.class, proxy.annotationType());
        assertEquals(real.hashCode(), proxy.hashCode());
        assertTrue(proxy.equals(proxy));
        assertTrue(proxy.equals(real));
        assertTrue(real.equals(proxy));
        assertFalse(proxy.equals(null));
        assertFalse(proxy.equals("not an annotation"));
        assertTrue(proxy.toString().startsWith("@" + AllDefaults.class.getName() + "("));
        assertTrue(proxy.toString().contains("tags=[a, b]"));
        assertTrue(proxy.toString().contains("nums=[1, 2, 3]"));
        assertEquals(proxy.toString(), proxy.toString());

        assertFalse(proxy.equals(DifferentIntHolder.class.getAnnotation(AllDefaults.class)));
        assertFalse(proxy.equals(PositiveZeroHolder.class.getAnnotation(AllDefaults.class)));
        assertFalse(proxy.equals(DifferentArrayHolder.class.getAnnotation(AllDefaults.class)));
        assertNotEquals(proxy, DifferentIntHolder.class.getAnnotation(AllDefaults.class));
    }

    @Test
    public void testArrayDefensiveCopy()
    {
        AllDefaults proxy = Annotations.generateAnnotation(AllDefaults.class);
        AllDefaults real = DefaultHolder.class.getAnnotation(AllDefaults.class);
        int expectedHash = proxy.hashCode();
        String expectedToString = proxy.toString();

        String[] tags = proxy.tags();
        tags[0] = "mutated";

        int[] nums = proxy.nums();
        nums[0] = 999;

        assertArrayEquals(new String[] {"a", "b"}, proxy.tags());
        assertArrayEquals(new int[] {1, 2, 3}, proxy.nums());
        assertEquals(expectedHash, proxy.hashCode());
        assertEquals(expectedToString, proxy.toString());
        assertTrue(proxy.equals(real));
    }

    @Test
    public void testPackagePrivateAnnotationEqualsReal()
    {
        PackagePrivateDefaults proxy = Annotations.generateAnnotation(PackagePrivateDefaults.class);
        PackagePrivateDefaults real = DefaultHolder.class.getAnnotation(PackagePrivateDefaults.class);

        assertEquals(real.hashCode(), proxy.hashCode());
        assertTrue(proxy.equals(real));
        assertTrue(real.equals(proxy));
    }

    @Test
    public void testGenerateAnnotationDoesNotLeakClassLoader(@TempDir Path tempDir)
            throws Exception
    {
        Path packageDir = tempDir.resolve("dynann");
        Files.createDirectories(packageDir);
        Path sourceFile = packageDir.resolve("DynamicQualifier.java");
        Files.writeString(
                sourceFile,
                """
                package dynann;
                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface DynamicQualifier {
                    int value() default 123;
                    String[] tags() default {"x", "y"};
                }
                """);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertEquals(0, compiler.run(null, null, null, "-d", tempDir.toString(), sourceFile.toString()));

        WeakReference<ClassLoader> loaderRef = loadAndGenerate(tempDir);
        awaitClear(loaderRef);
    }

    private static WeakReference<ClassLoader> loadAndGenerate(Path classesDir)
            throws Exception
    {
        URLClassLoader loader =
                new URLClassLoader(
                        new URL[] {classesDir.toUri().toURL()},
                        AnnotationsTest.class.getClassLoader());
        @SuppressWarnings("unchecked")
        Class<? extends Annotation> annotationType =
                (Class<? extends Annotation>) loader.loadClass("dynann.DynamicQualifier");
        Annotation proxy = Annotations.generateAnnotation(annotationType);
        assertEquals(annotationType, proxy.annotationType());
        assertTrue(proxy.equals(proxy));
        assertTrue(proxy.hashCode() != 0 || proxy.toString().contains("DynamicQualifier"));
        loader.close();
        return new WeakReference<>(loader);
    }
}
