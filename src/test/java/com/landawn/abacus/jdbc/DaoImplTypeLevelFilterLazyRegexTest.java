package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.PatternSyntaxException;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.PerfLog;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.annotation.SqlLogEnabled;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.util.Tuple.Tuple3;

/**
 * A type-level {@code filter()} entry (of {@code @Handler}, {@code @PerfLog}, {@code @SqlLogEnabled}, {@code @CacheResult},
 * {@code @RefreshCache}) is a case-insensitive name prefix or a regex, tested in order up to the first match; its regex
 * is compiled only when a method reaches it, as in 4.10.0. During 4.10.1 development every entry was compiled when the
 * DAO was created, so an entry that is no valid regex failed {@code createDao} even when no method reached it.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DaoImplTypeLevelFilterLazyRegexTest extends TestBase {

    static final List<String> handledMethods = new CopyOnWriteArrayList<>();

    private final JdbcDataSource h2 = new JdbcDataSource();
    private Connection keeper;

    @BeforeAll
    void setUp() throws SQLException {
        h2.setURL("jdbc:h2:mem:lazy_filter_regex_" + UUID.randomUUID());
        keeper = h2.getConnection();

        try (Statement st = keeper.createStatement()) {
            st.execute("CREATE TABLE lazy_filter_row (id BIGINT PRIMARY KEY, a INT)");
            st.execute("INSERT INTO lazy_filter_row (id, a) VALUES (1, 1)");
        }
    }

    @AfterAll
    void tearDown() throws SQLException {
        keeper.close();
    }

    @BeforeEach
    void clear() {
        handledMethods.clear();
    }

    @Test
    void unreachedInvalidRegexEntriesDoNotFailCreateDao() throws SQLException {
        final UnreachedInvalidEntryDao dao = assertDoesNotThrow(
                () -> JdbcUtil.createDao(UnreachedInvalidEntryDao.class, h2, JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build()));

        assertEquals(1, dao.countRows());
    }

    @Test
    void reachedInvalidRegexEntryStillFailsCreateDao() {
        final Throwable e = assertThrows(Throwable.class, () -> JdbcUtil.createDao(ReachedInvalidEntryDao.class, h2));

        assertTrue(hasCause(e, PatternSyntaxException.class), String.valueOf(e));
    }

    @Test
    void prefixAndRegexEntriesAreTestedInOrder() throws SQLException {
        final OrderedEntryDao dao = JdbcUtil.createDao(OrderedEntryDao.class, h2);

        assertEquals(1, dao.countRows());
        assertEquals(1, dao.listCount());
        assertEquals(1, dao.selectRows());

        // "countRows" matches the regex after a prefix no method has, "listCount" its prefix (case-insensitively);
        // "selectRows" matches neither.
        assertEquals(List.of("countRows", "listCount"), handledMethods);
    }

    private static boolean hasCause(Throwable e, final Class<? extends Throwable> type) {
        for (; e != null; e = e.getCause()) {
            if (type.isInstance(e)) {
                return true;
            }
        }

        return false;
    }

    @Table("lazy_filter_row")
    public static class LazyFilterRow {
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

    public static class RecordingHandler implements Jdbc.Handler<DaoBase> {
        @Override
        public void beforeInvoke(final DaoBase proxy, final Object[] args,
                final Tuple3<Method, com.landawn.abacus.util.ImmutableList<Class<?>>, Class<?>> methodSignature) {
            handledMethods.add(methodSignature._1.getName());
        }
    }

    // Every method matches ".*" (after a prefix none has), so no method reaches the entry after it, which is no valid regex.
    @Handler(filter = { "zzzNoSuchMethod", ".*", "get(" })
    @PerfLog(filter = { ".*", "get(" })
    @SqlLogEnabled(filter = { ".*", "[" })
    // Disabled: an enabled @CacheResult matching every method rejects the void ones as not cacheable (the method-level one
    // keeps @RefreshCache legal).
    @CacheResult(enabled = false, filter = { ".*", "count(" })
    @RefreshCache(filter = { ".*", "update(" })
    public interface UnreachedInvalidEntryDao extends NonUpdateCrudDao<LazyFilterRow, Long, UnreachedInvalidEntryDao> {
        @CacheResult(enabled = true)
        @Query("SELECT COUNT(*) FROM lazy_filter_row")
        int countRows() throws SQLException;
    }

    // A method not starting with "countRows" reaches "(".
    @PerfLog(filter = { "countRows", "(" })
    public interface ReachedInvalidEntryDao extends Dao<LazyFilterRow, ReachedInvalidEntryDao> {
        @Query("SELECT COUNT(*) FROM lazy_filter_row")
        int countRows() throws SQLException;
    }

    @Handler(impl = RecordingHandler.class, filter = { "zzzNoSuchMethod", "count[A-Z].*", "LISTC" })
    public interface OrderedEntryDao extends Dao<LazyFilterRow, OrderedEntryDao> {
        @Query("SELECT COUNT(*) FROM lazy_filter_row")
        int countRows() throws SQLException;

        @Query("SELECT COUNT(*) FROM lazy_filter_row")
        int listCount() throws SQLException;

        @Query("SELECT COUNT(*) FROM lazy_filter_row")
        int selectRows() throws SQLException;
    }
}
