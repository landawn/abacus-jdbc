package com.landawn.abacus.jdbc;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.jdbc.dao.JoinEntityHelper;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudJoinEntityHelper;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.util.EnumType;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.function.BiFunction;

import lombok.Data;

/**
 * Tests for {@link JoinInfo} key normalization, owner matching, collation/alias verification,
 * null composite keys, decimal/binary/temporal/enum key shapes, and text-key matching.
 */
class JoinInfoKeyMatchingTest extends TestBase {

    // ---- Owner matching & key verification ----

    @Test
    void loadBatch_rechecksDistinctSpellingsAndCopiesCollectionsForDuplicateOwners() throws SQLException {
        final MatchOwner upper = matchOwner("ABC");
        final MatchOwner lower = matchOwner("abc");
        final MatchOwner duplicate = matchOwner("ABC");
        final MatchOwner incomplete = matchOwner(null);
        final List<?> owners = List.of(upper, lower, duplicate, incomplete);
        final List<String> checks = new ArrayList<>();

        try (PreparedQuery batch = mockRow("abc")) {
            matchJoin("items").loadBatch(owners, batch, subset -> {
                assertEquals(1, subset.size());
                final String code = ((MatchOwner) subset.getFirst()).getCode();
                checks.add(code);
                return mockRow(code);
            });
        }

        assertEquals(List.of("ABC", "abc"), checks);
        assertEquals("ABC", upper.getItems().getFirst().getCode());
        assertEquals("abc", lower.getItems().getFirst().getCode());
        assertEquals(upper.getItems(), duplicate.getItems());
        assertNotSame(upper.getItems(), duplicate.getItems());
        assertTrue(incomplete.getItems().isEmpty());
    }

    @Test
    void loadBatch_unknownSpellingRechecksEveryOwnerWithoutRepeatingTheWholeBatch() throws SQLException {
        final MatchOwner first = matchOwner("W");
        final MatchOwner absent = matchOwner("absent");
        final List<MatchOwner> checked = new ArrayList<>();

        try (PreparedQuery batch = mockRow("V")) {
            matchJoin("first").loadBatch(List.of(first, absent), batch, subset -> {
                assertEquals(1, subset.size());
                final MatchOwner candidate = (MatchOwner) subset.getFirst();
                checked.add(candidate);
                return mockRow(candidate == first ? "V" : null);
            });
        }

        assertEquals(List.of(first, absent), checked);
        assertEquals("V", first.getFirst().getCode());
        assertNull(absent.getFirst());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void loadBatch_checksMissingSubsetBeforeSplittingIt(final boolean subsetMatches) throws SQLException {
        final MatchOwner exact = matchOwner("known");
        final MatchOwner alias = matchOwner("alias");
        final MatchOwner absent = matchOwner("absent");
        final List<List<?>> checks = new ArrayList<>();

        try (PreparedQuery batch = mockRow("known")) {
            matchJoin("items").loadBatch(List.of(exact, alias, absent), batch, subset -> {
                checks.add(subset);
                return mockRow(subsetMatches && subset.contains(alias) ? "known" : null);
            });
        }

        assertEquals(subsetMatches ? List.of(List.of(alias, absent), List.of(alias), List.of(absent)) : List.of(List.of(alias, absent)), checks);
        assertEquals("known", exact.getItems().getFirst().getCode());
        assertEquals(subsetMatches ? exact.getItems() : List.of(), alias.getItems());
        assertTrue(absent.getItems().isEmpty());
    }

    @Test
    void loadBatch_failedRecheckClosesQueryBeforeAssigningAnyGroup() throws SQLException {
        final MatchOwner exact = matchOwner("known");
        final MatchOwner unknown = matchOwner("unknown");
        final SQLException failure = new SQLException("rechecking group");
        final PreparedQuery verification = mock(PreparedQuery.class);
        when(verification.list(MatchItem.class)).thenThrow(failure);

        try (PreparedQuery batch = mockRow("known")) {
            assertSame(failure, assertThrows(SQLException.class, () -> matchJoin("items").loadBatch(List.of(exact, unknown), batch, subset -> verification)));
        }

        verify(verification).close();
        assertNull(exact.getItems());
        assertNull(unknown.getItems());
    }

    @ParameterizedTest
    @ValueSource(strings = { "byPrice", "byRegion" })
    void loadBatch_rechecksSpellingWithinCompositeKey(final String property) throws SQLException {
        final MatchOwner owner = matchOwner("ABC");
        final MatchItem item = new MatchItem();
        item.setCode("abc");
        final PreparedQuery verification = mock(PreparedQuery.class);
        when(verification.list(MatchItem.class)).thenReturn(List.of(item));

        try (PreparedQuery batch = mockRow("abc")) {
            matchJoin(property).loadBatch(List.of(owner), batch, subset -> {
                assertEquals(List.of(owner), subset);
                return verification;
            });
        }

        verify(verification).close();
        assertSame(item, ("byPrice".equals(property) ? owner.getByPrice() : owner.getByRegion()).getFirst());
    }

    @Test
    void loadSingle_noMatchClearsPreviousScalarValue() throws SQLException {
        final MatchOwner owner = matchOwner("X");
        final JoinInfo join = matchJoin("first");
        try (PreparedQuery match = mockRow("X")) {
            join.loadSingle(owner, match);
        }
        assertEquals("X", owner.getFirst().getCode());
        try (PreparedQuery empty = mockRow(null)) {
            join.loadSingle(owner, empty);
        }
        assertNull(owner.getFirst());
    }

    @Test
    void setJoinPropEntities_comparesArrayContentsAndNormalizesListKeysWithoutChangingThem() {
        final MatchOwner owner = matchOwner("X");
        final MatchItem item = new MatchItem();
        owner.setToken(new byte[] { 5, 7 });
        matchJoin("byToken").setJoinPropEntities(List.of(owner), Map.of(new byte[] { 5, 7 }, List.of(item)));
        assertSame(item, owner.getByToken().getFirst());

        final List<Object> key = List.of("X", new BigDecimal("1.000"));
        matchJoin("byPrice").setJoinPropEntities(List.of(owner), Map.of(key, List.of(item)));
        assertSame(item, owner.getByPrice().getFirst());
        assertEquals(new BigDecimal("1.000"), key.getLast());

        final MatchItem replacement = new MatchItem();
        final Object[] arrayKey = { "X", new BigDecimal("1.000") };
        matchJoin("byPrice").setJoinPropEntities(List.of(owner), Map.of(arrayKey, List.of(replacement)));
        assertSame(replacement, owner.getByPrice().getFirst());
        assertEquals(new BigDecimal("1.000"), arrayKey[1]);

        final MatchOwner sbOwner = matchOwner("X");
        sbOwner.setAlias(new StringBuilder("abc"));
        final MatchItem sbItem = new MatchItem();
        final Object[] sbKey = { new StringBuilder("abc"), new BigDecimal("1.00") };
        matchJoin("byAliasPrice").setJoinPropEntities(List.of(sbOwner), Map.of(sbKey, List.of(sbItem)));
        assertSame(sbItem, sbOwner.getByAliasPrice().getFirst());
        assertSame(StringBuilder.class, sbKey[0].getClass());
        assertEquals(new BigDecimal("1.00"), sbKey[1]);
    }

    @Test
    void compositeKeyCanNormalizeATypedArrayWithoutWritingStringsIntoIt() {
        final MatchOwner owner = matchOwner("X");
        owner.setAlias(new StringBuilder("abc"));
        owner.setTenant(new StringBuilder("X"));
        final MatchItem item = new MatchItem();
        final StringBuilder[] key = { new StringBuilder("abc"), new StringBuilder("X") };

        matchJoin("byAliasTenant").setJoinPropEntities(List.of(owner), Map.of(key, List.of(item)));

        assertSame(item, owner.getByAliasTenant().getFirst());
        assertEquals("abc", key[0].toString());
        assertEquals("X", key[1].toString());
    }

    @Test
    void setJoinPropEntities_mergesEqualMutableKeysAndSkipsMissingGroups() {
        final MatchOwner first = matchOwner("one");
        final MatchOwner second = matchOwner("two");
        final MatchOwner missing = matchOwner("three");
        first.setAlias(new StringBuilder("same"));
        second.setAlias(new StringBuilder("same"));
        missing.setAlias(new StringBuilder("missing"));
        final MatchItem a = new MatchItem();
        final MatchItem b = new MatchItem();
        a.setCode("A");
        b.setCode("B");
        final Map<Object, List<Object>> groups = new LinkedHashMap<>();
        groups.put(new StringBuilder("same"), List.of(a));
        groups.put(new StringBuilder("same"), List.of(b));
        groups.put(new StringBuilder("missing"), null);
        groups.put(null, List.of(a));

        final JoinInfo join = matchJoin("byAlias");
        join.setJoinPropEntities(List.of(first, second, missing), groups);
        assertEquals(List.of(a, b), first.getByAlias());
        assertEquals(first.getByAlias(), second.getByAlias());
        assertNotSame(first.getByAlias(), second.getByAlias());
        first.getByAlias().clear();
        assertEquals(List.of(a, b), second.getByAlias());
        assertTrue(missing.getByAlias().isEmpty());
        assertEquals(4, groups.size());
    }

    @Test
    void batchSelectSqlPlan_avoidsTableAndColumnAliasCollisionsWithASharedLinkKey() {
        final String sql = new JoinInfo(LinkOwner.class, "owners", "linked", true).batchSelectSqlPlan(Dsl.PSC)._1.apply(null, 2);

        assertTrue(sql.contains("SELECT DISTINCT join_pairs.target_key, join_links.code AS item_key"), sql);
        assertTrue(sql.contains("SELECT membership.target_key FROM membership WHERE membership.target_key IN (?, ?)"), sql);
        assertTrue(sql.endsWith("join_pairs_keys ON join_links.code = join_pairs_keys.item_key"), sql);
    }

    @ParameterizedTest
    @ValueSource(strings = { "nestedLeft", "nestedRight", "wrongType" })
    void invalidLink_rejectsNestedPropertiesAndIncompatibleTargetKeys(final String property) {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> new JoinInfo(LinkOwner.class, "owners", property, true));
        assertTrue(failure.getMessage().contains(property), failure::getMessage);
        assertTrue(failure.getMessage().contains("wrongType".equals(property) ? "do not match" : "many-many join"), failure::getMessage);
    }

    @Test
    void verifyOwnerKeysFastPathWithDuplicateOwnersAndNullKeyAndCappedVerifyOwner() throws SQLException {
        final JdbcDataSource rawDs = new JdbcDataSource();
        rawDs.setURL("jdbc:h2:mem:verify_owner_fast_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = rawDs.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE str_child (code VARCHAR(32), label VARCHAR(64))");
            JdbcUtil.executeUpdate(conn, "INSERT INTO str_child VALUES ('A', 'alpha')");
            JdbcUtil.executeUpdate(conn, "INSERT INTO str_child VALUES ('abc', 'm1'), ('abc', 'm2'), ('abc', 'm3'), ('abc', 'm4')");
        }

        // Part 1: duplicate owners ("A", "A") + null key owner -> groups.size() == 1 == owners.size(),
        // so verifyOwnerKeys fast-paths without issuing any fallback probe via queryForOwners.
        final JoinInfo listJoin = JoinInfo.getPropJoinInfo(LenientStringKeyOwnerDao.class, StringKeyOwner.class, "str_owner", "children");
        final Tuple2<BiFunction<Collection<String>, Integer, String>, Jdbc.BiParametersSetter<PreparedStatement, Collection<?>>> batchPlan = listJoin
                .batchSelectSqlPlan(PSC);
        final StringKeyOwner a1 = new StringKeyOwner("A");
        final StringKeyOwner a2 = new StringKeyOwner("A");
        final StringKeyOwner missingKey = new StringKeyOwner(null);
        final List<StringKeyOwner> owners = List.of(a1, a2, missingKey);
        final AtomicInteger fallbackProbes = new AtomicInteger();

        try (PreparedQuery batchQuery = JdbcUtil.prepareQuery(rawDs, batchPlan._1.apply(null, owners.size()))) {
            batchQuery.setParameters(owners, batchPlan._2);
            listJoin.loadBatch(owners, batchQuery, subset -> {
                fallbackProbes.incrementAndGet();
                throw new AssertionError("Expected fast path without fallback probes, but got subset: " + subset);
            });
        }

        assertEquals(0, fallbackProbes.get());
        assertEquals(1, a1.getChildren().size());
        assertEquals("alpha", a1.getChildren().get(0).getLabel());
        assertEquals(1, a2.getChildren().size());
        assertEquals("alpha", a2.getChildren().get(0).getLabel());
        assertTrue(missingKey.getChildren().isEmpty());

        // Part 2: Map join batch verification via verifyOwner caps reads at 2 rows when alias triggers single-owner query.
        final JoinInfo mapJoin = JoinInfo.getPropJoinInfo(LenientStringKeyOwnerDao.class, StringKeyOwner.class, "str_owner", "childMap");
        final StringKeyOwner upperOwner = new StringKeyOwner("ABC");
        final AtomicInteger verifyNextCalls = new AtomicInteger();
        final List<Integer> verifyFetchSizes = Collections.synchronizedList(new ArrayList<>());
        final DataSource trackedDs = trackingDataSource(rawDs, verifyNextCalls, verifyFetchSizes);

        // Initial batch query returns lowercase 'abc' rows (simulating case-insensitive match for owner 'ABC'),
        // forcing verifyOwner to run a single-owner query that returns 4 rows.
        try (PreparedQuery initialQuery = JdbcUtil.prepareQuery(rawDs, "SELECT code, label FROM str_child WHERE code = 'abc'")) {
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> mapJoin.loadBatch(List.of(upperOwner), initialQuery,
                    subset -> JdbcUtil.prepareQuery(trackedDs, "SELECT code, label FROM str_child WHERE code = 'abc'")));
            assertTrue(ex.getMessage().contains("childMap"), ex.getMessage());
        }
        assertEquals(2, verifyNextCalls.get(), "verifyOwner for Map joins must stop after reading 2 rows");
        assertTrue(verifyFetchSizes.contains(2), "Expected fetch size hint 2, got: " + verifyFetchSizes);
    }

    @Test
    void loadBatch_emptyEntitiesAndEmptyGroupsSkipVerificationAndAssignEmpty() throws SQLException {
        // Empty entities list hits assignJoinPropEntities early return (entities.isEmpty()).
        try (PreparedQuery emptyBatch = mockRow(null)) {
            matchJoin("items").loadBatch(List.of(), emptyBatch, subset -> {
                throw new AssertionError("Should not verify when entities is empty");
            });
        }

        // Non-empty owners with verifyKeyAliases == true and empty batch result skips verifyOwnerKeys.
        final MatchOwner owner = matchOwner("ABC");
        try (PreparedQuery emptyBatch = mockRow(null)) {
            matchJoin("items").loadBatch(List.of(owner), emptyBatch, subset -> {
                throw new AssertionError("Should not verify when groups is empty");
            });
        }
        assertNotNull(owner.getItems());
        assertTrue(owner.getItems().isEmpty());
    }

    @Test
    void loadBatch_doubleKeyWithoutUnmatchedCheckCoversFastPathAndVerifyAllPath() throws SQLException {
        // Double join key has verifyKeyAliases == true (signed zero -0.0/0.0) and checkUnmatchedKeys == false.
        final JoinInfo scoreJoin = matchJoin("byScore");
        final MatchOwner matched = matchOwner("a");
        matched.setScore(1.5d);
        final MatchOwner unmatched = matchOwner("b");
        unmatched.setScore(2.5d);

        // Fast path: 1 group matches 1 of 2 owners, !checkUnmatchedKeys returns without re-querying.
        try (PreparedQuery batch = mockScoreRow(1.5d)) {
            scoreJoin.loadBatch(List.of(matched, unmatched), batch, subset -> {
                throw new AssertionError("Fast path must not re-query when !checkUnmatchedKeys");
            });
        }
        assertEquals(1, matched.getByScore().size());
        assertTrue(unmatched.getByScore().isEmpty());

        // Verify-all path: unknown score from batch forces rechecking each owner with probe == false (!checkUnmatchedKeys).
        final List<MatchOwner> checked = new ArrayList<>();
        try (PreparedQuery batch = mockScoreRow(9.5d)) {
            scoreJoin.loadBatch(List.of(matched, unmatched), batch, subset -> {
                assertEquals(1, subset.size());
                final MatchOwner candidate = (MatchOwner) subset.getFirst();
                checked.add(candidate);
                return mockScoreRow(candidate == matched ? 1.5d : null);
            });
        }
        assertEquals(List.of(matched, unmatched), checked);
        assertEquals(1, matched.getByScore().size());
        assertTrue(unmatched.getByScore().isEmpty());
    }

    @Test
    void loadBatch_unknownSpellingWithThreeOwnersShortCircuitsFullBatchProbe() throws SQLException {
        // With 3 distinct owners and an unrelated unknown returned spelling ("Z"), verifyAll is true and
        // missing.size() == entities.size() == 3, so verifyMissingKeys invokes the predicate with all 3 indexes
        // and JoinInfo short-circuits with true without issuing a full 3-owner batch probe.
        final MatchOwner a = matchOwner("A");
        final MatchOwner b = matchOwner("B");
        final MatchOwner c = matchOwner("C");
        final List<List<?>> probes = new ArrayList<>();

        try (PreparedQuery batch = mockRow("Z")) {
            matchJoin("items").loadBatch(List.of(a, b, c), batch, subset -> {
                probes.add(subset);
                return mockRow(subset.contains(a) ? "Z" : null);
            });
        }

        // Must never re-query the full 3-owner batch.
        assertTrue(probes.stream().noneMatch(subset -> subset.size() == 3), probes.toString());
        assertEquals(1, a.getItems().size());
        assertTrue(b.getItems().isEmpty());
        assertTrue(c.getItems().isEmpty());
    }

    @Test
    void setJoinPropEntities_compositeJoinWithNonContainerMapKeyFallsBackToWrapper() {
        final MatchOwner owner = matchOwner("X");
        final MatchItem item = new MatchItem();
        // Passing a non-Tuple/List/Object[] key in the map exercises the Wrapper.of fallback in comparisonKey().
        matchJoin("byPrice").setJoinPropEntities(List.of(owner), Map.of("nonCompositeKey", List.of(item)));
        assertTrue(owner.getByPrice().isEmpty());
    }

    private static PreparedQuery mockScoreRow(final Double score) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("score");
        when(rows.next()).thenReturn(score != null, false);
        when(rows.getObject(1)).thenReturn(score);
        if (score != null) {
            when(rows.getDouble(1)).thenReturn(score);
        }
        return new PreparedQuery(statement);
    }

    // ---- Null composite keys ----

    @ParameterizedTest(name = "{0} components, null at position {1}")
    @MethodSource("nullableCompositeKeys")
    void setJoinPropEntities_nullCompositeComponent_matchesNoSource(final int componentCount, final int nullPosition) {
        final String joinProperty = "children" + componentCount;
        final JoinInfo joinInfo = new JoinInfo(NullableParent.class, "nullable_composite_parent", joinProperty, true);
        final NullableParent nullableParent = nullableParent(nullPosition);
        final NullableParent completeParent = nullableParent(-1);
        final NullableChild nullableChild = nullableChild(nullPosition);
        final NullableChild completeChild = nullableChild(-1);

        // Equal Java tuples/lists containing null must still obey SQL's equality semantics.
        joinInfo.setJoinPropEntities(List.of(nullableParent, completeParent), List.of(nullableChild, completeChild));

        assertTrue(nullableChildren(nullableParent, componentCount).isEmpty());
        assertEquals(List.of(completeChild), nullableChildren(completeParent, componentCount));
    }

    private static Stream<Arguments> nullableCompositeKeys() {
        final List<Arguments> cases = new ArrayList<>();
        for (int count = 2; count <= 4; count++) {
            for (int position = 0; position < count; position++) {
                cases.add(Arguments.of(count, position));
            }
        }
        return cases.stream();
    }

    // ---- Decimal & aliasable M2M keys ----

    @Tag("integration")
    @Test
    void decimalBatchMatchesTheSameRowsAsSingleOwnerDespiteDifferentColumnScales() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:decimal_join_" + System.nanoTime());

        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE decimal_item (id BIGINT PRIMARY KEY, owner_code DECIMAL(10, 3), category INT)");
            statement.execute("INSERT INTO decimal_item VALUES (11, 12.500, 1), (12, 12.501, 1)");
            statement.execute("CREATE TABLE decimal_link (owner_code DECIMAL(10, 4), item_id BIGINT)");
            statement.execute("INSERT INTO decimal_link VALUES (12.5000, 11), (12.5010, 12)");
            final DecimalOwnerDao dao = JdbcUtil.createDao(DecimalOwnerDao.class, ds);
            JdbcUtil.createDao(DecimalItemDao.class, ds);
            final DecimalOwner owner = decimalOwner("12.50");
            final DecimalOwner other = decimalOwner("12.501");

            dao.loadJoinEntities(owner, "items");
            final List<DecimalItem> single = owner.getItems();
            assertEquals(11L, single.get(0).getId());
            owner.setItems(null);

            dao.loadJoinEntities(List.of(owner, other), "items");
            assertEquals(single, owner.getItems());
            assertEquals(12L, other.getItems().get(0).getId());
            assertEquals(new BigDecimal("12.500"), owner.getItems().get(0).getOwnerCode());

            dao.loadJoinEntities(List.of(owner, other), "linkedItems");
            assertEquals(single, owner.getLinkedItems());
            assertEquals(other.getItems(), other.getLinkedItems());
        }
    }

    @Tag("integration")
    @Test
    void decimalBatchWithCustomBindingMatchesTheSameRowsAsSingleOwner() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:decimal_cents_join_" + System.nanoTime());

        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE cents_item (id BIGINT PRIMARY KEY, price BIGINT)");
            statement.execute("INSERT INTO cents_item VALUES (11, 1250), (12, 1300)");
            final CentsOwnerDao dao = JdbcUtil.createDao(CentsOwnerDao.class, ds);
            JdbcUtil.createDao(CentsItemDao.class, ds);
            final CentsOwner rounded = new CentsOwner();
            rounded.setPrice(new BigDecimal("12.504")); // Bound as 1250 and read back as 12.50.
            final CentsOwner exact = new CentsOwner();
            exact.setPrice(new BigDecimal("13"));

            dao.loadJoinEntities(rounded, "items");
            final List<CentsItem> single = rounded.getItems();
            assertEquals(11L, single.getFirst().getId());
            rounded.setItems(null);

            dao.loadJoinEntities(List.of(rounded, exact), "items");
            assertEquals(single, rounded.getItems());
            assertEquals(12L, exact.getItems().getFirst().getId());
        }
    }

    @Test
    void failedBatchCleanupLeavesPreviouslyAssignedRowsUntouched() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:decimal_join_cleanup_" + System.nanoTime());
        final JoinInfo join = new JoinInfo(DecimalOwner.class, "decimal_owner", "items", false);
        final DecimalOwner owner = decimalOwner("12.50");
        final List<DecimalItem> before = List.of(new DecimalItem());
        owner.setItems(before);
        final IllegalStateException failure = new IllegalStateException("cleanup");

        try (PreparedQuery query = JdbcUtil.prepareQuery(ds, "SELECT 11 AS id, 12.500 AS owner_code, 1 AS category").onClose(() -> {
            throw failure;
        })) {
            assertSame(failure, assertThrows(IllegalStateException.class, () -> join.loadBatch(List.of(owner), query, ignored -> {
                throw new AssertionError("A failed batch must not issue another query");
            })));
            assertSame(before, owner.getItems());
        }
    }

    @Test
    void compositeGroupsMergeInIterationOrderAndKeepOwnersIndependent() {
        final JoinInfo join = new JoinInfo(DecimalOwner.class, "decimal_owner", "byCategory", false);
        final DecimalOwner owner = decimalOwner("120");
        final DecimalOwner same = decimalOwner("120.00");
        final DecimalOwner other = decimalOwner("120.01");
        final DecimalItem first = new DecimalItem();
        first.setId(1L);
        final DecimalItem second = new DecimalItem();
        second.setId(2L);
        final Map<Object, List<Object>> groups = new LinkedHashMap<>();
        groups.put(Tuple.of(new BigDecimal("120.0"), 1), List.of(first));
        groups.put(Tuple.of(new BigDecimal("120.000"), 1), List.of(second));
        groups.put(Tuple.of(new BigDecimal("120"), 2), List.of(new DecimalItem()));

        join.setJoinPropEntities(List.of(owner, same, other), groups);

        assertEquals(List.of(first, second), owner.getByCategory());
        assertEquals(owner.getByCategory(), same.getByCategory());
        assertNotSame(owner.getByCategory(), same.getByCategory());
        assertTrue(other.getByCategory().isEmpty());
    }

    @Test
    void mapAssociationKeepsOriginalOwnerKey() {
        final JoinInfo join = new JoinInfo(DecimalOwner.class, "decimal_owner", "byCode", false);
        final DecimalOwner owner = decimalOwner("120.00");
        final DecimalItem item = new DecimalItem();
        item.setOwnerCode(new BigDecimal("120.0"));

        join.setJoinPropEntities(List.of(owner), List.of(item));

        assertSame(item, owner.getByCode().get(new BigDecimal("120.00")));
        assertSame(owner.getCode(), owner.getByCode().keySet().iterator().next());
    }

    @Test
    void manyToManyBatchSelectSqlUsesAliasSafeDeduplicationForAliasableTargetKeys() throws SQLException {
        final JoinInfo decimalJoin = JoinInfo.getPropJoinInfo(M2mDecimalOwnerDao.class, M2mDecimalOwner.class, "m2m_dec_owner", "targets");
        final JoinInfo binaryJoin = JoinInfo.getPropJoinInfo(M2mBinaryOwnerDao.class, M2mBinaryOwner.class, "m2m_bin_owner", "targets");
        final JoinInfo temporalJoin = JoinInfo.getPropJoinInfo(M2mTemporalOwnerDao.class, M2mTemporalOwner.class, "m2m_ts_owner", "targets");
        final JoinInfo stringBuilderJoin = JoinInfo.getPropJoinInfo(M2mStringBuilderOwnerDao.class, M2mStringBuilderOwner.class, "m2m_sb_owner", "targets");
        final JoinInfo longJoin = JoinInfo.getPropJoinInfo(M2mLongOwnerDao.class, M2mLongOwner.class, "m2m_long_owner", "targets");

        final String decimalSql = decimalJoin.batchSelectSqlPlan(PSC)._1.apply(null, 2);
        final String binarySql = binaryJoin.batchSelectSqlPlan(PSC)._1.apply(null, 2);
        final String temporalSql = temporalJoin.batchSelectSqlPlan(PSC)._1.apply(null, 2);
        final String stringBuilderSql = stringBuilderJoin.batchSelectSqlPlan(PSC)._1.apply(null, 2);
        final String longSql = longJoin.batchSelectSqlPlan(PSC)._1.apply(null, 2);

        assertTrue(decimalSql.contains("join_links_keys"), decimalSql);
        assertTrue(decimalSql.contains(" AS target_key"), decimalSql);
        assertTrue(binarySql.contains("join_links_keys"), binarySql);
        assertTrue(temporalSql.contains("join_links_keys"), temporalSql);
        assertTrue(DaoUtil.mayHaveKeyAliases(StringBuilder.class));
        assertTrue(stringBuilderSql.contains("join_links_keys"), stringBuilderSql);
        assertTrue(stringBuilderSql.contains(" AS target_key"), stringBuilderSql);
        assertFalse(longSql.contains("join_links_keys"), longSql);

        // Also verify the M2M batch delete SQL template splice produces a valid IN (...) clause.
        final String batchDeleteSql = decimalJoin.batchDeleteSqlPlan(PSC)._1.apply(3);
        assertTrue(batchDeleteSql.contains("IN (?, ?, ?)"), batchDeleteSql);

        // End-to-end execution on H2: distinct BigDecimal scales (1.0 vs 1.00) must not duplicate the target row.
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:m2m_dec_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE m2m_dec_owner (id BIGINT PRIMARY KEY)");
            JdbcUtil.executeUpdate(conn, "CREATE TABLE m2m_dec_target (code DECIMAL(10, 2) PRIMARY KEY, label VARCHAR(64))");
            JdbcUtil.executeUpdate(conn, "CREATE TABLE m2m_dec_link (owner_id BIGINT, target_code DECIMAL(10, 4))");
            JdbcUtil.executeUpdate(conn, "INSERT INTO m2m_dec_owner VALUES (1), (2)");
            JdbcUtil.executeUpdate(conn, "INSERT INTO m2m_dec_target VALUES (1.00, 'one'), (2.50, 'two-half')");
            JdbcUtil.executeUpdate(conn, "INSERT INTO m2m_dec_link VALUES (1, 1.0), (1, 1.00), (1, 1.000), (2, 2.5)");

            final M2mDecimalOwnerDao dao = JdbcUtil.createDao(M2mDecimalOwnerDao.class, ds);
            final M2mDecimalOwner owner1 = new M2mDecimalOwner(1L);
            final M2mDecimalOwner owner2 = new M2mDecimalOwner(2L);
            dao.loadJoinEntities(List.of(owner1, owner2), "targets");

            assertNotNull(owner1.getTargets());
            assertEquals(1, owner1.getTargets().size());
            assertEquals("one", owner1.getTargets().get(0).getLabel());
            assertEquals(1, owner2.getTargets().size());
            assertEquals("two-half", owner2.getTargets().get(0).getLabel());
        }
    }

    // ---- Enum key alias shape ----

    @Test
    void ordinalEnumKeysNeedNoAliasVerification() throws ReflectiveOperationException {
        final JoinInfo info = new JoinInfo(OrdinalOwner.class, "ordinal_owners", "items", false);

        assertFalse(joinInfoFlag(info, "verifyKeyAliases"));
        assertFalse(joinInfoFlag(info, "checkUnmatchedKeys"));
    }

    @Test
    void nameBoundEnumKeysStillVerifyAliases() throws ReflectiveOperationException {
        final JoinInfo info = new JoinInfo(NamedOwner.class, "named_owners", "items", false);

        assertTrue(joinInfoFlag(info, "verifyKeyAliases"));
    }

    @Test
    void manyToManyOnOrdinalEnumKeysUsesTheDistinctPairShape() {
        final String ordinal = new JoinInfo(OrdinalOwner.class, "ordinal_owners", "linked", false).batchSelectSqlPlan(Dsl.PSC)._1.apply(null, 2);
        final String named = new JoinInfo(NamedOwner.class, "named_owners", "linked", false).batchSelectSqlPlan(Dsl.PSC)._1.apply(null, 2);

        assertFalse(ordinal.contains("_keys"), ordinal);
        assertTrue(named.contains("_keys"), named);
    }

    // ---- Text keys & collation matching (H2 integration) ----

    @Nested
    @Tag("integration")
    class TextKeyIntegration {
        private final JdbcDataSource ds = new JdbcDataSource();
        private Connection connection;

        @BeforeEach
        void openDatabase() throws SQLException {
            ds.setURL("jdbc:h2:mem:text_join_" + System.nanoTime());
            connection = ds.getConnection();
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE text_item (id BIGINT PRIMARY KEY, owner_code VARCHAR_IGNORECASE(12), exact_code VARCHAR(12), "
                        + "padded_code CHAR(6), amount DECIMAL(10, 3))");
                statement.execute("INSERT INTO text_item VALUES (11, 'abc', 'abc', 'abc', 1.500), (22, 'DEF', 'DEF', 'DEF', 2.000)");
                statement.execute("CREATE TABLE text_link (owner_code VARCHAR_IGNORECASE(12), item_id BIGINT)");
                statement.execute("INSERT INTO text_link VALUES ('abc', 11), ('DEF', 22)");
                statement.execute("SET QUERY_STATISTICS TRUE");
            }
            JdbcUtil.createDao(TextItemDao.class, ds);
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            connection.close();
        }

        private long itemQueryCount() throws SQLException {
            return itemQueryCount(connection);
        }

        private long itemQueryCount(final Connection conn) throws SQLException {
            // UPPER uses the JVM locale in H2 and can turn the i in text_item into a dotted capital I.
            try (Statement statement = conn.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT SUM(execution_count) FROM INFORMATION_SCHEMA.QUERY_STATISTICS "
                         + "WHERE sql_statement ILIKE 'SELECT%TEXT_ITEM%' AND sql_statement NOT ILIKE '%INFORMATION_SCHEMA%'")) {
                assertTrue(rows.next());
                return rows.getLong(1);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void rechecksOnlyDistinctMismatchedKeysWithTheOriginalProjection(final boolean unchecked) throws SQLException {
            final CrudJoinEntityHelper<TextOwner, Long, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedTextOwnerDao.class, ds)
                    : JdbcUtil.createDao(TextOwnerDao.class, ds);
            final TextOwner exact = textOwner("DEF");
            final TextOwner missing = textOwner("missing");
            final TextOwner lower = textOwner("abc");
            dao.loadJoinEntities(List.of(exact, missing, lower), "items", List.of("id"));
            assertEquals(2, itemQueryCount(), "the missing spelling could match an exact group under the column's collation");
            assertTrue(missing.getItems().isEmpty());
            assertEquals(11L, lower.getItems().get(0).getId());

            final TextOwner upper = textOwner("ABC");
            final TextOwner duplicate = textOwner("ABC");
            dao.loadJoinEntities(List.of(upper, duplicate, exact, missing), "items", List.of("id"));

            assertEquals(5, itemQueryCount(), "one more batch, a single query for ABC and one check for the missing key");
            assertEquals(lower.getItems(), upper.getItems());
            assertEquals("abc", upper.getItems().get(0).getOwnerCode(), "the join key is selected automatically");
            assertNull(upper.getItems().get(0).getAmount(), "an unrequested column must stay omitted");
            assertEquals(upper.getItems(), duplicate.getItems());
            assertNotSame(upper.getItems(), duplicate.getItems());
            assertEquals(22L, exact.getItems().get(0).getId());
            assertTrue(missing.getItems().isEmpty());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void swedishCollationCanMatchAnExactGroupAndAnUnexpectedSpelling(final boolean unchecked) throws SQLException {
            final JdbcDataSource swedish = new JdbcDataSource();
            swedish.setURL("jdbc:h2:mem:swedish_join_" + System.nanoTime());

            try (Connection keep = swedish.getConnection();
                 Statement statement = keep.createStatement()) {
                statement.execute("SET COLLATION SWEDISH STRENGTH PRIMARY");
                statement.execute("CREATE TABLE text_item (id BIGINT PRIMARY KEY, owner_code VARCHAR(12), amount DECIMAL(10, 3))");
                statement.execute("INSERT INTO text_item VALUES (11, 'Y', 1.500)");
                statement.execute("CREATE TABLE text_link (owner_code VARCHAR(12), item_id BIGINT)");
                statement.execute("INSERT INTO text_link VALUES ('Y', 11), ('Y', 11)");
                statement.execute("SET QUERY_STATISTICS TRUE");
                JdbcUtil.createDao(TextItemDao.class, swedish);
                final CrudJoinEntityHelper<TextOwner, Long, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedTextOwnerDao.class, swedish)
                        : JdbcUtil.createDao(TextOwnerDao.class, swedish);
                final TextOwner exact = textOwner("Y");
                final TextOwner alias = textOwner("\u00dc");
                final TextOwner duplicate = textOwner("\u00dc");
                final List<TextOwner> owners = new ArrayList<>();
                owners.add(exact);
                for (int i = 0; i < 63; i++) {
                    owners.add(textOwner("missing" + i));
                }

                owners.add(alias);
                owners.add(duplicate);
                dao.loadJoinEntities(owners, "items", List.of("id"));
                assertEquals(1, alias.getItems().size(), "the exact Y match cannot hide the second owner's match");
                assertEquals("Y", alias.getItems().getFirst().getOwnerCode());
                assertEquals(11L, alias.getItems().getFirst().getId());
                assertNull(alias.getItems().getFirst().getAmount());
                assertEquals(exact.getItems(), alias.getItems());
                assertEquals(alias.getItems(), duplicate.getItems());
                assertNotSame(alias.getItems(), duplicate.getItems());
                assertTrue(owners.get(1).getItems().isEmpty());

                // One batch, one probe of 64 distinct keys, then at most two queries per level of the six splits.
                final long withAlias = itemQueryCount(keep);
                assertTrue(withAlias <= 14);
                dao.loadJoinEntities(owners.subList(0, owners.size() - 2), "items", List.of("id"));
                final long beforeUnpaired = itemQueryCount(keep);
                assertEquals(2, beforeUnpaired - withAlias, "one query rules out all 63 misses after the batch");

                dao.loadJoinEntities(owners.subList(1, owners.size()), "items", List.of("id"));
                assertTrue(itemQueryCount(keep) - beforeUnpaired <= 14, "an unpaired row must not force one query per absent owner");
                assertEquals(11L, alias.getItems().getFirst().getId());

                final List<TextOwner> pair = List.of(exact, alias);
                dao.loadJoinEntities(pair, "linkedItems", List.of("id"));
                assertEquals(List.of(11L), alias.getLinkedItems().stream().map(TextItem::getId).toList());
                dao.loadJoinEntities(pair, "byCode", List.of("id"));
                assertSame(alias.getCode(), alias.getByCode().keySet().iterator().next());
                dao.loadJoinEntities(pair, "firstItem", List.of("id"));
                assertEquals(11L, alias.getFirstItem().getId());
                exact.setAmount(new BigDecimal("1.50"));
                alias.setAmount(new BigDecimal("1.5"));
                dao.loadJoinEntities(pair, "byAmount", List.of("id"));
                assertEquals(11L, alias.getByAmount().getFirst().getId());

                // Both spellings now have exact hits. The batch must still agree with each
                // single-owner predicate, including for composite and many-to-many keys.
                statement.execute("INSERT INTO text_item VALUES (12, '\u00dc', 1.500)");
                statement.execute("INSERT INTO text_link VALUES ('\u00dc', 12)");
                dao.loadJoinEntities(pair, "items", List.of("id"));
                dao.loadJoinEntities(pair, "byAmount", List.of("id"));
                dao.loadJoinEntities(pair, "linkedItems", List.of("id"));
                for (final TextOwner owner : pair) {
                    assertEquals(List.of(11L, 12L), owner.getItems().stream().map(TextItem::getId).sorted().toList());
                    assertEquals(List.of(11L, 12L), owner.getByAmount().stream().map(TextItem::getId).sorted().toList());
                    assertEquals(List.of(11L, 12L), owner.getLinkedItems().stream().map(TextItem::getId).sorted().toList());
                }
                assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(pair, "byCode", List.of("id")));
            }
        }

        @ParameterizedTest
        @CsvSource({ "DANISH, aa, å", "DANISH, æ, ä", "NORWEGIAN, aa, å", "FINNISH, vuosi, wuosi", "LITHUANIAN, i, y", "SWEDISH, y, ű", "DANISH, aa, ǻ",
                "OFF, aa, å", "OFF, æ, ä", "OFF, vuosi, wuosi", "OFF, i, y", "OFF, y, ű", "OFF, aa, ǻ" })
        void twoExactSpellingsStillUseTheJoinColumnCollation(final String collation, final String first, final String second) throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:grouped_join_" + System.nanoTime());
            try (Connection keep = source.getConnection();
                 Statement stmt = keep.createStatement()) {
                final boolean equivalent = !"OFF".equals(collation);
                if (equivalent) {
                    stmt.execute("SET COLLATION " + collation + " STRENGTH PRIMARY");
                }
                stmt.execute("CREATE TABLE text_item (id BIGINT PRIMARY KEY, owner_code VARCHAR(12), amount DECIMAL(10, 3))");
                stmt.execute("INSERT INTO text_item VALUES (11, '" + first + "', 1.5), (22, '" + second + "', 1.5)");
                stmt.execute("CREATE TABLE text_link (owner_code VARCHAR(12), item_id BIGINT)");
                stmt.execute("INSERT INTO text_link SELECT owner_code, id FROM text_item");
                JdbcUtil.createDao(TextItemDao.class, source);
                final TextOwnerDao dao = JdbcUtil.createDao(TextOwnerDao.class, source);
                final List<TextOwner> pair = List.of(textOwner(first), textOwner(second));
                pair.forEach(owner -> owner.setAmount(new BigDecimal("1.5")));
                dao.loadJoinEntities(pair, "items", List.of("id"));
                dao.loadJoinEntities(pair, "byAmount", List.of("id"));
                dao.loadJoinEntities(pair, "linkedItems", List.of("id"));
                for (final TextOwner owner : pair) {
                    final List<Long> expected = equivalent ? List.of(11L, 22L) : List.of(owner == pair.getFirst() ? 11L : 22L);
                    assertEquals(expected, owner.getItems().stream().map(TextItem::getId).sorted().toList());
                    assertEquals(expected, owner.getByAmount().stream().map(TextItem::getId).sorted().toList());
                    assertEquals(expected, owner.getLinkedItems().stream().map(TextItem::getId).sorted().toList());
                }
            }
        }

        @Test
        void distinctAsciiPrefixesStayInOneBatchAndTheColumnDecidesWhichVariantsMatch() throws SQLException {
            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO text_item(id, exact_code) VALUES(31, 'unit'), (32, 'ynit'), (33, '\u00dcnit')");
            }
            final TextOwnerDao dao = JdbcUtil.createDao(TextOwnerDao.class, ds);
            final TextOwner first = textOwner("unit");
            final TextOwner second = textOwner("ynit");
            final TextOwner third = textOwner("\u00dcnit");
            dao.loadJoinEntities(List.of(first, second), "exactItems", List.of("id"));
            assertEquals(1, itemQueryCount(), "ordinary ASCII U and Y must not trigger single-owner lookups");

            dao.loadJoinEntities(List.of(first, second, third), "exactItems", List.of("id"));
            assertEquals(List.of(31L), first.getExactItems().stream().map(TextItem::getId).toList());
            assertEquals(List.of(32L), second.getExactItems().stream().map(TextItem::getId).toList());
            assertEquals(List.of(33L), third.getExactItems().stream().map(TextItem::getId).toList());
        }

        @Test
        void distinctSpellingsAreMatchedAccordingToEachColumnsCollation() throws SQLException {
            final TextOwnerDao dao = JdbcUtil.createDao(TextOwnerDao.class, ds);
            final TextOwner upper = textOwner("ABC");
            final TextOwner lower = textOwner("abc");
            final List<TextOwner> owners = List.of(upper, lower);

            dao.loadJoinEntities(owners, "items");
            assertEquals(11L, lower.getItems().get(0).getId());
            assertEquals(lower.getItems(), upper.getItems());
            dao.loadJoinEntities(owners, "exactItems");
            assertEquals(11L, lower.getExactItems().get(0).getId());
            assertTrue(upper.getExactItems().isEmpty());
            upper.getExactItems().add(new TextItem());

            dao.loadJoinEntities(owners, "byCode");
            assertEquals(11L, upper.getByCode().get("ABC").getId());
            assertSame(upper.getCode(), upper.getByCode().keySet().iterator().next());
            assertEquals(11L, lower.getByCode().get("abc").getId());

            dao.loadJoinEntities(owners, "firstItem");
            assertEquals(11L, upper.getFirstItem().getId());
            assertEquals(lower.getFirstItem(), upper.getFirstItem());
            dao.loadJoinEntities(owners, "exactItem");
            assertNull(upper.getExactItem());
            assertEquals(11L, lower.getExactItem().getId());
        }

        @Test
        void textMatchingIncludesPaddedColumnsCompositeKeysAndJunctionTables() throws SQLException {
            final TextOwnerDao dao = JdbcUtil.createDao(TextOwnerDao.class, ds);
            final TextOwner upper = textOwner("ABC");
            final TextOwner lower = textOwner("abc");
            final TextOwner other = textOwner("DEF");
            dao.loadJoinEntities(List.of(lower, other), "paddedItems");
            assertEquals(11L, lower.getPaddedItems().get(0).getId());
            assertEquals(22L, other.getPaddedItems().get(0).getId());

            upper.setAmount(new BigDecimal("1.50"));
            other.setAmount(new BigDecimal("1.50"));
            dao.loadJoinEntities(List.of(upper, other), "byAmount");
            assertEquals(11L, upper.getByAmount().get(0).getId());
            assertEquals(new BigDecimal("1.500"), upper.getByAmount().get(0).getAmount());
            assertTrue(other.getByAmount().isEmpty());

            dao.loadJoinEntities(List.of(upper, other), "linkedItems", List.of("id"));
            assertEquals(11L, upper.getLinkedItems().get(0).getId());
            assertNull(upper.getLinkedItems().get(0).getAmount());
            assertEquals(22L, other.getLinkedItems().get(0).getId());
        }

        @Test
        void duplicateLinksDoNotRepeatAnItemOrCollapseSeparateItemsWithTheSameProjection() throws SQLException {
            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO text_link VALUES ('abc', 11), ('DEF', 22)");
                statement.execute("INSERT INTO text_item VALUES (12, 'abc', 'xyz', 'xyz', 3.000)");
            }
            final TextOwnerDao dao = JdbcUtil.createDao(TextOwnerDao.class, ds);
            final TextOwner lower = textOwner("abc");
            final TextOwner other = textOwner("DEF");
            dao.loadJoinEntities(lower, "linkedItems", List.of("id"));
            final List<TextItem> single = lower.getLinkedItems();
            assertEquals(1, single.size());

            dao.loadJoinEntities(List.of(lower, other), "linkedItems", List.of("id"));
            assertEquals(single, lower.getLinkedItems());
            assertEquals(1, other.getLinkedItems().size());
            assertEquals(2, itemQueryCount(), "one single-owner query and one batch query");

            // The two different items have identical projections. Only duplicate links should disappear.
            dao.loadJoinEntities(List.of(lower, other), "linkedByCode", List.of("ownerCode"));
            assertEquals(2, lower.getLinkedByCode().size());
            assertEquals(lower.getLinkedByCode().get(0), lower.getLinkedByCode().get(1));
            assertNull(lower.getLinkedByCode().get(0).getId());
            assertEquals(1, other.getLinkedByCode().size());

            final TextOwner upper = textOwner("ABC");
            dao.loadJoinEntities(List.of(upper, lower, other), "linkedItems", List.of("id"));
            assertEquals(single, upper.getLinkedItems());
            assertEquals(single, lower.getLinkedItems());
            assertEquals(1, other.getLinkedItems().size());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void distinctLinksCanIdentifyTheSameItemUnderTheTargetColumnsComparison(final boolean unchecked) throws SQLException {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE code_link (target_key BIGINT, owner_code VARCHAR(12))");
                statement.execute("INSERT INTO code_link VALUES (1, 'abc'), (1, 'ABC'), (1, 'abc '), (2, 'DEF')");
                statement.execute("INSERT INTO text_item VALUES (12, 'abc', 'ABC', 'abc', 3.000)");
            }
            final CrudJoinEntityHelper<TextOwner, Long, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedTextOwnerDao.class, ds)
                    : JdbcUtil.createDao(TextOwnerDao.class, ds);
            final TextOwner first = textOwner("abc");
            first.setId(1L);
            final TextOwner second = textOwner("DEF");
            second.setId(2L);
            final List<TextOwner> owners = List.of(first, second);

            dao.loadJoinEntities(first, "viaCode", List.of("ownerCode"));
            final List<TextItem> single = first.getViaCode();
            assertEquals(2, single.size());
            assertEquals(single.getFirst(), single.getLast(), "both distinct items have the same projection");
            dao.loadJoinEntities(owners, "viaCode", List.of("ownerCode"));
            assertEquals(single, first.getViaCode());
            assertEquals(1, second.getViaCode().size());

            dao.loadJoinEntities(owners, "viaPaddedCode");
            assertEquals(List.of(11L, 12L), first.getViaPaddedCode().stream().map(TextItem::getId).sorted().toList());
            assertEquals(22L, second.getViaPaddedCode().getFirst().getId());

            // Case-sensitive targets still distinguish the links to 'abc' and 'ABC'.
            dao.loadJoinEntities(owners, "viaExactCode", List.of("id"));
            assertEquals(List.of(11L, 12L), first.getViaExactCode().stream().map(TextItem::getId).sorted().toList());
            assertEquals(4, itemQueryCount(), "each batch should use a single query");
        }

        @ParameterizedTest
        @ValueSource(strings = { "viaLetter", "viaBoxedLetter" })
        void characterLinksUseTargetComparisonAndPreserveTheJunctionColumnLabel(final String property) throws SQLException {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE code_link (target_key BIGINT, letter VARCHAR(1))");
                statement.execute("INSERT INTO code_link VALUES (1, 'a'), (1, 'A')");
                statement.execute("CREATE TABLE text_letter (id BIGINT, letter VARCHAR_IGNORECASE(1), boxed_letter VARCHAR_IGNORECASE(1))");
                statement.execute("INSERT INTO text_letter VALUES (11, 'a', 'a')");
            }
            final JoinInfo join = new JoinInfo(TextOwner.class, "text_owner", property, false);
            final String sql = join.batchSelectSqlPlan(Dsl.PSC)._1.apply(null, 1);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setLong(1, 1L);
                try (ResultSet rows = statement.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals(11L, rows.getLong("id"));
                    assertEquals(1L, rows.getLong("target_key"));
                    assertFalse(rows.next(), "both spellings refer to the same letter");
                }
            }
        }

        @Test
        void charSequenceEnumOwnersMatchSingleLoadsEvenWhenEachSpellingHasAnExactMatch() throws SQLException {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE text_enum (code VARCHAR_IGNORECASE(12))");
                statement.execute("INSERT INTO text_enum VALUES ('abc')");
            }
            final TextEnumOwnerDao dao = JdbcUtil.createDao(TextEnumOwnerDao.class, ds);
            final TextEnumOwner upper = new TextEnumOwner();
            upper.setCode(TextCode.ABC);
            final TextEnumOwner lower = new TextEnumOwner();
            lower.setCode(TextCode.abc);
            final TextEnumOwner absent = new TextEnumOwner();
            absent.setCode(TextCode.XYZ);

            dao.loadJoinEntities(upper, "items");
            final List<TextEnumItem> single = upper.getItems();
            assertEquals(1, single.size());
            dao.loadJoinEntities(List.of(upper, absent), "items");
            assertEquals(single, upper.getItems());
            assertTrue(absent.getItems().isEmpty());

            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO text_enum VALUES ('ABC')");
            }
            dao.loadJoinEntities(upper, "items");
            final List<TextEnumItem> both = upper.getItems();
            assertEquals(2, both.size());
            dao.loadJoinEntities(List.of(upper, lower), "items");
            assertEquals(both, upper.getItems());
            assertEquals(both, lower.getItems());
        }

        @Test
        void charSequenceEnumLinksUseTheTargetCollationForBatchDeduplication() throws SQLException {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE code_link (target_key BIGINT, enum_code VARCHAR(12))");
                statement.execute("INSERT INTO code_link VALUES (1, 'ABC'), (1, 'abc'), (2, 'abc')");
                statement.execute("CREATE TABLE text_enum (code VARCHAR_IGNORECASE(12) PRIMARY KEY)");
                statement.execute("INSERT INTO text_enum VALUES ('ABC')");
            }
            final TextOwnerDao dao = JdbcUtil.createDao(TextOwnerDao.class, ds);
            final TextOwner first = textOwner("first");
            first.setId(1L);
            final TextOwner second = textOwner("second");
            second.setId(2L);

            dao.loadJoinEntities(first, "viaEnum");
            final List<TextEnumItem> single = first.getViaEnum();
            assertEquals(1, single.size());
            assertEquals(TextCode.ABC, single.getFirst().getCode());
            dao.loadJoinEntities(List.of(first, second), "viaEnum");
            assertEquals(single, first.getViaEnum());
            assertEquals(single, second.getViaEnum());
        }

        @Test
        void columnSpellingsAreQualifiedEvenWhenTheJunctionUsesTheSameName() throws SQLException {
            final TextOwnerDao dao = JdbcUtil.createDao(TextOwnerDao.class, ds);
            final TextOwner first = textOwner("abc");
            final TextOwner second = textOwner("DEF");
            final List<TextOwner> owners = List.of(first, second);
            final JoinInfo join = new JoinInfo(TextOwner.class, "text_owner", "linkedByCode", false);
            for (final String spelling : List.of("OWNER_CODE", "OWNERCODE")) {
                final String sql = join.batchSelectSqlPlan(Dsl.PSC)._1.apply(List.of(spelling), 2);
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    assertEquals(spelling, statement.getMetaData().getColumnLabel(1));
                    assertEquals("OWNER_CODE", statement.getMetaData().getColumnLabel(2));
                }

                dao.loadJoinEntities(owners, "linkedByCode", List.of(spelling));
                assertEquals("abc", first.getLinkedByCode().getFirst().getOwnerCode());
                assertEquals("DEF", second.getLinkedByCode().getFirst().getOwnerCode());
                dao.loadJoinEntities(owners, "linkedItems", List.of(spelling));
                assertEquals("abc", first.getLinkedItems().getFirst().getOwnerCode());
                assertEquals("DEF", second.getLinkedItems().getFirst().getOwnerCode());
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "OWNERCODE", "owNer_cOde" })
        void daoReadsUseTheMappedColumnForAlternateNames(final String spelling) throws SQLException {
            final TextItemDao dao = JdbcUtil.createDao(TextItemDao.class, ds);
            assertEquals("abc", dao.get(11L, List.of(spelling)).get().getOwnerCode());
            assertEquals(List.of("DEF"), dao.list(spelling, Filters.eq("id", 22L)));
            assertEquals("DEF", dao.queryForString(spelling, 22L).get());
            assertEquals("abc", dao.queryForString(spelling, Filters.eq("id", 11L)).get());
            assertEquals(List.of("DEF"), dao.stream(spelling, Filters.eq("id", 22L)).toList());
            assertEquals("abc", dao.batchGet(List.of(11L, -1L), List.of("id", spelling), 1).getFirst().getOwnerCode());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void mixedProjectionPreservesFromInExpressionsAndQuotedTableNames(final boolean named) throws SQLException {
            final String table = "\"items FROM history\"";
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE VIEW " + table + " AS SELECT * FROM text_item");
            }

            final TextItemDao dao = JdbcUtil.createDao(TextItemDao.class, ds, JdbcUtil.DaoCreationOptions.builder().targetTableName(table).build());
            final Criteria condition = Criteria.builder().selectModifier("DISTINCT").where(Filters.eq("id", 22L)).build();
            final List<String> columns = List.of("ownerCode", "'x FROM y' AS label", "OWNERCODE", "amount + 1 AS x");
            try (AbstractQuery<?, ?> query = named ? dao.prepareNamedQuery(columns, condition) : dao.prepareQuery(columns, condition)) {
                final var data = query.query();
                assertEquals(List.of("ownerCode", "LABEL", "OWNERCODE", "X"), data.columnNames());
                assertEquals(List.of("DEF"), data.getColumn("ownerCode"));
                assertEquals(List.of("x FROM y"), data.getColumn("LABEL"));
                assertEquals(List.of("DEF"), data.getColumn("OWNERCODE"));
                assertEquals(List.of(new BigDecimal("3.000")), data.getColumn("X"));
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void daoReadPreservesExpressionsModifiersColumnLabelsAndBindings(final boolean named) throws SQLException {
            final TextItemDao dao = JdbcUtil.createDao(TextItemDao.class, ds);
            final Criteria condition = Criteria.builder().selectModifier("DISTINCT").where(Filters.eq("id", 22L)).build();
            for (final List<String> names : List.of(List.of("ownerCode", "OWNERCODE", "amount + 1 AS x"), List.of("amount + 1 AS x", "OWNERCODE", "ownerCode"),
                    List.of("ownerCode", "amount + 1 AS x", "OWNERCODE"))) {
                try (AbstractQuery<?, ?> query = named ? dao.prepareNamedQuery(names, condition) : dao.prepareQuery(names, condition)) {
                    final var data = query.query();
                    assertEquals(1, data.size());
                    assertEquals(names.stream().map(name -> name.contains(" AS ") ? "X" : name).toList(), data.columnNames());
                    assertEquals(List.of("DEF"), data.getColumn("ownerCode"));
                    assertEquals(List.of("DEF"), data.getColumn("OWNERCODE"));
                    assertEquals(List.of(new BigDecimal("3.000")), data.getColumn("X"));
                }
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "OWNERCODE", "ownercode", "OwNeRCode", "owNer_cOde" })
        void alternateKeySpellingsUseThePhysicalColumnForSingleAndCompositeJoins(final String spelling) throws SQLException {
            final TextOwnerDao dao = JdbcUtil.createDao(TextOwnerDao.class, ds);
            final TextOwner first = textOwner("abc");
            final TextOwner second = textOwner("DEF");
            first.setAmount(new BigDecimal("1.500"));
            second.setAmount(new BigDecimal("2.000"));
            final List<String> selection = List.of("id", spelling);

            for (final String property : List.of("items", "byAmount")) {
                final JoinInfo join = new JoinInfo(TextOwner.class, "text_owner", property, false);
                final boolean composite = property.equals("byAmount");
                for (final String sql : List.of(join.selectSqlPlan(Dsl.PSC)._1.apply(selection), join.batchSelectSqlPlan(Dsl.PSC)._1.apply(selection, 2))) {
                    try (PreparedStatement statement = connection.prepareStatement(sql)) {
                        final int count = composite ? 3 : 2;
                        assertEquals(count, statement.getMetaData().getColumnCount(), sql);
                        assertEquals(spelling, statement.getMetaData().getColumnLabel(count), sql);
                    }
                }

                dao.loadJoinEntities(first, property, selection);
                assertEquals("abc", (composite ? first.getByAmount() : first.getItems()).getFirst().getOwnerCode());
                dao.loadJoinEntities(List.of(first, second), property, selection);
                assertEquals("DEF", (composite ? second.getByAmount() : second.getItems()).getFirst().getOwnerCode());
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "OWNER_CODE", "OWNERCODE" })
        void alternateColumnsStayQualifiedAlongsideExpressionsAndRepeatedProperties(final String spelling) throws SQLException {
            final TextOwnerDao dao = JdbcUtil.createDao(TextOwnerDao.class, ds);
            final JoinInfo join = new JoinInfo(TextOwner.class, "text_owner", "linkedByCode", false);
            for (final List<String> selection : List.of(List.of("id", spelling, "amount AS amount"), List.of("id", spelling, "ownerCode"))) {
                final TextOwner first = textOwner("abc");
                final TextOwner second = textOwner("DEF");
                final String sql = join.batchSelectSqlPlan(Dsl.PSC)._1.apply(selection, 2);
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    assertEquals(4, statement.getMetaData().getColumnCount(), sql);
                    assertEquals("id", statement.getMetaData().getColumnLabel(1), sql);
                    assertEquals(spelling, statement.getMetaData().getColumnLabel(2), sql);
                    assertEquals(selection.contains("ownerCode") ? "ownerCode" : "AMOUNT", statement.getMetaData().getColumnLabel(3), sql);
                    assertEquals("OWNER_CODE", statement.getMetaData().getColumnLabel(4), sql);
                }

                dao.loadJoinEntities(first, "linkedByCode", selection);
                assertEquals("abc", first.getLinkedByCode().getFirst().getOwnerCode());
                dao.loadJoinEntities(List.of(first, second), "linkedByCode", selection);
                assertEquals("DEF", second.getLinkedByCode().getFirst().getOwnerCode());
                assertEquals(selection.contains("ownerCode") ? null : new BigDecimal("2.000"), second.getLinkedByCode().getFirst().getAmount());
            }
        }

        @Test
        void aRowWhoseKeyCannotBePairedLocallyIsCheckedWithTheDatabase() throws SQLException {
            final JdbcDataSource accentInsensitive = new JdbcDataSource();
            accentInsensitive.setURL("jdbc:h2:mem:accent_join_" + System.nanoTime());

            try (Connection keep = accentInsensitive.getConnection();
                 Statement statement = keep.createStatement()) {
                statement.execute("SET COLLATION ENGLISH STRENGTH PRIMARY");
                statement.execute("CREATE TABLE text_item (id BIGINT PRIMARY KEY, owner_code VARCHAR(12))");
                statement.execute("INSERT INTO text_item VALUES (11, '\u00e1bc'), (22, 'DEF')");
                JdbcUtil.createDao(TextItemDao.class, accentInsensitive);
                final TextOwnerDao dao = JdbcUtil.createDao(TextOwnerDao.class, accentInsensitive);
                final TextOwner plain = textOwner("abc");
                final TextOwner exact = textOwner("DEF");
                final TextOwner accented = textOwner("\u00e1bc");
                final TextOwner absent = textOwner("other");

                dao.loadJoinEntities(List.of(plain, accented, exact, absent), "items", List.of("id"));
                assertEquals(11L, accented.getItems().get(0).getId());
                assertEquals(11L, plain.getItems().get(0).getId());
                assertEquals("\u00e1bc", plain.getItems().get(0).getOwnerCode());
                assertEquals(22L, exact.getItems().get(0).getId());
                assertTrue(absent.getItems().isEmpty());

                statement.execute("INSERT INTO text_item VALUES (33, 'foo-bar')");
                final List<TextOwner> aliases = List.of(textOwner("foo-bar"), textOwner("foobar"), textOwner("foo bar"), textOwner("foobar"),
                        textOwner("foo\u2212bar"), textOwner("foo\u0345bar"));
                dao.loadJoinEntities(aliases, "items", List.of("id"));
                for (final TextOwner alias : aliases) {
                    assertEquals(List.of(33L), alias.getItems().stream().map(TextItem::getId).toList());
                }
            }
        }

        @Test
        void failedGroupedProbeLeavesExactMatchesUntouched() throws SQLException {
            final JoinInfo join = new JoinInfo(TextOwner.class, "text_owner", "items", false);
            final TextOwner exact = textOwner("DEF");
            final TextOwner first = textOwner("missing");
            final TextOwner second = textOwner("absent");
            final List<TextItem> before = List.of(new TextItem());
            exact.setItems(before);
            final IllegalStateException failure = new IllegalStateException("probe cleanup");

            try (PreparedQuery query = JdbcUtil.prepareQuery(ds, "SELECT * FROM text_item WHERE owner_code = 'DEF'")) {
                assertSame(failure, assertThrows(IllegalStateException.class, () -> join.loadBatch(List.of(exact, first, second), query, owners -> {
                    assertEquals(List.of(first, second), owners);
                    return JdbcUtil.prepareQuery(ds, "SELECT * FROM text_item WHERE owner_code IN ('missing', 'absent')").onClose(() -> {
                        throw failure;
                    });
                })));
                assertSame(before, exact.getItems());
                assertNull(first.getItems());
                assertNull(second.getItems());
            }
        }

        @Test
        void failedVerificationLeavesEvenExactMatchesUntouched() throws SQLException {
            final JoinInfo join = new JoinInfo(TextOwner.class, "text_owner", "items", false);
            final TextOwner exact = textOwner("DEF");
            final TextOwner upper = textOwner("ABC");
            final List<TextItem> before = List.of(new TextItem());
            exact.setItems(before);
            final IllegalStateException failure = new IllegalStateException("cleanup");

            try (PreparedQuery query = JdbcUtil.prepareQuery(ds, "SELECT * FROM text_item")) {
                assertSame(failure, assertThrows(IllegalStateException.class, () -> join.loadBatch(List.of(exact, upper), query, owners -> {
                    assertEquals(1, owners.size());
                    assertSame(upper, owners.getFirst());
                    return JdbcUtil.prepareQuery(ds, "SELECT * FROM text_item WHERE owner_code = 'ABC'").onClose(() -> {
                        throw failure;
                    });
                })));
                assertSame(before, exact.getItems());
                assertNull(upper.getItems());
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void repeatedFailureFromVerificationAndCloseDoesNotMaskTheCause(final boolean grouped) throws SQLException {
            final JoinInfo join = new JoinInfo(TextOwner.class, "text_owner", "items", false);
            final TextOwner exact = textOwner("DEF");
            final TextOwner other = textOwner(grouped ? "missing" : "ABC");
            final List<TextOwner> owners = grouped ? List.of(exact, other, textOwner("absent")) : List.of(exact, other);
            final IllegalStateException failure = new IllegalStateException("verification");
            final PreparedQuery verification = mock(PreparedQuery.class);
            doThrow(failure).when(verification).close();
            if (grouped) {
                when(verification.exists()).thenThrow(failure);
            } else {
                when(verification.list(TextItem.class)).thenThrow(failure);
            }

            final String sql = grouped ? "SELECT * FROM text_item WHERE owner_code = 'DEF'" : "SELECT * FROM text_item";
            try (PreparedQuery query = JdbcUtil.prepareQuery(ds, sql)) {
                assertSame(failure, assertThrows(IllegalStateException.class, () -> join.loadBatch(owners, query, ignored -> verification)));
            }
            verify(verification).close();
            owners.forEach(owner -> assertNull(owner.getItems()));
        }
    }

    // ---- Shared helpers ----

    private static JoinInfo matchJoin(final String property) {
        return new JoinInfo(MatchOwner.class, "owner", property, true);
    }

    private static MatchOwner matchOwner(final String code) {
        final MatchOwner owner = new MatchOwner();
        owner.setCode(code);
        owner.setPrice(BigDecimal.ONE);
        owner.setRegion("west");
        return owner;
    }

    private static PreparedQuery mockRow(final String code) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(3);
        when(metadata.getColumnLabel(1)).thenReturn("code");
        when(metadata.getColumnLabel(2)).thenReturn("price");
        when(metadata.getColumnLabel(3)).thenReturn("region");
        when(rows.next()).thenReturn(code != null, false);
        when(rows.getString(1)).thenReturn(code);
        when(rows.getBigDecimal(2)).thenReturn(new BigDecimal("1.00"));
        when(rows.getString(3)).thenReturn("west");
        return new PreparedQuery(statement);
    }

    private static NullableParent nullableParent(final int nullPosition) {
        final NullableParent parent = new NullableParent();
        parent.setA(nullPosition == 0 ? null : "a");
        parent.setB(nullPosition == 1 ? null : "b");
        parent.setC(nullPosition == 2 ? null : "c");
        parent.setD(nullPosition == 3 ? null : "d");
        return parent;
    }

    private static NullableChild nullableChild(final int nullPosition) {
        final NullableChild child = new NullableChild();
        child.setA(nullPosition == 0 ? null : "a");
        child.setB(nullPosition == 1 ? null : "b");
        child.setC(nullPosition == 2 ? null : "c");
        child.setD(nullPosition == 3 ? null : "d");
        return child;
    }

    private static List<NullableChild> nullableChildren(final NullableParent parent, final int count) {
        return count == 2 ? parent.getChildren2() : count == 3 ? parent.getChildren3() : parent.getChildren4();
    }

    private static DecimalOwner decimalOwner(final String code) {
        final DecimalOwner owner = new DecimalOwner();
        owner.setCode(new BigDecimal(code));
        owner.setCategory(1);
        return owner;
    }

    private static TextOwner textOwner(final String code) {
        final TextOwner owner = new TextOwner();
        owner.setCode(code);
        return owner;
    }

    private static boolean joinInfoFlag(final JoinInfo info, final String name) throws ReflectiveOperationException {
        final Field field = JoinInfo.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getBoolean(info);
    }

    private static Object invokeUnwrapping(final java.lang.reflect.Method method, final Object target, final Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (final InvocationTargetException e) {
            throw e.getTargetException();
        }
    }

    static DataSource trackingDataSource(final DataSource delegate, final AtomicInteger nextCalls, final List<Integer> fetchSizes) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class }, (proxy, method, args) -> {
            final Object result = invokeUnwrapping(method, delegate, args);
            if ("getConnection".equals(method.getName()) && result instanceof final Connection conn) {
                return wrapConnection(conn, nextCalls, fetchSizes);
            }
            return result;
        });
    }

    private static Connection wrapConnection(final Connection delegate, final AtomicInteger nextCalls, final List<Integer> fetchSizes) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (proxy, method, args) -> {
            final Object result = invokeUnwrapping(method, delegate, args);
            if ("prepareStatement".equals(method.getName()) && result instanceof final PreparedStatement stmt) {
                return wrapStatement(stmt, nextCalls, fetchSizes);
            }
            return result;
        });
    }

    private static PreparedStatement wrapStatement(final PreparedStatement delegate, final AtomicInteger nextCalls, final List<Integer> fetchSizes) {
        return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class },
                (proxy, method, args) -> {
                    if ("setFetchSize".equals(method.getName()) && args != null && args.length == 1 && args[0] instanceof final Integer size) {
                        fetchSizes.add(size);
                    }
                    final Object result = invokeUnwrapping(method, delegate, args);
                    if ("executeQuery".equals(method.getName()) && result instanceof final ResultSet rs) {
                        return wrapResultSet(rs, nextCalls);
                    }
                    return result;
                });
    }

    private static ResultSet wrapResultSet(final ResultSet delegate, final AtomicInteger nextCalls) {
        return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class }, (proxy, method, args) -> {
            if ("next".equals(method.getName())) {
                nextCalls.incrementAndGet();
            }
            return invokeUnwrapping(method, delegate, args);
        });
    }

    // ---- Fixture entities & DAOs ----

    @Data
    public static class LinkOwner {
        private String code;
        @JoinedBy("code=JoinInfoKeyMatchingTest$Membership.targetKey, JoinInfoKeyMatchingTest$Membership.targetKey=code")
        private List<Link> linked;
        @JoinedBy("code=JoinInfoKeyMatchingTest$Membership.parent.code, JoinInfoKeyMatchingTest$Membership.targetKey=code")
        private List<Link> nestedLeft;
        @JoinedBy("code=JoinInfoKeyMatchingTest$Membership.targetKey, JoinInfoKeyMatchingTest$Membership.child.code=code")
        private List<Link> nestedRight;
        @JoinedBy("code=JoinInfoKeyMatchingTest$Membership.targetKey, JoinInfoKeyMatchingTest$Membership.number=code")
        private List<Link> wrongType;
    }

    @Data
    @Table("membership")
    public static class Membership {
        private String targetKey;
        private long number;
    }

    @Data
    @Table("join_links")
    public static class Link {
        private String code;
    }

    @Data
    public static class MatchOwner {
        private String code;
        private BigDecimal price;
        private String region;
        private byte[] token;
        private Double score;
        @JoinedBy("code")
        private List<MatchItem> items;
        @JoinedBy("code")
        private MatchItem first;
        @JoinedBy({ "code", "price" })
        private List<MatchItem> byPrice;
        @JoinedBy({ "code", "region" })
        private List<MatchItem> byRegion;
        @JoinedBy("token")
        private List<MatchItem> byToken;
        @JoinedBy("score")
        private List<MatchItem> byScore;
        private StringBuilder alias;
        @JoinedBy("alias")
        private List<MatchItem> byAlias;
        @JoinedBy({ "alias", "price" })
        private List<MatchItem> byAliasPrice;
        private StringBuilder tenant;
        @JoinedBy({ "alias", "tenant" })
        private List<MatchItem> byAliasTenant;
    }

    @Data
    public static class MatchItem {
        private StringBuilder alias;
        private StringBuilder tenant;
        private String code;
        private BigDecimal price;
        private String region;
        private byte[] token;
        private Double score;
    }

    @Data
    public static class NullableParent {
        private String a;
        private String b;
        private String c;
        private String d;
        @JoinedBy({ "a", "b" })
        private List<NullableChild> children2;
        @JoinedBy({ "a", "b", "c" })
        private List<NullableChild> children3;
        @JoinedBy({ "a", "b", "c", "d" })
        private List<NullableChild> children4;
    }

    @Data
    public static class NullableChild {
        private String a;
        private String b;
        private String c;
        private String d;
    }

    public interface DecimalOwnerDao extends CrudDao<DecimalOwner, Long, DecimalOwnerDao>, CrudJoinEntityHelper<DecimalOwner, Long, DecimalOwnerDao> {
    }

    public interface DecimalItemDao extends CrudDao<DecimalItem, Long, DecimalItemDao> {
    }

    @Data
    @Table("decimal_owner")
    public static class DecimalOwner {
        @Id
        private Long id;
        private BigDecimal code;
        private Integer category;
        @JoinedBy("code=ownerCode")
        private List<DecimalItem> items;
        @JoinedBy({ "code=ownerCode", "category" })
        private List<DecimalItem> byCategory;
        @JoinedBy("code=ownerCode")
        private Map<BigDecimal, DecimalItem> byCode;
        @JoinedBy("code=DecimalOwnerLink.ownerCode, DecimalOwnerLink.itemId=id")
        private List<DecimalItem> linkedItems;
    }

    @Data
    @Table("decimal_item")
    public static class DecimalItem {
        @Id
        private Long id;
        private BigDecimal ownerCode;
        private Integer category;
    }

    public interface CentsOwnerDao extends CrudDao<CentsOwner, Long, CentsOwnerDao>, CrudJoinEntityHelper<CentsOwner, Long, CentsOwnerDao> {
    }

    public interface CentsItemDao extends CrudDao<CentsItem, Long, CentsItemDao> {
    }

    @Data
    @Table("cents_owner")
    public static class CentsOwner {
        @Id
        private Long id;
        @Type(clazz = CentsType.class)
        private BigDecimal price;
        @JoinedBy("price")
        private List<CentsItem> items;
    }

    @Data
    @Table("cents_item")
    public static class CentsItem {
        @Id
        private Long id;
        @Type(clazz = CentsType.class)
        private BigDecimal price;
    }

    /** Persists an amount as a whole number of cents. */
    public static final class CentsType extends AbstractType<BigDecimal> {
        public CentsType() {
            super("JoinInfoKeyMatchingCents");
        }

        @Override
        public Class<BigDecimal> javaType() {
            return BigDecimal.class;
        }

        @Override
        public BigDecimal get(final ResultSet rs, final int columnIndex) throws SQLException {
            return BigDecimal.valueOf(rs.getLong(columnIndex), 2);
        }

        @Override
        public void set(final PreparedStatement stmt, final int columnIndex, final BigDecimal value) throws SQLException {
            stmt.setLong(columnIndex, value.movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact());
        }

        @Override
        public String stringOf(final BigDecimal value) {
            return value == null ? null : value.toPlainString();
        }

        @Override
        public BigDecimal valueOf(final String value) {
            return value == null ? null : new BigDecimal(value);
        }
    }

    @Data
    @Table("m2m_dec_owner")
    public static class M2mDecimalOwner {
        @Id
        private Long id;
        @JoinedBy({ "id = JoinInfoKeyMatchingTest$M2mDecimalLink.ownerId", "JoinInfoKeyMatchingTest$M2mDecimalLink.targetCode = code" })
        private List<M2mDecimalTarget> targets;

        public M2mDecimalOwner() {
        }

        public M2mDecimalOwner(final Long id) {
            this.id = id;
        }
    }

    @Data
    @Table("m2m_dec_link")
    public static class M2mDecimalLink {
        private Long ownerId;
        private BigDecimal targetCode;
    }

    @Data
    @Table("m2m_dec_target")
    public static class M2mDecimalTarget {
        @Id
        private BigDecimal code;
        private String label;
    }

    interface M2mDecimalOwnerDao extends Dao<M2mDecimalOwner, M2mDecimalOwnerDao>, JoinEntityHelper<M2mDecimalOwner, M2mDecimalOwnerDao> {
    }

    @Data
    @Table("m2m_bin_owner")
    public static class M2mBinaryOwner {
        @Id
        private Long id;
        @JoinedBy({ "id = JoinInfoKeyMatchingTest$M2mBinaryLink.ownerId", "JoinInfoKeyMatchingTest$M2mBinaryLink.targetKey = keyBytes" })
        private List<M2mBinaryTarget> targets;
    }

    @Data
    @Table("m2m_bin_link")
    public static class M2mBinaryLink {
        private Long ownerId;
        private byte[] targetKey;
    }

    @Data
    @Table("m2m_bin_target")
    public static class M2mBinaryTarget {
        @Id
        private byte[] keyBytes;
        private String label;
    }

    interface M2mBinaryOwnerDao extends Dao<M2mBinaryOwner, M2mBinaryOwnerDao> {
    }

    @Data
    @Table("m2m_ts_owner")
    public static class M2mTemporalOwner {
        @Id
        private Long id;
        @JoinedBy({ "id = JoinInfoKeyMatchingTest$M2mTemporalLink.ownerId", "JoinInfoKeyMatchingTest$M2mTemporalLink.eventAt = eventAt" })
        private List<M2mTemporalTarget> targets;
    }

    @Data
    @Table("m2m_ts_link")
    public static class M2mTemporalLink {
        private Long ownerId;
        private OffsetDateTime eventAt;
    }

    @Data
    @Table("m2m_ts_target")
    public static class M2mTemporalTarget {
        @Id
        private OffsetDateTime eventAt;
        private String label;
    }

    interface M2mTemporalOwnerDao extends Dao<M2mTemporalOwner, M2mTemporalOwnerDao> {
    }

    @Data
    @Table("m2m_long_owner")
    public static class M2mLongOwner {
        @Id
        private Long id;
        @JoinedBy({ "id = JoinInfoKeyMatchingTest$M2mLongLink.ownerId", "JoinInfoKeyMatchingTest$M2mLongLink.targetId = id" })
        private List<M2mLongTarget> targets;
    }

    @Data
    @Table("m2m_long_link")
    public static class M2mLongLink {
        private Long ownerId;
        private Long targetId;
    }

    @Data
    @Table("m2m_long_target")
    public static class M2mLongTarget {
        @Id
        private Long id;
        private String label;
    }

    interface M2mLongOwnerDao extends Dao<M2mLongOwner, M2mLongOwnerDao> {
    }

    @Data
    @Table("m2m_sb_owner")
    public static class M2mStringBuilderOwner {
        @Id
        private Long id;
        @JoinedBy({ "id = JoinInfoKeyMatchingTest$M2mStringBuilderLink.ownerId", "JoinInfoKeyMatchingTest$M2mStringBuilderLink.targetCode = code" })
        private List<M2mStringBuilderTarget> targets;
    }

    @Data
    @Table("m2m_sb_link")
    public static class M2mStringBuilderLink {
        private Long ownerId;
        private StringBuilder targetCode;
    }

    @Data
    @Table("m2m_sb_target")
    public static class M2mStringBuilderTarget {
        @Id
        private StringBuilder code;
        private String label;
    }

    interface M2mStringBuilderOwnerDao extends Dao<M2mStringBuilderOwner, M2mStringBuilderOwnerDao> {
    }

    @Data
    @Table("str_child")
    public static class StringKeyChild {
        private String code;
        private String label;
    }

    @Data
    @Table("str_owner")
    public static class StringKeyOwner {
        private String code;
        @JoinedBy("code = code")
        private List<StringKeyChild> children;
        @JoinedBy("code = code")
        private Map<String, StringKeyChild> childMap;

        public StringKeyOwner() {
        }

        public StringKeyOwner(final String code) {
            this.code = code;
        }
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface LenientStringKeyOwnerDao extends Dao<StringKeyOwner, LenientStringKeyOwnerDao> {
    }

    public enum Level {
        LOW, HIGH
    }

    public static class OrdinalOwner {
        public long id;
        @Type(enumerated = EnumType.ORDINAL)
        public Level level;
        @JoinedBy("level")
        public List<OrdinalItem> items;
        @JoinedBy("level=JoinInfoKeyMatchingTest$OrdinalLink.ownerLevel, JoinInfoKeyMatchingTest$OrdinalLink.itemLevel=level")
        public List<OrdinalItem> linked;
    }

    public static class OrdinalItem {
        public long id;
        @Type(enumerated = EnumType.ORDINAL)
        public Level level;
    }

    @Table("ordinal_links")
    public static class OrdinalLink {
        @Type(enumerated = EnumType.ORDINAL)
        public Level ownerLevel;
        @Type(enumerated = EnumType.ORDINAL)
        public Level itemLevel;
    }

    public static class NamedOwner {
        public long id;
        public Level level;
        @JoinedBy("level")
        public List<NamedItem> items;
        @JoinedBy("level=JoinInfoKeyMatchingTest$NamedLink.ownerLevel, JoinInfoKeyMatchingTest$NamedLink.itemLevel=level")
        public List<NamedItem> linked;
    }

    public static class NamedItem {
        public long id;
        public Level level;
    }

    @Table("named_links")
    public static class NamedLink {
        public Level ownerLevel;
        public Level itemLevel;
    }

    public interface TextOwnerDao extends CrudDao<TextOwner, Long, TextOwnerDao>, CrudJoinEntityHelper<TextOwner, Long, TextOwnerDao> {
    }

    public interface UncheckedTextOwnerDao
            extends UncheckedCrudDao<TextOwner, Long, UncheckedTextOwnerDao>, UncheckedCrudJoinEntityHelper<TextOwner, Long, UncheckedTextOwnerDao> {
    }

    public interface TextItemDao extends CrudDao<TextItem, Long, TextItemDao> {
    }

    @Data
    @Table("text_owner")
    public static class TextOwner {
        @Id
        private Long id;
        private String code;
        private BigDecimal amount;
        @JoinedBy("code=ownerCode")
        private List<TextItem> items;
        @JoinedBy("code=exactCode")
        private List<TextItem> exactItems;
        @JoinedBy("code=paddedCode")
        private List<TextItem> paddedItems;
        @JoinedBy({ "code=ownerCode", "amount" })
        private List<TextItem> byAmount;
        @JoinedBy("code=ownerCode")
        private Map<String, TextItem> byCode;
        @JoinedBy("code=ownerCode")
        private TextItem firstItem;
        @JoinedBy("code=exactCode")
        private TextItem exactItem;
        @JoinedBy("code=TextOwnerLink.ownerCode, TextOwnerLink.itemId=id")
        private List<TextItem> linkedItems;
        @JoinedBy("code=TextOwnerLink.ownerCode, TextOwnerLink.ownerCode=ownerCode")
        private List<TextItem> linkedByCode;
        @JoinedBy("id=TextCodeLink.ownerId, TextCodeLink.ownerCode=ownerCode")
        private List<TextItem> viaCode;
        @JoinedBy("id=TextCodeLink.ownerId, TextCodeLink.ownerCode=paddedCode")
        private List<TextItem> viaPaddedCode;
        @JoinedBy("id=TextCodeLink.ownerId, TextCodeLink.ownerCode=exactCode")
        private List<TextItem> viaExactCode;
        @JoinedBy("id=TextCodeLink.ownerId, TextCodeLink.letter=letter")
        private List<TextLetter> viaLetter;
        @JoinedBy("id=TextCodeLink.ownerId, TextCodeLink.letter=boxedLetter")
        private List<TextLetter> viaBoxedLetter;
        @JoinedBy("id=TextCodeLink.ownerId, TextCodeLink.enumCode=code")
        private List<TextEnumItem> viaEnum;
    }

    public interface TextEnumOwnerDao extends CrudDao<TextEnumOwner, Long, TextEnumOwnerDao>, CrudJoinEntityHelper<TextEnumOwner, Long, TextEnumOwnerDao> {
    }

    @Data
    @Table("enum_owner")
    public static class TextEnumOwner {
        @Id
        private Long id;
        private TextCode code;
        @JoinedBy("code=code")
        private List<TextEnumItem> items;
    }

    public enum TextCode implements CharSequence {
        ABC, abc, XYZ;

        @Override
        public int length() {
            return name().length();
        }

        @Override
        public char charAt(final int index) {
            return name().charAt(index);
        }

        @Override
        public CharSequence subSequence(final int start, final int end) {
            return name().subSequence(start, end);
        }
    }

    @Data
    @Table("text_enum")
    public static class TextEnumItem {
        @Id
        private TextCode code;
    }

    @Data
    @Table(value = "text_item", alias = "join_links") // Exercise an alias that would collide with the derived table.
    public static class TextItem {
        @Id
        private Long id;
        private String ownerCode;
        private String exactCode;
        private String paddedCode;
        private BigDecimal amount;
    }

    @Data
    @Table("text_letter")
    public static class TextLetter {
        @Id
        private Long id;
        private char letter;
        private Character boxedLetter;
    }
}

@Data
@Table("decimal_link")
class DecimalOwnerLink {
    private BigDecimal ownerCode;
    private Long itemId;
}

@Data
@Table("text_link")
class TextOwnerLink {
    private String ownerCode;
    private Long itemId;
}

@Data
@Table(value = "code_link", alias = "join_links") // The two tables can independently declare the same alias.
class TextCodeLink {
    @Column("target_key")
    private Long ownerId;
    private String ownerCode;
    private Character letter;
    private JoinInfoKeyMatchingTest.TextCode enumCode;
}
