package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JsonXmlCreator;
import com.landawn.abacus.annotation.JsonXmlValue;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.util.EnumType;

/**
 * Enum keys stored by name can meet a case-insensitive column, so batch refresh and batch upsert confirm
 * unmatched keys with an extra query. An enum stored by ordinal or code binds a distinct integer for each
 * constant, so the database cannot match two constants to one row and that extra query is skipped.
 */
@Tag("integration")
class EnumKeyBindingAliasCheckTest extends TestBase {
    private Connection keeper;
    private JdbcDataSource ds;

    public enum Level {
        LOW, MEDIUM, HIGH
    }

    public enum Coded {
        RED(10), GREEN(20);

        private final int code;

        Coded(final int code) {
            this.code = code;
        }

        public int code() {
            return code;
        }
    }

    // The JSON value takes precedence over the ordinal representation and binds text.
    public enum Labeled {
        ONE("one"), TWO("two");

        private final String label;

        Labeled(final String label) {
            this.label = label;
        }

        @JsonXmlValue
        public String label() {
            return label;
        }

        @JsonXmlCreator
        public static Labeled of(final String label) {
            for (final Labeled value : values()) {
                if (value.label.equals(label)) {
                    return value;
                }
            }
            throw new IllegalArgumentException(label);
        }
    }

    // Counts how often the binding reads the JSON value. Used by one test only, so no other test fills its cache entry.
    public enum CountedLabel {
        FIRST, SECOND;

        static final AtomicInteger READS = new AtomicInteger();

        @JsonXmlValue
        public int number() {
            READS.incrementAndGet();
            return ordinal() + 100;
        }

        @JsonXmlCreator
        public static CountedLabel of(final int number) {
            return values()[number - 100];
        }
    }

    public static class Counted {
        @Type(enumerated = EnumType.ORDINAL)
        public CountedLabel label;
    }

    public static class Bindings {
        public Level byName;
        @Type(enumerated = EnumType.ORDINAL)
        public Level byOrdinal;
        @Type(enumerated = EnumType.CODE)
        public Coded byCode;
        @Type(enumerated = EnumType.ORDINAL)
        public Labeled byJsonValue;
        public Long number;
        public String text;
    }

    @Table("ek_ordinal")
    public static class OrdinalRow {
        @Id
        @Type(enumerated = EnumType.ORDINAL)
        public Level id;
        public String name;

        public OrdinalRow() {
        }

        OrdinalRow(final Level id, final String name) {
            this.id = id;
            this.name = name;
        }
    }

    @Table("ek_named")
    public static class NamedRow {
        @Id
        public Level id;
        public String name;

        public NamedRow() {
        }

        NamedRow(final Level id, final String name) {
            this.id = id;
            this.name = name;
        }
    }

    public interface OrdinalRowDao extends CrudDao<OrdinalRow, Level, OrdinalRowDao> {
    }

    public interface NamedRowDao extends CrudDao<NamedRow, Level, NamedRowDao> {
    }

    @BeforeEach
    void openDatabase() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:enum_key_binding_alias_check_" + UUID.randomUUID());
        keeper = ds.getConnection();

        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("CREATE TABLE ek_ordinal(id INT PRIMARY KEY, name VARCHAR(20))");
            stmt.execute("INSERT INTO ek_ordinal VALUES(0, 'low')");
            stmt.execute("CREATE TABLE ek_named(id VARCHAR(10) PRIMARY KEY, name VARCHAR(20))");
            stmt.execute("INSERT INTO ek_named VALUES('LOW', 'low')");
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

    private static PropInfo prop(final String name) {
        return ParserUtil.getBeanInfo(Bindings.class).getPropInfo(name);
    }

    @Test
    void onlyEnumsBoundAsDistinctIntegersAreExactKeys() {
        assertTrue(DaoUtil.mayHaveKeyAliasesFor(prop("byName")));
        assertTrue(DaoUtil.mayMatchOutsideHintFor(prop("byName")));
        assertFalse(DaoUtil.mayHaveKeyAliasesFor(prop("byOrdinal")));
        assertFalse(DaoUtil.mayMatchOutsideHintFor(prop("byOrdinal")));
        assertFalse(DaoUtil.mayHaveKeyAliasesFor(prop("byCode")));
        assertFalse(DaoUtil.mayMatchOutsideHintFor(prop("byCode")));
        assertTrue(DaoUtil.mayHaveKeyAliasesFor(prop("byJsonValue")));
        assertTrue(DaoUtil.mayMatchOutsideHintFor(prop("byJsonValue")));

        // Other types keep the rule of their declared class.
        assertFalse(DaoUtil.mayHaveKeyAliasesFor(prop("number")));
        assertFalse(DaoUtil.mayMatchOutsideHintFor(prop("number")));
        assertTrue(DaoUtil.mayHaveKeyAliasesFor(prop("text")));
        assertTrue(DaoUtil.mayMatchOutsideHintFor(prop("text")));
        assertTrue(DaoUtil.mayHaveKeyAliasesFor(null));
        assertTrue(DaoUtil.mayMatchOutsideHintFor(null));

        // The declared class alone cannot tell the bindings apart.
        assertTrue(DaoUtil.mayHaveKeyAliases(Level.class));
    }

    @Test
    void theBindingIsProbedOncePerEnumClassAndRepresentation() {
        final PropInfo label = ParserUtil.getBeanInfo(Counted.class).getPropInfo("label");
        final int before = CountedLabel.READS.get();

        // The JSON value accessor binds distinct integers, so the key is exact.
        assertFalse(DaoUtil.mayHaveKeyAliasesFor(label));
        final int probed = CountedLabel.READS.get();
        assertEquals(CountedLabel.values().length, probed - before);

        assertFalse(DaoUtil.mayHaveKeyAliasesFor(label));
        assertFalse(DaoUtil.mayMatchOutsideHintFor(label));
        assertEquals(probed, CountedLabel.READS.get());
    }

    @Test
    void batchRefreshSkipsTheMissVerificationForOrdinalKeys() throws SQLException {
        final OrdinalRowDao dao = JdbcUtil.createDao(OrdinalRowDao.class, ds);
        final List<OrdinalRow> rows = List.of(new OrdinalRow(Level.LOW, "stale"), new OrdinalRow(Level.MEDIUM, "stale"), new OrdinalRow(Level.HIGH, "stale"));

        startCounting();
        assertEquals(1, dao.batchRefresh(rows, List.of("name"), 10));
        assertEquals(List.of("low", "stale", "stale"), rows.stream().map(row -> row.name).toList());
        assertEquals(1L, selectCount("EK_ORDINAL"));
    }

    @Test
    void batchRefreshStillVerifiesMissesForNameBoundKeys() throws SQLException {
        final NamedRowDao dao = JdbcUtil.createDao(NamedRowDao.class, ds);
        final List<NamedRow> rows = List.of(new NamedRow(Level.LOW, "stale"), new NamedRow(Level.MEDIUM, "stale"), new NamedRow(Level.HIGH, "stale"));

        startCounting();
        assertEquals(1, dao.batchRefresh(rows, List.of("name"), 10));
        assertEquals(List.of("low", "stale", "stale"), rows.stream().map(row -> row.name).toList());
        // The misses are checked together in one more query: a case-insensitive column could match them.
        assertEquals(2L, selectCount("EK_NAMED"));
    }

    @Test
    void batchUpsertSkipsTheInsertExistenceCheckForOrdinalKeys() throws SQLException {
        final OrdinalRowDao dao = JdbcUtil.createDao(OrdinalRowDao.class, ds);

        startCounting();
        dao.batchUpsert(List.of(new OrdinalRow(Level.LOW, "updated"), new OrdinalRow(Level.MEDIUM, "new"), new OrdinalRow(Level.HIGH, "new")));
        assertEquals(1L, selectCount("EK_ORDINAL"));

        assertEquals("updated", dao.get(Level.LOW).orElseThrow().name);
        assertEquals("new", dao.get(Level.MEDIUM).orElseThrow().name);
        assertEquals("new", dao.get(Level.HIGH).orElseThrow().name);
    }

    @Test
    void batchUpsertStillChecksInsertsForNameBoundKeys() throws SQLException {
        final NamedRowDao dao = JdbcUtil.createDao(NamedRowDao.class, ds);

        startCounting();
        dao.batchUpsert(List.of(new NamedRow(Level.LOW, "updated"), new NamedRow(Level.MEDIUM, "new"), new NamedRow(Level.HIGH, "new")));
        assertEquals(2L, selectCount("EK_NAMED"));

        assertEquals("updated", dao.get(Level.LOW).orElseThrow().name);
        assertEquals("new", dao.get(Level.MEDIUM).orElseThrow().name);
        assertEquals("new", dao.get(Level.HIGH).orElseThrow().name);
    }

    private void startCounting() throws SQLException {
        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("SET QUERY_STATISTICS TRUE");
        }
    }

    private long selectCount(final String table) throws SQLException {
        try (Statement stmt = keeper.createStatement();
             ResultSet stats = stmt
                     .executeQuery("SELECT COALESCE(SUM(execution_count), 0) FROM INFORMATION_SCHEMA.QUERY_STATISTICS WHERE sql_statement ILIKE 'SELECT%"
                             + table + "%' AND sql_statement NOT ILIKE '%INFORMATION_SCHEMA%'")) {
            assertTrue(stats.next());
            return stats.getLong(1);
        }
    }
}
