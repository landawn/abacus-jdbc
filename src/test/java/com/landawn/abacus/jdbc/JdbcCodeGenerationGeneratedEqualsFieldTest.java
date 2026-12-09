package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;

/**
 * A generated {@code java.lang.Object} field named {@code equals} with {@code generateBuilder}: {@code Builder.equals(Object)}
 * collides with {@code java.lang.Object.equals(Object)}. A type named {@code Object} declared in the body or imported through
 * {@code classNamesToImport} doesn't change that: the field is then emitted as {@code java.lang.Object} (it keeps the column's
 * type) and still rejected. Only a field of the user's own {@code Object} type has an overloading builder method.
 */
class JdbcCodeGenerationGeneratedEqualsFieldTest extends JdbcCodeGenerationUtilTestSupport {

    private static final String EQUALS_FIELD = "private Object equals;";

    @BeforeEach
    void setUpMetadata() throws SQLException {
        setupFullGenerateEntityClassMock();
        // A JAVA_OBJECT column named equals is emitted as "private Object equals;".
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("equals");
        when(resultSetMetaData.getColumnName(3)).thenReturn("equals");
        when(resultSetMetaData.getColumnType(3)).thenReturn(Types.JAVA_OBJECT);
        when(resultSetMetaData.getColumnClassName(3)).thenReturn("java.lang.Object");
    }

    private String generate(final String body, final List<String> classNamesToImport) {
        return generate("OrderHistory", body, classNamesToImport);
    }

    private String generate(final String className, final String body, final List<String> classNamesToImport) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config(className, body, classNamesToImport));
    }

    private static EntityCodeConfig config(final String className, final String body, final List<String> classNamesToImport) {
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .packageName("com.landawn.abacus.jdbc")
                .className(className)
                .generateBuilder(true)
                .additionalClassBodySource(body)
                .build();

        if (classNamesToImport != null) {
            config.setClassNamesToImport(classNamesToImport);
        }

        return config;
    }

    private static void assertCompiles(final Path directory, final String code, final String... otherSources) throws IOException {
        final List<String> args = new ArrayList<>(List.of("-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.resolve("out").toString()));
        final Path source = directory.resolve("src/com/landawn/abacus/jdbc/OrderHistory.java");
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
        final int exitCode = ToolProvider.getSystemJavaCompiler().run(null, diagnostics, diagnostics, args.toArray(new String[0]));
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
        assertTrue(Files.exists(directory.resolve("out/com/landawn/abacus/jdbc/OrderHistory$OrderHistoryBuilder.class")), "Lombok builder generated");
    }

    private static void assertEqualsCollisionRejected(final String type, final Runnable generation) {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, generation::run);
        assertTrue(failure.getMessage()
                .contains("Generated field 'equals' of type '" + type + "' in entity class 'OrderHistory' causes Lombok @Builder to "
                        + "generate Builder.equals(Object), colliding with java.lang.Object.equals(Object)"),
                failure.getMessage());
    }

    // BUG FIX (miss, and wrong field type): with a type named Object in scope, the generated field was emitted as
    // "private Object equals;" of that type (not the column's java.lang.Object) and accepted. It is now emitted as
    // java.lang.Object, whose Builder.equals(java.lang.Object) collides with Object.equals(Object): rejected.
    @ParameterizedTest
    @ValueSource(strings = { "public static class Object { }", "enum Object { A }", "private int other; static final class Object { }" })
    void aGeneratedEqualsFieldIsRejectedWhenTheBodyDeclaresAnObjectType(final String body) {
        assertEqualsCollisionRejected("java.lang.Object", () -> generate(body, null));
    }

    @Test
    void aGeneratedEqualsFieldIsRejectedWhenAnotherObjectTypeIsImported() {
        assertEqualsCollisionRejected("java.lang.Object", () -> generate(null, List.of("com.example.Object")));
        assertEqualsCollisionRejected("java.lang.Object", () -> generate(null, List.of(" com.example.Object ")));
    }

    // A converter returning no type (null or "") gets java.lang.Object, emitted qualified: rejected whatever Object denotes.
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aGeneratedJavaLangObjectEqualsFieldIsRejectedWhileObjectIsShadowed(final boolean nullType) {
        final EntityCodeConfig config = config("OrderHistory", null, List.of("com.acme.Object"));
        config.setFieldTypeConverter((entity, field, column, type) -> "equals".equals(field) ? (nullType ? null : "") : type);

        assertEqualsCollisionRejected("java.lang.Object", () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));

        config.setClassNamesToImport(null);
        config.setAdditionalClassBodySource("public static class Object { }");
        assertEqualsCollisionRejected("java.lang.Object", () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
    }

    // A customFieldMappings field of type java.lang.Object is emitted qualified too.
    @Test
    void aMappedEqualsFieldIsRejectedWhenTheBodyDeclaresAnObjectType() throws SQLException {
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("status");
        when(resultSetMetaData.getColumnName(3)).thenReturn("status");
        when(resultSetMetaData.getColumnType(3)).thenReturn(Types.VARCHAR);
        when(resultSetMetaData.getColumnClassName(3)).thenReturn("java.lang.String");

        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(true)
                .customFieldMappings(List.of(new FieldMapping("status", "equals", Object.class)))
                .additionalClassBodySource("public static class Object { }")
                .build();

        assertEqualsCollisionRejected("java.lang.Object", () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));

        config.setAdditionalClassBodySource("public static class MyObject { }");
        assertEqualsCollisionRejected("Object", () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
    }

    // A field of the user's own Object type (a qualified name returned by the converter) only overloads equals: accepted.
    @Test
    void aGeneratedEqualsFieldOfTheOwnObjectTypeIsAccepted(@TempDir final Path directory) throws IOException {
        final EntityCodeConfig config = config("OrderHistory", null, List.of("com.example.Object"));
        config.setFieldTypeConverter((entity, field, column, type) -> "equals".equals(field) ? "com.example.Object" : type);

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("private com.example.Object equals;"), code);
        assertCompiles(directory, code, "com/example/Object.java", "package com.example;\n\npublic class Object {\n}\n");
    }

    @Test
    void aGeneratedEqualsFieldIsStillRejectedWhileObjectMeansJavaLangObject() {
        assertEqualsCollisionRejected("Object", () -> generate(null, null));

        for (final String body : List.of("private int other;", "public static class MyObject { }", "@SuppressWarnings(\"class Object\") void m() { }")) {
            assertEqualsCollisionRejected("Object", () -> generate(body, null));
        }

        assertEqualsCollisionRejected("Object", () -> generate(null, List.of("java.lang.Object")));
        assertEqualsCollisionRejected("Object", () -> generate(null, List.of("com.example.MyObject")));
    }

    // Without the builder, the shadowed field is accepted and keeps the column's type.
    @Test
    void aGeneratedObjectFieldIsEmittedQualifiedWithoutBuilder() {
        final EntityCodeConfig config = config("OrderHistory", "public static class Object { }", null);
        config.setGenerateBuilder(false);

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("private java.lang.Object equals;"), code);
        assertTrue(!code.contains(EQUALS_FIELD), code);
    }

    // A body type named Object doesn't exempt a generated wait field either.
    @Test
    void aGeneratedWaitFieldIsStillRejectedWhenTheBodyDeclaresAnObjectType() {
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(true)
                .customFieldMappings(List.of(new FieldMapping("id", "wait", long.class)))
                .additionalClassBodySource("public static class Object { }")
                .build();

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        assertTrue(failure.getMessage()
                .contains("Generated field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate " + "Builder.wait(long)"),
                failure.getMessage());
    }

    // In a class named Object, a generated Object field refers to the class itself: still rejected, by the shadowing check.
    @Test
    void aGeneratedObjectFieldInAClassNamedObjectIsStillRejected() {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate("Object", null, null));
        assertTrue(failure.getMessage().contains("Generated class name 'Object' shadows java.lang.Object"), failure.getMessage());
    }
}
