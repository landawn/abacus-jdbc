package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.annotation.OutParameter;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.type.TypeFactory;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Tuple.Tuple3;

/**
 * Unannotated inputs of a named procedure call are bound to markers 1..n and the injected current time by name afterwards.
 * A system-time marker among those positions received an argument, was overwritten by the time and left a later marker
 * unbound, so every call failed; such a method is now rejected when the DAO is created. When the number of positions is
 * only known per call (a single Collection/array argument, the rows of a batch), every system-time marker must follow
 * every input marker. Registered outputs can follow it.
 */
class DaoImplProcedureSysTimePositionalInputTest extends JdbcUtilTestSupport {

    @BeforeEach
    void stubCallableStatement() throws SQLException {
        when(mockCallableStatement.getConnection()).thenReturn(mockConnection);
        when(mockCallableStatement.getUpdateCount()).thenReturn(-1);
    }

    @Test
    void aSystemTimeMarkerAmongThePositionalInputsIsRejectedAtCreation() {
        for (final Class<? extends Dao<?, ?>> type : List.of(LeadingNowDao.class, MiddleSysDateDao.class)) {
            final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(type, mockDataSource),
                    type.getSimpleName());
            assertTrue(failure.getMessage().contains("@Bind"), failure.getMessage());
            assertTrue(failure.getMessage().contains("run"), failure.getMessage());
        }
    }

    @Test
    void systemTimeMarkersAfterThePositionalInputsStillWork() throws SQLException {
        final TrailingNowDao dao = JdbcUtil.createDao(TrailingNowDao.class, mockDataSource);
        clearInvocations(mockCallableStatement);

        dao.run("x");
        verify(mockCallableStatement).setString(1, "x");
        verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
        verify(mockCallableStatement).execute();
    }

    @Test
    void aSystemTimeMarkerBeforeAnotherMarkerIsRejectedForVariableSizeInputsAndBatches() {
        for (final Class<? extends Dao<?, ?>> type : List.of(LeadingNowListDao.class, LeadingNowArrayDao.class, MiddleSysTimeListDao.class,
                LeadingNowBatchDao.class, MiddleSysDateBatchDao.class)) {
            final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(type, mockDataSource),
                    type.getSimpleName());
            assertTrue(failure.getMessage().contains("system-time"), failure.getMessage());
            assertTrue(failure.getMessage().contains("run"), failure.getMessage());
        }

        // @Bind is now rejected uniformly on all batch methods (consistent with @BindList).
        final UnsupportedOperationException boundBatchFailure = assertThrows(UnsupportedOperationException.class,
                () -> JdbcUtil.createDao(LeadingNowBoundBatchDao.class, mockDataSource), LeadingNowBoundBatchDao.class.getSimpleName());
        assertTrue(boundBatchFailure.getMessage().contains("@Bind is not supported on batch method"), boundBatchFailure.getMessage());
    }

    @Test
    void variableSizeInputsBeforeTrailingSystemTimeMarkersStillWork() throws SQLException {
        final TrailingNowListDao listDao = JdbcUtil.createDao(TrailingNowListDao.class, mockDataSource);
        final TrailingNowArrayDao arrayDao = JdbcUtil.createDao(TrailingNowArrayDao.class, mockDataSource);
        clearInvocations(mockCallableStatement);

        listDao.run(List.of("x", "y"));
        verify(mockCallableStatement).setString(1, "x");
        verify(mockCallableStatement).setString(2, "y");
        verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
        verify(mockCallableStatement).execute();

        clearInvocations(mockCallableStatement);
        arrayDao.run(new Object[] { "z" });
        verify(mockCallableStatement).setString(1, "z");
        verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
    }

    @Test
    void aBatchWithTrailingSystemTimeMarkersStillWorks() throws SQLException {
        when(mockCallableStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
        final TrailingNowBatchDao dao = JdbcUtil.createDao(TrailingNowBatchDao.class, mockDataSource);
        clearInvocations(mockCallableStatement);

        dao.run(List.of("x", "y"));
        verify(mockCallableStatement).setString(1, "x");
        verify(mockCallableStatement).setString(1, "y");
        verify(mockCallableStatement, times(2)).setTimestamp(eq("now"), any(Timestamp.class));
        verify(mockCallableStatement, times(2)).addBatch();
    }

    @Test
    void layoutsThatCannotReceiveAPositionalInputAreStillAccepted() throws SQLException {
        // A Map binds by name; a single collectionAsSingleParameter batch row fills marker 1 only; a fixed number of
        // inputs fills a known prefix, so a later marker (e.g. an OUT parameter) may follow the system-time marker.
        final LeadingNowMapDao mapDao = JdbcUtil.createDao(LeadingNowMapDao.class, mockDataSource);
        JdbcUtil.createDao(SingleValueBatchDao.class, mockDataSource);
        JdbcUtil.createDao(FixedInputBeforeNowAndOutDao.class, mockDataSource);
        clearInvocations(mockCallableStatement);

        mapDao.run(Map.of("a", "x"));
        verify(mockCallableStatement, never()).setString(anyInt(), any());
        verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
    }

    @Test
    void variableInputsMayEndBeforeAClockAndRegisteredOutput() throws SQLException {
        final PositionalOutDao positional = JdbcUtil.createDao(PositionalOutDao.class, mockDataSource);
        final NamedOutDao named = JdbcUtil.createDao(NamedOutDao.class, mockDataSource);
        clearInvocations(mockCallableStatement);

        positional.run(List.of("x"));
        named.run(new Object[] { "y" });
        verify(mockCallableStatement).registerOutParameter(3, Types.VARCHAR);
        verify(mockCallableStatement).registerOutParameter("result", Types.VARCHAR);
        verify(mockCallableStatement, times(2)).setTimestamp(eq("now"), any(Timestamp.class));
        verify(mockCallableStatement, times(2)).execute();
    }

    @Test
    void actualArgumentAndBatchRowWidthsAreCheckedBeforeBinding() {
        final TrailingNowListDao list = JdbcUtil.createDao(TrailingNowListDao.class, mockDataSource);
        final TrailingNowArrayDao array = JdbcUtil.createDao(TrailingNowArrayDao.class, mockDataSource);
        final VariableBatchDao batch = JdbcUtil.createDao(VariableBatchDao.class, mockDataSource);
        clearInvocations(mockCallableStatement);

        assertThrows(IllegalArgumentException.class, () -> list.run(List.of("x", "y", "z")));
        assertThrows(IllegalArgumentException.class, () -> array.run(new Object[] { "x", "y" }));
        assertThrows(IllegalArgumentException.class, () -> batch.run(List.of(List.of("x"), List.of("y", "z"))));
        assertThrows(IllegalArgumentException.class, () -> batch.run(List.of(new Object[] { "x" }, new Object[] { "y", "z" })));
        verifyNoInteractions(mockCallableStatement);
    }

    @Test
    void validationUsesTheSameBatchSnapshotAsTheDriver() {
        final VariableBatchDao dao = JdbcUtil.createDao(VariableBatchDao.class, mockDataSource);
        final List<Object> rows = new ArrayList<>() {
            @Override
            public Object[] toArray() {
                final Object[] snapshot = super.toArray();
                clear();
                return snapshot;
            }
        };
        rows.add(List.of("a", "would overwrite now"));
        clearInvocations(mockCallableStatement);

        assertThrows(IllegalArgumentException.class, () -> dao.run(rows));
        assertTrue(rows.isEmpty());
        verifyNoInteractions(mockCallableStatement);
    }

    @Test
    void preparationCannotGrowABatchRowIntoTheTimePosition() throws SQLException {
        final VariableBatchDao dao = JdbcUtil.createDao(VariableBatchDao.class, mockDataSource);
        final List<String> row = new ArrayList<>(List.of("second"));
        when(mockConnection.prepareCall(anyString())).thenAnswer(invocation -> {
            row.add("overlap");
            return mockCallableStatement;
        });
        when(mockCallableStatement.executeBatch()).thenReturn(new int[] { 1, 1 });

        dao.run(List.of(List.of("first"), row));

        assertTrue(row.contains("overlap"));
        verify(mockCallableStatement).setString(1, "first");
        verify(mockCallableStatement).setString(1, "second");
        verify(mockCallableStatement, never()).setString(eq(2), anyString());
        verify(mockCallableStatement, times(2)).setTimestamp(eq("now"), any(Timestamp.class));
        verify(mockCallableStatement, times(2)).addBatch();
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 2, 3 })
    void laterMutableProcedureRowsAreSnapshottedAlongsideAnEarlierScalar(final int batchSize) throws SQLException {
        final VariableBatchDao dao = JdbcUtil.createDao(VariableBatchDao.class, mockDataSource);
        final List<String> list = new ArrayList<>(List.of("second"));
        final Object[] array = { "third" };
        when(mockConnection.prepareCall(anyString())).thenAnswer(invocation -> {
            list.set(0, "changed");
            array[0] = "changed";
            return mockCallableStatement;
        });
        when(mockCallableStatement.executeBatch()).thenReturn(batchSize == 1 ? new int[] { 1 } : batchSize == 2 ? new int[] { 1, 1 } : new int[] { 1, 1, 1 },
                new int[] { 1 });

        // The first copy is needed at index 1. Changing the chunk boundaries must not change what gets bound.
        assertEquals(3, dao.run(List.of("first", list, array), batchSize));
        assertEquals("changed", list.get(0));
        assertEquals("changed", array[0]);
        verify(mockCallableStatement).setString(1, "first");
        verify(mockCallableStatement).setString(1, "second");
        verify(mockCallableStatement).setString(1, "third");
        verify(mockCallableStatement, never()).setString(1, "changed");
        verify(mockCallableStatement, times(3)).setTimestamp(eq("now"), any(Timestamp.class));
    }

    @Test
    void collectionAndArrayFirstChunksAcceptScalarAndNullRows() throws SQLException {
        final VariableBatchDao dao = JdbcUtil.createDao(VariableBatchDao.class, mockDataSource);
        when(mockCallableStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
        assertEquals(4, dao.run(java.util.Arrays.asList(List.of("one"), "two", new String[] { "three" }, null), 2));
        verify(mockCallableStatement).setString(1, "one");
        verify(mockCallableStatement).setString(1, "two");
        verify(mockCallableStatement).setString(1, "three");
        verify(mockCallableStatement).setObject(1, null);
        verify(mockCallableStatement, times(4)).setTimestamp(eq("now"), any(Timestamp.class));
    }

    @Test
    void preparationCannotGrowASingleCallIntoTheTimePosition() throws SQLException {
        final TrailingNowListDao dao = JdbcUtil.createDao(TrailingNowListDao.class, mockDataSource);
        final List<String> inputs = new ArrayList<>(List.of("first", "second"));
        when(mockConnection.prepareCall(anyString())).thenAnswer(invocation -> {
            inputs.add("overlap");
            return mockCallableStatement;
        });

        dao.run(inputs);

        assertTrue(inputs.contains("overlap"));
        verify(mockCallableStatement).setString(1, "first");
        verify(mockCallableStatement).setString(2, "second");
        verify(mockCallableStatement, never()).setString(eq(3), anyString());
        verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
    }

    @Test
    void variableInputsFollowTheClockPositionInEachExpandedFragment() throws SQLException {
        final VariableFragmentDao dao = JdbcUtil.createDao(VariableFragmentDao.class, mockDataSource);
        clearInvocations(mockCallableStatement);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> dao.run(List.of("x"), ":a, :now, :b"));
        assertTrue(failure.getMessage().contains("marker 2"), failure.getMessage());
        verifyNoInteractions(mockCallableStatement);

        dao.run(List.of("x", "y"), ":a, :b");
        verify(mockCallableStatement).setString(1, "x");
        verify(mockCallableStatement).setString(2, "y");
        verify(mockCallableStatement, never()).setTimestamp(anyString(), any(Timestamp.class));
        verify(mockCallableStatement).execute();
    }

    @Test
    void theExpandedSqlDeterminesTheTimeMarkerPosition() throws SQLException {
        final FragmentDao dao = JdbcUtil.createDao(FragmentDao.class, mockDataSource);
        clearInvocations(mockCallableStatement);
        assertThrows(IllegalArgumentException.class, () -> dao.run("x", ":now, :value"));
        verifyNoInteractions(mockCallableStatement);

        dao.run("x", ":value, :now");
        verify(mockCallableStatement).setString(1, "x");
        verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
    }

    @Test
    void theSnapshotUsedForBindingDoesNotReplaceTheHandlerVisibleArgument() throws SQLException {
        HandlerVisibleArgument.afterArgument = null;
        final TrailingNowSetDao dao = JdbcUtil.createDao(TrailingNowSetDao.class, mockDataSource);
        final Set<String> inputs = new LinkedHashSet<>(List.of("x"));
        clearInvocations(mockCallableStatement);

        dao.run(inputs);

        assertTrue(HandlerVisibleArgument.afterArgument == inputs);
        assertTrue(inputs.contains("after"));
        verify(mockCallableStatement).setString(1, "x");
        verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
    }

    public static final class HandlerVisibleArgument implements Jdbc.Handler<DaoBase<?, ?>> {
        static volatile Object afterArgument;

        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            afterArgument = args[0];
            if (args[0] instanceof final Set<?> inputs) {
                @SuppressWarnings("unchecked")
                final Set<String> strings = (Set<String>) inputs;
                strings.add("after");
            }
        }
    }

    @com.landawn.abacus.jdbc.annotation.Handler(impl = HandlerVisibleArgument.class, filter = "run")
    interface TrailingNowSetDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, TrailingNowSetDao> {
        @Query(value = "{call p(:a, :now)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(Set<String> inputs) throws SQLException;
    }

    interface VariableFragmentDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, VariableFragmentDao> {
        @Query(value = "{call p({args})}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true, fragmentsContainNamedParameters = true)
        Jdbc.OutParamResult run(List<String> values, @SqlFragment("args") String fragment) throws SQLException;
    }

    interface FragmentDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, FragmentDao> {
        @Query(value = "{call p({args})}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true, fragmentsContainNamedParameters = true)
        Jdbc.OutParamResult run(String value, @SqlFragment("args") String fragment) throws SQLException;
    }

    interface PositionalOutDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, PositionalOutDao> {
        @OutParameter(position = 3, sqlType = Types.VARCHAR)
        @Query(value = "{call p(:a, :now, :result)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(List<String> inputs) throws SQLException;
    }

    interface NamedOutDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, NamedOutDao> {
        @OutParameter(name = "result", sqlType = Types.VARCHAR)
        @Query(value = "{call p(:a, :now, :result)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(Object[] inputs) throws SQLException;
    }

    interface VariableBatchDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, VariableBatchDao> {
        @Query(value = "{call p(:a, :now)}", procedure = true, batch = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int run(List<Object> rows) throws SQLException;

        @Query(value = "{call p(:a, :now)}", procedure = true, batch = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int run(List<Object> rows, int batchSize) throws SQLException;
    }

    interface LeadingNowListDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, LeadingNowListDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(List<String> inputs) throws SQLException;
    }

    interface LeadingNowArrayDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, LeadingNowArrayDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(Object[] inputs) throws SQLException;
    }

    interface MiddleSysTimeListDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, MiddleSysTimeListDao> {
        @Query(value = "{call p(:a, :sysTime, :b)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(List<String> inputs) throws SQLException;
    }

    interface LeadingNowBatchDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, LeadingNowBatchDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, batch = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int run(List<String> rows) throws SQLException;
    }

    interface MiddleSysDateBatchDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, MiddleSysDateBatchDao> {
        @Query(value = "{call p(:a, :sysDate, :b)}", procedure = true, batch = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int run(List<List<String>> rows) throws SQLException;
    }

    // @Bind is rejected on batch methods regardless of SQL marker style.
    interface LeadingNowBoundBatchDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, LeadingNowBoundBatchDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, batch = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int run(@com.landawn.abacus.jdbc.annotation.Bind("a") List<String> rows) throws SQLException;
    }

    interface TrailingNowListDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, TrailingNowListDao> {
        @Query(value = "{call p(:a, :b, :now)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(List<String> inputs) throws SQLException;
    }

    interface TrailingNowArrayDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, TrailingNowArrayDao> {
        @Query(value = "{call p(:a, :now)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(Object[] inputs) throws SQLException;
    }

    interface TrailingNowBatchDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, TrailingNowBatchDao> {
        @Query(value = "{call p(:a, :now)}", procedure = true, batch = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int run(List<String> rows) throws SQLException;
    }

    interface LeadingNowMapDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, LeadingNowMapDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(Map<String, Object> inputs) throws SQLException;
    }

    static final class Labels extends ArrayList<String> {
        private static final long serialVersionUID = 1L;

        static {
            TypeFactory.registerType(Labels.class.getCanonicalName(), new AbstractType<Labels>("ProcedureBatchLabels") {
                @Override
                public Class<Labels> javaType() {
                    return Labels.class;
                }

                @Override
                public String stringOf(final Labels labels) {
                    return "encoded-" + labels.getFirst();
                }

                @Override
                public Labels valueOf(final String value) {
                    return new Labels(value);
                }

                @Override
                public void set(final PreparedStatement stmt, final int index, final Labels labels) throws SQLException {
                    stmt.setString(index, stringOf(labels));
                }
            });
        }

        Labels(final String value) {
            add(value);
        }
    }

    interface EncodedBatchDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, EncodedBatchDao> {
        @Query(value = "{call p(?)}", procedure = true, batch = true, collectionAsSingleParameter = true, op = QueryOperation.update)
        int plain(List<Labels> rows) throws SQLException;

        @Query(value = "{call p(:a, :now)}", procedure = true, batch = true, batchSize = 1, collectionAsSingleParameter = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int timed(List<Labels> rows) throws SQLException;

        @Query(value = "INSERT INTO t(v) VALUES (?)", batch = true, collectionAsSingleParameter = true)
        void insertPlain(List<Labels> rows) throws SQLException;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aCollectionBoundAsOneParameterKeepsItsRegisteredJdbcType(final boolean timed) throws SQLException {
        final List<Labels> rows = List.of(new Labels("alpha"), new Labels("beta"));
        final EncodedBatchDao dao = JdbcUtil.createDao(EncodedBatchDao.class, mockDataSource);
        when(mockCallableStatement.executeBatch()).thenReturn(timed ? new int[] { 1 } : new int[] { 1, 1 });
        assertEquals(2, timed ? dao.timed(rows) : dao.plain(rows));
        verify(mockCallableStatement).setString(1, "encoded-alpha");
        verify(mockCallableStatement).setString(1, "encoded-beta");
        verify(mockCallableStatement, times(timed ? 2 : 0)).setTimestamp(eq("now"), any(Timestamp.class));
        verify(mockCallableStatement, times(2)).addBatch();
        verify(mockCallableStatement, times(timed ? 2 : 1)).executeBatch();
        verify(mockCallableStatement).close();
    }

    @Test
    void aCollectionBoundAsOneParameterKeepsItsRegisteredJdbcTypeInBatchInsert() throws SQLException {
        final List<Labels> rows = List.of(new Labels("alpha"), new Labels("beta"));
        final EncodedBatchDao dao = JdbcUtil.createDao(EncodedBatchDao.class, mockDataSource);
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
        dao.insertPlain(rows);
        verify(mockPreparedStatement).setString(1, "encoded-alpha");
        verify(mockPreparedStatement).setString(1, "encoded-beta");
        verify(mockPreparedStatement, times(2)).addBatch();
        verify(mockPreparedStatement).executeBatch();
        verify(mockPreparedStatement).close();
    }

    @Test
    void aSingleValueProcedureBatchSkipsEmptyInputAndClosesOnBindingFailure() throws SQLException {
        final EncodedBatchDao dao = JdbcUtil.createDao(EncodedBatchDao.class, mockDataSource);
        assertEquals(0, dao.plain(null));
        assertEquals(0, dao.timed(List.of()));
        verify(mockConnection, never()).prepareCall(anyString());

        final SQLException failure = new SQLException("binding failed");
        doThrow(failure).when(mockCallableStatement).setString(1, "encoded-bad");
        assertSame(failure, assertThrows(SQLException.class, () -> dao.plain(List.of(new Labels("bad")))));
        verify(mockCallableStatement, never()).executeBatch();
        verify(mockCallableStatement).close();
    }

    @Test
    void aRegisteredCollectionStillSuppliesPositionsWhenDecompositionIsEnabled() throws SQLException {
        final VariableBatchDao dao = JdbcUtil.createDao(VariableBatchDao.class, mockDataSource);
        when(mockCallableStatement.executeBatch()).thenReturn(new int[] { 1 });
        assertEquals(1, dao.run(List.of(new Labels("alpha"))));
        verify(mockCallableStatement).setString(1, "alpha");
        verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
        verify(mockCallableStatement).close();
    }

    interface SingleValueBatchDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, SingleValueBatchDao> {
        @Query(value = "{call p(:a, :now, :b)}", procedure = true, batch = true, collectionAsSingleParameter = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int run(List<String> rows) throws SQLException;
    }

    interface FixedInputBeforeNowAndOutDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, FixedInputBeforeNowAndOutDao> {
        @Query(value = "{call p(:a, :now, :out)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(String a) throws SQLException;
    }

    interface LeadingNowDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, LeadingNowDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(String a) throws SQLException;
    }

    interface MiddleSysDateDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, MiddleSysDateDao> {
        @Query(value = "{call p(:a, :sysDate, :b)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(String a, String b) throws SQLException;
    }

    interface TrailingNowDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, TrailingNowDao> {
        @Query(value = "{call p(:a, :now)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(String a) throws SQLException;
    }
}
