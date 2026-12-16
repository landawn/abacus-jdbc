package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;

/**
 * A comment at the end of a requested import must not swallow the semicolon the generator appends. Matching already
 * ends such a comment at the end of the entry, so the emitted import is terminated the same way: a line comment by a
 * line break, an unclosed block comment by closing it.
 */
class JdbcCodeGenerationImportCommentTerminatorTest extends JdbcCodeGenerationUtilTestSupport {

    private static final String BODY = "private LocalDate since;";

    private String generate(final String importEntry) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("OrderHistory").classNamesToImport(List.of(importEntry)).additionalClassBodySource(BODY).build());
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

    @Test
    void unclosedBlockComment_isClosedBeforeTheSemicolon() {
        final String code = generate("java.time.LocalDate /* legacy");
        assertTrue(code.contains("import java.time.LocalDate /* legacy */;\n"), code);
    }

    @Test
    void unclosedBlockCommentContainingSlashPair_isClosedBeforeTheSemicolon() {
        final String code = generate("java.time.LocalDate /* see // notes");
        assertTrue(code.contains("import java.time.LocalDate /* see // notes */;\n"), code);
    }

    @Test
    void unclosedBlockCommentOfOnlyAStar_isClosedBeforeTheSemicolon() {
        final String code = generate("java.time.LocalDate /**");
        assertTrue(code.contains("import java.time.LocalDate /** */;\n"), code);
    }

    @Test
    void lineComment_movesTheSemicolonToTheNextLine() {
        final String code = generate("java.time.LocalDate // legacy");
        assertTrue(code.contains("import java.time.LocalDate // legacy\n;\n"), code);

        // A block-comment opener inside a line comment opens nothing.
        final String nested = generate("java.time.LocalDate // legacy /* x");
        assertTrue(nested.contains("import java.time.LocalDate // legacy /* x\n;\n"), nested);
    }

    @Test
    void closedBlockComment_isEmittedUnchanged() {
        final String code = generate("java.time.LocalDate /* legacy */");
        assertTrue(code.contains("import java.time.LocalDate /* legacy */;\n"), code);

        final String slashPair = generate("java.time.LocalDate /* a // b */");
        assertTrue(slashPair.contains("import java.time.LocalDate /* a // b */;\n"), slashPair);
    }

    @Tag("integration")
    @Test
    void everyTerminatedSpelling_compiles(@TempDir final Path directory) throws IOException {
        for (final String entry : List.of("java.time.LocalDate /* legacy", "java.time.LocalDate /* see // notes", "java.time.LocalDate /**",
                "java.time.LocalDate // legacy", "java.time.LocalDate // legacy /* x", "java.time.LocalDate /* legacy */")) {
            assertEquals("", compile(directory, generate(entry)), entry);
        }
    }
}
