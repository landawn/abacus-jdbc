/*
 * Copyright (c) 2026, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Types;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.stream.Stream;

/** Built-in bean reads own the JDBC handles they map until the caller has the result. */
@Tag("2025")
class AbstractQueryBeanHandleTest {

    @lombok.Data
    public static class Doc {
        private Blob first;
        private Blob second;
    }

    @lombok.Data
    public static class Folder {
        private Blob cover;
        private Doc doc;
    }

    public static class Picky {
        private Blob content; // Not named after the property, so that only the setter can assign it.

        public Blob getFirst() {
            return content;
        }

        public void setFirst(final Blob first) {
            throw new IllegalStateException("rejected");
        }
    }

    public record Strict(Blob first) {
        public Strict {
            if (first != null) {
                throw new IllegalStateException("rejected");
            }
        }
    }

    @lombok.Data
    public static class Letter {
        private SQLXML body;
    }

    private Connection connection;
    private PreparedStatement statement;
    private ResultSet rows;
    private Blob a;
    private Blob b;
    private Blob c;
    private final SQLException failure = new SQLException("read failed");

    @BeforeEach
    void setUp() throws SQLException {
        connection = mock(Connection.class);
        statement = mock(PreparedStatement.class);
        when(statement.getConnection()).thenReturn(connection);
        rows = cursor("first", "second");
        when(statement.executeQuery()).thenReturn(rows);
        a = mock(Blob.class);
        b = mock(Blob.class);
        c = mock(Blob.class);
    }

    private static ResultSet cursor(final String... labels) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(labels.length);
        for (int i = 0; i < labels.length; i++) {
            when(metadata.getColumnLabel(i + 1)).thenReturn(labels[i]);
        }
        return rs;
    }

    private PreparedQuery query() {
        return new PreparedQuery(statement);
    }

    private static void failsWith(final Throwable expected, final Executable read) {
        Throwable actual = assertThrows(Throwable.class, read);
        if (actual != expected) {
            actual = actual.getCause(); // unchecked by a stream
        }
        assertSame(expected, actual);
    }

    private static void freedOnce(final Blob... handles) throws SQLException {
        for (final Blob handle : handles) {
            verify(handle).free();
        }
    }

    private static void open(final Blob... handles) throws SQLException {
        for (final Blob handle : handles) {
            verify(handle, never()).free();
        }
    }

    private static Object list(final PreparedQuery query, final String kind) throws SQLException {
        final Jdbc.BiRowMapper<Doc> mapper = Jdbc.BiRowMapper.to(Doc.class);
        return switch (kind) {
            case "class" -> query.list(Doc.class);
            case "limited" -> query.list(Doc.class, 10);
            case "mapper" -> query.list(mapper);
            case "filtered" -> query.list(Jdbc.BiRowFilter.ALWAYS_TRUE, mapper);
            case "extractor" -> query.query(Jdbc.ResultExtractor.toList(Doc.class));
            case "biExtractor" -> query.query(Jdbc.BiResultExtractor.toList(mapper));
            case "builder" -> query.list(Jdbc.BiRowMapper.builder().to(Doc.class));
            default -> throw new IllegalArgumentException(kind);
        };
    }

    @ParameterizedTest
    @ValueSource(strings = { "class", "limited", "mapper", "filtered", "extractor", "biExtractor", "builder" })
    void aFailedRowReleasesTheRowsBeforeIt(final String kind) throws SQLException {
        when(rows.next()).thenReturn(true);
        when(rows.getBlob(1)).thenReturn(a, c);
        when(rows.getBlob(2)).thenReturn(b).thenThrow(failure);

        failsWith(failure, () -> list(query(), kind));

        freedOnce(a, b, c);
        final InOrder order = inOrder(a, rows, statement);
        order.verify(a).free();
        order.verify(rows).close();
        order.verify(statement).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "class", "limited", "mapper", "filtered", "extractor", "biExtractor", "builder" })
    void aFailedAdvanceReleasesTheRowsBeforeIt(final String kind) throws SQLException {
        final SQLException cleanup = new SQLException("free failed");
        when(rows.next()).thenReturn(true).thenThrow(failure);
        when(rows.getBlob(1)).thenReturn(a);
        when(rows.getBlob(2)).thenReturn(b);
        doThrow(cleanup).when(a).free();

        failsWith(failure, () -> list(query(), kind));

        freedOnce(a, b);
        assertEquals(List.of(cleanup), List.of(failure.getSuppressed()));
    }

    @ParameterizedTest
    @ValueSource(strings = { "class", "limited", "mapper", "filtered", "extractor", "biExtractor", "builder" })
    void aFailedCloseReleasesEveryRow(final String kind) throws SQLException {
        for (final boolean cursorFails : new boolean[] { true, false }) {
            setUp();
            when(rows.next()).thenReturn(true, true, false);
            when(rows.getBlob(1)).thenReturn(a, a); // A shared locator is freed once.
            when(rows.getBlob(2)).thenReturn(b, c);
            final PreparedQuery query = query();
            final IllegalStateException queryClose = new IllegalStateException("query close");
            if (cursorFails) {
                doThrow(failure).when(rows).close();
            } else {
                query.onClose(() -> {
                    throw queryClose;
                });
            }

            failsWith(cursorFails ? failure : queryClose, () -> list(query, kind));

            freedOnce(a, b, c);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "class", "limited", "mapper", "filtered", "extractor", "biExtractor", "builder" })
    void aDeliveredListKeepsItsHandles(final String kind) throws SQLException {
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(a);
        when(rows.getBlob(2)).thenReturn(b);

        final List<?> docs = (List<?>) list(query(), kind);

        assertSame(a, ((Doc) docs.getFirst()).getFirst());
        open(a, b);
    }

    private static Object one(final PreparedQuery query, final String kind) throws SQLException {
        final Jdbc.BiRowMapper<Doc> mapper = Jdbc.BiRowMapper.to(Doc.class);
        return switch (kind) {
            case "first" -> query.findFirst(Doc.class);
            case "firstFiltered" -> query.findFirst(Jdbc.BiRowFilter.ALWAYS_TRUE, mapper);
            case "firstBuilder" -> query.findFirst(Jdbc.BiRowMapper.builder().to(Doc.class));
            case "only" -> query.findOnlyOne(Doc.class);
            default -> throw new IllegalArgumentException(kind);
        };
    }

    @ParameterizedTest
    @ValueSource(strings = { "first", "firstFiltered", "firstBuilder", "only" })
    void aSingleRowThatIsNotDeliveredReleasesItsHandles(final String kind) throws SQLException {
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(a);
        when(rows.getBlob(2)).thenThrow(failure);
        failsWith(failure, () -> one(query(), kind));
        freedOnce(a);

        setUp();
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(a);
        when(rows.getBlob(2)).thenReturn(b);
        doThrow(failure).when(rows).close();
        failsWith(failure, () -> one(query(), kind));
        freedOnce(a, b);

        setUp();
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(a);
        when(rows.getBlob(2)).thenReturn(b);
        one(query(), kind);
        open(a, b);
    }

    @Test
    void aSecondRowReleasesTheFirstOne() throws SQLException {
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getBlob(1)).thenReturn(a);
        when(rows.getBlob(2)).thenReturn(b);

        assertThrows(DuplicateResultException.class, () -> query().findOnlyOne(Doc.class));

        freedOnce(a, b);
    }

    @ParameterizedTest
    @ValueSource(classes = { Picky.class, Strict.class })
    void aRejectedValueIsReleased(final Class<?> type) throws SQLException {
        for (final String kind : new String[] { "list", "first", "stream" }) {
            setUp();
            rows = cursor("first");
            when(statement.executeQuery()).thenReturn(rows);
            when(rows.next()).thenReturn(true, false);
            when(rows.getBlob(1)).thenReturn(a);

            assertThrows(RuntimeException.class, () -> {
                switch (kind) {
                    case "list" -> query().list(type);
                    case "first" -> query().findFirst(type);
                    default -> {
                        try (Stream<?> stream = query().stream(type)) {
                            stream.toList();
                        }
                    }
                }
            });

            freedOnce(a);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "list", "first", "stream" })
    void nestedPropertiesAreReleasedToo(final String kind) throws SQLException {
        rows = cursor("cover", "doc.first", "doc.second");
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getBlob(1)).thenReturn(a);
        when(rows.getBlob(2)).thenReturn(b);
        when(rows.getBlob(3)).thenThrow(failure);

        failsWith(failure, () -> {
            switch (kind) {
                case "list" -> query().list(Folder.class);
                case "first" -> query().findFirst(Folder.class);
                default -> {
                    try (Stream<Folder> stream = query().stream(Folder.class)) {
                        stream.toList();
                    }
                }
            }
        });

        freedOnce(a, b);
    }

    @Test
    void aFailedStreamRowKeepsHandlesOfDeliveredRows() throws SQLException {
        when(rows.next()).thenReturn(true);
        when(rows.getBlob(1)).thenReturn(a, a, a);
        when(rows.getBlob(2)).thenReturn(b, c).thenThrow(failure);

        try (Stream<Doc> stream = query().stream(Doc.class)) {
            final Iterator<Doc> docs = stream.iterator();
            assertSame(a, docs.next().getFirst());
            assertSame(c, docs.next().getSecond());
            failsWith(failure, docs::next);
        }

        open(a, b, c);
    }

    @Test
    void aFailedStreamRowReleasesItsOwnHandles() throws SQLException {
        when(rows.next()).thenReturn(true);
        when(rows.getBlob(1)).thenReturn(a, c);
        when(rows.getBlob(2)).thenReturn(b).thenThrow(failure);

        try (Stream<Doc> stream = query().stream(Doc.class)) {
            failsWith(failure, stream::toList);
        }

        open(a, b);
        freedOnce(c);
    }

    @Test
    void aMapperAppliedDirectlyReleasesAFailedRow() throws SQLException {
        when(rows.getBlob(1)).thenReturn(a, c);
        when(rows.getBlob(2)).thenReturn(b).thenThrow(failure);
        final Jdbc.BiRowMapper<Doc> mapper = Jdbc.BiRowMapper.to(Doc.class);
        final List<String> labels = List.of("first", "second");

        mapper.apply(rows, labels);
        failsWith(failure, () -> mapper.apply(rows, labels));

        open(a, b);
        freedOnce(c);
    }

    @ParameterizedTest
    @ValueSource(strings = { "list", "first", "stream" })
    void aBoundInputStaysWithTheCaller(final String kind) throws SQLException {
        when(rows.next()).thenReturn(true);
        when(rows.getBlob(1)).thenReturn(a);
        when(rows.getBlob(2)).thenThrow(failure);
        final PreparedQuery query = query().setBlob(1, a);

        failsWith(failure, () -> {
            switch (kind) {
                case "list" -> query.list(Doc.class);
                case "first" -> query.findFirst(Doc.class);
                default -> {
                    try (Stream<Doc> stream = query.stream(Doc.class)) {
                        stream.toList();
                    }
                }
            }
        });

        open(a);
    }

    @ParameterizedTest
    @ValueSource(strings = { "first", "second" })
    void aLentHandleStaysWithItsGetter(final String lent) throws SQLException {
        for (final String kind : new String[] { "list", "one", "stream" }) {
            setUp();
            final Blob loan = a;
            when(rows.next()).thenReturn(true, false);
            when(rows.getBlob(1)).thenReturn(loan);
            when(rows.getBlob(2)).thenReturn(loan);
            rows = cursor("first", "second", "third");
            final ResultSet cursor = rows;
            when(statement.executeQuery()).thenReturn(cursor);
            when(cursor.next()).thenReturn(true, false);
            when(cursor.getBlob(anyInt())).thenReturn(loan);
            when(cursor.getObject(3)).thenThrow(failure);
            final Jdbc.BiRowMapper<Three> mapper = Jdbc.BiRowMapper.builder().get(lent, (rs, column) -> loan).get("third", (rs, column) -> {
                throw failure;
            }).to(Three.class);

            failsWith(failure, () -> {
                switch (kind) {
                    case "list" -> query().list(mapper);
                    case "one" -> query().findFirst(mapper);
                    default -> {
                        try (Stream<Three> stream = query().stream(mapper)) {
                            stream.toList();
                        }
                    }
                }
            });

            open(loan);
        }
    }

    @lombok.Data
    public static class Three {
        private Blob first;
        private Blob second;
        private String third;
    }

    @Test
    void aListReadByAFilterDoesNotJoinTheOuterResult() throws SQLException {
        final ResultSet inner = cursor("first", "second");
        when(inner.next()).thenReturn(true, false);
        when(inner.getBlob(1)).thenReturn(b);
        when(rows.next()).thenReturn(true).thenThrow(failure);
        when(rows.getBlob(1)).thenReturn(a);
        final Jdbc.BiRowFilter filter = (rs, labels) -> {
            assertSame(b, Jdbc.ResultExtractor.toList(Doc.class).apply(inner).getFirst().getFirst());
            return true;
        };

        failsWith(failure, () -> query().list(filter, Jdbc.BiRowMapper.to(Doc.class)));

        freedOnce(a);
        open(b); // The filter received that list.
    }

    private void twoResults(final PreparedStatement target, final ResultSet second) throws SQLException {
        when(target.getConnection()).thenReturn(connection);
        when(target.execute()).thenReturn(true);
        when(target.getResultSet()).thenReturn(rows, second);
        when(target.getMoreResults()).thenReturn(true, false);
        when(target.getMoreResults(anyInt())).thenReturn(true, false);
        when(target.getUpdateCount()).thenReturn(-1);
    }

    @ParameterizedTest
    @CsvSource({ "true,false", "false,false", "true,true", "false,true" })
    void failedMixedResultsShareOneOwnershipDecision(final boolean scalarFirst, final boolean borrowed) throws SQLException {
        final ResultSet bean = rows;
        final ResultSet scalar = cursor("first");
        when(bean.getBlob(1)).thenReturn(a);
        when(scalar.getBlob(1)).thenReturn(a);
        if (scalarFirst) {
            rows = scalar;
            when(scalar.next()).thenReturn(true, false);
            when(bean.next()).thenReturn(true);
            when(bean.getBlob(2)).thenThrow(failure);
            twoResults(statement, bean);
        } else {
            when(bean.next()).thenReturn(true, false);
            when(bean.getBlob(2)).thenReturn(b);
            when(scalar.next()).thenReturn(true).thenThrow(failure);
            twoResults(statement, scalar);
        }

        final Jdbc.BiRowMapper<Doc> mapper = borrowed ? Jdbc.BiRowMapper.builder().get("first", (rs, index) -> a).to(Doc.class)
                : Jdbc.BiRowMapper.to(Doc.class);
        final var beans = Jdbc.BiResultExtractor.toList(mapper);
        final var blobs = Jdbc.BiResultExtractor.toList(Blob.class);
        failsWith(failure, () -> {
            if (scalarFirst) {
                query().query2ResultSets(blobs, beans);
            } else {
                query().query2ResultSets(beans, blobs);
            }
        });
        verify(a, times(borrowed ? 0 : 1)).free();
        verify(b, times(scalarFirst ? 0 : 1)).free();
    }

    @Test
    void twoFailedBeanResultsReleaseTheSameHandleOnlyOnce() throws SQLException {
        final ResultSet second = cursor("first", "second");
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(a);
        when(second.next()).thenReturn(true);
        when(second.getBlob(1)).thenReturn(a);
        when(second.getBlob(2)).thenThrow(failure);
        twoResults(statement, second);
        failsWith(failure, () -> query().query2ResultSets(Jdbc.BiResultExtractor.toList(Doc.class), Jdbc.BiResultExtractor.toList(Doc.class)));
        freedOnce(a);
    }

    @ParameterizedTest
    @ValueSource(strings = { "direct-query", "query-direct", "query-query", "first-query", "extractor-direct", "stream-query", "query-stream" })
    void reusedBeanMapperProtectsEarlierDeliveries(final String order) throws SQLException {
        final Jdbc.BiRowMapper<Doc> mapper = Jdbc.BiRowMapper.to(Doc.class);
        final List<String> labels = List.of("first", "second");
        final ResultSet second = cursor("first", "second");
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(a);
        when(second.next()).thenReturn(true);
        when(second.getBlob(1)).thenReturn(a);
        when(second.getBlob(2)).thenThrow(failure);
        try (PreparedQuery pq = query().closeAfterExecution(false)) {
            final Doc returned = switch (order) {
                case "direct-query" -> {
                    rows.next();
                    yield mapper.apply(rows, labels);
                }
                case "first-query" -> pq.findFirst(mapper).get();
                case "extractor-direct" -> Jdbc.BiResultExtractor.toList(mapper).apply(rows, labels).getFirst();
                case "stream-query" -> pq.stream(mapper).toList().getFirst();
                default -> pq.list(mapper).getFirst();
            };
            assertSame(a, returned.getFirst());
            when(statement.executeQuery()).thenReturn(second);
            failsWith(failure, () -> {
                if (order.endsWith("-direct")) {
                    second.next();
                    mapper.apply(second, labels);
                } else if (order.endsWith("-stream")) {
                    pq.stream(mapper).toList();
                } else {
                    pq.list(mapper);
                }
            });
        }
        open(a);
    }

    @ParameterizedTest
    @ValueSource(strings = { "tuple", "all", "listAll" })
    void aFailedLaterResultReleasesEarlierOnes(final String kind) throws SQLException {
        final ResultSet second = cursor("first", "second");
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(a);
        when(second.next()).thenReturn(true);
        when(second.getBlob(1)).thenReturn(b);
        when(second.getBlob(2)).thenThrow(failure);
        twoResults(statement, second);

        failsWith(failure, () -> {
            switch (kind) {
                case "tuple" -> query().query2ResultSets(Jdbc.BiResultExtractor.toList(Doc.class), Jdbc.BiResultExtractor.toList(Doc.class));
                case "all" -> query().queryAllResultSets(Jdbc.ResultExtractor.toList(Doc.class));
                default -> query().listAllResultSets(Doc.class);
            }
        });

        freedOnce(a, b);
    }

    private static Object call(final CallableQuery query, final String kind) throws SQLException {
        return switch (kind) {
            case "list" -> query.listAndGetOutParameters(Letter.class);
            case "query" -> query.queryAndGetOutParameters(Jdbc.ResultExtractor.toList(Letter.class));
            case "all" -> query.queryAllResultSetsAndGetOutParameters(Jdbc.ResultExtractor.toList(Letter.class));
            case "tuple" -> query.query2ResultSetsAndGetOutParameters(Jdbc.BiResultExtractor.toList(Letter.class), Jdbc.BiResultExtractor.toList(Letter.class));
            default -> throw new IllegalArgumentException(kind);
        };
    }

    @ParameterizedTest
    @ValueSource(strings = { "list", "query", "all", "tuple" })
    void outParametersAndRowsShareOneCleanup(final String kind) throws SQLException {
        for (final boolean fails : new boolean[] { true, false }) {
            setUp();
            final CallableStatement call = mock(CallableStatement.class);
            final SQLXML shared = mock(SQLXML.class);
            final SQLXML own = mock(SQLXML.class);
            rows = cursor("body");
            final ResultSet second = cursor("body");
            when(rows.next()).thenReturn(true, true, false);
            when(rows.getSQLXML(1)).thenReturn(shared, own);
            twoResults(call, second);
            when(call.getSQLXML(1)).thenReturn(shared);
            when(call.getString(2)).thenAnswer(ignored -> {
                if (fails) {
                    throw failure;
                }
                return "text";
            });
            // A driver can report SQL NULL and still return a locator that a row holds.
            when(call.wasNull()).thenReturn(!fails, false);
            final CallableQuery query = new CallableQuery(call).registerOutParameter(1, Types.SQLXML).registerOutParameter(2, Types.VARCHAR);

            if (fails) {
                failsWith(failure, () -> call(query, kind));
            } else {
                call(query, kind);
            }

            verify(shared, times(fails ? 1 : 0)).free();
            verify(own, times(fails ? 1 : 0)).free();
        }
    }

    @Test
    void anUndeliveredBeanKeyReleasesItsHandles() throws SQLException {
        when(statement.getGeneratedKeys()).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(a);
        when(rows.getBlob(2)).thenReturn(b);
        doThrow(failure).when(rows).close();

        failsWith(failure, () -> query().insert(Jdbc.BiRowMapper.to(Doc.class)));

        freedOnce(a, b);
    }

    @Test
    void rowsWithoutHandlesAreNotTracked() {
        final var bean = com.landawn.abacus.parser.ParserUtil.getBeanInfo(Three.class);
        final var text = new com.landawn.abacus.parser.ParserUtil.PropInfo[] { bean.getPropInfo("third"), null };
        final var blob = new com.landawn.abacus.parser.ParserUtil.PropInfo[] { bean.getPropInfo("third"), bean.getPropInfo("first") };

        assertEquals(Map.of("text", false, "blob", true), Map.of("text", BatchProjection.readsHandles(text), "blob", BatchProjection.readsHandles(blob)));
        assertSame(null, BatchProjection.beginRow(bean, text, null, rows, null));
    }

    @Test
    void aCustomExtractorKeepsTheListItRead() throws SQLException {
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(a);

        failsWith(failure, () -> query().query((ResultSet rs) -> {
            assertSame(a, Jdbc.ResultExtractor.toList(Doc.class).apply(rs).getFirst().getFirst());
            throw failure;
        }));

        open(a);
    }

    @Test
    void uncheckedStreamFailuresKeepTheirCause() throws SQLException {
        when(rows.next()).thenReturn(true);
        when(rows.getBlob(1)).thenThrow(failure);
        try (Stream<Doc> stream = query().stream(Doc.class)) {
            assertSame(failure, assertThrows(UncheckedSQLException.class, stream::toList).getCause());
        }
    }
}
