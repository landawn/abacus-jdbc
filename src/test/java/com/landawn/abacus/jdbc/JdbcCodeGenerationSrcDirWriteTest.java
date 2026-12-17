package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.landawn.abacus.exception.UncheckedIOException;

/**
 * Writing the generated entity source to {@code EntityCodeConfig.srcDir}: a file system that prevents the write is
 * reported as {@link UncheckedIOException}, as documented, never as {@link IllegalArgumentException}.
 */
public class JdbcCodeGenerationSrcDirWriteTest extends JdbcCodeGenerationUtilTestSupport {
    private static final String QUERY = "SELECT * FROM order_history WHERE 1 > 2";

    @TempDir
    Path tempDir;

    @Test
    public void targetPathOccupiedByDirectoryIsUncheckedIOException() throws Exception {
        setupFullGenerateEntityClassMock();
        final Path target = Files.createDirectories(tempDir.resolve("pkg").resolve("OrderHistory.java"));
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .srcDir(tempDir.toString())
                .packageName("pkg")
                .className("OrderHistory")
                .build();

        final UncheckedIOException ex = assertThrows(UncheckedIOException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY, config));
        final IOException cause = assertInstanceOf(IOException.class, ex.getCause());
        assertTrue(cause.getMessage().contains(target.toFile().getAbsolutePath()), cause.getMessage());
        assertInstanceOf(IllegalArgumentException.class, cause.getCause());
        assertTrue(Files.isDirectory(target));
    }

    @Test
    public void srcDirOccupiedByRegularFileIsUncheckedIOException() throws Exception {
        setupFullGenerateEntityClassMock();
        final Path srcDir = Files.writeString(tempDir.resolve("not-a-directory"), "x");
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .srcDir(srcDir.toString())
                .className("OrderHistory")
                .build();

        final UncheckedIOException ex = assertThrows(UncheckedIOException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY, config));
        assertInstanceOf(IOException.class, ex.getCause());
        assertEquals("x", Files.readString(srcDir));
    }

    @Test
    public void missingPackageDirectoriesAreCreatedAndTheSourceIsWrittenAsUtf8() throws Exception {
        setupFullGenerateEntityClassMock();
        final Path srcDir = tempDir.resolve("src");
        assertFalse(Files.exists(srcDir));
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .srcDir(srcDir.toString())
                .packageName("com.example.entity")
                .className("OrderHistory")
                .additionalClassBodySource("    // café")
                .build();

        final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY, config);

        final Path file = srcDir.resolve("com/example/entity/OrderHistory.java");
        assertEquals(source, Files.readString(file, StandardCharsets.UTF_8));
        assertTrue(source.contains("café"));
    }
}
