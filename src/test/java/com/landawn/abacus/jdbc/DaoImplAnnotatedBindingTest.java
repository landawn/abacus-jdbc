package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.RecordDao;
import com.landawn.abacus.jdbc.JdbcUtil.DaoCreationOptions;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.BindList;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.SqlFragmentList;
import com.landawn.abacus.jdbc.annotation.SqlScript;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.query.SqlMapper;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.condition.Where;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Seid;
import com.landawn.abacus.util.Strings;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.description.modifier.SyntheticState;
import net.bytebuddy.description.modifier.Visibility;
import net.bytebuddy.implementation.FixedValue;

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

    // ---- Inherited queries & synthetic/generated DAO methods ----

    public interface General {
        @Query("SELECT fallback FROM coverage_record")
        Number score() throws SQLException;

        Long assigned() throws SQLException;

        String targetTableName();

        default String label() {
            return "general";
        }
    }

    public interface Specific {
        @Query("SELECT score FROM coverage_record")
        Long score() throws SQLException;

        @Query("SELECT id FROM coverage_record")
        Long assigned() throws SQLException;

        String label();
    }

    public interface ForwardDao extends Dao<Record, ForwardDao>, General, Specific {
        @Override
        default String label() {
            return "overridden";
        }
    }

    public interface ReverseDao extends Specific, General, Dao<Record, ReverseDao> {
        @Override
        default String label() {
            return "overridden";
        }
    }

    public interface PredicateDao extends Dao<Record, PredicateDao>, Predicate<Long> {
        @Override
        default boolean test(final Long value) {
            return value > 0;
        }
    }

    @Nested
    class InheritedQueryTests {
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void siblingMethods_preferCovariantAndAnnotatedQueriesRegardlessOfDeclarationOrder(final boolean reversed) throws SQLException {
            final General general = reversed ? create(ReverseDao.class) : create(ForwardDao.class);
            final Specific specific = (Specific) general;
            when(rows.next()).thenReturn(true, true, false);
            when(rows.getObject(1)).thenReturn(15L, 27L);

            assertEquals(15L, general.score());
            assertEquals(27L, specific.assigned());
            assertEquals("coverage_record", general.targetTableName());
            assertEquals("overridden", specific.label());
            verify(connection).prepareStatement(startsWith("SELECT score FROM coverage_record"));
            verify(connection).prepareStatement(startsWith("SELECT id FROM coverage_record"));
        }

        @Test
        void jdkDefaultMethods_delegateToTheSpecializedPredicateThroughTheDaoProxy() throws SQLException {
            final PredicateDao dao = create(PredicateDao.class);
            final Predicate<Long> allowed = dao.and(value -> value < 10);

            assertTrue(allowed.test(4L));
            assertFalse(allowed.test(15L));
            assertFalse(allowed.test(-1L));
            assertTrue(dao.negate().test(0L));
            verifyNoInteractions(source, connection, statement);
        }

        @Test
        void generatedDao_usesRetainedParameterNamesForBareFragmentAndBindAnnotations() throws Exception {
            final AnnotationDescription query = AnnotationDescription.Builder.ofType(Query.class)
                    .defineArray("value", "SELECT id FROM coverage_record WHERE id = :id {ordering}")
                    .build();
            final Class<? extends PredicateDao> type = new ByteBuddy().makeInterface(PredicateDao.class)
                    .defineMethod("lookup", Long.class, Visibility.PUBLIC)
                    .withParameter(String.class, "ordering")
                    .annotateParameter(AnnotationDescription.Builder.ofType(SqlFragment.class).build())
                    .withParameter(long.class, "id")
                    .annotateParameter(AnnotationDescription.Builder.ofType(Bind.class).build())
                    .throwing(SQLException.class)
                    .withoutCode()
                    .annotateMethod(query)
                    .make()
                    .load(PredicateDao.class.getClassLoader())
                    .getLoaded()
                    .asSubclass(PredicateDao.class);
            final PredicateDao dao = create(type);
            when(rows.next()).thenReturn(true, false);
            when(rows.getObject(1)).thenReturn(15L);

            assertEquals(15L, type.getMethod("lookup", String.class, long.class).invoke(dao, "ORDER BY id", 15L));
            verify(connection).prepareStatement(startsWith("SELECT id FROM coverage_record WHERE id = ? ORDER BY id"));
            verify(statement).setLong(1, 15L);
        }

        @Test
        void generatedDao_syntheticMethodsRequireExactlyOneCompatibleOverload() throws Exception {
            final Class<? extends PredicateDao> type = new ByteBuddy().makeInterface(PredicateDao.class)
                    .defineMethod("describe", String.class, Visibility.PUBLIC)
                    .withParameters(String.class)
                    .intercept(FixedValue.value("text"))
                    .defineMethod("describe", String.class, Visibility.PUBLIC)
                    .withParameters(Integer.class)
                    .intercept(FixedValue.value("number"))
                    .defineMethod("describe", Integer.class, Visibility.PUBLIC)
                    .withParameters(StringBuilder.class)
                    .intercept(FixedValue.value(1))
                    .defineMethod("describe", String.class, Visibility.PUBLIC)
                    .intercept(FixedValue.value("empty"))
                    .defineMethod("describe", String.class, Visibility.PUBLIC, SyntheticState.SYNTHETIC)
                    .withParameters(CharSequence.class)
                    .withoutCode()
                    .defineMethod("describe", Object.class, Visibility.PUBLIC, SyntheticState.SYNTHETIC)
                    .withParameters(Object.class)
                    .withoutCode()
                    .make()
                    .load(PredicateDao.class.getClassLoader())
                    .getLoaded()
                    .asSubclass(PredicateDao.class);
            final PredicateDao dao = create(type);

            assertEquals("text", type.getMethod("describe", CharSequence.class).invoke(dao, "input"));
            assertEquals("number", type.getMethod("describe", Integer.class).invoke(dao, 123));
            assertEquals(1, type.getMethod("describe", StringBuilder.class).invoke(dao, new StringBuilder("x")));
            assertEquals("empty", type.getMethod("describe").invoke(dao));
            final var ambiguous = type.getMethod("describe", Object.class);
            final InvocationTargetException failure = assertThrows(InvocationTargetException.class, () -> ambiguous.invoke(dao, "input"));
            assertInstanceOf(UnsupportedOperationException.class, failure.getCause());
            assertTrue(failure.getCause().getMessage().contains("describe"));
            verifyNoInteractions(source, connection, statement);
        }
    }

    // ---- @BindList array snapshot isolation ----

    interface RoutedBindListDao extends Dao<BindListItem, RoutedBindListDao> {
        ThreadLocal<java.util.function.Supplier<DataSource>> ROUTE = new ThreadLocal<>();

        @Override
        default DataSource dataSource() {
            return ROUTE.get().get();
        }

        @Query("SELECT id FROM bind_list_item WHERE id IN ({ids}) ORDER BY id")
        List<Integer> listByIds(@BindList("ids") int[] ids) throws SQLException;
    }

    interface BindListItemDao extends Dao<BindListItem, BindListItemDao> {
        @Query("SELECT id FROM bind_list_item WHERE id IN ({ids}) ORDER BY id")
        List<Integer> listByIds(@BindList("ids") int[] ids) throws SQLException;

        @Query("SELECT id FROM bind_list_item WHERE name IN ({names}) ORDER BY id")
        List<Integer> listByNames(@BindList("names") List<String> names) throws SQLException;

        @Query("SELECT id FROM bind_list_item WHERE id IN ({ids}) ORDER BY {column}")
        List<Integer> listByIds(@BindList("ids") int[] ids, @SqlFragment("column") Object column) throws SQLException;

        @Query("SELECT id FROM bind_list_item WHERE name IN ({names}) ORDER BY {column}")
        List<Integer> listByNames(@BindList("names") String[] names, @SqlFragment("column") Object column) throws SQLException;
    }

    @Table("bind_list_item")
    public static class BindListItem {
        @Id
        private int id;
        private String name;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @Nested
    @Tag("integration")
    class BindListArraySnapshotTests {
        private JdbcDataSource dataSource;
        private BindListItemDao dao;

        @BeforeEach
        void createTable() throws SQLException {
            dataSource = new JdbcDataSource();
            dataSource.setURL("jdbc:h2:mem:bindlist_array_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
            execute("CREATE TABLE bind_list_item (id INT PRIMARY KEY, name VARCHAR(20))");
            execute("INSERT INTO bind_list_item VALUES (1, 'a'), (2, 'b'), (3, 'c')");
            dao = JdbcUtil.createDao(BindListItemDao.class, dataSource);
        }

        @AfterEach
        void dropDatabase() throws SQLException {
            execute("SHUTDOWN");
        }

        @Test
        void aPrimitiveArrayBindsItsOriginalValues() throws SQLException {
            final int[] ids = { 1, 2 };

            assertEquals(List.of(1, 2), dao.listByIds(ids, columnAfter(() -> ids[1] = 3)));
            assertArrayEquals(new int[] { 1, 3 }, ids);
        }

        @Test
        void anObjectArrayBindsItsOriginalValues() throws SQLException {
            final String[] names = { "a", "b" };

            assertEquals(List.of(1, 2), dao.listByNames(names, columnAfter(() -> names[1] = "c")));
            assertArrayEquals(new String[] { "a", "c" }, names);
        }

        @Test
        void routingSeesTheCallerAfterTheBindListHasBeenCaptured() throws SQLException {
            final int[] ids = { 1, 2 };
            RoutedBindListDao.ROUTE.set(() -> {
                ids[1] = 3;
                return dataSource;
            });
            try {
                final RoutedBindListDao routed = JdbcUtil.createDao(RoutedBindListDao.class, dataSource);
                ids[1] = 2;
                assertEquals(List.of(1, 2), routed.listByIds(ids));
                assertEquals(3, ids[1]);
            } finally {
                RoutedBindListDao.ROUTE.remove();
            }
        }

        @Test
        void aCustomLookupCannotModifyThePrivateArraySnapshot() throws SQLException {
            final int[] ids = { 1, 2 };
            final Jdbc.DaoCache cache = mock(Jdbc.DaoCache.class, invocation -> {
                if ("get".equals(invocation.getMethod().getName())) {
                    final Object[] args = invocation.getArgument(2);
                    ((int[]) args[0])[1] = 3;
                }
                return org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation);
            });
            try (var scope = JdbcUtil.openDaoCacheScope(cache)) {
                assertEquals(List.of(1, 2), dao.listByIds(ids));
                assertArrayEquals(new int[] { 1, 2 }, ids);
            }
        }

        @Test
        void aCacheLookupCannotChangeBindingsOrPoisonTheOriginalKey() throws SQLException {
            final int[] ids = { 1, 2 };
            final List<String> names = new ArrayList<>(List.of("a", "b"));
            final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap(new HashMap<String, Object>() {
                @Override
                public Object get(final Object key) {
                    ids[1] = 3;
                    names.set(1, "c");
                    return super.get(key);
                }
            });

            try (var scope = JdbcUtil.openDaoCacheScope(cache)) {
                assertEquals(List.of(1, 2), dao.listByIds(ids));
                assertEquals(3, ids[1]);
                assertEquals(List.of(1, 2), dao.listByIds(new int[] { 1, 2 }));
                names.set(1, "b");
                assertEquals(List.of(1, 2), dao.listByNames(names));
                assertEquals("c", names.get(1));
                assertEquals(List.of(1, 2), dao.listByNames(List.of("a", "b")));
            }
        }

        private Object columnAfter(final Runnable action) {
            return new Object() {
                @Override
                public String toString() {
                    action.run();
                    return "id";
                }
            };
        }

        private void execute(final String sql) throws SQLException {
            try (Connection conn = dataSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute(sql);
            }
        }
    }

    // ---- Generic batch element types & single-parameter scope validation ----

    @Table("gb_row")
    public static class GbRow {
        @Id
        private Long id;
        private String name;
        private Integer score;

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

        public Integer getScore() {
            return score;
        }

        public void setScore(final Integer score) {
            this.score = score;
        }
    }

    public interface GenericBatchBase<T> {
        @Query(value = "INSERT INTO gb_row (name) VALUES (:name)", batch = true)
        void insertAllWildcard(Collection<? extends T> rows) throws SQLException;

        @Query(value = "INSERT INTO gb_row (name) VALUES (:name)", batch = true)
        void insertAllTyped(Collection<T> rows) throws SQLException;

        @Query(value = "INSERT INTO gb_row (name) VALUES (:name)", batch = true)
        <E extends T> void insertAllMethodVariable(Collection<E> rows) throws SQLException;
    }

    public interface GbDao extends CrudDao<GbRow, Long, GbDao>, GenericBatchBase<GbRow> {
        @Query(value = "UPDATE gb_row SET score = score + 1 WHERE {cond}", batch = true, collectionAsSingleParameter = true, fragmentsContainNamedParameters = true)
        int bumpWhere(@SqlFragment("cond") String cond, List<String> names) throws SQLException;

        @Query(value = "INSERT INTO gb_row (name, score) VALUES ({value}, 0)", batch = true, collectionAsSingleParameter = true, fragmentsContainNamedParameters = true)
        void insertNames(@SqlFragment("value") String value, List<String> names) throws SQLException;
    }

    @Nested
    class GenericBatchAndSingleParamScopeTests {
        private JdbcDataSource dataSource;
        private Connection keeper;
        private GbDao dao;

        @BeforeEach
        void createDatabase() throws SQLException {
            dataSource = new JdbcDataSource();
            dataSource.setURL("jdbc:h2:mem:dao_impl_generic_batch_" + System.nanoTime());
            keeper = dataSource.getConnection();
            JdbcUtil.executeUpdate(keeper,
                    "CREATE TABLE gb_row(id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, name VARCHAR(40), score INT DEFAULT 0)");
            dao = JdbcUtil.createDao(GbDao.class, dataSource);
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            keeper.close();
        }

        private int rowCount() throws SQLException {
            return JdbcUtil.prepareQuery(keeper, "SELECT count(*) FROM gb_row").queryForInt().orElseThrow();
        }

        private int scoreOf(final String name) throws SQLException {
            return JdbcUtil.prepareQuery(keeper, "SELECT score FROM gb_row WHERE name = ?").setString(1, name).queryForInt().orElseThrow();
        }

        private GbRow row(final String name) {
            final GbRow r = new GbRow();
            r.setName(name);
            return r;
        }

        @Test
        void wildcardOrMethodVariableBoundedByDaoTypeVariable_nullRowsRejected() throws SQLException {
            final List<Executable> calls = List.of(() -> dao.insertAllWildcard(Arrays.asList((GbRow) null)),
                    () -> dao.insertAllWildcard(Arrays.asList(null, null)), () -> dao.insertAllMethodVariable(Arrays.asList((GbRow) null)),
                    () -> dao.insertAllMethodVariable(Arrays.asList(null, null)), () -> dao.insertAllTyped(Arrays.asList((GbRow) null)),
                    () -> dao.insertAllTyped(Arrays.asList(null, null)));

            for (int i = 0; i < calls.size(); i++) {
                assertThrows(IllegalArgumentException.class, calls.get(i), "call " + i);
            }

            assertEquals(0, rowCount(), "no all-NULL row was inserted");

            final GbRow a = row("a");
            final GbRow b = row("b");
            final GbRow c = row("c");
            final GbRow d = row("d");
            dao.insertAllWildcard(List.of(a, b));
            dao.insertAllMethodVariable(List.of(c, d));

            for (final GbRow inserted : List.of(a, b, c, d)) {
                assertNotNull(inserted.getId(), inserted.getName());
                assertEquals(inserted.getName(), dao.getOrNull(inserted.getId()).getName());
            }

            final GbRow e = row("e");
            assertThrows(IllegalArgumentException.class, () -> dao.insertAllWildcard(Arrays.asList(e, null)));
            assertNull(e.getId());
            assertEquals(4, rowCount());
        }

        @Test
        void singleParameterBatch_expandedSqlMismatch_rejectedBeforeTheScopeBegins() throws SQLException {
            dao.insertNames(":n", List.of("a", "b", "c"));
            assertEquals(3, rowCount());

            final AtomicInteger preparedStatements = new AtomicInteger();
            final AtomicInteger openConnections = new AtomicInteger();
            final AtomicInteger openStatements = new AtomicInteger();
            final DataSource tracking = trackingDataSource(dataSource, preparedStatements, openConnections, openStatements);
            final GbDao trackedDao = JdbcUtil.createDao(GbDao.class, tracking);
            final SqlTransaction outer = JdbcUtil.beginTransaction(tracking);

            try {
                final int statementsBefore = preparedStatements.get();
                final List<Executable> calls = List.of(() -> trackedDao.bumpWhere("name = :v OR name = :w", List.of("a", "b")),
                        () -> trackedDao.bumpWhere("name = :v OR name = :w", List.of("a")), () -> trackedDao.bumpWhere("score >= 0", List.of("a", "b")),
                        () -> trackedDao.bumpWhere("name = :v OR name = :w", List.of()), () -> trackedDao.bumpWhere("name = :v OR name = :w", null),
                        () -> trackedDao.insertNames("CONCAT(:x, :y)", List.of("d", "e")), () -> trackedDao.insertNames("CONCAT(:x, :y)", List.of()));

                for (int i = 0; i < calls.size(); i++) {
                    final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, calls.get(i), "call " + i);
                    assertTrue(ex.getMessage().contains("requires exactly one non-system named SQL parameter"), ex.getMessage());
                }

                assertEquals(statementsBefore, preparedStatements.get(), "no statement prepared");
                assertEquals(SqlTransaction.Status.ACTIVE, outer.status(), "the enclosing transaction is not marked rollback-only");

                assertEquals(2, trackedDao.bumpWhere("name = :v", List.of("a", "b")));
                assertEquals(1, trackedDao.bumpWhere("name = :v", List.of("c")));
                assertEquals(0, trackedDao.bumpWhere("name = :v", List.of()));
                assertEquals(0, trackedDao.bumpWhere("name = :v", null));
                trackedDao.insertNames(":n", List.of("d", "e"));
                outer.commit();
            } finally {
                outer.rollbackIfNotCommitted();
            }

            assertEquals(SqlTransaction.Status.COMMITTED, outer.status());
            assertEquals(1, scoreOf("a"));
            assertEquals(1, scoreOf("b"));
            assertEquals(1, scoreOf("c"));
            assertEquals(0, scoreOf("d"));
            assertEquals(5, rowCount());
            assertEquals(0, openStatements.get());
            assertEquals(0, openConnections.get());
        }

        @Test
        void singleParameterBatch_fragmentNameDiffersPerCall_bindsByTheCallsName() throws SQLException {
            dao.insertNames(":n", List.of("a", "b", "c"));
            dao.insertNames(":other", List.of("d"));
            assertEquals(4, rowCount());

            assertEquals(2, dao.bumpWhere("name = :v", List.of("a", "b")));
            assertEquals(1, dao.bumpWhere("name = :w", List.of("c")));
            assertEquals(2, dao.bumpWhere("name = :x OR name = CONCAT(:x, '')", List.of("a", "d")));
            assertEquals(1, dao.bumpWhere("name = :y AND name = :y", List.of("b", "missing")));

            assertEquals(2, scoreOf("a"));
            assertEquals(2, scoreOf("b"));
            assertEquals(1, scoreOf("c"));
            assertEquals(1, scoreOf("d"));
        }

        private DataSource trackingDataSource(final DataSource delegate, final AtomicInteger preparedStatements, final AtomicInteger openConnections,
                final AtomicInteger openStatements) {
            return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { DataSource.class }, (dsProxy, dsMethod, dsArgs) -> {
                final Object result = invokeUnwrapped(delegate, dsMethod, dsArgs);
                if (!(result instanceof final Connection conn)) {
                    return result;
                }
                openConnections.incrementAndGet();
                final AtomicBoolean connClosed = new AtomicBoolean();
                return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Connection.class }, (connProxy, connMethod, connArgs) -> {
                    if ("close".equals(connMethod.getName()) && connClosed.compareAndSet(false, true)) {
                        openConnections.decrementAndGet();
                    }
                    final Object connResult = invokeUnwrapped(conn, connMethod, connArgs);
                    if (connResult instanceof final PreparedStatement stmt) {
                        preparedStatements.incrementAndGet();
                        openStatements.incrementAndGet();
                        final AtomicBoolean stmtClosed = new AtomicBoolean();
                        final Class<?> iface = stmt instanceof CallableStatement ? CallableStatement.class : PreparedStatement.class;
                        return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { iface }, (stProxy, stMethod, stArgs) -> {
                            if ("close".equals(stMethod.getName()) && stmtClosed.compareAndSet(false, true)) {
                                openStatements.decrementAndGet();
                            } else if ("getConnection".equals(stMethod.getName())) {
                                return connProxy;
                            }
                            return invokeUnwrapped(stmt, stMethod, stArgs);
                        });
                    }
                    return connResult;
                });
            });
        }
    }

    // ---- Single parameter without fragments validation ----

    @Table("spf_row")
    public static class SpfRow {
        @Id
        private Long id;
        private String name;
        private Integer score;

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

        public Integer getScore() {
            return score;
        }

        public void setScore(final Integer score) {
            this.score = score;
        }
    }

    public interface TwoParamBatchDao extends CrudDao<SpfRow, Long, TwoParamBatchDao> {
        @Query(value = "UPDATE spf_row SET score = score + 1 WHERE name = :a OR name = :b", batch = true, collectionAsSingleParameter = true, fragmentsContainNamedParameters = true)
        int bump(List<String> names) throws SQLException;
    }

    public interface NoParamBatchDao extends CrudDao<SpfRow, Long, NoParamBatchDao> {
        @Query(value = "UPDATE spf_row SET score = score + 1 WHERE score >= 0", batch = true, collectionAsSingleParameter = true, fragmentsContainNamedParameters = true)
        int bump(List<String> names) throws SQLException;
    }

    public interface TwoParamSingleDao extends CrudDao<SpfRow, Long, TwoParamSingleDao> {
        @Query(value = "SELECT name FROM spf_row WHERE name = :a OR name = :b", collectionAsSingleParameter = true, fragmentsContainNamedParameters = true)
        List<String> findNames(String name) throws SQLException;
    }

    public interface ExtraBindDao extends CrudDao<SpfRow, Long, ExtraBindDao> {
        @Query(value = "SELECT name FROM spf_row WHERE name = :n", fragmentsContainNamedParameters = true)
        List<String> findNames(@Bind("n") String name, @Bind("unused") long unused) throws SQLException;
    }

    public interface OneParamDao extends CrudDao<SpfRow, Long, OneParamDao> {
        @Query(value = "UPDATE spf_row SET score = score + 1 WHERE name = :n OR CONCAT(:n, '') = name", batch = true, collectionAsSingleParameter = true, fragmentsContainNamedParameters = true)
        int bump(List<String> names) throws SQLException;

        @Query(value = "SELECT name FROM spf_row WHERE name = :n ORDER BY name", collectionAsSingleParameter = true, fragmentsContainNamedParameters = true)
        List<String> findNames(String name) throws SQLException;
    }

    @Nested
    class SingleParameterWithoutFragmentsTests {
        private JdbcDataSource dataSource;
        private Connection keeper;

        @BeforeEach
        void createDatabase() throws SQLException {
            dataSource = new JdbcDataSource();
            dataSource.setURL("jdbc:h2:mem:dao_impl_single_param_no_fragments_" + System.nanoTime());
            keeper = dataSource.getConnection();
            JdbcUtil.executeUpdate(keeper,
                    "CREATE TABLE spf_row(id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, name VARCHAR(40), score INT DEFAULT 0)");
            JdbcUtil.executeUpdate(keeper, "INSERT INTO spf_row (name) VALUES ('a'), ('b'), ('c')");
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            keeper.close();
        }

        @Test
        void batchWithoutFragmentParameters_staticSqlMismatch_failsDaoCreation() {
            UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(TwoParamBatchDao.class, dataSource));
            assertTrue(e.getMessage()
                    .contains(
                            "a batch method with collectionAsSingleParameter binds each element by name and requires exactly one non-system named SQL parameter, but found: [a, b]"),
                    e.getMessage());

            e = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NoParamBatchDao.class, dataSource));
            assertTrue(e.getMessage().contains("but found: []"), e.getMessage());
        }

        @Test
        void extraBindingCannotBeSuppliedWhenTheMethodHasNoFragments() {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(ExtraBindDao.class, dataSource));
            assertTrue(failure.getMessage().contains("unused"));
        }

        @Test
        void nonBatchWithoutFragmentParameters_staticSqlMismatch_failsDaoCreation() {
            final UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class,
                    () -> JdbcUtil.createDao(TwoParamSingleDao.class, dataSource));
            assertTrue(
                    e.getMessage().contains("collectionAsSingleParameter without @Bind requires exactly one non-system named SQL parameter, but found: [a, b]"),
                    e.getMessage());
        }

        @Test
        void withoutFragmentParameters_oneNamedParameter_bindsItAtEveryOccurrence() throws SQLException {
            final OneParamDao dao = JdbcUtil.createDao(OneParamDao.class, dataSource);

            assertEquals(2, dao.bump(List.of("a", "b")));
            assertEquals(0, dao.bump(List.of()));
            assertEquals(List.of("c"), dao.findNames("c"));
            assertEquals(1, JdbcUtil.prepareQuery(keeper, "SELECT score FROM spf_row WHERE name = 'a'").queryForInt().orElseThrow());
            assertEquals(0, JdbcUtil.prepareQuery(keeper, "SELECT score FROM spf_row WHERE name = 'c'").queryForInt().orElseThrow());
        }
    }

    // ---- Procedural block trailing semicolon preservation ----

    @Table("block_row")
    public static class BlockRow {
        @Id
        private long id;
        private int a;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public int getA() {
            return a;
        }

        public void setA(final int a) {
            this.a = a;
        }
    }

    public interface BlockDao extends Dao<BlockRow, BlockDao> {
        @Query("BEGIN block_proc(?); END;")
        int block(int a) throws SQLException;

        @Query(" BEGIN block_proc(?); END my_block; ")
        int labeledBlock(int a) throws SQLException;

        @Query("DECLARE x NUMBER; BEGIN x := 1; END \"My Block\";")
        int quotedLabelBlock() throws SQLException;

        @Query("/* c */ -- line\n declare x number; begin x := 1; end ;")
        int commentedBlock() throws SQLException;

        @Query("BEGIN block_proc(1); END;;")
        int doubledBlock() throws SQLException;

        @Query(value = "BEGIN block_proc(?); END;", procedure = true)
        void procedureBlock(int a) throws SQLException;

        @Query("UPDATE block_row SET a = :a;")
        int plainUpdate(@Bind("a") int a) throws SQLException;

        @Query("SELECT 1;;")
        int doubled() throws SQLException;

        @Query("BEGIN;")
        int postgresBegin() throws SQLException;

        @Query("BEGIN TRANSACTION;")
        int postgresBeginTransaction() throws SQLException;

        @Query("SELECT CASE WHEN a = 1 THEN 1 END FROM block_row;")
        int caseEnd() throws SQLException;

        @Query("SELECT CASE WHEN a = 1 THEN 1 END;")
        int caseEndLast() throws SQLException;

        @Query("DECLARE @x INT; SELECT @x;")
        int transactSqlDeclare() throws SQLException;

        @Query("BEGIN; SELECT 1 -- END\n;")
        int endInComment() throws SQLException;

        @Query("<<outer>> BEGIN block_proc(?); END outer;")
        int labelledBlock(int a) throws SQLException;

        @Query("<< outer >> DECLARE x NUMBER; BEGIN x := 1; END;")
        int spacedLabelledDeclare() throws SQLException;

        @Query("/* c */ <<a>> <<\"B\">> begin null; end \"B\";")
        int twoLabelsBlock() throws SQLException;

        @Query("<<outer>> SELECT 1;")
        int labelledSelect() throws SQLException;

        @Query("<<outer BEGIN NULL; END;")
        int unclosedLabel() throws SQLException;

        @Query("<< >> BEGIN NULL; END;")
        int emptyLabel() throws SQLException;

        @Query("<<outer>>;")
        int labelOnly() throws SQLException;

        @Query("CREATE OR REPLACE PROCEDURE p AS BEGIN NULL; END p;")
        int createProcedure() throws SQLException;

        @Query("CREATE OR REPLACE PROCEDURE p AS BEGIN NULL; END p;;")
        int doubledCreateProcedure() throws SQLException;

        @Query({ "BEGIN block_proc(1); END;", "SELECT 1;", "BEGIN;" })
        @NonDBOperation
        default String[] sqls(final String... sqls) {
            return sqls.clone();
        }
    }

    public interface MappedBlockDao extends Dao<BlockRow, MappedBlockDao> {
        @Query(id = "blockSql")
        int blockById(int a) throws SQLException;

        @Query("positionalBlockSql")
        int positionalByValue(int a) throws SQLException;

        @Query(id = "blockSql", procedure = true)
        void procedureById(int a) throws SQLException;

        @Query(id = "doubledSql")
        int doubledById(@Bind("a") int a) throws SQLException;

        @Query(id = { "blockSql", "positionalBlockSql", "doubledSql" })
        @NonDBOperation
        default String[] sqls(final String... sqls) {
            return sqls.clone();
        }
    }

    public interface ScriptBlockDao extends Dao<BlockRow, ScriptBlockDao> {
        @SqlScript(id = "scriptDoubledBlockSql")
        String SCRIPT_DOUBLED_BLOCK = "BEGIN block_proc(?); END;;";

        @SqlScript(id = "scriptSingleBlockSql")
        String SCRIPT_SINGLE_BLOCK = "BEGIN block_proc(?); END;";

        @SqlScript(id = "scriptPaddedBlockSql")
        String SCRIPT_PADDED_BLOCK = " BEGIN block_proc(?); END; ";

        @SqlScript(id = "scriptDoubledUpdateSql")
        String SCRIPT_DOUBLED_UPDATE = "UPDATE block_row SET a = :a;;";

        @Query(id = "doubledBlockSql")
        int doubledBlockById(int a) throws SQLException;

        @Query("doubledBlockSql")
        int doubledBlockByValue(int a) throws SQLException;

        @Query(id = "doubledLabeledBlockSql")
        int doubledLabeledBlockById(int a) throws SQLException;

        @Query(id = "singleBlockSql")
        int singleBlockById(int a) throws SQLException;

        @Query(id = "doubledBlockSql", procedure = true)
        void doubledProcedureById(int a) throws SQLException;

        @Query(id = "scriptDoubledBlockSql")
        int scriptDoubledBlock(int a) throws SQLException;

        @Query(id = "scriptSingleBlockSql")
        int scriptSingleBlock(int a) throws SQLException;

        @Query(id = "scriptPaddedBlockSql")
        int scriptPaddedBlock(int a) throws SQLException;

        @Query(id = "scriptDoubledUpdateSql")
        int scriptDoubledUpdate(@Bind("a") int a) throws SQLException;

        @Query(id = { "doubledBlockSql", "scriptDoubledBlockSql", "scriptPaddedBlockSql", "scriptDoubledUpdateSql" })
        @NonDBOperation
        default String[] sqls(final String... sqls) {
            return sqls.clone();
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    class ProceduralBlockSemicolonTests {
        private final JdbcDataSource h2 = new JdbcDataSource();
        private final List<String> preparedSqls = new CopyOnWriteArrayList<>();
        private Connection keeper;
        private DataSource capturing;

        @BeforeAll
        void setUp() throws SQLException {
            h2.setURL("jdbc:h2:mem:block_semicolon_" + UUID.randomUUID());
            keeper = h2.getConnection();

            try (Statement st = keeper.createStatement()) {
                st.execute("CREATE TABLE block_row (id BIGINT PRIMARY KEY, a INT)");
            }

            capturing = capturingDataSource();
        }

        @AfterAll
        void tearDown() throws SQLException {
            keeper.close();
        }

        @BeforeEach
        void clear() {
            preparedSqls.clear();
        }

        @Test
        void inlineBlockKeepsItsSemicolon() throws Exception {
            assertSql("BEGIN block_proc(?); END;", "BEGIN block_proc(?); END;", "block");
            assertSql("BEGIN block_proc(?); END my_block;", "BEGIN block_proc(?); END my_block;", "labeledBlock");
            assertSql("DECLARE x NUMBER; BEGIN x := 1; END \"My Block\";", "DECLARE x NUMBER; BEGIN x := 1; END \"My Block\";", "quotedLabelBlock");
            assertSql("/* c */ -- line\n declare x number; begin x := 1; end ;", "/* c */ -- line\n declare x number; begin x := 1; end ;", "commentedBlock");
            assertSql("BEGIN block_proc(1); END;", "BEGIN block_proc(1); END;", "doubledBlock");
        }

        @Test
        void otherSqlLosesExactlyOneSemicolon() throws Exception {
            assertSql("UPDATE block_row SET a = :a", "UPDATE block_row SET a = :a", "plainUpdate");
            assertSql("SELECT 1;", "SELECT 1;", "doubled");
            assertSql("BEGIN", "BEGIN", "postgresBegin");
            assertSql("BEGIN TRANSACTION", "BEGIN TRANSACTION", "postgresBeginTransaction");
            assertSql("SELECT CASE WHEN a = 1 THEN 1 END FROM block_row", "SELECT CASE WHEN a = 1 THEN 1 END FROM block_row", "caseEnd");
            assertSql("SELECT CASE WHEN a = 1 THEN 1 END", "SELECT CASE WHEN a = 1 THEN 1 END", "caseEndLast");
            assertSql("DECLARE @x INT; SELECT @x", "DECLARE @x INT; SELECT @x", "transactSqlDeclare");
            assertSql("BEGIN; SELECT 1 -- END", "BEGIN; SELECT 1 -- END", "endInComment");
        }

        @Test
        void labelledBlockKeepsItsSemicolon() throws Exception {
            assertSql("<<outer>> BEGIN block_proc(?); END outer;", "<<outer>> BEGIN block_proc(?); END outer;", "labelledBlock");
            assertSql("<< outer >> DECLARE x NUMBER; BEGIN x := 1; END;", "<< outer >> DECLARE x NUMBER; BEGIN x := 1; END;", "spacedLabelledDeclare");
            assertSql("/* c */ <<a>> <<\"B\">> begin null; end \"B\";", "/* c */ <<a>> <<\"B\">> begin null; end \"B\";", "twoLabelsBlock");

            final BlockDao dao = JdbcUtil.createDao(BlockDao.class, capturing);
            assertEquals("<<outer>> BEGIN block_proc(?); END outer;", prepared(() -> dao.labelledBlock(1)));
        }

        @Test
        void malformedLabelOrDefinitionLosesExactlyOneSemicolon() throws Exception {
            assertSql("<<outer>> SELECT 1", "<<outer>> SELECT 1", "labelledSelect");
            assertSql("<<outer BEGIN NULL; END", "<<outer BEGIN NULL; END", "unclosedLabel");
            assertSql("<< >> BEGIN NULL; END", "<< >> BEGIN NULL; END", "emptyLabel");
            assertSql("<<outer>>", "<<outer>>", "labelOnly");
            assertSql("CREATE OR REPLACE PROCEDURE p AS BEGIN NULL; END p", "CREATE OR REPLACE PROCEDURE p AS BEGIN NULL; END p", "createProcedure");
            assertSql("CREATE OR REPLACE PROCEDURE p AS BEGIN NULL; END p;", "CREATE OR REPLACE PROCEDURE p AS BEGIN NULL; END p;", "doubledCreateProcedure");

            final BlockDao dao = JdbcUtil.createDao(BlockDao.class, capturing);
            assertEquals("CREATE OR REPLACE PROCEDURE p AS BEGIN NULL; END p;", prepared(dao::doubledCreateProcedure));
        }

        @Test
        void sqlMapperBlockKeepsItsSemicolon() throws Exception {
            final SqlMapper sqlMapper = new SqlMapper();
            final ParsedSql byId = ParsedSql.parse("BEGIN block_proc(?); END;");
            final ParsedSql positional = ParsedSql.parse("BEGIN block_proc(?); END my_block;");
            final ParsedSql doubled = ParsedSql.parse("UPDATE block_row SET a = :a;;");
            sqlMapper.add("blockSql", byId, Map.of());
            sqlMapper.add("positionalBlockSql", positional, Map.of());
            sqlMapper.add("doubledSql", doubled, Map.of());

            DaoImpl.QueryInfo info = resolve("blockById", sqlMapper);
            assertSame(byId, info.parsedSql);
            assertEquals("BEGIN block_proc(?); END;", info.sql);

            info = resolve("positionalByValue", sqlMapper);
            assertSame(positional, info.parsedSql);
            assertEquals("BEGIN block_proc(?); END my_block;", info.sql);

            info = resolve("doubledById", sqlMapper);
            assertEquals("UPDATE block_row SET a = :a;", info.parsedSql.originalSql());
            assertEquals("UPDATE block_row SET a = ?", info.sql);

            final MappedBlockDao dao = JdbcUtil.createDao(MappedBlockDao.class, capturing, DaoCreationOptions.builder().sqlMapper(sqlMapper).build());
            assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.blockById(1)));
            assertEquals("BEGIN block_proc(?); END my_block;", prepared(() -> dao.positionalByValue(1)));
            assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.procedureById(1)));
            assertEquals("UPDATE block_row SET a = ?", prepared(() -> dao.doubledById(1)));
            assertArrayEquals(new String[] { "BEGIN block_proc(?); END;", "BEGIN block_proc(?); END my_block;", "UPDATE block_row SET a = ?" }, dao.sqls());
        }

        @Test
        void sqlMapperAndSqlScriptBlockWithDoubledSemicolonLosesExactlyOne() throws Exception {
            final SqlMapper sqlMapper = new SqlMapper();
            sqlMapper.add("doubledBlockSql", ParsedSql.parse("BEGIN block_proc(?); END;;"), Map.of());
            sqlMapper.add("doubledLabeledBlockSql", ParsedSql.parse("BEGIN block_proc(?); END my_block;;"), Map.of());
            sqlMapper.add("singleBlockSql", ParsedSql.parse("BEGIN block_proc(?); END;"), Map.of());

            assertEquals("BEGIN block_proc(?); END;", resolve("doubledBlockById", sqlMapper).sql);
            assertEquals("BEGIN block_proc(?); END;", resolve("doubledBlockByValue", sqlMapper).sql);
            assertEquals("BEGIN block_proc(?); END my_block;", resolve("doubledLabeledBlockById", sqlMapper).sql);
            assertEquals("BEGIN block_proc(?); END;", resolve("singleBlockById", sqlMapper).sql);

            final ScriptBlockDao dao = JdbcUtil.createDao(ScriptBlockDao.class, capturing, DaoCreationOptions.builder().sqlMapper(sqlMapper).build());
            assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.doubledBlockById(1)));
            assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.doubledBlockByValue(1)));
            assertEquals("BEGIN block_proc(?); END my_block;", prepared(() -> dao.doubledLabeledBlockById(1)));
            assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.singleBlockById(1)));
            assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.doubledProcedureById(1)));
            assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.scriptDoubledBlock(1)));
            assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.scriptSingleBlock(1)));
            assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.scriptPaddedBlock(1)));
            assertEquals("UPDATE block_row SET a = ?", prepared(() -> dao.scriptDoubledUpdate(1)));
            assertArrayEquals(
                    new String[] { "BEGIN block_proc(?); END;", "BEGIN block_proc(?); END;", "BEGIN block_proc(?); END;", "UPDATE block_row SET a = ?" },
                    dao.sqls());
        }

        @Test
        void inlineBlockReachesTheDriverWithItsSemicolon() throws Exception {
            final BlockDao dao = JdbcUtil.createDao(BlockDao.class, capturing);

            assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.block(1)));
            assertEquals("BEGIN block_proc(?); END my_block;", prepared(() -> dao.labeledBlock(1)));
            assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.procedureBlock(1)));
            assertEquals("UPDATE block_row SET a = ?", prepared(() -> dao.plainUpdate(1)));
            assertEquals("SELECT 1;", prepared(dao::doubled));
            assertEquals("BEGIN", prepared(dao::postgresBegin));
        }

        @Test
        void multipleSqlDefaultMethodKeepsTheSemicolonOfABlock() throws Exception {
            final BlockDao dao = JdbcUtil.createDao(BlockDao.class, capturing);

            assertArrayEquals(new String[] { "BEGIN block_proc(1); END;", "SELECT 1", "BEGIN" }, dao.sqls());
        }

        private void assertSql(final String expectedSql, final String expectedOriginalSql, final String methodName) throws Exception {
            final DaoImpl.QueryInfo info = resolve(methodName, null);
            assertEquals(expectedSql, info.sql, methodName);
            assertEquals(expectedOriginalSql, info.parsedSql.originalSql(), methodName);
        }

        private DaoImpl.QueryInfo resolve(final String methodName, final SqlMapper sqlMapper) throws Exception {
            for (final Class<?> dao : List.of(BlockDao.class, MappedBlockDao.class, ScriptBlockDao.class)) {
                for (final Method method : dao.getDeclaredMethods()) {
                    if (method.getName().equals(methodName)) {
                        return DaoImpl.resolveQuery(method.getAnnotation(Query.class), sqlMapper);
                    }
                }
            }

            throw new AssertionError("no method " + methodName);
        }

        private String prepared(final Executable call) {
            preparedSqls.clear();
            assertThrows(Exception.class, call);
            assertEquals(1, preparedSqls.size(), preparedSqls.toString());

            return preparedSqls.get(0);
        }

        private DataSource capturingDataSource() {
            return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { DataSource.class }, (dsProxy, dsMethod, dsArgs) -> {
                final Object result = invokeUnwrapped(h2, dsMethod, dsArgs);

                if (!(result instanceof final Connection conn)) {
                    return result;
                }

                return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Connection.class }, (connProxy, connMethod, connArgs) -> {
                    if (connMethod.getName().equals("prepareStatement") || connMethod.getName().equals("prepareCall")) {
                        preparedSqls.add((String) connArgs[0]);
                        throw new SQLException("captured");
                    }

                    return invokeUnwrapped(conn, connMethod, connArgs);
                });
            });
        }
    }

    private static Object invokeUnwrapped(final Object target, final Method method, final Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (final InvocationTargetException e) {
            throw e.getCause();
        }
    }

    // ---- Snowflake comments & row limit / SQL dialect parsing ----

    @DaoConfig(addLimitForSingleQuery = true)
    public interface LimitDao extends ReadOnlyDao<Record, LimitDao> {
    }

    @Nested
    class SnowflakeCommentTests {
        private LimitDao snowflakeDao() throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("Snowflake");
            return create(LimitDao.class);
        }

        private String preparedSql() throws SQLException {
            final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
            verify(connection).prepareStatement(sql.capture());
            return sql.getValue();
        }

        private void assertNoPredicateOnTheCommentLine(final String sql) {
            assertFalse(Pattern.compile("//[^\\n]*AND", Pattern.CASE_INSENSITIVE).matcher(sql).find(), sql);
            assertTrue(sql.replaceAll("\\s+", " ").toUpperCase(Locale.ROOT).contains("AND ID = 2"), sql);
        }

        @Test
        void countDoesNotCutThePredicateAtAnOrderByInsideASlashComment() throws SQLException {
            assertEquals(0, snowflakeDao().count(Filters.expr("id > 0 // ORDER BY note\n AND id = 2 ORDER BY id")));
            final String sql = preparedSql();
            assertNoPredicateOnTheCommentLine(sql);
            assertFalse(sql.toUpperCase(Locale.ROOT).contains("ORDER BY ID"), sql);
        }

        @Test
        void slashCommentsAreRemovedBeforeTheBuilderJoinsTheLines() throws SQLException {
            assertTrue(snowflakeDao().list(Filters.expr("id > 0 // note\n AND id = 2")).isEmpty());
            assertNoPredicateOnTheCommentLine(preparedSql());
        }
    }

    @Nested
    class RowLimitTests {
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void findFirst_sqlServerOnlyAddsFetchToOrderedQueries(final boolean ordered) throws SQLException {
            final LimitDao dao = dialect("Microsoft SQL Server");
            final Condition condition = ordered ? Filters.expr("id > 3 ORDER BY id DESC") : Filters.gt("id", 3L);

            assertTrue(dao.findFirst(condition).isEmpty());

            final String sql = preparedSql();
            if (ordered) {
                assertTrue(sql.contains("WHERE ID > 3 ORDER BY ID DESC OFFSET 0 ROWS FETCH NEXT 1 ROWS ONLY"), sql);
            } else {
                assertFalse(sql.contains("OFFSET"), sql);
                assertFalse(sql.contains("FETCH"), sql);
                verify(statement).setLong(1, 3L);
            }
        }

        @Test
        void findOnlyOne_promotesOrderOnlyPredicateAndKeepsGroupingAndExplicitLimit() throws SQLException {
            final LimitDao dao = dialect("H2");
            final var order = Filters.expr("ORDER // hidden\n BY id DESC");
            final Criteria grouped = Criteria.builder().where(order).groupBy("id").having("id < 3").limit(1).build();

            assertTrue(dao.findOnlyOne(grouped).isEmpty());

            final String sql = preparedSql();
            assertTrue(sql.endsWith("GROUP BY ID HAVING ID < 3 ORDER BY ID DESC LIMIT 1"), sql);
            assertFalse(sql.contains("WHERE"), sql);
            assertEquals(order, grouped.where().condition());
        }

        @Test
        void findOnlyOne_nestedCommentsUseCurrentDatabaseWhenDialectIsUnspecified() throws SQLException {
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source, SqlDialect.builder().build());
            final String predicate = "id > 0 /* outer /* inner */ LIMIT 99 */ ORDER /* outer /* inner */ */ BY id";

            assertTrue(dao.findOnlyOne(Filters.where(Filters.expr(predicate))).isEmpty());

            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE ID > 0 ORDER BY ID LIMIT 2"), sql);
            assertFalse(sql.contains("99"), sql);
        }

        @ParameterizedTest
        @ValueSource(strings = { "/*+", "/*!" })
        void count_unconfiguredDialectMasksNestedCommentsEvenWithoutOuterPaging(final String opener) throws SQLException {
            final LimitDao dao = JdbcUtil.createDao(LimitDao.class, source, SqlDialect.builder().build());
            final String text = "score >= 3 " + opener + " outer /* inner */ LIMIT 1 */ AND id < 10";
            final var predicate = Filters.expr(text);

            assertEquals(0, dao.count("/*!".equals(opener) ? predicate : Filters.where(predicate)));

            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE SCORE >= 3 AND ID < 10"), sql);
            assertEquals(text, predicate.literal());
        }

        @ParameterizedTest
        @ValueSource(strings = { "H2", "PostgreSQL", "Microsoft SQL Server" })
        void count_nestedCommentsWithSpecialPrefixesDoNotLeakSqlIntoThePredicate(final String product) throws SQLException {
            final LimitDao dao = dialect(product);
            final String predicate = "id > 0 /*+ outer /* inner */ ORDER BY score */ AND score < 8 /*! a /* b */ LIMIT 1 */ ORDER BY id";

            assertEquals(0, dao.count(Filters.expr(predicate)));

            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE ID > 0 AND SCORE < 8"), sql);
        }

        @ParameterizedTest
        @ValueSource(strings = { "MySQL", "MariaDB", "Oracle", "HSQL Database Engine", "SQLite" })
        void count_flatCommentsEndAtTheFirstClosingDelimiter(final String product) throws SQLException {
            final LimitDao dao = dialect(product);
            assertEquals(0, dao.count(Filters.expr("id > 0 /* first /* second */ AND score < 8 ORDER BY id")));
            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE ID > 0 AND SCORE < 8"), sql);
        }

        @ParameterizedTest
        @ValueSource(strings = { "MySQL", "MariaDB" })
        void executableCommentsCannotBeDiscardedFromGeneratedStatements(final String product) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn(product);
            final var sqlDialect = SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "10")).build();
            for (final var dao : List.of(create(RecordDao.class), JdbcUtil.createDao(RecordDao.class, source, sqlDialect))) {
                for (final String comment : List.of("/*! AND id = 2 */", "/*!80000 AND id = 2 */", "/*M!100100 AND id = 2 */", "/*! AND id = 2 /* note */")) {
                    final var predicate = Filters.expr("id > 0 " + comment);
                    assertThrows(IllegalArgumentException.class, () -> dao.count(predicate), comment);
                    assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(predicate).close(), comment);
                    assertThrows(IllegalArgumentException.class, () -> dao.update("score", 9, predicate), comment);
                    assertThrows(IllegalArgumentException.class, () -> dao.delete(predicate), comment);
                    assertThrows(IllegalArgumentException.class, () -> dao.update("score", Filters.expr("score " + comment), Filters.eq("id", 1L)), comment);
                }
            }
            verify(connection, never()).prepareStatement(anyString());
        }

        @ParameterizedTest
        @ValueSource(strings = { "MySQL", "MariaDB", "Oracle" })
        void anAmbiguousHintCannotHideALaterComparison(final String product) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn(product);
            for (final var dao : List.of(create(LimitDao.class), dialect(product))) {
                final var expression = Filters.expr("id > 0 /*+ INDEX(k) /* path */ AND id = 2 -- */\n AND score > 3");
                assertThrows(IllegalArgumentException.class, () -> dao.count(expression));
                assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(expression).close());
            }
            verify(connection, never()).prepareStatement(anyString());
        }

        @ParameterizedTest
        @ValueSource(strings = { "MySQL", "MariaDB" })
        void executableMarkersInsideQuotedValuesRemainData(final String product) throws SQLException {
            final LimitDao dao = dialect(product);
            assertEquals(0, dao.count(Filters.expr("name = '/*! OR /*M! */' /*+ INDEX(k) */ AND id = 2 ORDER BY id")));
            final String sql = preparedSql();
            assertTrue(sql.contains("WHERE NAME = '/*! OR /*M! */'"), sql);
            assertTrue(sql.endsWith("AND ID = 2"), sql);
        }

        @ParameterizedTest
        @ValueSource(strings = { "LIMIT 7", "ORDER BY id LIMIT 7", "id > 0 LIMIT 7", "id > 0 ORDER BY id LIMIT 7" })
        void findFirst_literalLimitIsNeverDuplicated(final String literal) throws SQLException {
            final LimitDao dao = dialect("H2");

            assertTrue(dao.findFirst(Filters.expr(literal)).isEmpty());

            final String sql = preparedSql();
            assertTrue(sql.endsWith(literal.toUpperCase(Locale.ROOT)), sql);
            assertEquals(sql.indexOf("LIMIT"), sql.lastIndexOf("LIMIT"), sql);
            assertFalse(sql.contains("WHERE LIMIT"), sql);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("countConditions")
        void count_stripsOnlyOuterOrderingAndPaging(final Condition condition, final String expectedTail) throws SQLException {
            final LimitDao dao = dialect("H2");
            when(rows.next()).thenReturn(true, false);
            when(rows.getLong(1)).thenReturn(16L);

            assertEquals(16, dao.count(condition));

            final String sql = preparedSql();
            assertTrue(sql.endsWith("FROM COVERAGE_RECORD" + expectedTail), sql);
            verify(rows).close();
            verify(statement).close();
        }

        @ParameterizedTest
        @ValueSource(strings = { "LIMIT CASE WHEN 1 = 1 THEN 2 ELSE 4 END", "OFFSET dbo.page_start(1) ROWS", "LIMIT _app.rows_to_keep(3)",
                "LIMIT app.\"rowCount\"(1)", "LIMIT $2$rows(1)", "LIMIT ALL", "OFFSET 7 ROWS FETCH NEXT 2 ROWS ONLY", "FETCH FIRST 3 ROWS ONLY",
                "LIMIT :pageSize", "LIMIT :_page_2", "OFFSET $12 ROWS", "LIMIT #{pageSize}", "LIMIT '9'", "OFFSET :skip_2 ROWS FETCH FIRST 1 ROW ONLY",
                "LIMIT app /* schema */ . sizes /* method */ . size4(3)", "LIMIT $2_limit$4(3)", "FETCH NEXT 2 ROWS ONLY", "LIMIT \"pageSize\"()", "OFFSET $1",
                "LIMIT ? OFFSET ?", "OFFSET 0 FETCH FIRST 1 ROW ONLY" })
        void count_keepsPredicateWhenRemovingAnExpressionBasedLimit(final String suffix) throws SQLException {
            final LimitDao dao = dialect("PostgreSQL");

            assertEquals(0, dao.count(Filters.expr("score >= 10 " + suffix)));

            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE SCORE >= 10"), sql);
        }

        @ParameterizedTest
        @ValueSource(strings = { "-- LIMIT 1\r", "# ORDER BY score\n", "--\u007f LIMIT 1\r\n", "# LIMIT 1\r" })
        void count_mySqlLineCommentsEndAtLineFeedOrEndOfSql(final String comment) throws SQLException {
            final LimitDao dao = dialect("MySQL");
            assertEquals(0, dao.count(Filters.expr("id > 0 " + comment + "AND score > 3 ORDER BY id DESC")));
            final String sql = preparedSql();
            assertTrue(sql.endsWith(comment.endsWith("\r") ? "WHERE ID > 0" : "WHERE ID > 0 AND SCORE > 3"), sql);
        }

        @ParameterizedTest
        @MethodSource("quotedPageSizes")
        void count_removesPagingWithAQuotedFunctionName(final String product, final String suffix) throws SQLException {
            final LimitDao dao = dialect(product);
            assertEquals(0, dao.count(Filters.expr("score > 10 " + suffix)));
            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE SCORE > 10"), sql);
        }

        static Stream<Arguments> quotedPageSizes() {
            return Stream.of(Arguments.of("Microsoft SQL Server", "OFFSET [dbo].[skip](1) ROWS"), Arguments.of("MySQL", "LIMIT `app`.`rows`(4)"),
                    Arguments.of("PostgreSQL", "OFFSET \"schema\".\"skip\"(1) ROWS"));
        }

        @Test
        void dialectDetectionBorrowsTheActiveTransactionConnection() throws SQLException {
            final LimitDao dao = create(LimitDao.class);
            when(source.getConnection()).thenReturn(connection).thenThrow(new SQLException("only one connection available"));
            try (SqlTransaction transaction = JdbcUtil.beginTransaction(source);
                 var streamRows = dao.stream(Filters.expr("id > 0 // note\n AND id = 2"), (Jdbc.RowMapper<Long>) rs -> rs.getLong(1))) {
                assertTrue(streamRows.toList().isEmpty());
                assertEquals("H2", JdbcUtil.getDBProductInfo(source).name());
                verify(source).getConnection();
                verify(connection, times(0)).close();
                transaction.commit();
            }
            verify(connection).close();
        }

        @Test
        void fixedSourceRetriesFailedProductLookupsAndReusesSuccessfulOnes() throws SQLException {
            final LimitDao dao = create(LimitDao.class);
            when(database.getDatabaseProductName()).thenThrow(new SQLException("metadata unavailable")).thenReturn("H2");
            final Condition predicate = Filters.expr("id > 0 // note\n AND score > 3");
            assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> dao.count(predicate));
            assertEquals(0, dao.count(predicate));
            assertTrue(dao.findFirst(predicate).isEmpty());
            assertEquals(0, dao.count(Filters.expr("id > 0 /* outer /* inner */ */ AND score > 3")));
            verify(database, times(2)).getDatabaseProductName();
        }

        @Test
        void h2RejectsAnUnfinishedContinuationOfAStringBeforePreparation() throws SQLException {
            final LimitDao dao = dialect("H2");
            assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(List.of("id"), Filters.expr("name = 'C:\\' 'unfinished")).close());
            verify(connection, never()).prepareStatement(anyString());
        }

        @Test
        void h2KeepsSubtractionAfterATypedLiteralWhenNormalizingThePredicate() throws SQLException {
            final LimitDao dao = dialect("H2");
            final String arithmetic = "DATE '2026-01-03' - 1 = DATE '2026-01-02'";
            final Condition where = Filters.and(Filters.expr("name = 'C:\\' AND " + arithmetic), Filters.eq("id", 2L));
            try (var query = dao.prepareNamedQuery(List.of("id"), where)) {
                final String sql = preparedSql();
                assertTrue(sql.contains(arithmetic), sql);
                assertTrue(sql.contains("ID = ?"), sql);
                verify(statement).setLong(1, 2L);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void h2JsonKeepsItsEscapesAndTheFollowingBinding(final boolean configured) throws SQLException {
            final JdbcDataSource db = new JdbcDataSource();
            db.setURL("jdbc:h2:mem:json_literals_" + UUID.randomUUID());
            try (var conn = db.getConnection();
                 var setup = conn.createStatement()) {
                setup.execute("CREATE TABLE coverage_record (id BIGINT PRIMARY KEY, name VARCHAR(500), score INT)");
                setup.execute("INSERT INTO coverage_record (id) VALUES (1), (2)");
                final RecordDao dao = configured
                        ? JdbcUtil.createDao(RecordDao.class, db, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(RecordDao.class, db);
                final Condition second = Filters.eq("id", 2L);

                for (final String expression : List.of("JSON $$[\"a\\nb\"]$$", "JSON $${\"path\":\"C:\\\\tmp\"}$$", "JSON $$\"O'Brien\\\\'s ? :id\"$$",
                        "JSON '\"abc\\' 'n\"'", "JSON '\"abc\\' '\\''s ? :id\"'", "JSON '\"abc\\\\''s\"'")) {
                    final String expected;
                    try (var rs = setup.executeQuery("SELECT " + expression)) {
                        assertTrue(rs.next());
                        expected = rs.getString(1);
                    }
                    try (var query = dao.prepareNamedQuery(List.of(expression + " AS txt", "id"), second)) {
                        assertEquals(List.of(expected + ":2"), query.list(row -> row.getString(1) + ":" + row.getLong(2)), expression);
                    }
                    assertEquals(1, dao.update("name", Filters.expr(expression), second), expression);
                    assertEquals(expected, dao.queryForString("name", 2L).get(), expression);
                }
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "q' text '", "nq'\ttext\t'" })
        void oracleRejectsWhitespaceDelimitersBeforePreparation(final String literal) throws SQLException {
            final LimitDao dao = dialect("Oracle");
            assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(List.of(literal + " AS txt"), Filters.eq("id", 2L)).close());
            verify(connection, never()).prepareStatement(anyString());
        }

        @Test
        void oracleLiteralWithASupplementaryDelimiterRetainsEmbeddedApostrophes() throws SQLException {
            final LimitDao dao = dialect("Oracle");
            final String delimiter = "\uD83D\uDE01";
            final String value = "q'" + delimiter + "O'Brien''s" + delimiter + "'";
            assertEquals(0, dao.count(Filters.expr("name = " + value + " ORDER BY id")));
            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE NAME = 'O''BRIEN''''S'"), sql);
        }

        @Test
        void defaultOracleCountRetainsQuotedClausesAndTheRestOfThePredicate() throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("Oracle");
            final LimitDao dao = create(LimitDao.class);
            final String literal = "q'[a' ORDER BY id 'b]'";
            assertEquals(0, dao.count(Filters.expr("name = " + literal + " AND score = 3 ORDER BY score")));
            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE NAME = 'A'' ORDER BY ID ''B' AND SCORE = 3"), sql);
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void oracleAlternativeQuotationKeepsCommentsAndApostrophesInsideTheLiteral(final boolean configured) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("Oracle");
            final LimitDao dao = configured ? dialect("Oracle") : create(LimitDao.class);
            final String literal = "nq'!a' --literal /* x */ 'b!'";
            final String projection = "q'{a' /* column */ 'b}' AS label";
            assertTrue(dao.list(List.of(projection), Filters.and(Filters.expr("name = " + literal), Filters.eq("score", 3)), rs -> rs.getString(1)).isEmpty());
            final String sql = preparedSql();
            assertTrue(sql.contains("'A'' /* COLUMN */ ''B' AS LABEL"), sql);
            assertTrue(sql.contains("NAME = N'A'' --LITERAL /* X */ ''B'"), sql);
            assertTrue(sql.contains("SCORE = ?"), sql);
            verify(statement).setInt(1, 3);
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void oracleAlternativeQuotesKeepBackslashesAndParameterText(final boolean configured) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("Oracle");
            final LimitDao dao = configured ? dialect("Oracle") : create(LimitDao.class);
            try (var query = dao.prepareNamedQuery(List.of("q'[text\\' :extra]' AS label", "nq'!a\\' ? :id\\!' AS other"), Filters.eq("id", 2L))) {
                final String sql = preparedSql();
                assertTrue(sql.contains(":EXTRA"), sql);
                assertTrue(sql.contains("? :ID"), sql);
                assertTrue(sql.endsWith("WHERE ID = ?"), sql);
                verify(statement).setLong(1, 2L);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void sqliteRewrittenStringsRemainSeparateFromAdjacentKeywords(final boolean configured) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("SQLite");
            final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
            final List<String> columns = List.of("CASE WHEN id=2 THEN'abc\\' ELSE'other\\' END AS label", "(SELECT'xyz\\') AS value",
                    "name IS DISTINCT FROM'abc\\' AS changed", "name LIKE'abc%\\' AS matched", "name GLOB'abc*\\' AS found");
            try (var query = dao.prepareNamedQuery(columns, Filters.eq("id", 2L))) {
                final String sql = preparedSql();
                for (final String keyword : List.of("THEN", "ELSE", "SELECT", "FROM", "LIKE", "GLOB")) {
                    assertTrue(sql.contains(keyword + " REPLACE("), sql);
                }
                verify(statement).setLong(1, 2L);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void sqliteDistinctFromTakesAnOperandEvenInsideASubquery(final boolean configured) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("SQLite");
            final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
            final String predicate = "name IS NOT DISTINCT FROM 'x\\' OR id IN (SELECT id FROM 'items\\' WHERE name IS DISTINCT/**/FROM 'y\\')";
            try (var query = dao.prepareNamedQuery(List.of("name IS DISTINCT FROM 'z\\' AS changed"), Filters.expr(predicate))) {
                final String sql = preparedSql();
                for (final String value : List.of("X", "Y", "Z")) {
                    assertTrue(sql.contains("REPLACE('" + value + "\\\\'"), sql);
                }
                assertTrue(sql.contains("FROM [ITEMS\\]"), sql);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "SELECT 'p\\'.x FROM 'p\\'", "SELECT x FROM ('p\\')", "SELECT x FROM items, 'p\\'",
                "SELECT x FROM (items, 'p\\') WHERE id = x", "SELECT x FROM other JOIN 'p\\' ON x = id",
                "SELECT x FROM ((SELECT id FROM another), 'p\\') WHERE id = x" })
        void sqliteTableNamesKeepIdentifierSyntax(final String nested) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("SQLite");
            final LimitDao dao = create(LimitDao.class);
            try (var query = dao.prepareNamedQuery(List.of("id"), Filters.in("id", new SubQuery(nested, List.of())))) {
                final String sql = preparedSql();
                assertTrue(sql.contains(nested.replace("'p\\'", "[p\\]").toUpperCase(Locale.ROOT)), sql);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void sqliteStructuredTablesAndFunctionArgumentsUseDifferentQuoting(final boolean configured) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("SQLite");
            final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
            final SubQuery sub = new SubQuery("'items\\'", "x", Filters.eq("x", 1L));
            final Criteria criteria = Criteria.builder().add(Filters.crossJoin("'joined\\'")).where(Filters.in("id", sub)).build();
            try (var query = dao.prepareNamedQuery(List.of("coalesce(name, 'fallback\\') AS label"), criteria)) {
                final String sql = preparedSql();
                assertTrue(sql.contains("CROSS JOIN [JOINED\\]"), sql);
                assertTrue(sql.contains("FROM [ITEMS\\]"), sql);
                assertTrue(sql.contains("REPLACE('FALLBACK\\\\"), sql);
                verify(statement).setLong(1, 1L);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { ":xyz\\", "?\\", ":id\\", "a]b\\" })
        void sqliteQuotedAliasKeepsParameterLikeText(final String name) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("SQLite");
            final LimitDao dao = create(LimitDao.class);
            try (var query = dao.prepareNamedQuery(List.of("id '" + name + "'"), Filters.eq("id", 2L))) {
                final String sql = preparedSql();
                assertTrue(sql.contains("'" + name.toUpperCase(Locale.ROOT) + "'"), sql);
                verify(statement).setLong(1, 2L);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "name LIKE 'tw%\\'", "name GLOB 'tw*\\'", "name LIKE 'tw%' ESCAPE '\\'", "name LIKE 'tw\\_%' ESCAPE '\\' COLLATE NOCASE",
                "name LIKE 'tw\\''a%'", "name LIKE 'tw%\\' LIMIT 4", "name GLOB 'tw*\\' ORDER BY id",
                "name LIKE 'tw%' ESCAPE '\\' ORDER BY id DESC LIMIT 120 OFFSET 30" })
        void sqliteCanUseAnIndexOnATrailingPatternOrEscape(final String predicate) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("SQLite");
            final LimitDao dao = create(LimitDao.class);
            try (var query = dao.prepareNamedQuery(List.of("id"), Filters.expr(predicate))) {
                final String sql = preparedSql();
                assertTrue(sql.endsWith(predicate.toUpperCase(Locale.ROOT)), sql);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "name LIKE 'tw:inside%\\' AND id = :requested", "id = :requested AND name LIKE 'tw\\'' :inside%'" })
        void sqlitePatternsKeepMarkerTextSeparateFromRealBindings(final String predicate) throws SQLException {
            final LimitDao dao = dialect("SQLite");
            try (var query = dao.prepareNamedQuery(List.of("id"), Filters.expr(predicate))) {
                query.setLong("requested", 2L);
                final String sql = preparedSql();
                assertTrue(sql.contains(":INSIDE"), sql);
                assertTrue(sql.contains("ID = ?"), sql);
                verify(statement).setLong(1, 2L);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "name LIKE 'tw%\\'", "name GLOB 'tw*\\'", "name LIKE 'tw%' ESCAPE '\\'" })
        void sqlitePatternsInsideACompoundNamedPredicateLeaveTheNextBindingVisible(final String predicate) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("SQLite");
            final LimitDao dao = dialect("SQLite");
            try (var query = dao.prepareNamedQuery(List.of("id"), Filters.and(Filters.expr(predicate), Filters.eq("id", 2L)))) {
                final String sql = preparedSql();
                assertTrue(sql.contains("ID = ?"), sql);
                verify(statement).setLong(1, 2L);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void sqliteQuotedIdentifiersAreNeverRewrittenAsValueExpressions(final boolean configured) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("SQLite");
            final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
            final String where = "id IN (SELECT id AS 'col\\' FROM 'items\\' AS 'path\\' WHERE id = 2)";
            final List<String> columns = List.of("id 'result\\'", "upper(name) 'upper\\'", "2 'num\\'", "'a' 'text\\'");
            try (var query = dao.prepareQuery(columns, Filters.expr(where))) {
                final String sql = preparedSql();
                assertFalse(sql.contains("REPLACE("), sql);
                for (final String name : List.of("RESULT", "UPPER", "NUM", "TEXT", "COL", "ITEMS", "PATH")) {
                    assertTrue(sql.contains(name + "\\"), sql);
                }
                assertTrue(sql.contains("WHERE ID = 2"), sql);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void sqliteImplicitAliasDoesNotHideNamedParameters(final boolean configured) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("SQLite");
            final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
            try (var query = dao.prepareNamedQuery(List.of("id 'result\\'"), Filters.eq("id", 2L))) {
                final String sql = preparedSql();
                assertFalse(sql.contains("REPLACE("), sql);
                assertTrue(sql.contains("RESULT\\"), sql);
                assertTrue(sql.endsWith("WHERE ID = ?"), sql);
                verify(statement).setLong(1, 2L);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "?", "?1", ":p", "@p", "$p", "#{p}", ":limit" })
        void sqliteQuotedAliasOfABindParameterStaysAnIdentifier(final String parameter) throws SQLException {
            final LimitDao dao = dialect("SQLite");
            final String where = "id IN (SELECT " + parameter + " 'col\\' FROM items) AND name = 'v\\'";
            try (var query = dao.prepareQuery(List.of("id"), Filters.expr(where))) {
                final String sql = preparedSql();
                assertTrue(sql.contains("[COL\\]") || sql.contains("[col\\]"), sql);
                assertEquals(1, Strings.countMatches(sql, "REPLACE("), sql);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void backslashesInSqliteValuesDoNotProduceDeepExpressionTrees(final boolean configured) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("SQLite");
            final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
            final String value = "\\".repeat(1_201);
            try (var query = dao.prepareNamedQuery(List.of("'" + value + "' AS note", "id"), Filters.eq("id", 2L))) {
                final String sql = preparedSql();
                assertFalse(sql.contains("||"), "The expression depth must be independent of the value length");
                assertTrue(sql.endsWith("WHERE ID = ?"));
                verify(statement).setLong(1, 2L);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void sqliteNamedSubQueryRetainsItsLineBoundaryAndParameters(final boolean configured) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("SQLite");
            final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
            final SubQuery structured = Filters.subQuery("coverage_record", List.of("id"),
                    Filters.and(Filters.expr("id>0 --hint\r AND id=4\n"), Filters.le("id", 3L)));
            try (var query = dao.prepareNamedQuery(List.of("id"), Filters.in("id", structured))) {
                final String sql = preparedSql();
                assertFalse(sql.contains("ID=4"), sql);
                assertTrue(sql.contains("ID <= ?"), sql);
                verify(statement).setLong(1, 3L);
            }

            clearInvocations(connection, statement);
            final String subSql = "SELECT id FROM coverage_record WHERE id<=? AND note = 'a\\'";
            final SubQuery raw = new SubQuery(subSql, List.of(5L));
            try (var query = dao.prepareNamedQuery(List.of("id"), Filters.in("id", raw))) {
                final String sql = preparedSql();
                assertTrue(sql.contains("ID<=?"), sql);
                assertTrue(sql.contains("REPLACE('A\\\\', '\\\\', CHAR(92))"), sql);
                verify(statement).setLong(1, 5L);
            }
            assertEquals(subSql, raw.rawSql());
            assertEquals(List.of(5L), raw.parameters());
        }

        @ParameterizedTest
        @ValueSource(strings = { "PostgreSQL", "DuckDB", "CockroachDB", "Oracle", "detected PostgreSQL", "detected Oracle" })
        void mixedQuotingKeepsOnlyTheRealParameterVisible(final String mode) throws SQLException {
            final String product = mode.substring(mode.lastIndexOf(' ') + 1);
            when(database.getDatabaseProductName()).thenReturn(product);
            final LimitDao dao = mode.startsWith("detected") ? create(LimitDao.class) : dialect(product);
            final String alternative = product.equals("Oracle") ? "q'[O'Brien ? :inside]'" : "$tag$O'Brien ? :inside$tag$";
            try (var query = dao.prepareNamedQuery(List.of("'\\' || " + alternative + " AS label", "id"), Filters.eq("id", 2L))) {
                final String sql = preparedSql();
                assertTrue(sql.contains("O''BRIEN ? :INSIDE"), sql);
                assertTrue(sql.endsWith("WHERE ID = ?"), sql);
                verify(statement).setLong(1, 2L);
            }
        }

        @Test
        void normalizedProjectionKeepsItsOriginalOrderWhenIterationOrderVaries() throws SQLException {
            final LimitDao dao = dialect("PostgreSQL");
            final var projection = new AbstractCollection<String>() {
                private final List<String> cols = List.of("$tag$text$tag$ AS label", "id");
                private int iterations;

                @Override
                public Iterator<String> iterator() {
                    return (iterations++ % 2 == 0 ? cols : cols.reversed()).iterator();
                }

                @Override
                public int size() {
                    return cols.size();
                }
            };
            try (var query = dao.prepareNamedQuery(projection, Filters.eq("id", 2L))) {
                final String sql = preparedSql();
                assertTrue(sql.contains("'TEXT' AS LABEL, ID AS \"ID\" FROM"), sql);
                verify(statement).setLong(1, 2L);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void postgresNamedBindingsIgnoreTaggedLiteralBodies(final boolean configured) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("PostgreSQL");
            final LimitDao dao = configured ? dialect("PostgreSQL") : create(LimitDao.class);
            final String text = "$Tag$a ' ? :id  /* note */ $$ $tag$ b$Tag$";
            try (var query = dao.prepareNamedQuery(List.of(text + " AS label", "id"), Filters.eq("id", 2L))) {
                final String sql = preparedSql();
                assertTrue(sql.contains("'A '' ? :ID /* NOTE */ $$ $TAG$ B' AS LABEL"), sql);
                assertTrue(sql.endsWith("WHERE ID = ?"), sql);
                verify(statement).setLong(1, 2L);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "$tag$", "$x((part)", ":x((part)", "@tag((part)" })
        void sqliteParameterNamesDoNotConcealTheOuterOrdering(final String name) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("SQLite");
            final var dao = create(RecordDao.class);
            assertEquals(0, dao.count(Filters.expr("id = " + name + " AND score = 3 ORDER BY id")));
            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE ID = " + name.toUpperCase(Locale.ROOT) + " AND SCORE = 3"), sql);
        }

        @Test
        void sqliteQuotedParameterNamesDoNotMisparseQuotedOrOuterOrdering() throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("SQLite");
            final var dao = create(RecordDao.class);
            assertEquals(0, dao.count(Filters.expr("id = $x(o'neil) AND name = 'ORDER BY score' AND score = @tag(ns's) ORDER BY id")));
            final String sql = preparedSql().toUpperCase(Locale.ROOT);
            assertTrue(sql.endsWith("WHERE ID = $X(O'NEIL) AND NAME = 'ORDER BY SCORE' AND SCORE = @TAG(NS'S)"), sql);
        }

        @Test
        void anUnusedProjectionStreamDoesNotAcquireAMetadataConnection() throws SQLException {
            final LimitDao dao = create(LimitDao.class);
            final var cols = new ArrayList<>(List.of("1 // note"));
            final var condition = Filters.expr("id = 200");
            dao.stream(cols, condition).close();
            try (var streamRows = dao.stream(cols, condition, row -> row.getInt(1))) {
                verify(source, never()).getConnection();
                cols.set(0, "id");
                assertThrows(IllegalArgumentException.class, streamRows::toList);
            }
            verify(database).getDatabaseProductName();
            verify(connection, never()).prepareStatement(anyString());
        }

        @ParameterizedTest
        @ValueSource(strings = { "scalar", "unique", "byId", "get", "list", "query", "first", "page", "prepared", "named" })
        void projectionCommentsAreRejectedBeforePreparation(final String operation) throws SQLException {
            final var dao = create(RecordDao.class);
            final var condition = Filters.expr("id = 200 ORDER BY id");
            final String expression = "1 // note";
            final var names = List.of("id", expression);
            assertThrows(IllegalArgumentException.class, () -> {
                switch (operation) {
                    case "scalar" -> dao.queryForInt(expression, condition);
                    case "unique" -> dao.queryForUniqueValue(expression, condition, Integer.class);
                    case "byId" -> dao.queryForInt(expression, 1L);
                    case "get" -> dao.getOrNull(1L, names);
                    case "list" -> dao.list(names, condition);
                    case "query" -> dao.query(names, condition);
                    case "first" -> dao.findFirst(names, condition);
                    case "page" -> dao.paginate(names, condition, 3, (q, previous) -> {
                    }).close();
                    case "prepared" -> dao.prepareQuery(names, condition).close();
                    case "named" -> dao.prepareNamedQuery(names, condition).close();
                    default -> throw new AssertionError(operation);
                }
            });
            verify(connection, never()).prepareStatement(anyString());
        }

        @Test
        void lazyDialectCheckStillValidatesTheProjectionAtStreamCreation() throws SQLException {
            final LimitDao dao = create(LimitDao.class);
            final Condition predicate = Filters.expr("id > 0 // note\n AND id = 2");
            assertThrows(IllegalArgumentException.class, () -> dao.stream(List.of("id", "  "), predicate));
            verify(source, times(0)).getConnection();
        }

        @ParameterizedTest
        @ValueSource(strings = { "id > 0 // note\n AND id < 3", "id > 0 /* outer /* inner */ */", "id > 0 -- note\n AND id = 1\r\n AND id <> 2" })
        void closingUnusedStreamNeverOpensAMetadataConnection(final String predicate) throws SQLException {
            final LimitDao dao = create(LimitDao.class);
            dao.stream(Filters.expr(predicate)).close();
            verify(source, times(0)).getConnection();
        }

        @ParameterizedTest
        @ValueSource(strings = { "MySQL", "MariaDB" })
        void defaultBuilderPreservesConsecutiveMinusOperatorsAndTheOuterOrder(final String product) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn(product);
            final LimitDao dao = create(LimitDao.class);
            final String sql = "id--score > 0 AND score--1 > 2 AND name = '--x' # LIMIT 8\n ORDER BY id DESC";
            assertTrue(dao.findFirst(Filters.expr(sql)).isEmpty());
            final String prepared = preparedSql();
            assertTrue(prepared.endsWith("WHERE ID- -SCORE > 0 AND SCORE- -1 > 2 AND NAME = '--X' ORDER BY ID DESC LIMIT 1"), prepared);
        }

        @Test
        void defaultBuilderStripsOnlyTheRealOrderWhenCountingOnMySql() throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("MySQL");
            final LimitDao dao = create(LimitDao.class);
            assertEquals(0, dao.count(Filters.expr("id--score > 1 # ORDER BY id\n AND score > 2 ORDER BY id")));
            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE ID- -SCORE > 1 AND SCORE > 2"), sql);
        }

        // The first count of a DAO without a configured dialect compares the cut point with a MySQL reading. There the
        // # of an operator starts a comment that hides the closing parenthesis; that reading must not reject the literal.
        @ParameterizedTest
        @ValueSource(strings = { "(name #>> '{a}') IS NOT NULL", "(name #> '{a,b}') IS NOT NULL", "COALESCE(name #>> '{a}', 'x') = 'x'" })
        void count_postgresHashOperatorInsideParentheses_stripsTheOuterOrderOnTheFirstCall(final String predicate) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("PostgreSQL");
            final LimitDao dao = create(LimitDao.class);

            assertEquals(0, dao.count(Filters.expr(predicate + " ORDER BY id")));

            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE " + predicate.toUpperCase(Locale.ROOT)), sql);
        }

        @Test
        void count_sqlServerTempTableInSubquery_stripsTheOuterOrderOnTheFirstCall() throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("Microsoft SQL Server");
            final LimitDao dao = create(LimitDao.class);

            assertEquals(0, dao.count(Filters.expr("id IN (SELECT id FROM #recent) ORDER BY id")));

            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE ID IN (SELECT ID FROM #RECENT)"), sql);
        }

        static Stream<Arguments> hashTextTheBuilderDrops() {
            return Stream.of(Arguments.of("PostgreSQL", "score = id # 1 AND id = 5"), Arguments.of("PostgreSQL", "(score #(id)) > 0 AND id = 5"),
                    Arguments.of("PostgreSQL", "score = id#1 AND id = 5"), Arguments.of("Oracle", "serial# = 5 AND id = 5"),
                    Arguments.of("Oracle", "id = t.serial# AND score = 5"), Arguments.of("DB2", "f(serial#, 1) = 2 AND id = 5"),
                    Arguments.of("Microsoft SQL Server", "item# = 5 AND id = 5"), Arguments.of("H2", "id > 0 # note"),
                    // A name character after the '#' does not make it a temporary table: that depends on the text before it.
                    Arguments.of("PostgreSQL", "score = id #1 AND id = 5"), Arguments.of("PostgreSQL", "score = id #name AND id = 5"),
                    Arguments.of("PostgreSQL", "(score)#3 = 5 AND id = 5"),
                    Arguments.of("Microsoft SQL Server", "id IN (SELECT #recent.id FROM #recent) AND score = 5"),
                    Arguments.of("Microsoft SQL Server", "id IN (SELECT id FROM #recent WHERE #recent.score = 2) AND score = 5"));
        }

        // On these databases '#' is an operator or a name character. A DAO without a configured dialect renders its SQL with
        // a builder that reads '#' as a MySQL comment, so "DELETE ... WHERE score = id # 1 AND id = 5" was sent as
        // "DELETE ... WHERE score = id". No statement may be prepared from such a literal.
        @ParameterizedTest
        @MethodSource("hashTextTheBuilderDrops")
        void write_hashTheBuilderWouldDropAsACommentOnADatabaseWithoutHashComments_isRejected(final String product, final String predicate)
                throws SQLException {
            when(database.getDatabaseProductName()).thenReturn(product);
            final RecordDao dao = create(RecordDao.class);

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> dao.delete(Filters.expr(predicate)));
            assertTrue(failure.getMessage().contains("'#' is SQL text"), failure.getMessage());
            assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of("name", "x"), Filters.expr(predicate)));
            assertThrows(IllegalArgumentException.class, () -> dao.list(Filters.and(Filters.expr(predicate), Filters.eq("id", 1L))));
            assertThrows(IllegalArgumentException.class, () -> dao.findFirst(Filters.expr(predicate + " ORDER BY id")));
            assertThrows(IllegalArgumentException.class, () -> dao.count(Filters.expr(predicate + " ORDER BY id")));
            verify(connection, never()).prepareStatement(anyString());
        }

        @ParameterizedTest
        @ValueSource(strings = { "name #> '{a}' IS NULL AND id = 5", "name #>> '{a}' = 'x' AND id = 5", "name #- '{a}' IS NULL AND id = 5",
                "score ## id > 0 AND id = 5", "name = 'a # b' AND id = 5", "name <#> name < 1 AND id = 5", "\"serial#\" = 5 AND id = 5" })
        void list_hashOperatorsAndQuotedTextTheBuilderKeeps_areRenderedUnchanged(final String predicate) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("PostgreSQL");
            final LimitDao dao = create(LimitDao.class);

            assertTrue(dao.list(Filters.expr(predicate)).isEmpty());

            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE " + predicate.toUpperCase(Locale.ROOT)), sql);
        }

        @ParameterizedTest
        @ValueSource(strings = { "name #> '{a}' IS NULL AND score = id # 1 AND id = 5", "score = id # 1 AND name #> '{a}' IS NULL",
                "name #> '{a}' = $$a # b$$ AND score = id # 1" })
        void list_droppedHashBesideKeptOnes_isRejected(final String predicate) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("PostgreSQL");
            final LimitDao dao = create(LimitDao.class);

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> dao.list(Filters.expr(predicate)));
            assertTrue(failure.getMessage().contains("'#' is SQL text"), failure.getMessage());
            verify(connection, never()).prepareStatement(anyString());
        }

        // The whole text is tokenized to find out what the builder does with a '#'. Doing that for each '#' took about 40 seconds
        // here instead of well under one, so the limit is generous.
        @Test
        void list_manyHashOperators_tokenizesTheLiteralOnce() throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("PostgreSQL");
            final LimitDao dao = create(LimitDao.class);
            final String literal = "name #> '{a}' IS NULL AND ".repeat(20_000) + "id = 5";

            assertTimeoutPreemptively(Duration.ofSeconds(15), () -> assertTrue(dao.list(Filters.expr(literal)).isEmpty()));
        }

        // The builder reads $$...$$ as quoted text on every database, so it drops nothing of it.
        @ParameterizedTest
        @ValueSource(strings = { "$$a # b$$", "$$a#b$$", "$q$a # b$q$" })
        void list_hashInADollarQuotedStringOfADatabaseNotKnownToHaveThem_isRenderedUnchanged(final String text) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("Vertica Database");
            final LimitDao dao = create(LimitDao.class);

            assertTrue(dao.list(Filters.expr("name = " + text + " AND id = 5")).isEmpty());

            final String sql = preparedSql();
            assertTrue(sql.contains(text.toUpperCase(Locale.ROOT) + " AND ID = 5"), sql);
        }

        @Test
        void list_postgresHashOperatorWithAConfiguredDialect_isRenderedUnchanged() throws SQLException {
            final LimitDao dao = dialect("PostgreSQL");

            assertTrue(dao.list(Filters.expr("score = id # 1 AND id = 5")).isEmpty());

            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE SCORE = ID # 1 AND ID = 5"), sql);
        }

        // The builder embeds the text of a raw subquery verbatim, so nothing of it is dropped, also in a named statement.
        @ParameterizedTest
        @ValueSource(strings = { "SELECT ID FROM T WHERE SCORE # 1 = 0 AND ID = 5", "SELECT ID FROM OBJ# WHERE SERIAL# = 5" })
        void prepare_rawSubqueryWithAHash_isEmbeddedUnchanged(final String subquery) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("Oracle");
            final Condition cond = Filters.in("id", Filters.subQuery(subquery));

            create(RecordDao.class).prepareNamedQuery(cond).close();

            final String named = preparedSql();
            assertTrue(named.contains(subquery), named);
            clearInvocations(connection);

            create(RecordDao.class).prepareQuery(cond).close();

            final String positional = preparedSql();
            assertTrue(positional.contains(subquery), positional);
        }

        @ParameterizedTest
        @ValueSource(strings = { "##", "#>", "#>>", "#-", "#{}", "#{ }" })
        void configuredMySqlHashCommentsEndBeforeTheNextPredicate(final String marker) throws SQLException {
            final LimitDao dao = dialect("MySQL");
            assertTrue(dao.list(Filters.expr("id > 0 " + marker + " note\n AND id = 2")).isEmpty());
            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE ID > 0 AND ID = 2"), sql);
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void sqliteIgnoresTheEntireLineUpToTheLineFeed(final boolean configured) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("SQLite");
            final LimitDao dao = configured ? dialect("SQLite") : create(LimitDao.class);
            assertTrue(dao.list(Filters.expr("id > 0 -- note\r OR id = 3\n AND id = 2")).isEmpty());
            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE ID > 0 AND ID = 2"), sql);
        }

        static Stream<Arguments> lineFeedComments() {
            return Stream.of("MySQL", "MariaDB", "CockroachDB")
                    .flatMap(product -> Stream.of(false, true)
                            .flatMap(configured -> ("CockroachDB".equals(product) ? Stream.of("--") : Stream.of("--", "#"))
                                    .map(marker -> Arguments.of(product, configured, marker))));
        }

        @ParameterizedTest
        @MethodSource("lineFeedComments")
        void updateKeepsTheSameAssignmentAndRowsWhenCommentsContainCarriageReturns(final String product, final boolean configured, final String marker)
                throws SQLException {
            when(database.getDatabaseProductName()).thenReturn(product);
            final var dialect = SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "16")).build();
            final var dao = configured ? JdbcUtil.createDao(RecordDao.class, source, dialect) : create(RecordDao.class);
            final var value = Filters.expr("score " + marker + " note\r + 999\n + 3");
            final var where = Filters.expr("id > 0 " + marker + " note\r OR id = 3\n AND id = 2");
            dao.update("score", value, where);
            final String sql = preparedSql();
            assertTrue(sql.endsWith("SET SCORE = SCORE + 3 WHERE ID > 0 AND ID = 2"), sql);
        }

        @Test
        void invalidConditionAccessorsCannotReachStatementPreparation() throws SQLException {
            final RecordDao dao = create(RecordDao.class);
            final var invalid = new SqlExpression("id > 0") {
                @Override
                public Operator operator() {
                    return Operator.ON;
                }
            };
            final var cycle = new Where(Filters.eq("id", 1L)) {
                @Override
                public Condition condition() {
                    return this;
                }
            };
            for (final Condition predicate : List.of(invalid, cycle)) {
                assertThrows(IllegalArgumentException.class, () -> dao.count(predicate));
                assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(predicate).close());
                assertThrows(IllegalArgumentException.class, () -> dao.delete(predicate));
            }
            assertThrows(IllegalArgumentException.class, () -> dao.update("score", invalid, Filters.eq("id", 1L)));
            verify(source, never()).getConnection();
        }

        @Test
        void invalidArgumentsDoNotAcquireAMetadataConnection() throws SQLException {
            final var dao = create(RecordDao.class);
            final Condition predicate = Filters.expr("id > 0 // note\n AND id = 2");
            assertThrows(IllegalArgumentException.class, () -> dao.list(predicate, (Jdbc.RowMapper<Long>) null));
            assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of(), predicate));
            assertThrows(IllegalArgumentException.class, () -> dao.update(new Record(), List.of(), predicate));
            assertThrows(IllegalArgumentException.class, () -> dao.queryForLong("  ", predicate));
            assertThrows(IllegalArgumentException.class, () -> dao.paginate(Filters.expr("id > 0 // note\n ORDER BY id"), 2, null));
            verify(source, times(0)).getConnection();
        }

        @Test
        void rejectedAssignmentsNeverAcquireAPooledQueryBuilder() throws SQLException {
            final Dsl dsl = spy(Dsl.PSC);
            final var dao = DaoImpl.createDao(RecordDao.class, "coverage_record", source, dsl, null, null, Runnable::run);
            clearInvocations(dsl);

            final Condition second = Filters.eq("id", 2L);
            final Condition invalid = Filters.expr("'wrong' /* unclosed");
            assertThrows(IllegalArgumentException.class, () -> dao.update("name", invalid, second));
            assertThrows(IllegalArgumentException.class, () -> dao.update("name", invalid, 2L));
            assertThrows(IllegalArgumentException.class, () -> dao.update(new Record(), List.of("name = 'wrong' // note"), second));
            verify(dsl, never()).update("coverage_record", Record.class);

            dao.update("name", "right", second);
            verify(dsl).update("coverage_record", Record.class);
        }

        @Test
        void emptyAndInvalidBatchesDoNotLookUpAssignmentSyntax() throws SQLException {
            final var dao = create(RecordDao.class);
            final List<String> assignment = List.of("name = E'path\\' || '/* x */'");
            assertEquals(0, dao.batchUpdate(List.of(), assignment, 1));
            assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(List.of(), List.of("missing"), 1));
            assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(List.of(new Record()), assignment, 0));
            assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(Arrays.asList(new Record(), null), assignment, 1));
            verify(source, times(0)).getConnection();
        }

        @ParameterizedTest
        @ValueSource(strings = { "DuckDB", "MySQL", "MariaDB", "SQLite", "HSQL Database Engine" })
        void assignmentValuesKeepDialectOperatorsAndCommentBoundaries(final String product) throws SQLException {
            when(database.getDatabaseProductName()).thenReturn(product);
            final var dao = create(RecordDao.class);
            final String value = switch (product) {
                case "DuckDB" -> "score // 2";
                case "MySQL", "MariaDB" -> "score--1 ## note\n + 3";
                case "SQLite" -> "score -- note\r + 1\n + 3";
                default -> "score -- note\n + 1\r\n + 3";
            };
            dao.update("score", Filters.expr(value), Filters.eq("id", 2L));
            final String expected = switch (product) {
                case "DuckDB" -> "SCORE // 2";
                case "MySQL", "MariaDB" -> "SCORE- -1 + 3";
                default -> "SCORE + 3";
            };
            final String sql = preparedSql();
            assertTrue(sql.endsWith("SET SCORE = " + expected + " WHERE ID = ?"), sql);
            verify(statement).setLong(1, 2L);
        }

        @ParameterizedTest
        @ValueSource(strings = { "id > 0", "id > 0 // note\n AND id = 2" })
        void emptyStreamReleasesTheStatementBeforeOpeningAFallback(final String predicate) throws SQLException {
            final LimitDao dao = create(LimitDao.class);
            final var result = dao.stream(Filters.expr(predicate), (Jdbc.RowMapper<Long>) rs -> rs.getLong(1)).appendIfEmpty(() -> {
                try {
                    verify(rows).close();
                    verify(statement).close();
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                }
                return com.landawn.abacus.util.stream.Stream.of(42L);
            });
            assertEquals(List.of(42L), result.toList());
        }

        @ParameterizedTest
        @ValueSource(strings = { "DuckDB", "Snowflake", "detected DuckDB", "detected Snowflake" })
        void countRetainsClauseWordsInsideStandaloneArrays(final String mode) throws SQLException {
            final String product = mode.replace("detected ", "");
            when(database.getDatabaseProductName()).thenReturn(product);
            final LimitDao dao = mode.startsWith("detected") ? create(LimitDao.class) : dialect(product);
            final String predicate = "notes = ['] ORDER BY score ', 'text'] AND id = 3";
            assertEquals(0, dao.count(Filters.expr(predicate + " ORDER BY id DESC")));
            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE " + predicate.toUpperCase(Locale.ROOT)), sql);
        }

        @Test
        void doubleSlashIsAnOperatorOnDuckDb() throws SQLException {
            when(database.getDatabaseProductName()).thenReturn("DuckDB");
            final LimitDao dao = create(LimitDao.class);
            assertTrue(dao.findFirst(Filters.expr("id // 2 > 1 ORDER BY id")).isEmpty());
            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE ID // 2 > 1 ORDER BY ID LIMIT 1"), sql);
        }

        // The builder's own spelling of the limit is kept; only its position changes.
        @ParameterizedTest
        @CsvSource({ "IBM DB2, FETCH FIRST # ROWS ONLY", "Oracle, FETCH FIRST # ROWS ONLY", "MySQL, LIMIT #", "Apache Derby, LIMIT #" })
        void limitBeforeALockingClauseKeepsTheSpellingOfTheProduct(final String product, final String limit) throws SQLException {
            final LimitDao dao = dialect(product);
            assertTrue(dao.findFirst(Filters.expr("id > 0 ORDER BY id FOR UPDATE")).isEmpty());
            assertTrue(dao.findFirst(Filters.expr("id > 0 ORDER BY id OFFSET 4 ROWS FOR UPDATE")).isEmpty());
            try (var pages = dao.paginate(Filters.expr("id > 0 ORDER BY id FOR UPDATE"), 7, (query, previous) -> {
            })) {
                pages.first();
            }

            final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
            verify(connection, times(3)).prepareStatement(sql.capture());
            final List<String> tails = sql.getAllValues()
                    .stream()
                    .map(it -> it.replaceAll("\\s+", " ").toUpperCase(Locale.ROOT).split(" ORDER BY ID ")[1].strip())
                    .toList();
            assertEquals(List.of(limit.replace("#", "1") + " FOR UPDATE", "OFFSET 4 ROWS FOR UPDATE", limit.replace("#", "7") + " FOR UPDATE"), tails);
        }

        @ParameterizedTest
        @CsvSource({ "IBM DB2, FETCH FIRST 1 ROWS ONLY", "Oracle, FETCH FIRST 1 ROWS ONLY", "MySQL, LIMIT 1", "PostgreSQL, LIMIT 1" })
        void limitIsSeparatedFromALockingClauseWithoutALeadingSpace(final String product, final String limit) throws SQLException {
            assertTrue(dialect(product).findFirst(Filters.expr("id = (1)FOR UPDATE")).isEmpty());
            final String sql = preparedSql();
            assertTrue(sql.endsWith("(1) " + limit + " FOR UPDATE"), sql);
        }

        @Test
        void count_mySqlMinusFollowedByNegationRemainsArithmetic() throws SQLException {
            final LimitDao dao = dialect("MySQL");
            assertEquals(0, dao.count(Filters.expr("id--score > 0 ORDER BY id DESC")));
            assertTrue(preparedSql().endsWith("WHERE ID- -SCORE > 0"));
        }

        @ParameterizedTest(name = "{0} predicate {index}")
        @MethodSource("predicatesContainingClauseTokens")
        void count_preservesQuotedAndNestedClausesBeforeTheOuterOrder(final String product, final String predicate) throws SQLException {
            final LimitDao dao = dialect(product);
            assertEquals(0, dao.count(Filters.expr(predicate + " ORDER BY id DESC")));

            final String expected = predicate.replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE " + expected), sql);
        }

        @Test
        void countKeepsKeywordsInATaggedLiteralAndRemovesOnlyTheOuterOrdering() throws SQLException {
            final LimitDao dao = dialect("PostgreSQL");
            assertEquals(0, dao.count(Filters.expr("name = $tag_1$'ORDER BY score' LIMIT 4$tag_1$ ORDER BY id DESC")));
            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE NAME = '''ORDER BY SCORE'' LIMIT 4'"), sql);
        }

        static Stream<Arguments> predicatesContainingClauseTokens() {
            return Stream.of(Arguments.of("MySQL", "name = 'a\\' LIMIT 3'"), Arguments.of("MySQL", "`order\\by` = 0"),
                    Arguments.of("H2", "id > 0 // FETCH FIRST 2 ROWS ONLY\rAND score > 1"),
                    Arguments.of("Microsoft SQL Server", "[fetch]]next] > 0 AND [offset] > 1"),
                    Arguments.of("PostgreSQL", "score::int > 0 AND scores[1:3] = ARRAY[1, 2, 3]"),
                    Arguments.of("PostgreSQL", "id > COALESCE((SELECT MAX(k) FROM scores WHERE score > 1), 0)"),
                    Arguments.of("PostgreSQL", "name = 'it''s LIMIT 8'"),
                    Arguments.of("PostgreSQL", "id = ANY(ARRAY[1, (SELECT score FROM ratings ORDER BY score LIMIT 1)])"));
        }

        @ParameterizedTest
        @ValueSource(strings = { "LIMIT NULL", "LIMIT (3 + 2)", "OFFSET @pageSize ROWS", "OFFSET +5", "LIMIT -1" })
        void ambiguousPagination_isRespectedWithoutCuttingTheCountPredicate(final String clause) throws SQLException {
            final LimitDao dao = dialect("PostgreSQL");
            final String predicate = "score >= 10 " + clause;
            final String tail = "WHERE " + predicate.toUpperCase(Locale.ROOT);
            assertTrue(dao.findFirst(Filters.expr(predicate)).isEmpty());
            assertEquals(0, dao.count(Filters.expr(predicate)));

            final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
            verify(connection, times(2)).prepareStatement(sql.capture());
            for (final String query : sql.getAllValues()) {
                assertTrue(query.strip().toUpperCase(Locale.ROOT).endsWith(tail), query);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "UNION", "UNION ALL", "INTERSECT", "EXCEPT", "MINUS" })
        void count_preservesOrderingAndLimitsBelongingToACompoundQuery(final String operator) throws SQLException {
            final LimitDao dao = dialect("H2");
            final String predicate = "id > 0 " + operator + " SELECT id FROM pending ORDER BY id LIMIT 4";

            assertEquals(0, dao.count(Filters.expr(predicate)));

            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE " + predicate.toUpperCase(Locale.ROOT)), sql);
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void count_retainsBoundPredicateWithAndWithoutStructuredPagination(final boolean paginated) throws SQLException {
            final LimitDao dao = dialect("H2");
            final var predicate = Filters.gt("score", 30);
            final Condition condition = paginated ? Criteria.builder().where(predicate).orderBy("id").limit(5).build() : Filters.where(predicate);
            assertEquals(0, dao.count(condition));

            final String sql = preparedSql();
            assertTrue(sql.endsWith("WHERE SCORE > ?"), sql);
            verify(statement).setInt(1, 30);
        }

        static Stream<Arguments> countConditions() {
            final var predicate = Filters.expr("id > 0 ORDER BY id DESC LIMIT 2");
            final var orderOnly = Filters.expr("ORDER // hidden\n BY id");
            return Stream.of(Arguments.of(Filters.limit(2), ""), Arguments.of(Filters.orderBy("id"), ""), Arguments.of(predicate, " WHERE ID > 0"),
                    Arguments.of(Filters.where(predicate), " WHERE ID > 0"), Arguments.of(Criteria.builder().where(predicate).build(), " WHERE ID > 0"),
                    Arguments.of(orderOnly, ""), Arguments.of(Filters.where(orderOnly), ""), Arguments.of(Criteria.builder().where(orderOnly).build(), ""),
                    Arguments.of(Filters.expr("ORDER /* outer /* inner */ */ BY id"), ""), Arguments.of(Filters.expr("score > 20"), " WHERE SCORE > 20"),
                    Arguments.of(Filters.where(Filters.expr("id > 0")), " WHERE ID > 0"),
                    Arguments.of(Criteria.builder().where("id > 0").build(), " WHERE ID > 0"),
                    Arguments.of(Criteria.builder().where("id > 0").orderBy("id").build(), " WHERE ID > 0"),
                    Arguments.of(Criteria.builder().where("id > 0").orderBy("id").limit(2).build(), " WHERE ID > 0"),
                    Arguments.of(Criteria.builder().where("id > 0").groupBy("id").having("id < 3").orderBy("id").limit(2).build(),
                            " WHERE ID > 0 GROUP BY ID HAVING ID < 3 ORDER BY ID LIMIT 2"),
                    Arguments.of(Filters.expr("id IN (SELECT id FROM other ORDER BY id LIMIT 3) ORDER BY score"),
                            " WHERE ID IN (SELECT ID FROM OTHER ORDER BY ID LIMIT 3)"),
                    Arguments.of(Filters.expr("id > 0 GROUP BY id ORDER BY id LIMIT 2"), " WHERE ID > 0 GROUP BY ID ORDER BY ID LIMIT 2"));
        }

        private LimitDao dialect(final String product) throws SQLException {
            final var dialect = SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "16")).build();
            return JdbcUtil.createDao(LimitDao.class, source, dialect);
        }

        private String preparedSql() throws SQLException {
            final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
            verify(connection).prepareStatement(sql.capture());
            return sql.getValue().strip().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
        }
    }

    // ---- Wrapped limit & dialect comment/literal integration tests ----

    @Table("wrapped_limit_row")
    @lombok.Data
    public static class WrappedLimitRow {
        @Id
        private Long id;
    }

    @DaoConfig(addLimitForSingleQuery = true)
    interface WrappedLimitDao extends ReadOnlyDao<WrappedLimitRow, WrappedLimitDao> {
    }

    @Nested
    @Tag("integration")
    class WrappedLimitTests {
        private Condition wrapped(final String literal, final boolean useCriteria) {
            return useCriteria ? Criteria.builder().where(Filters.expr(literal)).build() : Filters.where(Filters.expr(literal));
        }

        private List<Long> firstPage(final WrappedLimitDao dao, final Condition condition) {
            try (com.landawn.abacus.util.stream.Stream<Dataset> pages = dao.paginate(condition, 2, (query, previous) -> {
            })) {
                return pages.first().get().getColumn("id");
            }
        }

        private void createRows(final Statement stmt) throws SQLException {
            stmt.execute("CREATE TABLE wrapped_limit_row (id BIGINT PRIMARY KEY)");
            stmt.executeUpdate("INSERT INTO wrapped_limit_row VALUES (1), (2), (3)");
        }

        private org.hsqldb.jdbc.JDBCDataSource newHsqlSource(final String name) {
            final var hsqlSource = new org.hsqldb.jdbc.JDBCDataSource();
            hsqlSource.setUrl("jdbc:hsqldb:mem:" + name + "_" + UUID.randomUUID() + ";shutdown=true");
            hsqlSource.setUser("sa");
            hsqlSource.setPassword("");
            return hsqlSource;
        }

        @Test
        void sqlServerRejectsOrderingThatCannotBeRenderedWithFetch() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MSSQLServer");
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, ds,
                        SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("Microsoft SQL Server", "16")).build());
                assertEquals(2, firstPage(dao, Filters.expr("id > 0 ORDER BY id")).size());
                assertThrows(IllegalArgumentException.class, () -> firstPage(dao, Filters.groupBy(Filters.expr("id ORDER BY id"))));
                assertThrows(IllegalArgumentException.class, () -> firstPage(dao, Criteria.builder().groupBy("id").having("COUNT(*) > 0 ORDER BY id").build()));
            }
        }

        @Test
        void promotesAnOrderOnlyWhereWithoutLosingOtherCriteria() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, ds);
                final Criteria ordered = Criteria.builder().where(Filters.expr("ORDER // hidden\n BY id DESC")).build();
                assertEquals(List.of(3L, 2L), firstPage(dao, ordered));

                final Criteria grouped = ordered.toBuilder().groupBy("id").having("id < 3").limit(1).build();
                assertEquals(2L, dao.findOnlyOne(grouped).get().getId());
            }
        }

        @Test
        void limitsPrecedeALockingClauseInTheLiteral() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, ds);
                // H2, like MySQL, rejects a LIMIT after FOR UPDATE.
                assertEquals(3L, dao.findFirst(Filters.expr("id > 0 ORDER BY id DESC FOR UPDATE")).get().getId());
                assertEquals(3L, dao.findFirst(Filters.expr("ORDER BY id DESC FOR UPDATE")).get().getId());
                assertEquals(2L, dao.findOnlyOne(wrapped("id = 2 for update", true)).get().getId());
                assertThrows(com.landawn.abacus.exception.DuplicateResultException.class, () -> dao.findOnlyOne(wrapped("id > 0 FOR UPDATE", false)));
                assertEquals(List.of(1L, 2L), firstPage(dao, Filters.expr("id > 0 ORDER BY id FOR UPDATE")));
            }
        }

        @Test
        void backslashDoesNotEscapeMySqlIdentifierDelimiter() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_UPPER=FALSE");
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                stmt.execute("ALTER TABLE wrapped_limit_row ADD `col\\` INT DEFAULT 1");
                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, ds,
                        SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("MySQL", "8")).build());
                assertEquals(1, firstPage(dao, Filters.expr("`col\\` = 1 ORDER BY id LIMIT 1")).size());
            }
        }

        @Test
        void hsqldbBackslashesCannotConsumeTheNextLiteralOrBinding() throws SQLException {
            final var hsqlSource = newHsqlSource("quoted_strings");
            try (Connection conn = hsqlSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final SqlDialect dialect = SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build();
                final Condition second = Filters.eq("id", 2L);
                for (final WrappedLimitDao dao : List.of(JdbcUtil.createDao(WrappedLimitDao.class, hsqlSource),
                        JdbcUtil.createDao(WrappedLimitDao.class, hsqlSource, dialect))) {
                    for (final String literal : List.of("'path\\'", "N'\\'", "n'\\' 'a   b'", "'a' 'b\\'", "'\\005C\\'", "'\\\\\\'", "'a\\'' -- :id ?'",
                            "'a\\'' /* note */  :x'", "U&'\\005C' UESCAPE '\\'", "U&'a\\' UESCAPE '!'", "U&'\\' '!0041' UESCAPE '!'", "'a'\u00A0'b\\'",
                            "'a'\u180E'b\\'", "'a'\u0085'b\\'", "CASE WHEN id=2 THEN'abc\\' ELSE 'no' END", "CASE WHEN id=1 THEN 'no' ELSE'abc\\' END",
                            "_UTF16'path\\'", "_UTF8 'path\\'", "_SQL_TEXT 'a' 'b\\'", "_PUBLIC.X'\\'' :id ?'", "LOWER(_UTF8'PATH\\')")) {
                        final String expected;
                        try (var rs = stmt.executeQuery("SELECT " + literal + " FROM wrapped_limit_row WHERE id = 2")) {
                            assertTrue(rs.next());
                            expected = rs.getString(1) + "|a   b|2";
                        }
                        final List<String> cols = List.of(literal + " AS label", "'a   b' AS note", "id");
                        final Jdbc.RowMapper<String> mapper = row -> row.getString(1) + "|" + row.getString(2) + "|" + row.getLong(3);
                        try (var named = dao.prepareNamedQuery(cols, second);
                             var streamRows = dao.stream(cols, second, mapper)) {
                            assertEquals(List.of(expected), named.list(mapper), literal);
                            assertEquals(List.of(expected), streamRows.toList(), literal);
                            assertEquals(List.of(expected), dao.list(cols, second, mapper), literal);
                        }
                    }
                }
            }
        }

        @Test
        void hsqldbDoesNotJoinStringsAcrossControlSeparators() throws SQLException {
            final var hsqlSource = newHsqlSource("control_separators");
            try (Connection conn = hsqlSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, hsqlSource);
                for (char separator = 0x1C; separator <= 0x1F; separator++) {
                    final String text = "'a'" + separator + "'b\\' = 'ab\\'";
                    assertThrows(SQLException.class, () -> stmt.executeQuery("SELECT id FROM wrapped_limit_row WHERE " + text));
                    assertThrows(SQLException.class, () -> dao.count(Filters.expr(text)));
                }
            }
        }

        @Test
        void hsqldbInvalidTokensAfterARewrittenLiteralDoNotDisappear() throws SQLException {
            final var hsqlSource = newHsqlSource("literal_suffix");
            try (Connection conn = hsqlSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, hsqlSource);
                final String prefix = "id = 2 AND 'a\\' = 'a\\' AND ";
                for (final String suffix : List.of("_UTF8", "_PUBLIC.X = 2")) {
                    assertThrows(SQLException.class, () -> stmt.executeQuery("SELECT id FROM wrapped_limit_row WHERE " + prefix + suffix));
                    assertThrows(SQLException.class, () -> dao.count(Filters.expr(prefix + suffix)));
                }
                for (final String suffix : List.of("'unfinished", "_UTF8 'unfinished", "'start' 'unfinished")) {
                    final var predicate = Filters.expr(prefix + suffix);
                    assertThrows(IllegalArgumentException.class, () -> dao.count(predicate));
                    assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(predicate));
                }
                assertEquals(1, dao.count(Filters.expr(prefix + "_UTF8 'x' = 'x'")));
            }
        }

        @Test
        void hsqldbLongLiteralsKeepTheirGeneratedColumnLabels() throws SQLException {
            final var hsqlSource = newHsqlSource("literal_labels");
            try (Connection conn = hsqlSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final String expected = "MiXeD" + "x".repeat(512) + "o'Neil\\";
                final String text = "'" + expected.replace("'", "''") + "'";
                for (final NamingPolicy policy : List.of(NamingPolicy.SNAKE_CASE, NamingPolicy.SCREAMING_SNAKE_CASE, NamingPolicy.NO_CHANGE)) {
                    final var settings = SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).namingPolicy(policy).build();
                    final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, hsqlSource, settings);
                    for (final String expression : List.of(text, "N" + text, text + " AS LABEL", text + " UESCAPED", "N" + text + " mixedAlias")) {
                        final String label;
                        try (var direct = stmt.executeQuery("SELECT " + expression + " FROM wrapped_limit_row WHERE id = 2")) {
                            label = direct.getMetaData().getColumnLabel(1);
                        }
                        try (var named = dao.prepareNamedQuery(List.of(expression), Filters.eq("id", 2L))) {
                            assertEquals(List.of(label + ":" + expected), named.list(row -> row.getMetaData().getColumnLabel(1) + ":" + row.getString(1)),
                                    policy.name());
                        }
                    }
                }
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "HSQLDB", "H2", "H2;DATABASE_TO_UPPER=FALSE;CASE_INSENSITIVE_IDENTIFIERS=TRUE" })
        void unicodeEscapesAndImplicitAliasesKeepTheDriversColumnLabels(final String db) throws SQLException {
            final List<String> expressions = new ArrayList<>(List.of("'path\\' ŰÉg", "'a\\' öß", "'a\\' Űű$", "N'path\\' mixedAlias", " 'a' 'b\\' UESCAPED",
                    "'dir.name\\' simpleLabel", "'dir.name\\' AS item_label", "N'path\\' A\u017fc", "N'path\\' DE\u017fC", "U&'path\\' UESCAPE '!'",
                    "u&'path\\' uescape '!'", "U&'a\\' '!0041' UESCAPE '!' MixedAlias", "u&'path\\' UESCAPE '!' \"Quoted alias\"",
                    "U&'path\\005C' UESCAPE '\\' someName   ", "u&'path\\005C' UESCAPE '\\' AS explicitName"));
            final DataSource ds;
            if (db.equals("HSQLDB")) {
                ds = newHsqlSource("unicode_labels");
                expressions.add("N'path\\' ŰÉg\u00a0");
                expressions.add("_UTF8 'path\\' ŰÉg");
                expressions.add("_PUBLIC.N'path\\' mixedAlias");
                expressions.add("_PUBLIC.X'path\\' AS item_label");
                expressions.add("N'X\\' AS \u0085MyName");
                expressions.add("U&'X\\' UESCAPE '!' \u0085as\u0085MixedAlias");
                expressions.add("N'X\\'\u180eAs\u180eMixedName\u0085");
                expressions.add("u&'X\\005C' UESCAPE '\\' uescape");
                expressions.add("U&'X\\' UESCAPE '!' UESCAPE");
            } else {
                final JdbcDataSource h2 = new JdbcDataSource();
                h2.setURL("jdbc:h2:mem:unicode_labels_" + UUID.randomUUID() + db.substring(2));
                ds = h2;
                expressions.add("N'X\\' Cafe\u0301");
                expressions.add("N'X\\'\u00a0MyName");
                expressions.add("N'X\\'\u00a0As\u00a0mixedLabel\u2007");
                expressions.add("U&'X\\'\u2007UESCAPE\u202f'!' OtherLabel");
                expressions.add("U&'X\\' UESCAPE '!' \u2007as\u202fMixedAlias");
            }
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final Condition second = Filters.eq("id", 2L);
                final Jdbc.RowMapper<String> mapper = row -> row.getMetaData().getColumnLabel(1) + ":" + row.getString(1);
                for (final NamingPolicy policy : List.of(NamingPolicy.SNAKE_CASE, NamingPolicy.SCREAMING_SNAKE_CASE, NamingPolicy.NO_CHANGE)) {
                    final var settings = SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).namingPolicy(policy).build();
                    final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, ds, settings);
                    for (final String expression : expressions) {
                        final String expected;
                        try (var direct = stmt.executeQuery("SELECT " + expression + " FROM wrapped_limit_row WHERE id = 2")) {
                            assertTrue(direct.next());
                            expected = direct.getMetaData().getColumnLabel(1) + ":" + direct.getString(1);
                        }
                        try (var named = dao.prepareNamedQuery(List.of(expression), second)) {
                            assertEquals(List.of(expected), named.list(mapper), policy + " " + expression);
                        }
                        assertEquals(List.of(expected), dao.list(List.of(expression), second, mapper), policy + " " + expression);
                    }
                }
            }
        }

        @Test
        void hsqldbAdjacentStringsAndCommentsCannotChangeTheNamedPredicate() throws SQLException {
            final var hsqlSource = newHsqlSource("literal_predicate");
            try (Connection conn = hsqlSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final SqlDialect dialect = SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build();
                for (final WrappedLimitDao dao : List.of(JdbcUtil.createDao(WrappedLimitDao.class, hsqlSource),
                        JdbcUtil.createDao(WrappedLimitDao.class, hsqlSource, dialect))) {
                    for (final String text : List.of("'p\\'' q' LIKE '%   %'", "'a\\' /* x */ ' b' LIKE '%  %'", "'a\\' -- x\n' b' LIKE '%  %'",
                            "'a\\' -- x\nignored\r' b' LIKE '%  %'", "_UTF16 /* qualifier */ 'p\\'' q' LIKE '%   %'", "_UTF8 'p\\'' q' LIKE '%   %'")) {
                        try (var direct = stmt.executeQuery("SELECT id FROM wrapped_limit_row WHERE id = 2 AND " + text)) {
                            assertFalse(direct.next(), text);
                        }
                        final var cond = Filters.and(Filters.eq("id", 2L), Filters.expr(text));
                        try (var query = dao.prepareNamedQuery(cond)) {
                            assertTrue(query.list(Long.class).isEmpty(), text);
                        }
                        assertEquals(0, dao.count(cond), text);
                    }
                }
            }
        }

        @Test
        void flatBlockCommentsCannotHideFiltersOnReadsOrWrites() throws SQLException {
            final var hsqlSource = newHsqlSource("flat_predicates");
            try (Connection conn = hsqlSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE coverage_record (id BIGINT PRIMARY KEY, name VARCHAR(10), score INT)");
                stmt.executeUpdate("INSERT INTO coverage_record VALUES (1,'one',10), (2,'two',20), (3,'three',30)");
                final var dialect = SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build();
                for (final var dao : List.of(JdbcUtil.createDao(RecordDao.class, hsqlSource), JdbcUtil.createDao(RecordDao.class, hsqlSource, dialect))) {
                    for (final String comment : List.of("/* first /* second */", "/* path /x/*/", "/* a /* b /* c */")) {
                        final String predicate = "id > 0 " + comment + " AND id = 2";
                        try (var rs = stmt.executeQuery("SELECT id FROM coverage_record WHERE " + predicate)) {
                            assertTrue(rs.next(), comment);
                            assertEquals(2L, rs.getLong(1), comment);
                            assertFalse(rs.next(), comment);
                        }
                        final Condition filter = Filters.expr(predicate);
                        try (var named = dao.prepareNamedQuery(filter)) {
                            assertEquals(List.of(2L), named.list(row -> row.getLong("id")), comment);
                        }
                        assertEquals(1, dao.count(filter), comment);
                        assertEquals(1, dao.update("score", Filters.expr("score + 1"), filter), comment);
                        assertEquals(0, dao.delete(Filters.expr(predicate + " AND id <> 2")), comment);
                    }
                }
                try (var rs = stmt.executeQuery("SELECT score FROM coverage_record ORDER BY id")) {
                    for (final int score : List.of(10, 26, 30)) {
                        assertTrue(rs.next());
                        assertEquals(score, rs.getInt(1));
                    }
                    assertFalse(rs.next());
                }
            }
        }

        @Test
        void flatBlockCommentEndsBeforeTheSecondPredicate() throws SQLException {
            final var hsqlSource = newHsqlSource("flat_comments");

            try (Connection conn = hsqlSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final SqlDialect dialect = SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build();
                final String literal = "id > 0 /* path /x/* */ AND id=2 -- */\n ORDER BY id";
                for (final WrappedLimitDao dao : List.of(JdbcUtil.createDao(WrappedLimitDao.class, hsqlSource),
                        JdbcUtil.createDao(WrappedLimitDao.class, hsqlSource, dialect))) {
                    for (final Condition cond : List.of(Filters.expr(literal), wrapped(literal, false), wrapped(literal, true))) {
                        assertAll(() -> assertEquals(1, dao.count(cond)), () -> assertEquals(2L, dao.findFirst(cond).get().getId()),
                                () -> assertEquals(List.of(2L), firstPage(dao, cond)));
                    }
                }
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void hsqldbLineCommentsEndAtTheNextCarriageReturnWhenPresent(final boolean configured) throws SQLException {
            final var hsqlSource = newHsqlSource("mixed_comments");

            try (Connection conn = hsqlSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = configured
                        ? JdbcUtil.createDao(WrappedLimitDao.class, hsqlSource, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(WrappedLimitDao.class, hsqlSource);
                final String predicate = "id > 0 -- note\n ORDER BY id\r\n AND id = 2";
                assertThrows(IllegalArgumentException.class, () -> firstPage(dao, Filters.expr(predicate)));
                for (final Condition cond : List.of(Filters.expr(predicate), wrapped(predicate, false), wrapped(predicate, true))) {
                    assertAll(() -> assertEquals(1, dao.count(cond)), () -> assertEquals(2L, dao.findFirst(cond).get().getId()),
                            () -> assertEquals(2L, dao.list(cond).get(0).getId()));
                }
                final Condition ordered = Filters.expr("id > 0 -- note\n ) ' LIMIT 1\r\n AND id > 1 ORDER BY id DESC");
                assertAll(() -> assertEquals(2, dao.count(ordered)), () -> assertEquals(3L, dao.findFirst(ordered).get().getId()),
                        () -> assertEquals(List.of(3L, 2L), firstPage(dao, ordered)));
                assertEquals(0, dao.count(Filters.expr("'-- a\nX\r\n' = '-- a\nY\r\n' AND id = 2")));
                assertEquals(1, dao.count(Filters.expr("id > 0 -- note\n AND id = 1")));
            }
        }

        @Test
        void h2ResumesAtALineFeedEvenWithALaterCarriageReturn() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:mixed_comments_" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, ds);
                final Condition cond = Filters.expr("id > 0 -- note\n AND id = 2\r\n ORDER BY id");
                assertAll(() -> assertEquals(1, dao.count(cond)), () -> assertEquals(List.of(2L), firstPage(dao, cond)),
                        () -> assertEquals(2L, dao.list(cond).get(0).getId()));
            }
        }

        @Test
        void malformedSqlCannotEraseTheRestOfAnUpdateOrDelete() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:malformed_comments_" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE coverage_record (id BIGINT PRIMARY KEY, name VARCHAR(10), score INT)");
                stmt.executeUpdate("INSERT INTO coverage_record VALUES (1,'one',10), (2,'two',20), (3,'three',30)");
                final var dao = JdbcUtil.createDao(RecordDao.class, ds);
                final var misses = Filters.expr("id = 200");
                for (final String suffix : List.of("(4", "'3", "#{x", "12)", "$$value", "ARRAY[1")) {
                    final var value = Filters.expr("score + 7 // note\n + " + suffix);
                    final var predicate = Filters.expr("id > 0 // note\n AND id = " + suffix);
                    assertAll(suffix, () -> assertThrows(IllegalArgumentException.class, () -> dao.update("score", value, misses)),
                            () -> assertThrows(IllegalArgumentException.class, () -> dao.update("score", 700, predicate)),
                            () -> assertThrows(IllegalArgumentException.class, () -> dao.delete(predicate)),
                            () -> assertEquals(List.of(10, 20, 30), dao.list(Filters.expr("id > 0 ORDER BY id"), rs -> rs.getInt("score"))));
                }
                assertEquals(0, dao.update("score", Filters.expr("score + 7 // note\n + (4)"), misses));
                assertEquals(0, dao.delete(Filters.expr("id > 0 // note\n AND id = 200")));
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void usingColumnsRespectTheSameCommentRulesAsJoinSources(final boolean configured) throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:using_columns_" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                stmt.execute("ALTER TABLE wrapped_limit_row ADD \"key//part\" INT DEFAULT 5");
                stmt.execute("CREATE TABLE matches (id BIGINT, \"key//part\" INT, score INT)");
                stmt.executeUpdate("INSERT INTO matches VALUES (1, 4, 10), (2, 5, 20), (3, 5, 30)");
                final WrappedLimitDao dao = configured
                        ? JdbcUtil.createDao(WrappedLimitDao.class, ds, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(WrappedLimitDao.class, ds);
                final var join = Filters.join("matches", Filters.using("id", "\"key//part\""));
                final var valid = Criteria.builder().add(join).where(Filters.lt("score", 30)).build();
                assertEquals(1, dao.count(valid));
                assertEquals(List.of(20), dao.list(List.of("score"), valid, row -> row.getInt(1)));

                final java.util.function.Supplier<Criteria> invalid = () -> Criteria.builder()
                        .add(Filters.join("matches", Filters.using("id", "\"key//part\" // note\n")))
                        .where(Filters.lt("score", 30))
                        .build();
                assertAll(() -> assertThrows(IllegalArgumentException.class, () -> dao.count(invalid.get())),
                        () -> assertThrows(IllegalArgumentException.class, () -> dao.list(List.of("score"), invalid.get(), row -> row.getInt(1))),
                        () -> assertThrows(IllegalArgumentException.class, () -> dao.stream(List.of("score"), invalid.get(), row -> row.getInt(1)).toList()));
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void projectionAndJoinSourceCommentsCannotHideAPredicate(final boolean configured) throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:projection_comments_" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = configured
                        ? JdbcUtil.createDao(WrappedLimitDao.class, ds, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(WrappedLimitDao.class, ds);
                final var misses = Filters.expr("id = 200");
                final String table = "wrapped_limit_row r // note";
                final var joined = Criteria.builder().add(Filters.join(table, Filters.on("r.id", "wrapped_limit_row.id"))).where("r.id = 200").build();
                final var cross = Criteria.builder().add(Filters.crossJoin(table)).where("r.id = 200").build();
                assertAll(() -> assertThrows(IllegalArgumentException.class, () -> dao.queryForInt("1 // note", misses)),
                        () -> assertThrows(IllegalArgumentException.class, () -> dao.list(List.of("1 // note", "id"), misses, rs -> rs.getInt(1))),
                        () -> assertThrows(IllegalArgumentException.class, () -> dao.list(List.of("1"), joined, rs -> rs.getInt(1))),
                        () -> assertThrows(IllegalArgumentException.class, () -> dao.list(List.of("1"), cross, rs -> rs.getInt(1))));
                assertEquals(List.of("//"), dao.list(List.of("'//'"), Filters.eq("id", 2L), rs -> rs.getString(1)));
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void h2OnlyJoinsStringsAcrossSeparatorsTheDriverAccepts(final boolean configured) throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:literal_separator_" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE coverage_record (id BIGINT PRIMARY KEY, name VARCHAR(10), score INT)");
                stmt.executeUpdate("INSERT INTO coverage_record VALUES (1,'one',10), (2,'two',20)");
                final var dao = configured ? JdbcUtil.createDao(RecordDao.class, ds, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(RecordDao.class, ds);

                for (final String gap : List.of("\u00a0", "\u2007", "\u202f", "/* note */\u00a0 ", "-- note\n", "--note\r\n", "/* note */ -- note\n")) {
                    for (final String predicate : List.of("'a'" + gap + "'b' = 'ab'", "N'a\\'" + gap + "'b' = 'a\\b'", "'a'" + gap + "'b\\' = 'ab\\'")) {
                        final String sql = "id = 2 AND " + predicate;
                        assertThrows(SQLException.class, () -> stmt.executeQuery("SELECT id FROM coverage_record WHERE " + sql), sql);
                        final var filter = Filters.expr(sql);
                        assertAll(sql, () -> assertThrows(IllegalArgumentException.class, () -> dao.count(filter)),
                                () -> assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(filter)),
                                () -> assertThrows(IllegalArgumentException.class, () -> dao.update("score", 700, filter)),
                                () -> assertThrows(IllegalArgumentException.class, () -> dao.delete(filter)));
                    }
                }
                assertEquals(List.of(10, 20), dao.list(Filters.expr("id > 0 ORDER BY id"), row -> row.getInt("score")));

                for (final String literal : List.of("U&'a\\005C' UESCAPE\u0001'\\'", "U&'a\\' UESCAPE\u0001'!'", "U&'a\\005C' UE\u017fCAPE '\\'")) {
                    final String sql = literal + " = 'a\\' AND id = 2";
                    assertThrows(SQLException.class, () -> stmt.executeQuery("SELECT id FROM coverage_record WHERE " + sql), sql);
                    assertThrows(SQLException.class, () -> dao.count(Filters.expr(sql)), sql);
                    assertThrows(SQLException.class, () -> dao.update("score", 700, Filters.expr(sql)), sql);
                }
                assertEquals(List.of(10, 20), dao.list(Filters.expr("id > 0 ORDER BY id"), row -> row.getInt("score")));

                for (final String gap : List.of("\u00a0", "\u2007", "\u202f", "-- note\n", "/* gap */\u00a0")) {
                    final String sql = "U&'a\\005C'" + gap + "UESCAPE" + gap + "'\\' = 'a\\' AND id = 2";
                    try (var direct = stmt.executeQuery("SELECT id FROM coverage_record WHERE " + sql)) {
                        assertTrue(direct.next(), sql);
                        assertEquals(2L, direct.getLong(1));
                    }
                    assertEquals(1, dao.count(Filters.expr(sql)), sql);
                }
                for (final String gap : List.of(" ", "\t", "// note\n", "/* -- note */", " /*\u00a0*/ // note\n ")) {
                    assertEquals(1, dao.count(Filters.expr("id = 2 AND 'a\\'" + gap + "'b' = 'a\\b'")), gap);
                }
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void h2EscapedProjectionsLeaveNamedBindingsVisible(final boolean configured) throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:projection_literal_" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = configured
                        ? JdbcUtil.createDao(WrappedLimitDao.class, ds, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(WrappedLimitDao.class, ds);
                final var cols = List.of("E'path\\' AS note", "ID");
                final var second = Filters.eq("id", 2L);
                final Jdbc.RowMapper<String> mapper = row -> row.getString(1) + row.getLong(2);
                try (var named = dao.prepareNamedQuery(cols, second);
                     var streamRows = dao.stream(cols, second, mapper)) {
                    assertEquals(List.of("path\\2"), named.list(mapper));
                    assertEquals(List.of("path\\2"), streamRows.toList());
                    assertEquals(List.of("path\\2"), dao.list(cols, second, mapper));
                }
                assertEquals("E'path\\' AS note", cols.get(0));
            }
        }

        @Test
        void h2SlashCommentsLeaveTheNextPredicateAndPageSizeVisible() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:slash_comments_" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, ds);
                final Condition cond = Filters.expr("id > 0 // LIMIT 1\n AND id > 1 ORDER BY id DESC");
                assertAll(() -> assertEquals(2, dao.count(cond)), () -> assertEquals(3L, dao.findFirst(cond).get().getId()),
                        () -> assertEquals(List.of(3L, 2L), firstPage(dao, cond)),
                        () -> assertEquals(List.of(1L, 2L), firstPage(dao, Filters.expr("id > 0 ORDER BY id // end"))),
                        () -> assertEquals(List.of(1L), firstPage(dao, Filters.expr("id > 0 ORDER BY id // note\n LIMIT 1"))),
                        () -> assertThrows(IllegalArgumentException.class, () -> firstPage(dao, Filters.expr("id > 0 // ORDER BY id"))));
            }
        }

        @Test
        void groupedCountRespectsTheWholeLiteralPredicate() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:grouped_comments_" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, ds);
                final Criteria grouped = Criteria.builder().where(Filters.expr("id > 0 // note\n AND id = 99")).groupBy("id").build();
                assertEquals(0, dao.count(grouped));

                final Criteria oneGroup = grouped.toBuilder().where(Filters.expr("id > 0 /* a /* b */ AND id=2 */")).orderBy("id").limit(1).build();
                assertEquals(1, dao.count(oneGroup));

                final Criteria byParity = Criteria.builder()
                        .where(Filters.and(Filters.expr("id > 0 // note\n AND id < 4")))
                        .groupBy(Filters.expr("MOD(id, 2)"))
                        .orderBy(Filters.expr("MOD(id, 2) DESC"))
                        .build();
                assertEquals(2, dao.count(byParity));
                assertEquals(1, dao.count(byParity.toBuilder().limit(1, 1).build()));
                assertEquals(0, dao.count(byParity.toBuilder().limit(1, 2).build()));
            }
        }

        @Test
        void singleChildJunctionsKeepTheirOuterLimitAndDropItForCounts() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:junction_comments_" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, ds);
                final Condition literal = Filters.expr("id > 0 --note\n ORDER BY id LIMIT 1 OFFSET 1");
                assertAll(() -> assertEquals(3, dao.count(literal)), () -> assertEquals(3, dao.count(Filters.and(literal))),
                        () -> assertEquals(3, dao.count(Filters.where(Filters.or(literal)))),
                        () -> assertEquals(2L, dao.findOnlyOne(Filters.and(Filters.or(literal))).get().getId()),
                        () -> assertEquals(List.of(2L), firstPage(dao, Criteria.builder().where(Filters.and(literal)).build())));

                final Condition bound = Filters.and(Filters.gt("id", 0L), Filters.expr("id > 0 // ignored\n AND id >= 2"));
                assertEquals(List.of(2L, 3L), firstPage(dao, Criteria.builder().where(bound).orderBy("id").build()));
                assertEquals(2L, dao.findFirst(bound).get().getId());
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "'path\\'", "E'path\\'", "E'a\\''b'", "$$ -- ( $$", "\u00a0$$ -- ( $$", "\u3000$$ LIMIT 1 $$" })
        void countsUseTheDatabaseQuoteRulesWhenDialectScansDisagree(final String literal) throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:count_quotes_" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, ds);
                final Condition condition = Filters.expr("id > 0 AND " + literal + " IS NOT NULL AND id >= 2 ORDER BY id LIMIT 1 OFFSET 1");
                assertEquals(2, dao.count(condition));
                assertEquals(3L, dao.findOnlyOne(condition).get().getId());
                assertEquals(List.of(3L), firstPage(dao, condition));
            }
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 2, 3, 4 })
        void h2EscapeStringLeavesTheFollowingLiteralAndLimitIntact(final int backslashes) throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:escaped_quotes_" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, ds);
                final String expression = "LENGTH(E'path" + "\\".repeat(backslashes) + "' || '/* x */')";
                final String predicate = expression + " = " + (11 + (backslashes + 1) / 2) + " AND id >= 2";
                final Condition condition = Filters.expr(predicate + " ORDER BY id DESC LIMIT 1");
                assertEquals(2, dao.count(condition));
                assertEquals(List.of(3L), firstPage(dao, condition));
                assertEquals(3L, dao.findOnlyOne(condition).get().getId());
            }
        }

        @Test
        void nestedCommentStillHidesPredicatesAndHashCharactersOnH2() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:nested_comments_" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, ds);
                final Condition cond = Filters.expr("id > 0 /* # /* inner */ AND id=1 */ AND id=2 ORDER BY id");
                assertAll(() -> assertEquals(1, dao.count(cond)), () -> assertEquals(2L, dao.findFirst(cond).get().getId()),
                        () -> assertEquals(List.of(2L), firstPage(dao, cond)));
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "LIMIT CAST(1 AS INTEGER)", "LIMIT ABS(1)", "LIMIT /* count */ ABS /* arg */ (1)", "OFFSET ABS(1) ROWS",
                "LIMIT CASE WHEN 1 = 1 THEN 1 ELSE 2 END" })
        void preservesExpressionRowCounts(final String clause) throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:expression_limit_" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, ds);
                final String literal = "id >= 2 ORDER BY id " + clause;
                final long expected = clause.startsWith("OFFSET") ? 3L : 2L;
                for (final Condition cond : List.of(Filters.expr(literal), wrapped(literal, false), wrapped(literal, true))) {
                    assertAll(() -> assertEquals(expected, dao.findOnlyOne(cond).get().getId()), () -> assertEquals(List.of(expected), firstPage(dao, cond)));
                }
                assertEquals(2, dao.count(Filters.expr("id >= 2 " + clause)));
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "ARRAY[ARRAY[1]]", "ARRAY[']']", "ARRAY[ARRAY['] LIMIT 9']][1][1]" })
        void readsOuterClausesAfterArrays(final String array) throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:array_limit_" + UUID.randomUUID());
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);
                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, ds);
                final String ordered = array + " IS NOT NULL ORDER BY id";
                final Condition limited = Filters.expr(ordered + " LIMIT 1");
                assertAll(() -> assertEquals(1L, dao.findOnlyOne(limited).get().getId()), () -> assertEquals(List.of(1L), firstPage(dao, limited)),
                        () -> assertEquals(List.of(1L, 2L), firstPage(dao, Filters.expr(ordered))), () -> assertEquals(3, dao.count(limited)));
            }
        }

        @ParameterizedTest(name = "criteria={0}")
        @ValueSource(booleans = { false, true })
        void preservesAnOuterLiteralLimitButStillLimitsQueriesWithASubquery(final boolean useCriteria) throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:wrapped_limit_" + UUID.randomUUID());

            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createRows(stmt);

                final WrappedLimitDao dao = JdbcUtil.createDao(WrappedLimitDao.class, ds);
                final Condition outer = wrapped("id > 0 ORDER BY id DESC LIMIT 1 OFFSET 1", useCriteria);
                final Condition nested = wrapped("id IN (SELECT id FROM wrapped_limit_row ORDER BY id LIMIT 3) ORDER BY id DESC", useCriteria);

                assertAll(() -> assertTrue(dao.exists(outer)), () -> assertEquals(2L, dao.findOnlyOne(outer).get().getId()),
                        () -> assertEquals(List.of(2L), firstPage(dao, outer)), () -> assertEquals(List.of(3L, 2L), firstPage(dao, nested)));
            }
        }
    }

    // ---- BindList snapshot, generic intermediate binding, batch single-param, trailing semicolon, and row-clause scanning ----

    @Table("ab_bind_item")
    public static class BindItem {
        @Id
        private Long id;
        private String name;
        private String code;
        private String label;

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

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    interface MutatingBindListDao extends com.landawn.abacus.jdbc.dao.Dao<BindItem, MutatingBindListDao> {
        @Query("SELECT id FROM ab_bind_item WHERE id IN ({ids}) AND label = {tag}")
        List<Long> findByIdsAndTag(@BindList("ids") List<Long> ids, @SqlFragment("tag") Object tag) throws SQLException;
    }

    public interface BaseGenericCustomDao<T, ID> {
        @Query("SELECT id, name FROM ab_bind_item WHERE id = :targetId")
        T findCustomEntity(@Bind("targetId") ID id);

        @Query("SELECT id, name FROM ab_bind_item ORDER BY id ;   \n ")
        List<T> listCustomEntities();

        @Query("SELECT id, name FROM ab_bind_item WHERE id = :id")
        com.landawn.abacus.util.u.Optional<T> findOptionalEntity(@Bind("id") ID id);

        @Query("SELECT id FROM ab_bind_item WHERE name = :lookupName")
        ID findIdByUserName(@Bind("lookupName") String name);

        @Query(value = "SELECT id FROM ab_bind_item WHERE :now IS NOT NULL AND name = :singleName AND name = :singleName", collectionAsSingleParameter = true, injectCurrentTimeParameters = true)
        ID findIdByRepeatedSingleNamedParam(String name);
    }

    public interface GenericBindItemDao
            extends com.landawn.abacus.jdbc.dao.UncheckedCrudDao<BindItem, Long, GenericBindItemDao>, BaseGenericCustomDao<BindItem, Long> {
    }

    public interface GenericParamBase<T, P, K> {
        @Query("INSERT INTO ab_bind_item (id, name) VALUES (:id, :name)")
        void insertOne(T entity);

        @Query("SELECT name FROM ab_bind_item WHERE id = :id")
        String findNameByKey(K key);

        @Query("SELECT name FROM ab_bind_item WHERE id = :id AND name = :name")
        String findNameByParams(P params);
    }

    public interface GenericParamBindingDao extends com.landawn.abacus.jdbc.dao.UncheckedCrudDao<BindItem, Long, GenericParamBindingDao>,
            GenericParamBase<BindItem, Map<String, Object>, com.landawn.abacus.util.EntityId> {
    }

    public interface BatchSingleParamDao extends com.landawn.abacus.jdbc.dao.UncheckedCrudDao<BindItem, Long, BatchSingleParamDao> {
        @Query(value = "INSERT INTO ab_batch_log (created, name) VALUES (:now, :name)", batch = true, collectionAsSingleParameter = true, injectCurrentTimeParameters = true)
        void insertNames(List<String> names);

        @Query(value = "INSERT INTO ab_batch_log (created, name, alias) VALUES (:sysTime, :name, :name)", batch = true, collectionAsSingleParameter = true, injectCurrentTimeParameters = true)
        void insertNamesAsAliases(List<String> names, int batchSize);

        @Query(value = "UPDATE ab_batch_log SET touched = :now, hits = hits + 1 WHERE name = :x OR alias = :x", batch = true, collectionAsSingleParameter = true, injectCurrentTimeParameters = true)
        int touch(List<String> names);

        @Query(value = "UPDATE ab_batch_log SET hits = hits + 1 WHERE name = :x OR alias = :x", batch = true, collectionAsSingleParameter = true)
        long touchLarge(List<String> names, int batchSize);

        @Query(value = "UPDATE ab_batch_log SET hits = hits + 1 WHERE name = ?", batch = true, collectionAsSingleParameter = true)
        int touchPositional(List<String> names);

        @Query(value = "UPDATE ab_batch_log SET touched = :now, hits = hits + 1 WHERE {cond}", batch = true, collectionAsSingleParameter = true, fragmentsContainNamedParameters = true, injectCurrentTimeParameters = true)
        int touchWhere(@SqlFragment("cond") String cond, List<String> names);
    }

    public interface InvalidBatchSingleTwoParamsDao extends com.landawn.abacus.jdbc.dao.UncheckedCrudDao<BindItem, Long, InvalidBatchSingleTwoParamsDao> {
        @Query(value = "INSERT INTO ab_batch_log (name, alias) VALUES (:name, :alias)", batch = true, collectionAsSingleParameter = true)
        void insertNames(List<String> names);
    }

    public interface InvalidBatchSingleNotInjectedDao extends com.landawn.abacus.jdbc.dao.UncheckedCrudDao<BindItem, Long, InvalidBatchSingleNotInjectedDao> {
        @Query(value = "INSERT INTO ab_batch_log (created, name) VALUES (:now, :name)", batch = true, collectionAsSingleParameter = true)
        void insertNames(List<String> names);
    }

    public interface SemicolonQueries {
        @Query("SELECT 1;;")
        int doubled();

        @Query(" SELECT id FROM ab_bind_item WHERE id = ? ; ")
        int single();

        @Query(id = "doubledById")
        String doubledById();

        @Query(id = "cleanById")
        String cleanById();
    }

    public interface PositionalSingleParamDao extends CrudDao<BindItem, Long, PositionalSingleParamDao> {
        @Query("UPDATE ab_param_test SET ts_col = ?")
        int updateCalendar(Calendar cal) throws SQLException;

        @Query("UPDATE ab_param_test SET bool_col = ?")
        int updateAtomicBoolean(AtomicBoolean flag) throws SQLException;

        @Query(value = "UPDATE ab_param_test SET json_col = ?", collectionAsSingleParameter = true)
        int updateBeanAsSingleParam(BindItem item) throws SQLException;

        @Query(value = "UPDATE ab_param_test SET json_col = ?", collectionAsSingleParameter = true)
        int updateMapAsSingleParam(Map<String, Object> payload) throws SQLException;
    }

    static final AtomicReference<String[]> OBSERVED_AFTER_SQLS = new AtomicReference<>();

    public static final class ArgsObservingHandler implements Jdbc.Handler<Object> {
        @Override
        public void afterInvoke(final Object result, final Object proxy, final Object[] args,
                final com.landawn.abacus.util.Tuple.Tuple3<Method, com.landawn.abacus.util.ImmutableList<Class<?>>, Class<?>> methodSignature) {
            OBSERVED_AFTER_SQLS.set((String[]) args[0]);
        }
    }

    public interface MultiSqlObservedDao extends CrudDao<BindItem, Long, MultiSqlObservedDao> {
        @Handler(impl = ArgsObservingHandler.class)
        @Query({ "SELECT 1", "SELECT 2" })
        default String joinSqls(final String... sqls) {
            return sqls[0] + "|" + sqls[1];
        }
    }

    private static String stripOneTrailingSemicolon(final String sql) {
        final String trimmed = com.landawn.abacus.util.Strings.trim(sql);
        return trimmed.endsWith(";") ? com.landawn.abacus.util.Strings.trim(trimmed.substring(0, trimmed.length() - 1)) : trimmed;
    }

    @Test
    void queryAnnotationStripsAtMostOneTrailingSemicolon() throws Exception {
        DaoImpl.QueryInfo info = DaoImpl.resolveQuery(SemicolonQueries.class.getMethod("doubled").getAnnotation(Query.class), null);
        assertEquals("SELECT 1;", info.sql);
        assertEquals("SELECT 1;", info.parsedSql.originalSql());

        info = DaoImpl.resolveQuery(SemicolonQueries.class.getMethod("single").getAnnotation(Query.class), null);
        assertEquals("SELECT id FROM ab_bind_item WHERE id = ?", info.sql);

        final com.landawn.abacus.query.SqlMapper sqlMapper = mock(com.landawn.abacus.query.SqlMapper.class);
        final com.landawn.abacus.query.ParsedSql doubled = com.landawn.abacus.query.ParsedSql.parse("SELECT name FROM ab_bind_item WHERE id = :id ;; ");
        final com.landawn.abacus.query.ParsedSql clean = com.landawn.abacus.query.ParsedSql.parse("SELECT name FROM ab_bind_item WHERE id = :id");
        when(sqlMapper.get("doubledById")).thenReturn(doubled);
        when(sqlMapper.get("cleanById")).thenReturn(clean);

        info = DaoImpl.resolveQuery(SemicolonQueries.class.getMethod("doubledById").getAnnotation(Query.class), sqlMapper);
        assertEquals(stripOneTrailingSemicolon(doubled.parameterizedSql()), info.sql);
        assertEquals("SELECT name FROM ab_bind_item WHERE id = :id ;", info.parsedSql.originalSql());
        assertEquals(List.of("id"), info.parsedSql.namedParameters());

        info = DaoImpl.resolveQuery(SemicolonQueries.class.getMethod("cleanById").getAnnotation(Query.class), sqlMapper);
        assertSame(clean, info.parsedSql);
        assertEquals(clean.parameterizedSql(), info.sql);
    }

    @Test
    void rowClauses_handlesPostgresCastMysqlDashH2SlashAndPreScannedLimit() throws Exception {
        final Method strip = DaoImpl.class.getDeclaredMethod("stripTrailingRowClauses", com.landawn.abacus.query.condition.SqlExpression.class);
        strip.setAccessible(true);

        final Class<?> rowSyntaxClass = Class.forName(DaoImpl.class.getName() + "$RowSyntax");
        final Object standardSyntax = rowSyntaxClass.getDeclaredField("STANDARD").get(null);
        final Method scan = DaoImpl.class.getDeclaredMethod("scanRowClauses", String.class, rowSyntaxClass,
                Class.forName("com.landawn.abacus.jdbc.dao.DaoBase"));
        scan.setAccessible(true);
        final Class<?> rowClausesClass = Class.forName(DaoImpl.class.getName() + "$RowClauses");
        final Method isLimited = rowClausesClass.getDeclaredMethod("limited");
        isLimited.setAccessible(true);
        final Method isOrdered = rowClausesClass.getDeclaredMethod("ordered");
        isOrdered.setAccessible(true);

        assertFalse((boolean) isLimited.invoke(scan.invoke(null, "x::offset + 1 > 0", standardSyntax, null)));
        assertFalse((boolean) isLimited.invoke(scan.invoke(null, "x::limit + 1 > 0", standardSyntax, null)));
        assertFalse((boolean) isLimited.invoke(scan.invoke(null, "x::fetch FIRST", standardSyntax, null)));

        final Object pgScanned = scan.invoke(null, "id::text = '1' ORDER BY id LIMIT 5", standardSyntax, null);
        assertTrue((boolean) isOrdered.invoke(pgScanned));
        assertTrue((boolean) isLimited.invoke(pgScanned));
        assertTrue((boolean) isLimited.invoke(scan.invoke(null, "id = :param LIMIT 5", standardSyntax, null)));

        final com.landawn.abacus.query.condition.SqlExpression pgExpr = com.landawn.abacus.query.Filters.expr("id::text = '1' ORDER BY id LIMIT 5");
        final com.landawn.abacus.query.condition.SqlExpression pgStripped = (com.landawn.abacus.query.condition.SqlExpression) strip.invoke(null, pgExpr);
        assertEquals("id::text = '1'", pgStripped.literal());

        final com.landawn.abacus.query.condition.SqlExpression mysqlAmbiguous = com.landawn.abacus.query.Filters.expr("id > 0 --comment\n ORDER BY id");
        assertEquals(mysqlAmbiguous, strip.invoke(null, mysqlAmbiguous));

        final com.landawn.abacus.query.condition.SqlExpression h2Ambiguous = com.landawn.abacus.query.Filters.expr("id > 0 // ORDER BY id");
        assertEquals(h2Ambiguous, strip.invoke(null, h2Ambiguous));

        final Constructor<?> rowClausesCtor = rowClausesClass.getDeclaredConstructor(int.class, int.class, boolean.class, int.class, int.class, String.class);
        rowClausesCtor.setAccessible(true);
        final Object preScannedLimited = rowClausesCtor.newInstance(10, 18, true, -1, 10, null);
        final Method handleLimit = DaoImpl.class.getDeclaredMethod("handleLimit", Condition.class, int.class, boolean.class, rowClausesClass);
        handleLimit.setAccessible(true);

        final com.landawn.abacus.query.condition.Criteria criteriaWithHaving = com.landawn.abacus.query.condition.Criteria.builder()
                .where(com.landawn.abacus.query.Filters.eq("code", "A"))
                .groupBy("id")
                .having("COUNT(*) > 0 ORDER BY id LIMIT 3")
                .build();
        final Condition result = (Condition) handleLimit.invoke(null, criteriaWithHaving, 10, false, preScannedLimited);
        assertEquals(criteriaWithHaving, result);
        assertNull(((com.landawn.abacus.query.condition.Criteria) result).limit());
    }

    @Nested
    @Tag("integration")
    class BindingAndParsingIntegrationTests {
        private JdbcDataSource h2;
        private Connection keeper;
        private GenericBindItemDao itemDao;

        @BeforeEach
        void setUp() throws SQLException {
            h2 = new JdbcDataSource();
            h2.setURL("jdbc:h2:mem:ab_bind_int_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            keeper = h2.getConnection();
            try (Statement st = keeper.createStatement()) {
                st.execute("CREATE TABLE ab_bind_item (id BIGINT PRIMARY KEY, name VARCHAR(64), code VARCHAR(64), label VARCHAR(64), \"order\" INT DEFAULT 0)");
                st.execute("CREATE TABLE ab_batch_log (id BIGINT AUTO_INCREMENT PRIMARY KEY, created TIMESTAMP, name VARCHAR(64), alias VARCHAR(64),"
                        + " hits INT DEFAULT 0, touched TIMESTAMP)");
                st.execute("CREATE TABLE ab_param_test (ts_col TIMESTAMP, bool_col BOOLEAN, json_col VARCHAR(512))");
            }
            itemDao = JdbcUtil.createDao(GenericBindItemDao.class, h2);
        }

        @AfterEach
        void tearDown() throws SQLException {
            if (keeper != null) {
                try (Statement st = keeper.createStatement()) {
                    st.execute("SHUTDOWN");
                } finally {
                    keeper.close();
                }
            }
        }

        @Test
        void bindListSnapshottedBeforeSqlExpansion() throws SQLException {
            try (Statement st = keeper.createStatement()) {
                st.execute("INSERT INTO ab_bind_item (id, name, label) VALUES (1, 'a', 'ok'), (2, 'b', 'ok'), (3, 'c', 'ok')");
            }

            final MutatingBindListDao dao = JdbcUtil.createDao(MutatingBindListDao.class, h2);
            final List<Long> ids = new ArrayList<>(List.of(1L, 2L));
            final Object mutatingTag = new Object() {
                @Override
                public String toString() {
                    ids.add(3L);
                    return "'ok'";
                }
            };

            final List<Long> result = dao.findByIdsAndTag(ids, mutatingTag);
            assertEquals(List.of(1L, 2L), result);
            assertEquals(List.of(1L, 2L, 3L), ids);
        }

        @Test
        void genericIntermediateInterfaceAndSingleNamedParamWithoutBindAndTrailingSemicolon() {
            final BindItem u1 = new BindItem();
            u1.setId(10L);
            u1.setName("Alice");
            final BindItem u2 = new BindItem();
            u2.setId(20L);
            u2.setName("Bob");
            itemDao.insert(u1);
            itemDao.insert(u2);

            final BindItem loaded = itemDao.findCustomEntity(10L);
            assertEquals(10L, loaded.getId());
            assertEquals("Alice", loaded.getName());

            assertEquals(20L, itemDao.findIdByUserName("Bob"));
            assertEquals(20L, itemDao.findIdByRepeatedSingleNamedParam("Bob"));

            final List<BindItem> all = itemDao.listCustomEntities();
            assertEquals(2, all.size());
            assertEquals("Alice", all.get(0).getName());
            assertEquals("Bob", all.get(1).getName());

            final com.landawn.abacus.util.u.Optional<BindItem> opt = itemDao.findOptionalEntity(20L);
            assertTrue(opt.isPresent());
            assertEquals("Bob", opt.get().getName());
        }

        @Test
        void genericIntermediateInterfaceParameterTypesAreResolvedForBinding() {
            final GenericParamBindingDao dao = assertDoesNotThrow(() -> JdbcUtil.createDao(GenericParamBindingDao.class, h2));

            final BindItem user = new BindItem();
            user.setId(31L);
            user.setName("Generic");
            dao.insertOne(user);

            assertEquals("Generic", itemDao.getOrNull(31L).getName());
            assertEquals("Generic", dao.findNameByKey(com.landawn.abacus.util.EntityId.of("id", 31L)));
            assertEquals("Generic", dao.findNameByParams(Map.of("id", 31L, "name", "Generic")));
            assertNull(dao.findNameByParams(Map.of("id", 31L, "name", "Other")));
        }

        @Test
        void paginateIgnoresOrderKeywordInParameterValuesAndQualifiedColumnNames() {
            final com.landawn.abacus.query.condition.Criteria paramWithOrderBy = com.landawn.abacus.query.condition.Criteria.builder()
                    .where(com.landawn.abacus.query.Filters.eq("name", "foo ORDER BY id"))
                    .build();
            assertThrows(IllegalArgumentException.class, () -> itemDao.paginate(paramWithOrderBy, 10, (q, prev) -> {
            }));

            assertThrows(IllegalArgumentException.class,
                    () -> itemDao.paginate(com.landawn.abacus.query.Filters.expr("ab_bind_item.\"order\" = 0"), 10, (q, prev) -> {
                    }));
            assertThrows(IllegalArgumentException.class, () -> itemDao.paginate(com.landawn.abacus.query.Filters.expr("t.order = 0"), 10, (q, prev) -> {
            }));

            try (var stream = itemDao.paginate(com.landawn.abacus.query.Filters.expr("ab_bind_item.\"order\" = 0 ORDER BY id"), 10, (q, prev) -> {
            })) {
                assertEquals(0L, stream.count());
            }
        }

        @Test
        void paginateIgnoresSpacedQualifiedOrderColumn() {
            assertThrows(IllegalArgumentException.class, () -> itemDao.paginate(com.landawn.abacus.query.Filters.expr("t . order BY id"), 10, (q, prev) -> {
            }));
            assertThrows(IllegalArgumentException.class, () -> itemDao.paginate(com.landawn.abacus.query.Filters.expr("t. order BY id"), 10, (q, prev) -> {
            }));

            try (var stream = itemDao.paginate(com.landawn.abacus.query.Filters.expr("ab_bind_item . id >= 0 ORDER BY id"), 10, (q, prev) -> {
            })) {
                assertEquals(0L, stream.count());
            }
        }

        @Test
        void paginateRecognizesOrderByAfterNumericLiteralEndingWithDot() {
            try (var stream = itemDao.paginate(com.landawn.abacus.query.Filters.expr("id >= 1. ORDER BY id"), 10, (q, prev) -> {
            })) {
                assertEquals(0L, stream.count());
            }

            try (var stream = itemDao.paginate(com.landawn.abacus.query.Filters.expr("id >= 1. order by id"), 10, (q, prev) -> {
            })) {
                assertEquals(0L, stream.count());
            }

            assertThrows(IllegalArgumentException.class, () -> itemDao
                    .paginate(com.landawn.abacus.query.Filters.expr("id IN (SELECT id FROM ab_bind_item WHERE id >= 1. ORDER BY id)"), 10, (q, prev) -> {
                    }));
        }

        private List<Object[]> batchLogRows() throws SQLException {
            final List<Object[]> rows = new ArrayList<>();
            try (Statement st = keeper.createStatement();
                 ResultSet rs = st.executeQuery("SELECT name, alias, created, hits, touched FROM ab_batch_log ORDER BY id")) {
                while (rs.next()) {
                    rows.add(new Object[] { rs.getString(1), rs.getString(2), rs.getTimestamp(3), rs.getInt(4), rs.getTimestamp(5) });
                }
            }
            return rows;
        }

        private Map<String, Integer> hitsByName() throws SQLException {
            final Map<String, Integer> result = new LinkedHashMap<>();
            batchLogRows().forEach(r -> result.put((String) r[0], (Integer) r[3]));
            return result;
        }

        @Test
        void batchSingleParameterOnNamedSqlBindsEachElementByName() throws SQLException {
            final BatchSingleParamDao dao = JdbcUtil.createDao(BatchSingleParamDao.class, h2);

            dao.insertNames(List.of("a", "b"));
            dao.insertNames(List.of("c"));

            List<Object[]> rows = batchLogRows();
            assertEquals(3, rows.size());
            assertEquals(List.of("a", "b", "c"), rows.stream().map(r -> (String) r[0]).toList());

            for (final Object[] row : rows) {
                assertNull(row[1]);
                assertTrue(row[2] instanceof Timestamp, "the injected :now is still set for every row");
            }

            dao.insertNamesAsAliases(List.of("d", "e", "f"), 2);
            rows = batchLogRows();
            assertEquals(6, rows.size());

            for (int i = 3; i < 6; i++) {
                assertEquals(rows.get(i)[0], rows.get(i)[1], "every occurrence of :name is bound");
                assertTrue(rows.get(i)[2] instanceof Timestamp);
            }

            assertEquals(2, dao.touch(List.of("a", "e")));
            assertEquals(1, dao.touch(List.of("d")));

            try (Statement st = keeper.createStatement()) {
                st.execute("UPDATE ab_batch_log SET name = 'renamed' WHERE alias = 'e'");
            }

            assertEquals(1, dao.touch(List.of("e")));
            assertEquals(2L, dao.touchLarge(List.of("b", "c"), 1));

            assertEquals(Map.of("a", 1, "b", 1, "c", 1, "d", 1, "renamed", 2, "f", 0), hitsByName());
            assertTrue(batchLogRows().get(0)[4] instanceof Timestamp, "the injected :now of the UPDATE is set");

            assertEquals(2, dao.touchPositional(List.of("a", "b")));
            assertEquals(1, dao.touchPositional(List.of("f")));
            assertEquals(Map.of("a", 2, "b", 2, "c", 1, "d", 1, "renamed", 2, "f", 1), hitsByName());
        }

        @Test
        void batchSingleParameterWithFragmentNamedParametersResolvesTheNameOnTheExpandedSql() throws SQLException {
            final BatchSingleParamDao dao = JdbcUtil.createDao(BatchSingleParamDao.class, h2);
            dao.insertNamesAsAliases(List.of("a", "b", "c"), 10);

            assertEquals(2, dao.touchWhere("name = :v OR alias = :v", List.of("a", "b")));
            assertEquals(1, dao.touchWhere("name = :v", List.of("c")));
            assertEquals(Map.of("a", 1, "b", 1, "c", 1), hitsByName());

            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> dao.touchWhere("name = :v OR alias = :w", List.of("a", "b")));
            assertTrue(ex.getMessage().contains("[v, w]"), ex.getMessage());
            assertThrows(IllegalArgumentException.class, () -> dao.touchWhere("name = :v OR alias = :w", List.of("a")));
            assertThrows(IllegalArgumentException.class, () -> dao.touchWhere("touched IS NULL OR touched <= :now", List.of("a")));

            assertEquals(Map.of("a", 1, "b", 1, "c", 1), hitsByName());
            assertEquals(3, dao.touchWhere("name = :v", List.of("a", "b", "c")));
            assertEquals(Map.of("a", 2, "b", 2, "c", 2), hitsByName());
        }

        @Test
        void batchSingleParameterOnNamedSqlRequiresExactlyOneNonSystemParameter() {
            UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
                    () -> JdbcUtil.createDao(InvalidBatchSingleTwoParamsDao.class, h2));
            assertTrue(ex.getMessage().contains("[name, alias]"), ex.getMessage());

            ex = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidBatchSingleNotInjectedDao.class, h2));
            assertTrue(ex.getMessage().contains("[now, name]"), ex.getMessage());
        }

        @Test
        void positionalSingleParam_acceptsCollectionAsSingleParameterAndScalarWithAccessors() throws SQLException {
            try (Statement st = keeper.createStatement()) {
                st.execute("INSERT INTO ab_param_test (ts_col, bool_col, json_col) VALUES (NULL, FALSE, NULL)");
            }

            final PositionalSingleParamDao dao = JdbcUtil.createDao(PositionalSingleParamDao.class, h2);

            final Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(1_700_000_000_000L);
            assertEquals(1, dao.updateCalendar(cal));
            assertEquals(1, dao.updateAtomicBoolean(new AtomicBoolean(true)));
            final BindItem bean = new BindItem();
            bean.setId(7L);
            bean.setName("alpha");
            bean.setCode("C7");
            assertEquals(1, dao.updateBeanAsSingleParam(bean));

            try (Statement st = keeper.createStatement();
                 ResultSet rs = st.executeQuery("SELECT ts_col, bool_col, json_col FROM ab_param_test")) {
                assertTrue(rs.next());
                assertEquals(new Timestamp(cal.getTimeInMillis()), rs.getTimestamp(1));
                assertTrue(rs.getBoolean(2));
                assertTrue(rs.getString(3).contains("alpha"), rs.getString(3));
            }

            assertEquals(1, dao.updateMapAsSingleParam(Map.of("k", "v1")));
            try (Statement st = keeper.createStatement();
                 ResultSet rs = st.executeQuery("SELECT json_col FROM ab_param_test")) {
                assertTrue(rs.next());
                assertTrue(rs.getString(1).contains("v1"), rs.getString(1));
            }
        }

        @Test
        void defaultMethodMultiSql_doesNotMutateSharedArgsArray() throws SQLException {
            OBSERVED_AFTER_SQLS.set(null);
            final MultiSqlObservedDao dao = JdbcUtil.createDao(MultiSqlObservedDao.class, h2);

            final String[] callerVarargs = new String[0];
            assertEquals("SELECT 1|SELECT 2", dao.joinSqls(callerVarargs));
            assertEquals(0, OBSERVED_AFTER_SQLS.get().length);
        }

        // ---- Record named binding, multi-fragment literal braces, insert-table / sameTable & batch row type branches ----

        public record NameCodeRecord(long id, String name, String code) {
        }

        @Table("ab_edge_item")
        public static class EdgeBindItem {
            @Id
            private Long id;
            private String name;
            private String code;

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

            public String getCode() {
                return code;
            }

            public void setCode(final String code) {
                this.code = code;
            }
        }

        public static class ConcreteBindItemList extends ArrayList<EdgeBindItem> {
            private static final long serialVersionUID = 1L;
        }

        public interface RecordAndInsertEdgeDao extends com.landawn.abacus.jdbc.dao.CrudDao<EdgeBindItem, Long, RecordAndInsertEdgeDao> {
            @Query("SELECT name FROM ab_edge_item WHERE id = :id AND code = :code")
            String findNameByRecord(NameCodeRecord filter) throws SQLException;

            @Query("SELECT '{literal}' || {a} || {b} FROM ab_edge_item WHERE id = 100")
            String selectWithLiteralBraceAndTwoFragments(@SqlFragment("a") String a, @SqlFragment("b") String b) throws SQLException;

            @Query(value = "INSERT INTO ab_edge_item (name, code) VALUES (:name, :code)", batch = true)
            void batchInsertMapsVoid(List<Map<String, Object>> rows) throws SQLException;

            @Query(value = "INSERT INTO ab_edge_item (name, code) VALUES (:name, :code)", batch = true)
            List<String> batchInsertMapsReturningKeys(List<Map<String, Object>> rows) throws SQLException;

            @Query("INSERT INTO ab_other (label) VALUES (:label)")
            void insertOtherTableVoid(@Bind("label") String label) throws SQLException;

            @Query("INSERT INTO ab_other (label) VALUES (:label)")
            Long insertOtherTableReturningKey(@Bind("label") String label) throws SQLException;

            @Query(value = "INSERT INTO ab_edge_item (name, code) VALUES (:name, :code)", batch = true)
            <R extends List<EdgeBindItem>> void batchInsertBoundedTypeVar(R rows) throws SQLException;

            @Query(value = "INSERT INTO ab_edge_item (name, code) VALUES (:name, :code)", batch = true)
            void batchInsertConcreteSubclass(ConcreteBindItemList rows) throws SQLException;

            @SuppressWarnings("rawtypes")
            @Query(value = "INSERT INTO ab_edge_item (name, code) VALUES (:name, :code)", batch = true)
            void batchInsertRawList(List rows) throws SQLException;
        }

        @Test
        void recordNamedBinding_literalBraces_customInserts_andSameTableAndBatchTypeHelpers() throws Exception {
            try (Statement st = keeper.createStatement()) {
                st.execute("DROP TABLE IF EXISTS ab_edge_item");
                st.execute("CREATE TABLE ab_edge_item (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, name VARCHAR(64), code VARCHAR(64))");
                st.execute("DROP TABLE IF EXISTS ab_other");
                st.execute("CREATE TABLE ab_other (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, label VARCHAR(64))");
                st.execute("INSERT INTO ab_edge_item (id, name, code) VALUES (100, 'rec-name', 'RC1')");
            }

            final RecordAndInsertEdgeDao dao = JdbcUtil.createDao(RecordAndInsertEdgeDao.class, h2);

            // Named query with single Java record parameter without @Bind (L3441)
            assertEquals("rec-name", dao.findNameByRecord(new NameCodeRecord(100L, "rec-name", "RC1")));

            // substituteFragments with non-matching '{literal}' and 2 fragments (L4291)
            assertEquals("{literal}XY", dao.selectWithLiteralBraceAndTwoFragments("'X'", "'Y'"));

            // Custom batch inserts into entity table with non-entity rows (L4509, L8212)
            dao.batchInsertMapsVoid(List.of(Map.of("name", "m1", "code", "c1")));
            final List<String> mapKeys = dao.batchInsertMapsReturningKeys(List.of(Map.of("name", "m2", "code", "c2")));
            assertEquals(1, mapKeys.size());

            // Custom inserts into another table: discardOtherTableKeys true vs false (L4514)
            dao.insertOtherTableVoid("other-void");
            final Long otherKey = dao.insertOtherTableReturningKey("other-key");
            assertNotNull(otherKey);
            assertTrue(otherKey > 0);

            // batchRowType with bounded TypeVariable, concrete subclass, and raw List (L8228, L8236)
            final EdgeBindItem b1 = new EdgeBindItem();
            b1.setName("bv1");
            b1.setCode("C1");
            dao.batchInsertBoundedTypeVar(List.of(b1));
            final ConcreteBindItemList concreteList = new ConcreteBindItemList();
            final EdgeBindItem b2 = new EdgeBindItem();
            b2.setName("bv2");
            b2.setCode("C2");
            concreteList.add(b2);
            dao.batchInsertConcreteSubclass(concreteList);
            dao.batchInsertRawList(List.of(Map.of("name", "raw", "code", "R1")));

            // extractInsertTable / insertTargetTable edge cases (L3842, L3879, L3900)
            final Method insertTarget = DaoImpl.class.getDeclaredMethod("insertTargetTable", String.class);
            insertTarget.setAccessible(true);
            assertEquals("top", insertTarget.invoke(null, "INSERT top (a) (SELECT 1)"));
            assertEquals("users", insertTarget.invoke(null, "INSERT users (a) EXEC p INSERT INTO audit VALUES (1)"));
            assertEquals("users", insertTarget.invoke(null, "INSERT INSERT INTO users VALUES (1)"));
            assertEquals("users", insertTarget.invoke(null, "INSERT TOP (5) TOP (3) INTO users VALUES (1)"));
            assertEquals("TOP", insertTarget.invoke(null, "INSERT TOP"));
            assertEquals("top.tbl", insertTarget.invoke(null, "INSERT top.tbl (a) VALUES (1)"));
            assertEquals("top", insertTarget.invoke(null, "INSERT top VALUES (1)"));

            // sameTable & sameIdentifierParts edge cases (L3941, L3959, L3992-3993, L4009, L4025, L4035)
            final Method sameTable = DaoImpl.class.getDeclaredMethod("sameTable", Connection.class, String.class, String.class);
            sameTable.setAccessible(true);

            final Connection h2Conn = mock(Connection.class);
            final java.sql.DatabaseMetaData h2Meta = mock(java.sql.DatabaseMetaData.class);
            when(h2Conn.getMetaData()).thenReturn(h2Meta);
            when(h2Meta.getDatabaseProductName()).thenReturn("H2");
            when(h2Meta.supportsSchemasInTableDefinitions()).thenReturn(true);
            when(h2Meta.supportsCatalogsInTableDefinitions()).thenReturn(true);
            when(h2Meta.storesUpperCaseIdentifiers()).thenReturn(true);
            when(h2Conn.getSchema()).thenReturn("PUBLIC");
            when(h2Conn.getCatalog()).thenReturn("CAT");

            assertFalse((Boolean) sameTable.invoke(null, h2Conn, "", "tbl"));
            assertFalse((Boolean) sameTable.invoke(null, h2Conn, "tbl", ""));
            // Unicode non-ASCII name skips ASCII fast-reject (L3959): straße folds to STRASSE in Unicode uppercase
            assertTrue((Boolean) sameTable.invoke(null, h2Conn, "straße", "STRASSE"));
            assertFalse((Boolean) sameTable.invoke(null, h2Conn, "straße", "OTHER"));
            // 4-part vs 1-part name hits a.length != b.length (L3992-3993)
            assertFalse((Boolean) sameTable.invoke(null, h2Conn, "a.b.c.tbl", "tbl"));
            // H2 3-part catalog variants (L4009)
            assertFalse((Boolean) sameTable.invoke(null, h2Conn, "\"cat\".\"PUBLIC\".\"TBL\"", "\"CAT\".\"PUBLIC\".\"TBL\""));
            when(h2Meta.storesUpperCaseIdentifiers()).thenReturn(false);
            assertTrue((Boolean) sameTable.invoke(null, h2Conn, "\"cat\".\"PUBLIC\".\"TBL\"", "\"CAT\".\"PUBLIC\".\"TBL\""));
            assertFalse((Boolean) sameTable.invoke(null, h2Conn, "\"other\".\"PUBLIC\".\"TBL\"", "\"CAT\".\"PUBLIC\".\"TBL\""));
            when(h2Conn.getCatalog()).thenReturn(null);
            assertFalse((Boolean) sameTable.invoke(null, h2Conn, "tbl", "\"CAT\".\"PUBLIC\".\"TBL\""));

            // Non-H2 metadata: null catalog part, quoted vs unquoted mixed-case (L4025, L4035)
            final Connection pgConn = mock(Connection.class);
            final java.sql.DatabaseMetaData pgMeta = mock(java.sql.DatabaseMetaData.class);
            when(pgConn.getMetaData()).thenReturn(pgMeta);
            when(pgMeta.getDatabaseProductName()).thenReturn("PostgreSQL");
            when(pgMeta.supportsSchemasInTableDefinitions()).thenReturn(true);
            when(pgMeta.supportsCatalogsInTableDefinitions()).thenReturn(true);
            when(pgConn.getSchema()).thenReturn("public");
            when(pgConn.getCatalog()).thenReturn(null);
            assertFalse((Boolean) sameTable.invoke(null, pgConn, "tbl", "\"cat\".\"public\".\"tbl\""));
            when(pgMeta.supportsMixedCaseQuotedIdentifiers()).thenReturn(true);
            assertFalse((Boolean) sameTable.invoke(null, pgConn, "\"Users\"", "\"users\""));
            when(pgMeta.supportsMixedCaseQuotedIdentifiers()).thenReturn(false);
            assertTrue((Boolean) sameTable.invoke(null, pgConn, "\"Users\"", "\"users\""));
            when(pgMeta.storesLowerCaseIdentifiers()).thenReturn(false);
            when(pgMeta.storesUpperCaseIdentifiers()).thenReturn(false);
            when(pgMeta.supportsMixedCaseIdentifiers()).thenReturn(true);
            assertFalse((Boolean) sameTable.invoke(null, pgConn, "Users", "users"));
            when(pgMeta.supportsMixedCaseIdentifiers()).thenReturn(false);
            assertTrue((Boolean) sameTable.invoke(null, pgConn, "Users", "users"));

            // classOf depth > 32 & component == null (L8270-8272, L8277)
            final Method classOf = DaoImpl.class.getDeclaredMethod("classOf", java.lang.reflect.Type.class, Map.class);
            classOf.setAccessible(true);
            java.lang.reflect.Type deep = String.class;
            for (int i = 0; i < 34; i++) {
                final java.lang.reflect.Type inner = deep;
                deep = (java.lang.reflect.GenericArrayType) () -> inner;
            }
            assertNull(classOf.invoke(null, deep, Map.of()));
        }
    }
}
