package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.query.Filters;

@Tag("integration")
@Tag("base-test")
class DaoFetchHintsTest {
    @Table("fetch_items")
    public record Item(@Id long id) {
    }

    interface ItemDao extends ReadOnlyDao<Item, ItemDao> {
        @Query("select count(*) from fetch_items where id = ?")
        long countFor(long id) throws SQLException;

        @Query(value = "select count(*) from fetch_items", fetchSize = 10)
        long countWithExplicitFetchSize() throws SQLException;
    }

    @ParameterizedTest
    @ValueSource(strings = { "getFetchDirection", "setFetchDirection", "getFetchSize", "setFetchSize", "getMaxRows", "positiveLimit" })
    void implicitHintsRespectDriverCapabilitiesAndRowLimits(final String scenario) throws SQLException {
        final JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:hints_" + UUID.randomUUID());
        final List<PreparedStatement> statements = new ArrayList<>();
        final List<Connection> connections = new ArrayList<>();

        try (Connection keeper = database.getConnection();
             Statement setup = keeper.createStatement()) {
            setup.execute("create table fetch_items (id bigint primary key)");
            setup.execute("insert into fetch_items values (1), (2)");

            // Simulate a pool supplying statements with a row limit or a driver missing just one optional operation.
            final DataSource source = mock(DataSource.class);
            doAnswer(open -> {
                final Connection physical = database.getConnection();
                connections.add(physical);
                final Connection connection = mock(Connection.class, delegatesTo(physical));
                doAnswer(prepare -> {
                    final PreparedStatement driver = physical.prepareStatement(prepare.getArgument(0, String.class));
                    final PreparedStatement statement = mock(PreparedStatement.class, delegatesTo(driver));
                    statements.add(statement);
                    final SQLFeatureNotSupportedException unsupported = new SQLFeatureNotSupportedException(scenario);
                    switch (scenario) {
                        case "getFetchDirection" -> doThrow(unsupported).when(statement).getFetchDirection();
                        case "setFetchDirection" -> doThrow(unsupported).when(statement).setFetchDirection(anyInt());
                        case "getFetchSize" -> doThrow(unsupported).when(statement).getFetchSize();
                        case "setFetchSize" -> doThrow(unsupported).when(statement).setFetchSize(anyInt());
                        case "getMaxRows" -> doThrow(unsupported).when(statement).getMaxRows();
                        case "positiveLimit" -> {
                            driver.setFetchSize(1);
                            driver.setMaxRows(1);
                        }
                        default -> throw new AssertionError(scenario);
                    }
                    return statement;
                }).when(connection).prepareStatement(anyString());
                return connection;
            }).when(source).getConnection();

            final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source);
            assertEquals(1, dao.countFor(1));
            assertEquals(List.of(new Item(1)), dao.list(Filters.eq("id", 1)));
            assertEquals(new Item(1), dao.findOnlyOne(Filters.eq("id", 1)).get());
            try (var stream = dao.stream(Filters.eq("id", 1))) {
                assertEquals(1, stream.count());
            }

            if (scenario.endsWith("FetchSize")) {
                assertThrows(SQLFeatureNotSupportedException.class, dao::countWithExplicitFetchSize);
            } else if (scenario.equals("positiveLimit")) {
                assertThrows(SQLException.class, dao::countWithExplicitFetchSize);
            }
            assertTrue(statements.size() >= 4);
            for (final PreparedStatement statement : statements) {
                verify(statement).close();
            }
            for (final Connection connection : connections) {
                assertTrue(connection.isClosed());
            }
        }
    }
}
