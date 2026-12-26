package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.query.Filters;

/**
 * Behavioral contract tests for DAO capability gating across checked and unchecked read-only and non-update
 * interfaces: the {@link DaoUtil#isCacheable} cache-eligibility gate, the centralized
 * {@code prepareQuery}/{@code prepareNamedQuery}/{@code insert}/{@code save} SQL-kind gates enforced by
 * {@code DaoImpl}, and structural assertions locking down the capability composition graph.
 */
public class DaoCapabilityGatingContractTest extends TestBase {

    public static final class Account {
        @Id
        private long id;
        private String name;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    interface FullDao extends Dao<Account, FullDao> {
    }

    interface RoCrudDao extends ReadOnlyCrudDao<Account, Long, RoCrudDao> {
    }

    interface NuCrudDao extends NonUpdateCrudDao<Account, Long, NuCrudDao> {
    }

    interface UncheckedNuCrudDao extends UncheckedNonUpdateCrudDao<Account, Long, UncheckedNuCrudDao> {
    }

    @CacheResult
    interface CachedReadOnlyDao extends ReadOnlyDao<Account, CachedReadOnlyDao> {
    }

    @CacheResult
    interface CachedNonUpdateDao extends NonUpdateDao<Account, CachedNonUpdateDao> {
    }

    @CacheResult
    interface CachedFullDao extends Dao<Account, CachedFullDao> {
    }

    interface ReadOnlyAndFullDao extends ReadOnlyDao<Account, ReadOnlyAndFullDao>, Dao<Account, ReadOnlyAndFullDao> {
    }

    interface ReadOnlyAndNonUpdateDao extends ReadOnlyDao<Account, ReadOnlyAndNonUpdateDao>, NonUpdateDao<Account, ReadOnlyAndNonUpdateDao> {
    }

    interface ReadOnlyCrudAndCrudDao extends ReadOnlyCrudDao<Account, Long, ReadOnlyCrudAndCrudDao>, CrudDao<Account, Long, ReadOnlyCrudAndCrudDao> {
    }

    interface UncheckedReadOnlyAndUncheckedDao
            extends UncheckedReadOnlyDao<Account, UncheckedReadOnlyAndUncheckedDao>, UncheckedDao<Account, UncheckedReadOnlyAndUncheckedDao> {
    }

    interface NonUpdateAndFullDao extends NonUpdateDao<Account, NonUpdateAndFullDao>, Dao<Account, NonUpdateAndFullDao> {
    }

    interface UncheckedAndCheckedReadOnlyDao
            extends UncheckedReadOnlyDao<Account, UncheckedAndCheckedReadOnlyDao>, ReadOnlyDao<Account, UncheckedAndCheckedReadOnlyDao> {
    }

    private static DataSource newDataSource() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);

        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("MySQL");
        when(meta.getDatabaseProductVersion()).thenReturn("8.0");
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(conn.prepareStatement(anyString(), anyInt())).thenReturn(stmt);
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(stmt);

        return ds;
    }

    // ==================== Cache-Eligibility Gate ====================

    @Test
    public void testCacheEligibilityGate() {
        assertTrue(DaoUtil.isCacheable(NonUpdateDao.class));
        assertTrue(DaoUtil.isCacheable(ReadOnlyDao.class));
        assertTrue(DaoUtil.isCacheable(NonUpdateCrudDao.class));
        assertTrue(DaoUtil.isCacheable(ReadOnlyCrudDao.class));
        assertTrue(DaoUtil.isCacheable(UncheckedReadOnlyDao.class));
        assertFalse(DaoUtil.isCacheable(Dao.class));
        assertFalse(DaoUtil.isCacheable(CrudDao.class));
    }

    @Test
    public void testCacheAllowedOnReadOnlyAndNonUpdateDao() throws SQLException {
        assertDoesNotThrow(() -> JdbcUtil.createDao(CachedReadOnlyDao.class, newDataSource()));
        assertDoesNotThrow(() -> JdbcUtil.createDao(CachedNonUpdateDao.class, newDataSource()));
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void testRestrictionLevelCombinedWithWriteCapabilityRejected() throws SQLException {
        final DataSource ds = newDataSource();

        for (final Class<? extends DaoBase> daoClass : List.<Class<? extends DaoBase>> of(ReadOnlyAndFullDao.class, ReadOnlyAndNonUpdateDao.class,
                ReadOnlyCrudAndCrudDao.class, UncheckedReadOnlyAndUncheckedDao.class, NonUpdateAndFullDao.class)) {
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao((Class) daoClass, ds));
            assertTrue(ex.getMessage().contains("extends both"), ex.getMessage());
        }

        // Guard: the same restriction level through checked and Unchecked twins is fine.
        assertDoesNotThrow(() -> JdbcUtil.createDao(UncheckedAndCheckedReadOnlyDao.class, ds));
    }

    @Test
    public void testCacheRejectedOnFullDao() throws SQLException {
        final DataSource ds = newDataSource();
        final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(CachedFullDao.class, ds));
        assertTrue(ex.getMessage().contains("Cacheable"), "message should explain caching is only for Cacheable DAOs: " + ex.getMessage());
    }

    // ==================== SQL-Kind Gate at the CRUD Level ====================

    @Test
    public void testReadOnlyCrudDao_PrepareGate() throws SQLException {
        final RoCrudDao dao = JdbcUtil.createDao(RoCrudDao.class, newDataSource());

        assertNotNull(dao.prepareQuery("SELECT * FROM account"));
        assertThrows(UnsupportedOperationException.class, () -> dao.prepareQuery("INSERT INTO account(id) VALUES (?)"));
        assertThrows(UnsupportedOperationException.class, () -> dao.prepareQuery("UPDATE account SET name = 'x'"));
        assertThrows(UnsupportedOperationException.class, () -> dao.prepareQuery("DELETE FROM account"));
        assertThrows(UnsupportedOperationException.class, () -> dao.prepareNamedQuery("UPDATE account SET name = :name"));
    }

    @Test
    public void testNonUpdateCrudDao_PrepareGate() throws SQLException {
        final NuCrudDao dao = JdbcUtil.createDao(NuCrudDao.class, newDataSource());

        assertNotNull(dao.prepareQuery("SELECT * FROM account"));
        assertNotNull(dao.prepareQuery("INSERT INTO account(id) VALUES (?)"));
        assertThrows(UnsupportedOperationException.class, () -> dao.prepareQuery("UPDATE account SET name = 'x'"));
        assertThrows(UnsupportedOperationException.class, () -> dao.prepareQuery("DELETE FROM account"));
    }

    interface OverwritingInsertQueryDao extends NonUpdateDao<Account, OverwritingInsertQueryDao> {
        @com.landawn.abacus.jdbc.annotation.Query("INSERT INTO account (id, name) VALUES (:id, :name) ON CONFLICT (id) DO UPDATE SET name = :name")
        void put(Account account) throws SQLException;
    }

    interface WritingSelectQueryDao extends ReadOnlyDao<Account, WritingSelectQueryDao> {
        @com.landawn.abacus.jdbc.annotation.Query("SELECT * INTO account_copy FROM account")
        List<Account> copy() throws SQLException;
    }

    // The non-update gate admits an INSERT only while it can add rows: one that can overwrite a row is an update.
    @Test
    public void nonUpdateDaoSqlGate_insertThatCanOverwriteRows_rejectedLikeAnUpdate() throws SQLException {
        final DataSource ds = newDataSource();
        final NuCrudDao dao = JdbcUtil.createDao(NuCrudDao.class, ds);
        final UncheckedNuCrudDao uncheckedDao = JdbcUtil.createDao(UncheckedNuCrudDao.class, ds);
        final Account account = new Account();
        account.setId(1);
        account.setName("a");

        for (final String sql : List.of("INSERT INTO account (id, name) VALUES (:id, :name) ON DUPLICATE KEY UPDATE name = :name",
                "INSERT INTO account (id, name) VALUES (:id, :name) ON CONFLICT (id) DO UPDATE SET name = :name",
                "INSERT OR REPLACE INTO account (id, name) VALUES (:id, :name)", "REPLACE INTO account (id, name) VALUES (:id, :name)",
                "MERGE INTO account (id, name) KEY (id) VALUES (:id, :name)")) {
            assertThrows(UnsupportedOperationException.class, () -> dao.prepareQuery(sql), sql);
            assertThrows(UnsupportedOperationException.class, () -> dao.prepareNamedQuery(sql), sql);
            assertThrows(UnsupportedOperationException.class, () -> dao.save(sql, account), sql);
            assertThrows(UnsupportedOperationException.class, () -> dao.insert(sql, account), sql);
            assertThrows(UnsupportedOperationException.class, () -> dao.batchSave(sql, List.of(), 1), sql);
            assertThrows(UnsupportedOperationException.class, () -> dao.batchInsert(sql, List.of(account), 1), sql);
            assertThrows(UnsupportedOperationException.class, () -> uncheckedDao.save(sql, account), sql);
            assertThrows(UnsupportedOperationException.class, () -> uncheckedDao.insert(sql, account), sql);
        }

        final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
                () -> JdbcUtil.createDao(OverwritingInsertQueryDao.class, ds));
        assertTrue(ex.getMessage().contains("non-update DAO"), ex.getMessage());

        // Guard: skipping an existing row never overwrites it.
        try (var query = dao.prepareNamedQuery("INSERT INTO account (id, name) VALUES (:id, :name) ON CONFLICT DO NOTHING")) {
            assertNotNull(query);
        }
    }

    // A statement that starts as a SELECT but writes is no read for either restriction level.
    @Test
    public void restrictedDaoSqlGate_selectThatWrites_rejected() throws SQLException {
        final DataSource ds = newDataSource();
        final RoCrudDao readOnlyDao = JdbcUtil.createDao(RoCrudDao.class, ds);
        final NuCrudDao nonUpdateDao = JdbcUtil.createDao(NuCrudDao.class, ds);

        for (final String sql : List.of("SELECT * INTO account_copy FROM account", "WITH gone AS (DELETE FROM account RETURNING *) SELECT * FROM gone")) {
            assertThrows(UnsupportedOperationException.class, () -> readOnlyDao.prepareQuery(sql), sql);
            assertThrows(UnsupportedOperationException.class, () -> readOnlyDao.prepareNamedQuery(sql), sql);
            assertThrows(UnsupportedOperationException.class, () -> nonUpdateDao.prepareQuery(sql), sql);
            assertThrows(UnsupportedOperationException.class, () -> nonUpdateDao.prepareNamedQuery(sql), sql);
        }

        final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(WritingSelectQueryDao.class, ds));
        assertTrue(ex.getMessage().contains("read-only DAO"), ex.getMessage());

        // Guard: a common table expression that only reads stays a SELECT.
        try (var query = readOnlyDao.prepareQuery("WITH recent AS (SELECT * FROM account) SELECT * FROM recent")) {
            assertNotNull(query);
        }
    }

    @Test
    public void testNonUpdateCrudDao_InsertWithSqlGate() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:capability_gating_insert_sql_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcUtil.executeUpdate(ds, "CREATE TABLE account (id BIGINT PRIMARY KEY, name VARCHAR(32))");
        JdbcUtil.executeUpdate(ds, "INSERT INTO account (id, name) VALUES (1, 'a')");

        final NuCrudDao dao = JdbcUtil.createDao(NuCrudDao.class, ds);
        final UncheckedNuCrudDao uncheckedDao = JdbcUtil.createDao(UncheckedNuCrudDao.class, ds);
        final Account account = new Account();
        account.setId(1);
        account.setName("changed");

        final String deleteSql = "DELETE FROM account WHERE id = :id";
        final String updateSql = "UPDATE account SET name = :name WHERE id = :id";

        assertThrows(UnsupportedOperationException.class, () -> dao.insert(deleteSql, account));
        assertThrows(UnsupportedOperationException.class, () -> dao.insert(updateSql, account));
        assertThrows(UnsupportedOperationException.class, () -> dao.batchInsert(deleteSql, List.of(account), 1));
        assertThrows(UnsupportedOperationException.class, () -> dao.batchInsert(updateSql, List.of(account, account), 1));
        // Validated like an argument, before the early return for no entities.
        assertThrows(UnsupportedOperationException.class, () -> dao.batchInsert(deleteSql, List.of(), 1));
        assertThrows(UnsupportedOperationException.class, () -> uncheckedDao.insert(deleteSql, account));
        assertThrows(UnsupportedOperationException.class, () -> uncheckedDao.batchInsert(updateSql, List.of(account), 1));

        assertEquals("a", dao.queryForString("name", 1L).orElseNull());

        final Account second = new Account();
        second.setId(2);
        second.setName("b");
        final Account third = new Account();
        third.setId(3);
        third.setName("c");

        assertEquals(2L, dao.insert("INSERT INTO account (id, name) VALUES (:id, :name)", second));
        assertEquals(List.of(3L), uncheckedDao.batchInsert("INSERT INTO account (id, name) VALUES (:id, :name)", List.of(third), 1));
        assertEquals(3, dao.count(Filters.alwaysTrue()));
    }

    @Test
    public void testNonUpdateCrudDao_SaveWithSqlGate() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:capability_gating_save_sql_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        JdbcUtil.executeUpdate(ds, "CREATE TABLE account (id BIGINT PRIMARY KEY, name VARCHAR(32))");
        JdbcUtil.executeUpdate(ds, "INSERT INTO account (id, name) VALUES (1, 'a')");

        final NuCrudDao dao = JdbcUtil.createDao(NuCrudDao.class, ds);
        final UncheckedNuCrudDao uncheckedDao = JdbcUtil.createDao(UncheckedNuCrudDao.class, ds);
        final Account account = new Account();
        account.setId(1);
        account.setName("changed");

        final String deleteSql = "DELETE FROM account WHERE id = :id";
        final String updateSql = "UPDATE account SET name = :name WHERE id = :id";

        assertThrows(UnsupportedOperationException.class, () -> dao.save(deleteSql, account));
        assertThrows(UnsupportedOperationException.class, () -> dao.save(updateSql, account));
        assertThrows(UnsupportedOperationException.class, () -> dao.batchSave(deleteSql, List.of(account), 1));
        assertThrows(UnsupportedOperationException.class, () -> dao.batchSave(updateSql, List.of(account, account), 1));
        assertThrows(UnsupportedOperationException.class, () -> uncheckedDao.save(updateSql, account));
        assertThrows(UnsupportedOperationException.class, () -> uncheckedDao.batchSave(deleteSql, List.of(account), 1));

        assertEquals("a", dao.queryForString("name", 1L).orElseNull());

        final Account second = new Account();
        second.setId(2);
        second.setName("b");

        dao.save("INSERT INTO account (id, name) VALUES (:id, :name)", second);
        assertEquals(2, dao.count(Filters.alwaysTrue()));
    }

    @Test
    public void testFullDao_PrepareNotGated() throws SQLException {
        final FullDao dao = JdbcUtil.createDao(FullDao.class, newDataSource());

        assertNotNull(dao.prepareQuery("SELECT * FROM account"));
        assertNotNull(dao.prepareQuery("UPDATE account SET name = 'x'"));
        assertNotNull(dao.prepareQuery("DELETE FROM account"));
    }

    // The SQL gate of the prepare methods declared by DaoBase and UncheckedDaoBase, as their Javadoc describes it: a
    // statement that starts as a SELECT but writes is not a read, and an INSERT that can overwrite a row is treated like
    // an UPDATE.
    @Test
    public void prepareGate_selectThatWritesOrInsertThatCanOverwriteRows_isRejectedByEveryGatedOverload() throws SQLException {
        final DataSource ds = newDataSource();
        final List<String> writingSelects = List.of("SELECT * INTO account_copy FROM account",
                "WITH gone AS (DELETE FROM account RETURNING id) SELECT id FROM gone");
        final List<String> overwritingInserts = List.of("INSERT INTO account(id, name) VALUES (1, 'a') ON DUPLICATE KEY UPDATE name = 'b'",
                "INSERT INTO account(id, name) VALUES (1, 'a') ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name",
                "INSERT OR REPLACE INTO account(id, name) VALUES (1, 'a')", "REPLACE INTO account(id, name) VALUES (1, 'a')",
                "MERGE INTO account (id, name) KEY (id) VALUES (1, 'a')");
        final String addingInsert = "INSERT INTO account(id, name) VALUES (1, 'a') ON CONFLICT DO NOTHING";

        for (final DaoBase<Account, ?> readOnlyDao : List.<DaoBase<Account, ?>> of(JdbcUtil.createDao(RoCrudDao.class, ds),
                JdbcUtil.createDao(UncheckedAndCheckedReadOnlyDao.class, ds))) {
            for (final String sql : writingSelects) {
                assertRejectedByEveryGatedPrepare(readOnlyDao, sql);
            }

            assertRejectedByEveryGatedPrepare(readOnlyDao, addingInsert);
            assertNotNull(readOnlyDao.prepareQueryForLargeResult("SELECT * FROM account"));
            assertNotNull(readOnlyDao.prepareNamedQueryForLargeResult(com.landawn.abacus.query.ParsedSql.parse("SELECT * FROM account")));
        }

        for (final DaoBase<Account, ?> nonUpdateDao : List.<DaoBase<Account, ?>> of(JdbcUtil.createDao(NuCrudDao.class, ds),
                JdbcUtil.createDao(UncheckedNuCrudDao.class, ds))) {
            for (final String sql : writingSelects) {
                assertRejectedByEveryGatedPrepare(nonUpdateDao, sql);
            }

            for (final String sql : overwritingInserts) {
                assertRejectedByEveryGatedPrepare(nonUpdateDao, sql);
            }

            // An INSERT that only adds rows passes every gated overload.
            assertNotNull(nonUpdateDao.prepareQuery(addingInsert));
            assertNotNull(nonUpdateDao.prepareQueryForLargeResult(addingInsert));
            assertNotNull(nonUpdateDao.prepareNamedQuery(addingInsert));
            assertNotNull(nonUpdateDao.prepareNamedQuery(com.landawn.abacus.query.ParsedSql.parse(addingInsert)));
            assertNotNull(nonUpdateDao.prepareNamedQueryForLargeResult(addingInsert));
            assertNotNull(nonUpdateDao.prepareNamedQueryForLargeResult(com.landawn.abacus.query.ParsedSql.parse(addingInsert)));
        }
    }

    private static void assertRejectedByEveryGatedPrepare(final DaoBase<Account, ?> dao, final String sql) {
        final com.landawn.abacus.query.ParsedSql parsed = com.landawn.abacus.query.ParsedSql.parse(sql);

        assertThrows(UnsupportedOperationException.class, () -> dao.prepareQuery(sql), sql);
        assertThrows(UnsupportedOperationException.class, () -> dao.prepareQueryForLargeResult(sql), sql);
        assertThrows(UnsupportedOperationException.class, () -> dao.prepareNamedQuery(sql), sql);
        assertThrows(UnsupportedOperationException.class, () -> dao.prepareNamedQuery(parsed), sql);
        assertThrows(UnsupportedOperationException.class, () -> dao.prepareNamedQueryForLargeResult(sql), sql);
        assertThrows(UnsupportedOperationException.class, () -> dao.prepareNamedQueryForLargeResult(parsed), sql);
    }

    // ==================== Capability Composition Graph ====================

    @Test
    public void testConditionLevelComposition() {
        assertTrue(ReadOps.class.isAssignableFrom(Dao.class));
        assertTrue(InsertOps.class.isAssignableFrom(Dao.class));
        assertTrue(UpdateOps.class.isAssignableFrom(Dao.class));
        assertTrue(DeleteOps.class.isAssignableFrom(Dao.class));
        assertTrue(DaoBase.class.isAssignableFrom(ReadOps.class));
        assertTrue(DaoBase.class.isAssignableFrom(InsertOps.class));
        assertTrue(DaoBase.class.isAssignableFrom(UpdateOps.class));
        assertTrue(DaoBase.class.isAssignableFrom(DeleteOps.class));
        assertFalse(ReadOps.class.isAssignableFrom(InsertOps.class));
        assertFalse(ReadOps.class.isAssignableFrom(UpdateOps.class));
        assertFalse(ReadOps.class.isAssignableFrom(DeleteOps.class));
    }

    @Test
    public void testCrudLevelComposition() {
        assertTrue(Dao.class.isAssignableFrom(CrudDao.class));
        assertTrue(CrudReadOps.class.isAssignableFrom(CrudDao.class));
        assertTrue(CrudInsertOps.class.isAssignableFrom(CrudDao.class));
        assertTrue(CrudUpdateOps.class.isAssignableFrom(CrudDao.class));
        assertTrue(CrudDeleteOps.class.isAssignableFrom(CrudDao.class));
        assertTrue(CrudReadOps.class.isAssignableFrom(NonUpdateCrudDao.class));
        assertTrue(CrudInsertOps.class.isAssignableFrom(NonUpdateCrudDao.class));
        assertFalse(CrudUpdateOps.class.isAssignableFrom(NonUpdateCrudDao.class));
        assertFalse(CrudDeleteOps.class.isAssignableFrom(NonUpdateCrudDao.class));
        assertTrue(CrudReadOps.class.isAssignableFrom(ReadOnlyCrudDao.class));
        assertFalse(CrudInsertOps.class.isAssignableFrom(ReadOnlyCrudDao.class));
    }

    @Test
    public void testRestrictedVariantsOmitEveryMutatingCapability() {
        for (final Class<?> nonUpdate : new Class<?>[] { NonUpdateDao.class, NonUpdateCrudDao.class, UncheckedNonUpdateDao.class,
                UncheckedNonUpdateCrudDao.class }) {
            assertTrue(ReadOps.class.isAssignableFrom(nonUpdate), nonUpdate.getSimpleName());
            assertTrue(InsertOps.class.isAssignableFrom(nonUpdate), nonUpdate.getSimpleName());
            assertFalse(UpdateOps.class.isAssignableFrom(nonUpdate), nonUpdate.getSimpleName());
            assertFalse(DeleteOps.class.isAssignableFrom(nonUpdate), nonUpdate.getSimpleName());
            assertFalse(Dao.class.isAssignableFrom(nonUpdate), nonUpdate.getSimpleName());
        }

        for (final Class<?> readOnly : new Class<?>[] { ReadOnlyDao.class, ReadOnlyCrudDao.class, UncheckedReadOnlyDao.class,
                UncheckedReadOnlyCrudDao.class }) {
            assertTrue(ReadOps.class.isAssignableFrom(readOnly), readOnly.getSimpleName());
            assertFalse(InsertOps.class.isAssignableFrom(readOnly), readOnly.getSimpleName());
            assertFalse(UpdateOps.class.isAssignableFrom(readOnly), readOnly.getSimpleName());
            assertFalse(DeleteOps.class.isAssignableFrom(readOnly), readOnly.getSimpleName());
            assertFalse(NonUpdateDao.class.isAssignableFrom(readOnly), readOnly.getSimpleName());
        }

        assertTrue(UncheckedReadOps.class.isAssignableFrom(UncheckedNonUpdateDao.class));
        assertTrue(UncheckedInsertOps.class.isAssignableFrom(UncheckedNonUpdateDao.class));
        assertTrue(UncheckedCrudReadOps.class.isAssignableFrom(UncheckedNonUpdateCrudDao.class));
        assertTrue(UncheckedCrudInsertOps.class.isAssignableFrom(UncheckedNonUpdateCrudDao.class));
        assertFalse(UncheckedCrudUpdateOps.class.isAssignableFrom(UncheckedNonUpdateCrudDao.class));
        assertFalse(UncheckedCrudDeleteOps.class.isAssignableFrom(UncheckedNonUpdateCrudDao.class));
        assertTrue(UncheckedReadOps.class.isAssignableFrom(UncheckedReadOnlyDao.class));
        assertTrue(UncheckedCrudReadOps.class.isAssignableFrom(UncheckedReadOnlyCrudDao.class));
        assertFalse(UncheckedCrudInsertOps.class.isAssignableFrom(UncheckedReadOnlyCrudDao.class));

        for (final Class<?> helper : new Class<?>[] { ReadOnlyJoinEntityHelper.class, ReadOnlyCrudJoinEntityHelper.class,
                UncheckedReadOnlyJoinEntityHelper.class, UncheckedReadOnlyCrudJoinEntityHelper.class }) {
            assertTrue(JoinEntityReadOps.class.isAssignableFrom(helper), helper.getSimpleName());
            assertFalse(JoinEntityDeleteOps.class.isAssignableFrom(helper), helper.getSimpleName());
        }

        assertTrue(UncheckedJoinEntityReadOps.class.isAssignableFrom(UncheckedReadOnlyJoinEntityHelper.class));
        assertTrue(UncheckedCrudJoinEntityReadOps.class.isAssignableFrom(UncheckedReadOnlyCrudJoinEntityHelper.class));
        assertTrue(UncheckedJoinEntityReadOps.class.isAssignableFrom(UncheckedJoinEntityHelper.class));
        assertTrue(UncheckedJoinEntityDeleteOps.class.isAssignableFrom(UncheckedJoinEntityHelper.class));
    }

    @Test
    public void testGeneratedIdHooksBelongToInsertCapability() throws NoSuchMethodException {
        assertNotNull(CrudInsertOps.class.getDeclaredMethod("idExtractor"));
        assertNotNull(CrudInsertOps.class.getDeclaredMethod("generateId"));
        assertThrows(NoSuchMethodException.class, () -> CrudReadOps.class.getDeclaredMethod("idExtractor"));
        assertThrows(NoSuchMethodException.class, () -> CrudReadOps.class.getDeclaredMethod("generateId"));
        assertThrows(NoSuchMethodException.class, () -> ReadOnlyCrudDao.class.getMethod("idExtractor"));
        assertThrows(NoSuchMethodException.class, () -> ReadOnlyCrudDao.class.getMethod("generateId"));

        assertNotNull(UncheckedCrudInsertOps.class.getDeclaredMethod("generateId"));
        assertThrows(NoSuchMethodException.class, () -> UncheckedCrudReadOps.class.getDeclaredMethod("generateId"));
    }
}
