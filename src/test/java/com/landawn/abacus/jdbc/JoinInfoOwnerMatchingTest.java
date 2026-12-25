package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.query.Dsl;

import lombok.Data;

class JoinInfoOwnerMatchingTest extends TestBase {

    @Test
    void loadBatch_rechecksDistinctSpellingsAndCopiesCollectionsForDuplicateOwners() throws SQLException {
        final Owner upper = owner("ABC");
        final Owner lower = owner("abc");
        final Owner duplicate = owner("ABC");
        final Owner incomplete = owner(null);
        final List<?> owners = List.of(upper, lower, duplicate, incomplete);
        final List<String> checks = new ArrayList<>();

        try (PreparedQuery batch = row("abc")) {
            join("items").loadBatch(owners, batch, subset -> {
                assertEquals(1, subset.size());
                final String code = ((Owner) subset.getFirst()).getCode();
                checks.add(code);
                return row(code);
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
        final Owner first = owner("W");
        final Owner absent = owner("absent");
        final List<Owner> checked = new ArrayList<>();

        try (PreparedQuery batch = row("V")) {
            join("first").loadBatch(List.of(first, absent), batch, subset -> {
                assertEquals(1, subset.size());
                final Owner candidate = (Owner) subset.getFirst();
                checked.add(candidate);
                return row(candidate == first ? "V" : null);
            });
        }

        assertEquals(List.of(first, absent), checked);
        assertEquals("V", first.getFirst().getCode());
        assertNull(absent.getFirst());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void loadBatch_checksMissingSubsetBeforeSplittingIt(final boolean subsetMatches) throws SQLException {
        final Owner exact = owner("known");
        final Owner alias = owner("alias");
        final Owner absent = owner("absent");
        final List<List<?>> checks = new ArrayList<>();

        try (PreparedQuery batch = row("known")) {
            join("items").loadBatch(List.of(exact, alias, absent), batch, subset -> {
                checks.add(subset);
                return row(subsetMatches && subset.contains(alias) ? "known" : null);
            });
        }

        assertEquals(subsetMatches ? List.of(List.of(alias, absent), List.of(alias), List.of(absent)) : List.of(List.of(alias, absent)), checks);
        assertEquals("known", exact.getItems().getFirst().getCode());
        assertEquals(subsetMatches ? exact.getItems() : List.of(), alias.getItems());
        assertTrue(absent.getItems().isEmpty());
    }

    @Test
    void loadBatch_failedRecheckClosesQueryBeforeAssigningAnyGroup() throws SQLException {
        final Owner exact = owner("known");
        final Owner unknown = owner("unknown");
        final SQLException failure = new SQLException("rechecking group");
        final PreparedQuery verification = mock(PreparedQuery.class);
        when(verification.list(Item.class)).thenThrow(failure);

        try (PreparedQuery batch = row("known")) {
            assertSame(failure, assertThrows(SQLException.class, () -> join("items").loadBatch(List.of(exact, unknown), batch, subset -> verification)));
        }

        verify(verification).close();
        assertNull(exact.getItems());
        assertNull(unknown.getItems());
    }

    @ParameterizedTest
    @ValueSource(strings = { "byPrice", "byRegion" })
    void loadBatch_rechecksSpellingWithinCompositeKey(final String property) throws SQLException {
        final Owner owner = owner("ABC");
        final Item item = new Item();
        item.setCode("abc");
        final PreparedQuery verification = mock(PreparedQuery.class);
        when(verification.list(Item.class)).thenReturn(List.of(item));

        try (PreparedQuery batch = row("abc")) {
            join(property).loadBatch(List.of(owner), batch, subset -> {
                assertEquals(List.of(owner), subset);
                return verification;
            });
        }

        verify(verification).close();
        assertSame(item, ("byPrice".equals(property) ? owner.getByPrice() : owner.getByRegion()).getFirst());
    }

    @Test
    void loadSingle_noMatchClearsPreviousScalarValue() throws SQLException {
        final Owner owner = owner("X");
        final JoinInfo join = join("first");
        try (PreparedQuery match = row("X")) {
            join.loadSingle(owner, match);
        }
        assertEquals("X", owner.getFirst().getCode());
        try (PreparedQuery empty = row(null)) {
            join.loadSingle(owner, empty);
        }
        assertNull(owner.getFirst());
    }

    @Test
    void setJoinPropEntities_comparesArrayContentsAndNormalizesListKeysWithoutChangingThem() {
        final Owner owner = owner("X");
        final Item item = new Item();
        owner.setToken(new byte[] { 5, 7 });
        join("byToken").setJoinPropEntities(List.of(owner), Map.of(new byte[] { 5, 7 }, List.of(item)));
        assertSame(item, owner.getByToken().getFirst());

        final List<Object> key = List.of("X", new BigDecimal("1.000"));
        join("byPrice").setJoinPropEntities(List.of(owner), Map.of(key, List.of(item)));
        assertSame(item, owner.getByPrice().getFirst());
        assertEquals(new BigDecimal("1.000"), key.getLast());

        final Item replacement = new Item();
        final Object[] arrayKey = { "X", new BigDecimal("1.000") };
        join("byPrice").setJoinPropEntities(List.of(owner), Map.of(arrayKey, List.of(replacement)));
        assertSame(replacement, owner.getByPrice().getFirst());
        assertEquals(new BigDecimal("1.000"), arrayKey[1]);

        final Owner sbOwner = owner("X");
        sbOwner.setAlias(new StringBuilder("abc"));
        final Item sbItem = new Item();
        final Object[] sbKey = { new StringBuilder("abc"), new BigDecimal("1.00") };
        join("byAliasPrice").setJoinPropEntities(List.of(sbOwner), Map.of(sbKey, List.of(sbItem)));
        assertSame(sbItem, sbOwner.getByAliasPrice().getFirst());
        assertSame(StringBuilder.class, sbKey[0].getClass());
        assertEquals(new BigDecimal("1.00"), sbKey[1]);
    }

    @Test
    void compositeKeyCanNormalizeATypedArrayWithoutWritingStringsIntoIt() {
        final Owner owner = owner("X");
        owner.setAlias(new StringBuilder("abc"));
        owner.setTenant(new StringBuilder("X"));
        final Item item = new Item();
        final StringBuilder[] key = { new StringBuilder("abc"), new StringBuilder("X") };

        join("byAliasTenant").setJoinPropEntities(List.of(owner), Map.of(key, List.of(item)));

        assertSame(item, owner.getByAliasTenant().getFirst());
        assertEquals("abc", key[0].toString());
        assertEquals("X", key[1].toString());
    }

    @Test
    void setJoinPropEntities_mergesEqualMutableKeysAndSkipsMissingGroups() {
        final Owner first = owner("one");
        final Owner second = owner("two");
        final Owner missing = owner("three");
        first.setAlias(new StringBuilder("same"));
        second.setAlias(new StringBuilder("same"));
        missing.setAlias(new StringBuilder("missing"));
        final Item a = new Item();
        final Item b = new Item();
        a.setCode("A");
        b.setCode("B");
        final Map<Object, List<Object>> groups = new LinkedHashMap<>();
        groups.put(new StringBuilder("same"), List.of(a));
        groups.put(new StringBuilder("same"), List.of(b));
        groups.put(new StringBuilder("missing"), null);
        groups.put(null, List.of(a));

        final JoinInfo join = join("byAlias");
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

    private static JoinInfo join(final String property) {
        return new JoinInfo(Owner.class, "owner", property, true);
    }

    private static Owner owner(final String code) {
        final Owner owner = new Owner();
        owner.setCode(code);
        owner.setPrice(BigDecimal.ONE);
        owner.setRegion("west");
        return owner;
    }

    private static PreparedQuery row(final String code) throws SQLException {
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

    @Data
    public static class LinkOwner {
        private String code;
        @JoinedBy("code=JoinInfoOwnerMatchingTest$Membership.targetKey, JoinInfoOwnerMatchingTest$Membership.targetKey=code")
        private List<Link> linked;
        @JoinedBy("code=JoinInfoOwnerMatchingTest$Membership.parent.code, JoinInfoOwnerMatchingTest$Membership.targetKey=code")
        private List<Link> nestedLeft;
        @JoinedBy("code=JoinInfoOwnerMatchingTest$Membership.targetKey, JoinInfoOwnerMatchingTest$Membership.child.code=code")
        private List<Link> nestedRight;
        @JoinedBy("code=JoinInfoOwnerMatchingTest$Membership.targetKey, JoinInfoOwnerMatchingTest$Membership.number=code")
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
    public static class Owner {
        private String code;
        private BigDecimal price;
        private String region;
        private byte[] token;
        @JoinedBy("code")
        private List<Item> items;
        @JoinedBy("code")
        private Item first;
        @JoinedBy({ "code", "price" })
        private List<Item> byPrice;
        @JoinedBy({ "code", "region" })
        private List<Item> byRegion;
        @JoinedBy("token")
        private List<Item> byToken;
        private StringBuilder alias;
        @JoinedBy("alias")
        private List<Item> byAlias;
        @JoinedBy({ "alias", "price" })
        private List<Item> byAliasPrice;
        private StringBuilder tenant;
        @JoinedBy({ "alias", "tenant" })
        private List<Item> byAliasTenant;
    }

    @Data
    public static class Item {
        private StringBuilder alias;
        private StringBuilder tenant;
        private String code;
        private BigDecimal price;
        private String region;
        private byte[] token;
    }
}
