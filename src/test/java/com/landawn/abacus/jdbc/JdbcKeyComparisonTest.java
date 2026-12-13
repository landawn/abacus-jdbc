package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.TimeZone;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.query.Filters;

import lombok.Data;

@Tag("integration")
class JdbcKeyComparisonTest extends TestBase {
    private final JdbcDataSource ds = new JdbcDataSource();
    private Connection connection;
    private EntryDao dao;
    private Entry stored;
    private Entry alias;

    @BeforeEach
    void openDatabase() throws SQLException {
        ds.setURL("jdbc:h2:mem:jdbc_key_comparison_" + System.nanoTime());
        connection = ds.getConnection();
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("CREATE TABLE time_entry(stamp TIMESTAMP(9) PRIMARY KEY, zoned TIMESTAMP(9), work_day DATE, tick TIME, "
                    + "gain DOUBLE, weight REAL, label VARCHAR(20))");
            stmt.execute("INSERT INTO time_entry VALUES(TIMESTAMP '2025-01-10 12:00:00.123456789', TIMESTAMP '2025-01-10 13:00:00.987654321', "
                    + "DATE '2025-01-10', TIME '12:00:00', 0.0, 0.0, 'stored')");
        }

        dao = JdbcUtil.createDao(EntryDao.class, ds);
        stored = dao.list(Filters.isNotNull("stamp")).getFirst();
        // Derive both spellings from the driver's local representation so the test also works in UTC.
        final ZoneOffset offset = stored.getStamp().getOffset().equals(ZoneOffset.UTC) ? ZoneOffset.ofHours(7) : ZoneOffset.UTC;
        alias = new Entry();
        alias.setStamp(stored.getStamp().withOffsetSameInstant(offset));
        alias.setZoned(stored.getZoned().withZoneSameInstant(offset));
        alias.setWorkDay(new Date(stored.getWorkDay().getTime() + 123_456L));
        alias.setTick(new Time(stored.getTick().getTime() + 86_400_000L));
        alias.setGain(-0.0d);
        alias.setWeight(-0.0f);
        alias.setLabel("stale");
        assertNotEquals(stored.getStamp(), alias.getStamp());
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        if (connection != null) {
            connection.close();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 10 })
    void refreshesBothSpellingsWhilePreservingTheOriginalId(final int batchSize) throws SQLException {
        final OffsetDateTime original = alias.getStamp();
        final Entry missing = new Entry();
        missing.setStamp(original.plusNanos(1));
        missing.setLabel("unmatched");
        stored.setLabel("stale");
        assertEquals(2, dao.batchRefresh(List.of(alias, stored, missing), List.of("label"), batchSize));
        assertSame(original, alias.getStamp());
        assertEquals("stored", stored.getLabel());
        assertEquals("stored", alias.getLabel());
        assertEquals("unmatched", missing.getLabel());
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 10 })
    void upsertFindsOneRowAcrossOffsets(final int batchSize) throws SQLException {
        final List<Entry> result = dao.batchUpsert(List.of(stored, alias), List.of("stamp"), batchSize);
        assertSame(result.getFirst(), result.getLast());
        assertEquals("stale", dao.getOrNull(stored.getStamp()).getLabel());
        assertEquals(1, dao.list(Filters.isNotNull("stamp")).size());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void batchOperationsUseTheActualPrecisionOfTheBoundKey(final boolean microseconds) throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("UPDATE time_entry SET stamp = TIMESTAMP '2025-01-10 12:00:00.123456000'");
        }
        final DataSource source = microseconds ? withMicrosecondBindings(DataSource.class, ds) : ds;
        final EntryDao entries = JdbcUtil.createDao(EntryDao.class, source);
        final Entry exact = entries.list(Filters.isNotNull("stamp")).getFirst();
        final Entry other = new Entry();
        final OffsetDateTime original = exact.getStamp().plusNanos(1);
        other.setStamp(original);
        other.setLabel("untouched");
        final List<Entry> batch = List.of(exact, other);

        // The scalar query is the reference for both cases. Do not round the application's ID in place.
        assertEquals(microseconds, entries.getOrNull(original) != null);
        assertEquals(microseconds ? 2 : 1, entries.batchRefresh(batch, List.of("label")));
        assertEquals(microseconds ? "stored" : "untouched", other.getLabel());
        assertSame(original, other.getStamp());

        final Owner first = owner(exact);
        final Owner second = owner(other);
        JdbcUtil.createDao(OwnerDao.class, source).loadJoinEntities(List.of(first, second), "byStamp");
        assertEquals(List.of(exact), first.getByStamp());
        assertEquals(microseconds ? List.of(exact) : List.of(), second.getByStamp());

        other.setLabel("last");
        final List<Entry> saved = entries.batchUpsert(batch, List.of("stamp"));
        if (microseconds) {
            assertSame(saved.getFirst(), saved.getLast());
        } else {
            assertNotSame(saved.getFirst(), saved.getLast());
        }
        assertEquals(microseconds ? "last" : "stored", entries.getOrNull(exact.getStamp()).getLabel());
        assertEquals("last", entries.getOrNull(original).getLabel());
        assertEquals(microseconds ? 1 : 2, entries.count(Filters.isNotNull("stamp")));
    }

    // Simulate a driver such as Connector/J with an H2 TIMESTAMP(9) column. Only the actual
    // JDBC parameter loses precision, so the same key pair also exercises a nanosecond-capable driver.
    private static <T> T withMicrosecondBindings(final Class<T> type, final T delegate) {
        return type.cast(Proxy.newProxyInstance(JdbcKeyComparisonTest.class.getClassLoader(), new Class<?>[] { type }, (proxy, method, args) -> {
            if ("equals".equals(method.getName())) {
                return proxy == args[0];
            }
            if ("setTimestamp".equals(method.getName()) && args[1] instanceof final Timestamp stamp) {
                args[1] = Timestamp.from(stamp.toInstant().truncatedTo(ChronoUnit.MICROS));
            }
            try {
                final Object result = method.invoke(delegate, args);
                return switch (method.getName()) {
                    case "getConnection" -> withMicrosecondBindings(Connection.class, (Connection) result);
                    case "prepareStatement" -> withMicrosecondBindings(PreparedStatement.class, (PreparedStatement) result);
                    default -> result;
                };
            } catch (final InvocationTargetException e) {
                throw e.getCause();
            }
        }));
    }

    @Test
    void upsertMatchesSqlDateAndTimeSignedZerosAndZonesTogether() throws SQLException {
        final List<Entry> result = dao.batchUpsert(List.of(stored, alias), List.of("zoned", "workDay", "tick", "gain", "weight"));
        assertSame(result.getFirst(), result.getLast());
        assertEquals(stored.getStamp(), result.getLast().getStamp());
        assertEquals("stale", dao.getOrNull(stored.getStamp()).getLabel());
    }

    @ParameterizedTest
    @ValueSource(strings = { "byStamp", "byComponents" })
    void batchJoinsResolveAmbiguousNativeKeys(final String property) throws SQLException {
        final OwnerDao owners = JdbcUtil.createDao(OwnerDao.class, ds);
        final Owner first = owner(stored);
        final Owner second = owner(alias);
        owners.loadJoinEntities(List.of(first, second), property);
        for (final Owner item : List.of(first, second)) {
            assertEquals(List.of(stored), property.equals("byStamp") ? item.getByStamp() : item.getByComponents());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 10 })
    void timeWithTimeZoneMatchesEquivalentOffsetsAndKeepsNanoseconds(final int batchSize) throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("CREATE TABLE clock_entry(alarm TIME(9) WITH TIME ZONE PRIMARY KEY, label VARCHAR(20))");
            stmt.execute("INSERT INTO clock_entry VALUES(TIME WITH TIME ZONE '08:30:00.123456789+00', 'stored')");
        }

        final ClockDao clocks = JdbcUtil.createDao(ClockDao.class, ds);
        final ClockEntry exact = clocks.list(Filters.isNotNull("alarm")).getFirst();
        final OffsetTime differentOffset = exact.getAlarm().withOffsetSameInstant(ZoneOffset.ofHours(1));
        final ClockEntry equivalent = new ClockEntry();
        equivalent.setAlarm(differentOffset);
        final ClockEntry missing = new ClockEntry();
        missing.setAlarm(differentOffset.plusNanos(1));
        missing.setLabel("untouched");

        assertEquals("stored", clocks.getOrNull(differentOffset).getLabel());
        assertEquals(2, clocks.batchRefresh(List.of(equivalent, exact, missing), List.of("label"), batchSize));
        assertSame(differentOffset, equivalent.getAlarm());
        assertEquals("stored", equivalent.getLabel());
        assertEquals("untouched", missing.getLabel());

        final Owner first = new Owner();
        first.setAlarm(exact.getAlarm());
        final Owner second = new Owner();
        second.setAlarm(differentOffset);
        JdbcUtil.createDao(OwnerDao.class, ds).loadJoinEntities(List.of(first, second), "byClock");
        assertEquals(List.of(exact), first.getByClock());
        assertEquals(List.of(exact), second.getByClock());

        equivalent.setLabel("updated");
        final List<ClockEntry> result = clocks.batchUpsert(List.of(exact, equivalent), List.of("alarm"), batchSize);
        assertSame(result.getFirst(), result.getLast());
        assertEquals("updated", clocks.getOrNull(exact.getAlarm()).getLabel());
    }

    @Data
    @Table("clock_entry")
    public static class ClockEntry {
        @Id
        private OffsetTime alarm;
        private String label;
    }

    public interface ClockDao extends CrudDao<ClockEntry, OffsetTime, ClockDao> {
    }

    @Test
    void acceptsCalendarSubtypesAndVerifiesTheirInstant() throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("CREATE TABLE calendar_entry(stamp TIMESTAMP PRIMARY KEY, label VARCHAR(20))");
            stmt.execute("INSERT INTO calendar_entry VALUES(TIMESTAMP '2025-01-10 12:01:02.345', 'stored')");
        }
        final CalendarEntryDao entries = JdbcUtil.createDao(CalendarEntryDao.class, ds);
        final CalendarEntry first = entries.list(Filters.isNotNull("stamp")).getFirst();
        final Calendar secondKey = (Calendar) first.getStamp().clone();
        secondKey.setTimeZone(TimeZone.getTimeZone(first.getStamp().getTimeZone().getRawOffset() == 0 ? "GMT+07:00" : "GMT"));
        assertNotEquals(first.getStamp(), secondKey);
        final CalendarEntry second = new CalendarEntry();
        second.setStamp(secondKey);

        assertEquals(1, entries.batchGet(List.of(secondKey, first.getStamp())).size());
        assertEquals(2, entries.batchRefresh(List.of(first, second), List.of("label")));
        assertEquals("stored", second.getLabel());
        assertSame(secondKey, second.getStamp());
    }

    @Test
    void concreteCalendarDeclarationStillUsesOneIdColumn() throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("CREATE TABLE calendar_entry(stamp TIMESTAMP PRIMARY KEY, label VARCHAR(20))");
            stmt.execute("INSERT INTO calendar_entry VALUES(TIMESTAMP '2025-01-10 12:01:02.345', 'stored')");
        }

        final GregorianEntryDao entries = JdbcUtil.createDao(GregorianEntryDao.class, ds);
        final GregorianEntry entry = entries.list(Filters.isNotNull("stamp")).getFirst();
        final GregorianCalendar key = (GregorianCalendar) entry.getStamp().clone();
        assertEquals("stored", entries.getOrNull(key).getLabel());
        assertEquals(List.of(entry), entries.batchGet(List.of(key, entry.getStamp()), 1));
    }

    @Data
    @Table("calendar_entry")
    public static class CalendarEntry {
        @Id
        private Calendar stamp;
        private String label;
    }

    public interface CalendarEntryDao extends CrudDao<CalendarEntry, Calendar, CalendarEntryDao> {
    }

    @Data
    @Table("calendar_entry")
    public static class GregorianEntry {
        @Id
        private GregorianCalendar stamp;
        private String label;
    }

    public interface GregorianEntryDao extends CrudDao<GregorianEntry, GregorianCalendar, GregorianEntryDao> {
    }

    private static Owner owner(final Entry entry) {
        final Owner owner = new Owner();
        owner.setStamp(entry.getStamp());
        owner.setZoned(entry.getZoned());
        owner.setWorkDay(entry.getWorkDay());
        owner.setTick(entry.getTick());
        owner.setGain(entry.getGain());
        owner.setWeight(entry.getWeight());
        return owner;
    }

    @Data
    @Table("time_entry")
    public static class Entry {
        @Id
        private OffsetDateTime stamp;
        private ZonedDateTime zoned;
        private Date workDay;
        private Time tick;
        private Double gain;
        private Float weight;
        private String label;
    }

    @Data
    @Table("time_owner")
    public static class Owner {
        @Id
        private Long id;
        private OffsetDateTime stamp;
        private ZonedDateTime zoned;
        private Date workDay;
        private Time tick;
        private Double gain;
        private Float weight;
        private OffsetTime alarm;
        @JoinedBy("alarm")
        private List<ClockEntry> byClock;
        @JoinedBy("stamp")
        private List<Entry> byStamp;
        @JoinedBy({ "zoned", "workDay", "tick", "gain", "weight" })
        private List<Entry> byComponents;
    }

    public interface EntryDao extends CrudDao<Entry, OffsetDateTime, EntryDao> {
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    public interface OwnerDao extends CrudDao<Owner, Long, OwnerDao>, CrudJoinEntityHelper<Owner, Long, OwnerDao> {
    }
}
