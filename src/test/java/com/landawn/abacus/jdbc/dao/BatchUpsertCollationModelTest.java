package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.JdbcUtil;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Compares {@code batchUpsert} with the database's own equality. The batch lookup pairs rows with inputs by their Java
 * keys, while a case-insensitive or blank-padded column returns a row under another spelling than the one asked for, to
 * several inputs at once, or in several lookup batches. A single-row lookup made before the call says which stored row,
 * if any, each input selects, whatever the column's comparison rules are.
 */
public class BatchUpsertCollationModelTest extends TestBase {
    // Spellings a case-insensitive or a blank-padded column equates, others that only look alike, and SQL NULL.
    private static final String[] CODES = { "a", "A", "á", "b", "B", "b ", "c", "C", null, "ab", "AB", "d", "D", "ä", "ae", "y", "ü", "i", "I", "ı", "ß", "ss",
            "SS", "1", "w", "v", " a", "e", "E", "" };

    @ParameterizedTest
    @CsvSource({ "VARCHAR_IGNORECASE(20), false, 11", "VARCHAR_IGNORECASE(20), true, 12", "CHAR(4), false, 13", "CHAR(4), true, 14", "VARCHAR(20), true, 15" })
    void batchUpsert_randomRowsAndInputs_updatesTheRowEachSingleLookupSelectsAndInsertsTheRest(final String columnType, final boolean composite,
            final long seed) throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:batch_upsert_model_" + UUID.randomUUID());
        final Random random = new Random(seed);
        final List<String> matchPropNames = composite ? List.of("code", "sub") : List.of("code");

        try (Connection keeper = ds.getConnection();
             Statement stmt = keeper.createStatement()) {
            stmt.execute("CREATE TABLE model_item(id BIGINT AUTO_INCREMENT PRIMARY KEY, code " + columnType + ", sub " + columnType + ", label VARCHAR(50))");
            final ModelItemDao dao = JdbcUtil.createDao(ModelItemDao.class, ds);

            for (int run = 0; run < 250; run++) {
                stmt.execute("DELETE FROM model_item");
                final List<String> stored = new ArrayList<>();

                // Stored rows are unique under the column's own equality, as a unique index on the match columns would keep them.
                try (PreparedStatement insert = keeper.prepareStatement("INSERT INTO model_item(code, sub, label) VALUES(?, ?, ?)")) {
                    for (int i = random.nextInt(6); i > 0; i--) {
                        final String code = CODES[random.nextInt(CODES.length)];
                        final String sub = composite ? CODES[random.nextInt(8)] : "s";

                        if (selectedId(keeper, composite, code, sub) == null) {
                            insert.setString(1, code);
                            insert.setString(2, sub);
                            insert.setString(3, "old");
                            insert.executeUpdate();
                            stored.add(code + "/" + sub);
                        }
                    }
                }

                final List<ModelItem> input = new ArrayList<>();
                final List<Long> selected = new ArrayList<>();
                final Map<Long, String> expectedLabels = new HashMap<>();
                int expectedInserts = 0;

                for (int i = 0, size = 1 + random.nextInt(6); i < size; i++) {
                    final ModelItem item = new ModelItem(null, CODES[random.nextInt(CODES.length)], composite ? CODES[random.nextInt(8)] : "i", "new" + i);
                    final Long id = selectedId(keeper, composite, item.getCode(), item.getSub());
                    input.add(item);
                    selected.add(id);

                    if (id == null) {
                        expectedInserts++;
                    } else {
                        expectedLabels.put(id, item.getLabel()); // the last input of a row wins
                    }
                }

                final int rowsBefore = stored.size();
                final int batchSize = 1 + random.nextInt(4);
                final String scenario = columnType + " " + matchPropNames + " batchSize=" + batchSize + " stored=" + stored + " input=" + input;

                final List<ModelItem> result = dao.batchUpsert(input, matchPropNames, batchSize);

                assertEquals(input.size(), result.size(), scenario);
                for (int i = 0; i < input.size(); i++) {
                    if (selected.get(i) == null) {
                        assertSame(input.get(i), result.get(i), scenario);
                        assertNotNull(input.get(i).getId(), scenario);
                    } else {
                        assertEquals(selected.get(i), result.get(i).getId(), scenario);
                    }
                }

                int rowsAfter = 0;
                try (ResultSet rs = stmt.executeQuery("SELECT id, label FROM model_item")) {
                    while (rs.next()) {
                        rowsAfter++;
                        final String expectedLabel = expectedLabels.get(rs.getLong(1));
                        if (expectedLabel != null) {
                            assertEquals(expectedLabel, rs.getString(2), scenario);
                        }
                    }
                }
                assertEquals(rowsBefore + expectedInserts, rowsAfter, scenario);
            }
        }
    }

    /** Returns the ID of the row the match values select under the column's own equality, or {@code null} if none does. */
    private static Long selectedId(final Connection conn, final boolean composite, final String code, final String sub) throws SQLException {
        final StringBuilder sql = new StringBuilder("SELECT id FROM model_item WHERE ").append(code == null ? "code IS NULL" : "code = ?");
        if (composite) {
            sql.append(" AND ").append(sub == null ? "sub IS NULL" : "sub = ?");
        }

        try (PreparedStatement stmt = conn.prepareStatement(sql.toString())) {
            int index = 1;
            if (code != null) {
                stmt.setString(index++, code);
            }
            if (composite && sub != null) {
                stmt.setString(index, sub);
            }

            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() ? (Long) rs.getLong(1) : null;
            }
        }
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @Table("model_item")
    public static class ModelItem {
        @Id
        private Long id;
        private String code;
        private String sub;
        private String label;
    }

    public interface ModelItemDao extends CrudDao<ModelItem, Long, ModelItemDao> {
    }
}
