package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedConstruction;

import com.landawn.abacus.TestBase;

/**
 * A CSV export to a {@link File} closes the file writer it opened with the failure precedence of the rest of the class:
 * an ordinary close failure is suppressed on the export failure, and a {@link VirtualMachineError} takes precedence.
 */
class DataTransferUtilExportFileCloseTest extends TestBase {

    private static ResultSet resultSet(final SQLException readFailure) throws SQLException {
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("id");

        final ResultSet rs = mock(ResultSet.class);
        when(rs.getMetaData()).thenReturn(metadata);

        if (readFailure == null) {
            when(rs.next()).thenReturn(false);
        } else {
            when(rs.next()).thenThrow(readFailure);
        }

        return rs;
    }

    @Test
    void fatalWriterCloseFailureTakesPrecedenceOverTheExportFailure(@TempDir final Path directory) throws Exception {
        final SQLException readFailure = new SQLException("read failed");
        final OutOfMemoryError closeFailure = new OutOfMemoryError("close failed");
        final ResultSet rs = resultSet(readFailure);
        final File output = directory.resolve("rows.csv").toFile();

        try (MockedConstruction<FileWriter> writers = mockConstruction(FileWriter.class, (writer, context) -> doThrow(closeFailure).when(writer).close())) {
            final OutOfMemoryError thrown = assertThrows(OutOfMemoryError.class, () -> DataTransferUtil.exportCsv(rs, output));

            assertSame(closeFailure, thrown);
            assertArrayEquals(new Throwable[] { readFailure }, thrown.getSuppressed());
            assertEquals(1, writers.constructed().size());
            verify(writers.constructed().get(0)).close();
        }
    }

    @Test
    void ordinaryWriterCloseFailureIsSuppressedOnTheExportFailure(@TempDir final Path directory) throws Exception {
        final SQLException readFailure = new SQLException("read failed");
        final IOException closeFailure = new IOException("close failed");
        final ResultSet rs = resultSet(readFailure);
        final File output = directory.resolve("rows.csv").toFile();

        try (MockedConstruction<FileWriter> writers = mockConstruction(FileWriter.class, (writer, context) -> doThrow(closeFailure).when(writer).close())) {
            final SQLException thrown = assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(rs).to(output));

            assertSame(readFailure, thrown);
            assertArrayEquals(new Throwable[] { closeFailure }, thrown.getSuppressed());
        }
    }

    @Test
    void writerCloseFailureAfterASuccessfulExportIsReported(@TempDir final Path directory) throws Exception {
        final IOException closeFailure = new IOException("close failed");
        final ResultSet rs = resultSet(null);
        final File output = directory.resolve("rows.csv").toFile();

        try (MockedConstruction<FileWriter> writers = mockConstruction(FileWriter.class, (writer, context) -> doThrow(closeFailure).when(writer).close())) {
            final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, () -> DataTransferUtil.exportCsv(rs, output));

            assertSame(closeFailure, thrown.getCause());
        }
    }
}
