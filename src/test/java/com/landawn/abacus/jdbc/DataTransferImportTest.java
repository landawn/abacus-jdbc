package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.AbstractCollection;
import java.util.AbstractList;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.RowDataset;
import com.landawn.abacus.util.Throwables;

class DataTransferImportTest extends DataTransferUtilTestSupport {

    @SuppressWarnings("deprecation")
    @ParameterizedTest
    @CsvSource({ "0, 1", "1, 0", "1, 2", "2, 1", "2, 3", "3, 2" })
    void changingProjectionSizeCannotAddAnUnrequestedColumnOrDropAParameter(final int initialSize, final int actualSize) {
        final var names = new AbstractCollection<String>() {
            @Override
            public int size() {
                return initialSize;
            }

            @Override
            public Iterator<String> iterator() {
                // Simulate a change between reading the size and acquiring the iterator.
                return List.of("requested", "another", "last").subList(0, actualSize).iterator();
            }
        };
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("unrequested", "requested", "another", "last"));
        when(mockDataset.size()).thenReturn(1);

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(mockDataset, names, mockPreparedStatement));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importFrom(mockDataset).columns(names));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsvFrom(mockResultSet).columns(names));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.exportCsv(mockResultSet, names, new StringWriter()));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(mockConnection, "source_rows").columns(names));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(mockDataSource, "source_rows").columns(names));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(mockConnection, mockConnection, "source_rows", "archive_rows", names));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(mockDataSource, mockDataSource, "source_rows", "archive_rows", names));
        verifyNoInteractions(mockDataSource, mockConnection, mockPreparedStatement, mockResultSet);
    }

    @Test
    void projectionSkipsAnUnnamedColumnWithoutShiftingTheSelectedValue() throws SQLException {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of(null, "note"));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(0, 1)).thenReturn("selected");

        assertEquals(1, DataTransferUtil.importFrom(mockDataset).columns(List.of("note")).to(mockPreparedStatement));
        verify(mockPreparedStatement).setString(1, "selected");
        verify(mockDataset, never()).get(0, 0);
    }

    @Test
    void repeatedColumnsReadEachCellOnceEvenIfAnEarlierSetterChangesTheCell() throws SQLException {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("value", "other"));
        when(mockDataset.size()).thenReturn(2);
        final String[] values = { "first", "second" };
        when(mockDataset.get(anyInt(), eq(0))).thenAnswer(call -> values[call.getArgument(0, Integer.class)]);
        when(mockDataset.get(anyInt(), eq(1))).thenReturn(3);
        Mockito.doAnswer(call -> {
            values[0] = "changed";
            return null;
        }).when(mockPreparedStatement).setString(1, "first");

        assertEquals(2, DataTransferUtil.importFrom(mockDataset).columns(List.of("value", "other", "value")).batchSize(1).to(mockPreparedStatement));
        verify(mockPreparedStatement).setString(3, "first");
        verify(mockPreparedStatement).setString(3, "second");
        verify(mockDataset).get(0, 0);
        verify(mockDataset).get(1, 0);
    }

    @Test
    void repeatedColumnsCaptureTheReaderInsideAMutableHolder() throws Exception {
        final Holder<Reader> holder = Holder.of(new StringReader("a"));
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("payload", "other"));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(0, 0)).thenReturn(holder);
        when(mockDataset.get(0, 1)).thenAnswer(call -> {
            holder.setValue(new StringReader("b"));
            return 3;
        });

        assertEquals(1, DataTransferUtil.importData(mockDataset, List.of("payload", "other", "payload"), mockPreparedStatement));
        final ArgumentCaptor<Reader> readers = ArgumentCaptor.forClass(Reader.class);
        verify(mockPreparedStatement, times(2)).setCharacterStream(anyInt(), readers.capture());
        assertEquals('a', readers.getAllValues().getFirst().read());
        assertEquals('a', readers.getAllValues().getLast().read());
        assertEquals('b', holder.value().read());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void typeOverridesAreCapturedBeforeReadingDatasetMetadata(final boolean multiple) throws SQLException {
        final Map<String, Type<?>> types = new LinkedHashMap<>();
        types.put("label", Type.of(String.class));
        if (multiple) {
            types.put("other", Type.of(String.class));
        }
        when(mockDataset.columnNames()).thenAnswer(call -> {
            types.clear();
            return ImmutableList.of("label", "other");
        });
        when(mockDataset.size()).thenReturn(1);

        assertEquals(1, DataTransferUtil.importData(mockDataset, mockPreparedStatement, types));
        verify(mockPreparedStatement).setString(1, null);
        if (multiple) {
            verify(mockPreparedStatement).setString(2, null);
        }
    }

    @Test
    void selectedColumnsAreCapturedBeforeReadingDatasetMetadata() throws SQLException {
        final List<String> names = new ArrayList<>(List.of("other", "label"));
        when(mockDataset.columnNames()).thenAnswer(call -> {
            names.clear();
            return ImmutableList.of("label", "other");
        });
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(0, 0)).thenReturn("name");
        when(mockDataset.get(0, 1)).thenReturn("code");

        assertEquals(1, DataTransferUtil.importData(mockDataset, names, mockPreparedStatement));
        verify(mockPreparedStatement).setString(1, "code");
        verify(mockPreparedStatement).setString(2, "name");
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void repeatedReadersSupplyEveryParameterToAnEagerDriver(final boolean typed) throws Exception {
        // H2 reads the text in the setter. Checking the stored values also catches sharing a
        // cursor between parameters or accidentally replaying the previous row's text.
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
             var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE imported (id INT PRIMARY KEY, a VARCHAR, b VARCHAR)");
            final StringReader first = new StringReader("first");
            final StringReader second = new StringReader("second");
            final Dataset rows = Dataset.rows(List.of("id", "text", "other"), new Object[][] { { 1, first, first }, { 2, second, second } });
            final var transfer = DataTransferUtil.importFrom(rows).batchSize(2);
            if (typed) {
                transfer.columnTypes(Map.of("text", Type.of(Reader.class), "other", Type.of(Object.class)));
            } else {
                transfer.columns(List.of("id", "text", "text"));
            }

            assertEquals(2, transfer.to(connection, "INSERT INTO imported VALUES (?, ?, ?)"));
            try (ResultSet result = sql.executeQuery("SELECT a, b FROM imported ORDER BY id")) {
                for (final String expected : List.of("first", "second")) {
                    assertTrue(result.next());
                    assertEquals(expected, result.getString(1));
                    assertEquals(expected, result.getString(2));
                }
                assertFalse(result.next());
            }
        }
    }

    // The importData Javadoc builds the insert SQL with Dsl.PSC from the dataset's column names.
    @Tag("integration")
    @Test
    void importData_insertSqlGeneratedFromDatasetColumnNames_importsEveryColumn() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:")) {
            JdbcUtil.executeUpdate(connection, "CREATE TABLE users (first_name VARCHAR(20), age INT)");
            final Dataset dataset = Dataset.rows(List.of("firstName", "age"), new Object[][] { { "John", 25 }, { "Jane", 30 } });
            final List<String> columnNameList = new ArrayList<>(dataset.columnNames());
            final String sql = Dsl.PSC.insert(columnNameList).into("users").build().query();

            assertEquals(2, DataTransferUtil.importData(dataset, connection, sql));
            assertEquals(List.of("John", "Jane"), JdbcUtil.prepareQuery(connection, "SELECT first_name FROM users ORDER BY age").list(String.class));
        }
    }

    @Test
    void importData_repeatedStreams_replayWithinEachRowAndResetAcrossBatches() throws Exception {
        final byte[] bytes = { 2, 3, 5 };
        final InputStream shared = new ByteArrayInputStream(bytes);
        final InputStream single = new ByteArrayInputStream(bytes);
        final Dataset rows = Dataset.rows(List.of("first", "id", "second"), new Object[][] { { shared, 1, shared }, { single, 2, null } });

        assertEquals(2, DataTransferUtil.importFrom(rows).batchSize(1).to(mockPreparedStatement));
        final ArgumentCaptor<InputStream> inputs = ArgumentCaptor.forClass(InputStream.class);
        verify(mockPreparedStatement, times(3)).setBinaryStream(anyInt(), inputs.capture());
        final List<InputStream> bound = inputs.getAllValues();
        assertNotSame(bound.get(0), bound.get(1));
        assertSame(single, bound.get(2));
        for (final InputStream stream : bound) {
            assertArrayEquals(bytes, stream.readAllBytes());
        }
        verify(mockPreparedStatement).setInt(2, 1);
        verify(mockPreparedStatement).setInt(2, 2);
        verify(mockPreparedStatement).setObject(3, null);
        verify(mockPreparedStatement, times(2)).executeBatch();
        verify(mockPreparedStatement, never()).close();
    }

    @Test
    void importData_replayFails_clearsPendingBatchAndLeavesBorrowedResourcesOpen() throws Exception {
        final IOException failure = new IOException("cannot buffer the input");
        final InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw failure;
            }

            @Override
            public void close() {
                throw new AssertionError("the input belongs to the caller");
            }
        };
        final Dataset rows = Dataset.rows(List.of("payload"), new Object[][] { { "first" }, { broken } });

        final SQLException thrown = assertThrows(SQLException.class,
                () -> DataTransferUtil.importData(rows, List.of("payload", "payload"), mockPreparedStatement));
        assertSame(failure, thrown.getCause());
        assertEquals(0, thrown.getSuppressed().length);
        verify(mockPreparedStatement).addBatch();
        verify(mockPreparedStatement).clearBatch();
        verify(mockPreparedStatement, never()).executeBatch();
        verify(mockPreparedStatement, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void importDataset_typeOverridesMatchExactColumnNamesEvenWithACaseInsensitiveMap(final boolean multipleOverrides) throws SQLException {
        final Dataset rows = Dataset.rows(List.of("id", "ID", "label"), new Object[][] { { 7L, "external", "seven" } });
        final Map<String, Type<?>> types = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        types.put("id", Type.of(Long.class));
        if (multipleOverrides) {
            types.put("label", Type.of(String.class));
        }

        // The type for "id" cannot bind the text in the distinct "ID" column.
        assertEquals(1, DataTransferUtil.importData(rows, mockPreparedStatement, types));
        verify(mockPreparedStatement).setLong(1, 7L);
        verify(mockPreparedStatement).setString(2, "external");
        verify(mockPreparedStatement).setString(3, "seven");
        verify(mockPreparedStatement).executeBatch();
    }

    @Test
    void importDataset_resolvesTypedNullByNameBeforePreparingStatement() throws SQLException {
        final Dataset rows = Dataset.rows(List.of("label"), new Object[][] { { null } });
        final Map<String, Type<?>> types = new IdentityHashMap<>();
        types.put(new String("label"), Type.of(String.class));
        final String insert = "INSERT INTO items(label) VALUES (?)";
        when(mockConnection.prepareStatement(insert)).thenAnswer(invocation -> {
            types.clear();
            return mockPreparedStatement;
        });

        assertEquals(1, DataTransferUtil.importData(rows, mockConnection, insert, types));
        verify(mockPreparedStatement).setString(1, null);
        verify(mockPreparedStatement, never()).setObject(1, null);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void importDataset_rejectsAmbiguousOverridesBeforePreparingStatement(final boolean builder) {
        final Dataset rows = Dataset.rows(List.of("label"), new Object[][] { { null } });
        final Map<String, Type<?>> types = new IdentityHashMap<>();
        types.put(new String("label"), Type.of(String.class));
        types.put(new String("label"), Type.of(Long.class));
        final String sql = "INSERT INTO items(label) VALUES (?)";

        if (builder) {
            assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importFrom(rows).columnTypes(types).to(mockConnection, sql));
        } else {
            assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(rows, mockConnection, sql, types));
        }

        verifyNoInteractions(mockConnection, mockPreparedStatement);
    }

    @ParameterizedTest
    @ValueSource(strings = { "filter", "setter", "batch" })
    void datasetBuilder_preparingStatementCannotChangeValidatedImport(final String change) throws SQLException {
        final Dataset rows = Dataset.rows(List.of("id", "label"), new Object[][] { { 1, "one" }, { 2, "two" } });
        final var builder = DataTransferUtil.importFrom(rows).columns(List.of("id")).batchSize(1);
        final String sql = "INSERT INTO items(id) VALUES (?)";
        when(mockConnection.prepareStatement(sql)).thenAnswer(invocation -> {
            switch (change) {
                case "filter" -> builder.filter(row -> false);
                case "setter" -> builder.parameterSetter((q, row) -> q.setInt(1, 42));
                case "batch" -> builder.batchSize(2);
                default -> throw new AssertionError(change);
            }
            return mockPreparedStatement;
        });

        assertEquals(2, builder.to(mockConnection, sql));
        verify(mockPreparedStatement).setInt(1, 1);
        verify(mockPreparedStatement).setInt(1, 2);
        verify(mockPreparedStatement, times(2)).executeBatch();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void rowBuilder_borrowingConnectionCannotChangeValidatedImport(final boolean csv) throws SQLException {
        final DataTransferUtil.RowImportBuilder<?> builder = csv
                ? DataTransferUtil.importCsvFrom(new StringReader("id\n1\n2\n")).parameterSetter((q, row) -> q.setInt(1, Integer.parseInt(row[0])))
                : DataTransferUtil.importFrom(List.of(1, 2).iterator()).parameterSetter((q, id) -> q.setInt(1, id));
        builder.batchSize(1);
        when(mockDataSource.getConnection()).thenAnswer(invocation -> {
            builder.filter(row -> false).batchSize(2);
            return mockConnection;
        });

        assertEquals(2L, builder.to(mockDataSource, "INSERT INTO items(id) VALUES (?)"));
        verify(mockPreparedStatement).setInt(1, 1);
        verify(mockPreparedStatement).setInt(1, 2);
        verify(mockPreparedStatement, times(2)).executeBatch();
        verify(mockConnection).close();
    }

    @Test
    void importDataset_validatesEveryColumnTypeBeforeBindingTheFirstRow() throws SQLException {
        final Dataset rows = Dataset.rows(List.of("id", "label"), new Object[][] { { 2, "two" } });
        final Map<String, Type<?>> types = new LinkedHashMap<>();
        types.put("id", Type.of(Integer.class));
        types.put("label", null);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importData(rows, mockPreparedStatement, types));
        assertTrue(failure.getMessage().contains("label"));
        verifyNoInteractions(mockPreparedStatement);

        types.put("label", Type.of(String.class));
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });
        assertEquals(1, DataTransferUtil.importData(rows, mockPreparedStatement, types));
        verify(mockPreparedStatement).setInt(1, 2);
        verify(mockPreparedStatement).setString(2, "two");
        verify(mockPreparedStatement, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void datasetBuilder_reordersColumnsAndReleasesOnlyBorrowedConnections(final boolean borrow) throws SQLException {
        final Dataset rows = Dataset.rows(List.of("id", "label"), new Object[][] { { 2, "two" } });
        final String sql = "INSERT INTO items(label, id) VALUES (?, ?)";
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });
        final var builder = DataTransferUtil.importFrom(rows).columns(List.of("label", "id")).batchSize(1).batchInterval(Duration.ZERO);

        assertEquals(1, borrow ? builder.to(mockDataSource, sql) : builder.to(mockConnection, sql));
        verify(mockPreparedStatement).setString(1, "two");
        verify(mockPreparedStatement).setInt(2, 2);
        verify(mockPreparedStatement).close();
        verify(mockConnection, times(borrow ? 1 : 0)).close();
    }

    @Test
    void rowBuilder_skipsRejectedRowsBeforeInvokingTheParameterSetter() throws SQLException {
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
        final var builder = DataTransferUtil.importFrom(List.of(1, 2, 3, 4).iterator());
        assertThrows(IllegalArgumentException.class, () -> builder.filter(null));

        assertEquals(2L,
                builder.filter(value -> value % 2 == 0).batchSize(2).parameterSetter((query, value) -> query.setInt(1, value)).to(mockPreparedStatement));
        verify(mockPreparedStatement).setInt(1, 2);
        verify(mockPreparedStatement).setInt(1, 4);
        verify(mockPreparedStatement, times(2)).setInt(eq(1), anyInt());
        verify(mockPreparedStatement).executeBatch();
        verify(mockPreparedStatement, never()).close();
    }

    @Test
    public void testSelectedColumnsAreValidatedBeforeLaterImportArguments() {
        final Dataset dataset = Dataset.rows(List.of("id"), new Object[][] { { 1 } });
        final Connection unusedConnection = mock(Connection.class);
        final PreparedStatement unusedStatement = mock(PreparedStatement.class);

        // Scalar/null/range arguments are validated before resolving dataset column names.
        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importData(dataset, List.of("missing"), null, unusedConnection, "INSERT INTO users VALUES (?)", 0, 0));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(dataset, List.of("missing"), null, unusedStatement, 0, 0));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importData(dataset, List.of("missing"), row -> true, unusedConnection, "INSERT INTO users VALUES (?)", 1, 0))
                        .getMessage()
                        .contains("missing"));
        assertTrue(
                assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(dataset, List.of("missing"), row -> true, unusedStatement, 1, 0))
                        .getMessage()
                        .contains("missing"));
        verifyNoInteractions(unusedConnection, unusedStatement);
    }

    // Tests for importData methods with Dataset

    @Test
    public void testImportDataWithDatasetAndDataSource() throws SQLException {
        // Setup
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1", "col2"));
        when(mockDataset.size()).thenReturn(2);
        when(mockDataset.get(anyInt(), anyInt())).thenReturn("value");
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });

        String insertSql = "INSERT INTO test_table (col1, col2) VALUES (?, ?)";

        // Execute
        int result = DataTransferUtil.importData(mockDataset, mockDataSource, insertSql);

        // Verify
        assertEquals(2, result);
        verify(mockDataSource).getConnection();
        verify(mockConnection).prepareStatement(insertSql);
        verify(mockPreparedStatement, times(2)).addBatch();
        verify(mockPreparedStatement).executeBatch();
    }

    @Test
    public void testImportDataWithDatasetAndConnection() throws SQLException {
        // Setup
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1", "col2"));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(anyInt(), anyInt())).thenReturn("value");
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        String insertSql = "INSERT INTO test_table (col1, col2) VALUES (?, ?)";

        // Execute
        int result = DataTransferUtil.importData(mockDataset, mockConnection, insertSql);

        // Verify
        assertEquals(1, result);
        verify(mockConnection).prepareStatement(insertSql);
        verify(mockPreparedStatement).addBatch();
        verify(mockPreparedStatement).executeBatch();
    }

    @Test
    public void testImportDataWithSelectedColumns() throws SQLException {
        // Setup
        List<String> selectColumnNames = Arrays.asList("col1");
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1", "col2"));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(anyInt(), anyInt())).thenReturn("value");
        when(mockDataset.getColumnIndex("col1")).thenReturn(0);
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        String insertSql = "INSERT INTO test_table (col1) VALUES (?)";

        // Execute
        int result = DataTransferUtil.importData(mockDataset, selectColumnNames, mockConnection, insertSql);

        // Verify
        assertEquals(1, result);
        verify(mockConnection).prepareStatement(insertSql);
    }

    @Test
    public void testImportDataWithBatchSizeAndInterval() throws SQLException {
        // Setup
        List<String> selectColumnNames = Arrays.asList("col1");
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(5);
        when(mockDataset.get(anyInt(), anyInt())).thenReturn("value");
        when(mockDataset.getColumnIndex("col1")).thenReturn(0);
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });

        String insertSql = "INSERT INTO test_table (col1) VALUES (?)";

        // Execute
        int result = DataTransferUtil.importData(mockDataset, selectColumnNames, mockConnection, insertSql, 2, 10);

        // Verify
        assertEquals(5, result);
        verify(mockPreparedStatement, atLeast(2)).executeBatch();
    }

    @Test
    public void testImportDataWithFilter() throws SQLException, Exception {
        // Setup
        List<String> selectColumnNames = Arrays.asList("col1");
        Predicate<Object[]> filter = row -> "valid".equals(row[0]);

        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(3);
        when(mockDataset.get(anyInt(), eq(0))).thenReturn("valid", "invalid", "valid");

        when(mockDataset.getColumnIndex("col1")).thenReturn(0);
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        String insertSql = "INSERT INTO test_table (col1) VALUES (?)";

        // Execute
        int result = DataTransferUtil.importData(mockDataset, selectColumnNames, filter, mockConnection, insertSql, 1, 0);

        // Verify
        assertEquals(2, result); // Only 2 valid rows
        verify(mockPreparedStatement, times(2)).addBatch();
    }

    @Test
    public void testImportDataWithColumnTypeMap() throws SQLException {
        // Setup
        Map<String, Type> columnTypeMap = new HashMap<>();
        columnTypeMap.put("col1", N.typeOf(String.class));

        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(anyInt(), anyInt())).thenReturn("value");
        when(mockDataset.getColumnIndex("col1")).thenReturn(0);
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        String insertSql = "INSERT INTO test_table (col1) VALUES (?)";

        // Execute
        int result = DataTransferUtil.importData(mockDataset, mockConnection, insertSql, columnTypeMap);

        // Verify
        assertEquals(1, result);
        verify(mockConnection).prepareStatement(insertSql);
    }

    @Test
    public void testImportDataWithCustomStmtSetter() throws SQLException {
        // Setup
        Throwables.BiConsumer<PreparedQuery, Object[], SQLException> stmtSetter = (stmt, row) -> stmt.setString(1, (String) row[0]);

        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(anyInt(), eq(0))).thenReturn("value");
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        String insertSql = "INSERT INTO test_table (col1) VALUES (?)";

        // Execute
        int result = DataTransferUtil.importData(mockDataset, mockConnection, insertSql, stmtSetter);

        // Verify
        assertEquals(1, result);
        verify(mockPreparedStatement).setString(1, "value");
    }

    @Test
    public void testImportDataWithDatasetAndPreparedStatement() throws SQLException {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(anyInt(), eq(0))).thenReturn("value");
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        final int result = DataTransferUtil.importData(mockDataset, mockPreparedStatement);

        assertEquals(1, result);
        verify(mockPreparedStatement).addBatch();
        verify(mockPreparedStatement).executeBatch();
    }

    @Test
    public void testImportDataWithSelectedColumnsAndPreparedStatementBatchConfig() throws SQLException {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(2);
        when(mockDataset.get(anyInt(), eq(0))).thenReturn("first", "second");
        when(mockDataset.getColumnIndex("col1")).thenReturn(0);
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 }, new int[] { 1 });

        final int result = DataTransferUtil.importData(mockDataset, List.of("col1"), mockPreparedStatement, 1, 0);

        assertEquals(2, result);
        verify(mockPreparedStatement, times(2)).addBatch();
        verify(mockPreparedStatement, times(2)).executeBatch();
    }

    // Tests for importData methods with Iterator

    @Test
    public void testImportDataFromIteratorWithDataSource() throws SQLException {
        // Setup
        Iterator<String> iter = Arrays.asList("val1", "val2").iterator();
        Throwables.BiConsumer<PreparedQuery, String, SQLException> stmtSetter = (stmt, val) -> stmt.setString(1, val);
        String insertSql = "INSERT INTO test_table (col1) VALUES (?)";

        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        // Execute
        long result = DataTransferUtil.importData(iter, mockDataSource, insertSql, stmtSetter);

        // Verify
        assertEquals(2, result);
        verify(mockDataSource).getConnection();
    }

    @Test
    public void testImportDataFromIteratorWithConnection() throws SQLException {
        // Setup
        Iterator<Integer> iter = Arrays.asList(1, 2, 3, 4, 5).iterator();
        Throwables.BiConsumer<PreparedQuery, Integer, SQLException> stmtSetter = (stmt, val) -> stmt.setInt(1, val);
        String insertSql = "INSERT INTO test_table (num) VALUES (?)";

        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        // Execute
        long result = DataTransferUtil.importData(iter, mockConnection, insertSql, 3, 10, stmtSetter);

        // Verify
        assertEquals(5, result);
        verify(mockPreparedStatement, times(2)).executeBatch(); // 5 rows with batch size 3
    }

    // importData(Dataset, PreparedStatement, Map) - delegates to batch version (line 700-701)
    @Test
    public void testImportDataWithDatasetPreparedStatementAndTypeMap() throws SQLException {
        Map<String, Type> columnTypeMap = new HashMap<>();
        columnTypeMap.put("col1", N.typeOf(String.class));

        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(anyInt(), eq(0))).thenReturn("value");
        when(mockDataset.getColumnIndex("col1")).thenReturn(0);
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        int result = DataTransferUtil.importData(mockDataset, mockPreparedStatement, columnTypeMap);

        assertEquals(1, result);
        verify(mockPreparedStatement).addBatch();
        verify(mockPreparedStatement).executeBatch();
    }

    // importData with columnTypeMap that doesn't include all dataset columns → unmapped columns bound by runtime type
    @Test
    public void testImportDataWithColumnTypeMap_DefaultsToObjectType() throws SQLException {
        Map<String, Type> columnTypeMap = new HashMap<>();
        columnTypeMap.put("col1", N.typeOf(String.class));
        // Dataset has col1 AND col2; columnTypeMap only has col1 → col2 is bound by its runtime type
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1", "col2"));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(anyInt(), eq(0))).thenReturn("value1"); // col1 value
        when(mockDataset.get(anyInt(), eq(1))).thenReturn(42); // col2 value (bound by runtime type)
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        int result = DataTransferUtil.importData(mockDataset, mockPreparedStatement, columnTypeMap);
        assertEquals(1, result);
    }

    /**
     * Regression test for the loop-condition bug in
     * {@code importData(Dataset, Predicate, PreparedStatement, int, long, BiConsumer)}.
     *
     * <p>Before the fix the loop condition was {@code result < size && i < size}.
     * Because {@code result} counts only accepted rows, the {@code result < size} guard
     * could never fire (result &lt;= i always), but it was semantically wrong: if future
     * refactoring made {@code result} skip ahead the guard would terminate the scan early,
     * causing rows at the end of the dataset to be silently skipped.  The fix removes the
     * redundant {@code result < size} clause so the loop always visits every row.</p>
     *
     * <p>This test verifies that when a filter rejects some rows in a dataset all rows
     * are still examined (every row index is read) and only the accepted rows
     * are batched.</p>
     */
    @Test
    public void testImportDataWithFilterAndStmtSetterExaminesAllRows() throws SQLException, Exception {
        // Setup: 4-row single-column dataset; filter accepts rows whose value equals "keep"
        // row 0 -> "keep" (accepted), row 1 -> "skip", row 2 -> "skip", row 3 -> "keep" (accepted)
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(4);
        // get(row, 0) is called once per iteration (column index 0 in the inner loop)
        when(mockDataset.get(anyInt(), eq(0))).thenReturn("keep", "skip", "skip", "keep");
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 }, new int[] { 1 });

        Throwables.BiConsumer<PreparedQuery, Object[], SQLException> stmtSetter = (pq, row) -> pq.setString(1, (String) row[0]);
        Predicate<Object[]> filter = row -> "keep".equals(row[0]);

        // Execute: batchSize=1 so executeBatch is called after every accepted row
        int result = DataTransferUtil.importData(mockDataset, filter, mockPreparedStatement, 1, 0L, stmtSetter);

        // Verify: exactly 2 rows accepted
        assertEquals(2, result);
        // addBatch must be called exactly twice (once per accepted row)
        verify(mockPreparedStatement, times(2)).addBatch();
        // every row index (0, 1, 2, 3) must be read — proves all rows were examined
        verify(mockDataset).get(0, 0);
        verify(mockDataset).get(1, 0);
        verify(mockDataset).get(2, 0);
        verify(mockDataset).get(3, 0);
        // rows are read by index, so the caller's Dataset cursor is never moved
        verify(mockDataset, never()).moveToRow(anyInt());
    }

    // importData(Dataset, PreparedStatement, stmtSetter) delegating overload (DataTransferUtil L874).
    @Test
    public void testImportData_DatasetStmtStmtSetter() throws SQLException {
        final Throwables.BiConsumer<PreparedQuery, Object[], SQLException> stmtSetter = (q, row) -> q.setString(1, (String) row[0]);
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(anyInt(), eq(0))).thenReturn("value");
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        final int result = DataTransferUtil.importData(mockDataset, mockPreparedStatement, stmtSetter);

        assertEquals(1, result);
        verify(mockPreparedStatement).setString(1, "value");
    }

    // importData(Dataset, PreparedStatement, batchSize, batchInterval, stmtSetter) delegating overload
    // (DataTransferUtil L904).
    @Test
    public void testImportData_DatasetStmtBatchConfigStmtSetter() throws SQLException {
        final Throwables.BiConsumer<PreparedQuery, Object[], SQLException> stmtSetter = (q, row) -> q.setString(1, (String) row[0]);
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(2);
        when(mockDataset.get(anyInt(), eq(0))).thenReturn("a", "b");
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 }, new int[] { 1 });

        final int result = DataTransferUtil.importData(mockDataset, mockPreparedStatement, 1, 0L, stmtSetter);

        assertEquals(2, result);
        verify(mockPreparedStatement, times(2)).setString(anyInt(), anyString());
    }

    @Test
    public void testImportDataColumnTypeMapInvalidKeyIsRejectedEvenForEmptyDataset() throws SQLException {
        // Regression: a columnTypeMap key that is not a column of the dataset must be rejected per the documented
        // contract (@throws IllegalArgumentException), even when the dataset is empty. Previously the validation
        // lived inside the per-row setter, which is never invoked for an empty dataset, so the bad key slipped through.
        final Map<String, Type> columnTypeMap = new HashMap<>();
        columnTypeMap.put("nonexistent_column", N.typeOf(String.class));

        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(0);

        final String insertSql = "INSERT INTO test_table (col1) VALUES (?)";

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(mockDataset, mockConnection, insertSql, columnTypeMap));
    }

    @Test
    public void invalidColumnOverridesReportOnlyUnknownNamesInRequestOrder() throws SQLException {
        final Map<String, Type> overrides = new java.util.LinkedHashMap<>();
        overrides.put("missingB", N.typeOf(String.class));
        overrides.put("known", N.typeOf(String.class));
        overrides.put("missingA", N.typeOf(String.class));
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("known", "other"));

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importData(mockDataset, mockPreparedStatement, overrides));
        assertTrue(failure.getMessage().startsWith("[missingB, missingA] are not columns"), failure.getMessage());
        verify(mockPreparedStatement, never()).addBatch();
    }

    @Test
    public void testImportDataNullColumnTypeIsRejectedEvenForEmptyDataset() throws SQLException {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(0);
        final Map<String, Type> columnTypeMap = new HashMap<>();
        columnTypeMap.put("col1", null);

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(mockDataset, mockPreparedStatement, columnTypeMap));
        verify(mockPreparedStatement, never()).addBatch();
    }

    @Test
    public void testImportDataNullColumnTypeMapIsTreatedAsEmpty() throws SQLException {
        // Regression: a null columnTypeMap must be tolerated (treated like an empty map, i.e. every column is bound
        // by its value's runtime type), consistent with the up-front validation that already skips a null/empty map.
        // Previously the per-row setter dereferenced columnTypeMap unconditionally -> NPE on the first row of a
        // non-empty dataset.
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(anyInt(), anyInt())).thenReturn("value");
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        final String insertSql = "INSERT INTO test_table (col1) VALUES (?)";

        final int result = DataTransferUtil.importData(mockDataset, mockConnection, insertSql, (Map<String, Type>) null);

        assertEquals(1, result);
        verify(mockConnection).prepareStatement(insertSql);
    }

    @Test
    public void testImportDataWithSelectedColumnsRejectsUnknownColumn() {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(mockDataset, List.of("missing"), mockPreparedStatement));
    }

    // An empty column selection imports every dataset column, as importFrom(dataset).columns(emptyList) does, instead of
    // binding no parameters for each row.
    @Test
    public void testImportDataWithEmptyColumnNamesImportsAllColumnsLikeBuilder() throws SQLException {
        final Dataset dataset = Dataset.rows(List.of("a", "b"), new Object[][] { { "a1", "b1" }, { "a2", "b2" } });
        final List<String> noColumns = List.of();
        final String insertSql = "INSERT INTO t (a, b) VALUES (?, ?)";
        final Predicate<Object[]> acceptAll = row -> true;

        final List<Throwables.Function<PreparedStatement, Integer, SQLException>> imports = List.of( //
                stmt -> DataTransferUtil.importData(dataset, noColumns, connectionFor(stmt), insertSql),
                stmt -> DataTransferUtil.importData(dataset, noColumns, connectionFor(stmt), insertSql, 1, 0),
                stmt -> DataTransferUtil.importData(dataset, noColumns, acceptAll, connectionFor(stmt), insertSql, 10, 0),
                stmt -> DataTransferUtil.importData(dataset, noColumns, stmt), stmt -> DataTransferUtil.importData(dataset, noColumns, stmt, 10, 0),
                stmt -> DataTransferUtil.importData(dataset, noColumns, acceptAll, stmt, 10, 0),
                stmt -> DataTransferUtil.importFrom(dataset).columns(noColumns).to(stmt));

        for (final Throwables.Function<PreparedStatement, Integer, SQLException> importer : imports) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            when(stmt.executeBatch()).thenReturn(new int[] { 1, 1 });

            assertEquals(2, importer.apply(stmt));

            verify(stmt).setString(1, "a1");
            verify(stmt).setString(2, "b1");
            verify(stmt).setString(1, "a2");
            verify(stmt).setString(2, "b2");
            verify(stmt, times(2)).addBatch();
        }
    }

    private static Connection connectionFor(final PreparedStatement stmt) throws SQLException {
        final Connection conn = mock(Connection.class);
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        return conn;
    }

    // Edge case tests

    @Test
    public void testImportDataWithZeroBatchSize() {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        assertThrows(IllegalArgumentException.class, () -> {
            DataTransferUtil.importData(mockDataset, Arrays.asList("col1"), mockConnection, "INSERT INTO test VALUES (?)", 0, 0);
        });
    }

    @Test
    public void testImportDataWithNegativeBatchInterval() {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        assertThrows(IllegalArgumentException.class, () -> {
            DataTransferUtil.importData(mockDataset, Arrays.asList("col1"), mockConnection, "INSERT INTO test VALUES (?)", 1, -1);
        });
    }

    @Test
    public void testImportDataWithEmptyDataset() throws SQLException {
        // Setup
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(0);

        String insertSql = "INSERT INTO test_table (col1) VALUES (?)";

        // Execute
        int result = DataTransferUtil.importData(mockDataset, mockConnection, insertSql);

        // Verify
        assertEquals(0, result);
        verify(mockPreparedStatement, never()).addBatch();
        verify(mockPreparedStatement, never()).executeBatch();
    }

    @Test
    public void testImportDataWithNullFilter() {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        List<String> selectColumnNames = Arrays.asList("col1");
        String insertSql = "INSERT INTO test_table (col1) VALUES (?)";

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(mockDataset, selectColumnNames, null, mockConnection, insertSql, 1, 0));
    }

    // importData with columnTypeMap that has a column NOT in the dataset → IllegalArgumentException (L810-812)
    @Test
    public void testImportDataWithColumnTypeMap_ExtraColumnInMap_Throws() throws SQLException {
        Map<String, Type> columnTypeMap = new HashMap<>();
        columnTypeMap.put("col1", N.typeOf(String.class));
        columnTypeMap.put("nonExistent", N.typeOf(String.class)); // not in dataset
        // Dataset only has col1
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(anyInt(), eq(0))).thenReturn("value");
        when(mockDataset.getColumnIndex("col1")).thenReturn(0);
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(mockDataset, mockPreparedStatement, columnTypeMap));
    }

    // Regression: DataTransferUtil.importData(Dataset, ..., PreparedStatement, ...) used to delegate the
    // addBatch call via a PreparedQuery wrapper. AbstractQuery.addBatch closes the underlying
    // statement on failure (intended for fluent-API ownership), which violated the documented
    // contract that this method does NOT close the caller's stmt. The fix calls stmt.addBatch()
    // directly so a driver-thrown addBatch error no longer closes the user's stmt.
    @Test
    public void testImportData_AddBatchFailureDoesNotCloseCallerStmt() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        // Driver throws on addBatch (e.g., bind-type mismatch detected late).
        Mockito.doThrow(new SQLException("simulated addBatch failure")).when(stmt).addBatch();

        final Dataset dataset = new RowDataset(ImmutableList.of("id", "name"), ImmutableList.of(ImmutableList.of(1, 2), ImmutableList.of("a", "b")));

        // The stmtSetter is a no-op binder; the failure must come from addBatch itself.
        final Throwables.BiConsumer<PreparedQuery, Object[], SQLException> noopSetter = (pq, row) -> {
            // intentionally empty
        };

        assertThrows(SQLException.class, () -> DataTransferUtil.importData(dataset, stmt, noopSetter));

        // Pre-fix: the wrapper's close-on-failure path called JdbcUtil.closeQuietly(stmt) which
        // invokes stmt.close(). Post-fix: stmt.close() must NOT have been called.
        verify(stmt, never()).close();
    }

    @Test
    public void testRequiredImportSettersAreRejectedForEmptySources() {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("value"));
        when(mockDataset.size()).thenReturn(0);

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(mockDataset, mockPreparedStatement,
                (Throwables.BiConsumer<? super PreparedQuery, ? super Object[], SQLException>) null));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(List.<String> of().iterator(), mockPreparedStatement, 10, 0,
                (Throwables.BiConsumer<? super PreparedQuery, ? super String, SQLException>) null));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importCsv(new StringReader("header"), row -> true, mockPreparedStatement, 10, 0,
                (Throwables.BiConsumer<? super PreparedQuery, ? super String[], SQLException>) null));
    }

    @Test
    public void testDatasetImportBuilderSnapshotsSelectedColumns() throws SQLException {
        final List<String> selectedColumns = new ArrayList<>(List.of("col1"));
        final DataTransferUtil.DatasetImportBuilder builder = DataTransferUtil.importFrom(mockDataset).columns(selectedColumns);

        selectedColumns.add("missing");
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(anyInt(), anyInt())).thenReturn("value");
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        assertEquals(1, builder.to(mockPreparedStatement));
    }

    @Test
    public void testDatasetImportBuilderSnapshotsColumnTypeMap() throws SQLException {
        final Map<String, Type> columnTypes = new HashMap<>();
        columnTypes.put("col1", N.typeOf(String.class));
        final DataTransferUtil.DatasetImportBuilder builder = DataTransferUtil.importFrom(mockDataset).columnTypes(columnTypes);

        columnTypes.put("missing", N.typeOf(String.class));
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(anyInt(), anyInt())).thenReturn("value");
        when(mockDataset.getColumnIndex("col1")).thenReturn(0);
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        assertEquals(1, builder.to(mockPreparedStatement));
    }

    @Test
    public void testDatasetImportBuilderValidatesConfigurationBeforeGettingConnection() {
        final DataSource dataSource = mock(DataSource.class);
        final DataTransferUtil.DatasetImportBuilder builder = DataTransferUtil.importFrom(mockDataset)
                .columns(List.of("col1"))
                .parameterSetter((query, row) -> {
                });

        assertThrows(IllegalArgumentException.class, () -> builder.to(dataSource, "INSERT INTO test VALUES (?)"));
        verifyNoInteractions(dataSource);
    }

    @Test
    public void testRowImportBuilderValidatesSetterBeforeGettingConnection() {
        final DataSource dataSource = mock(DataSource.class);
        final DataTransferUtil.RowImportBuilder<String> builder = DataTransferUtil.importFrom(List.of("row").iterator());

        assertThrows(IllegalArgumentException.class, () -> builder.to(dataSource, "INSERT INTO test VALUES (?)"));
        verifyNoInteractions(dataSource);
    }

    @Test
    public void testRowImportBuilderValidatesSetterBeforePreparingStatement() {
        final Connection connection = mock(Connection.class);
        final DataTransferUtil.RowImportBuilder<String> builder = DataTransferUtil.importFrom(List.of("row").iterator());

        assertThrows(IllegalArgumentException.class, () -> builder.to(connection, "INSERT INTO test VALUES (?)"));
        verifyNoInteractions(connection);
    }

    @Test
    @Tag("2025")
    public void testImportBuilderNullTargetDataSourceIsRejectedByItsDeclaredParameterName() {
        // JdbcUtil.getConnection(ds) would also reject it, but its message names 'ds'; the builder must name
        // the parameter the caller actually passed.
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("col1"));

        final DataTransferUtil.DatasetImportBuilder datasetBuilder = DataTransferUtil.importFrom(mockDataset).columns(List.of("col1"));
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> datasetBuilder.to((DataSource) null, "INSERT INTO test VALUES (?)"));
        assertTrue(failure.getMessage().contains("targetDataSource"), failure.getMessage());

        final DataTransferUtil.RowImportBuilder<String> rowBuilder = DataTransferUtil.importFrom(List.of("row").iterator()).parameterSetter((query, row) -> {
        });
        failure = assertThrows(IllegalArgumentException.class, () -> rowBuilder.to((DataSource) null, "INSERT INTO test VALUES (?)"));
        assertTrue(failure.getMessage().contains("targetDataSource"), failure.getMessage());
    }

    // ===== Column Types Snapshot & Diagnostics =====

    @Test
    void emptyMapClearsEarlierOverridesAndLeavesColumnsUsable() throws SQLException {
        final Dataset dataset = Dataset.rows(List.of("id", "name"), new Object[][] { { 1, "a" } });
        final PreparedStatement stmt = mock(PreparedStatement.class);

        // With the overrides still set, combining them with columns(...) is rejected.
        assertEquals(1,
                DataTransferUtil.importFrom(dataset)
                        .columnTypes(Map.<String, Type<?>> of("id", Type.of(Integer.class)))
                        .columnTypes(Map.<String, Type<?>> of())
                        .columns(List.of("name"))
                        .to(stmt));

        verify(stmt).setString(1, "a");
    }

    @Test
    void emptyAndFilteredImportsDoNotBindAnything() throws SQLException {
        final Dataset dataset = Dataset.rows(List.of("id", "name"), new Object[][] { { 1, "a" } });
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Dataset empty = Dataset.rows(List.of("id", "name"), new Object[0][]);
        assertEquals(0, DataTransferUtil.importFrom(empty).to(stmt));
        assertEquals(0, DataTransferUtil.importFrom(dataset).filter(row -> false).to(stmt));
        verifyNoInteractions(stmt);
    }

    @Test
    void nullsBeforeTheFirstInferredTypeStillBindInOrder() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Dataset rows = Dataset.rows(List.of("id", "name"), new Object[][] { { null, null }, { 1, "a" } });
        assertEquals(2, DataTransferUtil.importFrom(rows).to(stmt));
        final var order = Mockito.inOrder(stmt);
        order.verify(stmt).setObject(1, null);
        order.verify(stmt).setObject(2, null);
        order.verify(stmt).setInt(1, 1);
        order.verify(stmt).setString(2, "a");
    }

    @Test
    void fullyAndPartlyTypedImportsBindAllColumns() throws SQLException {
        final Dataset dataset = Dataset.rows(List.of("id", "name"), new Object[][] { { 1, "a" } });
        final Map<String, Type<?>> all = Map.of("id", Type.of(Integer.class), "name", Type.of(String.class));
        for (final Map<String, Type<?>> types : List.of(all, Map.<String, Type<?>> of("id", Type.of(Integer.class)))) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            assertEquals(1, DataTransferUtil.importFrom(dataset).columnTypes(types).to(stmt));
            verify(stmt).setInt(1, 1);
            verify(stmt).setString(2, "a");
        }
    }

    @Test
    void mapEmptiedWhileItIsCopiedIsRejected() {
        final Dataset dataset = Dataset.rows(List.of("id", "name"), new Object[][] { { 1, "a" } });
        final Map<String, Type<?>> emptied = new AbstractMap<>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public Set<Entry<String, Type<?>>> entrySet() {
                return Set.of();
            }
        };

        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importFrom(dataset).columnTypes(emptied));

        assertTrue(e.getMessage().contains("changed while it was copied"), e.getMessage());
    }

    @SuppressWarnings("rawtypes")
    private IllegalArgumentException importColumnTypeFailure(final Map<String, Type> typeMap) {
        return assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(mockDataset, mockPreparedStatement, typeMap));
    }

    @SuppressWarnings("rawtypes")
    private IllegalArgumentException builderColumnTypeFailure(final Map<String, Type> typeMap) {
        return assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importFrom(mockDataset).columnTypes(typeMap).to(mockPreparedStatement));
    }

    @SuppressWarnings("rawtypes")
    @Test
    void multiEntryMap_unknownKeyMappedToNull_isReportedAsNotAColumn() {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.wrap(List.of("id", "name")));
        final Map<String, Type> typeMap = new LinkedHashMap<>();
        typeMap.put("id", Type.of(Long.class));
        typeMap.put("nmae", null);

        final IllegalArgumentException direct = importColumnTypeFailure(typeMap);
        assertTrue(direct.getMessage().startsWith("[nmae] are not columns of the dataset"), direct.getMessage());

        final IllegalArgumentException builder = builderColumnTypeFailure(typeMap);
        assertTrue(builder.getMessage().startsWith("[nmae] are not columns of the dataset"), builder.getMessage());

        verifyNoInteractions(mockPreparedStatement);
    }

    @SuppressWarnings("rawtypes")
    @Test
    void multiEntryMap_unknownKeyAfterANullTypedColumn_isReportedAsNotAColumn() {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.wrap(List.of("id", "name")));
        final Map<String, Type> typeMap = new LinkedHashMap<>();
        typeMap.put("id", null);
        typeMap.put("missing", Type.of(String.class));

        final IllegalArgumentException ex = importColumnTypeFailure(typeMap);
        assertTrue(ex.getMessage().startsWith("[missing] are not columns of the dataset"), ex.getMessage());
        verifyNoInteractions(mockPreparedStatement);
    }

    @SuppressWarnings("rawtypes")
    @Test
    void singleEntryMap_unknownKeyMappedToNull_isReportedAsNotAColumn() {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.wrap(List.of("id", "name")));
        final Map<String, Type> typeMap = Collections.singletonMap("nmae", null);

        final IllegalArgumentException ex = importColumnTypeFailure(typeMap);
        assertTrue(ex.getMessage().startsWith("[nmae] are not columns of the dataset"), ex.getMessage());
        verifyNoInteractions(mockPreparedStatement);
    }

    @SuppressWarnings("rawtypes")
    @Test
    void multiEntryMap_knownColumnMappedToNull_isReportedAsMissingType() {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.wrap(List.of("id", "name")));
        final Map<String, Type> typeMap = new LinkedHashMap<>();
        typeMap.put("id", Type.of(Long.class));
        typeMap.put("name", null);

        final IllegalArgumentException direct = importColumnTypeFailure(typeMap);
        assertEquals("No Type is specified for dataset column 'name'", direct.getMessage());

        final IllegalArgumentException builder = builderColumnTypeFailure(typeMap);
        assertEquals("No Type is specified for dataset column 'name'", builder.getMessage());

        verifyNoInteractions(mockPreparedStatement);
    }

    @SuppressWarnings("rawtypes")
    @Test
    void multiEntryMap_severalNullTypes_reportsTheFirstInRequestOrder() {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.wrap(List.of("id", "name")));
        final Map<String, Type> typeMap = new LinkedHashMap<>();
        typeMap.put("name", null);
        typeMap.put("id", null);

        final IllegalArgumentException ex = importColumnTypeFailure(typeMap);
        assertEquals("No Type is specified for dataset column 'name'", ex.getMessage());
        verifyNoInteractions(mockPreparedStatement);
    }

    @SuppressWarnings("rawtypes")
    @Test
    void multiEntryMap_allKeysKnownAndTyped_bindsWithTheOverrides() throws Exception {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.wrap(List.of("id", "name")));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(0, 0)).thenReturn(7L);
        when(mockDataset.get(0, 1)).thenReturn("Alice");
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        final Map<String, Type> typeMap = new LinkedHashMap<>();
        typeMap.put("name", Type.of(String.class));
        typeMap.put("id", Type.of(Long.class));

        assertEquals(1, DataTransferUtil.importData(mockDataset, mockPreparedStatement, typeMap));
        verify(mockPreparedStatement).setLong(1, 7L);
        verify(mockPreparedStatement).setString(2, "Alice");
    }

    @Test
    void resolveImportColumnTypesHandlesResizingMapAndNullColumnNames() throws SQLException {
        final Dataset dataset = Dataset.rows(List.of("id", "name"), new Object[][] { { 1, "Alice" } });
        final PreparedStatement stmt = mock(PreparedStatement.class);

        final Map<String, Type<?>> growingMap = new AbstractMap<>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public Set<Entry<String, Type<?>>> entrySet() {
                return new AbstractSet<>() {
                    @Override
                    public Iterator<Entry<String, Type<?>>> iterator() {
                        return List.<Entry<String, Type<?>>> of(Map.entry("id", Type.of(Integer.class)), Map.entry("unknown_col", Type.of(String.class)))
                                .iterator();
                    }

                    @Override
                    public int size() {
                        return 1;
                    }
                };
            }
        };
        final IllegalArgumentException growingError = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importData(dataset, stmt, growingMap));
        assertTrue(growingError.getMessage().contains("unknown_col"), growingError.getMessage());

        final Map<String, Type<?>> shrinkingMap = new AbstractMap<>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public Set<Entry<String, Type<?>>> entrySet() {
                return Collections.emptySet();
            }
        };
        assertEquals(1, DataTransferUtil.importData(dataset, stmt, shrinkingMap));

        final Dataset nullColumnDataset = spy(Dataset.rows(List.of("col1", "name"), new Object[0][]));
        when(nullColumnDataset.columnNames()).thenReturn(ImmutableList.wrap(Arrays.asList(null, "name")));
        final Map<String, Type<?>> singleNullKey = Collections.singletonMap(null, Type.of(String.class));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(nullColumnDataset, stmt, singleNullKey));

        final Map<String, Type<?>> twoEntryNullKey = new LinkedHashMap<>();
        twoEntryNullKey.put(null, Type.of(String.class));
        twoEntryNullKey.put("name", Type.of(String.class));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(nullColumnDataset, stmt, twoEntryNullKey));
    }

    @Test
    void importDatasetRowsHandlesHeterogeneousRuntimeTypesPerSlotWithAndWithoutRepeats() throws Exception {
        final InputStream streamValue = new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8));
        final Dataset dataset = Dataset.rows(List.of("v", "tag"), new Object[][] { { 10, "a" }, { "hello", 20L }, { null, "b" }, { streamValue, null } });

        final PreparedStatement stmtNoRepeat = mock(PreparedStatement.class);
        assertEquals(4, DataTransferUtil.importData(dataset, stmtNoRepeat));
        verify(stmtNoRepeat).setInt(1, 10);
        verify(stmtNoRepeat).setString(2, "a");
        verify(stmtNoRepeat).setString(1, "hello");
        verify(stmtNoRepeat).setLong(2, 20L);
        verify(stmtNoRepeat).setObject(1, null);
        verify(stmtNoRepeat).setString(2, "b");
        verify(stmtNoRepeat).setBinaryStream(1, streamValue);
        verify(stmtNoRepeat).setObject(2, null);

        final InputStream streamForRepeat = new ByteArrayInputStream("xyz".getBytes(StandardCharsets.UTF_8));
        final Dataset repeatDataset = Dataset.rows(List.of("v"), new Object[][] { { 7 }, { "s" }, { null }, { streamForRepeat } });
        final PreparedStatement stmtRepeat = mock(PreparedStatement.class);
        when(stmtRepeat.isClosed()).thenReturn(false);
        assertEquals(4, DataTransferUtil.importData(repeatDataset, List.of("v", "v"), stmtRepeat));
        verify(stmtRepeat).setInt(1, 7);
        verify(stmtRepeat).setInt(2, 7);
        verify(stmtRepeat).setString(1, "s");
        verify(stmtRepeat).setString(2, "s");
        verify(stmtRepeat).setObject(1, null);
        verify(stmtRepeat).setObject(2, null);
        final ArgumentCaptor<InputStream> s1 = ArgumentCaptor.forClass(InputStream.class);
        final ArgumentCaptor<InputStream> s2 = ArgumentCaptor.forClass(InputStream.class);
        verify(stmtRepeat).setBinaryStream(eq(1), s1.capture());
        verify(stmtRepeat).setBinaryStream(eq(2), s2.capture());
        assertEquals("xyz", new String(s1.getValue().readAllBytes(), StandardCharsets.UTF_8));
        assertEquals("xyz", new String(s2.getValue().readAllBytes(), StandardCharsets.UTF_8));
    }

    @Test
    void datasetImportBuilderColumnTypesReportsDuplicateNameAndRejectsConcurrentResize() {
        final Dataset dataset = Dataset.rows(List.of("id"), new Object[0][]);
        final IdentityHashMap<String, Type<?>> dupMap = new IdentityHashMap<>();
        dupMap.put(new String("id"), Type.of(Integer.class));
        dupMap.put(new String("id"), Type.of(Long.class));

        final IllegalArgumentException dupError = assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importFrom(dataset).columnTypes(dupMap));
        assertTrue(dupError.getMessage().contains("'id'"), dupError.getMessage());

        final Map<String, Type<?>> resizingMap = new AbstractMap<>() {
            @Override
            public int size() {
                return 0;
            }

            @Override
            public Set<Entry<String, Type<?>>> entrySet() {
                return Collections.singleton(Map.entry("id", Type.of(Integer.class)));
            }
        };
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importFrom(dataset).columnTypes(resizingMap));
    }

    @Test
    void importData_singleNullSelectedColumnWithNullHostileColumnNamesThrowsIllegalArgumentException() {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.wrap(List.of("id", "name")));

        final IllegalArgumentException positional = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importData(mockDataset, Collections.singletonList(null), mockPreparedStatement));
        assertTrue(positional.getMessage().contains("Column 'null' is not found"), positional.getMessage());

        final IllegalArgumentException builder = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importFrom(mockDataset).columns(Collections.singletonList(null)).to(mockPreparedStatement));
        assertTrue(builder.getMessage().contains("Column 'null' is not found"), builder.getMessage());

        verifyNoInteractions(mockPreparedStatement);
    }

    @SuppressWarnings("rawtypes")
    @Test
    void importData_singleNullColumnTypeKeyWithNullHostileColumnNamesThrowsIllegalArgumentException() {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.wrap(List.of("id", "name")));
        final Map<String, Type> typeMap = new HashMap<>();
        typeMap.put(null, Type.of(String.class));

        final IllegalArgumentException positional = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importData(mockDataset, mockPreparedStatement, typeMap));
        assertTrue(positional.getMessage().contains("[null] are not columns"), positional.getMessage());

        final IllegalArgumentException builder = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importFrom(mockDataset).columnTypes(typeMap).to(mockPreparedStatement));
        assertTrue(builder.getMessage().contains("[null] are not columns"), builder.getMessage());

        verifyNoInteractions(mockPreparedStatement);
    }

    @SuppressWarnings("rawtypes")
    @Test
    void importData_singleEntryColumnTypeMapValidatesMissingAndNullTypeAndBindsValidEntry() throws Exception {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.wrap(List.of("id", "name")));
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(0, 0)).thenReturn(7L);
        when(mockDataset.get(0, 1)).thenReturn("Alice");
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        final Map<String, Type> missingKey = Collections.singletonMap("missing", Type.of(String.class));
        final IllegalArgumentException missingEx = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importData(mockDataset, mockPreparedStatement, missingKey));
        assertTrue(missingEx.getMessage().contains("[missing] are not columns"), missingEx.getMessage());

        final Map<String, Type> nullType = new HashMap<>();
        nullType.put("id", null);
        final IllegalArgumentException nullTypeEx = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.importData(mockDataset, mockPreparedStatement, nullType));
        assertTrue(nullTypeEx.getMessage().contains("No Type is specified for dataset column 'id'"), nullTypeEx.getMessage());

        final Map<String, Type> validType = Collections.singletonMap("id", Type.of(Long.class));
        assertEquals(1, DataTransferUtil.importData(mockDataset, mockPreparedStatement, validType));
        verify(mockPreparedStatement).setLong(1, 7L);
        verify(mockPreparedStatement).setString(2, "Alice");
    }

    @SuppressWarnings("rawtypes")
    @Test
    void importData_columnTypeMapResolvesTypesOnceEagerlyAndHandlesEmptyMapDirectly() throws Exception {
        final Dataset dataset = Dataset.rows(List.of("id", "name"), new Object[][] { { 1L, "Alice" }, { 2L, "Bob" }, { 3L, "Cara" }, { 4L, "Dan" } });
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1, 1, 1 });

        final Map<String, Type> backing = new LinkedHashMap<>();
        backing.put("id", Type.of(Long.class));
        final Map<String, Type> spyMap = spy(backing);

        assertEquals(4, DataTransferUtil.importData(dataset, mockPreparedStatement, spyMap));

        // Resolve the single entry once, without consulting the caller's key-comparison rules for each column.
        verify(spyMap, times(1)).entrySet();
        verify(spyMap, never()).get(any());
        verify(spyMap, never()).containsKey(any());
        verify(mockPreparedStatement, times(4)).setLong(anyInt(), anyLong());
        verify(mockPreparedStatement, times(4)).setString(anyInt(), anyString());

        // Empty map path binds all columns directly by runtime type without allocating Type[].
        final PreparedStatement emptyMapStmt = mock(PreparedStatement.class);
        when(emptyMapStmt.executeBatch()).thenReturn(new int[] { 1, 1, 1, 1 });
        assertEquals(4, DataTransferUtil.importData(dataset, emptyMapStmt, Collections.emptyMap()));
        verify(emptyMapStmt, times(4)).setLong(anyInt(), anyLong());
        verify(emptyMapStmt, times(4)).setString(anyInt(), anyString());
    }

    @Test
    void importDatasetClearsPendingBatchWhenSetterFails() throws Exception {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.of("id"));
        when(mockDataset.size()).thenReturn(3);
        when(mockDataset.get(anyInt(), eq(0))).thenReturn(1, 2, 3);
        final IllegalStateException boom = new IllegalStateException("setter failed");
        final AtomicInteger calls = new AtomicInteger();

        final IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> DataTransferUtil.importData(mockDataset, mockPreparedStatement, (q, row) -> {
                    if (calls.incrementAndGet() == 2) {
                        throw boom;
                    }
                }));

        assertSame(boom, thrown);
        verify(mockPreparedStatement).clearBatch();
        verify(mockPreparedStatement, never()).executeBatch();
    }

    // ===== RowImportBuilder & Iterator Fast Paths =====

    @Test
    void rowImportBuilder_validatesConfigurationOnceAndSupportsAllSourcesAndTerminals(@TempDir final Path dir) throws Exception {
        final Path csvPath = Files.writeString(dir.resolve("rows.csv"), "id\n1\n2\n", StandardCharsets.UTF_8);
        final AtomicInteger directoryChecks = new AtomicInteger();
        final File countingFile = new File(csvPath.toString()) {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean isDirectory() {
                directoryChecks.incrementAndGet();
                return false;
            }
        };
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });

        final long fromDs = DataTransferUtil.importCsvFrom(countingFile)
                .parameterSetter((q, row) -> q.setInt(1, Integer.parseInt(row[0])))
                .to(mockDataSource, "INSERT INTO t VALUES (?)");
        assertEquals(2L, fromDs);
        assertEquals(1, directoryChecks.get(), "the file must be checked once for to(DataSource, sql)");

        directoryChecks.set(0);
        final long fromConn = DataTransferUtil.importCsvFrom(countingFile)
                .parameterSetter((q, row) -> q.setInt(1, Integer.parseInt(row[0])))
                .to(mockConnection, "INSERT INTO t VALUES (?)");
        assertEquals(2L, fromConn);
        assertEquals(1, directoryChecks.get(), "the file must be checked once for to(Connection, sql)");

        directoryChecks.set(0);
        final long fromStmt = DataTransferUtil.importCsvFrom(countingFile)
                .parameterSetter((q, row) -> q.setInt(1, Integer.parseInt(row[0])))
                .to(mockPreparedStatement);
        assertEquals(2L, fromStmt);
        assertEquals(1, directoryChecks.get(), "the file must be checked once for to(PreparedStatement)");

        // Reader and Iterator sources also work through DataSource, Connection, and PreparedStatement terminals.
        assertEquals(1L,
                DataTransferUtil.importCsvFrom(new StringReader("id\n7\n"))
                        .parameterSetter((q, row) -> q.setInt(1, Integer.parseInt(row[0])))
                        .to(mockDataSource, "INSERT INTO t VALUES (?)"));
        assertEquals(1L,
                DataTransferUtil.importCsvFrom(new StringReader("id\n8\n"))
                        .parameterSetter((q, row) -> q.setInt(1, Integer.parseInt(row[0])))
                        .to(mockConnection, "INSERT INTO t VALUES (?)"));
        assertEquals(1L,
                DataTransferUtil.importFrom(List.of(9).iterator()).parameterSetter((q, v) -> q.setInt(1, v)).to(mockConnection, "INSERT INTO t VALUES (?)"));
    }

    @SuppressWarnings("deprecation")
    @Test
    void importData_iteratorOverloadAndBuilderUnfilteredWorkWithNullFilterFastPath() throws Exception {
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });

        assertEquals(2L, DataTransferUtil.importData(List.of("a", "b").iterator(), mockPreparedStatement, 10, 0L, (q, s) -> q.setString(1, s)));
        assertEquals(2L,
                DataTransferUtil.importFrom(List.of("c", "d").iterator())
                        .parameterSetter((q, s) -> q.setString(1, s))
                        .to(mockDataSource, "INSERT INTO t VALUES (?)"));

        verify(mockPreparedStatement).setString(1, "a");
        verify(mockPreparedStatement).setString(1, "b");
        verify(mockPreparedStatement).setString(1, "c");
        verify(mockPreparedStatement).setString(1, "d");
        verify(mockPreparedStatement, atLeast(2)).executeBatch();
    }

    // ===== Projection & Filter Read-Count / Allocation Checks =====

    @Test
    void unfilteredImportsStopReadingTheRowOnTheFirstBindingFailure() throws Exception {
        final Dataset dataset = mock(RowDataset.class);
        when(dataset.columnNames()).thenReturn(ImmutableList.of("id", "payload"));
        when(dataset.size()).thenReturn(2);
        when(dataset.get(0, 0)).thenReturn(1);
        when(dataset.get(1, 0)).thenReturn(2);
        final SQLException failure = new SQLException("cannot bind id");

        for (final String mapping : List.of("all", "columns", "types")) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            doThrow(failure).when(stmt).setInt(1, 2);
            assertSame(failure, assertThrows(SQLException.class, () -> {
                switch (mapping) {
                    case "columns" -> DataTransferUtil.importFrom(dataset).columns(List.of("id", "payload")).to(stmt);
                    case "types" -> DataTransferUtil.importFrom(dataset).columnTypes(Map.of("id", Type.of(Integer.class))).to(stmt);
                    default -> DataTransferUtil.importData(dataset, stmt);
                }
            }));
            verify(stmt).addBatch();
            verify(stmt).clearBatch();
            verify(stmt, never()).executeBatch();
            verify(stmt, never()).close();
        }

        verify(dataset, times(3)).get(0, 1);
        verify(dataset, never()).get(1, 1);
    }

    @Test
    void filteredProjectionBindsModifiedValuesInRequestedOrderIncludingRepeats() throws Exception {
        final Dataset dataset = Dataset.rows(List.of("id", "label", "rank"), new Object[][] { { 1, "first", 10 }, { 2, "second", 20 } });
        final PreparedStatement stmt = mock(PreparedStatement.class);
        assertEquals(1, DataTransferUtil.importFrom(dataset).columns(List.of("rank", "id", "rank")).filter(row -> {
            assertEquals(3, row.length);
            row[2] = (Integer) row[2] + 1;
            return "second".equals(row[1]);
        }).to(stmt));

        verify(stmt).setInt(1, 21);
        verify(stmt).setInt(2, 2);
        verify(stmt).setInt(3, 21);
        verify(stmt).addBatch();
    }

    @Test
    void unfilteredProjectionReadsOnlySelectedColumnsForBuilderAndLegacyOverload() throws Exception {
        final int rows = 100;
        final int columnCount = 500;
        final AtomicInteger reads = new AtomicInteger();
        final List<String> names = new ArrayList<>();
        final List<List<Object>> columns = new ArrayList<>();
        for (int column = 0; column < columnCount; column++) {
            names.add("c" + column);
            columns.add(new AbstractList<>() {
                @Override
                public Object get(final int row) {
                    reads.incrementAndGet();
                    return row;
                }

                @Override
                public int size() {
                    return rows;
                }
            });
        }
        final Dataset dataset = RowDataset.fromOwnedColumns(names, columns);
        reads.set(0);
        final PreparedStatement builderStatement = mock(PreparedStatement.class);
        assertEquals(rows, DataTransferUtil.importFrom(dataset).columns(List.of("c499")).batchSize(30).to(builderStatement));
        assertEquals(rows, reads.get(), "Unselected Dataset values must not be visited");
        verify(builderStatement, times(rows)).addBatch();
        verify(builderStatement, times(4)).executeBatch();
        verify(builderStatement, never()).close();

        reads.set(0);
        final PreparedStatement legacyStatement = mock(PreparedStatement.class);
        assertEquals(rows, DataTransferUtil.importData(dataset, List.of("c499"), legacyStatement));
        assertEquals(rows, reads.get());
        verify(legacyStatement, never()).close();
    }

    @Test
    void projectionPreservesDuplicatesOrderingAndFullRowCallbacks() throws Exception {
        final Dataset dataset = Dataset.rows(List.of("id", "label", "rank"), new Object[][] { { 1, "first", 10 }, { 2, "second", 20 } });
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:transfer_projection_" + System.nanoTime());
             Statement schema = connection.createStatement()) {
            schema.execute("CREATE TABLE copied_rows (first_value INT, second_value INT, third_value INT)");
            try (PreparedStatement statement = connection.prepareStatement("INSERT INTO copied_rows VALUES (?, ?, ?)")) {
                assertEquals(2, DataTransferUtil.importFrom(dataset).columns(List.of("rank", "id", "rank")).to(statement));
                assertFalse(statement.isClosed());
            }
            try (ResultSet result = schema.executeQuery("SELECT * FROM copied_rows ORDER BY second_value")) {
                assertTrue(result.next());
                assertArrayEquals(new int[] { 10, 1, 10 }, new int[] { result.getInt(1), result.getInt(2), result.getInt(3) });
                assertTrue(result.next());
                assertArrayEquals(new int[] { 20, 2, 20 }, new int[] { result.getInt(1), result.getInt(2), result.getInt(3) });
                assertFalse(result.next());
            }
        }

        final AtomicInteger filtered = new AtomicInteger();
        final PreparedStatement filteredStatement = mock(PreparedStatement.class);
        assertEquals(1, DataTransferUtil.importFrom(dataset).columns(List.of("id")).filter(row -> {
            assertEquals(3, row.length);
            filtered.incrementAndGet();
            return "second".equals(row[1]);
        }).to(filteredStatement));
        assertEquals(2, filtered.get());
        verify(filteredStatement).setInt(1, 2);

        final AtomicInteger customRows = new AtomicInteger();
        assertEquals(2, DataTransferUtil.importFrom(dataset).parameterSetter((query, row) -> {
            assertEquals(3, row.length);
            assertTrue(row[1] instanceof String);
            customRows.incrementAndGet();
        }).to(mock(PreparedStatement.class)));
        assertEquals(2, customRows.get());
    }
}
