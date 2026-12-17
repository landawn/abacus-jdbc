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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;

/**
 * Lombok completes a builder class the additional body declares, and still adds its {@code toString()} (which prints the
 * array fields with {@code java.util.Arrays.toString(...)}) unless that class declares one. Any declared builder class
 * disabled the check for a field named {@code java} next to an array field, so an empty {@code OrderHistoryBuilder { }}
 * was accepted and the generated class did not compile ("int cannot be dereferenced"). Every rule is backed by a
 * compilation with javac and Lombok.
 */
class JdbcCodeGenerationBuilderClassToStringTest extends JdbcCodeGenerationUtilTestSupport {

    private static final String OVERRIDES = "public boolean equals(Object o) { return o == this; }\npublic int hashCode() { return 1; }\n"
            + "public String toString() { return \"\"; }\n";

    private static final String FIELDS = "private int java;\nprivate int[] values;\n";

    // The mock columns: id BIGINT (long), created_at TIMESTAMP (java.sql.Timestamp), status VARCHAR (String).
    @BeforeEach
    void setUpMetadata() throws SQLException {
        setupFullGenerateEntityClassMock();
    }

    private String generate(final String body) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("OrderHistory").generateBuilder(true).additionalClassBodySource(body).build());
    }

    /** Compiles the source with Lombok and returns the compiler output, empty if it compiled. */
    private static String compile(final Path directory, final String code) throws IOException {
        final Path source = directory.resolve("OrderHistory.java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        final String output = diagnostics.toString(StandardCharsets.UTF_8);

        if (exitCode == 0) {
            return "";
        }

        assertNotEquals("", output, "a failed compilation reports diagnostics");
        return output;
    }

    // BUG FIX (miss): a declared builder class without toString() of its own skipped the builder check.
    @ParameterizedTest
    @ValueSource(strings = { "public static class OrderHistoryBuilder { }", "public static class OrderHistoryBuilder {\n}",
            "public static class OrderHistoryBuilder implements java.io.Serializable { }",
            "@Deprecated public static class OrderHistoryBuilder extends Object { public String toString(int i) { return \"\"; } }",
            "public static class OrderHistoryBuilder { public String describe() { return \"\"; } }",
            "public static class OrderHistoryBuilder { public String toString(int indent) { return \"\"; } }",
            "public static class OrderHistoryBuilder { @lombok.experimental.Tolerate public String toString(Object... args) { return \"\"; } }",
            "public static class OrderHistoryBuilder { static class Inner { public String toString() { return \"\"; } } }" })
    void aBuilderClassWithoutItsOwnToStringIsRejected(final String builderClass, @TempDir final Path directory) throws IOException {
        final String body = OVERRIDES + FIELDS + builderClass;

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(body));
        assertTrue(failure.getMessage()
                .startsWith("Additional field 'java' in entity class 'OrderHistory' obscures top-level package 'java' in the code "
                        + "Lombok @Builder generates for additional field 'values' of type 'int[]'"),
                failure.getMessage());

        // javac rejects the source the check prevents: the same entity with the field renamed afterwards.
        final String code = generate(body.replace(" java;", " java0;")).replace("java0", "java");
        assertTrue(code.contains("private int java;") && code.contains(builderClass), code);
        final String output = compile(directory, code);
        assertTrue(output.contains("int cannot be dereferenced"), output);
    }

    // Still accepted: the builder class declares its own toString(), so Lombok generates none.
    @ParameterizedTest
    @ValueSource(strings = { "public static class OrderHistoryBuilder { public String toString() { return \"\"; } }",
            "public static class OrderHistoryBuilder { public String toString(Object... args) { return \"\"; } }",
            "public static class OrderHistoryBuilder { public String toString(OrderHistoryBuilder this) { return \"\"; } }",
            "public static class OrderHistoryBuilder implements java.io.Serializable { @Override public String toString() { return \"b\"; } }",
            "public static class OrderHistoryBuilder extends Object { @Override public String toString() { return \"b\"; } }",
            "@Deprecated public static class OrderHistoryBuilder { @Override public String toString() { return \"b\"; } }",
            "public static class OrderHistoryBuilder {\n    private int other;\n\n    @Override\n    public String toString( ) {\n        return \"b\";\n    }\n}" })
    void aBuilderClassDeclaringItsOwnToStringIsAccepted(final String builderClass, @TempDir final Path directory) throws IOException {
        final String body = OVERRIDES + FIELDS + builderClass;
        final String code = generate(body);

        assertTrue(code.contains(builderClass), code);
        assertEquals("", compile(directory, code), body);
    }
}
