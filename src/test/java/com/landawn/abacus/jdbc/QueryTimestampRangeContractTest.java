package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Calendar;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.type.Type;

@Tag("base-test")
class QueryTimestampRangeContractTest {
    private static final Instant FIRST_SECOND = Instant.ofEpochSecond(Long.MIN_VALUE / 1_000);
    private static final Instant LAST_NANO = Instant.ofEpochMilli(Long.MAX_VALUE).plusNanos(999_999);

    static List<Instant> outsideTimestampRange() {
        return List.of(FIRST_SECOND.minusNanos(1), LAST_NANO.plusNanos(1), LAST_NANO.plusSeconds(1));
    }

    @ParameterizedTest
    @MethodSource("outsideTimestampRange")
    void rejectsOverflowBeforeBindingAndClosesEachQuery(final Instant value) throws SQLException {
        final var offset = value.atOffset(ZoneOffset.ofHours(3));
        final var zoned = value.atZone(ZoneOffset.ofHours(-7));
        for (final Jdbc.ParametersSetter<PreparedQuery> bind : List.<Jdbc.ParametersSetter<PreparedQuery>> of(q -> q.setTimestamp(1, value),
                q -> q.setTimestamp(1, offset), q -> q.setTimestamp(1, zoned))) {
            final PreparedStatement statement = mock(PreparedStatement.class);
            final PreparedQuery query = new PreparedQuery(statement);
            assertThrows(IllegalArgumentException.class, () -> bind.accept(query));
            verify(statement, never()).setTimestamp(anyInt(), any());
            verify(statement).close();
        }

        for (final Jdbc.ParametersSetter<NamedQuery> bind : List.<Jdbc.ParametersSetter<NamedQuery>> of(q -> q.setTimestamp("v", value),
                q -> q.setTimestamp("v", offset), q -> q.setTimestamp("v", zoned))) {
            final PreparedStatement statement = mock(PreparedStatement.class);
            final NamedQuery query = new NamedQuery(statement, ParsedSql.parse("select :v, :v"));
            assertThrows(IllegalArgumentException.class, () -> bind.accept(query));
            verify(statement, never()).setTimestamp(anyInt(), any());
            verify(statement).close();
        }

        for (final Jdbc.ParametersSetter<CallableQuery> bind : List.<Jdbc.ParametersSetter<CallableQuery>> of(q -> q.setTimestamp("v", value),
                q -> q.setTimestamp("v", offset), q -> q.setTimestamp("v", zoned))) {
            final CallableStatement statement = mock(CallableStatement.class);
            final CallableQuery query = new CallableQuery(statement);
            assertThrows(IllegalArgumentException.class, () -> bind.accept(query));
            verify(statement, never()).setTimestamp(anyString(), any());
            verify(statement).close();
        }
    }

    @Test
    void explicitConversionsRejectOverflowAndCloseTheQuery() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final PreparedQuery query = new PreparedQuery(statement);
        assertThrows(IllegalArgumentException.class, () -> query.setTimestamp(1, LocalDateTime.MAX));
        verify(statement, never()).setTimestamp(anyInt(), any());
        verify(statement).close();

        final PreparedStatement namedStatement = mock(PreparedStatement.class);
        final NamedQuery named = new NamedQuery(namedStatement, ParsedSql.parse("select :t, :t"));
        assertThrows(IllegalArgumentException.class, () -> named.setTimestamp("t", LocalDateTime.MIN));
        verify(namedStatement, never()).setTimestamp(anyInt(), any());
        verify(namedStatement).close();

        final CallableStatement callableStatement = mock(CallableStatement.class);
        final CallableQuery callable = new CallableQuery(callableStatement);
        assertThrows(IllegalArgumentException.class, () -> callable.setTimestamp("t", new Date(Long.MIN_VALUE)));
        verify(callableStatement, never()).setTimestamp(anyString(), any());
        verify(callableStatement).close();
    }

    @Test
    void repeatedDateChecksOnceAndPreservesExistingTimestampPrecision() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final PreparedQuery query = new PreparedQuery(statement);
        final Date nanos = Timestamp.from(Instant.ofEpochSecond(4, 123_456_789));
        query.setTimestampForIndices(nanos, 1, 2);
        verify(statement, times(2)).setTimestamp(anyInt(), same((Timestamp) nanos));

        assertThrows(IllegalArgumentException.class, () -> query.setTimestampForIndices(new Date(Long.MIN_VALUE), 3, 4));
        verify(statement, never()).setTimestamp(eq(3), any());
        verify(statement).close();
    }

    @Test
    void checksLocalTimestampAtBothRepresentableLimits() throws SQLException {
        // Timestamp.toLocalDateTime reports a positive year-of-era for the lower boundary (BC).
        final LocalDateTime oldest = Timestamp.from(FIRST_SECOND).toLocalDateTime();
        final LocalDateTime first = oldest.getYear() > 0 ? oldest.withYear(1 - oldest.getYear()) : oldest;
        final PreparedStatement lower = mock(PreparedStatement.class);
        try (PreparedQuery query = new PreparedQuery(lower)) {
            query.setTimestamp(1, first);
            verify(lower).setTimestamp(1, Timestamp.from(FIRST_SECOND));
            assertThrows(IllegalArgumentException.class, () -> query.setTimestamp(2, first.minusNanos(1)));
            verify(lower, never()).setTimestamp(eq(2), any());
        }

        final PreparedStatement statement = mock(PreparedStatement.class);
        final LocalDateTime last = Timestamp.from(LAST_NANO).toLocalDateTime();
        try (PreparedQuery query = new PreparedQuery(statement)) {
            query.setTimestamp(1, last);
            verify(statement).setTimestamp(1, Timestamp.from(LAST_NANO));
            assertThrows(IllegalArgumentException.class, () -> query.setTimestamp(2, last.plusNanos(1)));
            verify(statement, never()).setTimestamp(eq(2), any());
        }
    }

    @Test
    void jdbc42CanAcceptExtremeLocalValuesButALegacyFallbackCannot() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final LocalDateTime ordinary = LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_789);
        doThrow(new SQLFeatureNotSupportedException()).when(statement).setObject(2, LocalDateTime.MAX);
        doThrow(new SQLFeatureNotSupportedException()).when(statement).setObject(3, ordinary);
        try (PreparedQuery query = new PreparedQuery(statement)) {
            query.setObject(1, LocalDateTime.MAX);
            verify(statement).setObject(1, LocalDateTime.MAX);
            assertThrows(SQLFeatureNotSupportedException.class, () -> query.setObject(2, LocalDateTime.MAX));
            verify(statement, never()).setTimestamp(anyInt(), any());
            query.setObject(3, ordinary);
            verify(statement).setTimestamp(3, Timestamp.valueOf(ordinary));
        }
    }

    @Test
    void callableNativeLocalTimeDoesNotFallBackToAnOverflowedTimestamp() throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        doThrow(new SQLFeatureNotSupportedException()).when(statement).setObject("lower", LocalDateTime.MIN);
        try (CallableQuery query = new CallableQuery(statement)) {
            query.setObject("upper", LocalDateTime.MAX);
            verify(statement).setObject("upper", LocalDateTime.MAX);
            assertThrows(SQLFeatureNotSupportedException.class, () -> query.setObject("lower", LocalDateTime.MIN));
            verify(statement, never()).setTimestamp(anyString(), any());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void typedParametersCheckBuiltInTimestampConversionsAndRespectCustomBindings() throws SQLException {
        final Instant overflow = LAST_NANO.plusNanos(1);
        final GregorianCalendar calendar = new GregorianCalendar();
        calendar.setTimeInMillis(Long.MIN_VALUE);
        final PreparedStatement statement = mock(PreparedStatement.class);
        final Type<Instant> custom = mock(Type.class);
        try (PreparedQuery query = new PreparedQuery(statement)) {
            assertThrows(IllegalArgumentException.class, () -> query.setParameters(List.of(overflow)));
            assertThrows(IllegalArgumentException.class, () -> query.setObject(1, overflow.atOffset(ZoneOffset.UTC)));
            assertThrows(IllegalArgumentException.class, () -> query.setObject(1, new Date(Long.MIN_VALUE)));
            assertThrows(IllegalArgumentException.class, () -> query.setObject(1, calendar));
            assertThrows(IllegalArgumentException.class, () -> query.setObject(1, calendar, Type.<Calendar> of(Calendar.class)));
            verify(statement, never()).setTimestamp(anyInt(), any());
            query.setObject(1, overflow, custom);
            verify(custom).set(statement, 1, overflow);
        }

        final CallableStatement callable = mock(CallableStatement.class);
        try (CallableQuery query = new CallableQuery(callable)) {
            assertThrows(IllegalArgumentException.class, () -> query.setObject("t", overflow.atZone(ZoneOffset.UTC)));
            verify(callable, never()).setTimestamp(anyString(), any());
        }
    }

    @Test
    void checksNameBeforeConversion() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(statement, ParsedSql.parse("select :v"));
        final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> query.setTimestamp("missing", Instant.MAX));
        assertTrue(error.getMessage().contains("missing"));
        verify(statement).close();
    }

    @Test
    void preservesValidBoundaryValuesAndPreEpochFractions() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        try (PreparedQuery query = new PreparedQuery(statement)) {
            final List<Instant> values = List.of(FIRST_SECOND, LAST_NANO, Instant.ofEpochSecond(-1, 123_456_789));
            for (final Instant value : values) {
                query.setTimestamp(1, value);
            }
            final ArgumentCaptor<Timestamp> bound = ArgumentCaptor.forClass(Timestamp.class);
            verify(statement, times(values.size())).setTimestamp(eq(1), bound.capture());
            assertEquals(values, bound.getAllValues().stream().map(Timestamp::toInstant).toList());
            assertEquals(values.stream().map(Instant::toEpochMilli).toList(), bound.getAllValues().stream().map(Timestamp::getTime).toList());
        }
    }
}
