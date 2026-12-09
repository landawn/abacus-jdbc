package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;

/**
 * Argument validation of {@code batchUpsert(entities, matchPropNames, batchSize)} before its empty return, and the mutability
 * of the map the single-property {@code update(propName, propValue, cond|id)} defaults pass to {@code update(Map, ...)}.
 */
public class CrudDaoArgValidationAndMutableUpdateMapTest extends TestBase {

    public static final class UpsertEntity {
        @Id
        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    interface CheckedUpsertDao extends CrudDao<UpsertEntity, Long, CheckedUpsertDao> {
    }

    interface UncheckedUpsertDao extends UncheckedCrudDao<UpsertEntity, Long, UncheckedUpsertDao> {
    }

    private static CheckedUpsertDao checkedDao(final Class<?> targetEntityClass) {
        final CheckedUpsertDao dao = Mockito.mock(CheckedUpsertDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(targetEntityClass).when(dao).targetEntityClass();
        return dao;
    }

    private static UncheckedUpsertDao uncheckedDao(final Class<?> targetEntityClass) {
        final UncheckedUpsertDao dao = Mockito.mock(UncheckedUpsertDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(targetEntityClass).when(dao).targetEntityClass();
        return dao;
    }

    private static void assertNoSuchProperty(final String propName, final Executable call) {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call);
        assertTrue(e.getMessage().contains("'" + propName + "'"), e.getMessage());
    }

    private interface UpsertCall {
        List<UpsertEntity> call(Collection<UpsertEntity> entities, Collection<String> matchPropNames) throws SQLException;
    }

    private static void assertNamesValidated(final UpsertCall dao) {
        for (final List<UpsertEntity> entities : Arrays.<List<UpsertEntity>> asList(null, List.of(), List.of(new UpsertEntity()))) {
            assertNoSuchProperty("noSuchProp", () -> dao.call(entities, List.of("noSuchProp")));
            assertNoSuchProperty("noSuchProp", () -> dao.call(entities, List.of("name", "noSuchProp")));
            assertNoSuchProperty("null", () -> dao.call(entities, Arrays.asList("name", null)));
            assertNoSuchProperty("", () -> dao.call(entities, List.of("")));
            assertNoSuchProperty("  ", () -> dao.call(entities, List.of("  ")));
        }
    }

    // An unknown, null or blank match property name used to pass unnoticed when entities was null or empty (the call returned an
    // empty list), while a non-empty collection was rejected with IllegalArgumentException.
    @Test
    public void testBatchUpsert_InvalidMatchPropNames_RejectedAlsoForEmptyEntities_Checked() {
        final CheckedUpsertDao dao = checkedDao(UpsertEntity.class);

        assertNamesValidated((entities, names) -> dao.batchUpsert(entities, names, 10));
        assertNamesValidated(dao::batchUpsert);
    }

    @Test
    public void testBatchUpsert_InvalidMatchPropNames_RejectedAlsoForEmptyEntities_Unchecked() {
        final UncheckedUpsertDao dao = uncheckedDao(UpsertEntity.class);

        assertNamesValidated((entities, names) -> dao.batchUpsert(entities, names, 10));
        assertNamesValidated(dao::batchUpsert);
    }

    @Test
    public void testBatchUpsert_ValidMatchPropNames_EmptyEntitiesReturnsEmptyList() throws SQLException {
        final CheckedUpsertDao checked = checkedDao(UpsertEntity.class);
        final UncheckedUpsertDao unchecked = uncheckedDao(UpsertEntity.class);

        assertTrue(checked.batchUpsert(null, List.of("name"), 10).isEmpty());
        assertTrue(checked.batchUpsert(List.of(), List.of("id", "name"), 10).isEmpty());
        assertTrue(checked.batchUpsert(List.of(), List.of("name")).isEmpty());
        assertTrue(checked.batchUpsert(List.of(), 10).isEmpty());
        assertTrue(checked.batchUpsert(List.of()).isEmpty());

        assertTrue(unchecked.batchUpsert(null, List.of("name"), 10).isEmpty());
        assertTrue(unchecked.batchUpsert(List.of(), List.of("id", "name"), 10).isEmpty());
        assertTrue(unchecked.batchUpsert(List.of(), List.of("name")).isEmpty());
        assertTrue(unchecked.batchUpsert(List.of(), 10).isEmpty());
        assertTrue(unchecked.batchUpsert(List.of()).isEmpty());
    }

    // Without a resolvable entity class (no target class, no entity), only null/blank names can be rejected.
    @Test
    public void testBatchUpsert_NoTargetEntityClass_EmptyEntities_OnlyBlankNamesRejected() throws SQLException {
        final CheckedUpsertDao checked = checkedDao(null);
        final UncheckedUpsertDao unchecked = uncheckedDao(null);

        assertTrue(checked.batchUpsert(List.of(), List.of("anything"), 10).isEmpty());
        assertTrue(unchecked.batchUpsert(List.of(), List.of("anything"), 10).isEmpty());

        // With a full message naming the parameter (not the bare check label "propName in matchPropNames").
        final String nullNameMessage = "'matchPropNames' cannot contain a null, empty or blank property name: [name, null]";
        final String blankNameMessage = "'matchPropNames' cannot contain a null, empty or blank property name: [ ]";

        assertEquals(nullNameMessage,
                assertThrows(IllegalArgumentException.class, () -> checked.batchUpsert(List.of(), Arrays.asList("name", null), 10)).getMessage());
        assertEquals(blankNameMessage, assertThrows(IllegalArgumentException.class, () -> checked.batchUpsert(null, List.of(" "), 10)).getMessage());
        assertEquals(nullNameMessage,
                assertThrows(IllegalArgumentException.class, () -> unchecked.batchUpsert(List.of(), Arrays.asList("name", null), 10)).getMessage());
        assertEquals(blankNameMessage, assertThrows(IllegalArgumentException.class, () -> unchecked.batchUpsert(null, List.of(" "), 10)).getMessage());

        // With an entity, its class resolves the names.
        assertNoSuchProperty("noSuchProp", () -> checked.batchUpsert(List.of(new UpsertEntity()), List.of("noSuchProp"), 10));
        assertNoSuchProperty("noSuchProp", () -> unchecked.batchUpsert(List.of(new UpsertEntity()), List.of("noSuchProp"), 10));
    }

    @Test
    public void testBatchUpsert_EmptyMatchPropNamesOrBadBatchSize_StillRejectedForEmptyEntities() {
        final CheckedUpsertDao dao = checkedDao(UpsertEntity.class);

        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(), List.of(), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(), null, 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpsert(List.of(), List.of("name"), 0));
    }

    // The single-property update defaults pass a mutable map to update(Map, ...): a Jdbc.Handler or an override of update(Map, ...)
    // may add a column (e.g. an audit timestamp), so the map must stay mutable (an immutable map would throw UnsupportedOperationException).
    private static Object addAuditColumn(final Map<String, Object> props, final Map<String, Object> seen) {
        props.put("updatedAt", 123L);
        seen.putAll(props);
        return 1;
    }

    @Test
    public void testSinglePropUpdate_PassesMutableMap_Checked() throws SQLException {
        final CheckedUpsertDao dao = checkedDao(UpsertEntity.class);
        final Map<String, Object> byCond = new HashMap<>();
        final Map<String, Object> byId = new HashMap<>();

        Mockito.doAnswer(inv -> addAuditColumn(inv.getArgument(0), byCond))
                .when(dao)
                .update(ArgumentMatchers.<Map<String, Object>> any(), ArgumentMatchers.any(Condition.class));
        Mockito.doAnswer(inv -> addAuditColumn(inv.getArgument(0), byId))
                .when(dao)
                .update(ArgumentMatchers.<Map<String, Object>> any(), ArgumentMatchers.any(Long.class));

        assertEquals(1, dao.update("name", "x", Filters.eq("id", 1L)));
        assertEquals(Map.of("name", "x", "updatedAt", 123L), byCond);

        assertEquals(1, dao.update("name", "y", 7L));
        assertEquals(Map.of("name", "y", "updatedAt", 123L), byId);

        // A null value is kept as an entry (SET name = NULL).
        byId.clear();
        assertEquals(1, dao.update("name", null, 7L));
        assertTrue(byId.containsKey("name"));
        assertEquals(null, byId.get("name"));
    }

    @Test
    public void testSinglePropUpdate_PassesMutableMap_Unchecked() {
        final UncheckedUpsertDao dao = uncheckedDao(UpsertEntity.class);
        final Map<String, Object> byCond = new HashMap<>();
        final Map<String, Object> byId = new HashMap<>();

        Mockito.doAnswer(inv -> addAuditColumn(inv.getArgument(0), byCond))
                .when(dao)
                .update(ArgumentMatchers.<Map<String, Object>> any(), ArgumentMatchers.any(Condition.class));
        Mockito.doAnswer(inv -> addAuditColumn(inv.getArgument(0), byId))
                .when(dao)
                .update(ArgumentMatchers.<Map<String, Object>> any(), ArgumentMatchers.any(Long.class));

        assertEquals(1, dao.update("name", "x", Filters.eq("id", 1L)));
        assertEquals(Map.of("name", "x", "updatedAt", 123L), byCond);

        assertEquals(1, dao.update("name", "y", 7L));
        assertEquals(Map.of("name", "y", "updatedAt", 123L), byId);
    }
}
