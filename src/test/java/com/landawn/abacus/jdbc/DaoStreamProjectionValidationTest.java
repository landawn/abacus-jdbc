package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;

/**
 * A DAO without a configured dialect defers a query whose literal needs JDBC metadata. The projection
 * that needs no dialect is still checked when the stream is created.
 */
@Tag("2025")
class DaoStreamProjectionValidationTest {
    @Table("projection_node")
    public static class Node {
        @Id
        private Long id;
        private String name;
        private Node parent;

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

        public Node getParent() {
            return parent;
        }

        public void setParent(final Node parent) {
            this.parent = parent;
        }
    }

    public interface NodeDao extends CrudDao<Node, Long, NodeDao> {
    }

    private java.sql.Connection keepAlive;
    private DataSource source;
    private NodeDao dao;

    @BeforeEach
    void openDatabase() throws SQLException {
        final JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:stream_projection_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        keepAlive = h2.getConnection();
        try (var statement = keepAlive.createStatement()) {
            statement.execute("CREATE TABLE projection_node (id BIGINT PRIMARY KEY, name VARCHAR(32))");
            statement.execute("INSERT INTO projection_node (id, name) VALUES (1, 'a'), (2, 'b')");
        }
        source = spy(h2);
        dao = JdbcUtil.createDao(NodeDao.class, source);
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        try (var statement = keepAlive.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
        } finally {
            keepAlive.close();
        }
    }

    @Test
    void aRejectedProjectionFailsWhenADeferredStreamIsCreated() throws SQLException {
        final List<String> projection = List.of("id", "parent");
        // Without a comment the query is built immediately, and the builder rejects the sub-entity.
        assertThrows(IllegalArgumentException.class, () -> dao.stream(projection, Filters.expr("id > 0")));
        for (final Condition deferred : List.of(Filters.expr("id > 0 -- note\n AND id < 9"),
                Filters.and(Filters.eq("name", "a"), Filters.expr("id > 0 /* x */")))) {
            // Previously this projection failed only on the first read when the condition needed the dialect.
            final var failure = assertThrows(IllegalArgumentException.class, () -> dao.stream(projection, deferred));
            assertTrue(failure.getMessage().contains("parent"), failure.getMessage());
            assertThrows(IllegalArgumentException.class, () -> dao.stream(projection, deferred, rs -> rs.getLong(1)));
        }
        verify(source, times(0)).getConnection();
    }

    @Test
    void aValidProjectionStillDefersTheConditionUntilTheFirstRead() throws SQLException {
        final Condition deferred = Filters.expr("id > 0 -- note\n AND id < 2");
        try (var rows = dao.stream(List.of("id", "name"), deferred)) {
            verify(source, times(0)).getConnection();
            final List<Node> nodes = rows.toList();
            assertEquals(1, nodes.size());
            assertEquals("a", nodes.get(0).getName());
        }
        try (var ids = dao.stream(List.of("name"), deferred, rs -> rs.getString(1))) {
            assertEquals(List.of("a"), ids.toList());
        }
    }
}
