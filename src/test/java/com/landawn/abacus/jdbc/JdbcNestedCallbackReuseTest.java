package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.Throwables;

/**
 * A stateful callback that is called again while it reads a row (from a driver callback, a getter or its consumer) must
 * keep the outer row intact, and must reuse one nested instance so that walking every row of an inner result set binds
 * that result set once. A rejected argument must not touch the row returned by the previous call.
 */
@Tag("2025")
class JdbcNestedCallbackReuseTest {

    private static final List<String> LABELS = List.of("first", "second");
    private static final List<String> SHORT_LABELS = List.of("first");

    enum Factory {
        MAPPER, TYPED_MAPPER, BI_MAPPER, TYPED_BI_MAPPER, CONSUMER, TYPED_CONSUMER, BI_CONSUMER, TYPED_BI_CONSUMER, FINISHER, LABEL_FINISHER, CONVERTED_MAP;

        boolean suppliesLabels() {
            return switch (this) {
                case BI_MAPPER, TYPED_BI_MAPPER, BI_CONSUMER, TYPED_BI_CONSUMER, CONVERTED_MAP -> true;
                default -> false;
            };
        }
    }

    @ParameterizedTest
    @EnumSource(Factory.class)
    void walkingInnerResultsReusesOneNestedInstanceAndKeepsTheOuterRow(final Factory factory) throws SQLException {
        final List<Delivered> delivered = new ArrayList<>();
        final AtomicInteger conversions = new AtomicInteger();
        final Callback callback = callback(factory, delivered, conversions);
        final FakeResult inner = new FakeResult(LABELS, new Object[][] { { "a1", "b1" }, { "a2", "b2" }, { "a3", "b3" } });
        final FakeResult shorter = new FakeResult(SHORT_LABELS, new Object[][] { { "c1" }, { "c2" } });
        final FakeResult outer = new FakeResult(LABELS, new Object[][] { { "outer", "payload" } });
        outer.onFirstColumn = () -> {
            walk(callback, inner);
            // A different inner result set must re-initialize the reused nested instance.
            walk(callback, shorter);
        };

        callback.invoke(outer);

        assertEquals(6, delivered.size(), factory.name());
        assertEquals(List.of("a1", "b1"), delivered.get(0).values);
        assertEquals(List.of("a2", "b2"), delivered.get(1).values);
        assertEquals(List.of("a3", "b3"), delivered.get(2).values);
        assertEquals(List.of("c1"), delivered.get(3).values);
        assertEquals(List.of("c2"), delivered.get(4).values);
        assertEquals(List.of("outer", "payload"), delivered.get(5).values);

        // One nested instance serves every inner row: same storage, and the inner metadata is read at most once.
        assertSame(delivered.get(0).row, delivered.get(1).row, factory.name());
        assertSame(delivered.get(0).row, delivered.get(2).row, factory.name());
        assertSame(delivered.get(3).row, delivered.get(4).row, factory.name());
        assertNotSame(delivered.get(0).row, delivered.get(5).row, factory.name());
        assertEquals(factory.suppliesLabels() ? 0 : 1, inner.metadataReads, factory.name());
        assertEquals(factory.suppliesLabels() ? 0 : 1, shorter.metadataReads, factory.name());

        if (factory == Factory.CONVERTED_MAP) {
            // outer (2) + inner (2) + shorter (1): the labels of each result set are converted once.
            assertEquals(5, conversions.get());
        }
    }

    @ParameterizedTest
    @EnumSource(Factory.class)
    void deeperNestingKeepsEveryEnclosingRow(final Factory factory) throws SQLException {
        final List<Delivered> delivered = new ArrayList<>();
        final Callback callback = callback(factory, delivered, new AtomicInteger());
        final FakeResult innermost = new FakeResult(LABELS, new Object[][] { { "x1", "y1" }, { "x2", "y2" } });
        final FakeResult inner = new FakeResult(LABELS, new Object[][] { { "a1", "b1" }, { "a2", "b2" } });
        final FakeResult outer = new FakeResult(LABELS, new Object[][] { { "outer", "payload" } });
        inner.onFirstColumn = () -> walk(callback, innermost);
        outer.onFirstColumn = () -> walk(callback, inner);

        callback.invoke(outer);

        final List<List<Object>> values = delivered.stream().map(Delivered::values).toList();
        assertEquals(List.of(List.of("x1", "y1"), List.of("x2", "y2"), List.of("a1", "b1"), List.of("x1", "y1"), List.of("x2", "y2"), List.of("a2", "b2"),
                List.of("outer", "payload")), values, factory.name());
        assertSame(delivered.get(0).row, delivered.get(3).row, factory.name());
        assertSame(delivered.get(2).row, delivered.get(5).row, factory.name());
        assertNotSame(delivered.get(0).row, delivered.get(2).row, factory.name());
        assertNotSame(delivered.get(2).row, delivered.get(6).row, factory.name());
        assertEquals(factory.suppliesLabels() ? 0 : 1, innermost.metadataReads, factory.name());
    }

    @Test
    void nullArgumentAfterASuccessfulCallKeepsThePreviousRow() throws SQLException {
        final List<Throwables.Function<ResultSet, DisposableObjArray, SQLException>> singleArg = List.of(Jdbc.RowMapper.toDisposableObjArray(),
                Jdbc.RowMapper.toDisposableObjArray(Row.class));

        for (final Throwables.Function<ResultSet, DisposableObjArray, SQLException> mapper : singleArg) {
            final DisposableObjArray row = mapper.apply(new FakeResult(LABELS, new Object[][] { { "a", "b" } }).rs);

            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> mapper.apply(null));
            assertEquals("'rs' cannot be null", e.getMessage());
            assertEquals(List.of("a", "b"), row.toList());
        }

        for (final Jdbc.BiRowMapper<DisposableObjArray> mapper : List.of(Jdbc.BiRowMapper.toDisposableObjArray(),
                Jdbc.BiRowMapper.toDisposableObjArray(Row.class))) {
            final FakeResult result = new FakeResult(LABELS, new Object[][] { { "a", "b" } });
            final DisposableObjArray row = mapper.apply(result.rs, LABELS);

            assertEquals("'rs' cannot be null", assertThrows(IllegalArgumentException.class, () -> mapper.apply(null, LABELS)).getMessage());
            assertEquals(List.of("a", "b"), row.toList());
            assertEquals("'columnLabels' cannot be null", assertThrows(IllegalArgumentException.class, () -> mapper.apply(result.rs, null)).getMessage());
            assertEquals(List.of("a", "b"), row.toList());
            // Null labels with a null result set: the result set is still reported first.
            assertEquals("'rs' cannot be null", assertThrows(IllegalArgumentException.class, () -> mapper.apply(null, null)).getMessage());
            assertEquals(List.of("a", "b"), row.toList());
        }
    }

    @ParameterizedTest
    @EnumSource(value = Factory.class, names = { "CONSUMER", "TYPED_CONSUMER", "BI_CONSUMER", "TYPED_BI_CONSUMER", "FINISHER", "LABEL_FINISHER" })
    void nullArgumentFromInsideTheCallbackKeepsTheOuterRow(final Factory factory) throws SQLException {
        final List<Delivered> delivered = new ArrayList<>();
        final Callback callback = callback(factory, delivered, new AtomicInteger());
        final FakeResult outer = new FakeResult(LABELS, new Object[][] { { "outer", "payload" } });
        outer.onFirstColumn = () -> assertThrows(IllegalArgumentException.class, () -> callback.action.apply(null));

        callback.invoke(outer);

        assertEquals(1, delivered.size(), factory.name());
        assertEquals(List.of("outer", "payload"), delivered.get(0).values, factory.name());
    }

    private static void walk(final Callback callback, final FakeResult result) throws SQLException {
        for (int i = 0; i < result.rows.length; i++) {
            result.row = i;
            callback.invoke(result);
        }
    }

    private static Callback callback(final Factory factory, final List<Delivered> delivered, final AtomicInteger conversions) {
        return switch (factory) {
            case MAPPER -> viewMapper(Jdbc.RowMapper.toDisposableObjArray(), delivered);
            case TYPED_MAPPER -> viewMapper(Jdbc.RowMapper.toDisposableObjArray(Row.class), delivered);
            case BI_MAPPER -> viewBiMapper(Jdbc.BiRowMapper.toDisposableObjArray(), delivered);
            case TYPED_BI_MAPPER -> viewBiMapper(Jdbc.BiRowMapper.toDisposableObjArray(Row.class), delivered);
            case CONSUMER -> {
                final Jdbc.RowConsumer consumer = Jdbc.RowConsumer.forDisposableObjArray(row -> delivered.add(Delivered.of(row)));
                yield new Callback(r -> {
                    consumer.accept(rs(r));
                    return null;
                });
            }
            case TYPED_CONSUMER -> {
                final Jdbc.RowConsumer consumer = Jdbc.RowConsumer.forDisposableObjArray(Row.class, row -> delivered.add(Delivered.of(row)));
                yield new Callback(r -> {
                    consumer.accept(rs(r));
                    return null;
                });
            }
            case BI_CONSUMER -> {
                final Jdbc.BiRowConsumer consumer = Jdbc.BiRowConsumer.forDisposableObjArray((labels, row) -> delivered.add(Delivered.of(row)));
                yield new Callback(r -> {
                    consumer.accept(rs(r), r == null ? LABELS : r.labels);
                    return null;
                });
            }
            case TYPED_BI_CONSUMER -> {
                final Jdbc.BiRowConsumer consumer = Jdbc.BiRowConsumer.forDisposableObjArray(Row.class, (labels, row) -> delivered.add(Delivered.of(row)));
                yield new Callback(r -> {
                    consumer.accept(rs(r), r == null ? LABELS : r.labels);
                    return null;
                });
            }
            case FINISHER -> {
                final Jdbc.RowMapper<List<Object>> mapper = Jdbc.RowMapper.builder().to(row -> {
                    delivered.add(Delivered.of(row));
                    return row.toList();
                });
                yield new Callback(r -> mapper.apply(rs(r)));
            }
            case LABEL_FINISHER -> {
                final Jdbc.RowMapper<List<Object>> mapper = Jdbc.RowMapper.builder().to((labels, row) -> {
                    assertEquals(labels.size(), row.length());
                    delivered.add(Delivered.of(row));
                    return row.toList();
                });
                yield new Callback(r -> mapper.apply(rs(r)));
            }
            case CONVERTED_MAP -> {
                final Jdbc.RowExtractor extractor = (rs, row) -> {
                    for (int i = 0; i < row.length; i++) {
                        row[i] = rs.getObject(i + 1);
                    }
                    delivered.add(new Delivered(row, Arrays.asList(row.clone())));
                };
                final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(extractor, label -> {
                    conversions.incrementAndGet();
                    return label;
                }, size -> new LinkedHashMap<>());
                yield new Callback(r -> mapper.apply(rs(r), r == null ? LABELS : r.labels));
            }
        };
    }

    private static Callback viewMapper(final Jdbc.RowMapper<DisposableObjArray> mapper, final List<Delivered> delivered) {
        return new Callback(r -> {
            final DisposableObjArray row = mapper.apply(rs(r));
            delivered.add(Delivered.of(row));
            return row;
        });
    }

    private static Callback viewBiMapper(final Jdbc.BiRowMapper<DisposableObjArray> mapper, final List<Delivered> delivered) {
        return new Callback(r -> {
            final DisposableObjArray row = mapper.apply(rs(r), r == null ? LABELS : r.labels);
            delivered.add(Delivered.of(row));
            return row;
        });
    }

    private static ResultSet rs(final FakeResult result) {
        return result == null ? null : result.rs;
    }

    // Label-aware callbacks receive the same label list instance for every row of one result set, as the query methods do.
    private record Callback(Throwables.Function<FakeResult, Object, SQLException> action) {
        Object invoke(final FakeResult result) throws SQLException {
            return action.apply(result);
        }
    }

    private record Delivered(Object row, List<Object> values) {
        static Delivered of(final DisposableObjArray row) {
            return new Delivered(row, row.toList());
        }
    }

    private static final class FakeResult {
        final List<String> labels;
        final Object[][] rows;
        final ResultSet rs;
        int row;
        int metadataReads;
        Throwables.Runnable<SQLException> onFirstColumn;

        FakeResult(final List<String> labels, final Object[][] rows) {
            this.labels = labels;
            this.rows = rows;

            final ResultSetMetaData metadata = (ResultSetMetaData) Proxy.newProxyInstance(JdbcNestedCallbackReuseTest.class.getClassLoader(),
                    new Class<?>[] { ResultSetMetaData.class }, (proxy, method, args) -> switch (method.getName()) {
                        case "getColumnCount" -> labels.size();
                        case "getColumnLabel", "getColumnName" -> labels.get((int) args[0] - 1);
                        default -> throw new UnsupportedOperationException(method.getName());
                    });

            this.rs = (ResultSet) Proxy.newProxyInstance(JdbcNestedCallbackReuseTest.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getMetaData" -> {
                            metadataReads++;
                            yield metadata;
                        }
                        case "getObject", "getString" -> {
                            final int index = (int) args[0];
                            if (index == 1 && onFirstColumn != null) {
                                onFirstColumn.run();
                            }
                            yield rows[row][index - 1];
                        }
                        case "wasNull" -> false;
                        case "toString" -> "NestedCallbackResultSet" + labels;
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
        }
    }

    public static class Row {
        private String first;
        private String second;

        public String getFirst() {
            return first;
        }

        public void setFirst(final String first) {
            this.first = first;
        }

        public String getSecond() {
            return second;
        }

        public void setSecond(final String second) {
            this.second = second;
        }
    }
}
