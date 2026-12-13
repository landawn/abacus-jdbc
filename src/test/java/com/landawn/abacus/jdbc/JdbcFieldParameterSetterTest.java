package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.StringReader;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("base-test")
class JdbcFieldParameterSetterTest {
    public record Payload(Object content, Closeable stream) {
    }

    @ParameterizedTest
    @ValueSource(strings = { "array", "list", "linkedList" })
    void cachedPropertiesBindEachRowsStreamUsingItsCurrentType(final String source) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final List<String> fields = List.of("content", "stream");
        final Jdbc.BiParametersSetter<PreparedStatement, Object[]> setter;
        if ("array".equals(source)) {
            setter = Jdbc.BiParametersSetter.forArray(fields, Payload.class);
        } else {
            final Jdbc.BiParametersSetter<PreparedStatement, List<Object>> listSetter = Jdbc.BiParametersSetter.forList(fields, Payload.class);
            setter = (ps, row) -> listSetter.accept(ps, "list".equals(source) ? Arrays.asList(row) : new LinkedList<>(Arrays.asList(row)));
        }

        final ByteArrayInputStream bytes = new ByteArrayInputStream(new byte[] { 1, 2 });
        final StringReader text = new StringReader("abc");
        final Closeable other = () -> {
        };
        setter.accept(stmt, new Object[] { bytes, text });
        setter.accept(stmt, new Object[] { text, bytes });
        setter.accept(stmt, new Object[] { "value", other });

        verify(stmt).setBinaryStream(1, bytes);
        verify(stmt).setCharacterStream(2, text);
        verify(stmt).setCharacterStream(1, text);
        verify(stmt).setBinaryStream(2, bytes);
        verify(stmt, never()).setObject(1, bytes);
        verify(stmt).setObject(1, "value");
        verify(stmt).setObject(2, other);
    }

    @Test
    void invalidFieldsFailBeforeBindingOnEveryAttempt() {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final List<String> names = Arrays.asList("content", null);
        final Jdbc.BiParametersSetter<PreparedStatement, Object[]> array = Jdbc.BiParametersSetter.forArray(names, Payload.class);
        final Jdbc.BiParametersSetter<PreparedStatement, List<Object>> list = Jdbc.BiParametersSetter.forList(names, Payload.class);
        for (int i = 0; i < 2; i++) {
            assertThrows(IllegalArgumentException.class, () -> array.accept(stmt, new Object[] { "value", null }));
            assertThrows(IllegalArgumentException.class, () -> list.accept(stmt, Arrays.asList("value", null)));
        }
        verifyNoInteractions(stmt);
    }
}
