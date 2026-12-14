package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;

/** A DAO extension can propagate a checked SQL failure even across a method that narrows its throws clause. */
@Tag("base-test")
class UncheckedCrudDaoSqlFailureTest {

    private final Row row = new Row();
    private final SQLException failure = new SQLException("delegate failed", "40001");
    private final Answer<Object> failDelegate = invocation -> {
        throw failure;
    };

    @ParameterizedTest(name = "CRUD = {0}")
    @ValueSource(booleans = { true, false })
    void upsert_condition_propagatesLookupFailureWithoutInserting(final boolean crud) {
        final UncheckedDao<Row, ?> dao = crud ? mock(Crud.class, CALLS_REAL_METHODS) : mock(Plain.class, CALLS_REAL_METHODS);
        final Condition condition = Filters.eq("id", row.id);
        doReturn(mock(DataSource.class)).when(dao).dataSource();
        doAnswer(failDelegate).when(dao).findOnlyOne(condition);

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.upsert(row, condition)).getCause());
        verify(dao, never()).save(row);
        if (dao instanceof final Crud withId) {
            verify(withId, never()).insert(row);
        }
    }

    @ParameterizedTest(name = "CRUD = {0}")
    @ValueSource(booleans = { true, false })
    void upsert_matchProperties_restoresOuterMatchContextAfterDelegateFailure(final boolean crud) throws SQLException {
        final UncheckedDao<Row, ?> dao = crud ? mock(Crud.class, CALLS_REAL_METHODS) : mock(Plain.class, CALLS_REAL_METHODS);
        final Condition outer = Filters.eq("id", row.id);
        doReturn(Row.class).when(dao).targetEntityClass();
        doAnswer(invocation -> {
            final Condition inner = invocation.getArgument(1);
            assertEquals(Set.of("name"), DaoUtil.upsertMatchPropNames(dao, inner));
            assertEquals(List.of("id"), DaoUtil.upsertMatchPropNames(dao, outer));
            throw failure;
        }).when(dao).upsert(same(row), any(Condition.class));

        DaoUtil.withUpsertMatchPropNames(dao, outer, List.of("id"), () -> {
            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.upsert(row, List.of("name"))).getCause());
            assertEquals(List.of("id"), DaoUtil.upsertMatchPropNames(dao, outer));
            return null;
        });
        assertNull(DaoUtil.upsertMatchPropNames(dao, outer));
    }

    @Test
    void upsert_inferredId_preservesCheckedDelegateFailure() {
        final Crud dao = mock(Crud.class, CALLS_REAL_METHODS);
        doAnswer(failDelegate).when(dao).upsert(row, List.of("id"));

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.upsert(row)).getCause());
    }

    @Test
    void batchUpsert_inferredId_forwardsBatchSizeAndPreservesCheckedDelegateFailure() {
        final Crud dao = mock(Crud.class, CALLS_REAL_METHODS);
        final List<Row> rows = List.of(row);
        doAnswer(failDelegate).when(dao).batchUpsert(rows, List.of("id"), 3);

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.batchUpsert(rows, 3)).getCause());
    }

    @Test
    void refresh_defaultSelection_preservesCheckedDelegateFailure() {
        final Crud dao = mock(Crud.class, CALLS_REAL_METHODS);
        doAnswer(failDelegate).when(dao).refresh(same(row), anyCollection());

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.refresh(row)).getCause());
    }

    @Test
    void batchRefresh_defaultSelection_forwardsBatchSizeAndPreservesCheckedDelegateFailure() {
        final Crud dao = mock(Crud.class, CALLS_REAL_METHODS);
        final List<Row> rows = List.of(row);
        doAnswer(failDelegate).when(dao).batchRefresh(same(rows), anyCollection(), eq(3));

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.batchRefresh(rows, 3)).getCause());
    }

    private interface Plain extends UncheckedDao<Row, Plain> {
    }

    private interface Crud extends UncheckedCrudDao<Row, Long, Crud> {
    }

    public static final class Row {
        @Id
        public Long id = 5L;
        public String name = "first";
    }
}
