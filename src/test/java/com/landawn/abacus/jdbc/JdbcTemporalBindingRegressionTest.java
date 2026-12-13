package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import javax.xml.datatype.DatatypeFactory;
import javax.xml.datatype.XMLGregorianCalendar;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.u;

@org.junit.jupiter.api.Tag("2025")
class JdbcTemporalBindingRegressionTest {
    private Optional<LocalDateTime> local;
    private Holder<u.Nullable<u.Optional<Instant>>> instant;

    private Type<Object> type(final String field) throws ReflectiveOperationException {
        return Type.of(getClass().getDeclaredField(field).getGenericType());
    }

    @Test
    void wrappedTemporalBindingsRespectTimestampLimits() throws Exception {
        final CallableStatement statement = mock(CallableStatement.class);
        final Object nested = Holder.of(u.Nullable.of(u.Optional.of(Instant.MAX)));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.setTypedParameter(statement, 1, type("instant"), nested));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.setTypedParameter(statement, "instant", type("instant"), nested));
        verifyNoInteractions(statement);

        doThrow(new SQLFeatureNotSupportedException()).when(statement).setObject(1, LocalDateTime.MAX);
        assertThrows(SQLFeatureNotSupportedException.class, () -> Jdbc.setTypedParameter(statement, 1, type("local"), Optional.of(LocalDateTime.MAX)));
        Jdbc.setTypedParameter(statement, "local", type("local"), Optional.of(LocalDateTime.MAX));
        verify(statement).setObject("local", LocalDateTime.MAX);
    }

    @Test
    void xmlYearsCannotWrapBeforeBinding() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        for (final String year : List.of("999999999", "-999999999", "4294967297", "292278995", "-292275056")) {
            final XMLGregorianCalendar value = DatatypeFactory.newInstance().newXMLGregorianCalendar(year + "-01-01T00:00:00Z");
            assertThrows(IllegalArgumentException.class, () -> Jdbc.setTypedParameter(statement, 1, Type.of(XMLGregorianCalendar.class), value));
        }
        verifyNoInteractions(statement);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void iteratorBatchesRejectOverflowAndCloseOnFailure(final boolean typed) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final PreparedQuery query = new PreparedQuery(statement);
        assertThrows(IllegalArgumentException.class, () -> batch(query, Instant.MAX, typed));
        verify(statement).close();

        final PreparedStatement nativeStatement = mock(PreparedStatement.class);
        batch(new PreparedQuery(nativeStatement), LocalDateTime.MAX, typed);
        verify(nativeStatement).setObject(1, LocalDateTime.MAX);
        verify(nativeStatement).addBatch();

        final PreparedStatement unsupported = mock(PreparedStatement.class);
        doThrow(new SQLFeatureNotSupportedException()).when(unsupported).setObject(1, LocalDateTime.MAX);
        assertThrows(SQLFeatureNotSupportedException.class, () -> batch(new PreparedQuery(unsupported), LocalDateTime.MAX, typed));
        verify(unsupported).close();
    }

    private static <T> void batch(final PreparedQuery query, final T value, final boolean typed) throws SQLException {
        if (typed) {
            @SuppressWarnings("unchecked")
            final Class<T> type = (Class<T>) value.getClass();
            query.addBatchParameters(List.of(value).iterator(), type);
        } else {
            query.addBatchParameters(List.of(value).iterator());
        }
    }
}
