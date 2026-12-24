package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.SimpleResultSet;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;

@Tag("base-test")
@Tag("integration")
public class BatchGetDelegatedCacheTest {
    private static final List<String> IDS = List.of("abc", "ABC");

    public interface BaseRow {
    }

    @Table(name = "cache_rows")
    public static class Row implements BaseRow {
        @Id
        public String code;
    }

    public static class Other {
        @Id
        public long id;
    }

    interface Lookup {
        List<Row> read(Condition condition) throws SQLException;
    }

    public interface Outer extends CrudDao<Row, String, Outer> {
        ThreadLocal<Lookup> LOOKUP = new ThreadLocal<>();

        @Override
        default List<Row> list(final Collection<String> names, final Condition condition) throws SQLException {
            return LOOKUP.get().read(condition);
        }
    }

    public interface Queries<R> {
        @Query("SELECT code FROM cache_rows WHERE {condition}")
        List<R> read(@SqlFragment("condition") Condition condition) throws SQLException;

        @CacheResult(enabled = true)
        default Optional<R> findOptional(final Condition condition) throws SQLException {
            return read(condition).stream().findFirst();
        }

        @CacheResult(enabled = true)
        default Map<String, List<R>> findMap(final Condition condition) throws SQLException {
            final Map<String, List<R>> result = new HashMap<>();
            result.put("rows", read(condition));
            return result;
        }

        @CacheResult(enabled = true)
        default Tuple2<List<R>, Jdbc.OutParamResult> findPair(final Condition condition) throws SQLException {
            return Tuple.of(read(condition), null);
        }

        @CacheResult(enabled = true)
        default Tuple2<String, List<R>> findSecond(final Condition condition) throws SQLException {
            return Tuple.of("rows", read(condition));
        }

        @CacheResult(enabled = true)
        default Map<R, String> findKeys(final Condition condition) throws SQLException {
            final Map<R, String> result = new HashMap<>();
            for (final R row : read(condition)) {
                result.put(row, "row");
            }
            return result;
        }
    }

    public interface Delegate extends ReadOnlyDao<Other, Delegate>, Queries<Row> {
        @CacheResult(enabled = true)
        default List<BaseRow> findBase(final Condition condition) throws SQLException {
            return new ArrayList<>(read(condition));
        }

        @CacheResult(enabled = true)
        default List<Object> findObjects(final Condition condition) throws SQLException {
            return new ArrayList<>(read(condition));
        }

        @CacheResult(enabled = true)
        default Object findScalar() {
            return SCALAR_CALLS.get().incrementAndGet();
        }
    }

    private static final ThreadLocal<AtomicInteger> SCALAR_CALLS = ThreadLocal.withInitial(AtomicInteger::new);

    private static JdbcDataSource database() {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:delegated_" + UUID.randomUUID());
        return ds;
    }

    private static void populate(final Connection db) throws SQLException {
        try (var stmt = db.createStatement()) {
            stmt.execute("CREATE TABLE cache_rows (code VARCHAR_IGNORECASE(10) PRIMARY KEY)");
            stmt.execute("INSERT INTO cache_rows VALUES ('abc')");
        }
    }

    private static void checkAliases(final Outer dao, final Lookup lookup) throws SQLException {
        Outer.LOOKUP.set(lookup);
        try {
            assertEquals(1, dao.batchGet(IDS, 1).size());
            // Warm both delegate entries outside projection capture. Reverse the IDs to avoid
            // hitting the completed outer batch while reusing the exact same delegated queries.
            for (final String key : IDS) {
                assertEquals(1, dao.batchGet(List.of(key), 1).size());
            }
            assertEquals(List.of("abc"), dao.batchGet(IDS.reversed(), 1).stream().map(row -> row.code).toList());
            assertFalse(BatchProjection.isReading(dao));
        } finally {
            Outer.LOOKUP.remove();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void wrappedAndBroadResultsAreFreshButUnrelatedScalarsRemainCached(final boolean local) throws SQLException {
        final JdbcDataSource ds = database();
        try (var db = ds.getConnection()) {
            populate(db);
            final Outer dao = JdbcUtil.createDao(Outer.class, ds);
            final Delegate delegate = JdbcUtil.createDao(Delegate.class, ds, JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            final List<Lookup> lookups = List.of(c -> delegate.findOptional(c).stream().toList(), c -> delegate.findMap(c).get("rows"),
                    c -> new ArrayList<>(delegate.findKeys(c).keySet()), c -> delegate.findSecond(c)._2, c -> delegate.findPair(c)._1,
                    c -> delegate.findBase(c).stream().map(Row.class::cast).toList(), c -> delegate.findObjects(c).stream().map(Row.class::cast).toList());
            for (final Lookup lookup : lookups) {
                try (var scope = local ? JdbcUtil.openDaoCacheScope() : null) {
                    final Object cached = delegate.findScalar();
                    checkAliases(dao, condition -> {
                        assertEquals(cached, delegate.findScalar());
                        return lookup.read(condition);
                    });
                }
            }
            assertEquals(local ? lookups.size() : 1, SCALAR_CALLS.get().get());
        } finally {
            SCALAR_CALLS.remove();
        }
    }

    public interface Procedures extends Dao<Other, Procedures> {
        @Query(value = "{call get_rows(?)}", procedure = true, op = QueryOperation.listAll)
        List<List<Row>> findAll(String key) throws SQLException;
    }

    // H2 also calls the alias with a null key to discover the result columns.
    public static ResultSet rows(final String key) {
        final SimpleResultSet rows = new SimpleResultSet();
        rows.addColumn("CODE", Types.VARCHAR, 10, 0);
        if ("abc".equalsIgnoreCase(key)) {
            rows.addRow("abc");
        }
        return rows;
    }

    @Test
    void procedureResultSetsUseTheInnermostRowType() throws SQLException {
        final JdbcDataSource ds = database();
        try (var db = ds.getConnection();
             var stmt = db.createStatement();
             var scope = JdbcUtil.openDaoCacheScope()) {
            populate(db);
            stmt.execute("CREATE ALIAS get_rows FOR 'com.landawn.abacus.jdbc.BatchGetDelegatedCacheTest.rows'");
            final Procedures procedures = JdbcUtil.createDao(Procedures.class, ds);
            checkAliases(JdbcUtil.createDao(Outer.class, ds), condition -> {
                final Object value = condition.parameters().getFirst();
                return procedures.findAll((String) (value instanceof final DaoUtil.TypedParameter t ? t.value() : value)).getFirst();
            });
        }
    }

    @Test
    void erasedResultsCanShareContainersOrReferBackToThemselves() {
        final var info = ParserUtil.getBeanInfo(Row.class);
        final List<Object> cycle = new ArrayList<>();
        cycle.add(cycle);
        try (var scope = new BatchProjection(null, info, new PropInfo[] { info.getPropInfo("code") }, new BatchProjection.Handles())) {
            assertFalse(BatchProjection.containsRows(cycle));
            assertTrue(BatchProjection.containsRows(Map.of(new Row(), "key")));
            assertTrue(BatchProjection.containsRows(Tuple.of("rows", List.of(new Row()))));
            cycle.add(Map.of("wrapped", Optional.of(new Row[] { new Row() })));
            assertTrue(BatchProjection.containsRows(cycle));
        }
        assertFalse(BatchProjection.containsRows(cycle));
    }
}
