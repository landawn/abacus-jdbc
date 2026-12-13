package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CancellationException;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.DaoImplJoinEntityArgumentCheckTest.CheckedOwnerDao;
import com.landawn.abacus.jdbc.DaoImplJoinEntityArgumentCheckTest.Item;
import com.landawn.abacus.jdbc.DaoImplJoinEntityArgumentCheckTest.ItemDao;
import com.landawn.abacus.jdbc.DaoImplJoinEntityArgumentCheckTest.Owner;
import com.landawn.abacus.jdbc.DaoImplJoinEntityArgumentCheckTest.OwnerDao;
import com.landawn.abacus.jdbc.dao.UncheckedDao;
import com.landawn.abacus.query.Filters;

class DaoImplJoinStatementFailureTest extends TestBase {
    @Tag("integration")
    @Test
    void registeringAnUncheckedChildKeepsStatementFailuresCheckedForCheckedJoins() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_statement_" + System.nanoTime());

        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            // Only the child table is missing. Selecting the owners succeeds.
            statement.execute("CREATE TABLE jac_owner (id BIGINT PRIMARY KEY, name VARCHAR(32))");
            statement.execute("INSERT INTO jac_owner VALUES (1, 'first'), (2, 'second')");
            final CheckedOwnerDao checked = JdbcUtil.createDao(CheckedOwnerDao.class, ds);
            final OwnerDao unchecked = JdbcUtil.createDao(OwnerDao.class, ds);
            final Owner first = checked.getOrNull(1L);
            final List<Owner> owners = List.of(first, checked.getOrNull(2L));
            final SQLException original = assertThrows(SQLException.class, () -> checked.loadJoinEntities(first, "items"));

            JdbcUtil.createDao(ItemDao.class, ds);
            final SQLException failure = assertThrows(SQLException.class, () -> checked.loadJoinEntities(first, Item.class));
            assertEquals(original.getSQLState(), failure.getSQLState());
            assertThrows(SQLException.class, () -> checked.getOrNull(1L, Item.class));
            assertThrows(SQLException.class, () -> checked.batchGet(List.of(1L, 2L), Item.class));
            assertThrows(SQLException.class, () -> checked.loadJoinEntities(List.of(first), "items"));
            assertThrows(SQLException.class, () -> checked.deleteJoinEntities(first, Item.class));
            assertThrows(SQLException.class, () -> checked.deleteJoinEntities(List.of(first), "items"));
            assertThrows(SQLException.class, () -> checked.deleteJoinEntities(owners, "items"));
            assertThrows(SQLException.class, () -> checked.loadJoinEntities(first, List.of("items"), Runnable::run));

            final UncheckedSQLException wrapped = assertThrows(UncheckedSQLException.class, () -> unchecked.getOrNull(1L, Item.class));
            assertEquals(original.getSQLState(), wrapped.getCause().getSQLState());
            assertThrows(UncheckedSQLException.class, () -> unchecked.deleteJoinEntities(owners, Item.class));

            // Lazy parent queries always report a failure while loading a child through the unchecked API.
            try (var rows = checked.stream(null, Item.class, Filters.eq("id", 1L))) {
                assertEquals(original.getSQLState(), assertThrows(UncheckedSQLException.class, rows::toList).getCause().getSQLState());
            }
            try (var rows = unchecked.stream(null, List.<Class<?>> of(Item.class), Filters.eq("id", 2L))) {
                assertEquals(original.getSQLState(), assertThrows(UncheckedSQLException.class, rows::toList).getCause().getSQLState());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void uncheckedReadOverloadsTranslateAStatementFailureExactlyOnce(final boolean translated) {
        final OwnerDao dao = mock(OwnerDao.class, CALLS_REAL_METHODS);
        final SQLException failure = new SQLException("cannot read parent", "42000");
        final List<String> columns = null;
        final List<Class<?>> classes = List.of(Item.class);
        final List<Long> ids = List.of(1L, 2L);
        final var condition = Filters.eq("id", 1L);
        final Answer<?> fail = failingStatement(failure, translated);

        // Inject at the boundary between the shared checked defaults and the proxy's SQL implementation.
        doAnswer(fail).when(dao).findFirst(columns, condition);
        doAnswer(fail).when(dao).findOnlyOne(columns, condition);
        doAnswer(fail).when(dao).list(columns, condition);
        doAnswer(fail).when(dao).getOrNull(1L);
        doAnswer(fail).when(dao).getOrNull(1L, columns);
        doAnswer(fail).when(dao).batchGet(ids, columns, 2);

        assertTranslated(failure, () -> dao.findFirst(columns, Item.class, condition), () -> dao.findFirst(columns, classes, condition),
                () -> dao.findFirst(columns, true, condition), () -> dao.findOnlyOne(columns, Item.class, condition),
                () -> dao.findOnlyOne(columns, classes, condition), () -> dao.findOnlyOne(columns, true, condition),
                () -> dao.list(columns, Item.class, condition), () -> dao.list(columns, classes, condition), () -> dao.list(columns, true, condition));
        assertTranslated(failure, () -> dao.getOrNull(1L, Item.class), () -> dao.getOrNull(1L, true), () -> dao.getOrNull(1L, columns, Item.class),
                () -> dao.getOrNull(1L, columns, classes), () -> dao.getOrNull(1L, columns, true), () -> dao.batchGet(ids, columns, Item.class, 2),
                () -> dao.batchGet(ids, columns, classes, 2), () -> dao.batchGet(ids, columns, true, 2));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void uncheckedJoinOverloadsTranslateAChildStatementFailureExactlyOnce(final boolean translated) {
        final OwnerDao dao = mock(OwnerDao.class, CALLS_REAL_METHODS);
        doReturn(OwnerDao.class).when(dao).targetDaoInterface();
        doReturn(Owner.class).when(dao).targetEntityClass();
        doReturn("jac_owner").when(dao).targetTableName();
        doReturn(mock(DataSource.class)).when(dao).dataSource();
        final Owner owner = new Owner();
        owner.setId(1L);
        final List<Owner> owners = List.of(owner);
        final List<String> joins = List.of("items");
        final SQLException failure = new SQLException("cannot access child", "42000");
        final Answer<?> fail = failingStatement(failure, translated);
        doAnswer(fail).when(dao).loadJoinEntities(owner, "items", null);
        doAnswer(fail).when(dao).loadJoinEntities(owners, "items", null);
        doAnswer(fail).when(dao).deleteJoinEntities(owner, "items");
        doAnswer(fail).when(dao).deleteJoinEntities(owners, "items");

        assertTranslated(failure, () -> dao.loadJoinEntities(owner, Item.class), () -> dao.loadJoinEntities(owners, Item.class),
                () -> dao.loadJoinEntities(owner, joins), () -> dao.loadJoinEntities(owners, joins), () -> dao.loadJoinEntities(owner, joins, Runnable::run),
                () -> dao.loadJoinEntities(owners, joins, Runnable::run), () -> dao.loadAllJoinEntities(owner), () -> dao.loadAllJoinEntities(owners),
                () -> dao.loadAllJoinEntities(owner, Runnable::run), () -> dao.loadAllJoinEntities(owners, Runnable::run));
        assertTranslated(failure, () -> dao.loadJoinEntitiesIfAbsent(owner, Item.class), () -> dao.loadJoinEntitiesIfAbsent(owners, Item.class),
                () -> dao.loadJoinEntitiesIfAbsent(owner, "items"), () -> dao.loadJoinEntitiesIfAbsent(owners, "items"),
                () -> dao.loadJoinEntitiesIfAbsent(owner, joins), () -> dao.loadJoinEntitiesIfAbsent(owners, joins),
                () -> dao.loadJoinEntitiesIfAbsent(owner, joins, Runnable::run), () -> dao.loadJoinEntitiesIfAbsent(owners, joins, Runnable::run),
                () -> dao.loadAllJoinEntitiesIfAbsent(owner), () -> dao.loadAllJoinEntitiesIfAbsent(owners),
                () -> dao.loadAllJoinEntitiesIfAbsent(owner, Runnable::run), () -> dao.loadAllJoinEntitiesIfAbsent(owners, Runnable::run));
        assertTranslated(failure, () -> dao.deleteJoinEntities(owner, Item.class), () -> dao.deleteJoinEntities(owners, Item.class),
                () -> dao.deleteJoinEntities(owner, joins), () -> dao.deleteJoinEntities(owners, joins),
                () -> dao.deleteJoinEntities(owner, joins, Runnable::run), () -> dao.deleteJoinEntities(owners, joins, Runnable::run),
                () -> dao.deleteAllJoinEntities(owner), () -> dao.deleteAllJoinEntities(owners), () -> dao.deleteAllJoinEntities(owner, Runnable::run),
                () -> dao.deleteAllJoinEntities(owners, Runnable::run));
    }

    private static Answer<?> failingStatement(final SQLException failure, final boolean translated) {
        return invocation -> {
            if (translated) {
                throw new UncheckedSQLException(failure);
            }
            throw failure;
        };
    }

    private static void assertTranslated(final SQLException failure, final Runnable... calls) {
        for (final Runnable call : calls) {
            assertSame(failure, assertThrows(UncheckedSQLException.class, call::run).getCause());
        }
    }

    @Test
    void checkedJoinPreservesTheDriverExceptionAndFailuresSuppressedByTheChild() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final SQLException failure = new SQLException("cannot prepare");
        when(ds.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenThrow(failure);
        final CheckedOwnerDao parent = JdbcUtil.createDao(CheckedOwnerDao.class, ds);
        JdbcUtil.createDao(DecoratingItemDao.class, ds);
        final Owner owner = new Owner();
        owner.setId(1L);

        assertSame(failure, assertThrows(SQLException.class, () -> parent.loadJoinEntities(owner, "items")));
        assertEquals(1, failure.getSuppressed().length);
        assertInstanceOf(CancellationException.class, failure.getSuppressed()[0]);
    }

    @Test
    void uncheckedChildStillTranslatesConnectionAcquisitionForEitherParent() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final SQLException failure = new SQLException("no connection", "08001");
        when(ds.getConnection()).thenThrow(failure);
        final CheckedOwnerDao checked = JdbcUtil.createDao(CheckedOwnerDao.class, ds);
        final OwnerDao unchecked = JdbcUtil.createDao(OwnerDao.class, ds);
        JdbcUtil.createDao(ItemDao.class, ds);
        final Owner owner = new Owner();
        owner.setId(1L);

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> checked.loadJoinEntities(owner, "items")).getCause());
        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> checked.deleteJoinEntities(owner, "items")).getCause());
        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> unchecked.loadJoinEntities(owner, "items")).getCause());
    }

    interface DecoratingItemDao extends UncheckedDao<Item, DecoratingItemDao> {
        @Override
        default PreparedQuery prepareQuery(final String sql) {
            try {
                return UncheckedDao.super.prepareQuery(sql);
            } catch (final UncheckedSQLException e) {
                e.addSuppressed(new CancellationException("child cleanup"));
                throw e;
            }
        }
    }
}
