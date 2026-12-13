package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;

/**
 * Entity code generation: names in the additional class body resolve inside the generated class (self-referencing
 * fields, a body-declared Lombok builder class, Unicode-escaped annotations), and the column label/name fallback.
 */
class JdbcCodeGenerationBodyResolutionTest extends JdbcCodeGenerationUtilTestSupport {

    // Backslash-u escapes are written as "\\u" here: javac would translate a real escape in this test source.
    private static final String ESCAPED_T = "\\u0054";

    @BeforeEach
    void setUpMetadata() throws SQLException {
        setupFullGenerateEntityClassMock();
    }

    private static void assertCompiles(final Path directory, final String className, final String code) throws IOException {
        final Path source = directory.resolve(className + ".java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = ToolProvider.getSystemJavaCompiler()
                .run(null, diagnostics, diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                        "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    // BUG FIX (false rejection, new in 4.10.1 development): an additional field whose simple type is the generated class
    // name was rejected as shadowing the java.lang type of that name ("Generated class name 'Record' shadows
    // java.lang.Record"). The user wrote that source inside the class, where the name means the class itself: a
    // self-reference that compiles, and generated before.
    @Tag("integration")
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = { "Record|private Record parent;", "Error|private java.util.List<Error> children;",
            "Error|private List<Error> children;", "Integer|private Integer extra;" })
    void additionalFieldsReferringToTheGeneratedClassAreAccepted(final String className, final String body, @TempDir final Path directory) throws IOException {
        final EntityCodeConfig config = EntityCodeConfig.builder().className(className).generateCopyMethod(true).additionalClassBodySource(body).build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("public class " + className), code);
        assertTrue(code.contains(body), code);
        assertCompiles(directory, className, code);
    }

    // The shadowing check stays for the generated fields (code the library emits): a generated String field inside a class
    // named String would refer to the class.
    @Test
    void generatedFieldTypesShadowedByTheClassNameAreStillRejected() {
        final EntityCodeConfig config = EntityCodeConfig.builder().className("String").additionalClassBodySource("private String note;").build();

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        assertTrue(
                failure.getMessage().contains("Generated class name 'String' shadows java.lang.String, which the type of generated field 'status' refers to"),
                failure.getMessage());
    }

    @Tag("integration")
    @Test
    void aQualifiedJavaLangTypeAndAnAnnotationStringDoNotReferToTheGeneratedClass(@TempDir final Path directory) throws IOException {
        final String body = "@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) @interface Label { String value(); }";
        final String fieldType = "java.lang. @Label(\"Error\") Error";
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("Error")
                .additionalClassBodySource(body)
                .fieldTypeConverter((table, field, column, type) -> "status".equals(field) ? fieldType : type)
                .build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertTrue(code.contains("private " + fieldType + " status;"), code);
        assertCompiles(directory, "Error", code);
    }

    @Test
    void unqualifiedJavaLangTypeIsCheckedAsJavacReadsIt() {
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("Error")
                .fieldTypeConverter((table, field, column, type) -> "status".equals(field) ? "java.util.List<Er" + (char) 0x200B + "ror>" : type)
                .build();

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        assertTrue(failure.getMessage().contains("shadows java.lang.Error"), failure.getMessage());
    }

    private static EntityCodeConfig waitFieldConfig(final String body) {
        return EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(true)
                .customFieldMappings(List.of(new FieldMapping("id", "wait", long.class)))
                .additionalClassBodySource(body)
                .build();
    }

    // BUG FIX (false rejection): Lombok completes a builder class the body declares (<className>Builder) and skips a builder
    // method whose name that class already declares. The additional-body check honored it, but a generated field "wait" of
    // type long was still rejected for Builder.wait(long) although the source compiles.
    @Tag("integration")
    @Test
    void aGeneratedWaitFieldIsAcceptedWhenTheBodyDeclaresTheBuilderClass(@TempDir final Path directory) throws IOException {
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                waitFieldConfig("public static class OrderHistoryBuilder { public OrderHistoryBuilder wait(Long w) { return this; } }"));

        assertTrue(code.contains("private long wait;"), code);
        assertCompiles(directory, "OrderHistory", code);
    }

    @Test
    void aGeneratedWaitFieldIsStillRejectedWithoutTheBodyBuilderClass() {
        for (final String body : List.of("private int other;", "public static class OtherBuilder { }",
                "@SuppressWarnings(\"class OrderHistoryBuilder\") void m() { }")) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, waitFieldConfig(body)), body);
            assertTrue(failure.getMessage()
                    .contains("Generated field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate "
                            + "Builder.wait(long), colliding with java.lang.Object.wait(long)"),
                    failure.getMessage());
        }

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, waitFieldConfig(null)));
        assertTrue(failure.getMessage().contains("Builder.wait(long)"), failure.getMessage());
    }

    // BUG FIX: the built-in import pruning scanned the raw source, so an annotation of the additional body written with a
    // Unicode escape (read by javac as @Type) lost its import and the source did not compile.
    @Tag("integration")
    @Test
    void aUnicodeEscapedBodyAnnotationKeepsItsImport(@TempDir final Path directory) throws IOException {
        final String body = "@" + ESCAPED_T + "ype(name = \"String\") private String note;";
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource(body).build());

        assertTrue(code.contains("import com.landawn.abacus.annotation.Type;"), code);
        assertTrue(code.contains(body), code); // the emitted source keeps the escape
        assertCompiles(directory, "OrderHistory", code);

        // An escaped annotation inside a string literal, and a plain body, still don't keep the import.
        for (final String other : List.of("private String note = \"@" + ESCAPED_T + "ype\";", "private String note;")) {
            final String otherCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource(other).build());
            assertFalse(otherCode.contains("import com.landawn.abacus.annotation.Type;"), otherCode);
        }
    }

    // The label is used as it is whenever it is non-empty (as query-result mapping keys on it, see
    // JdbcUtil.getColumnLabel), so a whitespace-only label is rejected even with a valid column name; only a null or empty
    // label falls back to the column name.
    @Test
    void aBlankLabelIsRejectedAndOnlyANullOrEmptyLabelFallsBackToTheName() throws SQLException {
        when(resultSetMetaData.getColumnLabel(3)).thenReturn(" ");
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null));
        assertTrue(failure.getMessage().contains("Column at index 3 has a null or blank name/label"), failure.getMessage());

        for (final String emptyLabel : new String[] { "", null }) {
            when(resultSetMetaData.getColumnLabel(3)).thenReturn(emptyLabel);
            assertTrue(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null).contains("private String status;"));
        }

        when(resultSetMetaData.getColumnLabel(3)).thenReturn(null);
        when(resultSetMetaData.getColumnName(3)).thenReturn("  ");
        failure = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null));
        assertTrue(failure.getMessage().contains("Column at index 3 has a null or blank name/label"), failure.getMessage());
    }
}
