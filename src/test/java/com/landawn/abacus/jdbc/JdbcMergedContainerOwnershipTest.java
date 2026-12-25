package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.util.Holder;

class JdbcMergedContainerOwnershipTest extends TestBase {
    private final Array first = mock(Array.class);
    private final Array second = mock(Array.class);

    public static class Entity {
        @Id
        public Long id;
        private Object stored;

        public void setPayload(final Object value) {
            stored = Map.of("parts", new Object[] { null, value });
        }

        public Object getPayload() {
            return stored;
        }
    }

    public static final class WriteOnlyEntity extends Entity {
        @Override
        public Object getPayload() {
            throw new IllegalStateException("property cannot be read after assignment");
        }
    }

    public static final class CyclicEntity extends Entity {
        @Override
        public void setPayload(final Object value) {
            final Holder<Object> cycle = Holder.of(value);
            cycle.setValue(cycle);
            super.setPayload(cycle);
        }
    }

    private ResultSet repeatedId() throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(rows.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(2);
        when(meta.getColumnLabel(1)).thenReturn("id");
        when(meta.getColumnLabel(2)).thenReturn("payload");
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getLong(1)).thenReturn(7L);
        when(rows.getObject(1)).thenReturn(7L);
        when(rows.getObject(2)).thenReturn(first, second);
        return rows;
    }

    @Test
    void mapOfArraysMayStillHoldOneOfTheMergedHandles() throws SQLException {
        final var merged = Jdbc.ResultExtractor.toMergedList(Entity.class).apply(repeatedId());
        assertEquals(1, merged.size());
        final var parts = (Object[]) ((Map<?, ?>) merged.getFirst().getPayload()).get("parts");
        final Array retained = (Array) parts[1];
        assertTrue(retained == first || retained == second);
        verify(retained, never()).free();
        verify(retained == first ? second : first).free();
    }

    @Test
    void unreadableMappedPropertyPreventsGuessingWhichHandleWasRetained() throws SQLException {
        final var merged = Jdbc.ResultExtractor.toMergedList(WriteOnlyEntity.class).apply(repeatedId());
        assertEquals(1, merged.size());
        verify(first, never()).free();
        verify(second, never()).free();
    }

    @Test
    void cyclicHolderDoesNotRetainEitherReplacedLocator() throws SQLException {
        final var merged = Jdbc.ResultExtractor.toMergedList(CyclicEntity.class).apply(repeatedId());
        assertEquals(1, merged.size());
        verify(first).free();
        verify(second).free();
    }
}
