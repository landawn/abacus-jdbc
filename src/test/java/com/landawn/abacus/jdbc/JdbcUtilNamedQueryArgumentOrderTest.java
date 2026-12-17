package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.util.Throwables;

/**
 * The {@code DataSource} and {@code Connection} overloads of {@code prepareNamedQuery(..., String, <statement option>)} report
 * a missing SQL before an invalid statement option, as the {@code ParsedSql} and {@code prepareQuery} overloads do.
 */
class JdbcUtilNamedQueryArgumentOrderTest extends JdbcUtilTestSupport {

    private static final Throwables.BiFunction<Connection, String, PreparedStatement, SQLException> NO_CREATOR = null;

    @ParameterizedTest
    @ValueSource(strings = { "dsIndexes", "dsNames", "dsCreator", "connIndexes", "connNames", "connCreator" })
    void missingNamedSqlIsReportedBeforeTheStatementOption(final String variant) throws SQLException {
        final Executable call = switch (variant) {
            case "dsIndexes" -> () -> JdbcUtil.prepareNamedQuery(mockDataSource, (String) null, new int[0]);
            case "dsNames" -> () -> JdbcUtil.prepareNamedQuery(mockDataSource, (String) null, new String[0]);
            case "dsCreator" -> () -> JdbcUtil.prepareNamedQuery(mockDataSource, (String) null, NO_CREATOR);
            case "connIndexes" -> () -> JdbcUtil.prepareNamedQuery(mockConnection, (String) null, new int[0]);
            case "connNames" -> () -> JdbcUtil.prepareNamedQuery(mockConnection, (String) null, new String[0]);
            default -> () -> JdbcUtil.prepareNamedQuery(mockConnection, (String) null, NO_CREATOR);
        };

        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call);

        assertTrue(e.getMessage().contains("'namedSql'"), e.getMessage());
        verify(mockDataSource, never()).getConnection();
    }
}
