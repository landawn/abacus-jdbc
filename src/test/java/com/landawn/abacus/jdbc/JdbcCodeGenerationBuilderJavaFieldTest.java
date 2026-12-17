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
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;

/**
 * A field named {@code java} next to an array field breaks the {@code toString()} of Lombok's builder class, which prints
 * the array with {@code java.util.Arrays.toString(...)} ("int cannot be dereferenced") whatever {@code equals},
 * {@code hashCode} and {@code toString} the entity body declares. Such a body overriding all three was accepted with
 * {@code generateBuilder} and produced source that does not compile. Every rule is backed by a compilation with javac and
 * Lombok.
 */
class JdbcCodeGenerationBuilderJavaFieldTest extends JdbcCodeGenerationUtilTestSupport {

    private static final String OVERRIDES = "public boolean equals(Object o) { return o == this; }\npublic int hashCode() { return 1; }\n"
            + "public String toString() { return \"\"; }\n";

    // The mock columns: id BIGINT (long), created_at TIMESTAMP (java.sql.Timestamp), status VARCHAR (String).
    @BeforeEach
    void setUpMetadata() throws SQLException {
        setupFullGenerateEntityClassMock();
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
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        final String output = diagnostics.toString(StandardCharsets.UTF_8);

        if (exitCode == 0) {
            return "";
        }

        assertNotEquals("", output, "a failed compilation reports diagnostics");
        return output;
    }

    // BUG FIX (miss): the builder's toString() was not taken into account.
    @Test
    void aFieldNamedJavaIsRejectedNextToAnArrayFieldOfTheBuilder(@TempDir final Path directory) throws IOException {
        final String body = OVERRIDES + "private int java;\nprivate int[] values;";

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(true, body));
        assertTrue(failure.getMessage()
                .startsWith("Additional field 'java' in entity class 'OrderHistory' obscures top-level package 'java' in the code "
                        + "Lombok @Builder generates for additional field 'values' of type 'int[]'"),
                failure.getMessage());

        // javac rejects the source the check prevents: the same entity with the field renamed afterwards.
        final String code = generate(true, body.replace(" java;", " java0;")).replace("java0", "java");
        assertTrue(code.contains("private int java;"), code);
        assertNotEquals("", compile(directory, code), code);

        // Also a generated array field, a static field named java and a transient array field: all of them are in scope
        // in the builder class, and transient fields are builder fields.
        final IllegalArgumentException generatedArray = assertThrows(IllegalArgumentException.class,
                () -> generate(true, OVERRIDES + "private int java;", new FieldMapping("created_at", "data", byte[].class)));
        assertTrue(generatedArray.getMessage().contains("Lombok @Builder generates for generated field 'data' of type 'byte[]'"), generatedArray.getMessage());

        final String staticJava = OVERRIDES + "private static int java;\nprivate transient int[] values;";
        final IllegalArgumentException transientArray = assertThrows(IllegalArgumentException.class, () -> generate(true, staticJava));
        assertTrue(transientArray.getMessage().contains("Lombok @Builder generates for additional field 'values' of type 'int[]'"),
                transientArray.getMessage());

        final String transientCode = generate(true, staticJava.replace(" java;", " java0;")).replace("java0", "java");
        assertNotEquals("", compile(directory, transientCode), transientCode);
    }

    @ParameterizedTest
    @ValueSource(strings = { "@lombok.ToString.Exclude private int[] values;", "@lombok.Getter private int[] values;",
            "@lombok.Builder.Default private final int[] values = new int[0];" })
    void annotatedArraysStillAppearInTheBuilder(final String field, @TempDir final Path directory) throws IOException {
        final String body = OVERRIDES + "private int java;\n" + field;
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(true, body));
        assertTrue(failure.getMessage().contains("@Builder"));
        assertTrue(failure.getMessage().contains("java.util.Arrays.toString"));

        final String code = generate(true, body.replace(" java;", " java0;")).replace("java0", "java");
        final String output = compile(directory, code);
        assertTrue(output.contains("int cannot be dereferenced"), output);
    }

    // Still accepted where the builder prints no array field next to a field named java, or may not print at all.
    @ParameterizedTest
    @ValueSource(strings = { OVERRIDES + "private int java;", OVERRIDES + "private int java;\nprivate final int[] values = { 1 };",
            OVERRIDES + "private int java;\nprivate int[] values;\npublic static class OrderHistoryBuilder { public String toString() { return \"\"; } }" })
    void aFieldNamedJavaIsAcceptedWhereTheBuilderPrintsNoArray(final String body, @TempDir final Path directory) throws IOException {
        final String code = generate(true, body);

        assertTrue(code.contains(body), code);
        assertEquals("", compile(directory, code), body);
    }

    @Test
    void anArrayFieldNextToAFieldNamedJavaIsAcceptedWithoutBuilder(@TempDir final Path directory) throws IOException {
        final String body = OVERRIDES + "private int java;\nprivate int[] values;";
        final String code = generate(false, body);

        assertEquals("", compile(directory, code), body);
    }
}
