package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.io.Reader;
import java.io.StringReader;
import java.lang.ref.WeakReference;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.util.CsvUtil;

/** Rows split in place by the default parser must bind and fail as rows parsed from their record text. */
class DataTransferCsvRowParsingTest extends DataTransferUtilTestSupport {

    @SuppressWarnings("deprecation")
    private List<List<String>> importRows(final String csv) throws SQLException {
        final List<List<String>> rows = new ArrayList<>();
        final long count = DataTransferUtil.importCsv(new StringReader(csv), row -> true, mockPreparedStatement, 100, 0,
                (query, row) -> rows.add(new ArrayList<>(Arrays.asList(row))));
        assertEquals(count, rows.size());
        return rows;
    }

    @Test
    void defaultParserSplitsEachRecordLikeItsLineText() throws SQLException {
        final List<String> records = List.of("1, two ,3", "\"a,b\",\"say \"\"hi\"\"\",\" kept \"", " \"q\" ,\"x\"tail,mid\"dle", "", ",,", "only",
                "\"line\nbreak\",,z", "x".repeat(20_000) + ",\"" + "y".repeat(20_000) + "\",end");
        final List<List<String>> expected = new ArrayList<>();
        for (final String record : records) {
            final String[] row = new String[3];
            CsvUtil.CSV_LINE_PARSER.accept(record, row);
            expected.add(Arrays.asList(row));
        }

        // Includes short rows after full ones: their missing trailing fields must be null, not left from the previous row.
        assertEquals(expected, importRows("a,b,c\r\n" + String.join("\r\n", records) + "\r\n"));
        assertEquals(Arrays.asList("only", null, null), expected.get(5));
    }

    @Test
    void extraFieldsFailAsIllegalArgumentWithTheRecordTextForDefaultAndCustomParsers() throws SQLException {
        final BiConsumer<String, String[]> previous = CsvUtil.getCurrentLineParser();
        assertSame(CsvUtil.CSV_LINE_PARSER, previous);

        assertExtraFieldFailure();
        try {
            CsvUtil.setLineParser((line, row) -> CsvUtil.CSV_LINE_PARSER.accept(line, row));
            assertExtraFieldFailure();
        } finally {
            CsvUtil.resetLineParser();
        }
        verify(mockPreparedStatement, never()).executeBatch();
    }

    /** A custom parser that only writes the fields it finds must not expose values of the previous (also a rejected) row. */
    @Test
    void aRowNeverShowsValuesOfThePreviousRowForDefaultAndCustomParsers() throws SQLException {
        assertRowsAreCleared();
        try {
            CsvUtil.setLineParser((line, row) -> {
                final String[] fields = line.split(",");
                System.arraycopy(fields, 0, row, 0, fields.length);
            });
            assertRowsAreCleared();
        } finally {
            CsvUtil.resetLineParser();
        }
    }

    @SuppressWarnings("deprecation")
    private void assertRowsAreCleared() throws SQLException {
        final List<List<String>> rows = new ArrayList<>();
        final long count = DataTransferUtil.importCsv(new StringReader("a,b,c\n1,2,3\n4\nskip,x,y\n5,6"), row -> !"skip".equals(row[0]), mockPreparedStatement,
                100, 0, (query, row) -> {
                    rows.add(new ArrayList<>(Arrays.asList(row)));
                    row[2] = "changed by the setter";
                });
        assertEquals(3, count);
        assertEquals(List.of(Arrays.asList("1", "2", "3"), Arrays.asList("4", null, null), Arrays.asList("5", "6", null)), rows);
    }

    /** The importer reads each record into buffers of its own, so an import started by a row's setter doesn't disturb it. */
    @Test
    void anImportStartedByAParameterSetterKeepsTheOuterRowsIntact() throws SQLException {
        final List<String> values = new ArrayList<>();
        DataTransferUtil.importCsvFrom(new StringReader("a,b\n\"o\"\"1\",x\n\"o\"\"2\",y")).parameterSetter((query, row) -> {
            assertEquals(List.of(List.of("in\"ner", "z")), importRows("c,d\n\"in\"\"ner\",z"));
            values.add(row[0] + row[1]);
        }).to(mockPreparedStatement);
        assertEquals(List.of("o\"1x", "o\"2y"), values);
    }

    /** A source can block, or the next record can be huge too: the values of a consumed row must be collectable by then. */
    @Test
    void theValuesOfAConsumedRowAreReleasedBeforeTheNextRecordIsRead() throws SQLException {
        final AtomicReference<WeakReference<String>> consumed = new AtomicReference<>();
        final Reader source = new Reader() {
            private boolean firstRead = true;

            @Override
            public int read(final char[] buffer, final int offset, final int length) {
                if (firstRead) {
                    firstRead = false;
                    "a,b\n1,value\n".getChars(0, 12, buffer, offset);
                    return 12;
                }

                final WeakReference<String> value = consumed.get();
                for (int i = 0; i < 100 && value.get() != null; i++) {
                    System.gc();
                }
                assertNull(value.get(), "The previous row is still reachable");
                return -1;
            }

            @Override
            public void close() {
                // Nothing to release.
            }
        };

        assertEquals(1,
                DataTransferUtil.importCsvFrom(source).parameterSetter((query, row) -> consumed.set(new WeakReference<>(row[1]))).to(mockPreparedStatement));
    }

    private void assertExtraFieldFailure() {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> importRows("a,b\n1,2\n3,\"4\",5\n6,7"));
        assertEquals("CSV data row has more fields than the header's 2 column(s): 3,\"4\",5", failure.getMessage());
        assertInstanceOf(IndexOutOfBoundsException.class, failure.getCause());
    }
}
