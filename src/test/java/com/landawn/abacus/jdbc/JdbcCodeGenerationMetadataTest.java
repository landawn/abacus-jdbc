package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.JDBCType;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.sql.Types;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;

public class JdbcCodeGenerationMetadataTest extends JdbcCodeGenerationUtilTestSupport {
    private static final String QUERY = "SELECT * FROM order_history WHERE 1 > 2";
    private static final AtomicInteger EVALUATED_ROWS = new AtomicInteger();

    // Some drivers reuse one exception for a failed operation and close(). A self-suppression error would
    // hide the original failure and, for an optional probe, prevent the primary-key lookup altogether.
    @ParameterizedTest
    @ValueSource(strings = { "select", "insert", "namedInsert", "update", "namedUpdate", "entity", "query" })
    void repeatedStatementFailurePreservesTheDriverException(final String generator) throws SQLException {
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(connection);
        final SQLException failure = new SQLException("execute failed");
        when(preparedStatement.executeQuery()).thenThrow(failure);
        doThrow(failure).when(preparedStatement).close();

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> {
            switch (generator) {
                case "select" -> JdbcCodeGenerationUtil.generateSelectSql(ds, "order_history");
                case "insert" -> JdbcCodeGenerationUtil.generateInsertSql(ds, "order_history");
                case "namedInsert" -> JdbcCodeGenerationUtil.generateNamedInsertSql(ds, "order_history");
                case "update" -> JdbcCodeGenerationUtil.generateUpdateSql(ds, "order_history");
                case "namedUpdate" -> JdbcCodeGenerationUtil.generateNamedUpdateSql(ds, "order_history");
                case "entity" -> JdbcCodeGenerationUtil.generateEntityClass(ds, "order_history");
                case "query" -> JdbcCodeGenerationUtil.generateEntityClassByQuery(ds, "order_history", QUERY);
                default -> throw new AssertionError(generator);
            }
        });
        assertSame(failure, thrown.getCause());
        assertEquals(0, failure.getSuppressed().length);
        final InOrder order = inOrder(preparedStatement, connection);
        order.verify(preparedStatement).close();
        order.verify(connection).close();
    }

    @Test
    void generatedSqlPreservesLabelFailureAndDistinctCleanupFailure() throws SQLException {
        final SQLException failure = new SQLException("labels unavailable");
        final SQLException cleanup = new SQLException("close statement");
        when(resultSet.getMetaData()).thenThrow(failure);
        doThrow(failure).when(resultSet).close();
        doThrow(cleanup).when(preparedStatement).close();

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history"));
        assertSame(failure, thrown.getCause());
        assertEquals(List.of(cleanup), List.of(failure.getSuppressed()));
        verify(resultSet).close();
        verify(preparedStatement).close();
        verify(connection, never()).close();
    }

    @Test
    void entityGeneratorRetainsTheOriginalRuntimeFailureAcrossAllResources() throws SQLException {
        setupFullGenerateEntityClassMock();
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(connection);
        final IllegalStateException failure = new IllegalStateException("driver failed");
        when(resultSet.getMetaData()).thenThrow(failure);
        doThrow(failure).when(resultSet).close();
        doThrow(failure).when(preparedStatement).close();
        doThrow(failure).when(connection).close();

        assertSame(failure, assertThrows(IllegalStateException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(ds, "order_history")));
        verify(resultSet).close();
        verify(preparedStatement).close();
        verify(connection).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void repeatedMetadataCursorFailureKeepsTheOriginalLookupPolicy(final boolean optional) throws SQLException {
        setupFullGenerateEntityClassMock();
        final ResultSet metadata = mock(ResultSet.class);
        final SQLException failure = new SQLException("metadata read failed");
        when(metadata.next()).thenThrow(failure);
        doThrow(failure).when(metadata).close();
        if (optional) {
            when(databaseMetaData.getTables(null, null, "order_history", null)).thenReturn(metadata);
            assertTrue(JdbcCodeGenerationUtil.generateEntityClass(connection, "order_history").contains("private long id;"));
            verify(databaseMetaData).getPrimaryKeys(null, null, "order_history");
        } else {
            when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(metadata);
            assertSame(failure,
                    assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(connection, "order_history")).getCause());
        }
        verify(metadata).close();
        verify(resultSet).close();
        verify(preparedStatement).close();
        verify(connection, never()).close();
    }

    public static long countRow(final long value) {
        EVALUATED_ROWS.incrementAndGet();
        return value;
    }

    @Test
    void diagnosticsPreserveGeneratedSourceAndOriginalMetadataFailure() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(preparedStatement.getMetaData()).thenReturn(resultSetMetaData);
        final AtomicInteger failures = new AtomicInteger();
        FailingLogAppender.withLoggerFailingOn(JdbcCodeGenerationUtil.class, "Generated entity class", failures, () -> {
            final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);
            assertTrue(source.contains("private long id;"), source);
        });
        assertEquals(1, failures.get());

        final SQLException failure = new SQLException("metadata unavailable");
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenThrow(failure);
        FailingLogAppender.withLoggerFailingOn(JdbcCodeGenerationUtil.class, "Failed to generate entity class", failures,
                () -> assertSame(failure,
                        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY))
                                .getCause()));
        assertEquals(2, failures.get());
        verify(preparedStatement, times(2)).close();
        verify(connection, never()).close();
    }

    @Test
    void preparedMetadataGeneratesSourceAndLooksUpPrimaryKeysWithoutExecutingQuery() throws Exception {
        setupFullGenerateEntityClassMock();
        when(preparedStatement.getMetaData()).thenReturn(resultSetMetaData);

        final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);

        assertTrue(source.contains("private long id;"), source);
        assertTrue(source.contains("private String status;"), source);
        verify(resultSetMetaData).getColumnCount();
        for (int i = 1; i <= 3; i++) {
            verify(resultSetMetaData).getColumnClassName(i);
        }
        verify(databaseMetaData).getPrimaryKeys(null, null, "order_history");
        verify(preparedStatement, never()).executeQuery();
        verify(preparedStatement, never()).setMaxRows(anyInt());
        verify(preparedStatement).close();
        verify(connection, never()).close();
        verifyNoInteractions(resultSet);
    }

    @Test
    void unavailableColumnClassStillUsesTheSqlType() throws SQLException {
        when(resultSetMetaData.getColumnCount()).thenReturn(1);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("amount");
        when(resultSetMetaData.getColumnClassName(1)).thenThrow(new SQLFeatureNotSupportedException("no Java class"));
        when(resultSetMetaData.getColumnType(1)).thenReturn(Types.BIGINT);

        final String source = JdbcCodeGenerationUtil.generateEntityClass("sample", resultSet, null);

        assertTrue(source.contains("private long amount;"), source);
        verify(resultSetMetaData).getColumnClassName(1);
    }

    @Test
    void executionFallbackUsesTheKnownConnectionWhenResultSetHasNoStatement() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(resultSet.getStatement()).thenThrow(new SQLFeatureNotSupportedException());
        final ResultSet keys = mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(keys);
        when(keys.next()).thenReturn(true, false);
        when(keys.getString("COLUMN_NAME")).thenReturn("id");

        final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);

        assertTrue(source.contains("@Id\n    @Column(name = \"id\")"), source);
        verify(resultSet, never()).getStatement();
        verify(keys).close();
        verify(resultSet).close();
        verify(connection, never()).close();
    }

    @Test
    void unsupportedColumnMetadataFallsBackIndependentlyForEachName() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(preparedStatement.getMetaData()).thenReturn(resultSetMetaData);
        when(connection.getSchema()).thenReturn("current_schema");
        when(connection.getCatalog()).thenThrow(new UnsupportedOperationException());
        when(resultSetMetaData.getTableName(1)).thenReturn("order_history");
        when(resultSetMetaData.getCatalogName(1)).thenThrow(new AbstractMethodError());
        when(resultSetMetaData.getSchemaName(1)).thenReturn("resolved_schema");
        when(resultSetMetaData.getColumnName(1)).thenThrow(new SQLFeatureNotSupportedException());
        when(resultSetMetaData.getColumnLabel(2)).thenThrow(new SQLException("No labels", "0A000"));
        final ResultSet keys = mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys(null, "resolved_schema", "order_history")).thenReturn(keys);
        when(keys.next()).thenReturn(true, false);
        when(keys.getString("COLUMN_NAME")).thenReturn("ID");

        final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);
        assertTrue(source.contains("@Id\n    @Column(name = \"id\")"), source);
        assertTrue(source.contains("@Column(name = \"created_at\")"), source);
        verify(resultSetMetaData, times(1)).getColumnName(2);
        verify(keys).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "first_key", "Id" })
    void labelOnlyFallbackDoesNotGuessBetweenCaseSensitiveKeyNames(final String firstLabel) throws SQLException {
        setupFullGenerateEntityClassMock();
        when(resultSetMetaData.getColumnLabel(1)).thenReturn(firstLabel);
        when(resultSetMetaData.getColumnName(1)).thenReturn("Id");
        when(resultSetMetaData.getTableName(1)).thenReturn("order_history");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("id");
        when(resultSetMetaData.getColumnName(2)).thenThrow(new SQLFeatureNotSupportedException());
        when(resultSetMetaData.getTableName(2)).thenReturn("order_history");
        final ResultSet keys = mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(keys);
        when(keys.next()).thenReturn(true, true, false);
        when(keys.getString("COLUMN_NAME")).thenReturn("ID", "Id");

        final var config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().fieldNameConverter((table, name) -> "field" + name).build();
        final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY, config);
        assertTrue(source.contains("@Id\n    @Column(name = \"" + firstLabel + "\")"), source);
        assertFalse(source.contains("@Id\n    @Column(name = \"id\")"), source);
        verify(keys).close();
    }

    @Test
    void knownForeignCatalogRulesOutAnOtherwiseMatchingKey() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(resultSetMetaData.getTableName(1)).thenReturn("order_history");
        when(resultSetMetaData.getSchemaName(1)).thenReturn("history");
        when(resultSetMetaData.getCatalogName(1)).thenReturn("other");
        final ResultSet keys = mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys("selected", "history", "order_history")).thenReturn(keys);
        when(keys.next()).thenReturn(true, false);
        when(keys.getString("COLUMN_NAME")).thenReturn("id");

        final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "selected.history.order_history", QUERY);
        assertFalse(source.contains("@Id\n"), source);
        verify(keys).close();
    }

    @Test
    void unqualifiedTablePrefersTheCurrentCatalogInAJoin() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(connection.getCatalog()).thenReturn("live");
        when(resultSetMetaData.getTableName(1)).thenReturn("order_history");
        when(resultSetMetaData.getCatalogName(1)).thenReturn("archive");
        when(resultSetMetaData.getTableName(2)).thenReturn("order_history");
        when(resultSetMetaData.getCatalogName(2)).thenReturn("live");
        when(resultSetMetaData.getColumnName(2)).thenReturn("id");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("live_id");
        final ResultSet keys = mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys("live", null, "order_history")).thenReturn(keys);
        when(keys.next()).thenReturn(true, false);
        when(keys.getString("COLUMN_NAME")).thenReturn("id");

        final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);
        assertTrue(source.contains("@Id\n    @Column(name = \"live_id\")"), source);
        assertFalse(source.contains("@Id\n    @Column(name = \"id\")"), source);
        verify(resultSetMetaData).getTableName(1);
        verify(resultSetMetaData).getTableName(2);
        verify(resultSetMetaData, never()).getTableName(3);
        verify(keys).close();
    }

    @ParameterizedTest
    @CsvSource({ "order_history, true", "other_table, false", "'', false" })
    void compositeKeysSkipDuplicateProjectionsAndRequireConsistentOrigins(final String lastOrigin, final boolean matches) throws SQLException {
        setupFullGenerateEntityClassMock();
        when(resultSetMetaData.getTableName(1)).thenReturn("order_history");
        when(resultSetMetaData.getColumnName(2)).thenReturn("id");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("duplicate_id");
        when(resultSetMetaData.getTableName(2)).thenReturn("order_history");
        when(resultSetMetaData.getTableName(3)).thenReturn(lastOrigin);
        final ResultSet keys = mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(keys);
        when(keys.next()).thenReturn(true, true, false);
        when(keys.getString("COLUMN_NAME")).thenReturn("id", "status");

        final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);
        assertTrue(source.contains("@Id\n    @Column(name = \"id\")"), source);
        assertTrue(source.contains("@Column(name = \"duplicate_id\")"), source);
        assertFalse(source.contains("@Id\n    @Column(name = \"duplicate_id\")"), source);
        assertEquals(matches, source.contains("@Id\n    @Column(name = \"status\")"), source);
        verify(keys).close();
    }

    @Test
    void missingTableOriginsStillAllowPrimaryKeysWhenTheDriverReportsNone() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(resultSetMetaData.getTableName(1)).thenReturn("");
        when(resultSetMetaData.getTableName(2)).thenThrow(new SQLFeatureNotSupportedException());
        final ResultSet keys = mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys(null, "live", "order_history")).thenReturn(keys);
        when(keys.next()).thenReturn(true, false);
        when(keys.getString("COLUMN_NAME")).thenReturn("id");

        final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "live.order_history", QUERY);
        assertTrue(source.contains("@Id\n    @Column(name = \"id\")"), source);
        for (int i = 1; i <= 3; i++) {
            verify(resultSetMetaData).getTableName(i);
        }
        verify(keys).close();
    }

    @Test
    void excludingEveryColumnSkipsTheKeyLookup() throws SQLException {
        setupFullGenerateEntityClassMock();
        final var config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().excludedFields(List.of("id", "created_at", "status")).build();
        final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY, config);
        assertFalse(source.contains("@Id\n"), source);
        verify(databaseMetaData, never()).getPrimaryKeys(any(), any(), any());
        verify(resultSetMetaData, never()).getTableName(anyInt());
    }

    @Test
    void physicalNameReadFailureDoesNotSilentlyUseAnAlias() throws SQLException {
        setupFullGenerateEntityClassMock();
        final SQLException failure = new SQLException("connection lost", "08006");
        when(resultSetMetaData.getColumnName(1)).thenThrow(failure);
        final ResultSet keys = mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(keys);
        when(keys.next()).thenReturn(true, false);
        when(keys.getString("COLUMN_NAME")).thenReturn("id");

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY));
        assertSame(failure, thrown.getCause());
        verify(keys).close();
        verify(resultSet).close();
        verify(preparedStatement).close();
    }

    @Test
    void aMissingResultDescriptionReportsBothMetadataFailuresAndClosesTheOwnedResources() throws SQLException {
        final SQLException first = new SQLException("cannot describe before execution");
        when(preparedStatement.getMetaData()).thenThrow(first);
        when(resultSet.getMetaData()).thenReturn(null);

        final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY));
        assertTrue(failure.getCause().getMessage().contains("metadata"));
        assertEquals(List.of(first), List.of(failure.getSuppressed()));
        final InOrder order = inOrder(resultSet, preparedStatement);
        order.verify(resultSet).close();
        order.verify(preparedStatement).close();
        verify(connection, never()).close();
    }

    @ParameterizedTest
    @CsvSource({ "entity, true", "entity, false", "select, true", "select, false", "update, true", "update, false", "insert, true", "insert, false" })
    void missingResultOrMetadataIsNotAProjectionWithNoColumns(final String generator, final boolean missingCursor) throws SQLException {
        if (missingCursor) {
            when(preparedStatement.executeQuery()).thenReturn(null);
        } else {
            when(resultSet.getMetaData()).thenReturn(null);
        }
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(connection);

        final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, () -> {
            switch (generator) {
                case "entity" -> JdbcCodeGenerationUtil.generateEntityClass(ds, "order_history");
                case "select" -> JdbcCodeGenerationUtil.generateSelectSql(ds, "order_history");
                case "update" -> JdbcCodeGenerationUtil.generateNamedUpdateSql(ds, "order_history");
                case "insert" -> JdbcCodeGenerationUtil.generateInsertSql(ds, "order_history");
                default -> throw new AssertionError(generator);
            }
        });
        assertTrue(failure.getCause().getMessage().contains(missingCursor ? "result set" : "metadata"));
        verify(resultSet, times(missingCursor ? 0 : 1)).close();
        verify(preparedStatement).close();
        verify(connection).close();
    }

    @Test
    void nullPreparedMetadataFallsBackAndClosesResultSet() throws Exception {
        setupFullGenerateEntityClassMock();
        assertTrue(JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY).contains("private long id;"));
        final InOrder execution = inOrder(preparedStatement);
        execution.verify(preparedStatement).setMaxRows(1);
        execution.verify(preparedStatement).executeQuery();
        verify(resultSet).close();
        verify(preparedStatement).close();
        verify(connection, never()).close();
    }

    @Test
    void unsupportedRowLimitsRetainExecutionFallback() throws Exception {
        for (final Throwable unsupported : List.of(new SQLFeatureNotSupportedException("maxRows"), new UnsupportedOperationException("maxRows"),
                new AbstractMethodError("maxRows"))) {
            reset(preparedStatement);
            setupFullGenerateEntityClassMock();
            when(preparedStatement.executeQuery()).thenReturn(resultSet);
            doThrow(unsupported).when(preparedStatement).setMaxRows(1);

            final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);

            assertTrue(source.contains("private long id;"), source);
            verify(preparedStatement).executeQuery();
            verify(preparedStatement).close();
        }
        verify(resultSet, times(3)).close();
        verify(connection, never()).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "0A000", "0A001", "HYC00", "S1C00" })
    void unsupportedRowLimitSqlStateRetainsExecutionFallback(final String sqlState) throws Exception {
        setupFullGenerateEntityClassMock();
        doThrow(new SQLException("driver rejected the row limit", sqlState)).when(preparedStatement).setMaxRows(1);

        final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);

        assertTrue(source.contains("private long id;"), source);
        final InOrder execution = inOrder(preparedStatement);
        execution.verify(preparedStatement).setMaxRows(1);
        execution.verify(preparedStatement).executeQuery();
        verify(resultSet).close();
        verify(preparedStatement).close();
        verify(connection, never()).close();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "08006", "42000", "HY000" })
    void rowLimitSqlFailureRemainsPrimaryAfterDescribeFailure(final String sqlState) throws Exception {
        final SQLException describeFailure = new SQLException("metadata unavailable");
        final SQLException limitFailure = new SQLException("setMaxRows not supported", sqlState);
        when(preparedStatement.getMetaData()).thenThrow(describeFailure);
        doThrow(limitFailure).when(preparedStatement).setMaxRows(1);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY));

        assertSame(limitFailure, thrown.getCause());
        assertEquals(1, limitFailure.getSuppressed().length);
        assertSame(describeFailure, limitFailure.getSuppressed()[0]);
        verify(preparedStatement, never()).executeQuery();
        verify(preparedStatement).close();
        verifyNoInteractions(resultSet);
        verify(connection, never()).close();
    }

    @Test
    void unrelatedRowLimitFailuresAreNotSwallowed() throws Exception {
        for (final Throwable failure : List.of(new IllegalStateException("driver state"), new LinkageError("driver linkage"))) {
            reset(preparedStatement);
            doThrow(failure).when(preparedStatement).setMaxRows(1);

            assertSame(failure, assertThrows(failure.getClass(), () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY)));
            verify(preparedStatement, never()).executeQuery();
            verify(preparedStatement).close();
        }
    }

    @Test
    void unsupportedPreparedMetadataFallsBackToExecution() throws Exception {
        setupFullGenerateEntityClassMock();
        when(preparedStatement.getMetaData()).thenThrow(new SQLFeatureNotSupportedException("metadata requires execution"));
        assertTrue(JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY).contains("private long id;"));
        verify(preparedStatement).executeQuery();
        verify(resultSet).close();
        verify(preparedStatement).close();
    }

    @Test
    void legacyDriverWithoutPreparedMetadataMethodFallsBackToExecution() throws Exception {
        setupFullGenerateEntityClassMock();
        when(preparedStatement.getMetaData()).thenThrow(new AbstractMethodError("old driver"));
        assertTrue(JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY).contains("private long id;"));
        verify(preparedStatement).executeQuery();
        verify(resultSet).close();
    }

    @Test
    void describeSqlFailureFallsBackToExecution() throws Exception {
        // e.g. SQL Server cannot describe a query that uses a temp table, but executes it.
        setupFullGenerateEntityClassMock();
        when(preparedStatement.getMetaData()).thenThrow(new SQLException("The metadata could not be determined"));
        assertTrue(JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY).contains("private long id;"));
        verify(preparedStatement).executeQuery();
        verify(resultSet).close();
        verify(preparedStatement).close();
    }

    @Test
    void unsupportedOperationAndEmptyDescriptionFallBackToExecution() throws Exception {
        setupFullGenerateEntityClassMock();
        when(preparedStatement.getMetaData()).thenThrow(new UnsupportedOperationException("not implemented"));
        assertTrue(JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY).contains("private long id;"));

        final ResultSetMetaData empty = mock(ResultSetMetaData.class);
        when(empty.getColumnCount()).thenReturn(0);
        reset(preparedStatement);
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(preparedStatement.getMetaData()).thenReturn(empty);
        assertTrue(JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY).contains("private long id;"));
        verify(preparedStatement).executeQuery();
    }

    @Test
    void untypedDescribedColumnsFallBackToExecution() throws Exception {
        // SQLite reports a column's class from the current row's value: before execution there is no row, so every
        // column is described as java.lang.Object, while the executed result reports the types of its first row.
        setupFullGenerateEntityClassMock();
        final ResultSetMetaData untyped = mock(ResultSetMetaData.class);
        when(untyped.getColumnCount()).thenReturn(3);
        when(untyped.getColumnClassName(1)).thenReturn("java.lang.Object");
        when(untyped.getColumnClassName(2)).thenReturn("java.lang.Object");
        when(untyped.getColumnClassName(3)).thenReturn("java.lang.Object");
        when(preparedStatement.getMetaData()).thenReturn(untyped);

        String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);
        assertTrue(source.contains("private long id;"), source);
        assertTrue(source.contains("private String status;"), source);
        verify(preparedStatement).setMaxRows(1);
        verify(preparedStatement).executeQuery();
        verify(resultSet, never()).next();
        verify(resultSet).close();

        // One column without a concrete class is enough: the executed metadata is used for every column.
        final ResultSetMetaData partlyTyped = mock(ResultSetMetaData.class);
        when(partlyTyped.getColumnCount()).thenReturn(3);
        when(partlyTyped.getColumnClassName(1)).thenReturn("java.lang.Long");
        when(partlyTyped.getColumnClassName(2)).thenReturn(null);
        when(partlyTyped.getColumnClassName(3)).thenReturn("java.lang.String");
        reset(preparedStatement);
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(preparedStatement.getMetaData()).thenReturn(partlyTyped);

        source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);
        assertTrue(source.contains("private java.sql.Timestamp createdAt;"), source);
        verify(preparedStatement).executeQuery();
    }

    @Test
    void blankAndPaddedColumnClassesUseTheSameFallbackBeforeAndAfterExecution() throws Exception {
        setupFullGenerateEntityClassMock();
        when(resultSetMetaData.getColumnClassName(1)).thenReturn("  ");
        when(resultSetMetaData.getColumnClassName(2)).thenReturn(" java.lang.Object ");
        when(resultSetMetaData.getColumnClassName(3)).thenReturn(" java.lang.String ");
        when(preparedStatement.getMetaData()).thenReturn(resultSetMetaData);

        final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);

        verify(preparedStatement).executeQuery();
        assertTrue(source.contains("private long id;"), source);
        assertTrue(source.contains("private java.sql.Timestamp createdAt;"), source);
        assertTrue(source.contains("private String status;"), source);
    }

    @Test
    void untypedColumnClassesAreDerivedFromSqlTypes() throws Exception {
        // SQLite reports a column's class from the current row's value, so a result without rows (as the WHERE 1 > 2
        // metadata query of table-name generation) reports every column as java.lang.Object, while its SQL types still
        // reflect the declared column types. The query path describes, falls back to execution and derives the same types.
        setupFullGenerateEntityClassMock();
        when(resultSetMetaData.getColumnClassName(1)).thenReturn("java.lang.Object");
        when(resultSetMetaData.getColumnClassName(2)).thenReturn("java.lang.Object");
        when(resultSetMetaData.getColumnClassName(3)).thenReturn(null);
        when(preparedStatement.getMetaData()).thenReturn(resultSetMetaData);

        for (final String source : List.of(JdbcCodeGenerationUtil.generateEntityClass(connection, "order_history"),
                JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY))) {
            assertTrue(source.contains("private long id;"), source);
            assertTrue(source.contains("private java.sql.Timestamp createdAt;"), source);
            assertTrue(source.contains("private String status;"), source);
        }

        verify(preparedStatement, times(2)).executeQuery();
    }

    @Test
    void untypedColumnClassFallbackUsesTypeNameAndKeepsUnknownTypesAsObject() throws Exception {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(md);
        final Object[][] columns = { { "created", Types.DATE, "DATETIME" }, { "amount", Types.OTHER, "decimal(10, 2)" }, { "payload", Types.BLOB, "BLOB" },
                { "shape", Types.OTHER, "GEOMETRY" }, { "flag", Types.BOOLEAN, "BOOLEAN" }, { "total", Types.INTEGER, "INTEGER" },
                { "nothing", Types.NULL, null } };
        when(md.getColumnCount()).thenReturn(columns.length);

        for (int i = 0; i < columns.length; i++) {
            when(md.getColumnLabel(i + 1)).thenReturn((String) columns[i][0]);
            when(md.getColumnClassName(i + 1)).thenReturn("java.lang.Object");
            when(md.getColumnType(i + 1)).thenReturn((Integer) columns[i][1]);
            when(md.getColumnTypeName(i + 1)).thenReturn((String) columns[i][2]);
        }

        final String source = JdbcCodeGenerationUtil.generateEntityClass("sample", rs, null);

        // SQLite reports DATETIME columns as Types.DATE, which would drop their time of day.
        assertTrue(source.contains("private java.sql.Timestamp created;"), source);
        assertTrue(source.contains("private java.math.BigDecimal amount;"), source);
        assertTrue(source.contains("private byte[] payload;"), source);
        assertTrue(source.contains("private Object shape;"), source);
        assertTrue(source.contains("private boolean flag;"), source);
        assertTrue(source.contains("private int total;"), source);
        assertTrue(source.contains("private Object nothing;"), source);

        // The configured conversions apply to a derived type as to a reported one.
        final String boxed = JdbcCodeGenerationUtil.generateEntityClass("sample", rs,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().useBoxedTypes(true).mapBigDecimalToDouble(true).build());
        assertTrue(boxed.contains("private Double amount;"), boxed);
        assertTrue(boxed.contains("private Integer total;"), boxed);
    }

    @Test
    void unavailableTypeMetadataFallsBackToTheInformationTheDriverCanSupply() throws SQLException {
        when(resultSetMetaData.getColumnCount()).thenReturn(3);
        when(resultSetMetaData.getColumnClassName(anyInt())).thenReturn(Object.class.getName());
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("amount");
        when(resultSetMetaData.getColumnTypeName(1)).thenThrow(new SQLFeatureNotSupportedException("no type name"));
        when(resultSetMetaData.getColumnType(1)).thenReturn(Types.DECIMAL);
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("code");
        when(resultSetMetaData.getColumnTypeName(2)).thenReturn("VARCHAR(8)");
        when(resultSetMetaData.getColumnType(2)).thenThrow(new SQLException("no type code", "0A000"));
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("extra");
        when(resultSetMetaData.getColumnTypeName(3)).thenThrow(new UnsupportedOperationException());
        when(resultSetMetaData.getColumnType(3)).thenThrow(new AbstractMethodError());

        final String source = JdbcCodeGenerationUtil.generateEntityClass("sample", resultSet, null);

        assertTrue(source.contains("private java.math.BigDecimal amount;"), source);
        assertTrue(source.contains("private String code;"), source);
        assertTrue(source.contains("private Object extra;"), source);
    }

    @Test
    void typeLookupDoesNotHideDriverFailures() throws SQLException {
        when(resultSetMetaData.getColumnCount()).thenReturn(1);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("amount");
        when(resultSetMetaData.getColumnClassName(1)).thenReturn(Object.class.getName());
        final SQLException failure = new SQLException("connection lost", "08006");
        when(resultSetMetaData.getColumnType(1)).thenThrow(failure);
        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("sample", resultSet, null));
        assertSame(failure, thrown.getCause());
    }

    @Test
    void blankQueriesAreRejectedBeforeOpeningAConnectionOrStatement() {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(ds, "sample", "  \n\t"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "sample", "  \n\t"));
        verifyNoInteractions(ds, conn);
    }

    @ParameterizedTest(name = "{0} becomes {2}")
    @CsvSource({ "REAL, REAL, float", "FLOAT, FLOAT, double", "DOUBLE, DOUBLE, double", "DATE, DATE, java.sql.Date", "TIME, TIME, java.sql.Time",
            "TIME_WITH_TIMEZONE, TIME_WITH_TIMEZONE, java.time.OffsetTime", "TIMESTAMP_WITH_TIMEZONE, TIMESTAMP_WITH_TIMEZONE, java.time.OffsetDateTime",
            "OTHER, ' time_with_timezone(3) ', java.time.OffsetTime", "OTHER, ' timestamp_with_timezone(6) ', java.time.OffsetDateTime" })
    void untypedColumnClassPreservesFloatingPointAndTemporalTypes(final JDBCType sqlType, final String typeName, final String javaType) throws SQLException {
        when(resultSetMetaData.getColumnCount()).thenReturn(1);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("measurement");
        when(resultSetMetaData.getColumnClassName(1)).thenReturn(Object.class.getName());
        when(resultSetMetaData.getColumnType(1)).thenReturn(sqlType.getVendorTypeNumber());
        when(resultSetMetaData.getColumnTypeName(1)).thenReturn(typeName);

        final String source = JdbcCodeGenerationUtil.generateEntityClass("sample", resultSet, null);

        assertTrue(source.contains("private " + javaType + " measurement;"), source);
    }

    @Test
    void executionFailureRemainsPrimaryAfterDescribeSqlFailure() throws Exception {
        // An ordinary describe SQLException can be a mere driver limitation (SQL Server temp tables), so the
        // execution failure is reported and the describe failure only attached to it.
        final SQLException describeFailure = new SQLException("The metadata could not be determined");
        final SQLException executionFailure = new SQLException("permission denied");
        when(preparedStatement.getMetaData()).thenThrow(describeFailure);
        when(preparedStatement.executeQuery()).thenThrow(executionFailure);
        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY));
        assertSame(executionFailure, thrown.getCause());
        assertSame(describeFailure, executionFailure.getSuppressed()[0]);
        assertEquals(0, describeFailure.getSuppressed().length);
        verify(preparedStatement).executeQuery();
        verify(preparedStatement).close();
        verify(connection, never()).close();
    }

    @Test
    void failureAfterSuccessfulFallbackExecutionRemainsPrimary() throws Exception {
        setupFullGenerateEntityClassMock();
        final SQLException describeFailure = new SQLException("The metadata could not be determined");
        final SQLException primaryKeyFailure = new SQLException("primary keys unavailable");
        when(preparedStatement.getMetaData()).thenThrow(describeFailure);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenThrow(primaryKeyFailure);
        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY));
        assertSame(primaryKeyFailure, thrown.getCause());
        assertSame(describeFailure, thrown.getSuppressed()[0]);
        verify(preparedStatement).executeQuery();
        verify(resultSet).close();
        verify(preparedStatement).close();
    }

    // The xerial SQLite driver fails getPrimaryKeys with "Table not found" for a name that is not a table (other drivers
    // return no rows), so a descriptive entity name such as "UserProfile" made generation fail.
    @Test
    void primaryKeyLookupIsSkippedWhenEntityNameNamesNoTable() throws Exception {
        setupFullGenerateEntityClassMock();
        final ResultSet noTables = tables();
        when(databaseMetaData.getTables(null, null, "UserProfile", null)).thenReturn(noTables);
        when(databaseMetaData.getPrimaryKeys(any(), any(), any())).thenThrow(new SQLException("Table not found: 'UserProfile'"));

        String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "UserProfile", QUERY);
        assertTrue(source.contains("public class UserProfile {"), source);
        assertTrue(source.contains("private long id;"), source);
        assertFalse(source.contains("@Id"), source);
        verify(noTables).close();

        // The name is a search pattern: a table that matches it only through the '_' wildcard is a different table.
        final ResultSet otherTable = tables("userXprofile");
        when(databaseMetaData.getTables(null, null, "user_profile", null)).thenReturn(otherTable);
        source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "user_profile", QUERY);
        assertFalse(source.contains("@Id"), source);
        verify(databaseMetaData, never()).getPrimaryKeys(any(), any(), any());
    }

    @Test
    void primaryKeysOfAnExistingTableAreLookedUpAndTheirFailurePropagates() throws Exception {
        setupFullGenerateEntityClassMock();
        // SQLite matches table names ignoring case.
        final ResultSet upperCaseTable = tables("ORDER_HISTORY");
        when(databaseMetaData.getTables(null, null, "order_history", null)).thenReturn(upperCaseTable);
        final ResultSet primaryKeys = mock(ResultSet.class);
        when(primaryKeys.next()).thenReturn(true, false);
        when(primaryKeys.getString("COLUMN_NAME")).thenReturn("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(primaryKeys);
        assertTrue(JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY).contains("@Id"));

        final SQLException primaryKeyFailure = new SQLException("primary keys unavailable");
        final ResultSet table = tables("order_history");
        when(databaseMetaData.getTables(null, null, "order_history", null)).thenReturn(table);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenThrow(primaryKeyFailure);
        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY));
        assertSame(primaryKeyFailure, thrown.getCause());
    }

    @Test
    void primaryKeysAreLookedUpWhenTableExistenceCannotBeDetermined() throws Exception {
        setupFullGenerateEntityClassMock();
        final ResultSet primaryKeys = mock(ResultSet.class);
        when(primaryKeys.next()).thenReturn(true, false);
        when(primaryKeys.getString("COLUMN_NAME")).thenReturn("id");
        when(databaseMetaData.getPrimaryKeys(any(), any(), any())).thenReturn(primaryKeys);
        when(databaseMetaData.getTables(any(), any(), any(), any())).thenThrow(new SQLFeatureNotSupportedException("getTables"));
        assertTrue(JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY).contains("@Id"));
    }

    @ParameterizedTest(name = "search escape is in schema = {0}")
    @ValueSource(booleans = { false, true })
    void primaryKeyLookupUsesLiteralNamesWhenTheTableSearchWouldInterpretAnEscape(final boolean escapeInSchema) throws Exception {
        setupFullGenerateEntityClassMock();
        when(preparedStatement.getMetaData()).thenReturn(resultSetMetaData);
        when(databaseMetaData.getSearchStringEscape()).thenReturn("\\");
        when(databaseMetaData.supportsSchemasInTableDefinitions()).thenReturn(true);

        final String name = "a\\b";
        final String entity = escapeInSchema ? "\"a\\b\".order_history" : "\"a\\b\"";
        final String schema = escapeInSchema ? name : null;
        final String table = escapeInSchema ? "order_history" : name;
        final ResultSet primaryKeys = mock(ResultSet.class);
        when(primaryKeys.next()).thenReturn(true, false);
        when(primaryKeys.getString("COLUMN_NAME")).thenReturn("id");
        when(databaseMetaData.getPrimaryKeys(null, schema, table)).thenReturn(primaryKeys);

        final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, entity, QUERY,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("History").build());

        assertTrue(source.contains("@Id"), source);
        verify(databaseMetaData).getPrimaryKeys(null, schema, table);
        verify(databaseMetaData, never()).getTables(any(), any(), any(), any());
        verify(primaryKeys).close();
    }

    @Test
    void unquotedTableUsesMixedCaseReportedByTheProjection() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(databaseMetaData.storesMixedCaseIdentifiers()).thenReturn(true);
        when(databaseMetaData.storesMixedCaseQuotedIdentifiers()).thenReturn(false);
        when(resultSetMetaData.getTableName(1)).thenReturn("Order_History");
        final ResultSet keys = mock(ResultSet.class);
        when(keys.next()).thenReturn(true, false);
        when(keys.getString("COLUMN_NAME")).thenReturn("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(keys);
        final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);
        assertTrue(source.contains("@Id"), source);
        verify(databaseMetaData).getPrimaryKeys(null, null, "Order_History");
    }

    @Test
    void qualifiedPrimaryKeyLookupUsesStoredCaseWhenCurrentSchemaIsUnsupported() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(preparedStatement.getMetaData()).thenReturn(resultSetMetaData);
        when(connection.getSchema()).thenThrow(new SQLFeatureNotSupportedException("connection has no getSchema"));
        when(databaseMetaData.supportsSchemasInTableDefinitions()).thenReturn(true);
        when(databaseMetaData.storesLowerCaseIdentifiers()).thenReturn(true);
        final ResultSet primaryKeys = mock(ResultSet.class);
        when(primaryKeys.next()).thenReturn(true, false);
        when(primaryKeys.getString("COLUMN_NAME")).thenReturn("id");
        when(databaseMetaData.getPrimaryKeys(null, "archive", "order_history")).thenReturn(primaryKeys);

        final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "ARCHIVE.ORDER_HISTORY", QUERY);

        assertTrue(source.contains("@Id"), source);
        verify(databaseMetaData).getPrimaryKeys(null, "archive", "order_history");
        verify(primaryKeys).close();
        verify(preparedStatement, never()).executeQuery();
    }

    private static ResultSet tables(final String... tableNames) throws SQLException {
        final ResultSet tables = mock(ResultSet.class);
        final int[] row = { 0 };
        when(tables.next()).thenAnswer(invocation -> ++row[0] <= tableNames.length);
        when(tables.getString("TABLE_NAME")).thenAnswer(invocation -> tableNames[row[0] - 1]);
        return tables;
    }

    @Test
    void executionFailureRemainsPrimaryAfterUnsupportedDescription() throws Exception {
        final SQLFeatureNotSupportedException unsupported = new SQLFeatureNotSupportedException("metadata requires execution");
        final SQLException executionFailure = new SQLException("table not found");
        when(preparedStatement.getMetaData()).thenThrow(unsupported);
        when(preparedStatement.executeQuery()).thenThrow(executionFailure);
        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY));
        assertSame(executionFailure, thrown.getCause());
        assertSame(unsupported, executionFailure.getSuppressed()[0]);
    }

    @Tag("integration")
    @Test
    void h2MetadataGenerationDoesNotEvaluateQueryRows() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:metadata_only_" + System.nanoTime());
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE ALIAS count_row FOR 'com.landawn.abacus.jdbc.JdbcCodeGenerationMetadataTest.countRow'");
            EVALUATED_ROWS.set(0);
            final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "generated_entity",
                    "SELECT count_row(X) AS id FROM SYSTEM_RANGE(1, 10000)", new JdbcCodeGenerationUtil.EntityCodeConfig().setIdFields(List.of("id")));
            assertTrue(source.contains("private long id;"), source);
            assertEquals(0, EVALUATED_ROWS.get(), "Generating source only needs metadata, not evaluation of SELECT rows");
        }
    }

    @Tag("integration")
    @Test
    void h2ExecutionFallbackEvaluatesAtMostFirstRow() throws Exception {
        final String query = "SELECT count_row(X) AS id FROM SYSTEM_RANGE(1, 10000)";
        try (Connection realConnection = DriverManager.getConnection("jdbc:h2:mem:metadata_fallback_" + System.nanoTime());
             Statement statement = realConnection.createStatement()) {
            statement.execute("CREATE ALIAS count_row FOR 'com.landawn.abacus.jdbc.JdbcCodeGenerationMetadataTest.countRow'");
            try (PreparedStatement realStatement = realConnection.prepareStatement(query)) {
                final PreparedStatement fallbackStatement = mock(PreparedStatement.class, delegatesTo(realStatement));
                doReturn(null).when(fallbackStatement).getMetaData();
                when(connection.prepareStatement(query)).thenReturn(fallbackStatement);
                EVALUATED_ROWS.set(0);

                final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "generated_entity", query,
                        new JdbcCodeGenerationUtil.EntityCodeConfig().setIdFields(List.of("id")));

                assertTrue(source.contains("private long id;"), source);
                assertEquals(1, EVALUATED_ROWS.get(), "The metadata fallback needs at most the first row, not all 10,000 rows");
                verify(fallbackStatement).setMaxRows(1);
                verify(fallbackStatement).executeQuery();
                assertTrue(realStatement.isClosed());
                assertFalse(realConnection.isClosed());
            }
        }
    }

    // ---- Column label single-read, SQL type mapping & primary-key lookup edge cases ----

    @Test
    public void testGenerateEntityClassReadsColumnLabelOncePerColumn() throws Exception {
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null);

        verify(resultSetMetaData, times(1)).getColumnLabel(1);
        verify(resultSetMetaData, times(1)).getColumnLabel(2);
        verify(resultSetMetaData, times(1)).getColumnLabel(3);

        assertTrue(code.contains("public class OrderHistory {"));
        assertTrue(code.contains("@Column(name = \"id\")"));
        assertTrue(code.contains("@Column(name = \"created_at\")"));
        assertTrue(code.contains("@Column(name = \"status\")"));
        assertTrue(code.contains("private Object id;"));
        assertTrue(code.contains("private Object createdAt;"));
        assertTrue(code.contains("private Object status;"));
    }

    @ParameterizedTest
    @ValueSource(ints = { Types.REAL, Types.FLOAT, Types.DATE, Types.TIME, Types.TIME_WITH_TIMEZONE, Types.TIMESTAMP_WITH_TIMEZONE })
    void sqlTypeMappingsIncludeNumericAndTemporalTypes(final int sqlType) throws Exception {
        final java.lang.reflect.Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("getClassNameBySqlType", int.class);
        method.setAccessible(true);
        final String expected = switch (sqlType) {
            case Types.REAL -> "java.lang.Float";
            case Types.FLOAT -> "java.lang.Double";
            case Types.DATE -> "java.sql.Date";
            case Types.TIME -> "java.sql.Time";
            case Types.TIME_WITH_TIMEZONE -> "java.time.OffsetTime";
            case Types.TIMESTAMP_WITH_TIMEZONE -> "java.time.OffsetDateTime";
            default -> throw new IllegalArgumentException("Unexpected test type: " + sqlType);
        };

        assertEquals(expected, method.invoke(null, sqlType));
    }

    @Test
    void nullMetadataAndUnsupportedGetStatementSkipAutoPkDetectionGracefully() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(connection.getMetaData()).thenReturn(null);
        final String withoutMeta = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY, null);
        assertTrue(withoutMeta.contains("public class OrderHistory"), withoutMeta);
        assertFalse(withoutMeta.contains("@Id"), withoutMeta);

        final ResultSet detachedRs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(detachedRs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(1);
        when(rsmd.getColumnLabel(1)).thenReturn("id");
        when(rsmd.getColumnName(1)).thenReturn("id");
        when(rsmd.getColumnClassName(1)).thenReturn("java.lang.Long");
        when(rsmd.getColumnType(1)).thenReturn(Types.BIGINT);
        doThrow(new SQLFeatureNotSupportedException("unsupported")).when(detachedRs).getStatement();
        assertFalse(JdbcCodeGenerationUtil.generateEntityClass("order_history", detachedRs, null).contains("@Id"));

        doThrow(new UnsupportedOperationException("unsupported")).when(detachedRs).getStatement();
        assertFalse(JdbcCodeGenerationUtil.generateEntityClass("order_history", detachedRs, null).contains("@Id"));
    }

    @Test
    void nullPrimaryKeyResultSetDetectsNoId() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(null);

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null);

        assertFalse(code.contains("@Id"), code);
        assertTrue(code.contains("private long id;"), code);
    }

    @Test
    void primaryKeyRowsWithoutColumnNameAreSkipped() throws SQLException {
        setupFullGenerateEntityClassMock();
        final ResultSet pkRs = mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(true, true, true, false);
        when(pkRs.getString("COLUMN_NAME")).thenReturn(null, "", "id");

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null);

        assertEquals(1, code.split("@Id\n", -1).length - 1, code);
        final int idAnnotation = code.indexOf("@Id\n");
        assertEquals(code.indexOf("private long id;"), code.indexOf("private", idAnnotation), code);

        final ResultSet blankOnly = mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(blankOnly);
        when(blankOnly.next()).thenReturn(true, true, false);
        when(blankOnly.getString("COLUMN_NAME")).thenReturn(null, "");

        final String noId = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null);
        assertFalse(noId.contains("@Id"), noId);
    }

    @Test
    void nonUnicodeUnquotedTableNameDoesNotFoldCaseForPkLookup() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(databaseMetaData.storesMixedCaseIdentifiers()).thenReturn(true);
        when(databaseMetaData.supportsMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(resultSetMetaData.getTableName(1)).thenReturn("ORDER-HISTORY");
        when(resultSetMetaData.getTableName(2)).thenReturn("ORDER-HISTORY");
        final ResultSet tablesRs = mock(ResultSet.class);
        when(databaseMetaData.getTables(null, null, "ORDER-HISTORY", new String[] { "TABLE", "VIEW" })).thenReturn(tablesRs);
        when(tablesRs.next()).thenReturn(true, false);
        when(tablesRs.getString("TABLE_NAME")).thenReturn("ORDER-HISTORY");
        final ResultSet pkRs = mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys(null, null, "ORDER-HISTORY")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(true, false);
        when(pkRs.getString("COLUMN_NAME")).thenReturn("id");

        final String code = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order-history", QUERY,
                EntityCodeConfig.builder().className("OrderHistory").build());
        assertFalse(code.contains("@Id"), code);
    }

    private static ResultSet mockPrimaryKeyResultSet(final String columnName) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getString("COLUMN_NAME")).thenReturn(columnName);
        return rs;
    }

    @Test
    void primaryKeyLookup_foldsTableCaseOnlyWhenDatabaseComparesMixedCaseInsensitively() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(resultSetMetaData.getTableName(1)).thenReturn("Order_History");

        final ResultSet lowerKeys = mock(ResultSet.class);
        when(lowerKeys.next()).thenReturn(false);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(lowerKeys);

        // 1. PostgreSQL/default H2-like metadata: supportsMixedCaseQuotedIdentifiers() == true and storesMixedCaseIdentifiers() == false.
        when(databaseMetaData.storesUpperCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesMixedCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(databaseMetaData.supportsMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(databaseMetaData.storesLowerCaseIdentifiers()).thenReturn(true);
        final ResultSet mixedKeys1 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(mixedKeys1);

        final String unquotedCaseSensitive = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);
        assertFalse(unquotedCaseSensitive.contains("    @Id\n"), unquotedCaseSensitive);
        verify(databaseMetaData).getPrimaryKeys(null, null, "order_history");
        verify(databaseMetaData, never()).getPrimaryKeys(null, null, "Order_History");

        clearInvocations(databaseMetaData);
        final String quotedCaseSensitive = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "\"order_history\"", QUERY,
                EntityCodeConfig.builder().className("OrderHistory").build());
        assertFalse(quotedCaseSensitive.contains("    @Id\n"), quotedCaseSensitive);
        verify(databaseMetaData).getPrimaryKeys(null, null, "order_history");
        verify(databaseMetaData, never()).getPrimaryKeys(null, null, "Order_History");

        // 2. Case-insensitive mixed-case quoted identifiers without uppercase unquoted folding.
        when(databaseMetaData.storesUpperCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesMixedCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(databaseMetaData.supportsMixedCaseQuotedIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesLowerCaseIdentifiers()).thenReturn(false);

        clearInvocations(databaseMetaData);
        final ResultSet mixedKeys2 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(mixedKeys2);
        final String unquotedCaseInsensitiveQuoted = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);
        assertTrue(unquotedCaseInsensitiveQuoted.contains("    @Id\n"), unquotedCaseInsensitiveQuoted);
        verify(databaseMetaData).getPrimaryKeys(null, null, "Order_History");

        clearInvocations(databaseMetaData);
        final ResultSet mixedKeys3 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(mixedKeys3);
        final String quotedCaseInsensitiveQuoted = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "\"order_history\"", QUERY,
                EntityCodeConfig.builder().className("OrderHistory").build());
        assertTrue(quotedCaseInsensitiveQuoted.contains("    @Id\n"), quotedCaseInsensitiveQuoted);
        verify(databaseMetaData).getPrimaryKeys(null, null, "Order_History");

        // 3. storesMixedCaseIdentifiers() == true && supportsMixedCaseQuotedIdentifiers() == true.
        when(databaseMetaData.storesUpperCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesMixedCaseIdentifiers()).thenReturn(true);
        when(databaseMetaData.storesMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(databaseMetaData.supportsMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(databaseMetaData.storesLowerCaseIdentifiers()).thenReturn(false);

        clearInvocations(databaseMetaData);
        final ResultSet mixedKeys4 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(mixedKeys4);
        final String unquotedMixedIdentifiers = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);
        assertTrue(unquotedMixedIdentifiers.contains("    @Id\n"), unquotedMixedIdentifiers);
        verify(databaseMetaData).getPrimaryKeys(null, null, "Order_History");

        clearInvocations(databaseMetaData);
        final ResultSet mixedKeys5 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(mixedKeys5);
        final String quotedMixedIdentifiers = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "\"order_history\"", QUERY,
                EntityCodeConfig.builder().className("OrderHistory").build());
        assertFalse(quotedMixedIdentifiers.contains("    @Id\n"), quotedMixedIdentifiers);
        verify(databaseMetaData).getPrimaryKeys(null, null, "order_history");
        verify(databaseMetaData, never()).getPrimaryKeys(null, null, "Order_History");

        // 4. H2 CASE_INSENSITIVE_IDENTIFIERS=TRUE with storesUpperCaseIdentifiers() == true.
        when(databaseMetaData.storesUpperCaseIdentifiers()).thenReturn(true);
        when(databaseMetaData.storesLowerCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesMixedCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(databaseMetaData.supportsMixedCaseQuotedIdentifiers()).thenReturn(false);

        clearInvocations(databaseMetaData);
        final ResultSet mixedKeys6 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(mixedKeys6);
        final String unquotedUpperWithCaseInsensitiveQuoted = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);
        assertTrue(unquotedUpperWithCaseInsensitiveQuoted.contains("    @Id\n"), unquotedUpperWithCaseInsensitiveQuoted);
        verify(databaseMetaData).getPrimaryKeys(null, null, "Order_History");

        clearInvocations(databaseMetaData);
        final ResultSet mixedKeys7 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(mixedKeys7);
        final String quotedUpperWithCaseInsensitiveQuoted = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "\"order_history\"", QUERY,
                EntityCodeConfig.builder().className("OrderHistory").build());
        assertTrue(quotedUpperWithCaseInsensitiveQuoted.contains("    @Id\n"), quotedUpperWithCaseInsensitiveQuoted);
        verify(databaseMetaData).getPrimaryKeys(null, null, "Order_History");
    }

    @Test
    void describeFailureSameAsExecutionUncheckedCauseIsNotSelfSuppressed() throws SQLException {
        final SQLException sharedFailure = new SQLException("same driver error");
        when(preparedStatement.getMetaData()).thenThrow(sharedFailure);
        when(preparedStatement.executeQuery()).thenThrow(new UncheckedSQLException(sharedFailure));

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY));

        assertSame(sharedFailure, thrown.getCause());
        assertEquals(0, thrown.getSuppressed().length);
    }

    @Test
    void namesExistingTable_skipsGetTablesWhenSchemaOrTableContainsSearchStringEscape() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(databaseMetaData.getSearchStringEscape()).thenReturn("\\");
        when(databaseMetaData.supportsSchemasInTableDefinitions()).thenReturn(true);

        // Schema contains the escape character, table does not -> skips getTables and queries PKs directly.
        final ResultSet pkRs1 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, "my\\schema", "order_history")).thenReturn(pkRs1);
        final String withEscapedSchema = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "\"my\\schema\".order_history", QUERY,
                EntityCodeConfig.builder().className("OrderHistory").build());
        assertTrue(withEscapedSchema.contains("    @Id\n"), withEscapedSchema);
        verify(databaseMetaData, never()).getTables(any(), any(), any(), any());

        // Schema is non-null without escape char, table has no escape char -> calls getTables.
        clearInvocations(databaseMetaData);
        final ResultSet tablesRs = mock(ResultSet.class);
        when(tablesRs.next()).thenReturn(true, false);
        when(tablesRs.getString("TABLE_NAME")).thenReturn("order_history");
        when(databaseMetaData.getTables(null, "plain_schema", "order_history", null)).thenReturn(tablesRs);
        final ResultSet pkRs2 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, "plain_schema", "order_history")).thenReturn(pkRs2);
        final String withPlainSchema = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "\"plain_schema\".order_history", QUERY,
                EntityCodeConfig.builder().className("OrderHistory").build());
        assertTrue(withPlainSchema.contains("    @Id\n"), withPlainSchema);
        verify(databaseMetaData).getTables(null, "plain_schema", "order_history", null);

        // Table contains escape char, schema is null -> skips getTables.
        clearInvocations(databaseMetaData);
        final ResultSet pkRs3 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "my\\table")).thenReturn(pkRs3);
        final String withEscapedTable = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "\"my\\table\"", QUERY,
                EntityCodeConfig.builder().className("OrderHistory").build());
        assertTrue(withEscapedTable.contains("    @Id\n"), withEscapedTable);
        verify(databaseMetaData, never()).getTables(any(), any(), any(), any());

        // Schema is null and table has no escape char -> calls getTables.
        clearInvocations(databaseMetaData);
        final ResultSet tablesRsNullSchema = mock(ResultSet.class);
        when(tablesRsNullSchema.next()).thenReturn(true, false);
        when(tablesRsNullSchema.getString("TABLE_NAME")).thenReturn("order_history");
        when(databaseMetaData.getTables(null, null, "order_history", null)).thenReturn(tablesRsNullSchema);
        final ResultSet pkRs4 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(pkRs4);
        final String withNullSchemaNoEscape = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                EntityCodeConfig.builder().className("OrderHistory").build());
        assertTrue(withNullSchemaNoEscape.contains("    @Id\n"), withNullSchemaNoEscape);
        verify(databaseMetaData).getTables(null, null, "order_history", null);
    }

    @Test
    void projectedKeyName_rejectsCaseInsensitiveFallbackWhenExactLabelAlsoExists() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(resultSetMetaData.getColumnCount()).thenReturn(3);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("ID");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("other");
        when(resultSetMetaData.getColumnName(1)).thenReturn("");
        when(resultSetMetaData.getColumnName(2)).thenReturn("");
        when(resultSetMetaData.getColumnName(3)).thenReturn("");
        when(resultSetMetaData.getColumnClassName(1)).thenReturn("java.lang.Long");
        when(resultSetMetaData.getColumnClassName(2)).thenReturn("java.lang.Long");
        when(resultSetMetaData.getColumnClassName(3)).thenReturn("java.lang.String");
        final ResultSet pkRs = mockPrimaryKeyResultSet("ID");
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(pkRs);

        final String code = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                EntityCodeConfig.builder().fieldNameConverter((t, c) -> "id".equals(c) ? "lowerId" : "ID".equals(c) ? "upperId" : c).build());

        // Only the exact label "ID" (upperId) gets @Id; "id" (lowerId) must not fallback-match when "ID" is already an exact label.
        assertEquals(1, countOccurrences(code, "    @Id\n"), code);
        assertTrue(code.contains("    @Id\n    @Column(name = \"ID\")\n    private long upperId;"), code);
        assertFalse(code.contains("    @Id\n    @Column(name = \"id\")"), code);
    }

    @Test
    void projectedTables_hasAnyOriginStopsEarlyWhenLaterColumnHasTableOrigin() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(resultSetMetaData.getColumnCount()).thenReturn(3);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("created_at");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("status");
        when(resultSetMetaData.getColumnName(1)).thenReturn("id");
        when(resultSetMetaData.getColumnName(2)).thenReturn("created_at");
        when(resultSetMetaData.getColumnName(3)).thenReturn("status");
        // Col 1 has no table origin; col 2 has an origin (terminating hasAnyOrigin() early before col 3).
        // Use a qualified entity name so the unqualified-table pre-scan does not read col 2 before hasAnyOrigin().
        when(databaseMetaData.supportsSchemasInTableDefinitions()).thenReturn(true);
        when(resultSetMetaData.getTableName(1)).thenReturn("");
        when(resultSetMetaData.getTableName(2)).thenReturn("other_table");
        when(resultSetMetaData.getTableName(3)).thenReturn("other_table");
        final ResultSet tablesRs = mock(ResultSet.class);
        when(tablesRs.next()).thenReturn(true, false);
        when(tablesRs.getString("TABLE_NAME")).thenReturn("order_history");
        when(databaseMetaData.getTables(null, "public", "order_history", null)).thenReturn(tablesRs);
        final ResultSet pkRs = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, "public", "order_history")).thenReturn(pkRs);

        final String code = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "public.order_history", QUERY);

        assertFalse(code.contains("    @Id\n"), code);

        // When no column reports any table origin, hasAnyOrigin() scans all columns to completion and allows the key match.
        when(resultSetMetaData.getTableName(1)).thenReturn("");
        when(resultSetMetaData.getTableName(2)).thenReturn("");
        when(resultSetMetaData.getTableName(3)).thenReturn("");
        final ResultSet tablesRs2 = mock(ResultSet.class);
        when(tablesRs2.next()).thenReturn(true, false);
        when(tablesRs2.getString("TABLE_NAME")).thenReturn("order_history");
        when(databaseMetaData.getTables(null, "public", "order_history", null)).thenReturn(tablesRs2);
        final ResultSet pkRs2 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, "public", "order_history")).thenReturn(pkRs2);
        final String noOriginCode = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "public.order_history", QUERY);
        assertTrue(noOriginCode.contains("    @Id\n"), noOriginCode);
    }

    @Test
    void entityNameWithTrailingWhitespaceOnlyAndNullFieldSelectorsAreHandled() throws SQLException {
        setupFullGenerateEntityClassMock();
        final List<String> idFieldsWithNull = java.util.Arrays.asList(null, "id");
        final List<String> readOnlyWithNull = java.util.Arrays.asList(null, "status");
        final EntityCodeConfig config = EntityCodeConfig.builder().idFields(idFieldsWithNull).readOnlyFields(readOnlyWithNull).build();

        final String code = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history   ", QUERY, config);

        assertTrue(code.contains("@Table(name = \"order_history\")"), code);
        assertTrue(code.contains("    @Id\n    @Column(name = \"id\")"), code);
        assertTrue(code.contains("    @ReadOnly\n    @Column(name = \"status\")"), code);
    }

    @ParameterizedTest
    @CsvSource({ "oracle.sql.TIMESTAMPTZ, Timestamp", "oracle.sql.TIMESTAMPLTZ, Timestamp", "com.example.Timestamp, Timestamp",
            "com.example.DateTime, Timestamp" })
    void getColumnClassName_normalizesOracleAndSuffixTimestampDateTimeTypes(final String driverClassName, final String expectedType) throws SQLException {
        setupFullGenerateEntityClassMock();
        when(resultSetMetaData.getColumnCount()).thenReturn(1);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("event_ts");
        when(resultSetMetaData.getColumnName(1)).thenReturn("event_ts");
        when(resultSetMetaData.getColumnClassName(1)).thenReturn(driverClassName);

        final String code = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY);

        assertTrue(code.contains("import java.sql.Timestamp;") || code.contains("private java.sql.Timestamp eventTs;"), code);
        assertTrue(code.contains(expectedType + " eventTs;"), code);
    }
}
