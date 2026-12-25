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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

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
import com.landawn.abacus.util.u;

class PositionalBindingsTest extends TestBase {

    private static final String UPDATE = "UPDATE inputs SET a = ?, score = ?, b = ?";

    private final PreparedStatement statement = mock(PreparedStatement.class);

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

    // =========================================================================
    // add(), addUnwrapped() & Stream Deferral
    // =========================================================================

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
    void anUnusedArgumentDoesNotForceBuffering() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final InputStream input = new ByteArrayInputStream(new byte[] { 9 });
        JdbcUtil.setParameters(ParsedSql.parse("SELECT ?"), stmt, new Object[] { input, input });
        verify(stmt).setBinaryStream(1, input);
        verify(stmt, never()).isClosed();
        assertEquals(9, input.read());
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void singleBindingPreservesPropertyAndHolderConversions(final boolean named) throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:single_input_" + System.nanoTime());
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE inputs (id BIGINT PRIMARY KEY, a VARCHAR)");
            stmt.execute("INSERT INTO inputs VALUES (1, NULL), (2, NULL)");
            final InputDao dao = JdbcUtil.createDao(InputDao.class, ds);
            assertEquals(1, dao.update("a", new StringReader("one"), Filters.expr("id = 1")));

            final var condition = Filters.eq("a", Optional.of(new StringReader("one")));
            try (AbstractQuery<?, ?> query = named ? dao.prepareNamedQuery(List.of("id"), condition) : dao.prepareQuery(List.of("id"), condition)) {
                assertEquals(1L, query.queryForLong().get());
            }
        }
    }

    // =========================================================================
    // addList() & End-to-End Stream Replay
    // =========================================================================

    @Test
    void addList_mixedArraysAndCollections_bindInOrderFromTheRequestedIndex() throws SQLException {
        try (PreparedQuery query = new PreparedQuery(statement)) {
            final PositionalBindings bindings = new PositionalBindings(query, 3);
            bindings.addList(null);
            bindings.addList(new int[0]);
            assertEquals(3, bindings.nextIndex());

            bindings.addList(new long[] { Long.MIN_VALUE, Long.MAX_VALUE });
            bindings.addList(new double[] { -0.0, 1.5 });
            bindings.addList(new int[] { 41 });
            bindings.addList(new String[] { null, "text" });
            bindings.addList(new Object[] { 17, null, 19L });
            bindings.addList(new boolean[] { true, false });
            bindings.addList(List.of("tail"));
            bindings.finish();

            assertEquals(16, bindings.nextIndex());
            final InOrder order = inOrder(statement);
            order.verify(statement).setLong(3, Long.MIN_VALUE);
            order.verify(statement).setLong(4, Long.MAX_VALUE);
            order.verify(statement).setDouble(5, -0.0);
            order.verify(statement).setDouble(6, 1.5);
            order.verify(statement).setInt(7, 41);
            order.verify(statement).setString(8, null);
            order.verify(statement).setString(9, "text");
            order.verify(statement).setInt(10, 17);
            order.verify(statement).setObject(11, null);
            order.verify(statement).setLong(12, 19L);
            order.verify(statement).setBoolean(13, true);
            order.verify(statement).setBoolean(14, false);
            order.verify(statement).setString(15, "tail");
            order.verifyNoMoreInteractions();
        }
    }

    @Test
    void addList_afterAStream_defersEvenPrimitiveArraysAndReplaysTheSource() throws Exception {
        final PositionalBindings bindings = new PositionalBindings(statement);
        final byte[] payload = { 0, 1, -1 };
        final InputStream input = new ByteArrayInputStream(payload);
        bindings.addList(new Object[] { input, 7 });
        bindings.addList(new long[] { 9L });
        bindings.addList(new double[] { 2.5 });
        bindings.addList(new String[] { null, "middle" });
        bindings.addList(List.of(input));
        assertEquals(8, bindings.nextIndex());
        verifyNoInteractions(statement);

        bindings.finish();

        final ArgumentCaptor<InputStream> inputs = ArgumentCaptor.forClass(InputStream.class);
        final InOrder order = inOrder(statement);
        order.verify(statement).setBinaryStream(eq(1), inputs.capture());
        order.verify(statement).setInt(2, 7);
        order.verify(statement).setLong(3, 9L);
        order.verify(statement).setDouble(4, 2.5);
        order.verify(statement).setString(5, null);
        order.verify(statement).setString(6, "middle");
        order.verify(statement).setBinaryStream(eq(7), inputs.capture());
        order.verifyNoMoreInteractions();
        assertNotSame(inputs.getAllValues().getFirst(), inputs.getAllValues().getLast());
        for (final InputStream replay : inputs.getAllValues()) {
            assertArrayEquals(payload, replay.readAllBytes());
        }
    }

    @Test
    void addListAndHolderWrappedStreams_directDeferredAndAliasedReplay() throws Exception {
        final PreparedStatement ps = mock(PreparedStatement.class);
        final Map<Integer, String> capturedStreams = new LinkedHashMap<>();
        doAnswer(inv -> {
            final int idx = inv.getArgument(0);
            capturedStreams.put(idx, new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
            return null;
        }).when(ps).setBinaryStream(anyInt(), any(InputStream.class));

        final InputStream shared = new ByteArrayInputStream("pos-shared".getBytes(StandardCharsets.UTF_8));
        final PositionalBindings bindings = new PositionalBindings(ps);
        bindings.addList(new String[] { "before1", "before2" }); // direct path (pending == null)
        bindings.add(Optional.of(shared)); // triggers pending + unwraps Optional
        bindings.addList(new String[] { "after1", null }); // deferred String[] path (pending != null)
        bindings.add(u.Nullable.of(shared)); // aliased with position 3
        bindings.finish();

        verify(ps).setString(1, "before1");
        verify(ps).setString(2, "before2");
        assertEquals("pos-shared", capturedStreams.get(3));
        verify(ps).setString(4, "after1");
        verify(ps).setString(5, null);
        assertEquals("pos-shared", capturedStreams.get(6));
    }

    @Test
    @SuppressWarnings("unchecked")
    void add_runtimeTypeLookupFailure_doesNotPoisonLastClassCache() throws SQLException {
        final PreparedStatement ps = mock(PreparedStatement.class);
        final PositionalBindings bindings = new PositionalBindings(ps);
        bindings.add("first");
        verify(ps).setString(1, "first");

        final FlakyTypeValue value = new FlakyTypeValue();
        final RuntimeException transientFailure = new RuntimeException("transient lookup failure");
        final Type<Object> stubType = mock(Type.class);
        final AtomicInteger lookupCalls = new AtomicInteger();

        try (MockedStatic<Type> types = Mockito.mockStatic(Type.class, Mockito.CALLS_REAL_METHODS)) {
            types.when(() -> Type.of(FlakyTypeValue.class)).thenAnswer(inv -> {
                if (lookupCalls.incrementAndGet() == 1) {
                    throw transientFailure;
                }
                return stubType;
            });

            // First call throws; lastClass must NOT be updated to FlakyTypeValue.class.
            assertSame(transientFailure, assertThrows(RuntimeException.class, () -> bindings.add(value)));

            // Second call retries lookup and binds with the resolved type instead of reusing StringType.
            bindings.add(value);
            // Third call hits the now-valid lastClass cache without another Type.of lookup.
            bindings.add(value);
        }

        assertEquals(2, lookupCalls.get());
        verify(stubType).set(ps, 2, value);
        verify(stubType).set(ps, 3, value);
    }

    private static final class FlakyTypeValue {
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "jdbc", "array", "list", "fixed", "dao", "fragment", "expand", "expandLast", "multiple", "daoArray", "daoList", "bean", "map",
            "where", "whereMap", "dataset", "datasetColumns", "datasetFilter", "datasetTypes" })
    void sharedReaderSurvivesAnEagerDriver(final String path) throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:positional_" + System.nanoTime());
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE inputs (id BIGINT PRIMARY KEY, a VARCHAR, b VARCHAR, score INT)");
            stmt.execute("INSERT INTO inputs VALUES (1, NULL, 'shared', 0)");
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
            try (ResultSet rs = stmt.executeQuery("SELECT a, b, score FROM inputs")) {
                assertTrue(rs.next());
                assertEquals("shared", rs.getString(1));
                assertEquals("shared", rs.getString(2));
                assertEquals(7, rs.getInt(3));
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void selectedIdAndPayloadReplayOneReaderInTheWhereClause(final int batchSize) throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:reader_keys_" + System.nanoTime());
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE reader_keys (id VARCHAR PRIMARY KEY, payload VARCHAR)");
            stmt.execute("INSERT INTO reader_keys VALUES ('one', NULL), ('two', NULL)");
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
            try (ResultSet rows = stmt.executeQuery("SELECT COUNT(*) FROM reader_keys WHERE payload = id")) {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
        }
    }

    // =========================================================================
    // finish() & finishRow()
    // =========================================================================

    @Test
    void finish_isIdempotentAndReleasesDeferredBindings() throws SQLException {
        final PositionalBindings bindings = new PositionalBindings(statement);
        final InputStream input = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        bindings.add(input);
        bindings.add(42);
        verifyNoInteractions(statement);

        bindings.finish();
        bindings.finish();

        verify(statement, times(1)).setBinaryStream(eq(1), any(InputStream.class));
        verify(statement, times(1)).setInt(2, 42);
    }

    @Test
    void finishRow_resetsIndexAndClearsPendingEvenWhenFinishThrows() throws SQLException {
        final SQLException failure = new SQLException("bind failed");
        doThrow(failure).when(statement).setBinaryStream(anyInt(), any(InputStream.class));
        final PositionalBindings bindings = new PositionalBindings(statement);
        bindings.add(new ByteArrayInputStream(new byte[] { 7 }));
        bindings.add("tail");
        assertEquals(3, bindings.nextIndex());

        assertSame(failure, assertThrows(SQLException.class, bindings::finishRow));
        assertEquals(1, bindings.nextIndex());

        bindings.add("next-row");
        verify(statement).setString(1, "next-row");
    }

    @Tag("integration")
    @Test
    void consecutiveBatchRowsUseDifferentReplays() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:positional_batch_" + System.nanoTime());
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE inputs (a VARCHAR, b VARCHAR)");
            final Reader first = new StringReader("first");
            final Reader second = new StringReader("second");
            JdbcUtil.prepareQuery(conn, "INSERT INTO inputs VALUES (?, ?)")
                    .addBatchParameters(List.of(List.of(first, first), List.of(second, second)))
                    .batchUpdate();
            try (ResultSet rs = stmt.executeQuery("SELECT a, b FROM inputs ORDER BY a")) {
                assertTrue(rs.next());
                assertEquals("first", rs.getString(2));
                assertTrue(rs.next());
                assertEquals("second", rs.getString(2));
                assertFalse(rs.next());
            }
        }
    }

    // =========================================================================
    // bufferInput() — Closed Statements, Read Failures & Driver Fallbacks
    // =========================================================================

    @Test
    void bufferInput_closedBareStatement_throwsClosedStatementExceptionDirectly() throws SQLException {
        when(statement.isClosed()).thenReturn(true);
        final PositionalBindings bindings = new PositionalBindings(statement);
        final InputStream input = new ByteArrayInputStream(new byte[] { 9 });
        bindings.add(input);
        bindings.add(input);

        final SQLException error = assertThrows(SQLException.class, bindings::finish);
        assertEquals("Cannot buffer repeated parameters for a closed statement", error.getMessage());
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
}
