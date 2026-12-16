package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.TestBase;

/**
 * A transaction left open by the command of a run-outside-transaction call is rolled back when the command returns. Its
 * rollback actions are application code (for example the setters that undo generated IDs) and must still run outside the
 * Spring transaction that the call suspended: Spring participation is resumed only after that rollback. Resumed first, an
 * action acquiring a connection for the data source got the suspended Spring transaction's connection.
 */
class OutsideTransactionLeakedRollbackSpringSuspensionTest extends TestBase {

    private JdbcDataSource dataSource;
    private Connection keeper;

    @BeforeEach
    void createDatabase() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:outside_tx_leak_rollback_" + UUID.randomUUID());
        keeper = dataSource.getConnection();

        try (Statement statement = keeper.createStatement()) {
            statement.execute("CREATE TABLE leak_item (id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(20))");
        }
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        keeper.close();
    }

    static Stream<Arguments> routes() {
        return Stream.of("JdbcUtil.runOutsideTransaction", "SqlTransaction.runOutsideTransaction")
                .flatMap(route -> Stream.of(true, false).map(inSpringTransaction -> Arguments.of(route, inSpringTransaction)));
    }

    @ParameterizedTest(name = "{0}, inSpringTransaction={1}")
    @MethodSource("routes")
    void rollbackActionsOfALeakedTransactionRunWhileSpringIsStillSuspended(final String route, final boolean inSpringTransaction) {
        final List<Boolean> springUsedInRollbackAction = new ArrayList<>();

        final Runnable scenario = () -> {
            final Object springResource = TransactionSynchronizationManager.getResource(dataSource);
            assertEquals(inSpringTransaction, springResource != null);
            assertTrue(JdbcUtil.isSpringTransactionalUsed(dataSource));

            final IllegalStateException leak = assertThrows(IllegalStateException.class, () -> runOutside(route, () -> {
                assertEquals(false, JdbcUtil.isSpringTransactionalUsed(dataSource), "suspended while the command runs");
                final SqlTransaction leaked = JdbcUtil.beginTransaction(dataSource);
                insertItem("leaked");
                leaked.context().addRollbackAction(() -> springUsedInRollbackAction.add(JdbcUtil.isSpringTransactionalUsed(dataSource)));
                // Returns without closing the transaction.
            }));
            assertTrue(leak.getMessage().contains("is opened but not closed"), leak.getMessage());

            assertEquals(List.of(false), springUsedInRollbackAction, "the leaked transaction's rollback action ran once, with Spring still suspended");

            // Spring participation and the Spring transaction's own connection are back once the call returns.
            assertTrue(JdbcUtil.isSpringTransactionalUsed(dataSource));
            assertSame(springResource, TransactionSynchronizationManager.getResource(dataSource));
        };

        if (inSpringTransaction) {
            new TransactionTemplate(SpringTestTransactions.manager(dataSource)).executeWithoutResult(status -> {
                assertNotNull(((ConnectionHolder) TransactionSynchronizationManager.getResource(dataSource)).getConnection());
                scenario.run();
            });
        } else {
            scenario.run();
        }

        assertNull(TransactionSynchronizationManager.getResource(dataSource));
        assertEquals(List.of(), itemNames(), "the leaked transaction's work was rolled back");
    }

    private void runOutside(final String route, final com.landawn.abacus.util.Throwables.Runnable<SQLException> command) throws SQLException {
        if (route.startsWith("JdbcUtil")) {
            JdbcUtil.runOutsideTransaction(dataSource, command);
            return;
        }

        // Joins the Spring transaction if there is one. Committing it leaves the outcome to Spring.
        final SqlTransaction outer = JdbcUtil.beginTransaction(dataSource);

        try {
            outer.runOutsideTransaction(command);
        } finally {
            outer.commit();
        }
    }

    private void insertItem(final String name) throws SQLException {
        try (PreparedQuery query = JdbcUtil.prepareQuery(dataSource, "INSERT INTO leak_item (name) VALUES (?)")) {
            assertEquals(1, query.setString(1, name).update());
        }
    }

    private List<String> itemNames() {
        final List<String> names = new ArrayList<>();

        try (Statement statement = keeper.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT name FROM leak_item ORDER BY id")) {
            while (resultSet.next()) {
                names.add(resultSet.getString(1));
            }
        } catch (final SQLException e) {
            throw new IllegalStateException(e);
        }

        return names;
    }
}
