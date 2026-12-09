package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.PreparedQuery;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.u.Optional;

public class UncheckedDaoTest extends TestBase {

    private interface TestUncheckedDao extends UncheckedDao<TestEntity, TestUncheckedDao> {
    }

    public static class TestEntity {
        private String name;
        private String status;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public String getStatus() {
            return status;
        }

        public void setStatus(final String status) {
            this.status = status;
        }
    }

    public static final class IdentifiedEntity {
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

    private interface IdentifiedUncheckedDao extends UncheckedDao<IdentifiedEntity, IdentifiedUncheckedDao> {
    }

    public static class ExtraPropertyEntity extends TestEntity {
        private String extra;

        public String getExtra() {
            return extra;
        }

        public void setExtra(final String extra) {
            this.extra = extra;
        }
    }

    @Test
    void noIdUpsertIgnoresUnmappedSubtypePropertiesAndRetainsNullTargets() {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        doReturn(transactionDataSource()).when(dao).dataSource();
        final Condition condition = Mockito.mock(Condition.class);
        final ExtraPropertyEntity input = new ExtraPropertyEntity();
        input.setName("new name");
        input.setExtra("not stored");
        final TestEntity stored = new TestEntity();
        stored.setName("old name");
        stored.setStatus("retained");
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.findOnlyOne(condition)).thenReturn(Optional.of(stored));
        when(dao.update(same(stored), ArgumentMatchers.<Collection<String>> any(), same(condition))).thenReturn(1);

        assertSame(stored, dao.upsert(input, condition));
        assertEquals("new name", stored.getName());
        assertEquals("retained", stored.getStatus());
        verify(dao).update(same(stored), ArgumentMatchers.<Collection<String>> any(), same(condition));
    }

    /**
     * Compile-time regression guard: this method cannot compile if the unchecked raw-SQL builder
     * inherits {@code throws SQLException} again.
     */
    @SuppressWarnings("unused")
    private static PreparedQuery prepareQueryWithoutCheckedCatch(final TestUncheckedDao dao) {
        return dao.prepareQuery("SELECT 1");
    }

    @Test
    public void testIsInterface() {
        assertTrue(UncheckedDao.class.isInterface());
    }

    @Test
    public void testExtendsDao() {
        assertTrue(Dao.class.isAssignableFrom(UncheckedDao.class));
    }

    @Test
    public void testTypeParameterCount() {
        assertEquals(2, UncheckedDao.class.getTypeParameters().length);
    }

    @Test
    public void testHasDeclaredMethods() {
        assertTrue(UncheckedDao.class.getDeclaredMethods().length > 0);
    }

    @Test
    public void testPrepareMethods_DoNotDeclareSQLException() {
        final Class<?>[] uncheckedDaoTypes = { UncheckedDao.class, UncheckedCrudDao.class, UncheckedNonUpdateDao.class, UncheckedNonUpdateCrudDao.class,
                UncheckedReadOnlyDao.class, UncheckedReadOnlyCrudDao.class };

        for (final Class<?> daoType : uncheckedDaoTypes) {
            for (final Method method : daoType.getMethods()) {
                if (method.getName().startsWith("prepare")) {
                    for (final Class<?> exceptionType : method.getExceptionTypes()) {
                        assertFalse(SQLException.class.isAssignableFrom(exceptionType),
                                () -> daoType.getSimpleName() + "." + method.getName() + " still declares " + exceptionType.getName());
                    }
                }
            }
        }
    }

    @Test
    public void testPrepareQuery_TranslatesSQLException() throws SQLException {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final SQLException failure = new SQLException("connection failed");

        when(dao.dataSource()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenThrow(failure);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> dao.prepareQuery("SELECT 1"));

        assertSame(failure, thrown.getCause());
    }

    @Test
    public void testGeneratedKeysPrepareQuery_TranslatesSQLException() throws SQLException {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final SQLException failure = new SQLException("connection failed");

        when(dao.dataSource()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenThrow(failure);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> dao.prepareQuery("INSERT INTO demo(name) VALUES (?)", true));

        assertSame(failure, thrown.getCause());
    }

    @Test
    public void testBatchSave_DefaultOverloads() {
        TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        List<TestEntity> entities = List.of(new TestEntity());

        doNothing().when(dao).batchSave(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
        doNothing().when(dao).batchSave(entities, List.of("name"), JdbcUtil.DEFAULT_BATCH_SIZE);
        doNothing().when(dao).batchSave("insertUser", entities, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertDoesNotThrow(() -> dao.batchSave(entities));
        assertDoesNotThrow(() -> dao.batchSave(entities, List.of("name")));
        assertDoesNotThrow(() -> dao.batchSave("insertUser", entities));

        verify(dao).batchSave(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
        verify(dao).batchSave(entities, List.of("name"), JdbcUtil.DEFAULT_BATCH_SIZE);
        verify(dao).batchSave("insertUser", entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    @Test
    public void testNotExists_AndListSingleProperty() {
        TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);

        when(dao.exists(condition)).thenReturn(false);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        // Stub the Collection overload that the single-prop default eventually delegates to.
        // Avoid when(...any()...) on the default list(String, Condition, RowMapper) overload — CALLS_REAL_METHODS
        // would invoke the real default with a null matcher argument and fail null validation.
        Mockito.doReturn(List.of("alice")).when(dao).list(eq(List.of("name")), same(condition), ArgumentMatchers.<Jdbc.RowMapper<?>> any());

        assertTrue(dao.notExists(condition));
        assertEquals(List.of("alice"), dao.list("name", condition));
    }

    @Test
    public void testNotExists_WhenExistsReturnsFalse() {
        TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);

        when(dao.exists(condition)).thenReturn(true);

        assertEquals(false, dao.notExists(condition));
    }

    @Test
    public void testList_UnknownProperty_UsesObjectRowMapper() {
        TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);

        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.list(eq(List.of("unknownProp")), same(condition), ArgumentMatchers.<Jdbc.RowMapper<Object>> any())).thenReturn(List.of("raw"));

        assertEquals(List.of("raw"), dao.list("unknownProp", condition));
    }

    @Test
    public void testList_AndForeach_ConvenienceOverloads() {
        TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);
        Jdbc.RowMapper<String> rowMapper = rs -> "mapped";
        Jdbc.RowFilter rowFilter = rs -> true;
        Consumer<DisposableObjArray> consumer = row -> {
        };
        List<String> expected = List.of("mapped");

        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.list(eq(List.of("name")), same(condition), same(rowMapper))).thenReturn(expected);
        when(dao.list(eq(List.of("name")), same(condition), same(rowFilter), same(rowMapper))).thenReturn(expected);

        assertEquals(expected, dao.list("name", condition, rowMapper));
        assertEquals(expected, dao.list("name", condition, rowFilter, rowMapper));

        dao.foreach(condition, consumer);
        dao.foreach(List.of("name"), condition, consumer);

        ArgumentCaptor<Jdbc.RowConsumer> rowConsumerCaptor = ArgumentCaptor.forClass(Jdbc.RowConsumer.class);
        ArgumentCaptor<Jdbc.RowConsumer> selectRowConsumerCaptor = ArgumentCaptor.forClass(Jdbc.RowConsumer.class);

        verify(dao).forEach(same(condition), rowConsumerCaptor.capture());
        verify(dao).forEach(eq(List.of("name")), same(condition), selectRowConsumerCaptor.capture());

        assertNotNull(rowConsumerCaptor.getValue());
        assertNotNull(selectRowConsumerCaptor.getValue());
    }

    @Test
    public void testUpdate_ConvenienceOverloads() {
        TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        Condition condition = Mockito.mock(Condition.class);
        TestEntity entity = new TestEntity();
        entity.setName("updated");
        entity.setStatus("active");

        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.update(anyMap(), same(condition))).thenReturn(2);
        when(dao.update(same(entity), ArgumentMatchers.<Collection<String>> any(), same(condition))).thenReturn(3);

        assertEquals(2, dao.update("status", "active", condition));
        assertEquals(3, dao.update(entity, condition));

        ArgumentCaptor<Map<String, Object>> updatePropsCaptor = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<Collection<String>> propNamesCaptor = ArgumentCaptor.forClass(Collection.class);

        verify(dao).update(updatePropsCaptor.capture(), same(condition));
        verify(dao).update(same(entity), propNamesCaptor.capture(), same(condition));

        assertEquals("active", updatePropsCaptor.getValue().get("status"));
        assertTrue(propNamesCaptor.getValue().contains("name"));
    }

    @Test
    public void testUpdate_SinglePropRejectsInvalidArguments() {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);

        assertThrows(IllegalArgumentException.class, () -> dao.update(null, "active", cond));
        assertThrows(IllegalArgumentException.class, () -> dao.update("", "active", cond));
        assertThrows(IllegalArgumentException.class, () -> dao.update("   ", "active", cond));
        assertThrows(IllegalArgumentException.class, () -> dao.update("status", "active", (Condition) null));
    }

    public static final class ReadOnlyPropIdentifiedEntity {
        @com.landawn.abacus.annotation.Id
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

        public String getDisplayLabel() {
            return id + ":" + name;
        }
    }

    private interface ReadOnlyPropUncheckedDao extends UncheckedDao<ReadOnlyPropIdentifiedEntity, ReadOnlyPropUncheckedDao> {
    }

    @Test
    public void testUpsert_Condition_IgnoresReadOnlyGetterProperty() {
        final ReadOnlyPropUncheckedDao dao = Mockito.mock(ReadOnlyPropUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final Condition condition = Mockito.mock(Condition.class);
        final ReadOnlyPropIdentifiedEntity input = new ReadOnlyPropIdentifiedEntity();
        input.setId(99L);
        input.setName("updated");
        final ReadOnlyPropIdentifiedEntity stored = new ReadOnlyPropIdentifiedEntity();
        stored.setId(1L);
        stored.setName("original");

        when(dao.findOnlyOne(condition)).thenReturn(Optional.of(stored));
        when(dao.targetEntityClass()).thenReturn(ReadOnlyPropIdentifiedEntity.class);
        when(dao.update(same(stored), ArgumentMatchers.anyCollection(), any(Condition.class))).thenReturn(1);

        assertSame(stored, dao.upsert(input, condition));
        assertEquals(1L, stored.getId());
        assertEquals("updated", stored.getName());
    }

    @Test
    public void testUpsert_UniquePropertiesBuildsCondition() {
        TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        TestEntity entity = new TestEntity();
        entity.setName("alice");

        doReturn(entity).when(dao).upsert(same(entity), any(Condition.class));

        assertSame(entity, dao.upsert(entity, List.of("name")));
    }

    @Test
    public void testUpsert_Condition_InsertAndUpdatePaths() {
        TestUncheckedDao insertDao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(insertDao).dataSource();
        Condition insertCondition = Mockito.mock(Condition.class);
        TestEntity entityToInsert = new TestEntity();
        entityToInsert.setName("inserted");

        when(insertDao.findOnlyOne(insertCondition)).thenReturn(Optional.empty());
        doNothing().when(insertDao).save(entityToInsert);

        assertSame(entityToInsert, insertDao.upsert(entityToInsert, insertCondition));
        verify(insertDao).save(entityToInsert);

        TestUncheckedDao updateDao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(updateDao).dataSource();
        Condition updateCondition = Mockito.mock(Condition.class);
        TestEntity entityToMerge = new TestEntity();
        entityToMerge.setName("new-name");
        entityToMerge.setStatus("active");
        TestEntity dbEntity = new TestEntity();
        dbEntity.setName("old-name");
        dbEntity.setStatus("inactive");

        when(updateDao.targetEntityClass()).thenReturn(TestEntity.class);
        when(updateDao.findOnlyOne(updateCondition)).thenReturn(Optional.of(dbEntity));
        when(updateDao.update(same(dbEntity), ArgumentMatchers.<Collection<String>> any(), same(updateCondition))).thenReturn(1);

        TestEntity result = updateDao.upsert(entityToMerge, updateCondition);

        assertSame(dbEntity, result);
        assertEquals("new-name", dbEntity.getName());
        assertEquals("active", dbEntity.getStatus());
    }

    @Test
    public void testUpsert_Condition_IgnoresIdProperties() {
        IdentifiedUncheckedDao dao = Mockito.mock(IdentifiedUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        Condition condition = Mockito.mock(Condition.class);
        IdentifiedEntity entityToMerge = new IdentifiedEntity();
        entityToMerge.setId(99L);
        entityToMerge.setName("new-name");
        IdentifiedEntity dbEntity = new IdentifiedEntity();
        dbEntity.setId(1L);
        dbEntity.setName("old-name");

        when(dao.findOnlyOne(condition)).thenReturn(Optional.of(dbEntity));
        when(dao.targetEntityClass()).thenReturn(IdentifiedEntity.class);
        when(dao.update(same(dbEntity), ArgumentMatchers.anyCollection(), any(Condition.class))).thenReturn(1);

        IdentifiedEntity result = dao.upsert(entityToMerge, condition);

        assertSame(dbEntity, result);
        assertEquals(1L, dbEntity.getId());
        assertEquals("new-name", dbEntity.getName());
    }

    /**
     * Regression test for {@link UncheckedDao#upsert(Object, Condition)}: when the entity has ID
     * properties, the existing record must be updated using an ID-based condition derived from the
     * loaded DB entity (mirroring the checked {@link Dao#upsert(Object, Condition)} contract), not
     * the original lookup condition.
     */
    @Test
    public void testUpsert_Condition_WithIdProps_UpdatesByIdCondition() {
        IdentifiedUncheckedDao dao = Mockito.mock(IdentifiedUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        Condition lookupCondition = Mockito.mock(Condition.class);
        IdentifiedEntity entityToMerge = new IdentifiedEntity();
        entityToMerge.setId(99L);
        entityToMerge.setName("new-name");
        IdentifiedEntity dbEntity = new IdentifiedEntity();
        dbEntity.setId(1L);
        dbEntity.setName("old-name");

        when(dao.findOnlyOne(lookupCondition)).thenReturn(Optional.of(dbEntity));
        when(dao.targetEntityClass()).thenReturn(IdentifiedEntity.class);
        when(dao.update(same(dbEntity), ArgumentMatchers.anyCollection(), any(Condition.class))).thenReturn(1);

        IdentifiedEntity result = dao.upsert(entityToMerge, lookupCondition);

        assertSame(dbEntity, result);

        ArgumentCaptor<Condition> condCaptor = ArgumentCaptor.forClass(Condition.class);
        verify(dao).update(same(dbEntity), ArgumentMatchers.<Collection<String>> any(), condCaptor.capture());

        Condition usedCond = condCaptor.getValue();
        // Must NOT reuse the original lookup condition; must be an id-based condition built from the db entity.
        assertNotSame(lookupCondition, usedCond);
        String condStr = usedCond.toString();
        assertTrue(condStr.contains("id"), "Expected id-based condition but was: " + condStr);
        assertTrue(condStr.contains("1"), "Expected condition bound to db entity id (1) but was: " + condStr);
    }

    /**
     * A data source for the DAO's {@code dataSource()}: upsert and batchUpsert ask whether a transaction is active on it (they
     * run their lookup and writes in one scope inside a transaction, and batchUpsert of several entities outside one too), and
     * its connections let such a scope begin and complete.
     */
    private static javax.sql.DataSource transactionDataSource() {
        try {
            final java.sql.Connection connection = Mockito.mock(java.sql.Connection.class);
            Mockito.when(connection.getAutoCommit()).thenReturn(true);
            Mockito.when(connection.getTransactionIsolation()).thenReturn(java.sql.Connection.TRANSACTION_READ_COMMITTED);

            final javax.sql.DataSource dataSource = Mockito.mock(javax.sql.DataSource.class);
            Mockito.when(dataSource.getConnection()).thenReturn(connection);

            return dataSource;
        } catch (final java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    // Regression (unchecked twin of DaoTest): the Condition overloads of prepare(Named)QueryForLargeResult restore the fetch
    // direction/size on close, preserve a negative streaming fetch size, and close the query when configuring fails.
    @Test
    public void testPrepareQueryForLargeResult_ConditionOverloadsRestoreFetchPropertiesOnClose() throws SQLException {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final List<String> props = List.of("name");
        final int[] fetchDirection = new int[1];
        final int[] fetchSize = new int[1];
        final java.sql.PreparedStatement stmt = DaoTest.fetchTrackingStatement(fetchDirection, fetchSize);
        final java.sql.Connection conn = Mockito.mock(java.sql.Connection.class);
        when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(stmt);

        doReturn(JdbcUtil.prepareQuery(conn, "SELECT 1")).when(dao).prepareQuery(props, cond);
        try (PreparedQuery pq = dao.prepareQueryForLargeResult(props, cond)) {
            assertEquals(java.sql.ResultSet.FETCH_FORWARD, fetchDirection[0]);
            assertEquals(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, fetchSize[0]);
        }
        assertEquals(java.sql.ResultSet.FETCH_REVERSE, fetchDirection[0]);
        assertEquals(17, fetchSize[0]);

        doReturn(JdbcUtil.prepareNamedQuery(conn, "SELECT :id")).when(dao).prepareNamedQuery(props, cond);
        try (com.landawn.abacus.jdbc.NamedQuery nq = dao.prepareNamedQueryForLargeResult(props, cond)) {
            assertEquals(java.sql.ResultSet.FETCH_FORWARD, fetchDirection[0]);
            assertEquals(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, fetchSize[0]);
        }
        assertEquals(java.sql.ResultSet.FETCH_REVERSE, fetchDirection[0]);
        assertEquals(17, fetchSize[0]);

        doReturn(JdbcUtil.prepareQuery(conn, "SELECT 1")).when(dao).prepareQuery(props, cond);
        fetchSize[0] = Integer.MIN_VALUE;
        try (PreparedQuery pq = dao.prepareQueryForLargeResult(props, cond)) {
            assertEquals(Integer.MIN_VALUE, fetchSize[0]);
        }

        final SQLException failure = new SQLException("fetch size rejected");
        fetchSize[0] = 17;
        Mockito.doThrow(failure).when(stmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        Mockito.clearInvocations(stmt);
        doReturn(JdbcUtil.prepareNamedQuery(conn, "SELECT :id")).when(dao).prepareNamedQuery(props, cond);
        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.prepareNamedQueryForLargeResult(props, cond)).getCause());
        verify(stmt).close();
        assertEquals(java.sql.ResultSet.FETCH_REVERSE, fetchDirection[0]);
    }

    // list of a single property rejects a blank name (it used to reject only a null or empty one), as the checked twin does.
    @Test
    public void testListOfSingleProperty_RejectsBlankName() {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final com.landawn.abacus.query.condition.Condition cond = Mockito.mock(com.landawn.abacus.query.condition.Condition.class);

        for (final String blank : java.util.List.of(" ", "\t")) {
            final IllegalArgumentException e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> dao.list(blank, cond));
            org.junit.jupiter.api.Assertions.assertTrue(e.getMessage().contains("singleSelectPropName"), e.getMessage());
        }
    }
}
