package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateCrudDao;

/**
 * A {@code @RefreshCache} write whose arguments cannot be serialized into a cache key ({@code JdbcUtil.createCacheKey}
 * returns {@code null}) still invalidates the table's cached results through its fallback key (method, encoded table
 * segment, DAO id). The table segment of that key is encoded as in a regular key, so a table name containing the key
 * separator {@code #} or the escape character {@code %} still names the table.
 */
public class DaoImplRefreshFallbackCacheKeyTest extends TestBase {

    private static final String TABLE = "\"fb#cache%tbl\"";

    private JdbcDataSource dataSource;
    private Connection keeper;

    @BeforeEach
    void createDatabase() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:dao_impl_refresh_fallback_" + System.nanoTime());
        keeper = dataSource.getConnection();

        try (Statement st = keeper.createStatement()) {
            st.execute("CREATE TABLE " + TABLE + " (id BIGINT PRIMARY KEY, name VARCHAR(64))");
        }
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        keeper.close();
    }

    private void updateBehindTheCache(final String name) throws SQLException {
        try (Statement st = keeper.createStatement()) {
            st.execute("UPDATE " + TABLE + " SET name = '" + name + "' WHERE id = 1");
        }
    }

    @Test
    void writeWithoutSerializableCacheKey_invalidatesTheEncodedTableOutsideAndInsideTransaction() throws SQLException {
        final List<String> refreshKeys = new CopyOnWriteArrayList<>();
        final Jdbc.DaoCache delegate = Jdbc.DaoCache.createByMap();
        final Jdbc.DaoCache recordingCache = Mockito.mock(Jdbc.DaoCache.class, Mockito.withSettings().defaultAnswer(inv -> {
            if (inv.getMethod().getName().equals("update")) {
                refreshKeys.add(inv.getArgument(0));
            }

            return inv.getMethod().invoke(delegate, inv.getArguments());
        }));

        final FallbackKeyDao dao = JdbcUtil.createDao(FallbackKeyDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().targetTableName(TABLE).cache(recordingCache).build());

        dao.insertRaw(1L, "initial");
        assertEquals("initial", dao.findCachedName(1L));
        updateBehindTheCache("v2");
        assertEquals("initial", dao.findCachedName(1L), "served from the cache");

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            // The write's arguments cannot be serialized: no cache key for it.
            jdbcUtil.when(() -> JdbcUtil.createCacheKey(anyString(), argThat(name -> name != null && name.contains("insertRaw")), anyString(), any(), any()))
                    .thenReturn(null);

            refreshKeys.clear();
            dao.insertRaw(2L, "second");

            assertEquals(1, refreshKeys.size(), refreshKeys.toString());
            final String fallbackKey = refreshKeys.get(0);
            final String[] segments = fallbackKey.split(JdbcUtil.CACHE_KEY_SEPARATOR, -1);
            // method # encoded table # DAO id # (no argument segment)
            assertEquals(4, segments.length, fallbackKey);
            assertTrue(segments[0].endsWith("insertRaw"), fallbackKey);
            assertEquals(JdbcUtil.encodeCacheKeySegment(TABLE), segments[1], fallbackKey);
            assertEquals("", segments[3], fallbackKey);
            assertEquals("v2", dao.findCachedName(1L), "the fallback key invalidated the encoded table");

            // Inside a JdbcUtil transaction: invalidated once the transaction has committed.
            updateBehindTheCache("v3");
            assertEquals("v2", dao.findCachedName(1L), "served from the cache");

            try (SqlTransaction tran = JdbcUtil.beginTransaction(dataSource)) {
                dao.insertRaw(3L, "third");
                tran.commit();
            }

            assertEquals("v3", dao.findCachedName(1L), "the fallback key invalidated the encoded table after the commit");
        }

        assertNull(dao.findCachedName(99L));
    }

    @CacheResult(enabled = true)
    public interface FallbackKeyDao extends UncheckedNonUpdateCrudDao<FbRow, Long, FallbackKeyDao> {
        @Query("SELECT name FROM \"fb#cache%tbl\" WHERE id = :id")
        String findCachedName(@Bind("id") long id);

        @RefreshCache
        @Query("INSERT INTO \"fb#cache%tbl\" (id, name) VALUES (:id, :name)")
        int insertRaw(@Bind("id") long id, @Bind("name") String name);
    }

    @Table("fb_row")
    public static class FbRow {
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
