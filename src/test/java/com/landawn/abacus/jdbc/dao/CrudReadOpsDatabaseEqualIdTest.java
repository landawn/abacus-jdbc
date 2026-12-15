package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;

/**
 * {@code batchGet} queries the ids chunk by chunk. Two ids the database matches to one row ({@code "abc"} and {@code "ABC"} on
 * a case-insensitive id column) that fell into different chunks made each chunk's query return that row, so it was returned
 * twice; inside one chunk the {@code IN} list returns it once. A row whose id an earlier chunk returned is now skipped, when
 * the id properties are selected (the row can be told only by the id it was read with).
 */
@Tag("integration")
class CrudReadOpsDatabaseEqualIdTest extends TestBase {
    private Connection keeper;
    private JdbcDataSource ds;

    @BeforeEach
    void openDatabase() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:crud_read_ops_db_equal_id_" + UUID.randomUUID());
        keeper = ds.getConnection();

        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("CREATE TABLE dei_row(id VARCHAR_IGNORECASE(10) PRIMARY KEY, name VARCHAR(20))");
            stmt.execute("INSERT INTO dei_row(id, name) VALUES('abc', 'first'), ('def', 'second')");
        }
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("SHUTDOWN");
        } finally {
            keeper.close();
        }
    }

    @Table("dei_row")
    public static class DeiRow {
        @Id
        private String id;
        // A differently named backing field makes the merge use setName, so the test can observe its order.
        private String storedName;
        private transient Runnable onNameChange;

        public String getId() {
            return id;
        }

        public void setId(final String id) {
            this.id = id;
        }

        public String getName() {
            return storedName;
        }

        public void setName(final String name) {
            this.storedName = name;
            if (onNameChange != null) {
                onNameChange.run();
            }
        }
    }

    public interface DeiRowDao extends CrudDao<DeiRow, String, DeiRowDao> {
    }

    public interface UncheckedDeiRowDao extends UncheckedCrudDao<DeiRow, String, UncheckedDeiRowDao> {
    }

    public enum Code {
        abc, ABC {
            @Override
            public String toString() {
                return "alternate";
            }
        }
    }

    @Table("dei_row")
    public static class EnumRow {
        @Id
        public Code id;
        public String name;

        public EnumRow() {
        }

        EnumRow(final Code id, final String name) {
            this.id = id;
            this.name = name;
        }
    }

    public interface EnumRowDao extends CrudDao<EnumRow, Code, EnumRowDao> {
    }

    @Test
    void batchRefreshMatchesBothEnumNamesOnACaseInsensitiveColumn() throws SQLException {
        final EnumRowDao dao = JdbcUtil.createDao(EnumRowDao.class, ds);
        final EnumRow alias = new EnumRow(Code.ABC, "stale");
        final EnumRow exact = new EnumRow(Code.abc, "stale");

        assertEquals(2, dao.batchRefresh(List.of(alias, exact), List.of("name")));
        assertEquals("first", alias.name);
        assertEquals("first", exact.name);
        assertSame(Code.ABC, alias.id);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void batchUpsertUsesColumnCollationToResolveEnumNames(final boolean caseSensitive) throws SQLException {
        if (caseSensitive) {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("ALTER TABLE dei_row ALTER COLUMN id VARCHAR(10)");
            }
        }

        final EnumRowDao dao = JdbcUtil.createDao(EnumRowDao.class, ds);
        final List<EnumRow> rows = dao.batchUpsert(List.of(new EnumRow(Code.abc, "exact"), new EnumRow(Code.ABC, "alias")));

        assertEquals(caseSensitive ? "exact" : "alias", dao.get(Code.abc).orElseThrow().name);
        assertEquals("alias", dao.get(Code.ABC).orElseThrow().name);
        if (caseSensitive) {
            assertSame(Code.ABC, rows.getLast().id);
        } else {
            assertSame(rows.getFirst(), rows.getLast());
            assertSame(Code.abc, rows.getLast().id);
        }
    }

    public interface DirectLookupDao extends CrudDao<DeiRow, String, DirectLookupDao> {
        @Override
        default List<DeiRow> batchGet(final Collection<? extends String> ids, final Collection<String> columns, final int batchSize) throws SQLException {
            return list(columns, Filters.in("id", ids));
        }
    }

    private CrudDao<DeiRow, String, ?> dao(final boolean unchecked) {
        return unchecked ? JdbcUtil.createDao(UncheckedDeiRowDao.class, ds) : JdbcUtil.createDao(DeiRowDao.class, ds);
    }

    private static List<String> ids(final List<DeiRow> rows) {
        return rows.stream().map(DeiRow::getId).sorted().toList();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aRowThatIdsOfTwoChunksMatchIsReturnedOnce(final boolean unchecked) throws SQLException {
        final CrudReadOps<DeiRow, String, ?> dao = dao(unchecked);

        // The default selection, and an explicit one naming the id (also in another spelling).
        assertEquals(List.of("abc"), ids(dao.batchGet(List.of("abc", "ABC"), null, 1)));
        assertEquals(List.of("abc"), ids(dao.batchGet(List.of("ABC", "abc", "Abc"), List.of(), 1)));
        assertEquals(List.of("abc"), ids(dao.batchGet(List.of("abc", "ABC"), List.of("name", "id"), 1)));
        assertEquals(List.of("abc"), ids(dao.batchGet(List.of("abc", "ABC"), List.of("name", "ID"), 1)));
        assertEquals(List.of("abc", "def"), ids(dao.batchGet(List.of("ABC", "def", "abc", "DEF"), null, 1)));
        assertEquals(List.of("abc", "def"), ids(dao.batchGet(List.of("ABC", "def", "abc", "DEF"), null, 2)));

        // One chunk: the IN list returns the row once, as before.
        assertEquals(List.of("abc"), ids(dao.batchGet(List.of("abc", "ABC"))));

        // Rows of distinct ids, a missing id, and a null id are kept as they were.
        assertEquals(List.of("abc", "def"), ids(dao.batchGet(Arrays.asList("abc", "zzz", null, "def"), null, 1)));
    }

    // Without the id properties selected, a row can't be told by its id: it is returned once per chunk matching it (documented).
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void withoutTheIdSelectedTheRowIsReturnedOncePerChunk(final boolean unchecked) throws SQLException {
        final CrudReadOps<DeiRow, String, ?> dao = dao(unchecked);

        final List<DeiRow> rows = dao.batchGet(List.of("abc", "ABC"), List.of("name"), 1);

        assertEquals(List.of("first", "first"), rows.stream().map(DeiRow::getName).toList());
        assertEquals(1, dao.batchGet(List.of("abc", "ABC"), List.of("name"), 2).size());
    }

    @Table("scaled_amount")
    public static class Payment {
        @Id
        private BigDecimal id;
        private String name;

        public BigDecimal getId() {
            return id;
        }

        public void setId(final BigDecimal id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @Table("customer_amount")
    public static class CustomerPayment extends Payment {
        @Id
        private String customer;

        public String getCustomer() {
            return customer;
        }

        public void setCustomer(final String customer) {
            this.customer = customer;
        }
    }

    public record PaymentKey(BigDecimal id, String customer) {
    }

    public interface PaymentDao extends CrudDao<Payment, BigDecimal, PaymentDao> {
    }

    public interface CustomerPaymentDao extends CrudDao<CustomerPayment, PaymentKey, CustomerPaymentDao> {
    }

    public interface UncheckedCustomerPaymentDao extends UncheckedCrudDao<CustomerPayment, PaymentKey, UncheckedCustomerPaymentDao> {
    }

    private static DeiRow stale(final String id) {
        final DeiRow row = new DeiRow();
        row.setId(id);
        row.setName("stale");
        return row;
    }

    @ParameterizedTest
    @CsvSource({ "false, 1", "true, 1", "false, 20", "true, 20" })
    void refreshCountsEveryMatchingInputEvenWhenSpellingsDiffer(final boolean unchecked, final int batchSize) throws SQLException {
        final CrudReadOps<DeiRow, String, ?> dao = dao(unchecked);
        final List<DeiRow> rows = List.of(stale("ABC"), stale("abc"), stale("ABC"), stale("missing"), stale("DeF"));
        assertEquals(4, dao.batchRefresh(rows, List.of("name"), batchSize));
        assertEquals(List.of("first", "first", "first", "stale", "second"), rows.stream().map(DeiRow::getName).toList());
        assertEquals(List.of("ABC", "abc", "ABC", "missing", "DeF"), rows.stream().map(DeiRow::getId).toList());

        // Refreshing the ID itself adopts the stored spelling, just like refresh(entity).
        assertEquals(4, dao.batchRefresh(rows, batchSize));
        assertEquals(List.of("abc", "abc", "abc", "missing", "def"), rows.stream().map(DeiRow::getId).toList());
    }

    @ParameterizedTest
    @CsvSource({ "false, SWEDISH, Y, Ü", "true, SWEDISH, Y, Ü", "false, DANISH, aa, å", "true, DANISH, æ, ä", "true, NORWEGIAN, aa, å", "true, FINNISH, v, w",
            "false, LITHUANIAN, i, y", "false, FINNISH, y, ű", "true, DANISH, aa, Ǻ" })
    void twoExactMatchesMustNotHideADuplicateUnderTheColumnCollation(final boolean unchecked, final String collation, final String first, final String second)
            throws SQLException {
        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("DROP TABLE dei_row");
            stmt.execute("SET COLLATION " + collation + " STRENGTH PRIMARY");
            stmt.execute("CREATE TABLE dei_row(id VARCHAR(20), name VARCHAR(20))");
            stmt.execute("INSERT INTO dei_row VALUES('" + first + "', 'first'), ('" + second + "', 'second')");
        }

        final List<DeiRow> targets = List.of(stale(first), stale(second));
        assertThrows(DuplicateResultException.class, () -> dao(unchecked).batchRefresh(targets, List.of("name"), 10));
        assertEquals(List.of("stale", "stale"), targets.stream().map(DeiRow::getName).toList());
    }

    private void useSwedishTextIds() throws SQLException {
        // H2 chooses a collation before creating text columns. This test's database is private.
        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("DROP TABLE dei_row");
            stmt.execute("SET COLLATION SWEDISH STRENGTH PRIMARY");
            stmt.execute("CREATE TABLE dei_row(id VARCHAR(20) PRIMARY KEY, name VARCHAR(20))");
            stmt.execute("INSERT INTO dei_row VALUES('Y', 'stored'), ('Y1', 'first'), ('Y2', 'second'), ('def', 'other')");
        }
    }

    @ParameterizedTest
    @CsvSource({ "false, 1", "true, 1", "false, 10", "true, 10" })
    void exactHitDoesNotHideAnAliasOutsideTheTextHints(final boolean unchecked, final int batchSize) throws SQLException {
        useSwedishTextIds();
        final CrudReadOps<DeiRow, String, ?> dao = dao(unchecked);
        for (final boolean backwards : List.of(false, true)) {
            final List<DeiRow> rows = List.of(stale("Y"), stale("missing"), stale("\u00dc"), stale("absent"), stale("\u00dc"), stale("def"));
            final List<DeiRow> input = backwards ? rows.reversed() : rows;
            assertEquals(List.of("Y", "def"), ids(dao.batchGet(input.stream().map(DeiRow::getId).toList(), batchSize)));

            assertEquals(4, dao.batchRefresh(input, List.of("name"), batchSize));
            assertEquals(List.of("stored", "stale", "stored", "stale", "stored", "other"), rows.stream().map(DeiRow::getName).toList());
            assertEquals(List.of("Y", "missing", "\u00dc", "absent", "\u00dc", "def"), rows.stream().map(DeiRow::getId).toList());

            assertEquals(4, dao.batchRefresh(input, batchSize));
            assertEquals(List.of("Y", "missing", "Y", "absent", "Y", "def"), rows.stream().map(DeiRow::getId).toList());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void hiddenAliasesRespectEveryPartOfACompositeId(final boolean unchecked) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:swedish_composite_" + UUID.randomUUID());
        try (Connection connection = source.getConnection();
             Statement stmt = connection.createStatement()) {
            stmt.execute("SET COLLATION SWEDISH STRENGTH PRIMARY");
            stmt.execute("CREATE TABLE customer_amount(id DECIMAL(10,0), customer VARCHAR(8), name VARCHAR(20), PRIMARY KEY(id, customer))");
            stmt.execute("INSERT INTO customer_amount VALUES(1, 'Y', 'first'), (2, 'Y', 'second')");
            final CrudReadOps<CustomerPayment, PaymentKey, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedCustomerPaymentDao.class, source)
                    : JdbcUtil.createDao(CustomerPaymentDao.class, source);

            final List<CustomerPayment> rows = List.of(payment(1, "Y"), payment(1, "\u00dc"), payment(3, "\u00dc"), payment(2, "\u00dc"), payment(2, "Y"));
            assertEquals(4, dao.batchRefresh(rows, List.of("name"), 10));
            assertEquals(List.of("first", "first", "stale", "second", "second"), rows.stream().map(CustomerPayment::getName).toList());
            assertEquals(List.of("Y", "\u00dc", "\u00dc", "\u00dc", "Y"), rows.stream().map(CustomerPayment::getCustomer).toList());
        }
    }

    private static CustomerPayment payment(final int id, final String customer) {
        final CustomerPayment row = new CustomerPayment();
        row.setId(BigDecimal.valueOf(id));
        row.setCustomer(customer);
        row.setName("stale");
        return row;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aSingleUnrecognizedAliasDoesNotCauseOneQueryPerAbsentId(final boolean unchecked) throws SQLException {
        useSwedishTextIds();
        final CrudReadOps<DeiRow, String, ?> dao = dao(unchecked);
        try (Statement stmt = keeper.createStatement()) {
            final List<DeiRow> rows = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                rows.add(stale(i == 47 ? "\u00dc" : "missing" + i));
            }
            stmt.execute("SET QUERY_STATISTICS TRUE");
            assertEquals(1, dao.batchRefresh(rows, List.of("name"), 64));
            assertEquals("stored", rows.get(47).getName());
            assertEquals(63, rows.stream().filter(row -> "stale".equals(row.getName())).count());
            // The first query supplies the positive result for all 64 keys. Each of the six
            // splits can require two reads, regardless of where the single match occurs.
            assertTrue(refreshQueryCount(stmt) <= 13);
        }
    }

    private static long refreshQueryCount(final Statement stmt) throws SQLException {
        // H2's locale-sensitive UPPER can change the i in dei_row, which hides the queries we are counting.
        try (ResultSet stats = stmt.executeQuery("SELECT SUM(execution_count) FROM INFORMATION_SCHEMA.QUERY_STATISTICS "
                + "WHERE sql_statement ILIKE 'SELECT%DEI_ROW%' AND sql_statement NOT ILIKE '%INFORMATION_SCHEMA%'")) {
            assertTrue(stats.next());
            final long queries = stats.getLong(1);
            assertTrue(queries > 0);
            return queries;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void plainTextMissesUseOneAdditionalGroupLookup(final boolean unchecked) throws SQLException {
        final CrudReadOps<DeiRow, String, ?> dao = dao(unchecked);
        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("SET QUERY_STATISTICS TRUE");
            final List<DeiRow> rows = List.of(stale("abc"), stale("m1"), stale("m2"), stale("m3"), stale("m4"), stale("m5"));
            assertEquals(1, dao.batchRefresh(rows, List.of("name"), 10));
            assertEquals(List.of("first", "stale", "stale", "stale", "stale", "stale"), rows.stream().map(DeiRow::getName).toList());
            assertEquals(2L, refreshQueryCount(stmt));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void refreshCombinesMissesAcrossBatchesButSkipsBatchesWithNoRows(final boolean unchecked) throws SQLException {
        final CrudReadOps<DeiRow, String, ?> dao = dao(unchecked);
        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("SET QUERY_STATISTICS TRUE");
            final List<DeiRow> rows = List.of(stale("m1"), stale("m2"), stale("abc"), stale("m3"), stale("m4"), stale("def"), stale("abc"));
            assertEquals(3, dao.batchRefresh(rows, List.of("name"), 2));
            assertEquals(List.of("stale", "stale", "first", "stale", "stale", "second", "first"), rows.stream().map(DeiRow::getName).toList());
            // Three primary queries. The last two each leave one possible alias, checked together.
            assertEquals(4L, refreshQueryCount(stmt));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void combinedRefreshProbeCanFindAliasesFromBothBatches(final boolean unchecked) throws SQLException {
        useSwedishTextIds();
        final CrudReadOps<DeiRow, String, ?> dao = dao(unchecked);
        final List<DeiRow> rows = List.of(stale("\u00dc1"), stale("Y1"), stale("Y2"), stale("\u00dc2"), stale("\u00dc1"));
        final List<DeiRow> changed = new ArrayList<>();
        for (final DeiRow row : rows) {
            row.onNameChange = () -> changed.add(row);
        }
        assertEquals(5, dao.batchRefresh(rows, List.of("name"), 2));

        // The first ID resolves after the exact hits. It and its duplicate must still be merged first.
        assertEquals(List.of(rows.get(0), rows.get(4), rows.get(1), rows.get(2), rows.get(3)), changed);
        assertEquals(List.of("first", "first", "second", "second", "first"), rows.stream().map(DeiRow::getName).toList());
        assertEquals(List.of("\u00dc1", "Y1", "Y2", "\u00dc2", "\u00dc1"), rows.stream().map(DeiRow::getId).toList());
        assertEquals(5, dao.batchRefresh(rows, 2));
        assertEquals(List.of("Y1", "Y1", "Y2", "Y2", "Y1"), rows.stream().map(DeiRow::getId).toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void refreshChecksTheRemainingAliasEvenWhenTheLastBatchIsEmpty(final boolean unchecked) throws SQLException {
        useSwedishTextIds();

        final List<DeiRow> rows = List.of(stale("\u00dc"), stale("Y"), stale("missing"), stale("absent"));
        assertEquals(2, dao(unchecked).batchRefresh(rows, List.of("name"), 2));
        assertEquals(List.of("stored", "stored", "stale", "stale"), rows.stream().map(DeiRow::getName).toList());
        assertEquals("\u00dc", rows.getFirst().getId());
    }

    @Test
    void failureCheckingCombinedMissesLeavesEvenExactMatchesUntouched() throws SQLException {
        final DeiRowDao dao = Mockito.mock(DeiRowDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(DeiRow.class).when(dao).targetEntityClass();
        final DeiRow first = stale("abc");
        final DeiRow second = stale("def");
        first.setName("first");
        second.setName("second");
        // batchRefresh queries batches directly via list(selectPropNames, condition) to avoid composite-ID heap pollution through batchGet.
        final SQLException failure = new SQLException("verification failed");
        Mockito.doAnswer(invocation -> {
            final Condition cond = invocation.getArgument(1);
            final List<Object> params = cond.parameters().stream().map(p -> p instanceof final DaoUtil.TypedParameter t ? t.value() : p).toList();
            if (List.of("abc", "m1").equals(params)) {
                return List.of(first);
            } else if (List.of("m2", "def").equals(params)) {
                return List.of(second);
            } else if (List.of("m1", "m2").equals(params)) {
                throw failure;
            }
            throw new AssertionError("Unexpected refresh query parameters: " + params);
        }).when(dao).list(Mockito.anyCollection(), Mockito.any(Condition.class));

        final List<DeiRow> rows = List.of(stale("abc"), stale("m1"), stale("m2"), stale("def"));
        assertSame(failure, assertThrows(SQLException.class, () -> dao.batchRefresh(rows, List.of("name"), 2)));
        assertEquals(List.of("stale", "stale", "stale", "stale"), rows.stream().map(DeiRow::getName).toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void combiningIotaAndGreekIotaMatchWithoutAlsoMatchingThePlainId(final boolean unchecked) throws SQLException {
        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("INSERT INTO dei_row VALUES('a\u0345b', 'stored')");
        }

        final CrudDao<DeiRow, String, ?> dao = dao(unchecked);
        final DeiRow exact = stale("a\u0345b");
        final DeiRow alias = stale("a\u03b9b");
        final DeiRow plain = stale("ab");
        assertEquals(2, dao.batchRefresh(List.of(exact, alias, plain), List.of("name"), 10));
        assertEquals("stored", alias.getName());
        assertEquals("stale", plain.getName());

        for (final int batchSize : List.of(1, 10)) {
            alias.setName("updated" + batchSize);
            final List<DeiRow> saved = dao.batchUpsert(List.of(exact, alias), List.of("id"), batchSize);
            assertSame(saved.getFirst(), saved.getLast());
            assertEquals(alias.getName(), dao.getOrNull(exact.getId()).getName());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void refreshChecksAccentVariantsEvenWhenAnExactMatchIsPresent(final boolean unchecked) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:accent_refresh_" + UUID.randomUUID());

        try (Connection connection = source.getConnection();
             Statement stmt = connection.createStatement()) {
            stmt.execute("SET COLLATION ENGLISH STRENGTH PRIMARY");
            stmt.execute("CREATE TABLE dei_row(id VARCHAR(20) PRIMARY KEY, name VARCHAR(20))");
            stmt.execute("INSERT INTO dei_row VALUES('\u00e1bc', 'accent'), ('def', 'exact'), ('foo-bar', 'hyphen')");
            final CrudReadOps<DeiRow, String, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedDeiRowDao.class, source)
                    : JdbcUtil.createDao(DeiRowDao.class, source);

            final List<DeiRow> rows = List.of(stale("abc"), stale("\u00e1bc"), stale("a\u0301bc"), stale("missing"), stale("def"));
            assertEquals(4, dao.batchRefresh(rows, List.of("name"), 10));
            assertEquals(List.of("accent", "accent", "accent", "stale", "exact"), rows.stream().map(DeiRow::getName).toList());
            assertEquals("abc", rows.getFirst().getId());

            // An exact hit must not hide a second ID that this collation treats as the same row.
            final DeiRow variant = stale("foobar");
            assertTrue(dao.refresh(variant, List.of("name")));
            variant.setName("stale");
            assertEquals(2, dao.batchRefresh(List.of(variant, stale("def"), stale("absent")), List.of("name"), 10));
            assertEquals("hyphen", variant.getName());

            final List<DeiRow> aliases = List.of(stale("foo-bar"), stale("foobar"), stale("foo bar"), stale("foo-bar"), stale("foo-bar"));
            assertEquals(5, dao.batchRefresh(aliases, List.of("name"), 10));
            assertEquals(java.util.Collections.nCopies(5, "hyphen"), aliases.stream().map(DeiRow::getName).toList());

            stmt.execute("INSERT INTO dei_row VALUES('c\u0153ur', 'heart'), ('\u00deing', 'thing')");
            final List<DeiRow> expanded = List.of(stale("c\u0153ur"), stale("coeur"), stale("\u00deing"), stale("Thing"), stale("de\tf"), stale("def"));
            assertEquals(6, dao.batchRefresh(expanded, List.of("name"), 10));
            assertEquals(List.of("heart", "heart", "thing", "thing", "exact", "exact"), expanded.stream().map(DeiRow::getName).toList());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 20 })
    void refreshHandlesDifferentDecimalScalesAndCompositeRecordIds(final int batchSize) throws SQLException {
        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("CREATE TABLE scaled_amount(id DECIMAL(10,3) PRIMARY KEY, name VARCHAR(20))");
            stmt.execute("INSERT INTO scaled_amount VALUES(1.500, 'fee'), (2.000, 'tax')");
            stmt.execute("CREATE TABLE customer_amount(id DECIMAL(10,3), customer CHAR(6), name VARCHAR(20), PRIMARY KEY(id, customer))");
            stmt.execute("INSERT INTO customer_amount VALUES(1.500, 'abc', 'fee'), (1.500, 'def', 'tax')");
        }

        final PaymentDao payments = JdbcUtil.createDao(PaymentDao.class, ds);
        final Payment fee = new Payment();
        fee.setId(new BigDecimal("1.5"));
        final Payment tax = new Payment();
        tax.setId(new BigDecimal("2"));
        assertTrue(payments.refresh(fee, List.of("name")));
        fee.setName("old");
        assertEquals(2, payments.batchRefresh(List.of(tax, fee), List.of("name"), batchSize));
        assertEquals(new BigDecimal("1.5"), fee.getId());
        assertEquals("fee", fee.getName());
        assertEquals("tax", tax.getName());

        final CustomerPaymentDao customers = JdbcUtil.createDao(CustomerPaymentDao.class, ds);
        final CustomerPayment first = new CustomerPayment();
        first.setId(new BigDecimal("1.5"));
        first.setCustomer("abc");
        final CustomerPayment second = new CustomerPayment();
        second.setId(new BigDecimal("1.50"));
        second.setCustomer("def");
        assertEquals(2, customers.batchRefresh(List.of(first, second), List.of("name"), batchSize));
        assertEquals("fee", first.getName());
        assertEquals("tax", second.getName());
        assertEquals("def", second.getCustomer());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aSimilarSpellingDoesNotRefreshTheWrongCaseSensitiveId(final boolean unchecked) throws SQLException {
        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("ALTER TABLE dei_row ALTER COLUMN id VARCHAR(10)");
            stmt.execute("INSERT INTO dei_row VALUES('Abc', 'another')");
        }
        final List<DeiRow> rows = List.of(stale("ABC"), stale("abc"), stale("Abc"), stale("a-bc"), stale("a bc"));
        assertEquals(2, dao(unchecked).batchRefresh(rows, List.of("name"), 20));
        assertEquals(List.of("stale", "first", "another", "stale", "stale"), rows.stream().map(DeiRow::getName).toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void duplicateSpellingsAreRejectedBeforeAnyRefresh(final boolean unchecked) throws SQLException {
        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("ALTER TABLE dei_row DROP PRIMARY KEY");
            stmt.execute("INSERT INTO dei_row VALUES('Abc', 'ambiguous')");
        }
        final List<DeiRow> rows = List.of(stale("def"), stale("abc"), stale("missing"));
        assertThrows(DuplicateResultException.class, () -> dao(unchecked).batchRefresh(rows, List.of("name"), 20));
        assertEquals(List.of("stale", "stale", "stale"), rows.stream().map(DeiRow::getName).toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void refreshChecksForAmbiguousResultsWhenBatchGetIsOverridden(final boolean singleId) throws SQLException {
        try (Statement statement = keeper.createStatement()) {
            statement.execute("ALTER TABLE dei_row DROP PRIMARY KEY");
            statement.execute("INSERT INTO dei_row VALUES('Abc', 'ambiguous')");
        }
        // This override returns every row, including duplicates from a verification query for a single ID.
        final DirectLookupDao dao = JdbcUtil.createDao(DirectLookupDao.class, ds);
        final List<DeiRow> rows = singleId ? List.of(stale("abc")) : List.of(stale("abc"), stale("ABC"));
        assertThrows(DuplicateResultException.class, () -> dao.batchRefresh(rows, List.of("name"), 10));
        assertTrue(rows.stream().allMatch(row -> "stale".equals(row.getName())));
    }

    // count(ids) counts such a row once per query batch: both ids in one batch count it once.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void countOfIdsInOneBatchCountsTheRowOnce(final boolean unchecked) throws SQLException {
        assertEquals(1, dao(unchecked).count(List.of("abc", "ABC")));
    }
}
