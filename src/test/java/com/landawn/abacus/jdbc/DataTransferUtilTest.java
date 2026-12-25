package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Throwables;

class DataTransferUtilTest extends DataTransferUtilTestSupport {

    private static final String INSERT_SQL = "INSERT INTO t VALUES (?)";
    private static final String SELECT_SQL = "SELECT id FROM s";
    private static final Throwables.BiConsumer<PreparedQuery, String[], SQLException> CSV_ROW_SETTER = (q, row) -> q.setString(1, row[0]);

    // ===== API & Builder Contracts =====

    @Test
    public void testFluentBuildersAreCanonicalApi() throws NoSuchMethodException {
        assertFalse(DataTransferUtil.class.getMethod("importFrom", Dataset.class).isAnnotationPresent(Deprecated.class));
        assertFalse(DataTransferUtil.DatasetImportBuilder.class.getMethod("columns", Collection.class).isAnnotationPresent(Deprecated.class));
        assertFalse(DataTransferUtil.DatasetImportBuilder.class.getMethod("batchInterval", Duration.class).isAnnotationPresent(Deprecated.class));
        assertFalse(
                DataTransferUtil.DatasetImportBuilder.class.getMethod("parameterSetter", Throwables.BiConsumer.class).isAnnotationPresent(Deprecated.class));

        assertTrue(DataTransferUtil.class.getMethod("importData", Dataset.class, Collection.class, Connection.class, String.class, int.class, long.class)
                .isAnnotationPresent(Deprecated.class));
        assertFalse(DataTransferUtil.class.getMethod("importData", Dataset.class, DataSource.class, String.class).isAnnotationPresent(Deprecated.class));
    }

    // ===== Batch Interval & Timing =====

    @Test
    public void testBatchIntervalTooLargeForMillisecondsIsRejectedAsIllegalArgument() {
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyFrom(mockPreparedStatement).batchInterval(Duration.ofSeconds(Long.MAX_VALUE)));
    }

    private static long intervalOf(final Object builder) throws ReflectiveOperationException {
        final Field field = builder.getClass().getDeclaredField("batchIntervalInMillis");
        field.setAccessible(true);
        return field.getLong(builder);
    }

    @Test
    void everyBuilderRoundsASubMillisecondDelayUpToOneMillisecond() throws Exception {
        final Duration delay = Duration.ofNanos(500_000);

        assertEquals(1L, intervalOf(DataTransferUtil.importFrom(Dataset.rows(List.of("a"), new Object[][] { { 1 } })).batchInterval(delay)));
        assertEquals(1L, intervalOf(DataTransferUtil.importFrom(List.of("x").iterator()).batchInterval(delay)));
        assertEquals(1L, intervalOf(DataTransferUtil.copyFrom(mock(DataSource.class), "SELECT 1").batchInterval(delay)));
        assertEquals(1L, intervalOf(DataTransferUtil.copyFrom(mock(Connection.class), "SELECT 1").batchInterval(delay)));
        assertEquals(1L, intervalOf(DataTransferUtil.copyFrom(mock(PreparedStatement.class)).batchInterval(Duration.ofNanos(1))));
        assertEquals(1L, intervalOf(DataTransferUtil.copyTable(mock(DataSource.class), "src").batchInterval(delay)));
        assertEquals(1L, intervalOf(DataTransferUtil.copyTable(mock(Connection.class), "src").batchInterval(delay)));
    }

    @Test
    void zeroAndWholeMillisecondDelaysAreUnchanged() throws Exception {
        assertEquals(0L, intervalOf(DataTransferUtil.copyFrom(mock(PreparedStatement.class)).batchInterval(Duration.ZERO)));
        assertEquals(3L, intervalOf(DataTransferUtil.copyFrom(mock(PreparedStatement.class)).batchInterval(Duration.ofMillis(3))));
        // Only a delay that would otherwise truncate to zero is rounded; longer ones keep truncating.
        assertEquals(1L, intervalOf(DataTransferUtil.copyFrom(mock(PreparedStatement.class)).batchInterval(Duration.ofNanos(1_999_999))));
    }

    @Test
    void subMillisecondDelayPausesBetweenBatches() throws Exception {
        final PreparedStatement selectStmt = mock(PreparedStatement.class);
        final PreparedStatement insertStmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);

        when(selectStmt.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(1);
        when(rs.next()).thenReturn(true, true, true, false);
        when(rs.getObject(1)).thenReturn(1, 2, 3);
        when(insertStmt.executeBatch()).thenReturn(new int[] { 1 });

        final long start = System.nanoTime();
        final long copied = DataTransferUtil.copyFrom(selectStmt).batchSize(1).batchInterval(Duration.ofNanos(1)).to(insertStmt);
        final long elapsedNanos = System.nanoTime() - start;

        assertEquals(3L, copied);
        verify(insertStmt, times(3)).executeBatch();
        // Two pauses (before the second and third batch) of at least one millisecond each.
        assertTrue(elapsedNanos >= 2_000_000L, "expected two 1 ms pauses, elapsed=" + elapsedNanos + "ns");
    }

    @Test
    void batchInterval_uninterruptiblePauseCompletesTransferAndPreservesInterruptFlag() throws Exception {
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });
        Thread.currentThread().interrupt();

        try {
            final long imported = DataTransferUtil.importFrom(List.of(1, 2).iterator())
                    .batchSize(1)
                    .batchInterval(Duration.ofMillis(10))
                    .parameterSetter((q, v) -> q.setInt(1, v))
                    .to(mockPreparedStatement);

            assertEquals(2L, imported);
            verify(mockPreparedStatement, times(2)).executeBatch();
            assertTrue(Thread.currentThread().isInterrupted(), "uninterruptible inter-batch pause must restore interrupt status");
        } finally {
            Thread.interrupted();
        }
    }

    // ===== Streaming & Metadata Detection =====

    @Test
    public void testExportCsv_MariaDBUsesStreamingFetchSize() throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("MariaDB");
        when(mockDatabaseMetaData.getDatabaseProductVersion()).thenReturn("11.0");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");

        assertEquals(0, DataTransferUtil.exportCsvFrom(mockConnection, "SELECT id FROM src").to(new StringWriter()));
        verify(mockPreparedStatement).setFetchDirection(ResultSet.FETCH_FORWARD);
        verify(mockPreparedStatement).setFetchSize(Integer.MIN_VALUE);
        verify(mockPreparedStatement, never()).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
    }

    @Test
    public void testExportCsv_PostgreSQLUsesAutomaticFetchSize() throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");

        assertEquals(0, DataTransferUtil.exportCsvFrom(mockConnection, "SELECT id FROM src").to(new StringWriter()));
        verify(mockPreparedStatement).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        verify(mockPreparedStatement, never()).setFetchSize(Integer.MIN_VALUE);
    }

    @ParameterizedTest
    @ValueSource(strings = { "SELECT 1", "SELECT 1;" })
    void mariaDbVersionStringEnablesStreaming(final String sql) throws SQLException {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("Proxied database");
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(stmt);
        final SQLException stop = new SQLException("stop after the fetch settings");
        when(metadata.getDatabaseProductVersion()).thenReturn("5.5.5-10.11.6-MariaDB");
        when(stmt.executeQuery()).thenThrow(stop);

        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(conn, sql, new StringWriter())));

        verify(stmt).setFetchSize(Integer.MIN_VALUE);
    }

    @ParameterizedTest
    @ValueSource(strings = { "SELECT 1", "SELECT 1;" })
    void versionLookupFailurePropagatesBeforeExecution(final String sql) throws SQLException {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("Proxied database");
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(stmt);
        final SQLException failure = new SQLException("version");
        when(metadata.getDatabaseProductVersion()).thenThrow(failure);

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> DataTransferUtil.exportCsv(conn, sql, new StringWriter())).getCause());

        verify(stmt, never()).executeQuery();
        verify(stmt).close();
    }

    @Test
    void nullDatabaseMetaDataThrowsUncheckedSqlExceptionAndSemicolonExportReadsProductOnce() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Connection noMetaConn = mock(Connection.class);
        when(noMetaConn.getMetaData()).thenReturn(null);
        when(noMetaConn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(stmt);
        when(noMetaConn.prepareStatement(anyString())).thenReturn(stmt);

        assertThrows(UncheckedSQLException.class, () -> DataTransferUtil.exportCsv(noMetaConn, "SELECT 1", new StringWriter()));

        final Connection targetConn = mock(Connection.class);
        assertThrows(UncheckedSQLException.class, () -> DataTransferUtil.copy(noMetaConn, "SELECT 1", targetConn, "INSERT INTO t VALUES (?)"));

        final ResultSet probeRs = mock(ResultSet.class);
        final ResultSetMetaData probeRsmd = mock(ResultSetMetaData.class);
        when(stmt.executeQuery()).thenReturn(probeRs);
        when(probeRs.getMetaData()).thenReturn(probeRsmd);
        when(probeRsmd.getColumnCount()).thenReturn(1);
        when(probeRsmd.getColumnLabel(1)).thenReturn("id");
        assertThrows(UncheckedSQLException.class, () -> DataTransferUtil.copy(noMetaConn, targetConn, "src", "dst"));

        // Export with ';' queries conn.getMetaData() and getDatabaseProductName() only once.
        final Connection h2Conn = mock(Connection.class);
        final DatabaseMetaData h2Meta = mock(DatabaseMetaData.class);
        final PreparedStatement exportStmt = mock(PreparedStatement.class);
        final SQLException stop = new SQLException("stop after fetch");
        when(h2Conn.getMetaData()).thenReturn(h2Meta);
        when(h2Meta.getDatabaseProductName()).thenReturn("H2");
        when(h2Meta.getDatabaseProductVersion()).thenReturn("2.0");
        when(h2Conn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(exportStmt);
        when(exportStmt.executeQuery()).thenThrow(stop);

        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(h2Conn, "SELECT 1;", new StringWriter())));
        verify(h2Conn, times(1)).getMetaData();
        verify(h2Meta, times(1)).getDatabaseProductName();
    }

    @Test
    void nullResultSetFromExecuteQueryThrowsSqlException(@TempDir final Path tempDir) throws SQLException {
        final PreparedStatement selectStmt = mock(PreparedStatement.class);
        final PreparedStatement insertStmt = mock(PreparedStatement.class);
        when(selectStmt.executeQuery()).thenReturn(null);

        assertThrows(SQLException.class, () -> DataTransferUtil.copy(selectStmt, insertStmt, 10, 0, (q, rs) -> {
        }));
        assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(selectStmt, tempDir.resolve("out.csv").toFile()));
        assertThrows(SQLException.class, () -> DataTransferUtil.exportCsvFrom(selectStmt).to(new StringWriter()));

        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("H2");
        when(meta.getDatabaseProductVersion()).thenReturn("2.0");
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(selectStmt);
        assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(conn, "SELECT 1", new StringWriter()));
    }

    // ===== ResultSet Parameter Setter =====

    @Test
    public void testResultSetParameterSetter() throws SQLException {
        final Jdbc.ColumnGetter<String> columnGetter = (rs, columnIndex) -> rs.getString(columnIndex).toUpperCase();

        final PreparedQuery preparedQuery = mock(PreparedQuery.class);
        when(mockResultSet.getString(1)).thenReturn("value1");
        when(mockResultSet.getString(2)).thenReturn("value2");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);

        final Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = DataTransferUtil.newResultSetParameterSetter(columnGetter);
        assertNotNull(setter);
        setter.accept(preparedQuery, mockResultSet);

        verify(preparedQuery).setObject(1, "VALUE1");
        verify(preparedQuery).setObject(2, "VALUE2");
    }

    @Test
    void resultSetParameterSetterRefreshesTheColumnCountWhenTheResultSetChanges() throws SQLException {
        final PreparedQuery query = mock(PreparedQuery.class);
        final ResultSet second = mock(ResultSet.class);
        final ResultSetMetaData secondMetaData = mock(ResultSetMetaData.class);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSet.getString(1)).thenReturn("first");
        when(second.getMetaData()).thenReturn(secondMetaData);
        when(secondMetaData.getColumnCount()).thenReturn(2);
        when(second.getString(1)).thenReturn("second");
        when(second.getString(2)).thenReturn("additional");

        final Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = DataTransferUtil.newResultSetParameterSetter(ResultSet::getString);
        setter.accept(query, mockResultSet);
        setter.accept(query, second);
        setter.accept(query, second);
        setter.accept(query, mockResultSet);

        verify(query, times(2)).setObject(1, "first");
        verify(query, times(2)).setObject(1, "second");
        verify(query, times(2)).setObject(2, "additional");
        verify(secondMetaData).getColumnCount();
        verify(mockResultSet, never()).getString(2);
    }

    @Test
    public void testResultSetParameterSetter_ZeroColumns() throws SQLException {
        final Jdbc.ColumnGetter<String> columnGetter = (rs, columnIndex) -> rs.getString(columnIndex);
        final PreparedQuery preparedQuery = mock(PreparedQuery.class);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(0);

        final Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = DataTransferUtil.newResultSetParameterSetter(columnGetter);
        assertNotNull(setter);
        setter.accept(preparedQuery, mockResultSet);

        verifyNoInteractions(preparedQuery);
    }

    @Test
    public void testResultSetParameterSetterRejectsNullColumnGetterImmediately() {
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.newResultSetParameterSetter(null));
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

    // ===== Spring Transaction Ownership =====

    static Stream<Arguments> springOwnershipOperations() {
        return Stream.of("dataset", "iterator", "csv", "copy")
                .flatMap(operation -> Stream.of(false, true).map(identityFailure -> Arguments.of(operation, identityFailure)));
    }

    // Empty input still constructs the binding adapter. It must neither inspect Spring ownership nor close caller statements.
    @ParameterizedTest(name = "{0}, identityFailure={1}")
    @MethodSource("springOwnershipOperations")
    void bindingAdaptersDoNotInspectConnectionIdentity(final String operation, final boolean identityFailure) throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:borrowed_statement_" + UUID.randomUUID());
        try (Connection keeper = ds.getConnection()) {
            JdbcUtil.executeUpdate(keeper, "CREATE TABLE item(id INT PRIMARY KEY)");
            final DataSourceTransactionManager manager = new DataSourceTransactionManager(ds);
            if (identityFailure) {
                SpringTransactionTracker.register(manager);
            }
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                final Connection connection = ((ConnectionHolder) TransactionSynchronizationManager.getResource(ds)).getConnection();
                try (PreparedStatement source = connection.prepareStatement("SELECT id FROM item");
                     PreparedStatement target = spy(connection.prepareStatement("INSERT INTO item VALUES (?)"))) {
                    final SQLException original = new SQLException("cannot read connection identity");
                    if (identityFailure) {
                        doThrow(original).when(target).getConnection();
                    }
                    runEmptyTransfer(operation, source, target);
                    verify(target, never()).getConnection();
                    assertFalse(source.isClosed(), "source remains caller-owned");
                    assertFalse(target.isClosed(), "target remains caller-owned");
                    assertFalse(connection.isClosed());
                    // Prove that preserving ownership means the caller can reuse the actual JDBC statement.
                    target.setInt(1, 1);
                    assertEquals(1, target.executeUpdate());
                    try (var rs = source.executeQuery()) {
                        assertTrue(rs.next());
                        assertEquals(1, rs.getInt(1));
                    }
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                }
            });
        }
    }

    // Binding adapters do not need Spring holder ownership even when reading it would fail.
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = { "dataset", "iterator", "csv", "copy" })
    void bindingAdaptersDoNotReadSpringHolderOwnership(final String operation) throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:unreadable_borrowed_holder_" + UUID.randomUUID());
        final AtomicInteger reads = new AtomicInteger();
        try (Connection connection = ds.getConnection()) {
            JdbcUtil.executeUpdate(connection, "CREATE TABLE item(id INT PRIMARY KEY)");
            final ConnectionHolder holder = new ConnectionHolder(connection) {
                @Override
                protected boolean isTransactionActive() {
                    reads.incrementAndGet();
                    throw new IllegalStateException("holder ownership must not be inspected");
                }
            };
            try (PreparedStatement source = connection.prepareStatement("SELECT id FROM item");
                 PreparedStatement target = connection.prepareStatement("INSERT INTO item VALUES (?)")) {
                TransactionSynchronizationManager.bindResource(ds, holder);
                try {
                    runEmptyTransfer(operation, source, target);
                    assertEquals(0, reads.get());
                    assertFalse(source.isClosed(), "source remains caller-owned");
                    assertFalse(target.isClosed(), "target remains caller-owned");
                    assertFalse(connection.isClosed());
                    target.setInt(1, 1);
                    assertEquals(1, target.executeUpdate(), "the caller can still use the borrowed statement");
                    try (var rows = source.executeQuery()) {
                        assertTrue(rows.next());
                        assertEquals(1, rows.getInt(1));
                    }
                } finally {
                    TransactionSynchronizationManager.unbindResource(ds);
                }
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static void runEmptyTransfer(final String operation, final PreparedStatement source, final PreparedStatement target) throws SQLException {
        switch (operation) {
            case "dataset" -> DataTransferUtil.importData(Dataset.rows(List.of("id"), new Object[0][]), target, 10, 0,
                    (query, row) -> query.setInt(1, (Integer) row[0]));
            case "iterator" -> DataTransferUtil.importData(Collections.<Integer> emptyIterator(), target, 10, 0, (query, id) -> query.setInt(1, id));
            case "csv" -> DataTransferUtil.importCsv(new StringReader("id\n"), row -> true, target, 10, 0,
                    (query, row) -> query.setInt(1, Integer.parseInt(row[0])));
            case "copy" -> DataTransferUtil.copy(source, target, 10, 0, (query, rs) -> query.setInt(1, rs.getInt(1)));
            default -> throw new AssertionError(operation);
        }
    }

    // ===== DataSource Connection Release & Failure Precedence =====

    @SuppressWarnings("deprecation")
    @Test
    public void testDataSourceReleaseFailureIsSuppressedOnPrimaryTransferFailure() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final SQLException primary1 = new SQLException("prepare failed 1");
        final SQLException primary2 = new SQLException("prepare failed 2");
        final LinkageError closeFailure = new LinkageError("release failed");

        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement("INSERT INTO t VALUES (?)")).thenThrow(primary1, primary2);
        doThrow(closeFailure).when(conn).close();

        JdbcUtil.runIgnoringSpringTransaction(() -> {
            final SQLException importFailure = assertThrows(SQLException.class,
                    () -> DataTransferUtil.importData(Dataset.empty(), ds, "INSERT INTO t VALUES (?)"));
            assertSame(primary1, importFailure);
            assertEquals(1, importFailure.getSuppressed().length);
            assertSame(closeFailure, importFailure.getSuppressed()[0]);

            final SQLException builderFailure = assertThrows(SQLException.class,
                    () -> DataTransferUtil.importFrom(Collections.singletonList("x").iterator())
                            .parameterSetter((q, v) -> q.setString(1, v))
                            .to(ds, "INSERT INTO t VALUES (?)"));
            assertSame(primary2, builderFailure);
            assertEquals(1, builderFailure.getSuppressed().length);
            assertSame(closeFailure, builderFailure.getSuppressed()[0]);
        });
    }

    /** Wraps a real connection; close() closes it and then throws {@code closeFailure} (if not {@code null}). */
    private static Connection closeFailingConnection(final Connection real, final Throwable closeFailure, final boolean[] closed) {
        return (Connection) java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("close".equals(method.getName())) {
                        real.close();
                        closed[0] = true;

                        if (closeFailure != null) {
                            throw closeFailure;
                        }

                        return null;
                    }

                    try {
                        return method.invoke(real, args);
                    } catch (final java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    @Test
    public void testCopyBetweenDataSources_CopyFailsAndSourceCloseErrors_TargetStillClosedAndErrorSuppressed() throws Exception {
        try (Connection anchorSource = DriverManager.getConnection("jdbc:h2:mem:dtu_release_src_fail", "sa", "");
             Connection anchorTarget = DriverManager.getConnection("jdbc:h2:mem:dtu_release_tgt_fail", "sa", "");
             Statement stmt = anchorSource.createStatement()) {
            stmt.execute("CREATE TABLE src_values (id INT)");
            stmt.execute("INSERT INTO src_values VALUES (1)");
            // No target table: the copy fails.

            final LinkageError sourceCloseError = new LinkageError("source close failed");
            final boolean[] sourceClosed = { false };
            final boolean[] targetClosed = { false };
            final DataSource sourceDs = mock(DataSource.class);
            final DataSource targetDs = mock(DataSource.class);
            when(sourceDs.getConnection()).thenReturn(
                    closeFailingConnection(DriverManager.getConnection("jdbc:h2:mem:dtu_release_src_fail", "sa", ""), sourceCloseError, sourceClosed));
            when(targetDs.getConnection())
                    .thenReturn(closeFailingConnection(DriverManager.getConnection("jdbc:h2:mem:dtu_release_tgt_fail", "sa", ""), null, targetClosed));

            JdbcUtil.runIgnoringSpringTransaction(() -> {
                final Exception copyFailure = assertThrows(Exception.class, () -> DataTransferUtil.copy(sourceDs, targetDs, "src_values", "tgt_values", 10));
                assertFalse(copyFailure instanceof IllegalStateException, String.valueOf(copyFailure));
                assertTrue(Arrays.asList(copyFailure.getSuppressed()).contains(sourceCloseError), Arrays.toString(copyFailure.getSuppressed()));
            });

            assertTrue(sourceClosed[0]);
            assertTrue(targetClosed[0], "the target connection must be released even though the source release failed");
        }
    }

    @ParameterizedTest(name = "source close throws Error = {0}, target close throws Error = {1}")
    @CsvSource({ "true, false", "false, true", "true, true" })
    void copyBetweenDataSources_successfulCopy_releasesBothConnectionsAndKeepsCloseErrors(final boolean sourceCloseThrowsError,
            final boolean targetCloseThrowsError) throws Exception {
        try (Connection anchorSource = DriverManager.getConnection("jdbc:h2:mem:dtu_release_src_ok", "sa", "");
             Connection anchorTarget = DriverManager.getConnection("jdbc:h2:mem:dtu_release_tgt_ok", "sa", "");
             Statement sourceStmt = anchorSource.createStatement();
             Statement targetStmt = anchorTarget.createStatement()) {
            sourceStmt.execute("CREATE TABLE src_values (id INT)");
            sourceStmt.execute("INSERT INTO src_values VALUES (1), (2)");
            targetStmt.execute("CREATE TABLE tgt_values (id INT)");

            final LinkageError sourceCloseError = new LinkageError("source close failed");
            final LinkageError targetCloseError = new LinkageError("target close failed");
            final Throwable targetCloseFailure = targetCloseThrowsError ? targetCloseError : new IllegalStateException("target close failed");
            final boolean[] sourceClosed = { false };
            final boolean[] targetClosed = { false };
            final DataSource sourceDs = mock(DataSource.class);
            final DataSource targetDs = mock(DataSource.class);
            when(sourceDs.getConnection()).thenReturn(closeFailingConnection(DriverManager.getConnection("jdbc:h2:mem:dtu_release_src_ok", "sa", ""),
                    sourceCloseThrowsError ? sourceCloseError : null, sourceClosed));
            when(targetDs.getConnection()).thenReturn(
                    closeFailingConnection(DriverManager.getConnection("jdbc:h2:mem:dtu_release_tgt_ok", "sa", ""), targetCloseFailure, targetClosed));

            JdbcUtil.runIgnoringSpringTransaction(() -> {
                final LinkageError thrown = assertThrows(LinkageError.class, () -> DataTransferUtil.copy(sourceDs, targetDs, "src_values", "tgt_values", 10));
                assertSame(sourceCloseThrowsError ? sourceCloseError : targetCloseError, thrown);
                assertArrayEquals(sourceCloseThrowsError && targetCloseThrowsError ? new Throwable[] { targetCloseError } : new Throwable[0],
                        thrown.getSuppressed());
            });

            assertTrue(sourceClosed[0]);
            assertTrue(targetClosed[0], "the target connection must be released after copying");

            try (ResultSet rows = targetStmt.executeQuery("SELECT COUNT(*) FROM tgt_values")) {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
        }
    }

    @FunctionalInterface
    interface SingleDataSourceTransfer {
        void run(DataSource ds, File csvFile, Path directory) throws Exception;
    }

    @FunctionalInterface
    interface TwoDataSourceTransfer {
        void run(DataSource sourceDs, DataSource targetDs) throws Exception;
    }

    @SuppressWarnings("deprecation")
    static Stream<Arguments> singleDataSourceTransfers() {
        return Stream.of(
                Arguments.of("importData(Dataset, DataSource, insertSql)",
                        (SingleDataSourceTransfer) (ds, csvFile, directory) -> DataTransferUtil.importData(oneRow(), ds, INSERT_SQL)),
                Arguments.of("importData(Iterator, DataSource, insertSql, setter)",
                        (SingleDataSourceTransfer) (ds, csvFile, directory) -> DataTransferUtil.importData(List.of("x").iterator(), ds, INSERT_SQL,
                                (q, v) -> q.setString(1, v))),
                Arguments.of("importCsv(Reader, DataSource, insertSql, setter)",
                        (SingleDataSourceTransfer) (ds, csvFile, directory) -> DataTransferUtil.importCsv(new StringReader("a\n1"), ds, INSERT_SQL,
                                CSV_ROW_SETTER)),
                Arguments.of("importCsv(File, DataSource, insertSql, setter)",
                        (SingleDataSourceTransfer) (ds, csvFile, directory) -> DataTransferUtil.importCsv(csvFile, ds, INSERT_SQL, CSV_ROW_SETTER)),
                Arguments.of("exportCsv(DataSource, selectSql, File)",
                        (SingleDataSourceTransfer) (ds, csvFile, directory) -> DataTransferUtil.exportCsv(ds, SELECT_SQL,
                                directory.resolve("out.csv").toFile())),
                Arguments.of("exportCsv(DataSource, selectSql, Writer)",
                        (SingleDataSourceTransfer) (ds, csvFile, directory) -> DataTransferUtil.exportCsv(ds, SELECT_SQL, new StringWriter())),
                Arguments.of("importFrom(Dataset).to(DataSource, insertSql)",
                        (SingleDataSourceTransfer) (ds, csvFile, directory) -> DataTransferUtil.importFrom(oneRow()).to(ds, INSERT_SQL)),
                Arguments.of("importFrom(Iterator).to(DataSource, insertSql)", (SingleDataSourceTransfer) (ds, csvFile,
                        directory) -> DataTransferUtil.importFrom(List.of("x").iterator()).parameterSetter((q, v) -> q.setString(1, v)).to(ds, INSERT_SQL)),
                Arguments.of("importCsvFrom(File).to(DataSource, insertSql)",
                        (SingleDataSourceTransfer) (ds, csvFile,
                                directory) -> DataTransferUtil.importCsvFrom(csvFile).parameterSetter(CSV_ROW_SETTER).to(ds, INSERT_SQL)),
                Arguments.of("importCsvFrom(Reader).to(DataSource, insertSql)",
                        (SingleDataSourceTransfer) (ds, csvFile,
                                directory) -> DataTransferUtil.importCsvFrom(new StringReader("a\n1")).parameterSetter(CSV_ROW_SETTER).to(ds, INSERT_SQL)),
                Arguments.of("exportCsvFrom(DataSource, selectSql).to(File)",
                        (SingleDataSourceTransfer) (ds, csvFile, directory) -> DataTransferUtil.exportCsvFrom(ds, SELECT_SQL)
                                .to(directory.resolve("out.csv").toFile())),
                Arguments.of("exportCsvFrom(DataSource, selectSql).to(Writer)",
                        (SingleDataSourceTransfer) (ds, csvFile, directory) -> DataTransferUtil.exportCsvFrom(ds, SELECT_SQL).to(new StringWriter())));
    }

    @SuppressWarnings("deprecation")
    static Stream<Arguments> twoDataSourceTransfers() {
        final List<String> columns = List.of("id");

        return Stream.of(
                Arguments.of("copy(DataSource, DataSource, sourceTable, targetTable, columnNames)",
                        (TwoDataSourceTransfer) (sourceDs, targetDs) -> DataTransferUtil.copy(sourceDs, targetDs, "s", "t", columns)),
                Arguments.of("copy(DataSource, DataSource, sourceTable, targetTable, columnNames, batchSize)",
                        (TwoDataSourceTransfer) (sourceDs, targetDs) -> DataTransferUtil.copy(sourceDs, targetDs, "s", "t", columns, 10)),
                Arguments.of("copy(DataSource, selectSql, DataSource, insertSql)",
                        (TwoDataSourceTransfer) (sourceDs, targetDs) -> DataTransferUtil.copy(sourceDs, SELECT_SQL, targetDs, INSERT_SQL)),
                Arguments.of("copy(DataSource, selectSql, fetchSize, DataSource, insertSql, batchSize)",
                        (TwoDataSourceTransfer) (sourceDs, targetDs) -> DataTransferUtil.copy(sourceDs, SELECT_SQL, 100, targetDs, INSERT_SQL, 10)),
                Arguments.of("copy(DataSource, selectSql, DataSource, insertSql, setter)",
                        (TwoDataSourceTransfer) (sourceDs, targetDs) -> DataTransferUtil.copy(sourceDs, SELECT_SQL, targetDs, INSERT_SQL,
                                (q, rs) -> q.setObject(1, rs.getObject(1)))),
                Arguments.of("copy(DataSource, selectSql, fetchSize, DataSource, insertSql, batchSize, interval, setter)",
                        (TwoDataSourceTransfer) (sourceDs, targetDs) -> DataTransferUtil.copy(sourceDs, SELECT_SQL, 100, targetDs, INSERT_SQL, 10, 0L,
                                (q, rs) -> q.setObject(1, rs.getObject(1)))),
                Arguments.of("copyFrom(DataSource, selectSql).to(DataSource, insertSql)",
                        (TwoDataSourceTransfer) (sourceDs, targetDs) -> DataTransferUtil.copyFrom(sourceDs, SELECT_SQL).to(targetDs, INSERT_SQL)),
                Arguments.of("copyTable(DataSource, sourceTable).columns(columnNames).to(DataSource, targetTable)",
                        (TwoDataSourceTransfer) (sourceDs, targetDs) -> DataTransferUtil.copyTable(sourceDs, "s").columns(columns).to(targetDs, "t")));
    }

    private static Dataset oneRow() {
        return Dataset.rows(List.of("id"), new Object[][] { { 1 } });
    }

    private static Connection h2MockConnection() throws SQLException {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        when(conn.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn("H2");
        when(metaData.getIdentifierQuoteString()).thenReturn("\"");
        when(metaData.getDatabaseProductVersion()).thenReturn("2.2");
        return conn;
    }

    private static Connection failingConnection(final SQLException prepareFailure, final Throwable closeFailure) throws SQLException {
        final Connection conn = h2MockConnection();
        when(conn.prepareStatement(anyString())).thenThrow(prepareFailure);
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenThrow(prepareFailure);
        doThrow(closeFailure).when(conn).close();
        return conn;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("singleDataSourceTransfers")
    void repeatedDriverFailureWhileClosingDoesNotMaskTheImportOrExportFailure(final String name, final SingleDataSourceTransfer transfer,
            @TempDir final Path directory) throws Exception {
        final File csv = Files.writeString(directory.resolve("in.csv"), "a\n1", StandardCharsets.UTF_8).toFile();
        final SQLException failure = new SQLException("connection lost");
        final DataSource ds = mock(DataSource.class);
        final Connection conn = h2MockConnection();
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(stmt);
        doThrow(failure).when(stmt).addBatch();
        when(stmt.executeQuery()).thenReturn(rows);
        when(rows.getMetaData()).thenThrow(failure);
        doThrow(failure).when(rows).close();
        doThrow(failure).when(stmt).close();

        JdbcUtil.runIgnoringSpringTransaction(() -> {
            assertSame(failure, assertThrows(SQLException.class, () -> transfer.run(ds, csv, directory)), name);
            assertEquals(0, failure.getSuppressed().length);
        });
        verify(stmt).close();
        verify(conn).close();
        if (name.startsWith("export")) {
            verify(rows).close();
            assertFalse(Files.exists(directory.resolve("out.csv")));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("twoDataSourceTransfers")
    void copyKeepsTheReadFailureAndClosesEveryResourceInOrder(final String name, final TwoDataSourceTransfer transfer) throws SQLException {
        final SQLException failure = new SQLException("read failed");
        final InterruptedException interrupted = new InterruptedException("target close");
        final SQLException sourceClose = new SQLException("source close");
        final DataSource sourceDs = mock(DataSource.class);
        final DataSource targetDs = mock(DataSource.class);
        final Connection source = h2MockConnection();
        final Connection target = h2MockConnection();
        final PreparedStatement select = mock(PreparedStatement.class);
        final PreparedStatement insert = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        when(sourceDs.getConnection()).thenReturn(source);
        when(targetDs.getConnection()).thenReturn(target);
        when(source.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(select);
        when(target.prepareStatement(anyString())).thenReturn(insert);
        when(select.executeQuery()).thenReturn(rows);
        when(rows.next()).thenThrow(failure);
        doThrow(failure).when(rows).close();
        doAnswer(invocation -> {
            throw interrupted;
        }).when(insert).close();
        doThrow(sourceClose).when(select).close();

        try {
            JdbcUtil.runIgnoringSpringTransaction(() -> {
                assertSame(failure, assertThrows(SQLException.class, () -> transfer.run(sourceDs, targetDs)), name);
                assertEquals(List.of(interrupted, sourceClose), Arrays.asList(failure.getSuppressed()));
                assertTrue(Thread.currentThread().isInterrupted());
            });
        } finally {
            Thread.interrupted();
        }
        verify(rows).close();
        verify(insert).close();
        verify(select).close();
        verify(source).close();
        verify(target).close();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("singleDataSourceTransfers")
    void releaseErrorIsSuppressedOnTheTransferFailure(final String name, final SingleDataSourceTransfer transfer, @TempDir final Path directory)
            throws Exception {
        final File csvFile = Files.writeString(directory.resolve("in.csv"), "a\n1", StandardCharsets.UTF_8).toFile();
        final Path outputDirectory = Files.createDirectory(directory.resolve("out"));
        final SQLException prepareFailure = new SQLException("prepare failed");
        final LinkageError closeFailure = new LinkageError("release failed");
        final Connection conn = failingConnection(prepareFailure, closeFailure);
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(conn);

        JdbcUtil.runIgnoringSpringTransaction(() -> {
            final Throwable thrown = assertThrows(Throwable.class, () -> transfer.run(ds, csvFile, outputDirectory), name);

            assertSame(prepareFailure, thrown, name);
            assertEquals(List.of(closeFailure), Arrays.asList(thrown.getSuppressed()), name);
        });

        verify(ds, times(1)).getConnection();
        verify(conn, times(1)).close();
        // An export that failed before reading a row creates no file.
        assertFalse(Files.exists(outputDirectory.resolve("out.csv")), name);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("twoDataSourceTransfers")
    void releaseErrorsOfBothConnectionsAreSuppressedOnTheCopyFailure(final String name, final TwoDataSourceTransfer transfer) throws Exception {
        final SQLException prepareFailure = new SQLException("prepare failed");
        final LinkageError sourceCloseFailure = new LinkageError("source release failed");
        final NoClassDefFoundError targetCloseFailure = new NoClassDefFoundError("target release failed");
        final Connection sourceConn = failingConnection(prepareFailure, sourceCloseFailure);
        final Connection targetConn = failingConnection(prepareFailure, targetCloseFailure);
        final DataSource sourceDs = mock(DataSource.class);
        final DataSource targetDs = mock(DataSource.class);
        when(sourceDs.getConnection()).thenReturn(sourceConn);
        when(targetDs.getConnection()).thenReturn(targetConn);

        JdbcUtil.runIgnoringSpringTransaction(() -> {
            final Throwable thrown = assertThrows(Throwable.class, () -> transfer.run(sourceDs, targetDs), name);

            assertSame(prepareFailure, thrown, name);
            // The source is released first; the target is released although releasing the source failed with an Error.
            assertEquals(List.of(sourceCloseFailure, targetCloseFailure), Arrays.asList(thrown.getSuppressed()), name);
        });

        verify(sourceConn, times(1)).close();
        verify(targetConn, times(1)).close();
    }
}
