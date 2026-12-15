package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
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
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;

/**
 * Entity code generation, relative to 4.10.0:
 * <ul>
 * <li>a simple {@code java.lang} name anywhere in a converter's field type (type argument, bound, array element, after a
 * type annotation) is emitted qualified when a body member type or requested import shadows it; an annotation before the
 * field type itself goes after the qualifier when it is applicable to {@code TYPE_USE} but not to {@code FIELD};</li>
 * <li>a type annotation between the {@code '.'} and the next segment of a qualified type no longer makes that segment a
 * leading one that the generated class name obscures;</li>
 * <li>an entity name of control characters only is rejected instead of generating {@code @Table(name = "")}.</li>
 * </ul>
 */
class JdbcCodeGenerationFieldTypeQualificationTest extends JdbcCodeGenerationUtilTestSupport {

    private static final String[] ANNOTATION_SOURCE = { "com/example/A.java",
            "package com.example;\n\n@java.lang.annotation.Target({ java.lang.annotation.ElementType.FIELD, java.lang.annotation.ElementType.TYPE_USE })\n"
                    + "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)\n"
                    + "public @interface A {\n    String value() default \"\";\n}\n" };

    // The mock columns: id BIGINT (java.lang.Long), created_at TIMESTAMP, status VARCHAR (java.lang.String).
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

        final URLClassLoader loader = new URLClassLoader(new URL[] { out.toUri().toURL() },
                JdbcCodeGenerationFieldTypeQualificationTest.class.getClassLoader());
        return Class.forName(classFile.replace('/', '.'), false, loader);
    }

    // ---- shadowed java.lang names inside a converter's field type ----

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

    // Annotations of a type argument are type annotations, which must directly precede the simple name; one before the
    // field type itself may be a declaration annotation and stays in front.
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

    // Qualified names select the shadowing type, also as a type argument, after whitespace around the '.', and after a
    // type annotation following the '.'.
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

    // A malformed annotation is not understood: the type is emitted as the converter returned it.
    @Test
    void aTypeTheScanDoesNotUnderstandIsLeftUnchanged() {
        final String code = generate(converting("public static class String { }", Map.of("id", "@com.example.A(\"x\" String")));

        assertTrue(code.contains("private @com.example.A(\"x\" String id;"), code);
    }

    // Deliberate change from 4.10.0: the simple name of a java.lang type returned by a converter means that type also when
    // classNamesToImport imports another type of the name; the imported type is selected by its qualified name.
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

    // ---- annotations before a qualified field type are placed by their @Target ----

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

    private static final String Q = "com.landawn.abacus.jdbc.JdbcCodeGenerationFieldTypeQualificationTest";

    // 4.10.0 emitted "@A String" unchanged (String then meant the shadowing type). "@A java.lang.String" does not compile
    // for a TYPE_USE-only annotation, which has to follow the qualifier.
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

    /** Static members named like the annotations above: a static import of them does not import a type. */
    public static final class Checks {
        public static final int FieldOnly = 0;

        private Checks() {
        }

        public static void TypeUseOnly() {
        }
    }

    // A static import of a method or field with the annotation's simple name made the annotation "ambiguous", leaving it
    // before the qualifier ("@TypeUseOnly java.lang.String"), which javac rejects for a TYPE_USE-only annotation.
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
        // Neither static import names a type, so nothing is guessed.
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

    // A simple annotation name is resolved through classNamesToImport only (here also shadowing java.lang.String itself).
    @Test
    void aSimpleAnnotationNameIsResolvedThroughARequestedImport(@TempDir final Path directory) throws Exception {
        final String[] stringSource = { "com/acme/String.java", "package com.acme;\n\npublic class String {\n}\n" };
        final EntityCodeConfig config = builder(null).classNamesToImport(List.of("com.acme.String", Q + ".TypeUseOnly", Q))
                .fieldTypeConverter((entity, field, column, type) -> "id".equals(field) ? "@TypeUseOnly String"
                        : "status".equals(field) ? "@JdbcCodeGenerationFieldTypeQualificationTest.TypeUseOnly(\"s\") String" : type)
                .build();

        final String code = generate(config);

        assertTrue(code.contains("private java.lang.@TypeUseOnly String id;"), code);
        assertTrue(code.contains("private java.lang.@JdbcCodeGenerationFieldTypeQualificationTest.TypeUseOnly(\"s\") String status;"), code);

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

    @Target({ ElementType.PARAMETER, ElementType.TYPE_USE })
    public @interface ParameterOrType {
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

    // Not resolvable: a class that is not on the class path, a simple name that is not imported (it may be a type of the
    // entity's package), an annotation the body declares with a @Target that is not certainly
    // java.lang.annotation.Target (also when an import of that simple name is requested), such a name qualified by the
    // generated class, and two requested imports of the simple name. All stay before the qualifier (the form valid for a
    // declaration annotation), without failing.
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
        assertTrue(code.contains("private @java.lang.String java.lang.String status;"), code); // resolved, but not an annotation
    }

    // ---- annotations the additional body declares: their @Target is read from the body source ----

    private static final String RUNTIME = "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)\n";
    private static final String SHADOW = "public static class String { }\n";

    /** The names of the annotations declared by the generated class that the field's type, or the field itself, carries. */
    private static String annotationNames(final Class<?> cls, final String field, final boolean typeUse) throws Exception {
        final java.lang.reflect.Field f = cls.getDeclaredField(field);
        java.lang.reflect.AnnotatedType type = f.getAnnotatedType();

        while (typeUse && type instanceof java.lang.reflect.AnnotatedArrayType arrayType) {
            type = arrayType.getAnnotatedGenericComponentType(); // "java.lang.@A String[]" annotates the element type
        }

        final StringBuilder names = new StringBuilder();

        for (final java.lang.annotation.Annotation annotation : typeUse ? type.getAnnotations() : f.getDeclaredAnnotations()) {
            if (annotation.annotationType().getDeclaringClass() == cls) {
                names.append(annotation.annotationType().getSimpleName());
            }
        }

        return names.toString();
    }

    // The annotation always stayed before the qualifier ("private @A java.lang.String id;"), which javac rejects for an
    // annotation declared for type uses only.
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

    // The forms of @Target that are understood: a braced list, "value =", the simple names Target and ElementType
    // through classNamesToImport, statically imported constants, whitespace and comments, and other annotations and
    // modifiers around it.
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

    // Applicable to fields (also next to TYPE_USE), or declared without @Target (declaration contexts only): the
    // annotation stays before the qualifier, the only form that compiles for the last two.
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

    // On any doubt about the declaration or its @Target the annotation stays before the qualifier, without failing.
    @Test
    void aBodyDeclaredAnnotationThatIsNotUnderstoodStaysBeforeTheQualifier() {
        final String typeUse = "java.lang.annotation.ElementType.TYPE_USE";
        final List<String> imports = List.of("java.lang.annotation.Target", "java.lang.annotation.ElementType",
                "static java.lang.annotation.ElementType.TYPE_USE");

        for (final String declaration : List.of(
                // the simple names may mean a type the body declares
                "@interface Target { java.lang.String[] value(); }\n@Target(\"x\") @interface A { }",
                "enum ElementType { TYPE_USE }\n@interface Target { ElementType value(); }\n@Target(ElementType.TYPE_USE) @interface A { }",
                "@java.lang.annotation.Target(ElementType.TYPE_USE) @interface A { }\nenum ElementType { TYPE_USE }",
                // not written as a list of ElementType constants
                "@java.lang.annotation.Target(Constants.TARGET) @interface A { }", "@java.lang.annotation.Target({ " + typeUse + ", OTHER }) @interface A { }",
                "@java.lang.annotation.Target(value = " + typeUse + ", extra = 1) @interface A { }", "@java.lang.annotation.Target({ }) @interface A { }",
                "@java.lang.annotation.Target((" + typeUse + ")) @interface A { }", "@java.lang.annotation.Target @interface A { }",
                "@java.lang.annotation.Target(" + typeUse + ".x) @interface A { }", "@annotation.Target(" + typeUse + ") @interface A { }",
                // two @Target annotations, a declaration that is not plain, or a name declared twice or nested deeper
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

        // The simple names without a single-type import of them, or with another import of the name.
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

        // A body declaring a type named java, in which "java.lang.annotation.Target" may mean a member of that type, is
        // rejected up front: the type obscures the package java in the whole class body.
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> generate(builder(SHADOW + "static class java { }\n@java.lang.annotation.Target(" + typeUse + ") @interface A { }")
                        .fieldTypeConverter((entity, field, column, type) -> "@A String")
                        .build()));
        assertTrue(failure.getMessage().contains("Additional member type 'java' in entity class 'OrderHistory' obscures top-level package 'java'"),
                failure.getMessage());
    }

    // A type annotation before a qualifying name ("@A Character.UnicodeScript") is misplaced already and stays; a
    // converter's own "java.lang.@A String" is kept.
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

    // An annotation applicable to type uses only that the generator can't load: its source exists only where the generated
    // entity is compiled.
    private static final String[] UNLOADABLE_TYPE_USE_SOURCE = { "com/example/tu/TU.java",
            "package com.example.tu;\n\n@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE)\npublic @interface TU {\n}\n" };

    // BUG FIX: a converter's "java.lang.@TU String" lost its "java.lang." prefix before the annotations were placed. An
    // annotation is placed by its @Target only when its class can be loaded; one the generator can't load was put back
    // before the qualifier of a shadowed String ("@TU java.lang.String"), which javac rejects for a TYPE_USE-only
    // annotation ("type annotation ... is not expected here"), so the documented way to place such an annotation did not
    // work. A qualified result is now emitted as returned, shadowed or not.
    @Test
    void aQualifiedResultWithAnAnnotationTheGeneratorCannotLoadIsEmittedAsReturned(@TempDir final Path directory) throws Exception {
        assertThrows(ClassNotFoundException.class, () -> Class.forName("com.example.tu.TU"));

        final Map<String, String> fieldTypes = Map.of("id", "java.lang.@TU String", "createdAt", "java.lang. @com.example.tu.TU String", "status",
                "java.lang.@TU String[]");
        // Shadowed by a member type of the body, shadowed by a requested import, and not shadowed.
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

        // Whitespace or a comment after the prefix keeps it too; nothing is qualified twice.
        final String code = generate(converting("public static class String { }\npublic static class Object { }",
                Map.of("id", "java.lang. String", "createdAt", "java.lang./* text */String", "status", "java.util.List<java.lang.@TU Object>")));

        assertTrue(code.contains("    private java.lang. String id;"), code);
        assertTrue(code.contains("    private java.lang./* text */String createdAt;"), code);
        assertTrue(code.contains("    private java.util.List<java.lang.@TU Object> status;"), code);
    }

    // The redundant prefix of a plain java.lang name is still removed (and put back only where the name is shadowed); a
    // type of a java.lang subpackage keeps its qualified name.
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

    // ---- a type annotation between the '.' and the next segment ----

    private String generateUser(final String body) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("user").additionalClassBodySource(body).build());
    }

    @Test
    void aSegmentAfterATypeAnnotationFollowingTheDotIsNotALeadingSegment(@TempDir final Path directory) throws Exception {
        final String body = "private org.acme.@com.example.A user.Inner inner;\nprivate org.acme.@com.example.A(\"v\") user.Inner other;\n"
                + "private java.util.List<org.acme . @com.example.A user.Inner> inners;";

        final String code = generateUser(body);

        assertTrue(code.contains("private org.acme.@com.example.A user.Inner inner;"), code);
        assertTrue(code.contains("private org.acme.@com.example.A(\"v\") user.Inner other;"), code);

        // org.acme.user is a class there (an annotated outer type needs an inner class), not the generated class user.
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

        // BUG FIX: an annotation before or among the modifiers was not checked (it is no part of the recognized field type,
        // and a declaration beginning with one is not recognized at all), so javac rejected the accepted source.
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

    // BUG FIX: for an annotation class with malformed annotations (here two @Target annotations, written into the class
    // file), getAnnotation(Target.class) throws AnnotationFormatError, an Error that is no LinkageError, which failed the
    // generation. Its targets are unknown now: the annotation stays in front of the qualifier, as one that can't be loaded.
    @Test
    void anAnnotationClassWithMalformedAnnotationsIsNotResolved(@TempDir final Path directory) throws Exception {
        // A marker annotation whose descriptor has the length of Target's, so that the class file can be patched in place.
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

        try (URLClassLoader loader = new URLClassLoader(new URL[] { out.toUri().toURL() },
                JdbcCodeGenerationFieldTypeQualificationTest.class.getClassLoader())) {
            // The class file is malformed as intended.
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

    // An annotation qualified by the class itself names a member type the body declares, which javac accepts; one of
    // another package is not obscured; the arguments are no names to check.
    @Test
    void aFieldAnnotationQualifiedByTheClassNamingAMemberTypeIsAccepted(@TempDir final Path directory) throws Exception {
        final String body = "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public @interface Note { String value(); }\n"
                + "public static final String MAX = \"m\";\n@user.Note(user.MAX) private String note;\nprivate @com.example.A String other;";
        final String code = generateUser(body);

        assertTrue(code.contains(body), code);

        final Class<?> cls = compileAndLoad(directory, "user", code, ANNOTATION_SOURCE);
        assertEquals(List.of("user$Note"), List.of(cls.getDeclaredField("note").getAnnotations()[0].annotationType().getName()));
    }

    // ---- names of a converter result that are spelled with identifier-ignorable characters ----

    // Written with a cast: the zero-width space, which javac ignores inside an identifier (JLS 3.8).
    private static final String ZWSP = String.valueOf((char) 0x200B);

    // "@An<U+200B>no" names the annotation Anno the body declares, and "Str<U+200B>ing" is the name String. Both
    // were looked up as spelled: the annotation stayed before the qualifier (which javac rejects for a TYPE_USE-only
    // one), and the name was left unqualified (meaning the shadowing type).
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

        // What was emitted: javac rejects the annotation before the qualifier ...
        final String misplaced = code.replace("java.lang.@" + anno + " String id;", "@" + anno + " java.lang.String id;");
        assertFalse(misplaced.equals(code));
        final AssertionError failure = assertThrows(AssertionError.class,
                () -> compileAndLoad(directory.resolve("misplaced"), "com/landawn/abacus/jdbc/OrderHistory", misplaced));
        assertTrue(failure.getMessage().contains("error:"), failure.getMessage());

        // ... and reads the unqualified name as the shadowing member type.
        final Class<?> shadowed = compileAndLoad(directory.resolve("shadowed"), "com/landawn/abacus/jdbc/OrderHistory",
                code.replace("List<java.lang." + string + ">", "List<" + string + ">"));
        assertEquals("java.util.List<com.landawn.abacus.jdbc.OrderHistory$String>", shadowed.getDeclaredField("status").getGenericType().getTypeName());
    }

    // The same for a loadable annotation: it is loaded by the name javac reads, written qualified or through a requested
    // import of that spelling.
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

    // ---- an entity name of control characters only ----

    @Test
    void anEntityNameOfControlCharactersOnlyIsRejected() throws SQLException {
        // Written with casts: not blank for Strings.isBlank (no whitespace), but empty once the outer control characters are removed.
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

            // Validation comes first: also for a null result set / before the query is prepared.
            failure = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(name, null, config));
            assertTrue(failure.getMessage().contains("entityName"), failure.getMessage());

            // The table-name overloads reject such a name as well.
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(connection, name, config));
        }

        org.mockito.Mockito.verify(connection, org.mockito.Mockito.never()).prepareStatement(org.mockito.ArgumentMatchers.anyString());
    }

    // Outer control characters around a name are still removed, as in 4.10.0.
    @Test
    void outerControlCharactersAroundANameAreStillRemoved() {
        final String code = JdbcCodeGenerationUtil.generateEntityClass((char) 1 + "order_history" + (char) 0, resultSet,
                EntityCodeConfig.builder().className("OrderHistory").build());

        assertTrue(code.contains("@Table(name = \"order_history\")") || code.contains("@Table(\"order_history\")"), code);
    }

    // BUG FIX: DEL (U+007F) and the C1 controls (U+0080 to U+009F) are control characters too, but were neither removed
    // around the entity name nor counted by its check: with className set, an entity name made of them generated an
    // entity whose @Table name was that character. Written with casts.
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

        // Around a name they are removed: from the @Table name, and from the name the class name is derived from.
        for (final EntityCodeConfig withOrWithoutClassName : new EntityCodeConfig[] { config, EntityCodeConfig.builder().build() }) {
            final String code = JdbcCodeGenerationUtil.generateEntityClass((char) 0x7F + "order_history" + (char) 0x85 + " " + (char) 0x9F, resultSet,
                    withOrWithoutClassName);

            assertTrue(code.contains("@Table(name = \"order_history\")\npublic class OrderHistory {"), code);
        }
    }
}
