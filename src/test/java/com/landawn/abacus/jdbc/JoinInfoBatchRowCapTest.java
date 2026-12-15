package com.landawn.abacus.jdbc;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.function.BiFunction;

/**
 * The batch load of a join property keeps only as many rows per owner key as the property can take: the first row of the
 * result for a scalar property, two rows for a map property (so that a duplicate match is still rejected) and every row for a
 * collection. Each owner key is capped on its own.
 */
public class JoinInfoBatchRowCapTest extends TestBase {

    @Table("cap_child")
    public static class CapChild {
        private Long ownerId;
        private String label;

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    @Table("cap_owner")
    public static class CapOwner {
        @Id
        private long id;
        @JoinedBy("id = ownerId")
        private List<CapChild> children;
        @JoinedBy("id = ownerId")
        private CapChild firstChild;
        @JoinedBy("id = ownerId")
        private Map<Long, CapChild> childByOwner;

        public CapOwner() {
        }

        public CapOwner(final long id) {
            this.id = id;
        }

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public List<CapChild> getChildren() {
            return children;
        }

        public void setChildren(final List<CapChild> children) {
            this.children = children;
        }

        public CapChild getFirstChild() {
            return firstChild;
        }

        public void setFirstChild(final CapChild firstChild) {
            this.firstChild = firstChild;
        }

        public Map<Long, CapChild> getChildByOwner() {
            return childByOwner;
        }

        public void setChildByOwner(final Map<Long, CapChild> childByOwner) {
            this.childByOwner = childByOwner;
        }
    }

    private JdbcDataSource dataSource;

    @BeforeEach
    public void setUpDatabase() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:join_info_batch_row_cap_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = dataSource.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE cap_child (seq INT PRIMARY KEY, owner_id BIGINT, label VARCHAR(64))");
            JdbcUtil.executeUpdate(conn, "INSERT INTO cap_child VALUES (1, 1, 'r1'), (2, 2, 'only'), (3, 1, 'r2'), (4, 1, 'r3'), (5, 1, 'r4')");
        }
    }

    @AfterEach
    public void dropDatabase() throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            JdbcUtil.executeUpdate(conn, "DROP ALL OBJECTS");
        }
    }

    /**
     * Loads the property in one batch. The result is ordered by descending sequence, so the first row of the result for
     * owner 1 is the last one inserted.
     */
    private void loadBatch(final String propName, final List<CapOwner> owners) throws SQLException {
        final JoinInfo joinInfo = new JoinInfo(CapOwner.class, "cap_owner", propName, false);
        final Tuple2<BiFunction<Collection<String>, Integer, String>, Jdbc.BiParametersSetter<PreparedStatement, Collection<?>>> plan = joinInfo
                .batchSelectSqlPlan(PSC);
        final AtomicInteger fallbackQueries = new AtomicInteger();

        try (PreparedQuery query = JdbcUtil.prepareQuery(dataSource, plan._1.apply(null, owners.size()) + " ORDER BY seq DESC")) {
            query.setParameters(owners, plan._2);
            joinInfo.loadBatch(owners, query, subset -> {
                fallbackQueries.incrementAndGet();
                throw new AssertionError("exactly matching numeric keys need no verification query: " + subset);
            });
        } finally {
            assertEquals(0, fallbackQueries.get());
        }
    }

    @Test
    public void scalarPropertyTakesTheFirstRowOfTheResultForEachOwner() throws SQLException {
        final CapOwner many = new CapOwner(1);
        final CapOwner one = new CapOwner(2);
        final CapOwner none = new CapOwner(3);

        loadBatch("firstChild", List.of(many, one, none));

        assertEquals("r4", many.getFirstChild().getLabel());
        assertEquals(1L, many.getFirstChild().getOwnerId());
        assertEquals("only", one.getFirstChild().getLabel());
        assertNull(none.getFirstChild());
    }

    @Test
    public void mapPropertyRejectsMoreThanOneRowForAnOwner() throws SQLException {
        final CapOwner many = new CapOwner(1);
        final CapOwner one = new CapOwner(2);

        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> loadBatch("childByOwner", List.of(one, many)));
        assertTrue(e.getMessage().contains("childByOwner"), e.getMessage());
    }

    @Test
    public void mapPropertyAcceptsASingleRowPerOwner() throws SQLException {
        final CapOwner one = new CapOwner(2);
        final CapOwner none = new CapOwner(3);

        loadBatch("childByOwner", List.of(one, none));

        assertEquals(1, one.getChildByOwner().size());
        assertEquals("only", one.getChildByOwner().get(2L).getLabel());
        assertTrue(none.getChildByOwner().isEmpty());
    }

    @Test
    public void collectionPropertyKeepsEveryRowInResultOrder() throws SQLException {
        final CapOwner many = new CapOwner(1);
        final CapOwner one = new CapOwner(2);

        loadBatch("children", List.of(many, one));

        assertEquals(List.of("r4", "r3", "r2", "r1"), many.getChildren().stream().map(CapChild::getLabel).toList());
        assertEquals(List.of("only"), one.getChildren().stream().map(CapChild::getLabel).toList());
    }
}
