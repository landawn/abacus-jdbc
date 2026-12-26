package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.annotation.AnnotationFormatError;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;
import com.landawn.abacus.util.Dataset;

/**
 * Type qualification, shadowed {@code java.lang} types, nested and self-qualified member types,
 * unnamed-package custom types/annotations, and import comment terminators in entity code generation.
 */
public class JdbcCodeGenerationTypeQualificationTest extends JdbcCodeGenerationUtilTestSupport {

    private static final String QUERY = "SELECT * FROM order_history WHERE 1 > 2";

    private static final String Q = "com.landawn.abacus.jdbc.JdbcCodeGenerationTypeQualificationTest";

    private static final String ZWSP = String.valueOf((char) 0x200B);

    private static final String RUNTIME = "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)\n";

    private static final String SHADOW = "public static class String { }\n";

    private static final String[] ANNOTATION_SOURCE = { "com/example/A.java",
            "package com.example;\n\n@java.lang.annotation.Target({ java.lang.annotation.ElementType.FIELD, java.lang.annotation.ElementType.TYPE_USE })\n"
                    + "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)\n"
                    + "public @interface A {\n    String value() default \"\";\n}\n" };

    private static final String[] UNLOADABLE_TYPE_USE_SOURCE = { "com/example/tu/TU.java",
            "package com.example.tu;\n\n@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE)\npublic @interface TU {\n}\n" };

    @Target(ElementType.TYPE_USE)
    @Retention(RetentionPolicy.RUNTIME)
    public @interface TypeUseOnly {
        String value() default "";
    }

    @Target(ElementType.FIELD)
    @Retention(RetentionPolicy.RUNTIME)
    public @interface FieldOnly {
        String value() default "";
    }

    @Target({ ElementType.FIELD, ElementType.TYPE_USE })
    @Retention(RetentionPolicy.RUNTIME)
    public @interface FieldAndTypeUse {
    }

    @Retention(RetentionPolicy.RUNTIME)
    public @interface NoTarget {
    }

    @Target({ ElementType.PARAMETER, ElementType.TYPE_USE })
    public @interface ParameterOrType {
    }

    /** Static members named like the annotations above: a static import of them does not import a type. */
    public static final class Checks {
        public static final int FieldOnly = 0;

        private Checks() {
        }

        public static void TypeUseOnly() {
        }
    }

    public static final class Address {
    }

    @BeforeEach
    void setUpMetadata() throws SQLException {
        setupFullGenerateEntityClassMock();
    }

    private static EntityCodeConfig.EntityCodeConfigBuilder builder(final String body) {
        return EntityCodeConfig.builder().packageName("com.landawn.abacus.jdbc").className("OrderHistory").additionalClassBodySource(body);
    }

    private String generate(final EntityCodeConfig config) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
    }

    private static EntityCodeConfig converting(final String body, final Map<String, String> fieldTypes) {
        return builder(body).fieldTypeConverter((entity, field, column, type) -> fieldTypes.getOrDefault(field, type)).build();
    }

    private String generateUser(final String body) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("user").additionalClassBodySource(body).build());
    }

    /** Compiles the generated class (with Lombok) and the given other sources, and loads the generated class. */
    private static Class<?> compileAndLoad(final Path directory, final String classFile, final String code, final String... otherSources) throws Exception {
        final Path out = directory.resolve("out");
        Files.createDirectories(out);
        final List<String> args = new ArrayList<>(List.of("-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", out.toString()));
        final Path source = directory.resolve("src").resolve(classFile + ".java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, code, StandardCharsets.UTF_8);
        args.add(source.toString());

        for (int i = 0; i < otherSources.length; i += 2) {
            final Path other = directory.resolve("src").resolve(otherSources[i]);
            Files.createDirectories(other.getParent());
            Files.writeString(other, otherSources[i + 1], StandardCharsets.UTF_8);
            args.add(other.toString());
        }

        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = TestJavaCompiler.run(diagnostics, args.toArray(new String[0]));
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);

        final URLClassLoader loader = new URLClassLoader(new URL[] { out.toUri().toURL() }, JdbcCodeGenerationTypeQualificationTest.class.getClassLoader());
        return Class.forName(classFile.replace('/', '.'), false, loader);
    }

    private static String annotationNames(final Class<?> cls, final String field, final boolean typeUse) throws Exception {
        final java.lang.reflect.Field f = cls.getDeclaredField(field);
        java.lang.reflect.AnnotatedType type = f.getAnnotatedType();

        while (typeUse && type instanceof java.lang.reflect.AnnotatedArrayType arrayType) {
            type = arrayType.getAnnotatedGenericComponentType();
        }

        final StringBuilder names = new StringBuilder();

        for (final Annotation annotation : typeUse ? type.getAnnotations() : f.getDeclaredAnnotations()) {
            if (annotation.annotationType().getDeclaringClass() == cls) {
                names.append(annotation.annotationType().getSimpleName());
            }
        }

        return names.toString();
    }

    // ---- Shadowed java.lang names inside a converter's field type ----

    @Test
    void typeArgumentsBoundsAndArrayElementsAreQualifiedWhenShadowed(@TempDir final Path directory) throws Exception {
        final String code = generate(converting("public static class String { }\npublic static class Integer { }", Map.of("id", "java.util.List<String>",
                "createdAt", "java.util.Map<String, Integer[]>", "status", "java.util.Map<? extends String,java.util.List<? super Integer>>")));

        assertTrue(code.contains("private java.util.List<java.lang.String> id;"), code);
        assertTrue(code.contains("private java.util.Map<java.lang.String, java.lang.Integer[]> createdAt;"), code);
        assertTrue(code.contains("private java.util.Map<? extends java.lang.String,java.util.List<? super java.lang.Integer>> status;"), code);

        final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code);
        assertEquals("java.util.List<java.lang.String>", cls.getDeclaredField("id").getGenericType().getTypeName());
        assertEquals("java.util.Map<java.lang.String, java.lang.Integer[]>", cls.getDeclaredField("createdAt").getGenericType().getTypeName());
    }

    @Test
    void aNameAfterATypeAnnotationIsQualifiedAndTheAnnotationIsKept(@TempDir final Path directory) throws Exception {
        final String code = generate(converting("public static class String { }", Map.of("id", "@com.example.A(\"String x.String\") String", "createdAt",
                "java.util.List<@com.example.A String>", "status", "@com.example.A String[]")));

        assertTrue(code.contains("private @com.example.A(\"String x.String\") java.lang.String id;"), code);
        assertTrue(code.contains("private java.util.List<java.lang.@com.example.A String> createdAt;"), code);
        assertTrue(code.contains("private @com.example.A java.lang.String[] status;"), code);

        final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code, ANNOTATION_SOURCE);
        assertEquals(String.class, cls.getDeclaredField("id").getType());
        assertEquals("java.util.List<java.lang.String>", cls.getDeclaredField("createdAt").getGenericType().getTypeName());
        assertEquals(String[].class, cls.getDeclaredField("status").getType());
    }

    @Test
    void alreadyQualifiedNamesAreKept(@TempDir final Path directory) throws Exception {
        final String code = generate(converting("public static class String { }", Map.of("id", "java.util.List<OrderHistory.String>", "createdAt",
                "java.util.List<OrderHistory . String>", "status", "java.util.Map<java.lang.String, OrderHistory.@com.example.A String>")));

        assertTrue(code.contains("private java.util.List<OrderHistory.String> id;"), code);
        assertTrue(code.contains("private java.util.List<OrderHistory . String> createdAt;"), code);
        assertTrue(code.contains("private java.util.Map<java.lang.String, OrderHistory.@com.example.A String> status;"), code);

        final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code, ANNOTATION_SOURCE);
        assertEquals("java.util.List<com.landawn.abacus.jdbc.OrderHistory$String>", cls.getDeclaredField("id").getGenericType().getTypeName());
    }

    @Test
    void simpleNamesInTypeArgumentsAreKeptWhileNotShadowed() {
        final String code = generate(converting("public static class MyString { }", Map.of("id", "java.util.List<String>", "status", "String[]")));

        assertTrue(code.contains("private java.util.List<String> id;"), code);
        assertTrue(code.contains("private String[] status;"), code);
        assertFalse(code.contains("java.lang.String"), code);
    }

    @Test
    void unrecognizedQuotedTypes_keepTheConverterOutputVerbatim() {
        for (final String type : List.of("String \"left\\\".right\"", "String 'a'", "java.util.Map<String, \"unfinished>")) {
            final String code = generate(converting(SHADOW, Map.of("id", type)));
            assertTrue(code.contains("private " + type + " id;"), code);
        }
    }

    @Test
    void aTypeTheScanDoesNotUnderstandIsLeftUnchanged() {
        final String code = generate(converting("public static class String { }", Map.of("id", "@com.example.A(\"x\" String")));

        assertTrue(code.contains("private @com.example.A(\"x\" String id;"), code);
    }

    @Test
    void aConverterSelectsAnImportedShadowingTypeByItsQualifiedName(@TempDir final Path directory) throws Exception {
        final String[] processSource = { "com/acme/Process.java", "package com.acme;\n\npublic class Process {\n}\n" };
        final EntityCodeConfig config = builder(null).classNamesToImport(List.of("com.acme.Process"))
                .fieldTypeConverter((entity, field, column, type) -> "id".equals(field) ? "Process" : "status".equals(field) ? "com.acme.Process" : type)
                .build();

        final String code = generate(config);

        assertTrue(code.contains("import com.acme.Process;"), code);
        assertTrue(code.contains("private java.lang.Process id;"), code);
        assertTrue(code.contains("private com.acme.Process status;"), code);

        final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code, processSource);
        assertEquals(Process.class, cls.getDeclaredField("id").getType());
        assertEquals("com.acme.Process", cls.getDeclaredField("status").getType().getName());
    }

    // ---- Annotations before a qualified field type placed by @Target ----

    @Test
    void aTypeUseOnlyAnnotationFollowsTheQualifier(@TempDir final Path directory) throws Exception {
        final String code = generate(converting("public static class String { }", Map.of("id", "@" + Q + ".TypeUseOnly String", "createdAt",
                "@" + Q + ".TypeUseOnly(\"String x.String\") String", "status", "@" + Q + " . TypeUseOnly String[]")));

        assertTrue(code.contains("private java.lang.@" + Q + ".TypeUseOnly String id;"), code);
        assertTrue(code.contains("private java.lang.@" + Q + ".TypeUseOnly(\"String x.String\") String createdAt;"), code);
        assertTrue(code.contains("private java.lang.@" + Q + " . TypeUseOnly String[] status;"), code);

        final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code);
        assertEquals(String.class, cls.getDeclaredField("id").getType());
        assertTrue(cls.getDeclaredField("id").getAnnotatedType().isAnnotationPresent(TypeUseOnly.class));
        assertEquals("String x.String", cls.getDeclaredField("createdAt").getAnnotatedType().getAnnotation(TypeUseOnly.class).value());
        assertEquals(String[].class, cls.getDeclaredField("status").getType());
    }

    @Tag("integration")
    @Test
    void staticallyImportedMemberAnnotationsKeepTheirTargets(@TempDir final Path directory) throws Exception {
        final EntityCodeConfig config = builder("public static class String { }")
                .classNamesToImport(List.of("static " + Q + ".TypeUseOnly", "static " + Q + ".FieldOnly"))
                .fieldTypeConverter((entity, field, column, type) -> "status".equals(field) ? "@FieldOnly @TypeUseOnly String" : type)
                .build();

        final String code = generate(config);
        assertTrue(code.contains("private @FieldOnly java.lang.@TypeUseOnly String status;"), code);
        final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code);
        assertTrue(cls.getDeclaredField("status").isAnnotationPresent(FieldOnly.class));
        assertTrue(cls.getDeclaredField("status").getAnnotatedType().isAnnotationPresent(TypeUseOnly.class));
    }

    @Tag("integration")
    @Test
    void aStaticImportOfAMemberDoesNotHideTheImportedAnnotationType(@TempDir final Path directory) throws Exception {
        final List<List<String>> importLists = List.of(List.of(Q + ".TypeUseOnly", "static " + Q + ".Checks.TypeUseOnly", Q + ".FieldOnly"),
                List.of("static " + Q + ".Checks.TypeUseOnly", "static " + Q + ".Checks.FieldOnly", Q + ".TypeUseOnly", Q + ".FieldOnly"),
                List.of("static " + Q + ".Checks.TypeUseOnly", "static " + Q + ".TypeUseOnly", "static " + Q + ".FieldOnly"));

        for (int i = 0; i < importLists.size(); i++) {
            final EntityCodeConfig config = builder("public static class String { }").classNamesToImport(importLists.get(i))
                    .fieldTypeConverter((entity, field, column, type) -> "status".equals(field) ? "@FieldOnly @TypeUseOnly String" : type)
                    .build();

            final String code = generate(config);
            assertTrue(code.contains("private @FieldOnly java.lang.@TypeUseOnly String status;"), code);
            final Class<?> cls = compileAndLoad(Files.createDirectories(directory.resolve("imports" + i)), "com/landawn/abacus/jdbc/OrderHistory", code);
            assertTrue(cls.getDeclaredField("status").isAnnotationPresent(FieldOnly.class));
            assertTrue(cls.getDeclaredField("status").getAnnotatedType().isAnnotationPresent(TypeUseOnly.class));
        }
    }

    @Test
    void staticImportsOfMembersOnlyLeaveTheAnnotationUnresolved() {
        final String code = generate(builder("public static class String { }")
                .classNamesToImport(List.of("static " + Q + ".Checks.TypeUseOnly", "static com.nowhere.Other.TypeUseOnly"))
                .fieldTypeConverter((entity, field, column, type) -> "status".equals(field) ? "@TypeUseOnly String" : type)
                .build());
        assertTrue(code.contains("private @TypeUseOnly java.lang.String status;"), code);
    }

    @Test
    void anAnnotationApplicableToFieldsStaysBeforeTheQualifier(@TempDir final Path directory) throws Exception {
        final String code = generate(converting("public static class String { }", Map.of("id", "@" + Q + ".FieldOnly(\"x\") String", "createdAt",
                "@" + Q + ".FieldAndTypeUse String", "status", "@" + Q + ".NoTarget String[]")));

        assertTrue(code.contains("private @" + Q + ".FieldOnly(\"x\") java.lang.String id;"), code);
        assertTrue(code.contains("private @" + Q + ".FieldAndTypeUse java.lang.String createdAt;"), code);
        assertTrue(code.contains("private @" + Q + ".NoTarget java.lang.String[] status;"), code);

        final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code);
        assertEquals("x", cls.getDeclaredField("id").getAnnotation(FieldOnly.class).value());
        assertEquals(String.class, cls.getDeclaredField("createdAt").getType());
        assertTrue(cls.getDeclaredField("createdAt").isAnnotationPresent(FieldAndTypeUse.class));
        assertTrue(cls.getDeclaredField("status").isAnnotationPresent(NoTarget.class));
    }

    @Test
    void severalAnnotationsAreEachPlacedByTheirOwnTarget(@TempDir final Path directory) throws Exception {
        final String code = generate(converting("public static class String { }",
                Map.of("id", "@" + Q + ".TypeUseOnly(\"a\") @" + Q + ".FieldOnly @" + Q + ".FieldAndTypeUse String", "createdAt",
                        "@" + Q + ".FieldOnly@" + Q + ".TypeUseOnly String", "status", "@" + Q + ".TypeUseOnly@" + Q + ".FieldOnly(\"f\")String")));

        assertTrue(code.contains("private @" + Q + ".FieldOnly @" + Q + ".FieldAndTypeUse java.lang.@" + Q + ".TypeUseOnly(\"a\") String id;"), code);
        assertTrue(code.contains("private @" + Q + ".FieldOnly java.lang.@" + Q + ".TypeUseOnly String createdAt;"), code);
        assertTrue(code.contains("private @" + Q + ".FieldOnly(\"f\")java.lang.@" + Q + ".TypeUseOnly String status;"), code);

        final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code);

        for (final String field : List.of("id", "createdAt", "status")) {
            assertEquals(String.class, cls.getDeclaredField(field).getType());
            assertTrue(cls.getDeclaredField(field).isAnnotationPresent(FieldOnly.class), field);
            assertTrue(cls.getDeclaredField(field).getAnnotatedType().isAnnotationPresent(TypeUseOnly.class), field);
        }
    }

    @Test
    void aSimpleAnnotationNameIsResolvedThroughARequestedImport(@TempDir final Path directory) throws Exception {
        final String[] stringSource = { "com/acme/String.java", "package com.acme;\n\npublic class String {\n}\n" };
        final EntityCodeConfig config = builder(null).classNamesToImport(List.of("com.acme.String", Q + ".TypeUseOnly", Q))
                .fieldTypeConverter((entity, field, column, type) -> "id".equals(field) ? "@TypeUseOnly String"
                        : "status".equals(field) ? "@JdbcCodeGenerationTypeQualificationTest.TypeUseOnly(\"s\") String" : type)
                .build();

        final String code = generate(config);

        assertTrue(code.contains("private java.lang.@TypeUseOnly String id;"), code);
        assertTrue(code.contains("private java.lang.@JdbcCodeGenerationTypeQualificationTest.TypeUseOnly(\"s\") String status;"), code);

        final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code, stringSource);
        assertEquals(String.class, cls.getDeclaredField("id").getType());
        assertEquals("s", cls.getDeclaredField("status").getAnnotatedType().getAnnotation(TypeUseOnly.class).value());
    }

    @Test
    void deniedContextClassLoaderLeavesTheAnnotationBeforeTheQualifiedType() throws Exception {
        final EntityCodeConfig config = converting(SHADOW, Map.of("id", "@" + Q + ".TypeUseOnly String"));
        try (var executor = Executors.newSingleThreadExecutor(task -> new Thread(task) {
            @Override
            public ClassLoader getContextClassLoader() {
                throw new SecurityException("context class loader is unavailable");
            }
        })) {
            final String source = executor.submit(() -> generate(config)).get(10, TimeUnit.SECONDS);
            assertTrue(source.contains("private @" + Q + ".TypeUseOnly java.lang.String id;"), source);
        }
    }

    @Test
    void nullContextLoaderUsesTheGeneratorsLoaderToResolveMultipleTypeAnnotations() throws Exception {
        final Thread current = Thread.currentThread();
        final ClassLoader original = current.getContextClassLoader();
        final String annotations = "@" + Q + ".ParameterOrType @" + Q + ".TypeUseOnly";
        try {
            current.setContextClassLoader(null);
            final String source = generate(converting(SHADOW, Map.of("status", annotations + " String")));
            assertTrue(source.contains("private java.lang." + annotations + " String status;"), source);
        } finally {
            current.setContextClassLoader(original);
        }
    }

    @Test
    void anUnresolvableAnnotationStaysBeforeTheQualifier() {
        final String body = "public static class String { }\n@Target(java.lang.annotation.ElementType.TYPE_USE)\npublic @interface TypeUseOnly { }";

        String code = generate(builder(body).classNamesToImport(List.of(Q + ".TypeUseOnly", "java.lang.annotation.*"))
                .fieldTypeConverter((entity, field, column, type) -> "id".equals(field) ? "@com.nowhere.Missing(1) String"
                        : "createdAt".equals(field) ? "@TypeUseOnly String" : "status".equals(field) ? "@OrderHistory.TypeUseOnly String" : type)
                .build());

        assertTrue(code.contains("private @com.nowhere.Missing(1) java.lang.String id;"), code);
        assertTrue(code.contains("private @TypeUseOnly java.lang.String createdAt;"), code);
        assertTrue(code.contains("private @OrderHistory.TypeUseOnly java.lang.String status;"), code);

        code = generate(builder("public static class String { }").classNamesToImport(List.of(Q + ".TypeUseOnly", "com.other.TypeUseOnly", "com.other.*"))
                .fieldTypeConverter((entity, field, column, type) -> "id".equals(field) ? "@TypeUseOnly String"
                        : "createdAt".equals(field) ? "@FieldOnly String" : "status".equals(field) ? "@java.lang.String String" : type)
                .build());

        assertTrue(code.contains("private @TypeUseOnly java.lang.String id;"), code);
        assertTrue(code.contains("private @FieldOnly java.lang.String createdAt;"), code);
        assertTrue(code.contains("private @java.lang.String java.lang.String status;"), code);
    }

    // ---- Body-declared annotations: @Target parsed from body source ----

    @Test
    void aBodyDeclaredTypeUseOnlyAnnotationFollowsTheQualifier(@TempDir final Path directory) throws Exception {
        final String body = SHADOW + "@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE)\n" + RUNTIME
                + "public @interface A { java.lang.String value() default \"\"; }";
        final String code = generate(
                converting(body, Map.of("id", "@A String", "createdAt", "@A(\"String x.String\") String[]", "status", "@OrderHistory . A String")));

        assertTrue(code.contains("private java.lang.@A String id;"), code);
        assertTrue(code.contains("private java.lang.@A(\"String x.String\") String[] createdAt;"), code);
        assertTrue(code.contains("private java.lang.@OrderHistory . A String status;"), code);

        final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code);
        assertEquals(String.class, cls.getDeclaredField("id").getType());
        assertEquals(String[].class, cls.getDeclaredField("createdAt").getType());

        for (final String field : List.of("id", "createdAt", "status")) {
            assertEquals("A", annotationNames(cls, field, true));
            assertEquals("", annotationNames(cls, field, false));
        }
    }

    @Test
    void theTargetOfABodyDeclaredAnnotationIsReadInItsUsualForms(@TempDir final Path directory) throws Exception {
        final String body = SHADOW + "@Target({ ElementType.TYPE_USE, ElementType . TYPE_PARAMETER, })\n" + RUNTIME + "public @interface A { }\n"
                + "@Deprecated " + RUNTIME + "@java . lang . annotation . Target ( value = /* only */ TYPE_USE ) static @ interface B { }\n"
                + "@Target(value = { java.lang.annotation.ElementType.TYPE_USE, TYPE_PARAMETER })\n" + RUNTIME + "@interface C\n{ }";
        final String code = generate(builder(body)
                .classNamesToImport(List.of("java.lang.annotation.Target", " java.lang.annotation.ElementType ",
                        "static java.lang.annotation.ElementType.TYPE_USE", "static  java.lang.annotation.ElementType.*"))
                .fieldTypeConverter((entity, field, column, type) -> "id".equals(field) ? "@A String" : "createdAt".equals(field) ? "@B String" : "@C String")
                .build());

        assertTrue(code.contains("private java.lang.@A String id;"), code);
        assertTrue(code.contains("private java.lang.@B String createdAt;"), code);
        assertTrue(code.contains("private java.lang.@C String status;"), code);

        final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code);
        assertEquals("A", annotationNames(cls, "id", true));
        assertEquals("B", annotationNames(cls, "createdAt", true));
        assertEquals("C", annotationNames(cls, "status", true));
    }

    @Test
    void aBodyDeclaredAnnotationApplicableToFieldsStaysBeforeTheQualifier(@TempDir final Path directory) throws Exception {
        final String body = SHADOW + "@java.lang.annotation.Target({ java.lang.annotation.ElementType.FIELD, java.lang.annotation.ElementType.TYPE_USE })\n"
                + RUNTIME + "public @interface A { }\n@java.lang.annotation.Target(java.lang.annotation.ElementType.FIELD)\n" + RUNTIME
                + "public @interface B { }\n" + RUNTIME + "public @interface C { }";
        final String code = generate(converting(body, Map.of("id", "@A String", "createdAt", "@OrderHistory.B String", "status", "@C String[]")));

        assertTrue(code.contains("private @A java.lang.String id;"), code);
        assertTrue(code.contains("private @OrderHistory.B java.lang.String createdAt;"), code);
        assertTrue(code.contains("private @C java.lang.String[] status;"), code);

        final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code);
        assertEquals("A", annotationNames(cls, "id", false));
        assertEquals("B", annotationNames(cls, "createdAt", false));
        assertEquals("C", annotationNames(cls, "status", false));
        assertEquals(String[].class, cls.getDeclaredField("status").getType());
    }

    @Test
    void aBodyDeclaredAnnotationThatIsNotUnderstoodStaysBeforeTheQualifier() {
        final String typeUse = "java.lang.annotation.ElementType.TYPE_USE";
        final List<String> imports = List.of("java.lang.annotation.Target", "java.lang.annotation.ElementType",
                "static java.lang.annotation.ElementType.TYPE_USE");

        for (final String declaration : List.of("@interface Target { java.lang.String[] value(); }\n@Target(\"x\") @interface A { }",
                "enum ElementType { TYPE_USE }\n@interface Target { ElementType value(); }\n@Target(ElementType.TYPE_USE) @interface A { }",
                "@java.lang.annotation.Target(ElementType.TYPE_USE) @interface A { }\nenum ElementType { TYPE_USE }",
                "@java.lang.annotation.Target(Constants.TARGET) @interface A { }", "@java.lang.annotation.Target({ " + typeUse + ", OTHER }) @interface A { }",
                "@java.lang.annotation.Target(value = " + typeUse + ", extra = 1) @interface A { }", "@java.lang.annotation.Target({ }) @interface A { }",
                "@java.lang.annotation.Target((" + typeUse + ")) @interface A { }", "@java.lang.annotation.Target @interface A { }",
                "@java.lang.annotation.Target(" + typeUse + ".x) @interface A { }", "@annotation.Target(" + typeUse + ") @interface A { }",
                "@java.lang.annotation.Target(" + typeUse + ") @Target(" + typeUse + ") @interface A { }",
                "@java.lang.annotation.Target(" + typeUse + ") @SuppressWarnings(\"x\" @interface A { }",
                "@java.lang.annotation.Target(" + typeUse + ") sealed @interface A { }",
                "@java.lang.annotation.Target(value = {" + typeUse + "}, extra = true) @interface A { }",
                "@java.lang.annotation.Target({" + typeUse + ") @interface A { }", "@java.lang.annotation.Target(" + typeUse + ") @ @interface A { }",
                "@java.lang.annotation.Target(" + typeUse + ") @interface A { }\nstatic class A { }",
                "static class Outer { @java.lang.annotation.Target(" + typeUse + ") @interface A { } }")) {
            final String code = generate(builder(SHADOW + declaration).classNamesToImport(imports)
                    .fieldTypeConverter((entity, field, column, type) -> "id".equals(field) ? "@A String"
                            : "createdAt".equals(field) ? "@OrderHistory.A String" : "@OrderHistory.Outer.A String")
                    .build());

            assertTrue(code.contains("private @A java.lang.String id;"), code);
            assertTrue(code.contains("private @OrderHistory.A java.lang.String createdAt;"), code);
            assertTrue(code.contains("private @OrderHistory.Outer.A java.lang.String status;"), code);
        }

        for (final List<String> otherImports : List.of(List.<String> of(), List.of("java.lang.annotation.*", "static com.acme.Constants.*"),
                List.of("java.lang.annotation.Target", "com.acme.Target", "java.lang.annotation.ElementType", "com.acme.ElementType",
                        "static java.lang.annotation.ElementType.TYPE_USE", "static com.acme.Constants.TYPE_USE"))) {
            final String body = SHADOW + "@Target(" + typeUse + ") @interface A { }\n@java.lang.annotation.Target(ElementType.TYPE_USE) @interface B { }\n"
                    + "@java.lang.annotation.Target(TYPE_USE) @interface C { }";
            final String code = generate(builder(body).classNamesToImport(otherImports)
                    .fieldTypeConverter(
                            (entity, field, column, type) -> "id".equals(field) ? "@A String" : "createdAt".equals(field) ? "@B String" : "@C String")
                    .build());

            assertTrue(code.contains("private @A java.lang.String id;"), code);
            assertTrue(code.contains("private @B java.lang.String createdAt;"), code);
            assertTrue(code.contains("private @C java.lang.String status;"), code);
        }

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> generate(builder(SHADOW + "static class java { }\n@java.lang.annotation.Target(" + typeUse + ") @interface A { }")
                        .fieldTypeConverter((entity, field, column, type) -> "@A String")
                        .build()));
        assertTrue(failure.getMessage().contains("Additional member type 'java' in entity class 'OrderHistory' obscures top-level package 'java'"),
                failure.getMessage());
    }

    @Test
    void aQualifyingNameKeepsItsAnnotationsAndAQualifiedResultIsKept(@TempDir final Path directory) throws Exception {
        final String code = generate(
                converting("public static class String { }\npublic static class Character { }", Map.of("id", "@" + Q + ".TypeUseOnly Character.UnicodeScript",
                        "createdAt", "java.lang.@" + Q + ".TypeUseOnly String", "status", "java.lang.Character.@" + Q + ".TypeUseOnly UnicodeScript")));

        assertTrue(code.contains("private @" + Q + ".TypeUseOnly java.lang.Character.UnicodeScript id;"), code);
        assertTrue(code.contains("private java.lang.@" + Q + ".TypeUseOnly String createdAt;"), code);
        assertTrue(code.contains("private java.lang.Character.@" + Q + ".TypeUseOnly UnicodeScript status;"), code);

        final String compilable = generate(converting("public static class String { }\npublic static class Character { }",
                Map.of("createdAt", "java.lang.@" + Q + ".TypeUseOnly String", "status", "java.lang.Character.@" + Q + ".TypeUseOnly UnicodeScript")));
        final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", compilable);
        assertEquals(Character.UnicodeScript.class, cls.getDeclaredField("status").getType());
    }

    @Test
    void aQualifiedResultWithAnAnnotationTheGeneratorCannotLoadIsEmittedAsReturned(@TempDir final Path directory) throws Exception {
        assertThrows(ClassNotFoundException.class, () -> Class.forName("com.example.tu.TU"));

        final Map<String, String> fieldTypes = Map.of("id", "java.lang.@TU String", "createdAt", "java.lang. @com.example.tu.TU String", "status",
                "java.lang.@TU String[]");
        final List<EntityCodeConfig> configs = List.of(converting("public static class String { }", fieldTypes), converting(null, fieldTypes),
                converting(null, fieldTypes));
        configs.get(0).setClassNamesToImport(List.of("com.example.tu.TU"));
        configs.get(1).setClassNamesToImport(List.of("com.example.tu.TU", "com.example.String"));
        configs.get(2).setClassNamesToImport(List.of("com.example.tu.TU"));

        for (int i = 0; i < configs.size(); i++) {
            final String code = generate(configs.get(i));

            assertTrue(code.contains("    private java.lang.@TU String id;"), code);
            assertTrue(code.contains("    private java.lang. @com.example.tu.TU String createdAt;"), code);
            assertTrue(code.contains("    private java.lang.@TU String[] status;"), code);

            final Class<?> cls = compileAndLoad(directory.resolve("case" + i), "com/landawn/abacus/jdbc/OrderHistory", code, UNLOADABLE_TYPE_USE_SOURCE[0],
                    UNLOADABLE_TYPE_USE_SOURCE[1], "com/example/String.java", "package com.example;\n\npublic class String {\n}\n");
            assertEquals(String.class, cls.getDeclaredField("id").getType());
            assertEquals(String.class, cls.getDeclaredField("createdAt").getType());
            assertEquals(String[].class, cls.getDeclaredField("status").getType());
        }

        final String code = generate(converting("public static class String { }\npublic static class Object { }",
                Map.of("id", "java.lang. String", "createdAt", "java.lang./* text */String", "status", "java.util.List<java.lang.@TU Object>")));

        assertTrue(code.contains("    private java.lang. String id;"), code);
        assertTrue(code.contains("    private java.lang./* text */String createdAt;"), code);
        assertTrue(code.contains("    private java.util.List<java.lang.@TU Object> status;"), code);
    }

    @Test
    void theJavaLangPrefixOfAPlainNameIsStillRemoved() {
        final Map<String, String> fieldTypes = Map.of("id", "java.lang.Integer[]", "createdAt", "java.lang.Thread.State", "status", "java.lang.String");

        String code = generate(converting(null, fieldTypes));

        assertTrue(code.contains("    private Integer[] id;"), code);
        assertTrue(code.contains("    private Thread.State createdAt;"), code);
        assertTrue(code.contains("    private String status;"), code);

        code = generate(converting("public static class String { }\npublic static class Thread { }", fieldTypes));

        assertTrue(code.contains("    private Integer[] id;"), code);
        assertTrue(code.contains("    private java.lang.Thread.State createdAt;"), code);
        assertTrue(code.contains("    private java.lang.String status;"), code);

        code = generate(converting(null, Map.of("id", "java.lang.annotation.ElementType", "status", "java.lang.reflect.Type[]")));

        assertTrue(code.contains("    private java.lang.annotation.ElementType id;"), code);
        assertTrue(code.contains("    private java.lang.reflect.Type[] status;"), code);
    }

    // ---- Type annotations after '.' & obscured package checks ----

    @Test
    void aSegmentAfterATypeAnnotationFollowingTheDotIsNotALeadingSegment(@TempDir final Path directory) throws Exception {
        final String body = "private org.acme.@com.example.A user.Inner inner;\nprivate org.acme.@com.example.A(\"v\") user.Inner other;\n"
                + "private java.util.List<org.acme . @com.example.A user.Inner> inners;";

        final String code = generateUser(body);

        assertTrue(code.contains("private org.acme.@com.example.A user.Inner inner;"), code);
        assertTrue(code.contains("private org.acme.@com.example.A(\"v\") user.Inner other;"), code);

        final Class<?> cls = compileAndLoad(directory, "user", code, ANNOTATION_SOURCE[0], ANNOTATION_SOURCE[1], "org/acme/user.java",
                "package org.acme;\n\npublic class user {\n    public class Inner {\n    }\n}\n");
        assertEquals("org.acme.user$Inner", cls.getDeclaredField("inner").getType().getName());
    }

    @Test
    void incompleteQualifiedTypesCannotHideAConflictingPackageName() {
        for (final String type : List.of("user.", "user.@", "user.@@Bad String", "user. @Marker", "user. /* unknown */ 123")) {
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .className("user")
                    .fieldTypeConverter((entity, field, column, original) -> "id".equals(field) ? type : original)
                    .build();

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(config), type);
            assertTrue(failure.getMessage().contains("Generated class name 'user' obscures the package"), failure::getMessage);
        }
    }

    @Test
    void aLeadingSegmentAfterATypeAnnotationIsStillChecked() {
        for (final String body : List.of("private @com.example.A user.acme.Money money;", "private @com.example.A(\"v\") user.acme.Money money;",
                "private java.util.List<@com.example.A user.acme.Money> money;", "private java.util.Map<org.acme.@com.example.A Key, user.acme.Money> money;",
                "private java.util.List<@user.acme.A String> money;", "private java.util.List<@user.acme.A(1) String> money;")) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateUser(body), body);

            assertTrue(failure.getMessage().contains("Generated class name 'user' obscures the package of type")
                    && failure.getMessage().contains("used by additional field 'money'"), failure.getMessage());
        }

        for (final String body : List.of("private @user.acme.A String money;", "@user.acme.A private String money;",
                "private @user.acme.A(1) static String money;", "@user . acme.A\nprivate final String money = \"\";", "@user.acme.A String money;",
                "@Deprecated @user.acme.A protected String money, other;")) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateUser(body), body);

            assertTrue(failure.getMessage().contains("Generated class name 'user' obscures the package of annotation 'user.acme.A'")
                    && failure.getMessage().contains("used by additional field 'money'"), failure.getMessage());
        }

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history",
                resultSet,
                EntityCodeConfig.builder().className("com").additionalClassBodySource("private @com.landawn.abacus.annotation.ReadOnly String note;").build()));
        assertTrue(failure.getMessage().contains("Generated class name 'com' obscures the package of annotation 'com.landawn.abacus.annotation.ReadOnly'")
                && failure.getMessage().contains("used by additional field 'note'"), failure.getMessage());
    }

    @Test
    void anAnnotationClassWithMalformedAnnotationsIsNotResolved(@TempDir final Path directory) throws Exception {
        final String markerName = "Z" + "z".repeat(22) + "A";
        final byte[] markerDescriptor = ("Ltu/" + markerName + ";").getBytes(StandardCharsets.UTF_8);
        final byte[] targetDescriptor = "Ljava/lang/annotation/Target;".getBytes(StandardCharsets.UTF_8);
        assertEquals(targetDescriptor.length, markerDescriptor.length);

        final Path src = directory.resolve("src/tu");
        final Path out = directory.resolve("out");
        Files.createDirectories(src);
        Files.createDirectories(out);
        final Path marker = src.resolve(markerName + ".java");
        final Path dup = src.resolve("Dup.java");
        Files.writeString(marker,
                "package tu;\n\n@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)\npublic @interface " + markerName + " {\n}\n",
                StandardCharsets.UTF_8);
        Files.writeString(dup,
                "package tu;\n\n@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE)\n@" + markerName + "\npublic @interface Dup {\n}\n",
                StandardCharsets.UTF_8);

        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        assertEquals(0, TestJavaCompiler.run(diagnostics, "-proc:none", "-d", out.toString(), marker.toString(), dup.toString()),
                () -> diagnostics.toString(StandardCharsets.UTF_8));

        final Path dupClass = out.resolve("tu/Dup.class");
        final byte[] bytes = Files.readAllBytes(dupClass);
        int patched = 0;

        for (int i = 0; i + markerDescriptor.length <= bytes.length; i++) {
            if (Arrays.equals(bytes, i, i + markerDescriptor.length, markerDescriptor, 0, markerDescriptor.length)) {
                System.arraycopy(targetDescriptor, 0, bytes, i, targetDescriptor.length);
                patched++;
            }
        }

        assertEquals(1, patched);
        Files.write(dupClass, bytes);

        final Thread thread = Thread.currentThread();
        final ClassLoader contextClassLoader = thread.getContextClassLoader();

        try (URLClassLoader loader = new URLClassLoader(new URL[] { out.toUri().toURL() }, JdbcCodeGenerationTypeQualificationTest.class.getClassLoader())) {
            final Class<?> dupAnnotation = Class.forName("tu.Dup", false, loader);
            assertThrows(AnnotationFormatError.class, () -> dupAnnotation.getAnnotation(Target.class));

            thread.setContextClassLoader(loader);
            final String code = generate(builder("public static class String { }").classNamesToImport(List.of("tu.Dup"))
                    .fieldTypeConverter((entity, field, column, type) -> "status".equals(field) ? "@Dup String" : type)
                    .build());

            assertTrue(code.contains("    private @Dup java.lang.String status;"), code);
        } finally {
            thread.setContextClassLoader(contextClassLoader);
        }
    }

    @Test
    void aFieldAnnotationQualifiedByTheClassNamingAMemberTypeIsAccepted(@TempDir final Path directory) throws Exception {
        final String body = "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public @interface Note { String value(); }\n"
                + "public static final String MAX = \"m\";\n@user.Note(user.MAX) private String note;\nprivate @com.example.A String other;";
        final String code = generateUser(body);

        assertTrue(code.contains(body), code);

        final Class<?> cls = compileAndLoad(directory, "user", code, ANNOTATION_SOURCE);
        assertEquals(List.of("user$Note"), List.of(cls.getDeclaredField("note").getAnnotations()[0].annotationType().getName()));
    }

    @Test
    void malformedAnnotationDoesNotExposePackageNamesInsideTextBlocks() throws Exception {
        final var check = JdbcCodeGenerationUtil.class.getDeclaredMethod("obscuresLeadingPackageSegment", String.class, String.class);
        check.setAccessible(true);
        final String malformed = "@A(\"\"\"\n \" java.lang.String\n \"\"\"";
        assertFalse((boolean) check.invoke(null, "java", malformed));
        assertTrue((boolean) check.invoke(null, "java", malformed + " java.lang.String"));
        assertFalse((boolean) check.invoke(null, "java", "@A(\"\"\"\n \" java.lang.String\\"));
    }

    // ---- Ignorable characters in converter result & loadable annotations ----

    @Test
    void namesSpelledWithAnIgnorableCharacterAreReadAsJavacReadsThem(@TempDir final Path directory) throws Exception {
        final String anno = "An" + ZWSP + "no";
        final String string = "Str" + ZWSP + "ing";
        final String body = SHADOW + "@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE)\n" + RUNTIME + "public @interface " + anno
                + " { }";
        final String code = generate(converting(body, Map.of("id", "@" + anno + " String", "createdAt", "@Order" + ZWSP + "History." + anno + " " + string,
                "status", "java.util.List<" + string + ">")));

        assertTrue(code.contains("private java.lang.@" + anno + " String id;"), code);
        assertTrue(code.contains("private java.lang.@Order" + ZWSP + "History." + anno + " " + string + " createdAt;"), code);
        assertTrue(code.contains("private java.util.List<java.lang." + string + "> status;"), code);

        final Class<?> cls = compileAndLoad(directory.resolve("ok"), "com/landawn/abacus/jdbc/OrderHistory", code);
        assertEquals(String.class, cls.getDeclaredField("id").getType());
        assertEquals(String.class, cls.getDeclaredField("createdAt").getType());
        assertEquals("java.util.List<java.lang.String>", cls.getDeclaredField("status").getGenericType().getTypeName());
        assertEquals("Anno", annotationNames(cls, "id", true));
        assertEquals("Anno", annotationNames(cls, "createdAt", true));

        final String misplaced = code.replace("java.lang.@" + anno + " String id;", "@" + anno + " java.lang.String id;");
        assertFalse(misplaced.equals(code));
        final AssertionError failure = assertThrows(AssertionError.class,
                () -> compileAndLoad(directory.resolve("misplaced"), "com/landawn/abacus/jdbc/OrderHistory", misplaced));
        assertTrue(failure.getMessage().contains("error:"), failure.getMessage());

        final Class<?> shadowed = compileAndLoad(directory.resolve("shadowed"), "com/landawn/abacus/jdbc/OrderHistory",
                code.replace("List<java.lang." + string + ">", "List<" + string + ">"));
        assertEquals("java.util.List<com.landawn.abacus.jdbc.OrderHistory$String>", shadowed.getDeclaredField("status").getGenericType().getTypeName());
    }

    @Test
    void aLoadableAnnotationSpelledWithAnIgnorableCharacterIsResolved(@TempDir final Path directory) throws Exception {
        final String typeUseOnly = "TypeUse" + ZWSP + "Only";
        final String[] stringSource = { "com/acme/String.java", "package com.acme;\n\npublic class String {\n}\n" };
        final EntityCodeConfig config = builder(null).classNamesToImport(List.of("com.acme.String", Q + "." + typeUseOnly))
                .fieldTypeConverter((entity, field, column, type) -> "id".equals(field) ? "@" + typeUseOnly + " String"
                        : "status".equals(field) ? "@" + Q + "." + typeUseOnly + "(\"s\") String" : type)
                .build();

        final String code = generate(config);

        assertTrue(code.contains("private java.lang.@" + typeUseOnly + " String id;"), code);
        assertTrue(code.contains("private java.lang.@" + Q + "." + typeUseOnly + "(\"s\") String status;"), code);

        final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code, stringSource);
        assertEquals(String.class, cls.getDeclaredField("id").getType());
        assertTrue(cls.getDeclaredField("id").getAnnotatedType().isAnnotationPresent(TypeUseOnly.class));
        assertEquals("s", cls.getDeclaredField("status").getAnnotatedType().getAnnotation(TypeUseOnly.class).value());
    }

    // ---- Entity names of control characters only ----

    @Test
    void anEntityNameOfControlCharactersOnlyIsRejected() throws SQLException {
        final String controlOnly = String.valueOf((char) 1);
        final String controlAndSpace = " " + (char) 1 + (char) 0 + "\t";
        final EntityCodeConfig config = EntityCodeConfig.builder().className("OrderHistory").build();

        for (final String name : List.of(controlOnly, controlAndSpace)) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass(name, resultSet, config));
            assertTrue(failure.getMessage().contains("entityName"), failure.getMessage());

            failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, name, "select * from order_history", config));
            assertTrue(failure.getMessage().contains("entityName"), failure.getMessage());

            failure = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(name, null, config));
            assertTrue(failure.getMessage().contains("entityName"), failure.getMessage());

            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(connection, name, config));
        }

        org.mockito.Mockito.verify(connection, org.mockito.Mockito.never()).prepareStatement(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void outerControlCharactersAroundANameAreStillRemoved() {
        final String code = JdbcCodeGenerationUtil.generateEntityClass((char) 1 + "order_history" + (char) 0, resultSet,
                EntityCodeConfig.builder().className("OrderHistory").build());

        assertTrue(code.contains("@Table(name = \"order_history\")") || code.contains("@Table(\"order_history\")"), code);
    }

    @Test
    void delAndTheC1ControlsCountAsControlCharacters() throws SQLException {
        final EntityCodeConfig config = EntityCodeConfig.builder().className("OrderHistory").build();

        for (final String name : List.of(String.valueOf((char) 0x7F), String.valueOf((char) 0x85), " " + (char) 0x9F + " ", (char) 0x80 + "\t" + (char) 0x7F)) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass(name, resultSet, config));
            assertTrue(failure.getMessage().contains("entityName"), failure.getMessage());

            failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, name, "select * from order_history", config));
            assertTrue(failure.getMessage().contains("entityName"), failure.getMessage());
        }

        org.mockito.Mockito.verify(connection, org.mockito.Mockito.never()).prepareStatement(org.mockito.ArgumentMatchers.anyString());

        for (final EntityCodeConfig withOrWithoutClassName : new EntityCodeConfig[] { config, EntityCodeConfig.builder().build() }) {
            final String code = JdbcCodeGenerationUtil.generateEntityClass((char) 0x7F + "order_history" + (char) 0x85 + " " + (char) 0x9F, resultSet,
                    withOrWithoutClassName);

            assertTrue(code.contains("@Table(name = \"order_history\")\npublic class OrderHistory {"), code);
        }
    }

    // ---- Shadowed java.lang field types & property-name constants ----

    @Nested
    class ShadowedJavaLangTypes {

        @ParameterizedTest
        @ValueSource(strings = { "public static class String { }", "enum String { A }", "private int other; interface String { }" })
        void aStringFieldKeepsItsTypeWhenTheBodyDeclaresAStringType(final String body, @TempDir final Path directory) throws Exception {
            final String code = generate(builder(body).build());

            assertTrue(code.contains("private java.lang.String status;"), code);
            assertEquals(String.class, compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code).getDeclaredField("status").getType());
        }

        @Test
        void aStringFieldKeepsItsTypeWhenAnotherStringTypeIsImported(@TempDir final Path directory) throws Exception {
            final String code = generate(builder(null).classNamesToImport(List.of("com.example.String")).generateBuilder(true).build());

            assertTrue(code.contains("import com.example.String;"), code);
            assertTrue(code.contains("private java.lang.String status;"), code);
            assertEquals(String.class, compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code, "com/example/String.java",
                    "package com.example;\n\npublic class String {\n}\n").getDeclaredField("status").getType());
        }

        @Test
        void boxedArrayAndNestedJavaLangTypesAreQualifiedWhenShadowed(@TempDir final Path directory) throws Exception {
            final String body = "public static class Long { }\npublic static class Integer { }\npublic static class String { }\npublic static class Character { }";
            final EntityCodeConfig config = builder(body).useBoxedTypes(true)
                    .customFieldMappings(List.of(new FieldMapping("created_at", "count", Integer.class), new FieldMapping("status", "tags", String[].class)))
                    .build();

            String code = generate(config);

            assertTrue(code.contains("private java.lang.Long id;"), code);
            assertTrue(code.contains("private java.lang.Integer count;"), code);
            assertTrue(code.contains("private java.lang.String[] tags;"), code);

            final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code);
            assertEquals(Long.class, cls.getDeclaredField("id").getType());
            assertEquals(Integer.class, cls.getDeclaredField("count").getType());
            assertEquals(String[].class, cls.getDeclaredField("tags").getType());

            config.setCustomFieldMappings(List.of(new FieldMapping("status", "script", Character.UnicodeScript.class)));
            code = generate(config);
            assertTrue(code.contains("private java.lang.Character.UnicodeScript script;"), code);
        }

        @Test
        void aConverterResultIsQualifiedWhenShadowed(@TempDir final Path directory) throws Exception {
            final EntityCodeConfig config = builder("public static class String { }")
                    .fieldTypeConverter(
                            (entity, field, column, type) -> "id".equals(field) ? "java.lang.String" : "status".equals(field) ? "OrderHistory.String" : type)
                    .build();

            final String code = generate(config);

            assertTrue(code.contains("private java.lang.String id;"), code);
            assertTrue(code.contains("private OrderHistory.String status;"), code);

            final Class<?> cls = compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code);
            assertEquals(String.class, cls.getDeclaredField("id").getType());
            assertEquals("com.landawn.abacus.jdbc.OrderHistory$String", cls.getDeclaredField("status").getType().getName());
        }

        @Test
        void thePropertyNameConstantsAreQualifiedWhenStringIsShadowed(@TempDir final Path directory) throws Exception {
            final String code = generate(builder("public static class String { }").generatePropNameTable(true).build());

            assertTrue(code.contains("java.lang.String status = \"status\";"), code);
            compileAndLoad(directory, "com/landawn/abacus/jdbc/OrderHistory", code);
        }

        @Test
        void simpleNamesAreKeptWhileNotShadowed() {
            for (final List<String> imports : List.of(List.of("java.lang.String"), List.of(" java.lang.String "), List.of("com.example.MyString"),
                    List.of("com.example.*"), List.of("java.util.Map.Entry"))) {
                final String code = generate(
                        builder("public static class MyString { }\npublic static class Nested { public static class String { } }").classNamesToImport(imports)
                                .generatePropNameTable(true)
                                .build());

                assertTrue(code.contains("private String status;"), code);
                assertTrue(code.contains("        String status = \"status\";"), code);
                assertFalse(code.contains("private java.lang.String") || code.contains("java.lang.String status ="), code);
            }
        }
    }

    // ---- Nested member types & inheritance ----

    @Nested
    class NestedMemberTypes {

        private String generateNested(final String statusType, final String body) {
            return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .fieldTypeConverter((entity, field, column, type) -> "status".equals(column) ? statusType : type)
                            .additionalClassBodySource(body)
                            .build());
        }

        private void assertCompilesField(final String className, final String type, final String code, final Path directory) throws IOException {
            assertTrue(code.contains("private " + type + " status;"), code);
            assertCompilesWithLombok(directory, className, code);
        }

        @ParameterizedTest
        @ValueSource(strings = { "address.Kind", "address . Kind[]", "java.util.List<address.Kind>" })
        void aTypeNestedInAMemberTypeIsAccepted(final String type, @TempDir final Path directory) throws IOException {
            assertCompilesField("OrderHistory", type,
                    generateNested(type, "public static class address {\n    private int no;\n\n    public enum Kind { A }\n}"), directory);
        }

        @ParameterizedTest
        @ValueSource(strings = { "address.Kind.Code", "java.util.Map<address.Kind, address . /* c */ Kind . Code[]>", "address.Geo.Point.Axis", "address.Geo" })
        void aTypeNestedMoreDeeplyIsAccepted(final String type, @TempDir final Path directory) throws IOException {
            assertCompilesField("OrderHistory", type, generateNested(type, """
                    public static class address {
                        public enum Kind {
                            A { @Override public String toString() { return "Code {"; } }, B;

                            public interface Code { }
                        }

                        public record Geo(int x) {
                            public static class Point { public enum Axis { X } }
                        }
                    }"""), directory);
        }

        @Test
        void inheritedMembersAreValidAtAnyDepth(@TempDir final Path directory) throws IOException {
            final String type = "java.util.Map<address.Kind.Code, address.Kind.Value.Tag>";
            assertCompilesField("OrderHistory", type, generateNested(type, """
                    public static class Base<T> { public enum Code { A } }
                    public interface Flags { class Value { public enum Tag { X } } }
                    public static class address {
                        static class Parent extends Base<String> { }
                        public static class Kind extends Parent implements Flags { }
                    }"""), directory);
        }

        @Test
        void inheritedPublicTypesOfCompiledBasesAreAccepted(@TempDir final Path directory) throws IOException {
            final String type = "address.Kind.State";
            assertCompilesField("OrderHistory", type, generateNested(type, "public static class address { public static class Kind extends Thread { } }"),
                    directory);
        }

        @Test
        void compiledSuperinterfacesSupplyMemberTypes(@TempDir final Path directory) throws IOException {
            final String type = "address.Kind.Entry<String, String>";
            assertCompilesField("OrderHistory", type, generateNested(type, """
                    public static class address {
                        public interface Kind extends java.util.SortedMap<String, String> { }
                    }"""), directory);
        }

        @Test
        void baseQualifiedByAJavaLangType_suppliesItsMemberTypes(@TempDir final Path directory) throws IOException {
            // "System.Logger" is no fully qualified name: System is the java.lang type, and its member Logger declares Level.
            final String type = "address.Level";
            assertCompilesField("OrderHistory", type, generateNested(type, "public interface address extends System.Logger { }"), directory);
        }

        @Test
        void baseQualifiedByATypeOfTheGeneratedPackage_suppliesItsMemberTypes() {
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .packageName("com.landawn.abacus.jdbc")
                            .className("OrderHistory")
                            .fieldTypeConverter((entity, field, column, type) -> "status".equals(column) ? "address.PublicNested" : type)
                            .additionalClassBodySource("static class address extends JdbcCodeGenerationTypeQualificationTest.NestedHolder { }")
                            .build());

            assertTrue(code.contains("private address.PublicNested status;"), code);
        }

        @Test
        void baseOfAnOnDemandImport_suppliesItsMemberTypes(@TempDir final Path directory) throws IOException {
            for (final List<String> source : List.of(List.of("java.util.*", "Map<String, String>", "address.Entry<String, String>"),
                    List.of("static java.lang.System.*", "Logger", "address.Level"))) {
                final String type = source.get(2);
                final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        EntityCodeConfig.builder()
                                .className("OrderHistory")
                                .classNamesToImport(List.of(source.get(0)))
                                .fieldTypeConverter((entity, field, column, original) -> "status".equals(column) ? type : original)
                                .additionalClassBodySource("public interface address extends " + source.get(1) + " { }")
                                .build());

                assertCompilesField("OrderHistory", type, code, directory);
            }
        }

        @Test
        void sealedMemberInheritsEntryFromAnImportedMapBeforeThePermitsClause(@TempDir final Path directory) throws IOException {
            final String type = "address.Entry<String, String>";
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .classNamesToImport(List.of("java.util.List", "java.util.SortedMap"))
                            .fieldTypeConverter((entity, field, column, original) -> "status".equals(column) ? type : original)
                            .additionalClassBodySource("""
                                    public sealed interface address extends SortedMap<String, /* value */ List<String>> permits LocalAddress { }
                                    public non-sealed interface LocalAddress extends address { }
                                    """)
                            .build());

            assertCompilesField("OrderHistory", type, code, directory);
        }

        @Test
        void qualifiedBaseCanUseTheSameInheritedMemberAlongTwoPaths(@TempDir final Path directory) throws IOException {
            final String type = "address.Kind.Code";
            assertCompilesField("OrderHistory", type, generateNested(type, """
                    public interface Base { class Inner { public enum Code { X } } }
                    public interface Left extends Base { }
                    public interface Right extends Base { }
                    public static class Derived implements Left, Right { }
                    public static class address { public static class Kind extends Derived.Inner { } }"""), directory);
        }

        @Test
        void independentDeclarationsAreAmbiguousUnlessHiddenLocally(@TempDir final Path directory) throws IOException {
            final String type = "address.Kind.Code";
            final String body = """
                    public interface Left { enum Code { X } }
                    public interface Right { enum Code { Y } }
                    public static class address { public static class Kind implements Left, Right { %s } }""";
            assertThrows(IllegalArgumentException.class, () -> generateNested(type, body.formatted("")));
            assertCompilesField("OrderHistory", type, generateNested(type, body.formatted("public enum Code { Z }")), directory);
        }

        @Test
        void invalidInheritanceDoesNotSupplyAMissingMember() {
            for (final String base : List.of("static class Base<T extends Number> { }", "static class Base { private enum Code { X } }",
                    "static class Base extends Other { } static class Other extends Base { }")) {
                assertThrows(IllegalArgumentException.class,
                        () -> generateNested("address.Kind.Code", base + " static class address { static class Kind extends Base { } }"));
            }
        }

        @Test
        void aParameterizedQualifierDoesNotEndTheName(@TempDir final Path directory) throws IOException {
            final String body = "public static class address { public static class Box<T> { public class Present { } } }";
            final String valid = "address.Box<java.util.List<String>>.Present";
            assertCompilesField("OrderHistory", valid, generateNested(valid, body), directory);
            for (final String type : List.of("address.Box<String>.Missing", "address.Box<java.util.List<String>> /* c */ . Missing",
                    "address.Box<@A(value = 1 > 0) String>.Missing", "address.Box<address.Box<String>.Missing>.Present",
                    "address.Box<String>.Present.Missing")) {
                assertThrows(IllegalArgumentException.class, () -> generateNested(type, body), type);
            }
            assertThrows(IllegalArgumentException.class, () -> generateNested("address<String>.Missing", "static class address<T> { }"));
        }

        @Test
        void aSelfQualifiedParameterizedMemberCanInheritItsLastSegment(@TempDir final Path directory) throws IOException {
            final String type = "address.Box<String>.Value";
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .className("address")
                    .fieldTypeConverter((entity, field, column, declared) -> "status".equals(column) ? type : declared)
                    .additionalClassBodySource("public static class Base<T> { public class Value { } }\npublic static class Box<T> extends Base<T> { }")
                    .build();
            assertCompilesField("address", type, JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config), directory);
        }

        @Test
        void selfQualifiedNamesRequireEveryMember() {
            for (final String type : List.of("com.acme.Money", "com.acme<String>.Money", "java.util.List<com.acme.Money>")) {
                final EntityCodeConfig config = EntityCodeConfig.builder()
                        .className("com")
                        .fieldTypeConverter((entity, field, column, declared) -> "status".equals(column) ? type : declared)
                        .additionalClassBodySource("public static class acme<T> { }")
                        .build();
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
                assertTrue(e.getMessage().contains("obscures the package of type '" + type + "'"), e.getMessage());
            }
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .className("com")
                    .additionalClassBodySource("static class acme { }\nprivate com.acme.Money amount;")
                    .build();
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        }

        @Test
        void theClassOfAFieldMappingNeverDenotesANestedType() {
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .customFieldMappings(List.of(new FieldMapping("status", "status", Dataset.class)))
                    .additionalClassBodySource("static class com { static class landawn { } }")
                    .build();

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
            assertTrue(failure.getMessage()
                    .startsWith("Additional member type 'com' in entity class 'OrderHistory' obscures the package of type of generated field 'status' "
                            + "'com.landawn.abacus.util.Dataset'"),
                    failure.getMessage());
        }

        @Test
        void everyQualifiedNameOfATypeIsChecked() {
            final String body = "static class com { static class acme { enum Kind { A } } }";

            assertTrue(generateNested("java.util.List<com.acme.Kind>", body).contains("private java.util.List<com.acme.Kind> status;"));
            for (final String type : new String[] { "java.util.Map<com.acme.Kind, com.acme.Money>", "com.acme.Kind.Money", "com.acme.Money.Kind" }) {
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateNested(type, body), type);
                assertTrue(failure.getMessage().contains("obscures the package of type of generated field 'status' '" + type + "'"), failure.getMessage());
            }
        }

        @Test
        void aPackageObscuredByAMemberTypeIsStillRejected() {
            for (final String body : new String[] { "static class java2 { }\nstatic class com { enum Kind { A } }", "static class com { }",
                    "static class com { static class Other { static class acme { } } }", "static class com { static class acme { } }",
                    "static class com { static class acme { enum Other { A } } }", "static class com { static class acme { } static class Money { } }",
                    "static class com { static class acme { int Money; void Money() { } } }",
                    "static class com { static class acme { static class Other { static class Money { } } } }", "static class com { interface acme; }" }) {
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateNested("com.acme.Money", body));
                assertTrue(failure.getMessage()
                        .startsWith("Additional member type 'com' in entity class 'OrderHistory' obscures the package of type of generated field 'status' "
                                + "'com.acme.Money'"),
                        failure.getMessage());
            }
        }
    }

    // ---- Self-qualified member types, spacing & built-in import pruning ----

    @Nested
    class SelfQualifiedTypes {

        @Test
        void selfQualifiedMemberTypeOfAnAdditionalFieldIsAccepted(@TempDir final Path directory) throws IOException {
            final String body = "private user.Address address;\npublic static class Address { }";
            final EntityCodeConfig config = EntityCodeConfig.builder().className("user").generateCopyMethod(true).additionalClassBodySource(body).build();

            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

            assertTrue(code.contains("public class user"), code);
            assertTrue(code.contains(body), code);
            assertCompilesWithLombok(directory, "user", code);
        }

        @Test
        void selfQualifiedMemberTypeOfAGeneratedFieldFromTheTypeConverterIsAccepted(@TempDir final Path directory) throws IOException {
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .className("user")
                    .additionalClassBodySource("public static class Address { }")
                    .fieldTypeConverter((entity, field, column, className) -> "status".equals(column) ? "java.util.List<user.Address>" : className)
                    .build();

            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

            assertTrue(code.contains("private java.util.List<user.Address> status;"), code);
            assertCompilesWithLombok(directory, "user", code);
        }

        @Test
        void qualifiedTypeWithoutSuchMemberTypeIsStillRejected() {
            final EntityCodeConfig additional = EntityCodeConfig.builder()
                    .className("user")
                    .additionalClassBodySource("private user.Address address;\npublic static class Street { }\nvoid m() { class Address { } }")
                    .build();
            final IllegalArgumentException additionalFailure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, additional));
            assertTrue(
                    additionalFailure.getMessage()
                            .contains("Generated class name 'user' obscures the package of type 'user.Address' used by additional field 'address'"),
                    additionalFailure.getMessage());

            final EntityCodeConfig converted = EntityCodeConfig.builder()
                    .className("user")
                    .fieldTypeConverter((entity, field, column, className) -> "status".equals(column) ? "user.Address" : className)
                    .build();
            final IllegalArgumentException convertedFailure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, converted));
            assertTrue(
                    convertedFailure.getMessage()
                            .contains("Generated class name 'user' obscures the package of type 'user.Address' used by generated field 'status'"),
                    convertedFailure.getMessage());

            final EntityCodeConfig otherMember = EntityCodeConfig.builder()
                    .className("user")
                    .additionalClassBodySource("private user.Other other;\npublic static class Address { }")
                    .build();
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, otherMember));
        }

        @Test
        void customFieldMappingClassIsStillRejectedWhenTheBodyDeclaresAMemberOfItsName() {
            final String obscuredPackage = Address.class.getPackageName();
            final String className = obscuredPackage.substring(0, obscuredPackage.indexOf('.'));
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .packageName(obscuredPackage)
                    .className(className)
                    .additionalClassBodySource("public static class landawn { }")
                    .customFieldMappings(List.of(new FieldMapping("status", null, Address.class)))
                    .build();

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
            assertTrue(
                    failure.getMessage().contains("obscures the package of type '" + Address.class.getCanonicalName() + "' used by generated field 'status'"),
                    failure.getMessage());
        }

        @Test
        void bodyAnnotationStartingWithTypeDoesNotKeepTheTypeImport() {
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .classNamesToImport(List.of("com.acme.TypeAlias"))
                    .additionalClassBodySource("@TypeAlias(\"x\") private String alias;")
                    .build();

            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

            assertTrue(code.contains("import com.acme.TypeAlias;"), code);
            assertFalse(code.contains("import com.landawn.abacus.annotation.Type;"), code);

            final String withType = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource("@Type(name = \"x\") private String typed;").build());
            assertTrue(withType.contains("import com.landawn.abacus.annotation.Type;"), withType);
        }

        @Test
        void requestedJoinedByImportReplacesTheBuiltInOne() {
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .classNamesToImport(List.of("com.acme.JoinedBy"))
                    .additionalClassBodySource("@JoinedBy(\"id=orderId\") private List<String> items;")
                    .build();

            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

            assertTrue(code.contains("import com.acme.JoinedBy;"), code);
            assertFalse(code.contains("import com.landawn.abacus.annotation.JoinedBy;"), code);

            final String builtIn = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .additionalClassBodySource("@JoinedBy(\"id=orderId\") private List<String> items;")
                            .build());
            assertTrue(builtIn.contains("import com.landawn.abacus.annotation.JoinedBy;"), builtIn);
        }
    }

    @Nested
    class SelfQualifiedSpacing {

        private static final String TYPE_USE_ANNOTATION = "@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) public @interface A { }";

        private String generateUserWithCopy(final String body) {
            return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("user").generateCopyMethod(true).additionalClassBodySource(body).build());
        }

        private void assertObscuresAddress(final String body) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateUserWithCopy(body));
            assertTrue(failure.getMessage().contains("Generated class name 'user' obscures the package of type")
                    && failure.getMessage().contains("used by additional field 'address'"), failure.getMessage());
        }

        @ParameterizedTest
        @ValueSource(strings = { "user.Address address;", "@Deprecated private user.Address address;", "private user.Address\n address;",
                "private int other; user.Address address;", "java.util.List<user.Address> address;" })
        void qualifiedTypesAreCheckedAcrossWholeFieldDeclarations(final String body) {
            assertObscuresAddress(body);
        }

        @Test
        void annotatedMultilineFieldMayUseAnActualMemberType(@TempDir final Path directory) throws IOException {
            final String code = generateUserWithCopy("@Deprecated user.Address\n address;\npublic static class Address { }");
            assertTrue(code.contains("copy.address = this.address;"), code);
            assertCompilesWithLombok(directory, "user", code);
        }

        @Test
        void memberTypeAfterWhitespaceFollowingTheDotIsAccepted(@TempDir final Path directory) throws IOException {
            final String code = generateUserWithCopy("private user. Address address;\npublic static class Address { }");

            assertTrue(code.contains("private user. Address address;"), code);
            assertCompilesWithLombok(directory, "user", code);
        }

        @Test
        void memberTypeAfterWhitespaceAndCommentsAroundTheDotIsAccepted(@TempDir final Path directory) throws IOException {
            final String code = generateUserWithCopy("private user /* outer */ . /* member */ Address address;\npublic static class Address { }");

            assertCompilesWithLombok(directory, "user", code);
        }

        @Test
        void memberTypeAfterATypeAnnotationIsAccepted(@TempDir final Path directory) throws IOException {
            final String code = generateUserWithCopy("private user.@A Address address;\npublic static class Address { }\n" + TYPE_USE_ANNOTATION);

            assertTrue(code.contains("private user.@A Address address;"), code);
            assertCompilesWithLombok(directory, "user", code);

            final String qualifiedAnnotation = generateUserWithCopy(
                    "private user. @user.A() Address address;\npublic static class Address { }\n" + TYPE_USE_ANNOTATION);
            assertCompilesWithLombok(directory, "user", qualifiedAnnotation);
        }

        @Test
        void whitespaceBeforeTheDotIsCheckedWithoutSuchMemberType() {
            assertObscuresAddress("private user .Address address;");
            assertObscuresAddress("private user /* c */ .Address address;\npublic static class Street { }");
            assertObscuresAddress("private user.@A Other address;\npublic static class Address { }\n" + TYPE_USE_ANNOTATION);
            assertObscuresAddress("private java.util.List<user .Address> address;");
        }

        @Test
        void whitespaceBeforeTheDotIsAcceptedWithSuchMemberType(@TempDir final Path directory) throws IOException {
            final String code = generateUserWithCopy("private user .Address address;\npublic static class Address { }");

            assertCompilesWithLombok(directory, "user", code);
        }

        @Test
        void nonLeadingSegmentIsNotChecked() {
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("util").additionalClassBodySource("private java. util.List<String> address;").build());

            assertTrue(code.contains("private java. util.List<String> address;"), code);
        }
    }

    @Nested
    class SelfQualifiedMembers {

        private static final String INT_ANNOTATION = "@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) public @interface A { int value(); }";
        private static final String CLASS_ANNOTATION = "@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) public @interface C { Class<?> value(); }";

        private String generateUserWithOptions(final String body, final boolean generatePropNameTable, final boolean generateBuilder) {
            return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("user")
                            .generateCopyMethod(true)
                            .generatePropNameTable(generatePropNameTable)
                            .generateBuilder(generateBuilder)
                            .additionalClassBodySource(body)
                            .build());
        }

        private void assertObscures(final String body, final String fieldName, final boolean generatePropNameTable, final boolean generateBuilder) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> generateUserWithOptions(body, generatePropNameTable, generateBuilder));
            assertTrue(failure.getMessage().contains("Generated class name 'user' obscures the package of type")
                    && failure.getMessage().contains("used by additional field '" + fieldName + "'"), failure.getMessage());
        }

        @Test
        void selfQualifiedConstantInATypeAnnotationArgumentIsAccepted(@TempDir final Path directory) throws IOException {
            final String code = generateUserWithOptions(
                    "private java.util.List<@A(user.MAX) String> names;\npublic static final int MAX = 1;\n" + INT_ANNOTATION, false, false);

            assertTrue(code.contains("private java.util.List<@A(user.MAX) String> names;"), code);
            assertCompilesWithLombok(directory, "user", code);
        }

        @Test
        void selfClassLiteralInATypeAnnotationArgumentIsAccepted(@TempDir final Path directory) throws IOException {
            final String code = generateUserWithOptions("private java.util.List<@C(user.class) String> names;\n" + CLASS_ANNOTATION, false, false);

            assertCompilesWithLombok(directory, "user", code);

            final String spaced = generateUserWithOptions(
                    "private java.util.List<user. @C( user /* c */ .class ) Address> names;\npublic static class Address { }\n" + CLASS_ANNOTATION, false,
                    false);
            assertCompilesWithLombok(directory, "user", spaced);
        }

        @Test
        void annotationNameAndTypesAfterTheArgumentsAreStillChecked() {
            assertObscures("private java.util.List<@user.B(1) String> names;", "names", false, false);
            assertObscures("private java.util.List<@A(user.MAX) user.Address> names;\npublic static final int MAX = 1;\n" + INT_ANNOTATION, "names", false,
                    false);
            assertObscures("private java.util.Map<@A(1) String, user.Address> names;\n" + INT_ANNOTATION, "names", false, false);
        }

        @Test
        void generatedPropertyNameInterfaceAndBuilderAreMemberTypes(@TempDir final Path directory) throws IOException {
            final String code = generateUserWithOptions("private static java.util.List<user.x> a;\nprivate static user.userBuilder b;", true, true);

            assertTrue(code.contains("public interface x"), code);
            assertTrue(code.contains("@Builder"), code);
            assertCompilesWithLombok(directory, "user", code);
        }

        @Test
        void notGeneratedPropertyNameInterfaceOrBuilderIsNoMemberType() {
            assertObscures("private static java.util.List<user.x> a;", "a", false, true);
            assertObscures("private static user.userBuilder b;", "b", true, false);
        }
    }

    // ---- Unnamed-package custom types/annotations & package obscuring ----

    @Nested
    class UnnamedPackageAndPackageObscuring {

        @Test
        void unnamedPackageCustomFieldTypeChecksCollisionsAndShadowing(@TempDir final Path dir) throws Exception {
            try (URLClassLoader loader = compileAndOpenLoader(dir, "Money.java", "public class Money { public static class Amount {} }")) {
                final Class<?> moneyAmountClass = loader.loadClass("Money$Amount");

                assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                                EntityCodeConfig.builder()
                                        .className("Money")
                                        .customFieldMappings(List.of(new FieldMapping("id", "amount", moneyAmountClass)))
                                        .build()));

                assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                                EntityCodeConfig.builder()
                                        .className("OrderItem")
                                        .additionalClassBodySource("    static class Money {}\n")
                                        .customFieldMappings(List.of(new FieldMapping("id", "amount", moneyAmountClass)))
                                        .build()));

                assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                                EntityCodeConfig.builder()
                                        .className("OrderItem")
                                        .classNamesToImport(List.of("com.acme.Money"))
                                        .customFieldMappings(List.of(new FieldMapping("id", "amount", moneyAmountClass)))
                                        .build()));
            }
        }

        @Test
        void lowercaseMemberTypeInAdditionalBodyObscuringFieldTypePackageIsRejected() {
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                            EntityCodeConfig.builder()
                                    .className("OrderItem")
                                    .additionalClassBodySource("    public static class com {}\n")
                                    .customFieldMappings(List.of(new FieldMapping("id", "orderId", com.landawn.abacus.util.NamingPolicy.class)))
                                    .build()));
        }

        @Test
        void isPublicJavaLangTypeIgnoresNestedBinaryNamesWithDollarSign() {
            final String withNestedMember = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder()
                            .className("OrderItem")
                            .additionalClassBodySource("    static class Thread$State {}\n")
                            .fieldTypeConverter((t, f, c, type) -> "id".equals(c) ? "Thread$State" : type)
                            .build());
            assertTrue(withNestedMember.contains("private Thread$State id;"), withNestedMember);
            assertFalse(withNestedMember.contains("java.lang.Thread$State"), withNestedMember);

            final String classNamedThreadState = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder().className("Thread$State").fieldTypeConverter((t, f, c, type) -> "id".equals(c) ? "Thread$State" : type).build());
            assertTrue(classNamedThreadState.contains("private Thread$State id;"), classNamedThreadState);
        }

        @Test
        void checkGeneratedClassNameCollisionDetectsPackagePrivateStaticTypeInUnnamedPackage(@TempDir final Path dir) throws Exception {
            final Thread thread = Thread.currentThread();
            final ClassLoader original = thread.getContextClassLoader();
            try (URLClassLoader loader = compileAndOpenLoader(dir, "UnnamedStaticHost.java",
                    "public class UnnamedStaticHost { static class CollidingEntity {} }")) {
                thread.setContextClassLoader(loader);
                assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                                EntityCodeConfig.builder()
                                        .className("CollidingEntity")
                                        .packageName(null)
                                        .classNamesToImport(List.of("static UnnamedStaticHost.CollidingEntity"))
                                        .build()));
            } finally {
                thread.setContextClassLoader(original);
            }
        }

        @Test
        @SuppressWarnings("unchecked")
        void unnamedPackageCustomAnnotationsAreRejectedWhenShadowed(@TempDir final Path dir) throws Exception {
            try (URLClassLoader loader = compileAndOpenLoader(dir, "Data.java",
                    "import java.lang.annotation.*; @Target(ElementType.TYPE) public @interface Data { String name(); }", "Table.java",
                    "import java.lang.annotation.*; @Target(ElementType.FIELD) public @interface Table { String name(); }", "UnnamedTable.java",
                    "import java.lang.annotation.*; @Target(ElementType.TYPE) public @interface UnnamedTable { String name(); }", "UnnamedHost.java",
                    "import java.lang.annotation.*; public class UnnamedHost { @Target(ElementType.FIELD) public @interface MyCol { String name(); } }")) {
                final Class<? extends Annotation> dataAnno = (Class<? extends Annotation>) loader.loadClass("Data");
                final Class<? extends Annotation> tableAnno = (Class<? extends Annotation>) loader.loadClass("Table");
                final Class<? extends Annotation> unnamedTableAnno = (Class<? extends Annotation>) loader.loadClass("UnnamedTable");
                final Class<? extends Annotation> myColAnno = (Class<? extends Annotation>) loader.loadClass("UnnamedHost$MyCol");

                assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                        EntityCodeConfig.builder().tableAnnotationClass(dataAnno).build()));
                assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                        EntityCodeConfig.builder().columnAnnotationClass(tableAnno).build()));
                assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                        EntityCodeConfig.builder().tableAnnotationClass(unnamedTableAnno).classNamesToImport(List.of("com.acme.UnnamedTable")).build()));
                assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                        EntityCodeConfig.builder().columnAnnotationClass(myColAnno).additionalClassBodySource("    static class UnnamedHost {}\n").build()));
            }
        }

        @Test
        void customAnnotationInUnnamedPackage_rejectedForNamedPackageOrCollidingClassName(@TempDir final Path dir) throws Exception {
            final Path tableSrc = dir.resolve("UnnamedTable.java");
            final Path outerSrc = dir.resolve("UnnamedOuter.java");
            Files.writeString(tableSrc, "import java.lang.annotation.*;\n@Target(ElementType.TYPE)\npublic @interface UnnamedTable { String name(); }\n",
                    StandardCharsets.UTF_8);
            Files.writeString(outerSrc,
                    "import java.lang.annotation.*;\npublic final class UnnamedOuter {\n"
                            + "  @Target(ElementType.TYPE) public @interface NestedTable { String name(); }\n"
                            + "  @Target(ElementType.FIELD) public @interface NestedColumn { String name(); }\n"
                            + "  public static class Group { @Target(ElementType.TYPE) public @interface DeepTable { String name(); } }\n"
                            + "  @Target(ElementType.FIELD) public @interface NestedId {}\n}\n",
                    StandardCharsets.UTF_8);

            final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
            final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-d", dir.toString(), tableSrc.toString(), outerSrc.toString());
            assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8));

            try (URLClassLoader loader = new URLClassLoader(new URL[] { dir.toUri().toURL() }, getClass().getClassLoader())) {
                final Class<? extends Annotation> unnamedTable = loader.loadClass("UnnamedTable").asSubclass(Annotation.class);
                final Class<? extends Annotation> nestedTable = loader.loadClass("UnnamedOuter$NestedTable").asSubclass(Annotation.class);
                final Class<? extends Annotation> nestedColumn = loader.loadClass("UnnamedOuter$NestedColumn").asSubclass(Annotation.class);
                final Class<? extends Annotation> nestedId = loader.loadClass("UnnamedOuter$NestedId").asSubclass(Annotation.class);
                final Class<? extends Annotation> deepTable = loader.loadClass("UnnamedOuter$Group$DeepTable").asSubclass(Annotation.class);

                final Connection unusedConn = mock(Connection.class);

                final EntityCodeConfig derivedName = EntityCodeConfig.builder().tableAnnotationClass(deepTable).build();
                final IllegalArgumentException collision = assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(unusedConn, "unnamed_outer", "SELECT 1", derivedName));
                assertTrue(collision.getMessage().contains("collides with"), collision.getMessage());

                for (final EntityCodeConfig cfg : List.of(
                        EntityCodeConfig.builder().packageName("com.example").className("Orders").tableAnnotationClass(unnamedTable).build(),
                        EntityCodeConfig.builder().packageName("com.example").className("Orders").tableAnnotationClass(nestedTable).build(),
                        EntityCodeConfig.builder().packageName("com.example").className("Orders").columnAnnotationClass(nestedColumn).build(),
                        EntityCodeConfig.builder().packageName("com.example").className("Orders").idAnnotationClass(nestedId).build())) {
                    final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                            () -> JdbcCodeGenerationUtil.generateEntityClass(unusedConn, "orders", cfg));
                    assertTrue(ex.getMessage().contains("unnamed package"), ex.getMessage());
                }

                for (final EntityCodeConfig cfg : List.of(EntityCodeConfig.builder().className("UnnamedTable").tableAnnotationClass(unnamedTable).build(),
                        EntityCodeConfig.builder().className("UnnamedOuter").tableAnnotationClass(nestedTable).build(),
                        EntityCodeConfig.builder().className("UnnamedOuter").columnAnnotationClass(nestedColumn).build(),
                        EntityCodeConfig.builder().className("UnnamedOuter").idAnnotationClass(nestedId).build())) {
                    final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                            () -> JdbcCodeGenerationUtil.generateEntityClass(unusedConn, "orders", cfg));
                    assertTrue(ex.getMessage().contains("collides with"), ex.getMessage());
                }

                verifyNoInteractions(unusedConn);

                final String deepCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, derivedName);
                assertTrue(deepCode.contains("@UnnamedOuter.Group.DeepTable("), deepCode);
                assertCompilesWithLombok(dir, dir, "OrderHistory", deepCode);

                final String nestedTableCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        EntityCodeConfig.builder().className("NestedTable").tableAnnotationClass(nestedTable).build());
                assertTrue(nestedTableCode.contains("public class NestedTable {"), nestedTableCode);
                assertTrue(nestedTableCode.contains("@UnnamedOuter.NestedTable(name = \"order_history\")"), nestedTableCode);
                assertCompilesWithLombok(dir, dir, "NestedTable", nestedTableCode);

                final String nestedColumnCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        EntityCodeConfig.builder().className("NestedColumn").columnAnnotationClass(nestedColumn).build());
                assertTrue(nestedColumnCode.contains("public class NestedColumn {"), nestedColumnCode);
                assertTrue(nestedColumnCode.contains("@UnnamedOuter.NestedColumn(name = \"id\")"), nestedColumnCode);
                assertCompilesWithLombok(dir, dir, "NestedColumn", nestedColumnCode);

                final String nestedIdCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        EntityCodeConfig.builder().className("NestedId").idAnnotationClass(nestedId).idFields(List.of("id")).build());
                assertTrue(nestedIdCode.contains("public class NestedId {"), nestedIdCode);
                assertTrue(nestedIdCode.contains("@UnnamedOuter.NestedId"), nestedIdCode);
                assertCompilesWithLombok(dir, dir, "NestedId", nestedIdCode);

                final EntityCodeConfig validUnnamed = EntityCodeConfig.builder()
                        .className("OrderHistory")
                        .tableAnnotationClass(unnamedTable)
                        .columnAnnotationClass(nestedColumn)
                        .idAnnotationClass(nestedId)
                        .idFields(List.of("id"))
                        .build();
                final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, validUnnamed);
                assertTrue(code.contains("@UnnamedTable(name = \"order_history\")"), code);
                assertTrue(code.contains("@UnnamedOuter.NestedColumn(name = \"id\")"), code);
                assertTrue(code.contains("@UnnamedOuter.NestedId"), code);
                assertCompilesWithLombok(dir, dir, "OrderHistory", code);
            }
        }
    }

    // ---- Import comment terminators ----

    @Nested
    class ImportCommentTerminators {

        private static final String BODY = "private LocalDate since;";

        private String generateWithImport(final String importEntry) {
            return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").classNamesToImport(List.of(importEntry)).additionalClassBodySource(BODY).build());
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = { "java.time.LocalDate /* legacy|import java.time.LocalDate /* legacy */;",
                "java.time.LocalDate /* see // notes|import java.time.LocalDate /* see // notes */;",
                "java.time.LocalDate /**|import java.time.LocalDate /** */;" })
        void unclosedBlockComment_isClosedBeforeTheSemicolon(final String entry, final String expectedLine) {
            final String code = generateWithImport(entry);
            assertTrue(code.contains(expectedLine + "\n"), code);
        }

        @Test
        void lineComment_movesTheSemicolonToTheNextLine() {
            final String code = generateWithImport("java.time.LocalDate // legacy");
            assertTrue(code.contains("import java.time.LocalDate // legacy\n;\n"), code);

            final String nested = generateWithImport("java.time.LocalDate // legacy /* x");
            assertTrue(nested.contains("import java.time.LocalDate // legacy /* x\n;\n"), nested);
        }

        @Test
        void closedBlockComment_isEmittedUnchanged() {
            final String code = generateWithImport("java.time.LocalDate /* legacy */");
            assertTrue(code.contains("import java.time.LocalDate /* legacy */;\n"), code);

            final String slashPair = generateWithImport("java.time.LocalDate /* a // b */");
            assertTrue(slashPair.contains("import java.time.LocalDate /* a // b */;\n"), slashPair);
        }

        @Tag("integration")
        @Test
        void everyTerminatedSpelling_compiles(@TempDir final Path directory) throws IOException {
            for (final String entry : List.of("java.time.LocalDate /* legacy", "java.time.LocalDate /* see // notes", "java.time.LocalDate /**",
                    "java.time.LocalDate // legacy", "java.time.LocalDate // legacy /* x", "java.time.LocalDate /* legacy */")) {
                assertEquals("", compileWithLombok(directory, "OrderHistory", generateWithImport(entry)), entry);
            }
        }
    }

    // ---- MemberTypeScope, type-use annotations, package obscuring & java.lang resolution edge cases ----

    public static class NestedHolder {
        static class PackagePrivateNested {
        }

        public static class PublicNested {
        }
    }

    public static class AmbiguousStaticHolder1 {
        @Retention(RetentionPolicy.RUNTIME)
        @Target(ElementType.TYPE_USE)
        public @interface AmbiguousTypeUse {
        }
    }

    public static class AmbiguousStaticHolder2 {
        @Retention(RetentionPolicy.RUNTIME)
        @Target(ElementType.TYPE_USE)
        public @interface AmbiguousTypeUse {
        }
    }

    @Nested
    class TypeQualificationEdgeCases {

        @BeforeEach
        void setupColumns() throws SQLException {
            setupFullGenerateEntityClassMock();
        }

        @Test
        void memberTypeScope_handlesAmbiguousBasesNonPublicNestedStaticImportsLocalAndJavaLangBases() {
            // 1. Ambiguous intermediate member type (Base.Mid.Leaf where Mid is ambiguous) & missing intermediate segment.
            final String ambiguousBody = "void helper() {}\n" + "interface I1 { interface Mid { interface Leaf { interface Sub {} } } }\n"
                    + "interface I2 { interface Mid { interface Leaf { interface Sub {} } } }\n" + "interface Base extends I1, I2 {}\n"
                    + "static class address extends Base.Mid.Leaf {}\n" + "static class missing extends Base.Nope.Leaf {}";
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder()
                                    .className("OrderHistory")
                                    .additionalClassBodySource(ambiguousBody)
                                    .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "address.Sub" : type)
                                    .build()));
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder()
                                    .className("OrderHistory")
                                    .additionalClassBodySource(ambiguousBody)
                                    .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "missing.Sub" : type)
                                    .build()));

            // 2. Unclosed body range[1] < 0.
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder()
                                    .className("OrderHistory")
                                    .additionalClassBodySource("static class address { static class Kind {}")
                                    .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "address.Kind" : type)
                                    .build()));

            // 3. Non-public nested class in compiled base class is rejected; public nested class via static import is accepted.
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder()
                                    .className("OrderHistory")
                                    .classNamesToImport(List.of("static " + Q + ".NestedHolder"))
                                    .additionalClassBodySource("static class address extends NestedHolder {}")
                                    .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "address.PackagePrivateNested" : type)
                                    .build()));
            final String publicNestedCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .classNamesToImport(List.of("static " + Q + ".NestedHolder"))
                            .additionalClassBodySource("static class address extends NestedHolder {}")
                            .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "address.PublicNested" : type)
                            .build());
            assertTrue(publicNestedCode.contains("private address.PublicNested status;"), publicNestedCode);

            // 4. Enclosing self-qualified base (OrderHistory.Base), same-package base, and java.lang base (Thread.State) in unnamed & named packages.
            final String selfQualifiedBase = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .additionalClassBodySource("static class Base { static class Kind {} }\nstatic class address extends OrderHistory.Base {}")
                            .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "address.Kind" : type)
                            .build());
            assertTrue(selfQualifiedBase.contains("private address.Kind status;"), selfQualifiedBase);

            final String samePackageBase = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .packageName("com.landawn.abacus.jdbc")
                            .className("OrderHistory")
                            .additionalClassBodySource("static class address extends JdbcCodeGenerationTypeQualificationTest {}")
                            .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "address.NestedHolder" : type)
                            .build());
            assertTrue(samePackageBase.contains("private address.NestedHolder status;"), samePackageBase);

            final String javaLangBase = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .additionalClassBodySource("static class address extends Thread {}")
                            .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "address.State" : type)
                            .build());
            assertTrue(javaLangBase.contains("private address.State status;"), javaLangBase);

            // 5. Record header with ',' and '.' before implements (superTypeNames L1395 & L1398).
            final String recordBase = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .additionalClassBodySource("record address(java.lang.String a, int b) implements java.util.Map {}")
                            .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "address.Entry" : type)
                            .build());
            assertTrue(recordBase.contains("private address.Entry status;"), recordBase);
        }

        @Test
        void memberTypeScope_handlesLinkageErrorFromGetDeclaredClasses(@TempDir final Path dir) throws Exception {
            // Compile Outer with an inner class extending MissingBase, then delete MissingBase.class so getDeclaredClasses throws NoClassDefFoundError.
            try (URLClassLoader loader = compileAndOpenLoader(dir, "MissingBase.java", "public class MissingBase {}", "BrokenOuter.java",
                    "public class BrokenOuter { public static class BrokenInner extends MissingBase {} }")) {
                Files.delete(dir.resolve("MissingBase.class"));
                final ClassLoader previous = Thread.currentThread().getContextClassLoader();
                Thread.currentThread().setContextClassLoader(loader);
                try {
                    assertThrows(IllegalArgumentException.class,
                            () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                                    EntityCodeConfig.builder()
                                            .className("OrderHistory")
                                            .additionalClassBodySource("static class address extends BrokenOuter {}")
                                            .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "address.BrokenInner" : type)
                                            .build()));
                } finally {
                    Thread.currentThread().setContextClassLoader(previous);
                }
            }
        }

        @Test
        void shadowedJavaLangTypesAndTypeUseAnnotationEdgeCases() {
            // Two shadowed java.lang types via declared types AND via requested imports (hits result != null in both loops).
            final String twoShadows = "public static class String {}\npublic static class Integer {}";
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .classNamesToImport(List.of("com.acme.Double", "com.acme.Float"))
                            .additionalClassBodySource(twoShadows)
                            .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "" : type)
                            .build());
            assertTrue(code.contains("private java.lang.Object status;"), code);

            // isTypeUseOnlyAnnotation: className matches annotation simple name (firstDot < 0), declaredType matches with dot (firstDot >= 0),
            // and two loadable static imports with the same simple name (ambiguous -> stays before java.lang.).
            final String classSelfAnn = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("Ann")
                            .additionalClassBodySource(SHADOW)
                            .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "@Ann String" : type)
                            .build());
            assertTrue(classSelfAnn.contains("private @Ann java.lang.String status;"), classSelfAnn);

            final String nestedBodyAnn = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .additionalClassBodySource(SHADOW
                            + "public static class Outer { @java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) public @interface A {} }")
                    .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "@Outer.A String" : type)
                    .build());
            assertTrue(nestedBodyAnn.contains("private @Outer.A java.lang.String status;"), nestedBodyAnn);

            final String ambiguousStaticCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .additionalClassBodySource(SHADOW)
                    .classNamesToImport(
                            List.of("static " + Q + ".AmbiguousStaticHolder1.AmbiguousTypeUse", "static " + Q + ".AmbiguousStaticHolder2.AmbiguousTypeUse"))
                    .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "@AmbiguousTypeUse String" : type)
                    .build());
            assertTrue(ambiguousStaticCode.contains("private @AmbiguousTypeUse java.lang.String status;"), ambiguousStaticCode);

            // getTypeUseOnlyBodyAnnotationNames edge cases: non-annotation with @Target, spaced '@ interface', '@interface{}',
            // '@interfaceFoo', '@ {}', and invalid identifier name after '@interface'.
            final String weirdBodyAnns = SHADOW + "@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) public class NotAnn {}\n"
                    + "@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) public @ interface SpacedTypeUse {}\n"
                    + "@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) @interface{}\n" + "@interfaceFoo {}\n" + "@ {}\n"
                    + "@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) @interface Bad Name {}";
            final String spacedResult = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .additionalClassBodySource(weirdBodyAnns)
                            .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "@SpacedTypeUse String" : type)
                            .build());
            assertTrue(spacedResult.contains("private java.lang.@SpacedTypeUse String status;"), spacedResult);
        }

        @Test
        void packageObscuringTypeArgumentsCommentsLiteralsAndJavaLangLookupEdgeCases() {
            // Member type trailing dot ("address."), className trailing dot ("user."), and generated x with nested path ("user.x.Sub") when memberTypes == null.
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder()
                                    .className("OrderHistory")
                                    .additionalClassBodySource("static class address {}")
                                    .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "address." : type)
                                    .build()));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("user").fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "user." : type).build()));
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder()
                                    .className("user")
                                    .generatePropNameTable(true)
                                    .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "user.x.Sub" : type)
                                    .build()));

            // generatePropNameTable with java.lang className other than String ("Integer"), and className starting with '$' (< 'A') and '_' (> 'Z').
            final String intClass = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("Integer").generatePropNameTable(true).build());
            assertTrue(intClass.contains("public interface x"), intClass);
            assertTrue(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, EntityCodeConfig.builder().className("$Entity").build())
                    .contains("public class $Entity {"));
            assertTrue(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, EntityCodeConfig.builder().className("_Entity").build())
                    .contains("public class _Entity {"));

            // Nested java.lang class (Thread$State) and package-private top-level java.lang class (Shutdown) are not public top-level java.lang types.
            assertTrue(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, EntityCodeConfig.builder().className("Thread$State").build())
                    .contains("public class Thread$State {"));
            assertTrue(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, EntityCodeConfig.builder().className("Shutdown").build())
                    .contains("public class Shutdown {"));

            // removeJavaLangPackage with "java.lang." (empty remainder) and "java.lang.@Ann String".
            final String rawJavaLang = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "java.lang." : type)
                            .build());
            assertTrue(rawJavaLang.contains("private java.lang. status;"), rawJavaLang);

            // obscuresLeadingPackageSegment: comment without preceding space, malformed annotation with string/char/textblock,
            // dot == len ("pkg.Foo user"), skipJavaTypeArguments with comment & malformed annotation,
            // isJavaCommentStart trailing '/' and '/ 2' with '.', skipJavaWhitespaceAndComments with \r and EOF.
            final String userEntity = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("user")
                            .additionalClassBodySource("public static class Address {}")
                            .fieldTypeConverter((t, f, c, type) -> switch (f) {
                                case "id" -> "pkg.Foo user";
                                case "createdAt" -> "user<String/*c*/, @123 @Ann Integer>/*c*/.Address";
                                default -> "@(\"user.Foo\") @('a') @(\"\"\"\nuser.Bar\n\"\"\") java.util.List<user>";
                            })
                            .build());
            assertTrue(userEntity.contains("public class user {"), userEntity);

            final String commentAndLiteralEdge = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("user")
                            .additionalClassBodySource("public static class Address {}")
                            .fieldTypeConverter((t, f, c, type) -> switch (f) {
                                case "id" -> "user//c\r.Address";
                                case "createdAt" -> "user.Address /";
                                default -> "user.Address / 2";
                            })
                            .build());
            assertTrue(commentAndLiteralEdge.contains("public class user {"), commentAndLiteralEdge);

            // Class named Error (a java.lang type) runs stripJavaTypeComments + skipJavaLiteral on every field type.
            final String stripTypeCommentsAndLiterals = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("Error").fieldTypeConverter((t, f, c, type) -> switch (f) {
                        case "id" -> "@Ann('/') @Ann(\"a\\\"b\") String // c\r";
                        case "createdAt" -> "@Ann(\"unclosed /";
                        default -> "String // eof";
                    }).build());
            assertTrue(stripTypeCommentsAndLiterals.contains("public class Error {"), stripTypeCommentsAndLiterals);
        }
    }
}
