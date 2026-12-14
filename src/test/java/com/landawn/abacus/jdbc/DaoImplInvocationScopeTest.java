package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.PerfLog;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.annotation.SqlLogEnabled;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;

class DaoImplInvocationScopeTest extends DaoImplAnnotatedQueryTestSupport {
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void participatingInsertsInvalidateTheCacheOnlyAfterCommit(final boolean commit) throws SQLException {
        final var entries = new ConcurrentHashMap<String, Object>();
        final var dao = cachedWrites(entries);
        assertEquals(4, dao.getScore());
        assertEquals(1, entries.size());

        try (SqlTransaction tx = JdbcUtil.beginTransaction(source)) {
            dao.requiredInsert(7);
            assertEquals(1, entries.size());
            dao.supportingInsert(8);
            assertEquals(1, entries.size());
            dao.mandatoryInsert(9);
            assertEquals(1, entries.size());
            if (commit) {
                tx.commit();
            }
        }
        assertEquals(commit, entries.isEmpty());
        assertEquals(commit ? 9 : 4, dao.getScore());
        assertEquals(commit ? 9 : 4, dao.getScore(), "the next read must hit the cache");
        verify(statement, times(3)).executeUpdate();
        verify(statement, times(commit ? 2 : 1)).executeQuery();
    }

    @Test
    void nonTransactionalInsertEvictsImmediatelyAndTheNextReadRefillsTheCache() throws SQLException {
        final var entries = new ConcurrentHashMap<String, Object>();
        final var dao = cachedWrites(entries);
        assertEquals(4, dao.getScore());

        dao.nonTransactionalInsert(9);
        assertTrue(entries.isEmpty());
        assertEquals(9, dao.getScore());
        assertEquals(9, dao.getScore());
        verify(statement, times(2)).executeQuery();
        verify(connection, never()).commit();
    }

    @Test
    void suspendedInsertInvalidatesImmediatelyAndDoesNotEvictAgainAtOuterCommit() throws SQLException {
        final var entries = new ConcurrentHashMap<String, Object>();
        final var dao = cachedWrites(entries);
        assertEquals(4, dao.getScore());
        final String key = entries.keySet().iterator().next();
        final var independent = mock(Connection.class);
        final var insert = mock(PreparedStatement.class);
        when(independent.getMetaData()).thenReturn(database);
        when(independent.getAutoCommit()).thenReturn(true);
        when(independent.prepareStatement(Mockito.anyString())).thenReturn(insert);
        when(insert.getConnection()).thenReturn(independent);
        when(insert.executeUpdate()).thenReturn(1);
        when(source.getConnection()).thenReturn(connection, independent);

        try (SqlTransaction tx = JdbcUtil.beginTransaction(source)) {
            dao.independentInsert(9);
            verify(insert).executeUpdate();
            verify(independent).close();
            assertTrue(entries.isEmpty());
            assertTrue(JdbcUtil.isInTransaction(source));
            // Represent a fresh entry stored by a different reader after the independent write.
            entries.put(key, 9);
            tx.commit();
        }
        assertEquals(9, entries.get(key));
        assertEquals(9, dao.getScore());
        verify(statement).executeQuery();
        verify(connection).commit();
    }

    private CachedWrites cachedWrites(final ConcurrentHashMap<String, Object> entries) throws SQLException {
        final var refreshed = mock(ResultSet.class);
        when(statement.executeQuery()).thenReturn(rows, refreshed);
        when(rows.next()).thenReturn(true, false);
        when(rows.getInt(1)).thenReturn(4);
        when(refreshed.getMetaData()).thenReturn(columns);
        when(refreshed.next()).thenReturn(true, false);
        when(refreshed.getInt(1)).thenReturn(9);
        when(statement.executeUpdate()).thenReturn(1);
        return JdbcUtil.createDao(CachedWrites.class, source, JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap(entries)).build());
    }

    interface CachedWrites extends NonUpdateCrudDao<Record, Long, CachedWrites> {
        String INSERT = "INSERT INTO coverage_record (score) VALUES (?)";

        @CacheResult(enabled = true)
        @Query("SELECT MAX(score) FROM coverage_record")
        int getScore() throws SQLException;

        @Query(INSERT)
        @RefreshCache
        @Transactional(propagation = Propagation.REQUIRED)
        void requiredInsert(int score) throws SQLException;

        @Query(INSERT)
        @RefreshCache
        @Transactional(propagation = Propagation.NEVER)
        void nonTransactionalInsert(int score) throws SQLException;

        @Query(INSERT)
        @RefreshCache
        @Transactional(propagation = Propagation.SUPPORTS)
        void supportingInsert(int score) throws SQLException;

        @Query(INSERT)
        @RefreshCache
        @Transactional(propagation = Propagation.MANDATORY)
        void mandatoryInsert(int score) throws SQLException;

        @Query(INSERT)
        @RefreshCache
        @Transactional(propagation = Propagation.NOT_SUPPORTED)
        void independentInsert(int score) throws SQLException;
    }

    @Test
    void never_insideATransaction_rejectsTheCallBeforeRunningTheBody() throws SQLException {
        final ScopeDao dao = create(ScopeDao.class);
        final AtomicBoolean called = new AtomicBoolean();
        try (SqlTransaction tx = JdbcUtil.beginTransaction(source)) {
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> dao.outside(() -> called.set(true)));
            assertTrue(thrown.getMessage().contains("NEVER"), thrown.getMessage());
            assertFalse(called.get());
            tx.commit();
        }
        assertEquals(19, dao.outside(() -> called.set(true)));
        assertTrue(called.get());
        verify(connection).commit();
    }

    @Test
    void required_rejectsAndClosesAnUndeliverableLazyResultBeforeRollback() throws SQLException {
        final ScopeDao dao = create(ScopeDao.class);
        final IllegalStateException closeFailure = new IllegalStateException("stream close");
        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class, () -> dao.open(() -> {
            throw closeFailure;
        }));
        assertTrue(thrown.getMessage().contains("cannot return a live query or lazy result"), thrown.getMessage());
        assertEquals(List.of(closeFailure), List.of(thrown.getSuppressed()));
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void required_rejectsBorrowedStreamsWithoutClosingThem(final boolean wrapped) throws SQLException {
        final ScopeDao dao = create(ScopeDao.class);
        final AtomicBoolean closed = new AtomicBoolean();
        try (Stream<Integer> borrowed = Stream.of(1, 2).onClose(() -> closed.set(true))) {
            assertThrows(UnsupportedOperationException.class, () -> dao.echo(wrapped ? Optional.of(borrowed) : borrowed));
            assertFalse(closed.get());
            assertEquals(List.of(1, 2), borrowed.toList());
        }
        assertTrue(closed.get());
        verify(connection).rollback();
        assertEquals(Optional.of("materialized"), dao.echo(Optional.of("materialized")));
        verify(connection).commit();
    }

    @Test
    void required_cleanupFailureAfterCommitIsReportedToTheCaller() throws SQLException {
        final ScopeDao dao = create(ScopeDao.class);
        final SqlTransaction transaction = mock(SqlTransaction.class);
        final IllegalStateException failure = new IllegalStateException("cleanup");
        doThrow(failure).when(transaction).rollbackIfNotCommitted();

        try (MockedStatic<JdbcUtil> jdbc = mockStatic(JdbcUtil.class)) {
            jdbc.when(() -> JdbcUtil.beginTransaction(source, IsolationLevel.DEFAULT)).thenReturn(transaction);
            jdbc.when(() -> JdbcUtil.rollbackAfterTransactionCommand(transaction, null)).thenCallRealMethod();
            assertSame(failure, assertThrows(IllegalStateException.class, () -> dao.echo("value")));
            verify(transaction).commit();
            verify(transaction).rollbackIfNotCommitted();
        }
    }

    @Test
    void performanceLog_observesTheMethodNameAndRestoresBothSettings() throws SQLException {
        final Logger logger = mock(Logger.class);
        final ScopeDao dao = withLogger(logger);
        when(logger.isInfoEnabled()).thenReturn(true);
        final SqlLogConfig sql = JdbcUtil.sqlLogConfig();
        final SqlLogConfig perf = JdbcUtil.sqlPerfLogConfig();

        assertEquals(19, dao.inspect(() -> {
            assertEquals(new SqlLogConfig(true, 321), JdbcUtil.sqlLogConfig());
            assertEquals(new SqlLogConfig(7L, 123), JdbcUtil.sqlPerfLogConfig());
        }));

        verify(logger).info(eq("[DAO-QUERY-OPERATION-PERF]-[{}]: {} ms"), eq("ScopeDao.inspect"), anyLong());
        assertEquals(sql, JdbcUtil.sqlLogConfig());
        assertEquals(perf, JdbcUtil.sqlPerfLogConfig());
    }

    @Test
    void performanceLog_interruptedLoggerPreservesTheResultAndReportsSecondaryFailures() throws SQLException {
        final Logger logger = mock(Logger.class);
        final ScopeDao dao = withLogger(logger);
        final InterruptedException interrupted = new InterruptedException("interrupted logger");
        final IllegalStateException primary = new IllegalStateException("method");
        when(logger.isInfoEnabled()).thenAnswer(call -> {
            throw interrupted;
        });

        try {
            assertEquals(19, dao.inspect(() -> {
            }));
            assertTrue(Thread.interrupted());
            assertSame(primary, assertThrows(IllegalStateException.class, () -> dao.inspect(() -> {
                throw primary;
            })));
            assertTrue(Thread.interrupted());
            assertEquals(List.of(interrupted), List.of(primary.getSuppressed()));
        } finally {
            Thread.interrupted();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void restore_keepsTheMethodFailureAndSuppressesDistinctRestoreFailuresInOrder(final boolean sameFailure) throws SQLException {
        final ScopeDao dao = create(ScopeDao.class);
        final SqlLogConfig sql = JdbcUtil.sqlLogConfig();
        final SqlLogConfig perf = JdbcUtil.sqlPerfLogConfig();
        final IllegalStateException primary = new IllegalStateException("method");
        final IllegalStateException perfFailure = sameFailure ? primary : new IllegalStateException("restore performance");
        final IllegalStateException sqlFailure = sameFailure ? primary : new IllegalStateException("restore SQL");

        try (MockedStatic<JdbcUtil> jdbc = mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            jdbc.when(() -> JdbcUtil.setSqlLogConfig(perf, true)).thenThrow(perfFailure);
            jdbc.when(() -> JdbcUtil.setSqlLogConfig(sql, true)).thenThrow(sqlFailure);
            assertSame(primary, assertThrows(IllegalStateException.class, () -> dao.inspect(() -> {
                throw primary;
            })));
            jdbc.verify(() -> JdbcUtil.setSqlLogConfig(perf, true));
            jdbc.verify(() -> JdbcUtil.setSqlLogConfig(sql, true));
            if (sameFailure) {
                assertEquals(0, primary.getSuppressed().length);
            } else {
                assertEquals(List.of(perfFailure), List.of(primary.getSuppressed()));
                assertEquals(List.of(sqlFailure), List.of(perfFailure.getSuppressed()));
            }
        } finally {
            JdbcUtil.setSqlLogConfig(perf, true);
            JdbcUtil.setSqlLogConfig(sql, true);
        }
    }

    private ScopeDao withLogger(final Logger logger) throws SQLException {
        try (MockedStatic<LoggerFactory> factory = mockStatic(LoggerFactory.class, Mockito.CALLS_REAL_METHODS)) {
            factory.when(() -> LoggerFactory.getLogger(ScopeDao.class)).thenReturn(logger);
            return create(ScopeDao.class);
        }
    }

    public interface ScopeDao extends UncheckedCrudDao<Record, Long, ScopeDao> {
        @Transactional(propagation = Propagation.NEVER)
        default int outside(final Runnable action) {
            action.run();
            return 19;
        }

        @Transactional
        default Object open(final Runnable onClose) {
            return Optional.of(Stream.of(1).onClose(onClose));
        }

        @Transactional
        default Object echo(final Object value) {
            return value;
        }

        @PerfLog(sqlPerfLogThresholdMillis = 7, maxSqlLogLength = 123, daoMethodPerfLogThresholdMillis = 0)
        @SqlLogEnabled(value = true, maxSqlLogLength = 321)
        default int inspect(final Runnable action) {
            action.run();
            return 19;
        }
    }
}
