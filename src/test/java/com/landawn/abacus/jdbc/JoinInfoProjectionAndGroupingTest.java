package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.query.Dsl;

import lombok.Data;

@Tag("2025")
class JoinInfoProjectionAndGroupingTest {
    @Data
    public static class Owner {
        private long id;
        private BigDecimal code;
        @JoinedBy("id=JoinInfoProjectionAndGroupingTest$Link.ownerId, JoinInfoProjectionAndGroupingTest$Link.targetId=id")
        private List<Target> linked;
        @JoinedBy("code")
        private Target first;
        @JoinedBy("code")
        private Map<BigDecimal, Target> byCode;
        @JoinedBy("code")
        private List<Target> all;
    }

    @Data
    @Table(name = "\"links FROM archive\"", alias = "j")
    public static class Link {
        private long ownerId;
        private long targetId;
    }

    @Data
    @Table(name = "\"targets FROM ?, ?, ?\"", alias = "t")
    public static class Target {
        private long id;
        private BigDecimal code;
        private String label;
    }

    public static class Parent {
        public long id;
        @JoinedBy("id=JoinInfoProjectionAndGroupingTest$NamedLink.ownerId, JoinInfoProjectionAndGroupingTest$NamedLink.childId=id")
        public List<NamedChild> named;
        @JoinedBy("id=JoinInfoProjectionAndGroupingTest$BareLink.ownerId, JoinInfoProjectionAndGroupingTest$BareLink.childId=id")
        public List<BareChild> bare;
        @JoinedBy("id=ownerId")
        public List<Child> direct;
        @JoinedBy("id=JoinInfoProjectionAndGroupingTest$ChildLink.ownerId, JoinInfoProjectionAndGroupingTest$ChildLink.childId=id")
        public List<Child> linked;
    }

    @Table(name = "child", alias = "\"c.c\"")
    public static class NamedChild {
        @Column("\"ref.id\"")
        public long id;
        public String label;
    }

    @Table(name = "links", alias = "\"j.j\"")
    public static class NamedLink {
        @Column("\"owner.id\"")
        public long ownerId;
        @Column("\"child\"\"s.id\"")
        public long childId;
    }

    @Table("PUBLIC.child")
    public static class BareChild {
        @Column("\"ref.id\"")
        public long id;
        public String label;
    }

    @Table("\"PUBLIC\".links")
    public static class BareLink {
        @Column("\"owner.id\"")
        public long ownerId;
        @Column("\"child\"\"s.id\"")
        public long childId;
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "named", "bare" })
    void dotsInQuotedColumnsOrAliasesAreNotQualificationSeparators(final String property) throws SQLException {
        final Parent one = new Parent();
        one.id = 1;
        final Parent two = new Parent();
        two.id = 2;
        final JoinInfo info = new JoinInfo(Parent.class, "parents", property, false);
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
             Statement schema = connection.createStatement()) {
            schema.execute("CREATE TABLE child (\"ref.id\" BIGINT, label VARCHAR)");
            schema.execute("CREATE TABLE links (\"owner.id\" BIGINT, \"child\"\"s.id\" BIGINT)");
            schema.execute("INSERT INTO child VALUES (10,'a'), (20,'b'), (30,'c')");
            schema.execute("INSERT INTO links VALUES (1,10), (2,20), (3,30)");

            final var select = info.batchSelectSqlPlan(Dsl.PSC);
            for (final List<String> columns : List.of(List.<String> of(), List.of("label"))) {
                final String sql = select._1.apply(columns, 2);
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    select._2.accept(statement, List.of(one, two));
                    try (ResultSet rows = statement.executeQuery()) {
                        final Map<Long, String> byOwner = new LinkedHashMap<>();
                        while (rows.next()) {
                            byOwner.put(rows.getLong(3), rows.getString("label"));
                        }
                        assertEquals(Map.of(1L, "a", 2L, "b"), byOwner, sql);
                    }
                }
            }
            final var delete = info.batchDeleteSqlPlan(Dsl.PSC);
            try (PreparedStatement statement = connection.prepareStatement(delete._1.apply(2))) {
                delete._3.accept(statement, List.of(one, two));
                assertEquals(2, statement.executeUpdate());
            }
        }
    }

    @Table(name = "\"child\\\"", alias = "c")
    public static class Child {
        public long id;
        public long ownerId;
    }

    @Table(name = "\"link\\\"", alias = "j")
    public static class ChildLink {
        public long ownerId;
        public long childId;
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "direct", "linked" })
    void backslashAtTheEndOfAQuotedNameDoesNotEscapeTheClosingQuote(final String property) throws SQLException {
        final Parent first = new Parent();
        first.id = 1;
        final Parent second = new Parent();
        second.id = 2;
        final List<Parent> parents = List.of(first, second);
        final JoinInfo info = new JoinInfo(Parent.class, "parents", property, false);
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
             Statement schema = connection.createStatement()) {
            schema.execute("CREATE TABLE \"child\\\" (id BIGINT, owner_id BIGINT)");
            schema.execute("CREATE TABLE \"link\\\" (owner_id BIGINT, child_id BIGINT)");
            schema.execute("INSERT INTO \"child\\\" VALUES (10, 1), (20, 2), (30, 3)");
            schema.execute("INSERT INTO \"link\\\" VALUES (1, 10), (2, 20), (3, 30)");

            final var select = info.batchSelectSqlPlan(Dsl.PSC);
            try (PreparedStatement statement = connection.prepareStatement(select._1.apply(null, parents.size()))) {
                select._2.accept(statement, parents);
                try (ResultSet rows = statement.executeQuery()) {
                    final List<Long> ids = new ArrayList<>();
                    while (rows.next()) {
                        ids.add(rows.getLong("id"));
                    }
                    assertEquals(List.of(10L, 20L), ids.stream().sorted().toList());
                }
            }
            final var delete = info.batchDeleteSqlPlan(Dsl.PSC);
            try (PreparedStatement statement = connection.prepareStatement(delete._1.apply(parents.size()))) {
                delete._3.accept(statement, parents);
                assertEquals(2, statement.executeUpdate());
            }
        }
    }

    @Tag("integration")
    @Test
    void quotedIdentifiersDoNotSplitTheFromClauseOrReplacePlaceholderText() throws SQLException {
        final JoinInfo info = new JoinInfo(Owner.class, "owners", "linked", false);
        final Owner one = new Owner();
        one.setId(1);
        final Owner two = new Owner();
        two.setId(2);
        final List<Owner> owners = List.of(one, two);
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
             Statement schema = connection.createStatement()) {
            schema.execute("CREATE TABLE \"links FROM archive\" (owner_id BIGINT, target_id BIGINT)");
            schema.execute("CREATE TABLE \"targets FROM ?, ?, ?\" (id BIGINT, code DECIMAL, label VARCHAR)");
            schema.execute("INSERT INTO \"links FROM archive\" VALUES (1, 10), (2, 20)");
            schema.execute("INSERT INTO \"targets FROM ?, ?, ?\" VALUES (10, 10, 'one'), (20, 20, 'two')");

            final var select = info.batchSelectSqlPlan(Dsl.PSC);
            for (final List<String> columns : List.of(List.<String> of(), List.of("label"))) {
                final String sql = select._1.apply(columns, owners.size());
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    select._2.accept(statement, owners);
                    try (ResultSet rows = statement.executeQuery()) {
                        final Map<Long, String> byOwner = new LinkedHashMap<>();
                        while (rows.next()) {
                            byOwner.put(rows.getLong(rows.getMetaData().getColumnCount()), rows.getString("label"));
                        }
                        assertEquals(Map.of(1L, "one", 2L, "two"), byOwner, sql);
                    }
                }
            }

            final var delete = info.batchDeleteSqlPlan(Dsl.PSC);
            try (PreparedStatement statement = connection.prepareStatement(delete._1.apply(owners.size()))) {
                delete._3.accept(statement, owners);
                assertEquals(2, statement.executeUpdate());
            }
        }
    }

    @Test
    void emptyOwnerCollectionValidatesJoinedRowsWithoutReadingOrGroupingKeys() {
        final JoinInfo join = new JoinInfo(Owner.class, "owners", "all", false);
        final Target target = new Target() {
            @Override
            public BigDecimal getCode() {
                throw new AssertionError("An unused join key was read");
            }
        };
        assertDoesNotThrow(() -> join.setJoinPropEntities(List.of(), List.of(target)));
        assertDoesNotThrow(() -> join.setJoinPropEntities(List.of(), (Collection<?>) null));
        assertThrows(IllegalArgumentException.class, () -> join.setJoinPropEntities(List.of(), Arrays.asList(target, null)));
    }

    @Test
    void scalarAndMapAssociationsNeedOnlyABoundedPrefixOfANormalizedGroup() {
        final Owner owner = new Owner();
        owner.setCode(BigDecimal.ONE);
        final Target target = new Target();
        final List<Object> many = new AbstractList<>() {
            @Override
            public Object get(final int index) {
                assertTrue(index < 2, "The rest of this group is irrelevant to a scalar or map association");
                return target;
            }

            @Override
            public int size() {
                return 100_000;
            }
        };

        final Map<Object, List<Object>> groups = Map.of(new BigDecimal("1.00"), many);
        new JoinInfo(Owner.class, "owners", "first", false).setJoinPropEntities(List.of(owner), groups);
        assertSame(target, owner.getFirst());
        final JoinInfo byCode = new JoinInfo(Owner.class, "owners", "byCode", false);
        assertThrows(IllegalArgumentException.class, () -> byCode.setJoinPropEntities(List.of(owner), groups));
    }

    @Test
    void duplicateRowsPreserveTheFirstScalarAndAllCollectionEntriesButRejectAMap() {
        final Owner owner = new Owner();
        owner.setCode(BigDecimal.ONE);
        final Target first = new Target();
        first.setCode(new BigDecimal("1.00"));
        final Target second = new Target();
        second.setCode(new BigDecimal("1.0"));
        final List<Target> rows = List.of(first, second, first);
        new JoinInfo(Owner.class, "owners", "first", false).setJoinPropEntities(List.of(owner), rows);
        assertSame(first, owner.getFirst());
        new JoinInfo(Owner.class, "owners", "all", false).setJoinPropEntities(List.of(owner), rows);
        assertEquals(rows, owner.getAll());
        final JoinInfo byCode = new JoinInfo(Owner.class, "owners", "byCode", false);
        assertThrows(IllegalArgumentException.class, () -> byCode.setJoinPropEntities(List.of(owner), rows));
        final Map<Object, List<Object>> split = new LinkedHashMap<>();
        split.put(first.getCode(), List.of(first));
        split.put(second.getCode(), List.of(second));
        assertThrows(IllegalArgumentException.class, () -> byCode.setJoinPropEntities(List.of(owner), split));
    }
}
