package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.condition.Condition;

/**
 * {@code batchGet(ids, selectPropNames, batchSize)} forwards its selection to {@code list(selectPropNames, cond)}, a
 * differently named proxy call. An application override of {@code list} may edit that selection, as an override of the
 * same-named inner overload may (see {@code DaoForwardedCollectionMutabilityTest}), whether or not a cache scope made the
 * proxy capture the arguments of {@code batchGet} first.
 */
@Tag("integration")
class DaoImplForwardedSelectionMutabilityTest extends TestBase {

    @Table(name = "fwd_sel_item")
    public static final class Item {
        @Id
        public long id;
        public String name;
    }

    public interface FilteringDao extends CrudDao<Item, Long, FilteringDao> {
        // Never reads the name, which batchGet forwards to this method in its selection.
        @Override
        default List<Item> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            selectPropNames.remove("name");
            return prepareQuery(selectPropNames, cond).list(Item.class);
        }
    }

    private JdbcDataSource dataSource;
    private Connection keeper;

    @BeforeEach
    void createTable() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:forwarded_selection_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        keeper = dataSource.getConnection();
        try (Statement statement = keeper.createStatement()) {
            statement.execute("CREATE TABLE fwd_sel_item (id BIGINT PRIMARY KEY, name VARCHAR(40))");
            statement.execute("INSERT INTO fwd_sel_item VALUES (1, 'first'), (2, 'second')");
        }
    }

    @AfterEach
    void dropDatabase() throws SQLException {
        try (Statement statement = keeper.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
        } finally {
            keeper.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void anOverrideOfListMayEditTheSelectionForwardedByBatchGet(final boolean cacheScope) throws SQLException {
        final FilteringDao dao = JdbcUtil.createDao(FilteringDao.class, dataSource);

        try (var scope = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
            final List<Item> items = dao.batchGet(List.of(1L, 2L), new ArrayList<>(List.of("id", "name")), 10);

            assertEquals(2, items.size());
            for (final Item item : items) {
                assertNull(item.name);
            }
        }
    }
}
