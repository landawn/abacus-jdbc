package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.DaoUtil;

import lombok.Data;

class JdbcTimestampOverlapTest extends TestBase {
    @Test
    void timestampHintsPreserveNanosAndAcceptTheFullInstantRange() {
        final List<Instant> limits = List.of(Instant.MIN, Instant.MAX.minusNanos(1), Instant.ofEpochMilli(Long.MIN_VALUE),
                Instant.ofEpochMilli(Long.MAX_VALUE));
        for (final Instant instant : limits) {
            assertNotEquals(DaoUtil.normalizedMatchCandidate(instant), DaoUtil.normalizedMatchCandidate(instant.plusNanos(1)));
        }

        for (final OffsetDateTime time : List.of(OffsetDateTime.MIN, OffsetDateTime.MAX)) {
            assertEquals(DaoUtil.normalizedMatchCandidate(time.toInstant()), DaoUtil.normalizedMatchCandidate(time));
            assertEquals(DaoUtil.normalizedMatchCandidate(time), DaoUtil.normalizedMatchCandidate(time.toZonedDateTime()));
        }

        assertNotEquals(DaoUtil.normalizedMatchCandidate(Timestamp.from(Instant.EPOCH)),
                DaoUtil.normalizedMatchCandidate(Timestamp.from(Instant.EPOCH.plusNanos(1))));
    }

    @Test
    void matchesBothOccurrencesOfTheRepeatedHour(@TempDir final Path directory) throws Exception {
        // H2 uses the JVM default zone for setTimestamp. Keep that zone local to this test process.
        final Path output = directory.resolve("timestamp-overlap.log");
        final String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        final Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(), "-Xms16m", "-Xmx256m",
                "-XX:+UseSerialGC", "-XX:ActiveProcessorCount=2", "-Duser.timezone=America/Los_Angeles", "-cp", System.getProperty("java.class.path"),
                JdbcTimestampOverlapTest.class.getName()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(child.waitFor(60, TimeUnit.SECONDS), "Timestamp overlap test timed out");
            if (child.exitValue() != 0) {
                final String log = Files.readString(output);
                fail("Timestamp overlap test failed\n" + log.substring(Math.max(0, log.length() - 4096)));
            }
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }
    }

    public static void main(final String[] args) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:timestamp_overlap");
        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE overlap_entry(stamp TIMESTAMP(9) PRIMARY KEY, sql_stamp TIMESTAMP(9), date_stamp TIMESTAMP(9), "
                    + "offset_stamp TIMESTAMP(9), zoned_stamp TIMESTAMP(9), calendar_stamp TIMESTAMP(9), label VARCHAR(20))");
            final String stamps = String.join(", ", Collections.nCopies(6, "TIMESTAMP '2025-11-02 01:30:00.123'"));
            statement.execute("INSERT INTO overlap_entry VALUES (" + stamps + ", 'stored')");

            final EntryDao dao = JdbcUtil.createDao(EntryDao.class, source);
            final Instant earlier = Instant.parse("2025-11-02T08:30:00.123Z");
            final Instant later = earlier.plusSeconds(3600);
            final Entry stored = dao.getOrNull(earlier);
            assertEquals(earlier, stored.stamp);
            assertEquals(earlier, dao.getOrNull(later).stamp);

            final Entry alias = new Entry();
            alias.stamp = later;
            alias.sqlStamp = Timestamp.from(later);
            alias.dateStamp = Date.from(later);
            alias.zonedStamp = later.atZone(ZoneId.systemDefault());
            alias.offsetStamp = alias.zonedStamp.toOffsetDateTime();
            alias.calendarStamp = Calendar.getInstance();
            alias.calendarStamp.setTimeInMillis(later.toEpochMilli());
            final List<Entry> entries = List.of(stored, alias);
            assertEquals(2, dao.batchRefresh(entries, List.of("label"), 10));
            assertEquals("stored", alias.label);
            assertSame(later, alias.stamp);

            dao.loadJoinEntities(entries, "matches");
            assertEquals(earlier, stored.matches.getFirst().stamp);
            assertEquals(earlier, alias.matches.getFirst().stamp);

            final List<String> keys = List.of("stamp", "sqlStamp", "dateStamp", "offsetStamp", "zonedStamp", "calendarStamp");
            for (final int batchSize : List.of(1, 10)) {
                alias.label = "updated" + batchSize;
                final List<Entry> saved = dao.batchUpsert(entries, keys, batchSize);
                assertSame(saved.getFirst(), saved.getLast());
                assertEquals(alias.label, dao.getOrNull(earlier).label);
            }
        }
    }

    @Data
    @Table("overlap_entry")
    public static class Entry {
        @Id
        private Instant stamp;
        private Timestamp sqlStamp;
        private Date dateStamp;
        private OffsetDateTime offsetStamp;
        private ZonedDateTime zonedStamp;
        private Calendar calendarStamp;
        private String label;
        @JoinedBy({ "stamp", "sqlStamp", "dateStamp", "offsetStamp", "zonedStamp", "calendarStamp" })
        private List<Entry> matches;
    }

    public interface EntryDao extends CrudDao<Entry, Instant, EntryDao>, CrudJoinEntityHelper<Entry, Instant, EntryDao> {
    }
}
