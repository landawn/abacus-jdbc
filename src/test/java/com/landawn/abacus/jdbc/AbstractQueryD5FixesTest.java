package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.type.TypeFactory;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.stream.Stream;

class AbstractQueryD5FixesTest extends TestBase {

    public static class SampleBean {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    static final class EncodedTestInput extends ByteArrayInputStream {
        EncodedTestInput(final byte[] data) {
            super(data);
        }
    }

    private static final class EncodedTestInputType extends AbstractType<EncodedTestInput> {
        static final AtomicInteger SET_CALLS = new AtomicInteger();

        EncodedTestInputType() {
            super(EncodedTestInput.class.getName());
        }

        @Override
        public Class<EncodedTestInput> javaType() {
            return EncodedTestInput.class;
        }

        @Override
        public EncodedTestInput valueOf(final String str) {
            return str == null ? null : new EncodedTestInput(str.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String stringOf(final EncodedTestInput x) {
            return x == null ? null : "encoded";
        }

        @Override
        public void set(final PreparedStatement stmt, final int columnIndex, final EncodedTestInput parameter) throws SQLException {
            SET_CALLS.incrementAndGet();
            stmt.setString(columnIndex, "custom-encoded");
        }
    }

    static {
        TypeFactory.registerType(EncodedTestInput.class.getCanonicalName(), new EncodedTestInputType());
    }

    @Test
    void f200_untypedHoldersPreserveRuntimeTypesOverflowChecksCustomStreamAndNestedUnwrapping() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Instant now = Instant.parse("2026-05-01T12:00:00Z");
        final SampleBean bean = new SampleBean();
        bean.setName("alice");

        try (PreparedQuery query = new PreparedQuery(stmt)) {
            query.setObject(1, Optional.of(now));
            verify(stmt).setTimestamp(1, Timestamp.from(now));

            // Instant.MAX must still be rejected by Timestamp overflow guard without closing the query.
            assertThrows(IllegalArgumentException.class, () -> query.setObject(1, Optional.of(Instant.MAX)));
            assertFalse(query.isClosed);

            query.setObject(2, Optional.of(bean));
            final ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
            verify(stmt).setString(eq(2), json.capture());
            assertTrue(json.getValue().contains("alice"));

            query.setObject(3, Optional.empty());
            verify(stmt).setObject(3, null);

            // Custom registered stream Type must be invoked without buffering when wrapped in Optional.
            EncodedTestInputType.SET_CALLS.set(0);
            query.setObject(4, Optional.of(new EncodedTestInput(new byte[] { 1, 2 })));
            query.setObjectForIndices(Optional.of(new EncodedTestInput(new byte[] { 3, 4 })), 5, 6);
            assertEquals(3, EncodedTestInputType.SET_CALLS.get());
            verify(stmt).setString(4, "custom-encoded");
            verify(stmt).setString(5, "custom-encoded");
            verify(stmt).setString(6, "custom-encoded");

            // Nested Holder(Optional(stream)) across multiple indices unwraps fully and replays buffered copies.
            final byte[] payload = { 10, 20, 30 };
            query.setObjectForIndices(Holder.of(Optional.of(new ByteArrayInputStream(payload))), 7, 8);
            final ArgumentCaptor<InputStream> streamCaptor = ArgumentCaptor.forClass(InputStream.class);
            verify(stmt).setBinaryStream(eq(7), streamCaptor.capture());
            verify(stmt).setBinaryStream(eq(8), streamCaptor.capture());
            for (final InputStream is : streamCaptor.getAllValues()) {
                assertArrayEquals(payload, is.readAllBytes());
            }

            // Cyclic Holder must fail cleanly without infinite looping.
            final Holder<Object> cyclic = new Holder<>();
            cyclic.setValue(cyclic);
            assertThrows(IllegalArgumentException.class, () -> query.setObject(9, cyclic));
            assertThrows(IllegalArgumentException.class, () -> query.setObjectForIndices(cyclic, 9, 10));

            // Single-value addBatchParameters(Iterator) must also resolve untyped holders.
            query.addBatchParameters(List.<Object> of(Optional.of(now), Holder.of(Optional.of(bean))).iterator());
            verify(stmt, times(2)).setTimestamp(1, Timestamp.from(now));
            verify(stmt, times(2)).addBatch();
        }
    }

    @Test
    void f200_mutableNestedHolderIsObservedOnceWithUnwrappedValue() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Blob blob = mock(Blob.class);
        final List<Object> observed = new ArrayList<>();
        try (PreparedQuery query = new PreparedQuery(stmt)) {
            query.bindingObserver = observed::add;
            query.setObject(1, Holder.of(Holder.of(blob)));
        }
        assertEquals(1, observed.size());
        assertSame(blob, observed.get(0));
        verify(stmt).setBlob(1, blob);
    }

    @Test
    void f203_query2ResultSetsFreesHandlesBeforeClosingStatementAndConnectionOnDrainFailure() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final DatabaseMetaData dbMeta = mock(DatabaseMetaData.class);
        final Array array = mock(Array.class);

        final ResultSet rs1 = mock(ResultSet.class);
        final ResultSetMetaData m1 = mock(ResultSetMetaData.class);
        when(rs1.getMetaData()).thenReturn(m1);
        when(m1.getColumnCount()).thenReturn(1);
        when(m1.getColumnLabel(1)).thenReturn("arr");
        when(rs1.next()).thenReturn(true, false);
        when(rs1.getObject(1)).thenReturn(array);

        final ResultSet rs2 = mock(ResultSet.class);
        final ResultSetMetaData m2 = mock(ResultSetMetaData.class);
        when(rs2.getMetaData()).thenReturn(m2);
        when(m2.getColumnCount()).thenReturn(1);
        when(m2.getColumnLabel(1)).thenReturn("val");
        when(rs2.next()).thenReturn(true, false);
        when(rs2.getObject(1)).thenReturn("ok");

        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(dbMeta);
        when(dbMeta.getDriverName()).thenReturn("MySQL Connector/J");
        when(dbMeta.getDatabaseProductName()).thenReturn("MySQL");
        when(stmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(stmt.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(stmt.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(stmt.execute()).thenReturn(true);
        when(stmt.getResultSet()).thenReturn(rs1, rs2);
        when(stmt.getUpdateCount()).thenReturn(-1);
        when(stmt.getMoreResults()).thenReturn(true).thenThrow(new SQLException("SIGNAL from trailing result"));

        final PreparedQuery query = JdbcUtil.prepareQuery(ds, "SELECT 1");
        assertThrows(SQLException.class, () -> query.query2ResultSets(Jdbc.BiResultExtractor.TO_DATASET, Jdbc.BiResultExtractor.TO_DATASET));

        final InOrder order = inOrder(array, stmt, conn);
        order.verify(array).free();
        order.verify(stmt).close();
        order.verify(conn).close();
    }

    @Test
    void f203_callableQueryFreesOutParamHandleBeforeClosingStatementAndConnectionOnDrainFailure() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final CallableStatement stmt = mock(CallableStatement.class);
        final DatabaseMetaData dbMeta = mock(DatabaseMetaData.class);
        final SQLXML xml = mock(SQLXML.class);

        final ResultSet rs1 = mock(ResultSet.class);
        final ResultSetMetaData m1 = mock(ResultSetMetaData.class);
        when(rs1.getMetaData()).thenReturn(m1);
        when(m1.getColumnCount()).thenReturn(1);
        when(m1.getColumnLabel(1)).thenReturn("val");
        when(rs1.next()).thenReturn(true, false);
        when(rs1.getObject(1)).thenReturn("ok");

        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareCall(anyString())).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(dbMeta);
        when(dbMeta.getDriverName()).thenReturn("MySQL Connector/J");
        when(dbMeta.getDatabaseProductName()).thenReturn("MySQL");
        when(stmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(stmt.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(stmt.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(stmt.execute()).thenReturn(true);
        when(stmt.getResultSet()).thenReturn(rs1);
        when(stmt.getUpdateCount()).thenReturn(-1);
        when(stmt.getMoreResults()).thenThrow(new SQLException("SIGNAL on trailing result"));

        final CallableQuery query = JdbcUtil.prepareCallableQuery(ds, "{call proc(?)}");
        final com.landawn.abacus.util.stream.ObjIteratorEx<ResultSet> failingIter = new com.landawn.abacus.util.stream.ObjIteratorEx<>() {
            @Override
            public boolean hasNext() {
                return false;
            }

            @Override
            public ResultSet next() {
                throw new NoSuchElementException();
            }

            @Override
            public void closeResource() {
                throw new com.landawn.abacus.exception.UncheckedSQLException(new SQLException("SIGNAL on trailing result"));
            }
        };

        assertThrows(SQLException.class, () -> query.closeAfterExtraction(failingIter, java.util.Map.of(1, xml), null, null, Jdbc.ResultShape.OTHER));

        final InOrder order = inOrder(xml, stmt, conn);
        order.verify(xml).free();
        order.verify(stmt).close();
        order.verify(conn).close();
    }

    @Test
    void f206_nonCallableMultiResultReadAppliesForwardFetchDirection() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);
        when(stmt.execute()).thenReturn(false);
        when(stmt.getUpdateCount()).thenReturn(-1);

        try (PreparedQuery query = new PreparedQuery(stmt)) {
            query.queryAllResultSets();
        }

        verify(stmt).getFetchDirection();
        verify(stmt).setFetchDirection(ResultSet.FETCH_FORWARD);
        verify(stmt).setFetchDirection(ResultSet.FETCH_REVERSE);
    }

    @Test
    void f207_addBatchParametersFetchesAndCastsBeforeClearParameters() throws SQLException {
        final PreparedStatement stmt1 = mock(PreparedStatement.class);
        final PreparedQuery q1 = new PreparedQuery(stmt1);
        assertThrows(ClassCastException.class, () -> q1.addBatchParameters(List.<Object> of(List.of("a"), "wrong-shape").iterator()));
        verify(stmt1, times(1)).clearParameters();
        verify(stmt1).close();

        final PreparedStatement stmt2 = mock(PreparedStatement.class);
        final PreparedQuery q2 = new PreparedQuery(stmt2);
        assertThrows(ClassCastException.class, () -> q2.addBatchParameters(List.<Object> of(new Object[] { "a" }, "wrong-shape").iterator()));
        verify(stmt2, times(1)).clearParameters();
        verify(stmt2).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void f209_concurrentCloseDoesNotRaceWithResultSetRowIterator(final boolean useBiMapper) throws Exception {
        for (int trial = 0; trial < 20; trial++) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final ResultSet rows = mock(ResultSet.class);
            final ResultSetMetaData meta = mock(ResultSetMetaData.class);
            final AtomicInteger rowIdx = new AtomicInteger();
            when(stmt.executeQuery()).thenReturn(rows);
            when(rows.getMetaData()).thenReturn(meta);
            when(meta.getColumnCount()).thenReturn(1);
            when(meta.getColumnLabel(1)).thenReturn("v");
            when(rows.next()).thenAnswer(inv -> rowIdx.incrementAndGet() <= 500);
            when(rows.getInt(1)).thenAnswer(inv -> rowIdx.get());

            final AtomicBoolean started = new AtomicBoolean();
            final AtomicReference<Throwable> closerErr = new AtomicReference<>();
            final AtomicReference<Throwable> readerErr = new AtomicReference<>();

            try (PreparedQuery query = new PreparedQuery(stmt);
                 Stream<Integer> stream = useBiMapper ? query.stream((rs, labels) -> true, (rs, labels) -> rs.getInt(1))
                         : query.stream(rs -> true, rs -> rs.getInt(1))) {
                final Thread closer = new Thread(() -> {
                    while (!started.get()) {
                        Thread.onSpinWait();
                    }
                    try {
                        stream.close();
                    } catch (final Throwable t) {
                        closerErr.set(t);
                    }
                }, "d5-closer");
                closer.start();

                try {
                    final Iterator<Integer> iter = Stream.iteratorWithoutCloseWarning(stream);
                    while (iter.hasNext()) {
                        started.set(true);
                        iter.next();
                    }
                } catch (final Throwable t) {
                    readerErr.set(t);
                } finally {
                    started.set(true);
                    closer.join();
                }

                assertEquals(null, closerErr.get());
                assertTrue(readerErr.get() == null || readerErr.get() instanceof NoSuchElementException, () -> "Unexpected reader error: " + readerErr.get());
                verify(rows, times(1)).close();
                verify(stmt, times(1)).close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "metadata", "count", "label", "name" })
    void f210_resultExtractorToDatasetStopsBeforeReadingAnyRowWhenClosedDuringMetadata(final String stage) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final PreparedStatement statement = mock(PreparedStatement.class);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(rows);
        when(statement.getUpdateCount()).thenReturn(-1);
        when(rows.next()).thenReturn(true, false);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);

        try (PreparedQuery query = new PreparedQuery(statement);
             Stream<Dataset> stream = query.streamAllResultSets()) {
            switch (stage) {
                case "metadata" -> when(rows.getMetaData()).thenAnswer(invocation -> {
                    stream.close();
                    return metadata;
                });
                case "count" -> when(metadata.getColumnCount()).thenAnswer(invocation -> {
                    stream.close();
                    return 2;
                });
                case "label" -> when(metadata.getColumnLabel(1)).thenAnswer(invocation -> {
                    stream.close();
                    return "";
                });
                case "name" -> when(metadata.getColumnName(1)).thenAnswer(invocation -> {
                    stream.close();
                    return "id";
                });
                default -> throw new AssertionError(stage);
            }

            final Iterator<Dataset> iterator = Stream.iteratorWithoutCloseWarning(stream);
            assertThrows(NoSuchElementException.class, iterator::next);
            assertFalse(iterator.hasNext());
            verify(rows, never()).next();
            verify(rows).close();
            verify(statement).close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void f211_ifExistsOrElseRunsOrElseAfterClosingResultSetAndConnection(final boolean biConsumer) throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final Runnable elseAction = mock(Runnable.class);

        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(conn);
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        final PreparedQuery query = JdbcUtil.prepareQuery(ds, "SELECT 1");
        if (biConsumer) {
            query.ifExistsOrElse((r, labels) -> {
            }, elseAction::run);
        } else {
            query.ifExistsOrElse(r -> {
            }, elseAction::run);
        }

        final InOrder order = inOrder(rs, stmt, conn, elseAction);
        order.verify(rs).close();
        order.verify(stmt).close();
        order.verify(conn).close();
        order.verify(elseAction).run();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void f211_ifExistsOrElseSkipsOrElseWhenClosingEmptyResultSetFails(final boolean biConsumer) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final AtomicBoolean elseRan = new AtomicBoolean();
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);
        doThrow(new SQLException("close failed")).when(rs).close();

        final PreparedQuery query = new PreparedQuery(stmt);
        if (biConsumer) {
            assertThrows(SQLException.class, () -> query.ifExistsOrElse((r, labels) -> {
            }, () -> elseRan.set(true)));
        } else {
            assertThrows(SQLException.class, () -> query.ifExistsOrElse(r -> {
            }, () -> elseRan.set(true)));
        }
        assertFalse(elseRan.get());
    }

    @Test
    void f214_futureTaskExecutorForReturnsSingleInstanceUnderConcurrentCalls() throws Exception {
        final Field cacheField = AbstractQuery.class.getDeclaredField("defaultFutureTaskAsyncExecutor");
        cacheField.setAccessible(true);
        final Object saved = cacheField.get(null);
        final Executor executor = Runnable::run;
        final ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            cacheField.set(null, null);
            final CyclicBarrier barrier = new CyclicBarrier(4);
            final List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> {
                    try {
                        barrier.await();
                    } catch (final InterruptedException | BrokenBarrierException e) {
                        throw new RuntimeException(e);
                    }
                    return AbstractQuery.futureTaskExecutorFor(executor, true);
                }));
            }
            final Object first = futures.get(0).get();
            assertNotNull(first);
            for (int i = 1; i < futures.size(); i++) {
                assertSame(first, futures.get(i).get());
            }
        } finally {
            cacheField.set(null, saved);
            pool.shutdownNow();
        }
    }

    @Test
    void f217_readGeneratedKeysBiRowMapperProvidesUnmodifiableLabelList() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet keys = mock(ResultSet.class);
        final ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(stmt.executeBatch()).thenReturn(new int[] { 1 });
        when(stmt.getGeneratedKeys()).thenReturn(keys);
        when(keys.next()).thenReturn(true, false);
        when(keys.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(meta.getColumnLabel(1)).thenReturn("id");
        when(keys.getLong(1)).thenReturn(99L);

        try (PreparedQuery query = new PreparedQuery(stmt).closeAfterExecution(false)) {
            final List<Long> inserted = query.batchInsert((rs, labels) -> {
                assertThrows(UnsupportedOperationException.class, labels::clear);
                assertThrows(UnsupportedOperationException.class, () -> labels.add("x"));
                return rs.getLong(1);
            });
            assertEquals(List.of(99L), inserted);

            when(keys.next()).thenReturn(true, false);
            final List<Long> updated = query.batchUpdateAndReturnGeneratedKeys((rs, labels) -> {
                assertThrows(UnsupportedOperationException.class, labels::clear);
                assertThrows(UnsupportedOperationException.class, () -> labels.add("x"));
                return rs.getLong(1);
            })._2;
            assertEquals(List.of(99L), updated);
        }
    }

    @Test
    void f213_wrapResultSetIteratorClosesIteratorWhenClosed() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.getUpdateCount()).thenReturn(-1);
        final AtomicBoolean closed = new AtomicBoolean();
        try (PreparedQuery query = new PreparedQuery(stmt).closeAfterExecution(false)) {
            final com.landawn.abacus.util.stream.ObjIteratorEx<ResultSet> iter = new com.landawn.abacus.util.stream.ObjIteratorEx<>() {
                @Override
                public boolean hasNext() {
                    return false;
                }

                @Override
                public ResultSet next() {
                    throw new NoSuchElementException();
                }

                @Override
                public void closeResource() {
                    closed.set(true);
                }
            };
            try (Stream<ResultSet> s = query.wrapResultSetIterator(iter)) {
                assertNotNull(s);
            }
            assertTrue(closed.get());
        }
    }
}
