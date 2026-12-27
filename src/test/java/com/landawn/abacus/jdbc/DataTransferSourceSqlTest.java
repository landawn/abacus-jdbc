/*
 * Copyright (c) 2026, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.UncheckedSQLException;

@Tag("2025")
class DataTransferSourceSqlTest {
    @ParameterizedTest
    @ValueSource(strings = { "SELECT ';'", "SELECT ';' FROM src", "SELECT 1 FROM src; -- keep this", "SELECT 1 /* ; */ FROM src" })
    void sharedConnectionPassesOriginalSqlThroughWhenMetadataIsUnavailable(final String sql) throws SQLException {
        final Connection conn = mock(Connection.class);
        final PreparedStatement select = mock(PreparedStatement.class);
        final PreparedStatement insert = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final String insertSql = "INSERT INTO dst VALUES (?)";
        when(conn.getMetaData()).thenThrow(new SQLException("no metadata"));
        when(conn.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)).thenReturn(select);
        when(conn.prepareStatement(insertSql)).thenReturn(insert);
        when(select.executeQuery()).thenReturn(rows);

        assertEquals(0L, DataTransferUtil.copyFrom(conn, sql).fetchSize(20).to(conn, insertSql));
        if (!sql.contains("--")) {
            verify(conn, never()).getMetaData();
        }
        verify(select).setFetchSize(20);
        verify(rows).close();
        verify(select).close();
        verify(insert).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "unavailable", "unsupported", "blank", "available", "unneeded" })
    void sharedConnectionPreservesPreparationErrorsAndUsesKnownDialect(final String metadataState) throws SQLException {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        final String sql = metadataState.equals("unneeded") ? "SELECT 1" : "SELECT 1;";
        final String expected = metadataState.equals("available") ? "SELECT 1" : sql;
        if (metadataState.equals("unsupported")) {
            when(conn.getMetaData()).thenThrow(new UnsupportedOperationException());
        } else if (metadataState.equals("available") || metadataState.equals("blank")) {
            when(conn.getMetaData()).thenReturn(metadata);
            when(metadata.getDatabaseProductName()).thenReturn(metadataState.equals("available") ? "Oracle" : " ");
        }
        final SQLException failure = new SQLException("failed to prepare source");
        when(conn.prepareStatement(expected, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> DataTransferUtil.copyFrom(conn, sql).to(conn, "INSERT INTO dst VALUES (?)")));
        if (metadataState.equals("unneeded")) {
            verify(conn, never()).getMetaData();
        }
    }

    @Test
    void separateConnectionsStillRequireProductMetadataForStreaming() throws SQLException {
        final Connection source = mock(Connection.class);
        final Connection target = mock(Connection.class);
        final SQLException failure = new SQLException("no metadata");
        when(source.getMetaData()).thenThrow(failure);

        assertSame(failure,
                assertThrows(UncheckedSQLException.class, () -> DataTransferUtil.copyFrom(source, "SELECT 1;").to(target, "INSERT INTO dst VALUES (?)"))
                        .getCause());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = { "Oracle|SELECT /*+ FIRST_ROWS */ ';' FROM dual;|SELECT /*+ FIRST_ROWS */ ';' FROM dual",
            "Oracle|SELECT q'[it's; -- text]' FROM dual;; /* ; */ ; -- ;|SELECT q'[it's; -- text]' FROM dual /* ; */  -- ;",
            "PostgreSQL|SELECT $$a; -- $$; -- tail|SELECT $$a; -- $$ -- tail", "H2|SELECT 1; SELECT 'a; b'|SELECT 1; SELECT 'a; b'" })
    void queryCopyRemovesOnlyTrailingTerminators(final String product, final String sql, final String expected) throws SQLException {
        final Connection source = mock(Connection.class);
        final Connection target = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        final PreparedStatement select = mock(PreparedStatement.class);
        final PreparedStatement insert = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final String insertSql = "INSERT INTO dst VALUES (?)";
        when(source.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn(product);
        when(source.prepareStatement(expected, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)).thenReturn(select);
        when(target.prepareStatement(insertSql)).thenReturn(insert);
        when(select.executeQuery()).thenReturn(rows);

        assertEquals(0L, DataTransferUtil.copyFrom(source, sql).fetchSize(50).to(target, insertSql));

        verify(source).getMetaData();
        verify(metadata).getDatabaseProductName();
        verify(select).setFetchSize(50);
        verify(rows).close();
        verify(select).close();
        verify(insert).close();
    }
}
