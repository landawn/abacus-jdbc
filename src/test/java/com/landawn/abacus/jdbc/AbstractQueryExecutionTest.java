package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Array;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLXML;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.AsyncExecutor;
import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple.Tuple2;

class AbstractQueryExecutionTest extends AbstractQueryTestSupport {

    @ParameterizedTest
    @CsvSource({ "false,,", "false,-1,", "false,8,8", "true,,", "true,-1,", "true,8,8" })
    void insert_nullAndDefaultKeysAreAbsentAndOnlyNonNullKeysAreTested(final boolean labeled, final Long key, final Long expected) throws SQLException {
        final ResultSet keys = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(preparedStatement.getGeneratedKeys()).thenReturn(keys);
        when(keys.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("id");
        when(keys.next()).thenReturn(true, false);
        when(keys.getObject(1)).thenReturn(key);
        final Predicate<Object> isDefault = id -> id.equals(-1L);

        final var result = labeled ? query.insert((row, labels) -> {
            assertEquals(List.of("id"), labels);
            return (Long) row.getObject(1);
        }, isDefault) : query.insert(row -> (Long) row.getObject(1), isDefault);

        assertEquals(expected, result.orElse(null));
        verify(keys).close();
        verify(preparedStatement).close();
    }

    // addBatch() must close the statement when the addBatchAction throws, otherwise a
    // fluent chain that fails mid-way (e.g. query.setX(...).addBatch()) leaks the statement
    // because batchUpdate()/closeAfterExecutionIfAllowed() will never run.
    @Test
    public void testAddBatch_ExceptionClosesQuery() throws SQLException {
        doThrow(new SQLException("addBatch failed")).when(preparedStatement).addBatch();

        assertThrows(SQLException.class, () -> query.addBatch());

        verify(preparedStatement).close();
    }

    // Regression: executeQuery() forced FETCH_FORWARD without capturing the driver-default
    // direction first, so closeStatement() couldn't restore it. For pooled PreparedStatements
    // this silently leaked the FETCH_FORWARD setting to the next caller.
    // executeQuery is protected; we exercise it via reflection through a TestQuery instance.
    @Test
    public void testExecuteQuery_CapturesDefaultFetchDirectionForRestoration() throws Exception {
        // Pre-set the "current" fetch direction the driver would report (e.g., FETCH_REVERSE).
        when(preparedStatement.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);

        // Invoke the protected executeQuery via reflection.
        final java.lang.reflect.Method m = AbstractQuery.class.getDeclaredMethod("executeQuery");
        m.setAccessible(true);
        m.invoke(query);

        // The fix captures the prior fetch direction before forcing FORWARD.
        verify(preparedStatement).getFetchDirection();
        verify(preparedStatement).setFetchDirection(ResultSet.FETCH_FORWARD);

        // close() must restore the original FETCH_REVERSE direction. Pre-fix the capture never
        // happened and the restoration in closeStatement was a no-op (default == -1).
        query.close();
        verify(preparedStatement).setFetchDirection(ResultSet.FETCH_REVERSE);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void unsupportedFetchDirectionIsOptionalOnlyForTheImplicitHint(final boolean failGetter) throws SQLException {
        for (final Throwable failure : List.of(new SQLFeatureNotSupportedException(), new UnsupportedOperationException(), new AbstractMethodError())) {
            final PreparedStatement statement = Mockito.mock(PreparedStatement.class);
            final ResultSet rows = Mockito.mock(ResultSet.class);
            when(statement.executeQuery()).thenReturn(rows);
            when(rows.next()).thenReturn(true);

            if (failGetter) {
                when(statement.getFetchDirection()).thenThrow(failure);
            } else {
                when(statement.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);
                doThrow(failure).when(statement).setFetchDirection(ResultSet.FETCH_FORWARD);
            }

            final PreparedQuery reusable = new PreparedQuery(statement).closeAfterExecution(false);
            assertTrue(reusable.exists());
            verify(rows).close();
            assertSame(failure, assertThrows(failure.getClass(), reusable::setFetchDirectionToForward));
            verify(statement, never()).setFetchDirection(ResultSet.FETCH_REVERSE);
            verify(statement).close();
        }
    }

    @Test
    void forwardFetchDirection_skipsNoOpAndCachesUnsupportedGetOrSet() throws SQLException {
        // Already FETCH_FORWARD: skip redundant setFetchDirection(FETCH_FORWARD) and skip restore on close
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet emptyRs = mock(ResultSet.class);
            when(emptyRs.next()).thenReturn(false);
            when(ps.getFetchDirection()).thenReturn(ResultSet.FETCH_FORWARD);
            when(ps.executeQuery()).thenReturn(emptyRs);

            try (PreparedQuery pq = new PreparedQuery(ps).closeAfterExecution(false)) {
                pq.list(rs -> rs.getInt(1));
                pq.list(rs -> rs.getInt(1));
            }
            verify(ps, times(1)).getFetchDirection();
            verify(ps, never()).setFetchDirection(anyInt());
        }

        // Unsupported setFetchDirection: cache isFetchDirectionSet=true so reusable query does not re-probe
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet emptyRs = mock(ResultSet.class);
            when(emptyRs.next()).thenReturn(false);
            when(ps.getFetchDirection()).thenReturn(ResultSet.FETCH_UNKNOWN);
            doThrow(new SQLFeatureNotSupportedException("fetch direction unsupported")).when(ps).setFetchDirection(ResultSet.FETCH_FORWARD);
            when(ps.executeQuery()).thenReturn(emptyRs);

            try (PreparedQuery pq = new PreparedQuery(ps).closeAfterExecution(false)) {
                pq.list(rs -> rs.getInt(1));
                pq.list(rs -> rs.getInt(1));
            }
            verify(ps, times(1)).setFetchDirection(ResultSet.FETCH_FORWARD);
            verify(ps, never()).setFetchDirection(ResultSet.FETCH_UNKNOWN);
        }

        // Unsupported getFetchDirection: cache isFetchDirectionSet=true without retrying
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet emptyRs = mock(ResultSet.class);
            when(emptyRs.next()).thenReturn(false);
            when(ps.getFetchDirection()).thenThrow(new SQLFeatureNotSupportedException("getFetchDirection unsupported"));
            when(ps.executeQuery()).thenReturn(emptyRs);

            try (PreparedQuery pq = new PreparedQuery(ps).closeAfterExecution(false)) {
                pq.list(rs -> rs.getInt(1));
                assertTrue(pq.isFetchDirectionSet);
                pq.list(rs -> rs.getInt(1));
            }
            verify(ps, times(1)).getFetchDirection();
            verify(ps, never()).setFetchDirection(anyInt());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void updateMappersCanReadGeneratedKeysByIndexWithoutMetadata(final boolean batch) throws SQLException {
        final ResultSet keys = Mockito.mock(ResultSet.class);
        when(preparedStatement.getGeneratedKeys()).thenReturn(keys);
        when(keys.getMetaData()).thenThrow(new SQLFeatureNotSupportedException());
        when(keys.next()).thenReturn(true, true, false);
        when(keys.getLong(1)).thenReturn(17L, 18L);
        final Jdbc.BiRowMapper<Long> keyMapper = (row, labels) -> {
            assertTrue(labels.isEmpty());
            return row.getLong(1);
        };

        if (batch) {
            when(preparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
            assertEquals(List.of(17L, 18L), query.batchUpdateAndReturnGeneratedKeys(keyMapper)._2);
        } else {
            when(preparedStatement.executeUpdate()).thenReturn(2);
            assertEquals(List.of(17L, 18L), query.updateAndReturnGeneratedKeys(keyMapper)._2);
        }

        verify(keys).getMetaData();
        verify(keys).close();
        verify(preparedStatement).close();
    }

    @Test
    void updateAndBatchUpdateReturnGeneratedKeys_acceptCovariantMappers() throws SQLException {
        final RowMapper<Integer> rowMapper = rs -> rs.getInt(1);
        final BiRowMapper<Integer> biRowMapper = (rs, labels) -> rs.getInt(1);

        // updateAndReturnGeneratedKeys(RowMapper<? extends T>)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet keys = mockSingleIntResultSet(7);
            when(ps.executeUpdate()).thenReturn(1);
            when(ps.getGeneratedKeys()).thenReturn(keys);

            final Tuple2<Integer, List<Number>> result = new PreparedQuery(ps).updateAndReturnGeneratedKeys(rowMapper);
            assertEquals(1, result._1);
            assertEquals(List.of(7), result._2);
        }

        // updateAndReturnGeneratedKeys(BiRowMapper<? extends T>)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet keys = mockSingleIntResultSet(8);
            when(ps.executeUpdate()).thenReturn(1);
            when(ps.getGeneratedKeys()).thenReturn(keys);

            final Tuple2<Integer, List<Number>> result = new PreparedQuery(ps).updateAndReturnGeneratedKeys(biRowMapper);
            assertEquals(1, result._1);
            assertEquals(List.of(8), result._2);
        }

        // batchUpdateAndReturnGeneratedKeys(RowMapper<? extends T>)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet keys = mockSingleIntResultSet(9);
            when(ps.executeBatch()).thenReturn(new int[] { 1 });
            when(ps.getGeneratedKeys()).thenReturn(keys);

            final Tuple2<int[], List<Number>> result = new PreparedQuery(ps).batchUpdateAndReturnGeneratedKeys(rowMapper);
            assertArrayEquals(new int[] { 1 }, result._1);
            assertEquals(List.of(9), result._2);
        }

        // batchUpdateAndReturnGeneratedKeys(BiRowMapper<? extends T>)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet keys = mockSingleIntResultSet(10);
            when(ps.executeBatch()).thenReturn(new int[] { 1 });
            when(ps.getGeneratedKeys()).thenReturn(keys);

            final Tuple2<int[], List<Number>> result = new PreparedQuery(ps).batchUpdateAndReturnGeneratedKeys(biRowMapper);
            assertArrayEquals(new int[] { 1 }, result._1);
            assertEquals(List.of(10), result._2);
        }
    }

    private static ResultSet mockSingleIntResultSet(final int value) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        final AtomicBoolean closed = new AtomicBoolean();
        doAnswer(inv -> {
            closed.set(true);
            return null;
        }).when(rs).close();
        when(rs.isClosed()).thenAnswer(inv -> closed.get());
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(1);
        when(md.getColumnLabel(1)).thenReturn("id");
        when(rs.next()).thenReturn(true, false);
        when(rs.getInt(1)).thenReturn(value);
        return rs;
    }

    // batchInsert keeps the full key list (one id per row) when at least one key is non-default,
    // so a legitimate explicit id of 0 is preserved and the 1:1 row-to-id correspondence is not broken.
    @Test
    public void testBatchInsert_RowMapper_MixedDefaultIds_ReturnsAll() throws SQLException {
        ResultSet generatedKeys = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeBatch()).thenReturn(new int[] { 1, 1, 1 });
        when(preparedStatement.getGeneratedKeys()).thenReturn(generatedKeys);
        when(generatedKeys.next()).thenReturn(true, true, true, false);
        when(generatedKeys.getLong(1)).thenReturn(10L, 0L, 20L);

        Predicate<Object> isDefault = id -> id == null || (Long) id == 0L;
        List<Long> result = query.batchInsert((Jdbc.RowMapper<Long>) rs -> rs.getLong(1), isDefault);

        assertEquals(List.of(10L, 0L, 20L), result);
    }

    // batchInsert keeps the full key list (one id per row) when at least one key is non-default,
    // so a legitimate explicit id of 0 is preserved and the 1:1 row-to-id correspondence is not broken.
    @Test
    public void testBatchInsert_BiRowMapper_MixedDefaultIds_ReturnsAll() throws SQLException {
        ResultSet generatedKeys = Mockito.mock(ResultSet.class);
        ResultSetMetaData meta = Mockito.mock(ResultSetMetaData.class);
        when(preparedStatement.executeBatch()).thenReturn(new int[] { 1, 1, 1 });
        when(preparedStatement.getGeneratedKeys()).thenReturn(generatedKeys);
        when(generatedKeys.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(meta.getColumnLabel(1)).thenReturn("id");
        when(generatedKeys.next()).thenReturn(true, true, true, false);
        when(generatedKeys.getLong(1)).thenReturn(10L, 0L, 20L);

        Predicate<Object> isDefault = id -> id == null || (Long) id == 0L;
        List<Long> result = query.batchInsert((Jdbc.BiRowMapper<Long>) (rs, cols) -> rs.getLong(1), isDefault);

        assertEquals(List.of(10L, 0L, 20L), result);
    }

    // The after-execution hook of insert/batchInsert (DaoImpl sets an insert's execution mark with it) must run before the
    // statement's parameters/batch are cleared and the SQL log handler runs: it ran after JdbcUtil.executeUpdate/executeBatch
    // returned, so an Error thrown by that cleanup (not swallowed, unlike SQLException/RuntimeException) made the insert look
    // as if it had never executed, and the application-generated ID of a committed row was put back.
    @Test
    public void testInsert_AfterExecutionHookRunsBeforeTheParametersAreCleared() throws SQLException {
        final int[] hookCount = { -1 };
        when(preparedStatement.executeUpdate()).thenReturn(1);
        doThrow(new AssertionError("cleanup failed")).when(preparedStatement).clearParameters();

        final AssertionError e = assertThrows(AssertionError.class,
                () -> query.insert((Jdbc.BiRowMapper<Long>) (rs, labels) -> rs.getLong(1), id -> id == null, count -> hookCount[0] = count));

        assertEquals("cleanup failed", e.getMessage());
        // The hook receives the update count, so a caller can tell an INSERT of no row from one that returned no key.
        assertEquals(1, hookCount[0], "the hook must have run, with the update count, before the parameter cleanup threw");
        final org.mockito.InOrder inOrder = Mockito.inOrder(preparedStatement);
        inOrder.verify(preparedStatement).executeUpdate();
        inOrder.verify(preparedStatement).clearParameters();
        verify(preparedStatement).close();
    }

    @Test
    public void testBatchInsert_AfterExecutionHookRunsBeforeTheBatchIsCleared() throws SQLException {
        final boolean[] hookRan = { false };
        when(preparedStatement.executeBatch()).thenReturn(new int[] { 1 });
        doThrow(new AssertionError("cleanup failed")).when(preparedStatement).clearBatch();

        final AssertionError e = assertThrows(AssertionError.class,
                () -> query.batchInsert((Jdbc.BiRowMapper<Long>) (rs, labels) -> rs.getLong(1), id -> id == null, () -> hookRan[0] = true));

        assertEquals("cleanup failed", e.getMessage());
        assertTrue(hookRan[0], "the hook must have run before the batch cleanup threw");
        final org.mockito.InOrder inOrder = Mockito.inOrder(preparedStatement);
        inOrder.verify(preparedStatement).executeBatch();
        inOrder.verify(preparedStatement).clearBatch();
        verify(preparedStatement).close();
    }

    record GenKey(long seq, String code) {
    }

    private static ResultSet generatedKeyRows(final boolean twoRows) throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData meta = Mockito.mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(meta.getColumnLabel(1)).thenReturn("seq");
        when(rs.next()).thenReturn(true, twoRows, false);
        when(rs.getLong(1)).thenReturn(7L, 8L);
        return rs;
    }

    // A key built by a custom extractor whose type declares no ID property (a record/bean such as GenKey) is a real key,
    // not a "default id": the public insert/batchInsert overloads used to drop it (Optional.empty() / an empty list).
    @Test
    public void testInsertAndBatchInsert_KeyTypeWithoutIdPropertiesIsReturned() throws SQLException {
        when(preparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
        final ResultSet insertKeys = generatedKeyRows(false);
        final ResultSet biInsertKeys = generatedKeyRows(false);
        final ResultSet batchKeys = generatedKeyRows(true);
        final ResultSet biBatchKeys = generatedKeyRows(true);
        when(preparedStatement.getGeneratedKeys()).thenReturn(insertKeys, biInsertKeys, batchKeys, biBatchKeys);

        assertEquals(new GenKey(7L, "A"), new TestQuery(preparedStatement).insert(rs -> new GenKey(rs.getLong(1), "A")).get());
        assertEquals(new GenKey(7L, "A"), new TestQuery(preparedStatement).insert((rs, labels) -> new GenKey(rs.getLong(1), "A")).get());
        assertEquals(List.of(new GenKey(7L, "A"), new GenKey(8L, "A")), new TestQuery(preparedStatement).batchInsert(rs -> new GenKey(rs.getLong(1), "A")));
        assertEquals(List.of(new GenKey(7L, "A"), new GenKey(8L, "A")),
                new TestQuery(preparedStatement).batchInsert((rs, labels) -> new GenKey(rs.getLong(1), "A")));
    }

    // batchInsert(RowMapper, Predicate): all IDs are null → returns empty list (L8961)
    @Test
    public void testBatchInsert_RowMapper_AllNullIds_ReturnsEmptyList() throws SQLException {
        ResultSet generatedKeys = Mockito.mock(ResultSet.class);
        when(preparedStatement.executeBatch()).thenReturn(new int[] { 1 });
        when(preparedStatement.getGeneratedKeys()).thenReturn(generatedKeys);
        when(generatedKeys.next()).thenReturn(true, false);

        @SuppressWarnings("unchecked")
        Predicate<Object> isDefault = id -> id == null;
        List<?> result = query.batchInsert((Jdbc.RowMapper<Long>) rs -> null, isDefault);
        assertEquals(0, result.size());
    }

    // batchInsert(BiRowMapper, Predicate): all IDs are null → returns empty list (L9001)
    @Test
    public void testBatchInsert_BiRowMapper_AllNullIds_ReturnsEmptyList() throws SQLException {
        ResultSet generatedKeys = Mockito.mock(ResultSet.class);
        ResultSetMetaData meta = Mockito.mock(ResultSetMetaData.class);
        when(preparedStatement.executeBatch()).thenReturn(new int[] { 1 });
        when(preparedStatement.getGeneratedKeys()).thenReturn(generatedKeys);
        when(generatedKeys.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(meta.getColumnLabel(1)).thenReturn("id");
        when(generatedKeys.next()).thenReturn(true, false);

        @SuppressWarnings("unchecked")
        Predicate<Object> isDefault = id -> id == null;
        List<?> result = query.batchInsert((Jdbc.BiRowMapper<Long>) (rs, cols) -> null, isDefault);
        assertEquals(0, result.size());
    }

    @Test
    void readGeneratedKeysBiRowMapperProvidesUnmodifiableLabelList() throws SQLException {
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

        try (PreparedQuery pq = new PreparedQuery(stmt).closeAfterExecution(false)) {
            final List<Long> inserted = pq.batchInsert((rs, labels) -> {
                assertThrows(UnsupportedOperationException.class, labels::clear);
                assertThrows(UnsupportedOperationException.class, () -> labels.add("x"));
                return rs.getLong(1);
            });
            assertEquals(List.of(99L), inserted);

            when(keys.next()).thenReturn(true, false);
            final List<Long> updated = pq.batchUpdateAndReturnGeneratedKeys((rs, labels) -> {
                assertThrows(UnsupportedOperationException.class, labels::clear);
                assertThrows(UnsupportedOperationException.class, () -> labels.add("x"));
                return rs.getLong(1);
            })._2;
            assertEquals(List.of(99L), updated);
        }
    }

    @Test
    void nonCallableMultiResultReadAppliesForwardFetchDirection() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);
        when(stmt.execute()).thenReturn(false);
        when(stmt.getUpdateCount()).thenReturn(-1);

        try (PreparedQuery pq = new PreparedQuery(stmt)) {
            pq.queryAllResultSets();
        }

        verify(stmt).getFetchDirection();
        verify(stmt).setFetchDirection(ResultSet.FETCH_FORWARD);
        verify(stmt).setFetchDirection(ResultSet.FETCH_REVERSE);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void ifExistsOrElseRunsOrElseAfterClosingResultSetAndConnection(final boolean biConsumer) throws SQLException {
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

        final PreparedQuery pq = JdbcUtil.prepareQuery(ds, "SELECT 1");
        if (biConsumer) {
            pq.ifExistsOrElse((r, labels) -> {
            }, elseAction::run);
        } else {
            pq.ifExistsOrElse(r -> {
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
    void ifExistsOrElseSkipsOrElseWhenClosingEmptyResultSetFails(final boolean biConsumer) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final AtomicBoolean elseRan = new AtomicBoolean();
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);
        doThrow(new SQLException("close failed")).when(rs).close();

        final PreparedQuery pq = new PreparedQuery(stmt);
        if (biConsumer) {
            assertThrows(SQLException.class, () -> pq.ifExistsOrElse((r, labels) -> {
            }, () -> elseRan.set(true)));
        } else {
            assertThrows(SQLException.class, () -> pq.ifExistsOrElse(r -> {
            }, () -> elseRan.set(true)));
        }
        assertFalse(elseRan.get());
    }

    // -------------------------------------------------------------------------
    // Drain & batch element type resolution
    // -------------------------------------------------------------------------

    private static PreparedStatement reusableStatementWithTrailingResults(final Answer<Boolean> isClosed) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(stmt.execute()).thenReturn(true);
        when(stmt.getResultSet()).thenReturn(rs);
        when(stmt.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true);
        when(stmt.getUpdateCount()).thenReturn(-1);
        when(stmt.getMoreResults()).thenReturn(false);
        when(stmt.isClosed()).thenAnswer(isClosed);
        return stmt;
    }

    @Test
    void isClosedFailureDuringTheDrainCountsAsNotClosed() throws SQLException {
        final List<Throwable> isClosedFailures = List.of(new SQLFeatureNotSupportedException("isClosed"), new AbstractMethodError("isClosed"),
                new java.io.IOException("undeclared"));

        for (final Throwable isClosedFailure : isClosedFailures) {
            final PreparedStatement stmt = reusableStatementWithTrailingResults(inv -> {
                throw isClosedFailure;
            });
            final TestQuery q = new TestQuery(stmt).closeAfterExecution(false);

            final Tuple2<Object, Object> result = q.query2ResultSets((rs, columnLabels) -> 1, (rs, columnLabels) -> 2);

            assertEquals(1, result._1, isClosedFailure.toString());
            assertEquals(2, result._2, isClosedFailure.toString());
            assertFalse(q.isClosed);
            verify(stmt).getMoreResults();

            final PreparedStatement streamStmt = reusableStatementWithTrailingResults(inv -> {
                throw isClosedFailure;
            });
            final TestQuery streamQuery = new TestQuery(streamStmt).closeAfterExecution(false);

            try (com.landawn.abacus.util.stream.Stream<Object> stream = streamQuery.streamAllResultSets((rs, columnLabels) -> (Object) 1)) {
                assertEquals(1, stream.limit(1).count(), isClosedFailure.toString());
            }

            verify(streamStmt).getMoreResults();
            assertFalse(streamQuery.isClosed);
        }
    }

    @Test
    void isClosedReportingClosedSkipsTheDrain() throws SQLException {
        final PreparedStatement stmt = reusableStatementWithTrailingResults(inv -> true);
        final TestQuery q = new TestQuery(stmt).closeAfterExecution(false);

        q.query2ResultSets((rs, columnLabels) -> 1, (rs, columnLabels) -> 2);

        verify(stmt, never()).getMoreResults();
    }

    @Test
    void interruptedIsClosedRestoresTheInterruptStatus() throws SQLException {
        final PreparedStatement stmt = reusableStatementWithTrailingResults(inv -> {
            throw new InterruptedException("isClosed");
        });
        final TestQuery q = new TestQuery(stmt).closeAfterExecution(false);

        try {
            q.query2ResultSets((rs, columnLabels) -> 1, (rs, columnLabels) -> 2);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }

        verify(stmt).getMoreResults();
    }

    @Test
    void virtualMachineErrorFromIsClosedPropagates() throws SQLException {
        final StackOverflowError vmError = new StackOverflowError("isClosed");
        final PreparedStatement stmt = reusableStatementWithTrailingResults(inv -> {
            throw vmError;
        });
        final TestQuery q = new TestQuery(stmt).closeAfterExecution(false);

        assertSame(vmError, assertThrows(StackOverflowError.class, () -> q.query2ResultSets((rs, columnLabels) -> 1, (rs, columnLabels) -> 2)));
        verify(stmt, never()).getMoreResults();
    }

    public static final class UnresolvableBatchValue {
    }

    @Test
    void batchElementTypeResolutionFailureClosesTheQuery() throws SQLException {
        final IllegalArgumentException runtimeFailure = new IllegalArgumentException("malformed type handler");
        final java.io.IOException undeclaredFailure = new java.io.IOException("undeclared");

        for (final Throwable failure : new Throwable[] { runtimeFailure, undeclaredFailure }) {
            for (int overload = 0; overload < 4; overload++) {
                final PreparedStatement stmt = mock(PreparedStatement.class);
                final LinkageError closeFailure = new LinkageError("close failed " + overload);
                doThrow(closeFailure).when(stmt).close();
                final TestQuery q = new TestQuery(stmt);
                final int o = overload;
                final List<UnresolvableBatchValue> values = List.of(new UnresolvableBatchValue());

                try (MockedStatic<Type> types = Mockito.mockStatic(Type.class, Mockito.CALLS_REAL_METHODS)) {
                    types.when(() -> Type.of(UnresolvableBatchValue.class)).thenAnswer(inv -> {
                        throw failure;
                    });

                    final Throwable thrown = assertThrows(Throwable.class, () -> {
                        switch (o) {
                            case 0 -> q.addBatchParameters(values, UnresolvableBatchValue.class);
                            case 1 -> q.addBatchParameters(List.<UnresolvableBatchValue> of(), UnresolvableBatchValue.class);
                            case 2 -> q.addBatchParameters(values.iterator(), UnresolvableBatchValue.class);
                            default -> q.addBatchParameters(Collections.<UnresolvableBatchValue> emptyIterator(), UnresolvableBatchValue.class);
                        }
                    });

                    assertSame(failure, thrown, "overload " + o);
                }

                assertTrue(q.isClosed, "overload " + overload);
                verify(stmt).close();
                verify(stmt, never()).setObject(anyInt(), any());
                verify(stmt, never()).addBatch();
                assertTrue(Arrays.asList(failure.getSuppressed()).contains(closeFailure), "overload " + overload);
            }
        }
    }

    @Test
    void addBatchParameters_emptyCollection_resolvesDeclaredTypeEagerly() throws SQLException {
        // 1) Valid class on empty collection stays open and adds no batch rows.
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final PreparedQuery pq = new PreparedQuery(ps);

            assertSame(pq, pq.addBatchParameters(Collections.<String> emptyList(), String.class));
            assertFalse(pq.isClosed);
            verify(ps, never()).addBatch();
            verify(ps, never()).close();
            pq.close();
        }

        // 2) Unresolvable class on empty collection still resolves eagerly, closes query, and suppresses close failures.
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final RuntimeException closeFailure = new RuntimeException("close failed");
            final IllegalArgumentException typeFailure = new IllegalArgumentException("malformed type handler");
            final PreparedQuery pq = new PreparedQuery(ps).onClose(() -> {
                throw closeFailure;
            });

            try (MockedStatic<Type> types = Mockito.mockStatic(Type.class, Mockito.CALLS_REAL_METHODS)) {
                types.when(() -> Type.of(UnresolvableBatchValue.class)).thenThrow(typeFailure);

                final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                        () -> pq.addBatchParameters(Collections.<UnresolvableBatchValue> emptyList(), UnresolvableBatchValue.class));
                assertSame(typeFailure, thrown);
                assertArrayEquals(new Throwable[] { closeFailure }, thrown.getSuppressed());
            }

            assertTrue(pq.isClosed);
            verify(ps).close();
            verify(ps, never()).addBatch();
        }

        // 3) Null class on empty collection fails eagerly and closes query.
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final PreparedQuery pq = new PreparedQuery(ps);

            assertThrows(IllegalArgumentException.class, () -> pq.addBatchParameters(Collections.emptyList(), (Class<String>) null));
            assertTrue(pq.isClosed);
            verify(ps).close();
        }
    }

    // -------------------------------------------------------------------------
    // Async execution, executor wrapper caching & retention
    // -------------------------------------------------------------------------

    @Test
    public void testCloseAllResultsSkipsDrainWhenIterNullAndCloseClearsTransaction() throws Exception {
        query.closeAfterExecution(false);
        query.closeAllResultsAndQueryIfAllowed(null, null);
        verify(preparedStatement, never()).getMoreResults();
        verify(preparedStatement, never()).getUpdateCount();

        query.transaction = mock(TransactionContext.class);
        query.close();
        assertNull(query.transaction);

        final PreparedStatement asyncStmt = mock(PreparedStatement.class);
        when(asyncStmt.getConnection()).thenReturn(mock(Connection.class));
        when(asyncStmt.executeUpdate()).thenReturn(3);
        final TestQuery asyncQuery = new TestQuery(asyncStmt);
        assertEquals(3, asyncQuery.callAsync(AbstractQuery::update).get());
        assertTrue(asyncQuery.isClosed);
    }

    static final class ClosedAfterCheckQuery extends AbstractQuery<PreparedStatement, ClosedAfterCheckQuery> {
        ClosedAfterCheckQuery(final PreparedStatement stmt) {
            super(stmt);
        }

        @Override
        void assertNotClosed() {
            super.assertNotClosed();
            close();
        }
    }

    @Test
    public void testAsyncMethodsRejectAQueryPreparedInATransactionThatWasClosedSinceTheClosedCheck() throws Exception {
        for (int method = 0; method < 4; method++) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final ClosedAfterCheckQuery q = new ClosedAfterCheckQuery(stmt);
            q.transaction = mock(TransactionContext.class);
            final AtomicInteger submitted = new AtomicInteger();
            final Executor executor = task -> {
                submitted.incrementAndGet();
                task.run();
            };
            final AtomicInteger ran = new AtomicInteger();
            final int m = method;

            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> {
                switch (m) {
                    case 0 -> q.callAsync(it -> ran.incrementAndGet());
                    case 1 -> q.callAsync(it -> ran.incrementAndGet(), executor);
                    case 2 -> q.runAsync(it -> ran.incrementAndGet());
                    default -> q.runAsync(it -> ran.incrementAndGet(), executor);
                }
            }, "method " + method);

            assertTrue(thrown.getMessage().contains("already been closed"), thrown.getMessage());
            assertTrue(q.isClosed, "method " + method);
            assertNull(q.transaction, "method " + method);
            assertEquals(0, submitted.get(), "method " + method);
            assertEquals(0, ran.get(), "method " + method);
            verify(stmt).close();
        }
    }

    @Test
    void defaultExecutorWrapperIsReusedForTheSameExecutorAndRebuiltWhenItChanges() {
        final Executor first = Runnable::run;
        final Executor second = Runnable::run;

        final AsyncExecutor firstWrapper = AbstractQuery.futureTaskExecutorFor(first, true);
        assertSame(firstWrapper, AbstractQuery.futureTaskExecutorFor(first, true));
        assertSame(first, firstWrapper.getExecutor());

        final AsyncExecutor secondWrapper = AbstractQuery.futureTaskExecutorFor(second, true);
        assertNotSame(firstWrapper, secondWrapper);
        assertSame(second, secondWrapper.getExecutor());
        assertSame(secondWrapper, AbstractQuery.futureTaskExecutorFor(second, true));

        final AsyncExecutor ownWrapper = AbstractQuery.futureTaskExecutorFor(second, false);
        assertNotSame(secondWrapper, ownWrapper);
        assertNotSame(ownWrapper, AbstractQuery.futureTaskExecutorFor(second, false));
        assertSame(second, ownWrapper.getExecutor());
        assertSame(secondWrapper, AbstractQuery.futureTaskExecutorFor(second, true));
    }

    @Test
    void futureTaskExecutorForReturnsSingleInstanceUnderConcurrentCalls() throws Exception {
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
    void futureTaskExecutorForReusesEntryPopulatedWhileWaitingForMonitor() throws Exception {
        final Field cacheField = AbstractQuery.class.getDeclaredField("defaultFutureTaskAsyncExecutor");
        cacheField.setAccessible(true);
        final Object saved = cacheField.get(null);
        final Executor first = Runnable::run;
        final Executor second = Runnable::run;
        final AtomicReference<AsyncExecutor> workerResult = new AtomicReference<>();
        final AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        try {
            AbstractQuery.futureTaskExecutorFor(first, true);
            final AsyncExecutor expected;
            final Thread worker = new Thread(() -> {
                try {
                    workerResult.set(AbstractQuery.futureTaskExecutorFor(second, true));
                } catch (final Throwable t) {
                    workerFailure.set(t);
                }
            }, "future-task-executor-dcl-worker");
            worker.setDaemon(true);
            synchronized (AbstractQuery.class) {
                worker.start();
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (worker.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                assertEquals(Thread.State.BLOCKED, worker.getState());
                expected = AbstractQuery.futureTaskExecutorFor(second, true);
            }
            worker.join(5000);
            assertFalse(worker.isAlive());
            assertNull(workerFailure.get());
            assertSame(expected, workerResult.get());
        } finally {
            cacheField.set(null, saved);
        }
    }

    @Test
    void callAsyncWithCustomExecutorDoesNotTouchDefaultAsyncExecutor() throws Exception {
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = new Thread(() -> {
            synchronized (JdbcUtil.asyncExecutor) {
                held.countDown();

                try {
                    release.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "default-async-executor-holder");
        holder.setDaemon(true);
        holder.start();
        held.await();

        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                assertEquals(7, query.closeAfterExecution(false).callAsync(q -> 7, Runnable::run).get());
                assertNull(query.runAsync(q -> {
                }, Runnable::run).get());
            });
        } finally {
            release.countDown();
            holder.join(10_000);
        }
    }

    @Test
    void retainedFuturesReleaseQueriesStatementsAndCallbacks(@TempDir final Path directory) throws Exception {
        final Path output = directory.resolve("async-retention.log");
        final String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        final Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(), "-Xmx64m", "-XX:+UseSerialGC",
                "-XX:-DisableExplicitGC", "-cp", System.getProperty("java.class.path"), RetentionProbe.class.getName()).redirectErrorStream(true)
                        .redirectOutput(output.toFile())
                        .start();

        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "Async retention probe did not finish");
            assertEquals(0, process.exitValue(), () -> readOutput(output));
            assertTrue(readOutput(output).contains("ASYNC RETENTION PROBE PASSED"), () -> readOutput(output));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static String readOutput(final Path output) {
        try {
            return Files.readString(output);
        } catch (final Exception e) {
            return e.toString();
        }
    }

    public static final class RetentionProbe {
        private static final List<Object> retainedTasks = new ArrayList<>();
        private static final List<WeakReference<?>> releasedObjects = new ArrayList<>();

        public static void main(final String[] args) throws Exception {
            for (final boolean closeAutomatically : new boolean[] { true, false }) {
                for (int scenario = 0; scenario < 6; scenario++) {
                    submitQuery(scenario, closeAutomatically);
                }
            }

            for (int attempt = 0; attempt < 50 && hasRetainedObject(); attempt++) {
                System.gc();
                Thread.sleep(20);
            }

            if (hasRetainedObject()) {
                throw new AssertionError("A retained completed/cancelled/rejected task still owns its query, statement, or callback");
            }

            Reference.reachabilityFence(retainedTasks);
            System.out.println("ASYNC RETENTION PROBE PASSED");
        }

        private static boolean hasRetainedObject() {
            for (final WeakReference<?> reference : releasedObjects) {
                if (reference.get() != null) {
                    return true;
                }
            }

            return false;
        }

        private static void submitQuery(final int scenario, final boolean closeAutomatically) throws Exception {
            final AtomicInteger closes = new AtomicInteger();
            final PreparedStatement statement = (PreparedStatement) Proxy.newProxyInstance(RetentionProbe.class.getClassLoader(),
                    new Class<?>[] { PreparedStatement.class }, (proxy, method, args) -> {
                        if (method.getName().equals("close")) {
                            closes.incrementAndGet();
                        }

                        return switch (method.getReturnType().getName()) {
                            case "boolean" -> false;
                            case "int" -> 0;
                            case "long" -> 0L;
                            default -> null;
                        };
                    });
            final PreparedQuery pq = new PreparedQuery(statement).closeAfterExecution(closeAutomatically);
            final CapturedAction action = new CapturedAction(scenario == 2);
            releasedObjects.add(new WeakReference<>(pq));
            releasedObjects.add(new WeakReference<>(statement));
            releasedObjects.add(new WeakReference<>(action));

            final AtomicReference<Runnable> scheduled = new AtomicReference<>();
            if (scenario == 5) {
                final RejectedExecutionException rejection = new RejectedExecutionException("rejected");
                try {
                    pq.callAsync(action, task -> {
                        scheduled.set(task);
                        throw rejection;
                    });
                    throw new AssertionError("Submission should fail");
                } catch (final RejectedExecutionException expected) {
                    if (expected != rejection) {
                        throw new AssertionError("Submission failure was replaced", expected);
                    }
                }

                retainedTasks.add(scheduled.get());
                scheduled.get().run();
                if (action.calls != 0) {
                    throw new AssertionError("Rejected callback ran");
                }
            } else {
                final boolean cancelled = scenario >= 3;
                final ContinuableFuture<?> future = scenario == 1 || scenario == 4
                        ? pq.runAsync(q -> action.apply(q), cancelled ? scheduled::set : Runnable::run)
                        : pq.callAsync(action, cancelled ? scheduled::set : Runnable::run);
                retainedTasks.add(future);

                if (cancelled) {
                    if (!future.cancel(false)) {
                        throw new AssertionError("Queued task was not cancelled");
                    }
                    retainedTasks.add(scheduled.get());
                    scheduled.get().run();
                    if (action.calls != 0) {
                        throw new AssertionError("Cancelled callback ran");
                    }
                } else {
                    try {
                        future.get();
                        if (scenario == 2) {
                            throw new AssertionError("Callback failure was lost");
                        }
                    } catch (final ExecutionException failure) {
                        if (scenario != 2 || !(failure.getCause() instanceof SQLException)) {
                            throw failure;
                        }
                    }
                }
            }

            if (closes.get() != (closeAutomatically ? 1 : 0)) {
                throw new AssertionError("Automatic close policy was not respected for scenario " + scenario);
            }
            pq.close();
        }

        private static final class CapturedAction implements Throwables.Function<PreparedQuery, Integer, SQLException> {
            private final boolean fail;
            private int calls;

            CapturedAction(final boolean fail) {
                this.fail = fail;
            }

            @Override
            public Integer apply(final PreparedQuery query) throws SQLException {
                calls++;
                if (fail) {
                    throw new SQLException("callback failure");
                }
                return 7;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Generated key handle cleanup
    // -------------------------------------------------------------------------

    public static final class WithKey {
        @Id
        private Blob id;

        public Blob getId() {
            return id;
        }

        public void setId(final Blob id) {
            this.id = id;
        }
    }

    @Nested
    class GeneratedKeyCleanup {
        private final PreparedStatement statement = mock(PreparedStatement.class);
        private final ResultSet keys = mock(ResultSet.class);
        private final PreparedQuery keyQuery = new PreparedQuery(statement);

        @BeforeEach
        void prepareKeys() throws SQLException {
            when(statement.executeUpdate()).thenReturn(1);
            when(statement.executeBatch()).thenReturn(new int[] { 1, 1 });
            when(statement.getGeneratedKeys()).thenReturn(keys);
            when(keys.next()).thenReturn(true, false);
        }

        @ParameterizedTest
        @ValueSource(strings = { "setter", "holder", "sql-type", "parameters" })
        void anEchoedParameterIsStillOwnedByTheCallerWhenKeyCloseFails(final String binding) throws SQLException {
            final SQLXML xml = mock(SQLXML.class);
            when(keys.getObject(1)).thenReturn(xml);
            final SQLException failure = new SQLException("cursor close");
            doThrow(failure).when(keys).close();

            switch (binding) {
                case "setter" -> keyQuery.setSQLXML(1, xml);
                case "holder" -> keyQuery.setObject(1, Holder.of(xml));
                case "sql-type" -> keyQuery.setObject(1, xml, Types.SQLXML);
                default -> keyQuery.setParameters(new Object[] { xml });
            }
            assertSame(failure, assertThrows(SQLException.class, () -> keyQuery.insert()));
            verify(xml, never()).free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void namedAndCallableInputsSurviveACloseHandlerFailure(final boolean callable) throws SQLException {
            final CallableStatement stmt = mock(CallableStatement.class);
            final SQLXML xml = mock(SQLXML.class);
            when(stmt.executeUpdate()).thenReturn(1);
            when(stmt.getGeneratedKeys()).thenReturn(keys);
            when(keys.getObject(1)).thenReturn(xml);

            final AbstractQuery<?, ?> insert = callable ? new CallableQuery(stmt).setSQLXML("payload", xml)
                    : new NamedQuery(stmt, ParsedSql.parse("INSERT INTO docs VALUES (:payload)")).setObject("payload", xml, Types.SQLXML);
            final IllegalStateException failure = new IllegalStateException("handler");
            insert.onClose(() -> {
                throw failure;
            });
            assertSame(failure, assertThrows(IllegalStateException.class, () -> insert.insert()));
            verify(xml, never()).free();
            JdbcUtil.releaseUndeliveredHandle(xml, failure);
            verify(xml).free();
        }

        @Test
        void batchKeyFailureProtectsTheOriginalInputAndReleasesOtherKeys() throws SQLException {
            final Blob input = mock(Blob.class);
            final Blob owned = mock(Blob.class);
            when(keys.next()).thenReturn(true, true, false);
            when(keys.getBlob(1)).thenReturn(input, owned);
            final SQLException failure = new SQLException("cursor close");
            doThrow(failure).when(keys).close();
            keyQuery.setBlob(1, input).addBatch();
            keyQuery.setBlob(1, mock(Blob.class)).addBatch();

            assertSame(failure, assertThrows(SQLException.class, () -> keyQuery.batchInsert(Jdbc.Columns.ColumnOne.GET_BLOB)));
            verify(input, never()).free();
            verify(owned).free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void daoKeyReaderReleasesUndeliveredBlobKeys(final boolean batch) throws SQLException {
            final var mapper = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, WithKey.class, NamingPolicy.SNAKE_CASE, Blob.class)._1;
            final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
            when(keys.getMetaData()).thenReturn(metadata);
            when(metadata.getColumnCount()).thenReturn(1);
            when(metadata.getColumnLabel(1)).thenReturn("id");
            final Blob key = mock(Blob.class);
            when(keys.getBlob(1)).thenReturn(key);
            final SQLException failure = new SQLException("cursor close");
            doThrow(failure).when(keys).close();

            assertSame(failure, assertThrows(SQLException.class, () -> {
                if (batch) {
                    keyQuery.batchInsert(mapper);
                } else {
                    keyQuery.insert(mapper);
                }
            }));
            verify(key).free();
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void defaultExtractorReleasesTheKeyIfCursorCloseFails(final boolean batch) throws SQLException {
            final Array array = mock(Array.class);
            final SQLException failure = new SQLException("cursor close");
            final SQLException cleanup = new SQLException("free");
            when(keys.getObject(1)).thenReturn(array);
            doThrow(failure).when(keys).close();
            doThrow(cleanup).when(array).free();

            assertSame(failure, assertThrows(SQLException.class, () -> {
                if (batch) {
                    keyQuery.batchInsert();
                } else {
                    keyQuery.insert();
                }
            }));
            assertSame(cleanup, failure.getSuppressed()[0]);
            verify(array).free();
            verify(statement).close();
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void lateAdvanceFailureReleasesARepeatedKeyOnlyOnce(final boolean batch) throws SQLException {
            final Blob key = mock(Blob.class);
            final SQLException failure = new SQLException("advance");
            when(keys.next()).thenReturn(true, true).thenThrow(failure);
            when(keys.getBlob(1)).thenReturn(key);

            assertSame(failure, assertThrows(SQLException.class, () -> {
                if (batch) {
                    keyQuery.batchUpdateAndReturnGeneratedKeys(Jdbc.Columns.ColumnOne.GET_BLOB);
                } else {
                    keyQuery.updateAndReturnGeneratedKeys(Jdbc.Columns.ColumnOne.GET_BLOB);
                }
            }));
            verify(key).free();
            verify(keys, never()).getMetaData();
            verify(keys).close();
        }

        @ParameterizedTest
        @ValueSource(strings = { "insert", "batchInsert", "update", "batchUpdate" })
        void failedQueryCloseReleasesOnlyOwnedColumnsOfCompositeKeys(final String operation) throws SQLException {
            final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
            when(keys.getMetaData()).thenReturn(metadata);
            when(metadata.getColumnCount()).thenReturn(2);
            when(metadata.getColumnLabel(1)).thenReturn("payload");
            when(metadata.getColumnLabel(2)).thenReturn("loan");
            final Blob owned = mock(Blob.class);
            final Blob loan = mock(Blob.class);
            when(keys.getBlob(1)).thenReturn(owned);
            final var mapper = Jdbc.BiRowMapper.builder().get("payload", Jdbc.ColumnGetter.GET_BLOB).get("loan", (rs, i) -> loan).to(Object[].class);
            final IllegalStateException failure = new IllegalStateException("handler");
            keyQuery.onClose(() -> {
                throw failure;
            });

            assertSame(failure, assertThrows(IllegalStateException.class, () -> {
                switch (operation) {
                    case "insert" -> keyQuery.insert(mapper);
                    case "batchInsert" -> keyQuery.batchInsert(mapper);
                    case "update" -> keyQuery.updateAndReturnGeneratedKeys(mapper);
                    case "batchUpdate" -> keyQuery.batchUpdateAndReturnGeneratedKeys(mapper);
                    default -> throw new AssertionError(operation);
                }
            }));
            verify(owned).free();
            verify(loan, never()).free();
            verify(keys).close();
        }

        @Test
        void customExtractorRetainsItsHandleWhenTheCursorFails() throws SQLException {
            final Blob loan = mock(Blob.class);
            final SQLException failure = new SQLException("advance");
            when(keys.next()).thenReturn(true).thenThrow(failure);
            assertSame(failure, assertThrows(SQLException.class, () -> keyQuery.batchInsert(rs -> loan)));
            verify(loan, never()).free();
        }

        @Test
        void deliveredHandlesBelongToTheCaller() throws SQLException {
            final Blob key = mock(Blob.class);
            when(keys.getBlob(1)).thenReturn(key);
            final var result = keyQuery.updateAndReturnGeneratedKeys(Jdbc.Columns.ColumnOne.GET_BLOB);
            assertEquals(1, result._2.size());
            assertSame(key, result._2.get(0));
            verify(key, never()).free();
        }
    }
}
