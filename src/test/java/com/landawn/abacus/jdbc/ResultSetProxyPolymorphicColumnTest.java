package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

@Tag("integration")
@Tag("2025")
public class ResultSetProxyPolymorphicColumnTest extends TestBase {

    @Test
    void aDateInTheFirstRowDoesNotForceLaterJavaObjectsThroughGetDate() throws Exception {
        final Date date = Date.valueOf("2026-01-02");
        final Timestamp timestamp = Timestamp.valueOf("2026-01-03 12:34:56.123456789");

        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:polymorphic_column");
             Statement statement = connection.createStatement()) {
            statement.execute("create table items (id integer, payload java_object)");
            try (PreparedStatement insert = connection.prepareStatement("insert into items values (?, ?)")) {
                int id = 0;
                for (Object value : new Object[] { date, timestamp, "text", null }) {
                    insert.setInt(1, ++id);
                    insert.setObject(2, value, Types.JAVA_OBJECT);
                    insert.executeUpdate();
                }
            }

            for (boolean byLabel : new boolean[] { false, true }) {
                try (ResultSet result = ResultSetProxy.wrap(statement.executeQuery("select payload from items order by id"))) {
                    assertEquals(Object.class.getName(), result.getMetaData().getColumnClassName(1));
                    assertTrue(result.next());
                    assertEquals(date, getValue(result, byLabel));
                    assertTrue(result.next());
                    final Object actualTimestamp = getValue(result, byLabel);
                    assertInstanceOf(Timestamp.class, actualTimestamp);
                    assertEquals(timestamp, actualTimestamp);
                    assertTrue(result.next());
                    assertEquals("text", getValue(result, byLabel));
                    assertTrue(result.next());
                    assertNull(getValue(result, byLabel));
                }
            }
        }
    }

    @Test
    void oracleTemporalTypesInFirstRowOfPolymorphicColumnDoNotForceLaterRowsThroughDateOrTimestampGetters() throws Exception {
        final Date sqlDate = Date.valueOf("2026-01-02");
        final Timestamp sqlTimestamp = Timestamp.valueOf("2026-01-03 12:34:56.123");

        for (final Object firstRowOracleVal : new Object[] { new oracle.sql.TIMESTAMP(sqlTimestamp), new oracle.sql.TIMESTAMPTZ(),
                new oracle.sql.TIMESTAMPLTZ(), new oracle.sql.DATE(sqlDate) }) {
            for (final boolean byLabel : new boolean[] { false, true }) {
                final ResultSet delegate = org.mockito.Mockito.mock(ResultSet.class);
                final java.sql.ResultSetMetaData meta = org.mockito.Mockito.mock(java.sql.ResultSetMetaData.class);
                org.mockito.Mockito.when(delegate.getMetaData()).thenReturn(meta);
                org.mockito.Mockito.when(meta.getColumnCount()).thenReturn(1);
                org.mockito.Mockito.when(meta.getColumnClassName(1)).thenReturn(Object.class.getName());
                org.mockito.Mockito.when(delegate.findColumn("payload")).thenReturn(1);
                org.mockito.Mockito.when(delegate.getObject(1)).thenReturn(firstRowOracleVal, "second-row-text");
                org.mockito.Mockito.when(delegate.getTimestamp(1)).thenReturn(sqlTimestamp);
                org.mockito.Mockito.when(delegate.getDate(1)).thenReturn(sqlDate);

                final ResultSet result = ResultSetProxy.wrap(delegate);
                final Object row1 = getValue(result, byLabel);
                if (firstRowOracleVal instanceof oracle.sql.DATE) {
                    assertEquals(sqlDate, row1);
                } else {
                    assertEquals(sqlTimestamp, row1);
                }

                // Row 2 holds a String in the polymorphic column; it must be read via getObject(1), not getDate/getTimestamp.
                assertEquals("second-row-text", getValue(result, byLabel));
                org.mockito.Mockito.verify(delegate, org.mockito.Mockito.atMostOnce()).getTimestamp(1);
                org.mockito.Mockito.verify(delegate, org.mockito.Mockito.atMostOnce()).getDate(1);
            }
        }
    }

    private static Object getValue(final ResultSet result, final boolean byLabel) throws Exception {
        return byLabel ? result.getObject("payload") : result.getObject(1);
    }
}
