package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.ImmutableList;

/**
 * {@code NamedQuery.setParameters(entity, names)} binds the names as they were when it was called, also for an
 * {@code ImmutableList} view of a mutable list; {@code setParameters(Object)} with a bean and a repeated parameter name
 * reuses the query's scratch value array across calls without retaining a value.
 */
class NamedQueryBeanNamesAndScratchTest extends TestBase {

    /** The names list a getter of {@link Item} mutates while it is read, or {@code null}. */
    static List<String> namesMutatedByGetter;

    /** Number of {@link Item#getId()} calls. */
    static int idReads;

    public static class Item {
        // WHY no field named id: a property backed by a field may be read from the field, bypassing the getter.
        private String key;
        private String name;

        public Item() {
        }

        Item(final String id, final String name) {
            this.key = id;
            this.name = name;
        }

        public String getId() {
            idReads++;

            if (namesMutatedByGetter != null) {
                namesMutatedByGetter.add("name");
            }

            return key;
        }

        public void setId(final String id) {
            this.key = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    private PreparedStatement stmt;

    @BeforeEach
    void setUp() throws SQLException {
        stmt = mock(PreparedStatement.class);
        when(stmt.getConnection()).thenReturn(mock(Connection.class));
        namesMutatedByGetter = null;
        idReads = 0;
    }

    @AfterEach
    void tearDown() {
        namesMutatedByGetter = null;
    }

    private static Object field(final Object target, final String name) throws ReflectiveOperationException {
        final Field f = NamedQuery.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    // An ImmutableList.wrap view of a list that a getter mutates during the binding: only the names listed at the call are
    // bound (the live view made the binding loop read a name that was never checked and fail with an index error).
    @Test
    void namesOfAnImmutableListViewAreFixedAtTheCall() throws SQLException {
        final List<String> backing = new ArrayList<>(List.of("id"));
        namesMutatedByGetter = backing;

        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET name = :name WHERE id = :id"))) {
            query.setParameters(new Item("1", "n"), ImmutableList.wrap(backing));
        }

        assertEquals(List.of("id", "name"), backing);
        verify(stmt).setString(2, "1");
        verify(stmt, never()).setString(eq(1), anyString());
    }

    @Test
    void namesOfAnUnmodifiedImmutableListAreBound() throws SQLException {
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET name = :name WHERE id = :id"))) {
            query.setParameters(new Item("1", "n"), ImmutableList.of("name", "id"));
        }

        verify(stmt).setString(1, "n");
        verify(stmt).setString(2, "1");
    }

    @Test
    void beanWithRepeatedNameReusesTheScratchValueArray() throws Exception {
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE a = :id OR b = :name OR c = :id"))) {
            query.setParameters((Object) new Item("x", "y"));
            final Object[] values = (Object[]) field(query, "repeatedNameValues");
            assertNotNull(values);
            assertNull(values[0], "the scratch array must not retain a bound value");
            assertNull(field(query, "repeatedNamePresent"), "a bean call borrows no presence flags");

            query.setParameters((Object) new Item("p", "q"));
            assertSame(values, field(query, "repeatedNameValues"));
            assertNull(values[0]);

            // Shared with setParameters(Map).
            query.setParameters(Map.of("id", "m", "name", "k"));
            assertSame(values, field(query, "repeatedNameValues"));
        }

        // Each bean's getter is read once per call, its value bound at both occurrences.
        assertEquals(2, idReads);
        verify(stmt).setString(1, "x");
        verify(stmt).setString(3, "x");
        verify(stmt).setString(2, "y");
        verify(stmt).setString(1, "p");
        verify(stmt).setString(3, "p");
        verify(stmt).setString(2, "q");
        verify(stmt).setString(1, "m");
        verify(stmt).setString(3, "m");
        verify(stmt, times(3)).setString(eq(1), anyString());
        verify(stmt, times(3)).setString(eq(3), anyString());
    }

    // A failing getter still puts the (cleared) scratch array back.
    @Test
    void beanWithRepeatedNameKeepsTheScratchArrayAfterAFailure() throws Exception {
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE a = :id OR b = :name OR c = :id"));
        query.setParameters((Object) new Item("x", "y"));
        final Object[] values = (Object[]) field(query, "repeatedNameValues");

        doThrow(new SQLException("bind failed")).when(stmt).setString(2, "q");

        assertThrows(SQLException.class, () -> query.setParameters((Object) new Item("p", "q")));

        assertSame(values, field(query, "repeatedNameValues"));
        assertNull(values[0], "the scratch array must not retain a bound value");
    }
}
