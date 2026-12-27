package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.StringReader;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.AbstractList;
import java.util.List;
import java.util.Optional;
import java.util.RandomAccess;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.u;

@Tag("2025")
class JdbcCollectionHolderTest {

    // Advancing the row changes the inner holder even when the enclosing optional is immutable.
    private static class LazyRow extends AbstractList<Object> {
        private final Holder<Object> shared = new Holder<>();
        private final Object[] values;

        LazyRow(final Object... values) {
            this.values = values;
        }

        @Override
        public Object get(final int index) {
            shared.setValue(values[index]);
            return switch (index) {
                case 0 -> Optional.of(shared);
                case 1 -> Holder.of(shared);
                case 2 -> u.Nullable.of(u.Optional.of(shared));
                default -> shared;
            };
        }

        @Override
        public int size() {
            return values.length;
        }
    }

    private static final class IndexedRow extends LazyRow implements RandomAccess {
        IndexedRow(final Object... values) {
            super(values);
        }
    }

    @Test
    void positionalCollectionCapturesEachValueAndItsBindingType() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final StringReader text = new StringReader("body");
        final LazyRow row = new LazyRow(42, text, null, "last");

        JdbcUtil.setParameters(ParsedSql.parse("SELECT ?, ?, ?, ?"), statement, new Object[] { row });

        verify(statement).setInt(1, 42);
        verify(statement).setCharacterStream(2, text);
        verify(statement).setObject(3, null);
        verify(statement).setString(4, "last");
    }

    @Test
    void indexedBatchRowsCaptureNestedHoldersBeforeAdvancingAndReusingTheBuffer() throws SQLException {
        final Connection connection = mock(Connection.class);
        final PreparedStatement statement = mock(PreparedStatement.class);
        final String sql = "INSERT INTO t VALUES (?, ?, ?)";
        when(connection.prepareStatement(sql)).thenReturn(statement);

        try (PreparedStatement batch = JdbcUtil.prepareBatchStmt(connection, sql, List.of(new IndexedRow("one", 2, 3), new IndexedRow(4, "five", 6)))) {
            verify(batch).setString(1, "one");
            verify(batch).setInt(2, 2);
            verify(batch).setInt(3, 3);
            verify(batch).setInt(1, 4);
            verify(batch).setString(2, "five");
            verify(batch).setInt(3, 6);
            verify(batch, times(2)).addBatch();
        }
    }

    @Test
    void aCyclicValueCannotBeHiddenByAdvancingTheRow() {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final Holder<Object> cyclic = new Holder<>();
        cyclic.setValue(cyclic);
        final LazyRow row = new LazyRow(cyclic, "later");
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.setParameters(ParsedSql.parse("SELECT ?, ?"), statement, new Object[] { row }));
        verifyNoInteractions(statement);
    }
}
