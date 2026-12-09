package com.landawn.abacus.jdbc;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.EntityId;

/**
 * {@link NamedQuery#setParameters(Map)} and its {@code EntityId} twin match names with {@code containsKey} before reading a
 * value, so a name absent from the source is left untouched even when {@code get} would return a default; each distinct
 * name is read once, also when it occurs in several placeholders.
 */
class NamedQueryContainsKeyBindingTest extends TestBase {

    /** A map whose {@code get} returns a default for a missing key, like a Groovy/Spring defaulting map. */
    private static final class DefaultingMap extends HashMap<String, Object> {
        private static final long serialVersionUID = 1L;

        @Override
        public Object get(final Object key) {
            final Object value = super.get(key);
            return value == null && !containsKey(key) ? "default" : value;
        }
    }

    @Test
    void defaultingMapLeavesAbsentNameUntouched() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("select * from t where a = :a and b = :b"));

        query.setParameters(Map.of("a", 1, "b", 2));

        final DefaultingMap partial = new DefaultingMap();
        partial.put("a", 10);
        query.setParameters(partial);

        verify(stmt).setInt(1, 1);
        verify(stmt).setInt(1, 10);
        verify(stmt).setInt(2, 2);
        // The absent "b" keeps its earlier binding instead of being overwritten with the map's default.
        verify(stmt, never()).setString(anyInt(), anyString());
    }

    @Test
    void defaultingMapLeavesAbsentRepeatedNameUntouched() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("select * from t where a = :id or b = :id or c = :c"));

        final DefaultingMap partial = new DefaultingMap();
        partial.put("c", 3);
        query.setParameters(partial);

        verify(stmt).setInt(3, 3);
        verify(stmt, never()).setString(anyInt(), anyString());
    }

    @Test
    void entityIdWithRepeatedPlaceholderAbsentKeyLeavesBothUnbound() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("select * from t where a = :id or b = :id"));
        final EntityId entityId = mock(EntityId.class);
        when(entityId.containsKey("id")).thenReturn(false);
        when(entityId.get("id")).thenReturn("default");

        query.setParameters(entityId);

        verify(entityId, never()).get("id");
        verifyNoInteractions(stmt);
    }

    @Test
    void entityIdWithRepeatedPlaceholderPresentKeyBindsBothWithSingleRead() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("select * from t where a = :id or b = :id"));
        final EntityId entityId = mock(EntityId.class);
        when(entityId.containsKey("id")).thenReturn(true);
        when(entityId.get("id")).thenReturn(7);

        query.setParameters(entityId);

        verify(entityId, times(1)).containsKey("id");
        verify(entityId, times(1)).get("id");
        verify(stmt).setInt(1, 7);
        verify(stmt).setInt(2, 7);
    }

    @Test
    void mapWithRepeatedPlaceholderReadsEachDistinctNameOnce() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("select * from t where a = :id or b = :id"));
        @SuppressWarnings("unchecked")
        final Map<String, Object> parameters = mock(Map.class);
        when(parameters.containsKey("id")).thenReturn(true);
        when(parameters.get("id")).thenReturn(5);

        query.setParameters(parameters);

        verify(parameters, times(1)).containsKey("id");
        verify(parameters, times(1)).get("id");
        verify(stmt).setInt(1, 5);
        verify(stmt).setInt(2, 5);
    }
}
