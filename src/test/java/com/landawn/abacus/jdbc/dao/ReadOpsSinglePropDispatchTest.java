package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.stream.Stream;

/**
 * {@code list(singleSelectPropName, cond)} and {@code stream(singleSelectPropName, cond)} dispatch through the
 * three-argument single-property overload, as 4.10.0 did, so a DAO interface overriding that overload is honored.
 */
class ReadOpsSinglePropDispatchTest extends TestBase {

    @Table("spd_row")
    public static class SpdRow {
        @Id
        private long id;
        private String code;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }
    }

    public interface PlainDao extends CrudDao<SpdRow, Long, PlainDao> {
    }

    public interface UncheckedPlainDao extends UncheckedCrudDao<SpdRow, Long, UncheckedPlainDao> {
    }

    public interface OverridingDao extends CrudDao<SpdRow, Long, OverridingDao> {
        @SuppressWarnings("unchecked")
        @Override
        default <R> List<R> list(final String singleSelectPropName, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper) {
            return (List<R>) List.of("list-override:" + singleSelectPropName);
        }

        @SuppressWarnings("unchecked")
        @Override
        default <R> Stream<R> stream(final String singleSelectPropName, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper) {
            return (Stream<R>) Stream.of("stream-override:" + singleSelectPropName);
        }
    }

    public interface UncheckedOverridingDao extends UncheckedCrudDao<SpdRow, Long, UncheckedOverridingDao> {
        @SuppressWarnings("unchecked")
        @Override
        default <R> List<R> list(final String singleSelectPropName, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper) {
            return (List<R>) List.of("list-override:" + singleSelectPropName);
        }

        @SuppressWarnings("unchecked")
        @Override
        default <R> Stream<R> stream(final String singleSelectPropName, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper) {
            return (Stream<R>) Stream.of("stream-override:" + singleSelectPropName);
        }
    }

    private static final Condition ALL = Filters.gt("id", 0L);

    private JdbcDataSource ds;

    @BeforeEach
    void setUp() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:single_prop_dispatch_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE spd_row (id BIGINT PRIMARY KEY, code VARCHAR(20))");
            st.execute("INSERT INTO spd_row (id, code) VALUES (1, 'a'), (2, 'b')");
        }
    }

    // WHY: DB_CLOSE_DELAY=-1 keeps the uniquely named in-memory database for the life of the JVM; without the
    // shutdown every test invocation left one behind.
    @AfterEach
    void tearDown() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("SHUTDOWN");
        }
    }

    @Test
    void checked_twoArgumentOverloadsUseTheOverriddenThreeArgumentOverload() throws SQLException {
        final OverridingDao dao = JdbcUtil.createDao(OverridingDao.class, ds);

        assertEquals(List.of("list-override:code"), dao.list("code", ALL));

        try (Stream<Object> s = dao.stream("code", ALL)) {
            assertEquals(List.of("stream-override:code"), s.toList());
        }
    }

    @Test
    void unchecked_twoArgumentOverloadsUseTheOverriddenThreeArgumentOverload() {
        final UncheckedOverridingDao dao = JdbcUtil.createDao(UncheckedOverridingDao.class, ds);

        assertEquals(List.of("list-override:code"), dao.list("code", ALL));

        try (Stream<Object> s = dao.stream("code", ALL)) {
            assertEquals(List.of("stream-override:code"), s.toList());
        }
    }

    // The argument checks of the two-argument overloads still come first: the override is not reached.
    @Test
    void validationPrecedesTheOverride() {
        final OverridingDao checked = JdbcUtil.createDao(OverridingDao.class, ds);
        final UncheckedOverridingDao unchecked = JdbcUtil.createDao(UncheckedOverridingDao.class, ds);

        assertThrows(IllegalArgumentException.class, () -> checked.list(" ", ALL));
        assertThrows(IllegalArgumentException.class, () -> checked.list("code", (Condition) null));
        assertThrows(IllegalArgumentException.class, () -> checked.stream((String) null, ALL));
        assertThrows(IllegalArgumentException.class, () -> checked.stream("code", (Condition) null));
        assertThrows(IllegalArgumentException.class, () -> unchecked.list("", ALL));
        assertThrows(IllegalArgumentException.class, () -> unchecked.list("code", (Condition) null));
        assertThrows(IllegalArgumentException.class, () -> unchecked.stream(" ", ALL));
    }

    // Without an override the values are read from the database as before.
    @Test
    void withoutOverride_valuesAreReadFromTheDatabase() throws SQLException {
        final PlainDao checked = JdbcUtil.createDao(PlainDao.class, ds);
        final UncheckedPlainDao unchecked = JdbcUtil.createDao(UncheckedPlainDao.class, ds);

        assertEquals(List.of("a", "b"), checked.<String> list("code", ALL).stream().sorted().toList());
        assertEquals(List.of("a", "b"), unchecked.<String> list("code", ALL).stream().sorted().toList());

        try (Stream<String> s = checked.stream("code", ALL)) {
            assertEquals(List.of("a", "b"), s.sorted().toList());
        }

        try (Stream<String> s = unchecked.stream("code", ALL)) {
            assertEquals(List.of("a", "b"), s.sorted().toList());
        }
    }
}
