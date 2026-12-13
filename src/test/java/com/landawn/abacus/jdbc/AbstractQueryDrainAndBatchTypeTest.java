package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.AsyncExecutor;
import com.landawn.abacus.util.Tuple.Tuple2;

/**
 * AbstractQuery: the trailing-result drain of a reused statement whose {@code isClosed()} fails, the closing of the query
 * when the element type of {@code addBatchParameters(..., Class)} can't be resolved, and the default-executor wrapper cache.
 */
class AbstractQueryDrainAndBatchTypeTest extends AbstractQueryTestSupport {

    /**
     * A statement producing more (empty) result sets than a read takes: the multi-result iterator stops before the end of
     * the results, so the statement kept open for reuse is drained (one {@code getMoreResults()} call, which finds the end).
     * An iterator that found the end itself leaves nothing to drain.
     */
    private static PreparedStatement reusableStatementWithTrailingResults(final Answer<Boolean> isClosed) throws SQLException {
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(stmt.execute()).thenReturn(true);
        when(stmt.getResultSet()).thenReturn(rs);
        when(stmt.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true);
        when(stmt.getUpdateCount()).thenReturn(-1);
        when(stmt.getMoreResults()).thenReturn(false);
        when(stmt.isClosed()).thenAnswer(isClosed);
        return stmt;
    }

    // BUG FIX (regression in 4.10.1 development): the drain of a statement kept open for reuse first asks isClosed(); a
    // driver or pool proxy whose isClosed() throws made query2ResultSets(...) and the close of streamAllResultSets(...) fail,
    // where 4.10.0 drained normally. Such a failure now counts as "not closed": the statement is drained.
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

    // An InterruptedException thrown undeclared by isClosed() is not propagated, but the thread's interrupt status is restored.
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

    // A VirtualMachineError from isClosed() is never swallowed.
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

    // addBatchParameters(Iterator|Collection, Class): a failure to resolve the element Type closes the query (releasing a
    // data-source query's connection) before it is rethrown, with a close failure attached as suppressed.
    @Test
    void elementTypeResolutionFailureClosesTheQuery() throws SQLException {
        final IllegalArgumentException runtimeFailure = new IllegalArgumentException("malformed type handler");
        final java.io.IOException undeclaredFailure = new java.io.IOException("undeclared");

        for (final Throwable failure : new Throwable[] { runtimeFailure, undeclaredFailure }) {
            for (int overload = 0; overload < 4; overload++) {
                final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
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

    // An empty collection still resolves the declared element type eagerly (matching addBatchParameters(Iterator, Class)
    // and setParametersFrom(int, Collection, Class)), closing the query if resolution fails and staying open if valid.
    @Test
    void emptyCollectionResolvesTheElementTypeEagerly() throws SQLException {
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        final TestQuery q = new TestQuery(stmt);

        assertSame(q, q.addBatchParameters(List.<String> of(), String.class));
        assertFalse(q.isClosed);
        verify(stmt, never()).addBatch();
        q.close();
    }

    // The FutureTaskAsyncExecutor wrapping JdbcUtil's default executor is cached for that executor and rebuilt when the
    // default executor changes; a caller's own executor gets a new wrapper per submission.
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
        // A non-default submission leaves the default wrapper cached.
        assertSame(secondWrapper, AbstractQuery.futureTaskExecutorFor(second, true));
        // No restore needed: the next submission to the real default executor rebuilds the wrapper on the executor mismatch.
    }
}
