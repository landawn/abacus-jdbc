package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.NamingPolicy;

import lombok.Getter;
import lombok.Setter;

@org.junit.jupiter.api.Tag("2025")
class DaoColumnMappingRegressionTest {
    @Getter
    @Setter
    public static class KeyBean {
        @Id
        @Column("SEQ_NO")
        private Long userId;
        @Column("DB_OTHER")
        private Long other;
    }

    @Getter
    @Setter
    public static class Composite extends KeyBean {
        @Id
        private Long part;
    }

    @Getter
    @Setter
    public static class Key {
        private Long userId;
        private Long part;
    }

    @Test
    void mappedIdsTakePrecedenceAndOtherGeneratedPropertiesAreIgnored() throws SQLException {
        final var single = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, KeyBean.class, NamingPolicy.SNAKE_CASE, Long.class)._1;
        final var composite = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, Composite.class, NamingPolicy.SNAKE_CASE, EntityId.class)._1;
        final var bean = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, Composite.class, NamingPolicy.SNAKE_CASE, Key.class)._1;
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement();
             ResultSet results = statement.executeQuery("SELECT 11, 22, 33")) {
            assertTrue(results.next());
            assertEquals(11L, single.apply(results, List.of("USER_ID")));
            assertEquals(11L, single.apply(results, List.of("KeyBean.userId")));
            assertNull(single.apply(results, List.of("other")));
            assertTrue(((EntityId) composite.apply(results, List.of("other"))).keySet().isEmpty());
            assertEquals(Long.valueOf(11), (Long) ((EntityId) composite.apply(results, List.of("USER_ID"))).get("userId"));
            final List<String> labels = List.of("userId", "SEQ_NO", "part");
            final EntityId id = (EntityId) composite.apply(results, labels);
            assertEquals(Long.valueOf(22), (Long) id.get("userId"));
            final Key key = (Key) bean.apply(results, labels);
            assertEquals(22L, key.getUserId());
            assertEquals(33L, key.getPart());
        }
    }

    private static final String COLUMN = "a_very_long_physical_column_name_that_must_be_resolved_through_the_column_map_"
            + "even_when_its_mixed_case_spelling_exceeds_the_property_lookup_length_limit";

    @Getter
    @Setter
    @Table("amounts")
    public static class Amount {
        @Id
        private long id;
        private Long aB;
        @Column(COLUMN)
        private Long total;
    }

    interface Checked extends CrudDao<Amount, Long, Checked> {
    }

    interface Unchecked extends UncheckedCrudDao<Amount, Long, Unchecked> {
    }

    @Test
    void expressionsUseJdbcResultTypesAndLongColumnAliasesUseMappedTypes() throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE amounts(id BIGINT PRIMARY KEY, a DECIMAL(10,2), b DECIMAL(10,2), " + COLUMN + " INTEGER)");
            statement.execute("INSERT INTO amounts VALUES(1, 10.50, 3.25, 41)");
            final Checked checked = JdbcUtil.createDao(Checked.class, source);
            final Unchecked unchecked = JdbcUtil.createDao(Unchecked.class, source);
            final var where = Filters.gt("id", 0);
            final String spelling = "A" + COLUMN.substring(1);
            assertEquals(List.of(new BigDecimal("7.25")), checked.list("a - b", where));
            assertEquals(List.of(new BigDecimal("7.25")), unchecked.list("a - b", where));
            assertEquals(List.of(41L), checked.list(spelling, where));
            assertEquals(List.of(41L), unchecked.list(spelling, where));
            try (var stream = checked.stream(spelling, where)) {
                assertEquals(List.of(41L), stream.toList());
            }
        }
    }
}
