package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;

/**
 * Covers projection validation, copy parameter binding and resource ownership when metadata is missing.
 */
class DataTransferUtilExportColumnsAndCopySetterTest extends DataTransferUtilTestSupport {

    private static final List<String> COLUMNS_WITH_NULL = Arrays.asList("id", null);

    // ---- null export column names are rejected before any database work

    @Test
    void builderColumnsRejectsANullNameBeforeAConnectionIsObtained() {
        final DataTransferUtil.CsvExportBuilder builder = DataTransferUtil.exportCsvFrom(mockDataSource, "SELECT id, name FROM users");

        assertThrows(IllegalArgumentException.class, () -> builder.columns(COLUMNS_WITH_NULL));

        verifyNoInteractions(mockDataSource);
    }

    @Test
    void builderColumnsRejectsANullNameBeforeTheConnectionIsUsed() {
        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.exportCsvFrom(mockConnection, "SELECT id, name FROM users").columns(COLUMNS_WITH_NULL).to(new StringWriter()));

        verifyNoInteractions(mockConnection);
    }

    @Test
    void builderColumnsAcceptsNullEmptyAndNonNullNames() throws Exception {
        final DataTransferUtil.CsvExportBuilder builder = DataTransferUtil.exportCsvFrom(mockDataSource, "SELECT id FROM users");

        builder.columns(null).columns(List.of()).columns(List.of("id"));

        verifyNoInteractions(mockDataSource);
    }

    @Test
    @SuppressWarnings("deprecation")
    void connectionExportRejectsANullColumnNameBeforeTheStatementIsPrepared(@TempDir final Path directory) throws Exception {
        final File output = directory.resolve("users.csv").toFile();

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsv(mockConnection, "SELECT id, name FROM users", COLUMNS_WITH_NULL, output));

        verify(mockConnection, never()).prepareStatement(anyString());
        verify(mockConnection, never()).prepareStatement(anyString(), anyInt(), anyInt());
        assertEquals(false, output.exists());
    }

    @Test
    @SuppressWarnings("deprecation")
    void statementExportRejectsANullColumnNameBeforeTheStatementIsExecuted(@TempDir final Path directory) throws Exception {
        final File output = directory.resolve("users.csv").toFile();

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsv(mockPreparedStatement, COLUMNS_WITH_NULL, output));

        verify(mockPreparedStatement, never()).executeQuery();
        assertEquals(false, output.exists());
    }

    @Test
    @SuppressWarnings("deprecation")
    void resultSetExportStillRejectsANullColumnNameBeforeWriting() throws Exception {
        final StringWriter output = new StringWriter();

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsv(mockResultSet, COLUMNS_WITH_NULL, output));

        assertEquals("", output.toString());
    }

    @Test
    void missingMetadataLeavesExistingCsvAndBorrowedCursorUntouched(@TempDir final Path directory) throws Exception {
        final Path output = Files.writeString(directory.resolve("users.csv"), "existing data");
        when(mockResultSet.getMetaData()).thenReturn(null);

        assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(mockResultSet).to(output.toFile()));

        assertEquals("existing data", Files.readString(output));
        verify(mockResultSet, never()).next();
        verify(mockResultSet, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void missingMetadataCannotQueuePreviouslyBoundValues(final boolean useColumnGetter) throws SQLException {
        final PreparedStatement target = mock(PreparedStatement.class);
        target.setInt(1, 999);
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getMetaData()).thenReturn(null);
        final var copy = DataTransferUtil.copyFrom(mockPreparedStatement);
        if (useColumnGetter) {
            copy.parameterSetter(DataTransferUtil.newResultSetParameterSetter(ResultSet::getInt));
        }

        // Treating missing metadata as zero columns would submit the old parameter once for each source row.
        assertThrows(SQLException.class, () -> copy.to(target));

        verify(target, never()).addBatch();
        verify(target, never()).executeBatch();
        verify(target, never()).clearBatch();
        verify(target, never()).close();
        verify(mockPreparedStatement, never()).close();
        verify(mockResultSet).close();
    }

    @Test
    void setterRetriesMetadataAfterAFailedLookupOnTheSameCursor() throws SQLException {
        final PreparedQuery query = mock(PreparedQuery.class);
        final var setter = DataTransferUtil.newResultSetParameterSetter(ResultSet::getInt);
        when(mockResultSet.getMetaData()).thenReturn(null, mockResultSetMetaData);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSet.getInt(1)).thenReturn(42);

        assertThrows(SQLException.class, () -> setter.accept(query, mockResultSet));
        verifyNoInteractions(query);
        setter.accept(query, mockResultSet);

        verify(query).setObject(1, 42);
        verify(mockResultSet, times(2)).getMetaData();
    }

    // Xerial SQLite implements both JDBC interfaces on a single object and reuses it across executions.
    private interface SelfDescribingCursor extends ResultSet, ResultSetMetaData {
    }

    @Test
    void setterTracksWidthChangesWhenTheCursorIsItsOwnMetadata() throws SQLException {
        final SelfDescribingCursor cursor = mock(SelfDescribingCursor.class);
        when(cursor.getMetaData()).thenReturn(cursor);
        when(cursor.getColumnCount()).thenReturn(1, 2, 1);
        when(cursor.getInt(1)).thenReturn(11);
        when(cursor.getInt(2)).thenReturn(22);
        final PreparedQuery query = mock(PreparedQuery.class);
        final var setter = DataTransferUtil.newResultSetParameterSetter(ResultSet::getInt);

        setter.accept(query, cursor);
        setter.accept(query, cursor);
        setter.accept(query, cursor);

        verify(query, times(3)).setObject(1, 11);
        verify(query).setObject(2, 22);
        verify(cursor).getMetaData();
        verify(cursor, never()).getRow();

        // Switching back to an ordinary cursor restores the one-lookup-per-result-set path.
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        setter.accept(query, mockResultSet);
        setter.accept(query, mockResultSet);
        verify(mockResultSetMetaData).getColumnCount();
    }

    @Test
    void failedWidthRefreshCannotBindThePreviousRowAndIsRetried() throws SQLException {
        final SelfDescribingCursor cursor = mock(SelfDescribingCursor.class);
        final SQLException failure = new SQLException("column count unavailable");
        when(cursor.getMetaData()).thenReturn(cursor);
        when(cursor.getColumnCount()).thenReturn(1).thenThrow(failure).thenReturn(2);
        when(cursor.getInt(1)).thenReturn(11);
        when(cursor.getInt(2)).thenReturn(22);
        final PreparedQuery query = mock(PreparedQuery.class);
        final var setter = DataTransferUtil.newResultSetParameterSetter(ResultSet::getInt);

        setter.accept(query, cursor);
        assertSame(failure, assertThrows(SQLException.class, () -> setter.accept(query, cursor)));
        setter.accept(query, cursor);

        verify(query, times(2)).setObject(1, 11);
        verify(query).setObject(2, 22);
    }

    // ---- default copy parameter setter

    // Every copy reads its rows through the result set of JdbcUtil.executeQuery, which reads a java.sql.Date of a column whose
    // metadata class is java.sql.Timestamp as a Timestamp (the time of day would be lost otherwise), whatever the database
    // product: the default setter binds such a value as a Timestamp on Oracle and on every other database alike.
    @ParameterizedTest
    @ValueSource(strings = { "Oracle", "MySQL", "PostgreSQL" })
    void defaultCopySetterBindsADateOfATimestampColumnAsTimestampOnEveryDatabase(final String productName) throws Exception {
        final Date date = Date.valueOf("2024-05-06");
        final Timestamp timestamp = Timestamp.valueOf("2024-05-06 07:08:09");
        final List<Object> bound = new ArrayList<>();
        final PreparedStatement insertStmt = insertStatementRecordingBoundValuesTo(bound);
        twoRowDateSource(productName, "java.sql.Timestamp", date, timestamp);

        assertEquals(2L, DataTransferUtil.copyFrom(mockPreparedStatement).to(insertStmt));

        assertEquals(List.of(timestamp, timestamp), bound);
        verify(insertStmt, times(2)).addBatch();
    }

    // The same through the positional copy(...) overload, whose default setter is the same one.
    @ParameterizedTest
    @ValueSource(strings = { "Oracle", "MySQL" })
    @SuppressWarnings("deprecation")
    void positionalCopyBindsADateOfATimestampColumnAsTimestampOnEveryDatabase(final String productName) throws Exception {
        final Date date = Date.valueOf("2024-05-06");
        final Timestamp timestamp = Timestamp.valueOf("2024-05-06 07:08:09");
        final List<Object> bound = new ArrayList<>();
        final PreparedStatement insertStmt = insertStatementRecordingBoundValuesTo(bound);
        final Connection targetConn = mock(Connection.class);
        when(targetConn.prepareStatement("INSERT INTO t (d) VALUES (?)")).thenReturn(insertStmt);
        twoRowDateSource(productName, "java.sql.Timestamp", date, timestamp);

        assertEquals(2L, DataTransferUtil.copy(mockConnection, "SELECT d FROM s", 0, targetConn, "INSERT INTO t (d) VALUES (?)", 10));

        assertEquals(List.of(timestamp, timestamp), bound);
    }

    // A java.sql.Date of a DATE column stays a date, on Oracle too.
    @ParameterizedTest
    @ValueSource(strings = { "Oracle", "MySQL", "PostgreSQL" })
    void defaultCopySetterBindsADateOfADateColumnAsDateOnEveryDatabase(final String productName) throws Exception {
        final Date date = Date.valueOf("2024-05-06");
        final Timestamp timestamp = Timestamp.valueOf("2024-05-06 07:08:09");
        final List<Object> bound = new ArrayList<>();
        final PreparedStatement insertStmt = insertStatementRecordingBoundValuesTo(bound);
        twoRowDateSource(productName, "java.sql.Date", date, timestamp);

        assertEquals(2L, DataTransferUtil.copyFrom(mockPreparedStatement).to(insertStmt));

        assertEquals(List.of(date, date), bound);
        verify(mockResultSet, never()).getTimestamp(1);
    }

    /** An insert statement whose {@code setObject}/{@code setTimestamp}/{@code setDate} calls record the bound value. */
    private PreparedStatement insertStatementRecordingBoundValuesTo(final List<Object> bound) throws SQLException {
        final PreparedStatement insertStmt = mock(PreparedStatement.class);
        final Answer<Void> record = invocation -> {
            bound.add(invocation.getArgument(1));
            return null;
        };

        doAnswer(record).when(insertStmt).setObject(anyInt(), any());
        doAnswer(record).when(insertStmt).setObject(anyInt(), any(), anyInt());
        doAnswer(record).when(insertStmt).setTimestamp(anyInt(), any());
        doAnswer(record).when(insertStmt).setDate(anyInt(), any());
        when(insertStmt.executeBatch()).thenReturn(new int[] { 1, 1 });
        when(insertStmt.getConnection()).thenReturn(mockConnection);
        return insertStmt;
    }

    /** Two rows of one column whose value is read as {@code date} by {@code getObject}/{@code getDate} and as {@code timestamp} by {@code getTimestamp}. */
    private void twoRowDateSource(final String productName, final String metadataClassName, final Date date, final Timestamp timestamp) throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn(productName);
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(mockResultSet.getStatement()).thenReturn(mockPreparedStatement);
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("d");
        when(mockResultSetMetaData.getColumnClassName(1)).thenReturn(metadataClassName);
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn(date);
        when(mockResultSet.getDate(1)).thenReturn(date);
        when(mockResultSet.getTimestamp(1)).thenReturn(timestamp);
    }
}
