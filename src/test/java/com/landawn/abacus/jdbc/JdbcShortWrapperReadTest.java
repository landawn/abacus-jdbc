package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.CrudDao;

/**
 * A {@code Short} wrapper target is read through abacus-common's {@code ShortType.get}, which as of abacus-common 8.3.5 reads
 * the column with {@code ResultSet.getObject} and converts the value itself (as the {@code Byte}/{@code Integer}/{@code Long}
 * wrappers do) instead of calling {@code ResultSet.getShort} and {@code wasNull}. Pins the conversions this gives every
 * abacus-jdbc read path of a {@code Short} (fractions are truncated; an out-of-range number fails with an unchecked
 * {@code ArithmeticException} and a non-numeric value with {@code NumberFormatException} rather than with the driver's
 * {@code SQLException}), and that primitive {@code short} targets still read through {@code ResultSet.getShort}.
 */
@TestInstance(Lifecycle.PER_CLASS)
public class JdbcShortWrapperReadTest extends TestBase {

    public static class ShortBean {
        private Long id;
        private Short wrapped;
        private short primitive;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Short getWrapped() {
            return wrapped;
        }

        public void setWrapped(final Short wrapped) {
            this.wrapped = wrapped;
        }

        public short getPrimitive() {
            return primitive;
        }

        public void setPrimitive(final short primitive) {
            this.primitive = primitive;
        }
    }

    @Table("short_src")
    public static class ShortSrc {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    public interface ShortSrcDao extends CrudDao<ShortSrc, Long, ShortSrcDao> {
        @Query("SELECT CAST(NULL AS SMALLINT) FROM short_src WHERE id = 1")
        Short nullValue() throws SQLException;

        @Query("SELECT CAST(-7 AS SMALLINT) FROM short_src WHERE id = 1")
        Short smallintValue() throws SQLException;

        @Query("SELECT CAST(12.5 AS DECIMAL(5, 1)) FROM short_src WHERE id = 1")
        Short decimalValue() throws SQLException;

        @Query("SELECT CAST(70000 AS INT) FROM short_src WHERE id = 1")
        Short outOfRangeValue() throws SQLException;

        @Query("SELECT TRUE FROM short_src WHERE id = 1")
        Short booleanValue() throws SQLException;
    }

    @FunctionalInterface
    private interface ShortRead {
        Short read(String expression) throws Exception;
    }

    @FunctionalInterface
    private interface RowRead<T> {
        T read(ResultSet rs) throws SQLException;
    }

    private JdbcDataSource ds;

    @BeforeAll
    void initDb() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:jdbc_short_wrapper_read;DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE short_src (id BIGINT PRIMARY KEY)");
            st.execute("INSERT INTO short_src (id) VALUES (1)");
        }
    }

    @AfterAll
    void shutdownDb() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("SHUTDOWN");
        }
    }

    private static String select(final String expression) {
        return "SELECT " + expression + " AS wrapped";
    }

    private static String selectPrimitive(final String expression) {
        return "SELECT " + expression + " AS primitive";
    }

    /** Reads the single row of {@code sql} with plain JDBC. */
    private <T> T readRow(final String sql, final RowRead<T> rowRead) throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next());
            return rowRead.read(rs);
        }
    }

    /** Every abacus-jdbc way of reading a column into a {@code Short}. */
    @SuppressWarnings("deprecation")
    private Map<String, ShortRead> wrapperReads() {
        final Map<String, ShortRead> reads = new LinkedHashMap<>();

        reads.put("ColumnGetter.forType(Short.class)", expression -> readRow(select(expression), rs -> Jdbc.ColumnGetter.forType(Short.class).get(rs, 1)));
        reads.put("getColumnValue(rs, 1, Short.class)", expression -> readRow(select(expression), rs -> JdbcUtil.getColumnValue(rs, 1, Short.class)));
        reads.put("getColumnValue(rs, label, Short.class)",
                expression -> readRow(select(expression), rs -> JdbcUtil.getColumnValue(rs, "wrapped", Short.class)));
        reads.put("queryForSingleValue(Short.class)",
                expression -> JdbcUtil.prepareQuery(ds, select(expression)).queryForSingleValue(Short.class).orElseThrow());
        reads.put("list(Short.class)", expression -> {
            final List<Short> values = JdbcUtil.prepareQuery(ds, select(expression)).list(Short.class);
            assertEquals(1, values.size());
            return values.get(0);
        });
        reads.put("list(bean with a Short property)", expression -> {
            final List<ShortBean> beans = JdbcUtil.prepareQuery(ds, "SELECT 1 AS id, " + expression + " AS wrapped").list(ShortBean.class);
            assertEquals(1, beans.size());
            assertEquals(1L, beans.get(0).getId());
            return beans.get(0).getWrapped();
        });
        reads.put("findFirst(BiRowMapper.to(bean with a Short property))",
                expression -> JdbcUtil.prepareQuery(ds, "SELECT 1 AS id, " + expression + " AS wrapped")
                        .findFirst(Jdbc.BiRowMapper.to(ShortBean.class))
                        .orElseThrow()
                        .getWrapped());

        return reads;
    }

    private void assertWrapperReads(final String expression, final Short expected) throws Exception {
        for (final Map.Entry<String, ShortRead> read : wrapperReads().entrySet()) {
            assertEquals(expected, read.getValue().read(expression), read.getKey() + " of " + expression);
        }
    }

    private void assertWrapperReadsThrow(final String expression, final Class<? extends RuntimeException> expected) {
        for (final Map.Entry<String, ShortRead> read : wrapperReads().entrySet()) {
            final Throwable thrown = assertThrows(Throwable.class, () -> read.getValue().read(expression), read.getKey() + " of " + expression);

            // Exactly this class: an unchecked conversion failure, neither wrapped nor the driver's SQLException.
            assertSame(expected, thrown.getClass(), read.getKey() + " of " + expression + " threw " + thrown);
        }
    }

    @Test
    void sqlNullIsReadAsNull() throws Exception {
        for (final String type : Arrays.asList("TINYINT", "SMALLINT", "INT", "BIGINT", "DECIMAL(5, 1)", "DOUBLE PRECISION", "REAL", "BOOLEAN", "VARCHAR(8)")) {
            assertWrapperReads("CAST(NULL AS " + type + ")", null);
        }

        assertEquals(Arrays.asList((short) 5, null),
                JdbcUtil.prepareQuery(ds, "SELECT CAST(5 AS SMALLINT) UNION ALL SELECT NULL ORDER BY 1 NULLS LAST").list(Short.class));
    }

    @Test
    void integralValuesInRangeAreReadAsTheyAre() throws Exception {
        assertWrapperReads("CAST(5 AS TINYINT)", (short) 5);
        assertWrapperReads("CAST(-128 AS TINYINT)", (short) -128);
        assertWrapperReads("CAST(-7 AS SMALLINT)", (short) -7);
        assertWrapperReads("CAST(32767 AS SMALLINT)", Short.MAX_VALUE);
        assertWrapperReads("CAST(-32768 AS SMALLINT)", Short.MIN_VALUE);
        assertWrapperReads("CAST(1234 AS INT)", (short) 1234);
        assertWrapperReads("CAST(32767 AS INT)", Short.MAX_VALUE);
        assertWrapperReads("CAST(-32768 AS BIGINT)", Short.MIN_VALUE);
        assertWrapperReads("CAST(0 AS BIGINT)", (short) 0);
    }

    // ResultSet.getShort of H2 rounds these (12.5 -> 13); the wrapper read truncates toward zero, as the Integer/Long wrapper reads do.
    @Test
    void fractionalValuesAreTruncatedTowardZero() throws Exception {
        assertWrapperReads("CAST(12.5 AS DECIMAL(5, 1))", (short) 12);
        assertWrapperReads("CAST(1.9 AS DECIMAL(5, 2))", (short) 1);
        assertWrapperReads("CAST(-12.5 AS DECIMAL(5, 1))", (short) -12);
        assertWrapperReads("CAST(1.5 AS DOUBLE PRECISION)", (short) 1);
        assertWrapperReads("CAST(-1.9 AS DOUBLE PRECISION)", (short) -1);
        assertWrapperReads("CAST(2.5 AS REAL)", (short) 2);
        // The integer part decides the range check.
        assertWrapperReads("CAST(32767.9 AS DECIMAL(7, 1))", Short.MAX_VALUE);
    }

    @Test
    void outOfRangeNumberThrowsArithmeticException() {
        assertWrapperReadsThrow("CAST(70000 AS INT)", ArithmeticException.class);
        assertWrapperReadsThrow("CAST(-70000 AS INT)", ArithmeticException.class);
        assertWrapperReadsThrow("CAST(70000 AS BIGINT)", ArithmeticException.class);
        assertWrapperReadsThrow("CAST(32768 AS INT)", ArithmeticException.class);
        assertWrapperReadsThrow("CAST(-32769 AS INT)", ArithmeticException.class);
        assertWrapperReadsThrow("CAST(70000.5 AS DECIMAL(7, 1))", ArithmeticException.class);
        assertWrapperReadsThrow("CAST(70000.5 AS DOUBLE PRECISION)", ArithmeticException.class);
    }

    // ResultSet.getShort of H2 reads TRUE as 1 and trims ' 12 '; the wrapper read parses the value's text as an integer token.
    @Test
    void nonNumericValueThrowsNumberFormatException() {
        assertWrapperReadsThrow("TRUE", NumberFormatException.class);
        assertWrapperReadsThrow("FALSE", NumberFormatException.class);
        assertWrapperReadsThrow("' 12 '", NumberFormatException.class);
        assertWrapperReadsThrow("'1.9'", NumberFormatException.class);
        assertWrapperReadsThrow("'abc'", NumberFormatException.class);
    }

    @Test
    void integerTextIsParsed() throws Exception {
        assertWrapperReads("'12'", (short) 12);
        assertWrapperReads("'-32768'", Short.MIN_VALUE);
        assertWrapperReadsThrow("'70000'", ArithmeticException.class);
        // An empty string is read as 0 (ResultSet.getShort of H2 fails with a data conversion error).
        assertWrapperReads("''", (short) 0);
    }

    @Test
    void daoQueryMethodReturningShortConvertsTheSameWay() throws SQLException {
        final ShortSrcDao dao = JdbcUtil.createDao(ShortSrcDao.class, ds);

        assertNull(dao.nullValue());
        assertEquals((short) -7, dao.smallintValue());
        assertEquals((short) 12, dao.decimalValue());
        assertSame(ArithmeticException.class, assertThrows(Throwable.class, dao::outOfRangeValue).getClass());
        assertSame(NumberFormatException.class, assertThrows(Throwable.class, dao::booleanValue).getClass());
    }

    /** What {@code ResultSet.getShort} of the driver gives for the single row: the value, or the class of the failure. */
    private Object driverGetShort(final String expression) throws SQLException {
        return readRow(selectPrimitive(expression), rs -> {
            try {
                return rs.getShort(1);
            } catch (final SQLException e) {
                return SQLException.class;
            }
        });
    }

    private static void assertSameAsDriver(final Object expected, final Callable<Short> primitiveRead, final String description) throws Exception {
        if (expected instanceof Short) {
            assertEquals(expected, primitiveRead.call(), description);
        } else {
            assertTrue(assertThrows(Throwable.class, primitiveRead::call, description) instanceof SQLException, description);
        }
    }

    // The primitive targets are not routed through ShortType: whatever the driver's getShort does (rounding, TRUE as 1,
    // trimmed text, an SQLException for an out-of-range value), they do too.
    @Test
    void primitiveShortTargetsStillReadThroughResultSetGetShort() throws Exception {
        final List<String> expressions = Arrays.asList("CAST(NULL AS SMALLINT)", "CAST(-7 AS SMALLINT)", "CAST(12.5 AS DECIMAL(5, 1))",
                "CAST(1.9 AS DECIMAL(5, 2))", "CAST(-12.5 AS DECIMAL(5, 1))", "CAST(1.5 AS DOUBLE PRECISION)", "CAST(2.5 AS REAL)", "CAST(70000 AS INT)",
                "CAST(70000 AS BIGINT)", "TRUE", "' 12 '", "'1.9'", "''");
        boolean differsFromWrapper = false;
        boolean driverFailure = false;

        for (final String expression : expressions) {
            final Object expected = driverGetShort(expression);
            final String sql = selectPrimitive(expression);

            assertSameAsDriver(expected, () -> JdbcUtil.prepareQuery(ds, sql).queryForShort().orElseThrow(), "queryForShort() of " + expression);
            assertSameAsDriver(expected, () -> JdbcUtil.prepareQuery(ds, sql).queryForSingleValue(short.class).orElseThrow(),
                    "queryForSingleValue(short.class) of " + expression);
            assertSameAsDriver(expected, () -> readRow(sql, rs -> Jdbc.ColumnGetter.forType(short.class).get(rs, 1)),
                    "ColumnGetter.forType(short.class) of " + expression);
            assertSameAsDriver(expected,
                    () -> JdbcUtil.prepareQuery(ds, "SELECT 1 AS id, " + expression + " AS primitive").findFirst(ShortBean.class).orElseThrow().getPrimitive(),
                    "short bean property of " + expression);

            driverFailure |= !(expected instanceof Short);

            if ("CAST(12.5 AS DECIMAL(5, 1))".equals(expression)) {
                differsFromWrapper = !Short.valueOf((short) 12).equals(expected);
            }
        }

        assertSame(Jdbc.ColumnGetter.GET_SHORT, Jdbc.ColumnGetter.forType(short.class));
        // The row set above tells the two routes apart: the driver's getShort does not truncate 12.5 and rejects some values.
        assertTrue(differsFromWrapper);
        assertTrue(driverFailure);
    }

    @Test
    void primitiveShortTargetsReadSqlNullAsZero() throws Exception {
        final String sql = selectPrimitive("CAST(NULL AS SMALLINT)");

        assertEquals((short) 0, JdbcUtil.prepareQuery(ds, sql).queryForShort().orElseThrow());
        assertEquals((short) 0,
                JdbcUtil.prepareQuery(ds, "SELECT 1 AS id, CAST(NULL AS SMALLINT) AS primitive").findFirst(ShortBean.class).orElseThrow().getPrimitive());
        assertFalse(JdbcUtil.prepareQuery(ds, sql + " WHERE 1 = 0").queryForShort().isPresent());
    }

    private static Short getterValueOf(final Object driverValue) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn(driverValue);

        final Short result = Jdbc.ColumnGetter.forType(Short.class).get(rs, 1);

        // The value comes from getObject alone.
        verify(rs, never()).getShort(anyInt());
        verify(rs, never()).getShort(anyString());
        verify(rs, never()).wasNull();

        return result;
    }

    // Values a driver may return from getObject that H2 does not produce for these column types.
    @Test
    void driverValueOfGetObjectIsConverted() throws SQLException {
        final Short same = Short.valueOf((short) 12345);

        assertSame(same, getterValueOf(same));
        assertNull(getterValueOf(null));
        assertEquals((short) 3, getterValueOf(Byte.valueOf((byte) 3)));
        assertEquals((short) -9, getterValueOf(Long.valueOf(-9L)));
        assertEquals(Short.MAX_VALUE, getterValueOf(BigInteger.valueOf(32767)));
        assertEquals((short) 2, getterValueOf(Float.valueOf(2.9f)));
        assertEquals((short) -2, getterValueOf(Double.valueOf(-2.9d)));
        assertEquals((short) 12, getterValueOf(new BigDecimal("12.999")));
        assertEquals((short) 42, getterValueOf("42"));

        assertSame(ArithmeticException.class, assertThrows(Throwable.class, () -> getterValueOf(BigInteger.valueOf(32768))).getClass());
        assertSame(ArithmeticException.class, assertThrows(Throwable.class, () -> getterValueOf(Long.MAX_VALUE)).getClass());
        assertSame(ArithmeticException.class, assertThrows(Throwable.class, () -> getterValueOf(Double.NaN)).getClass());
        assertSame(ArithmeticException.class, assertThrows(Throwable.class, () -> getterValueOf(Double.POSITIVE_INFINITY)).getClass());
        assertSame(NumberFormatException.class, assertThrows(Throwable.class, () -> getterValueOf(Boolean.TRUE)).getClass());
        assertSame(NumberFormatException.class, assertThrows(Throwable.class, () -> getterValueOf(" 12 ")).getClass());
    }

    @Test
    void driverFailureOfGetObjectPropagates() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final SQLException failure = new SQLException("getObject failed");
        when(rs.getObject(1)).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> Jdbc.ColumnGetter.forType(Short.class).get(rs, 1)));
    }
}
