package com.landawn.abacus.jdbc;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.dao.DaoBase;

/** A driver boundary for exercising the generated DAO proxy and its real queries. */
abstract class DaoImplAnnotatedQueryTestSupport extends TestBase {
    final DataSource source = mock(DataSource.class);
    final Connection connection = mock(Connection.class);
    final DatabaseMetaData database = mock(DatabaseMetaData.class);
    final PreparedStatement statement = mock(PreparedStatement.class);
    final ResultSet rows = mock(ResultSet.class);
    final ResultSetMetaData columns = mock(ResultSetMetaData.class);

    @BeforeEach
    void setUpDriver() throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("H2");
        when(database.getDatabaseProductVersion()).thenReturn("2");
        when(source.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(database);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.getConnection()).thenReturn(connection);
        when(statement.executeQuery()).thenReturn(rows);
        when(statement.getResultSet()).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(columns);
        when(columns.getColumnCount()).thenReturn(1);
        when(columns.getColumnLabel(1)).thenReturn("id");
    }

    final <T extends DaoBase<?, ?>> T create(final Class<T> type) throws SQLException {
        final T dao = JdbcUtil.createDao(type, source);
        clearInvocations(source, connection, statement, rows);
        return dao;
    }
}
