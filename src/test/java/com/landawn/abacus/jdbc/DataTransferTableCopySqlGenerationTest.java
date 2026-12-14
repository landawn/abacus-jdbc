package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;

import com.landawn.abacus.exception.UncheckedSQLException;

/**
 * The table copies that generate their SELECT and INSERT SQL from the source table ({@code copy(Connection, Connection, String,
 * String[, int])}, the {@code DataSource} table overloads and {@code copyTable(...).to(...)} without columns) report a failed
 * metadata read while generating the SQL as {@link UncheckedSQLException}, and a source table without columns as
 * {@link IllegalArgumentException}, before the target table is written.
 */
class DataTransferTableCopySqlGenerationTest extends DataTransferUtilTestSupport {

    private Connection targetConnection;
    private DatabaseMetaData targetMetaData;
    private DataSource targetDataSource;
    private final SQLException metadataFailure = new SQLException("metadata unavailable");

    @BeforeEach
    void setUpTarget() throws SQLException {
        targetConnection = mock(Connection.class);
        targetMetaData = mock(DatabaseMetaData.class);
        targetDataSource = mock(DataSource.class);
        when(targetDataSource.getConnection()).thenReturn(targetConnection);
        when(targetConnection.getMetaData()).thenReturn(targetMetaData);
        when(targetMetaData.getDatabaseProductName()).thenReturn("MySQL");
        when(targetMetaData.getDatabaseProductVersion()).thenReturn("8");
        when(targetMetaData.getIdentifierQuoteString()).thenReturn("`");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void copy_usesEachDriversQuotesAndPreservesExactColumnNames(final boolean explicitColumns) throws SQLException {
        final PreparedStatement insert = mock(PreparedStatement.class);
        when(targetConnection.prepareStatement(anyString())).thenReturn(insert);
        when(targetMetaData.getDatabaseProductName()).thenReturn("H2");
        when(targetMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(targetMetaData.storesUpperCaseIdentifiers()).thenReturn(true);
        when(mockDatabaseMetaData.storesLowerCaseIdentifiers()).thenReturn(true);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("ordinary");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("MixedCase");

        try (var policy = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);
            final List<String> columns = explicitColumns ? List.of("ordinary", "\"MixedCase\"") : List.of();
            assertEquals(0, DataTransferUtil.copyTable(mockConnection, "app.\"source-items\"").columns(columns).to(targetConnection, "app.\"archive-items\""));
            final String select = explicitColumns ? "ordinary, `MixedCase`" : "`ordinary`, `MixedCase`";
            final String values = explicitColumns ? "ordinary, \"MixedCase\"" : "\"ORDINARY\", \"MixedCase\"";
            verify(mockConnection).prepareStatement("SELECT " + select + " FROM app.`source-items`", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
            verify(targetConnection).prepareStatement("INSERT INTO app.\"archive-items\"(" + values + ") VALUES (?, ?)");
            verify(insert).close();
        }
    }

    private void assertMetadataFailure(final Executable copy) throws SQLException {
        final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, copy);

        assertSame(metadataFailure, failure.getCause());
        verify(targetConnection, never()).prepareStatement(anyString());
        verify(targetConnection, never()).prepareStatement(anyString(), anyInt(), anyInt());
        verify(mockPreparedStatement, atLeastOnce()).close();
    }

    @Test
    void targetIdentifierCaseFailureIsUncheckedForConnectionCopies() throws SQLException {
        when(targetMetaData.storesUpperCaseIdentifiers()).thenThrow(metadataFailure);

        assertMetadataFailure(() -> DataTransferUtil.copy(mockConnection, targetConnection, "source_table", "target_table"));
        assertMetadataFailure(() -> DataTransferUtil.copy(mockConnection, targetConnection, "source_table"));
        assertMetadataFailure(() -> DataTransferUtil.copyTable(mockConnection, "source_table").to(targetConnection, "target_table"));
        assertMetadataFailure(() -> DataTransferUtil.copyTable(mockConnection, "source_table").batchSize(10).to(targetConnection, "target_table"));
    }

    @Test
    void sourceIdentifierCaseFailureIsUnchecked() throws SQLException {
        when(mockDatabaseMetaData.storesLowerCaseIdentifiers()).thenThrow(metadataFailure);

        assertMetadataFailure(() -> DataTransferUtil.copy(mockConnection, targetConnection, "source_table", "target_table"));
    }

    @Test
    void targetIdentifierCaseFailureIsUncheckedForDataSourceCopies() throws SQLException {
        when(targetMetaData.storesUpperCaseIdentifiers()).thenThrow(metadataFailure);

        assertMetadataFailure(() -> DataTransferUtil.copy(mockDataSource, targetDataSource, "source_table", "target_table"));
        assertMetadataFailure(() -> DataTransferUtil.copyTable(mockDataSource, "source_table").to(targetDataSource, "target_table"));
        verify(mockConnection, atLeastOnce()).close();
        verify(targetConnection, atLeastOnce()).close();
    }

    @Test
    void sourceProbeFailureIsUnchecked() throws SQLException {
        when(mockPreparedStatement.executeQuery()).thenThrow(metadataFailure);

        assertMetadataFailure(() -> DataTransferUtil.copy(mockConnection, targetConnection, "source_table", "target_table"));
        assertMetadataFailure(() -> DataTransferUtil.copyTable(mockConnection, "source_table").to(targetConnection, "target_table"));
    }

    @Test
    void sourceTableWithoutColumnsIsRejected() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(0);

        for (final Executable copy : new Executable[] { () -> DataTransferUtil.copy(mockConnection, targetConnection, "source_table", "target_table"),
                () -> DataTransferUtil.copy(mockConnection, targetConnection, "source_table", "target_table", 10),
                () -> DataTransferUtil.copyTable(mockConnection, "source_table").to(targetConnection, "target_table"),
                () -> DataTransferUtil.copy(mockDataSource, targetDataSource, "source_table", "target_table"),
                () -> DataTransferUtil.copyTable(mockDataSource, "source_table").to(targetDataSource, "target_table") }) {
            assertEquals("No column found in table: source_table", assertThrows(IllegalArgumentException.class, copy).getMessage());
        }

        verify(targetConnection, never()).prepareStatement(anyString());
    }

    private static String invokeSqlGenerator(final String name, final Connection conn, final String tableName, final java.util.Collection<String> columns)
            throws Throwable {
        final java.lang.reflect.Method generator = DataTransferUtil.class.getDeclaredMethod(name, Connection.class, String.class, java.util.Collection.class);
        generator.setAccessible(true);

        try {
            return (String) generator.invoke(null, conn, tableName, columns);
        } catch (final java.lang.reflect.InvocationTargetException e) {
            throw e.getCause();
        }
    }

    // The SQL generators with explicit columns validate the table name before sizing their buffer by its length: a null
    // name is the documented IllegalArgumentException, not a NullPointerException (the public callers check it first).
    @Test
    void sqlGeneratorsWithColumnsRejectANullTableNameWithIllegalArgumentException() {
        for (final String generator : java.util.List.of("generateSelectSql", "generateInsertSql")) {
            assertThrows(IllegalArgumentException.class, () -> invokeSqlGenerator(generator, mockConnection, null, java.util.List.of("col1")), generator);
            assertThrows(IllegalArgumentException.class, () -> invokeSqlGenerator(generator, mockConnection, " ", java.util.List.of("col1")), generator);
        }
    }

    @Test
    void sqlGeneratorsWithColumnsRenderTheTableName() throws Throwable {
        assertEquals("SELECT col1, col2 FROM db.source_table",
                invokeSqlGenerator("generateSelectSql", mockConnection, "db.source_table", java.util.List.of("col1", "col2")));
        assertEquals("INSERT INTO db.target_table(col1, col2) VALUES (?, ?)",
                invokeSqlGenerator("generateInsertSql", mockConnection, "db.target_table", java.util.List.of("col1", "col2")));
    }
}
