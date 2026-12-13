package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

@Tag("base-test")
class QueryFetchSizeTrackingTest {

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void restoresLargerFetchSizeAfterRemovingTheTemporaryRowLimit(final boolean largeLimit) throws SQLException {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
             PreparedStatement physical = connection.prepareStatement("select 1")) {
            physical.setFetchSize(100);
            // A pool returns the physical statement to its cache when the logical handle closes.
            final PreparedStatement pooled = mock(PreparedStatement.class, delegatesTo(physical));
            doNothing().when(pooled).close();
            try (PreparedQuery query = new PreparedQuery(pooled)) {
                query.setFetchSize(5);
                if (largeLimit) {
                    query.setLargeMaxRows(10L);
                } else {
                    query.setMaxRows(10);
                }
            }

            verify(pooled).close();
            assertEquals(0, physical.getMaxRows());
            assertEquals(100, physical.getFetchSize());
        }
    }

    @Test
    void lastLimitDeterminesResetOrderEvenWhenSwitchingLimitSetters() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.getLargeMaxRows()).thenReturn(20L);
        when(stmt.getFetchSize()).thenReturn(5);

        try (PreparedQuery query = new PreparedQuery(stmt)) {
            query.setLargeMaxRows(10L).setMaxRows(0).setFetchSize(100);
        }

        final InOrder order = inOrder(stmt);
        order.verify(stmt).setFetchSize(5);
        order.verify(stmt).setLargeMaxRows(20L);
        order.verify(stmt).close();
    }

    @Test
    void optionalFetchSettingsTreatLegacyUnsupportedStatesIndependently() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.getFetchDirection()).thenThrow(new SQLException("direction unavailable", "HYC00"));
        when(stmt.getMaxRows()).thenThrow(new SQLException("row limit unavailable", "S1C00"));
        when(stmt.getFetchSize()).thenReturn(4);
        try (PreparedQuery query = new PreparedQuery(stmt)) {
            query.configureForLargeResult();
        }
        verify(stmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        verify(stmt).setFetchSize(4);
        verify(stmt).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "0A000", "0A123", "HYC00", "S1C00" })
    void unsupportedHintsDoNotRelaxExplicitSettingsOrRequiredStreamingChanges(final String state) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException failure = new SQLException("unsupported fetch", state);
        doThrow(failure).when(stmt).setFetchDirection(ResultSet.FETCH_FORWARD);
        doThrow(failure).when(stmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        try (PreparedQuery query = new PreparedQuery(stmt)) {
            query.configureForLargeResult();
            assertSame(failure, assertThrows(SQLException.class, () -> query.setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET)));
        }
        verify(stmt).close();

        final PreparedStatement streaming = mock(PreparedStatement.class);
        when(streaming.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        doThrow(failure).when(streaming).setFetchSize(10);
        assertSame(failure, assertThrows(SQLException.class, () -> AbstractQuery.applyAutomaticFetchSize(streaming, 10, true, false)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "direction", "size", "limit" })
    void optionalFetchSettingsPropagateConnectionFailuresAndCloseTheQuery(final String operation) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException failure = new SQLException("connection lost", "08006");
        switch (operation) {
            case "direction" -> when(stmt.getFetchDirection()).thenThrow(failure);
            case "size" -> when(stmt.getFetchSize()).thenThrow(failure);
            case "limit" -> when(stmt.getMaxRows()).thenThrow(failure);
            default -> throw new AssertionError(operation);
        }
        try (PreparedQuery query = new PreparedQuery(stmt)) {
            assertSame(failure, assertThrows(SQLException.class, query::configureForLargeResult));
            verify(stmt).close();
        }
    }

    @Test
    void largeResultUsesOneFetchSizeReadAndRestoresTheFirstValue() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.getFetchSize()).thenReturn(7).thenThrow(new SQLException("unexpected second read"));
        try (PreparedQuery query = new PreparedQuery(stmt)) {
            query.configureForLargeResult().setFetchSize(31);
        }
        verify(stmt).getFetchSize();
        verify(stmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        verify(stmt).setFetchSize(31);
        verify(stmt).setFetchSize(7);
    }

    @Test
    void largeResultPreservesEarlierSnapshotWhenSizeWasAlreadyChanged() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.getFetchSize()).thenReturn(7, 19);
        try (PreparedQuery query = new PreparedQuery(stmt)) {
            query.setFetchSize(19).configureForLargeResult();
        }
        verify(stmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        verify(stmt).setFetchSize(19);
        verify(stmt).setFetchSize(7);
    }
}
