package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.sql.Blob;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.util.Throwables;

/**
 * A handler-wrapped row query records the driver handles in its result only if an applicable handler's afterInvoke can
 * fail (and so leave them undelivered). Before, every successful call scanned every cell of its rows, also when the
 * handlers only acted before the call.
 */
@Tag("2025")
@Tag("integration")
class DaoImplHandlerResultScanTest {

    @Table(name = "scan_item")
    public static final class Item {
        @Id
        public long id;
        public String name;
    }

    /**
     * A row that counts how often its cells are iterated. Its first cell is the driver handle the current test
     * supplies, so that a failing handler has something to release.
     */
    public static final class CountingRow extends ArrayList<Object> {
        private static final long serialVersionUID = 1L;
        static final AtomicInteger SCANS = new AtomicInteger();
        static volatile Blob handle;

        public CountingRow() {
            super.add(handle);
        }

        public CountingRow(final int initialCapacity) {
            super(initialCapacity + 1);
            super.add(handle);
        }

        @Override
        public Iterator<Object> iterator() {
            SCANS.incrementAndGet();
            return super.iterator();
        }
    }

    public interface PlainDao extends CrudDao<Item, Long, PlainDao> {
        @Query("SELECT id FROM scan_item ORDER BY id")
        List<CountingRow> listRows() throws SQLException;
    }

    @Handler(qualifier = "BEFORE_ONLY", filter = "listRows")
    public interface BeforeOnlyDao extends CrudDao<Item, Long, BeforeOnlyDao> {
        Jdbc.Handler<BeforeOnlyDao> BEFORE_ONLY = Jdbc.HandlerFactory.createForBeforeInvoke((proxy, args, signature) -> {
            // Inspects the arguments only.
        });

        @Query("SELECT id FROM scan_item ORDER BY id")
        List<CountingRow> listRows() throws SQLException;
    }

    @Handler(qualifier = "REJECTING", filter = "listRows")
    public interface RejectingDao extends CrudDao<Item, Long, RejectingDao> {
        Jdbc.Handler<RejectingDao> REJECTING = Jdbc.HandlerFactory.createForAfterInvoke((result, proxy, args, signature) -> {
            throw new IllegalStateException("rejected");
        });

        @Query("SELECT id FROM scan_item ORDER BY id")
        List<CountingRow> listRows() throws SQLException;
    }

    // The external-only handler acts after the call, but never for a call nested in another DAO method.
    @Handler(qualifier = "AFTER_EXTERNAL", filter = "listRows", externalCallsOnly = true)
    @Handler(qualifier = "BEFORE_ONLY", filter = { "outer", "listRows" })
    public interface MixedDao extends CrudDao<Item, Long, MixedDao> {
        AtomicInteger AFTER_CALLS = new AtomicInteger();

        Jdbc.Handler<MixedDao> AFTER_EXTERNAL = Jdbc.HandlerFactory.createForAfterInvoke((result, proxy, args, signature) -> AFTER_CALLS.incrementAndGet());

        Jdbc.Handler<MixedDao> BEFORE_ONLY = Jdbc.HandlerFactory.createForBeforeInvoke((proxy, args, signature) -> {
            // Inspects the arguments only.
        });

        @Query("SELECT id FROM scan_item ORDER BY id")
        List<CountingRow> listRows() throws SQLException;

        default List<CountingRow> outer() throws SQLException {
            return listRows();
        }
    }

    private JdbcDataSource dataSource;
    private Connection keeper;

    @BeforeEach
    void createTable() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:handler_result_scan_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        keeper = dataSource.getConnection();
        try (Statement statement = keeper.createStatement()) {
            statement.execute("CREATE TABLE scan_item (id BIGINT PRIMARY KEY, name VARCHAR(40))");
            statement.execute("INSERT INTO scan_item (id, name) VALUES (1, 'a'), (2, 'b')");
        }
    }

    @AfterEach
    void dropDatabase() throws SQLException {
        try (Statement statement = keeper.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
        } finally {
            keeper.close();
        }
    }

    @BeforeEach
    void resetRows() {
        CountingRow.SCANS.set(0);
        CountingRow.handle = mock(Blob.class);
    }

    // How often a call iterates its rows when no handler applies.
    private int unhandledScans() throws SQLException {
        final int before = CountingRow.SCANS.get();
        assertEquals(2, JdbcUtil.createDao(PlainDao.class, dataSource).listRows().size());
        return CountingRow.SCANS.getAndSet(before) - before;
    }

    private static int scansOf(final Throwables.Runnable<SQLException> call) throws SQLException {
        final int before = CountingRow.SCANS.get();
        call.run();
        return CountingRow.SCANS.get() - before;
    }

    @Test
    void aHandlerActingBeforeTheCallOnlyDoesNotScanTheRows() throws SQLException {
        final BeforeOnlyDao dao = JdbcUtil.createDao(BeforeOnlyDao.class, dataSource);
        assertEquals(unhandledScans(), scansOf(() -> assertEquals(2, dao.listRows().size())));
        verify(CountingRow.handle, never()).free();
    }

    @Test
    void aFailingAfterInvokeStillReleasesTheHandlesOfTheRows() throws SQLException {
        final RejectingDao dao = JdbcUtil.createDao(RejectingDao.class, dataSource);
        final int unhandled = unhandledScans();
        final int scans = scansOf(() -> assertEquals("rejected", assertThrows(IllegalStateException.class, dao::listRows).getMessage()));

        assertTrue(scans >= unhandled + 2, "Each row is scanned for handles before afterInvoke can replace its cells");
        verify(CountingRow.handle, atLeastOnce()).free();
    }

    @Test
    void anExternalOnlyAfterInvokeScansExternalCallsOnly() throws SQLException {
        final MixedDao dao = JdbcUtil.createDao(MixedDao.class, dataSource);
        final int unhandled = unhandledScans();
        MixedDao.AFTER_CALLS.set(0);

        assertTrue(scansOf(() -> assertEquals(2, dao.listRows().size())) >= unhandled + 2);
        assertEquals(1, MixedDao.AFTER_CALLS.get());

        assertEquals(unhandled, scansOf(() -> assertEquals(2, dao.outer().size())), "A nested call scans no row that no afterInvoke can reject");
        assertEquals(1, MixedDao.AFTER_CALLS.get(), "The external-only handler does not run for the nested call");
        verify(CountingRow.handle, never()).free();
    }
}
