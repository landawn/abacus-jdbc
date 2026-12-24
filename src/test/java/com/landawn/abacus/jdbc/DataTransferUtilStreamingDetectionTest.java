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

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.StringWriter;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;

/**
 * An export recognizes MariaDB from the product version whether or not a trailing semicolon made it read the product name first.
 */
class DataTransferUtilStreamingDetectionTest extends TestBase {

    private final Connection conn = mock(Connection.class);
    private final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
    private final PreparedStatement stmt = mock(PreparedStatement.class);

    private void prepare() throws SQLException {
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("Proxied database");
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(stmt);
    }

    @ParameterizedTest
    @ValueSource(strings = { "SELECT 1", "SELECT 1;" })
    void mariaDbVersionStringEnablesStreaming(final String sql) throws SQLException {
        prepare();
        final SQLException stop = new SQLException("stop after the fetch settings");
        when(metadata.getDatabaseProductVersion()).thenReturn("5.5.5-10.11.6-MariaDB");
        when(stmt.executeQuery()).thenThrow(stop);

        assertSame(stop, assertThrows(SQLException.class, () -> DataTransferUtil.exportCsv(conn, sql, new StringWriter())));

        verify(stmt).setFetchSize(Integer.MIN_VALUE);
    }

    @ParameterizedTest
    @ValueSource(strings = { "SELECT 1", "SELECT 1;" })
    void versionLookupFailurePropagatesBeforeExecution(final String sql) throws SQLException {
        prepare();
        final SQLException failure = new SQLException("version");
        when(metadata.getDatabaseProductVersion()).thenThrow(failure);

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> DataTransferUtil.exportCsv(conn, sql, new StringWriter())).getCause());

        verify(stmt, never()).executeQuery();
        verify(stmt).close();
    }
}
