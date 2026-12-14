package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.CallableStatement;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.BindList;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.SqlFragmentList;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Seid;

class DaoImplAnnotatedBindingTest extends DaoImplAnnotatedQueryTestSupport {

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void optionalFragmentList_omitsTheClauseWhenNoFragmentsAreSupplied(final boolean absent) throws SQLException {
        final BindingDao dao = create(BindingDao.class);
        when(statement.executeUpdate()).thenReturn(1);

        assertEquals(1, dao.touchSelected(absent ? null : List.of("AND score > 0"), 42L));

        final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertEquals("UPDATE coverage_record SET score = 1 WHERE id = ?" + (absent ? "" : " AND score > 0"), sql.getValue().trim());
        verify(statement).setLong(1, 42L);
        verify(statement).close();
    }

    @Test
    void singleList_expandsOnlyTheListAndBindsInInputOrder() throws SQLException {
        final BindingDao dao = create(BindingDao.class);
        when(statement.executeUpdate()).thenReturn(2);

        assertEquals(2, dao.remove(new long[] { 13, 5, 13 }));

        verify(statement).setLong(1, 13L);
        verify(statement).setLong(2, 5L);
        verify(statement).setLong(3, 13L);
        verify(statement).close();
        verify(connection).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    @SuppressWarnings("deprecation")
    void namedArguments_bindEveryOccurrenceFromAnEntityIdOrMap(final boolean entityId) throws SQLException {
        final BindingDao dao = create(BindingDao.class);
        when(statement.executeUpdate()).thenReturn(1);

        assertEquals(1, entityId ? dao.touch(Seid.of("record").set("id", 11L)) : dao.touch(Map.of("id", 11L)));

        verify(statement).setLong(1, 11L);
        verify(statement).setLong(2, 11L);
        verify(statement).executeUpdate();
        verify(statement).close();
    }

    @Test
    void procedureMap_usesDriverParameterNamesInsteadOfMapOrder() throws SQLException {
        final BindingDao dao = create(BindingDao.class);
        final CallableStatement call = mock(CallableStatement.class);
        when(connection.prepareCall("{call set_score(?, ?)}")).thenReturn(call);
        when(call.executeUpdate()).thenReturn(1);

        assertEquals(1, dao.changeScore(Map.of("score", 40, "id", 11L)));
        verify(call).setInt("score", 40);
        verify(call).setLong("id", 11L);
        verify(call).close();
        verify(connection).close();
    }

    @Test
    void procedureClock_usesOneInstantForNamedDateAndTimestampBindings() throws SQLException {
        final BindingDao dao = create(BindingDao.class);
        final CallableStatement call = mock(CallableStatement.class);
        when(connection.prepareCall("{call touch_record(:id, :sysDate, :sysTime)}")).thenReturn(call);
        when(call.executeUpdate()).thenReturn(1);

        assertEquals(1, dao.touchRecord(17L));

        final ArgumentCaptor<Date> date = ArgumentCaptor.forClass(Date.class);
        final ArgumentCaptor<Timestamp> timestamp = ArgumentCaptor.forClass(Timestamp.class);
        verify(call).setLong("id", 17L);
        verify(call).setDate(eq("sysDate"), date.capture());
        verify(call).setTimestamp(eq("sysTime"), timestamp.capture());
        assertEquals(timestamp.getValue().getTime(), date.getValue().getTime());
        verify(call).close();
        verify(connection).close();
    }

    @Test
    void expandedSql_resolvesTheSingleValueSeparatelyFromInjectedParametersOnEachCall() throws SQLException {
        final BindingDao dao = create(BindingDao.class);
        when(statement.executeUpdate()).thenReturn(2, 1);

        assertEquals(2, dao.touchWhere("id = :key OR score = :key", 8));
        assertEquals(1, dao.touchWhere("score = :other", 15));

        verify(statement).setInt(2, 8);
        verify(statement).setInt(3, 8);
        verify(statement).setInt(2, 15);
        verify(statement, times(2)).setTimestamp(eq(1), any(Timestamp.class));
        verify(statement, times(2)).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "score > 1", "score = :first OR id = :second", "changed < :sysTime" })
    void expandedSql_rejectsMissingOrAmbiguousValueNamesBeforeOpeningAConnection(final String predicate) throws SQLException {
        final BindingDao dao = create(BindingDao.class);
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> dao.touchWhere(predicate, 3));
        assertTrue(failure.getMessage().contains("touchWhere"));
        verifyNoInteractions(source, connection, statement);
    }

    @Test
    void expandedSql_bindNamesFollowSqlOrderIncludingRepeatedNames() throws SQLException {
        final BindingDao dao = create(BindingDao.class);
        when(statement.executeUpdate()).thenReturn(2);

        assertEquals(2, dao.rename("id = :id OR name = :name", 3L, "new"));

        verify(statement).setString(1, "new");
        verify(statement).setLong(2, 3L);
        verify(statement).setString(3, "new");
        verify(statement).close();
    }

    @Test
    void timeParameters_everyBatchEntrySharesOneInstantAcrossItsTimeColumns() throws SQLException {
        final BindingDao dao = create(BindingDao.class);
        when(statement.executeBatch()).thenReturn(new int[] { 1, 1 });

        assertEquals(2, dao.touchBatch(List.of(9L, 4L)));

        final ArgumentCaptor<Timestamp> now = ArgumentCaptor.forClass(Timestamp.class);
        final ArgumentCaptor<Timestamp> sysTime = ArgumentCaptor.forClass(Timestamp.class);
        final ArgumentCaptor<Date> sysDate = ArgumentCaptor.forClass(Date.class);
        verify(statement, times(2)).setTimestamp(eq(1), now.capture());
        verify(statement, times(2)).setTimestamp(eq(2), sysTime.capture());
        verify(statement, times(2)).setDate(eq(3), sysDate.capture());
        for (int i = 0; i < 2; i++) {
            assertEquals(now.getAllValues().get(i), sysTime.getAllValues().get(i));
            assertEquals(now.getAllValues().get(i).getTime(), sysDate.getAllValues().get(i).getTime());
        }
        verify(statement).setLong(4, 9L);
        verify(statement).setLong(4, 4L);
        verify(statement, times(2)).addBatch();
        verify(statement).executeBatch();
        verify(statement).close();
    }

    @Test
    void statementConfigurationFailure_closesTheStatementOnlyOnce() throws SQLException {
        final BindingDao dao = create(BindingDao.class);
        final SQLException failure = new SQLException("timeout rejected");
        final AssertionError closeFailure = new AssertionError("close failed");
        doThrow(failure).when(statement).setQueryTimeout(3);
        doThrow(closeFailure).when(statement).close();

        assertSame(failure, assertThrows(SQLException.class, () -> dao.timed(5)));
        assertEquals(List.of(closeFailure), List.of(failure.getSuppressed()));
        verify(statement, never()).executeUpdate();
        verify(statement).close();
        verify(connection).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void injectedParameterFailure_preservesBothFailuresWhenCloseAlsoFails(final boolean fatalClose) throws SQLException {
        final BindingDao dao = create(BindingDao.class);
        final SQLException failure = new SQLException("timestamp rejected");
        final Error closeFailure = fatalClose ? new InternalError("close failed") : new AssertionError("close failed");
        doThrow(failure).when(statement).setTimestamp(eq(1), any(Timestamp.class));
        doThrow(closeFailure).when(statement).close();

        final Throwable thrown = fatalClose ? assertThrows(InternalError.class, () -> dao.touchWhere("score = :score", 3))
                : assertThrows(SQLException.class, () -> dao.touchWhere("score = :score", 3));
        assertSame(fatalClose ? closeFailure : failure, thrown);
        assertTrue(List.of(thrown.getSuppressed()).contains(fatalClose ? failure : closeFailure));
        verify(statement, never()).executeUpdate();
        verify(statement).close();
        verify(connection).close();
    }

    @Test
    void multipleStatements_fillTheDefaultMethodVarargsAndRejectExplicitOverrides() throws SQLException {
        final BindingDao dao = create(BindingDao.class);
        assertEquals(List.of("SELECT id FROM coverage_record", "SELECT name FROM coverage_record"), dao.statements());
        assertThrows(IllegalArgumentException.class, () -> dao.statements("SELECT 1"));
        verify(source, never()).getConnection();
    }

    @Test
    void dslAccessor_retainsTheConfiguredDialectWithoutQueryingTheDatabase() throws SQLException {
        final BindingDao dao = JdbcUtil.createDao(BindingDao.class, source, Dsl.PAC.sqlDialect());
        assertEquals(Dsl.PAC.sqlDialect(), dao.dsl().sqlDialect());
        verify(source, never()).getConnection();
    }

    public interface BindingDao extends CrudDao<Record, Long, BindingDao> {
        Dsl dsl();

        @Query({ "SELECT id FROM coverage_record", "SELECT name FROM coverage_record" })
        default List<String> statements(final String... sqls) {
            return List.of(sqls);
        }

        String BY_ID = "UPDATE coverage_record SET score = score + 1 WHERE id = :id OR score = :id";

        @Query("DELETE FROM coverage_record WHERE id IN ({ids})")
        int remove(@BindList("ids") long[] ids) throws SQLException;

        @Query("UPDATE coverage_record SET score = 1 WHERE id = ? {conditions}")
        int touchSelected(@SqlFragmentList("conditions") List<String> conditions, long id) throws SQLException;

        @Query(BY_ID)
        int touch(Map<String, Long> arguments) throws SQLException;

        @Query(BY_ID)
        int touch(EntityId id) throws SQLException;

        @Query(value = "{call touch_record(:id, :sysDate, :sysTime)}", procedure = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int touchRecord(@Bind("id") long id) throws SQLException;

        @Query(value = "{call set_score(?, ?)}", procedure = true, op = QueryOperation.update)
        int changeScore(Map<String, Object> arguments) throws SQLException;

        @Query(value = "UPDATE coverage_record SET changed = :now WHERE {condition}", collectionAsSingleParameter = true, fragmentsContainNamedParameters = true, injectCurrentTimeParameters = true)
        int touchWhere(@SqlFragment("condition") String condition, int value) throws SQLException;

        @Query(value = "UPDATE coverage_record SET name = :name WHERE {condition}", fragmentsContainNamedParameters = true)
        int rename(@SqlFragment("{condition}") String condition, @Bind("id") long id, @Bind("name") String name) throws SQLException;

        @Query(value = "UPDATE coverage_record SET changed = :now, touched = :sysTime, changed_date = :sysDate WHERE id = :id", batch = true, collectionAsSingleParameter = true, injectCurrentTimeParameters = true)
        int touchBatch(List<Long> ids) throws SQLException;

        @Query(value = "UPDATE coverage_record SET score = ?", queryTimeoutSeconds = 3)
        int timed(int score) throws SQLException;
    }
}
