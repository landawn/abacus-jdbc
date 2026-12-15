package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.BindList;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Dataset;

/** A positional row can reuse an input just as a named row can. Drivers may consume it during binding or execution. */
class PositionalStreamBindingTest extends TestBase {
    private static final String UPDATE = "UPDATE inputs SET a = ?, score = ?, b = ?";

    @Table("inputs")
    public static class Row {
        @Id
        public long id;
        public Object a;
        public Object b;
        public int score;
    }

    @Table("reader_keys")
    @Id("id")
    public static class ReaderKey {
        // Use a different backing name so the binder must call the getter.
        private Reader key;
        private int reads;
        public Object payload;

        public Reader getId() {
            reads++;
            return key;
        }

        public void setId(final Reader id) {
            key = id;
        }
    }

    interface ReaderKeyDao extends CrudDao<ReaderKey, Reader, ReaderKeyDao> {
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void selectedIdAndPayloadReplayOneReaderInTheWhereClause(final int batchSize) throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:reader_keys_" + System.nanoTime());
        try (Connection conn = ds.getConnection();
             Statement statement = conn.createStatement()) {
            statement.execute("CREATE TABLE reader_keys (id VARCHAR PRIMARY KEY, payload VARCHAR)");
            statement.execute("INSERT INTO reader_keys VALUES ('one', NULL), ('two', NULL)");
            final ReaderKeyDao dao = JdbcUtil.createDao(ReaderKeyDao.class, ds);
            final ReaderKey one = new ReaderKey();
            final ReaderKey two = new ReaderKey();
            one.payload = one.key = new StringReader("one");
            two.payload = two.key = new StringReader("two");
            final List<String> columns = List.of("payload", "id");
            if (batchSize == 0) {
                assertEquals(1, dao.update(one, columns));
                assertEquals(1, dao.update(two, columns));
            } else {
                assertEquals(2, dao.batchUpdate(List.of(one, two), columns, batchSize));
            }
            assertEquals(1, one.reads);
            assertEquals(1, two.reads);
            try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM reader_keys WHERE payload = id")) {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
        }
    }

    interface InputDao extends CrudDao<Row, Long, InputDao> {
        @Query(UPDATE)
        int write(Reader first, int score, Reader last) throws SQLException;

        @Query("UPDATE inputs SET a = ?, score = ?, {column} = ?")
        int fragment(Reader first, @SqlFragment("column") String column, int score, Reader last) throws SQLException;

        @Query("UPDATE inputs SET a = COALESCE({parts}, CAST('' AS VARCHAR)), score = ?, b = ?")
        int expand(@BindList("parts") List<Reader> parts, int score, Reader last) throws SQLException;

        @Query("UPDATE inputs SET a = ?, score = ?, b = COALESCE({parts}, CAST('' AS VARCHAR))")
        int expandLast(Reader first, int score, @BindList("parts") Reader[] parts) throws SQLException;

        @Query("UPDATE inputs SET a = ?, score = ?, b = ?")
        int array(Object[] row) throws SQLException;

        @Query("UPDATE inputs SET a = ?, score = ?, b = ?")
        int list(List<?> row) throws SQLException;

        @Query("UPDATE inputs SET a = ?, score = ?, b = ? WHERE id IN ({ids}) AND score IN ({scores}) AND b IN ({texts})")
        int multiple(Reader first, int score, Reader last, @BindList("ids") int[] ids, @BindList("scores") long[] scores, @BindList("texts") String[] texts)
                throws SQLException;
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "jdbc", "array", "list", "fixed", "dao", "fragment", "expand", "expandLast", "multiple", "daoArray", "daoList", "bean", "map",
            "where", "whereMap", "dataset", "datasetColumns", "datasetFilter", "datasetTypes" })
    void sharedReaderSurvivesAnEagerDriver(final String path) throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:positional_" + System.nanoTime());
        try (Connection conn = ds.getConnection();
             Statement statement = conn.createStatement()) {
            statement.execute("CREATE TABLE inputs (id BIGINT PRIMARY KEY, a VARCHAR, b VARCHAR, score INT)");
            statement.execute("INSERT INTO inputs VALUES (1, NULL, 'shared', 0)");
            final InputDao dao = JdbcUtil.createDao(InputDao.class, ds);
            final Reader input = new StringReader("shared");
            final Row row = new Row();
            row.a = input;
            row.b = input;
            row.score = 7;
            final Object[] values = { input, 7, input };
            final int changed = switch (path) {
                case "jdbc" -> JdbcUtil.executeUpdate(conn, UPDATE, values);
                case "array" -> JdbcUtil.prepareQuery(conn, UPDATE).setParameters(values).update();
                case "list" -> JdbcUtil.prepareQuery(conn, UPDATE).setParameters(new LinkedList<>(List.of(values))).update();
                case "fixed" -> JdbcUtil.prepareQuery(conn, UPDATE).setParameters(input, 7, input).update();
                case "dao" -> dao.write(input, 7, input);
                case "fragment" -> dao.fragment(input, "b", 7, input);
                case "expand" -> dao.expand(List.of(input, input), 7, input);
                case "expandLast" -> dao.expandLast(input, 7, new Reader[] { input, input });
                case "multiple" -> dao.multiple(input, 7, input, new int[] { 1, 2 }, new long[] { 0, 1 }, new String[] { null, "shared" });
                case "daoArray" -> dao.array(values);
                case "daoList" -> dao.list(List.of(values));
                case "bean" -> dao.update(row, List.of("a", "score", "b"), Filters.eq("id", 1L));
                case "map" -> dao.update(Map.of("a", input, "b", input, "score", 7), Filters.eq("id", 1L));
                case "where" -> dao.update(row, List.of("a", "score"), Filters.eq("b", input));
                case "whereMap" -> dao.update(Map.of("a", input, "score", 7), Filters.eq("b", input));
                case "dataset" -> DataTransferUtil.importData(Dataset.rows(List.of("a", "score", "b"), new Object[][] { values }), conn, UPDATE);
                case "datasetColumns" -> DataTransferUtil.importFrom(Dataset.rows(List.of("text", "score"), new Object[][] { { input, 7 } }))
                        .columns(List.of("text", "score", "text"))
                        .to(conn, UPDATE);
                case "datasetFilter" -> DataTransferUtil.importFrom(Dataset.rows(List.of("a", "score", "b"), new Object[][] { { input, 7, null } }))
                        .filter(fields -> {
                            fields[2] = fields[0];
                            return true;
                        })
                        .to(conn, UPDATE);
                case "datasetTypes" -> DataTransferUtil.importFrom(Dataset.rows(List.of("a", "score", "b"), new Object[][] { values }))
                        .columnTypes(Map.of("a", Type.of(Reader.class)))
                        .to(conn, UPDATE);
                default -> throw new AssertionError(path);
            };
            assertEquals(1, changed);
            assertSame(input, values[0]);
            assertSame(input, values[2]);
            assertEquals(-1, input.read());
            try (ResultSet rs = statement.executeQuery("SELECT a, b, score FROM inputs")) {
                assertTrue(rs.next());
                assertEquals("shared", rs.getString(1));
                assertEquals("shared", rs.getString(2));
                assertEquals(7, rs.getInt(3));
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void singleBindingPreservesPropertyAndHolderConversions(final boolean named) throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:single_input_" + System.nanoTime());
        try (Connection conn = ds.getConnection();
             Statement statement = conn.createStatement()) {
            statement.execute("CREATE TABLE inputs (id BIGINT PRIMARY KEY, a VARCHAR)");
            statement.execute("INSERT INTO inputs VALUES (1, NULL), (2, NULL)");
            final InputDao dao = JdbcUtil.createDao(InputDao.class, ds);
            assertEquals(1, dao.update("a", new StringReader("one"), Filters.expr("id = 1")));

            final var condition = Filters.eq("a", Optional.of(new StringReader("one")));
            try (AbstractQuery<?, ?> query = named ? dao.prepareNamedQuery(List.of("id"), condition) : dao.prepareQuery(List.of("id"), condition)) {
                assertEquals(1L, query.queryForLong().get());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "typedArray", "typedList", "fieldsArray", "fieldsList", "sequential", "jdbc", "query" })
    void deferredBinaryBindingsAreIndependentAndSingleInputsStayLazy(final String path) throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final byte[] bytes = { 2, 3, 5 };
        final InputStream shared = new ByteArrayInputStream(bytes);
        final InputStream other = new ByteArrayInputStream(bytes);
        final InputStream[] values = { shared, other, shared };
        final List<String> names = List.of("a", "b", "a");
        switch (path) {
            case "typedArray" -> new PreparedQuery(stmt).setParametersFrom(4, values);
            case "typedList" -> new PreparedQuery(stmt).setParametersFrom(4, Arrays.asList(values), InputStream.class);
            case "fieldsArray" -> Jdbc.BiParametersSetter.forArray(names, Row.class).accept(stmt, values);
            case "fieldsList" -> Jdbc.BiParametersSetter.<InputStream> forList(names, Row.class).accept(stmt, List.of(values));
            case "sequential" -> Jdbc.BiParametersSetter.<InputStream> forList(names, Row.class).accept(stmt, new LinkedList<>(List.of(values)));
            case "jdbc" -> JdbcUtil.setParameters(ParsedSql.parse("SELECT ?, ?, ?"), stmt, values);
            case "query" -> new PreparedQuery(stmt).setParameters(List.of(values));
            default -> throw new AssertionError(path);
        }
        final ArgumentCaptor<InputStream> inputs = ArgumentCaptor.forClass(InputStream.class);
        verify(stmt, times(3)).setBinaryStream(anyInt(), inputs.capture());
        verify(stmt).setBinaryStream(path.startsWith("typed") ? 5 : 2, other);
        assertSame(shared, values[0]);
        assertSame(shared, values[2]);
        assertEquals(bytes.length, other.available());
        for (final InputStream bound : inputs.getAllValues()) {
            assertArrayEquals(bytes, bound.readAllBytes());
        }
    }

    @Test
    void aClosedQueryOrStatementDoesNotConsumeRepeatedInput() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final PreparedQuery query = new PreparedQuery(stmt);
        query.close();
        final InputStream input = new ByteArrayInputStream(new byte[] { 9 });
        assertThrows(IllegalStateException.class, () -> query.setParameters(List.of(input, input)));
        when(stmt.isClosed()).thenReturn(true);
        assertThrows(SQLException.class, () -> JdbcUtil.setParameters(ParsedSql.parse("SELECT ?, ?"), stmt, new Object[] { input, input }));
        assertEquals(9, input.read());
    }

    @ParameterizedTest
    @ValueSource(ints = { 3, 4, 5, 6, 7, 8, 9 })
    void fixedAritySettersKeepEveryPositionInOrder(final int size) throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final PreparedQuery query = new PreparedQuery(stmt);
        final Reader shared = new StringReader("x");
        final PreparedQuery result = switch (size) {
            case 3 -> query.setParameters(shared, 2, shared);
            case 4 -> query.setParameters(shared, 2, 3, shared);
            case 5 -> query.setParameters(shared, 2, 3, 4, shared);
            case 6 -> query.setParameters(shared, 2, 3, 4, 5, shared);
            case 7 -> query.setParameters(shared, 2, 3, 4, 5, 6, shared);
            case 8 -> query.setParameters(shared, 2, 3, 4, 5, 6, 7, shared);
            case 9 -> query.setParameters(shared, 2, 3, 4, 5, 6, 7, 8, shared);
            default -> throw new AssertionError(size);
        };
        assertSame(query, result);
        final ArgumentCaptor<Reader> copies = ArgumentCaptor.forClass(Reader.class);
        verify(stmt, times(2)).setCharacterStream(anyInt(), copies.capture());
        verify(stmt).setCharacterStream(1, copies.getAllValues().getFirst());
        verify(stmt).setCharacterStream(size, copies.getAllValues().getLast());
        for (final Reader copy : copies.getAllValues()) {
            assertEquals('x', copy.read());
        }
        for (int i = 2; i < size; i++) {
            verify(stmt).setInt(i, i);
        }
    }

    @Test
    void aFailedReadOnABareStatementLeavesCleanupToItsCaller() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final IOException read = new IOException("read failed");
        final InputStream input = new InputStream() {
            @Override
            public int read() throws IOException {
                throw read;
            }
        };
        final SQLException failure = assertThrows(SQLException.class,
                () -> JdbcUtil.setParameters(ParsedSql.parse("SELECT ?, ?"), stmt, new Object[] { input, input }));
        assertSame(read, failure.getCause());
        verify(stmt, never()).close();
    }

    @Test
    void anUnusedArgumentDoesNotForceBuffering() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final InputStream input = new ByteArrayInputStream(new byte[] { 9 });
        JdbcUtil.setParameters(ParsedSql.parse("SELECT ?"), stmt, new Object[] { input, input });
        verify(stmt).setBinaryStream(1, input);
        verify(stmt, never()).isClosed();
        assertEquals(9, input.read());
    }

    @ParameterizedTest
    @ValueSource(strings = { "array", "list", "fixed" })
    void aReadFailureClosesTheQueryAndKeepsAnyCleanupFailure(final String path) throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final IOException read = new IOException("reader failed");
        final IllegalStateException cleanup = new IllegalStateException("cleanup");
        final PreparedQuery query = new PreparedQuery(stmt).onClose(() -> {
            throw cleanup;
        });
        final InputStream input = new InputStream() {
            @Override
            public int read() throws IOException {
                throw read;
            }

            @Override
            public void close() {
                throw new AssertionError("the caller owns the input");
            }
        };
        final SQLException failure = assertThrows(SQLException.class, () -> {
            switch (path) {
                case "array" -> query.setParameters(new Object[] { input, input });
                case "list" -> query.setParameters(List.of(input, input));
                case "fixed" -> query.setParameters(input, 1, input);
                default -> throw new AssertionError(path);
            }
        });
        assertSame(read, failure.getCause());
        assertArrayEquals(new Throwable[] { cleanup }, failure.getSuppressed());
        verify(stmt).close();
    }

    @Test
    void rawStatementOpenCheckToleratesOnlyUnsupportedOperations() throws Exception {
        for (final Throwable unsupported : List.of(new SQLFeatureNotSupportedException(), new SQLException("unsupported", "0A000"),
                new UnsupportedOperationException(), new AbstractMethodError())) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            when(stmt.isClosed()).thenThrow(unsupported);
            final InputStream input = new ByteArrayInputStream(new byte[] { 9 });
            JdbcUtil.setParameters(ParsedSql.parse("SELECT ?, ?"), stmt, new Object[] { input, input });
            final ArgumentCaptor<InputStream> copies = ArgumentCaptor.forClass(InputStream.class);
            verify(stmt, times(2)).setBinaryStream(anyInt(), copies.capture());
            for (final InputStream copy : copies.getAllValues()) {
                assertEquals(9, copy.read());
            }
            verify(stmt, never()).close();
        }
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final InputStream input = new ByteArrayInputStream(new byte[] { 9 });
        final SQLException unconnected = new SQLException("connection lost", "08006");
        when(stmt.isClosed()).thenThrow(unconnected);
        assertSame(unconnected,
                assertThrows(SQLException.class, () -> JdbcUtil.setParameters(ParsedSql.parse("SELECT ?, ?"), stmt, new Object[] { input, input })));
        assertEquals(9, input.read());
    }

    @Tag("integration")
    @Test
    void consecutiveBatchRowsUseDifferentReplays() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:positional_batch_" + System.nanoTime());
        try (Connection conn = ds.getConnection();
             Statement statement = conn.createStatement()) {
            statement.execute("CREATE TABLE inputs (a VARCHAR, b VARCHAR)");
            final Reader first = new StringReader("first");
            final Reader second = new StringReader("second");
            JdbcUtil.prepareQuery(conn, "INSERT INTO inputs VALUES (?, ?)")
                    .addBatchParameters(List.of(List.of(first, first), List.of(second, second)))
                    .batchUpdate();
            try (ResultSet rs = statement.executeQuery("SELECT a, b FROM inputs ORDER BY a")) {
                assertTrue(rs.next());
                assertEquals("first", rs.getString(2));
                assertTrue(rs.next());
                assertEquals("second", rs.getString(2));
                assertFalse(rs.next());
            }
        }
    }
}
