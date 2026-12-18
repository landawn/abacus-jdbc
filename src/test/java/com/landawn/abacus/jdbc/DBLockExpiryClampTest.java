package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/**
 * A very long {@code liveTime} (for example {@link Long#MAX_VALUE}, meaning "until released") must still produce an
 * expiry time that common lock-table column types can store; otherwise every INSERT fails and the lock is never acquired.
 */
@Tag("integration")
class DBLockExpiryClampTest extends TestBase {

    private static DataSource hsqldb() {
        final org.hsqldb.jdbc.JDBCDataSource source = new org.hsqldb.jdbc.JDBCDataSource();
        source.setUrl("jdbc:hsqldb:mem:dblock_expiry_" + UUID.randomUUID() + ";shutdown=true");
        source.setUser("SA");
        source.setPassword("");
        return source;
    }

    @Test
    void longMaxLiveTimeAcquiresOnDatabaseLimitedToYear9999() throws Exception {
        final DataSource database = hsqldb();

        try (Connection observer = database.getConnection();
             DBLock lock = new DBLock(database, "expiry_locks")) {
            final String code = lock.tryLock("resource", Long.MAX_VALUE, 0L);
            assertNotNull(code, "A lease without a practical time limit must be stored, not rejected by the database");

            try (Statement stmt = observer.createStatement();
                 ResultSet rows = stmt.executeQuery("SELECT expiry_time FROM expiry_locks WHERE target = 'resource'")) {
                assertTrue(rows.next());
                final LocalDateTime expiry = rows.getTimestamp(1).toLocalDateTime();
                assertTrue(expiry.getYear() <= 9999, "expiry=" + expiry);
                assertTrue(expiry.getYear() >= 9999, "a clamped expiry must stay far in the future: " + expiry);
            }

            assertTrue(lock.unlock("resource", code));
        }
    }

    @Test
    void clampedLeaseIsRenewedAndStillReleasable() throws Exception {
        final DataSource database = hsqldb();

        try (Connection observer = database.getConnection();
             DBLock lock = new DBLock(database, "renew_locks")) {
            final String code = lock.tryLock("resource", Long.MAX_VALUE - 1, 0L);
            assertNotNull(code);

            // refreshLocks() logs and swallows a failed UPDATE, so the row surviving proves nothing: age the row first and
            // require the refresh to have rewritten both columns.
            try (PreparedStatement stmt = observer.prepareStatement(
                    "UPDATE renew_locks SET update_time = TIMESTAMP '2000-01-01 00:00:00', expiry_time = TIMESTAMP '2000-01-02 00:00:00' WHERE code = ?")) {
                stmt.setString(1, code);
                assertEquals(1, stmt.executeUpdate());
            }

            final long beforeRefresh = System.currentTimeMillis();
            lock.refreshLocks();

            try (PreparedStatement stmt = observer.prepareStatement("SELECT update_time, expiry_time FROM renew_locks WHERE code = ?")) {
                stmt.setString(1, code);

                try (ResultSet rows = stmt.executeQuery()) {
                    assertTrue(rows.next(), "the renewal must keep the row");
                    final Timestamp updateTime = rows.getTimestamp(1);
                    final Timestamp expiryTime = rows.getTimestamp(2);

                    // Allow for a coarse clock or column precision.
                    assertTrue(updateTime.getTime() >= beforeRefresh - 1_000L, "the refresh UPDATE must have run: update_time=" + updateTime);
                    assertEquals(DBLock.MAX_EXPIRY_TIME_MILLIS, expiryTime.getTime(), "the renewed expiry must be clamped to 9999-12-31: " + expiryTime);
                    assertFalse(rows.next());
                }
            }

            assertTrue(lock.unlock("resource", code));
        }
    }
}
