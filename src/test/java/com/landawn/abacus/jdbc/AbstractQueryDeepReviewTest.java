package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.AbstractCollection;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import com.landawn.abacus.annotation.Column;

class AbstractQueryDeepReviewTest extends AbstractQueryTestSupport {

    public static class BlankPaddedColumnBean {
        @Column(" name ")
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testStaticSetsAreUnmodifiableAndPopulated() throws Exception {
        final java.lang.reflect.Field field = AbstractQuery.class.getDeclaredField("stmtParameterClasses");
        assertTrue(java.lang.reflect.Modifier.isPrivate(field.getModifiers()));
        field.setAccessible(true);
        final java.util.Set<Class<?>> stmtParameterClasses = (java.util.Set<Class<?>>) field.get(null);

        assertFalse(stmtParameterClasses.contains(int.class));
        assertTrue(stmtParameterClasses.contains(Integer.class));
        assertTrue(stmtParameterClasses.contains(byte[].class));
        assertFalse(stmtParameterClasses.contains(Integer[].class));
        assertFalse(stmtParameterClasses.contains(Object.class));
        assertThrows(UnsupportedOperationException.class, () -> stmtParameterClasses.add(Object.class));
        assertThrows(UnsupportedOperationException.class, () -> AbstractQuery.VALID_SQL_TYPES.add(999999));
    }

    @Test
    public void testSetStringCharAndCharacter() throws SQLException {
        query.setString(1, 'Z').setString(2, Character.valueOf('A')).setString(3, (Character) null);

        verify(preparedStatement).setString(1, "Z");
        verify(preparedStatement).setString(2, "A");
        verify(preparedStatement).setString(3, null);
    }

    @Test
    public void testSetParametersFromRejectsIndexOverflowAcrossAllOverloads() throws SQLException {
        assertThrows(IllegalArgumentException.class,
                () -> new TestQuery(Mockito.mock(PreparedStatement.class)).setParametersFrom(Integer.MAX_VALUE, new int[] { 1, 2 }));
        assertThrows(IllegalArgumentException.class,
                () -> new TestQuery(Mockito.mock(PreparedStatement.class)).setParametersFrom(Integer.MAX_VALUE, new long[] { 1L, 2L }));
        assertThrows(IllegalArgumentException.class,
                () -> new TestQuery(Mockito.mock(PreparedStatement.class)).setParametersFrom(Integer.MAX_VALUE, new String[] { "a", "b" }));
        assertThrows(IllegalArgumentException.class,
                () -> new TestQuery(Mockito.mock(PreparedStatement.class)).setParametersFrom(Integer.MAX_VALUE, new Integer[] { 1, 2 }));
        assertThrows(IllegalArgumentException.class,
                () -> new TestQuery(Mockito.mock(PreparedStatement.class)).setParametersFrom(Integer.MAX_VALUE, List.of("a", "b")));
        assertThrows(IllegalArgumentException.class,
                () -> new TestQuery(Mockito.mock(PreparedStatement.class)).setParametersFrom(Integer.MAX_VALUE, List.of("a", "b"), String.class));

        // Boundary: Integer.MAX_VALUE with 0 or 1 element must not overflow
        query.setParametersFrom(Integer.MAX_VALUE, new int[0]);
        query.setParametersFrom(Integer.MAX_VALUE, new int[] { 42 });
        verify(preparedStatement).setInt(Integer.MAX_VALUE, 42);
    }

    @Test
    public void testSetTemporalForIndicesConvertsUtilDateOnce() throws SQLException {
        final AtomicInteger getTimeCalls = new AtomicInteger();
        final Date customDate = new Date(1_700_000_000_000L) {
            @Override
            public long getTime() {
                getTimeCalls.incrementAndGet();
                return super.getTime();
            }
        };

        query.setDateForIndices(customDate, 1, 2, 3);
        assertEquals(1, getTimeCalls.get());
        final ArgumentCaptor<java.sql.Date> dateCaptor = ArgumentCaptor.forClass(java.sql.Date.class);
        verify(preparedStatement, times(3)).setDate(anyInt(), dateCaptor.capture());
        assertSame(dateCaptor.getAllValues().get(0), dateCaptor.getAllValues().get(1));
        assertSame(dateCaptor.getAllValues().get(1), dateCaptor.getAllValues().get(2));

        getTimeCalls.set(0);
        query.setTimeForIndices(customDate, 4, 5);
        assertEquals(1, getTimeCalls.get());

        getTimeCalls.set(0);
        query.setTimestampForIndices(customDate, 6, 7);
        assertEquals(1, getTimeCalls.get());

        query.setDateForIndices((Date) null, 8);
        verify(preparedStatement).setDate(8, null);
    }

    @Test
    public void testBatchParametersSkipsIteratorOnEmptyAndClosesOnNullIteratorOrSingleValueBatch() throws SQLException {
        final CollectionWithTrackingIterator emptyTracking = new CollectionWithTrackingIterator(0, false);
        query.addBatchParameters(emptyTracking, (q, v) -> q.setString(1, v));
        query.addBatchParameters(emptyTracking, (q, s, v) -> s.setString(1, v));
        assertEquals(0, emptyTracking.iteratorCalls.get());

        final PreparedStatement brokenStmt = Mockito.mock(PreparedStatement.class);
        final TestQuery brokenQuery = new TestQuery(brokenStmt);
        final CollectionWithTrackingIterator nullIterColl = new CollectionWithTrackingIterator(1, true);
        assertThrows(IllegalArgumentException.class, () -> brokenQuery.addBatchParameters(nullIterColl, (q, v) -> q.setString(1, v)));
        assertTrue(brokenQuery.isClosed);
        verify(brokenStmt).close();

        query.addBatchParameters(Arrays.asList("alpha", null, "beta").iterator());
        verify(preparedStatement).setString(1, "alpha");
        verify(preparedStatement).setObject(1, null);
        verify(preparedStatement).setString(1, "beta");
        verify(preparedStatement, times(3)).addBatch();
    }

    // The single-value addBatchParameters(Iterator) caches the Type of the last row's class: rows of changing classes (with a
    // null in between, which keeps the cached Type) each bind through the Type of their own runtime class.
    @Test
    public void testSingleValueBatchParametersBindEachRowByItsOwnRuntimeType() throws SQLException {
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        final TestQuery q = new TestQuery(stmt);

        q.addBatchParameters(Arrays.<Object> asList(1, "a", 2L, null, "b", 3, 4).iterator());

        final org.mockito.InOrder inOrder = Mockito.inOrder(stmt);
        inOrder.verify(stmt).setInt(1, 1);
        inOrder.verify(stmt).addBatch();
        inOrder.verify(stmt).setString(1, "a");
        inOrder.verify(stmt).addBatch();
        inOrder.verify(stmt).setLong(1, 2L);
        inOrder.verify(stmt).addBatch();
        inOrder.verify(stmt).setObject(1, null);
        inOrder.verify(stmt).addBatch();
        inOrder.verify(stmt).setString(1, "b");
        inOrder.verify(stmt).addBatch();
        inOrder.verify(stmt).setInt(1, 3);
        inOrder.verify(stmt).addBatch();
        inOrder.verify(stmt).setInt(1, 4);
        inOrder.verify(stmt).addBatch();
        verify(stmt, never()).setObject(anyInt(), Mockito.any(Integer.class));
        verify(stmt, never()).setObject(anyInt(), Mockito.any(Long.class));
        verify(stmt, never()).setObject(anyInt(), Mockito.any(String.class));
        assertFalse(q.isClosed);
        verify(stmt, never()).clearParameters();
    }

    private static final class CollectionWithTrackingIterator extends AbstractCollection<String> {
        final int size;
        final boolean returnNullIterator;
        final AtomicInteger iteratorCalls = new AtomicInteger();

        CollectionWithTrackingIterator(final int size, final boolean returnNullIterator) {
            this.size = size;
            this.returnNullIterator = returnNullIterator;
        }

        @Override
        public Iterator<String> iterator() {
            iteratorCalls.incrementAndGet();
            return returnNullIterator ? null : Collections.emptyIterator();
        }

        @Override
        public int size() {
            return size;
        }
    }

    @Test
    public void testStatementSettersDoNotReplayRejectedSetterOnCloseAndConfigureForLargeResultRestores() throws SQLException {
        final PreparedStatement failingDirStmt = Mockito.mock(PreparedStatement.class);
        when(failingDirStmt.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);
        doThrow(new SQLException("direction rejected")).when(failingDirStmt).setFetchDirection(ResultSet.FETCH_FORWARD);
        final TestQuery failingDirQuery = new TestQuery(failingDirStmt);
        assertThrows(SQLException.class, () -> failingDirQuery.setFetchDirection(FetchDirection.FORWARD));
        assertTrue(failingDirQuery.isClosed);
        verify(failingDirStmt, never()).setFetchDirection(ResultSet.FETCH_REVERSE);

        final PreparedStatement failingFetchStmt = Mockito.mock(PreparedStatement.class);
        when(failingFetchStmt.getFetchSize()).thenReturn(25);
        doThrow(new SQLException("fetch size rejected")).when(failingFetchStmt).setFetchSize(-999);
        final TestQuery failingFetchQuery = new TestQuery(failingFetchStmt);
        assertThrows(SQLException.class, () -> failingFetchQuery.setFetchSize(-999));
        assertTrue(failingFetchQuery.isClosed);
        verify(failingFetchStmt, never()).setFetchSize(25);

        // configureForLargeResult preserves negative streaming fetchSize (e.g. MySQL Integer.MIN_VALUE)
        final PreparedStatement mysqlStreamingStmt = Mockito.mock(PreparedStatement.class);
        when(mysqlStreamingStmt.getFetchDirection()).thenReturn(ResultSet.FETCH_UNKNOWN);
        when(mysqlStreamingStmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        final TestQuery streamingQuery = new TestQuery(mysqlStreamingStmt);
        streamingQuery.configureForLargeResult();
        verify(mysqlStreamingStmt, never()).setFetchSize(anyInt());
        streamingQuery.close();
        verify(mysqlStreamingStmt).setFetchDirection(ResultSet.FETCH_UNKNOWN);

        // configureForLargeResult upgrades non-negative fetchSize and restores it on close
        final PreparedStatement pooledStmt = Mockito.mock(PreparedStatement.class);
        when(pooledStmt.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);
        when(pooledStmt.getFetchSize()).thenReturn(10);
        final TestQuery largeQuery = new TestQuery(pooledStmt);
        largeQuery.configureForLargeResult();
        verify(pooledStmt).setFetchDirection(ResultSet.FETCH_FORWARD);
        verify(pooledStmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        largeQuery.close();
        verify(pooledStmt).setFetchDirection(ResultSet.FETCH_REVERSE);
        verify(pooledStmt).setFetchSize(10);
    }

    @Test
    public void testFindFirstAndFindOnlyOneValidateBeanMetadataBeforeExecutingQuery() throws SQLException {
        for (final int mode : new int[] { 0, 1, 2, 3 }) {
            final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
            final TestQuery q = new TestQuery(stmt).closeAfterExecution(false);

            assertThrows(IllegalArgumentException.class, () -> {
                switch (mode) {
                    case 0 -> q.findOnlyOne(BlankPaddedColumnBean.class);
                    case 1 -> q.findOnlyOneOrNull(BlankPaddedColumnBean.class);
                    case 2 -> q.findFirst(BlankPaddedColumnBean.class);
                    default -> q.findFirstOrNull(BlankPaddedColumnBean.class);
                }
            });

            assertTrue(q.isClosed);
            verify(stmt).close();
            verify(stmt, never()).executeQuery();
        }
    }

    @Test
    public void testEmptyResultSetSkipsMetadataLookupInBiRowOperationsAndNullGeneratedKeysAreHandled() throws SQLException {
        final ResultSet emptyRs = Mockito.mock(ResultSet.class);
        when(emptyRs.next()).thenReturn(false);
        when(preparedStatement.executeQuery()).thenReturn(emptyRs);
        query.closeAfterExecution(false);

        assertNull(query.findFirstOrNull((rs, labels) -> true, (rs, labels) -> "x"));
        assertEquals(List.of(), query.list((rs, labels) -> true, (rs, labels) -> "x", 5));
        assertEquals(0, query.count((rs, labels) -> true));
        assertFalse(query.anyMatch((rs, labels) -> true));
        assertTrue(query.allMatch((rs, labels) -> true));
        query.forEach((rs, labels) -> {
        });
        query.forEach((rs, labels) -> true, (rs, labels) -> {
        });

        verify(emptyRs, never()).getMetaData();

        // Null ResultSet from stmt.getGeneratedKeys() must return empty rather than NPE
        when(preparedStatement.getGeneratedKeys()).thenReturn(null);
        when(preparedStatement.executeUpdate()).thenReturn(1);
        when(preparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        assertFalse(query.insert().isPresent());
        assertFalse(query.insert((rs, labels) -> rs.getLong(1)).isPresent());
        assertEquals(List.of(), query.batchInsert());
        assertEquals(List.of(), query.batchInsert((rs, labels) -> rs.getLong(1)));
        assertEquals(List.of(), query.updateAndReturnGeneratedKeys(rs -> rs.getLong(1))._2);
        assertEquals(List.of(), query.updateAndReturnGeneratedKeys((rs, labels) -> rs.getLong(1))._2);
        assertEquals(List.of(), query.batchUpdateAndReturnGeneratedKeys(rs -> rs.getLong(1))._2);
        assertEquals(List.of(), query.batchUpdateAndReturnGeneratedKeys((rs, labels) -> rs.getLong(1))._2);
    }

    @Test
    public void testCloseAllResultsSkipsDrainWhenIterNullAndCloseClearsTransaction() throws Exception {
        query.closeAfterExecution(false);
        query.closeAllResultsAndQueryIfAllowed(null, null);
        verify(preparedStatement, never()).getMoreResults();
        verify(preparedStatement, never()).getUpdateCount();

        query.transaction = Mockito.mock(TransactionContext.class);
        query.close();
        assertNull(query.transaction);

        // Async execution via cached default FutureTaskAsyncExecutor
        final PreparedStatement asyncStmt = Mockito.mock(PreparedStatement.class);
        when(asyncStmt.getConnection()).thenReturn(Mockito.mock(java.sql.Connection.class));
        when(asyncStmt.executeUpdate()).thenReturn(3);
        final TestQuery asyncQuery = new TestQuery(asyncStmt);
        assertEquals(3, asyncQuery.callAsync(AbstractQuery::update).get());
        assertTrue(asyncQuery.isClosed);
    }

    /** A query that another thread closes right after the caller's closed check passed (simulated in that check). */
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

    // The async methods check, after assertNotClosed(), that the query was not prepared in a transaction. close() clears the
    // transaction field: read without the closed check (or after it), a query prepared in a transaction and closed in between
    // passed for one prepared outside a transaction, and its task was handed to the executor. It fails as a closed query, and
    // nothing is submitted.
    @Test
    public void testAsyncMethodsRejectAQueryPreparedInATransactionThatWasClosedSinceTheClosedCheck() throws Exception {
        for (int method = 0; method < 4; method++) {
            final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
            final ClosedAfterCheckQuery q = new ClosedAfterCheckQuery(stmt);
            q.transaction = Mockito.mock(TransactionContext.class);
            final AtomicInteger submitted = new AtomicInteger();
            final java.util.concurrent.Executor executor = task -> {
                submitted.incrementAndGet();
                task.run();
            };
            final AtomicInteger ran = new AtomicInteger();
            final int m = method;

            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> {
                switch (m) {
                    case 0 -> q.callAsync(query -> ran.incrementAndGet());
                    case 1 -> q.callAsync(query -> ran.incrementAndGet(), executor);
                    case 2 -> q.runAsync(query -> ran.incrementAndGet());
                    default -> q.runAsync(query -> ran.incrementAndGet(), executor);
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

    // The original statement property is recorded only once the driver accepted the new value: recorded before, close() replayed
    // a setter the driver had rejected (and logged its failure). Fetch direction/size are covered above.
    @Test
    public void testRejectedMaxFieldSizeMaxRowsAndQueryTimeoutAreNotReplayedOnClose() throws SQLException {
        final PreparedStatement fieldSizeStmt = Mockito.mock(PreparedStatement.class);
        final SQLException fieldSizeRejected = new SQLException("max field size rejected");
        when(fieldSizeStmt.getMaxFieldSize()).thenReturn(77);
        doThrow(fieldSizeRejected).when(fieldSizeStmt).setMaxFieldSize(-1);
        final TestQuery fieldSizeQuery = new TestQuery(fieldSizeStmt);
        assertSame(fieldSizeRejected, assertThrows(SQLException.class, () -> fieldSizeQuery.setMaxFieldSize(-1)));
        assertTrue(fieldSizeQuery.isClosed);
        verify(fieldSizeStmt).close();
        verify(fieldSizeStmt, never()).setMaxFieldSize(77);

        final PreparedStatement maxRowsStmt = Mockito.mock(PreparedStatement.class);
        final SQLException maxRowsRejected = new SQLException("max rows rejected");
        when(maxRowsStmt.getMaxRows()).thenReturn(77);
        doThrow(maxRowsRejected).when(maxRowsStmt).setMaxRows(-1);
        final TestQuery maxRowsQuery = new TestQuery(maxRowsStmt);
        assertSame(maxRowsRejected, assertThrows(SQLException.class, () -> maxRowsQuery.setMaxRows(-1)));
        assertTrue(maxRowsQuery.isClosed);
        verify(maxRowsStmt).close();
        verify(maxRowsStmt, never()).setMaxRows(77);
        verify(maxRowsStmt, never()).setLargeMaxRows(Mockito.anyLong());

        final PreparedStatement timeoutStmt = Mockito.mock(PreparedStatement.class);
        final SQLException timeoutRejected = new SQLException("query timeout rejected");
        when(timeoutStmt.getQueryTimeout()).thenReturn(77);
        doThrow(timeoutRejected).when(timeoutStmt).setQueryTimeout(-1);
        final TestQuery timeoutQuery = new TestQuery(timeoutStmt);
        assertSame(timeoutRejected, assertThrows(SQLException.class, () -> timeoutQuery.setQueryTimeout(-1)));
        assertTrue(timeoutQuery.isClosed);
        verify(timeoutStmt).close();
        verify(timeoutStmt, never()).setQueryTimeout(77);

        // Accepted values are restored on close.
        final PreparedStatement acceptingStmt = Mockito.mock(PreparedStatement.class);
        when(acceptingStmt.getMaxFieldSize()).thenReturn(11);
        when(acceptingStmt.getMaxRows()).thenReturn(22);
        when(acceptingStmt.getQueryTimeout()).thenReturn(33);
        final TestQuery acceptingQuery = new TestQuery(acceptingStmt);
        acceptingQuery.setMaxFieldSize(1).setMaxRows(2).setQueryTimeout(3);
        acceptingQuery.close();
        verify(acceptingStmt).setMaxFieldSize(11);
        verify(acceptingStmt).setMaxRows(22);
        verify(acceptingStmt).setQueryTimeout(33);
    }

    // executeQuery()'s implicit FETCH_FORWARD: the driver default is recorded only once FETCH_FORWARD is accepted, so a rejected
    // implicit direction is not replayed on close; once accepted, the original direction is restored.
    @Test
    public void testRejectedImplicitForwardFetchDirectionIsNotReplayedOnClose() throws SQLException {
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        final SQLException rejected = new SQLException("fetch direction not supported");
        when(stmt.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);
        doThrow(rejected).when(stmt).setFetchDirection(ResultSet.FETCH_FORWARD);
        final TestQuery autoClosing = new TestQuery(stmt);

        assertSame(rejected, assertThrows(SQLException.class, () -> autoClosing.list((Jdbc.RowMapper<Integer>) rs -> 1)));
        assertTrue(autoClosing.isClosed);
        verify(stmt).close();
        verify(stmt, never()).executeQuery();
        verify(stmt, never()).setFetchDirection(ResultSet.FETCH_REVERSE);

        final PreparedStatement reusedStmt = Mockito.mock(PreparedStatement.class);
        final ResultSet emptyRs = Mockito.mock(ResultSet.class);
        when(reusedStmt.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);
        when(reusedStmt.executeQuery()).thenReturn(emptyRs);
        doThrow(rejected).doNothing().when(reusedStmt).setFetchDirection(ResultSet.FETCH_FORWARD);
        final TestQuery reused = new TestQuery(reusedStmt).closeAfterExecution(false);

        assertSame(rejected, assertThrows(SQLException.class, () -> reused.list((Jdbc.RowMapper<Integer>) rs -> 1)));
        assertFalse(reused.isClosed);
        assertEquals(List.of(), reused.list((Jdbc.RowMapper<Integer>) rs -> 1));
        reused.close();
        verify(reusedStmt, times(1)).setFetchDirection(ResultSet.FETCH_REVERSE);
    }

    public static final class TypeOrCloseValue {
    }

    // typeOrClose: when resolving the target value type fails (a malformed custom type handler), the query is closed (releasing a
    // data-source query's connection) before the failure is rethrown, and a close failure is attached to it.
    @Test
    public void testTargetValueTypeResolutionFailureClosesQueryAndStaysPrimary() throws SQLException {
        final IllegalArgumentException runtimeFailure = new IllegalArgumentException("malformed type handler");
        final java.io.IOException undeclaredFailure = new java.io.IOException("undeclared");

        for (final Throwable failure : new Throwable[] { runtimeFailure, undeclaredFailure }) {
            for (int method = 0; method < 4; method++) {
                final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
                final LinkageError closeFailure = new LinkageError("close failed " + method);
                doThrow(closeFailure).when(stmt).close();
                final TestQuery q = new TestQuery(stmt);
                final int m = method;

                try (org.mockito.MockedStatic<com.landawn.abacus.type.Type> types = Mockito.mockStatic(com.landawn.abacus.type.Type.class,
                        Mockito.CALLS_REAL_METHODS)) {
                    types.when(() -> com.landawn.abacus.type.Type.of(TypeOrCloseValue.class)).thenAnswer(inv -> {
                        throw failure;
                    });

                    final Throwable thrown = assertThrows(Throwable.class, () -> {
                        switch (m) {
                            case 0 -> q.queryForSingleValue(TypeOrCloseValue.class);
                            case 1 -> q.queryForSingleNonNull(TypeOrCloseValue.class);
                            case 2 -> q.queryForUniqueValue(TypeOrCloseValue.class);
                            default -> q.queryForUniqueNonNull(TypeOrCloseValue.class);
                        }
                    });

                    assertSame(failure, thrown, "method " + m);
                }

                assertTrue(q.isClosed, "method " + method);
                verify(stmt).close();
                verify(stmt, never()).executeQuery();
                assertTrue(Arrays.asList(failure.getSuppressed()).contains(closeFailure), "method " + method);
            }
        }
    }

    // The overflow messages of setParametersFrom (the test above checks the exception type only).
    @Test
    public void testSetParametersFromOverflowMessagesAndQueryClosed() {
        final TestQuery arrayQuery = new TestQuery(Mockito.mock(PreparedStatement.class));
        final IllegalArgumentException arrayOverflow = assertThrows(IllegalArgumentException.class,
                () -> arrayQuery.setParametersFrom(Integer.MAX_VALUE, new int[] { 1, 2 }));
        assertTrue(arrayOverflow.getMessage().contains("'startParameterIndex' + parameters.length overflows int"), arrayOverflow.getMessage());
        assertTrue(arrayQuery.isClosed);

        final TestQuery collectionQuery = new TestQuery(Mockito.mock(PreparedStatement.class));
        final IllegalArgumentException collectionOverflow = assertThrows(IllegalArgumentException.class,
                () -> collectionQuery.setParametersFrom(Integer.MAX_VALUE, List.of("a", "b"), String.class));
        assertTrue(collectionOverflow.getMessage().contains("'startParameterIndex' + parameters.size() overflows int"), collectionOverflow.getMessage());
        assertTrue(collectionQuery.isClosed);
    }

    // Every addBatchParameters(Collection, ...) overload rejects a collection whose iterator() returns null, closing the query.
    @Test
    public void testAddBatchParametersCollectionOverloadsRejectNullIteratorAndClose() throws SQLException {
        for (int overload = 0; overload < 4; overload++) {
            final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
            final TestQuery q = new TestQuery(stmt);
            final CollectionWithTrackingIterator nullIterColl = new CollectionWithTrackingIterator(1, true);
            final int o = overload;

            final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> {
                switch (o) {
                    case 0 -> q.addBatchParameters(nullIterColl);
                    case 1 -> q.addBatchParameters(nullIterColl, String.class);
                    case 2 -> q.addBatchParameters(nullIterColl, (qq, v) -> qq.setString(1, v));
                    default -> q.addBatchParameters(nullIterColl, (qq, s, v) -> s.setString(1, v));
                }
            });

            assertEquals("'batchParameters.iterator()' can't be null", thrown.getMessage(), "overload " + overload);
            assertTrue(q.isClosed, "overload " + overload);
            verify(stmt).close();
            verify(stmt, never()).addBatch();
        }
    }
}
