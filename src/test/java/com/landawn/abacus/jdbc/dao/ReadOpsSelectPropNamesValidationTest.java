package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;

/**
 * The by-condition reads taking {@code selectPropNames} reject a {@code null}, empty or blank element with
 * {@code IllegalArgumentException}, as their javadoc states.
 */
class ReadOpsSelectPropNamesValidationTest extends TestBase {
    private JdbcDataSource ds;
    private Connection keeper;

    @BeforeEach
    void openDatabase() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:select_prop_names_" + UUID.randomUUID());
        keeper = ds.getConnection();

        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("CREATE TABLE select_row(id BIGINT PRIMARY KEY, name VARCHAR)");
            stmt.execute("INSERT INTO select_row VALUES(1,'a'),(2,'b')");
        }
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        keeper.close();
    }

    @Table("select_row")
    public static class SelectRow {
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

    public interface SelectRowDao extends CrudDao<SelectRow, Long, SelectRowDao> {
    }

    public interface UncheckedSelectRowDao extends UncheckedCrudDao<SelectRow, Long, UncheckedSelectRowDao> {
    }

    interface Call {
        void run(Collection<String> selectPropNames) throws Exception;
    }

    private static List<Call> calls(final ReadOps<SelectRow, ?> dao) {
        final Condition cond = Filters.eq("id", 1L);
        final Condition ordered = Filters.expr("1 = 1 ORDER BY id");
        final Jdbc.RowMapper<Long> rowMapper = rs -> rs.getLong(1);
        final Jdbc.BiRowMapper<Long> biRowMapper = (rs, labels) -> rs.getLong(1);
        final Consumer<com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray> rowConsumer = row -> {
        };
        final List<Call> calls = new ArrayList<>();

        calls.add(names -> dao.findFirst(names, cond));
        calls.add(names -> dao.findFirst(names, cond, rowMapper));
        calls.add(names -> dao.findFirst(names, cond, biRowMapper));
        calls.add(names -> dao.findOnlyOne(names, cond));
        calls.add(names -> dao.findOnlyOne(names, cond, rowMapper));
        calls.add(names -> dao.query(names, cond));
        calls.add(names -> dao.list(names, cond));
        calls.add(names -> dao.list(names, cond, rowMapper));
        calls.add(names -> dao.list(names, cond, biRowMapper));
        calls.add(names -> dao.stream(names, cond).count());
        calls.add(names -> dao.stream(names, cond, rowMapper).count());
        // Only the first page is read: the no-op parameter setter would fetch it again forever.
        calls.add(names -> dao.paginate(names, ordered, 10, (q, page) -> {
        }).first());
        calls.add(names -> dao.forEach(names, cond, (Jdbc.RowConsumer) rs -> {
        }));
        calls.add(names -> dao.foreach(names, cond, rowConsumer));
        return calls;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void nullEmptyOrBlankSelectPropNameIsRejectedWithIllegalArgumentException(final boolean unchecked) throws Exception {
        final ReadOps<SelectRow, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedSelectRowDao.class, ds) : JdbcUtil.createDao(SelectRowDao.class, ds);
        final List<Call> calls = calls(dao);

        for (int i = 0; i < calls.size(); i++) {
            final Call call = calls.get(i);

            for (final Collection<String> names : List.of(Arrays.asList("id", null), List.of("id", ""), List.of("id", "  "))) {
                assertThrows(IllegalArgumentException.class, () -> call.run(names), "call #" + i + " with " + names);
            }

            // A valid selection runs.
            call.run(List.of("id", "name"));
        }

        assertEquals(1L, dao.findFirst(List.of("id"), Filters.eq("id", 1L)).get().getId());
    }

    private static List<Call> prepareCalls(final DaoBase<SelectRow, ?> dao) {
        final Condition cond = Filters.eq("id", 1L);
        final List<Call> calls = new ArrayList<>();

        calls.add(names -> dao.prepareQuery(names, cond).close());
        calls.add(names -> dao.prepareQueryForLargeResult(names, cond).close());
        calls.add(names -> dao.prepareNamedQuery(names, cond).close());
        calls.add(names -> dao.prepareNamedQueryForLargeResult(names, cond).close());
        return calls;
    }

    // The DaoBase/UncheckedDaoBase prepare*(selectPropNames, cond) builders validate the names as the ReadOps reads do, and
    // select all properties for a null or empty selection, as their javadoc states.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void prepareWithNullEmptyOrBlankSelectPropNameIsRejectedWithIllegalArgumentException(final boolean unchecked) throws Exception {
        final DaoBase<SelectRow, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedSelectRowDao.class, ds) : JdbcUtil.createDao(SelectRowDao.class, ds);
        final List<Call> calls = prepareCalls(dao);

        for (int i = 0; i < calls.size(); i++) {
            final Call call = calls.get(i);

            for (final Collection<String> names : List.of(Arrays.asList("id", null), List.of("id", ""), List.of("id", "  "))) {
                assertThrows(IllegalArgumentException.class, () -> call.run(names), "call #" + i + " with " + names);
            }

            assertThrows(IllegalArgumentException.class, () -> call.run(Arrays.asList((String) null)), "call #" + i);

            // A valid, a null and an empty selection run.
            call.run(List.of("id", "name"));
            call.run(null);
            call.run(List.of());
        }

        try (com.landawn.abacus.jdbc.PreparedQuery query = dao.prepareQuery(List.of(), Filters.eq("id", 2L))) {
            final SelectRow row = query.findOnlyOne(SelectRow.class).get();
            assertEquals(2L, row.getId());
            assertEquals("b", row.getName());
        }
    }
}
