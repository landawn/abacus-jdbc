package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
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
 * A field named {@code java} obscures the top-level package {@code java} (JLS 6.4.2) in the expressions of the code Lombok
 * generates for the entity: {@code java.lang.Float.compare(...)}/{@code java.lang.Double.compare(...)} for a {@code float}
 * or {@code double} field and {@code java.util.Arrays.equals(...)}/{@code toString(...)} for an array field ("float cannot
 * be dereferenced"). A class named {@code java} was rejected, but such a field (a column named {@code java}, or a field of
 * the additional body) produced source that does not compile. It is rejected now, but only when the entity has a field
 * whose generated code is affected: without one the class compiles. Every rule is backed by a compilation with javac and
 * Lombok.
 */
class JdbcCodeGenerationJavaNamedFieldTest extends JdbcCodeGenerationUtilTestSupport {

    // The mock columns: id BIGINT (long), created_at TIMESTAMP (java.sql.Timestamp), status VARCHAR (String).
    @BeforeEach
    void setUpMetadata() throws SQLException {
        setupFullGenerateEntityClassMock();
    }

    private String generate(final String body, final FieldMapping... mappings) {
        return generate(true, body, mappings);
    }

    private String generate(final boolean generateBuilder, final String body, final FieldMapping... mappings) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .className("OrderHistory")
                        .generateBuilder(generateBuilder)
                        .customFieldMappings(List.of(mappings))
                        .additionalClassBodySource(body)
                        .build());
    }

    /** Compiles the source with Lombok and returns the compiler output, empty if it compiled. */
    private static String compile(final Path directory, final String code) throws IOException {
        final Path source = directory.resolve("OrderHistory.java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = ToolProvider.getSystemJavaCompiler()
                .run(null, diagnostics, diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                        "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        final String output = diagnostics.toString(StandardCharsets.UTF_8);

        if (exitCode == 0) {
            return "";
        }

        assertNotEquals("", output, "a failed compilation reports diagnostics");
        return output;
    }

    /** Asserts that the configuration is rejected, and that javac rejects the source it would otherwise produce. */
    private void assertRejectedLikeJavac(final Path directory, final String expectedMessageFragment, final String body, final FieldMapping... mappings)
            throws IOException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(body, mappings), body);
        assertTrue(failure.getMessage().contains(expectedMessageFragment), failure.getMessage());
        assertTrue(failure.getMessage().contains("obscures top-level package 'java' in the code Lombok @Data generates for "), failure.getMessage());

        // The same entity with the field named java0, renamed afterwards.
        final List<FieldMapping> renamed = new ArrayList<>();

        for (final FieldMapping mapping : mappings) {
            renamed.add("java".equals(mapping.fieldName()) ? new FieldMapping(mapping.columnName(), "java0", mapping.fieldType()) : mapping);
        }

        final String code = generate(body == null ? null : body.replace(" java;", " java0;").replace(" java =", " java0 ="),
                renamed.toArray(new FieldMapping[0])).replace("java0", "java");
        assertTrue(code.contains(" java;") || code.contains(" java ="), code);
        assertNotEquals("", compile(directory, code), code);
    }

    @Test
    void aGeneratedFieldNamedJavaIsRejectedNextToAFloatDoubleOrArrayField(@TempDir final Path directory) throws IOException {
        final String message = "Generated field 'java' for column 'status' in entity class 'OrderHistory' obscures top-level package 'java'";

        assertRejectedLikeJavac(directory, message, null, new FieldMapping("status", "java", null), new FieldMapping("id", "score", double.class));
        assertRejectedLikeJavac(directory, message, null, new FieldMapping("status", "java", float.class));
        assertRejectedLikeJavac(directory, message, null, new FieldMapping("status", "java", null), new FieldMapping("created_at", "data", byte[].class));
        assertRejectedLikeJavac(directory, message, null, new FieldMapping("status", "java", null), new FieldMapping("id", "tags", String[][].class));
        // The float, double or array field may be one of the additional body.
        assertRejectedLikeJavac(directory, message, "private float ratio;", new FieldMapping("status", "java", null));
        assertRejectedLikeJavac(directory, message, "double ratio = 1.5d, other;", new FieldMapping("status", "java", null));
        assertRejectedLikeJavac(directory, message, "private java.util.List<String> names[];", new FieldMapping("status", "java", null));

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> generate(null, new FieldMapping("status", "java", null), new FieldMapping("id", "score", double.class)));
        assertTrue(failure.getMessage().contains("generated field 'score' of type 'double'"), failure.getMessage());
        assertTrue(failure.getMessage().endsWith("Override EntityCodeConfig.fieldNameConverter or customFieldMappings"), failure.getMessage());
    }

    // The name javac reads counts: "ja<U+200B>va" declares the field java.
    @Test
    void aGeneratedFieldNamedJavaWithAnIgnorableCharacterIsRejected() {
        final String name = "ja" + (char) 0x200B + "va";
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> generate(null, new FieldMapping("status", name, null), new FieldMapping("id", "score", double.class)));

        assertTrue(failure.getMessage().contains("Generated field 'java' for column 'status'"), failure.getMessage());
    }

    @Test
    void anAdditionalFieldNamedJavaIsRejectedNextToAFloatDoubleOrArrayField(@TempDir final Path directory) throws IOException {
        final String message = "Additional field 'java' in entity class 'OrderHistory' obscures top-level package 'java'";

        assertRejectedLikeJavac(directory, message, "private int java;", new FieldMapping("id", "score", double.class));
        assertRejectedLikeJavac(directory, message, "private int java;\nprivate float ratio;");
        assertRejectedLikeJavac(directory, message, "String java = \"x\"; @Deprecated private double ratio;");
        // A static field or constant named java obscures the package as well.
        assertRejectedLikeJavac(directory, message, "private static final int java = 1;\nprivate long[] counts;");
        // A transient array is still printed by toString().
        assertRejectedLikeJavac(directory, message, "private String java;\nprivate transient int[] cache;");
        // Lombok generates equals/hashCode unless the body declares one of them, and toString unless it declares that.
        assertRejectedLikeJavac(directory, message, "private int java;\nprivate double[] ratios;\npublic String toString() { return \"\"; }");
        assertRejectedLikeJavac(directory, message,
                "private int java;\nprivate double[] ratios;\npublic boolean equals(Object o) { return o == this; }\npublic int hashCode() { return 1; }");
        assertRejectedLikeJavac(directory, message, "private int java;\nprivate double ratio;\npublic String toString() { return \"\"; }");

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate("private int java;\nprivate float ratio;"));
        assertTrue(failure.getMessage().contains("additional field 'ratio' of type 'float'"), failure.getMessage());
        assertTrue(failure.getMessage().endsWith("Rename the field in EntityCodeConfig.additionalClassBodySource"), failure.getMessage());
    }

    // BUG FIX: any method named equals, hashCode, toString or canEqual counted as keeping Lombok from generating those
    // methods. Lombok skips equals/hashCode only for an equals that can be called with one argument or a hashCode that can
    // be called without arguments, toString only for a toString() callable without arguments, ignores a method annotated
    // @Tolerate, and a canEqual replaces only its own canEqual: these bodies were accepted, and javac rejected the source
    // ("int cannot be dereferenced").
    @Test
    void methodsLombokDoesNotTakeForItsOwnDontExemptTheFields(@TempDir final Path directory) throws IOException {
        final String message = "Additional field 'java' in entity class 'OrderHistory' obscures top-level package 'java'";

        // canEqual only.
        assertRejectedLikeJavac(directory, message, "private int java;\nprivate double[] ratios;\n"
                + "protected boolean canEqual(final Object other) { return other instanceof OrderHistory; }\npublic String toString() { return \"\"; }");
        // A static equals of two parameters, next to toString().
        assertRejectedLikeJavac(directory, message,
                "private int java;\nprivate double ratio;\npublic static boolean equals(Object a, Object b) { return a == b; }\n"
                        + "public String toString() { return \"\"; }");
        // A static hashCode of one parameter.
        assertRejectedLikeJavac(directory, message, "private int java;\nprivate float ratio;\npublic static int hashCode(int value) { return value; }");
        // An equals without parameters.
        assertRejectedLikeJavac(directory, message, "private int java;\nprivate double ratio;\npublic boolean equals() { return false; }");
        // toString(int) next to equals/hashCode: Lombok still generates toString(), which prints the array.
        assertRejectedLikeJavac(directory, message, "private int java;\nprivate long[] counts;\npublic boolean equals(Object o) { return o == this; }\n"
                + "public int hashCode() { return 1; }\npublic String toString(int indent) { return \"\"; }");
        // A method annotated @Tolerate is ignored by Lombok.
        assertRejectedLikeJavac(directory, message,
                "private int java;\nprivate double ratio;\n@lombok.experimental.Tolerate public static boolean equals(Object... others) { return false; }");
        // Written with the class name of classNamesToImport counts as well.
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        EntityCodeConfig.builder()
                                .className("OrderHistory")
                                .classNamesToImport(List.of("lombok.experimental.Tolerate"))
                                .additionalClassBodySource(
                                        "private int java;\nprivate double ratio;\n@Tolerate public static boolean equals(Object... others) { return false; }")
                                .build()));
        assertTrue(failure.getMessage().contains(message), failure.getMessage());
    }

    // BUG FIX: a generated field whose name begins with '$' counted as a float, double or array field, although Lombok
    // leaves it out of equals, hashCode and toString (as it does a body field of such a name, which was not counted).
    @Test
    void aGeneratedDollarFieldIsNotCounted(@TempDir final Path directory) throws IOException {
        for (final Class<?> type : List.of(byte[].class, double.class, float.class)) {
            final String code = generate(null, new FieldMapping("status", "java", null), new FieldMapping("created_at", "$data", type));

            assertTrue(code.contains("    private String java;"), code);
            assertTrue(code.contains("    private " + type.getSimpleName() + " $data;"), code);
            assertEquals("", compile(directory, code), code);
        }

        // Without the '$' the field is counted.
        assertRejectedLikeJavac(directory, "Generated field 'java' for column 'status'", null, new FieldMapping("status", "java", null),
                new FieldMapping("created_at", "data", byte[].class));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void generatedDollarFieldsDoNotProduceTwoNoArgConstructors(final boolean builder, @TempDir final Path directory) throws IOException {
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("OrderHistory").fieldNameConverter((table, column) -> "$" + column).generateBuilder(builder).build());
        assertTrue(code.contains("    private String $status;"), code);
        assertEquals("", compile(directory, code), code);
    }

    // BUG FIX: a member type named java obscures the package java throughout the class body (JLS 6.4.2), as a class named
    // java does: Lombok's @java.lang.SuppressWarnings on the methods it generates did not compile. It is rejected now.
    @Test
    void aMemberTypeNamedJavaIsRejected(@TempDir final Path directory) throws IOException {
        for (final String member : List.of("static class java { }", "public interface java { }", "enum java { A }", "record java(int a) { }",
                "public @interface java { }", "public static class ja" + (char) 0x200B + "va { }")) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(false, member), member);

            assertTrue(failure.getMessage().contains("Additional member type 'java' in entity class 'OrderHistory' obscures top-level package 'java'"),
                    failure.getMessage());
            assertTrue(failure.getMessage().endsWith("Rename the type in EntityCodeConfig.additionalClassBodySource"), failure.getMessage());
        }

        // What javac makes of it.
        final String code = generate(false, "static class java0 { }").replace("java0", "java");
        assertTrue(compile(directory, code).contains("cannot find symbol"), code);

        // Another name, or a type named java nested in a member type, obscures nothing Lombok generates for the entity.
        for (final String member : List.of("static class Java { }", "static class javax { }", "public static class Holder { static class java { } }")) {
            final String accepted = generate(false, member);

            assertTrue(accepted.contains(member), accepted);
            assertEquals("", compile(directory, accepted), member);
        }
    }

    // Without a field whose generated code refers to java.* in an expression, the class compiles and is accepted.
    @Test
    void aGeneratedFieldNamedJavaIsAcceptedWhereItBreaksNothing(@TempDir final Path directory) throws IOException {
        // long, java.sql.Timestamp and String fields; a qualified field type is no expression.
        String code = generate("private java.util.List<java.lang.String> names;", new FieldMapping("status", "java", null));
        assertTrue(code.contains("    private String java;"), code);
        assertEquals("", compile(directory, code));

        // Boxed Float/Double fields are compared with equals().
        code = generate("private Double ratio;\nprivate java.lang.Float other;", new FieldMapping("status", "java", null),
                new FieldMapping("id", "score", Double.class));
        assertEquals("", compile(directory, code));

        // A field named lombok obscures nothing Lombok generates.
        code = generate("private float ratio;", new FieldMapping("status", "lombok", null), new FieldMapping("id", "score", double.class));
        assertTrue(code.contains("    private String lombok;"), code);
        assertEquals("", compile(directory, code));

        // Neither does a field of another name.
        code = generate("private float[] ratios;", new FieldMapping("status", "javax", null), new FieldMapping("id", "Java", double.class));
        assertEquals("", compile(directory, code));
    }

    // Skip on doubt: fields Lombok leaves out of the generated methods, and methods the body declares itself. (Generated
    // without @Builder, whose own toString() prints every array field of the builder: that is not checked.)
    @ParameterizedTest
    @ValueSource(strings = {
            // A static field has no part in equals/hashCode/toString; neither has a field named with a leading '$'.
            "private int java;\nprivate static double RATE = 1.5d;\nprivate static final byte[] EMPTY = { };", "private int java;\nprivate double $ratio;",
            // A transient float/double is left out of equals/hashCode, and toString() needs no java.* for it.
            "private int java;\nprivate transient double ratio;",
            // A Lombok annotation may exclude the field.
            "private int java;\n@lombok.EqualsAndHashCode.Exclude private double ratio;",
            "private int java;\n@lombok.EqualsAndHashCode.Exclude @lombok.ToString.Exclude private byte[] data;",
            // The body's own equals/hashCode keep Lombok from generating them: a float/double field is then unaffected.
            "private int java;\nprivate double ratio;\npublic boolean equals(Object o) { return o == this; }\npublic int hashCode() { return 1; }",
            // With toString() too, an array field is unaffected as well.
            "private int java;\nprivate double[] ratios;\npublic boolean equals(Object o) { return o == this; }\npublic int hashCode() { return 1; }\n"
                    + "public String toString() { return \"\"; }",
            // Members of a nested type are no fields of the entity.
            "private int java;\npublic static class Nested { double ratio; byte[] data; }", "public static class Nested { int java; }\nprivate double ratio;",
            // A varargs equals can be called with one argument: Lombok generates neither equals nor hashCode next to it.
            "private int java;\nprivate double ratio;\npublic boolean equals(Object... others) { return false; }",
            // Nor next to an equals with a receiver parameter, and a varargs hashCode/toString count as callable without
            // arguments.
            "private int java;\nprivate double[] ratios;\npublic boolean equals(OrderHistory this, Object o) { return o == this; }\n"
                    + "public int hashCode(int... seeds) { return 1; }\npublic String toString(String... parts) { return \"\"; }" })
    void anAdditionalFieldNamedJavaIsAcceptedWhereLombokGeneratesNoAffectedCode(final String body, @TempDir final Path directory) throws IOException {
        final String code = generate(false, body);

        assertTrue(code.contains(body), code);
        assertEquals("", compile(directory, code), body);
    }
}
