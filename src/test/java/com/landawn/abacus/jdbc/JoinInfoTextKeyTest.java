package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudJoinEntityHelper;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Criteria;

import lombok.Data;

@Tag("integration")
class JoinInfoTextKeyTest extends TestBase {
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
        JdbcUtil.createDao(ItemDao.class, ds);
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        connection.close();
    }

    private long itemQueryCount() throws SQLException {
        return itemQueryCount(connection);
    }

    private static long itemQueryCount(final Connection connection) throws SQLException {
        // UPPER uses the JVM locale in H2 and can turn the i in text_item into a dotted capital I.
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT SUM(execution_count) FROM INFORMATION_SCHEMA.QUERY_STATISTICS "
                     + "WHERE sql_statement ILIKE 'SELECT%TEXT_ITEM%' AND sql_statement NOT ILIKE '%INFORMATION_SCHEMA%'")) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void rechecksOnlyDistinctMismatchedKeysWithTheOriginalProjection(final boolean unchecked) throws SQLException {
        final CrudJoinEntityHelper<Owner, Long, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedOwnerDao.class, ds) : JdbcUtil.createDao(OwnerDao.class, ds);
        final Owner exact = owner("DEF");
        final Owner missing = owner("missing");
        final Owner lower = owner("abc");
        dao.loadJoinEntities(List.of(exact, missing, lower), "items", List.of("id"));
        assertEquals(2, itemQueryCount(), "the missing spelling could match an exact group under the column's collation");
        assertTrue(missing.getItems().isEmpty());
        assertEquals(11L, lower.getItems().get(0).getId());

        final Owner upper = owner("ABC");
        final Owner duplicate = owner("ABC");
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
            JdbcUtil.createDao(ItemDao.class, swedish);
            final CrudJoinEntityHelper<Owner, Long, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedOwnerDao.class, swedish)
                    : JdbcUtil.createDao(OwnerDao.class, swedish);
            final Owner exact = owner("Y");
            final Owner alias = owner("\u00dc");
            final Owner duplicate = owner("\u00dc");
            final List<Owner> owners = new ArrayList<>();
            owners.add(exact);
            for (int i = 0; i < 63; i++) {
                owners.add(owner("missing" + i));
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

            final List<Owner> pair = List.of(exact, alias);
            dao.loadJoinEntities(pair, "linkedItems", List.of("id"));
            assertEquals(List.of(11L), alias.getLinkedItems().stream().map(Item::getId).toList());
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
            for (final Owner owner : pair) {
                assertEquals(List.of(11L, 12L), owner.getItems().stream().map(Item::getId).sorted().toList());
                assertEquals(List.of(11L, 12L), owner.getByAmount().stream().map(Item::getId).sorted().toList());
                assertEquals(List.of(11L, 12L), owner.getLinkedItems().stream().map(Item::getId).sorted().toList());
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
            JdbcUtil.createDao(ItemDao.class, source);
            final OwnerDao dao = JdbcUtil.createDao(OwnerDao.class, source);
            final List<Owner> pair = List.of(owner(first), owner(second));
            pair.forEach(owner -> owner.setAmount(new BigDecimal("1.5")));
            dao.loadJoinEntities(pair, "items", List.of("id"));
            dao.loadJoinEntities(pair, "byAmount", List.of("id"));
            dao.loadJoinEntities(pair, "linkedItems", List.of("id"));
            for (final Owner owner : pair) {
                final List<Long> expected = equivalent ? List.of(11L, 22L) : List.of(owner == pair.getFirst() ? 11L : 22L);
                assertEquals(expected, owner.getItems().stream().map(Item::getId).sorted().toList());
                assertEquals(expected, owner.getByAmount().stream().map(Item::getId).sorted().toList());
                assertEquals(expected, owner.getLinkedItems().stream().map(Item::getId).sorted().toList());
            }
        }
    }

    @Test
    void distinctAsciiPrefixesStayInOneBatchAndTheColumnDecidesWhichVariantsMatch() throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO text_item(id, exact_code) VALUES(31, 'unit'), (32, 'ynit'), (33, '\u00dcnit')");
        }
        final OwnerDao dao = JdbcUtil.createDao(OwnerDao.class, ds);
        final Owner first = owner("unit");
        final Owner second = owner("ynit");
        final Owner third = owner("\u00dcnit");
        dao.loadJoinEntities(List.of(first, second), "exactItems", List.of("id"));
        assertEquals(1, itemQueryCount(), "ordinary ASCII U and Y must not trigger single-owner lookups");

        dao.loadJoinEntities(List.of(first, second, third), "exactItems", List.of("id"));
        assertEquals(List.of(31L), first.getExactItems().stream().map(Item::getId).toList());
        assertEquals(List.of(32L), second.getExactItems().stream().map(Item::getId).toList());
        assertEquals(List.of(33L), third.getExactItems().stream().map(Item::getId).toList());
    }

    @Test
    void distinctSpellingsAreMatchedAccordingToEachColumnsCollation() throws SQLException {
        final OwnerDao dao = JdbcUtil.createDao(OwnerDao.class, ds);
        final Owner upper = owner("ABC");
        final Owner lower = owner("abc");
        final List<Owner> owners = List.of(upper, lower);

        dao.loadJoinEntities(owners, "items");
        assertEquals(11L, lower.getItems().get(0).getId());
        assertEquals(lower.getItems(), upper.getItems());
        dao.loadJoinEntities(owners, "exactItems");
        assertEquals(11L, lower.getExactItems().get(0).getId());
        assertTrue(upper.getExactItems().isEmpty());
        upper.getExactItems().add(new Item());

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
        final OwnerDao dao = JdbcUtil.createDao(OwnerDao.class, ds);
        final Owner upper = owner("ABC");
        final Owner lower = owner("abc");
        final Owner other = owner("DEF");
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
        final OwnerDao dao = JdbcUtil.createDao(OwnerDao.class, ds);
        final Owner lower = owner("abc");
        final Owner other = owner("DEF");
        dao.loadJoinEntities(lower, "linkedItems", List.of("id"));
        final List<Item> single = lower.getLinkedItems();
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

        final Owner upper = owner("ABC");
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
        final CrudJoinEntityHelper<Owner, Long, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedOwnerDao.class, ds) : JdbcUtil.createDao(OwnerDao.class, ds);
        final Owner first = owner("abc");
        first.setId(1L);
        final Owner second = owner("DEF");
        second.setId(2L);
        final List<Owner> owners = List.of(first, second);

        dao.loadJoinEntities(first, "viaCode", List.of("ownerCode"));
        final List<Item> single = first.getViaCode();
        assertEquals(2, single.size());
        assertEquals(single.getFirst(), single.getLast(), "both distinct items have the same projection");
        dao.loadJoinEntities(owners, "viaCode", List.of("ownerCode"));
        assertEquals(single, first.getViaCode());
        assertEquals(1, second.getViaCode().size());

        dao.loadJoinEntities(owners, "viaPaddedCode");
        assertEquals(List.of(11L, 12L), first.getViaPaddedCode().stream().map(Item::getId).sorted().toList());
        assertEquals(22L, second.getViaPaddedCode().getFirst().getId());

        // Case-sensitive targets still distinguish the links to 'abc' and 'ABC'.
        dao.loadJoinEntities(owners, "viaExactCode", List.of("id"));
        assertEquals(List.of(11L, 12L), first.getViaExactCode().stream().map(Item::getId).sorted().toList());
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
        final JoinInfo join = new JoinInfo(Owner.class, "text_owner", property, false);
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
        final EnumOwnerDao dao = JdbcUtil.createDao(EnumOwnerDao.class, ds);
        final EnumOwner upper = new EnumOwner();
        upper.setCode(TextCode.ABC);
        final EnumOwner lower = new EnumOwner();
        lower.setCode(TextCode.abc);
        final EnumOwner absent = new EnumOwner();
        absent.setCode(TextCode.XYZ);

        dao.loadJoinEntities(upper, "items");
        final List<EnumItem> single = upper.getItems();
        assertEquals(1, single.size());
        dao.loadJoinEntities(List.of(upper, absent), "items");
        assertEquals(single, upper.getItems());
        assertTrue(absent.getItems().isEmpty());

        try (Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO text_enum VALUES ('ABC')");
        }
        dao.loadJoinEntities(upper, "items");
        final List<EnumItem> both = upper.getItems();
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
        final OwnerDao dao = JdbcUtil.createDao(OwnerDao.class, ds);
        final Owner first = owner("first");
        first.setId(1L);
        final Owner second = owner("second");
        second.setId(2L);

        dao.loadJoinEntities(first, "viaEnum");
        final List<EnumItem> single = first.getViaEnum();
        assertEquals(1, single.size());
        assertEquals(TextCode.ABC, single.getFirst().getCode());
        dao.loadJoinEntities(List.of(first, second), "viaEnum");
        assertEquals(single, first.getViaEnum());
        assertEquals(single, second.getViaEnum());
    }

    @Test
    void columnSpellingsAreQualifiedEvenWhenTheJunctionUsesTheSameName() throws SQLException {
        final OwnerDao dao = JdbcUtil.createDao(OwnerDao.class, ds);
        final Owner first = owner("abc");
        final Owner second = owner("DEF");
        final List<Owner> owners = List.of(first, second);
        final JoinInfo join = new JoinInfo(Owner.class, "text_owner", "linkedByCode", false);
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
        final ItemDao dao = JdbcUtil.createDao(ItemDao.class, ds);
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

        final ItemDao dao = JdbcUtil.createDao(ItemDao.class, ds, JdbcUtil.DaoCreationOptions.builder().targetTableName(table).build());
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
        final ItemDao dao = JdbcUtil.createDao(ItemDao.class, ds);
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
        final OwnerDao dao = JdbcUtil.createDao(OwnerDao.class, ds);
        final Owner first = owner("abc");
        final Owner second = owner("DEF");
        first.setAmount(new BigDecimal("1.500"));
        second.setAmount(new BigDecimal("2.000"));
        final List<String> selection = List.of("id", spelling);

        for (final String property : List.of("items", "byAmount")) {
            final JoinInfo join = new JoinInfo(Owner.class, "text_owner", property, false);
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
        final OwnerDao dao = JdbcUtil.createDao(OwnerDao.class, ds);
        final JoinInfo join = new JoinInfo(Owner.class, "text_owner", "linkedByCode", false);
        for (final List<String> selection : List.of(List.of("id", spelling, "amount AS amount"), List.of("id", spelling, "ownerCode"))) {
            final Owner first = owner("abc");
            final Owner second = owner("DEF");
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
            JdbcUtil.createDao(ItemDao.class, accentInsensitive);
            final OwnerDao dao = JdbcUtil.createDao(OwnerDao.class, accentInsensitive);
            final Owner plain = owner("abc");
            final Owner exact = owner("DEF");
            final Owner accented = owner("\u00e1bc");
            final Owner absent = owner("other");

            dao.loadJoinEntities(List.of(plain, accented, exact, absent), "items", List.of("id"));
            assertEquals(11L, accented.getItems().get(0).getId());

            assertEquals(11L, plain.getItems().get(0).getId());
            assertEquals("\u00e1bc", plain.getItems().get(0).getOwnerCode());
            assertEquals(22L, exact.getItems().get(0).getId());
            assertTrue(absent.getItems().isEmpty());

            statement.execute("INSERT INTO text_item VALUES (33, 'foo-bar')");
            final List<Owner> aliases = List.of(owner("foo-bar"), owner("foobar"), owner("foo bar"), owner("foobar"), owner("foo\u2212bar"),
                    owner("foo\u0345bar"));
            dao.loadJoinEntities(aliases, "items", List.of("id"));
            for (final Owner alias : aliases) {
                assertEquals(List.of(33L), alias.getItems().stream().map(Item::getId).toList());
            }
        }
    }

    @Test
    void failedGroupedProbeLeavesExactMatchesUntouched() throws SQLException {
        final JoinInfo join = new JoinInfo(Owner.class, "text_owner", "items", false);
        final Owner exact = owner("DEF");
        final Owner first = owner("missing");
        final Owner second = owner("absent");
        final List<Item> before = List.of(new Item());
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
        final JoinInfo join = new JoinInfo(Owner.class, "text_owner", "items", false);
        final Owner exact = owner("DEF");
        final Owner upper = owner("ABC");
        final List<Item> before = List.of(new Item());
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
        final JoinInfo join = new JoinInfo(Owner.class, "text_owner", "items", false);
        final Owner exact = owner("DEF");
        final Owner other = owner(grouped ? "missing" : "ABC");
        final List<Owner> owners = grouped ? List.of(exact, other, owner("absent")) : List.of(exact, other);
        final IllegalStateException failure = new IllegalStateException("verification");
        final PreparedQuery verification = mock(PreparedQuery.class);
        doThrow(failure).when(verification).close();
        if (grouped) {
            when(verification.exists()).thenThrow(failure);
        } else {
            when(verification.list(Item.class)).thenThrow(failure);
        }

        final String sql = grouped ? "SELECT * FROM text_item WHERE owner_code = 'DEF'" : "SELECT * FROM text_item";
        try (PreparedQuery query = JdbcUtil.prepareQuery(ds, sql)) {
            assertSame(failure, assertThrows(IllegalStateException.class, () -> join.loadBatch(owners, query, ignored -> verification)));
        }
        verify(verification).close();
        owners.forEach(owner -> assertNull(owner.getItems()));
    }

    private static Owner owner(final String code) {
        final Owner owner = new Owner();
        owner.setCode(code);
        return owner;
    }

    public interface OwnerDao extends CrudDao<Owner, Long, OwnerDao>, CrudJoinEntityHelper<Owner, Long, OwnerDao> {
    }

    public interface UncheckedOwnerDao extends UncheckedCrudDao<Owner, Long, UncheckedOwnerDao>, UncheckedCrudJoinEntityHelper<Owner, Long, UncheckedOwnerDao> {
    }

    public interface ItemDao extends CrudDao<Item, Long, ItemDao> {
    }

    @Data
    @Table("text_owner")
    public static class Owner {
        @Id
        private Long id;
        private String code;
        private BigDecimal amount;
        @JoinedBy("code=ownerCode")
        private List<Item> items;
        @JoinedBy("code=exactCode")
        private List<Item> exactItems;
        @JoinedBy("code=paddedCode")
        private List<Item> paddedItems;
        @JoinedBy({ "code=ownerCode", "amount" })
        private List<Item> byAmount;
        @JoinedBy("code=ownerCode")
        private Map<String, Item> byCode;
        @JoinedBy("code=ownerCode")
        private Item firstItem;
        @JoinedBy("code=exactCode")
        private Item exactItem;
        @JoinedBy("code=TextOwnerLink.ownerCode, TextOwnerLink.itemId=id")
        private List<Item> linkedItems;
        @JoinedBy("code=TextOwnerLink.ownerCode, TextOwnerLink.ownerCode=ownerCode")
        private List<Item> linkedByCode;
        @JoinedBy("id=TextCodeLink.ownerId, TextCodeLink.ownerCode=ownerCode")
        private List<Item> viaCode;
        @JoinedBy("id=TextCodeLink.ownerId, TextCodeLink.ownerCode=paddedCode")
        private List<Item> viaPaddedCode;
        @JoinedBy("id=TextCodeLink.ownerId, TextCodeLink.ownerCode=exactCode")
        private List<Item> viaExactCode;
        @JoinedBy("id=TextCodeLink.ownerId, TextCodeLink.letter=letter")
        private List<Letter> viaLetter;
        @JoinedBy("id=TextCodeLink.ownerId, TextCodeLink.letter=boxedLetter")
        private List<Letter> viaBoxedLetter;
        @JoinedBy("id=TextCodeLink.ownerId, TextCodeLink.enumCode=code")
        private List<EnumItem> viaEnum;
    }

    public interface EnumOwnerDao extends CrudDao<EnumOwner, Long, EnumOwnerDao>, CrudJoinEntityHelper<EnumOwner, Long, EnumOwnerDao> {
    }

    @Data
    @Table("enum_owner")
    public static class EnumOwner {
        @Id
        private Long id;
        private TextCode code;
        @JoinedBy("code=code")
        private List<EnumItem> items;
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
    public static class EnumItem {
        @Id
        private TextCode code;
    }

    @Data
    @Table(value = "text_item", alias = "join_links") // Exercise an alias that would collide with the derived table.
    public static class Item {
        @Id
        private Long id;
        private String ownerCode;
        private String exactCode;
        private String paddedCode;
        private BigDecimal amount;
    }

    @Data
    @Table("text_letter")
    public static class Letter {
        @Id
        private Long id;
        private char letter;
        private Character boxedLetter;
    }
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
    private JoinInfoTextKeyTest.TextCode enumCode;
}
