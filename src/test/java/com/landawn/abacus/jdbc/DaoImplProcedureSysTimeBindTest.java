package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.sql.Timestamp;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.Dao;

/**
 * A procedure method with {@code injectCurrentTimeParameters} enabled must not bind a reserved system-time parameter with
 * {@code @Bind}: the injected current time is bound after the method arguments and silently overwrote the caller's value.
 * Non-procedure SQL was already rejected at DAO creation; procedures were not.
 */
class DaoImplProcedureSysTimeBindTest extends JdbcUtilTestSupport {

    @BeforeEach
    void stubCallableStatement() throws SQLException {
        when(mockCallableStatement.getConnection()).thenReturn(mockConnection);
        when(mockCallableStatement.getUpdateCount()).thenReturn(-1);
    }

    @Test
    void singleParameterProcedureBindingReservedSysTimeIsRejected() {
        final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
                () -> JdbcUtil.createDao(SingleReservedBindProcedureDao.class, mockDataSource));
        assertTrue(ex.getMessage().contains("injectCurrentTimeParameters"), ex.getMessage());
        assertTrue(ex.getMessage().contains("run"), ex.getMessage());
    }

    @Test
    void multiParameterProcedureBindingReservedSysTimeIsRejected() {
        for (final Class<?> daoClass : new Class<?>[] { MultiReservedNowBindProcedureDao.class, MultiReservedSysDateBindProcedureDao.class }) {
            final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
                    () -> JdbcUtil.createDao((Class) daoClass, mockDataSource), daoClass.getSimpleName());
            assertTrue(ex.getMessage().contains("injectCurrentTimeParameters"), ex.getMessage());
        }
    }

    @Test
    void reservedSysTimeBindWithoutInjectionIsAcceptedAndBindsTheCallerValue() throws SQLException {
        final NoInjectionProcedureDao dao = JdbcUtil.createDao(NoInjectionProcedureDao.class, mockDataSource);
        clearInvocations(mockCallableStatement);
        final Timestamp ts = Timestamp.valueOf("2001-02-03 04:05:06");

        dao.runSingle(ts);
        verify(mockCallableStatement).setTimestamp("now", ts);
        verify(mockCallableStatement).execute();
        clearInvocations(mockCallableStatement);

        dao.runMulti(ts, "x");
        verify(mockCallableStatement).setTimestamp("sysTime", ts);
        verify(mockCallableStatement).setString("a", "x");
        verify(mockCallableStatement).execute();
    }

    @Test
    void injectionWithOtherBindNamesIsAcceptedAndInjectsTheCurrentTime() throws SQLException {
        final InjectionWithOtherBindsProcedureDao dao = JdbcUtil.createDao(InjectionWithOtherBindsProcedureDao.class, mockDataSource);
        clearInvocations(mockCallableStatement);

        dao.runSingle("x");
        verify(mockCallableStatement).setString("a", "x");
        verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
        clearInvocations(mockCallableStatement);

        dao.runMulti("x", "y");
        verify(mockCallableStatement).setString("a", "x");
        verify(mockCallableStatement).setString("b", "y");
        verify(mockCallableStatement).setTimestamp(eq("sysTime"), any(Timestamp.class));
    }

    // With positional SQL a @Bind name is the driver's procedure parameter name, and no current time is injected (there is
    // no :now marker), so the reserved names stay usable there.
    @Test
    void positionalProcedureWithReservedBindNameIsAcceptedUnderInjection() throws SQLException {
        final PositionalReservedNameProcedureDao dao = JdbcUtil.createDao(PositionalReservedNameProcedureDao.class, mockDataSource);
        clearInvocations(mockCallableStatement);
        final Timestamp ts = Timestamp.valueOf("2001-02-03 04:05:06");

        dao.run(ts);
        // Exactly one "now" timestamp is bound, the caller's: nothing is injected over it.
        verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
        verify(mockCallableStatement).setTimestamp("now", ts);
        verify(mockCallableStatement).execute();
    }

    @Test
    void twoProcedureArgumentsCannotSetTheSameDriverParameter() {
        for (final Class<? extends Dao<?, ?>> type : java.util.List.of(DuplicateNamedProcedureDao.class, DuplicatePositionalProcedureDao.class)) {
            final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(type, mockDataSource));
            assertTrue(failure.getMessage().contains("same named parameter"), failure.getMessage());
        }
    }

    interface DuplicateNamedProcedureDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, DuplicateNamedProcedureDao> {
        @Query(value = "{call p(:a, :b)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        Jdbc.OutParamResult run(@Bind("a") String first, @Bind("a") String second) throws SQLException;
    }

    interface DuplicatePositionalProcedureDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, DuplicatePositionalProcedureDao> {
        @Query(value = "{call p(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        Jdbc.OutParamResult run(@Bind("a") String first, @Bind("a") String second) throws SQLException;
    }

    interface SingleReservedBindProcedureDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, SingleReservedBindProcedureDao> {
        @Query(value = "{call p(:now)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(@Bind("now") Timestamp now) throws SQLException;
    }

    interface MultiReservedNowBindProcedureDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, MultiReservedNowBindProcedureDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(@Bind("now") Timestamp now, @Bind("a") String a) throws SQLException;
    }

    interface MultiReservedSysDateBindProcedureDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, MultiReservedSysDateBindProcedureDao> {
        @Query(value = "{call p(:a, :sysDate)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(@Bind("a") String a, @Bind("sysDate") java.sql.Date sysDate) throws SQLException;
    }

    interface NoInjectionProcedureDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, NoInjectionProcedureDao> {
        @Query(value = "{call p(:now)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        Jdbc.OutParamResult runSingle(@Bind("now") Timestamp now) throws SQLException;

        @Query(value = "{call p(:sysTime, :a)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        Jdbc.OutParamResult runMulti(@Bind("sysTime") Timestamp sysTime, @Bind("a") String a) throws SQLException;
    }

    interface InjectionWithOtherBindsProcedureDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, InjectionWithOtherBindsProcedureDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult runSingle(@Bind("a") String a) throws SQLException;

        @Query(value = "{call p(:a, :b, :sysTime)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult runMulti(@Bind("a") String a, @Bind("b") String b) throws SQLException;
    }

    interface PositionalReservedNameProcedureDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, PositionalReservedNameProcedureDao> {
        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(@Bind("now") Timestamp now) throws SQLException;
    }
}
