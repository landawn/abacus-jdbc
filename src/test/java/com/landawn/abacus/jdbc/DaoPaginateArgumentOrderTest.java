package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.RecordDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Dataset;

@Tag("2025")
class DaoPaginateArgumentOrderTest {
    private static final String NULL_CONDITION = "Condition for \"paginate\" cannot be null";

    private java.sql.Connection keepAlive;
    private RecordDao dao;

    @BeforeEach
    void openDatabase() throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:paginate_order_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        keepAlive = source.getConnection();
        try (var statement = keepAlive.createStatement()) {
            statement.execute("CREATE TABLE coverage_record (id BIGINT PRIMARY KEY, name VARCHAR(32), score INT)");
            statement.execute("INSERT INTO coverage_record (id) VALUES (1), (2), (3)");
        }
        dao = JdbcUtil.createDao(RecordDao.class, source);
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        try (var statement = keepAlive.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
        } finally {
            keepAlive.close();
        }
    }

    private List<Executable> everyOverload(final Condition cond, final int pageSize, final Jdbc.BiParametersSetter<PreparedQuery, ?> setter,
            final boolean nullExtractor) {
        @SuppressWarnings({ "unchecked", "rawtypes" })
        final Jdbc.BiParametersSetter<PreparedQuery, Object> any = (Jdbc.BiParametersSetter) setter;
        @SuppressWarnings({ "unchecked", "rawtypes" })
        final Jdbc.BiParametersSetter<PreparedQuery, Dataset> pages = (Jdbc.BiParametersSetter) setter;
        final Jdbc.ResultExtractor<Object> extractor = nullExtractor ? null : rs -> null;
        final Jdbc.BiResultExtractor<Object> biExtractor = nullExtractor ? null : (rs, labels) -> null;
        final List<String> names = List.of("id");
        return List.of(() -> dao.paginate(cond, pageSize, pages), () -> dao.paginate(cond, pageSize, any, extractor),
                () -> dao.paginate(cond, pageSize, any, biExtractor), () -> dao.paginate(names, cond, pageSize, pages),
                () -> dao.paginate(names, cond, pageSize, any, extractor), () -> dao.paginate(names, cond, pageSize, any, biExtractor));
    }

    @Test
    void aNullConditionIsReportedBeforeTheOtherPageArguments() {
        // Previously the page size, setter and extractor were checked first, so these calls named another argument.
        for (final Executable call : everyOverload(null, 0, null, true)) {
            assertEquals(NULL_CONDITION, assertThrows(IllegalArgumentException.class, call).getMessage());
        }
        for (final Executable call : everyOverload(null, 2, (q, previous) -> {
        }, false)) {
            assertEquals(NULL_CONDITION, assertThrows(IllegalArgumentException.class, call).getMessage());
        }
    }

    @Test
    void theRemainingArgumentsAreStillCheckedBeforeTheOrderOfTheCondition() {
        // Checking ORDER BY can require the database dialect. Invalid arguments are rejected without that lookup.
        final Condition unordered = Filters.eq("id", 1L);
        for (final Executable call : everyOverload(unordered, 0, (q, previous) -> {
        }, false)) {
            assertTrue(assertThrows(IllegalArgumentException.class, call).getMessage().contains("pageSize"));
        }
        for (final Executable call : everyOverload(unordered, 2, (q, previous) -> {
        }, false)) {
            assertTrue(assertThrows(IllegalArgumentException.class, call).getMessage().contains("must have \"orderBy\""));
        }
    }
}
