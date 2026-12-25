package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.query.SqlDialect.ProductInfo;

class JdbcUtilMetadataTest extends JdbcUtilTestSupport {

    @ParameterizedTest
    @ValueSource(strings = { "users", "app.users", "\"MixedCase\"" })
    void missingDatabaseMetadataIsReportedBeforeAnyTableProbe(final String name) throws SQLException {
        when(mockConnection.getMetaData()).thenReturn(null);

        final SQLException columnFailure = assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, name));
        assertTrue(columnFailure.getMessage().contains("no database metadata"));
        final UncheckedSQLException tableFailure = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, name));
        assertEquals(columnFailure.getMessage(), tableFailure.getCause().getMessage());
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @Test
    void missingMetadataCannotTriggerDdl() throws SQLException {
        when(mockConnection.getMetaData()).thenReturn(null);

        assertThrows(UncheckedSQLException.class, () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT)"));
        assertThrows(UncheckedSQLException.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "users"));
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @Test
    void unavailableMetadataUsesTheSameDateFallbackAsADetachedStatement() throws SQLException {
        when(mockResultSet.getStatement()).thenReturn(mockStatement);
        when(mockStatement.getConnection()).thenReturn(mockConnection);
        when(mockConnection.getMetaData()).thenReturn(null);

        assertTrue(JdbcUtil.checkDateType(mockStatement));
        assertTrue(JdbcUtil.checkDateType(mockResultSet));
    }

    @ParameterizedTest
    @CsvSource({ "PostgreSQL,false", "Oracle,true" })
    void dateConversionUsesOnlyTheProductName(final String product, final boolean convert) throws SQLException {
        when(mockResultSet.getStatement()).thenReturn(mockStatement);
        when(mockStatement.getConnection()).thenReturn(mockConnection);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn(product);
        when(mockDatabaseMetaData.getDatabaseProductVersion()).thenThrow(new SQLException("no version available"));

        assertEquals(convert, JdbcUtil.checkDateType(mockResultSet));
        verify(mockDatabaseMetaData, never()).getDatabaseProductVersion();
    }

    @Test
    void productNameFailurePropagatesFromTheStatementAndFallsBackForTheCursor() throws SQLException {
        final SQLException failure = new SQLException("product name unavailable");
        when(mockResultSet.getStatement()).thenReturn(mockStatement);
        when(mockStatement.getConnection()).thenReturn(mockConnection);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenThrow(failure);

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.checkDateType(mockStatement)).getCause());
        assertTrue(JdbcUtil.checkDateType(mockResultSet));
        verify(mockDatabaseMetaData, never()).getDatabaseProductVersion();
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void tableExistsSeesTheTemporaryTableOnTheCurrentTransactionConnection(final boolean singleSlot) throws SQLException {
        final JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:metadata_" + UUID.randomUUID());
        final var pool = when(mockDataSource.getConnection()).thenAnswer(invocation -> h2.getConnection());
        if (singleSlot) {
            pool.thenThrow(new SQLException("Pool has only one connection"));
        }

        final Connection owned;
        try (SqlTransaction tx = JdbcUtil.beginTransaction(mockDataSource)) {
            owned = tx.connection();
            try (var statement = owned.createStatement()) {
                statement.execute("CREATE LOCAL TEMPORARY TABLE tx_table (id INT)");
                statement.executeUpdate("INSERT INTO tx_table VALUES (7)");
            }
            assertTrue(JdbcUtil.tableExists(mockDataSource, "tx_table"));
            assertFalse(JdbcUtil.tableExists(mockDataSource, "missing_table"));
            assertFalse(owned.isClosed());
            try (var query = JdbcUtil.prepareQuery(mockDataSource, "SELECT id FROM tx_table")) {
                assertEquals(7, query.queryForInt().getAsInt());
            }
            verify(mockDataSource).getConnection();
        }
        assertTrue(owned.isClosed());
    }

    @Test
    void tableLookupFailureDoesNotReleaseTheTransactionConnection() throws SQLException {
        final SQLException failure = new SQLException("metadata failed");
        when(mockConnection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        when(mockConnection.getAutoCommit()).thenReturn(true);
        try (SqlTransaction tx = JdbcUtil.beginTransaction(mockDataSource)) {
            when(mockConnection.getMetaData()).thenThrow(failure);
            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockDataSource, "tx_table")).getCause());
            verify(mockConnection, never()).close();
            verify(mockDataSource).getConnection();
        }
        verify(mockConnection).close();
    }

    @ParameterizedTest
    @ValueSource(ints = { 942, 208, 1146 })
    void missingTable_vendorCodesDoNotRequireAnEnglishDriverMessage(final int vendorCode) {
        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException(null, "42000", vendorCode)));
    }

    @Test
    void missingTable_onlyRecognizesMessagesOnDatabaseFailures() {
        assertFalse(JdbcUtil.isTableNotExistsException(new IllegalArgumentException("table not found")));
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException()));
        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("Table 'Orders' doesn't exist")));
        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("Object not found: Orders", "42501")));
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("Object not found: Orders, permission denied", "42501")));
    }

    @ParameterizedTest
    @ValueSource(strings = { "Column id not found", "Function lookup() does not exist", "Driver not found", "Role doesn't exist",
            "Savepoint not found while checking table users", "Service not found. SQL: SELECT 1 FROM users WHERE 1 > 2", "Table users: column email not found",
            "ERROR: column id of relation users does not exist", "Table users index idx not found", "Column 'no such table' not found",
            "Column x in table users not found", "View report uses function lookup() which does not exist" })
    void tableExists_unrelatedMissingResource_preservesDriverFailure(final String message) throws SQLException {
        final SQLException failure = new SQLException(message);
        when(mockPreparedStatement.execute()).thenThrow(failure);
        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "users")).getCause());
        verify(mockPreparedStatement).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "Table orders not found", "Table 'orders' doesn't exist", "Relation orders does not exist",
            "ORA-00942: table or view does not exist", "Object not found: orders", "no such table: orders",
            "ERROR: relation \"My Schema\".\"My Table\" does not exist", "Table 'db.column' not found", "View [my schema].[my view] does not exist",
            "[driver]Table \"my\"\"table\" not found", "Table not found: users", "user lacks privilege or object not found: ORDERS" })
    void tableExists_missingTableWithoutState_returnsFalse(final String message) throws SQLException {
        when(mockPreparedStatement.execute()).thenThrow(new SQLException(message));
        assertFalse(JdbcUtil.tableExists(mockConnection, "orders"));
        verify(mockPreparedStatement).close();
    }

    @Test
    void dropTableIfExists_missingDependency_isNotReportedAsAConcurrentDrop() throws SQLException {
        final SQLException failure = new SQLException("Function audit_drop() does not exist. SQL: DROP TABLE users", "42883");
        when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(failure);
        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "users")).getCause());
        verify(mockConnection).prepareStatement("DROP TABLE users");
        verify(mockPreparedStatement, times(2)).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void exactMetadataNamesDoNotDependOnUnquotedIdentifierCase(final boolean columns) throws SQLException {
        when(mockDatabaseMetaData.storesUpperCaseIdentifiers()).thenThrow(new java.sql.SQLFeatureNotSupportedException("unquoted names"));
        when(mockDatabaseMetaData.supportsSchemasInTableDefinitions()).thenReturn(true);
        when(mockDatabaseMetaData.getColumns(null, "a.b", "Mixed]Case", null)).thenReturn(mockResultSet);
        when(mockDatabaseMetaData.getTables(null, "a.b", "Mixed]Case", null)).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString("TABLE_NAME")).thenReturn("mixed]case", "Mixed]Case");
        when(mockResultSet.getString("TABLE_SCHEM")).thenReturn("a.b");
        when(mockResultSet.getString("COLUMN_NAME")).thenReturn("ID");

        final String table = "\"a.b\".[Mixed]]Case]";
        if (columns) {
            assertEquals(List.of("ID"), JdbcUtil.getColumnNames(mockConnection, table));
        } else {
            assertTrue(JdbcUtil.tableExists(mockDataSource, table));
        }

        verify(mockDatabaseMetaData, never()).storesUpperCaseIdentifiers();
        verify(mockDatabaseMetaData, never()).storesLowerCaseIdentifiers();
        verify(mockResultSet, times(columns ? 3 : 2)).next();
        verify(mockResultSet).close();
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void metadataLookupReadsOneEscapeSequenceAcrossSchemaTableAndCaseRetries(final boolean columns) throws SQLException {
        when(mockConnection.getSchema()).thenReturn("A_B");
        when(mockDatabaseMetaData.getSearchStringEscape()).thenReturn("!");
        when(mockDatabaseMetaData.getTables(null, "A!_B", "T!_1", null)).thenReturn(mockResultSet);
        when(mockDatabaseMetaData.getColumns(null, "A!_B", "T!_1", null)).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getString("TABLE_SCHEM")).thenReturn("A_B");
        when(mockResultSet.getString("TABLE_NAME")).thenReturn("T_1");
        when(mockResultSet.getString("COLUMN_NAME")).thenReturn("id");

        if (columns) {
            assertEquals(List.of("id"), JdbcUtil.getColumnNames(mockConnection, "t_1"));
        } else {
            assertTrue(JdbcUtil.tableExists(mockConnection, "t_1"));
        }

        verify(mockDatabaseMetaData).getSearchStringEscape();
        verify(mockResultSet).close();
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = { "USER", "user" })
    void eachDistinctMetadataSpellingIsRequestedOnlyOnce(final String table) throws SQLException {
        when(mockConnection.getSchema()).thenReturn("current");
        // A keyword cannot be probed with an unquoted SELECT. Both lookups exhaust the metadata variants.
        assertFalse(JdbcUtil.tableExists(mockConnection, table));
        assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, table));

        for (final String spelling : List.of("USER", "user")) {
            verify(mockDatabaseMetaData).getTables(null, "current", spelling, null);
            verify(mockDatabaseMetaData).getColumns(null, "current", spelling, null);
        }
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    // An unqualified name is looked up in the current schema only (case variants included). The former all-schemas rows
    // ("MIXED," / "mixed,") were removed: see unqualifiedTableOnlyInAnotherSchemaIsLeftToTheProbe.
    @ParameterizedTest(name = "table={0}, schema={1}")
    @CsvSource({ "MIXED, current", "mixed, current" })
    void tableLookupRetriesCaseInCurrentSchemaWithoutExecutingSql(final String spelling, final String schema) throws SQLException {
        when(mockConnection.getSchema()).thenReturn("current");
        when(mockDatabaseMetaData.getTables(null, schema, spelling, null)).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString("TABLE_NAME")).thenReturn("unrelated", spelling);
        when(mockResultSet.getString("TABLE_SCHEM")).thenReturn(schema);

        assertTrue(JdbcUtil.tableExists(mockConnection, "MiXeD"));

        verify(mockResultSet).close();
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @ParameterizedTest(name = "columns={0}, schema={1}")
    @CsvSource({ "MIXED, current", "mixed, current" })
    void columnLookupRetriesCaseInCurrentSchemaWithoutMixingTables(final String spelling, final String schema) throws SQLException {
        when(mockConnection.getSchema()).thenReturn("current");
        when(mockDatabaseMetaData.getColumns(null, schema, spelling, null)).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, true, true, false);
        when(mockResultSet.getString("TABLE_NAME")).thenReturn("unrelated", spelling, spelling);
        when(mockResultSet.getString("TABLE_SCHEM")).thenReturn(schema);
        when(mockResultSet.getString("TABLE_CAT")).thenReturn("first", "first", "different");
        when(mockResultSet.getString("COLUMN_NAME")).thenReturn("id");

        assertEquals(List.of("id"), JdbcUtil.getColumnNames(mockConnection, "MiXeD"));

        verify(mockResultSet).close();
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @Test
    void columnLookup_keepsOnlyTheFirstMatchingTableAndSchemaSpelling() throws SQLException {
        when(mockDatabaseMetaData.getColumns(null, "sales", "items", null)).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, true, true, true, false);
        when(mockResultSet.getString("TABLE_NAME")).thenReturn("Items", "ITEMS", "Items", "Items");
        when(mockResultSet.getString("TABLE_SCHEM")).thenReturn("Sales", "Sales", "SALES", "Sales");
        when(mockResultSet.getString("COLUMN_NAME")).thenReturn("id", "name");

        assertEquals(List.of("id", "name"), JdbcUtil.getColumnNames(mockConnection, "sales.items"));
        verify(mockResultSet, times(2)).getString("COLUMN_NAME");
        verify(mockResultSet).close();
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void columnLookup_keepsTheFirstFailureWhenClosingMetadataRows(final boolean readFails) throws SQLException {
        final SQLException readFailure = new SQLException("metadata read");
        final SQLException closeFailure = new SQLException("metadata close");
        when(mockDatabaseMetaData.getColumns(null, "sales", "items", null)).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getString("TABLE_NAME")).thenReturn("items");
        when(mockResultSet.getString("TABLE_SCHEM")).thenReturn("sales");
        if (readFails) {
            when(mockResultSet.getString("COLUMN_NAME")).thenThrow(readFailure);
        } else {
            when(mockResultSet.getString("COLUMN_NAME")).thenReturn("id");
        }
        doThrow(closeFailure).when(mockResultSet).close();

        final SQLException thrown = assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "sales.items"));
        assertSame(readFails ? readFailure : closeFailure, thrown);
        assertEquals(readFails ? List.of(closeFailure) : List.of(), List.of(thrown.getSuppressed()));
        verify(mockResultSet).getString("COLUMN_NAME");
        verify(mockResultSet).close();
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @Test
    void getColumnIndex_skipsColumnsWithNeitherALabelNorAName() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnName(2)).thenReturn("CODE");

        assertEquals(2, JdbcUtil.getColumnIndex(mockResultSetMetaData, "code"));
        assertEquals(-1, JdbcUtil.getColumnIndex(mockResultSetMetaData, "absent"));
    }

    @Test
    void columnIndexRejectsNullBeforeCallingTheDriver() throws SQLException {
        when(mockResultSet.getMetaData()).thenThrow(new SQLException("unavailable"));
        assertEquals(-1, JdbcUtil.getColumnIndex(mockResultSet, null));
        verify(mockResultSet, never()).getMetaData();
    }

    @Test
    void getColumnIndex_nullColumnNameReturnsNegativeOneWithoutReadingMetaData() throws SQLException {
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        assertEquals(-1, JdbcUtil.getColumnIndex(rsmd, null));
        verify(rsmd, never()).getColumnCount();
    }

    @Test
    void missingLabelSupportStillAllowsLookupByName() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenThrow(new SQLException("no label", "0A000"));
        when(mockResultSetMetaData.getColumnLabel(2)).thenThrow(new AbstractMethodError());
        when(mockResultSetMetaData.getColumnName(1)).thenReturn("A");
        when(mockResultSetMetaData.getColumnName(2)).thenReturn("B");
        when(mockResultSet.findColumn("b")).thenThrow(new java.sql.SQLFeatureNotSupportedException());
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(2)).thenReturn(42);

        assertEquals(List.of("A", "B"), JdbcUtil.getColumnLabels(mockResultSet));
        assertEquals(2, JdbcUtil.getColumnIndex(mockResultSet, "b"));
        assertEquals(List.of(42), JdbcUtil.getAllColumnValues(mockResultSet, "b"));
    }

    @Test
    void unsupportedPhysicalNamesDoNotHideLaterLabels() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("other");
        when(mockResultSetMetaData.getColumnName(1)).thenThrow(new UnsupportedOperationException());
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("total");

        assertEquals(2, JdbcUtil.getColumnIndex(mockResultSetMetaData, "TOTAL"));
        verify(mockResultSetMetaData, never()).getColumnName(2);
    }

    @Test
    void columnLookupPreservesOrdinaryMetadataErrors() throws SQLException {
        final SQLException failure = new SQLException("disconnected", "08006");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenThrow(failure);
        assertSame(failure, assertThrows(SQLException.class, () -> JdbcUtil.getColumnLabel(mockResultSetMetaData, 1)));
        assertSame(failure, assertThrows(SQLException.class, () -> JdbcUtil.getColumnIndex(mockResultSet, "CODE")));
        verify(mockResultSetMetaData, never()).getColumnName(1);
    }

    @Test
    void dropTablePreservesIdentifierMetadataFailureBeforeIssuingSql() throws SQLException {
        final SQLException failure = new SQLException("identifier metadata unavailable");
        when(mockDatabaseMetaData.storesUpperCaseIdentifiers()).thenThrow(failure);

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "records")).getCause());
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @Test
    public void testGetDBProductInfo_DataSource() throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("MySQL");
        when(mockDatabaseMetaData.getDatabaseProductVersion()).thenReturn("8.0.23");

        ProductInfo info = JdbcUtil.getDBProductInfo(mockDataSource);

        assertNotNull(info);
        assertEquals("MySQL", info.name());
        assertEquals("8.0.23", info.version());
    }

    @Test
    public void testGetDBProductInfo_Connection() throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockDatabaseMetaData.getDatabaseProductVersion()).thenReturn("12.5");

        ProductInfo info = JdbcUtil.getDBProductInfo(mockConnection);

        assertNotNull(info);
        assertEquals("PostgreSQL", info.name());
        assertEquals("12.5", info.version());
    }

    // getDBProductInfo edge cases
    @Test
    public void testGetDBProductInfo_MariaDBProductName() throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("MariaDB");
        when(mockDatabaseMetaData.getDatabaseProductVersion()).thenReturn("10.5.9");

        ProductInfo info = JdbcUtil.getDBProductInfo(mockConnection);

        assertNotNull(info);
        assertEquals("MariaDB", info.name());
        assertEquals("10.5.9", info.version());
    }

    @Test
    public void testGetDBProductInfo_NullConnectionThrowsIllegalArgumentException() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getDBProductInfo((Connection) null));
    }

    @Test
    public void testGetDBProductInfo_NullProductNameThrowsIllegalArgumentException() throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn(null);
        when(mockDatabaseMetaData.getDatabaseProductVersion()).thenReturn(null);

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getDBProductInfo(mockConnection));
    }

    @Test
    public void testGetDBProductInfo_NullProductVersionIsNormalized() throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("TestDB");
        when(mockDatabaseMetaData.getDatabaseProductVersion()).thenReturn(null);

        ProductInfo info = JdbcUtil.getDBProductInfo(mockConnection);

        assertNotNull(info);
        assertEquals("TestDB", info.name());
        assertEquals("", info.version());
    }

    // getDBProductInfo DataSource overload with SQLException when Spring bypassed
    @Test
    public void testGetDBProductInfo_DataSource_SQLException() throws SQLException {
        when(mockDataSource.getConnection()).thenThrow(new SQLException("connection failed"));

        JdbcUtil.runIgnoringSpringTransaction(() -> {
            assertThrows(UncheckedSQLException.class, () -> JdbcUtil.getDBProductInfo(mockDataSource));
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void productMetadataFailurePreservesCauseAndConnectionOwnership(final boolean fromDataSource) throws SQLException {
        final SQLException failure = new SQLException("product metadata unavailable");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenThrow(failure);

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> {
            if (fromDataSource) {
                JdbcUtil.getDBProductInfo(mockDataSource);
            } else {
                JdbcUtil.getDBProductInfo(mockConnection);
            }
        }).getCause());
        verify(mockConnection, org.mockito.Mockito.times(fromDataSource ? 1 : 0)).close();
    }

    @Test
    void getDBProductInfo_loggerFails_preservesMetadataFailureAndReleasesConnection() throws SQLException {
        final SQLException failure = new SQLException("metadata unavailable");
        final AssertionError log = new AssertionError("appender");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenThrow(failure);

        FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to read database product metadata", new AtomicInteger(), () -> log,
                () -> assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.getDBProductInfo(mockDataSource)).getCause()));

        assertArrayEquals(new Throwable[] { log }, failure.getSuppressed());
        verify(mockConnection).close();
    }

    @Test
    public void testGetColumnCount() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(5);

        int count = JdbcUtil.getColumnCount(mockResultSet);
        assertEquals(5, count);
    }

    @Test
    public void testGetColumnNames() throws SQLException {
        when(mockConnection.prepareStatement(anyString())).thenReturn(mockPreparedStatement);
        when(mockPreparedStatement.executeQuery()).thenReturn(mockResultSet);
        when(mockResultSet.getMetaData()).thenReturn(mockResultSetMetaData);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(3);
        when(mockResultSetMetaData.getColumnName(1)).thenReturn("id");
        when(mockResultSetMetaData.getColumnName(2)).thenReturn("name");
        when(mockResultSetMetaData.getColumnName(3)).thenReturn("age");

        List<String> columns = JdbcUtil.getColumnNames(mockConnection, "users");

        assertEquals(3, columns.size());
        assertEquals("id", columns.get(0));
        assertEquals("name", columns.get(1));
        assertEquals("age", columns.get(2));
    }

    // A two-part "schema.table" name splits into schema/table (JdbcUtil L1840-1843) and the columns
    // are read from JDBC metadata via getColumnNamesFromMetadata (L1915-1941).
    @Test
    public void testGetColumnNames_TwoPartName_FromMetadata() throws SQLException {
        final ResultSet colsRs = mock(ResultSet.class);
        when(mockConnection.getCatalog()).thenReturn("cat");
        when(mockConnection.getSchema()).thenReturn("myschema");
        when(mockDatabaseMetaData.getColumns("cat", "myschema", "users", null)).thenReturn(colsRs);
        when(colsRs.next()).thenReturn(true, true, false);
        when(colsRs.getString("TABLE_NAME")).thenReturn("users");
        when(colsRs.getString("TABLE_SCHEM")).thenReturn("myschema");
        when(colsRs.getString("TABLE_CAT")).thenReturn("cat");
        when(colsRs.getString("COLUMN_NAME")).thenReturn("id", "name");

        final List<String> cols = JdbcUtil.getColumnNames(mockConnection, "myschema.users");
        assertEquals(Arrays.asList("id", "name"), cols);
    }

    @Test
    public void testGetColumnNames_DriverWithoutGetSchema() throws SQLException {
        final ResultSet columns = mock(ResultSet.class);
        when(mockConnection.getSchema()).thenThrow(new AbstractMethodError("JDBC 4.0 driver"));
        when(mockDatabaseMetaData.getColumns(null, null, "users", null)).thenReturn(columns);
        when(columns.next()).thenReturn(true, false);
        when(columns.getString("TABLE_NAME")).thenReturn("users");
        when(columns.getString("COLUMN_NAME")).thenReturn("id");

        assertEquals(List.of("id"), JdbcUtil.getColumnNames(mockConnection, "users"));
        verify(columns).close();
    }

    // A three-part "catalog.schema.table" name fills all three slots (JdbcUtil L1844-1848).
    @Test
    public void testGetColumnNames_ThreePartName_FromMetadata() throws SQLException {
        final ResultSet colsRs = mock(ResultSet.class);
        when(mockDatabaseMetaData.getColumns("mycat", "myschema", "users", null)).thenReturn(colsRs);
        when(colsRs.next()).thenReturn(true, false);
        when(colsRs.getString("TABLE_NAME")).thenReturn("users");
        when(colsRs.getString("TABLE_SCHEM")).thenReturn("myschema");
        when(colsRs.getString("TABLE_CAT")).thenReturn("mycat");
        when(colsRs.getString("COLUMN_NAME")).thenReturn("id");

        final List<String> cols = JdbcUtil.getColumnNames(mockConnection, "mycat.myschema.users");
        assertEquals(Arrays.asList("id"), cols);
    }

    @Test
    public void testGetColumnNames_DelimitedNameRequiresExactMetadataMatchAndNoUnquotedFallback() throws SQLException {
        final ResultSet columns = mock(ResultSet.class);
        when(mockConnection.getCatalog()).thenReturn(null);
        when(mockConnection.getSchema()).thenReturn(null);
        when(mockDatabaseMetaData.getColumns(null, null, "mixedCase", null)).thenReturn(columns);
        when(columns.next()).thenReturn(true, false);
        when(columns.getString("TABLE_NAME")).thenReturn("MIXEDCASE");
        when(columns.getString("COLUMN_NAME")).thenReturn("wrong_id");

        assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "\"mixedCase\""));

        verify(mockDatabaseMetaData, never()).getColumns(null, null, "MIXEDCASE", null);
        verify(mockDatabaseMetaData, never()).getColumns(null, null, "mixedcase", null);
        verify(mockConnection, never()).prepareStatement("SELECT * FROM mixedCase WHERE 1 > 2");
    }

    // USER can be parsed as a value expression, so the disabled-quoting policy must skip this fallback entirely.
    @Test
    public void testGetColumnNames_FallbackSkipsCaseFoldedReservedWord() throws SQLException {
        when(mockDatabaseMetaData.storesLowerCaseIdentifiers()).thenReturn(true);
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        // Any other fallback text reaches the default mock statement, which (like PostgreSQL's "FROM user") reports [user].
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnName(1)).thenReturn("user");
        when(mockConnection.prepareStatement("SELECT * FROM \"user\" WHERE 1 > 2")).thenThrow(new SQLException("relation \"user\" does not exist", "42P01"));
        when(mockConnection.prepareStatement("SELECT * FROM \"public\".\"user\" WHERE 1 > 2"))
                .thenThrow(new SQLException("relation \"public.user\" does not exist", "42P01"));

        assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "User"));
        assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "public.user"));

        verify(mockConnection, never()).prepareStatement(anyString());
    }

    // Guard (passes before and after the quoting fix): without a canonical identifier case (e.g. MySQL, SQL Server), the
    // fallback keeps the unquoted name and does not read the quote string.
    @Test
    public void testGetColumnNames_FallbackUnquotedWithoutCanonicalCase() throws SQLException {
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("`");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnName(1)).thenReturn("id");

        assertEquals(List.of("id"), JdbcUtil.getColumnNames(mockConnection, "plain_tbl"));

        verify(mockConnection).prepareStatement("SELECT * FROM plain_tbl WHERE 1 > 2");
        verify(mockDatabaseMetaData, never()).getIdentifierQuoteString();
    }

    // Preserve the caller's qualification and canonical case without adding delimiters.
    @Test
    public void testGetColumnNames_FallbackFoldsEveryPartOfThreePartName() throws SQLException {
        when(mockDatabaseMetaData.storesUpperCaseIdentifiers()).thenReturn(true);
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnName(1)).thenReturn("ID");

        assertEquals(List.of("ID"), JdbcUtil.getColumnNames(mockConnection, "appdb.sales.orders"));

        verify(mockConnection).prepareStatement("SELECT * FROM APPDB.SALES.ORDERS WHERE 1 > 2");
        verify(mockDatabaseMetaData, never()).getIdentifierQuoteString();
    }

    // JDBC allows TABLE_CAT to be null even when Connection.getCatalog() is not (e.g. older pgjdbc).
    // A delimited name has no SELECT fallback, so rejecting such rows made the lookup fail outright.
    @Test
    public void testGetColumnNames_NullTableCatalogInMetadataStillMatchesConnectionCatalog() throws SQLException {
        final ResultSet colsRs = mock(ResultSet.class);
        when(mockConnection.getCatalog()).thenReturn("appdb");
        when(mockConnection.getSchema()).thenReturn("public");
        when(mockDatabaseMetaData.getColumns("appdb", "public", "Order Items", null)).thenReturn(colsRs);
        when(colsRs.next()).thenReturn(true, true, false);
        when(colsRs.getString("TABLE_NAME")).thenReturn("Order Items");
        when(colsRs.getString("TABLE_SCHEM")).thenReturn("public");
        when(colsRs.getString("TABLE_CAT")).thenReturn(null);
        when(colsRs.getString("COLUMN_NAME")).thenReturn("id", "qty");

        assertEquals(Arrays.asList("id", "qty"), JdbcUtil.getColumnNames(mockConnection, "\"Order Items\""));
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @Test
    void tableLookup_normalizesEmptyCatalogConsistentlyBetweenTableExistsAndGetColumnNames() throws SQLException {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final ResultSet tablesRs = mock(ResultSet.class);
        final ResultSet colsRs = mock(ResultSet.class);

        when(conn.getMetaData()).thenReturn(meta);
        when(conn.getCatalog()).thenReturn("");
        when(conn.getSchema()).thenReturn("PUBLIC");
        when(meta.getTables(null, "PUBLIC", "orders", null)).thenReturn(tablesRs);
        when(tablesRs.next()).thenReturn(true, false);
        when(meta.getColumns(null, "PUBLIC", "orders", null)).thenReturn(colsRs);
        when(colsRs.next()).thenReturn(true, false);
        when(colsRs.getString("TABLE_NAME")).thenReturn("orders");
        when(colsRs.getString("TABLE_SCHEM")).thenReturn("PUBLIC");
        when(colsRs.getString("TABLE_CAT")).thenReturn("MY_CAT");
        when(colsRs.getString("COLUMN_NAME")).thenReturn("id");

        assertTrue(JdbcUtil.tableExists(conn, "orders"));
        assertEquals(List.of("id"), JdbcUtil.getColumnNames(conn, "orders"));
    }

    // getColumnNames validation
    @Test
    public void testGetColumnNames_NullConnection() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnNames(null, "users"));
    }

    @Test
    public void testGetColumnNames_BlankTableName() throws SQLException {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnNames(mockConnection, ""));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnNames(mockConnection, "   "));
    }

    // When neither the metadata lookups nor the SELECT fallback yield any column, a SQLException is
    // raised (JdbcUtil L1886); getColumns returning null also exercises the rs==null guard (L1911).
    @Test
    public void testGetColumnNames_NoColumnsFound_Throws() throws SQLException {
        when(mockConnection.getCatalog()).thenReturn(null);
        when(mockConnection.getSchema()).thenReturn(null);
        // getColumns(...) is unstubbed -> returns null -> emptyList for every metadata attempt.
        // The SELECT fallback runs against the default mock statement whose metadata reports 0 columns.
        when(mockResultSetMetaData.getColumnCount()).thenReturn(0);

        assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "ghost_table"));
    }

    // Like tableExists, the getColumnNames fallback probe must not abort the caller's open PostgreSQL transaction (25P02):
    // a failed probe is rolled back to a savepoint (a rollback failure is attached as suppressed) before propagating.
    @ParameterizedTest(name = "rollbackFails={0}")
    @ValueSource(booleans = { false, true })
    void columnNameProbeOnPostgreSqlRollsBackToSavepointWhenItFails(final boolean rollbackFails) throws SQLException {
        final java.sql.Savepoint savepoint = mock(java.sql.Savepoint.class);
        final SQLException notFound = new SQLException("relation \"missing_tbl\" does not exist", "42P01");
        final SQLException connectionLost = new java.sql.SQLNonTransientConnectionException("connection lost", "08006");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        when(mockConnection.prepareStatement("SELECT * FROM missing_tbl WHERE 1 > 2")).thenThrow(notFound);

        if (rollbackFails) {
            doThrow(connectionLost).when(mockConnection).rollback(savepoint);
        }

        assertSame(notFound, assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "missing_tbl")));

        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
        assertArrayEquals(rollbackFails ? new Throwable[] { connectionLost } : new Throwable[0], notFound.getSuppressed());
    }

    @Test
    void columnNameProbeReleasesItsSavepointOnSuccessAndNeedsNoneOutsideAPostgreSqlTransaction() throws SQLException {
        final java.sql.Savepoint savepoint = mock(java.sql.Savepoint.class);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnName(1)).thenReturn("id");

        assertEquals(List.of("id"), JdbcUtil.getColumnNames(mockConnection, "orders"));
        verify(mockConnection).releaseSavepoint(savepoint);
        verify(mockConnection, never()).rollback(savepoint);

        // Auto-commit mode, or a database that rolls back only the failed statement: no savepoint.
        when(mockConnection.getAutoCommit()).thenReturn(true);
        assertEquals(List.of("id"), JdbcUtil.getColumnNames(mockConnection, "orders"));
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("MySQL");
        assertEquals(List.of("id"), JdbcUtil.getColumnNames(mockConnection, "orders"));

        verify(mockConnection).setSavepoint();
    }

    // Only an SQLException of the probe rolled back to the savepoint: a RuntimeException, Error or undeclared checked
    // exception (Kotlin, sneaky throw) skipped the rollback and the release, leaving the caller's PostgreSQL transaction aborted.
    @ParameterizedTest(name = "failure={0}")
    @ValueSource(ints = { 0, 1, 2 })
    void columnNameProbeOnPostgreSqlRollsBackToSavepointWhenItFailsWithANonSqlException(final int failureKind) throws SQLException {
        final java.sql.Savepoint savepoint = mock(java.sql.Savepoint.class);
        final Throwable failure = switch (failureKind) {
            case 0 -> new IllegalStateException("driver bug");
            case 1 -> new AssertionError("driver bug");
            default -> new java.io.IOException("undeclared");
        };
        final SQLException rollbackFailure = new SQLException("rollback failed");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        when(mockConnection.prepareStatement("SELECT * FROM missing_tbl WHERE 1 > 2")).thenAnswer(invocation -> {
            throw failure;
        });
        doThrow(rollbackFailure).when(mockConnection).rollback(savepoint);

        assertSame(failure, assertThrows(failure.getClass(), () -> JdbcUtil.getColumnNames(mockConnection, "missing_tbl")));

        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
        assertArrayEquals(new Throwable[] { rollbackFailure }, failure.getSuppressed());
    }

    // closeQuietlyAfter keeps the probe's SQLException primary when closing its statement throws an Error, so the probe
    // failure still reaches the savepoint rollback.
    @Test
    void columnNameProbeOnPostgreSqlRollsBackToSavepointWhenStatementCloseThrowsAnErrorAfterTheProbeFailed() throws SQLException {
        final java.sql.Savepoint savepoint = mock(java.sql.Savepoint.class);
        final SQLException probeFailure = new SQLException("relation \"missing_tbl\" does not exist", "42P01");
        final LinkageError closeError = new LinkageError("close failed");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        when(mockPreparedStatement.executeQuery()).thenThrow(probeFailure);
        doThrow(closeError).when(mockPreparedStatement).close();

        assertSame(probeFailure, assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "missing_tbl")));

        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
        assertArrayEquals(new Throwable[] { closeError }, probeFailure.getSuppressed());
    }

    // The same in tableExists: a non-SQL failure of the probe left the PostgreSQL transaction aborted.
    @ParameterizedTest(name = "failure={0}")
    @ValueSource(ints = { 0, 1, 2 })
    void tableExistsProbeOnPostgreSqlRollsBackToSavepointWhenItFailsWithANonSqlException(final int failureKind) throws SQLException {
        final java.sql.Savepoint savepoint = mock(java.sql.Savepoint.class);
        final Throwable failure = switch (failureKind) {
            case 0 -> new IllegalStateException("driver bug");
            case 1 -> new AssertionError("driver bug");
            default -> new java.io.IOException("undeclared");
        };
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        when(mockPreparedStatement.execute()).thenAnswer(invocation -> {
            throw failure;
        });

        assertSame(failure, assertThrows(failure.getClass(), () -> JdbcUtil.tableExists(mockConnection, "users")));

        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
        verify(mockPreparedStatement).close();
    }

    // getColumnLabels
    @Test
    public void testGetColumnLabels() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("user_id");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("");
        when(mockResultSetMetaData.getColumnName(2)).thenReturn("user_name");

        List<String> labels = JdbcUtil.getColumnLabels(mockResultSet);

        assertEquals(2, labels.size());
        assertEquals("user_id", labels.get(0));
        assertEquals("user_name", labels.get(1));
    }

    @Test
    public void testGetColumnLabel() throws SQLException {
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("label");
        when(mockResultSetMetaData.getColumnName(1)).thenReturn("name");

        String label = JdbcUtil.getColumnLabel(mockResultSetMetaData, 1);
        assertEquals("label", label);

        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("");
        when(mockResultSetMetaData.getColumnName(2)).thenReturn("name");
        String nameAsLabel = JdbcUtil.getColumnLabel(mockResultSetMetaData, 2);
        assertEquals("name", nameAsLabel);
    }

    @Test
    public void testGetColumnIndexByResultSet() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(3);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("name");
        when(mockResultSetMetaData.getColumnLabel(3)).thenReturn("age");

        int index = JdbcUtil.getColumnIndex(mockResultSet, "name");
        assertEquals(2, index);

        int notFound = JdbcUtil.getColumnIndex(mockResultSet, "unknown");
        assertEquals(-1, notFound);
    }

    @Test
    public void testGetColumnIndexByMetaData() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("name");

        int index = JdbcUtil.getColumnIndex(mockResultSetMetaData, "name");
        assertEquals(2, index);
    }

    @Test
    void tableExistsDataSourceReleasesConnectionAfterMetadataFailure() throws SQLException {
        final SQLException failure = new SQLException("metadata access denied", "42501");
        when(mockConnection.getMetaData()).thenThrow(failure);

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockDataSource, "users")).getCause());

        verify(mockDataSource).getConnection();
        verify(mockConnection).close();
    }

    @Test
    void tableExists_permissionDeniedDuringProbe_preservesFailureAndRestoresSavepoint() throws SQLException {
        final SQLException failure = new SQLException("permission denied for table users", "42501");
        final java.sql.Savepoint savepoint = mock(java.sql.Savepoint.class);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        when(mockPreparedStatement.execute()).thenThrow(failure);

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "users")).getCause());

        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
        verify(mockPreparedStatement).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "books.app.order-items", "archived-books.app.items", "books.old-app.items" })
    void tableExists_avoidsUnquotedProbesForComplexTableSchemaOrCatalogNames(final String table) throws SQLException {
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn(" ");
        try (var policy = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);
            assertFalse(JdbcUtil.tableExists(mockConnection, table));
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcUtil.toQualifiedSqlIdentifier(mockConnection, table, "tableName"));
            assertTrue(failure.getMessage().contains(table));
            verify(mockConnection, never()).prepareStatement(anyString());
        }
    }

    @Test
    void tableExists_quotesEveryCaseFoldedPartOfTheProbe() throws SQLException {
        when(mockDatabaseMetaData.storesUpperCaseIdentifiers()).thenReturn(true);
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        try (var policy = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);
            assertTrue(JdbcUtil.tableExists(mockConnection, "books.app.items"));
            verify(mockDatabaseMetaData).getTables("BOOKS", "APP", "ITEMS", null);
            verify(mockConnection).prepareStatement("SELECT 1 FROM \"BOOKS\".\"APP\".\"ITEMS\" WHERE 1 > 2");
            verify(mockPreparedStatement).close();
        }
    }

    @Test
    void dropTableIfExists_missingQuotedTableDoesNotRetryWithInvalidBareName() throws SQLException {
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(mockDatabaseMetaData.getTables(null, "app", "order-items", null)).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true);
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("table not found", "42S02"));

        try (var policy = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);
            assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "app.order-items"));
            verify(mockConnection).prepareStatement("DROP TABLE \"app\".\"order-items\"");
            verify(mockConnection, times(1)).prepareStatement(anyString());
            verify(mockPreparedStatement).close();
        }
    }

    private enum DropResult {
        SUCCESS, CONCURRENT_DROP, PERMISSION_DENIED, DRIVER_ERROR
    }

    @ParameterizedTest
    @EnumSource(DropResult.class)
    void dropTableIfExists_bareRetryOnANonAbortingDriverKeepsTheConnectionUsable(final DropResult outcome) throws SQLException {
        final PreparedStatement retry = mock(PreparedStatement.class);
        final SQLException denied = new SQLException("permission denied", "42501");
        final LinkageError driverFailure = new LinkageError("driver stopped");
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(mockDatabaseMetaData.getTables(null, "app", "users", null)).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true);
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("quoted table missing", "42S02"));
        when(mockConnection.prepareStatement("DROP TABLE app.users")).thenReturn(retry);

        try (var policy = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);
            switch (outcome) {
                case SUCCESS -> assertTrue(JdbcUtil.dropTableIfExists(mockConnection, "app.users"));
                case CONCURRENT_DROP -> {
                    when(retry.execute()).thenThrow(new SQLException("table missing", "42S02"));
                    assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "app.users"));
                }
                case PERMISSION_DENIED -> {
                    when(retry.execute()).thenThrow(denied);
                    assertSame(denied, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "app.users")).getCause());
                }
                case DRIVER_ERROR -> {
                    when(retry.execute()).thenThrow(driverFailure);
                    assertSame(driverFailure, assertThrows(LinkageError.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "app.users")));
                }
            }
        }
        verify(mockConnection).prepareStatement("DROP TABLE \"app\".\"users\"");
        verify(mockPreparedStatement).close();
        verify(retry).execute();
        verify(retry).close();
        verify(mockConnection, never()).setSavepoint();
        verify(mockConnection, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void dropTableIfExists_doesNotRetryExplicitDelimitersOrRepeatTheSameStatement(final boolean delimited) throws SQLException {
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn(delimited ? "\"" : " ");
        when(mockDatabaseMetaData.getTables(null, "app", "users", null)).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true);
        when(mockResultSet.getString("TABLE_NAME")).thenReturn("users");
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("table missing", "42S02"));
        try (var policy = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);
            assertFalse(JdbcUtil.dropTableIfExists(mockConnection, delimited ? "app.\"users\"" : "app.users"));
        }
        verify(mockConnection).prepareStatement(delimited ? "DROP TABLE \"app\".\"users\"" : "DROP TABLE app.users");
        verify(mockConnection).prepareStatement(anyString());
        verify(mockPreparedStatement).close();
    }

    @Test
    void dropTableIfExists_skipsBareRetryWhenTheRecheckConfirmsTheTableDisappeared() throws SQLException {
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(mockDatabaseMetaData.getTables(null, "app", "users", null)).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("table missing", "42S02"));

        try (var policy = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);
            assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "app.users"));
        }
        verify(mockConnection).prepareStatement("DROP TABLE \"app\".\"users\"");
        verify(mockConnection, never()).prepareStatement("DROP TABLE app.users");
        verify(mockConnection, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void tableChanges_withoutSavepointsDoNotTranslateDriverErrorsOrRollbackCallerWork(final boolean create) throws SQLException {
        final LinkageError failure = new LinkageError("driver error");
        if (create) {
            when(mockPreparedStatement.execute()).thenThrow(new SQLException("table missing", "42S02")).thenThrow(failure);
            assertSame(failure, assertThrows(LinkageError.class, () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users(id INT)")));
        } else {
            when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(failure);
            assertSame(failure, assertThrows(LinkageError.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "users")));
        }
        verify(mockConnection, never()).setSavepoint();
        verify(mockConnection, never()).rollback();
        verify(mockConnection, never()).close();
        verify(mockPreparedStatement, times(2)).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void tableChanges_loggerFails_preservesDdlFailure(final boolean create) throws SQLException {
        final SQLException ddl = new SQLException("DDL failed", "42000");
        final AssertionError log = new AssertionError("appender");
        if (create) {
            when(mockPreparedStatement.execute()).thenThrow(new SQLException("missing", "42S02"), ddl, new SQLException("missing", "42S02"));
        } else {
            when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(ddl);
        }

        FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, create ? "Failed to create table" : "Failed to drop table", new AtomicInteger(), () -> log,
                () -> assertSame(ddl, assertThrows(UncheckedSQLException.class, () -> {
                    if (create) {
                        JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users(id INT)");
                    } else {
                        JdbcUtil.dropTableIfExists(mockConnection, "users");
                    }
                }).getCause()));
        assertArrayEquals(new Throwable[] { log }, ddl.getSuppressed());
        verify(mockConnection, never()).close();
    }

    @Test
    void dropTableIfExists_permissionDenied_preservesFailure() throws SQLException {
        final ResultSet tables = mock(ResultSet.class);
        final SQLException failure = new SQLException("must be owner of table users", "42501");
        when(mockDatabaseMetaData.getTables(null, null, "users", null)).thenReturn(tables);
        when(tables.next()).thenReturn(true);
        when(mockPreparedStatement.execute()).thenThrow(failure);

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "users")).getCause());

        verify(mockConnection).prepareStatement("DROP TABLE users");
        verify(mockPreparedStatement).close();
    }

    @Test
    void tableExists_hsqlMissingObjectDiagnostic_stillReturnsFalse() throws SQLException {
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("user lacks privilege or object not found: USERS", "42501", -5501));

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));

        verify(mockPreparedStatement).close();
    }

    // SQLite reports a missing table only in its message, with no SQLState and the generic SQLITE_ERROR code 1
    // (sqlite-jdbc): unmatched, tableExists threw UncheckedSQLException for a table that does not exist.
    @Test
    void tableExists_sqliteNoSuchTableDiagnostic_returnsFalse() throws SQLException {
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("[SQLITE_ERROR] SQL error or missing database (no such table: t)", null, 1));

        assertFalse(JdbcUtil.tableExists(mockConnection, "t"));

        verify(mockPreparedStatement).close();
    }

    // The concurrent-drop path of dropTableIfExists uses the same check: a table that exists when checked but is gone when
    // the DROP runs is reported as not dropped (false), also with SQLite's message-only diagnostic.
    @Test
    void dropTableIfExists_sqliteNoSuchTableAfterConcurrentDrop_returnsFalse() throws SQLException {
        final ResultSet tables = mock(ResultSet.class);
        when(mockDatabaseMetaData.getTables(null, null, "t", null)).thenReturn(tables);
        when(tables.next()).thenReturn(true);
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("[SQLITE_ERROR] SQL error or missing database (no such table: t)", null, 1));

        assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "t"));

        verify(mockConnection).prepareStatement("DROP TABLE t");
        verify(mockPreparedStatement).close();
    }

    @Test
    void tableExistsDataSourceRejectsMalformedNameBeforeAcquiringConnection() throws SQLException {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.tableExists(mockDataSource, "a..b"));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.tableExists(mockDataSource, "a.b.c.d"));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.tableExists(mockDataSource, "\"unclosed"));

        verify(mockDataSource, never()).getConnection();
    }

    @Test
    public void testDoesTableExist() throws SQLException {
        when(mockPreparedStatement.execute()).thenReturn(true);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSet.next()).thenReturn(false);

        boolean exists = JdbcUtil.tableExists(mockConnection, "users");
        assertTrue(exists);

        when(mockPreparedStatement.execute()).thenThrow(new SQLException("Table not found", "42S02"));
        boolean notExists = JdbcUtil.tableExists(mockConnection, "nonexistent");
        assertFalse(notExists);
    }

    @Test
    public void testDoesTableExist_WithQuotedDotIdentifier() throws SQLException {
        final ResultSet tableRs = mock(ResultSet.class);

        when(mockDatabaseMetaData.getTables(null, null, "sales.data", null)).thenReturn(tableRs);
        when(tableRs.next()).thenReturn(true, false);
        when(tableRs.getString("TABLE_NAME")).thenReturn("sales.data");

        assertTrue(JdbcUtil.tableExists(mockConnection, "\"sales.data\""));
    }

    @Test
    public void testTableExists_UnqualifiedNameUsesCurrentCatalog() throws SQLException {
        final ResultSet tableRs = mock(ResultSet.class);
        when(mockConnection.getCatalog()).thenReturn("current_catalog");
        when(mockDatabaseMetaData.getTables("current_catalog", null, "users", null)).thenReturn(tableRs);
        when(tableRs.next()).thenReturn(true);

        assertTrue(JdbcUtil.tableExists(mockConnection, "users"));
        verify(mockDatabaseMetaData).getTables("current_catalog", null, "users", null);
    }

    @Test
    public void testTableExists_DriverWithoutGetSchema() throws SQLException {
        final ResultSet tables = mock(ResultSet.class);
        when(mockConnection.getSchema()).thenThrow(new AbstractMethodError("JDBC 4.0 driver"));
        when(mockDatabaseMetaData.getTables(null, null, "users", null)).thenReturn(tables);
        when(tables.next()).thenReturn(true);

        assertTrue(JdbcUtil.tableExists(mockConnection, "users"));
        verify(tables).close();
    }

    // An unqualified name must not match a table that exists only in another schema (e.g. one outside the PostgreSQL search
    // path): createTableIfNotExists would then skip creating it. Metadata is consulted in the current schema only and the
    // answer is left to the probe, which follows the database's own name resolution.
    @Test
    void unqualifiedTableOnlyInAnotherSchemaIsLeftToTheProbe() throws SQLException {
        final ResultSet otherSchemaRows = mock(ResultSet.class);
        when(mockConnection.getSchema()).thenReturn("current");
        when(mockDatabaseMetaData.getTables(isNull(), isNull(), anyString(), isNull())).thenReturn(otherSchemaRows);
        when(mockDatabaseMetaData.getColumns(isNull(), isNull(), anyString(), isNull())).thenReturn(otherSchemaRows);
        when(otherSchemaRows.next()).thenReturn(true, false);
        when(otherSchemaRows.getString("TABLE_NAME")).thenReturn("orders");
        when(otherSchemaRows.getString("TABLE_SCHEM")).thenReturn("other");
        when(otherSchemaRows.getString("COLUMN_NAME")).thenReturn("other_id");
        final SQLException tableMissing = new SQLException("Table 'orders' doesn't exist", "42S02");
        when(mockConnection.prepareStatement("SELECT 1 FROM orders WHERE 1 > 2")).thenThrow(tableMissing);
        when(mockConnection.prepareStatement("SELECT * FROM orders WHERE 1 > 2")).thenThrow(tableMissing);

        assertFalse(JdbcUtil.tableExists(mockConnection, "orders"));
        assertSame(tableMissing, assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "orders")));

        verify(mockDatabaseMetaData, org.mockito.Mockito.atLeastOnce()).getTables(null, "current", "orders", null);
        verify(mockDatabaseMetaData, org.mockito.Mockito.atLeastOnce()).getColumns(null, "current", "orders", null);
        verify(mockDatabaseMetaData, never()).getTables(isNull(), isNull(), anyString(), isNull());
        verify(mockDatabaseMetaData, never()).getColumns(isNull(), isNull(), anyString(), isNull());
    }

    // On PostgreSQL the search path comes from current_schemas(true): a delimited name missing from the current schema is
    // looked up in the other schemas in that order (the query runs under a savepoint inside a transaction).
    @Test
    void delimitedNameIsLookedUpAlongThePostgreSqlSearchPath() throws SQLException {
        when(mockConnection.getSchema()).thenReturn("current");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        final java.sql.Statement searchPathStatement = mock(java.sql.Statement.class);
        final ResultSet searchPathRows = mock(ResultSet.class);
        final java.sql.Array searchPath = mock(java.sql.Array.class);
        when(mockConnection.createStatement()).thenReturn(searchPathStatement);
        when(searchPathStatement.executeQuery("SELECT current_schemas(true)")).thenReturn(searchPathRows);
        when(searchPathRows.next()).thenReturn(true, false);
        when(searchPathRows.getArray(1)).thenReturn(searchPath);
        when(searchPath.getArray()).thenReturn(new String[] { "pg_catalog", "current", "other" });
        final ResultSet otherRows = mock(ResultSet.class);
        when(mockDatabaseMetaData.getTables(null, "other", "Some Table", null)).thenReturn(otherRows);
        when(otherRows.next()).thenReturn(true, false);
        when(otherRows.getString("TABLE_NAME")).thenReturn("Some Table");
        when(otherRows.getString("TABLE_SCHEM")).thenReturn("other");

        assertTrue(JdbcUtil.tableExists(mockConnection, "\"Some Table\""));

        final org.mockito.InOrder order = org.mockito.Mockito.inOrder(mockDatabaseMetaData);
        order.verify(mockDatabaseMetaData).getTables(null, "current", "Some Table", null);
        order.verify(mockDatabaseMetaData).getTables(null, "pg_catalog", "Some Table", null);
        order.verify(mockDatabaseMetaData).getTables(null, "other", "Some Table", null);
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    // The column lookup follows the same search path, in the same order (current schema, then current_schemas(true) as
    // reported, here pg_catalog before other), and never falls back to the SQL probe for a delimited name.
    @Test
    void delimitedNameColumnsAreLookedUpAlongThePostgreSqlSearchPath() throws SQLException {
        when(mockConnection.getSchema()).thenReturn("current");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        final java.sql.Statement searchPathStatement = mock(java.sql.Statement.class);
        final ResultSet searchPathRows = mock(ResultSet.class);
        final java.sql.Array searchPath = mock(java.sql.Array.class);
        when(mockConnection.createStatement()).thenReturn(searchPathStatement);
        when(searchPathStatement.executeQuery("SELECT current_schemas(true)")).thenReturn(searchPathRows);
        when(searchPathRows.next()).thenReturn(true, false);
        when(searchPathRows.getArray(1)).thenReturn(searchPath);
        when(searchPath.getArray()).thenReturn(new String[] { "pg_catalog", "current", "other" });
        final ResultSet otherColumns = mock(ResultSet.class);
        when(mockDatabaseMetaData.getColumns(null, "other", "Some Table", null)).thenReturn(otherColumns);
        when(otherColumns.next()).thenReturn(true, true, false);
        when(otherColumns.getString("TABLE_NAME")).thenReturn("Some Table");
        when(otherColumns.getString("TABLE_SCHEM")).thenReturn("other");
        when(otherColumns.getString("COLUMN_NAME")).thenReturn("id", "name");

        assertEquals(List.of("id", "name"), JdbcUtil.getColumnNames(mockConnection, "\"Some Table\""));

        final org.mockito.InOrder order = org.mockito.Mockito.inOrder(mockDatabaseMetaData);
        order.verify(mockDatabaseMetaData).getColumns(null, "current", "Some Table", null);
        order.verify(mockDatabaseMetaData).getColumns(null, "pg_catalog", "Some Table", null);
        order.verify(mockDatabaseMetaData).getColumns(null, "other", "Some Table", null);
        verify(mockDatabaseMetaData, never()).getColumns(isNull(), isNull(), anyString(), isNull());
        verify(mockConnection, never()).prepareStatement(anyString());
        verify(otherColumns).close();
        verify(searchPath).free();
    }

    // tableExists and getColumnNames take the same probe decision for the same name: both skip the probe for a case-folded
    // keyword (its unquoted spelling can't be used in SQL) and both probe the same canonical spelling otherwise. getColumnNames
    // now gates on the same quote-aware probe name as tableExists (behaviorally equivalent while quoting is disabled; the
    // unification keeps the two decisions textually identical once quoting is enabled).
    @Test
    public void testGetColumnNames_ProbeDecisionMatchesTableExists() throws SQLException {
        when(mockDatabaseMetaData.storesLowerCaseIdentifiers()).thenReturn(true);
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnName(1)).thenReturn("id");

        for (final String keyword : List.of("User", "public.user", "Order")) {
            assertFalse(JdbcUtil.tableExists(mockConnection, keyword), keyword);
            assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, keyword), keyword);
        }

        verify(mockConnection, never()).prepareStatement(anyString());

        assertTrue(JdbcUtil.tableExists(mockConnection, "Orders"));
        assertEquals(List.of("id"), JdbcUtil.getColumnNames(mockConnection, "Orders"));
        assertTrue(JdbcUtil.tableExists(mockConnection, "Public.Orders"));
        assertEquals(List.of("id"), JdbcUtil.getColumnNames(mockConnection, "Public.Orders"));

        verify(mockConnection).prepareStatement("SELECT 1 FROM orders WHERE 1 > 2");
        verify(mockConnection).prepareStatement("SELECT * FROM orders WHERE 1 > 2");
        verify(mockConnection).prepareStatement("SELECT 1 FROM public.orders WHERE 1 > 2");
        verify(mockConnection).prepareStatement("SELECT * FROM public.orders WHERE 1 > 2");
    }

    // An element of the search path array that isn't a schema name (or array contents that aren't an array) failed the lookup
    // with a ClassCastException (or NullPointerException) after the query succeeded: the transaction was rolled back to the
    // savepoint for nothing, and the search path was dropped. Such values are skipped now, and the array is freed.
    @Test
    void unexpectedSearchPathValuesAreSkipped_andTheArrayIsFreed() throws SQLException {
        final java.sql.Array searchPath = postgreSqlSearchPathInTransaction(new Object[] { "pg_catalog", 42, null, "other" });
        final ResultSet otherRows = mock(ResultSet.class);
        when(mockDatabaseMetaData.getTables(null, "other", "Some Table", null)).thenReturn(otherRows);
        when(otherRows.next()).thenReturn(true, false);
        when(otherRows.getString("TABLE_NAME")).thenReturn("Some Table");
        when(otherRows.getString("TABLE_SCHEM")).thenReturn("other");

        assertTrue(JdbcUtil.tableExists(mockConnection, "\"Some Table\""));

        verify(mockDatabaseMetaData).getTables(null, "pg_catalog", "Some Table", null);
        verify(searchPath).free();
        verify(mockConnection, never()).rollback(any(java.sql.Savepoint.class));
    }

    @Test
    void searchPathArrayWithoutContents_isAnEmptySearchPath() throws SQLException {
        final java.sql.Array searchPath = postgreSqlSearchPathInTransaction(null);

        assertFalse(JdbcUtil.tableExists(mockConnection, "\"Some Table\""));

        verify(searchPath).free();
        verify(mockConnection, never()).rollback(any(java.sql.Savepoint.class));
    }

    private java.sql.Array postgreSqlSearchPathInTransaction(final Object contents) throws SQLException {
        when(mockConnection.getSchema()).thenReturn("current");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(mock(java.sql.Savepoint.class));
        final java.sql.Statement searchPathStatement = mock(java.sql.Statement.class);
        final ResultSet searchPathRows = mock(ResultSet.class);
        final java.sql.Array searchPath = mock(java.sql.Array.class);
        when(mockConnection.createStatement()).thenReturn(searchPathStatement);
        when(searchPathStatement.executeQuery("SELECT current_schemas(true)")).thenReturn(searchPathRows);
        when(searchPathRows.next()).thenReturn(true, false);
        when(searchPathRows.getArray(1)).thenReturn(searchPath);
        when(searchPath.getArray()).thenReturn(contents);
        return searchPath;
    }

    // On PostgreSQL a failed query aborts the open transaction until it is rolled back. When rolling back to the savepoint fails
    // too, the lookup reports the failure instead of an answer ("no such table") read from an unusable transaction.
    @Test
    void failedSearchPathQueryIsReportedWhenTheTransactionCannotBeRestored() throws SQLException {
        final SQLException queryFailure = new SQLException("search path unavailable");
        final SQLException rollbackFailure = new SQLException("rollback failed");
        final java.sql.Savepoint savepoint = failingPostgreSqlSearchPath(queryFailure);
        doThrow(rollbackFailure).when(mockConnection).rollback(savepoint);

        assertSame(queryFailure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "\"Some Table\"")).getCause());
        assertTrue(Arrays.asList(queryFailure.getSuppressed()).contains(rollbackFailure));
        assertSame(queryFailure, assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "\"Some Table\"")));
    }

    // Restored by the savepoint, the transaction is usable: the lookup falls back to the current schema.
    @Test
    void failedSearchPathQueryFallsBackWhenTheSavepointRestoresTheTransaction() throws SQLException {
        final java.sql.Savepoint savepoint = failingPostgreSqlSearchPath(new SQLException("search path unavailable"));

        assertFalse(JdbcUtil.tableExists(mockConnection, "\"Some Table\""));
        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
    }

    @Test
    void searchPathDriverRuntimeFailureRemainsPrimaryAfterSavepointRollbackFails() throws SQLException {
        final IllegalStateException failure = new IllegalStateException("search path driver failure");
        final SQLException rollback = new SQLException("savepoint rollback failed");
        final java.sql.Savepoint savepoint = failingPostgreSqlSearchPath(failure);
        doThrow(rollback).when(mockConnection).rollback(savepoint);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> JdbcUtil.getColumnNames(mockConnection, "\"Some Table\"")));
        assertTrue(Arrays.asList(failure.getSuppressed()).contains(rollback));
    }

    private java.sql.Savepoint failingPostgreSqlSearchPath(final Exception queryFailure) throws SQLException {
        when(mockConnection.getSchema()).thenReturn("current");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        final java.sql.Savepoint savepoint = mock(java.sql.Savepoint.class);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        final java.sql.Statement searchPathStatement = mock(java.sql.Statement.class);
        when(mockConnection.createStatement()).thenReturn(searchPathStatement);
        when(searchPathStatement.executeQuery("SELECT current_schemas(true)")).thenThrow(queryFailure);
        return savepoint;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void h2StoredSpelling_withoutACatalogOnlyAcceptsTheRequestedSchema(final boolean present) throws SQLException {
        when(mockConnection.getCatalog()).thenReturn("");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("H2");
        when(mockDatabaseMetaData.supportsSchemasInTableDefinitions()).thenReturn(true);
        when(mockDatabaseMetaData.storesMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(mockDatabaseMetaData.getTables(null, "sales", null, null)).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, present, false);
        when(mockResultSet.getString("TABLE_NAME")).thenReturn("Events");
        when(mockResultSet.getString("TABLE_SCHEM")).thenReturn("billing", "sales");

        assertEquals(present, JdbcUtil.tableExists(mockConnection, "\"sales\".\"events\""));
        verify(mockResultSet, never()).getString("TABLE_CAT");
        verify(mockResultSet).close();
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = { "%", "_" })
    void tableExists_rechecksLiteralWildcardsEvenWhenTheDriverIgnoresEscapes(final String wildcard) throws SQLException {
        final String pattern = "a" + wildcard + "b";
        final String escaped = "a!" + wildcard + "b";
        when(mockDatabaseMetaData.getSearchStringEscape()).thenReturn("!");
        when(mockDatabaseMetaData.getTables(null, escaped, escaped, null)).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, true, true, false);
        when(mockResultSet.getString("TABLE_NAME")).thenReturn("a1b", pattern, pattern);
        when(mockResultSet.getString("TABLE_SCHEM")).thenReturn("a1b", pattern);

        assertTrue(JdbcUtil.tableExists(mockConnection, "\"" + pattern + "\".\"" + pattern + "\""));
        verify(mockResultSet, times(3)).next();
        verify(mockResultSet).close();
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void h2StoredSpelling_filtersOutSimilarTablesAndWrongNamespaces(final boolean columns) throws SQLException {
        when(mockConnection.getCatalog()).thenReturn("reports");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("H2");
        when(mockDatabaseMetaData.supportsSchemasInTableDefinitions()).thenReturn(true);
        when(mockDatabaseMetaData.storesMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(mockDatabaseMetaData.getTables("reports", "sales", null, null)).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, true, true, true, true, false);
        when(mockResultSet.getString("TABLE_NAME")).thenReturn(null, "Other", "Events", "Events", "Events");
        when(mockResultSet.getString("TABLE_SCHEM")).thenReturn("elsewhere", "sales", "sales");
        when(mockResultSet.getString("TABLE_CAT")).thenReturn("other", "reports");
        final String name = "\"sales\".\"events\"";
        if (columns) {
            final ResultSet matches = mock(ResultSet.class);
            when(mockDatabaseMetaData.getColumns("reports", "sales", "Events", null)).thenReturn(matches);
            when(matches.next()).thenReturn(true, true, true, true, true, false);
            when(matches.getString("TABLE_NAME")).thenReturn("events", "Events");
            when(matches.getString("TABLE_SCHEM")).thenReturn("sales", "other", "sales");
            when(matches.getString("TABLE_CAT")).thenReturn("reports", "reports", "other", "reports");
            when(matches.getString("COLUMN_NAME")).thenReturn("id", "description");
            assertEquals(List.of("id", "description"), JdbcUtil.getColumnNames(mockConnection, name));
            verify(matches).close();
        } else {
            assertTrue(JdbcUtil.tableExists(mockConnection, name));
        }
        verify(mockResultSet).close();
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @ParameterizedTest
    @CsvSource({ "false, feature", "false, unsupported", "false, failure", "true, feature", "true, unsupported", "true, failure" })
    void identifierCaseCapabilities_ignoreOnlyUnsupportedFeatures(final boolean quoted, final String kind) throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("H2");
        when(mockDatabaseMetaData.supportsSchemasInTableDefinitions()).thenReturn(true);
        final Throwable failure = switch (kind) {
            case "feature" -> new java.sql.SQLFeatureNotSupportedException();
            case "unsupported" -> new UnsupportedOperationException();
            case "failure" -> new SQLException("metadata unavailable", "08006");
            default -> throw new AssertionError(kind);
        };
        if (quoted) {
            when(mockDatabaseMetaData.storesMixedCaseQuotedIdentifiers()).thenThrow(failure);
        } else {
            when(mockDatabaseMetaData.supportsMixedCaseIdentifiers()).thenThrow(failure);
        }
        final String name = quoted ? "\"sales\".\"events\"" : "\"sales\".events";
        if ("failure".equals(kind)) {
            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, name)).getCause());
        } else {
            assertFalse(JdbcUtil.tableExists(mockConnection, name));
        }
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void h2SchemaSearchPath_usesTheSessionOrderAndClosesTheSessionCursor(final boolean hasPath) throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("H2");
        when(mockConnection.getSchema()).thenReturn("PUBLIC");
        when(mockConnection.createStatement()).thenReturn(mockStatement);
        when(mockStatement.executeQuery("SELECT STATE_COMMAND FROM INFORMATION_SCHEMA.SESSION_STATE WHERE STATE_KEY = 'SCHEMA_SEARCH_PATH'"))
                .thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(hasPath);
        when(mockResultSet.getString(1)).thenReturn("SET SCHEMA_SEARCH_PATH PUBLIC, \"Other Schema\", ARCHIVE");
        final ResultSet table = mock(ResultSet.class);
        when(mockDatabaseMetaData.getTables(null, "Other Schema", "My Table", null)).thenReturn(table);
        when(table.next()).thenReturn(true, false);
        when(table.getString("TABLE_NAME")).thenReturn("My Table");
        when(table.getString("TABLE_SCHEM")).thenReturn("Other Schema");

        assertEquals(hasPath, JdbcUtil.tableExists(mockConnection, "\"My Table\""));

        verify(mockDatabaseMetaData).getTables(null, "PUBLIC", "My Table", null);
        verify(mockDatabaseMetaData, times(hasPath ? 1 : 0)).getTables(null, "Other Schema", "My Table", null);
        verify(mockDatabaseMetaData, never()).getTables(null, "ARCHIVE", "My Table", null);
        verify(mockResultSet).close();
        verify(mockStatement).close();
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @Test
    void catalogOnlyDriver_resolvesTwoPartNamesWithoutUsingTheCurrentSchema() throws SQLException {
        when(mockDatabaseMetaData.supportsCatalogsInTableDefinitions()).thenReturn(true);
        when(mockDatabaseMetaData.getColumns("archive", null, "items", null)).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getString("TABLE_CAT")).thenReturn("archive");
        when(mockResultSet.getString("TABLE_NAME")).thenReturn("items");
        when(mockResultSet.getString("COLUMN_NAME")).thenReturn("id");

        assertEquals(List.of("id"), JdbcUtil.getColumnNames(mockConnection, "archive.items"));

        verify(mockConnection, never()).getSchema();
        verify(mockConnection, never()).getCatalog();
        verify(mockResultSet).close();
    }

    @Test
    void metadataPatterns_escapeTheEscapeCharacterBeforeAnySqlWildcard() throws SQLException {
        when(mockDatabaseMetaData.getSearchStringEscape()).thenReturn("!");
        assertEquals("a!!b!_!%", JdbcUtil.escapeMetadataPattern(mockDatabaseMetaData, "a!b_%"));
        assertEquals("!!!!", JdbcUtil.escapeMetadataPattern(mockDatabaseMetaData, "!!"));
    }

    @Test
    void malformedH2UnicodeEscapes_remainLiteralAndDoNotHideTheNextValidEscape() {
        assertEquals("a\\zzzzb\\+FFFFFFcA", JdbcUtil.decodeH2UnicodeEscapes("a\\zzzzb\\+FFFFFFc\\0041"));
    }

    @Test
    void parseH2SchemaSearchPathReadsQuotedAndUnquotedNames() {
        assertEquals(List.of("PUBLIC", "OTHER", "My \"x\" Schema"),
                JdbcUtil.parseH2SchemaSearchPath("SET SCHEMA_SEARCH_PATH \"PUBLIC\", \"OTHER\", \"My \"\"x\"\" Schema\""));
        assertEquals(List.of("PUBLIC", "OTHER"), JdbcUtil.parseH2SchemaSearchPath("SET SCHEMA_SEARCH_PATH public, other"));
        assertEquals(List.of("USERS", "U"), JdbcUtil.parseH2SchemaSearchPath("set schema_search_path users \t, u"));
        assertEquals(List.of("U&X", "Partial"), JdbcUtil.parseH2SchemaSearchPath("SET SCHEMA_SEARCH_PATH U&x, \"Partial"));
        assertEquals(List.of(), JdbcUtil.parseH2SchemaSearchPath(null));
        assertEquals(List.of(), JdbcUtil.parseH2SchemaSearchPath("SET SCHEMA PUBLIC"));
    }

    // H2 writes a name with a character outside printable ASCII in the Unicode-escaped form U&"..." (StringUtils.quoteIdentifier):
    // \XXXX or \+XXXXXX per code point, \\ for a backslash, "" for a quote. Read as a bare token, it came out as the bogus
    // upper-cased U&"..." text, so a schema with such a name was never searched.
    @Test
    void parseH2SchemaSearchPathDecodesUnicodeEscapedNames() {
        final String schema = "Sch\u00e9ma";
        assertEquals(List.of("PUBLIC", schema), JdbcUtil.parseH2SchemaSearchPath("SET SCHEMA_SEARCH_PATH \"PUBLIC\", U&\"Sch\\00e9ma\""));

        // The exact text H2 writes: a backslash, a quote, a supplementary code point and a control character.
        final String odd = "a\\b\"c \uD83D\uDE00 \u0001";
        final String quoted = org.h2.util.StringUtils.quoteIdentifier(odd);
        assertTrue(quoted.startsWith("U&\""), quoted);
        assertEquals(List.of(odd, "PUBLIC"), JdbcUtil.parseH2SchemaSearchPath("SET SCHEMA_SEARCH_PATH " + quoted + ", PUBLIC"));

        // A lower-case prefix is read too; a malformed or truncated escape is kept as written.
        assertEquals(List.of("x\u00e9", "\\zz", "\\00", "\\"),
                JdbcUtil.parseH2SchemaSearchPath("SET SCHEMA_SEARCH_PATH u&\"x\\00E9\", U&\"\\zz\", U&\"\\00\", U&\"\\\""));
        assertEquals("x\u00e9\\y", JdbcUtil.decodeH2UnicodeEscapes("x\\00e9\\\\y"));
    }

    // When the current namespace cannot be pinned down (a database with schemas whose driver reports no current schema, or a
    // catalog database with no current catalog), a null-schema/null-catalog metadata lookup would search everywhere, so it
    // is skipped: a simple name is answered by the probe, a quote-dependent name (no probe) is reported missing.
    @ParameterizedTest(name = "schemaDatabase={0}")
    @ValueSource(booleans = { true, false })
    void unknownCurrentNamespaceSkipsMetadataForUnqualifiedNames(final boolean schemaDatabase) throws SQLException {
        if (schemaDatabase) {
            when(mockDatabaseMetaData.supportsSchemasInTableDefinitions()).thenReturn(true);
            when(mockConnection.getSchema()).thenThrow(new AbstractMethodError("JDBC 4.0 driver"));
        } else {
            when(mockDatabaseMetaData.supportsCatalogsInTableDefinitions()).thenReturn(true);
            when(mockConnection.getCatalog()).thenReturn(null);
        }

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnName(1)).thenReturn("id");

        assertTrue(JdbcUtil.tableExists(mockConnection, "orders"));
        assertEquals(List.of("id"), JdbcUtil.getColumnNames(mockConnection, "orders"));
        assertFalse(JdbcUtil.tableExists(mockConnection, "\"Order Items\""));
        assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "\"Order Items\""));

        verify(mockConnection).prepareStatement("SELECT 1 FROM orders WHERE 1 > 2");
        verify(mockConnection).prepareStatement("SELECT * FROM orders WHERE 1 > 2");
        verify(mockDatabaseMetaData, never()).getTables(any(), any(), anyString(), any());
        verify(mockDatabaseMetaData, never()).getColumns(any(), any(), anyString(), any());
    }

    @Test
    public void testTableExists_CurrentCatalogDoesNotAlterUnqualifiedFallbackSql() throws SQLException {
        final ResultSet lowerCaseRs1 = mock(ResultSet.class);
        final ResultSet upperCaseRs = mock(ResultSet.class);
        final ResultSet lowerCaseRs2 = mock(ResultSet.class);
        when(mockConnection.getCatalog()).thenReturn("current_catalog");
        when(mockDatabaseMetaData.getTables("current_catalog", null, "users", null)).thenReturn(lowerCaseRs1, lowerCaseRs2);
        when(mockDatabaseMetaData.getTables("current_catalog", null, "USERS", null)).thenReturn(upperCaseRs);
        when(lowerCaseRs1.next()).thenReturn(false);
        when(upperCaseRs.next()).thenReturn(false);
        when(lowerCaseRs2.next()).thenReturn(false);

        assertTrue(JdbcUtil.tableExists(mockConnection, "users"));

        verify(mockConnection).prepareStatement("SELECT 1 FROM users WHERE 1 > 2");
        verify(mockConnection, never()).prepareStatement("SELECT 1 FROM current_catalog.users WHERE 1 > 2");
    }

    // BUG FIX: tableExists with wildcard chars in the pattern must accept a row whose TABLE_NAME
    // actually matches the requested name (case-insensitively).
    @Test
    public void testTableExists_AcceptsExactMatchAmongWildcardResults() throws SQLException {
        final ResultSet tableRs = mock(ResultSet.class);

        when(mockDatabaseMetaData.getTables(null, null, "users_log", null)).thenReturn(tableRs);
        when(tableRs.next()).thenReturn(true, true, false);
        when(tableRs.getString("TABLE_NAME")).thenReturn("usersXlog", "USERS_LOG");

        assertTrue(JdbcUtil.tableExists(mockConnection, "users_log"));
    }

    @Test
    public void testTableExists_FallbackProbeInAutoCommitMode_NoSavepoint() throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(true);
        when(mockConnection.prepareStatement("SELECT 1 FROM missing_tbl WHERE 1 > 2"))
                .thenThrow(new SQLException("relation \"missing_tbl\" does not exist", "42P01"));

        assertFalse(JdbcUtil.tableExists(mockConnection, "missing_tbl"));

        verify(mockConnection, never()).setSavepoint();
    }

    // Regression: on PostgreSQL the unquoted probe "SELECT 1 FROM user WHERE 1 > 2" succeeds (USER is parsed as the
    // CURRENT_USER function), so a missing table named "user" was reported as present (and createTableIfNotExists skipped
    // creating it). With quoting disabled, a keyword name must not be used in a SQL probe.
    @Test
    public void testTableExists_FallbackProbeSkipsCaseFoldedReservedWord() throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockDatabaseMetaData.storesLowerCaseIdentifiers()).thenReturn(true);
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(mockConnection.getAutoCommit()).thenReturn(true);
        // Any other probe text reaches the default mock statement, which succeeds like PostgreSQL's "FROM user".
        when(mockConnection.prepareStatement("SELECT 1 FROM \"user\" WHERE 1 > 2")).thenThrow(new SQLException("relation \"user\" does not exist", "42P01"));
        when(mockConnection.prepareStatement("SELECT 1 FROM \"public\".\"user\" WHERE 1 > 2"))
                .thenThrow(new SQLException("relation \"public.user\" does not exist", "42P01"));

        assertFalse(JdbcUtil.tableExists(mockConnection, "User"));
        assertFalse(JdbcUtil.tableExists(mockConnection, "public.user"));

        verify(mockConnection, never()).prepareStatement(anyString());
    }

    // Guard (passes before and after the quoting fix): without a canonical identifier case (e.g. MySQL, SQL Server), the
    // probe keeps the unquoted name so the database applies its own identifier rules, and does not read the quote string.
    @Test
    public void testTableExists_FallbackProbeUnquotedWithoutCanonicalCase() throws SQLException {
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("`");
        when(mockConnection.prepareStatement("SELECT 1 FROM missing_tbl WHERE 1 > 2"))
                .thenThrow(new SQLException("Table 'missing_tbl' doesn't exist", "42S02"));

        assertFalse(JdbcUtil.tableExists(mockConnection, "missing_tbl"));

        verify(mockConnection).prepareStatement("SELECT 1 FROM missing_tbl WHERE 1 > 2");
        verify(mockDatabaseMetaData, never()).getIdentifierQuoteString();
    }

    // Keep qualification and case folding, and retain the savepoint rollback for failed ordinary-name probes.
    @Test
    public void testTableExists_FallbackProbeFoldsEveryPartOfThreePartNameUnderSavepoint() throws SQLException {
        final java.sql.Savepoint savepoint = mock(java.sql.Savepoint.class);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockDatabaseMetaData.storesLowerCaseIdentifiers()).thenReturn(true);
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(mockConnection.getCatalog()).thenReturn("appdb");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        // Any other probe text reaches the default mock statement, which succeeds.
        when(mockConnection.prepareStatement("SELECT 1 FROM appdb.public.orders WHERE 1 > 2"))
                .thenThrow(new SQLException("relation \"public.orders\" does not exist", "42P01"));

        assertFalse(JdbcUtil.tableExists(mockConnection, "AppDb.Public.Orders"));
        verify(mockConnection).rollback(savepoint);

        assertTrue(JdbcUtil.tableExists(mockConnection, "Orders"));
        verify(mockConnection).prepareStatement("SELECT 1 FROM orders WHERE 1 > 2");
        verify(mockConnection, never()).prepareStatement("SELECT 1 FROM appdb.orders WHERE 1 > 2");
        verify(mockDatabaseMetaData, never()).getIdentifierQuoteString();
    }

    // Guard (passes before and after the quoting fix): a driver that reports a canonical identifier case but no usable
    // identifier quote string (null, or " " meaning delimited identifiers are unsupported) keeps the unquoted case-folded
    // probe; an explicitly delimited name runs no probe and does not even read the quote string.
    @Test
    public void testTableExists_FallbackProbeUnquotedWhenQuotingUnsupported() throws SQLException {
        when(mockDatabaseMetaData.storesUpperCaseIdentifiers()).thenReturn(true);
        when(mockConnection.prepareStatement("SELECT 1 FROM MISSING_TBL WHERE 1 > 2")).thenThrow(new SQLException("Table \"MISSING_TBL\" not found", "42S02"));

        assertFalse(JdbcUtil.tableExists(mockConnection, "\"Missing\""));
        verify(mockDatabaseMetaData, never()).getIdentifierQuoteString();

        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn(" ");
        assertFalse(JdbcUtil.tableExists(mockConnection, "missing_tbl"));
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn(null);
        assertFalse(JdbcUtil.tableExists(mockConnection, "missing_tbl"));

        verify(mockConnection, org.mockito.Mockito.times(2)).prepareStatement("SELECT 1 FROM MISSING_TBL WHERE 1 > 2");
        verify(mockConnection, never()).prepareStatement("SELECT 1 FROM Missing WHERE 1 > 2");
    }

    @Test
    public void testTableExists_DelimitedNameRequiresExactMetadataMatchAndNoUnquotedFallback() throws SQLException {
        final ResultSet tables = mock(ResultSet.class);
        when(mockConnection.getCatalog()).thenReturn(null);
        when(mockConnection.getSchema()).thenReturn(null);
        when(mockDatabaseMetaData.getTables(null, null, "mixedCase", null)).thenReturn(tables);
        when(tables.next()).thenReturn(true, false);
        when(tables.getString("TABLE_NAME")).thenReturn("MIXEDCASE");

        assertFalse(JdbcUtil.tableExists(mockConnection, "\"mixedCase\""));

        verify(mockDatabaseMetaData, never()).getTables(null, null, "MIXEDCASE", null);
        verify(mockDatabaseMetaData, never()).getTables(null, null, "mixedcase", null);
        verify(mockConnection, never()).prepareStatement("SELECT 1 FROM mixedCase WHERE 1 > 2");
    }

    @Test
    public void testTableExists_MixedQualifiedNamePreservesExactCatalogAndSchemaOnly() throws SQLException {
        final ResultSet tables = mock(ResultSet.class);
        when(mockDatabaseMetaData.getTables("mixedCatalog", "mixedSchema", "users", null)).thenReturn(tables);
        when(tables.next()).thenReturn(true, true, false);
        when(tables.getString("TABLE_SCHEM")).thenReturn("mixedSchema", "MIXEDSCHEMA");
        when(tables.getString("TABLE_CAT")).thenReturn("MIXEDCATALOG");

        assertFalse(JdbcUtil.tableExists(mockConnection, "\"mixedCatalog\".\"mixedSchema\".users"));

        verify(mockDatabaseMetaData).getTables("mixedCatalog", "mixedSchema", "USERS", null);
        verify(mockConnection, never()).prepareStatement("SELECT 1 FROM mixedCatalog.mixedSchema.users WHERE 1 > 2");
    }

    // BUG FIX: tableExists must not be fooled by JDBC '_' / '%' wildcard expansion in the
    // tableNamePattern argument to DatabaseMetaData.getTables. Looking up "users_log" must NOT
    // return true when only an unrelated table named "usersXlog" exists.
    @Test
    public void testTableExists_RejectsWildcardFalsePositive() throws SQLException {
        final ResultSet tableRs = mock(ResultSet.class);

        when(mockDatabaseMetaData.getTables(null, null, "users_log", null)).thenReturn(tableRs);
        // The driver returns a row, but for an unrelated table name (a real false positive that
        // happens when '_' is interpreted as the single-char wildcard).
        when(tableRs.next()).thenReturn(true, false);
        when(tableRs.getString("TABLE_NAME")).thenReturn("usersXlog");
        // After the metadata check correctly rejects the false positive, tableExists falls back to
        // a direct SELECT against the safe-qualified name. Simulate the real-DB outcome: that SELECT
        // raises a "doesn't exist" SQLException.
        when(mockConnection.prepareStatement("SELECT 1 FROM users_log WHERE 1 > 2")).thenThrow(new SQLException("Table 'users_log' doesn't exist"));

        assertFalse(JdbcUtil.tableExists(mockConnection, "users_log"), "tableExists must verify the returned TABLE_NAME, not blindly trust rows.next()");
    }

    // BUG FIX: JDBC allows DatabaseMetaData.getTables rows with a null TABLE_CAT (older pgjdbc reports none). A
    // delimited catalog part must only reject a row whose reported catalog differs, not one that reports no catalog.
    @Test
    public void testTableExists_DelimitedCatalog_AcceptsRowWithNullTableCat() throws SQLException {
        final ResultSet tableRs = mock(ResultSet.class);

        when(mockDatabaseMetaData.getTables("cat", "sch", "tbl", null)).thenReturn(tableRs);
        when(tableRs.next()).thenReturn(true, false);
        when(tableRs.getString("TABLE_NAME")).thenReturn("tbl");
        when(tableRs.getString("TABLE_SCHEM")).thenReturn("sch");
        when(tableRs.getString("TABLE_CAT")).thenReturn(null);

        assertTrue(JdbcUtil.tableExists(mockConnection, "\"cat\".\"sch\".\"tbl\""));
    }

    @Test
    public void testTableExists_DelimitedCatalog_RejectsRowWithDifferentTableCat() throws SQLException {
        final ResultSet tableRs = mock(ResultSet.class);

        when(mockDatabaseMetaData.getTables("cat", "sch", "tbl", null)).thenReturn(tableRs);
        when(tableRs.next()).thenReturn(true, false);
        when(tableRs.getString("TABLE_NAME")).thenReturn("tbl");
        when(tableRs.getString("TABLE_SCHEM")).thenReturn("sch");
        when(tableRs.getString("TABLE_CAT")).thenReturn("other_cat");

        assertFalse(JdbcUtil.tableExists(mockConnection, "\"cat\".\"sch\".\"tbl\""));
    }

    // Regression: a "table not found" probe failure whose savepoint rollback also failed (e.g. the connection was lost)
    // used to return false, discarding the rollback failure, so the caller never learned that its transaction may be
    // unusable. It now propagates the probe failure with the rollback failure suppressed.
    @Test
    public void testTableExists_TableNotFoundButSavepointRollbackFails_Propagates() throws SQLException {
        final java.sql.Savepoint savepoint = mock(java.sql.Savepoint.class);
        final SQLException notFound = new SQLException("relation \"missing_tbl\" does not exist", "42P01");
        final SQLException connectionLost = new java.sql.SQLNonTransientConnectionException("connection lost", "08006");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        when(mockConnection.prepareStatement("SELECT 1 FROM missing_tbl WHERE 1 > 2")).thenThrow(notFound);
        doThrow(connectionLost).when(mockConnection).rollback(savepoint);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "missing_tbl"));

        assertSame(notFound, thrown.getCause());
        assertArrayEquals(new Throwable[] { connectionLost }, notFound.getSuppressed());
        verify(mockConnection).releaseSavepoint(savepoint);
    }

    // Regression: on PostgreSQL with auto-commit disabled, a probe that could set no savepoint (the driver refused one) and then
    // failed with "table not found" returned false, leaving the caller's transaction aborted (25P02) behind a clean answer. The
    // failure is now propagated, as getColumnNames and the search-path query already did. In auto-commit mode there is no
    // transaction to abort, so the answers are unchanged there.
    @Test
    public void testTableProbes_TableNotFoundWithoutASavepointInATransaction_Propagate() throws SQLException {
        final SQLException notFound = new SQLException("relation \"missing_tbl\" does not exist", "42P01");
        final SQLException noSavepoint = new java.sql.SQLFeatureNotSupportedException("savepoints are not supported", "0A000");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenThrow(noSavepoint);
        when(mockConnection.prepareStatement("SELECT 1 FROM missing_tbl WHERE 1 > 2")).thenThrow(notFound);
        when(mockConnection.prepareStatement("SELECT * FROM missing_tbl WHERE 1 > 2")).thenThrow(notFound);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "missing_tbl"));
        assertSame(notFound, thrown.getCause());
        assertSame(notFound, assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "missing_tbl")));
        assertEquals(0, notFound.getSuppressed().length);
        verify(mockConnection, never()).rollback(any(java.sql.Savepoint.class));
        verify(mockConnection, never()).rollback();

        when(mockConnection.getAutoCommit()).thenReturn(true);

        assertFalse(JdbcUtil.tableExists(mockConnection, "missing_tbl"));
        assertSame(notFound, assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "missing_tbl")));
        assertEquals(0, notFound.getSuppressed().length);
    }

    // isTransactionUsableAfterFailure without a savepoint: when reading the auto-commit mode itself fails (the connection was
    // lost with the probe), the transaction cannot be known to be usable, so the probe failure is propagated instead of a
    // "does not exist" answer, with the auto-commit failure attached as suppressed - the only path that attaches one without a
    // savepoint - and nothing is rolled back. Whether the auto-commit read already failed before the probe (so no savepoint
    // was attempted) or only after it (the savepoint was refused) makes no difference.
    @ParameterizedTest(name = "autoCommitReadFailsBeforeTheProbe={0}")
    @ValueSource(booleans = { false, true })
    public void testTableExists_AutoCommitReadFailsAfterAProbeWithoutASavepoint_PropagatesWithTheFailureSuppressed(
            final boolean autoCommitReadFailsBeforeTheProbe) throws SQLException {
        final SQLException notFound = new SQLException("relation \"missing_tbl\" does not exist", "42P01");
        final SQLException connectionLost = new SQLException("connection lost", "08006");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");

        if (autoCommitReadFailsBeforeTheProbe) {
            when(mockConnection.getAutoCommit()).thenThrow(connectionLost);
        } else {
            when(mockConnection.getAutoCommit()).thenReturn(false).thenThrow(connectionLost);
            when(mockConnection.setSavepoint()).thenThrow(new java.sql.SQLFeatureNotSupportedException("savepoints are not supported", "0A000"));
        }

        when(mockConnection.prepareStatement("SELECT 1 FROM missing_tbl WHERE 1 > 2")).thenThrow(notFound);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "missing_tbl"));

        assertSame(notFound, thrown.getCause());
        assertArrayEquals(new Throwable[] { connectionLost }, notFound.getSuppressed());
        verify(mockConnection, times(autoCommitReadFailsBeforeTheProbe ? 0 : 1)).setSavepoint();
        verify(mockConnection, never()).rollback(any(java.sql.Savepoint.class));
        verify(mockConnection, never()).rollback();
        verify(mockConnection, never()).releaseSavepoint(any());
    }

    // splitQualifiedSqlIdentifier: 1/2/3 unquoted segments.
    @Test
    public void testSplitQualifiedSqlIdentifier_PlainSegments() {
        assertArrayEquals(new String[] { "col" }, JdbcUtil.splitQualifiedSqlIdentifier("col", "name"));
        assertArrayEquals(new String[] { "tbl", "col" }, JdbcUtil.splitQualifiedSqlIdentifier("tbl.col", "name"));
        assertArrayEquals(new String[] { "sch", "tbl", "col" }, JdbcUtil.splitQualifiedSqlIdentifier("sch.tbl.col", "name"));
    }

    // splitQualifiedSqlIdentifier: quoted / bracketed / back-ticked segments protect embedded dots.
    @Test
    public void testSplitQualifiedSqlIdentifier_QuotedSegments() {
        // double-quoted segment with an embedded dot stays a single (delimiter-stripped) part
        final String[] dq = JdbcUtil.splitQualifiedSqlIdentifier("\"a.b\".c", "name");
        assertEquals(2, dq.length);
        assertEquals("a.b", dq[0]);
        assertEquals("c", dq[1]);

        // bracketed identifier
        final String[] br = JdbcUtil.splitQualifiedSqlIdentifier("[tab].col", "name");
        assertEquals(2, br.length);
        assertEquals("tab", br[0]);

        // back-ticked identifier
        final String[] bt = JdbcUtil.splitQualifiedSqlIdentifier("`tab`.col", "name");
        assertEquals(2, bt.length);
        assertEquals("tab", bt[0]);

        // a doubled quote inside a quoted identifier is an escaped quote -> still one segment
        final String[] esc = JdbcUtil.splitQualifiedSqlIdentifier("\"a\"\"b\"", "name");
        assertEquals(1, esc.length);
    }

    @Test
    public void testSplitQualifiedSqlIdentifierRejectsTextAfterClosingDelimiter() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.splitQualifiedSqlIdentifier("\"users\"suffix", "tableName"));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.splitQualifiedSqlIdentifier("[users]suffix", "tableName"));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.splitQualifiedSqlIdentifier("`users`suffix", "tableName"));

        assertArrayEquals(new String[] { "schema.with.dot", "users" }, JdbcUtil.splitQualifiedSqlIdentifier("\"schema.with.dot\" . [users]", "tableName"));
    }

    // splitQualifiedSqlIdentifier: malformed inputs throw IllegalArgumentException.
    @Test
    public void testSplitQualifiedSqlIdentifier_Invalid() {
        // unclosed quote
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.splitQualifiedSqlIdentifier("\"abc", "name"));
        // more than 3 segments
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.splitQualifiedSqlIdentifier("a.b.c.d", "name"));
        // empty segment between dots
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.splitQualifiedSqlIdentifier("a..b", "name"));
        // blank input
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.splitQualifiedSqlIdentifier("   ", "name"));
    }

    @Test
    public void testToQualifiedSqlIdentifier_RejectsEmbeddedQuotes() throws SQLException {
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.toQualifiedSqlIdentifier(mockConnection, "schema.my\"table", "tableName"));
    }

    @Test
    public void testToQualifiedSqlIdentifier_RejectsQuotedDotsWithinIdentifier() throws SQLException {
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.toQualifiedSqlIdentifier(mockConnection, "schema.\"sales.data\"", "tableName"));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.toQualifiedSqlIdentifier(mockConnection, "\"sales.data\"", "tableName"));
    }

    @Test
    public void testToQualifiedSqlIdentifier_RejectsUnsafeWhenNoQuoteSupport() throws SQLException {
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn(" ");

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.toQualifiedSqlIdentifier(mockConnection, "users;drop", "tableName"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "No such tablespace: users", "Table cannot exist without a primary key", "Permission denied: table not found",
            "Result set not found", "Table users: index ix was not found", "Column x in table users not found" })
    void createTableIfNotExists_failedProbe_doesNotRunDdl(final String message) throws SQLException {
        final String ddl = "CREATE TABLE users (id INT PRIMARY KEY)";
        final SQLException failure = new SQLException(message);
        when(mockPreparedStatement.execute()).thenThrow(failure).thenReturn(false);

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", ddl)).getCause());
        verify(mockConnection, never()).prepareStatement(ddl);
        verify(mockPreparedStatement).close();
    }

    @Test
    public void testCreateTableIfNotExists_RecheckFailureDoesNotMaskCreateFailure() throws SQLException {
        final SQLException tableNotFound = new SQLException("Table not found", "42S02");
        final SQLException createFailure = new SQLException("syntax error at end of input", "42601");
        final SQLException transactionAborted = new SQLException("current transaction is aborted, commands ignored", "25P02");
        // 1) existence probe: table missing; 2) CREATE fails; 3) the concurrent-creation re-check fails
        //    because the failed CREATE left the connection unusable.
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound, createFailure, transactionAborted);

        final UncheckedSQLException ex = assertThrows(UncheckedSQLException.class,
                () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT"));

        assertSame(createFailure, ex.getCause(), "the CREATE failure must be reported, not the re-check failure");
        assertEquals(1, createFailure.getSuppressed().length);
        assertSame(transactionAborted, createFailure.getSuppressed()[0].getCause());
    }

    @Test
    void createTableIfNotExistsRejectsBlankSchemaBeforeCheckingExistence() throws SQLException {
        // The default mock probe succeeds, so without up-front validation the table is reported as existing.
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", "   "));

        verify(mockConnection, never()).getMetaData();
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedCreateRechecksWhetherAnotherConnectionCreatedTheTable(final boolean createdConcurrently) throws SQLException {
        final SQLException missing = new SQLException("table missing", "42S02");
        final SQLException createFailure = new SQLException("create rejected", "42S01");
        final String schema = "CREATE TABLE users (id INT)";
        when(mockPreparedStatement.execute()).thenThrow(missing, createFailure).thenAnswer(invocation -> {
            if (!createdConcurrently) {
                throw missing;
            }
            return false;
        });

        if (createdConcurrently) {
            assertFalse(JdbcUtil.createTableIfNotExists(mockConnection, "users", schema));
        } else {
            assertSame(createFailure,
                    assertThrows(UncheckedSQLException.class, () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", schema)).getCause());
        }
        verify(mockConnection).prepareStatement(schema);
        verify(mockPreparedStatement, org.mockito.Mockito.times(3)).close();
        verify(mockConnection, never()).close();
    }

    @Test
    void droppingMissingTableDoesNotIssueDropStatement() throws SQLException {
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("table missing", "42S02"));

        assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "users"));

        verify(mockConnection, never()).prepareStatement("DROP TABLE users");
        verify(mockPreparedStatement).close();
        verify(mockConnection, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedDropDistinguishesConcurrentDeletionFromPermissionFailure(final boolean droppedConcurrently) throws SQLException {
        final SQLException failure = new SQLException("drop failed", droppedConcurrently ? "42S02" : "42000", droppedConcurrently ? 1146 : 1142);
        when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(failure);

        if (droppedConcurrently) {
            assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "users"));
        } else {
            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "users")).getCause());
        }
        verify(mockConnection).prepareStatement("DROP TABLE users");
        verify(mockPreparedStatement, org.mockito.Mockito.times(2)).close();
        verify(mockConnection, never()).close();
    }

    @Test
    void unknownDatabaseUsesSavepointAndIgnoresSavepointReleaseFailure() throws SQLException {
        final java.sql.Savepoint savepoint = mock(java.sql.Savepoint.class);
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenThrow(new SQLException("product unavailable"));
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("table missing", "42S02"));
        doThrow(new IllegalStateException("savepoint release failed")).when(mockConnection).releaseSavepoint(savepoint);

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));

        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
        verify(mockConnection, never()).commit();
        verify(mockConnection, never()).close();
    }

    @Test
    public void testDropTableIfExists() throws SQLException {
        when(mockPreparedStatement.executeQuery()).thenReturn(mockResultSet);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSet.next()).thenReturn(false);
        when(mockPreparedStatement.execute()).thenReturn(false);

        boolean dropped = JdbcUtil.dropTableIfExists(mockConnection, "users");
        assertTrue(dropped);
    }

    @Test
    public void testDropTableIfExists_DelimitedNameIsNeverRetriedUnquoted() throws SQLException {
        final ResultSet tableRows = mock(ResultSet.class);
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(mockDatabaseMetaData.getTables(null, null, "mixedCase", null)).thenReturn(tableRows);
        when(tableRows.next()).thenReturn(true, false);
        when(tableRows.getString("TABLE_NAME")).thenReturn("mixedCase");
        when(mockPreparedStatement.execute()).thenThrow(new SQLException("table not found", "42S02"));

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "\"mixedCase\""));

        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @Test
    public void testDropTableIfExists_RejectsReservedIdentifier() throws SQLException {
        final ResultSet tableRs = mock(ResultSet.class);

        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(mockDatabaseMetaData.getTables(null, null, "order", null)).thenReturn(tableRs);
        when(tableRs.next()).thenReturn(true);
        when(mockPreparedStatement.execute()).thenReturn(false);

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "order"));
        verify(mockConnection, never()).prepareStatement(anyString());
    }

    @Test
    public void testCheckColumnNameParsesEveryInputAsSingleIdentifier() {
        assertEquals("users", SqlIdentifierUtil.renderColumnName("  users  ", null));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderColumnName("\"user.name\"", null));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderColumnName("users.name", null));
    }

    // Regression: stripIdentifierDelimiters did not unescape doubled quotes inside a quoted body,
    // so toQualifiedSqlIdentifier (which re-quotes) would double-escape and emit corrupt SQL.
    @Test
    public void testStripIdentifierDelimiters_UnescapesDoubledQuote() {
        // The logic now lives in the shared package-private SqlIdentifierUtil.
        assertEquals("a\"b", com.landawn.abacus.jdbc.SqlIdentifierUtil.stripIdentifierDelimiters("\"a\"\"b\""),
                "doubled \" inside double-quoted identifier must unescape");
        assertEquals("a`b", com.landawn.abacus.jdbc.SqlIdentifierUtil.stripIdentifierDelimiters("`a``b`"),
                "doubled ` inside backtick identifier must unescape");
        assertEquals("a]b", com.landawn.abacus.jdbc.SqlIdentifierUtil.stripIdentifierDelimiters("[a]]b]"),
                "doubled ] inside bracketed identifier must unescape");
        // Single-quoted bodies without doubled quotes are returned as the literal body.
        assertEquals("plain", com.landawn.abacus.jdbc.SqlIdentifierUtil.stripIdentifierDelimiters("\"plain\""));
    }

    @Nested
    class DriverDelimiterIndependence {
        @Test
        void qualifiedIdentifiersStayUnquotedWhenTheDriverUsesBrackets() throws SQLException {
            final Connection conn = bracketQuotedConnection();

            assertEquals("CATALOG.ARCHIVE.EVENTS", JdbcUtil.toQualifiedSqlIdentifier(conn, "catalog.archive.events", "tableName"));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.toQualifiedSqlIdentifier(conn, "\"MixedCase\".\"a]b\"", "tableName"));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.toQualifiedSqlIdentifier(conn, "\"a[b\"", "tableName"));
            verify(conn.getMetaData(), never()).getIdentifierQuoteString();
        }

        @Test
        void tableExistenceFallbackStaysUnquotedWhenTheDriverUsesBrackets() throws SQLException {
            final Connection conn = bracketQuotedConnection();
            final PreparedStatement stmt = mock(PreparedStatement.class);
            when(conn.prepareStatement(anyString())).thenReturn(stmt);

            assertTrue(JdbcUtil.tableExists(conn, "archive.events"));

            verify(conn).prepareStatement("SELECT 1 FROM ARCHIVE.EVENTS WHERE 1 > 2");
            verify(conn.getMetaData(), never()).getIdentifierQuoteString();
            verify(stmt).close();
        }

        @Test
        void columnNameFallbackStaysUnquotedWhenTheDriverUsesBrackets() throws SQLException {
            final Connection conn = bracketQuotedConnection();
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final ResultSet rows = mock(ResultSet.class);
            final ResultSetMetaData columns = mock(ResultSetMetaData.class);
            when(conn.prepareStatement(anyString())).thenReturn(stmt);
            when(stmt.executeQuery()).thenReturn(rows);
            when(rows.getMetaData()).thenReturn(columns);
            when(columns.getColumnCount()).thenReturn(1);
            when(columns.getColumnName(1)).thenReturn("ID");

            assertEquals(List.of("ID"), JdbcUtil.getColumnNames(conn, "archive.events"));

            verify(conn).prepareStatement("SELECT * FROM ARCHIVE.EVENTS WHERE 1 > 2");
            verify(conn.getMetaData(), never()).getIdentifierQuoteString();
            verify(stmt).close();
            verify(rows).close();
        }

        private static Connection bracketQuotedConnection() throws SQLException {
            final Connection conn = mock(Connection.class);
            final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
            when(conn.getMetaData()).thenReturn(metadata);
            when(metadata.getIdentifierQuoteString()).thenReturn("[");
            when(metadata.storesUpperCaseIdentifiers()).thenReturn(true);
            when(metadata.supportsSchemasInTableDefinitions()).thenReturn(true);
            return conn;
        }
    }

    // ---- Metadata Helpers, Pattern Escaping, H2 Search Path & Savepoint Protection ----

    @Test
    void escapeMetadataPattern_fastPathsAndEscaping() throws SQLException {
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        assertNull(JdbcUtil.escapeMetadataPattern(meta, null));
        assertEquals("", JdbcUtil.escapeMetadataPattern(meta, ""));
        verify(meta, never()).getSearchStringEscape();

        when(meta.getSearchStringEscape()).thenReturn("\\");
        final String plain = "PlainTableName";
        assertSame(plain, JdbcUtil.escapeMetadataPattern(meta, plain));
        assertEquals("user\\_item\\%\\\\x", JdbcUtil.escapeMetadataPattern(meta, "user_item%\\x"));
    }

    @Test
    void runWithTableProbeSavepoint_checksGetAutoCommitOnlyOnceInTransaction() throws Exception {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final Savepoint sp = mock(Savepoint.class);
        when(conn.getAutoCommit()).thenReturn(false);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(conn.setSavepoint()).thenReturn(sp);

        final String out = JdbcUtil.runWithTableProbeSavepoint(conn, () -> "ok");
        assertEquals("ok", out);
        verify(conn, times(1)).getAutoCommit();
        verify(conn, times(1)).setSavepoint();
    }

    @Test
    void parseH2SchemaSearchPath_requiresWhitespaceBoundary() {
        assertEquals(List.of(), JdbcUtil.parseH2SchemaSearchPath("SET SCHEMA_SEARCH_PATH_EXTRA foo"));
        assertEquals(List.of("PUBLIC", "APP"), JdbcUtil.parseH2SchemaSearchPath("SET SCHEMA_SEARCH_PATH PUBLIC, APP"));
    }

    @Test
    void toQualifiedSqlIdentifier_handlesNullDatabaseMetaDataWithoutNpe() throws Exception {
        final Connection conn = mock(Connection.class);
        when(conn.getMetaData()).thenReturn(null);

        assertEquals("users", JdbcUtil.toQualifiedSqlIdentifier(conn, "users", "tableName"));
    }

    @Test
    void dropTableIfExists_readsMetaDataOnceForIdentifierAndTableExists() throws Exception {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final ResultSet emptyTables = mock(ResultSet.class);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.storesUpperCaseIdentifiers()).thenReturn(true);
        when(meta.supportsSchemasInTableDefinitions()).thenReturn(true);
        when(conn.getSchema()).thenReturn("PUBLIC");
        when(meta.getSearchStringEscape()).thenReturn("\\");
        when(meta.getTables(any(), any(), any(), any())).thenReturn(emptyTables);
        when(emptyTables.next()).thenReturn(false);
        when(conn.prepareStatement(anyString())).thenThrow(new SQLException("Table not found", "42S02"));

        assertFalse(JdbcUtil.dropTableIfExists(conn, "missing_table"));
        verify(conn, times(1)).getMetaData();
        verify(meta, times(1)).storesUpperCaseIdentifiers();
    }

    @Test
    void abortsTransactionOnStatementError_treatsNullAndFailingMetadataAsUnidentified() throws Exception {
        final Method method = JdbcUtil.class.getDeclaredMethod("abortsTransactionOnStatementError", Connection.class);
        method.setAccessible(true);

        final Connection noMetadata = mock(Connection.class);
        when(noMetadata.getMetaData()).thenReturn(null);
        assertTrue((Boolean) method.invoke(null, noMetadata));

        final Connection failingMetadata = mock(Connection.class);
        when(failingMetadata.getMetaData()).thenThrow(new SQLException("closed"));
        assertTrue((Boolean) method.invoke(null, failingMetadata));

        final Connection mysql = mock(Connection.class);
        final DatabaseMetaData mysqlMeta = mock(DatabaseMetaData.class);
        when(mysql.getMetaData()).thenReturn(mysqlMeta);
        when(mysqlMeta.getDatabaseProductName()).thenReturn("MySQL");
        assertFalse((Boolean) method.invoke(null, mysql));

        final Connection pg = mock(Connection.class);
        final DatabaseMetaData pgMeta = mock(DatabaseMetaData.class);
        when(pg.getMetaData()).thenReturn(pgMeta);
        when(pgMeta.getDatabaseProductName()).thenReturn("PostgreSQL");
        assertTrue((Boolean) method.invoke(null, pg));
    }

    @Test
    void isTableNotExistsException_excludesConnectionAndCatalogSqlStates() {
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("Connection does not exist", "08003")));
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("Role not found", "28000")));
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("Database does not exist", "3D000")));
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("Statement canceled: target not found", "57014")));
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("Query timeout: result not found", "HYT00")));
        assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("permission denied: relation not found", "42501")));
        assertFalse(JdbcUtil.isTableNotExistsException(new java.sql.SQLTransientConnectionException("Host not found")));
        assertFalse(JdbcUtil.isTableNotExistsException(new java.sql.SQLNonTransientConnectionException("Connection does not exist")));
        assertFalse(JdbcUtil.isTableNotExistsException(new java.sql.SQLInvalidAuthorizationSpecException("Login not found")));
        assertFalse(JdbcUtil.isTableNotExistsException(new java.sql.SQLTimeoutException("Result not found before timeout")));
        assertFalse(JdbcUtil.isTableNotExistsException(new java.sql.SQLRecoverableException("Session no longer exists: connection not found")));

        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("relation \"t\" does not exist", "42P01")));
        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("ORA-00942: table or view does not exist", "42000", 942)));
        assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("[SQLITE_ERROR] SQL error or missing database (no such table: t)")));
    }

    // ---- Derby, DuckDB & Missing Schema Diagnostics ----

    @Nested
    class MissingTableDiagnostics {
        private static final String DERBY_MISSING = "Table/View 'ORDERS' does not exist.";
        private static final String DUCKDB_MISSING = "Catalog Error: Table with name orders does not exist!\nDid you mean \"order_items\"?";
        private static final String DUCKDB_MISSING_SCHEMA = "Catalog Error: Schema with name sales does not exist!";

        @Test
        void derbyAndDuckDbMissingTableDiagnosticsAreRecognized() {
            assertTrue(JdbcUtil.isTableNotExistsException(new SQLException(DERBY_MISSING, "42X05", 20000)));
            assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("Table/View 'APP.ORDERS' does not exist.", "42X05", 30000)));
            assertTrue(
                    JdbcUtil.isTableNotExistsException(new SQLException("'DROP TABLE' cannot be performed on 'ORDERS' because it does not exist.", "42Y55")));
            assertTrue(JdbcUtil.isTableNotExistsException(new SQLException(DERBY_MISSING)));
            assertTrue(JdbcUtil.isTableNotExistsException(new SQLException(DUCKDB_MISSING)));
            assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("Catalog Error: Table with name \"My Orders\" does not exist!", null, 0)));
            assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("Catalog Error: View with name report does not exist!")));
        }

        @ParameterizedTest
        @ValueSource(strings = { DERBY_MISSING, DUCKDB_MISSING })
        void tableExists_derbyOrDuckDbMissingTable_returnsFalse(final String message) throws SQLException {
            when(mockPreparedStatement.execute())
                    .thenThrow(DERBY_MISSING.equals(message) ? new SQLException(message, "42X05", 20000) : new SQLException(message));

            assertFalse(JdbcUtil.tableExists(mockConnection, "orders"));
            verify(mockPreparedStatement).close();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void createTableIfNotExists_derbyOrDuckDbMissingTable_createsTheTable(final boolean derby) throws SQLException {
            when(mockPreparedStatement.execute()).thenThrow(derby ? new SQLException(DERBY_MISSING, "42X05", 20000) : new SQLException(DUCKDB_MISSING))
                    .thenReturn(false);

            assertTrue(JdbcUtil.createTableIfNotExists(mockConnection, "orders", "CREATE TABLE orders(id INT)"));
            verify(mockConnection).prepareStatement("CREATE TABLE orders(id INT)");
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void dropTableIfExists_derbyOrDuckDbConcurrentDrop_returnsFalse(final boolean derby) throws SQLException {
            final ResultSet tables = mock(ResultSet.class);
            when(mockDatabaseMetaData.getTables(null, null, "orders", null)).thenReturn(tables);
            when(tables.next()).thenReturn(true);
            when(mockPreparedStatement.execute())
                    .thenThrow(derby ? new SQLException("'DROP TABLE' cannot be performed on 'ORDERS' because it does not exist.", "42Y55", 30000)
                            : new SQLException(DUCKDB_MISSING));

            assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "orders"));
            verify(mockConnection).prepareStatement("DROP TABLE orders");
            verify(mockPreparedStatement).close();
        }

        @ParameterizedTest
        @ValueSource(strings = { "Binder Error: Table \"orders\" does not have a column named \"email\"",
                "Binder Error: Referenced column \"email\" not found in FROM clause!", "Catalog Error: Table Function with name read_orders does not exist!",
                "Catalog Error: Scalar Function with name lookup does not exist!", "Column schema not found", "Schema sales: column email not found",
                "Column 'EMAIL' is either not in any table in the FROM list or appears within a join specification and is outside the scope of the join"
                        + " specification or appears in a HAVING clause and is not in the GROUP BY list.",
                "User 'BOB' does not have SELECT permission on column 'ID' of table 'APP'.'ORDERS'.",
                "Permission denied: table with name orders does not exist or is not visible", "Table/View 'ORDERS' does not exist: permission denied",
                "ERROR: permission denied for schema sales" })
        void tableExists_unrelatedDerbyOrDuckDbFailure_preservesDriverFailure(final String message) throws SQLException {
            final SQLException failure = new SQLException(message,
                    message.startsWith("Column 'EMAIL'") ? "42X04" : message.startsWith("User 'BOB'") ? "42502" : null);
            when(mockPreparedStatement.execute()).thenThrow(failure);

            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "orders")).getCause());
            verify(mockPreparedStatement).close();
        }

        private static SQLException missingSchema(final String dialect) {
            return switch (dialect) {
                case "derby" -> new SQLException("Schema 'SALES' does not exist", "42Y07", 20000);
                case "postgresql" -> new SQLException("ERROR: schema \"sales\" does not exist", "3F000");
                case "duckdb" -> new SQLException(DUCKDB_MISSING_SCHEMA);
                default -> new SQLException("Schema \"SALES\" not found");
            };
        }

        @Test
        void missingSchemaDiagnosticsAreRecognized() {
            for (final String dialect : new String[] { "derby", "postgresql", "duckdb", "message" }) {
                assertTrue(JdbcUtil.isTableNotExistsException(missingSchema(dialect)), dialect);
            }
            assertTrue(JdbcUtil.isTableNotExistsException(new SQLException("ERROR: schema \"sales\" does not exist")));
            assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("ERROR: permission denied for schema sales", "42501")));
            assertFalse(JdbcUtil.isTableNotExistsException(new SQLException("ERROR: permission denied for schema sales")));
        }

        @ParameterizedTest
        @ValueSource(strings = { "derby", "postgresql", "duckdb", "message" })
        void tableExists_missingSchema_returnsFalse(final String dialect) throws SQLException {
            when(mockPreparedStatement.execute()).thenThrow(missingSchema(dialect));

            assertFalse(JdbcUtil.tableExists(mockConnection, "orders"));
            verify(mockPreparedStatement).close();
        }

        @ParameterizedTest
        @ValueSource(strings = { "derby", "postgresql", "duckdb", "message" })
        void dropTableIfExists_missingSchemaAtDrop_returnsFalse(final String dialect) throws SQLException {
            final ResultSet tables = mock(ResultSet.class);
            when(mockDatabaseMetaData.getTables(null, null, "orders", null)).thenReturn(tables);
            when(tables.next()).thenReturn(true);
            when(mockPreparedStatement.execute()).thenThrow(missingSchema(dialect));

            assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "orders"));
            verify(mockConnection).prepareStatement("DROP TABLE orders");
        }

        @ParameterizedTest
        @ValueSource(strings = { "derby", "postgresql", "duckdb", "message" })
        void createTableIfNotExists_missingSchema_failsWithTheCreateError(final String dialect) throws SQLException {
            final SQLException createFailure = new SQLException("CREATE failed: schema SALES does not exist", "42000");
            when(mockPreparedStatement.execute()).thenThrow(missingSchema(dialect), createFailure, missingSchema(dialect));

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                    () -> JdbcUtil.createTableIfNotExists(mockConnection, "orders", "CREATE TABLE orders(id INT)"));
            assertSame(createFailure, thrown.getCause());
            verify(mockConnection).prepareStatement("CREATE TABLE orders(id INT)");
        }
    }

    // ---- PostgreSQL DDL Savepoint Protection & Release Behavior ----

    @Nested
    class PostgreSqlDdlSavepoints {

        @SuppressWarnings("unchecked")
        private static <E extends Throwable> void sneakyThrow(final Throwable e) throws E {
            throw (E) e;
        }

        private static Connection postgreSqlConnectionWithMissingTable(final Savepoint spProbe, final Savepoint spCreate, final SQLException createFailure)
                throws SQLException {
            final Connection pgConn = mock(Connection.class);
            final DatabaseMetaData pgMeta = mock(DatabaseMetaData.class);
            final ResultSet notExistsRs = mock(ResultSet.class);
            final PreparedStatement probeStmt = mock(PreparedStatement.class);
            final PreparedStatement failCreateStmt = mock(PreparedStatement.class);

            when(pgConn.getMetaData()).thenReturn(pgMeta);
            when(pgConn.getAutoCommit()).thenReturn(false);
            when(pgConn.setSavepoint()).thenReturn(spProbe, spCreate);
            when(pgConn.getSchema()).thenReturn("public");
            when(pgMeta.getDatabaseProductName()).thenReturn("PostgreSQL");
            when(pgMeta.supportsSchemasInTableDefinitions()).thenReturn(true);
            when(pgMeta.getSearchStringEscape()).thenReturn("\\");
            when(notExistsRs.next()).thenReturn(false);
            when(pgMeta.getTables(any(), anyString(), anyString(), any())).thenReturn(notExistsRs);
            when(pgConn.prepareStatement("SELECT 1 FROM p4_tbl WHERE 1 > 2")).thenReturn(probeStmt);
            when(probeStmt.execute()).thenThrow(new SQLException("relation \"p4_tbl\" does not exist", "42P01"));
            when(pgConn.prepareStatement("CREATE TABLE p4_tbl (id INT)")).thenReturn(failCreateStmt);
            when(failCreateStmt.execute()).thenThrow(createFailure);

            return pgConn;
        }

        private static Connection postgreSqlConnectionWithExistingTable(final String tableName) throws SQLException {
            final Connection pgConn = mock(Connection.class);
            final DatabaseMetaData pgMeta = mock(DatabaseMetaData.class);
            final ResultSet existsRs = mock(ResultSet.class);

            when(pgConn.getMetaData()).thenReturn(pgMeta);
            when(pgConn.getAutoCommit()).thenReturn(false);
            when(pgConn.getSchema()).thenReturn("public");
            when(pgMeta.getDatabaseProductName()).thenReturn("PostgreSQL");
            when(pgMeta.supportsSchemasInTableDefinitions()).thenReturn(true);
            when(pgMeta.getSearchStringEscape()).thenReturn("\\");
            when(existsRs.next()).thenReturn(true);
            when(existsRs.getString("TABLE_NAME")).thenReturn(tableName);
            when(existsRs.getString("TABLE_SCHEM")).thenReturn("public");
            when(pgMeta.getTables(any(), anyString(), anyString(), any())).thenReturn(existsRs);

            return pgConn;
        }

        @Test
        void postgreSqlSavepointProtectionInCreateAndDropTable() throws SQLException {
            final Connection pgConn = mock(Connection.class);
            final DatabaseMetaData pgMeta = mock(DatabaseMetaData.class);
            final ResultSet notExistsRs = mock(ResultSet.class);
            final ResultSet existsRs = mock(ResultSet.class);
            final PreparedStatement probeStmt = mock(PreparedStatement.class);
            final PreparedStatement failCreateStmt = mock(PreparedStatement.class);
            final PreparedStatement failDropStmt = mock(PreparedStatement.class);
            final Savepoint spProbe = mock(Savepoint.class);
            final Savepoint spCreate = mock(Savepoint.class);
            final Savepoint spDrop = mock(Savepoint.class);

            when(pgConn.getMetaData()).thenReturn(pgMeta);
            when(pgConn.getAutoCommit()).thenReturn(false);
            when(pgConn.setSavepoint()).thenReturn(spProbe, spCreate, spDrop);
            when(pgConn.getSchema()).thenReturn("public");
            when(pgMeta.getDatabaseProductName()).thenReturn("PostgreSQL");
            when(pgMeta.supportsSchemasInTableDefinitions()).thenReturn(true);
            when(pgMeta.getSearchStringEscape()).thenReturn("\\");

            when(notExistsRs.next()).thenReturn(false);
            when(existsRs.next()).thenReturn(true, true);
            when(existsRs.getString("TABLE_NAME")).thenReturn("race_tbl");
            when(existsRs.getString("TABLE_SCHEM")).thenReturn("public");

            when(pgMeta.getTables(any(), anyString(), anyString(), any())).thenReturn(notExistsRs, notExistsRs, notExistsRs, existsRs, existsRs);
            when(pgConn.prepareStatement("SELECT 1 FROM race_tbl WHERE 1 > 2")).thenReturn(probeStmt);
            when(probeStmt.execute()).thenThrow(new SQLException("relation \"race_tbl\" does not exist", "42P01"));
            when(pgConn.prepareStatement("CREATE TABLE race_tbl (id INT)")).thenReturn(failCreateStmt);
            when(failCreateStmt.execute()).thenThrow(new SQLException("relation \"race_tbl\" already exists", "42P07"));
            when(pgConn.prepareStatement("DROP TABLE race_tbl")).thenReturn(failDropStmt);
            when(failDropStmt.execute()).thenThrow(new SQLException("relation \"race_tbl\" does not exist", "42P01"));

            assertFalse(JdbcUtil.createTableIfNotExists(pgConn, "race_tbl", "CREATE TABLE race_tbl (id INT)"));
            verify(pgConn).rollback(spCreate);
            verify(pgConn).releaseSavepoint(spCreate);

            assertFalse(JdbcUtil.dropTableIfExists(pgConn, "race_tbl"));
            verify(pgConn).rollback(spDrop);
            verify(pgConn).releaseSavepoint(spDrop);
        }

        @Test
        void createTableSavepointReleaseErrorStaysSuppressedOnCreateFailure() throws SQLException {
            final Savepoint spProbe = mock(Savepoint.class);
            final Savepoint spCreate = mock(Savepoint.class);
            final SQLException createFailure = new SQLException("permission denied for schema public", "42501");
            final Connection pgConn = postgreSqlConnectionWithMissingTable(spProbe, spCreate, createFailure);
            final LinkageError releaseError = new LinkageError("release failed");
            doThrow(releaseError).when(pgConn).releaseSavepoint(spCreate);

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                    () -> JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
            assertSame(createFailure, thrown.getCause());
            assertTrue(Arrays.asList(createFailure.getSuppressed()).contains(releaseError));
            verify(pgConn, Mockito.atLeastOnce()).rollback(spCreate);
        }

        @Test
        void createTableUndeclaredInterruptedReleaseRestoresInterruptFlag() throws SQLException {
            final Savepoint spProbe = mock(Savepoint.class);
            final Savepoint spCreate = mock(Savepoint.class);
            final SQLException createFailure = new SQLException("permission denied for schema public", "42501");
            final Connection pgConn = postgreSqlConnectionWithMissingTable(spProbe, spCreate, createFailure);
            final InterruptedException interrupted = new InterruptedException("release interrupted");
            doAnswer(inv -> {
                sneakyThrow(interrupted);
                return null;
            }).when(pgConn).releaseSavepoint(spCreate);

            try {
                final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                        () -> JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
                assertSame(createFailure, thrown.getCause());
                assertTrue(Arrays.asList(createFailure.getSuppressed()).contains(interrupted));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }

        @Test
        void createTableRuntimeFailureKeepsReleaseErrorSuppressed() throws SQLException {
            final Savepoint spProbe = mock(Savepoint.class);
            final Savepoint spCreate = mock(Savepoint.class);
            final Connection pgConn = postgreSqlConnectionWithMissingTable(spProbe, spCreate, new SQLException("unused"));
            final PreparedStatement failingStmt = mock(PreparedStatement.class);
            final IllegalStateException createFailure = new IllegalStateException("driver bug");
            when(pgConn.prepareStatement("CREATE TABLE p4_tbl (id INT)")).thenReturn(failingStmt);
            when(failingStmt.execute()).thenThrow(createFailure);
            final LinkageError releaseError = new LinkageError("release failed");
            doThrow(releaseError).when(pgConn).releaseSavepoint(spCreate);

            assertSame(createFailure,
                    assertThrows(IllegalStateException.class, () -> JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)")));
            assertTrue(Arrays.asList(createFailure.getSuppressed()).contains(releaseError));
            verify(pgConn).rollback(spCreate);
        }

        @Test
        void createTableSuccessIgnoresQuietReleaseFailures() throws SQLException {
            for (final Throwable releaseFailure : new Throwable[] { new SQLException("release failed"), new java.io.IOException("undeclared"),
                    new AbstractMethodError("releaseSavepoint") }) {
                final Savepoint spProbe = mock(Savepoint.class);
                final Savepoint spCreate = mock(Savepoint.class);
                final Connection pgConn = postgreSqlConnectionWithMissingTable(spProbe, spCreate, new SQLException("unused"));
                final PreparedStatement okStmt = mock(PreparedStatement.class);
                when(pgConn.prepareStatement("CREATE TABLE p4_tbl (id INT)")).thenReturn(okStmt);
                when(okStmt.execute()).thenReturn(false);
                doAnswer(inv -> {
                    sneakyThrow(releaseFailure);
                    return null;
                }).when(pgConn).releaseSavepoint(spCreate);

                assertTrue(JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
                verify(pgConn, never()).rollback(spCreate);
            }
        }

        @Test
        void createTableRollbackFailureStaysSuppressedOnCreateFailure() throws SQLException {
            final Savepoint spProbe = mock(Savepoint.class);
            final Savepoint spCreate = mock(Savepoint.class);
            final SQLException createFailure = new SQLException("permission denied for schema public", "42501");
            final Connection pgConn = postgreSqlConnectionWithMissingTable(spProbe, spCreate, createFailure);
            final LinkageError rollbackError = new LinkageError("rollback failed");
            doThrow(rollbackError).when(pgConn).rollback(spCreate);

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                    () -> JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
            assertSame(createFailure, thrown.getCause());
            assertTrue(Arrays.asList(createFailure.getSuppressed()).contains(rollbackError));
            verify(pgConn).releaseSavepoint(spCreate);
        }

        @Test
        void createTableUndeclaredInterruptedRollbackRestoresInterruptFlag() throws SQLException {
            final Savepoint spProbe = mock(Savepoint.class);
            final Savepoint spCreate = mock(Savepoint.class);
            final SQLException createFailure = new SQLException("permission denied for schema public", "42501");
            final Connection pgConn = postgreSqlConnectionWithMissingTable(spProbe, spCreate, createFailure);
            final InterruptedException interrupted = new InterruptedException("rollback interrupted");
            doAnswer(inv -> {
                sneakyThrow(interrupted);
                return null;
            }).when(pgConn).rollback(spCreate);

            try {
                final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                        () -> JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
                assertSame(createFailure, thrown.getCause());
                assertTrue(Arrays.asList(createFailure.getSuppressed()).contains(interrupted));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }

        @Test
        void createTableRecheckInterruptedRestoresInterruptFlag() throws SQLException {
            final Connection conn = mock(Connection.class);
            final DatabaseMetaData meta = mock(DatabaseMetaData.class);
            final ResultSet notExistsRs = mock(ResultSet.class);
            final PreparedStatement probeStmt = mock(PreparedStatement.class);
            final PreparedStatement failCreateStmt = mock(PreparedStatement.class);
            final SQLException createFailure = new SQLException("CREATE command denied", "42000");
            final InterruptedException interrupted = new InterruptedException("re-check interrupted");

            when(conn.getMetaData()).thenReturn(meta);
            when(conn.getAutoCommit()).thenReturn(true);
            when(meta.getDatabaseProductName()).thenReturn("MySQL");
            when(meta.getSearchStringEscape()).thenReturn("\\");
            when(notExistsRs.next()).thenReturn(false);
            when(meta.getTables(any(), any(), anyString(), any())).thenReturn(notExistsRs);
            when(conn.prepareStatement("SELECT 1 FROM p4_tbl WHERE 1 > 2")).thenReturn(probeStmt);
            when(probeStmt.execute()).thenThrow(new SQLException("Table 'db.p4_tbl' doesn't exist", "42S02", 1146)).thenAnswer(inv -> {
                sneakyThrow(interrupted);
                return false;
            });
            when(conn.prepareStatement("CREATE TABLE p4_tbl (id INT)")).thenReturn(failCreateStmt);
            when(failCreateStmt.execute()).thenThrow(createFailure);

            try {
                final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                        () -> JdbcUtil.createTableIfNotExists(conn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
                assertSame(createFailure, thrown.getCause());
                assertTrue(Arrays.asList(createFailure.getSuppressed()).contains(interrupted), Arrays.toString(createFailure.getSuppressed()));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }

        @Test
        void dropTableNotFoundWithoutSavepointInPostgreSqlTransactionThrows() throws SQLException {
            final Connection pgConn = postgreSqlConnectionWithExistingTable("p5_tbl");
            final PreparedStatement dropStmt = mock(PreparedStatement.class);
            final SQLException notFound = new SQLException("relation \"p5_tbl\" does not exist", "42P01");
            when(pgConn.setSavepoint()).thenThrow(new SQLFeatureNotSupportedException("savepoints are not supported", "0A000"));
            when(pgConn.prepareStatement("DROP TABLE p5_tbl")).thenReturn(dropStmt);
            when(dropStmt.execute()).thenThrow(notFound);

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.dropTableIfExists(pgConn, "p5_tbl"));
            assertSame(notFound, thrown.getCause());
            assertTrue(thrown.getMessage().contains("Failed to drop table: p5_tbl"), thrown.getMessage());
            assertEquals(0, notFound.getSuppressed().length);
            verify(pgConn, never()).rollback(any(Savepoint.class));
            verify(pgConn, never()).rollback();

            when(pgConn.getAutoCommit()).thenReturn(true);
            assertFalse(JdbcUtil.dropTableIfExists(pgConn, "p5_tbl"));
        }

        @Test
        void dropTableNotFoundWithFailedSavepointRollbackThrows() throws SQLException {
            final Connection pgConn = postgreSqlConnectionWithExistingTable("p5_tbl");
            final PreparedStatement dropStmt = mock(PreparedStatement.class);
            final Savepoint spDrop = mock(Savepoint.class);
            final SQLException notFound = new SQLException("relation \"p5_tbl\" does not exist", "42P01");
            final SQLException rollbackFailure = new SQLException("connection lost", "08006");
            when(pgConn.setSavepoint()).thenReturn(spDrop);
            doThrow(rollbackFailure).when(pgConn).rollback(spDrop);
            when(pgConn.prepareStatement("DROP TABLE p5_tbl")).thenReturn(dropStmt);
            when(dropStmt.execute()).thenThrow(notFound);

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.dropTableIfExists(pgConn, "p5_tbl"));
            assertSame(notFound, thrown.getCause());
            assertArrayEquals(new Throwable[] { rollbackFailure }, notFound.getSuppressed());
            verify(pgConn).releaseSavepoint(spDrop);
        }

        @Test
        void dropTableNonSqlFailureRollsBackToSavepointAndPropagates() throws SQLException {
            for (final Throwable dropFailure : new Throwable[] { new LinkageError("driver linkage"), new IllegalStateException("driver bug"),
                    new java.io.IOException("undeclared") }) {
                final Connection pgConn = postgreSqlConnectionWithExistingTable("p5_tbl");
                final PreparedStatement dropStmt = mock(PreparedStatement.class);
                final Savepoint spDrop = mock(Savepoint.class);
                final SQLException rollbackFailure = new SQLException("rollback failed");
                when(pgConn.setSavepoint()).thenReturn(spDrop);
                doThrow(rollbackFailure).when(pgConn).rollback(spDrop);
                when(pgConn.prepareStatement("DROP TABLE p5_tbl")).thenReturn(dropStmt);
                doAnswer(inv -> {
                    sneakyThrow(dropFailure);
                    return null;
                }).when(dropStmt).execute();

                final Throwable thrown = assertThrows(Throwable.class, () -> JdbcUtil.dropTableIfExists(pgConn, "p5_tbl"));
                assertSame(dropFailure, thrown);
                assertTrue(Arrays.asList(dropFailure.getSuppressed()).contains(rollbackFailure), dropFailure.toString());
                verify(pgConn).rollback(spDrop);
                verify(pgConn).releaseSavepoint(spDrop);
            }
        }

        @Test
        void createTableErrorOrUndeclaredCheckedFailureRollsBackToSavepointAndPropagates() throws SQLException {
            for (final Throwable createFailure : new Throwable[] { new LinkageError("driver linkage"), new java.io.IOException("undeclared") }) {
                final Savepoint spProbe = mock(Savepoint.class);
                final Savepoint spCreate = mock(Savepoint.class);
                final Connection pgConn = postgreSqlConnectionWithMissingTable(spProbe, spCreate, new SQLException("unused"));
                final PreparedStatement failingStmt = mock(PreparedStatement.class);
                when(pgConn.prepareStatement("CREATE TABLE p4_tbl (id INT)")).thenReturn(failingStmt);
                doAnswer(inv -> {
                    sneakyThrow(createFailure);
                    return null;
                }).when(failingStmt).execute();
                final DatabaseMetaData pgMeta = pgConn.getMetaData();

                final Throwable thrown = assertThrows(Throwable.class, () -> JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
                assertSame(createFailure, thrown);
                assertEquals(0, createFailure.getSuppressed().length);
                verify(pgConn).rollback(spCreate);
                verify(pgConn).releaseSavepoint(spCreate);
                verify(pgMeta, times(2)).getTables(any(), anyString(), anyString(), any());
            }
        }

        @Test
        void createTableFailureWithoutSavepointInPostgreSqlTransactionThrowsWithoutRecheck() throws SQLException {
            final Savepoint spProbe = mock(Savepoint.class);
            final SQLException alreadyExists = new SQLException("relation \"p4_tbl\" already exists", "42P07");
            final Connection pgConn = postgreSqlConnectionWithMissingTable(spProbe, null, alreadyExists);
            when(pgConn.setSavepoint()).thenReturn(spProbe).thenThrow(new SQLFeatureNotSupportedException("savepoints are not supported", "0A000"));
            final DatabaseMetaData pgMeta = pgConn.getMetaData();
            final ResultSet existsRs = mock(ResultSet.class);
            final ResultSet notExistsRs = mock(ResultSet.class);
            when(existsRs.next()).thenReturn(true);
            when(existsRs.getString("TABLE_NAME")).thenReturn("p4_tbl");
            when(existsRs.getString("TABLE_SCHEM")).thenReturn("public");
            when(pgMeta.getTables(any(), anyString(), anyString(), any())).thenReturn(notExistsRs, notExistsRs, existsRs);

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                    () -> JdbcUtil.createTableIfNotExists(pgConn, "p4_tbl", "CREATE TABLE p4_tbl (id INT)"));
            assertSame(alreadyExists, thrown.getCause());
            assertTrue(thrown.getMessage().contains("Failed to create table: p4_tbl"), thrown.getMessage());
            assertEquals(0, alreadyExists.getSuppressed().length);
            verify(pgMeta, times(2)).getTables(any(), anyString(), anyString(), any());
            verify(pgConn, times(2)).setSavepoint();
            verify(pgConn, never()).rollback();
        }

        @Test
        void dropTableQuotedThenUnquotedRetryUsesRetrySavepoint() throws SQLException {
            for (int mode = 0; mode < 4; mode++) {
                final Connection pgConn = postgreSqlConnectionWithExistingTable("p5_tbl");
                final DatabaseMetaData pgMeta = pgConn.getMetaData();
                when(pgMeta.getIdentifierQuoteString()).thenReturn("\"");
                final Savepoint spDrop = mock(Savepoint.class);
                final Savepoint spRetry = mock(Savepoint.class);
                final PreparedStatement quotedStmt = mock(PreparedStatement.class);
                final PreparedStatement retryStmt = mock(PreparedStatement.class);
                final SQLException quotedMiss = new SQLException("relation \"p5_tbl\" does not exist", "42P01");
                final SQLException retryMiss = new SQLException("table \"p5_tbl\" does not exist", "42P01");
                final SQLException retryRollbackFailure = new SQLException("connection lost", "08006");
                final LinkageError retryError = new LinkageError("driver linkage");
                when(pgConn.setSavepoint()).thenReturn(spDrop, spRetry);
                when(pgConn.prepareStatement("DROP TABLE \"p5_tbl\"")).thenReturn(quotedStmt);
                when(quotedStmt.execute()).thenThrow(quotedMiss);
                when(pgConn.prepareStatement("DROP TABLE p5_tbl")).thenReturn(retryStmt);

                switch (mode) {
                    case 0 -> when(retryStmt.execute()).thenReturn(false);
                    case 1 -> when(retryStmt.execute()).thenThrow(retryMiss);
                    case 2 -> {
                        when(retryStmt.execute()).thenThrow(retryMiss);
                        doThrow(retryRollbackFailure).when(pgConn).rollback(spRetry);
                    }
                    default -> when(retryStmt.execute()).thenThrow(retryError);
                }

                try (MockedStatic<SqlIdentifierUtil> quoting = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
                    quoting.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);

                    switch (mode) {
                        case 0 -> assertTrue(JdbcUtil.dropTableIfExists(pgConn, "p5_tbl"));
                        case 1 -> assertFalse(JdbcUtil.dropTableIfExists(pgConn, "p5_tbl"));
                        case 2 -> {
                            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.dropTableIfExists(pgConn, "p5_tbl"));
                            assertSame(retryMiss, thrown.getCause());
                            assertArrayEquals(new Throwable[] { retryRollbackFailure }, retryMiss.getSuppressed());
                        }
                        default -> assertSame(retryError, assertThrows(LinkageError.class, () -> JdbcUtil.dropTableIfExists(pgConn, "p5_tbl")));
                    }
                }

                final String scenario = "mode " + mode;
                verify(pgConn, times(1).description(scenario)).rollback(spDrop);
                verify(pgConn, times(1).description(scenario)).releaseSavepoint(spDrop);
                verify(retryStmt, times(1).description(scenario)).execute();
                verify(pgConn, times(mode == 0 ? 0 : 1).description(scenario)).rollback(spRetry);
                verify(pgConn, times(1).description(scenario)).releaseSavepoint(spRetry);
            }
        }
    }

    @Nested
    class ProbeSavepointAnsweredFailureRelease {

        private Savepoint savepoint;

        @BeforeEach
        void usePostgreSqlInTransaction() throws SQLException {
            savepoint = mock(Savepoint.class);
            when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
            when(mockConnection.getAutoCommit()).thenReturn(false);
            when(mockConnection.setSavepoint()).thenReturn(savepoint);
        }

        @Test
        void tableExistsRethrowsReleaseErrorOfAnsweredProbeFailure() throws SQLException {
            when(mockPreparedStatement.execute()).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"));
            final LinkageError releaseError = new LinkageError("release failed");
            doThrow(releaseError).when(mockConnection).releaseSavepoint(savepoint);

            assertSame(releaseError, assertThrows(LinkageError.class, () -> JdbcUtil.tableExists(mockConnection, "users")));
            verify(mockConnection).rollback(savepoint);
        }

        @Test
        void tableExistsAnswersFalseWhenReleaseOfAnsweredProbeFailsWithSqlException() throws SQLException {
            when(mockPreparedStatement.execute()).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"));
            doThrow(new SQLException("release failed")).when(mockConnection).releaseSavepoint(savepoint);

            assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
            verify(mockConnection).rollback(savepoint);
            verify(mockConnection).releaseSavepoint(savepoint);
        }

        @Test
        void createTableIfNotExistsRethrowsReleaseErrorWhenCreatedConcurrently() throws SQLException {
            final String schema = "CREATE TABLE users (id INT)";
            when(mockPreparedStatement.execute())
                    .thenThrow(new SQLException("relation \"users\" does not exist", "42P01"), new SQLException("relation \"users\" already exists", "42P07"))
                    .thenReturn(false);
            final LinkageError releaseError = new LinkageError("release failed");
            doNothing().doThrow(releaseError).doNothing().when(mockConnection).releaseSavepoint(savepoint);

            assertSame(releaseError, assertThrows(LinkageError.class, () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", schema)));
            verify(mockConnection, times(3)).releaseSavepoint(savepoint);
        }

        @Test
        void createTableIfNotExistsAnswersFalseWhenCreatedConcurrentlyAndReleaseFailsWithSqlException() throws SQLException {
            final String schema = "CREATE TABLE users (id INT)";
            when(mockPreparedStatement.execute())
                    .thenThrow(new SQLException("relation \"users\" does not exist", "42P01"), new SQLException("relation \"users\" already exists", "42P07"))
                    .thenReturn(false);
            doNothing().doThrow(new SQLException("release failed")).doNothing().when(mockConnection).releaseSavepoint(savepoint);

            assertFalse(JdbcUtil.createTableIfNotExists(mockConnection, "users", schema));
        }

        @Test
        void dropTableIfExistsRethrowsReleaseErrorWhenDroppedConcurrently() throws SQLException {
            when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"));
            final LinkageError releaseError = new LinkageError("release failed");
            doNothing().doThrow(releaseError).when(mockConnection).releaseSavepoint(savepoint);

            assertSame(releaseError, assertThrows(LinkageError.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "users")));
            verify(mockConnection, times(2)).releaseSavepoint(savepoint);
            verify(mockConnection).rollback(savepoint);
        }

        @Test
        void dropTableIfExistsAnswersFalseWhenDroppedConcurrentlyAndReleaseFailsWithSqlException() throws SQLException {
            when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"));
            doNothing().doThrow(new SQLException("release failed")).when(mockConnection).releaseSavepoint(any());

            assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "users"));
        }

        @Test
        void tableExistsKeepsReleaseErrorSuppressedOnThrownProbeFailure() throws SQLException {
            final SQLException probeFailure = new SQLException("permission denied for table users", "42501");
            when(mockPreparedStatement.execute()).thenThrow(probeFailure);
            final LinkageError releaseError = new LinkageError("release failed");
            doThrow(releaseError).when(mockConnection).releaseSavepoint(savepoint);

            final Exception thrown = assertThrows(Exception.class, () -> JdbcUtil.tableExists(mockConnection, "users"));
            assertSame(probeFailure, thrown.getCause());
            assertTrue(Arrays.asList(probeFailure.getSuppressed()).contains(releaseError));
        }
    }

    @Nested
    class ProbeSavepointSuccessRelease {

        private Savepoint probeSavepoint;
        private Savepoint statementSavepoint;

        @BeforeEach
        void usePostgreSqlInTransaction() throws SQLException {
            probeSavepoint = mock(Savepoint.class);
            statementSavepoint = mock(Savepoint.class);
            when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
            when(mockConnection.getAutoCommit()).thenReturn(false);
            when(mockConnection.setSavepoint()).thenReturn(probeSavepoint, statementSavepoint);
        }

        @Test
        void tableExistsDoesNotRollBackSuccessfulProbeWhenReleaseFailsWithError() throws SQLException {
            when(mockPreparedStatement.execute()).thenReturn(false);
            final LinkageError releaseError = new LinkageError("release failed");
            doThrow(releaseError).when(mockConnection).releaseSavepoint(probeSavepoint);

            assertSame(releaseError, assertThrows(LinkageError.class, () -> JdbcUtil.tableExists(mockConnection, "users")));
            verify(mockConnection, never()).rollback(any(Savepoint.class));
            verify(mockConnection).releaseSavepoint(probeSavepoint);
        }

        @Test
        void createTableIfNotExistsDoesNotRollBackSuccessfulCreateWhenReleaseFailsWithError() throws SQLException {
            when(mockPreparedStatement.execute()).thenThrow(new SQLException("relation \"users\" does not exist", "42P01")).thenReturn(false);
            final LinkageError releaseError = new LinkageError("release failed");
            doNothing().when(mockConnection).releaseSavepoint(probeSavepoint);
            doThrow(releaseError).when(mockConnection).releaseSavepoint(statementSavepoint);

            assertSame(releaseError,
                    assertThrows(LinkageError.class, () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT)")));
            verify(mockConnection).rollback(probeSavepoint);
            verify(mockConnection, never()).rollback(statementSavepoint);
            verify(mockConnection).releaseSavepoint(statementSavepoint);
        }

        @Test
        void createTableIfNotExistsReturnsTrueWhenReleaseFailsQuietly() throws SQLException {
            when(mockPreparedStatement.execute()).thenThrow(new SQLException("relation \"users\" does not exist", "42P01")).thenReturn(false);
            doThrow(new SQLException("release failed")).when(mockConnection).releaseSavepoint(statementSavepoint);

            assertTrue(JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT)"));
            verify(mockConnection, never()).rollback(statementSavepoint);
        }

        @Test
        void dropTableIfExistsDoesNotRollBackSuccessfulDropWhenReleaseFailsWithError() throws SQLException {
            when(mockPreparedStatement.execute()).thenReturn(false);
            final LinkageError releaseError = new LinkageError("release failed");
            doNothing().when(mockConnection).releaseSavepoint(probeSavepoint);
            doThrow(releaseError).when(mockConnection).releaseSavepoint(statementSavepoint);

            assertSame(releaseError, assertThrows(LinkageError.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "users")));
            verify(mockConnection, never()).rollback(any(Savepoint.class));
            verify(mockConnection).releaseSavepoint(statementSavepoint);
        }

        @Test
        void dropTableIfExistsReturnsTrueWhenReleaseFailsQuietly() throws SQLException {
            when(mockPreparedStatement.execute()).thenReturn(false);
            doThrow(new AbstractMethodError("releaseSavepoint")).when(mockConnection).releaseSavepoint(statementSavepoint);

            assertTrue(JdbcUtil.dropTableIfExists(mockConnection, "users"));
            verify(mockConnection, never()).rollback(any(Savepoint.class));
        }

        @Test
        void dropTableIfExistsStillRollsBackFailedDrop() throws SQLException {
            final SQLException dropFailure = new SQLException("permission denied", "42501");
            when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(dropFailure);

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.dropTableIfExists(mockConnection, "users"));
            assertSame(dropFailure, thrown.getCause());
            verify(mockConnection).rollback(statementSavepoint);
            verify(mockConnection).releaseSavepoint(statementSavepoint);
        }

        @Test
        void searchPathQueryIsNotRolledBackWhenReleaseFailsWithError() throws SQLException {
            final Statement searchPathStatement = mock(Statement.class);
            final ResultSet searchPathRows = mock(ResultSet.class);
            when(mockConnection.getSchema()).thenReturn("current");
            when(mockConnection.createStatement()).thenReturn(searchPathStatement);
            when(searchPathStatement.executeQuery("SELECT current_schemas(true)")).thenReturn(searchPathRows);
            when(searchPathRows.next()).thenReturn(false);
            final LinkageError releaseError = new LinkageError("release failed");
            doThrow(releaseError).when(mockConnection).releaseSavepoint(probeSavepoint);

            assertSame(releaseError, assertThrows(LinkageError.class, () -> JdbcUtil.tableExists(mockConnection, "\"Some Table\"")));
            verify(mockConnection, never()).rollback(any(Savepoint.class));
            verify(searchPathRows).close();
            verify(searchPathStatement).close();
        }

        @Test
        void tableExistsAnswersFalseWhenReleaseOfAnsweredProbeFailsWithAbstractMethodError() throws SQLException {
            when(mockPreparedStatement.execute()).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"));
            doThrow(new AbstractMethodError("releaseSavepoint")).when(mockConnection).releaseSavepoint(any());

            assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
            verify(mockConnection).rollback(probeSavepoint);
        }

        @Test
        void createTableIfNotExistsAnswersFalseWhenCreatedConcurrentlyAndReleaseFailsWithAbstractMethodError() throws SQLException {
            final Savepoint recheckSavepoint = mock(Savepoint.class);
            when(mockConnection.setSavepoint()).thenReturn(probeSavepoint, statementSavepoint, recheckSavepoint);
            when(mockPreparedStatement.execute())
                    .thenThrow(new SQLException("relation \"users\" does not exist", "42P01"), new SQLException("relation \"users\" already exists", "42P07"))
                    .thenReturn(false);
            doThrow(new AbstractMethodError("releaseSavepoint")).when(mockConnection).releaseSavepoint(statementSavepoint);

            assertFalse(JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT)"));
            verify(mockConnection).rollback(statementSavepoint);
            verify(mockConnection, times(3)).releaseSavepoint(any());
        }

        @Test
        void dropTableIfExistsAnswersFalseWhenDroppedConcurrentlyAndReleaseFailsWithAbstractMethodError() throws SQLException {
            when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"));
            doThrow(new AbstractMethodError("releaseSavepoint")).when(mockConnection).releaseSavepoint(statementSavepoint);

            assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "users"));
            verify(mockConnection).rollback(statementSavepoint);
        }

        @Test
        void tableExistsStillRethrowsOtherReleaseErrorOfAnsweredProbeFailure() throws SQLException {
            when(mockPreparedStatement.execute()).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"));
            final NoSuchMethodError releaseError = new NoSuchMethodError("release failed");
            doThrow(releaseError).when(mockConnection).releaseSavepoint(any());

            assertSame(releaseError, assertThrows(NoSuchMethodError.class, () -> JdbcUtil.tableExists(mockConnection, "users")));
        }

        @Test
        void tableExistsKeepsAbstractMethodErrorSuppressedOnThrownProbeFailure() throws SQLException {
            final SQLException probeFailure = new SQLException("permission denied for table users", "42501");
            when(mockPreparedStatement.execute()).thenThrow(probeFailure);
            final AbstractMethodError releaseError = new AbstractMethodError("releaseSavepoint");
            doThrow(releaseError).when(mockConnection).releaseSavepoint(any());

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "users"));
            assertSame(probeFailure, thrown.getCause());
            assertTrue(Arrays.asList(probeFailure.getSuppressed()).contains(releaseError));
        }
    }

    // ---- Interrupt Restoration & Probe Cleanup ----

    @Nested
    class InterruptAndProbeCleanup {

        @AfterEach
        void clearInterruptFlag() {
            Thread.interrupted();
        }

        @Test
        void repeatedCloseInterruptionRemainsPrimaryWithoutSettingInterruptFlag() throws SQLException {
            final UncheckedInterruptedException interruption = new UncheckedInterruptedException(new InterruptedException());
            doThrow(interruption).when(mockResultSet).close();
            doThrow(interruption).when(mockStatement).close();
            assertSame(interruption, assertThrows(interruption.getClass(), () -> JdbcUtil.close(mockResultSet, mockStatement)));
            assertEquals(0, interruption.getSuppressed().length);
            assertFalse(Thread.currentThread().isInterrupted());
        }

        @Test
        void interruptedStatementCloseAfterFailedResultSetClosePreservesBothFailuresAndInterrupt() throws Exception {
            final IllegalStateException failure = new IllegalStateException("result set close failed");
            final InterruptedException interrupted = new InterruptedException("statement close interrupted");
            doThrow(failure).when(mockResultSet).close();
            doAnswer(invocation -> {
                throw interrupted;
            }).when(mockStatement).close();

            assertSame(failure, assertThrows(IllegalStateException.class, () -> JdbcUtil.close(mockResultSet, mockStatement)));
            assertArrayEquals(new Throwable[] { interrupted }, failure.getSuppressed());
            assertTrue(Thread.currentThread().isInterrupted());
        }

        @Test
        void interruptedCloseAfterFailedConnectionLookupPreservesInterrupt() throws Exception {
            final IllegalStateException failure = new IllegalStateException("connection lookup failed");
            final InterruptedException interrupted = new InterruptedException("result set close interrupted");
            when(mockResultSet.getStatement()).thenReturn(mockStatement);
            when(mockStatement.getConnection()).thenThrow(failure);
            doAnswer(invocation -> {
                throw interrupted;
            }).when(mockResultSet).close();

            assertSame(failure, assertThrows(IllegalStateException.class, () -> JdbcUtil.close(mockResultSet, true, true)));
            assertArrayEquals(new Throwable[] { interrupted }, failure.getSuppressed());
            assertTrue(Thread.currentThread().isInterrupted());
            verify(mockStatement).close();
        }

        @ParameterizedTest
        @ValueSource(strings = { "prepared", "named", "callable" })
        void failedConnectionHandlerSetupClosesStatementBeforeReleasingConnection(final String kind) throws Exception {
            final IllegalStateException failure = new IllegalStateException("holder lookup failed");
            final Statement stmt = "callable".equals(kind) ? mockCallableStatement : mockPreparedStatement;

            try (MockedStatic<JdbcUtil> jdbcUtil = mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
                jdbcUtil.when(() -> JdbcUtil.createCloseHandler(mockConnection, mockDataSource)).thenThrow(failure);

                assertSame(failure, assertThrows(IllegalStateException.class, () -> {
                    switch (kind) {
                        case "prepared" -> JdbcUtil.prepareQuery(mockDataSource, "SELECT 1");
                        case "named" -> JdbcUtil.prepareNamedQuery(mockDataSource, "SELECT :id");
                        case "callable" -> JdbcUtil.prepareCallableQuery(mockDataSource, "{call test()}");
                        default -> throw new AssertionError(kind);
                    }
                }));
            }

            final var order = Mockito.inOrder(stmt, mockConnection);
            order.verify(stmt).close();
            order.verify(mockConnection).close();
        }

        @Test
        void transactionSetupFailureStaysPrimaryWhenReleasingConnectionFails() throws Exception {
            final SQLException setup = new SQLException("failed to read auto-commit");
            final AssertionError release = new AssertionError("failed to close");
            when(mockConnection.getAutoCommit()).thenThrow(setup);
            doThrow(release).when(mockConnection).close();

            final var thrown = JdbcUtil
                    .callIgnoringSpringTransaction(() -> assertThrows(UncheckedSQLException.class, () -> JdbcUtil.beginTransaction(mockDataSource)));

            assertSame(setup, thrown.getCause());
            assertArrayEquals(new Throwable[] { release }, thrown.getSuppressed());
            assertFalse(JdbcUtil.isInTransaction(mockDataSource));
        }

        @Test
        void failedDataSourceQueryKeepsItsFailureAndTheInterruptWhenTheConnectionCloseIsInterrupted() throws Exception {
            final SQLException primary = new SQLException("prepare failed");
            when(mockConnection.prepareStatement(anyString())).thenThrow(primary);
            when(mockConnection.prepareStatement(anyString(), anyInt(), anyInt())).thenThrow(primary);
            doAnswer(invocation -> {
                throw new InterruptedException("close interrupted");
            }).when(mockConnection).close();

            try {
                final Exception thrown = JdbcUtil
                        .callIgnoringSpringTransaction(() -> assertThrows(Exception.class, () -> JdbcUtil.executeQuery(mockDataSource, "SELECT 1")));

                assertSame(primary, thrown instanceof SQLException ? thrown : thrown.getCause());
                assertTrue(Thread.currentThread().isInterrupted(), "the interrupt reported by the connection close must not be lost");
                verify(mockConnection).close();
            } finally {
                Thread.interrupted();
            }
        }

        @Test
        void releaseConnectionAfterSuppressesAnInterruptedReleaseAndResetsTheInterruptFlag() {
            final SQLException primary = new SQLException("operation failed");
            final InterruptedException releaseFailure = new InterruptedException("release interrupted");

            try (MockedStatic<JdbcUtil> jdbcUtil = mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
                jdbcUtil.when(() -> JdbcUtil.releaseConnection(mockConnection, mockDataSource)).thenAnswer(invocation -> {
                    throw releaseFailure;
                });

                JdbcUtil.releaseConnectionAfter(mockConnection, mockDataSource, primary);
            }

            try {
                assertArrayEquals(new Throwable[] { releaseFailure }, primary.getSuppressed());
                assertTrue(Thread.currentThread().isInterrupted(), "a suppressed InterruptedException must re-set the interrupt flag");
            } finally {
                Thread.interrupted();
            }
        }

        @Test
        void runInTransactionKeepsTheCommandFailurePrimaryOverAnUndeclaredCheckedRollbackFailure() throws Exception {
            when(mockConnection.getAutoCommit()).thenReturn(true);
            final IllegalStateException commandFailure = new IllegalStateException("command failed");
            final TimeoutException rollbackFailure = new TimeoutException("rollback timed out");
            doAnswer(invocation -> {
                throw rollbackFailure;
            }).when(mockConnection).rollback();

            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.runInTransaction(mockDataSource, () -> {
                throw commandFailure;
            }));

            assertSame(commandFailure, thrown);
            assertArrayEquals(new Throwable[] { rollbackFailure }, thrown.getSuppressed());
            assertFalse(Thread.currentThread().isInterrupted());
            verify(mockConnection).close();
        }

        @Test
        void callInTransactionKeepsTheCommandFailureAndTheInterruptWhenTheRollbackIsInterrupted() throws Exception {
            when(mockConnection.getAutoCommit()).thenReturn(true);
            final IllegalStateException commandFailure = new IllegalStateException("command failed");
            final InterruptedException rollbackFailure = new InterruptedException("rollback interrupted");
            doAnswer(invocation -> {
                throw rollbackFailure;
            }).when(mockConnection).rollback();

            try {
                final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.callInTransaction(mockDataSource, () -> {
                    throw commandFailure;
                }));

                assertSame(commandFailure, thrown);
                assertArrayEquals(new Throwable[] { rollbackFailure }, thrown.getSuppressed());
                assertTrue(Thread.currentThread().isInterrupted(), "a suppressed InterruptedException of the rollback must re-set the interrupt flag");
            } finally {
                Thread.interrupted();
            }
        }

        @Test
        void rollbackAfterTransactionCommandRethrowsAnUndeclaredCheckedRollbackFailureUnwrappedWithoutACommandFailure() throws Exception {
            when(mockConnection.getAutoCommit()).thenReturn(true);
            final TimeoutException rollbackFailure = new TimeoutException("rollback timed out");
            doAnswer(invocation -> {
                throw rollbackFailure;
            }).when(mockConnection).rollback();
            final SqlTransaction tran = JdbcUtil.beginTransaction(mockDataSource);

            final Exception thrown = assertThrows(Exception.class, () -> JdbcUtil.rollbackAfterTransactionCommand(tran, null));

            assertSame(rollbackFailure, thrown);
            assertFalse(JdbcUtil.isInTransaction(mockDataSource));
        }

        @ParameterizedTest(name = "commandFailure={0}")
        @ValueSource(strings = { "runtime", "interrupted", "vmError" })
        void virtualMachineErrorOfTheRollbackPropagatesWithTheCommandFailureSuppressed(final String commandFailureKind) throws Exception {
            when(mockConnection.getAutoCommit()).thenReturn(true);
            final StackOverflowError rollbackError = new StackOverflowError("rollback overflow");
            final Exception commandException = "interrupted".equals(commandFailureKind) ? new InterruptedException("command interrupted")
                    : new IllegalStateException("command failed");
            final OutOfMemoryError commandError = new OutOfMemoryError("command out of memory");
            doThrow(rollbackError).when(mockConnection).rollback();

            try {
                final Throwable thrown = assertThrows(Throwable.class, () -> JdbcUtil.callInTransaction(mockDataSource, () -> {
                    if ("vmError".equals(commandFailureKind)) {
                        throw commandError;
                    }

                    throw commandException;
                }));

                final boolean interrupted = Thread.interrupted();

                if ("vmError".equals(commandFailureKind)) {
                    assertSame(commandError, thrown);
                    assertArrayEquals(new Throwable[] { rollbackError }, commandError.getSuppressed());
                } else {
                    assertSame(rollbackError, thrown);
                    assertArrayEquals(new Throwable[] { commandException }, rollbackError.getSuppressed());
                    assertEquals(0, commandException.getSuppressed().length);
                }

                assertEquals("interrupted".equals(commandFailureKind), interrupted, "only a suppressed InterruptedException re-sets the interrupt flag");
                verify(mockConnection).close();
                assertFalse(JdbcUtil.isInTransaction(mockDataSource));
            } finally {
                Thread.interrupted();
            }
        }

        enum BatchCleanupInterrupt {
            BATCH_FAILS_ROLLBACK_INTERRUPTED, COMMIT_FAILS_ROLLBACK_INTERRUPTED, BATCH_FAILS_AUTO_COMMIT_RESTORE_INTERRUPTED
        }

        static java.util.stream.Stream<Arguments> batchCleanupInterrupts() {
            return Arrays.stream(BatchCleanupInterrupt.values())
                    .flatMap(scenario -> java.util.stream.Stream.of(Arguments.of(scenario, false), Arguments.of(scenario, true)));
        }

        private void trackAutoCommit(final Throwable restoreFailure) throws SQLException {
            final boolean[] autoCommit = { true };
            when(mockConnection.getAutoCommit()).thenAnswer(invocation -> autoCommit[0]);
            doAnswer(invocation -> {
                final boolean value = invocation.getArgument(0);

                if (value && restoreFailure != null) {
                    throw restoreFailure;
                }

                autoCommit[0] = value;
                return null;
            }).when(mockConnection).setAutoCommit(anyBoolean());
        }

        private void executeBatchUpdate(final boolean large) throws SQLException {
            final List<Object[]> parameters = Arrays.asList(new Object[] { 1 }, new Object[] { 2 });

            if (large) {
                JdbcUtil.executeLargeBatchUpdate(mockConnection, "UPDATE t SET a = ?", parameters, 10);
            } else {
                JdbcUtil.executeBatchUpdate(mockConnection, "UPDATE t SET a = ?", parameters, 10);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void batchCleanupRethrowingTheBatchInterruptionLeavesItForTheCaller(final boolean rollbackFails) throws SQLException {
            final UncheckedInterruptedException failure = new UncheckedInterruptedException(new InterruptedException());
            trackAutoCommit(rollbackFails ? null : failure);
            doThrow(failure).when(mockPreparedStatement).executeBatch();
            if (rollbackFails) {
                doThrow(failure).when(mockConnection).rollback();
            }

            assertSame(failure, assertThrows(UncheckedInterruptedException.class, () -> executeBatchUpdate(false)));
            assertFalse(Thread.currentThread().isInterrupted());
            assertEquals(0, failure.getSuppressed().length);
            verify(mockConnection).rollback();
            verify(mockConnection, times(rollbackFails ? 0 : 1)).setAutoCommit(true);
            verify(mockPreparedStatement).close();
        }

        @ParameterizedTest(name = "{0}, large={1}")
        @MethodSource("batchCleanupInterrupts")
        void interruptedBatchCleanupAfterAFailureIsSuppressedAndResetsTheInterruptFlag(final BatchCleanupInterrupt scenario, final boolean large)
                throws Exception {
            final SQLException primary = new SQLException("primary failure");
            final InterruptedException interrupt = new InterruptedException("interrupted");
            trackAutoCommit(scenario == BatchCleanupInterrupt.BATCH_FAILS_AUTO_COMMIT_RESTORE_INTERRUPTED ? interrupt : null);

            if (scenario == BatchCleanupInterrupt.COMMIT_FAILS_ROLLBACK_INTERRUPTED) {
                when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
                when(mockPreparedStatement.executeLargeBatch()).thenReturn(new long[] { 1L, 1L });
                doThrow(primary).when(mockConnection).commit();
            } else {
                when(mockPreparedStatement.executeBatch()).thenThrow(primary);
                when(mockPreparedStatement.executeLargeBatch()).thenThrow(primary);
            }

            if (scenario != BatchCleanupInterrupt.BATCH_FAILS_AUTO_COMMIT_RESTORE_INTERRUPTED) {
                doAnswer(invocation -> {
                    throw interrupt;
                }).when(mockConnection).rollback();
            }

            try {
                final SQLException thrown = assertThrows(SQLException.class, () -> executeBatchUpdate(large));
                final boolean interrupted = Thread.interrupted();

                assertSame(primary, thrown);
                assertArrayEquals(new Throwable[] { interrupt }, thrown.getSuppressed());
                assertTrue(interrupted, "a suppressed InterruptedException of the batch cleanup must re-set the interrupt flag");
                verify(mockConnection).rollback();
                verify(mockConnection).setAutoCommit(false);
                verify(mockPreparedStatement).close();
            } finally {
                Thread.interrupted();
            }
        }

        @ParameterizedTest(name = "large={0}")
        @ValueSource(booleans = { false, true })
        void interruptedAutoCommitRestoreAfterASuccessfulBatchPropagatesAndLeavesTheInterruptFlagAlone(final boolean large) throws Exception {
            final InterruptedException interrupt = new InterruptedException("interrupted");
            trackAutoCommit(interrupt);
            when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
            when(mockPreparedStatement.executeLargeBatch()).thenReturn(new long[] { 1L, 1L });

            try {
                assertSame(interrupt, assertThrows(InterruptedException.class, () -> executeBatchUpdate(large)));
                assertFalse(Thread.interrupted(), "an InterruptedException that propagates is the caller's to handle");
                verify(mockConnection).commit();
                verify(mockPreparedStatement).close();
            } finally {
                Thread.interrupted();
            }
        }

        @Test
        void blobToStringKeepsAnUndeclaredCheckedReadFailurePrimaryAndStillFrees() throws Exception {
            final TimeoutException readFailure = new TimeoutException("read timed out");
            final SQLException freeFailure = new SQLException("free failed");
            when(mockBlob.length()).thenReturn(3L);
            doAnswer(invocation -> {
                throw readFailure;
            }).when(mockBlob).getBytes(anyLong(), anyInt());
            doThrow(freeFailure).when(mockBlob).free();

            final Exception thrown = assertThrows(Exception.class, () -> JdbcUtil.blobToString(mockBlob));

            assertSame(readFailure, thrown);
            assertArrayEquals(new Throwable[] { freeFailure }, thrown.getSuppressed());
            verify(mockBlob).free();
        }

        @Test
        void clobToStringKeepsAnUndeclaredCheckedReadFailurePrimaryAndStillFrees() throws Exception {
            final TimeoutException readFailure = new TimeoutException("read timed out");
            final SQLException freeFailure = new SQLException("free failed");
            when(mockClob.length()).thenReturn(3L);
            doAnswer(invocation -> {
                throw readFailure;
            }).when(mockClob).getSubString(anyLong(), anyInt());
            doThrow(freeFailure).when(mockClob).free();

            final Exception thrown = assertThrows(Exception.class, () -> JdbcUtil.clobToString(mockClob));

            assertSame(readFailure, thrown);
            assertArrayEquals(new Throwable[] { freeFailure }, thrown.getSuppressed());
            verify(mockClob).free();
        }

        @ParameterizedTest(name = "blob={0}")
        @ValueSource(booleans = { true, false })
        void writeLobToFileKeepsAnUndeclaredCheckedStreamFailurePrimaryAndStillFrees(final boolean binary, @TempDir final Path directory) throws Exception {
            final TimeoutException streamFailure = new TimeoutException("stream unavailable");
            final SQLException freeFailure = new SQLException("free failed");
            final File output = directory.resolve("lob.out").toFile();

            if (binary) {
                doAnswer(invocation -> {
                    throw streamFailure;
                }).when(mockBlob).getBinaryStream();
                doThrow(freeFailure).when(mockBlob).free();
            } else {
                doAnswer(invocation -> {
                    throw streamFailure;
                }).when(mockClob).getCharacterStream();
                doThrow(freeFailure).when(mockClob).free();
            }

            final Exception thrown = assertThrows(Exception.class, () -> {
                if (binary) {
                    JdbcUtil.writeBlobToFile(mockBlob, output);
                } else {
                    JdbcUtil.writeClobToFile(mockClob, output);
                }
            });

            assertSame(streamFailure, thrown);
            assertArrayEquals(new Throwable[] { freeFailure }, thrown.getSuppressed());

            if (binary) {
                verify(mockBlob).free();
            } else {
                verify(mockClob).free();
            }
        }

        @ParameterizedTest(name = "blob={0}")
        @ValueSource(booleans = { true, false })
        void interruptedLobFreeAfterAReadFailureIsSuppressedAndResetsTheInterruptFlag(final boolean binary) throws Exception {
            final SQLException readFailure = new SQLException("read failed");
            final InterruptedException freeFailure = new InterruptedException("free interrupted");

            if (binary) {
                when(mockBlob.length()).thenThrow(readFailure);
                doAnswer(invocation -> {
                    throw freeFailure;
                }).when(mockBlob).free();
            } else {
                when(mockClob.length()).thenThrow(readFailure);
                doAnswer(invocation -> {
                    throw freeFailure;
                }).when(mockClob).free();
            }

            try {
                final SQLException thrown = assertThrows(SQLException.class, () -> {
                    if (binary) {
                        JdbcUtil.blobToString(mockBlob);
                    } else {
                        JdbcUtil.clobToString(mockClob);
                    }
                });

                assertSame(readFailure, thrown);
                assertArrayEquals(new Throwable[] { freeFailure }, thrown.getSuppressed());
                assertTrue(Thread.currentThread().isInterrupted(), "a suppressed InterruptedException of free() must re-set the interrupt flag");
            } finally {
                Thread.interrupted();
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "product", "savepoint", "query", "free", "release", "ddl" })
        void bestEffortMetadataOperationsKeepWrappedInterrupts(final String operation) throws SQLException {
            final UncheckedInterruptedException interruption = new UncheckedInterruptedException(new InterruptedException(operation));
            final Savepoint savepoint = postgreSqlInTransaction(mockStatement);
            when(mockStatement.executeQuery("SELECT current_schemas(true)")).thenReturn(mockResultSet);

            switch (operation) {
                case "product" -> {
                    when(mockDatabaseMetaData.getDatabaseProductName()).thenThrow(interruption);
                    assertTrue(JdbcUtil.tableExists(mockConnection, "users"));
                    verify(mockConnection).releaseSavepoint(savepoint);
                }
                case "ddl" -> {
                    when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL").thenThrow(interruption);
                    when(mockPreparedStatement.execute()).thenThrow(new SQLException("missing table", "42P01")).thenReturn(false);
                    assertTrue(JdbcUtil.createTableIfNotExists(mockConnection, "users", "CREATE TABLE users (id INT)"));
                    verify(mockConnection, times(2)).releaseSavepoint(savepoint);
                }
                case "savepoint" -> {
                    when(mockConnection.setSavepoint()).thenThrow(interruption);
                    assertTrue(JdbcUtil.tableExists(mockConnection, "users"));
                }
                case "query" -> {
                    when(mockStatement.executeQuery("SELECT current_schemas(true)")).thenThrow(interruption);
                    assertFalse(JdbcUtil.tableExists(mockConnection, "\"Some Table\""));
                    verify(mockConnection).rollback(savepoint);
                }
                case "free" -> {
                    final java.sql.Array array = mock(java.sql.Array.class);
                    when(mockResultSet.next()).thenReturn(true, false);
                    when(mockResultSet.getArray(1)).thenReturn(array);
                    doThrow(interruption).when(array).free();
                    assertFalse(JdbcUtil.tableExists(mockConnection, "\"Some Table\""));
                    verify(array).free();
                }
                case "release" -> {
                    doThrow(interruption).when(mockConnection).releaseSavepoint(savepoint);
                    assertTrue(JdbcUtil.tableExists(mockConnection, "users"));
                }
                default -> throw new AssertionError(operation);
            }
            assertTrue(Thread.currentThread().isInterrupted());
        }

        @Test
        void unknownDriverCapabilityRetainsInterruptAndUsesKeepCurrentResult() throws SQLException {
            when(mockStatement.getConnection()).thenReturn(mockConnection);
            when(mockDatabaseMetaData.supportsMultipleOpenResults()).thenThrow(new UncheckedInterruptedException(new InterruptedException()));
            when(mockStatement.getResultSet()).thenReturn(mockResultSet);
            when(mockStatement.getUpdateCount()).thenReturn(-1);

            final var results = JdbcUtil.iterateAllResultSets(mockStatement, true);
            try (ResultSet current = results.next()) {
                assertFalse(results.hasNext());
                verify(mockStatement).getMoreResults(Statement.KEEP_CURRENT_RESULT);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                results.closeResource();
            }
        }

        @Test
        void inspectingSpringProxiesKeepsAnInterruptedLookupVisible() {
            final var proxy = mock(org.springframework.jdbc.datasource.ConnectionProxy.class);
            final var source = new org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy(mockDataSource);
            when(proxy.getTargetConnection()).thenThrow(new UncheckedInterruptedException(new InterruptedException()));
            JdbcUtil.detachAbortedSpringConnection(proxy, source);
            assertTrue(Thread.currentThread().isInterrupted());
        }

        @Test
        void dateConversionFallbackHandlesDisconnectedCursorsAndPreservesAnInterrupt() throws SQLException {
            when(mockStatement.getConnection()).thenThrow(new SQLException("unavailable"));
            assertTrue(JdbcUtil.checkDateType(mockStatement));
            when(mockResultSet.getStatement()).thenThrow(new UncheckedInterruptedException(new InterruptedException()));
            assertTrue(JdbcUtil.checkDateType(mockResultSet));
            assertTrue(Thread.currentThread().isInterrupted());
        }

        @Test
        void searchPathQueryErrorRollsBackToTheProbeSavepoint() throws Exception {
            final LinkageError queryFailure = new LinkageError("driver class unavailable");
            final Statement searchPathStatement = mock(Statement.class);
            final Savepoint savepoint = postgreSqlInTransaction(searchPathStatement);
            when(searchPathStatement.executeQuery("SELECT current_schemas(true)")).thenThrow(queryFailure);

            assertSame(queryFailure, assertThrows(LinkageError.class, () -> JdbcUtil.tableExists(mockConnection, "\"Some Table\"")));

            verify(mockConnection).rollback(savepoint);
            verify(mockConnection).releaseSavepoint(savepoint);
            verify(searchPathStatement).close();
        }

        @Test
        void searchPathArrayUndeclaredCheckedFailureRollsBackToTheProbeSavepoint() throws Exception {
            final TimeoutException readFailure = new TimeoutException("array read timed out");
            final SQLException rollbackFailure = new SQLException("rollback failed");
            final Statement searchPathStatement = mock(Statement.class);
            final ResultSet searchPathRows = mock(ResultSet.class);
            final Savepoint savepoint = postgreSqlInTransaction(searchPathStatement);
            when(searchPathStatement.executeQuery("SELECT current_schemas(true)")).thenReturn(searchPathRows);
            when(searchPathRows.next()).thenReturn(true, false);
            doAnswer(invocation -> {
                throw readFailure;
            }).when(searchPathRows).getArray(1);
            doThrow(rollbackFailure).when(mockConnection).rollback(savepoint);

            final Exception thrown = assertThrows(Exception.class, () -> JdbcUtil.getColumnNames(mockConnection, "\"Some Table\""));

            assertSame(readFailure, thrown);
            assertArrayEquals(new Throwable[] { rollbackFailure }, thrown.getSuppressed());
            verify(mockConnection).rollback(savepoint);
            verify(mockConnection).releaseSavepoint(savepoint);
            verify(searchPathRows).close();
        }

        private Savepoint postgreSqlInTransaction(final Statement searchPathStatement) throws SQLException {
            when(mockConnection.getSchema()).thenReturn("current");
            when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
            when(mockConnection.getAutoCommit()).thenReturn(false);
            final Savepoint savepoint = mock(Savepoint.class);
            when(mockConnection.setSavepoint()).thenReturn(savepoint);
            when(mockConnection.createStatement()).thenReturn(searchPathStatement);
            return savepoint;
        }
    }

    @Test
    void escapeMetadataPattern_escapesBackslashWhenProductNameIsNull() throws SQLException {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final ResultSet tables = mock(ResultSet.class);
        when(conn.getMetaData()).thenReturn(meta);
        when(conn.getSchema()).thenReturn("PUBLIC");
        when(meta.getSearchStringEscape()).thenReturn("\\");
        when(meta.getDatabaseProductName()).thenReturn(null);
        when(meta.getTables(any(), any(), any(), any())).thenReturn(tables);
        when(tables.next()).thenReturn(true, false);
        when(tables.getString("TABLE_NAME")).thenReturn("a\\b");

        assertTrue(JdbcUtil.tableExists(conn, "\"a\\b\""));
        verify(meta).getTables(null, "PUBLIC", "a\\\\b", null);
    }

    @Test
    void parseH2SchemaSearchPath_handlesExactPrefixAndNonWhitespaceSuffix() {
        assertTrue(JdbcUtil.parseH2SchemaSearchPath("SET SCHEMA_SEARCH_PATH").isEmpty());
        assertTrue(JdbcUtil.parseH2SchemaSearchPath("SET SCHEMA_SEARCH_PATH_EXTRA PUBLIC").isEmpty());
        assertEquals(List.of("PUBLIC"), JdbcUtil.parseH2SchemaSearchPath("SET SCHEMA_SEARCH_PATH PUBLIC"));
    }

    @Test
    void tableExists_verifiesExactCatalogEvenWhenSchemaAndTableAreNotCaseSensitive() throws SQLException {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final ResultSet tables = mock(ResultSet.class);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("MySQL");
        when(meta.getSearchStringEscape()).thenReturn("\\");
        when(meta.getTables("MYCAT", "PUBLIC", "USERS", null)).thenReturn(tables);
        when(tables.next()).thenReturn(true, true, false);
        when(tables.getString("TABLE_CAT")).thenReturn("OTHERCAT", "MYCAT");

        assertTrue(JdbcUtil.tableExists(conn, "\"MYCAT\".PUBLIC.USERS"));
        verify(tables, times(2)).getString("TABLE_CAT");
    }

    @Test
    void tableExists_withQuotingEnabledValidatesSafeAndUnsafeProbeIdentifiers() throws SQLException {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final ResultSet empty = mock(ResultSet.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        when(conn.getMetaData()).thenReturn(meta);
        when(conn.getSchema()).thenReturn("PUBLIC");
        when(meta.getDatabaseProductName()).thenReturn("H2");
        when(meta.storesUpperCaseIdentifiers()).thenReturn(true);
        when(meta.getIdentifierQuoteString()).thenReturn("\"");
        when(meta.getSearchStringEscape()).thenReturn("\\");
        when(meta.getTables(any(), any(), any(), any())).thenReturn(empty);
        when(empty.next()).thenReturn(false);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.execute()).thenReturn(false);

        try (MockedStatic<SqlIdentifierUtil> policy = mockStatic(SqlIdentifierUtil.class, Mockito.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);

            // Safe unquoted identifier containing letters, digits, '_' and '$' uses the SQL probe.
            assertTrue(JdbcUtil.tableExists(conn, "my_table$1"));
            verify(conn).prepareStatement("SELECT 1 FROM \"MY_TABLE$1\" WHERE 1 > 2");

            // Unsafe unquoted identifier containing '-' cannot be quoted for a probe, skipping prepareStatement.
            assertFalse(JdbcUtil.tableExists(conn, "my-table"));
            verify(conn, times(1)).prepareStatement(anyString());
        }
    }

    @Test
    void toQualifiedSqlIdentifierAndDropTableIfExists_coverNullMetadataLowerCaseAndAllQuotedParts() throws SQLException {
        final Connection nullMetaConn = mock(Connection.class);
        when(nullMetaConn.getMetaData()).thenReturn(null);
        assertEquals("users", JdbcUtil.toQualifiedSqlIdentifier(nullMetaConn, "users", "tableName"));
        assertThrows(UncheckedSQLException.class, () -> JdbcUtil.dropTableIfExists(nullMetaConn, "users"));

        final Connection lowerConn = mock(Connection.class);
        final DatabaseMetaData lowerMeta = mock(DatabaseMetaData.class);
        when(lowerConn.getMetaData()).thenReturn(lowerMeta);
        when(lowerMeta.storesLowerCaseIdentifiers()).thenReturn(true);
        when(lowerMeta.storesUpperCaseIdentifiers()).thenReturn(false);
        when(lowerMeta.getIdentifierQuoteString()).thenReturn(null);
        assertEquals("users", JdbcUtil.toQualifiedSqlIdentifier(lowerConn, "USERS", "tableName"));

        try (MockedStatic<SqlIdentifierUtil> policy = mockStatic(SqlIdentifierUtil.class, Mockito.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);

            // Null quote string with quoting enabled normalizes to null.
            assertEquals("users", JdbcUtil.toQualifiedSqlIdentifier(lowerConn, "USERS", "tableName"));

            // All parts explicitly quoted skips storage-case lookup in both toQualifiedSqlIdentifier and dropTableIfExists.
            when(lowerMeta.getIdentifierQuoteString()).thenReturn("\"");
            assertEquals("\"Users\"", JdbcUtil.toQualifiedSqlIdentifier(lowerConn, "\"Users\"", "tableName"));

            final ResultSet empty = mock(ResultSet.class);
            when(lowerConn.getSchema()).thenReturn("public");
            when(lowerMeta.getDatabaseProductName()).thenReturn("MySQL");
            when(lowerMeta.getSearchStringEscape()).thenReturn("\\");
            when(lowerMeta.getTables(any(), any(), any(), any())).thenReturn(empty);
            when(empty.next()).thenReturn(false);
            assertFalse(JdbcUtil.dropTableIfExists(lowerConn, "\"Users\""));
        }
    }
}
