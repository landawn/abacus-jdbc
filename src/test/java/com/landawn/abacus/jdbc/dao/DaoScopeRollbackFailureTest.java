package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.jdbc.dao.CrudDaoTest.IdAnnotatedCrudDao;
import com.landawn.abacus.jdbc.dao.CrudDaoTest.IdAnnotatedEntity;
import com.landawn.abacus.jdbc.dao.DaoTest.TestDao;
import com.landawn.abacus.jdbc.dao.DaoTest.TestEntity;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.u.Optional;

/**
 * A DAO operation that opens its own transaction scope keeps its failure when the rollback ending that scope throws a
 * checked exception without declaring it (Kotlin, a sneaky throw by the driver): it is suppressed on the operation's
 * failure, and a suppressed {@link InterruptedException} re-sets the thread's interrupt flag.
 */
class DaoScopeRollbackFailureTest extends TestBase {

    @AfterEach
    void clearInterruptFlag() {
        Thread.interrupted();
    }

    // ---- DaoUtil.rollbackIfNotCommitted ----

    @Test
    void helperDoesNothingWithoutScopeAndWhenRollbackSucceeds() {
        assertDoesNotThrow(() -> DaoUtil.rollbackIfNotCommitted(null, null));
        assertDoesNotThrow(() -> DaoUtil.rollbackIfNotCommitted(null, new IllegalStateException("primary")));

        final SqlTransaction tran = mock(SqlTransaction.class);
        final IllegalStateException primary = new IllegalStateException("primary");

        DaoUtil.rollbackIfNotCommitted(tran, null);
        DaoUtil.rollbackIfNotCommitted(tran, primary);

        verify(tran, org.mockito.Mockito.times(2)).rollbackIfNotCommitted();
        assertEquals(0, primary.getSuppressed().length);
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void helperRethrowsRollbackFailureAsItselfWithoutPrimaryFailure() {
        for (final Throwable rollbackFailure : new Throwable[] { new UncheckedSQLException(new SQLException("rollback failed")),
                new IllegalStateException("rollback failed"), new AssertionError("rollback failed"), new IOException("rollback failed"),
                new InterruptedException("rollback interrupted") }) {
            final SqlTransaction tran = sneakyFailingTransaction(rollbackFailure);

            assertSame(rollbackFailure, assertThrows(Throwable.class, () -> DaoUtil.rollbackIfNotCommitted(tran, null)));
            // Propagating as itself, the InterruptedException still tells the caller about the interrupt.
            assertFalse(Thread.currentThread().isInterrupted());
        }
    }

    @Test
    void helperSuppressesRollbackFailureOnPrimaryFailure() {
        for (final Throwable rollbackFailure : new Throwable[] { new UncheckedSQLException(new SQLException("rollback failed")),
                new IllegalStateException("rollback failed"), new AssertionError("rollback failed"), new IOException("rollback failed") }) {
            final SQLException primary = new SQLException("primary");

            DaoUtil.rollbackIfNotCommitted(sneakyFailingTransaction(rollbackFailure), primary);

            assertSuppressed(primary, rollbackFailure);
            assertFalse(Thread.currentThread().isInterrupted());
        }

        final SQLException primary = new SQLException("primary");
        final InterruptedException interrupted = new InterruptedException("rollback interrupted");

        DaoUtil.rollbackIfNotCommitted(sneakyFailingTransaction(interrupted), primary);

        assertSuppressed(primary, interrupted);
        assertTrue(Thread.interrupted());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void helperRestoresWrappedInterruptOnlyWhenSuppressed(final boolean fatalRollback) {
        final UncheckedInterruptedException interrupt = new UncheckedInterruptedException(new InterruptedException("interrupted"));
        if (fatalRollback) {
            final StackOverflowError fatal = new StackOverflowError("rollback");
            final SqlTransaction tran = sneakyFailingTransaction(fatal);
            assertSame(fatal, assertThrows(StackOverflowError.class, () -> DaoUtil.rollbackIfNotCommitted(tran, interrupt)));
            assertSuppressed(fatal, interrupt);
        } else {
            final SQLException primary = new SQLException("operation");
            DaoUtil.rollbackIfNotCommitted(sneakyFailingTransaction(interrupt), primary);
            assertSuppressed(primary, interrupt);
        }
        assertTrue(Thread.interrupted());

        final SqlTransaction failing = sneakyFailingTransaction(interrupt);
        assertSame(interrupt, assertThrows(UncheckedInterruptedException.class, () -> DaoUtil.rollbackIfNotCommitted(failing, null)));
        assertFalse(Thread.interrupted());
    }

    @Test
    void helperDoesNotSuppressPrimaryFailureOnItself() {
        final IllegalStateException primary = new IllegalStateException("operation and rollback failure");

        DaoUtil.rollbackIfNotCommitted(sneakyFailingTransaction(primary), primary);

        assertEquals(0, primary.getSuppressed().length);
    }

    // BUG FIX: a VirtualMachineError of the rollback was suppressed on the operation's ordinary failure (an SQLException a
    // caller catches and retries, or an ordinary Error); it now propagates with that failure suppressed on it, as in the
    // library's other cleanup paths. A VirtualMachineError of the operation stays primary.
    @Test
    void helperRethrowsVirtualMachineErrorOfRollbackOverOperationFailureThatIsNone() {
        for (final Throwable primary : new Throwable[] { new SQLException("primary"), new IllegalStateException("primary"), new AssertionError("primary"),
                new IOException("primary") }) {
            final StackOverflowError rollbackFailure = new StackOverflowError("rollback");

            final SqlTransaction tran = sneakyFailingTransaction(rollbackFailure);

            assertSame(rollbackFailure, assertThrows(StackOverflowError.class, () -> DaoUtil.rollbackIfNotCommitted(tran, primary)));
            assertSuppressed(rollbackFailure, primary);
            assertEquals(0, primary.getSuppressed().length);
            assertFalse(Thread.currentThread().isInterrupted());
        }

        // Suppressed now, an undeclared InterruptedException of the operation re-sets the interrupt flag.
        final InterruptedException interrupted = new InterruptedException("operation interrupted");
        final OutOfMemoryError rollbackFailure = new OutOfMemoryError("rollback");

        final SqlTransaction tran = sneakyFailingTransaction(rollbackFailure);

        assertSame(rollbackFailure, assertThrows(OutOfMemoryError.class, () -> DaoUtil.rollbackIfNotCommitted(tran, interrupted)));
        assertSuppressed(rollbackFailure, interrupted);
        assertTrue(Thread.interrupted());

        final OutOfMemoryError primary = new OutOfMemoryError("operation");
        final StackOverflowError laterVmError = new StackOverflowError("rollback");

        DaoUtil.rollbackIfNotCommitted(sneakyFailingTransaction(laterVmError), primary);

        assertSuppressed(primary, laterVmError);
    }

    // ---- join deletes (the real transaction, whose connection's rollback throws) ----

    @ParameterizedTest(name = "unchecked={0}, collection={1}, byType={2}, interrupted={3}")
    @CsvSource({ "false, false, false, true", "false, false, true, true", "false, true, false, true", "false, true, true, true", "true, false, false, true",
            "true, false, true, true", "true, true, false, true", "true, true, true, true", "false, false, false, false", "false, false, true, false",
            "false, true, false, false", "false, true, true, false", "true, false, false, false", "true, false, true, false", "true, true, false, false",
            "true, true, true, false" })
    void failedJoinDeleteKeepsItsFailureWhenRollbackThrowsUndeclaredCheckedException(final boolean unchecked, final boolean collection, final boolean byType,
            final boolean interrupted) throws SQLException {
        final JoinDeleteFixture fixture = new JoinDeleteFixture(unchecked);
        final IllegalStateException primary = new IllegalStateException("delete failed");
        final Exception rollbackFailure = interrupted ? new InterruptedException("rollback interrupted") : new IOException("rollback failed");
        doAnswer(invocation -> {
            throw rollbackFailure;
        }).when(fixture.connection).rollback();

        if (collection) {
            doThrow(primary).when(fixture.dao).deleteJoinEntities(fixture.parents, "orders");
        } else {
            doThrow(primary).when(fixture.dao).deleteJoinEntities(fixture.parent, "orders");
        }

        try (MockedStatic<DaoUtil> metadata = fixture.mockMetadata();
             MockedStatic<JoinInfo> joinInfo = mockStatic(JoinInfo.class)) {
            assertSame(primary, assertThrows(IllegalStateException.class, () -> fixture.delete(collection, byType)));
        }

        assertSuppressed(primary, rollbackFailure);
        assertEquals(interrupted, Thread.interrupted());
        verify(fixture.connection).rollback();
        verify(fixture.connection, never()).commit();
    }

    @ParameterizedTest(name = "unchecked={0}, collection={1}, byType={2}")
    @CsvSource({ "false, false, false", "false, false, true", "false, true, false", "false, true, true", "true, false, false", "true, false, true",
            "true, true, false", "true, true, true" })
    void successfulJoinDeleteCommitsWithoutRollback(final boolean unchecked, final boolean collection, final boolean byType) throws SQLException {
        final JoinDeleteFixture fixture = new JoinDeleteFixture(unchecked);

        for (final String property : fixture.properties) {
            if (collection) {
                doReturn(2).when(fixture.dao).deleteJoinEntities(fixture.parents, property);
            } else {
                doReturn(2).when(fixture.dao).deleteJoinEntities(fixture.parent, property);
            }
        }

        try (MockedStatic<DaoUtil> metadata = fixture.mockMetadata();
             MockedStatic<JoinInfo> joinInfo = mockStatic(JoinInfo.class)) {
            assertEquals(4, fixture.delete(collection, byType));
        }

        verify(fixture.connection).commit();
        verify(fixture.connection, never()).rollback();
        assertFalse(Thread.currentThread().isInterrupted());
    }

    // ---- Dao.upsert / CrudDao.upsert / CrudDao.batchUpsert (their scope mocked) ----

    @ParameterizedTest(name = "interrupted={0}")
    @CsvSource({ "true", "false" })
    void failedDaoUpsertKeepsItsFailureWhenRollbackThrowsUndeclaredCheckedException(final boolean interrupted) throws SQLException {
        final TestDao dao = mock(TestDao.class, CALLS_REAL_METHODS);
        final DataSource dataSource = mock(DataSource.class);
        final Condition cond = mock(Condition.class);
        final SQLException primary = new SQLException("lookup failed");
        final Exception rollbackFailure = interrupted ? new InterruptedException("rollback interrupted") : new IOException("rollback failed");
        final SqlTransaction tran = sneakyFailingTransaction(rollbackFailure);
        doReturn(dataSource).when(dao).dataSource();
        doThrow(primary).when(dao).findOnlyOne(cond);

        try (MockedStatic<JdbcUtil> jdbcUtil = mockScope(dataSource, tran)) {
            assertSame(primary, assertThrows(SQLException.class, () -> dao.upsert(new TestEntity(), cond)));
        }

        assertSuppressed(primary, rollbackFailure);
        assertEquals(interrupted, Thread.interrupted());
        verify(tran, never()).commit();
    }

    @Test
    void successfulDaoUpsertCommitsItsScope() throws SQLException {
        final TestDao dao = mock(TestDao.class, CALLS_REAL_METHODS);
        final DataSource dataSource = mock(DataSource.class);
        final Condition cond = mock(Condition.class);
        final SqlTransaction tran = mock(SqlTransaction.class);
        final TestEntity entity = new TestEntity();
        doReturn(dataSource).when(dao).dataSource();
        doReturn(Optional.empty()).when(dao).findOnlyOne(cond);
        org.mockito.Mockito.doNothing().when(dao).save(entity);

        try (MockedStatic<JdbcUtil> jdbcUtil = mockScope(dataSource, tran)) {
            assertSame(entity, dao.upsert(entity, cond));
        }

        verify(tran).commit();
        verify(tran).rollbackIfNotCommitted();
    }

    @ParameterizedTest(name = "interrupted={0}")
    @CsvSource({ "true", "false" })
    void failedCrudDaoUpsertKeepsItsFailureWhenRollbackThrowsUndeclaredCheckedException(final boolean interrupted) throws SQLException {
        final IdAnnotatedCrudDao dao = mock(IdAnnotatedCrudDao.class, CALLS_REAL_METHODS);
        final DataSource dataSource = mock(DataSource.class);
        final Condition cond = mock(Condition.class);
        final SQLException primary = new SQLException("lookup failed");
        final Exception rollbackFailure = interrupted ? new InterruptedException("rollback interrupted") : new IOException("rollback failed");
        final SqlTransaction tran = sneakyFailingTransaction(rollbackFailure);
        doReturn(dataSource).when(dao).dataSource();
        doThrow(primary).when(dao).findOnlyOne(cond);

        try (MockedStatic<JdbcUtil> jdbcUtil = mockScope(dataSource, tran)) {
            assertSame(primary, assertThrows(SQLException.class, () -> dao.upsert(new IdAnnotatedEntity(), cond)));
        }

        assertSuppressed(primary, rollbackFailure);
        assertEquals(interrupted, Thread.interrupted());
        verify(tran, never()).commit();
    }

    @Test
    void successfulCrudDaoUpsertCommitsItsScope() throws SQLException {
        final IdAnnotatedCrudDao dao = mock(IdAnnotatedCrudDao.class, CALLS_REAL_METHODS);
        final DataSource dataSource = mock(DataSource.class);
        final Condition cond = mock(Condition.class);
        final SqlTransaction tran = mock(SqlTransaction.class);
        final IdAnnotatedEntity entity = new IdAnnotatedEntity();
        doReturn(dataSource).when(dao).dataSource();
        doReturn(Optional.empty()).when(dao).findOnlyOne(cond);
        doReturn(1L).when(dao).insert(entity);

        try (MockedStatic<JdbcUtil> jdbcUtil = mockScope(dataSource, tran)) {
            assertSame(entity, dao.upsert(entity, cond));
        }

        verify(tran).commit();
        verify(tran).rollbackIfNotCommitted();
    }

    @ParameterizedTest(name = "interrupted={0}")
    @CsvSource({ "true", "false" })
    void failedCrudDaoBatchUpsertKeepsItsFailureWhenRollbackThrowsUndeclaredCheckedException(final boolean interrupted) throws SQLException {
        final IdAnnotatedCrudDao dao = mock(IdAnnotatedCrudDao.class, CALLS_REAL_METHODS);
        final IdAnnotatedEntity toUpdate = new IdAnnotatedEntity();
        toUpdate.setId(1L);
        toUpdate.setName("existing");
        final IdAnnotatedEntity toInsert = new IdAnnotatedEntity();
        toInsert.setId(2L);
        toInsert.setName("new");
        final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
        dbEntity.setId(1L);
        dbEntity.setName("existing");

        final DataSource dataSource = mock(DataSource.class);
        final SQLException primary = new SQLException("batch insert failed");
        final Exception rollbackFailure = interrupted ? new InterruptedException("rollback interrupted") : new IOException("rollback failed");
        final SqlTransaction tran = sneakyFailingTransaction(rollbackFailure);
        doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.any(Condition.class));
        doReturn(Optional.empty()).when(dao).findOnlyOne(ArgumentMatchers.any(Condition.class));
        doReturn(dataSource).when(dao).dataSource();
        doThrow(primary).when(dao).batchInsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.anyInt());

        try (MockedStatic<JdbcUtil> jdbcUtil = mockScope(dataSource, tran)) {
            assertSame(primary, assertThrows(SQLException.class, () -> dao.batchUpsert(List.of(toUpdate, toInsert), List.of("name"), 10)));
        }

        assertSuppressed(primary, rollbackFailure);
        assertEquals(interrupted, Thread.interrupted());
        verify(tran, never()).commit();
    }

    private static void assertSuppressed(final Throwable primary, final Throwable rollbackFailure) {
        assertEquals(1, primary.getSuppressed().length);
        assertSame(rollbackFailure, primary.getSuppressed()[0]);
    }

    /** A scope whose rollback throws {@code failure} as it is, also a checked exception the method does not declare. */
    private static SqlTransaction sneakyFailingTransaction(final Throwable failure) {
        final SqlTransaction tran = mock(SqlTransaction.class);
        doAnswer(invocation -> {
            throw failure;
        }).when(tran).rollbackIfNotCommitted();
        return tran;
    }

    private static MockedStatic<JdbcUtil> mockScope(final DataSource dataSource, final SqlTransaction tran) {
        // Do not cache Mockito's empty metadata for the entity if this rollback test runs first.
        final var columns = JdbcUtil.getSelectPropNames(IdAnnotatedEntity.class);
        final MockedStatic<JdbcUtil> jdbcUtil = mockStatic(JdbcUtil.class);
        jdbcUtil.when(() -> JdbcUtil.getSelectPropNames(IdAnnotatedEntity.class)).thenReturn(columns);
        jdbcUtil.when(() -> JdbcUtil.isInTransaction(dataSource)).thenReturn(true);
        jdbcUtil.when(() -> JdbcUtil.beginTransaction(dataSource)).thenReturn(tran);
        return jdbcUtil;
    }

    private static final class JoinDeleteFixture {
        final JoinEntityDeleteOps<Parent, ?> dao;
        final Connection connection = mock(Connection.class);
        final Parent parent = new Parent();
        final List<Parent> parents = List.of(parent);
        final List<String> properties = List.of("orders", "addresses");

        @SuppressWarnings("unchecked")
        JoinDeleteFixture(final boolean unchecked) throws SQLException {
            dao = unchecked ? mock(UncheckedParentDao.class, CALLS_REAL_METHODS) : mock(CheckedParentDao.class, CALLS_REAL_METHODS);
            final DataSource dataSource = mock(DataSource.class);
            when(((DaoBase<Parent, ?>) dao).dataSource()).thenReturn(dataSource);
            when(dataSource.getConnection()).thenReturn(connection);
            when(connection.getAutoCommit()).thenReturn(true);
        }

        // The deletes of several names check every name against the join metadata (JoinInfo) first; this mocked DAO has none,
        // so the check is stubbed out.
        MockedStatic<DaoUtil> mockMetadata() {
            return mockStatic(DaoUtil.class,
                    invocation -> invocation.getMethod().getName().equals("getJoinEntityPropNamesByType") ? properties : CALLS_REAL_METHODS.answer(invocation));
        }

        int delete(final boolean collection, final boolean byType) throws SQLException {
            if (collection) {
                return byType ? dao.deleteJoinEntities(parents, Object.class) : dao.deleteJoinEntities(parents, properties);
            }

            return byType ? dao.deleteJoinEntities(parent, Object.class) : dao.deleteJoinEntities(parent, properties);
        }
    }

    private interface CheckedParentDao extends Dao<Parent, CheckedParentDao>, JoinEntityHelper<Parent, CheckedParentDao> {
    }

    private interface UncheckedParentDao extends UncheckedDao<Parent, UncheckedParentDao>, UncheckedJoinEntityHelper<Parent, UncheckedParentDao> {
    }

    private static final class Parent {
    }
}
