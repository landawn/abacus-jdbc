package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.u.Optional;

/**
 * A DAO without a data source (a custom implementation or a delegating double) runs its reads through
 * {@code DaoUtil.callPinned} unpinned. A single-row upsert needs no transaction there and runs without one,
 * instead of failing with {@code IllegalArgumentException: 'ds' cannot be null}. An upsert of several rows is
 * documented to share one transaction, which cannot be opened without a data source: it must fail before any
 * statement runs rather than silently lose its all-or-nothing scope.
 */
public class DaoUtilExecuteUpsertTest extends TestBase {

    interface NoSourceDao extends Dao<Item, NoSourceDao> {
    }

    interface NoSourceCrudDao extends CrudDao<Item, Long, NoSourceCrudDao> {
    }

    interface NoSourceUncheckedCrudDao extends UncheckedCrudDao<Item, Long, NoSourceUncheckedCrudDao> {
    }

    public static final class Item {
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

    @Test
    public void singleRowUpsertRunsWithoutTransactionWhenDaoHasNoDataSource() throws SQLException {
        final NoSourceDao dao = Mockito.mock(NoSourceDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(null).when(dao).dataSource();
        final Condition cond = Mockito.mock(Condition.class);
        final Item item = new Item();
        item.setName("a");

        when(dao.findOnlyOne(cond)).thenReturn(Optional.empty());
        Mockito.doNothing().when(dao).save(item);

        assertSame(item, dao.upsert(item, cond));
        verify(dao).save(item);
    }

    @Test
    public void multiRowUpsertFailsBeforeAnyStatementWhenDaoHasNoDataSource() throws SQLException {
        final NoSourceDao dao = Mockito.mock(NoSourceDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(null).when(dao).dataSource();
        final AtomicBoolean ran = new AtomicBoolean();

        final IllegalStateException e = assertThrows(IllegalStateException.class, () -> DaoUtil.executeUpsert(dao, true, () -> {
            ran.set(true);
            return "done";
        }));
        assertTrue(e.getMessage().contains("dataSource()"), e.getMessage());
        assertFalse(ran.get());

        assertEquals("single", DaoUtil.executeUpsert(dao, false, () -> "single"));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    @SuppressWarnings("deprecation")
    public void batchUpsertOfSeveralEntitiesFailsBeforeAnyStatementWhenDaoHasNoDataSource(final boolean unchecked) {
        final CrudDao<Item, Long, ?> dao = unchecked ? Mockito.mock(NoSourceUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS)
                : Mockito.mock(NoSourceCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(null).when(dao).dataSource();
        Mockito.doReturn(Item.class).when(dao).targetEntityClass();
        final Item first = new Item();
        first.setId(1L);
        final Item second = new Item();
        second.setId(2L);

        assertThrows(IllegalStateException.class, () -> dao.batchUpsert(List.of(first, second)));

        // Neither the lookup nor a write was attempted.
        final Set<String> statements = Set.of("list", "exists", "findOnlyOne", "batchInsert", "batchUpdate", "update", "insert", "save");
        for (final Invocation invocation : Mockito.mockingDetails(dao).getInvocations()) {
            assertFalse(statements.contains(invocation.getMethod().getName()), invocation.toString());
        }
    }
}
