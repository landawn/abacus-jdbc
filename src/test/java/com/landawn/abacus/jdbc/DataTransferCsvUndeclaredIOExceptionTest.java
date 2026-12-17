package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.sql.SQLException;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.util.Throwables;

/**
 * An {@link IOException} thrown without being declared by a CSV import's parameter setter (Kotlin, a sneaky throw)
 * propagates as itself from every {@code importCsv}/{@code importCsvFrom} overload, as it does from {@code importData} and
 * {@code copy}; only opening, reading or closing the CSV source reports one as {@link UncheckedIOException}. The File
 * overloads wrapped it in an {@code UncheckedIOException}, and so did the Reader overloads.
 */
class DataTransferCsvUndeclaredIOExceptionTest extends DataTransferUtilTestSupport {

    private static final String SQL = "INSERT INTO t (id) VALUES (?)";

    @SuppressWarnings("unchecked")
    private static <X extends Throwable> void throwUndeclared(final Throwable failure) throws X {
        throw (X) failure;
    }

    @FunctionalInterface
    interface FileImport {
        long run(DataTransferCsvUndeclaredIOExceptionTest test, File file, Throwables.BiConsumer<PreparedQuery, String[], SQLException> setter)
                throws Exception;
    }

    @SuppressWarnings("deprecation")
    static Stream<Arguments> fileImports() {
        return Stream.of( //
                Arguments.of("importCsv(File, DataSource, String, setter)", (FileImport) (t, f, s) -> DataTransferUtil.importCsv(f, t.mockDataSource, SQL, s)),
                Arguments.of("importCsv(File, Connection, String, int, long, setter)",
                        (FileImport) (t, f, s) -> DataTransferUtil.importCsv(f, t.mockConnection, SQL, 10, 0, s)),
                Arguments.of("importCsv(File, PreparedStatement, setter)", (FileImport) (t, f, s) -> DataTransferUtil.importCsv(f, t.mockPreparedStatement, s)),
                Arguments.of("importCsv(File, Predicate, PreparedStatement, int, long, setter)",
                        (FileImport) (t, f, s) -> DataTransferUtil.importCsv(f, row -> true, t.mockPreparedStatement, 10, 0, s)),
                Arguments.of("importCsvFrom(File).to(DataSource, String)",
                        (FileImport) (t, f, s) -> DataTransferUtil.importCsvFrom(f).parameterSetter(s).to(t.mockDataSource, SQL)),
                Arguments.of("importCsvFrom(File).to(Connection, String)",
                        (FileImport) (t, f, s) -> DataTransferUtil.importCsvFrom(f).parameterSetter(s).to(t.mockConnection, SQL)),
                Arguments.of("importCsvFrom(File).to(PreparedStatement)",
                        (FileImport) (t, f, s) -> DataTransferUtil.importCsvFrom(f).parameterSetter(s).to(t.mockPreparedStatement)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("fileImports")
    void fileImport_setterThrowsUndeclaredIOException_propagatesAsItselfAndClosesTheFile(final String name, final FileImport fileImport) throws Exception {
        final File file = File.createTempFile("undeclared_io", ".csv");
        file.deleteOnExit();
        Files.write(file.toPath(), List.of("id", "1", "2"));
        final IOException failure = new IOException("undeclared binding failure");

        final IOException thrown = assertThrows(IOException.class, () -> fileImport.run(this, file, (query, row) -> {
            if ("2".equals(row[0])) {
                throwUndeclared(failure);
            }

            query.setInt(1, Integer.parseInt(row[0]));
        }));

        assertSame(failure, thrown);
        // The queued first row is discarded, the statement is left to its owner.
        verify(mockPreparedStatement).clearBatch();
        // On Windows an open reader would keep the file from being deleted.
        Files.delete(file.toPath());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("fileImports")
    void fileImport_succeeds_importsEveryRowAndClosesTheFile(final String name, final FileImport fileImport) throws Exception {
        final File file = File.createTempFile("undeclared_io_ok", ".csv");
        file.deleteOnExit();
        Files.write(file.toPath(), List.of("id", "1", "2"));

        assertEquals(2, fileImport.run(this, file, (query, row) -> query.setInt(1, Integer.parseInt(row[0]))));

        Files.delete(file.toPath());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("fileImports")
    void fileImport_missingFile_throwsUncheckedIOException(final String name, final FileImport fileImport) throws Exception {
        final File missing = File.createTempFile("undeclared_io_missing", ".csv");
        assertTrue(missing.delete());

        final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, () -> fileImport.run(this, missing, (query, row) -> {
            throw new AssertionError("Nothing must be bound");
        }));

        assertTrue(thrown.getCause() instanceof FileNotFoundException, String.valueOf(thrown.getCause()));
        verify(mockDataSource, never()).getConnection();
        verify(mockPreparedStatement, never()).addBatch();
    }

    @SuppressWarnings("deprecation")
    @Test
    void readerImport_setterThrowsUndeclaredIOException_propagatesAsItself() throws Exception {
        final IOException failure = new IOException("undeclared binding failure");
        final Throwables.BiConsumer<PreparedQuery, String[], SQLException> setter = (query, row) -> throwUndeclared(failure);

        assertSame(failure, assertThrows(IOException.class, () -> DataTransferUtil.importCsv(new StringReader("id\n1\n"), mockPreparedStatement, setter)));
        assertSame(failure, assertThrows(IOException.class,
                () -> DataTransferUtil.importCsv(new StringReader("id\n1\n"), row -> true, mockPreparedStatement, 10, 0, setter)));
        assertSame(failure, assertThrows(IOException.class, () -> DataTransferUtil.importCsv(new StringReader("id\n1\n"), mockDataSource, SQL, setter)));
        assertSame(failure, assertThrows(IOException.class,
                () -> DataTransferUtil.importCsvFrom(new StringReader("id\n1\n")).parameterSetter(setter).to(mockPreparedStatement)));
    }

    @Test
    void clearingPendingRowsRethrowsTheBindingInterruptionWithoutSettingTheFlag() throws SQLException {
        final InterruptedException failure = new InterruptedException("binding");
        doAnswer(call -> {
            throw failure;
        }).when(mockPreparedStatement).clearBatch();

        try {
            final StringReader input = new StringReader("id\n1\n2\n");
            assertSame(failure, assertThrows(InterruptedException.class, () -> DataTransferUtil.importCsvFrom(input).parameterSetter((query, row) -> {
                if ("2".equals(row[0])) {
                    throwUndeclared(failure);
                }
                query.setInt(1, 1);
            }).to(mockPreparedStatement)));
            verify(mockPreparedStatement).clearBatch();
            assertEquals(0, failure.getSuppressed().length);
            assertFalse(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    // A failure of the Reader itself is still reported as the declared UncheckedIOException.
    @Test
    void readerImport_readFails_throwsUncheckedIOException() throws Exception {
        final IOException readFailure = new IOException("read failed");
        final Reader reader = new Reader() {
            @Override
            public int read(final char[] target, final int offset, final int length) throws IOException {
                throw readFailure;
            }

            @Override
            public void close() {
            }
        };

        final UncheckedIOException thrown = assertThrows(UncheckedIOException.class,
                () -> DataTransferUtil.importCsv(reader, mockPreparedStatement, (query, row) -> query.setInt(1, 1)));

        assertSame(readFailure, thrown.getCause());
        verify(mockPreparedStatement, never()).addBatch();
    }

    /** A reader with no data whose {@code close()} throws {@code closeFailure}, also an undeclared checked exception. */
    private static Reader readerFailingOnClose(final Throwable closeFailure) {
        return new Reader() {
            @Override
            public int read(final char[] target, final int offset, final int length) {
                return -1;
            }

            @Override
            public void close() throws IOException {
                throwUndeclared(closeFailure);
            }
        };
    }

    // The File overloads open the file reader themselves, so a reader failing on close cannot be passed through the public API;
    // the close helper they share is called reflectively.
    private static void closeCsvFileReader(final Reader reader, final Throwable primaryFailure) throws Throwable {
        final Method method = DataTransferUtil.class.getDeclaredMethod("closeCsvFile", java.io.Closeable.class, Throwable.class);
        method.setAccessible(true);

        try {
            method.invoke(null, reader, primaryFailure);
        } catch (final InvocationTargetException e) {
            throw e.getCause();
        }
    }

    static Stream<Arguments> closeFailures() {
        return Stream.of(Arguments.of("IOException", new IOException("close failed")),
                Arguments.of("RuntimeException", new IllegalStateException("close failed")), Arguments.of("Error", new Error("close failed")),
                Arguments.of("undeclared SQLException", new SQLException("close failed")),
                Arguments.of("undeclared InterruptedException", new InterruptedException("close failed")));
    }

    // After a successful import an IOException from closing the file is reported as UncheckedIOException, and any other close
    // failure propagates as itself (an undeclared InterruptedException, propagating, leaves the interrupt flag alone).
    @ParameterizedTest(name = "{0}")
    @MethodSource("closeFailures")
    void closeCsvFileReader_afterSuccessfulImport_reportsTheCloseFailure(final String name, final Throwable closeFailure) {
        try {
            final Throwable thrown = assertThrows(Throwable.class, () -> closeCsvFileReader(readerFailingOnClose(closeFailure), null));

            if (closeFailure instanceof IOException) {
                assertTrue(thrown instanceof UncheckedIOException, String.valueOf(thrown));
                assertSame(closeFailure, thrown.getCause());
            } else {
                assertSame(closeFailure, thrown);
            }

            assertFalse(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void closeCsvFileReader_preservesImportFailureOnFatalClose() {
        final SQLException read = new SQLException("read failed");
        final InternalError fatal = new InternalError("close failed");
        assertSame(fatal, assertThrows(InternalError.class, () -> closeCsvFileReader(readerFailingOnClose(fatal), read)));
        assertEquals(List.of(read), List.of(fatal.getSuppressed()));
    }

    // Ordinary close failures are suppressed on the import failure. A suppressed interruption restores the interrupt flag.
    @ParameterizedTest(name = "{0}")
    @MethodSource("closeFailures")
    void closeCsvFileReader_afterFailedImport_suppressesTheCloseFailure(final String name, final Throwable closeFailure) throws Throwable {
        final SQLException importFailure = new SQLException("import failed");

        try {
            closeCsvFileReader(readerFailingOnClose(closeFailure), importFailure);

            assertEquals(List.of(closeFailure), List.of(importFailure.getSuppressed()));
            assertEquals(closeFailure instanceof InterruptedException, Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    // A reader whose close() rethrows the import's failure leaves it without suppressing it on itself (which threw
    // IllegalArgumentException "Self-suppression not permitted" instead).
    @Test
    void closeCsvFileReader_closeRethrowsTheImportFailure_keepsItPrimaryWithoutSelfSuppression() throws Throwable {
        final IOException importFailure = new IOException("read failed");

        closeCsvFileReader(readerFailingOnClose(importFailure), importFailure);

        assertEquals(0, importFailure.getSuppressed().length);
    }

    @Test
    void rethrowingAnImportInterruptionDoesNotRestoreItTwice() throws Throwable {
        final InterruptedException failure = new InterruptedException("import");
        try {
            closeCsvFileReader(readerFailingOnClose(failure), failure);
            assertFalse(Thread.currentThread().isInterrupted());
            assertEquals(0, failure.getSuppressed().length);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void closeCsvFileReader_closeSucceeds_closesTheReaderAndAddsNothing() throws Throwable {
        final StringReader reader = new StringReader("id\n1\n");
        final SQLException importFailure = new SQLException("import failed");

        closeCsvFileReader(reader, importFailure);

        assertEquals(0, importFailure.getSuppressed().length);
        // A closed StringReader rejects reads.
        assertThrows(IOException.class, reader::read);
        closeCsvFileReader(new StringReader(""), null);
    }
}
