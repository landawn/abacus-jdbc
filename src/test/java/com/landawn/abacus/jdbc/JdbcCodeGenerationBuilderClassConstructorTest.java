package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;

/**
 * A constructor of a builder class the additional body declares neither stops Lombok from adding the builder methods
 * {@code wait(long)}/{@code equals(Object)} to that class, nor makes the class impossible to interpret: the other members
 * still decide which fields are exempt from the collision check.
 */
class JdbcCodeGenerationBuilderClassConstructorTest extends JdbcCodeGenerationUtilTestSupport {

    private String generate(final String body) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("OrderHistory").generateBuilder(true).additionalClassBodySource(body).build());
    }

    private static String compile(final Path directory, final String code) throws IOException {
        final Path source = directory.resolve("OrderHistory.java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        final String output = diagnostics.toString(StandardCharsets.UTF_8);

        return exitCode == 0 ? "" : "exit code " + exitCode + ": " + output;
    }

    @ParameterizedTest
    @ValueSource(strings = { "OrderHistoryBuilder() { }", "private OrderHistoryBuilder ( ) { }", "@Deprecated protected OrderHistoryBuilder() { }",
            "<T> OrderHistoryBuilder(T a, T b) { } public OrderHistoryBuilder() { }",
            "public <T extends Comparable<T>> OrderHistoryBuilder(T a) { } OrderHistoryBuilder() { }",
            "int other; OrderHistoryBuilder() { other = 1; } void reset() { }" })
    void aBuilderClassWithAConstructorIsStillChecked(final String members, @TempDir final Path directory) throws IOException {
        final String builder = "public static class OrderHistoryBuilder { " + members + " }\n";

        for (final String field : List.of("private long wait;", "private Object equals;")) {
            final String method = field.contains("wait") ? "Builder.wait(long)" : "Builder.equals(Object)";
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(builder + field));
            assertTrue(failure.getMessage().contains(method), failure.getMessage());

            // javac rejects the source the check prevents: the same entity with the field renamed afterwards.
            final String code = generate(builder + field.replace(";", "0;")).replace("wait0;", "wait;").replace("equals0;", "equals;");
            final String output = compile(directory, code);
            assertTrue(output.contains("cannot override"), output);
        }

        // A generated field is checked as well.
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(true)
                .customFieldMappings(List.of(new FieldMapping("id", "wait", long.class)))
                .additionalClassBodySource(builder)
                .build();
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
    }

    @Test
    void theOtherMembersNextToAConstructorStillExemptTheirFields(@TempDir final Path directory) throws IOException {
        final String body = "public static class OrderHistoryBuilder { OrderHistoryBuilder() { } "
                + "public OrderHistoryBuilder wait(Long w) { return this; } String equals; }\nprivate long wait; private Object equals;";
        final String code = generate(body);

        assertTrue(code.contains(body), code);
        assertEquals("", compile(directory, code));
    }
}
