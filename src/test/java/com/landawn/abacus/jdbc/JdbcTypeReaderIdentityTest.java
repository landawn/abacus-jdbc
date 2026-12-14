package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.type.Type;

@Tag("base-test")
class JdbcTypeReaderIdentityTest {
    @Test
    void equalTypesRetainTheirOwnJdbcConversions() throws SQLException {
        final Type<String> first = new PrefixedString("first:");
        final Type<String> second = new PrefixedString("second:");
        assertEquals(first, second, "AbstractType equality does not include conversion settings");

        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("one");
        when(rs.getString(2)).thenReturn("two");

        final Jdbc.ColumnGetter<String> getter = Jdbc.ColumnGetter.forType(first);
        final Jdbc.RowMapper<String> mapper = Jdbc.Columns.ColumnOne.get(first);
        assertEquals("first:two", getter.get(rs, 2));
        assertEquals("first:one", mapper.apply(rs));
        assertEquals("second:two", Jdbc.ColumnGetter.forType(second).get(rs, 2));
        assertEquals("second:one", Jdbc.Columns.ColumnOne.get(second).apply(rs));
        assertSame(getter, Jdbc.ColumnGetter.forType(first));
        assertSame(mapper, Jdbc.Columns.ColumnOne.get(first));
    }

    @Test
    void standardGetterDoesNotOverrideCustomStringReader() throws SQLException {
        final Type<String> custom = new PrefixedString("converted:");
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("value");

        assertSame(Jdbc.ColumnGetter.GET_STRING, Jdbc.ColumnGetter.forType(String.class));
        final Jdbc.ColumnGetter<String> getter = Jdbc.ColumnGetter.forType(custom);
        assertNotSame(Jdbc.ColumnGetter.GET_STRING, getter);
        assertEquals("converted:value", getter.get(rs, 1));
    }

    @Test
    void columnGetter_reusesTheReaderPublishedWhileWaitingForTheCacheLock() throws Exception {
        final Type<String> type = new PrefixedString("shared:");
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("value");
        final var pool = Jdbc.class.getDeclaredField("COLUMN_GETTER_POOL");
        pool.setAccessible(true);

        final var lookup = new FutureTask<>(() -> Jdbc.ColumnGetter.forType(type));
        final Thread waiting = new Thread(lookup, "column-getter-lookup");
        final Jdbc.ColumnGetter<String> first;
        try {
            // Hold the miss lock until the other caller has attempted its first lookup.
            synchronized (pool.get(null)) {
                waiting.start();
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (waiting.isAlive() && waiting.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                assertEquals(Thread.State.BLOCKED, waiting.getState());
                first = Jdbc.ColumnGetter.forType(type);
            }

            assertSame(first, lookup.get(5, TimeUnit.SECONDS));
            assertEquals("shared:value", first.get(rs, 1));
        } finally {
            lookup.cancel(true);
            waiting.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    private static final class PrefixedString extends AbstractType<String> {
        private final String prefix;

        PrefixedString(final String prefix) {
            super("String");
            this.prefix = prefix;
        }

        @Override
        public Class<String> javaType() {
            return String.class;
        }

        @Override
        public String stringOf(final String value) {
            return value;
        }

        @Override
        public String valueOf(final String value) {
            return prefix + value;
        }

        @Override
        public String get(final ResultSet rs, final int columnIndex) throws SQLException {
            return valueOf(rs.getString(columnIndex));
        }
    }
}
