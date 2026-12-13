package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.annotation.PerfLog;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlLogEnabled;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.util.stream.Stream;

/**
 * Both temporary DAO log settings must be restored after any failure. These tests inject
 * failures into the state change itself, separately from the diagnostic appender tests.
 */
@Tag("integration")
public class DaoImplThreadLogSettingsRestoreTest extends TestBase {

    private static final long ANNO_PERF_THRESHOLD = 7;
    private static final int ANNO_PERF_LENGTH = 123;
    private static final int ANNO_SQL_LOG_LENGTH = 321;

    private JdbcDataSource dataSource;
    private Connection keeper;
    private LogSettingsDao dao;

    private boolean priorSqlLogEnabled;
    private int priorMaxSqlLogLength;
    private long priorPerfThreshold;
    private int priorMaxPerfSqlLogLength;

    @BeforeEach
    void createDatabase() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:dao_impl_thread_log_settings_" + System.nanoTime());
        keeper = dataSource.getConnection();
        JdbcUtil.executeUpdate(keeper, "CREATE TABLE tls_rec(id BIGINT PRIMARY KEY, name VARCHAR(40))");
        dao = JdbcUtil.createDao(LogSettingsDao.class, dataSource);

        priorSqlLogEnabled = JdbcUtil.isSqlLogEnabled();
        priorMaxSqlLogLength = JdbcUtil.sqlLogConfig().maxSqlLogLength;
        priorPerfThreshold = JdbcUtil.getSqlPerfLogThresholdMillis();
        priorMaxPerfSqlLogLength = JdbcUtil.sqlPerfLogConfig().maxSqlLogLength;
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        // A stubbed restore applied nothing: put the thread back for later tests.
        JdbcUtil.setSqlLogEnabled(priorSqlLogEnabled, priorMaxSqlLogLength);
        JdbcUtil.setSqlPerfLogThresholdMillis(priorPerfThreshold, priorMaxPerfSqlLogLength);

        if (keeper != null) {
            keeper.close();
        }
    }

    private Map<String, IntSupplier> counts() {
        final Map<String, IntSupplier> counts = new LinkedHashMap<>();
        counts.put("Supports", dao::countSupports);
        counts.put("Required", dao::countRequired);
        counts.put("Mandatory", dao::countMandatory);
        counts.put("RequiresNew", dao::countRequiresNew);
        counts.put("NotSupported", dao::countNotSupported);
        return counts;
    }

    private Map<String, IntSupplier> missingCounts() {
        final Map<String, IntSupplier> counts = new LinkedHashMap<>();
        counts.put("Supports", dao::countMissingSupports);
        counts.put("Required", dao::countMissingRequired);
        counts.put("Mandatory", dao::countMissingMandatory);
        counts.put("RequiresNew", dao::countMissingRequiresNew);
        counts.put("NotSupported", dao::countMissingNotSupported);
        return counts;
    }

    private void assertSqlLogRestored(final String label) {
        assertEquals(priorSqlLogEnabled, JdbcUtil.isSqlLogEnabled(), label);
        assertEquals(priorMaxSqlLogLength, JdbcUtil.sqlLogConfig().maxSqlLogLength, label);
    }

    private void assertPerfLogRestored(final String label) {
        assertEquals(priorPerfThreshold, JdbcUtil.getSqlPerfLogThresholdMillis(), label);
        assertEquals(priorMaxPerfSqlLogLength, JdbcUtil.sqlPerfLogConfig().maxSqlLogLength, label);
    }

    private <T> T inPropagation(final String propagation, final java.util.function.Supplier<T> action) {
        final SqlTransaction outer = propagation.equals("Mandatory") ? JdbcUtil.beginTransaction(dataSource) : null;

        try {
            return action.get();
        } finally {
            if (outer != null) {
                outer.rollbackIfNotCommitted();
            }
        }
    }

    // Applying the @PerfLog setting fails after the @SqlLogEnabled setting was applied: the failure propagates and the
    // SQL-log setting is restored, in every @Transactional propagation that applies the settings.
    @Test
    void failingSetup_restoresTheAlreadyAppliedSqlLogSetting() {
        final IllegalStateException setterFailure = new IllegalStateException("perf setter failure");

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(ANNO_PERF_THRESHOLD, ANNO_PERF_LENGTH), true)).thenThrow(setterFailure);
            // Stubbing ran the real setter once (CALLS_REAL_METHODS): put the thread back.
            JdbcUtil.setSqlPerfLogThresholdMillis(priorPerfThreshold, priorMaxPerfSqlLogLength);

            for (final Map.Entry<String, IntSupplier> e : counts().entrySet()) {
                final String label = e.getKey();
                final IllegalStateException thrown = inPropagation(label, () -> assertThrows(IllegalStateException.class, e.getValue()::getAsInt, label));

                assertSame(setterFailure, thrown, label);
                assertSqlLogRestored(label);
                assertPerfLogRestored(label);
            }
        }
    }

    // Restoring the @PerfLog setting fails: the SQL-log setting is restored all the same. The restore failure propagates
    // from a successful call, and is suppressed on the method's own failure.
    @Test
    void failingPerfLogRestore_stillRestoresTheSqlLogSettingAndKeepsTheMethodFailurePrimary() {
        final AtomicBoolean armed = new AtomicBoolean();

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorPerfThreshold, priorMaxPerfSqlLogLength), true)).thenAnswer(inv -> {
                if (armed.get()) {
                    throw new IllegalStateException("perf restore failure");
                }

                return inv.callRealMethod();
            });

            for (final String label : counts().keySet()) {
                armed.set(true);
                final IllegalStateException thrown = inPropagation(label,
                        () -> assertThrows(IllegalStateException.class, counts().get(label)::getAsInt, label));
                armed.set(false);

                assertEquals("perf restore failure", thrown.getMessage(), label);
                assertSqlLogRestored(label);
                JdbcUtil.setSqlPerfLogThresholdMillis(priorPerfThreshold, priorMaxPerfSqlLogLength);

                armed.set(true);
                final UncheckedSQLException failure = inPropagation(label,
                        () -> assertThrows(UncheckedSQLException.class, missingCounts().get(label)::getAsInt, label));
                armed.set(false);

                assertEquals(1, failure.getSuppressed().length, label);
                assertEquals("perf restore failure", failure.getSuppressed()[0].getMessage(), label);
                assertSqlLogRestored(label);
                JdbcUtil.setSqlPerfLogThresholdMillis(priorPerfThreshold, priorMaxPerfSqlLogLength);
            }
        }
    }

    @Test
    void failedSettingsRestoreClosesUndeliveredStreams() {
        final AtomicBoolean closed = new AtomicBoolean();
        final IllegalStateException failure = new IllegalStateException("sql log restore failure");
        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorSqlLogEnabled, priorMaxSqlLogLength), true)).thenThrow(failure);
            assertSame(failure, assertThrows(IllegalStateException.class, () -> dao.trackedStream(closed)));
            assertTrue(closed.get());
        }
    }

    // Restoring the @SqlLogEnabled setting fails: the @PerfLog setting is restored, and the failure propagates.
    @Test
    void failingSqlLogRestore_stillRestoresThePerfLogSetting() {
        final AtomicBoolean armed = new AtomicBoolean();

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorSqlLogEnabled, priorMaxSqlLogLength), true)).thenAnswer(inv -> {
                if (armed.get()) {
                    throw new IllegalStateException("sql log restore failure");
                }

                return inv.callRealMethod();
            });

            for (final String label : counts().keySet()) {
                armed.set(true);
                final IllegalStateException thrown = inPropagation(label,
                        () -> assertThrows(IllegalStateException.class, counts().get(label)::getAsInt, label));
                armed.set(false);

                assertEquals("sql log restore failure", thrown.getMessage(), label);
                assertPerfLogRestored(label);
                JdbcUtil.setSqlLogEnabled(priorSqlLogEnabled, priorMaxSqlLogLength);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void reusedInvocationFailureDuringLogRestoreDoesNotFormASuppressionCycle(final boolean reuseOnFirstRestore) {
        final IllegalStateException methodFailure = new IllegalStateException("method");
        final IllegalStateException other = new IllegalStateException("other restore");
        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorPerfThreshold, priorMaxPerfSqlLogLength), true)).thenAnswer(inv -> {
                inv.callRealMethod();
                throw reuseOnFirstRestore ? methodFailure : other;
            });
            jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorSqlLogEnabled, priorMaxSqlLogLength), true)).thenAnswer(inv -> {
                inv.callRealMethod();
                throw reuseOnFirstRestore ? other : methodFailure;
            });

            assertSame(methodFailure, assertThrows(IllegalStateException.class, () -> dao.fail(methodFailure)));
            assertEquals(1, methodFailure.getSuppressed().length);
            assertSame(other, methodFailure.getSuppressed()[0]);
            assertEquals(0, other.getSuppressed().length);
            assertSqlLogRestored("reused failure");
            assertPerfLogRestored("reused failure");
        }
    }

    // Without failures, the annotation's settings apply during the call and are restored after it.
    @Test
    void settingsApplyDuringTheCallAndAreRestoredAfterIt() {
        for (final String label : counts().keySet()) {
            assertEquals(0, inPropagation(label, () -> counts().get(label).getAsInt()), label);
            assertSqlLogRestored(label);
            assertPerfLogRestored(label);
        }

        assertEquals(ANNO_SQL_LOG_LENGTH, dao.sqlLogLengthDuringCall());
        assertEquals(ANNO_PERF_THRESHOLD, dao.perfThresholdDuringCall());
        assertSqlLogRestored("default method");
        assertPerfLogRestored("default method");
    }

    // An InterruptedException thrown without being declared (Kotlin, a sneaky throw from a logger or appender) by the SECOND
    // restore, after the first restore failed too, ends up suppressed on the first restore's failure: the thread's
    // interrupt flag is re-set. Only a first restore failure suppressed on the method's failure re-set it.
    @Test
    void secondRestoreFailingWithAnUndeclaredInterruptedException_reSetsTheInterruptFlag() {
        final AtomicBoolean armed = new AtomicBoolean();
        final InterruptedException interrupted = new InterruptedException("sql log restore interrupted");

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorPerfThreshold, priorMaxPerfSqlLogLength), true)).thenAnswer(inv -> {
                inv.callRealMethod();

                if (armed.get()) {
                    throw new IllegalStateException("perf restore failure");
                }

                return null;
            });
            jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorSqlLogEnabled, priorMaxSqlLogLength), true)).thenAnswer(inv -> {
                inv.callRealMethod();

                if (armed.get()) {
                    throw interrupted; // undeclared: Answer.answer declares Throwable
                }

                return null;
            });

            for (final String label : counts().keySet()) {
                // The method succeeds: the first restore failure propagates, the interrupted second one is suppressed on it.
                final boolean[] flag = new boolean[1];
                final IllegalStateException thrown = inPropagation(label, () -> {
                    armed.set(true);

                    try {
                        return assertThrows(IllegalStateException.class, counts().get(label)::getAsInt, label);
                    } finally {
                        armed.set(false);
                        flag[0] = Thread.interrupted();
                    }
                });

                assertEquals("perf restore failure", thrown.getMessage(), label);
                assertEquals(1, thrown.getSuppressed().length, label);
                assertSame(interrupted, thrown.getSuppressed()[0], label);
                assertTrue(flag[0], label + ": the interrupt flag must be re-set for the suppressed InterruptedException");
                assertSqlLogRestored(label);
                assertPerfLogRestored(label);

                // The method fails: its failure stays primary and holds the first restore failure.
                final UncheckedSQLException failure = inPropagation(label, () -> {
                    armed.set(true);

                    try {
                        return assertThrows(UncheckedSQLException.class, missingCounts().get(label)::getAsInt, label);
                    } finally {
                        armed.set(false);
                        flag[0] = Thread.interrupted();
                    }
                });

                assertEquals(1, failure.getSuppressed().length, label);
                assertEquals("perf restore failure", failure.getSuppressed()[0].getMessage(), label);
                assertTrue(flag[0], label + ": the interrupt flag must be re-set for the suppressed InterruptedException");
                assertSqlLogRestored(label);
                assertPerfLogRestored(label);
            }
        } finally {
            Thread.interrupted();
        }
    }

    // An undeclared InterruptedException that is the only restore failure of a successful call propagates as the primary
    // failure: the flag is left alone (the caller sees the exception itself).
    @Test
    void restoreFailingWithAnUndeclaredInterruptedException_propagatesFromASuccessfulCallWithoutSettingTheFlag() {
        final AtomicBoolean armed = new AtomicBoolean();
        final InterruptedException interrupted = new InterruptedException("sql log restore interrupted");

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorSqlLogEnabled, priorMaxSqlLogLength), true)).thenAnswer(inv -> {
                inv.callRealMethod();

                if (armed.get()) {
                    throw interrupted;
                }

                return null;
            });

            armed.set(true);
            final Throwable thrown = assertThrows(Throwable.class, dao::countSupports);
            final boolean flagAfterSuccess = Thread.interrupted();
            final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, dao::countMissingSupports);
            final boolean flagAfterFailure = Thread.interrupted();
            armed.set(false);

            // The DAO method does not declare it, so the JDK proxy hands it over wrapped.
            assertSame(interrupted, thrown instanceof java.lang.reflect.UndeclaredThrowableException ? thrown.getCause() : thrown);
            assertEquals(false, flagAfterSuccess);

            // Suppressed on the method's failure: the flag is re-set.
            assertSame(interrupted, failure.getSuppressed()[0]);
            assertTrue(flagAfterFailure);
            assertSqlLogRestored("interrupted restore");
            assertPerfLogRestored("interrupted restore");
        } finally {
            Thread.interrupted();
        }
    }

    // A VirtualMachineError thrown by a restore while the method fails propagates (it was attached as suppressed to the
    // method's failure, so a caller handling that failure went on after it), after BOTH settings were restored, and holds
    // the method's failure as suppressed. A pre-built instance: nothing overflows here.
    @Test
    void virtualMachineErrorFromARestore_propagatesWithTheMethodFailureSuppressedAfterBothRestores() {
        // The failure each restore throws, if any. One stubbing per setter: an answer calling the real method must not be
        // stubbed again (the real method's own JdbcUtil calls would take the new stubbing).
        final Throwable[] perfRestoreFailure = new Throwable[1];
        final Throwable[] sqlLogRestoreFailure = new Throwable[1];
        final StackOverflowError perfError = new StackOverflowError("perf restore overflow");
        final StackOverflowError sqlLogError = new StackOverflowError("sql log restore overflow");

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            // The real setter runs first: it changes the setting and then fails while logging the change.
            jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorPerfThreshold, priorMaxPerfSqlLogLength), true)).thenAnswer(inv -> {
                inv.callRealMethod();

                if (perfRestoreFailure[0] != null) {
                    throw perfRestoreFailure[0];
                }

                return null;
            });
            jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorSqlLogEnabled, priorMaxSqlLogLength), true)).thenAnswer(inv -> {
                inv.callRealMethod();

                if (sqlLogRestoreFailure[0] != null) {
                    throw sqlLogRestoreFailure[0];
                }

                return null;
            });

            for (final String label : counts().keySet()) {
                // The first restore (the perf-log setting) overflows: the SQL-log setting is restored all the same.
                perfRestoreFailure[0] = perfError;
                StackOverflowError thrown = inPropagation(label, () -> assertThrows(StackOverflowError.class, missingCounts().get(label)::getAsInt, label));
                perfRestoreFailure[0] = null;

                assertSame(perfError, thrown, label);
                assertTrue(java.util.Arrays.stream(thrown.getSuppressed()).anyMatch(UncheckedSQLException.class::isInstance),
                        label + ": the method's failure must be suppressed on the error");
                assertSqlLogRestored(label);
                assertPerfLogRestored(label);

                // The second restore (the SQL-log setting) overflows.
                sqlLogRestoreFailure[0] = sqlLogError;
                thrown = inPropagation(label, () -> assertThrows(StackOverflowError.class, missingCounts().get(label)::getAsInt, label));
                sqlLogRestoreFailure[0] = null;

                assertSame(sqlLogError, thrown, label);
                assertTrue(java.util.Arrays.stream(thrown.getSuppressed()).anyMatch(UncheckedSQLException.class::isInstance),
                        label + ": the method's failure must be suppressed on the error");
                assertSqlLogRestored(label);
                assertPerfLogRestored(label);
            }

            // The first restore fails with an ordinary exception and the second one overflows while the method succeeds:
            // the error propagates and holds the first restore's failure.
            final IllegalStateException perfFailure = new IllegalStateException("perf restore failure");
            final StackOverflowError lateError = new StackOverflowError("late sql log restore overflow");

            perfRestoreFailure[0] = perfFailure;
            sqlLogRestoreFailure[0] = lateError;
            final StackOverflowError thrown = assertThrows(StackOverflowError.class, dao::countSupports);
            perfRestoreFailure[0] = null;
            sqlLogRestoreFailure[0] = null;

            assertSame(lateError, thrown);
            assertEquals(1, thrown.getSuppressed().length);
            assertSame(perfFailure, thrown.getSuppressed()[0]);
            assertSqlLogRestored("late error");
            assertPerfLogRestored("late error");
        }
    }

    // A VirtualMachineError thrown by the DAO method performance log while the method fails propagates too, after both
    // settings were restored, with the method's failure suppressed; an undeclared InterruptedException of the log is
    // suppressed on the method's failure and re-sets the interrupt flag.
    @Test
    void virtualMachineErrorFromThePerfLog_propagatesWithTheMethodFailureSuppressedAndSettingsRestored() {
        final Throwable[] loggerFailure = new Throwable[1];
        final Logger failingLogger = Mockito.mock(Logger.class);
        Mockito.when(failingLogger.isInfoEnabled()).thenAnswer(inv -> {
            if (loggerFailure[0] != null) {
                throw loggerFailure[0];
            }

            return false;
        });

        final FailingLoggerDao loggerDao;

        try (MockedStatic<LoggerFactory> loggerFactory = Mockito.mockStatic(LoggerFactory.class, Mockito.CALLS_REAL_METHODS)) {
            loggerFactory.when(() -> LoggerFactory.getLogger(FailingLoggerDao.class)).thenReturn(failingLogger);
            loggerDao = JdbcUtil.createDao(FailingLoggerDao.class, dataSource);
        }

        try {
            final StackOverflowError logError = new StackOverflowError("perf log overflow");
            loggerFailure[0] = logError;
            final StackOverflowError thrown = assertThrows(StackOverflowError.class, loggerDao::countMissing);

            assertSame(logError, thrown);
            assertEquals(1, thrown.getSuppressed().length);
            assertTrue(thrown.getSuppressed()[0] instanceof UncheckedSQLException);
            assertSqlLogRestored("perf log error");
            assertPerfLogRestored("perf log error");

            final InterruptedException interrupted = new InterruptedException("perf log interrupted");
            loggerFailure[0] = interrupted;
            final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, loggerDao::countMissing);
            final boolean flag = Thread.interrupted();

            assertEquals(1, failure.getSuppressed().length);
            assertSame(interrupted, failure.getSuppressed()[0]);
            assertTrue(flag);
            assertSqlLogRestored("perf log interrupted");
            assertPerfLogRestored("perf log interrupted");
        } finally {
            loggerFailure[0] = null;
            Thread.interrupted();
        }
    }

    @PerfLog(sqlPerfLogThresholdMillis = ANNO_PERF_THRESHOLD, maxSqlLogLength = ANNO_PERF_LENGTH, daoMethodPerfLogThresholdMillis = 0)
    @SqlLogEnabled(value = true, maxSqlLogLength = ANNO_SQL_LOG_LENGTH)
    public interface FailingLoggerDao extends UncheckedCrudDao<TlsRec, Long, FailingLoggerDao> {
        @Query("SELECT count(*) FROM tls_missing")
        int countMissing();
    }

    @PerfLog(sqlPerfLogThresholdMillis = ANNO_PERF_THRESHOLD, maxSqlLogLength = ANNO_PERF_LENGTH)
    @SqlLogEnabled(value = true, maxSqlLogLength = ANNO_SQL_LOG_LENGTH)
    public interface LogSettingsDao extends UncheckedCrudDao<TlsRec, Long, LogSettingsDao> {
        default void fail(final RuntimeException failure) {
            throw failure;
        }

        default Stream<Integer> trackedStream(final AtomicBoolean closed) {
            return Stream.of(Integer.valueOf(1)).onClose(() -> closed.set(true));
        }

        @Query("SELECT count(*) FROM tls_rec")
        int countSupports();

        @Query("SELECT count(*) FROM tls_missing")
        int countMissingSupports();

        @Transactional(propagation = Propagation.REQUIRED)
        @Query("SELECT count(*) FROM tls_rec")
        int countRequired();

        @Transactional(propagation = Propagation.REQUIRED)
        @Query("SELECT count(*) FROM tls_missing")
        int countMissingRequired();

        @Transactional(propagation = Propagation.MANDATORY)
        @Query("SELECT count(*) FROM tls_rec")
        int countMandatory();

        @Transactional(propagation = Propagation.MANDATORY)
        @Query("SELECT count(*) FROM tls_missing")
        int countMissingMandatory();

        @Transactional(propagation = Propagation.REQUIRES_NEW)
        @Query("SELECT count(*) FROM tls_rec")
        int countRequiresNew();

        @Transactional(propagation = Propagation.REQUIRES_NEW)
        @Query("SELECT count(*) FROM tls_missing")
        int countMissingRequiresNew();

        @Transactional(propagation = Propagation.NOT_SUPPORTED)
        @Query("SELECT count(*) FROM tls_rec")
        int countNotSupported();

        @Transactional(propagation = Propagation.NOT_SUPPORTED)
        @Query("SELECT count(*) FROM tls_missing")
        int countMissingNotSupported();

        default int sqlLogLengthDuringCall() {
            return JdbcUtil.sqlLogConfig().maxSqlLogLength;
        }

        default long perfThresholdDuringCall() {
            return JdbcUtil.getSqlPerfLogThresholdMillis();
        }
    }

    @Table("tls_rec")
    public static class TlsRec {
        @Id
        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }
}
