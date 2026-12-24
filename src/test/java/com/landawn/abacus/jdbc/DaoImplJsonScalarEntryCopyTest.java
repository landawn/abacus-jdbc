package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;

/**
 * The JSON cache copy of a map copied entry by entry (here because of a {@code Timestamp} value or a {@code null} key)
 * holds the same scalar values as that of a map copied in one parsing pass, whether or not a scalar skips the round trip.
 */
@Tag("integration")
class DaoImplJsonScalarEntryCopyTest extends TestBase {
    private static com.zaxxer.hikari.HikariDataSource dataSource;
    private static RowDao dao;
    private static Object result;

    @BeforeAll
    static void setUp() {
        dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:json_scalar_entry_copy", "sa", "");
        dao = JdbcUtil.createDao(RowDao.class, dataSource);
    }

    @AfterAll
    static void tearDown() {
        dataSource.close();
        result = null;
    }

    public static class Row {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    @SuppressWarnings("unchecked")
    public interface RowDao extends NonUpdateCrudDao<Row, Long, RowDao> {
        @CacheResult(serialization = CacheSerialization.JSON)
        default List<Map<String, Object>> listRows(final String key) {
            return (List<Map<String, Object>>) result;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Map<String, Long> getCounts(final String key) {
            return (Map<String, Long>) result;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Map<String, Number> getNumbers(final String key) {
            return (Map<String, Number>) result;
        }
    }

    @Test
    void untypedScalarsAreReadAsInASinglePass() {
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("integer", -7);
        row.put("small", 5L);
        row.put("large", 1L << 40);
        row.put("flag", true);
        row.put("text", "1");
        row.put("ratio", 2.5);
        final Map<String, Object> rowWithDate = new LinkedHashMap<>(row);
        rowWithDate.put("created", new Timestamp(1234));

        result = List.of(row);
        dao.listRows("single pass");
        final Map<String, Object> expected = dao.listRows("single pass").getFirst();
        result = List.of(rowWithDate);
        dao.listRows("by entry");
        final Map<String, Object> copy = dao.listRows("by entry").getFirst();

        assertNotSame(rowWithDate, copy);
        assertEquals(new Timestamp(1234), copy.remove("created"));
        assertEquals(expected, copy);
        assertEquals(5, copy.get("small")); // an untyped number is read as an Integer if it fits
        assertEquals(1L << 40, copy.get("large"));
    }

    @Test
    void declaredNumbersKeepTheirType() {
        final Map<String, Long> counts = new LinkedHashMap<>();
        counts.put(null, 1L);
        counts.put("a", 1L << 40);
        result = counts;
        dao.getCounts("counts");
        final Map<String, Long> countsCopy = dao.getCounts("counts");
        assertNotSame(counts, countsCopy);
        assertEquals(counts, countsCopy);

        final Map<String, Number> numbers = new LinkedHashMap<>();
        numbers.put(null, 1);
        numbers.put("a", 2.5);
        result = numbers;
        dao.getNumbers("numbers");
        final Map<String, Number> numbersCopy = dao.getNumbers("numbers");
        assertNotSame(numbers, numbersCopy);
        assertEquals(numbers, numbersCopy);
    }
}
