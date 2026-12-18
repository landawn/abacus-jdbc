package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;

/**
 * An annotation applicable to {@code TYPE_USE} also applies to class declarations (JLS 9.6.4.1), so it can be the generated
 * class's table annotation. It was rejected with "cannot target TYPE" although the generated source compiles.
 */
public class JdbcCodeGenerationTypeUseTableAnnotationTest extends JdbcCodeGenerationUtilTestSupport {

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE_USE)
    public @interface TypeUseTable {
        String name();
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE_USE)
    public @interface TypeUseColumn {
        String name();
    }

    @Test
    void aTypeUseAnnotationIsAcceptedAsTheTableAnnotation(@TempDir final Path directory) throws SQLException, IOException {
        setupFullGenerateEntityClassMock();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("OrderHistory").tableAnnotationClass(TypeUseTable.class).build());

        assertTrue(code.contains("@" + TypeUseTable.class.getCanonicalName() + "(name = \"order_history\")\npublic class OrderHistory"), code);
        assertEquals("", compile(directory, code), code);
    }

    // On a field the annotation would apply to the field's type, which can't be annotated before a qualified name.
    @Test
    void aTypeUseOnlyAnnotationIsStillRejectedAsTheColumnAnnotation() throws SQLException {
        setupFullGenerateEntityClassMock();

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history",
                resultSet, EntityCodeConfig.builder().className("OrderHistory").columnAnnotationClass(TypeUseColumn.class).build()));
        assertTrue(failure.getMessage().contains("cannot target FIELD"), failure.getMessage());
    }

    /** Compiles the source with Lombok and returns the compiler output, empty if it compiled. */
    private static String compile(final Path directory, final String code) throws IOException {
        final Path source = directory.resolve("OrderHistory.java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        return exitCode == 0 ? "" : diagnostics.toString(StandardCharsets.UTF_8);
    }
}
