package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

@Tag("base-test")
class PositionalBindingsTest {
    private final PreparedStatement statement = mock(PreparedStatement.class);

    @Test
    void addList_mixedArraysAndCollections_bindInOrderFromTheRequestedIndex() throws SQLException {
        try (PreparedQuery query = new PreparedQuery(statement)) {
            final PositionalBindings bindings = new PositionalBindings(query, 3);
            bindings.addList(null);
            bindings.addList(new int[0]);
            assertEquals(3, bindings.nextIndex());

            bindings.addList(new long[] { Long.MIN_VALUE, Long.MAX_VALUE });
            bindings.addList(new double[] { -0.0, 1.5 });
            bindings.addList(new int[] { 41 });
            bindings.addList(new String[] { null, "text" });
            bindings.addList(new Object[] { 17, null, 19L });
            bindings.addList(new boolean[] { true, false });
            bindings.addList(List.of("tail"));
            bindings.finish();

            assertEquals(16, bindings.nextIndex());
            final InOrder order = inOrder(statement);
            order.verify(statement).setLong(3, Long.MIN_VALUE);
            order.verify(statement).setLong(4, Long.MAX_VALUE);
            order.verify(statement).setDouble(5, -0.0);
            order.verify(statement).setDouble(6, 1.5);
            order.verify(statement).setInt(7, 41);
            order.verify(statement).setString(8, null);
            order.verify(statement).setString(9, "text");
            order.verify(statement).setInt(10, 17);
            order.verify(statement).setObject(11, null);
            order.verify(statement).setLong(12, 19L);
            order.verify(statement).setBoolean(13, true);
            order.verify(statement).setBoolean(14, false);
            order.verify(statement).setString(15, "tail");
            order.verifyNoMoreInteractions();
        }
    }

    @Test
    void addList_afterAStream_defersEvenPrimitiveArraysAndReplaysTheSource() throws Exception {
        final PositionalBindings bindings = new PositionalBindings(statement);
        final byte[] payload = { 0, 1, -1 };
        final InputStream input = new ByteArrayInputStream(payload);
        bindings.addList(new Object[] { input, 7 });
        bindings.addList(new long[] { 9L });
        bindings.addList(new double[] { 2.5 });
        bindings.addList(new String[] { null, "middle" });
        bindings.addList(List.of(input));
        assertEquals(8, bindings.nextIndex());
        verifyNoInteractions(statement);

        bindings.finish();

        final ArgumentCaptor<InputStream> inputs = ArgumentCaptor.forClass(InputStream.class);
        final InOrder order = inOrder(statement);
        order.verify(statement).setBinaryStream(eq(1), inputs.capture());
        order.verify(statement).setInt(2, 7);
        order.verify(statement).setLong(3, 9L);
        order.verify(statement).setDouble(4, 2.5);
        order.verify(statement).setString(5, null);
        order.verify(statement).setString(6, "middle");
        order.verify(statement).setBinaryStream(eq(7), inputs.capture());
        order.verifyNoMoreInteractions();
        assertNotSame(inputs.getAllValues().getFirst(), inputs.getAllValues().getLast());
        for (final InputStream replay : inputs.getAllValues()) {
            assertArrayEquals(payload, replay.readAllBytes());
        }
    }

    @Test
    void finish_isIdempotentAndReleasesDeferredBindings() throws SQLException {
        final PositionalBindings bindings = new PositionalBindings(statement);
        final InputStream input = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        bindings.add(input);
        bindings.add(42);
        verifyNoInteractions(statement);

        bindings.finish();
        bindings.finish();

        verify(statement, times(1)).setBinaryStream(eq(1), any(InputStream.class));
        verify(statement, times(1)).setInt(2, 42);
    }

    @Test
    void finishRow_resetsIndexAndClearsPendingEvenWhenFinishThrows() throws SQLException {
        final SQLException failure = new SQLException("bind failed");
        doThrow(failure).when(statement).setBinaryStream(anyInt(), any(InputStream.class));
        final PositionalBindings bindings = new PositionalBindings(statement);
        bindings.add(new ByteArrayInputStream(new byte[] { 7 }));
        bindings.add("tail");
        assertEquals(3, bindings.nextIndex());

        assertSame(failure, assertThrows(SQLException.class, bindings::finishRow));
        assertEquals(1, bindings.nextIndex());

        bindings.add("next-row");
        verify(statement).setString(1, "next-row");
    }

    @Test
    void bufferInput_closedBareStatement_throwsClosedStatementExceptionDirectly() throws SQLException {
        when(statement.isClosed()).thenReturn(true);
        final PositionalBindings bindings = new PositionalBindings(statement);
        final InputStream input = new ByteArrayInputStream(new byte[] { 9 });
        bindings.add(input);
        bindings.add(input);

        final SQLException error = assertThrows(SQLException.class, bindings::finish);
        assertEquals("Cannot buffer repeated parameters for a closed statement", error.getMessage());
    }
}
