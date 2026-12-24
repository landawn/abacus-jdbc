package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.BindList;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.dao.Dao;

/** Routing, cache callbacks and SQL rendering must all use the captured {@code @BindList} values. */
@Tag("integration")
class DaoImplBindListArraySnapshotTest extends TestBase {

    private JdbcDataSource dataSource;
    private ItemDao dao;

    @BeforeEach
    void createTable() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:bindlist_array_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        execute("CREATE TABLE bind_list_item (id INT PRIMARY KEY, name VARCHAR(20))");
        execute("INSERT INTO bind_list_item VALUES (1, 'a'), (2, 'b'), (3, 'c')");
        dao = JdbcUtil.createDao(ItemDao.class, dataSource);
    }

    @AfterEach
    void dropDatabase() throws SQLException {
        execute("SHUTDOWN");
    }

    @Test
    void aPrimitiveArrayBindsItsOriginalValues() throws SQLException {
        final int[] ids = { 1, 2 };

        assertEquals(List.of(1, 2), dao.listByIds(ids, columnAfter(() -> ids[1] = 3)));
        assertArrayEquals(new int[] { 1, 3 }, ids); // The caller's own array is neither replaced nor restored.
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
        RoutedDao.ROUTE.set(() -> {
            ids[1] = 3;
            return dataSource;
        });
        try {
            final RoutedDao routed = JdbcUtil.createDao(RoutedDao.class, dataSource);
            ids[1] = 2;
            assertEquals(List.of(1, 2), routed.listByIds(ids));
            assertEquals(3, ids[1]);
        } finally {
            RoutedDao.ROUTE.remove();
        }
    }

    interface RoutedDao extends Dao<Item, RoutedDao> {
        ThreadLocal<java.util.function.Supplier<DataSource>> ROUTE = new ThreadLocal<>();

        @Override
        default DataSource dataSource() {
            return ROUTE.get().get();
        }

        @Query("SELECT id FROM bind_list_item WHERE id IN ({ids}) ORDER BY id")
        List<Integer> listByIds(@BindList("ids") int[] ids) throws SQLException;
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

    /** A fragment that runs {@code action} when the SQL is expanded. */
    private static Object columnAfter(final Runnable action) {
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

    interface ItemDao extends Dao<Item, ItemDao> {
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
    public static class Item {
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
}
