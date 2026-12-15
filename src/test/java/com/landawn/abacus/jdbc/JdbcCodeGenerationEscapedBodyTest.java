package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;

/**
 * Entity code generation: the additional class body is read as javac reads it (Unicode escapes translated before the
 * field recognition for {@code copy()}, imports and the {@code @AllArgsConstructor} decision), and the simple name
 * {@code Object} in the body of a class named {@code Object} denotes the class itself for the Lombok collision check.
 */
class JdbcCodeGenerationEscapedBodyTest extends JdbcCodeGenerationUtilTestSupport {

    // Backslash-u escapes are written as "\\u" here: javac would translate a real escape in this test source.
    private static final String QUOTE = "\\u0022";

    @BeforeEach
    void setUpMetadata() throws SQLException {
        setupFullGenerateEntityClassMock();
    }

    private static void assertCompiles(final Path directory, final String className, final String code) throws IOException {
        final Path source = directory.resolve(className + ".java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    private static EntityCodeConfig.EntityCodeConfigBuilder builder(final String className, final String body) {
        return EntityCodeConfig.builder().className(className).additionalClassBodySource(body);
    }

    // BUG FIX (false rejection, new in 4.10.1 development): inside a class named Object, the simple name Object means the
    // class itself, so Builder.equals(Object) only overloads equals(java.lang.Object), and the source compiles.
    @ParameterizedTest
    @ValueSource(strings = { "private Object equals;", "private Object equals[];", "private int other;\nprivate Object equals, more;" })
    void anObjectFieldNamedEqualsIsAcceptedInAClassNamedObject(final String body, @TempDir final Path directory) throws IOException {
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, builder("Object", body).generateBuilder(true).build());

        assertTrue(code.contains("public class Object"), code);
        assertTrue(code.contains(body), code);
        assertCompiles(directory, "Object", code);
    }

    // The other collisions stay checked in a class named Object, and Builder.equals(Object) in any other class.
    @Test
    void otherCollisionsAreStillRejected() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history",
                resultSet, builder("Object", "private long wait;").generateBuilder(true).build()));
        assertTrue(
                failure.getMessage()
                        .contains("Additional field 'wait' of type 'long' in entity class 'Object' causes Lombok @Builder to generate " + "Builder.wait(long)"),
                failure.getMessage());

        failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, builder("Object", "private int Class;").build()));
        assertTrue(failure.getMessage().contains("Additional field 'Class' of type 'int' in entity class 'Object' causes Lombok @Data to generate getClass()"),
                failure.getMessage());

        for (final String className : List.of("Objects", "OrderHistory")) {
            failure = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    builder(className, "private Object equals;").generateBuilder(true).build()));
            assertTrue(
                    failure.getMessage().contains("causes Lombok @Builder to generate Builder.equals(Object), colliding with java.lang.Object.equals(Object)"),
                    failure.getMessage());
        }
    }

    // BUG FIX (false rejection): the up-front field check read the raw body, where a ',' in a string literal delimited by
    // escaped quotes split off a malformed declarator: "Cannot parse field declaration".
    @Test
    void aStringLiteralDelimitedByEscapedQuotesIsAccepted(@TempDir final Path directory) throws IOException {
        final String body = "private String s = " + QUOTE + "a,b" + QUOTE + ";";
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                builder("OrderHistory", body).generateCopyMethod(true).build());

        assertTrue(code.contains(body), code); // the emitted source keeps the escapes
        assertTrue(code.contains("copy.s = this.s;"), code);
        assertFalse(code.contains("copy.b"), code);
        assertCompiles(directory, "OrderHistory", code);
    }

    // BUG FIX (uncompilable source): copy() assigned a "field" parsed from the content of a string literal delimited by
    // escaped quotes ("copy.wait = this.wait;"), which does not exist.
    @Test
    void theContentOfAStringLiteralDelimitedByEscapedQuotesGetsNoCopyAssignment(@TempDir final Path directory) throws IOException {
        final String body = "private String s = " + QUOTE + "; private long wait;" + QUOTE + ";";
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                builder("OrderHistory", body).generateCopyMethod(true).build());

        assertTrue(code.contains("copy.s = this.s;"), code);
        assertFalse(code.contains("copy.wait"), code);
        assertCompiles(directory, "OrderHistory", code);
    }

    // Escaped names and types are recognized by what they denote: the copy() assignment and the java.util import.
    @Test
    void escapedNamesAndTypesAreRecognized(@TempDir final Path directory) throws IOException {
        final String body = "private int \\u0061bc;\nprivate \\u004cist<String> tags;";
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                builder("OrderHistory", body).generateCopyMethod(true).build());

        assertTrue(code.contains("copy.abc = this.abc;"), code);
        assertTrue(code.contains("import java.util.List;"), code);
        assertCompiles(directory, "OrderHistory", code);
    }

    @Tag("integration")
    @Test
    void translatedBackslashesCountWhenDecidingWhetherToEndALineComment(@TempDir final Path directory) throws IOException {
        final String slash = "\\u005c";
        final String newline = "\\u000a";
        final String body = "// " + slash + newline + " private int direct;\n" + "// " + slash + "\\" + newline + " private int visible;\n" + "// " + slash
                + "\\\\" + newline + " private int hidden;\n" + "// " + slash + slash + "\\" + newline + " private int alsoHidden;";
        final String source = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                builder("OrderHistory", body).generateCopyMethod(true).build());

        assertTrue(source.contains(body), source);
        assertTrue(source.contains("copy.direct = this.direct;"), source);
        assertTrue(source.contains("copy.visible = this.visible;"), source);
        assertFalse(source.contains("copy.hidden"), source);
        assertFalse(source.contains("copy.alsoHidden"), source);
        assertCompiles(directory, "OrderHistory", source);
    }

    @Test
    void aMalformedEscapeDoesNotHideTheNextDeclaration() {
        final String body = "// incomplete \\uu00xz\nprivate int next;";
        final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                builder("OrderHistory", body).generateCopyMethod(true).build());

        assertTrue(generated.contains(body), generated);
        assertTrue(generated.contains("copy.next = this.next;"), generated);
    }

    // A declaration that is malformed once the escapes are translated is still rejected up front.
    @Test
    void aMalformedTranslatedDeclarationIsStillRejected() {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, builder("OrderHistory", "private int a, \\u0031b;").build()));
        assertTrue(failure.getMessage().contains("Cannot parse field declaration in additionalClassBodySource"), failure.getMessage());
    }

    // BUG FIX (uncompilable source): with every column excluded, a constant whose string literal is delimited by escaped
    // quotes (and contains a ';') kept @AllArgsConstructor next to @NoArgsConstructor: two no-argument constructors.
    @Test
    void aConstantDelimitedByEscapedQuotesDropsAllArgsConstructorWithoutColumns(@TempDir final Path directory) throws IOException {
        final String body = "private static final String S = " + QUOTE + "a; b" + QUOTE + ";";
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                builder("OrderHistory", body).excludedFields(List.of("id", "created_at", "status")).build());

        assertFalse(code.contains("@AllArgsConstructor"), code);
        assertCompiles(directory, "OrderHistory", code);

        // BUG FIX (uncompilable source): an instance field that only the raw source puts into a string literal (javac ends
        // the literal at the escaped quote) needs the constructor @Builder calls; @AllArgsConstructor was dropped.
        final String withField = "private static final String S = \"x" + QUOTE + "; private int b; //\";";
        final String fieldCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                builder("OrderHistory", withField).generateBuilder(true).excludedFields(List.of("id", "created_at", "status")).build());

        assertTrue(fieldCode.contains("@AllArgsConstructor"), fieldCode);
        assertCompiles(directory, "OrderHistory", fieldCode);
    }
}
