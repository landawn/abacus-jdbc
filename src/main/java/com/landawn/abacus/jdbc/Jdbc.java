/*
 * Copyright (c) 2022, Haiyang Li.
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

import java.io.InputStream;
import java.io.Reader;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.BinaryOperator;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collector;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.annotation.SequentialOnly;
import com.landawn.abacus.annotation.Stateful;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.pool.KeyedObjectPool;
import com.landawn.abacus.pool.PoolFactory;
import com.landawn.abacus.pool.Poolable;
import com.landawn.abacus.pool.PoolableAdapter;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.type.BigDecimalType;
import com.landawn.abacus.type.BigIntegerType;
import com.landawn.abacus.type.BlobType;
import com.landawn.abacus.type.CalendarType;
import com.landawn.abacus.type.ClobType;
import com.landawn.abacus.type.DateType;
import com.landawn.abacus.type.GregorianCalendarType;
import com.landawn.abacus.type.HolderType;
import com.landawn.abacus.type.InstantType;
import com.landawn.abacus.type.JUDateType;
import com.landawn.abacus.type.JdkOptionalType;
import com.landawn.abacus.type.LocalDateTimeType;
import com.landawn.abacus.type.LocalDateType;
import com.landawn.abacus.type.NClobType;
import com.landawn.abacus.type.NullableType;
import com.landawn.abacus.type.ObjectType;
import com.landawn.abacus.type.OffsetDateTimeType;
import com.landawn.abacus.type.OptionalType;
import com.landawn.abacus.type.SQLArrayType;
import com.landawn.abacus.type.SQLXMLType;
import com.landawn.abacus.type.TimeType;
import com.landawn.abacus.type.TimestampType;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.type.XMLGregorianCalendarType;
import com.landawn.abacus.type.ZonedDateTimeType;
import com.landawn.abacus.util.Array;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Fn;
import com.landawn.abacus.util.ImmutableCollection;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.ImmutableNavigableMap;
import com.landawn.abacus.util.ImmutableNavigableSet;
import com.landawn.abacus.util.ImmutableSet;
import com.landawn.abacus.util.ImmutableSortedMap;
import com.landawn.abacus.util.ImmutableSortedSet;
import com.landawn.abacus.util.IntFunctions;
import com.landawn.abacus.util.ListMultimap;
import com.landawn.abacus.util.Multimap;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.Seid;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.util.Suppliers;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.Tuple.Tuple3;

import lombok.EqualsAndHashCode;
import lombok.ToString;

/**
 * Provides a collection of utility interfaces and classes for simplifying JDBC operations.
 * This class serves as a non-instantiable namespace for nested functional interfaces such as
 * {@link ParametersSetter}, {@link ResultExtractor}, {@link RowMapper}, {@link RowConsumer},
 * {@link RowFilter}, {@link ColumnGetter}, and related builders, which are designed to streamline
 * database interactions in a type-safe and efficient manner.
 *
 * <p>Key features include:</p>
 * <ul>
 *   <li>Functional interfaces for setting parameters on {@code PreparedStatement}s
 *       ({@link ParametersSetter}, {@link BiParametersSetter}, {@link TriParametersSetter}).</li>
 *   <li>Flexible mechanisms for extracting data from a {@code ResultSet} into various data structures
 *       like Lists, Maps, {@code Multimap}s and custom objects
 *       ({@link ResultExtractor}, {@link BiResultExtractor}).</li>
 *   <li>Row mappers for converting individual {@code ResultSet} rows into objects
 *       ({@link RowMapper}, {@link BiRowMapper}).</li>
 *   <li>Row consumers and filters ({@link RowConsumer}, {@link BiRowConsumer},
 *       {@link RowFilter}, {@link BiRowFilter}).</li>
 *   <li>Type-safe column getters for retrieving a value from a {@code ResultSet} column ({@link ColumnGetter}),
 *       and predefined first-column row mappers and first-parameter setters ({@link Columns.ColumnOne}).</li>
 *   <li>Fluent builders for creating complex row mappers with customized column handling
 *       ({@link RowMapper.RowMapperBuilder}, {@link BiRowMapper.BiRowMapperBuilder},
 *       {@link RowExtractor.RowExtractorBuilder}).</li>
 *   <li>Support types for stored procedure invocation ({@link OutParam}, {@link OutParamResult}),
 *       DAO interception ({@link Handler}, {@link HandlerFactory}) and DAO-level result caching
 *       ({@link DaoCache}, {@link DefaultDaoCache}).</li>
 * </ul>
 *
 * <p><b>Reusing stateful callbacks:</b> The row mappers, consumers and extractors marked {@code @Stateful} cache
 * column metadata per {@code ResultSet} and tell result sets apart by object identity: the {@code ResultSet} object
 * they were initialized for is processed with the cached metadata, and the first row of another object has its
 * column count or labels compared once, with the metadata rebuilt if they differ. Stateful {@link BiRowMapper} and
 * {@link BiRowConsumer} callbacks also track the supplied column-label list identity and size. When building
 * a new column mapping, the built-in mappers use the same label snapshot for the mapping and its cache. Pass a new list
 * when changing the labels or their order on the same {@code ResultSet}. Replacing entries in place without
 * changing the list size does not invalidate the cached layout. {@link RowMapper}, {@link RowConsumer},
 * and {@link RowExtractor} callbacks only receive the {@code ResultSet}: a driver that reuses one {@code ResultSet} object
 * across executions of a {@code Statement} (sqlite-jdbc does) therefore presents a re-executed statement as the same
 * result set, and a changed column layout is not detected: a column the new query adds is dropped, a column it removes
 * fails when read, and a configured column index or name is not re-validated. Create a new callback per query with such
 * a driver. The query methods of this library prepare a statement per query, so only a {@code java.sql.Statement} that
 * the caller re-executes with a different query is affected.</p>
 *
 * <p>A getter or supplier can synchronously read another result set through the same mapper.
 * The outer call keeps its column mapping for the rest of its row. The disposable row factories,
 * builder finishers and maps using a {@link RowExtractor} reuse storage between calls and give a
 * nested call separate storage, which the next nested call at the same depth reuses. Callers still
 * need to process callbacks sequentially and respect the lifetime of each row view. Any supplied
 * getter, extractor or consumer manages its own state.</p>
 *
 * <p>Built-in mappers distinguish a row container from a single value returned by the driver.
 * For example, mapping to {@code Object.class} reads one value even if that value is a list.
 * Mapping to {@code List.class} constructs a row whose elements are separate columns. Failure
 * cleanup follows the mapping and leaves the contents of a single value untouched.</p>
 *
 * <p>This class is a stateless utility namespace and is not instantiable.</p>
 *
 * @see ParametersSetter
 * @see ResultExtractor
 * @see RowMapper
 * @see ColumnGetter
 */
@SuppressWarnings("java:S1192")
public final class Jdbc {

    // Timestamp stores whole seconds in milliseconds, then adds the fraction in getTime(). Both must fit.
    static final long MIN_TIMESTAMP_MILLIS = Long.MIN_VALUE / 1_000 * 1_000;
    private static final Instant MIN_TIMESTAMP = Instant.ofEpochMilli(MIN_TIMESTAMP_MILLIS);
    private static final Instant MAX_TIMESTAMP = Instant.ofEpochMilli(Long.MAX_VALUE).plusNanos(999_999);

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static final Type<Object> INPUT_STREAM_TYPE = (Type) N.typeOf(InputStream.class);

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static final Type<Object> READER_TYPE = (Type) N.typeOf(Reader.class);

    // Read-only after class initialization. A custom Type equal to a standard Type may have its own JDBC conversion.
    private static final Map<Type<?>, ColumnGetter<?>> STANDARD_GETTERS = new IdentityHashMap<>(13);
    private static final WeakIdentityConcurrentMap<WeakReference<ColumnGetter<?>>> COLUMN_GETTER_POOL = new WeakIdentityConcurrentMap<>();
    // ColumnGetter.forType(Class) getters, marked as OwnedColumnGetter. Kept apart from the explicit-Type getters, which may lend a handle.
    private static final WeakIdentityConcurrentMap<WeakReference<ColumnGetter<?>>> CLASS_COLUMN_GETTER_POOL = new WeakIdentityConcurrentMap<>();

    static {
        // Primitive types: rs.getXxx() returns 0/false for SQL NULL, which is the only valid behavior for primitives.
        STANDARD_GETTERS.put(N.typeOf(boolean.class), ColumnGetter.GET_BOOLEAN);
        STANDARD_GETTERS.put(N.typeOf(byte.class), ColumnGetter.GET_BYTE);
        STANDARD_GETTERS.put(N.typeOf(short.class), ColumnGetter.GET_SHORT);
        STANDARD_GETTERS.put(N.typeOf(int.class), ColumnGetter.GET_INT);
        STANDARD_GETTERS.put(N.typeOf(long.class), ColumnGetter.GET_LONG);
        STANDARD_GETTERS.put(N.typeOf(float.class), ColumnGetter.GET_FLOAT);
        STANDARD_GETTERS.put(N.typeOf(double.class), ColumnGetter.GET_DOUBLE);
        // Numeric/boolean wrapper types (Boolean, Byte, Short, Integer, Long, Float, Double) intentionally are NOT
        // cached here. They flow through ColumnGetter.forType(Type) and use the Type<Wrapper>.get
        // implementations which preserve SQL NULL as Java null. Caching them as the primitive ResultSet::getXxx
        // getters would lose null information (e.g. SQL NULL -> 0 / false), which is incorrect for wrapper types.
        // Reference types where rs.getXxx() naturally preserves null can stay cached as the corresponding
        // ColumnGetter.GET_* constant.
        STANDARD_GETTERS.put(N.typeOf(BigDecimal.class), ColumnGetter.GET_BIG_DECIMAL);
        STANDARD_GETTERS.put(N.typeOf(String.class), ColumnGetter.GET_STRING);
        STANDARD_GETTERS.put(N.typeOf(java.sql.Date.class), ColumnGetter.GET_DATE);
        STANDARD_GETTERS.put(N.typeOf(java.sql.Time.class), ColumnGetter.GET_TIME);
        STANDARD_GETTERS.put(N.typeOf(java.sql.Timestamp.class), ColumnGetter.GET_TIMESTAMP);
        STANDARD_GETTERS.put(N.typeOf(Object.class), ColumnGetter.GET_OBJECT);
    }

    /**
     * Private constructor to prevent instantiation of this utility class.
     */
    private Jdbc() {
        // utility class - prevent instantiation.
    }

    // A reader captures its Type. Both ends of the cache must be weak or the reader would keep the key alive.
    // Compare by identity because equally named Types can read the same Java class using different conversions.
    private static <R> R cachedReader(final WeakIdentityConcurrentMap<WeakReference<R>> readers, final Type<?> type, final Function<Type<?>, R> factory) {
        WeakReference<R> ref = readers.get(type);
        R reader = ref == null ? null : ref.get();
        if (reader != null) {
            return reader;
        }

        // Only a cache miss takes the lock. Recheck here so concurrent callers obtain the same live reader.
        synchronized (readers) {
            ref = readers.get(type);
            reader = ref == null ? null : ref.get();
            if (reader == null) {
                reader = factory.apply(type);
                readers.put(type, new WeakReference<>(reader));
            }
            return reader;
        }
    }

    // Row mappers and association loaders fill private mutable buffers for immutable
    // targets. Never reuse a buffer after finishing, as the wrapper shares its contents.
    static Collection<?> finishCollectionRow(final Class<?> targetClass, final Collection<?> row) {
        if (targetClass == ImmutableList.class) {
            return row instanceof final List<?> list ? ImmutableList.wrap(list) : ImmutableList.copyOf(row);
        }
        if (targetClass == ImmutableSet.class) {
            return row instanceof final Set<?> set ? ImmutableSet.wrap(set) : ImmutableSet.copyOf(row);
        }
        if (targetClass == ImmutableSortedSet.class) {
            return row instanceof final SortedSet<?> sorted ? ImmutableSortedSet.wrap(sorted) : ImmutableSortedSet.copyOf(row);
        }
        if (targetClass == ImmutableNavigableSet.class) {
            return row instanceof final NavigableSet<?> sorted ? ImmutableNavigableSet.wrap(sorted) : ImmutableNavigableSet.copyOf(row);
        }
        if (targetClass == ImmutableCollection.class) {
            return ImmutableCollection.wrap(row);
        }
        return row;
    }

    static Map<?, ?> finishMapRow(final Class<?> targetClass, final Map<?, ?> row) {
        if (targetClass == ImmutableMap.class) {
            return ImmutableMap.wrap(row);
        }
        if (targetClass == ImmutableSortedMap.class) {
            return row instanceof final SortedMap<?, ?> sorted ? ImmutableSortedMap.wrap(sorted) : ImmutableSortedMap.copyOf(row);
        }
        if (targetClass == ImmutableNavigableMap.class) {
            return row instanceof final NavigableMap<?, ?> sorted ? ImmutableNavigableMap.wrap(sorted) : ImmutableNavigableMap.copyOf(row);
        }
        return row;
    }

    // The public supplier retains the caller's concrete collection type. Its element type
    // is erased, so the caller must supply a collection accepting all configured getters' values.
    @SuppressWarnings("unchecked")
    private static Collection<Object> writableColumns(final Collection<?> row) {
        return (Collection<Object>) row;
    }

    // Capture the collector's accumulator type A once for both grouping APIs. The supplied map
    // determines key equality and ordering, so a separate staging HashMap would change the groups.
    private static <K, V, A, D, M extends Map<K, D>> M collectGroups(final ResultSet rs, final List<String> labels, final BiRowMapper<? extends K> keys,
            final BiRowMapper<? extends V> values, final Collector<? super V, A, D> downstream, final Supplier<? extends M> supplier) throws SQLException {
        N.checkArgNotNull(rs, cs.rs);
        final Supplier<A> newContainer = downstream.supplier();
        final BiConsumer<A, ? super V> accumulate = downstream.accumulator();
        final boolean identityFinish = downstream.characteristics().contains(Collector.Characteristics.IDENTITY_FINISH);
        final M result = supplier.get();

        // The supplier must return an empty map. Until finishing, every value we put into it is an A.
        @SuppressWarnings("unchecked")
        final Map<K, A> groups = (Map<K, A>) result;
        while (rs.next()) {
            final K key = keys.apply(rs, labels);
            final V value = values.apply(rs, labels);
            final A container = groups.get(key);
            if (container == null) {
                // A failure on a group's first row must not leave an empty group in the caller's map.
                final A first = newContainer.get();
                accumulate.accept(first, value);
                groups.put(key, first);
            } else {
                accumulate.accept(container, value);
            }
        }

        if (!identityFinish) {
            final Function<A, D> finish = downstream.finisher();
            result.replaceAll((key, value) -> {
                // replaceAll visits each unfinished container once, replacing that entry's A with D.
                @SuppressWarnings("unchecked")
                final A container = (A) value;
                return finish.apply(container);
            });
        }
        return result;
    }

    // The no-arg constructor defers allocation until a row passes the filter. Use a smaller initial
    // capacity for short, bounded reads and avoid preallocating an arbitrarily large caller limit.
    static <T> List<T> newResultList(final int limit) {
        return limit < 10 ? new ArrayList<>(limit) : new ArrayList<>();
    }

    // Standalone calls finish ownership at the row boundary. An eager collector shares
    // one cleanup scope across partial rows, displaced values and completed rows.
    @FunctionalInterface
    interface CollectingRowMapper<T> extends BiRowMapper<T> {
        T read(ResultSet rs, List<String> labels, JdbcUtil.ResultCleanup collection) throws SQLException;

        @Override
        default T apply(final ResultSet rs, final List<String> labels) throws SQLException {
            return read(rs, labels, null);
        }
    }

    // Some built-in mappers can fetch live handles but return beans or reusable views that
    // cannot be inspected for cleanup. Skip their reads altogether for an undelivered row.
    interface SkippableMapper {
    }

    private interface SkippableBiRowMapper<T> extends BiRowMapper<T>, SkippableMapper {
    }

    // Only the built-in bean mapper can identify owned properties during the read.
    // A custom mapper or disposable view may return arbitrary caller-owned objects.
    interface BeanMapper extends SkippableMapper {
    }

    private interface BeanBiRowMapper<T> extends SkippableBiRowMapper<T>, BeanMapper {
    }

    // The mapper creates the container. A mixed reader also records which handles its custom getters lend.
    @FunctionalInterface
    interface OwnedRowMapper<T> extends CollectingRowMapper<T>, SkippableMapper {
    }

    // A supplied map can already hold borrowed values. Only its collector knows which rows it owns.
    interface SuppliedMapRowMapper extends CollectingRowMapper<Map<String, Object>> {
    }

    // A plain RowMapper needs the same collection-wide scope, without requesting column labels.
    private interface CollectionRowMapper<T> extends RowMapper<T> {
        T read(ResultSet rs, JdbcUtil.ResultCleanup collection) throws SQLException;

        @Override
        default T apply(final ResultSet rs) throws SQLException {
            return read(rs, null);
        }
    }

    // Supplied containers can hold pre-existing values, so only mapper-created containers are marked.
    interface OwnedCollectionRowMapper extends SkippableMapper {
    }

    interface MixedColumns {
    }

    // A single read (or one stream traversal) keeps the current row's cleanup separate from the reusable mapper.
    static final class MixedRead {
        private JdbcUtil.ResultCleanup current;
        private ResultShape currentShape;

        <T> T read(final ResultSet rs, final RowMapper<T> mapper) throws SQLException {
            current = new JdbcUtil.ResultCleanup(null);
            currentShape = mapper instanceof SingleColumn ? ResultShape.COLUMN : ResultShape.CELLS;
            final T row = ((CollectionRowMapper<T>) mapper).read(rs, current);
            current.finishRead(row, null, currentShape, null);
            return row;
        }

        <T> T read(final ResultSet rs, final List<String> labels, final BiRowMapper<T> mapper) throws SQLException {
            current = new JdbcUtil.ResultCleanup(null);
            currentShape = mapper instanceof SingleColumn ? ResultShape.COLUMN : ResultShape.CELLS;
            final T row = ((CollectingRowMapper<T>) mapper).read(rs, labels, current);
            current.finishRead(row, null, currentShape, null);
            return row;
        }

        void release(final Object row, final Throwable failure) {
            // A SingleColumn scalar is one value even when it is itself a Map or Collection. Using CELLS here
            // would descend into a caller-owned container and free JDBC handles it still holds.
            current.finishRead(row, null, currentShape, failure);
        }

        void delivered() {
            current = null;
        }
    }

    private interface MixedReader<T> extends OwnedCollectionReader<T>, MixedColumns {
    }

    private interface MixedSuppliedReader<T> extends CollectionRowMapper<T>, MixedColumns {
    }

    private interface MixedBiReader<T> extends OwnedRowMapper<T>, MixedColumns {
    }

    private interface MixedSuppliedBiReader<T> extends CollectingRowMapper<T>, MixedColumns {
    }

    private interface MixedSuppliedMapRowMapper extends SuppliedMapRowMapper, MixedColumns {
    }

    // ECJ can drop secondary interfaces from intersection-cast lambdas and method references.
    // Name each combination so cleanup sees the same ownership and result shape on every compiler.
    private interface OwnedColumnReader<T> extends RowMapper<T>, OwnedColumnMapper {
    }

    private interface SkippableRowMapper<T> extends RowMapper<T>, SkippableMapper {
    }

    private interface BeanRowMapper<T> extends SkippableRowMapper<T>, BeanMapper {
    }

    interface SingleColumnOwnedRowMapper<T> extends OwnedRowMapper<T>, SingleColumn {
    }

    private interface SingleColumnMixedBiReader<T> extends MixedBiReader<T>, SingleColumn {
    }

    interface SingleColumnOwnedResultExtractor<R> extends OwnedResultExtractor<R>, SingleColumn {
    }

    private interface SingleColumnOwnedBiResultExtractor<R> extends OwnedBiResultExtractor<R>, SingleColumn {
    }

    private interface OwnedListReader<R> extends ListReader<R>, OwnedResultExtractor<R> {
    }

    private interface SingleColumnOwnedListReader<R> extends OwnedListReader<R>, SingleColumn {
    }

    private interface OwnedBiListReader<R> extends BiListReader<R>, OwnedBiResultExtractor<R> {
    }

    private interface SingleColumnOwnedBiListReader<R> extends OwnedBiListReader<R>, SingleColumn {
    }

    private interface OwnedCollectionReader<T> extends CollectionRowMapper<T>, OwnedCollectionRowMapper {
    }

    // The predefined ColumnGetter constants and ColumnGetter.forType(Class) return only values read from the cursor.
    // A custom getter, or one for an explicit Type (like ColumnOne.get(Type)), may return a handle its caller still owns.
    interface OwnedColumnGetter<V> extends ColumnGetter<V> {
    }

    // Protect borrowed identities before storing a value. Even the pending value can be rejected by an array or map,
    // and a later failure can otherwise release it through a different column or an earlier row.
    private static JdbcUtil.ResultCleanup protectBorrowed(final JdbcUtil.ResultCleanup cleanup, final ColumnGetter<?> getter, final Object value) {
        if (getter == null || getter instanceof OwnedColumnGetter) {
            return cleanup;
        }
        final Object handle = unwrapHolders(value);
        if (!JdbcUtil.isResultHandle(handle)) {
            return cleanup;
        }
        final JdbcUtil.ResultCleanup scope = cleanup == null ? new JdbcUtil.ResultCleanup(null) : cleanup;
        scope.borrowHandle(handle);
        return scope;
    }

    private static boolean allOwned(final Collection<? extends ColumnGetter<?>> getters) {
        for (final ColumnGetter<?> getter : getters) {
            if (!(getter instanceof OwnedColumnGetter)) {
                return false;
            }
        }
        return true;
    }

    private static <T> RowMapper<T> builderRow(final Map<Integer, ColumnGetter<?>> getters, final CollectionRowMapper<T> reader) {
        return allOwned(getters.values()) ? (OwnedCollectionReader<T>) reader::read : (MixedReader<T>) reader::read;
    }

    private static <T> BiRowMapper<T> builderBiRow(final ColumnGetter<?> defaultGetter, final Map<String, ColumnGetter<?>> getters,
            final OwnedRowMapper<T> reader, final boolean singleColumn) {
        if (defaultGetter instanceof OwnedColumnGetter && allOwned(getters.values())) {
            return singleColumn ? (SingleColumnOwnedRowMapper<T>) reader::read : reader;
        }
        return singleColumn ? (SingleColumnMixedBiReader<T>) reader::read : (MixedBiReader<T>) reader::read;
    }

    private static <T> BiRowMapper<T> asBiReader(final CollectionRowMapper<? extends T> reader) {
        if (reader instanceof MixedColumns) {
            if (!(reader instanceof OwnedCollectionRowMapper)) {
                return (MixedSuppliedBiReader<T>) (rs, ignored, cleanup) -> reader.read(rs, cleanup);
            }
            return reader instanceof SingleColumn ? (SingleColumnMixedBiReader<T>) (rs, ignored, cleanup) -> reader.read(rs, cleanup)
                    : (MixedBiReader<T>) (rs, ignored, cleanup) -> reader.read(rs, cleanup);
        }
        return reader instanceof OwnedCollectionRowMapper ? (OwnedRowMapper<T>) (rs, ignored, cleanup) -> reader.read(rs, cleanup)
                : (CollectingRowMapper<T>) (rs, ignored, cleanup) -> reader.read(rs, cleanup);
    }

    private static <T> RowMapper<T> ownedRowIf(final boolean ownedGetters, final CollectionRowMapper<T> reader) {
        return ownedGetters ? (OwnedCollectionReader<T>) reader::read : reader;
    }

    private static <T> BiRowMapper<T> ownedBiRowIf(final boolean ownedGetters, final CollectingRowMapper<T> reader) {
        return ownedGetters ? (OwnedRowMapper<T>) reader::read : reader;
    }

    // BiRowMapper.toRowMapper(): reads the labels once per result set.
    private static class LabelledReader<T> implements RowMapper<T> {
        private final BiRowMapper<T> mapper;
        private final ResultSetLayout layout = new ResultSetLayout();

        LabelledReader(final BiRowMapper<T> mapper) {
            this.mapper = mapper;
        }

        @Override
        public T apply(final ResultSet rs) throws SQLException {
            return mapper.apply(rs, layout.labels(rs));
        }

        // A single-column mapper such as BiRowMapper.to(Blob.class) hands its value to the query, like ColumnOne.GET_BLOB.
        private static final class OwnedColumn<T> extends LabelledReader<T> implements OwnedColumnMapper {
            OwnedColumn(final BiRowMapper<T> mapper) {
                super(mapper);
            }
        }
    }

    // BiRowMapper.toRowMapper() of a collecting mapper (TO_MAP, TO_ARRAY, ...). A plain adapter would lose the collection-wide
    // cleanup: a list could free a displaced handle an earlier row still holds, and keep completed rows on failure.
    private static class LabelledCollectionReader<T> implements CollectionRowMapper<T> {
        private final CollectingRowMapper<T> reader;
        private final ResultSetLayout layout = new ResultSetLayout();

        LabelledCollectionReader(final CollectingRowMapper<T> reader) {
            this.reader = reader;
        }

        static <T> RowMapper<T> of(final CollectingRowMapper<T> reader) {
            if (reader instanceof SingleColumn) {
                return reader instanceof MixedColumns ? new MixedColumn<>(reader) : new LabelledReader.OwnedColumn<>(reader);
            }
            if (reader instanceof MixedColumns) {
                return reader instanceof OwnedRowMapper<?> ? (MixedReader<T>) new LabelledCollectionReader<>(reader)::read
                        : (MixedSuppliedReader<T>) new LabelledCollectionReader<>(reader)::read;
            }
            return reader instanceof OwnedRowMapper<?> ? new Owned<>(reader) : new LabelledCollectionReader<>(reader);
        }

        @Override
        public T read(final ResultSet rs, final JdbcUtil.ResultCleanup collection) throws SQLException {
            return reader.read(rs, layout.labels(rs), collection);
        }

        private static final class Owned<T> extends LabelledCollectionReader<T> implements OwnedCollectionRowMapper {
            Owned(final CollectingRowMapper<T> reader) {
                super(reader);
            }
        }

        // SingleColumn keeps the scalar value as one cell. MixedColumns keeps the cleanup that tracks handles lent by custom getters.
        private static final class MixedColumn<T> extends LabelledCollectionReader<T> implements OwnedCollectionRowMapper, MixedColumns, SingleColumn {
            MixedColumn(final CollectingRowMapper<T> reader) {
                super(reader);
            }
        }
    }

    // ColumnOne constants and class-based readers transfer ownership until delivery. An explicit Type can lend a handle.
    interface OwnedColumnMapper extends SkippableMapper {
    }

    @FunctionalInterface
    interface OwnedRowExtractor extends RowExtractor {
    }

    // Typed and builder extractors track borrowed identities per column so a custom reader can
    // lend a handle without disabling cleanup of handles from the other columns.
    @FunctionalInterface
    interface MixedRowExtractor extends RowExtractor {
        JdbcUtil.ResultCleanup accept(ResultSet rs, Object[] outputRow, JdbcUtil.ResultCleanup cleanup) throws SQLException;

        @Override
        default void accept(final ResultSet rs, final Object[] outputRow) throws SQLException {
            accept(rs, outputRow, null);
        }
    }

    // Cancellation belongs to a traversal, not the reusable extractor. Pass it down only
    // the built-in list path so a callback can run an independent, nested query.
    @FunctionalInterface
    interface ListReader<R> extends ResultExtractor<R> {
        R read(ResultSet rs, boolean skip, BooleanSupplier cancelled) throws SQLException;

        @Override
        default R apply(final ResultSet rs) throws SQLException {
            return read(rs, false, JdbcUtil.NOT_CANCELLED);
        }
    }

    @FunctionalInterface
    interface BiListReader<R> extends BiResultExtractor<R> {
        R read(ResultSet rs, List<String> labels, boolean skip, BooleanSupplier cancelled) throws SQLException;

        @Override
        default R apply(final ResultSet rs, final List<String> labels) throws SQLException {
            return read(rs, labels, false, JdbcUtil.NOT_CANCELLED);
        }
    }

    // Beans and reusable views cannot be traversed like owned row containers. A whole-result
    // count must drain the cursor and evaluate its filter without creating those rows.
    @FunctionalInterface
    interface SkippableResultExtractor<R> extends ListReader<R> {
    }

    @FunctionalInterface
    interface SkippableBiResultExtractor<R> extends BiListReader<R> {
    }

    // Adapt both the ordinary read and the stream read, preserving who owns the resulting cells.
    static <R> ListReader<R> asListReader(final BiListReader<? extends R> reader, final boolean needsLabels) {
        final ListReader<R> adapter = (rs, skip, cancelled) -> reader.read(rs, needsLabels ? JdbcUtil.columnLabelsUnlessCancelled(rs, cancelled) : List.of(),
                skip, cancelled);
        if (reader instanceof SingleColumn) {
            return (SingleColumnOwnedListReader<R>) adapter::read;
        }
        if (reader instanceof OwnedBiResultExtractor<?>) {
            return (OwnedListReader<R>) adapter::read;
        }
        return reader instanceof SkippableBiResultExtractor<?> ? (SkippableResultExtractor<R>) adapter::read : adapter;
    }

    private static boolean nextListRow(final ResultSet rs, final BooleanSupplier cancelled) throws SQLException {
        JdbcUtil.throwIfCancelled(cancelled);
        final boolean present = rs.next();
        JdbcUtil.throwIfCancelled(cancelled);
        return present;
    }

    private static <T> List<T> drainRows(final ResultSet rs, final List<String> labels, final BiRowFilter filter, final BooleanSupplier cancelled)
            throws SQLException {
        while (nextListRow(rs, cancelled)) {
            filter.test(rs, labels);
        }
        return List.of();
    }

    // Collects built-in beans outside the ListReader path. The query keeps their handles until it has closed.
    @FunctionalInterface
    private interface BeanResultExtractor<R> extends ResultExtractor<R> {
    }

    /** Whether the built-in collector behind this extractor can report the handles its bean mapper reads. */
    static boolean collectsBeans(final Object extractor) {
        return extractor instanceof BeanResultExtractor<?> || extractor instanceof SkippableResultExtractor<?>
                || extractor instanceof SkippableBiResultExtractor<?>;
    }

    @FunctionalInterface
    interface OwnedDatasetExtractor extends ResultExtractor<Dataset> {
    }

    @FunctionalInterface
    interface OwnedResultExtractor<R> extends ResultExtractor<R> {
    }

    @FunctionalInterface
    interface OwnedBiResultExtractor<R> extends BiResultExtractor<R> {
    }

    @FunctionalInterface
    interface OwnedBiDatasetExtractor extends OwnedBiResultExtractor<Dataset> {
    }

    // This marker travels with the mapper or extractor. Treat each mapped element as
    // one value during cleanup, including a bean or a collection returned by the driver.
    interface SingleColumn {
    }

    // CELLS represents a row, a dataset or a list of scalar values. ROWS and RESULT_SETS
    // each add one collection level. OTHER leaves the value with the supplying callback.
    enum ResultShape {
        OTHER, COLUMN, CELLS, ROWS, RESULT_SETS;

        static boolean isRowContainer(final Class<?> type) {
            return type != null && (List.class.isAssignableFrom(type) || Map.class.isAssignableFrom(type) || Object[].class.isAssignableFrom(type));
        }

        static ResultShape forMapper(final BiRowMapper<?> mapper) {
            if (mapper instanceof OwnedRowMapper<?>) {
                return mapper instanceof SingleColumn ? COLUMN : CELLS;
            }
            return OTHER;
        }

        static ResultShape forExtractor(final Object extractor, final boolean multiple) {
            if (extractor instanceof OwnedDatasetExtractor || extractor instanceof OwnedBiDatasetExtractor || extractor instanceof SingleColumn) {
                return multiple ? ROWS : CELLS;
            }
            if (extractor instanceof OwnedResultExtractor<?> || extractor instanceof OwnedBiResultExtractor<?>) {
                return multiple ? RESULT_SETS : ROWS;
            }
            return OTHER;
        }

        boolean hasRows() {
            return this != OTHER && this != COLUMN;
        }

        ResultShape elementShape() {
            return this == RESULT_SETS ? ROWS : CELLS;
        }
    }

    // The default list operation has a fixed mapper and filter. Keep all mutable state local to each read.
    static final OwnedResultExtractor<List<Map<String, Object>>> MAP_ROWS = rs -> collectRows(rs, BiRowFilter.ALWAYS_TRUE, BiRowMapper.TO_MAP,
            Integer.MAX_VALUE);

    // Keep the column ownership of the original reader through the adapter. A lambda alone would
    // leave undelivered handles without an owner if a subsequent read or close failed.
    static <T> BiRowMapper<T> asBiRowMapper(final RowMapper<? extends T> rowMapper) {
        if (rowMapper instanceof final CollectionRowMapper<? extends T> reader) {
            return asBiReader(reader);
        } else if (rowMapper instanceof OwnedColumnMapper) {
            return (SingleColumnOwnedRowMapper<T>) (rs, ignored, collection) -> rowMapper.apply(rs);
        }
        if (rowMapper instanceof BeanMapper) {
            return (BeanBiRowMapper<T>) (rs, ignored) -> rowMapper.apply(rs);
        }
        if (rowMapper instanceof SkippableMapper) {
            return (SkippableBiRowMapper<T>) (rs, ignored) -> rowMapper.apply(rs);
        }
        return (rs, ignored) -> rowMapper.apply(rs);
    }

    // The direct list overloads and ResultExtractor.toList must agree on row ownership. Adapt the
    // callbacks once, without fetching labels for a RowMapper or advancing a zero-limit cursor.
    static <T> ResultExtractor<List<T>> rowCollector(final RowFilter rowFilter, final RowMapper<? extends T> rowMapper, final int limit) {
        final BiRowFilter filter = (rs, ignored) -> rowFilter.test(rs);
        final BiRowMapper<T> mapper = asBiRowMapper(rowMapper);
        final ResultExtractor<List<T>> extractor = rs -> {
            N.checkArgNotNull(rs, cs.rs);
            return limit > 0 && rs.next() ? collectFromCurrentRow(rs, List.of(), filter, mapper, limit, resultRows(mapper, limit)) : new ArrayList<>();
        };
        return withRowOwnership(extractor, mapper);
    }

    static <T> ResultExtractor<List<T>> generatedKeyCollector(final BiRowMapper<? extends T> mapper) {
        return withRowOwnership(rs -> {
            if (!rs.next()) {
                return new ArrayList<>();
            }
            // Some drivers cannot describe an empty key cursor. Only request labels after finding the first key.
            final List<String> labels = Collections.unmodifiableList(JdbcUtil.getGeneratedKeyColumnLabels(rs));
            return collectFromCurrentRow(rs, labels, BiRowFilter.ALWAYS_TRUE, mapper, Integer.MAX_VALUE, resultRows(mapper, Integer.MAX_VALUE));
        }, mapper);
    }

    private static <T> ResultExtractor<List<T>> withRowOwnership(final ResultExtractor<List<T>> extractor, final BiRowMapper<?> mapper) {
        if (mapper instanceof SingleColumn) {
            return (SingleColumnOwnedResultExtractor<List<T>>) extractor::apply;
        }
        if (mapper instanceof BeanMapper) {
            return (BeanResultExtractor<List<T>>) extractor::apply;
        }
        return mapper instanceof OwnedRowMapper<?> ? (OwnedResultExtractor<List<T>>) extractor::apply : extractor;
    }

    static <T> ResultExtractor<List<T>> rowCollector(final BiRowFilter filter, final BiRowMapper<? extends T> mapper, final int limit) {
        if (mapper instanceof SingleColumn) {
            return (SingleColumnOwnedResultExtractor<List<T>>) rs -> collectRows(rs, filter, mapper, limit);
        }
        if (mapper instanceof OwnedRowMapper<?>) {
            return (OwnedResultExtractor<List<T>>) rs -> collectRows(rs, filter, mapper, limit);
        }
        if (mapper instanceof BeanMapper) {
            return (BeanResultExtractor<List<T>>) rs -> collectRows(rs, filter, mapper, limit);
        }
        return rs -> collectRows(rs, filter, mapper, limit);
    }

    /**
     * Reads the rows into a dataset typed by {@code targetClass} and hands it to {@code merger}, as
     * {@code ResultExtractor.toMergedList} does. The handles that neither the merged entities in the result (a collection, a
     * map or an optional of them) nor a failed merge deliver are released.
     */
    static <R> ResultExtractor<R> mergedResult(final Class<?> targetClass, final Map<String, String> prefixAndPropNameMap,
            final Function<? super Dataset, ? extends R> merger) {
        return (BeanResultExtractor<R>) rs -> ResultExtractor.mergeRows(rs, targetClass, prefixAndPropNameMap, merger, JdbcUtil.NOT_CANCELLED);
    }

    // An eager DAO collection owns every mapped row until the whole read succeeds.
    // Use the destination directly. A cursor failure must not strand a partial set.
    static ResultExtractor<Collection<Object>> collectionCollector(final BiRowMapper<?> mapper, final Collection<Object> rows) {
        if (mapper instanceof SingleColumn) {
            return (SingleColumnOwnedResultExtractor<Collection<Object>>) rs -> collectInto(rs, mapper, rows);
        }
        if (mapper instanceof OwnedRowMapper<?>) {
            return (OwnedResultExtractor<Collection<Object>>) rs -> collectInto(rs, mapper, rows);
        }
        if (mapper instanceof BeanMapper) {
            return (BeanResultExtractor<Collection<Object>>) rs -> collectInto(rs, mapper, rows);
        }
        return rs -> collectInto(rs, mapper, rows);
    }

    private static Collection<Object> collectInto(final ResultSet rs, final BiRowMapper<?> mapper, final Collection<Object> rows) throws SQLException {
        return rs.next() ? collectFromCurrentRow(rs, JdbcUtil.getColumnLabels(rs), BiRowFilter.ALWAYS_TRUE, mapper, Integer.MAX_VALUE, rows) : rows;
    }

    // Unlike a BiResultExtractor, row callbacks only need labels when the cursor has a row.
    // Reading metadata up front makes even an empty result fail on drivers that cannot describe it.
    private static <T> List<T> collectRows(final ResultSet rs, final BiRowFilter filter, final BiRowMapper<? extends T> mapper, final int limit)
            throws SQLException {
        N.checkArgNotNull(rs, cs.rs);
        // Like the RowMapper twin: a non-positive limit reads nothing. A negative one used to consume a row first.
        if (limit <= 0 || !rs.next()) {
            return new ArrayList<>();
        }

        return collectFromCurrentRow(rs, JdbcUtil.getColumnLabels(rs), filter, mapper, limit, resultRows(mapper, limit));
    }

    // The extractor can finish before the cursor or statement close fails. Carry borrowed identities with that
    // particular result, never on a reusable mapper. Removing a row from a delivered list must not retain its handles.
    static final class MixedRows<T> extends ArrayList<T> {
        private static final long serialVersionUID = 1L;
        private transient List<WeakReference<Object>> borrowed;

        void remember(final Collection<?> handles) {
            borrowed = new ArrayList<>(handles.size());
            for (final Object handle : handles) {
                borrowed.add(new WeakReference<>(handle));
            }
        }

        void protect(final JdbcUtil.ResultCleanup cleanup) {
            if (borrowed != null) {
                for (final WeakReference<Object> handle : borrowed) {
                    cleanup.borrowHandle(handle.get());
                }
            }
        }
    }

    private static <T> List<T> resultRows(final BiRowMapper<?> mapper, final int limit) {
        return mapper instanceof MixedColumns ? new MixedRows<>() : newResultList(limit);
    }

    private static <T, C extends Collection<T>> C collectFromCurrentRow(final ResultSet rs, final List<String> labels, final BiRowFilter filter,
            final BiRowMapper<? extends T> mapper, int limit, final C rows) throws SQLException {
        return collectFromCurrentRow(rs, labels, filter, mapper, limit, rows, JdbcUtil.NOT_CANCELLED);
    }

    private static <T, C extends Collection<T>> C collectFromCurrentRow(final ResultSet rs, final List<String> labels, final BiRowFilter filter,
            final BiRowMapper<? extends T> mapper, final int limit, final C rows, final BooleanSupplier cancelled) throws SQLException {
        if (!(mapper instanceof BeanMapper)) {
            return collectMappedRows(rs, labels, filter, mapper, limit, rows, cancelled, null);
        }

        // A later row, a failed close or an abandoned prefetch can lose rows that are already mapped. Capture the
        // mapper's actual handle identities, including partial rows, without walking beans or invoking user getters.
        final JdbcUtil.ResultCapture capture = JdbcUtil.ResultCapture.claimBeans();
        try (var projection = BatchProjection.captureHandles(rs, capture)) {
            final C collected = collectMappedRows(rs, labels, filter, mapper, limit, rows, cancelled, projection);
            capture.releaseRejectedBeans();
            return collected;
        } catch (final Throwable failure) { // NOSONAR - also undeclared driver and callback failures
            capture.beansFailed(failure);
            throw failure;
        } finally {
            capture.beansCollected();
        }
    }

    private static <T, C extends Collection<T>> C collectMappedRows(final ResultSet rs, final List<String> labels, final BiRowFilter filter,
            final BiRowMapper<? extends T> mapper, int limit, final C rows, final BooleanSupplier cancelled, final BatchProjection projection)
            throws SQLException {
        final CollectingRowMapper<? extends T> reader = mapper instanceof final CollectingRowMapper<? extends T> builtIn ? builtIn : null;
        final ResultShape element = reader != null && !(mapper instanceof SingleColumn) ? ResultShape.CELLS : ResultShape.forMapper(mapper);
        final boolean multiColumn = element == ResultShape.CELLS;
        // Pass the collection scope only to its own mapper. A filter may map an independent row on this thread.
        // A mixed single-column mapper still needs to remember which values its custom getters lent, even though
        // each mapped value is one cell and must not be traversed as a row.
        JdbcUtil.ResultCleanup cleanup = multiColumn || mapper instanceof MixedColumns ? new JdbcUtil.ResultCleanup(null) : null;
        JdbcUtil.ResultCapture capture = element == ResultShape.OTHER ? null : JdbcUtil.ResultCapture.begin(multiColumn ? 0 : 1);
        if (multiColumn) {
            cleanup.capture = capture;
        }
        final BatchProjection.ReadScope batchRead = element == ResultShape.OTHER ? BatchProjection.beginCollection(rs) : null;
        // A set can decline an equal bean, whose handles then reach nobody. An ArrayList keeps every bean.
        final boolean settlesBeans = projection != null && rows.getClass() != ArrayList.class;
        T pending = null;
        Throwable failure = null;
        try {
            do {
                if (filter.test(rs, labels)) {
                    JdbcUtil.throwIfCancelled(cancelled);
                    if (projection != null) {
                        projection.expectBean();
                    }
                    // A comparator or custom collection can reject an already mapped row.
                    pending = reader == null ? mapper.apply(rs, labels) : reader.read(rs, labels, cleanup);
                    final boolean added = rows.add(pending);
                    if (settlesBeans) {
                        projection.settleBean(added);
                    }
                    if (!added && (multiColumn || element == ResultShape.COLUMN && JdbcUtil.isResultHandle(unwrapHolders(pending)))) {
                        if (cleanup == null) {
                            cleanup = new JdbcUtil.ResultCleanup(null);
                        }
                        final T rejected = pending;
                        pending = null;
                        cleanup.discardRow(rejected, element);
                    } else if (capture != null) {
                        if (!multiColumn) {
                            capture.cell(0, pending);
                        } else if (!capture.capturedRow(pending)) {
                            // A wrapper or custom row requires inspecting the actual result after delivery succeeds.
                            cleanup.capture = null;
                            capture = null;
                        }
                    }
                    pending = null;
                    limit--;
                }
            } while (limit > 0 && nextListRow(rs, cancelled));
            if (capture != null) {
                capture.complete(rows);
            }
            return rows;
        } catch (final Throwable readFailure) { // NOSONAR - a later row or cursor advance can fail after a handle was read
            failure = readFailure;
            throw readFailure;
        } finally {
            try {
                if (cleanup != null || failure != null && element != ResultShape.OTHER) {
                    if (cleanup == null) {
                        cleanup = new JdbcUtil.ResultCleanup(failure);
                    }
                    cleanup.finishRead(rows, pending, multiColumn ? ResultShape.ROWS : ResultShape.CELLS, failure);
                }
            } finally {
                if (batchRead != null) {
                    batchRead.finish(failure);
                }
            }
        }
    }

    /**
     * Resolves the column getters shared by the row mapper and extractor builders.
     *
     * @param columnCount the number of columns in the result set
     * @param configuredColumnGetters getters keyed by 1-based JDBC index, with the default getter at key zero
     * @return a zero-based array in result-set order, with the default getter in each unconfigured position
     * @throws IllegalArgumentException if a configured index exceeds the column count
     */
    private static ColumnGetter<?>[] initColumnGetter(final int columnCount, final Map<Integer, ColumnGetter<?>> configuredColumnGetters) {
        final ColumnGetter<?>[] getters = new ColumnGetter<?>[columnCount];
        // Fill the defaults once. Probing the map for every column boxes indexes above the Integer cache range.
        N.fill(getters, configuredColumnGetters.get(0));

        for (final Map.Entry<Integer, ColumnGetter<?>> entry : configuredColumnGetters.entrySet()) {
            final int index = entry.getKey();
            if (index > columnCount) {
                final List<Integer> missing = configuredColumnGetters.keySet().stream().filter(it -> it > columnCount).sorted().toList();
                throw new IllegalArgumentException("ColumnGetters for column indexes " + missing + " are not found in ResultSet column count: " + columnCount);
            }

            if (index != 0) {
                getters[index - 1] = entry.getValue();
            }
        }

        return getters;
    }

    // The getters a RowMapper builder configured, resolved once per column count. A getter can map another result set and replace
    // the cached array, so callers use the returned one for the entire row, including its width.
    private static final class ResolvedGetters {
        private final Map<Integer, ColumnGetter<?>> configured;
        private final ResultSetLayout layout = new ResultSetLayout();
        private ColumnGetter<?>[] getters;

        ResolvedGetters(final Map<Integer, ColumnGetter<?>> configured) {
            this.configured = configured;
        }

        ColumnGetter<?>[] get(final ResultSet rs) throws SQLException {
            if (!layout.isBoundTo(rs)) {
                final int columnCount = JdbcUtil.getColumnCount(rs);

                if (!layout.bindIfSameLayout(rs, columnCount)) {
                    getters = initColumnGetter(columnCount, configured);
                    layout.bind(rs, columnCount);
                }
            }

            return getters;
        }
    }

    /**
     * Unwrapped parameter value and its resolved JDBC binding type produced by {@link #unwrapBuiltInHolder(Object, Type)}.
     *
     * @param value the unwrapped parameter value, possibly {@code null}
     * @param type the resolved {@link Type} to bind {@code value} with
     */
    record UnwrappedParameter(Object value, Type<Object> type) {
    }

    /**
     * Recursively unwraps built-in holder wrappers ({@link java.util.Optional}, {@code u.Optional},
     * {@code u.Nullable}, {@code Holder}) only when the runtime value matches the declared built-in holder
     * {@code Type}. If the unwrapped value is an {@link InputStream} or {@link Reader} whose resolved type
     * is the built-in {@link ObjectType}, upgrades the binding type to the corresponding built-in stream or
     * reader type so JDBC stream binding and repeated-stream replay apply consistently.
     *
     * @param value the parameter value, possibly {@code null}
     * @param type the declared {@link Type} for {@code value}
     * @return the unwrapped value and effective binding type
     * @throws IllegalArgumentException if a {@code Holder} contains itself, directly or through other holders
     */
    @SuppressWarnings("unchecked")
    static UnwrappedParameter unwrapBuiltInHolder(final Object value, final Type<?> type) {
        Object currentValue = value;
        Type<?> currentType = type;
        Object firstHolder = null;
        IdentityHashMap<Object, Boolean> seenHolders = null;

        while (isBuiltInHolder(currentType, currentValue)) {
            final Type<?> elementType = currentType.elementType();
            if (elementType == null) {
                break;
            }
            // Only mutable holders can form cycles. A single holder needs no identity map,
            // even when it is nested inside several immutable wrappers.
            if (currentValue instanceof com.landawn.abacus.util.Holder<?>) {
                if (firstHolder == null) {
                    firstHolder = currentValue;
                } else {
                    seenHolders = rememberNestedHolder(firstHolder, currentValue, seenHolders);
                    if (seenHolders == null) {
                        throw new IllegalArgumentException("Cyclic Holder reference detected while resolving parameter value");
                    }
                }
            }
            currentValue = unwrapHolderValue(currentValue);
            // WHY: When a built-in holder's elementType is the untyped ObjectType (raw Optional/Nullable/Holder
            // or Optional<Object>/Holder<Object>), keeping ObjectType drops the runtime value's registered Type
            // (including custom stream Types, SQLArrayType, Timestamp overflow guards, and nested holders).
            // Re-resolving via runtimeParameterType restores parity with unwrapped values while keeping
            // null values on ObjectType (so typed null binding still works).
            if (currentValue != null && elementType.getClass() == ObjectType.class) {
                currentType = JdbcUtil.runtimeParameterType(currentValue);
            } else {
                currentType = elementType;
            }
        }

        // WHY: An unwrapped (or directly typed) InputStream/Reader whose target type is the built-in ObjectType
        // (e.g., Optional<Object>, Holder<Closeable>, or raw Optional) would otherwise route through
        // ObjectType.set -> stmt.setObject(...), bypassing JDBC stream binding and repeated-stream replay.
        if (currentValue != null && currentType != null && currentType.getClass() == ObjectType.class) {
            if (currentValue instanceof InputStream) {
                currentType = INPUT_STREAM_TYPE;
            } else if (currentValue instanceof Reader) {
                currentType = READER_TYPE;
            }
        }

        return new UnwrappedParameter(currentValue, (Type<Object>) currentType);
    }

    /**
     * Binds a value with its declared JDBC type, preventing lossy overflow in conversions to {@link Timestamp}
     * and {@link Date}. Built-in {@code LocalDateTime} and {@code LocalDate} bindings fall back directly to
     * JDBC 4.2 {@code setObject} when a value lies outside {@link Timestamp} or {@link Date} range (skipping
     * the lossy retry), while conversions that require {@link Timestamp} fail fast with an
     * {@link IllegalArgumentException}. If {@code type} is {@code null}, binds via {@code statement.setObject}.
     * Custom types retain their own conversion rules.
     *
     * @param <T> the parameter type
     * @param statement the statement to bind
     * @param index the one-based parameter index
     * @param type the JDBC binding, or {@code null} to fall back to {@code statement.setObject}
     * @param value the parameter value, possibly {@code null}
     * @throws IllegalArgumentException if a required conversion would overflow, or a {@code Holder} value contains itself
     * @throws SQLException if the driver rejects the value
     */
    @Internal
    public static <T> void setTypedParameter(final PreparedStatement statement, final int index, final Type<T> type, final T value) throws SQLException {
        if (needsHolderUnwrap(value, type)) {
            final UnwrappedParameter unwrapped = unwrapBuiltInHolder(value, type);
            setUnwrappedTypedParameter(statement, index, unwrapped.type(), unwrapped.value());
        } else {
            setUnwrappedTypedParameter(statement, index, type, value);
        }
    }

    static <T> void setTypedParameter(final CallableStatement statement, final String name, final Type<T> type, final T value) throws SQLException {
        if (needsHolderUnwrap(value, type)) {
            final UnwrappedParameter unwrapped = unwrapBuiltInHolder(value, type);
            setUnwrappedTypedParameter(statement, name, unwrapped.type(), unwrapped.value());
        } else {
            setUnwrappedTypedParameter(statement, name, type, value);
        }
    }

    static boolean needsHolderUnwrap(final Object value, final Type<?> type) {
        return value != null && type != null
                && (isBuiltInHolder(type, value) || (type.getClass() == ObjectType.class && (value instanceof InputStream || value instanceof Reader)));
    }

    @SuppressWarnings("unchecked")
    static void setUnwrappedTypedParameter(final PreparedStatement statement, final int index, final Type<?> type, final Object value) throws SQLException {
        if (canUseTypeBinding(type, value)) {
            ((Type<Object>) type).set(statement, index, value);
        } else {
            statement.setObject(index, value);
        }
    }

    @SuppressWarnings("unchecked")
    static void setUnwrappedTypedParameter(final CallableStatement statement, final String name, final Type<?> type, final Object value) throws SQLException {
        if (canUseTypeBinding(type, value)) {
            ((Type<Object>) type).set(statement, name, value);
        } else {
            statement.setObject(name, value);
        }
    }

    private static boolean isBuiltInHolder(final Type<?> type, final Object value) {
        if (value == null || type == null) {
            return false;
        }

        final Class<?> typeClass = type.getClass();
        // WHY: Custom handlers may deliberately encode their wrapper differently, and each built-in holder Type
        // must only match its own wrapper class so mismatched values fall through to type.set(...) and fail with
        // the declared Type's ClassCastException rather than unwrapping a different holder or casting to Holder.
        return (typeClass == JdkOptionalType.class && value instanceof java.util.Optional<?>)
                || (typeClass == OptionalType.class && value instanceof com.landawn.abacus.util.u.Optional<?>)
                || (typeClass == NullableType.class && value instanceof com.landawn.abacus.util.u.Nullable<?>)
                || (typeClass == HolderType.class && value instanceof com.landawn.abacus.util.Holder<?>);
    }

    private static Object unwrapHolderValue(final Object value) {
        if (value instanceof final java.util.Optional<?> optional) {
            return optional.orElse(null);
        } else if (value instanceof final com.landawn.abacus.util.u.Optional<?> optional) {
            return optional.orElseNull();
        } else if (value instanceof final com.landawn.abacus.util.u.Nullable<?> nullable) {
            return nullable.orElseNull();
        }
        return ((com.landawn.abacus.util.Holder<?>) value).value();
    }

    static boolean isHolderClass(final Class<?> type) {
        return type == java.util.Optional.class || type == com.landawn.abacus.util.u.Optional.class || type == com.landawn.abacus.util.u.Nullable.class
                || type == com.landawn.abacus.util.Holder.class;
    }

    static Type<?> holderElementType(Type<?> type) {
        while (isHolderClass(type.javaType())) {
            final Type<?> nested = type.elementType();
            if (nested == null || nested == type) {
                break;
            }
            type = nested;
        }
        return type;
    }

    // Keep the first mutable holder in the caller's local variable. Return null for a cycle,
    // otherwise remember only the additional holders by identity.
    private static IdentityHashMap<Object, Boolean> rememberNestedHolder(final Object first, final Object current, IdentityHashMap<Object, Boolean> seen) {
        if (current == first) {
            return null;
        }
        if (seen == null) {
            seen = new IdentityHashMap<>(2);
        }
        return seen.put(current, Boolean.TRUE) == null ? seen : null;
    }

    // Compare locator identities inside the holders on both sides of a merge or batch read.
    // Only mutable Holder instances can form a cycle.
    static Object unwrapHolders(final Object value) {
        return unwrapHolders(value, true);
    }

    // Capturing a result during extraction must stop at a mutable holder. The value it
    // contains can still change before the cursor closes and the caller receives it.
    static Object unwrapHolders(Object value, final boolean unwrapMutable) {
        Object firstHolder = null;
        IdentityHashMap<Object, Boolean> holders = null;
        while (value instanceof java.util.Optional<?> || value instanceof com.landawn.abacus.util.u.Optional<?>
                || value instanceof com.landawn.abacus.util.u.Nullable<?> || value instanceof com.landawn.abacus.util.Holder<?>) {
            if (value instanceof com.landawn.abacus.util.Holder<?>) {
                if (!unwrapMutable) {
                    return value;
                }
                if (firstHolder == null) {
                    firstHolder = value;
                } else {
                    holders = rememberNestedHolder(firstHolder, value, holders);
                    if (holders == null) {
                        return null;
                    }
                }
            }
            value = unwrapHolderValue(value);
        }
        return value;
    }

    private static boolean canUseTypeBinding(final Type<?> type, final Object value) {
        // WHY: A null type cannot invoke type.set(...), so fall back to statement.setObject(...) instead of throwing NPE.
        if (type == null) {
            return false;
        }
        if (value == null) {
            return true;
        }

        // The built-in LocalDateTime type first tries JDBC 4.2 setObject and retries with Timestamp
        // on SQLException. Keep the native call for extreme values but skip the lossy retry.
        if (value instanceof final LocalDateTime local && type.getClass() == LocalDateTimeType.class) {
            return inTimestampRange(local);
        }

        // WHY: Like LocalDateTimeType, LocalDateType first tries JDBC 4.2 setObject and retries with java.sql.Date
        // on SQLException. Returning false for out-of-range LocalDate keeps native JDBC 4.2 setObject while skipping the lossy retry.
        if (value instanceof final LocalDate localDate && type.getClass() == LocalDateType.class) {
            return inSqlDateRange(localDate);
        }

        final boolean valid;
        if (value instanceof final Instant instant && type.getClass() == InstantType.class) {
            valid = inTimestampRange(instant);
        } else if (value instanceof final OffsetDateTime offset && type.getClass() == OffsetDateTimeType.class) {
            valid = inTimestampRange(offset.toInstant());
        } else if (value instanceof final ZonedDateTime zoned && type.getClass() == ZonedDateTimeType.class) {
            valid = inTimestampRange(zoned.toInstant());
        } else if (value instanceof final java.util.Date date && !(date instanceof Timestamp) && type.getClass() == JUDateType.class) {
            valid = date.getTime() >= MIN_TIMESTAMP_MILLIS;
        } else if (value instanceof final Calendar calendar && (type.getClass() == CalendarType.class || type.getClass() == GregorianCalendarType.class)) {
            valid = calendar.getTimeInMillis() >= MIN_TIMESTAMP_MILLIS;
        } else if (value instanceof final javax.xml.datatype.XMLGregorianCalendar xml && type.getClass() == XMLGregorianCalendarType.class) {
            valid = inTimestampRange(xml);
        } else {
            return true;
        }

        N.checkArgument(valid, "Value is outside the range of java.sql.Timestamp");
        return true;
    }

    static boolean inSqlDateRange(final LocalDate value) {
        final int year = value.getYear();
        // Even allowing for leap years and zone offsets, all ordinary dates fit in java.sql.Date.
        if (Math.abs(year) < 290_000_000) {
            return true;
        }
        // Fast reject dates well beyond 64-bit millisecond bounds (approx. -292,269,054 .. +292,278,994).
        if (Math.abs(year) > 293_000_000) {
            return false;
        }

        // WHY GregorianCalendar instead of Date.toLocalDate(): java.sql.Date.valueOf(LocalDate) delegates to
        // java.util.Date(int, int, int), which silently wraps 64-bit milliseconds for extreme years, while
        // java.sql.Date.toLocalDate() uses getYear() which drops the BCE era sign (turning -290_000_000 into
        // +290_000_001). Reading ERA + YEAR/MONTH/DAY from GregorianCalendar preserves BCE/ISO year numbering
        // (BC year n == ISO year 1 - n) and catches exact 64-bit millisecond overflow in both directions.
        final GregorianCalendar calendar = new GregorianCalendar();
        calendar.setTimeInMillis(Date.valueOf(value).getTime());
        final int resolvedYear = calendar.get(Calendar.ERA) == GregorianCalendar.BC ? 1 - calendar.get(Calendar.YEAR) : calendar.get(Calendar.YEAR);
        return resolvedYear == year && calendar.get(Calendar.MONTH) + 1 == value.getMonthValue()
                && calendar.get(Calendar.DAY_OF_MONTH) == value.getDayOfMonth();
    }

    private static boolean inTimestampRange(final javax.xml.datatype.XMLGregorianCalendar value) {
        final java.math.BigInteger year = value.getEonAndYear();
        if (year == null || year.abs().compareTo(java.math.BigInteger.valueOf(290_000_000L)) < 0) {
            return true;
        }
        // GregorianCalendar can silently wrap even before Timestamp sees the milliseconds.
        if (year.abs().compareTo(java.math.BigInteger.valueOf(293_000_000L)) > 0) {
            return false;
        }
        final GregorianCalendar calendar = value.toGregorianCalendar();
        final long millis = calendar.getTimeInMillis();
        calendar.setTimeInMillis(millis);
        final int resolved = calendar.get(Calendar.ERA) == GregorianCalendar.BC ? -calendar.get(Calendar.YEAR) : calendar.get(Calendar.YEAR);
        return resolved == year.intValue() && millis >= MIN_TIMESTAMP_MILLIS;
    }

    static boolean inTimestampRange(final Instant value) {
        return !value.isBefore(MIN_TIMESTAMP) && !value.isAfter(MAX_TIMESTAMP);
    }

    static boolean inTimestampRange(final LocalDateTime value) {
        // Even allowing for leap years and zone offsets, all ordinary dates are safely representable.
        if (Math.abs(value.getYear()) < 290_000_000) {
            return true;
        }

        // Timestamp.valueOf uses the default time zone and GregorianCalendar's Julian dates before
        // the calendar cutover. A proleptic-ISO conversion would misplace the lower bound by millennia.
        final boolean lower = value.getYear() < 0;
        final GregorianCalendar calendar = new GregorianCalendar();
        calendar.setTimeInMillis(lower ? MIN_TIMESTAMP_MILLIS : Long.MAX_VALUE);
        final int year = calendar.get(Calendar.YEAR);
        final LocalDateTime limit = LocalDateTime.of(lower ? 1 - year : year, calendar.get(Calendar.MONTH) + 1, calendar.get(Calendar.DAY_OF_MONTH),
                calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE), calendar.get(Calendar.SECOND), lower ? 0 : MAX_TIMESTAMP.getNano());

        return lower ? !value.isBefore(limit) : !value.isAfter(limit);
    }

    static BeanInfo requireEntityInfo(final Class<?> entityClass) {
        N.checkArgNotNull(entityClass, cs.entityClass);
        N.checkArgument(Beans.isBeanClass(entityClass), "{} is not a valid entity class with getter/setter methods", entityClass);
        return ParserUtil.getBeanInfo(entityClass);
    }

    private static Map<String, String> copyPrefixes(final Map<String, String> prefixes) {
        // A driver can change the case of a join alias. Preserve a caller's case-insensitive comparator
        // when taking the snapshot so the mapped column still resolves after the driver normalizes it.
        return prefixes instanceof SortedMap<String, String> sorted ? new TreeMap<>(sorted) : new HashMap<>(prefixes);
    }

    // Prefer an exact property over a column alias. A missing label has no mapping and uses the default reader.
    private static PropInfo directProperty(final BeanInfo entityInfo, final Map<String, String> columnToPropNameMap, final String label) {
        if (label == null) {
            return null;
        }

        final PropInfo property = entityInfo.getPropInfo(label);
        if (property != null) {
            return property;
        }

        final String fieldName = mappedPropertyName(columnToPropNameMap, label);
        return Strings.isEmpty(fieldName) ? null : entityInfo.getPropInfo(fieldName);
    }

    private static void setBeanProperty(final Object bean, final PropInfo property, final int column, final Object value, final ColumnGetter<?> getter,
            final BatchProjection.Row row) throws SQLException {
        setBeanProperty(bean, null, null, property, column, value, getter, row);
    }

    private static void setBeanProperty(final Object bean, final BeanInfo entityInfo, final String path, final PropInfo property, final int column,
            final Object value, final ColumnGetter<?> getter, final BatchProjection.Row row) throws SQLException {
        if (value == null || property.clazz.isInstance(value) || !JdbcUtil.isResultHandle(value)) {
            assignBeanProperty(bean, entityInfo, path, property, row == null ? value : row.read(column, value, getter));
            return;
        }

        // An Optional<Clob> retains its locator, an Optional<Reader> needs it until close,
        // and an Optional<Integer> needs only its text. The same distinction applies to bare values.
        final boolean owned = BatchProjection.ownsHandle(property, getter, value);
        final Type<?> target = holderElementType(property.type);
        final Class<?> dest = target.javaType();
        final boolean container = Collection.class.isAssignableFrom(dest) || Object[].class.isAssignableFrom(dest);
        // A compatible collection or array wraps the locator itself as its sole element.
        // Materializing a Clob first would lose the locator even for List<Object>.
        final Type<?> element = container ? target.elementType() : null;
        final boolean acceptsLocator = container && (element == null || element.javaType().isInstance(value));
        final Object input;
        if (value instanceof final Blob blob && dest == byte[].class) {
            input = JdbcUtil.materializeBlob(blob, owned);
        } else if (value instanceof final Clob clob && !dest.isInstance(value) && !acceptsLocator && !Reader.class.isAssignableFrom(dest)) {
            // ClobType.stringOf frees even a borrowed locator, including on numeric conversions.
            input = JdbcUtil.materializeClob(clob, owned);
        } else if (value instanceof Clob && Reader.class.isAssignableFrom(dest) || value instanceof Blob && InputStream.class.isAssignableFrom(dest)) {
            final AutoCloseable stream = openLobStream(value, target, owned);
            try {
                assignBeanProperty(bean, entityInfo, path, property, row == null ? stream : row.read(column, stream, getter));
                if (row != null && stream != null) {
                    // Even when the locator is borrowed, the mapper opened this stream.
                    row.handle(property, stream, true, false);
                }
            } catch (final Throwable failure) {
                throw JdbcFailures.rethrow(JdbcFailures.closeAndMerge(stream, failure));
            }
            return;
        } else {
            // SQLXML and Array conversions do not free their input. A failed Blob conversion
            // also leaves it open. Inspect the actual converted value before transferring ownership.
            Throwable failure = null;
            boolean transferred = false;
            try {
                final Object assigned = container || isHolderClass(property.clazz) ? N.convert(value, property.type) : value;
                final Object content = assigned == value ? null : unwrapHolders(assigned);
                final boolean wrapped = content == value
                        || content instanceof final Collection<?> items && items.size() == 1 && items.iterator().next() == value
                        || content instanceof final Object[] array && array.length == 1 && array[0] == value;
                assignBeanProperty(bean, entityInfo, path, property, row == null ? assigned : row.read(column, assigned, getter));
                if (row != null && wrapped && content != value) {
                    // Row.read already tracks bare locators and optionals. Do not inspect arbitrary
                    // collection-valued getters or assume the mapper owns their elements.
                    row.handle(property, value, owned, BatchProjection.lendsHandle(property, getter));
                }
                transferred = wrapped;
            } catch (final Throwable ex) {
                failure = ex;
                throw ex;
            } finally {
                if (owned && !transferred) {
                    if (row != null) {
                        row.untrack(value);
                    }
                    JdbcUtil.releaseUndeliveredHandle(value, failure);
                }
            }
            return;
        }
        assignBeanProperty(bean, entityInfo, path, property, row == null ? input : row.read(column, input, getter));
    }

    private static void assignBeanProperty(final Object bean, final BeanInfo entityInfo, final String path, final PropInfo property, final Object value) {
        if (path != null) {
            entityInfo.setPropValue(bean, path, value);
        } else {
            property.setPropValue(bean, value);
        }
    }

    private static AutoCloseable openLobStream(final Object value, final Type<?> target, final boolean owned) throws SQLException {
        // The standard adapters release an owned locator on open failure or stream close. A
        // borrowed locator supplies only its stream. Acquire before adapting to a concrete class
        // so rejection of an unsupported stream type cannot strand an owned locator.
        final Class<?> dest = target.javaType();
        final AutoCloseable opened;
        if (value instanceof final Clob clob) {
            final Reader reader = owned ? N.convert(clob, Reader.class) : clob.getCharacterStream();
            if (reader == null || dest.isInstance(reader)) {
                return reader;
            }
            if (dest == java.io.BufferedReader.class) {
                return new java.io.BufferedReader(reader);
            }
            if (dest == java.io.PushbackReader.class || dest == java.io.FilterReader.class) {
                return new java.io.PushbackReader(reader);
            }
            opened = reader;
        } else {
            final InputStream stream = owned ? N.convert(value, InputStream.class) : ((Blob) value).getBinaryStream();
            if (stream == null || dest.isInstance(stream)) {
                return stream;
            }
            if (dest == java.io.BufferedInputStream.class || dest == java.io.FilterInputStream.class) {
                return new java.io.BufferedInputStream(stream);
            }
            if (dest == java.io.PushbackInputStream.class) {
                return new java.io.PushbackInputStream(stream);
            }
            if (dest == java.io.DataInputStream.class) {
                return new java.io.DataInputStream(stream);
            }
            opened = stream;
        }
        // The remaining supported concrete types hold an independent copy of the content.
        return JdbcFailures.useAndClose(opened, input -> (AutoCloseable) N.convert(input, target));
    }

    private static String mappedPropertyName(final Map<String, String> columnToPropNameMap, final String label) {
        final String name = columnToPropNameMap.get(label);
        return Strings.isEmpty(name) ? columnToPropNameMap.get(label.toLowerCase(Locale.ROOT)) : name;
    }

    private static Type<?>[] directColumnTypes(final Class<?> entityClass, final String[] columnLabels) {
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(entityClass);
        final Map<String, String> columnToPropNameMap = JdbcUtil.getColumnToPropNameMap(entityClass);
        final Type<?>[] types = new Type<?>[columnLabels.length];
        int i = 0;
        for (final String label : columnLabels) {
            final PropInfo property = directProperty(entityInfo, columnToPropNameMap, label);
            types[i++] = property == null ? null : property.dbType;
        }

        return types;
    }

    private static PropInfo findUniqueTablePrefixProp(final BeanInfo info, final String prefix) {
        PropInfo match = null;
        for (final PropInfo candidate : info.propInfoList) {
            if (prefix.equals(candidate.tablePrefix.orElseNull())) {
                if (match != null) {
                    return null;
                }
                match = candidate;
            }
        }
        return match;
    }

    // Resolves each prefix as RowDataset does (direct property, unique @Table(alias), then plural inference) while preserving
    // the generic type arguments of nested beans. Like BiRowMapper, and unlike RowDataset, the configured prefix map applies
    // to the first segment only, and only if that segment names no property.
    private static PropInfo resolveNestedPropertyPath(final BeanInfo currentInfo, final String label, final int start,
            final Map<String, String> configuredPrefixes, final List<String> columnLabelList) {
        final String segment = label.substring(start);
        if (start > 0) {
            final PropInfo direct = currentInfo.getPropInfo(segment);
            if (direct != null) {
                return direct;
            }
        }

        final int dot = segment.indexOf('.');
        if (dot <= 0 || dot >= segment.length() - 1) {
            return null;
        }

        final String prefix = segment.substring(0, dot);
        PropInfo prop = currentInfo.getPropInfo(prefix);
        if (prop == null && start == 0 && N.notEmpty(configuredPrefixes)) {
            final String mappedPropName = configuredPrefixes.get(prefix);
            if (Strings.isNotEmpty(mappedPropName)) {
                prop = currentInfo.getPropInfo(mappedPropName);
            }
        }
        if (prop == null) {
            prop = findUniqueTablePrefixProp(currentInfo, prefix);
        }
        if (prop == null) {
            final String parent = label.substring(0, start);
            final List<String> siblings = start == 0 ? columnLabelList
                    : columnLabelList.stream().filter(name -> name != null && name.startsWith(parent)).map(name -> name.substring(start)).toList();
            final String rewritten = JdbcUtil.checkPrefix(currentInfo, segment, null, siblings);
            final int rewrittenDot = rewritten.indexOf('.');
            if (rewrittenDot > 0) {
                prop = currentInfo.getPropInfo(rewritten.substring(0, rewrittenDot));
            }
        }
        if (prop == null) {
            return null;
        }

        final Type<?> childType = prop.type.isCollection() ? prop.type.elementType() : prop.type;
        if (childType == null || !childType.isBean()) {
            return null;
        }
        return resolveNestedPropertyPath(ParserUtil.getBeanInfo(childType.reflectType()), label, start + dot + 1, null, columnLabelList);
    }

    private static Type<?>[] resolveRowExtractorColumnTypes(final Class<?> entityClassForFetch, final BeanInfo entityInfo, final List<String> columnLabelList,
            final Map<String, String> configuredPrefixes) {
        final Map<String, String> columnToPropNameMap = JdbcUtil.getColumnToPropNameMap(entityClassForFetch);
        final Type<?>[] resolvedColumnTypes = new Type<?>[columnLabelList.size()];
        int index = 0;

        for (final String label : columnLabelList) {
            final PropInfo property = typedColumnProperty(entityInfo, columnToPropNameMap, label, columnLabelList, configuredPrefixes);
            resolvedColumnTypes[index++] = property == null ? null : property.dbType;
        }

        return resolvedColumnTypes;
    }

    // The property whose type reads the column into a Dataset typed by the entity class; null if the driver's value is taken as is.
    static PropInfo typedColumnProperty(final BeanInfo entityInfo, final Map<String, String> columnToPropNameMap, final String label,
            final List<String> columnLabelList, final Map<String, String> configuredPrefixes) {
        PropInfo property = directProperty(entityInfo, columnToPropNameMap, label);
        if (property == null && label != null) {
            property = resolveNestedPropertyPath(entityInfo, label, 0, configuredPrefixes, columnLabelList);
            if (property == null) {
                final String mapped = mappedPropertyName(columnToPropNameMap, label);
                if (Strings.isNotEmpty(mapped)) {
                    property = JdbcUtil.getSubPropInfo(entityInfo.clazz, mapped);
                }
            }
        }
        return property;
    }

    // Marks the columns whose Type can return a handle it still owns. Returns null if there is none, as for most entities.
    private static boolean[] lendingColumns(final Type<?>[] types) {
        boolean[] lending = null;
        for (int i = 0; i < types.length; i++) {
            if (canLendHandle(types[i])) {
                if (lending == null) {
                    lending = new boolean[types.length];
                }
                lending[i] = true;
            }
        }
        return lending;
    }

    // The built-in readers of the common number and date classes that are not final. Compared by the exact class: an application
    // Type can extend one of them, or declare the same Java type, and still return a subclass of it that is a JDBC handle.
    private static final Set<Class<?>> PLAIN_VALUE_READERS = Set.of(BigDecimalType.class, BigIntegerType.class, DateType.class, TimeType.class,
            TimestampType.class, JUDateType.class);

    // A value of a final class such as String or Integer is no JDBC handle, and neither is what the readers above return, so rows
    // need not be searched for one. Any other class can have a subclass that is one (oracle.sql.Datum has ARRAY, BLOB and CLOB).
    private static boolean canLendHandle(final Type<?> type) {
        if (type == null || ownsTypeHandles(type)) {
            return false;
        }
        final Type<?> reader = builtInHolderElementReader(type);
        if (reader != null && PLAIN_VALUE_READERS.contains(reader.getClass())) {
            return false;
        }
        final Class<?> target = holderElementType(type).javaType();
        if (!Modifier.isFinal(target.getModifiers())) {
            return true;
        }
        return isHolderClass(target) || ResultSet.class.isAssignableFrom(target) || Blob.class.isAssignableFrom(target) || Clob.class.isAssignableFrom(target)
                || java.sql.Array.class.isAssignableFrom(target) || java.sql.SQLXML.class.isAssignableFrom(target);
    }

    // Reads typed columns into outputRow, recording any borrowed handle returned by a custom Type in cleanup.
    // Release owned handles of this row, including a value the output array rejected. Never free untouched
    // slots of a reused array or handles lent by an application Type.
    private static JdbcUtil.ResultCleanup readTypedColumns(final ResultSet rs, final Type<?>[] types, final boolean[] lending, final Object[] outputRow,
            JdbcUtil.ResultCleanup cleanup) throws SQLException {
        int i = 0;
        Object pending = null;
        try {
            for (; i < types.length; i++) {
                final Type<?> type = types[i];
                pending = type == null ? JdbcUtil.getColumnValue(rs, i + 1) : type.get(rs, i + 1);
                if (lending != null && lending[i]) {
                    final Object handle = unwrapHolders(pending);
                    if (JdbcUtil.isResultHandle(handle)) {
                        if (cleanup == null) {
                            cleanup = new JdbcUtil.ResultCleanup(null);
                        }
                        cleanup.borrowHandle(handle);
                    }
                }
                // A caller may pass a narrower array such as String[]. Keep the fetched handle until the store succeeds.
                outputRow[i] = pending;
                pending = null;
            }
            return cleanup;
        } catch (final Throwable failure) { // NOSONAR - do not touch unwritten slots of a reused array
            releasePartialRow(outputRow, i, pending, lending, cleanup, failure);
            throw failure;
        }
    }

    // The output array can be reused or oversized. Only this read's prefix and rejected value belong to us.
    private static void releasePartialRow(final Object[] outputRow, final int i, final Object pending, final boolean[] lending,
            final JdbcUtil.ResultCleanup cleanup, final Throwable failure) {
        if (i > 0 || pending != null) {
            final JdbcUtil.ResultCleanup release = cleanup == null ? new JdbcUtil.ResultCleanup(failure) : cleanup;
            if (cleanup != null) {
                release.setPrimaryFailure(failure);
            }
            for (int j = 0; j < i; j++) {
                if (lending == null || !lending[j]) {
                    release.releaseHandle(outputRow[j]);
                }
            }
            if (pending != null && (lending == null || !lending[i])) {
                release.releaseHandle(pending);
            }
            release.rethrowIfChanged(failure);
        }
    }

    private static RowExtractor rowExtractorForType(final Class<?> entityClassForFetch, final BeanInfo entityInfo, final List<String> columnLabels,
            final Map<String, String> configuredPrefixes) throws IllegalArgumentException {

        if (N.notEmpty(columnLabels)) {
            // WHY: Explicit column labels fix the column-type mapping across all ResultSets, so resolve
            // types eagerly and return a stateless extractor without retaining the labels or prefix map.
            final Type<?>[] resolvedColumnTypes = resolveRowExtractorColumnTypes(entityClassForFetch, entityInfo, columnLabels, configuredPrefixes);
            final int requiredColumnCount = resolvedColumnTypes.length;
            final boolean[] lending = lendingColumns(resolvedColumnTypes);

            // Also without a lending column: an application can call accept() directly, and only readTypedColumns() then frees the
            // handles of the columns read before the one that fails.
            return (MixedRowExtractor) (rs, outputRow, cleanup) -> {
                N.checkArgNotNull(rs, cs.rs);
                N.checkArgNotNull(outputRow, cs.outputRow);
                N.checkArgument(outputRow.length >= requiredColumnCount, "The output array length (%s) must be at least the column count (%s)",
                        outputRow.length, requiredColumnCount);

                return readTypedColumns(rs, resolvedColumnTypes, lending, outputRow, cleanup);
            };
        }

        return new MixedRowExtractor() {
            private final ResultSetLayout layout = new ResultSetLayout();
            private Type<?>[] columnTypes = null;
            private boolean[] lending = null;

            /**
             * {@inheritDoc}
             *
             * @throws IllegalArgumentException if {@code rs} or {@code outputRow} is {@code null}, or {@code outputRow} is shorter than
             *         the result set's column count.
             * @throws SQLException if reading result-set metadata or a requested column value fails.
             */
            @Override
            public JdbcUtil.ResultCleanup accept(final ResultSet rs, final Object[] outputRow, final JdbcUtil.ResultCleanup cleanup)
                    throws IllegalArgumentException, SQLException {
                N.checkArgNotNull(rs, cs.rs);
                N.checkArgNotNull(outputRow, cs.outputRow);

                final boolean isNewResultSet = !layout.isBoundTo(rs);
                final List<String> columnLabelList = isNewResultSet ? JdbcUtil.getColumnLabels(rs) : null;
                final int requiredColumnCount = isNewResultSet ? columnLabelList.size() : columnTypes.length;
                N.checkArgument(outputRow.length >= requiredColumnCount, "The output array length (%s) must be at least the column count (%s)",
                        outputRow.length, requiredColumnCount);

                if (isNewResultSet && !layout.bindIfSameLayout(rs, columnLabelList)) {
                    columnTypes = resolveRowExtractorColumnTypes(entityClassForFetch, entityInfo, columnLabelList, configuredPrefixes);
                    lending = lendingColumns(columnTypes);
                    layout.bind(rs, columnLabelList);
                }

                return readTypedColumns(rs, columnTypes, lending, outputRow, cleanup);
            }
        };
    }

    /**
     * Remembers the {@code ResultSet}, and the column layout, that a stateful row mapper, consumer or extractor was
     * last initialized for. Applying the callback to that same {@code ResultSet} again costs one reference
     * comparison; the first row of a different {@code ResultSet} compares its column count or labels once, and the
     * callback re-initializes only when they differ. The {@code ResultSet} is referenced weakly so that a long-lived
     * (e.g. cached) callback does not keep a closed result set, and its statement and connection, reachable.
     *
     * <p>For single-argument callbacks ({@link RowMapper}, {@link RowConsumer}, {@link RowExtractor}), result sets are
     * told apart by identity only, which keeps the per-row cost at one reference comparison: a driver that reuses one
     * {@code ResultSet} object across executions of a {@code Statement} (sqlite-jdbc creates one {@code JDBC4ResultSet}
     * per statement and returns it from every {@code executeQuery}) is treated as the same result set, and a layout
     * changed by the re-execution is not detected. Detecting it would require re-reading the metadata on every row,
     * because a re-execution cannot be observed through the {@code ResultSet}; the limitation is documented on the
     * {@link Jdbc} class and on every stateful factory instead. For label-aware callbacks ({@link BiRowMapper},
     * {@link BiRowConsumer}), {@link #isBoundTo(ResultSet, List)} also tracks the supplied column-label list identity
     * and size so passing a new or resized label list detects layout changes even on a reused {@code ResultSet}.</p>
     *
     * <p>Not thread-safe, like the {@code @Stateful} callbacks that use it.</p>
     */
    private static final class ResultSetLayout {
        private Reference<ResultSet> boundResultSet;
        private Reference<List<String>> boundColumnLabels;
        // Original labels are a private, read-only snapshot. Unconverted map keys share this array.
        private String[] columnLabels;
        private int columnCount = -1; // layout recorded by bind(ResultSet, int)
        private List<String> labels; // unmodifiable, read by labels(ResultSet)

        /**
         * Checks whether the callback was initialized for, or rebound to, this exact {@code ResultSet}.
         *
         * @param rs the result set being processed
         * @return {@code true} if the cached initialization applies to {@code rs} without any further check
         */
        boolean isBoundTo(final ResultSet rs) {
            final Reference<ResultSet> ref = boundResultSet;

            // rs != null: once the bound result set is collected, refersTo(null) returns true and must not match a null
            // argument, which would apply the stale layout instead of failing like the first call does.
            return ref != null && rs != null && ref.refersTo(rs);
        }

        // Count-only callbacks take the width once, before a nested call can rebind this layout.
        int columnCount(final ResultSet rs) throws SQLException {
            if (!isBoundTo(rs)) {
                bind(rs, JdbcUtil.getColumnCount(rs));
            }
            return columnCount;
        }

        // Adapters that only supply labels share one unmodifiable list among the rows of a result set.
        List<String> labels(final ResultSet rs) throws SQLException {
            if (!isBoundTo(rs)) {
                labels = ImmutableList.wrap(JdbcUtil.getColumnLabels(rs));
                bind(rs);
            }
            return labels;
        }

        /**
         * Checks whether the callback was initialized for, or rebound to, this exact {@code ResultSet} and
         * column-label list instance with the same size.
         *
         * @param rs the result set being processed
         * @param labels the column labels supplied to the callback
         * @return {@code true} if the cached initialization applies to {@code rs} and {@code labels} without rechecking every label
         */
        boolean isBoundTo(final ResultSet rs, final List<String> labels) {
            final Reference<ResultSet> rsRef = boundResultSet;
            final Reference<List<String>> labelsRef = boundColumnLabels;
            final String[] snapshot = columnLabels;

            // Even size() can re-enter the mapper and bind another result set. Verify that the
            // cached labels still describe the properties we are about to use after that callback.
            return rs != null && labels != null && rsRef != null && labelsRef != null && rsRef.refersTo(rs) && labelsRef.refersTo(labels) && snapshot != null
                    && labels.size() == snapshot.length && columnLabels == snapshot;
        }

        /**
         * Binds {@code rs} if its column labels equal the recorded ones. Otherwise the recorded layout is forgotten,
         * so that a failed re-initialization is retried, and the caller must re-initialize and then call
         * {@link #bind(ResultSet, List)}.
         *
         * @param rs the result set being processed
         * @param labels the column labels of {@code rs}
         * @return {@code true} if the cached initialization can be reused for {@code rs}
         */
        boolean bindIfSameLayout(final ResultSet rs, final List<String> labels) {
            boundResultSet = null;
            boundColumnLabels = null;

            final String[] snapshot = columnLabels;
            if (snapshot != null && hasLabels(labels, snapshot) && columnLabels == snapshot) {
                boundResultSet = new WeakReference<>(rs);
                boundColumnLabels = new WeakReference<>(labels);
                return true;
            }

            // Clear all binding fields again in case a custom labels list re-entered and bound another ResultSet.
            boundResultSet = null;
            boundColumnLabels = null;
            columnLabels = null;
            return false;
        }

        /**
         * Binds {@code rs} if its column count equals the recorded one. Otherwise the recorded layout is forgotten,
         * and the caller must re-initialize and then call {@link #bind(ResultSet, int)}.
         *
         * @param rs the result set being processed
         * @param count the column count of {@code rs}
         * @return {@code true} if the cached initialization can be reused for {@code rs}
         */
        boolean bindIfSameLayout(final ResultSet rs, final int count) {
            boundResultSet = null;
            boundColumnLabels = null;

            if (columnCount >= 0 && columnCount == count) {
                boundResultSet = new WeakReference<>(rs);
                return true;
            }

            columnCount = -1;
            return false;
        }

        /**
         * Records a successful initialization for {@code rs} when no label array or column-count snapshot needs to be retained.
         *
         * @param rs the result set the callback was initialized for
         */
        void bind(final ResultSet rs) {
            boundResultSet = new WeakReference<>(rs);
        }

        /**
         * Records a successful initialization for {@code rs} and its column labels.
         *
         * @param rs the result set the callback was initialized for
         * @param labels the column labels the callback was initialized with
         */
        void bind(final ResultSet rs, final List<String> labels) {
            bind(rs, labels, labels.toArray(N.EMPTY_STRING_ARRAY));
        }

        // Resolve getters, property paths and filter decisions from this exact snapshot before
        // publishing the layout. A second read of a caller's list can re-enter the mapper
        // and replace the getters or supply different labels from those we resolved.
        void bind(final ResultSet rs, final List<String> labels, final String[] snapshot) {
            columnLabels = snapshot;
            boundResultSet = new WeakReference<>(rs);
            boundColumnLabels = new WeakReference<>(labels);
        }

        /**
         * Records a successful initialization for {@code rs} and its column count.
         *
         * @param rs the result set the callback was initialized for
         * @param count the column count the callback was initialized with
         */
        void bind(final ResultSet rs, final int count) {
            columnCount = count;
            boundResultSet = new WeakReference<>(rs);
        }

        private static boolean hasLabels(final List<String> labels, final String[] expected) {
            final int size = labels.size();

            if (size != expected.length) {
                return false;
            }

            // The size of a live view may change between size() and iteration.
            int i = 0;
            for (final String label : labels) {
                if (i == expected.length || !Objects.equals(label, expected[i++])) {
                    return false;
                }
            }

            return i == expected.length;
        }
    }

    // The stateful mapper behind BiRowMapper.toMap(RowExtractor, ...). A named class, so that the collector-aware
    // variant and its plain wrapper share one implementation and one reusable buffer.
    private static final class ExtractedMapRows implements SuppliedMapRowMapper {
        private final RowExtractor rowExtractor;
        private final BiPredicate<String, Object> entryFilter;
        private final Function<? super String, String> converter;
        private final IntFunction<? extends Map<String, Object>> mapSupplier;
        // Built-in extractors either own every column (OwnedRowExtractor) or track per-column ownership
        // when custom Types or getters may supply borrowed handles (MixedRowExtractor).
        private final boolean ownedValues;
        private final boolean mixedValues;
        private final ResultSetLayout layout;
        private Object[] values;
        private String[] keys;
        private boolean active;
        // Kept so that a callback mapping every row of an inner result set converts its labels once.
        private ExtractedMapRows nested;

        ExtractedMapRows(final RowExtractor rowExtractor, final BiPredicate<String, Object> entryFilter, final Function<? super String, String> converter,
                final IntFunction<? extends Map<String, Object>> mapSupplier) {
            this.rowExtractor = rowExtractor;
            this.entryFilter = entryFilter;
            this.converter = converter;
            this.mapSupplier = mapSupplier;
            mixedValues = rowExtractor instanceof MixedRowExtractor;
            ownedValues = mixedValues || rowExtractor instanceof OwnedRowExtractor;
            layout = converter == null ? null : new ResultSetLayout();
        }

        @Override
        public Map<String, Object> read(final ResultSet rs, final List<String> columnLabels, final JdbcUtil.ResultCleanup collection) throws SQLException {
            N.checkArgNotNull(rs, cs.rs);
            N.checkArgNotNull(columnLabels, cs.columnLabels);
            if (active) {
                // The scratch storage is independent. The scope passed to this invocation belongs to
                // the inner collector. Using apply() here would free handles shared by its other rows.
                if (nested == null) {
                    nested = new ExtractedMapRows(rowExtractor, entryFilter, converter, mapSupplier);
                }
                return nested.read(rs, columnLabels, collection);
            }

            active = true;
            try {
                if (converter == null) {
                    final int count = columnLabels.size();
                    if (values == null || values.length != count) {
                        values = new Object[count];
                    }
                } else if (!layout.isBoundTo(rs, columnLabels) && !layout.bindIfSameLayout(rs, columnLabels)) {
                    final String[] snapshot = columnLabels.toArray(N.EMPTY_STRING_ARRAY);
                    keys = BiRowMapper.convertLabels(snapshot, converter);
                    values = new Object[keys.length];
                    layout.bind(rs, columnLabels, snapshot);
                }

                final Object[] row = values;
                final Map<String, Object> result;
                if (ownedValues) {
                    JdbcUtil.ResultCleanup cleanup = collection;
                    boolean extracted = false;
                    try {
                        if (mixedValues) {
                            cleanup = ((MixedRowExtractor) rowExtractor).accept(rs, row, cleanup);
                        } else {
                            rowExtractor.accept(rs, row);
                        }
                        extracted = true;
                        result = Objects.requireNonNull(mapSupplier.apply(row.length), "mapSupplier returned null");
                    } catch (final Throwable failure) { // NOSONAR - a later column can fail after a handle was read
                        // MixedRowExtractor.accept already released owned partial-row handles if it threw;
                        // only release row[] when non-mixed accept failed or mapSupplier failed after accept completed.
                        if (extracted || !mixedValues) {
                            // The collector's scope remembers what it freed, so its own release of earlier rows
                            // cannot free a handle shared with this row a second time.
                            JdbcUtil.releaseUndeliveredRow(row, null, failure, cleanup);
                        }
                        throw failure;
                    }
                    return BiRowMapper.fillFilteredMapRow(rs, row, result, row.length, keys, keys == null ? columnLabels : null, entryFilter, collection,
                            cleanup);
                }

                // A custom extractor can supply borrowed values. They stay with the extractor.
                rowExtractor.accept(rs, values);
                result = mapSupplier.apply(values.length);
                if (keys == null) {
                    final Iterator<String> labels = columnLabels instanceof RandomAccess ? null : columnLabels.iterator();
                    for (int i = 0; i < values.length; i++) {
                        final String name = labels == null ? columnLabels.get(i) : labels.next();
                        if (entryFilter.test(name, values[i])) {
                            result.put(name, values[i]);
                        }
                    }
                } else {
                    for (int i = 0; i < values.length; i++) {
                        result.put(keys[i], values[i]);
                    }
                }
                return result;
            } finally {
                active = false;
                N.fill(values, null);
            }
        }
    }

    // Each factory gets its own buffer. A mapper returns its view, while a consumer must
    // clear the same buffer as soon as the callback returns, even if the callback throws.
    private static final class DisposableRows {
        private final Class<?> entityClass;
        private final ResultSetLayout layout = new ResultSetLayout();
        private Type<?>[] types;
        private boolean[] lending;
        private Object[] values;
        private DisposableObjArray view;
        private boolean active;
        // Storage for a call made while this one is active, kept so that reading every row of an inner
        // result set does not re-read its metadata and rebuild its column types per row. Deeper levels chain.
        private DisposableRows nested;

        DisposableRows(final Class<?> entityClass) {
            this.entityClass = entityClass;
        }

        DisposableObjArray read(final ResultSet rs) throws SQLException {
            return process(rs, null, false, null);
        }

        DisposableObjArray read(final ResultSet rs, final List<String> labels) throws SQLException {
            return process(rs, labels, true, null);
        }

        RowConsumer forEach(final Consumer<? super DisposableObjArray> consumer) {
            final BiConsumer<List<String>, DisposableObjArray> action = (labels, row) -> consumer.accept(row);
            return rs -> process(rs, null, false, action);
        }

        BiRowConsumer forEach(final BiConsumer<? super List<String>, ? super DisposableObjArray> consumer) {
            return (rs, labels) -> process(rs, labels, true, consumer);
        }

        private DisposableObjArray process(final ResultSet rs, final List<String> labels, final boolean suppliedLabels,
                final BiConsumer<? super List<String>, ? super DisposableObjArray> consumer) throws SQLException {
            // Checked before any state changes: a rejected argument used to clear the row returned by the previous call.
            N.checkArgNotNull(rs, cs.rs);
            if (suppliedLabels) {
                N.checkArgNotNull(labels, cs.columnLabels);
            }

            // A driver or consumer may synchronously read another result. Its layout and cleanup
            // must not replace or clear the row being read by the enclosing call.
            if (active) {
                if (nested == null) {
                    nested = new DisposableRows(entityClass);
                }
                return nested.process(rs, labels, suppliedLabels, consumer);
            }

            active = true;
            boolean retain = false;
            try {
                bind(rs, labels, suppliedLabels);
                readValues(rs);
                if (consumer == null) {
                    retain = true;
                } else {
                    consumer.accept(labels, view);
                }
                return view;
            } finally {
                active = false;
                if (!retain) {
                    N.fill(values, null);
                }
            }
        }

        private void bind(final ResultSet rs, final List<String> labels, final boolean suppliedLabels) throws SQLException {
            if (!suppliedLabels && layout.isBoundTo(rs)) {
                return;
            }

            if (entityClass == null) {
                final int count = suppliedLabels ? labels.size() : JdbcUtil.getColumnCount(rs);
                if (values == null || values.length != count) {
                    resize(count);
                }
                if (!suppliedLabels) {
                    layout.bind(rs);
                }
            } else if (!suppliedLabels || !layout.isBoundTo(rs, labels)) {
                bindTypes(rs, suppliedLabels ? labels : JdbcUtil.getColumnLabels(rs));
            }
        }

        private void bindTypes(final ResultSet rs, final List<String> labels) {
            if (!layout.bindIfSameLayout(rs, labels)) {
                final String[] snapshot = labels.toArray(N.EMPTY_STRING_ARRAY);
                types = directColumnTypes(entityClass, snapshot);
                lending = lendingColumns(types);
                resize(types.length);
                layout.bind(rs, labels, snapshot);
            }
        }

        private void resize(final int count) {
            final Object[] row = new Object[count];
            view = DisposableObjArray.wrap(row);
            values = row;
        }

        private void readValues(final ResultSet rs) throws SQLException {
            // A custom property reader can lend the same handle an earlier column returned. The
            // shared readers protect that identity and release only slots written for this row.
            if (types == null) {
                RowMapper.readOwnedColumns(rs, null, ColumnGetter.GET_OBJECT, values, null);
            } else {
                readTypedColumns(rs, types, lending, values, null);
            }
        }
    }

    // The built-in holder readers delegate to the element's JDBC getter. A registered application Type can instead lend a locator,
    // even when its Java type is Optional. Returns null if a holder reader reports no element type.
    private static Type<?> builtInHolderElementReader(Type<?> reader) {
        Class<?> type = reader.getClass();
        while (type == JdkOptionalType.class || type == OptionalType.class || type == NullableType.class || type == HolderType.class) {
            reader = reader.elementType();
            if (reader == null) {
                return null;
            }
            type = reader.getClass();
        }
        return reader;
    }

    /** Returns whether values read with {@code type} can be JDBC handles that this library obtained and has to free. */
    static boolean ownsTypeHandles(final Type<?> type) {
        final Type<?> reader = builtInHolderElementReader(type);
        return reader != null && ownsHandles(reader.getClass());
    }

    private static boolean ownsHandles(final Class<?> type) {
        return type == BlobType.class || type == ClobType.class || type == NClobType.class || type == SQLArrayType.class || type == SQLXMLType.class
                || type == ObjectType.class;
    }

    private static final class BuiltRowExtractor implements MixedRowExtractor {
        private final Map<Integer, ColumnGetter<?>> configuredColumnGetters;
        private final ResultSetLayout layout = new ResultSetLayout();
        private ColumnGetter<?>[] rsColumnGetters = null;

        BuiltRowExtractor(final Map<Integer, ColumnGetter<?>> configuredColumnGetters) {
            this.configuredColumnGetters = configuredColumnGetters;
        }

        /**
         * {@inheritDoc}
         *
         * @throws IllegalArgumentException if {@code rs} or {@code outputRow} is {@code null}, {@code outputRow} is shorter than the
         *         result set's column count, or a configured column index exceeds that count.
         * @throws SQLException if reading result-set metadata or a requested column value fails.
         */
        @Override
        public JdbcUtil.ResultCleanup accept(final ResultSet rs, final Object[] outputRow, final JdbcUtil.ResultCleanup cleanup)
                throws IllegalArgumentException, SQLException {
            N.checkArgNotNull(rs, cs.rs);
            N.checkArgNotNull(outputRow, cs.outputRow);

            // Unlike ResolvedGetters, validate the output array before binding: a rejected call must leave no layout behind.
            final boolean isNewResultSet = !layout.isBoundTo(rs);
            final int requiredColumnCount = isNewResultSet ? JdbcUtil.getColumnCount(rs) : rsColumnGetters.length;
            N.checkArgument(outputRow.length >= requiredColumnCount, "The output array length (%s) must be at least the column count (%s)", outputRow.length,
                    requiredColumnCount);

            if (isNewResultSet && !layout.bindIfSameLayout(rs, requiredColumnCount)) {
                rsColumnGetters = initColumnGetter(requiredColumnCount, configuredColumnGetters);
                layout.bind(rs, requiredColumnCount);
            }

            // Pass the current getter array by value. A reentrant getter can bind a different layout.
            return RowMapper.readOwnedColumns(rs, rsColumnGetters, null, outputRow, cleanup);
        }
    }

    /**
     * A functional interface for setting parameters on a prepared query statement.
     * Implementations of this interface are responsible for binding values to the
     * parameters of a {@code PreparedStatement} or {@code CallableStatement}. Some APIs pass the
     * query wrapper instead, for example {@link AbstractQuery#settParameters(ParametersSetter)}
     * (the query itself) and {@link CallableQuery#registerOutParameters(ParametersSetter)}.
     *
     * <p>This interface is typically used to encapsulate parameter setting logic,
     * making it reusable and improving code readability by separating parameter
     * binding from query execution.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Example: Setting parameters for a PreparedStatement
     * ParametersSetter<PreparedStatement> userParamSetter = ps -> {
     *     ps.setString(1, "Alice");
     *     ps.setInt(2, 30);
     *     ps.setBoolean(3, true);
     * };
     *
     * // Example: Using the setter with a PreparedQuery
     * // query.setParameters(userParamSetter).update();
     * }</pre>
     *
     * @param <QS> the type of the query statement (e.g., {@code PreparedStatement}, {@code CallableStatement}) or query wrapper
     *        (e.g., {@code PreparedQuery}, {@code CallableQuery}) the parameters are bound to.
     * @see BiParametersSetter
     * @see TriParametersSetter
     * @see ParametersSetter#DO_NOTHING
     */
    @FunctionalInterface
    public interface ParametersSetter<QS> extends Throwables.Consumer<QS, SQLException> {
        /**
         * A no-operation parameter setter that does nothing.
         * This constant is useful as a default or placeholder when no parameters need to be set,
         * avoiding {@code null} checks.
         */
        @SuppressWarnings("rawtypes")
        ParametersSetter DO_NOTHING = preparedQuery -> {
            // No operation performed.
        };

        /**
         * Sets the parameters on the given prepared query statement.
         *
         * @param preparedQuery the prepared query statement (e.g., {@code PreparedStatement}) or query wrapper to set parameters on.
         * @throws SQLException if binding a JDBC parameter fails, including an invalid index, incompatible value, or closed statement.
         */
        @Override
        void accept(QS preparedQuery) throws SQLException;
    }

    /**
     * A functional interface for setting parameters on a prepared query using a parameter object.
     * This is useful for mapping an object's properties to the parameters of a statement.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Assuming a User class with getName() and getAge()
     * BiParametersSetter<PreparedStatement, User> setter = (ps, user) -> {
     *     ps.setString(1, user.getName());
     *     ps.setInt(2, user.getAge());
     * };
     * }</pre>
     *
     * @param <QS> query statement type (e.g., {@code PreparedStatement}, {@code CallableStatement}) or query wrapper type
     *        (e.g., {@code PreparedQuery}: {@link AbstractQuery#addBatchParameters(Collection, BiParametersSetter)} passes the query itself)
     * @param <T> parameter object type
     */
    @FunctionalInterface
    public interface BiParametersSetter<QS, T> extends Throwables.BiConsumer<QS, T, SQLException> {
        /**
         * A no-operation parameter setter that does nothing.
         * Useful as a default or placeholder when no parameters need to be set.
         */
        @SuppressWarnings("rawtypes")
        BiParametersSetter DO_NOTHING = (preparedQuery, param) -> {
            // Do nothing.
        };

        /**
         * Sets the parameters on the given prepared query using the provided parameter object.
         *
         * @param preparedQuery the prepared query to set parameters on
         * @param param the parameter object containing values to set
         * @throws SQLException if binding a JDBC parameter fails, including an invalid index, incompatible value, or closed statement.
         */
        @Override
        void accept(QS preparedQuery, T param) throws SQLException;

        /**
         * Creates a stateless, thread-safe {@code BiParametersSetter} for setting parameters from an array.
         * It maps array elements to prepared statement parameters based on a list of field names,
         * resolving and validating each corresponding property in {@code entityClass} upfront.
         * A stream or reader in an {@code Object} field is bound as binary or character data unless
         * the property declares a custom type handler. The setter resolves that choice for each row.
         * Built-in bindings buffer a shared stream or reader once in memory per row. Single-use inputs remain streamed.
         *
         * <p>When invoked, the returned setter throws {@link IllegalArgumentException} if the statement
         * or parameter array is {@code null}, or the array length differs from the field count.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * List<String> fields = List.of("firstName", "age");
         * BiParametersSetter<PreparedStatement, Object[]> setter =
         * BiParametersSetter.forArray(fields, User.class);
         *
         * // In an execution context:
         * // setter.accept(preparedStatement, new Object[] {"John", 30});
         * }</pre>
         *
         * @param <T> array component type
         * @param fieldNameList the list of property names from the {@code entityClass}. The order
         * must match the order of values in the input array and the '?' placeholders in the SQL statement.
         * @param entityClass the entity class used to infer the data type for each parameter.
         * @return a stateless, thread-safe {@code BiParametersSetter}.
         * @throws IllegalArgumentException if {@code fieldNameList} is {@code null} or empty, {@code entityClass} is {@code null} or not a valid bean class,
         *         or any field name is {@code null} or does not resolve to a property of {@code entityClass}.
         */
        @Beta
        static <T> BiParametersSetter<PreparedStatement, T[]> forArray(final List<String> fieldNameList, final Class<?> entityClass)
                throws IllegalArgumentException {
            N.checkArgNotEmpty(fieldNameList, cs.fieldNameList);
            N.checkArgument(Beans.isBeanClass(entityClass), "{} is not a valid entity class with getter/setter methods", entityClass);

            final PropInfo[] properties = resolveProperties(fieldNameList, entityClass);

            return (stmt, params) -> {
                N.checkArgNotNull(stmt, cs.stmt);
                N.checkArgNotNull(params, cs.params);
                N.checkArgument(params.length == properties.length, "The parameter array length (%s) must match the field count (%s)", params.length,
                        properties.length);

                final PositionalBindings bindings = new PositionalBindings(stmt);
                for (int i = 0; i < properties.length; i++) {
                    final T value = params[i];
                    bindings.add(value, NamedQuery.resolveBeanPropDbType(properties[i], value));
                }
                bindings.finish();
            };
        }

        /**
         * Creates a stateless, thread-safe {@code BiParametersSetter} for setting parameters from a {@code List}.
         * It maps list elements to prepared statement parameters based on a list of field names,
         * resolving and validating each corresponding property in {@code entityClass} upfront.
         * A stream or reader in an {@code Object} field is bound as binary or character data unless
         * the property declares a custom type handler. The setter resolves that choice for each row.
         * Built-in bindings buffer a shared stream or reader once in memory per row. Single-use inputs remain streamed.
         *
         * <p>When invoked, the returned setter throws {@link IllegalArgumentException} if the statement
         * or parameter list is {@code null}, or the list size differs from the field count.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * List<String> fields = List.of("firstName", "age");
         * BiParametersSetter<PreparedStatement, List<Object>> setter =
         * BiParametersSetter.forList(fields, User.class);
         *
         * // In an execution context:
         * // setter.accept(preparedStatement, List.of("John", 30));
         * }</pre>
         *
         * @param <T> list element type
         * @param fieldNameList the list of property names from the {@code entityClass}. The order
         * must match the order of values in the input list and the '?' placeholders in the SQL statement.
         * @param entityClass the entity class used to infer the data type for each parameter.
         * @return a stateless, thread-safe {@code BiParametersSetter}.
         * @throws IllegalArgumentException if {@code fieldNameList} is {@code null} or empty, {@code entityClass} is {@code null} or not a valid bean class,
         *         or any field name is {@code null} or does not resolve to a property of {@code entityClass}.
         */
        @Beta
        static <T> BiParametersSetter<PreparedStatement, List<T>> forList(final List<String> fieldNameList, final Class<?> entityClass)
                throws IllegalArgumentException {
            N.checkArgNotEmpty(fieldNameList, cs.fieldNameList);
            N.checkArgument(Beans.isBeanClass(entityClass), "{} is not a valid entity class with getter/setter methods", entityClass);

            final PropInfo[] properties = resolveProperties(fieldNameList, entityClass);

            return (stmt, params) -> {
                N.checkArgNotNull(stmt, cs.stmt);
                N.checkArgNotNull(params, cs.params);
                final int size = params.size();
                N.checkArgument(size == properties.length, "The parameter list size (%s) must match the field count (%s)", size, properties.length);

                final PositionalBindings bindings = new PositionalBindings(stmt);
                if (params instanceof RandomAccess) {
                    for (int i = 0; i < properties.length; i++) {
                        final T value = params.get(i);
                        bindings.add(value, NamedQuery.resolveBeanPropDbType(properties[i], value));
                    }
                } else {
                    // A sequential list must be traversed once; get(i) would make binding quadratic.
                    int i = 0;
                    for (final T param : params) {
                        bindings.add(param, NamedQuery.resolveBeanPropDbType(properties[i], param));
                        i++;
                    }
                }
                bindings.finish();
            };
        }

        // Resolve every field eagerly so invalid names fail fast at construction time and the returned setter stays stateless.
        private static PropInfo[] resolveProperties(final List<String> fieldNameList, final Class<?> entityClass) {
            final BeanInfo entityInfo = ParserUtil.getBeanInfo(entityClass);
            final PropInfo[] properties = new PropInfo[fieldNameList.size()];
            int i = 0;

            for (final String name : fieldNameList) {
                final PropInfo property = name == null ? null : entityInfo.getPropInfo(name);
                if (property == null) {
                    throw new IllegalArgumentException("No property found with name: " + name + " in class: " + ClassUtil.getCanonicalClassName(entityClass));
                }

                properties[i++] = property;
            }

            return properties;
        }
    }

    /**
     * A functional interface for setting parameters on a prepared query, providing access
     * to the parsed SQL structure. This allows for more advanced parameter setting logic
     * that may depend on the details of the SQL statement itself.
     *
     * <p>It is accepted by {@link NamedQuery#setParameters(Object, Jdbc.TriParametersSetter)}, which passes the
     * query's parsed SQL and the {@code NamedQuery} itself, so a setter for that method is declared with
     * {@code NamedQuery} (or a supertype) as {@code QS}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Assuming a User class with getName() and getAge()
     * TriParametersSetter<NamedQuery, User> setter = (parsedSql, query, user) -> {
     *     // parsedSql.namedParameters() lists the named parameters, if the binding depends on them
     *     query.setString("name", user.getName());
     *     query.setInt("age", user.getAge());
     * };
     *
     * // namedQuery.setParameters(user, setter).update();
     * }</pre>
     *
     * @param <QS> query type the parameters are bound to (e.g., {@code NamedQuery})
     * @param <T> parameter object type
     * @see NamedQuery#setParameters(Object, Jdbc.TriParametersSetter)
     */
    @FunctionalInterface
    public interface TriParametersSetter<QS, T> extends Throwables.TriConsumer<ParsedSql, QS, T, SQLException> {
        /**
         * A no-operation parameter setter that does nothing.
         * Useful as a default or placeholder when no parameters need to be set.
         */
        // Explicit parameterized cast is required by javac because raw TriParametersSetter partially specializes ParsedSql.
        @SuppressWarnings("rawtypes")
        TriParametersSetter DO_NOTHING = (TriParametersSetter<Object, Object>) (parsedSql, preparedQuery, param) -> {
            // Do nothing.
        };

        /**
         * Sets parameters on the given prepared query using parsed SQL information and a parameter object.
         *
         * @param parsedSql the parsed SQL containing information about the query and its parameters
         * @param preparedQuery the prepared query to set parameters on
         * @param param the parameter object containing values to set
         * @throws SQLException if binding a JDBC parameter fails, including an invalid index, incompatible value, or closed statement.
         */
        @Override
        void accept(ParsedSql parsedSql, QS preparedQuery, T param) throws SQLException;
    }

    /**
     * A functional interface for extracting a result from a {@code ResultSet}.
     * This interface is responsible for iterating over the {@code ResultSet} and
     * converting its contents into a desired object or collection.
     *
     * <p><b>Important Note:</b> In most execution contexts (e.g., {@code AbstractQuery} and its
     * subclasses, or annotation-driven DAO methods), the {@code ResultSet} passed to the
     * {@code apply} method will be closed automatically after the method returns. Therefore, you
     * should process all required data within the method and not attempt to return or store the
     * {@code ResultSet} itself.</p>
     *
     * <p>The extractor itself does not take ownership of the result set. Calling an extractor's
     * {@code apply} method directly leaves closing the result set to the caller. Extractor factories
     * that accept a mapper, filter, or {@link RowExtractor} retain that same callback, so any restrictions
     * on its reuse or concurrent use also apply to the resulting extractor.</p>
     *
     * <p>Only {@link #TO_DATASET} and the {@code toList}, {@code toDataset} and {@code toMergedList} factories release
     * JDBC handles (arrays, LOBs, SQLXML) of rows that cannot be delivered, as each of them documents. The {@code toMap},
     * {@code toMultimap} and {@code groupTo} factories, and an extractor composed with {@code andThen}, do not track
     * handles: a built-in array, collection or map mapper used as a key or value extractor still releases the handles of
     * a row it cannot complete, but the handles in completed rows are not released when a later row, the extraction or
     * the query fails.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ResultExtractor<List<String>> extractor = rs -> {
     *     List<String> names = new ArrayList<>();
     *     while (rs.next()) {
     *         names.add(rs.getString("name"));
     *     }
     *     return names;
     * };
     * }</pre>
     *
     * @param <T> result type
     */
    @FunctionalInterface
    public interface ResultExtractor<T> extends Throwables.Function<ResultSet, T, SQLException> {

        /**
         * A pre-defined {@code ResultExtractor} that converts a {@code ResultSet} into a {@code Dataset}
         * via {@link JdbcUtil#extractData(ResultSet)}. If the input {@code ResultSet} is {@code null},
         * an empty {@code Dataset} is returned.
         * Free any JDBC arrays and SQLXML handles in the returned dataset after use.
         */
        ResultExtractor<Dataset> TO_DATASET = (OwnedDatasetExtractor) rs -> {
            if (rs == null) {
                return N.newEmptyDataset();
            }

            return JdbcUtil.extractData(rs);
        };

        /**
         * Extracts a result from the given {@code ResultSet}. The implementation is responsible
         * for iterating through the result set (e.g., using a {@code while(rs.next())} loop)
         * and building the final return object.
         *
         * <p><b>Warning:</b> The input {@code ResultSet} will often be closed by the calling
         * framework immediately after this method completes. Do not return the {@code ResultSet}
         * or any resources tied to it that might become invalid after closing.</p>
         *
         * @param rs the {@code ResultSet} to extract data from.
         * @return the extracted result.
         * @throws SQLException if reading JDBC rows, columns, or metadata during extraction fails.
         */
        @Override
        T apply(ResultSet rs) throws SQLException;

        /**
         * Returns a composed {@code ResultExtractor} that first applies this extractor to
         * the {@code ResultSet} and then applies the {@code after} function to the result.
         *
         * <p>The composed extractor does not keep the JDBC handle ownership of this extractor: handles in the
         * intermediate result pass to {@code after}, and are not released if {@code after} throws or the query
         * fails before it delivers the composed result.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * ResultExtractor<List<User>> users = ResultExtractor.toList(User.class);
         * ResultExtractor<Integer> count = users.andThen(List::size);
         * }</pre>
         *
         * @param <R> result type of the {@code after} function
         * @param after the function to apply after this extractor is applied
         * @return a composed {@code ResultExtractor}
         * @throws IllegalArgumentException if {@code after} is {@code null}
         */
        default <R> ResultExtractor<R> andThen(final Throwables.Function<? super T, ? extends R, SQLException> after) throws IllegalArgumentException {
            N.checkArgNotNull(after, cs.after);

            return rs -> after.apply(apply(rs));
        }

        /**
         * Converts this {@code ResultExtractor} to a {@code BiResultExtractor}.
         * The resulting extractor ignores the {@code columnLabels} parameter provided to it.
         * Built-in handle ownership and single-column shape are preserved, and {@link #TO_DATASET}
         * returns {@link BiResultExtractor#TO_DATASET}.
         *
         * @return a {@code BiResultExtractor} that delegates to this extractor.
         */
        @SuppressWarnings("unchecked")
        default BiResultExtractor<T> toBiResultExtractor() {
            if (this == TO_DATASET) {
                return (BiResultExtractor<T>) BiResultExtractor.TO_DATASET;
            }
            if (this instanceof final ListReader<T> reader) {
                final BiListReader<T> adapter = (rs, labels, skip, cancelled) -> reader.read(rs, skip, cancelled);
                if (this instanceof SingleColumn) {
                    return (SingleColumnOwnedBiListReader<T>) adapter::read;
                }
                if (this instanceof OwnedResultExtractor<?>) {
                    return (OwnedBiListReader<T>) adapter::read;
                }
                return this instanceof SkippableResultExtractor<?> ? (SkippableBiResultExtractor<T>) adapter::read : adapter;
            }
            if (this instanceof OwnedDatasetExtractor) {
                return (BiResultExtractor<T>) (OwnedBiDatasetExtractor) (rs, columnLabels) -> (Dataset) this.apply(rs);
            }
            if (this instanceof SingleColumn) {
                return (SingleColumnOwnedBiResultExtractor<T>) (rs, columnLabels) -> this.apply(rs);
            }
            if (this instanceof OwnedResultExtractor<?>) {
                return (OwnedBiResultExtractor<T>) (rs, columnLabels) -> this.apply(rs);
            }
            return (rs, columnLabels) -> this.apply(rs);
        }

        /**
         * Creates a {@code ResultExtractor} that processes a {@code ResultSet} into a {@code Map}.
         * Each row is mapped to a key-value pair. If duplicate keys are encountered, an
         * {@code IllegalStateException} will be thrown.
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * ResultExtractor<Map<Integer, String>> idToNameMapExtractor = ResultExtractor.toMap(
         * rs -> rs.getInt("id"),
         * rs -> rs.getString("name")
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param keyExtractor a {@code RowMapper} to extract the key from each row; must not be {@code null}
         * @param valueExtractor a {@code RowMapper} to extract the value from each row; must not be {@code null}
         * @return a {@code ResultExtractor} that produces a {@code Map}
         * @throws IllegalArgumentException if {@code keyExtractor} or {@code valueExtractor} is {@code null}
         * @see #toMap(RowMapper, RowMapper, BinaryOperator)
         */
        static <K, V> ResultExtractor<Map<K, V>> toMap(final RowMapper<? extends K> keyExtractor, final RowMapper<? extends V> valueExtractor)
                throws IllegalArgumentException {
            return toMap(keyExtractor, valueExtractor, Suppliers.ofMap());
        }

        /**
         * Creates a {@code ResultExtractor} that processes a {@code ResultSet} into a custom {@code Map}.
         * Each row is mapped to a key-value pair. If duplicate keys are encountered, an
         * {@code IllegalStateException} will be thrown.
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * ResultExtractor<LinkedHashMap<Integer, String>> extractor = ResultExtractor.toMap(
         * rs -> rs.getInt("id"),
         * rs -> rs.getString("name"),
         * () -> new LinkedHashMap<>()   // not LinkedHashMap::new: ambiguous with the BinaryOperator overload
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param <M> concrete map implementation type
         * @param keyExtractor a {@code RowMapper} to extract the key from each row
         * @param valueExtractor a {@code RowMapper} to extract the value from each row
         * @param supplier a {@code Supplier} that provides a new, empty {@code Map} instance
         * @return a {@code ResultExtractor} that produces a custom {@code Map}
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, or {@code supplier} is {@code null}
         */
        static <K, V, M extends Map<K, V>> ResultExtractor<M> toMap(final RowMapper<? extends K> keyExtractor, final RowMapper<? extends V> valueExtractor,
                final Supplier<? extends M> supplier) throws IllegalArgumentException {
            return toMap(keyExtractor, valueExtractor, Fn.throwingMerger(), supplier);
        }

        /**
         * Creates a {@code ResultExtractor} that processes a {@code ResultSet} into a {@code Map},
         * with a specified function to merge values of duplicate keys.
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Sums values for the same category key.
         * ResultExtractor<Map<String, Integer>> categorySumExtractor = ResultExtractor.toMap(
         * rs -> rs.getString("category"),
         * rs -> rs.getInt("value"),
         * Integer::sum
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param keyExtractor a {@code RowMapper} to extract the key from each row
         * @param valueExtractor a {@code RowMapper} to extract the value from each row
         * @param mergeFunction a function to resolve collisions between values associated with the same key
         * @return a {@code ResultExtractor} that produces a {@code Map}
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, or {@code mergeFunction} is {@code null}
         * @see Fn#throwingMerger()
         * @see Fn#replacingMerger()
         * @see Fn#ignoringMerger()
         */
        static <K, V> ResultExtractor<Map<K, V>> toMap(final RowMapper<? extends K> keyExtractor, final RowMapper<? extends V> valueExtractor,
                final BinaryOperator<V> mergeFunction) throws IllegalArgumentException {
            return toMap(keyExtractor, valueExtractor, mergeFunction, Suppliers.ofMap());
        }

        /**
         * Creates a {@code ResultExtractor} that processes a {@code ResultSet} into a custom {@code Map},
         * with a specified function to merge values of duplicate keys.
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Groups numbers by their parity, collecting them into lists.
         * ResultExtractor<TreeMap<String, List<Integer>>> parityGroupExtractor = ResultExtractor.toMap(
         * rs -> rs.getInt("num") % 2 == 0 ? "EVEN" : "ODD",
         * rs -> new ArrayList<>(List.of(rs.getInt("num"))),
         * (list1, list2) -> { list1.addAll(list2); return list1; },
         * TreeMap::new
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param <M> resulting map type
         * @param keyExtractor a {@code RowMapper} to extract the key from each row
         * @param valueExtractor a {@code RowMapper} to extract the value from each row
         * @param mergeFunction a function to resolve collisions between values associated with the same key
         * @param supplier a {@code Supplier} that provides a new, empty {@code Map} instance
         * @return a {@code ResultExtractor} that produces a custom {@code Map}
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, {@code mergeFunction}, or {@code supplier} is {@code null}
         * @see Fn#throwingMerger()
         * @see Fn#replacingMerger()
         * @see Fn#ignoringMerger()
         */
        static <K, V, M extends Map<K, V>> ResultExtractor<M> toMap(final RowMapper<? extends K> keyExtractor, final RowMapper<? extends V> valueExtractor,
                final BinaryOperator<V> mergeFunction, final Supplier<? extends M> supplier) throws IllegalArgumentException {
            N.checkArgNotNull(keyExtractor, cs.keyExtractor);
            N.checkArgNotNull(valueExtractor, cs.valueExtractor);
            N.checkArgNotNull(mergeFunction, cs.mergeFunction);
            N.checkArgNotNull(supplier, cs.supplier);

            return rs -> {
                N.checkArgNotNull(rs, cs.rs);
                final M result = supplier.get();

                while (rs.next()) {
                    JdbcUtil.merge(result, keyExtractor.apply(rs), valueExtractor.apply(rs), mergeFunction);
                }

                return result;
            };
        }

        /**
         * Creates a {@code ResultExtractor} that groups rows into a {@code Map} and applies a
         * downstream {@code Collector} to the values associated with each key. This is analogous
         * to {@code java.util.stream.Collectors.groupingBy}.
         *
         * @param <K> map key type
         * @param <V> input value type for downstream collector
         * @param <D> result type of downstream collector
         * @param keyExtractor a {@code RowMapper} to extract the key from each row
         * @param valueExtractor a {@code RowMapper} to extract the value from each row, which is then fed into the collector
         * @param downstream the {@code Collector} to process values associated with each key
         * @return a {@code ResultExtractor} that produces a {@code Map}
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, or {@code downstream} is {@code null}
         * @see #groupTo(RowMapper, RowMapper, Collector)
         * @deprecated Replaced by {@link #groupTo(RowMapper, RowMapper, Collector)} which has a more descriptive name.
         */
        @Deprecated
        static <K, V, D> ResultExtractor<Map<K, D>> toMap(final RowMapper<? extends K> keyExtractor, final RowMapper<? extends V> valueExtractor,
                final Collector<? super V, ?, D> downstream) throws IllegalArgumentException {
            return groupTo(keyExtractor, valueExtractor, downstream);
        }

        /**
         * Creates a {@code ResultExtractor} that groups rows into a custom {@code Map} and applies a
         * downstream {@code Collector} to the values associated with each key.
         *
         * @param <K> map key type
         * @param <V> input value type for downstream collector
         * @param <D> result type of downstream collector
         * @param <M> resulting map type
         * @param keyExtractor a {@code RowMapper} to extract the key from each row
         * @param valueExtractor a {@code RowMapper} to extract the value from each row, which is then fed into the collector
         * @param downstream the {@code Collector} to process values associated with each key
         * @param supplier a {@code Supplier} that provides a new, empty {@code Map} instance
         * @return a {@code ResultExtractor} that produces a custom {@code Map}
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, {@code downstream}, or {@code supplier} is {@code null}
         * @see #groupTo(RowMapper, RowMapper, Collector, Supplier)
         * @deprecated Replaced by {@link #groupTo(RowMapper, RowMapper, Collector, Supplier)} which has a more descriptive name.
         */
        @Deprecated
        static <K, V, D, M extends Map<K, D>> ResultExtractor<M> toMap(final RowMapper<? extends K> keyExtractor, final RowMapper<? extends V> valueExtractor,
                final Collector<? super V, ?, D> downstream, final Supplier<? extends M> supplier) throws IllegalArgumentException {
            return groupTo(keyExtractor, valueExtractor, downstream, supplier);
        }

        /**
         * Creates a {@code ResultExtractor} that groups rows into a {@code ListMultimap}, where
         * each key can be associated with multiple values.
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Groups users by their department.
         * ResultExtractor<ListMultimap<String, User>> extractor = ResultExtractor.toMultimap(
         * rs -> rs.getString("department"),
         * rs -> new User(rs.getString("name"), rs.getInt("age"))
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param keyExtractor a {@code RowMapper} to extract the key from each row
         * @param valueExtractor a {@code RowMapper} to extract the value from each row
         * @return a {@code ResultExtractor} that produces a {@code ListMultimap}
         * @throws IllegalArgumentException if {@code keyExtractor} or {@code valueExtractor} is {@code null}
         */
        static <K, V> ResultExtractor<ListMultimap<K, V>> toMultimap(final RowMapper<? extends K> keyExtractor, final RowMapper<? extends V> valueExtractor)
                throws IllegalArgumentException {
            return toMultimap(keyExtractor, valueExtractor, Suppliers.ofListMultimap());
        }

        /**
         * Creates a {@code ResultExtractor} that groups rows into a custom {@code Multimap}.
         * This allows using different collection types for values, such as a {@code Set}.
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Groups unique user IDs by department.
         * ResultExtractor<SetMultimap<String, Integer>> extractor = ResultExtractor.toMultimap(
         * rs -> rs.getString("department"),
         * rs -> rs.getInt("user_id"),
         * Suppliers.ofSetMultimap()
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param <C> collection type for grouped values (e.g., {@code List<V>}, {@code Set<V>})
         * @param <M> concrete multimap implementation type
         * @param keyExtractor a {@code RowMapper} to extract the key from each row
         * @param valueExtractor a {@code RowMapper} to extract the value from each row
         * @param multimapSupplier a {@code Supplier} that provides a new, empty {@code Multimap} instance
         * @return a {@code ResultExtractor} that produces a custom {@code Multimap}
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, or {@code multimapSupplier} is {@code null}
         */
        static <K, V, C extends Collection<V>, M extends Multimap<K, V, C>> ResultExtractor<M> toMultimap(final RowMapper<? extends K> keyExtractor,
                final RowMapper<? extends V> valueExtractor, final Supplier<? extends M> multimapSupplier) throws IllegalArgumentException {
            N.checkArgNotNull(keyExtractor, cs.keyExtractor);
            N.checkArgNotNull(valueExtractor, cs.valueExtractor);
            N.checkArgNotNull(multimapSupplier, cs.multimapSupplier);

            return rs -> {
                N.checkArgNotNull(rs, cs.rs);
                final M result = multimapSupplier.get();

                while (rs.next()) {
                    result.put(keyExtractor.apply(rs), valueExtractor.apply(rs));
                }

                return result;
            };
        }

        /**
         * Creates a {@code ResultExtractor} that groups rows into a {@code Map} where each key is
         * associated with a {@code List} of values. This is a common grouping operation.
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * ResultExtractor<Map<String, List<User>>> extractor = ResultExtractor.groupTo(
         * rs -> rs.getString("department"),
         * rs -> new User(rs.getString("name"), rs.getInt("age"))
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param keyExtractor a {@code RowMapper} to extract the key from each row
         * @param valueExtractor a {@code RowMapper} to extract the value from each row
         * @return a {@code ResultExtractor} that produces a {@code Map} with {@code List} values
         * @throws IllegalArgumentException if {@code keyExtractor} or {@code valueExtractor} is {@code null}
         */
        static <K, V> ResultExtractor<Map<K, List<V>>> groupTo(final RowMapper<? extends K> keyExtractor, final RowMapper<? extends V> valueExtractor)
                throws IllegalArgumentException {
            return groupTo(keyExtractor, valueExtractor, Suppliers.ofMap());
        }

        /**
         * Creates a {@code ResultExtractor} that groups rows into a custom {@code Map} where each key is
         * associated with a {@code List} of values.
         *
         * <p>The map obtained from {@code supplier} is filled while the result set is read. If the result set or an extractor
         * fails, the map keeps the groups of the rows read before; the failing row adds nothing, not even an empty group.</p>
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param <M> concrete map implementation type
         * @param keyExtractor a {@code RowMapper} to extract the key from each row
         * @param valueExtractor a {@code RowMapper} to extract the value from each row
         * @param supplier a {@code Supplier} that provides a new, empty {@code Map} instance
         * @return a {@code ResultExtractor} that produces a custom {@code Map} with {@code List} values
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, or {@code supplier} is {@code null}
         */
        static <K, V, M extends Map<K, List<V>>> ResultExtractor<M> groupTo(final RowMapper<? extends K> keyExtractor,
                final RowMapper<? extends V> valueExtractor, final Supplier<? extends M> supplier) throws IllegalArgumentException {
            N.checkArgNotNull(keyExtractor, cs.keyExtractor);
            N.checkArgNotNull(valueExtractor, cs.valueExtractor);
            N.checkArgNotNull(supplier, cs.supplier);

            return rs -> {
                N.checkArgNotNull(rs, cs.rs);
                final M result = supplier.get();

                while (rs.next()) {
                    final K key = keyExtractor.apply(rs);
                    final V val = valueExtractor.apply(rs);

                    result.computeIfAbsent(key, k -> new ArrayList<>()).add(val);
                }

                return result;
            };
        }

        /**
         * Creates a {@code ResultExtractor} that groups rows into a {@code Map} and applies a
         * downstream {@code Collector} to the values associated with each key.
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Calculates the average amount per category.
         * ResultExtractor<Map<String, Double>> extractor = ResultExtractor.groupTo(
         * rs -> rs.getString("category"),
         * rs -> rs.getDouble("amount"),
         * Collectors.averagingDouble(Double::doubleValue)
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> input value type for downstream collector
         * @param <D> result type of downstream collector
         * @param keyExtractor a {@code RowMapper} to extract the key from each row
         * @param valueExtractor a {@code RowMapper} to extract the value from each row
         * @param downstream the {@code Collector} for aggregating values associated with each key
         * @return a {@code ResultExtractor} that produces a {@code Map} with collected values
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, or {@code downstream} is {@code null}
         */
        static <K, V, D> ResultExtractor<Map<K, D>> groupTo(final RowMapper<? extends K> keyExtractor, final RowMapper<? extends V> valueExtractor,
                final Collector<? super V, ?, D> downstream) throws IllegalArgumentException {
            return groupTo(keyExtractor, valueExtractor, downstream, Suppliers.ofMap());
        }

        /**
         * Creates a {@code ResultExtractor} that groups rows into a custom {@code Map} and applies a
         * downstream {@code Collector} to the values associated with each key.
         *
         * <p>While rows are read, the map obtained from {@code supplier} holds the collector's intermediate containers, which are
         * replaced by the finished results after the last row. A row for which an extractor or the collector fails adds no new
         * group. After a failure, the map can hold intermediate containers instead of values of type {@code D}: do not read such
         * a map through its declared type.</p>
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Counts the number of items per category, storing results in a TreeMap.
         * ResultExtractor<TreeMap<String, Long>> extractor = ResultExtractor.groupTo(
         * rs -> rs.getString("category"),
         * rs -> rs.getInt("item_id"), // Value extractor can be anything, it's just for the collector
         * Collectors.counting(),
         * TreeMap::new
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> input value type for downstream collector
         * @param <D> result type of downstream collector
         * @param <M> concrete map implementation type
         * @param keyExtractor a {@code RowMapper} to extract the key from each row
         * @param valueExtractor a {@code RowMapper} to extract the value from each row
         * @param downstream the {@code Collector} for aggregating values associated with each key
         * @param supplier provides a new, empty map that accepts the collector's intermediate containers and finished values
         * @return a {@code ResultExtractor} that produces a custom {@code Map} with collected values
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, {@code downstream}, or {@code supplier} is {@code null}
         */
        static <K, V, D, M extends Map<K, D>> ResultExtractor<M> groupTo(final RowMapper<? extends K> keyExtractor, final RowMapper<? extends V> valueExtractor,
                final Collector<? super V, ?, D> downstream, final Supplier<? extends M> supplier) throws IllegalArgumentException {
            N.checkArgNotNull(keyExtractor, cs.keyExtractor);
            N.checkArgNotNull(valueExtractor, cs.valueExtractor);
            N.checkArgNotNull(downstream, cs.downstream);
            N.checkArgNotNull(supplier, cs.supplier);

            // Adapt once when the extractor is built. Plain row callbacks require no metadata.
            final BiRowMapper<K> keys = (rs, ignored) -> keyExtractor.apply(rs);
            final BiRowMapper<V> values = (rs, ignored) -> valueExtractor.apply(rs);
            return rs -> collectGroups(rs, List.of(), keys, values, downstream, supplier);
        }

        /**
         * Creates a {@code ResultExtractor} that converts a {@code ResultSet} into a {@code List}
         * of objects, where each object is created by applying the given {@code rowMapper} to each row.
         *
         * <p>With {@link Columns.ColumnOne#GET_OBJECT}, {@link Columns.ColumnOne#GET_BLOB}, {@link Columns.ColumnOne#GET_CLOB}
         * or {@link Columns.ColumnOne#get(Class)}, a failed extraction releases undelivered handles. Query methods
         * also release these handles if closing fails before delivery. Getter-based array, collection and map
         * mappers release owned handles during extraction and check displaced or declined handles against
         * every returned row. The getter determines ownership for each column (see {@link RowMapper#toArray(ColumnGetter)}).
         * Pre-populated containers stay with their supplier. Explicit {@link Columns.ColumnOne#get(Type)}
         * handlers and custom or composed mappers manage their own resources until delivery.
         * Free returned JDBC arrays, LOBs and SQLXML after use and close returned result sets.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * ResultExtractor<List<String>> nameListExtractor = ResultExtractor.toList(
         * rs -> rs.getString("name")
         * );
         * }</pre>
         *
         * @param <T> list element type
         * @param rowMapper the function to map each row to an element; must not be {@code null}
         * @return a {@code ResultExtractor} that produces a {@code List}
         * @throws IllegalArgumentException if {@code rowMapper} is {@code null}
         */
        static <T> ResultExtractor<List<T>> toList(final RowMapper<? extends T> rowMapper) throws IllegalArgumentException {
            return toList(RowFilter.ALWAYS_TRUE, rowMapper);
        }

        /**
         * Creates a {@code ResultExtractor} that converts a {@code ResultSet} into a {@code List}
         * of objects, including only the rows that satisfy the {@code rowFilter}.
         *
         * <p>Handle ownership follows {@link #toList(RowMapper)}.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Extracts a list of users who are 18 or older.
         * ResultExtractor<List<User>> adultUserExtractor = ResultExtractor.toList(
         *     rs -> rs.getInt("age") >= 18,
         *     rs -> new User(rs.getString("name"), rs.getInt("age"))
         * );
         * }</pre>
         *
         * @param <T> list element type
         * @param rowFilter a predicate to filter rows from the result set; must not be {@code null}
         * @param rowMapper the function to map each accepted row to an element; must not be {@code null}
         * @return a {@code ResultExtractor} that produces a filtered {@code List}
         * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}
         */
        static <T> ResultExtractor<List<T>> toList(final RowFilter rowFilter, final RowMapper<? extends T> rowMapper) throws IllegalArgumentException {
            N.checkArgNotNull(rowFilter, cs.rowFilter);
            N.checkArgNotNull(rowMapper, cs.rowMapper);

            return asListReader(BiResultExtractor.listReader((rs, ignored) -> rowFilter.test(rs), asBiRowMapper(rowMapper)), false);
        }

        /**
         * Creates a {@code ResultExtractor} that converts a {@code ResultSet} into a {@code List} of entities.
         * The mapping from columns to entity properties is done automatically based on column names
         * and property names in the {@code targetClass}. Reference arrays, maps, lists, and single-column
         * scalar targets are also supported, as described by {@link BiRowMapper#to(Class)}.
         *
         * <p>The returned {@code ResultExtractor} is stateless and safe to reuse: a fresh stateful
         * {@code BiRowMapper} is created internally for each {@code ResultSet} that is processed, so
         * no metadata is shared across separate query executions. An empty result produces an empty
         * list without accessing the result set's column metadata.</p>
         *
         * <p>Free any JDBC arrays or SQLXML handles in scalar, array, list and map rows after use, and
         * the LOB handles a {@code Blob} or {@code Clob} scalar target or array component type reads.
         * Failed extraction releases handles in rows it cannot deliver. The caller of {@code apply}
         * remains responsible for closing the result set.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Assumes User class has properties matching column names (e.g., 'id', 'name').
         * ResultExtractor<List<User>> userListExtractor = ResultExtractor.toList(User.class);
         * }</pre>
         *
         * @param <T> entity type
         * @param targetClass the class of the entities to be created
         * @return a {@code ResultExtractor} that produces a {@code List} of entities
         * @throws IllegalArgumentException if {@code targetClass} is {@code null}
         * @see BiResultExtractor#toList(Class)
         */
        static <T> ResultExtractor<List<T>> toList(final Class<? extends T> targetClass) throws IllegalArgumentException {
            N.checkArgNotNull(targetClass, cs.targetClass);

            if (ResultShape.isRowContainer(targetClass)) {
                return (OwnedListReader<List<T>>) (rs, skip, cancelled) -> collectToClass(rs, targetClass, cancelled);
            }
            if (Beans.isBeanClass(targetClass)) {
                return (SkippableResultExtractor<List<T>>) (rs, skip, cancelled) -> skip ? drainRows(rs, List.of(), BiRowFilter.ALWAYS_TRUE, cancelled)
                        : collectToClass(rs, targetClass, cancelled);
            }
            return (SingleColumnOwnedListReader<List<T>>) (rs, skip, cancelled) -> collectToClass(rs, targetClass, cancelled);
        }

        private static <T> List<T> collectToClass(final ResultSet rs, final Class<? extends T> targetClass, final BooleanSupplier cancelled)
                throws SQLException {
            N.checkArgNotNull(rs, cs.rs);
            if (!nextListRow(rs, cancelled)) {
                return new ArrayList<>();
            }
            final BiRowMapper<? extends T> mapper = BiRowMapper.to(targetClass);
            return collectFromCurrentRow(rs, JdbcUtil.columnLabelsUnlessCancelled(rs, cancelled), BiRowFilter.ALWAYS_TRUE, mapper, Integer.MAX_VALUE,
                    new ArrayList<>(), cancelled);
        }

        /**
         * Creates a {@code ResultExtractor} that converts a {@code ResultSet} from a JOIN query
         * into a {@code List} of merged entities. It groups rows by the primary entity's ID
         * and merges related data (e.g., from one-to-many relationships) into collections
         * within each primary entity.
         *
         * <p>This method assumes the {@code targetClass} has identifiable ID properties (e.g., annotated
         * with {@code @Id}). The ID selection is resolved when the returned extractor is applied, so an
         * {@code IllegalArgumentException} is raised then - not by this method - when no ID property can be
         * inferred or an inferred ID column is missing from the result set. If merging fails, or the query cannot
         * deliver the merged list, owned JDBC arrays, SQLXML and LOB handles are released. After a successful merge,
         * an owned handle that no merged entity holds, such as one replaced because rows of the same entity hold
         * different values for a property, is released as well. This includes handles inside {@link java.util.Optional}, Abacus
         * {@code Optional}, {@code Nullable} or {@code Holder}. Cleanup reads only mapped handle properties
         * and their parent paths. Free the owned handles the entities hold after use. Handles lent by custom
         * {@link com.landawn.abacus.type.Type} implementations remain with those types. This also applies to the
         * other {@code toMergedList} overloads.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Assumes User has an ID property and a List<Order> property named "orders".
         * // Alias joined columns to their property paths, for example:
         * // SELECT u.id AS id, u.name AS name, o.id AS "orders.id"
         * // FROM users u JOIN orders o ON u.id = o.user_id
         * ResultExtractor<List<User>> extractor = ResultExtractor.toMergedList(User.class);
         * }</pre>
         *
         * @param <T> entity type
         * @param targetClass the class of the entities to create and merge
         * @return a {@code ResultExtractor} that produces a {@code List} of merged entities
         * @throws IllegalArgumentException if {@code targetClass} is {@code null} or not a bean/entity class
         * @see Dataset#toMergedEntities(Class)
         */
        static <T> ResultExtractor<List<T>> toMergedList(final Class<? extends T> targetClass) throws IllegalArgumentException {
            N.checkArgNotNull(targetClass, cs.targetClass);
            N.checkArgument(Beans.isBeanClass(targetClass), "{} is not a valid entity class with getter/setter methods", targetClass);

            return mergedList(targetClass, dataset -> dataset.toMergedEntities(targetClass));
        }

        // For a query this is one more list of beans: it keeps the handles in the entities until it has closed, and counting
        // the results of a stream only reads the rows.
        private static <T> ResultExtractor<List<T>> mergedList(final Class<? extends T> targetClass, final Function<Dataset, List<T>> merger) {
            return (SkippableResultExtractor<List<T>>) (rs, skip, cancelled) -> skip ? drainRows(rs, List.of(), BiRowFilter.ALWAYS_TRUE, cancelled)
                    : mergeRows(rs, targetClass, null, merger, cancelled);
        }

        private static <R> R mergeRows(final ResultSet rs, final Class<?> targetClass, final Map<String, String> prefixes,
                final Function<? super Dataset, ? extends R> merger, final BooleanSupplier cancelled) throws SQLException {
            N.checkArgNotNull(rs, cs.rs);
            final JdbcUtil.ResultCapture capture = JdbcUtil.ResultCapture.claimBeans();
            try {
                final Dataset dataset;
                // A failed read frees its rows here. Leave a handle that an earlier result of the same query also holds to the query.
                try (var earlier = capture.protectCaptured()) {
                    dataset = JdbcUtil.extractResultSetToDataset(rs, 0, Integer.MAX_VALUE, RowFilter.ALWAYS_TRUE, RowExtractor.forType(targetClass, prefixes),
                            false, cancelled, null);
                }
                Map<Object, Boolean> displaced = null;
                try {
                    final R merged = merger.apply(dataset);
                    displaced = displacedHandles(dataset, targetClass, prefixes, merged);
                    if (displaced != null) {
                        displaced.keySet().removeIf(capture::holds);
                        releaseDisplacedHandles(dataset, displaced);
                        captureHandles(capture, dataset, displaced);
                    }
                    return merged;
                } catch (final Throwable failure) { // NOSONAR - also release on undeclared failures, then rethrow precisely
                    // The intermediate dataset never leaves this extractor. Report its handles instead of freeing them here:
                    // another result of the same query can hold one of them.
                    captureHandles(capture, dataset, displaced);
                    capture.beansFailed(failure);
                    throw failure;
                }
            } finally {
                capture.beansCollected();
            }
        }

        // Reports the handles of the dataset. The query must never free one that a custom Type has lent, that the caller has
        // bound or received before, or that has been released already: a driver can return any of them again for a later page or result.
        private static void captureHandles(final JdbcUtil.ResultCapture capture, final Dataset dataset, final Map<Object, Boolean> released) {
            final Collection<Object> lent = JdbcUtil.borrowedHandles(dataset, ResultShape.CELLS);
            for (int i = 0, count = dataset.columnCount(); i < count; i++) {
                for (final Object cell : dataset.getColumn(i)) {
                    final Object handle = unwrapHolders(cell);
                    if (JdbcUtil.isResultHandle(handle)) {
                        final boolean freed = released != null && released.containsKey(handle);
                        final boolean kept = JdbcUtil.isProtectedHandle(handle);
                        if (!freed || !kept) { // A displaced handle that stays with its owner is not part of the result.
                            final boolean borrowed = lent != null && lent.contains(handle);
                            capture.beanHandle(handle, !freed && !kept && !borrowed, null);
                            if (borrowed) {
                                capture.lend(handle);
                            }
                        }
                    }
                }
            }
        }

        // Repeated ids can leave a handle in the dataset only. Returns those handles, or null if the dataset holds no handle at
        // all. Resolve the paths of columns that actually supplied handles once per merge. Walking every bean property also
        // invoked unrelated computed getters, whose failures prevented the release of all displaced handles.
        private static Map<Object, Boolean> displacedHandles(final Dataset dataset, final Class<?> targetClass, final Map<String, String> prefixes,
                final Object merged) {
            IdentityHashMap<Object, Boolean> unmerged = null;
            final List<String> labels = dataset.columnNames();
            Map<Class<?>, Set<PropInfo>> paths = null;
            for (int i = 0, count = labels.size(); i < count; i++) {
                boolean mapped = false;
                for (final Object cell : dataset.getColumn(i)) {
                    final Object value = unwrapHolders(cell);
                    if (JdbcUtil.isResultHandle(value)) {
                        if (unmerged == null) {
                            unmerged = new IdentityHashMap<>();
                            paths = new IdentityHashMap<>();
                        }
                        if (!mapped) {
                            addHandlePath(paths, targetClass, prefixes, labels.get(i), 0, labels);
                            mapped = true;
                        }
                        unmerged.put(value, Boolean.TRUE);
                    }
                }
            }
            if (unmerged != null) {
                try {
                    removeRetainedHandles(merged, paths, unmerged, new IdentityHashMap<>());
                } catch (final RuntimeException unreadable) { // NOSONAR - a mapped handle property itself is unreadable
                    // Without a complete walk we cannot safely free a handle the returned entities may still use.
                    unmerged.clear();
                }
            }
            return unmerged;
        }

        private static void releaseDisplacedHandles(final Dataset dataset, final Map<Object, Boolean> displaced) {
            final JdbcUtil.ResultCleanup cleanup = new JdbcUtil.ResultCleanup(null);
            // Protect any borrowed custom-Type handles recorded on the dataset before freeing displaced handles.
            cleanup.protectResult(dataset, ResultShape.CELLS);
            for (final Object handle : displaced.keySet()) {
                cleanup.releaseHandle(handle);
            }
            cleanup.rethrowIfChanged(null);
        }

        // Follow the dataset's direct properties and nested join aliases, including table prefixes
        // and singular labels for plural collections. A nested alias is relative to its parent. As in the merge, a configured
        // prefix applies at each level and wins over a property of that name.
        private static void addHandlePath(final Map<Class<?>, Set<PropInfo>> paths, final java.lang.reflect.Type type, final Map<String, String> prefixes,
                final String column, final int start, final List<String> labels) {
            final BeanInfo info = ParserUtil.getBeanInfo(type);
            final String label = column.substring(start);
            PropInfo prop = info.getPropInfo(label);
            final int dot = label.indexOf('.');
            final boolean nested = prop == null && dot > 0 && dot < label.length() - 1;
            if (nested) {
                final String prefix = label.substring(0, dot);
                final String configured = prefixes == null ? null : prefixes.get(prefix);
                prop = configured == null ? null : info.getPropInfo(configured);
                if (prop == null) {
                    prop = info.getPropInfo(prefix);
                }
                if (prop == null) {
                    prop = findUniqueTablePrefixProp(info, prefix); // the merge has already rejected an ambiguous prefix
                }
                if (prop == null) {
                    // Only plural inference needs sibling labels. Don't rescan the columns for ordinary join paths.
                    final String parent = column.substring(0, start);
                    final List<String> siblings = start == 0 ? labels
                            : labels.stream().filter(name -> name.startsWith(parent)).map(name -> name.substring(start)).toList();
                    final String path = JdbcUtil.checkPrefix(info, label, null, siblings);
                    prop = info.getPropInfo(path.substring(0, path.indexOf('.')));
                }
            }
            if (prop == null) {
                return; // An unmatched column was not assigned to an entity.
            }
            paths.computeIfAbsent(info.clazz, ignored -> new LinkedHashSet<>()).add(prop);
            if (nested) {
                // Preserve generic type arguments (e.g. Box<Attachment>) so nested properties do not erase to Object.
                final Type<?> childType = prop.type.isCollection() ? prop.type.elementType() : prop.type;
                if (childType != null && childType.isBean()) {
                    addHandlePath(paths, childType.reflectType(), prefixes, column, start + dot + 1, labels);
                }
            }
        }

        private static void removeRetainedHandles(final Object wrapped, final Map<Class<?>, Set<PropInfo>> paths, final Map<Object, Boolean> unmerged,
                final Map<Object, Boolean> visited) {
            if (wrapped == null || unmerged.isEmpty()) {
                return;
            }
            final Object value = unwrapHolders(wrapped);
            if (value == null || unmerged.remove(value) != null || visited.put(value, Boolean.TRUE) != null) {
                return;
            }
            final Set<PropInfo> properties = paths.get(value.getClass());
            if (properties != null) {
                for (final PropInfo property : properties) {
                    if (unmerged.isEmpty()) {
                        break;
                    }
                    removeRetainedHandles(property.getPropValue(value), paths, unmerged, visited);
                }
            } else if (value instanceof final Collection<?> c) {
                for (final Object element : c) {
                    removeRetainedHandles(element, paths, unmerged, visited);
                }
            } else if (value instanceof final Map<?, ?> m) {
                for (final Map.Entry<?, ?> entry : m.entrySet()) {
                    removeRetainedHandles(entry.getKey(), paths, unmerged, visited);
                    removeRetainedHandles(entry.getValue(), paths, unmerged, visited);
                }
            } else if (value instanceof final Object[] array) {
                for (final Object element : array) {
                    removeRetainedHandles(element, paths, unmerged, visited);
                }
            }
        }

        /**
         * Creates a {@code ResultExtractor} that converts a {@code ResultSet} into a {@code List} of
         * merged entities, using a specific property to identify unique entities for merging.
         * This is useful when the default ID detection is not sufficient.
         *
         * <p>{@code idPropNameForMerge} is matched against the result set's columns when the returned extractor is
         * applied, so an {@code IllegalArgumentException} is raised then - not by this method - if no matching column
         * is found.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Merge User entities based on the 'email' property instead of 'id'.
         * ResultExtractor<List<User>> extractor = ResultExtractor.toMergedList(User.class, "email");
         * }</pre>
         *
         * @param <T> entity type
         * @param targetClass the class of the entities to create and merge
         * @param idPropNameForMerge the property name to use for identifying unique entities to merge
         * @return a {@code ResultExtractor} that produces a {@code List} of merged entities
         * @throws IllegalArgumentException if {@code targetClass} is {@code null} or not a bean/entity class,
         *         or if {@code idPropNameForMerge} is {@code null} or empty
         * @see Dataset#toMergedEntities(String, Class)
         */
        static <T> ResultExtractor<List<T>> toMergedList(final Class<? extends T> targetClass, final String idPropNameForMerge)
                throws IllegalArgumentException {
            N.checkArgNotNull(targetClass, cs.targetClass);
            N.checkArgument(Beans.isBeanClass(targetClass), "{} is not a valid entity class with getter/setter methods", targetClass);
            N.checkArgNotEmpty(idPropNameForMerge, cs.idPropNameForMerge);

            return mergedList(targetClass, dataset -> dataset.toMergedEntities(idPropNameForMerge, targetClass));
        }

        /**
         * Creates a {@code ResultExtractor} that converts a {@code ResultSet} into a {@code List} of
         * merged entities, using a composite key (multiple properties) to identify unique entities for merging.
         *
         * <p>The key properties are matched against the result set's columns when the returned extractor is
         * applied, so an {@code IllegalArgumentException} is raised then - not by this method - if any of them
         * has no matching column.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Merge Order entities based on a composite key of 'customerId' and 'orderDate'.
         * ResultExtractor<List<Order>> extractor = ResultExtractor.toMergedList(
         * Order.class,
         * List.of("customerId", "orderDate")
         * );
         * }</pre>
         *
         * @param <T> entity type
         * @param targetClass the class of the entities to create and merge
         * @param idPropNamesForMerge the collection of property names that form the composite key for merging
         * @return a {@code ResultExtractor} that produces a {@code List} of merged entities
         * @throws IllegalArgumentException if {@code targetClass} is {@code null} or not a bean/entity class,
         *         or if {@code idPropNamesForMerge} is {@code null}, empty, or contains a {@code null} or empty element
         * @see Dataset#toMergedEntities(Collection, Collection, Class)
         */
        static <T> ResultExtractor<List<T>> toMergedList(final Class<? extends T> targetClass, final Collection<String> idPropNamesForMerge)
                throws IllegalArgumentException {
            N.checkArgNotNull(targetClass, cs.targetClass);
            N.checkArgument(Beans.isBeanClass(targetClass), "{} is not a valid entity class with getter/setter methods", targetClass);
            N.checkArgNotEmpty(idPropNamesForMerge, cs.idPropNamesForMerge);

            final List<String> configuredIdPropNamesForMerge = new ArrayList<>(idPropNamesForMerge.size());

            for (final String propName : idPropNamesForMerge) {
                N.checkArgument(Strings.isNotEmpty(propName), "'idPropNamesForMerge' cannot contain null or empty elements: %s", idPropNamesForMerge);
                configuredIdPropNamesForMerge.add(propName);
            }

            return mergedList(targetClass, dataset -> dataset.toMergedEntities(configuredIdPropNamesForMerge, dataset.columnNames(), targetClass));
        }

        /**
         * Creates a {@code ResultExtractor} that converts a {@code ResultSet} into a {@code Dataset}.
         * Column types within the {@code Dataset} are inferred from the properties of the provided {@code entityClassForExtractor}.
         * Free JDBC arrays, SQLXML and LOB handles read by built-in column readers after use. The extractor
         * releases these handles if a read fails, including values in a partial row. Handles lent by custom
         * {@link com.landawn.abacus.type.Type} implementations remain with those types.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // The resulting Dataset will have columns with types matching User properties.
         * ResultExtractor<Dataset> extractor = ResultExtractor.toDataset(User.class);
         * }</pre>
         *
         * @param entityClassForExtractor the class used to map column names to property types
         * @return a {@code ResultExtractor} that produces a {@code Dataset}
         * @throws IllegalArgumentException if {@code entityClassForExtractor} is {@code null} or not a bean/entity class
         */
        static ResultExtractor<Dataset> toDataset(final Class<?> entityClassForExtractor) throws IllegalArgumentException {
            return toDataset(entityClassForExtractor, null);
        }

        /**
         * Creates a {@code ResultExtractor} that converts a {@code ResultSet} into a {@code Dataset}
         * using nested bean properties to determine the column value types. Prefix mappings
         * resolve those properties for JOIN queries; the dataset retains the original column labels.
         * The caller owns JDBC arrays, SQLXML and LOB handles read by built-in column readers. A failed
         * extraction releases these handles in completed and partial rows. Handles lent by custom
         * {@link com.landawn.abacus.type.Type} implementations remain with those types.
         *
         * <p>A fresh row extractor is created for each result set, so this extractor can be reused
         * across different column layouts. A non-empty {@code prefixAndPropNameMap} is snapshotted
         * when this method is called (preserving the comparator of a {@link SortedMap}); later changes
         * to the caller's map do not affect this extractor.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // For columns labeled 'u.id' and 'u.name', maps them to the 'user' property's 'id' and 'name'.
         * Map<String, String> prefixMap = Map.of("u", "user");
         * // UserView has a nested User property named "user".
         * ResultExtractor<Dataset> extractor = ResultExtractor.toDataset(UserView.class, prefixMap);
         * }</pre>
         *
         * @param entityClassForExtractor the class used to map fields from columns
         * @param prefixAndPropNameMap a map where keys are the column-label prefix preceding a {@code .}; values are the corresponding bean property name.
         *        May be {@code null} or empty, in which case no prefix remapping is applied.
         * @return a {@code ResultExtractor} that produces a {@code Dataset}
         * @throws IllegalArgumentException if {@code entityClassForExtractor} is {@code null} or not a bean/entity class
         */
        static ResultExtractor<Dataset> toDataset(final Class<?> entityClassForExtractor, final Map<String, String> prefixAndPropNameMap)
                throws IllegalArgumentException {
            N.checkArgNotNull(entityClassForExtractor, cs.entityClassForExtractor);
            N.checkArgument(Beans.isBeanClass(entityClassForExtractor), "{} is not a valid entity class with getter/setter methods", entityClassForExtractor);

            final Map<String, String> configuredPrefixes = N.isEmpty(prefixAndPropNameMap) ? null : copyPrefixes(prefixAndPropNameMap);

            return (OwnedDatasetExtractor) rs -> JdbcUtil.extractData(rs,
                    rowExtractorForType(entityClassForExtractor, ParserUtil.getBeanInfo(entityClassForExtractor), null, configuredPrefixes));
        }

        /**
         * Creates a {@code ResultExtractor} that converts a {@code ResultSet} into a {@code Dataset},
         * including only the rows that satisfy the specified filter.
         * The caller must free JDBC arrays and SQLXML handles in the result. A filter or read
         * failure releases undelivered handles read by the extractor.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Creates a Dataset containing only active records.
         * ResultExtractor<Dataset> extractor = ResultExtractor.toDataset(
         * rs -> rs.getBoolean("is_active")
         * );
         * }</pre>
         *
         * @param rowFilter a predicate to filter rows
         * @return a {@code ResultExtractor} that produces a filtered {@code Dataset}
         * @throws IllegalArgumentException if {@code rowFilter} is {@code null}
         */
        static ResultExtractor<Dataset> toDataset(final RowFilter rowFilter) throws IllegalArgumentException {
            N.checkArgNotNull(rowFilter, cs.rowFilter);

            return (OwnedDatasetExtractor) rs -> JdbcUtil.extractData(rs, rowFilter);
        }

        /**
         * Creates a {@code ResultExtractor} that converts a {@code ResultSet} into a {@code Dataset}
         * using a custom {@code RowExtractor} for fine-grained control over value extraction.
         * Built-in extractors from {@link RowExtractor#forType(Class)} and {@link RowExtractor#builder()}
         * track ownership per column and release owned JDBC
         * handles if a read fails. Custom types and callbacks retain ownership of handles they lend.
         *
         * <p>The same {@code rowExtractor} instance is used for every {@code ResultSet} this extractor processes, so the
         * returned extractor is not thread-safe if {@code rowExtractor} is stateful. An extractor from
         * {@link RowExtractor#forType(Class)} or {@link RowExtractor#builder()} re-initializes itself for a result set whose
         * column layout differs from the previous one, so it can serve different query structures.</p>
         *
         * @param rowExtractor the custom row extractor to process each row
         * @return a {@code ResultExtractor} that produces a {@code Dataset}
         * @throws IllegalArgumentException if {@code rowExtractor} is {@code null}
         */
        static ResultExtractor<Dataset> toDataset(final RowExtractor rowExtractor) throws IllegalArgumentException {
            N.checkArgNotNull(rowExtractor, cs.rowExtractor);

            if (rowExtractor instanceof OwnedRowExtractor || rowExtractor instanceof MixedRowExtractor) {
                return (OwnedDatasetExtractor) rs -> JdbcUtil.extractData(rs, rowExtractor);
            }
            return rs -> JdbcUtil.extractData(rs, rowExtractor);
        }

        /**
         * Creates a {@code ResultExtractor} that converts a {@code ResultSet} into a {@code Dataset}
         * using both a filter and a custom row extractor.
         * Built-in extractors from {@link RowExtractor#forType(Class)} and {@link RowExtractor#builder()}
         * track ownership per column and release owned JDBC
         * handles if filtering or reading fails. Custom types and callbacks retain ownership of handles they lend.
         *
         * <p>The same {@code rowFilter} and {@code rowExtractor} instances are used for every {@code ResultSet}
         * this extractor processes. The extractor from {@link RowExtractor#forType(Class)} in the example below
         * re-initializes itself for a result set whose column layout differs from the previous one.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * ResultExtractor<Dataset> extractor = ResultExtractor.toDataset(
         * rs -> rs.getInt("status") > 0,       // Filter for positive status
         * RowExtractor.forType(User.class)    // Use User class for type info
         * );
         * }</pre>
         *
         * @param rowFilter a predicate to filter rows
         * @param rowExtractor the custom row extractor to process each accepted row
         * @return a {@code ResultExtractor} that produces a filtered {@code Dataset}
         * @throws IllegalArgumentException if {@code rowFilter} or {@code rowExtractor} is {@code null}
         */
        static ResultExtractor<Dataset> toDataset(final RowFilter rowFilter, final RowExtractor rowExtractor) throws IllegalArgumentException {
            N.checkArgNotNull(rowFilter, cs.rowFilter);
            N.checkArgNotNull(rowExtractor, cs.rowExtractor);

            if (rowExtractor instanceof OwnedRowExtractor || rowExtractor instanceof MixedRowExtractor) {
                return (OwnedDatasetExtractor) rs -> JdbcUtil.extractData(rs, 0, Integer.MAX_VALUE, rowFilter, rowExtractor, false);
            }
            return rs -> JdbcUtil.extractData(rs, 0, Integer.MAX_VALUE, rowFilter, rowExtractor, false);
        }

        /**
         * Creates a {@code ResultExtractor} that first converts the {@code ResultSet} to a {@code Dataset}
         * and then applies a transformation function to it.
         *
         * <p>The intermediate dataset is read as by {@link #TO_DATASET}. {@code after} takes over the JDBC arrays and
         * SQLXML handles it holds: they are not released if {@code after} throws.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Converts the ResultSet to a Dataset, then to a List of Users.
         * ResultExtractor<List<User>> extractor = ResultExtractor.toDatasetAndThen(
         * dataset -> dataset.toList(User.class)
         * );
         * }</pre>
         *
         * @param <R> final result type
         * @param after the function to apply to the intermediate {@code Dataset}
         * @return a {@code ResultExtractor} that produces the transformed result
         * @throws IllegalArgumentException if {@code after} is {@code null}
         */
        static <R> ResultExtractor<R> toDatasetAndThen(final Throwables.Function<? super Dataset, ? extends R, SQLException> after)
                throws IllegalArgumentException {
            return TO_DATASET.andThen(after);
        }
    }

    /**
     * A functional interface for extracting a result from a {@code ResultSet}, with access to
     * the list of column labels from the result set's metadata. This is useful when the
     * extraction logic needs to be dynamic based on the columns present in the result.
     *
     * <p><b>Important Note:</b> Like {@code ResultExtractor}, the {@code ResultSet} passed to
     * the {@code apply} method will typically be closed automatically after the method returns.
     * Do not attempt to return or store the {@code ResultSet} itself.</p>
     *
     * <p>A direct call to {@code apply} does not close the result set; its caller retains ownership.
     * Factories accepting mapper or filter instances retain those callbacks, including their
     * state and any restrictions on reuse or concurrent use.</p>
     *
     * <p>Only {@link #TO_DATASET} and the {@code toList} factories release JDBC handles (arrays, LOBs, SQLXML) of rows
     * that cannot be delivered, as each of them describes. The {@code toMap}, {@code toMultimap} and {@code groupTo}
     * factories, and an extractor composed with {@code andThen}, do not track handles: a built-in array, collection or
     * map mapper used as a key or value extractor still releases the handles of a row it cannot complete, but the handles
     * in completed rows are not released when a later row, the extraction or the query fails.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Example: Extracting a map where keys are column names
     * BiResultExtractor<Map<String, Object>> dynamicExtractor = (rs, columnLabels) -> {
     *     Map<String, Object> firstRow = new HashMap<>();
     *     if (rs.next()) {
     *         for (int i = 0; i < columnLabels.size(); i++) {
     *             firstRow.put(columnLabels.get(i), rs.getObject(i + 1));
     *         }
     *     }
     *     return firstRow;
     * };
     * }</pre>
     *
     * @param <T> result type
     */
    @FunctionalInterface
    public interface BiResultExtractor<T> extends Throwables.BiFunction<ResultSet, List<String>, T, SQLException> {

        /**
         * A pre-defined {@code BiResultExtractor} that converts a {@code ResultSet} to a {@code Dataset}.
         * If the {@code ResultSet} is {@code null}, it returns an empty {@code Dataset}. The
         * {@code columnLabels} argument is ignored; this extractor reads metadata from the {@code ResultSet}
         * directly via {@link JdbcUtil#extractData(ResultSet)}.
         * Free any JDBC arrays and SQLXML handles in the returned dataset after use.
         * A failed extraction releases the handles it has read, including those of a partial row.
         */
        BiResultExtractor<Dataset> TO_DATASET = (OwnedBiDatasetExtractor) (rs, columnLabels) -> {
            if (rs == null) {
                return N.newEmptyDataset();
            }

            return JdbcUtil.extractData(rs);
        };

        /**
         * Extracts a result from the given {@code ResultSet} using column label information.
         *
         * <p><b>Warning:</b> The input {@code ResultSet} will often be closed by the calling
         * framework immediately after this method completes. Do not return the {@code ResultSet}
         * or any resources tied to it.</p>
         *
         * @param rs the {@code ResultSet} to extract data from
         * @param columnLabels the list of column labels from the result set's metadata
         * @return the extracted result
         * @throws SQLException if reading JDBC rows, columns, or metadata during extraction fails.
         */
        @Override
        T apply(ResultSet rs, List<String> columnLabels) throws SQLException;

        /**
         * Returns a composed {@code BiResultExtractor} that first applies this extractor to
         * the {@code ResultSet} and then applies the {@code after} function to the result.
         *
         * <p>The composed extractor does not keep the JDBC handle ownership of this extractor: handles in the
         * intermediate result pass to {@code after}, and are not released if {@code after} throws or the query
         * fails before it delivers the composed result.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiResultExtractor<List<User>> users = BiResultExtractor.toList(User.class);
         * BiResultExtractor<Integer> count = users.andThen(List::size);
         * }</pre>
         *
         * @param <R> result type of the {@code after} function
         * @param after the function to apply after this extractor is applied
         * @return a composed {@code BiResultExtractor}
         * @throws IllegalArgumentException if {@code after} is {@code null}
         */
        default <R> BiResultExtractor<R> andThen(final Throwables.Function<? super T, ? extends R, SQLException> after) throws IllegalArgumentException {
            N.checkArgNotNull(after, cs.after);

            return (rs, columnLabels) -> after.apply(apply(rs, columnLabels));
        }

        /**
         * Creates a {@code BiResultExtractor} that processes a {@code ResultSet} into a {@code Map}.
         * Each row is mapped to a key-value pair. Throws an {@code IllegalStateException} on duplicate keys.
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiResultExtractor<Map<Integer, String>> extractor = BiResultExtractor.toMap(
         * (rs, cols) -> rs.getInt("id"),
         * (rs, cols) -> rs.getString("name")
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param keyExtractor a {@code BiRowMapper} to extract the key from each row; must not be {@code null}
         * @param valueExtractor a {@code BiRowMapper} to extract the value from each row; must not be {@code null}
         * @return a {@code BiResultExtractor} that produces a {@code Map}
         * @throws IllegalArgumentException if {@code keyExtractor} or {@code valueExtractor} is {@code null}
         */
        static <K, V> BiResultExtractor<Map<K, V>> toMap(final BiRowMapper<? extends K> keyExtractor, final BiRowMapper<? extends V> valueExtractor)
                throws IllegalArgumentException {
            return toMap(keyExtractor, valueExtractor, Suppliers.ofMap());
        }

        /**
         * Creates a {@code BiResultExtractor} that processes a {@code ResultSet} into a custom {@code Map}.
         * Each row is mapped to a key-value pair. Throws an {@code IllegalStateException} on duplicate keys.
         * This method allows specifying a custom map implementation (e.g., LinkedHashMap, TreeMap).
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Create a LinkedHashMap to preserve insertion order
         * BiResultExtractor<LinkedHashMap<Integer, String>> extractor = BiResultExtractor.toMap(
         *     (rs, cols) -> rs.getInt("id"),
         *     (rs, cols) -> rs.getString("name"),
         *     () -> new LinkedHashMap<>()   // not LinkedHashMap::new: ambiguous with the BinaryOperator overload
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param <M> concrete map implementation type
         * @param keyExtractor a {@code BiRowMapper} to extract the key from each row
         * @param valueExtractor a {@code BiRowMapper} to extract the value from each row
         * @param supplier a {@code Supplier} that provides a new, empty {@code Map} instance
         * @return a {@code BiResultExtractor} that produces a custom {@code Map}
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, or {@code supplier} is {@code null}
         */
        static <K, V, M extends Map<K, V>> BiResultExtractor<M> toMap(final BiRowMapper<? extends K> keyExtractor,
                final BiRowMapper<? extends V> valueExtractor, final Supplier<? extends M> supplier) throws IllegalArgumentException {
            return toMap(keyExtractor, valueExtractor, Fn.throwingMerger(), supplier);
        }

        /**
         * Creates a {@code BiResultExtractor} that processes a {@code ResultSet} into a {@code Map},
         * with a specified function to merge values of duplicate keys.
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiResultExtractor<Map<String, Integer>> extractor = BiResultExtractor.toMap(
         * (rs, cols) -> rs.getString("category"),
         * (rs, cols) -> rs.getInt("value"),
         * Integer::sum // Sum values for duplicate keys
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param keyExtractor a {@code BiRowMapper} to extract the key from each row
         * @param valueExtractor a {@code BiRowMapper} to extract the value from each row
         * @param mergeFunction a function to resolve collisions for the same key
         * @return a {@code BiResultExtractor} that produces a {@code Map}
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, or {@code mergeFunction} is {@code null}
         * @see Fn#throwingMerger()
         * @see Fn#replacingMerger()
         * @see Fn#ignoringMerger()
         */
        static <K, V> BiResultExtractor<Map<K, V>> toMap(final BiRowMapper<? extends K> keyExtractor, final BiRowMapper<? extends V> valueExtractor,
                final BinaryOperator<V> mergeFunction) throws IllegalArgumentException {
            return toMap(keyExtractor, valueExtractor, mergeFunction, Suppliers.ofMap());
        }

        /**
         * Creates a {@code BiResultExtractor} that processes a {@code ResultSet} into a custom {@code Map},
         * with a specified function to merge values of duplicate keys. This is the most flexible toMap variant
         * for BiResultExtractor, allowing both custom map type and duplicate key handling.
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Sum values for duplicate keys, storing in a TreeMap
         * BiResultExtractor<TreeMap<String, Integer>> extractor = BiResultExtractor.toMap(
         *     (rs, cols) -> rs.getString("category"),
         *     (rs, cols) -> rs.getInt("amount"),
         *     Integer::sum,
         *     TreeMap::new
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param <M> concrete map implementation type
         * @param keyExtractor a {@code BiRowMapper} to extract the key from each row
         * @param valueExtractor a {@code BiRowMapper} to extract the value from each row
         * @param mergeFunction a function to resolve collisions for the same key
         * @param supplier a {@code Supplier} that provides a new, empty {@code Map} instance
         * @return a {@code BiResultExtractor} that produces a custom {@code Map}
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, {@code mergeFunction}, or {@code supplier} is {@code null}
         * @see Fn#throwingMerger()
         * @see Fn#replacingMerger()
         * @see Fn#ignoringMerger()
         */
        static <K, V, M extends Map<K, V>> BiResultExtractor<M> toMap(final BiRowMapper<? extends K> keyExtractor,
                final BiRowMapper<? extends V> valueExtractor, final BinaryOperator<V> mergeFunction, final Supplier<? extends M> supplier)
                throws IllegalArgumentException {
            N.checkArgNotNull(keyExtractor, cs.keyExtractor);
            N.checkArgNotNull(valueExtractor, cs.valueExtractor);
            N.checkArgNotNull(mergeFunction, cs.mergeFunction);
            N.checkArgNotNull(supplier, cs.supplier);

            return (rs, columnLabels) -> {
                N.checkArgNotNull(rs, cs.rs);
                final M result = supplier.get();

                while (rs.next()) {
                    JdbcUtil.merge(result, keyExtractor.apply(rs, columnLabels), valueExtractor.apply(rs, columnLabels), mergeFunction);
                }

                return result;
            };
        }

        /**
         * Creates a {@code BiResultExtractor} that groups rows into a {@code Map} and applies a
         * downstream {@code Collector} to the values associated with each key.
         *
         * @param <K> map key type
         * @param <V> input value type for downstream collector
         * @param <D> result type of downstream collector
         * @param keyExtractor a {@code BiRowMapper} to extract the key from each row
         * @param valueExtractor a {@code BiRowMapper} to extract the value from each row
         * @param downstream the {@code Collector} to process values for each key
         * @return a {@code BiResultExtractor} that produces a {@code Map}
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, or {@code downstream} is {@code null}
         * @see #groupTo(BiRowMapper, BiRowMapper, Collector)
         * @deprecated Replaced by {@link #groupTo(BiRowMapper, BiRowMapper, Collector)} which has a more descriptive name.
         */
        @Deprecated
        static <K, V, D> BiResultExtractor<Map<K, D>> toMap(final BiRowMapper<? extends K> keyExtractor, final BiRowMapper<? extends V> valueExtractor,
                final Collector<? super V, ?, D> downstream) throws IllegalArgumentException {
            return groupTo(keyExtractor, valueExtractor, downstream);
        }

        /**
         * Creates a {@code BiResultExtractor} that groups rows into a custom {@code Map} and applies a
         * downstream {@code Collector} to the values associated with each key.
         *
         * @param <K> map key type
         * @param <V> input value type for downstream collector
         * @param <D> result type of downstream collector
         * @param <M> concrete map implementation type
         * @param keyExtractor a {@code BiRowMapper} to extract the key from each row
         * @param valueExtractor a {@code BiRowMapper} to extract the value from each row
         * @param downstream the {@code Collector} to process values for each key
         * @param supplier a {@code Supplier} that provides a new, empty {@code Map} instance
         * @return a {@code BiResultExtractor} that produces a custom {@code Map}
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, {@code downstream}, or {@code supplier} is {@code null}
         * @see #groupTo(BiRowMapper, BiRowMapper, Collector, Supplier)
         * @deprecated Replaced by {@link #groupTo(BiRowMapper, BiRowMapper, Collector, Supplier)} which has a more descriptive name.
         */
        @Deprecated
        static <K, V, D, M extends Map<K, D>> BiResultExtractor<M> toMap(final BiRowMapper<? extends K> keyExtractor,
                final BiRowMapper<? extends V> valueExtractor, final Collector<? super V, ?, D> downstream, final Supplier<? extends M> supplier)
                throws IllegalArgumentException {
            return groupTo(keyExtractor, valueExtractor, downstream, supplier);
        }

        /**
         * Creates a {@code BiResultExtractor} that groups rows into a {@code ListMultimap}, where
         * each key can be associated with multiple values.
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiResultExtractor<ListMultimap<String, Integer>> extractor = BiResultExtractor.toMultimap(
         * (rs, cols) -> rs.getString("category"),
         * (rs, cols) -> rs.getInt("value")
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param keyExtractor a {@code BiRowMapper} to extract the key from each row
         * @param valueExtractor a {@code BiRowMapper} to extract the value from each row
         * @return a {@code BiResultExtractor} that produces a {@code ListMultimap}
         * @throws IllegalArgumentException if {@code keyExtractor} or {@code valueExtractor} is {@code null}
         */
        static <K, V> BiResultExtractor<ListMultimap<K, V>> toMultimap(final BiRowMapper<? extends K> keyExtractor,
                final BiRowMapper<? extends V> valueExtractor) throws IllegalArgumentException {
            return toMultimap(keyExtractor, valueExtractor, Suppliers.ofListMultimap());
        }

        /**
         * Creates a {@code BiResultExtractor} that groups rows into a custom {@code Multimap}.
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param <C> collection type for values
         * @param <M> concrete multimap implementation type
         * @param keyExtractor a {@code BiRowMapper} to extract the key from each row
         * @param valueExtractor a {@code BiRowMapper} to extract the value from each row
         * @param multimapSupplier a {@code Supplier} that provides a new, empty {@code Multimap} instance
         * @return a {@code BiResultExtractor} that produces a custom {@code Multimap}
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, or {@code multimapSupplier} is {@code null}
         */
        static <K, V, C extends Collection<V>, M extends Multimap<K, V, C>> BiResultExtractor<M> toMultimap(final BiRowMapper<? extends K> keyExtractor,
                final BiRowMapper<? extends V> valueExtractor, final Supplier<? extends M> multimapSupplier) throws IllegalArgumentException {
            N.checkArgNotNull(keyExtractor, cs.keyExtractor);
            N.checkArgNotNull(valueExtractor, cs.valueExtractor);
            N.checkArgNotNull(multimapSupplier, cs.multimapSupplier);

            return (rs, columnLabels) -> {
                N.checkArgNotNull(rs, cs.rs);
                final M result = multimapSupplier.get();

                while (rs.next()) {
                    result.put(keyExtractor.apply(rs, columnLabels), valueExtractor.apply(rs, columnLabels));
                }

                return result;
            };
        }

        /**
         * Creates a {@code BiResultExtractor} that groups rows into a {@code Map} where each key is
         * associated with a {@code List} of values. Values are added to each key's list in the order
         * the rows are read from the {@code ResultSet}.
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Group employee names by their department
         * BiResultExtractor<Map<String, List<String>>> extractor = BiResultExtractor.groupTo(
         *     (rs, cols) -> rs.getString("department"),
         *     (rs, cols) -> rs.getString("name"));
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param keyExtractor a {@code BiRowMapper} to extract the key from each row
         * @param valueExtractor a {@code BiRowMapper} to extract the value from each row
         * @return a {@code BiResultExtractor} that produces a {@code Map} with {@code List} values
         * @throws IllegalArgumentException if {@code keyExtractor} or {@code valueExtractor} is {@code null}
         */
        static <K, V> BiResultExtractor<Map<K, List<V>>> groupTo(final BiRowMapper<? extends K> keyExtractor, final BiRowMapper<? extends V> valueExtractor)
                throws IllegalArgumentException {
            return groupTo(keyExtractor, valueExtractor, Suppliers.ofMap());
        }

        /**
         * Creates a {@code BiResultExtractor} that groups rows into a custom {@code Map} where each key is
         * associated with a {@code List} of values. The supplied map controls iteration order and concrete
         * map type (e.g., {@code LinkedHashMap} to preserve key insertion order, {@code TreeMap} to sort keys).
         *
         * <p>The map obtained from {@code supplier} is filled while the result set is read. If the result set or an extractor
         * fails, the map keeps the groups of the rows read before; the failing row adds nothing, not even an empty group.</p>
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Group values into a LinkedHashMap to preserve key insertion order
         * BiResultExtractor<LinkedHashMap<String, List<Integer>>> extractor = BiResultExtractor.groupTo(
         *     (rs, cols) -> rs.getString("category"),
         *     (rs, cols) -> rs.getInt("value"),
         *     LinkedHashMap::new);
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> map value type
         * @param <M> concrete map implementation type
         * @param keyExtractor a {@code BiRowMapper} to extract the key from each row
         * @param valueExtractor a {@code BiRowMapper} to extract the value from each row
         * @param supplier a {@code Supplier} that provides a new, empty {@code Map} instance
         * @return a {@code BiResultExtractor} that produces a custom {@code Map} with {@code List} values
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, or {@code supplier} is {@code null}
         */
        static <K, V, M extends Map<K, List<V>>> BiResultExtractor<M> groupTo(final BiRowMapper<? extends K> keyExtractor,
                final BiRowMapper<? extends V> valueExtractor, final Supplier<? extends M> supplier) throws IllegalArgumentException {
            N.checkArgNotNull(keyExtractor, cs.keyExtractor);
            N.checkArgNotNull(valueExtractor, cs.valueExtractor);
            N.checkArgNotNull(supplier, cs.supplier);

            return (rs, columnLabels) -> {
                N.checkArgNotNull(rs, cs.rs);
                final M result = supplier.get();

                while (rs.next()) {
                    final K key = keyExtractor.apply(rs, columnLabels);
                    final V val = valueExtractor.apply(rs, columnLabels);

                    result.computeIfAbsent(key, k -> new ArrayList<>()).add(val);
                }

                return result;
            };
        }

        /**
         * Creates a {@code BiResultExtractor} that groups rows into a {@code Map} and applies a
         * downstream {@code Collector} to the values associated with each key.
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiResultExtractor<Map<String, Double>> extractor = BiResultExtractor.groupTo(
         * (rs, cols) -> rs.getString("category"),
         * (rs, cols) -> rs.getDouble("amount"),
         * Collectors.summingDouble(Double::doubleValue)
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> input value type for downstream collector
         * @param <D> result type of downstream collector
         * @param keyExtractor a {@code BiRowMapper} to extract the key from each row
         * @param valueExtractor a {@code BiRowMapper} to extract the value from each row
         * @param downstream the {@code Collector} for aggregating values associated with each key
         * @return a {@code BiResultExtractor} that produces a {@code Map} with collected values
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, or {@code downstream} is {@code null}
         */
        static <K, V, D> BiResultExtractor<Map<K, D>> groupTo(final BiRowMapper<? extends K> keyExtractor, final BiRowMapper<? extends V> valueExtractor,
                final Collector<? super V, ?, D> downstream) throws IllegalArgumentException {
            return groupTo(keyExtractor, valueExtractor, downstream, Suppliers.ofMap());
        }

        /**
         * Creates a {@code BiResultExtractor} that groups rows into a custom {@code Map} and applies a
         * downstream {@code Collector} to the values associated with each key.
         *
         * <p>While rows are read, the map obtained from {@code supplier} holds the collector's intermediate containers, which are
         * replaced by the finished results after the last row. A row for which an extractor or the collector fails adds no new
         * group. After a failure, the map can hold intermediate containers instead of values of type {@code D}: do not read such
         * a map through its declared type.</p>
         *
         * <p>If a later row or a close fails, the JDBC handles in the rows already mapped are not released. For values that
         * hold JDBC handles, read a list with {@link #toList(Class)} and build the result from it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiResultExtractor<TreeMap<String, Long>> extractor = BiResultExtractor.groupTo(
         * (rs, cols) -> rs.getString("category"),
         * (rs, cols) -> rs.getInt("count"), // Value extractor provides input to collector
         * Collectors.counting(),
         * TreeMap::new
         * );
         * }</pre>
         *
         * @param <K> map key type
         * @param <V> input value type for collector
         * @param <D> result type of downstream collector
         * @param <M> resulting map type
         * @param keyExtractor a {@code BiRowMapper} to extract the key from each row
         * @param valueExtractor a {@code BiRowMapper} to extract the value from each row
         * @param downstream the {@code Collector} for aggregating values associated with each key
         * @param supplier provides a new, empty map that accepts the collector's intermediate containers and finished values
         * @return a {@code BiResultExtractor} that produces a custom {@code Map} with collected values
         * @throws IllegalArgumentException if {@code keyExtractor}, {@code valueExtractor}, {@code downstream}, or {@code supplier} is {@code null}
         */
        static <K, V, D, M extends Map<K, D>> BiResultExtractor<M> groupTo(final BiRowMapper<? extends K> keyExtractor,
                final BiRowMapper<? extends V> valueExtractor, final Collector<? super V, ?, D> downstream, final Supplier<? extends M> supplier)
                throws IllegalArgumentException {
            N.checkArgNotNull(keyExtractor, cs.keyExtractor);
            N.checkArgNotNull(valueExtractor, cs.valueExtractor);
            N.checkArgNotNull(downstream, cs.downstream);
            N.checkArgNotNull(supplier, cs.supplier);

            return (rs, columnLabels) -> collectGroups(rs, columnLabels, keyExtractor, valueExtractor, downstream, supplier);
        }

        /**
         * Creates a {@code BiResultExtractor} that converts a {@code ResultSet} into a {@code List}
         * of objects, where each object is created by applying the given {@code rowMapper} to each row.
         *
         * <p>Built-in scalar, array, collection and map readers release undelivered handles on extraction failure.
         * A displaced or declined handle is kept if any returned row still uses it. Pre-populated containers stay
         * with their supplier. Custom mappers manage their own resources.
         * Free returned JDBC arrays, LOBs and SQLXML after use and close returned result sets.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiResultExtractor<List<String>> extractor = BiResultExtractor.toList(
         * (rs, cols) -> rs.getString("name")
         * );
         * }</pre>
         *
         * @param <T> list element type
         * @param rowMapper the function to map each row to an element
         * @return a {@code BiResultExtractor} that produces a {@code List}
         * @throws IllegalArgumentException if {@code rowMapper} is {@code null}
         */
        static <T> BiResultExtractor<List<T>> toList(final BiRowMapper<? extends T> rowMapper) throws IllegalArgumentException {
            return toList(BiRowFilter.ALWAYS_TRUE, rowMapper);
        }

        /**
         * Creates a {@code BiResultExtractor} that converts a {@code ResultSet} into a {@code List}
         * of objects, including only the rows that satisfy the {@code rowFilter}.
         *
         * <p>Handle ownership follows {@link #toList(BiRowMapper)}.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiResultExtractor<List<User>> extractor = BiResultExtractor.toList(
         *     (rs, cols) -> rs.getInt("age") >= 18,  // Filter for adults
         *     (rs, cols) -> new User(rs.getString("name"), rs.getInt("age"))
         * );
         * }</pre>
         *
         * @param <T> list element type
         * @param rowFilter a predicate to filter rows
         * @param rowMapper the function to map each accepted row to an element
         * @return a {@code BiResultExtractor} that produces a filtered {@code List}
         * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}
         */
        static <T> BiResultExtractor<List<T>> toList(final BiRowFilter rowFilter, final BiRowMapper<? extends T> rowMapper) throws IllegalArgumentException {
            N.checkArgNotNull(rowFilter, cs.rowFilter);
            N.checkArgNotNull(rowMapper, cs.rowMapper);

            return listReader(rowFilter, rowMapper);
        }

        private static <T> BiListReader<List<T>> listReader(final BiRowFilter filter, final BiRowMapper<? extends T> mapper) {
            final BiListReader<List<T>> reader = (rs, labels, skip, cancelled) -> {
                N.checkArgNotNull(rs, cs.rs);
                return nextListRow(rs, cancelled)
                        ? collectFromCurrentRow(rs, labels, filter, mapper, Integer.MAX_VALUE, resultRows(mapper, Integer.MAX_VALUE), cancelled)
                        : new ArrayList<>();
            };
            if (mapper instanceof SingleColumn) {
                return (SingleColumnOwnedBiListReader<List<T>>) reader::read;
            }
            if (mapper instanceof OwnedRowMapper<?>) {
                return (OwnedBiListReader<List<T>>) reader::read;
            }
            if (mapper instanceof SkippableMapper) {
                return (SkippableBiResultExtractor<List<T>>) (rs, labels, skip, cancelled) -> skip ? drainRows(rs, labels, filter, cancelled)
                        : reader.read(rs, labels, false, cancelled);
            }
            return reader;
        }

        /**
         * Creates a {@code BiResultExtractor} that converts a {@code ResultSet} into a {@code List} of entities.
         * The mapping from columns to entity properties is done automatically. Reference arrays,
         * maps, lists, and single-column scalar targets are also supported, as described by
         * {@link BiRowMapper#to(Class)}.
         *
         * <p>
         * The returned {@code BiResultExtractor} is stateless and safe to reuse: a fresh stateful
         * {@code BiRowMapper} is created internally for each {@code ResultSet} that is processed, so no
         * metadata is shared across separate query executions.
         * </p>
         *
         * <p>Free any JDBC arrays or SQLXML handles in scalar, array, list and map rows after use, and
         * the LOB handles a {@code Blob} or {@code Clob} scalar target or array component type reads.
         * Failed extraction releases handles in rows it cannot deliver. A handle overwritten
         * in a map is kept if any returned row still uses it. The caller of {@code apply}
         * remains responsible for closing the result set.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiResultExtractor<List<User>> extractor = BiResultExtractor.toList(User.class);
         * }</pre>
         *
         * @param <T> entity type
         * @param targetClass the class of the entities to be created
         * @return a {@code BiResultExtractor} that produces a {@code List} of entities.
         * @throws IllegalArgumentException if {@code targetClass} is {@code null}
         * @see ResultExtractor#toList(Class)
         * @see BiRowMapper#to(Class)
         */
        static <T> BiResultExtractor<List<T>> toList(final Class<? extends T> targetClass) throws IllegalArgumentException {
            N.checkArgNotNull(targetClass, cs.targetClass);

            if (ResultShape.isRowContainer(targetClass)) {
                return (OwnedBiListReader<List<T>>) (rs, labels, skip, cancelled) -> collect(rs, labels, targetClass, cancelled);
            }
            if (Beans.isBeanClass(targetClass)) {
                return (SkippableBiResultExtractor<List<T>>) (rs, labels, skip, cancelled) -> skip ? drainRows(rs, labels, BiRowFilter.ALWAYS_TRUE, cancelled)
                        : collect(rs, labels, targetClass, cancelled);
            }
            return (SingleColumnOwnedBiListReader<List<T>>) (rs, labels, skip, cancelled) -> collect(rs, labels, targetClass, cancelled);
        }

        private static <T> List<T> collect(final ResultSet rs, final List<String> labels, final Class<? extends T> targetClass, final BooleanSupplier cancelled)
                throws SQLException {
            N.checkArgNotNull(rs, cs.rs);
            if (!nextListRow(rs, cancelled)) {
                return new ArrayList<>();
            }
            final BiRowMapper<? extends T> mapper = BiRowMapper.to(targetClass);
            return collectFromCurrentRow(rs, labels, BiRowFilter.ALWAYS_TRUE, mapper, Integer.MAX_VALUE, new ArrayList<>(), cancelled);
        }
    }

    /**
     * A functional interface for mapping the current row of a {@code ResultSet} to an object.
     * The mapper should only read from the current row and should not advance the cursor (e.g., by calling {@code rs.next()}).
     *
     * <p>For better performance when processing multiple records where column metadata is needed repeatedly,
     * consider using {@link BiRowMapper}, as it provides column labels and avoids repeated metadata lookups.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * RowMapper<User> userMapper = rs -> new User(
     *     rs.getInt("id"),
     *     rs.getString("name")
     * );
     * }</pre>
     *
     * @param <T> entity type to map each row to
     * @see Columns.ColumnOne
     */
    @FunctionalInterface
    public interface RowMapper<T> extends Throwables.Function<ResultSet, T, SQLException> {

        /**
         * Maps the current row of the given {@code ResultSet} to an object of type {@code T}.
         * This method should not advance the ResultSet cursor (e.g., by calling {@code rs.next()}). It
         * operates solely on the data available at the current cursor position.
         *
         * @param rs the {@code ResultSet} positioned at the row to be mapped
         * @return the mapped object of type {@code T}
         * @throws SQLException if reading or converting a requested JDBC column value fails
         */
        @Override
        T apply(ResultSet rs) throws SQLException;

        /**
         * Returns a composed {@code RowMapper} that first applies this mapper to the row and then
         * applies the {@code after} function to the result. This allows for chaining transformations.
         *
         * <p>The composed mapper does not keep the JDBC handle ownership of this mapper: handles in the intermediate value
         * pass to {@code after}, and are not released if {@code after} throws or the query fails before it delivers the row.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * RowMapper<User> userMapper = rs -> new User(rs.getString("name"));
         * // Creates a mapper that extracts just the user's name as a String.
         * RowMapper<String> nameMapper = userMapper.andThen(User::getName);
         * }</pre>
         *
         * @param <R> result type of the {@code after} function
         * @param after the function to apply to the result of this mapper; must not be null
         * @return a composed {@code RowMapper}
         * @throws IllegalArgumentException if {@code after} is {@code null}
         */
        default <R> RowMapper<R> andThen(final Throwables.Function<? super T, ? extends R, SQLException> after) throws IllegalArgumentException {
            N.checkArgNotNull(after, cs.after);

            return rs -> after.apply(apply(rs));
        }

        /**
         * Converts this {@code RowMapper} to a {@code BiRowMapper}.
         * The resulting mapper will ignore the {@code columnLabels} parameter. This is useful for
         * adapting a simple {@code RowMapper} to an API that requires a {@code BiRowMapper}.
         * The adapter keeps the handle cleanup of a built-in mapper, such as {@link Columns.ColumnOne#GET_BLOB}.
         *
         * @return a {@code BiRowMapper} that delegates to this {@code RowMapper}.
         */
        default BiRowMapper<T> toBiRowMapper() {
            return asBiRowMapper(this);
        }

        /**
         * Combines two {@code RowMapper} instances into a single mapper that returns a {@code Tuple2}
         * containing the results of both. Both mappers are applied to the same row of the {@code ResultSet}.
         *
         * <p>Like {@link #andThen(Throwables.Function)}, the combined mapper does not keep the JDBC handle ownership of its
         * mappers: a handle one of them returned is not released if a later one throws or the query fails before it delivers the row.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * RowMapper<Integer> idMapper = rs -> rs.getInt("id");
         * RowMapper<String> nameMapper = rs -> rs.getString("name");
         * RowMapper<Tuple2<Integer, String>> combinedMapper = RowMapper.combine(idMapper, nameMapper);
         * // combinedMapper.apply(rs) would return Tuple.of(1, "John") for a given row.
         * }</pre>
         *
         * @param <T> result type of first mapper
         * @param <U> result type of second mapper
         * @param rowMapper1 the first mapper; must not be null
         * @param rowMapper2 the second mapper; must not be null
         * @return a new {@code RowMapper} that produces a {@code Tuple2}
         * @throws IllegalArgumentException if either mapper is {@code null}
         */
        static <T, U> RowMapper<Tuple2<T, U>> combine(final RowMapper<? extends T> rowMapper1, final RowMapper<? extends U> rowMapper2)
                throws IllegalArgumentException {
            N.checkArgNotNull(rowMapper1, cs.rowMapper1);
            N.checkArgNotNull(rowMapper2, cs.rowMapper2);

            return rs -> Tuple.of(rowMapper1.apply(rs), rowMapper2.apply(rs));
        }

        /**
         * Combines three {@code RowMapper} instances into a single mapper that returns a {@code Tuple3}
         * containing the results of all three. All mappers are applied to the same row of the {@code ResultSet}.
         *
         * <p>Like {@link #andThen(Throwables.Function)}, the combined mapper does not keep the JDBC handle ownership of its
         * mappers: a handle one of them returned is not released if a later one throws or the query fails before it delivers the row.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * RowMapper<Integer> idMapper = rs -> rs.getInt("id");
         * RowMapper<String> nameMapper = rs -> rs.getString("name");
         * RowMapper<Date> dateMapper = rs -> rs.getDate("join_date");
         * RowMapper<Tuple3<Integer, String, Date>> combinedMapper = RowMapper.combine(idMapper, nameMapper, dateMapper);
         * }</pre>
         *
         * @param <A> result type of first mapper
         * @param <B> result type of second mapper
         * @param <C> result type of third mapper
         * @param rowMapper1 the first mapper; must not be null
         * @param rowMapper2 the second mapper; must not be null
         * @param rowMapper3 the third mapper; must not be null
         * @return a new {@code RowMapper} that produces a {@code Tuple3}
         * @throws IllegalArgumentException if any mapper is {@code null}
         */
        static <A, B, C> RowMapper<Tuple3<A, B, C>> combine(final RowMapper<? extends A> rowMapper1, final RowMapper<? extends B> rowMapper2,
                final RowMapper<? extends C> rowMapper3) throws IllegalArgumentException {
            N.checkArgNotNull(rowMapper1, cs.rowMapper1);
            N.checkArgNotNull(rowMapper2, cs.rowMapper2);
            N.checkArgNotNull(rowMapper3, cs.rowMapper3);

            return rs -> Tuple.of(rowMapper1.apply(rs), rowMapper2.apply(rs), rowMapper3.apply(rs));
        }

        /**
         * Creates a stateful {@code RowMapper} that maps all columns of a row to an {@code Object[]}.
         * The specified {@code columnGetterForAll} is used to extract the value from each column.
         * Free returned JDBC arrays, LOBs and SQLXML after use and close returned result sets.
         * Predefined getters, {@link ColumnGetter#forType(Class)} and {@link ColumnGetter#owned(ColumnGetter)}
         * transfer handles to the mapper. It releases undelivered handles on partial reads, extraction failure,
         * duplicate rows and failed query closes. Other custom getters and explicit type handlers can lend handles.
         * Those handles remain with the getter, including when other columns of the same row are released.
         *
         * <p>
         * <b>Warning:</b> The returned mapper is stateful: do not share it between threads or use it in parallel streams.
         * It can be reused with another {@code ResultSet}, but does not detect a changed column layout of the same
         * {@code ResultSet} object (see the {@link Jdbc} class documentation).
         * </p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * RowMapper<Object[]> arrayMapper = RowMapper.toArray(ColumnGetter.GET_OBJECT);
         * // When applied to a row: Object[] rowData = arrayMapper.apply(rs);
         * }</pre>
         *
         * @param columnGetterForAll the {@code ColumnGetter} used to retrieve the value for every column
         * @return a stateful {@code RowMapper} that maps a row to an {@code Object[]}
         * @throws IllegalArgumentException if {@code columnGetterForAll} is {@code null}
         */
        @Beta
        @SequentialOnly
        @Stateful
        static RowMapper<Object[]> toArray(final ColumnGetter<?> columnGetterForAll) throws IllegalArgumentException {
            N.checkArgNotNull(columnGetterForAll, cs.columnGetterForAll);

            return ownedRowIf(columnGetterForAll instanceof OwnedColumnGetter, new CollectionRowMapper<>() {
                private final ResultSetLayout layout = new ResultSetLayout();

                @Override
                public Object[] read(final ResultSet rs, final JdbcUtil.ResultCleanup collection) throws SQLException {
                    final Object[] result = new Object[layout.columnCount(rs)];
                    readOwnedColumns(rs, null, columnGetterForAll, result, collection);
                    return result;
                }
            });
        }

        /**
         * Creates a stateful {@code RowMapper} that maps all columns of a row to a {@code List<Object>}.
         * The specified {@code columnGetterForAll} is used to extract the value from each column.
         * Handle ownership follows {@link #toCollection(ColumnGetter, IntFunction)}. Whether a query also releases a completed
         * row it cannot deliver depends on the getter, as for {@link #toArray(ColumnGetter)}.
         *
         * <p>
         * <b>Warning:</b> The returned mapper is stateful: do not share it between threads or use it in parallel streams.
         * It can be reused with another {@code ResultSet}, but does not detect a changed column layout of the same
         * {@code ResultSet} object (see the {@link Jdbc} class documentation).
         * </p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * RowMapper<List<Object>> listMapper = RowMapper.toList(ColumnGetter.GET_OBJECT);
         * // When applied to a row: List<Object> rowData = listMapper.apply(rs);
         * }</pre>
         *
         * @param columnGetterForAll the {@code ColumnGetter} used to retrieve the value for every column
         * @return a stateful {@code RowMapper} that maps a row to a {@code List<Object>}
         * @throws IllegalArgumentException if {@code columnGetterForAll} is {@code null}
         */
        @Beta
        @SequentialOnly
        @Stateful
        static RowMapper<List<Object>> toList(final ColumnGetter<?> columnGetterForAll) throws IllegalArgumentException {
            N.checkArgNotNull(columnGetterForAll, cs.columnGetterForAll);

            // Not toCollection(...): the list is created here, so the whole row can be marked as owned by the query.
            return ownedRowIf(columnGetterForAll instanceof OwnedColumnGetter, new CollectionRowMapper<>() {
                private final ResultSetLayout layout = new ResultSetLayout();

                @Override
                public List<Object> read(final ResultSet rs, final JdbcUtil.ResultCleanup collection) throws SQLException {
                    final int count = layout.columnCount(rs);
                    final List<Object> result = new ArrayList<>(count);
                    addOwnedColumns(rs, null, columnGetterForAll, count, result, collection);
                    return result;
                }
            });
        }

        /**
         * Creates a stateful {@code RowMapper} that maps all columns of a row to a {@code Collection}.
         * The specified {@code columnGetterForAll} extracts values, and the {@code supplier} provides
         * the collection instance (e.g., {@code ArrayList::new}, {@code HashSet::new}).
         *
         * <p>Free returned JDBC arrays, LOBs and SQLXML after use and close returned result sets.
         * If a read fails, the mapper releases handles transferred to it (see {@link RowMapper#toArray(ColumnGetter)}).
         * It also frees an owned handle the collection declines to add (for example a set holding an equal but
         * distinct handle), unless the collection holds that same handle. With {@link ResultExtractor#toList(RowMapper)}, this check includes all returned
         * rows. A supplied collection that is not empty keeps its values with its supplier.</p>
         *
         * <p>
         * <b>Warning:</b> The returned mapper is stateful: do not share it between threads or use it in parallel streams.
         * It can be reused with another {@code ResultSet}, but does not detect a changed column layout of the same
         * {@code ResultSet} object (see the {@link Jdbc} class documentation).
         * </p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Create a mapper that maps each row to an ArrayList
         * RowMapper<ArrayList<Object>> mapper = RowMapper.toCollection(
         *     ColumnGetter.GET_OBJECT,
         *     size -> new ArrayList<>(size)
         * );
         * }</pre>
         *
         * @param <C> collection type
         * @param columnGetterForAll the {@code ColumnGetter} used to retrieve the value for every column
         * @param supplier takes the column count and returns a new mutable collection accepting the getter's values
         * @return a stateful {@code RowMapper} that maps a row to a {@code Collection}
         * @throws IllegalArgumentException if {@code columnGetterForAll} or {@code supplier} is {@code null}
         */
        @Beta
        @SequentialOnly
        @Stateful
        static <C extends Collection<?>> RowMapper<C> toCollection(final ColumnGetter<?> columnGetterForAll, final IntFunction<? extends C> supplier)
                throws IllegalArgumentException {
            N.checkArgNotNull(columnGetterForAll, cs.columnGetterForAll);
            N.checkArgNotNull(supplier, cs.supplier);

            return new CollectionRowMapper<>() {
                private final ResultSetLayout layout = new ResultSetLayout();

                @Override
                public C read(final ResultSet rs, final JdbcUtil.ResultCleanup collection) throws SQLException {
                    final int count = layout.columnCount(rs);
                    final C result = supplier.apply(count);
                    addOwnedColumns(rs, null, columnGetterForAll, count, writableColumns(result), collection);
                    return result;
                }
            };
        }

        /**
         * Creates a stateful {@code RowMapper} that maps a row to a reusable {@code DisposableObjArray}.
         * This is a performance optimization for row processing that avoids creating a new array for
         * each row, reducing garbage collection overhead. The underlying array is reused on subsequent calls.
         *
         * <p>
         * <b>Warning:</b> The returned mapper is highly stateful. The returned {@code DisposableObjArray}
         * is a view of the current row. A failed metadata or column read clears the mapper's reusable buffer.
         * You must process or copy its contents before the next row is mapped. Do not share this mapper
         * between threads or use it in parallel streams.
         * It can be reused with another {@code ResultSet}, but does not detect a changed column layout of the same
         * {@code ResultSet} object (see the {@link Jdbc} class documentation).
         * </p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * RowMapper<DisposableObjArray> mapper = RowMapper.toDisposableObjArray();
         * // Process immediately: DisposableObjArray data = mapper.apply(rs);
         * // WARNING: Do not store 'data' reference, process it immediately
         * }</pre>
         *
         * @return a stateful {@code RowMapper} for high-performance, single-threaded row processing
         */
        @Beta
        @SequentialOnly
        @Stateful
        static RowMapper<DisposableObjArray> toDisposableObjArray() {
            return (SkippableRowMapper<DisposableObjArray>) new DisposableRows(null)::read;
        }

        /**
         * Creates a stateful {@code RowMapper} that maps a row to a reusable {@code DisposableObjArray},
         * using type information from an entity class to perform appropriate type conversions for each column.
         *
         * <p>
         * <b>Warning:</b> The returned mapper is highly stateful.
         * The returned {@code DisposableObjArray} is a view of the current row. A failed metadata or column
         * read clears the mapper's reusable buffer. Process or copy the values before mapping another row.
         * Do not share this mapper between threads or use it in parallel streams.
         * It can be reused with another {@code ResultSet}, but does not detect a changed column layout of the same
         * {@code ResultSet} object (see the {@link Jdbc} class documentation).
         * </p>
         *
         * <p>Columns whose label does not match any property of {@code entityClass} are read with
         * {@link JdbcUtil#getColumnValue(ResultSet, int)} instead of a property type.</p>
         *
         * <p>{@code entityClass} is only checked for {@code null} here; its bean metadata is resolved when the
         * returned mapper is first applied, so a class that is not a bean class makes that first
         * {@code apply} call throw an {@link IllegalArgumentException}.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * RowMapper<DisposableObjArray> mapper = RowMapper.toDisposableObjArray(User.class);
         * // Type conversions based on User class properties
         * // WARNING: Process result immediately, do not store
         * }</pre>
         *
         * @param entityClass the class used to infer the data type for each column based on matching property names
         * @return a stateful {@code RowMapper} for high-performance, type-aware, single-threaded row processing
         * @throws IllegalArgumentException if {@code entityClass} is {@code null}
         */
        @Beta
        @SequentialOnly
        @Stateful
        static RowMapper<DisposableObjArray> toDisposableObjArray(final Class<?> entityClass) throws IllegalArgumentException {
            N.checkArgNotNull(entityClass, cs.entityClass);

            return (SkippableRowMapper<DisposableObjArray>) new DisposableRows(entityClass)::read;
        }

        // Only handles from getters that transfer ownership can be released on a failed column read or array store.
        private static JdbcUtil.ResultCleanup readOwnedColumns(final ResultSet rs, final ColumnGetter<?>[] getters, final ColumnGetter<?> getterForAll,
                final Object[] row, final JdbcUtil.ResultCleanup collection) throws SQLException {
            JdbcUtil.ResultCleanup cleanup = collection;
            final int count = getters == null ? row.length : getters.length;
            final JdbcUtil.ResultCapture capture = JdbcUtil.ResultCapture.forRow(collection, row, count);
            int i = 0;
            Object pending = null;
            try {
                for (; i < count; i++) {
                    final ColumnGetter<?> getter = getters == null ? getterForAll : getters[i];
                    pending = getter.get(rs, i + 1);
                    cleanup = protectBorrowed(cleanup, getter, pending);
                    row[i] = pending;
                    if (capture != null) {
                        capture.cell(i, pending);
                    }
                    pending = null;
                }
                return cleanup;
            } catch (final Throwable failure) { // NOSONAR - includes undeclared driver failures and ArrayStoreException
                releasePartialRow(row, i, pending, null, cleanup, failure);
                throw failure;
            }
        }

        // A set can decline an equal but distinct handle. Check identity once at the end of the entire
        // read, since a row before or after this one can still hold the very handle the set declined.
        private static void addOwnedColumns(final ResultSet rs, final ColumnGetter<?>[] getters, final ColumnGetter<?> getterForAll, final int count,
                final Collection<Object> row, final JdbcUtil.ResultCleanup collection) throws SQLException {
            // A prefilled supplier row remains with its caller. A list constructed by readListRow
            // belongs to this mapper even when its constructor adds elements.
            JdbcUtil.ResultCleanup cleanup = collection;
            if (!row.isEmpty()) {
                if (cleanup == null) {
                    cleanup = new JdbcUtil.ResultCleanup(null);
                }
                cleanup.borrowRow(row);
            }
            cleanup = addOwnedColumns(rs, getters, getterForAll, count, null, row, cleanup);
            if (collection == null && cleanup != null) {
                cleanup.finishRead(row, null, ResultShape.CELLS, null);
            }
        }

        private static JdbcUtil.ResultCleanup addOwnedColumns(final ResultSet rs, final ColumnGetter<?>[] getters, final ColumnGetter<?> getterForAll,
                final int count, final int[] selected, final Collection<Object> row, JdbcUtil.ResultCleanup cleanup) throws SQLException {
            final JdbcUtil.ResultCapture capture = JdbcUtil.ResultCapture.forRow(cleanup, row, count);
            Object pending = null;
            try {
                for (int i = 0; i < count; i++) {
                    final int column = selected == null ? i : selected[i];
                    final ColumnGetter<?> getter = getters == null ? getterForAll : getters[column];
                    pending = getter.get(rs, column + 1);
                    cleanup = protectBorrowed(cleanup, getter, pending);
                    if (!row.add(pending) && JdbcUtil.isResultHandle(unwrapHolders(pending))) {
                        if (cleanup == null) {
                            cleanup = new JdbcUtil.ResultCleanup(null);
                        }
                        cleanup.discard(pending);
                    } else if (capture != null) {
                        capture.cell(i, pending);
                    }
                    pending = null;
                }
            } catch (final Throwable failure) { // NOSONAR - also covers a collection rejecting the pending value
                JdbcUtil.releaseUndeliveredRow(row, pending, failure, cleanup);
                throw failure;
            }
            return cleanup;
        }

        /**
         * Creates a new {@code RowMapperBuilder} with a default column getter of {@link ColumnGetter#GET_OBJECT}.
         * This builder provides a fluent API for constructing complex {@code RowMapper} instances.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * RowMapper<Object[]> mapper = RowMapper.builder()
         * .getInt(1)
         * .getString(2)
         * .toArray();
         * }</pre>
         *
         * @return a new {@code RowMapperBuilder}
         */
        static RowMapperBuilder builder() {
            return builder(ColumnGetter.GET_OBJECT);
        }

        /**
         * Creates a new {@code RowMapperBuilder} with the specified default column getter.
         * This default getter will be used for any column whose type is not explicitly configured in the builder.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Default to String, but override column 1 to be an Integer.
         * RowMapper<Object[]> mapper = RowMapper.builder(ColumnGetter.GET_STRING)
         * .getInt(1)
         * .toArray();
         * }</pre>
         *
         * @param defaultColumnGetter the default {@code ColumnGetter} to use for unconfigured columns
         * @return a new {@code RowMapperBuilder}
         * @throws IllegalArgumentException if {@code defaultColumnGetter} is {@code null}
         */
        static RowMapperBuilder builder(final ColumnGetter<?> defaultColumnGetter) throws IllegalArgumentException {
            return new RowMapperBuilder(defaultColumnGetter);
        }

        /**
         * A fluent builder for creating customized, stateful {@code RowMapper} instances.
         * This builder allows specifying different {@code ColumnGetter}s for specific column indices
         * and provides terminal methods to create mappers that output various formats
         * (e.g., array, list, map).
         *
         * <p>
         * <b>Warning:</b> All mappers created by this builder are stateful: do not share them between threads or use them in
         * parallel streams. They can be reused with another {@code ResultSet}, but do not detect a changed column layout of the
         * same {@code ResultSet} object (see the {@link Jdbc} class documentation).
         * </p>
         *
         * <p>Each terminal operation snapshots the builder's configured getters. The builder may therefore
         * be reused or changed to create another mapper without altering mappers that were already built.</p>
         *
         * <p>Every mapper built here resolves the snapshotted getters against the {@code ResultSet}'s column count
         * on the first row of each result set with a new layout, so the mapper's {@code apply} method throws an
         * {@link IllegalArgumentException} if a configured column index exceeds that count.</p>
         *
         * <p>The primitive getters ({@code getBoolean}, {@code getByte}, {@code getShort}, {@code getInt}, {@code getLong},
         * {@code getFloat}, {@code getDouble}) read through the matching {@code ResultSet.getXxx} method, so SQL {@code NULL}
         * becomes {@code false}/{@code 0}. To keep {@code null}, leave the column unconfigured in a builder from
         * {@link RowMapper#builder()}, or use {@link #getObject(int, Class)} with the wrapper class.</p>
         *
         * <p>Free returned JDBC arrays, LOBs and SQLXML after use and close returned result sets. A failed
         * column read releases the handles already read for that row. Standalone calls release a handle displaced
         * by a repeated map label or declined by a collection unless that row retains it. A list extraction
         * checks all returned rows before releasing such handles and releases undelivered rows on extraction
         * failure. A pre-populated map or collection keeps its values, and those put into it, with its supplier;
         * only a value it rejects is freed.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * RowMapper<Map<String, Object>> mapper = RowMapper.builder()
         * .getInt(1)        // Column 1 as int
         * .getString(2)     // Column 2 as String
         * .getDate(3)       // Column 3 as Date
         * .toMap();
         * }</pre>
         *
         */
        @SequentialOnly
        class RowMapperBuilder {
            /**
             * Configured getters keyed by 1-based column index; index {@code 0} holds the default getter applied
             * to columns without a specific configuration.
             */
            private final Map<Integer, ColumnGetter<?>> columnGetterMap;

            /**
             * Constructs a new {@code RowMapperBuilder} with a specified default column getter.
             * This getter will be applied to any column index for which a specific getter has not been configured.
             *
             * @param defaultColumnGetter the default {@code ColumnGetter} to use; must not be null
             * @throws IllegalArgumentException if {@code defaultColumnGetter} is {@code null}
             */
            RowMapperBuilder(final ColumnGetter<?> defaultColumnGetter) throws IllegalArgumentException {
                N.checkArgNotNull(defaultColumnGetter, cs.defaultColumnGetter);

                columnGetterMap = new HashMap<>(9);
                columnGetterMap.put(0, defaultColumnGetter);
            }

            /**
             * Configures the mapper to retrieve a {@code boolean} value from the specified column index.
             *
             * @param columnIndex the 1-based index of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnIndex} is not positive
             */
            public RowMapperBuilder getBoolean(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_BOOLEAN);
            }

            /**
             * Configures the mapper to retrieve a {@code byte} value from the specified column index.
             *
             * @param columnIndex the 1-based index of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnIndex} is not positive
             */
            public RowMapperBuilder getByte(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_BYTE);
            }

            /**
             * Configures the mapper to retrieve a {@code short} value from the specified column index.
             *
             * @param columnIndex the 1-based index of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnIndex} is not positive
             */
            public RowMapperBuilder getShort(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_SHORT);
            }

            /**
             * Configures the mapper to retrieve an {@code int} value from the specified column index.
             *
             * @param columnIndex the 1-based index of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnIndex} is not positive
             */
            public RowMapperBuilder getInt(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_INT);
            }

            /**
             * Configures the mapper to retrieve a {@code long} value from the specified column index.
             *
             * @param columnIndex the 1-based index of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnIndex} is not positive
             */
            public RowMapperBuilder getLong(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_LONG);
            }

            /**
             * Configures the mapper to retrieve a {@code float} value from the specified column index.
             *
             * @param columnIndex the 1-based index of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnIndex} is not positive
             */
            public RowMapperBuilder getFloat(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_FLOAT);
            }

            /**
             * Configures the mapper to retrieve a {@code double} value from the specified column index.
             *
             * @param columnIndex the 1-based index of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnIndex} is not positive
             */
            public RowMapperBuilder getDouble(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_DOUBLE);
            }

            /**
             * Configures the mapper to retrieve a {@code BigDecimal} value from the specified column index.
             *
             * @param columnIndex the 1-based index of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnIndex} is not positive
             */
            public RowMapperBuilder getBigDecimal(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_BIG_DECIMAL);
            }

            /**
             * Configures the mapper to retrieve a {@code String} value from the specified column index.
             *
             * @param columnIndex the 1-based index of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnIndex} is not positive
             */
            public RowMapperBuilder getString(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_STRING);
            }

            /**
             * Configures the mapper to retrieve a {@code java.sql.Date} value from the specified column index.
             *
             * @param columnIndex the 1-based index of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnIndex} is not positive
             */
            public RowMapperBuilder getDate(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_DATE);
            }

            /**
             * Configures the mapper to retrieve a {@code java.sql.Time} value from the specified column index.
             *
             * @param columnIndex the 1-based index of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnIndex} is not positive
             */
            public RowMapperBuilder getTime(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_TIME);
            }

            /**
             * Configures the mapper to retrieve a {@code java.sql.Timestamp} value from the specified column index.
             *
             * @param columnIndex the 1-based index of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnIndex} is not positive
             */
            public RowMapperBuilder getTimestamp(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_TIMESTAMP);
            }

            /**
             * Configures the mapper to retrieve an {@code Object} value from the specified column index.
             *
             * <p>
             * This is equivalent to {@code get(columnIndex, ColumnGetter.GET_OBJECT)}.
             * </p>
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * RowMapperBuilder builder = RowMapper.builder()
             *     .getObject(1)
             *     .getObject(2);
             * }</pre>
             *
             * @param columnIndex the 1-based index of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnIndex} is not positive
             * @deprecated A builder created by {@link RowMapper#builder()} already uses {@link ColumnGetter#GET_OBJECT} for columns
             *             without a specific getter. To override a different default getter (see {@link RowMapper#builder(ColumnGetter)}),
             *             use {@code get(columnIndex, ColumnGetter.GET_OBJECT)}.
             */
            @Deprecated
            public RowMapperBuilder getObject(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_OBJECT);
            }

            /**
             * Configures the mapper to retrieve an object of a specific type from the specified column index.
             * A suitable {@code ColumnGetter} for the given type will be resolved via {@link ColumnGetter#forType(Class)}.
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * RowMapper<Object[]> mapper = RowMapper.builder()
             *     .getObject(1, LocalDate.class)
             *     .getObject(2, BigDecimal.class)
             *     .toArray();
             * }</pre>
             *
             * @param columnIndex the 1-based index of the column
             * @param type the target class type to convert the column value to
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnIndex} is not positive, or {@code type} is {@code null}
             */
            public RowMapperBuilder getObject(final int columnIndex, final Class<?> type) throws IllegalArgumentException {
                N.checkArgPositive(columnIndex, cs.columnIndex);
                N.checkArgNotNull(type, cs.type);

                return get(columnIndex, ColumnGetter.forType(type));
            }

            /**
             * Configures the mapper to use a custom {@code ColumnGetter} for the specified column index.
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * // Get a string from column 1 and convert it to uppercase.
             * builder.get(1, (rs, idx) -> {
             *     String text = rs.getString(idx);
             *     return text == null ? null : text.toUpperCase(Locale.ROOT);
             * });
             * }</pre>
             *
             * @param columnIndex the 1-based index of the column
             * @param columnGetter the custom {@code ColumnGetter} to use
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnIndex} is not positive or {@code columnGetter} is {@code null}
             */
            public RowMapperBuilder get(final int columnIndex, final ColumnGetter<?> columnGetter) throws IllegalArgumentException {
                N.checkArgPositive(columnIndex, cs.columnIndex);
                N.checkArgNotNull(columnGetter, cs.columnGetter);

                columnGetterMap.put(columnIndex, columnGetter);
                return this;
            }

            /**
             * Builds a stateful {@code RowMapper} that maps each row to an {@code Object[]}.
             *
             * <p>
             * The mapper caches the column count and resolved getters once per {@code ResultSet} (rebuilding them only
             * when the column count changes), then creates a fresh array for each row.
             * </p>
             *
             * <p><b>&#9888; Warning:</b> The returned mapper is stateful and must not be used concurrently.</p>
             *
             * <p>When a query cannot deliver the row, it releases handles according to the getter used for each
             * column. Borrowed handles remain with their owner. See {@link RowMapper#toArray(ColumnGetter)}.</p>
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * RowMapper<Object[]> mapper = RowMapper.builder()
             *     .getString(1)
             *     .getInt(2)
             *     .toArray();
             * }</pre>
             *
             * @return a new stateful {@code RowMapper<Object[]>}
             */
            @SequentialOnly
            @Stateful
            public RowMapper<Object[]> toArray() {
                final Map<Integer, ColumnGetter<?>> configuredColumnGetters = new HashMap<>(columnGetterMap);

                return builderRow(configuredColumnGetters, new CollectionRowMapper<>() {
                    private final ResolvedGetters columns = new ResolvedGetters(configuredColumnGetters);

                    /**
                     * {@inheritDoc}
                     *
                     * @throws SQLException if reading result-set metadata or a requested column value fails.
                     * @throws IllegalArgumentException if {@code rs} is {@code null} or a configured column index exceeds the result set's column count.
                     */
                    @Override
                    public Object[] read(final ResultSet rs, final JdbcUtil.ResultCleanup collection) throws SQLException, IllegalArgumentException {
                        final ColumnGetter<?>[] getters = columns.get(rs);
                        final Object[] row = new Object[getters.length];
                        readOwnedColumns(rs, getters, null, row, collection);
                        return row;
                    }
                });
            }

            /**
             * Builds a stateful {@code RowMapper} that maps each row to a {@code List<Object>}.
             *
             * <p>
             * This reads values like {@link #toCollection(IntFunction)} with a list supplier.
             * </p>
             *
             * <p>When a query cannot deliver the row, it releases handles according to the getter used for each
             * column. Borrowed handles remain with their owner. See {@link RowMapper#toArray(ColumnGetter)}.</p>
             *
             * <p><b>Warning:</b> The returned mapper is stateful and must not be shared between threads or used in parallel streams.</p>
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * RowMapper<List<Object>> mapper = RowMapper.builder()
             *     .getString(1)
             *     .toList();
             * }</pre>
             *
             * @return a new stateful {@code RowMapper<List<Object>>}
             */
            @SequentialOnly
            @Stateful
            public RowMapper<List<Object>> toList() {
                final Map<Integer, ColumnGetter<?>> configuredColumnGetters = new HashMap<>(columnGetterMap);

                return builderRow(configuredColumnGetters, new CollectionRowMapper<>() {
                    private final ResolvedGetters columns = new ResolvedGetters(configuredColumnGetters);

                    @Override
                    public List<Object> read(final ResultSet rs, final JdbcUtil.ResultCleanup collection) throws SQLException, IllegalArgumentException {
                        final ColumnGetter<?>[] getters = columns.get(rs);
                        final List<Object> row = new ArrayList<>(getters.length);
                        addOwnedColumns(rs, getters, null, getters.length, row, collection);
                        return row;
                    }
                });
            }

            /**
             * Builds a stateful {@code RowMapper} that maps each row to a {@code Collection}.
             *
             * <p>
             * The provided supplier receives the column count and should return a collection to hold the row values.
             * </p>
             *
             * <p><b>Warning:</b> The returned mapper is stateful and must not be shared between threads or used in parallel streams.</p>
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * RowMapper<Set<Object>> mapper = RowMapper.builder()
             *     .getString(1)
             *     .toCollection(size -> new HashSet<>(size));
             * }</pre>
             *
             * @param <C> specific collection type (e.g., {@code List}, {@code Set})
             * @param supplier takes the column count and returns a new mutable collection accepting all configured getters' values
             * @return a new stateful {@code RowMapper<C>}
             * @throws IllegalArgumentException if {@code supplier} is {@code null}
             */
            @SequentialOnly
            @Stateful
            public <C extends Collection<?>> RowMapper<C> toCollection(final IntFunction<? extends C> supplier) throws IllegalArgumentException {
                N.checkArgNotNull(supplier, cs.supplier);

                final Map<Integer, ColumnGetter<?>> configuredColumnGetters = new HashMap<>(columnGetterMap);

                return new CollectionRowMapper<>() {
                    private final ResolvedGetters columns = new ResolvedGetters(configuredColumnGetters);

                    /**
                     * {@inheritDoc}
                     *
                     * @throws SQLException if reading result-set metadata or a requested column value fails.
                     * @throws IllegalArgumentException if {@code rs} is {@code null} or a configured column index exceeds the result set's column count.
                     */
                    @Override
                    public C read(final ResultSet rs, final JdbcUtil.ResultCleanup collection) throws SQLException, IllegalArgumentException {
                        final ColumnGetter<?>[] getters = columns.get(rs);
                        final C row = supplier.apply(getters.length);
                        addOwnedColumns(rs, getters, null, getters.length, writableColumns(row), collection);
                        return row;
                    }
                };
            }

            /**
             * Builds a stateful {@code RowMapper} that maps each row to a {@code Map<String, Object>},
             * keyed by column labels.
             *
             * <p>
             * The returned mapper caches column labels and getters once per {@code ResultSet} (rebuilding them only when
             * the labels change) and then maps each row into a new map using those labels as keys.
             * If the query cannot deliver a row, it releases handles according to each column's getter,
             * as described by {@link RowMapper#toArray(ColumnGetter)}.
             * </p>
             *
             * <p><b>Warning:</b> The returned mapper is stateful and must not be shared between threads or used in parallel streams.</p>
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * RowMapper<Map<String, Object>> mapper = RowMapper.builder()
             *     .getString(1)
             *     .toMap();
             * }</pre>
             *
             * @return a new stateful {@code RowMapper<Map<String, Object>>}
             */
            @SequentialOnly
            @Stateful
            public RowMapper<Map<String, Object>> toMap() {
                return mapReader(IntFunctions.ofMap(), true);
            }

            /**
             * Builds a stateful {@code RowMapper} that maps each row to a {@code Map<String, Object>}
             * using a caller-provided map supplier.
             *
             * <p>
             * The supplier receives the row column count and should return a mutable map instance for each row.
             * </p>
             *
             * <p><b>Warning:</b> The returned mapper is stateful and must not be shared between threads or used in parallel streams.</p>
             *
             * @param mapSupplier a function that provides a new map instance, given the column count
             * @return a new stateful {@code RowMapper<Map<String, Object>>}
             * @throws IllegalArgumentException if {@code mapSupplier} is {@code null}
             */
            @SequentialOnly
            @Stateful
            public RowMapper<Map<String, Object>> toMap(final IntFunction<? extends Map<String, Object>> mapSupplier) throws IllegalArgumentException {
                N.checkArgNotNull(mapSupplier, cs.mapSupplier);
                return mapReader(mapSupplier, false);
            }

            private RowMapper<Map<String, Object>> mapReader(final IntFunction<? extends Map<String, Object>> mapSupplier, final boolean createsMap) {
                final Map<Integer, ColumnGetter<?>> configuredColumnGetters = new HashMap<>(columnGetterMap);
                final CollectionRowMapper<Map<String, Object>> reader = new CollectionRowMapper<>() {
                    private final ResultSetLayout layout = new ResultSetLayout();
                    private ColumnGetter<?>[] rsColumnGetters = null;

                    /**
                     * {@inheritDoc}
                     *
                     * @throws SQLException if reading result-set metadata or a requested column value fails.
                     * @throws IllegalArgumentException if {@code rs} is {@code null} or a configured column index exceeds the result set's column count.
                     */
                    @Override
                    public Map<String, Object> read(final ResultSet rs, final JdbcUtil.ResultCleanup collection) throws SQLException, IllegalArgumentException {
                        if (!layout.isBoundTo(rs)) {
                            final List<String> labels = JdbcUtil.getColumnLabels(rs);

                            if (!layout.bindIfSameLayout(rs, labels)) {
                                rsColumnGetters = initColumnGetter(labels.size(), configuredColumnGetters);
                                layout.bind(rs, labels);
                            }
                        }

                        final String[] columnLabels = layout.columnLabels;
                        final ColumnGetter<?>[] getters = rsColumnGetters;
                        return BiRowMapper.fillSuppliedMapRow(rs, mapSupplier.apply(columnLabels.length), columnLabels, getters, collection);
                    }
                };
                return createsMap ? builderRow(configuredColumnGetters, reader) : reader;
            }

            /**
             * Builds a stateful {@code RowMapper} that transforms each row using a custom finisher function.
             *
             * <p>
             * The current row values are collected into a reusable {@link DisposableObjArray} and passed to
             * the finisher. The returned object is produced by the finisher, while the row container is reused
             * for each subsequent row.
             * </p>
             *
             * <p><b>&#9888; Warning:</b> The returned mapper is stateful and must not be used concurrently.
             * The {@link DisposableObjArray} passed to {@code finisher} is valid only during the finisher invocation;
             * its values are cleared afterward and the array is reused for later rows. Copy any values that must be retained.</p>
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * RowMapper<User> userMapper = RowMapper.builder()
             *     .getInt(1)
             *     .getString(2)
             *     .to(arr -> new User((Integer) arr.get(0), (String) arr.get(1)));
             * }</pre>
             *
             * @param <R> final result type
             * @param finisher a function that transforms the row's values into the final result object, must not be {@code null}
             * @return a new stateful {@code RowMapper<R>}
             * @throws IllegalArgumentException if {@code finisher} is {@code null}
             */
            @SequentialOnly
            @Stateful
            public <R> RowMapper<R> to(final Throwables.Function<DisposableObjArray, R, SQLException> finisher) throws IllegalArgumentException {
                N.checkArgNotNull(finisher, cs.finisher);

                return finishingMapper(new HashMap<>(columnGetterMap), false, (labels, row) -> finisher.apply(row));
            }

            /**
             * Builds a stateful {@code RowMapper} that transforms each row using a custom finisher function.
             *
             * <p>
             * The finisher receives both the list of column labels and a reusable
             * {@link DisposableObjArray} containing the current row values.
             * </p>
             *
             * <p><b>&#9888; Warning:</b> The returned mapper is stateful and must not be used concurrently.
             * The {@link DisposableObjArray} passed to {@code finisher} is valid only during the finisher invocation;
             * its values are cleared afterward and the array is reused for later rows. Copy any values that must be retained.
             * The column-label list is unmodifiable and shared by the rows of one result set: modifying it throws
             * {@link UnsupportedOperationException}.</p>
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * RowMapper<User> userMapper = RowMapper.builder()
             *     .getInt(1)
             *     .getString(2)
             *     .to((labels, row) -> {
             *         return new User((Integer) row.get(0), (String) row.get(1));
             *     });
             * }</pre>
             *
             * @param <R> final result type
             * @param finisher a function that transforms column labels and row values into the final result object, must not be {@code null}
             * @return a new stateful {@code RowMapper<R>}
             * @throws IllegalArgumentException if {@code finisher} is {@code null}
             */
            @SequentialOnly
            @Stateful
            public <R> RowMapper<R> to(final Throwables.BiFunction<List<String>, DisposableObjArray, R, SQLException> finisher)
                    throws IllegalArgumentException {
                N.checkArgNotNull(finisher, cs.finisher);

                return finishingMapper(new HashMap<>(columnGetterMap), true, finisher);
            }

            private static <R> RowMapper<R> finishingMapper(final Map<Integer, ColumnGetter<?>> configuredColumnGetters, final boolean withLabels,
                    final Throwables.BiFunction<List<String>, DisposableObjArray, R, SQLException> finisher) {
                return new RowMapper<>() {
                    private final ResultSetLayout layout = new ResultSetLayout();
                    private ColumnGetter<?>[] getters;
                    private List<String> columnLabels;
                    private Object[] values;
                    private DisposableObjArray view;
                    private boolean active;
                    // Kept so that a callback mapping every row of an inner result set binds that result set once.
                    private RowMapper<R> nested;

                    @Override
                    public R apply(final ResultSet rs) throws SQLException {
                        N.checkArgNotNull(rs, cs.rs);

                        if (active) {
                            // Preserve the builder snapshot and the outer view if a getter or finisher calls back.
                            if (nested == null) {
                                nested = finishingMapper(configuredColumnGetters, withLabels, finisher);
                            }
                            return nested.apply(rs);
                        }

                        active = true;
                        try {
                            if (!layout.isBoundTo(rs)) {
                                bind(rs);
                            }

                            // Only a failed read releases handles. The finisher may already keep the values it saw.
                            readOwnedColumns(rs, getters, null, values, null);
                            return finisher.apply(columnLabels, view);
                        } finally {
                            active = false;
                            N.fill(values, null);
                        }
                    }

                    private void bind(final ResultSet rs) throws SQLException {
                        final List<String> labels = withLabels ? JdbcUtil.getColumnLabels(rs) : null;
                        final int count = withLabels ? labels.size() : JdbcUtil.getColumnCount(rs);
                        if (withLabels ? layout.bindIfSameLayout(rs, labels) : layout.bindIfSameLayout(rs, count)) {
                            return;
                        }

                        getters = initColumnGetter(count, configuredColumnGetters);
                        values = new Object[count];
                        view = DisposableObjArray.wrap(values);
                        if (withLabels) {
                            columnLabels = ImmutableList.wrap(labels);
                            layout.bind(rs, columnLabels);
                        } else {
                            layout.bind(rs, count);
                        }
                    }
                };
            }
        }
    }

    /**
     * A functional interface for mapping the current row of a {@code ResultSet} to an object,
     * with access to the list of column labels. This is more efficient than a simple {@code RowMapper}
     * when column metadata is needed, as the labels are fetched once and passed to each invocation,
     * avoiding repeated metadata lookups.
     *
     * <p>Treat the labels as read-only. When mapping generated keys, a driver that omits metadata can
     * supply values by index only. The list is empty if the column count is unavailable and contains
     * an empty string for each column with no reported label or name.</p>
     *
     * <p>The mapper should only read from the current row and should not advance the cursor (e.g., by calling {@code rs.next()}).</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BiRowMapper<Map<String, Object>> dynamicMapper = (rs, columnLabels) -> {
     *     Map<String, Object> rowMap = new LinkedHashMap<>();
     *     for (int i = 0; i < columnLabels.size(); i++) {
     *         rowMap.put(columnLabels.get(i), rs.getObject(i + 1));
     *     }
     *     return rowMap;
     * };
     * }</pre>
     *
     * @param <T> entity type to map each row to
     */
    @FunctionalInterface
    public interface BiRowMapper<T> extends Throwables.BiFunction<ResultSet, List<String>, T, SQLException> {

        /**
         * A pre-defined mapper that converts a row into an {@code Object[]}, with one element per column.
         * Column values are extracted using {@link JdbcUtil#getColumnValue(ResultSet, int)}.
         * Free any returned JDBC arrays or SQLXML handles, and close any returned result set, after use.
         * Partial reads release their own handles.
         */
        BiRowMapper<Object[]> TO_ARRAY = (OwnedRowMapper<Object[]>) (rs, columnLabels, collection) -> {
            N.checkArgNotNull(rs, cs.rs);
            N.checkArgNotNull(columnLabels, cs.columnLabels);

            final int columnCount = columnLabels.size();
            final Object[] result = new Object[columnCount];
            final JdbcUtil.ResultCapture capture = JdbcUtil.ResultCapture.forRow(collection, result, columnCount);

            try {
                for (int i = 1; i <= columnCount; i++) {
                    result[i - 1] = JdbcUtil.getColumnValue(rs, i, true, capture);
                }
                return result;
            } catch (final Throwable failure) { // NOSONAR - a later column can fail after the driver returned a handle
                JdbcUtil.releaseUndeliveredRow(result, null, failure, collection);
                throw failure;
            }
        };

        /**
         * A pre-defined mapper that converts a row into a {@code List<Object>}, with one element per column.
         * Column values are extracted using {@link JdbcUtil#getColumnValue(ResultSet, int)}.
         * Free any returned JDBC arrays or SQLXML handles, and close any returned result set, after use.
         * Partial reads release their own handles.
         */
        BiRowMapper<List<Object>> TO_LIST = (OwnedRowMapper<List<Object>>) (rs, columnLabels, collection) -> {
            N.checkArgNotNull(rs, cs.rs);
            N.checkArgNotNull(columnLabels, cs.columnLabels);

            final int columnCount = columnLabels.size();
            final List<Object> result = new ArrayList<>(columnCount);
            final JdbcUtil.ResultCapture capture = JdbcUtil.ResultCapture.forRow(collection, result, columnCount);

            try {
                for (int i = 1; i <= columnCount; i++) {
                    result.add(JdbcUtil.getColumnValue(rs, i, true, capture));
                }
                return result;
            } catch (final Throwable failure) { // NOSONAR - see TO_ARRAY
                JdbcUtil.releaseUndeliveredRow(result, null, failure, collection);
                throw failure;
            }
        };

        /**
         * A pre-defined mapper that converts a row into a {@code Map<String, Object>},
         * where keys are the column labels and values are the column values.
         * The last value wins when labels repeat. The map does not guarantee any iteration order.
         * Free any returned JDBC arrays or SQLXML handles, and close any returned result set, after use.
         * A direct call releases displaced handles absent from the completed row. Built-in eager collectors defer
         * that check until all rows are read so that a handle used by another row stays valid.
         */
        BiRowMapper<Map<String, Object>> TO_MAP = rawMap(N::newHashMap);

        /**
         * A pre-defined mapper that converts a row into a {@code LinkedHashMap<String, Object>},
         * preserving the order of columns as they appear in the {@code ResultSet}.
         * A repeated label retains its first position and takes its last value.
         * Use this instead of {@link #TO_MAP} when column ordering matters.
         * Handle ownership follows {@link #TO_MAP}.
         */
        BiRowMapper<Map<String, Object>> TO_LINKED_HASH_MAP = rawMap(N::newLinkedHashMap);

        private static OwnedRowMapper<Map<String, Object>> rawMap(final IntFunction<? extends Map<String, Object>> supplier) {
            return (rs, labels, collection) -> {
                N.checkArgNotNull(rs, cs.rs);
                N.checkArgNotNull(labels, cs.columnLabels);
                final int count = labels.size();
                return fillMapRow(rs, supplier.apply(count), count, null, labels, null, null, collection);
            };
        }

        /**
         * A pre-defined mapper that converts a row into an {@link EntityId} (specifically a {@link Seid}
         * with an empty entity name), where each column label becomes a property name and each column
         * value becomes a property value. This is useful for creating lightweight identifier objects
         * from query results without defining a full entity class.
         * Free any returned JDBC arrays or SQLXML handles, and close any returned result set, after use.
         * A direct call releases partial-row handles on failure and displaced handles absent from the completed
         * {@code EntityId}. Built-in eager collectors defer that check until all rows are read, so a handle retained
         * by another returned row stays valid, and release completed rows when a later row fails.
         */
        @SuppressWarnings("deprecation")
        BiRowMapper<EntityId> TO_ENTITY_ID = (OwnedRowMapper<EntityId>) (rs, columnLabels, collection) -> {
            N.checkArgNotNull(rs, cs.rs);
            N.checkArgNotNull(columnLabels, cs.columnLabels);

            final Seid entityId = Seid.of(Strings.EMPTY);
            final int count = columnLabels.size();
            final Iterator<String> iter = columnLabels instanceof RandomAccess ? null : columnLabels.iterator();
            JdbcUtil.ResultCleanup cleanup = collection;
            Object pending = null;
            try {
                for (int i = 0; i < count; i++) {
                    final String label = iter == null ? columnLabels.get(i) : iter.next();
                    pending = JdbcUtil.getColumnValue(rs, i + 1);
                    // Read any existing value before overwriting so a displaced handle can be freed if absent from the final result.
                    final Object old = entityId.get(label);
                    entityId.set(label, pending);
                    final Object oldHandle = unwrapHolders(old);
                    if (oldHandle != null && oldHandle != unwrapHolders(pending) && JdbcUtil.isResultHandle(oldHandle)) {
                        if (cleanup == null) {
                            cleanup = new JdbcUtil.ResultCleanup(null);
                        }
                        cleanup.discard(oldHandle);
                    }
                    pending = null;
                }
            } catch (final Throwable failure) { // NOSONAR - also covers Seid rejecting a null label or failing read
                JdbcUtil.releaseUndeliveredRow(entityId, pending, failure, cleanup);
                throw failure;
            }
            if (collection == null && cleanup != null) {
                cleanup.finishRead(entityId, null, ResultShape.CELLS, null);
            }

            return entityId;
        };

        /**
         * Maps the current row of the given {@code ResultSet} to an object of type {@code T}, using the
         * provided list of column labels. This method should not advance the ResultSet cursor.
         *
         * @param rs the {@code ResultSet} positioned at the row to be mapped
         * @param columnLabels the list of column labels from the result set's metadata
         * @return the mapped object of type {@code T}
         * @throws SQLException if reading or converting a requested JDBC column value fails
         */
        @Override
        T apply(ResultSet rs, List<String> columnLabels) throws SQLException;

        /**
         * Returns a composed {@code BiRowMapper} that first applies this mapper to the row and then
         * applies the {@code after} function to the result.
         *
         * <p>The composed mapper does not keep the JDBC handle ownership of this mapper: handles in the intermediate value
         * pass to {@code after}, and are not released if {@code after} throws or the query fails before it delivers the row.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiRowMapper<User> userMapper = (rs, cols) -> new User(rs.getString("name"));
         * // Creates a mapper that extracts just the user's name as a String.
         * BiRowMapper<String> nameMapper = userMapper.andThen(User::getName);
         * }</pre>
         *
         * @param <R> result type of the {@code after} function
         * @param after the function to apply to the result of this mapper; must not be null
         * @return a composed {@code BiRowMapper}
         * @throws IllegalArgumentException if {@code after} is {@code null}
         */
        default <R> BiRowMapper<R> andThen(final Throwables.Function<? super T, ? extends R, SQLException> after) throws IllegalArgumentException {
            N.checkArgNotNull(after, cs.after);

            return (rs, columnLabels) -> after.apply(apply(rs, columnLabels));
        }

        /**
         * Converts this {@code BiRowMapper} to a stateful {@code RowMapper}. The resulting
         * {@code RowMapper} reads the column labels once per {@code ResultSet} it is applied to.
         * A {@code ResultSet} object that a driver reuses across executions of one {@code Statement} (as sqlite-jdbc does) counts as the
         * same result set; create a new instance per query there (see the {@link Jdbc} class documentation).
         * The column-label list passed to this {@code BiRowMapper} is unmodifiable and shared by the rows of one result set:
         * modifying it throws {@link UnsupportedOperationException}.
         * The adapter keeps the handle cleanup of a built-in mapper, such as {@code to(Blob.class)}.
         *
         * @return a stateful {@code RowMapper}. Do not share it between threads or use it in parallel streams.
         * @see RowMapper#toBiRowMapper()
         * @deprecated This method creates a stateful {@code RowMapper} that can be easily misused,
         * leading to potential issues in multithreaded environments. It is recommended to use
         * {@code BiRowMapper} directly where possible.
         */
        @Deprecated
        @SequentialOnly
        @Stateful
        default RowMapper<T> toRowMapper() {
            if (this instanceof final CollectingRowMapper<T> reader) {
                return LabelledCollectionReader.of(reader);
            }
            final RowMapper<T> adapter = new LabelledReader<>(this);
            if (this instanceof BeanMapper) {
                return (BeanRowMapper<T>) adapter::apply;
            }
            return this instanceof SkippableMapper ? (SkippableRowMapper<T>) adapter::apply : adapter;
        }

        /**
         * Combines two {@code BiRowMapper} instances into a single mapper that returns a {@code Tuple2}
         * containing the results of both. Both mappers are applied to the same row.
         *
         * <p>Like {@link #andThen(Throwables.Function)}, the combined mapper does not keep the JDBC handle ownership of its
         * mappers: a handle one of them returned is not released if a later one throws or the query fails before it delivers the row.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiRowMapper<Integer> idMapper = (rs, cols) -> rs.getInt("id");
         * BiRowMapper<String> nameMapper = (rs, cols) -> rs.getString("name");
         * BiRowMapper<Tuple2<Integer, String>> combinedMapper = BiRowMapper.combine(idMapper, nameMapper);
         * // combinedMapper.apply(rs, cols) would return Tuple.of(1, "John") for a given row.
         * }</pre>
         *
         * @param <T> result type of first mapper
         * @param <U> result type of second mapper
         * @param rowMapper1 the first mapper; must not be null
         * @param rowMapper2 the second mapper; must not be null
         * @return a new {@code BiRowMapper} that produces a {@code Tuple2}
         * @throws IllegalArgumentException if either mapper is {@code null}
         */
        static <T, U> BiRowMapper<Tuple2<T, U>> combine(final BiRowMapper<? extends T> rowMapper1, final BiRowMapper<? extends U> rowMapper2)
                throws IllegalArgumentException {
            N.checkArgNotNull(rowMapper1, cs.rowMapper1);
            N.checkArgNotNull(rowMapper2, cs.rowMapper2);

            return (rs, cls) -> Tuple.of(rowMapper1.apply(rs, cls), rowMapper2.apply(rs, cls));
        }

        /**
         * Combines three {@code BiRowMapper} instances into a single mapper that returns a {@code Tuple3}
         * containing the results of all three. All mappers are applied to the same row.
         *
         * <p>Like {@link #andThen(Throwables.Function)}, the combined mapper does not keep the JDBC handle ownership of its
         * mappers: a handle one of them returned is not released if a later one throws or the query fails before it delivers the row.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiRowMapper<Integer> idMapper = (rs, cols) -> rs.getInt("id");
         * BiRowMapper<String> nameMapper = (rs, cols) -> rs.getString("name");
         * BiRowMapper<Date> dateMapper = (rs, cols) -> rs.getDate("join_date");
         * BiRowMapper<Tuple3<Integer, String, Date>> combinedMapper = BiRowMapper.combine(idMapper, nameMapper, dateMapper);
         * }</pre>
         *
         * @param <A> result type of first mapper
         * @param <B> result type of second mapper
         * @param <C> result type of third mapper
         * @param rowMapper1 the first mapper; must not be null
         * @param rowMapper2 the second mapper; must not be null
         * @param rowMapper3 the third mapper; must not be null
         * @return a new {@code BiRowMapper} that produces a {@code Tuple3}
         * @throws IllegalArgumentException if any mapper is {@code null}
         */
        static <A, B, C> BiRowMapper<Tuple3<A, B, C>> combine(final BiRowMapper<? extends A> rowMapper1, final BiRowMapper<? extends B> rowMapper2,
                final BiRowMapper<? extends C> rowMapper3) throws IllegalArgumentException {
            N.checkArgNotNull(rowMapper1, cs.rowMapper1);
            N.checkArgNotNull(rowMapper2, cs.rowMapper2);
            N.checkArgNotNull(rowMapper3, cs.rowMapper3);

            return (rs, cls) -> Tuple.of(rowMapper1.apply(rs, cls), rowMapper2.apply(rs, cls), rowMapper3.apply(rs, cls));
        }

        /**
         * Creates a stateful {@code BiRowMapper} that maps a row to an instance of the specified {@code targetClass}.
         * It automatically maps column values to the properties of the target object based on matching names.
         * This factory supports mapping to beans, {@code Map}s, {@code List}s, reference arrays, and (for single-column results)
         * scalar/value types such as {@code String}, {@code Integer}, or {@code LocalDate}.
         *
         * <p>List and map rows read every value with {@link JdbcUtil#getColumnValue(ResultSet, int)}, which materializes
         * {@code Blob} and {@code Clob} values, as does an {@code Object[]} target. Other array targets and scalar targets read
         * through the {@code Type} of the component or target, so {@code to(Blob.class)}, {@code to(Clob[].class)} or
         * {@code to(Object.class)} (the raw {@code ResultSet.getObject} value) can return LOB handles.</p>
         *
         * <p>Resource ownership:</p>
         * <ul>
         *   <li>Free the JDBC arrays, LOBs and SQLXML in returned scalar, array, list and map rows after use, and close returned
         *       result sets. The array, list and map mappers release the handles of a row they cannot complete. A map treats
         *       displaced handles like {@link #TO_MAP}. If a list declines a handle, the mapper releases it
         *       unless the same handle is retained in the result.</li>
         *   <li>Handles stored in a bean belong to the caller, also inside a holder such as {@code Optional} or a single-element
         *       collection or array. Close a LOB reader or stream stored in a bean: that also releases its owned locator.
         *       The mapper releases the handles of a bean it cannot complete. An eager query also releases those of beans it
         *       cannot return. Reusing the same mapper for direct calls and queries preserves handles from earlier
         *       successful reads when the driver returns those same objects again. If several columns map to one property, the
         *       last one wins, and the earlier ones are not read if the property can hold a handle or a stream.</li>
         *   <li>A handle converted to a materialized property value, such as a number, text, {@code byte[]} or the elements of a
         *       JDBC array, is released by the mapper, also when the conversion fails.</li>
         *   <li>Custom getters keep ownership of the handles they return unless marked with
         *       {@link ColumnGetter#owned(ColumnGetter)}. Handles inside application-supplied collections or arrays are
         *       never released.</li>
         * </ul>
         *
         * <p>
         * <b>Warning:</b> The returned mapper is stateful: do not share it between threads or use it in parallel streams.
         * It can be reused with another {@code ResultSet} or label list (see the {@link Jdbc} class documentation).
         * </p>
         *
         * <p>This is equivalent to {@code to(targetClass, false)}: for a bean target, the returned mapper's
         * {@code apply} method throws an {@link IllegalArgumentException} if a result column cannot be mapped
         * to any property, also if a column has no label (a {@code null} element of the column label list).
         * Use {@link #to(Class, boolean)} with {@code true} to skip such columns.</p>
         *
         * <p>List and map targets include {@link ImmutableList}, {@link ImmutableMap}, {@link ImmutableSortedMap}
         * and {@link ImmutableNavigableMap}. The mapper finishes populating the row before wrapping it in the
         * requested immutable type. A list created from a class remains mapper-owned even if its
         * constructor supplies initial elements. The same applies to the filtering overloads and the builder.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Assumes User class has properties matching column names like 'id', 'name'.
         * BiRowMapper<User> userMapper = BiRowMapper.to(User.class);
         * }</pre>
         *
         * @param <T> target type
         * @param targetClass the class to map rows to
         * @return a new {@code BiRowMapper}: stateful (do not share it between threads or use it in parallel streams), except for a
         *         single-column scalar {@code targetClass}, whose mapper is stateless, as is that of an array or {@code List} target
         *         without column-name filtering or conversion.
         * @throws IllegalArgumentException if {@code targetClass} is {@code null} or a bean target has conflicting or invalid property metadata
         */
        @SequentialOnly
        @Stateful
        static <T> BiRowMapper<T> to(final Class<? extends T> targetClass) throws IllegalArgumentException {
            return to(targetClass, false);
        }

        /**
         * Creates a stateful {@code BiRowMapper} that maps a row to an instance of the specified {@code targetClass},
         * with an option to ignore columns in the {@code ResultSet} that do not have a matching property in the class.
         *
         * <p>
         * <b>Warning:</b> The returned mapper is stateful: do not share it between threads or use it in parallel streams.
         * It can be reused with another {@code ResultSet} or label list (see the {@link Jdbc} class documentation).
         * </p>
         *
         * <p>For a reference-array target such as {@code String[]}, each included column is read through
         * the {@link ColumnGetter} for the array's component type ({@link ColumnGetter#forType(Class)}). This performs the
         * same JDBC-to-Java conversion used for scalar targets and preserves SQL {@code NULL} for wrapper components, except
         * for {@code Object[]}: its columns are read with {@link ColumnGetter#GET_OBJECT}, which materializes {@code Blob} and
         * {@code Clob} values and normalizes database-specific date/time values, while a scalar {@code Object} target returns
         * the value of {@code ResultSet.getObject} as is.</p>
         *
         * @param <T> target type
         * @param targetClass the class to map rows to
         * @param ignoreUnmatchedColumns if {@code true}, columns without a corresponding property in {@code targetClass} are silently skipped;
         * if {@code false}, the returned mapper's {@code apply} throws an {@code IllegalArgumentException} for any unmatched column,
         * also for a column without a label (a {@code null} element of the column label list) (only relevant for bean targets).
         * @return a new {@code BiRowMapper}: stateful (do not share it between threads or use it in parallel streams), except for a
         *         single-column scalar {@code targetClass}, whose mapper is stateless, as is that of an array or {@code List} target
         *         without column-name filtering or conversion.
         * @throws IllegalArgumentException if {@code targetClass} is {@code null} or a bean target has conflicting or invalid property metadata
         */
        @SequentialOnly
        @Stateful
        static <T> BiRowMapper<T> to(final Class<? extends T> targetClass, final boolean ignoreUnmatchedColumns) throws IllegalArgumentException {
            return to(targetClass, Fn.alwaysTrue(), Fn.identity(), ignoreUnmatchedColumns);
        }

        /**
         * Creates a stateful {@code BiRowMapper} with custom filtering and conversion for column names before mapping
         * them to object properties.
         *
         * <p>
         * <b>Warning:</b> The returned mapper is stateful: do not share it between threads or use it in parallel streams.
         * It can be reused with another {@code ResultSet} or label list (see the {@link Jdbc} class documentation).
         * </p>
         *
         * <p>This is equivalent to {@code to(targetClass, columnNameFilter, columnNameConverter, false)}: for a bean
         * target, the returned mapper's {@code apply} method throws an {@link IllegalArgumentException} if a column
         * that passes the filter cannot be mapped to any property. A column without a label (a {@code null} element of the
         * column label list) is tested as {@code null}, and cannot be mapped if the filter accepts it.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiRowMapper<User> mapper = BiRowMapper.to(
         * User.class,
         * colName -> colName != null && !colName.startsWith("temp_"),  // Filter out temporary columns (and columns without a label)
         * colName -> colName.toLowerCase(Locale.ROOT) // Convert column names independently of the default locale
         * );
         * }</pre>
         *
         * @param <T> target type
         * @param targetClass the class to map rows to
         * @param columnNameFilter a predicate to filter which columns should be considered for mapping; it must accept
         *        {@code null}, with which a column without a label is tested
         * @param columnNameConverter a function to transform column names before matching them to properties; for an array,
         *        {@code List} or {@code Map} target it must accept {@code null} too, with which a column without a label that
         *        the filter accepts is converted (for a bean target it is never called with {@code null})
         * @return a new {@code BiRowMapper}: stateful (do not share it between threads or use it in parallel streams), except for a
         *         single-column scalar {@code targetClass}, whose mapper is stateless, as is that of an array or {@code List} target
         *         without column-name filtering or conversion.
         * @throws IllegalArgumentException if {@code targetClass} is {@code null} or a bean target has conflicting or invalid property metadata, or if a
         *         {@code columnNameFilter} other than {@code null}/{@code Fn.alwaysTrue()} or a {@code columnNameConverter} other than
         *         {@code null}/{@code Fn.identity()} is supplied together with a single-column scalar {@code targetClass} (which does not
         *         support filtering or conversion; an equivalent lambda such as {@code s -> true} or
         *         {@code java.util.function.Function.identity()} is rejected too).
         */
        @SequentialOnly
        @Stateful
        static <T> BiRowMapper<T> to(final Class<? extends T> targetClass, final Predicate<? super String> columnNameFilter,
                final Function<? super String, String> columnNameConverter) throws IllegalArgumentException {
            return to(targetClass, columnNameFilter, columnNameConverter, false);
        }

        /**
         * Creates a stateful {@code BiRowMapper} with full customization over column filtering, name conversion,
         * and handling of non-matched columns.
         *
         * <p>
         * <b>Warning:</b> The returned mapper is stateful: do not share it between threads or use it in parallel streams.
         * It can be reused with another {@code ResultSet} or label list (see the {@link Jdbc} class documentation).
         * </p>
         *
         * <p>Positional targets represent a filtered-out column differently: for an array target the
         * column keeps its original index and its slot is left {@code null}, while for a {@code List}
         * target the column is omitted entirely (the list is compacted, so list index no longer equals
         * column index when a filter drops columns).</p>
         *
         * <p>A custom {@code columnNameConverter} (other than {@code null} or {@code Fn.identity()}) that returns
         * {@code null} for a column excludes that column, exactly as if {@code columnNameFilter} had rejected it.
         * When no custom converter is supplied ({@code null} or {@code Fn.identity()}), a column without a label
         * (a {@code null} element of the column label list) that passes {@code columnNameFilter} is included for an
         * array, {@code List}, or {@code Map} target (with {@code null} as the map key for a {@code Map} target).
         * For a {@code Map} target the converted names are the map keys. When keys collide, the last value
         * wins. A displaced JDBC array, SQLXML or cursor follows the ownership rules of {@link #TO_MAP}.</p>
         *
         * <p>For an array, {@code List} or {@code Map} target, free the JDBC handles in the returned row after use
         * (an array of a LOB component type can hold LOBs, see {@link #to(Class)}). If a later column cannot be read,
         * the mapper frees handles already read for that row.</p>
         *
         * <p>Column configuration is cached only after every column is configured successfully. If a
         * filter, converter, or property lookup fails, the next invocation retries configuration.</p>
         *
         * @param <T> target type
         * @param targetClass the class to map rows to (bean, array, {@code Map}, {@code List}, or single-column scalar type)
         * @param columnNameFilter selects the columns to map by name; {@code null} selects all. It is called with {@code null}
         *        for a column without a label (a {@code null} element of the column label list), except for a bean target with
         *        {@code ignoreUnmatchedColumns}, which skips such a column
         * @param columnNameConverter transforms column names before they are matched to properties; {@code null} keeps them.
         *        For an array, {@code List} or {@code Map} target it is called with {@code null} for a column without a label that
         *        the filter accepts; for a bean target never
         * @param ignoreUnmatchedColumns only relevant for a bean target, for a column that passes the filter but matches no
         *        property or has no label: if {@code true}, it is silently skipped; if {@code false}, the returned mapper throws
         *        an {@code IllegalArgumentException} when it reads the first row with new column labels
         * @return a new {@code BiRowMapper}: stateful (do not share it between threads or use it in parallel streams), except for a
         *         single-column scalar {@code targetClass}, whose mapper is stateless, as is that of an array or {@code List} target
         *         without column-name filtering or conversion.
         * @throws IllegalArgumentException if {@code targetClass} is {@code null} or a bean target has conflicting or invalid property metadata, or if a
         *         {@code columnNameFilter} other than {@code null}/{@code Fn.alwaysTrue()} or a {@code columnNameConverter} other than
         *         {@code null}/{@code Fn.identity()} is supplied together with a single-column scalar {@code targetClass} (which does not
         *         support filtering or conversion; an equivalent lambda such as {@code s -> true} or
         *         {@code java.util.function.Function.identity()} is rejected too).
         */
        @SequentialOnly
        @Stateful
        static <T> BiRowMapper<T> to(final Class<? extends T> targetClass, final Predicate<? super String> columnNameFilter,
                final Function<? super String, String> columnNameConverter, final boolean ignoreUnmatchedColumns) throws IllegalArgumentException {
            N.checkArgNotNull(targetClass, cs.targetClass);

            final boolean noColumnNameConverter = columnNameConverter == null || Objects.equals(columnNameConverter, Fn.identity());
            final boolean noColumnNameFilterOrConversion = (columnNameFilter == null || Objects.equals(columnNameFilter, Fn.alwaysTrue()))
                    && noColumnNameConverter;

            if (!noColumnNameFilterOrConversion && !Object[].class.isAssignableFrom(targetClass) && !List.class.isAssignableFrom(targetClass)
                    && !Map.class.isAssignableFrom(targetClass) && !Beans.isBeanClass(targetClass)) {
                throw new IllegalArgumentException(
                        "'columnNameFilter' and 'columnNameConverter' are not supported to convert single column to target type: " + targetClass);
            }

            final Predicate<? super String> columnNameFilterToBeUsed = columnNameFilter == null ? Fn.alwaysTrue() : columnNameFilter;
            final Function<? super String, String> columnNameConverterToBeUsed = columnNameConverter == null ? Fn.identity() : columnNameConverter;

            if (Object[].class.isAssignableFrom(targetClass)) {
                final ColumnGetter<?> componentGetter = ColumnGetter.forType(targetClass.getComponentType());

                if (noColumnNameFilterOrConversion) {
                    return (OwnedRowMapper<T>) (rs, columnLabelList, collection) -> {
                        N.checkArgNotNull(rs, cs.rs);
                        N.checkArgNotNull(columnLabelList, cs.columnLabelList);

                        return readArrayRow(rs, targetClass, componentGetter, columnLabelList.size(), null, collection);
                    };
                } else {
                    return new OwnedRowMapper<>() {
                        private final ResultSetLayout layout = new ResultSetLayout();
                        private int[] includedColumnIndexes = null;

                        @Override
                        public T read(final ResultSet rs, final List<String> columnLabelList, final JdbcUtil.ResultCleanup collection) throws SQLException {
                            N.checkArgNotNull(rs, cs.rs);
                            N.checkArgNotNull(columnLabelList, cs.columnLabelList);

                            if (!layout.isBoundTo(rs, columnLabelList) && !layout.bindIfSameLayout(rs, columnLabelList)) {
                                final String[] snapshot = columnLabelList.toArray(N.EMPTY_STRING_ARRAY);
                                includedColumnIndexes = selectColumnIndexes(snapshot, columnNameFilterToBeUsed,
                                        noColumnNameConverter ? null : columnNameConverterToBeUsed);
                                layout.bind(rs, columnLabelList, snapshot);
                            }

                            return readArrayRow(rs, targetClass, componentGetter, layout.columnLabels.length, includedColumnIndexes, collection);
                        }
                    };
                }
            } else if (List.class.isAssignableFrom(targetClass)) {
                if (noColumnNameFilterOrConversion) {
                    return (OwnedRowMapper<T>) (rs, columnLabelList, collection) -> {
                        N.checkArgNotNull(rs, cs.rs);
                        N.checkArgNotNull(columnLabelList, cs.columnLabelList);

                        return readListRow(rs, targetClass, columnLabelList.size(), null, null, collection);
                    };
                } else {
                    return new OwnedRowMapper<>() {
                        private final ResultSetLayout layout = new ResultSetLayout();
                        private int[] includedColumnIndexes = null;

                        /**
                         * {@inheritDoc}
                         *
                         * @throws IllegalArgumentException if the target collection class has no supported construction path.
                         * @throws RuntimeException if constructing the target collection fails.
                         * @throws SQLException if reading result-set metadata or a requested column value fails.
                         */
                        @Override
                        public T read(final ResultSet rs, final List<String> columnLabelList, final JdbcUtil.ResultCleanup collection) throws SQLException {
                            N.checkArgNotNull(rs, cs.rs);
                            N.checkArgNotNull(columnLabelList, cs.columnLabelList);

                            if (!layout.isBoundTo(rs, columnLabelList) && !layout.bindIfSameLayout(rs, columnLabelList)) {
                                final String[] snapshot = columnLabelList.toArray(N.EMPTY_STRING_ARRAY);
                                includedColumnIndexes = selectColumnIndexes(snapshot, columnNameFilterToBeUsed,
                                        noColumnNameConverter ? null : columnNameConverterToBeUsed);
                                layout.bind(rs, columnLabelList, snapshot);
                            }

                            return readListRow(rs, targetClass, includedColumnIndexes.length, includedColumnIndexes, null, collection);
                        }
                    };
                }
            } else if (Map.class.isAssignableFrom(targetClass)) {
                if (noColumnNameFilterOrConversion) {
                    return new OwnedRowMapper<>() {
                        private final ResultSetLayout layout = new ResultSetLayout();

                        /**
                         * {@inheritDoc}
                         *
                         * @throws IllegalArgumentException if the target map class has no supported construction path.
                         * @throws RuntimeException if constructing the target map fails.
                         * @throws SQLException if reading result-set metadata or a requested column value fails.
                         */
                        @Override
                        public T read(final ResultSet rs, final List<String> columnLabelList, final JdbcUtil.ResultCleanup collection) throws SQLException {
                            N.checkArgNotNull(rs, cs.rs);
                            N.checkArgNotNull(columnLabelList, cs.columnLabelList);

                            if (!layout.isBoundTo(rs, columnLabelList) && !layout.bindIfSameLayout(rs, columnLabelList)) {
                                layout.bind(rs, columnLabelList);
                            }

                            return readMapRow(rs, targetClass, layout.columnLabels, null, null, layout.columnLabels.length, collection);
                        }
                    };
                } else {
                    return new OwnedRowMapper<>() {
                        private final ResultSetLayout layout = new ResultSetLayout();
                        private String[] columnLabels = null;
                        private boolean[] included = null;
                        private int includedCount = 0;

                        /**
                         * {@inheritDoc}
                         *
                         * @throws IllegalArgumentException if the target map class has no supported construction path.
                         * @throws RuntimeException if constructing the target map fails.
                         * @throws SQLException if reading result-set metadata or a requested column value fails.
                         */
                        @Override
                        public T read(final ResultSet rs, final List<String> columnLabelList, final JdbcUtil.ResultCleanup collection) throws SQLException {
                            N.checkArgNotNull(rs, cs.rs);
                            N.checkArgNotNull(columnLabelList, cs.columnLabelList);

                            if (!layout.isBoundTo(rs, columnLabelList) && !layout.bindIfSameLayout(rs, columnLabelList)) {
                                final String[] snapshot = columnLabelList.toArray(N.EMPTY_STRING_ARRAY);
                                final int rsColumnCount = snapshot.length;
                                // Filtering alone only needs the inclusion mask. Reuse the cached labels as keys.
                                final String[] localColumnLabels = noColumnNameConverter ? snapshot : new String[rsColumnCount];
                                final boolean[] localIncluded = new boolean[rsColumnCount];
                                int localIncludedCount = 0;
                                int i = 0;

                                for (final String label : snapshot) {
                                    // WHY: Track inclusion separately from null labels so an accepted null label with
                                    // no custom converter (null / Fn.identity()) becomes a null map key, while a custom
                                    // converter returning null still excludes the column.
                                    if (columnNameFilterToBeUsed.test(label)) {
                                        if (noColumnNameConverter) {
                                            localIncluded[i] = true;
                                            localIncludedCount++;
                                        } else {
                                            final String converted = columnNameConverterToBeUsed.apply(label);

                                            if (converted != null) {
                                                localColumnLabels[i] = converted;
                                                localIncluded[i] = true;
                                                localIncludedCount++;
                                            }
                                        }
                                    }
                                    i++;
                                }

                                this.columnLabels = localColumnLabels;
                                this.included = localIncluded;
                                this.includedCount = localIncludedCount;
                                layout.bind(rs, columnLabelList, snapshot);
                            }

                            return readMapRow(rs, targetClass, columnLabels, included, null, includedCount, collection);
                        }
                    };
                }
            } else if (Beans.isBeanClass(targetClass)) { // isBeanClass already covers records
                return beanMapper(targetClass, noColumnNameFilterOrConversion ? null : columnNameFilterToBeUsed, columnNameConverterToBeUsed, null,
                        ignoreUnmatchedColumns);
            } else {
                // Single-column scalar target: a non-trivial filter/converter was already rejected above.
                final Type<? extends T> targetType = N.typeOf(targetClass);

                return (SingleColumnOwnedRowMapper<T>) (rs, columnLabelList, ignored) -> {
                    N.checkArgNotNull(rs, cs.rs);
                    N.checkArgNotNull(columnLabelList, cs.columnLabelList);

                    if (columnLabelList.size() != 1) {
                        throw new IllegalArgumentException(
                                "It's not supported to retrieve value from multiple columns: " + columnLabelList + " for type: " + targetClass);
                    }

                    return targetType.get(rs, 1);
                };
            }
        }

        // Row construction owns each JDBC handle until the row is complete. Use the row itself
        // for failure cleanup. Only collisions that displace a live handle need extra storage.
        private static <T> T readArrayRow(final ResultSet rs, final Class<? extends T> type, final ColumnGetter<?> getter, final int width,
                final int[] selected, final JdbcUtil.ResultCleanup collection) throws SQLException {
            final Object[] row = Array.newInstance(type.getComponentType(), width);
            final JdbcUtil.ResultCapture capture = JdbcUtil.ResultCapture.forRow(collection, row, width);
            Object pending = null;
            try {
                // Filtering preserves the original slots of an array, while a list is compact.
                for (int i = 0, n = selected == null ? width : selected.length; i < n; i++) {
                    final int index = selected == null ? i : selected[i];
                    pending = getter.get(rs, index + 1);
                    row[index] = pending;
                    if (capture != null) {
                        capture.cell(index, pending);
                    }
                    pending = null;
                }
                return type.cast(row);
            } catch (final Throwable failure) { // NOSONAR - includes undeclared driver failures
                JdbcUtil.releaseUndeliveredRow(row, pending, failure, collection);
                throw failure;
            }
        }

        private static <T> T readListRow(final ResultSet rs, final Class<? extends T> type, final int count, final int[] selected,
                final ColumnGetter<?>[] getters, final JdbcUtil.ResultCleanup collection) throws SQLException {
            final Collection<Object> row = N.newCollection(type.asSubclass(List.class), count);
            final JdbcUtil.ResultCleanup cleanup = RowMapper.addOwnedColumns(rs, getters, ColumnGetter.GET_OBJECT, count, selected, row, collection);
            final T result;
            try {
                result = type.cast(finishCollectionRow(type, row));
            } catch (final Throwable failure) { // NOSONAR - a wrapper or cast can reject the completed list
                JdbcUtil.releaseUndeliveredRow(row, null, failure, cleanup);
                throw failure;
            }
            if (collection == null && cleanup != null) {
                cleanup.finishRead(row, null, ResultShape.CELLS, null);
            }
            return result;
        }

        private static <T> T readMapRow(final ResultSet rs, final Class<? extends T> type, final String[] keys, final boolean[] selected,
                final ColumnGetter<?>[] getters, final int count, final JdbcUtil.ResultCleanup collection) throws SQLException {
            final Map<String, Object> row = N.newMap(type.asSubclass(Map.class), count);
            final JdbcUtil.ResultCleanup cleanup = fillMapRow(rs, row, keys.length, keys, null, selected, getters, collection, false);
            final T result;
            try {
                result = type.cast(finishMapRow(type, row));
            } catch (final Throwable failure) { // NOSONAR - a wrapper can reject the completed map
                JdbcUtil.releaseUndeliveredRow(row, null, failure, cleanup);
                throw failure;
            }
            if (collection == null && cleanup != null) {
                cleanup.finishRead(row, null, ResultShape.CELLS, null);
            }
            return result;
        }

        // Typed and converted rows already have a key array. The stateless mappers can use labels
        // directly, including sequential lists, without allocating a second copy for every row.
        // The row must start empty. Values come from getters, one per column, or getColumnValue when it is null.
        private static Map<String, Object> fillMapRow(final ResultSet rs, final Map<String, Object> row, final int count, final String[] keys,
                final List<String> labels, final boolean[] selected, final ColumnGetter<?>[] getters, final JdbcUtil.ResultCleanup collection)
                throws SQLException {
            fillMapRow(rs, row, count, keys, labels, selected, getters, collection, true);
            return row;
        }

        private static JdbcUtil.ResultCleanup fillMapRow(final ResultSet rs, final Map<String, Object> row, final int count, final String[] keys,
                final List<String> labels, final boolean[] selected, final ColumnGetter<?>[] getters, final JdbcUtil.ResultCleanup collection,
                final boolean finish) throws SQLException {
            final Iterator<String> iter = keys == null && !(labels instanceof RandomAccess) ? labels.iterator() : null;
            final JdbcUtil.ResultCapture capture = JdbcUtil.ResultCapture.forRow(collection, row, count);
            JdbcUtil.ResultCleanup cleanup = collection;
            Object pending = null;
            try {
                for (int i = 0; i < count; i++) {
                    if (selected == null || selected[i]) {
                        final String key = keys != null ? keys[i] : iter == null ? labels.get(i) : iter.next();
                        pending = getters == null ? JdbcUtil.getColumnValue(rs, i + 1, true, capture) : getters[i].get(rs, i + 1);
                        if (capture != null && getters != null) {
                            capture.cell(i, pending);
                        }
                        cleanup = protectBorrowed(cleanup, getters == null ? null : getters[i], pending);
                        final Object old = row.put(key, pending);
                        if (old != null && capture != null) {
                            // A repeated label can displace a holder. Only the final map reaches the caller.
                            capture.invalidateRow();
                        }
                        // A different key or another row in the same result may still use this handle.
                        final Object oldHandle = unwrapHolders(old);
                        if (oldHandle != null && oldHandle != unwrapHolders(pending) && JdbcUtil.isResultHandle(oldHandle)) {
                            if (cleanup == null) {
                                cleanup = new JdbcUtil.ResultCleanup(null);
                            }
                            cleanup.discard(oldHandle);
                        }
                        pending = null;
                    }
                }
            } catch (final Throwable failure) { // NOSONAR - also covers a map rejecting the pending key or value
                JdbcUtil.releaseUndeliveredRow(row, pending, failure, cleanup);
                throw failure;
            }
            if (finish && collection == null && cleanup != null) {
                cleanup.finishRead(row, null, ResultShape.CELLS, null);
            }
            return cleanup;
        }

        private static int[] selectColumnIndexes(final String[] labels, final Predicate<? super String> filter,
                final Function<? super String, String> converter) {
            final int[] indexes = new int[labels.length];
            int count = 0;
            int i = 0;
            for (final String label : labels) {
                // A null label can pass the filter. Only a custom converter's null result excludes it.
                if (filter.test(label) && (converter == null || converter.apply(label) != null)) {
                    indexes[count++] = i;
                }
                i++;
            }
            return count == indexes.length ? indexes : Arrays.copyOf(indexes, count);
        }

        /**
         * Creates a {@code BiRowMapper} for a target entity class, using a map to resolve
         * column name prefixes to nested property paths. This is useful for mapping results from JOIN
         * queries where column labels use dot-separated prefixes (e.g., {@code "u.id"}, {@code "a.street"}).
         *
         * <p>
         * <b>Warning:</b> With a non-empty {@code prefixAndPropNameMap} the returned mapper is stateful: do not share it between
         * threads or use it in parallel streams.
         * It can be reused with another {@code ResultSet} or label list (see the {@link Jdbc} class documentation).
         * </p>
         *
         * <p>This is equivalent to {@code to(entityClass, prefixAndPropNameMap, false)}: for a bean target, the
         * returned mapper's {@code apply} method throws an {@link IllegalArgumentException} if a result column cannot be mapped
         * to any property, also if a column has no label (a {@code null} element of the column label list).</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // For columns labeled "u.id" and "a.street", maps "u" to the 'user' property and "a" to the 'address' property,
         * // resolving them to user.id and address.street respectively.
         * Map<String, String> prefixMap = Map.of("u", "user", "a", "address");
         * // UserProfile has nested properties named "user" and "address".
         * BiRowMapper<UserProfile> mapper = BiRowMapper.to(UserProfile.class, prefixMap);
         * }</pre>
         *
         * @param <T> target entity type
         * @param entityClass the class to map rows to
         * @param prefixAndPropNameMap a map where keys are the column-label prefix preceding a {@code .}; values are the corresponding bean property name (the segment after the column's {@code .} is appended to it).
         * @return a new {@code BiRowMapper}: stateful (do not share it between threads or use it in parallel streams) when
         *         {@code prefixAndPropNameMap} is non-empty; with a {@code null} or empty map, the mapper of {@link #to(Class, boolean)},
         *         which is stateless for a single-column scalar, array or {@code List} target.
         * @throws IllegalArgumentException if {@code entityClass} is {@code null}, its bean property metadata is invalid, or if
         *         {@code prefixAndPropNameMap} is non-empty and {@code entityClass} is not a valid bean class (with an empty map this method delegates to
         *         {@link #to(Class, boolean)}, which also accepts array/{@code List}/{@code Map}/scalar targets)
         */
        @SequentialOnly
        @Stateful
        static <T> BiRowMapper<T> to(final Class<? extends T> entityClass, final Map<String, String> prefixAndPropNameMap) throws IllegalArgumentException {
            return to(entityClass, prefixAndPropNameMap, false);
        }

        /**
         * Creates a {@code BiRowMapper} with prefix-to-property mapping and an option to ignore
         * non-matched columns.
         *
         * <p>
         * <b>Warning:</b> With a non-empty {@code prefixAndPropNameMap} the returned mapper is stateful: do not share it between
         * threads or use it in parallel streams.
         * It can be reused with another {@code ResultSet} or label list (see the {@link Jdbc} class documentation).
         * </p>
         *
         * <p>The mapper takes a snapshot of the prefix map. A {@link SortedMap} retains its comparator,
         * so a {@link TreeMap} with {@link String#CASE_INSENSITIVE_ORDER} can match aliases that a driver
         * reports in a different case.</p>
         *
         * @param <T> target entity type
         * @param entityClass the class to map rows to
         * @param prefixAndPropNameMap a map where keys are the column-label prefix preceding a {@code .}; values are the corresponding bean property name (the segment after the column's {@code .} is appended to it).
         * @param ignoreUnmatchedColumns if {@code true}, columns without a matching property (or without a label) are silently skipped;
         * if {@code false}, the returned mapper's {@code apply} throws an {@code IllegalArgumentException} for any unmatched column,
         * also for a column without a label (a {@code null} element of the column label list)
         * @return a new {@code BiRowMapper}: stateful (do not share it between threads or use it in parallel streams) when
         *         {@code prefixAndPropNameMap} is non-empty; with a {@code null} or empty map, the mapper of {@link #to(Class, boolean)},
         *         which is stateless for a single-column scalar, array or {@code List} target.
         * @throws IllegalArgumentException if {@code entityClass} is {@code null}, its bean property metadata is invalid, or if
         *         {@code prefixAndPropNameMap} is non-empty and {@code entityClass} is not a valid bean class (with an empty map this method delegates to
         *         {@link #to(Class, boolean)}, which also accepts array/{@code List}/{@code Map}/scalar targets)
         */
        @SequentialOnly
        @Stateful
        static <T> BiRowMapper<T> to(final Class<? extends T> entityClass, final Map<String, String> prefixAndPropNameMap, final boolean ignoreUnmatchedColumns)
                throws IllegalArgumentException {
            N.checkArgNotNull(entityClass, cs.entityClass);
            N.checkArgument(N.isEmpty(prefixAndPropNameMap) || Beans.isBeanClass(entityClass), "{} is not an entity class", entityClass);

            if (N.isEmpty(prefixAndPropNameMap)) {
                return to(entityClass, ignoreUnmatchedColumns);
            }

            return beanMapper(entityClass, null, null, copyPrefixes(prefixAndPropNameMap), ignoreUnmatchedColumns);
        }

        // Both bean overloads resolve the same direct and nested properties. A filter and converter, when
        // present, run once per layout before plural-prefix disambiguation so only active names participate.
        private static <T> BiRowMapper<T> beanMapper(final Class<? extends T> targetClass, final Predicate<? super String> filter,
                final Function<? super String, String> converter, final Map<String, String> prefixes, final boolean ignoreUnmatchedColumns) {
            final BeanInfo entityInfo = ParserUtil.getBeanInfo(targetClass);

            return new BeanBiRowMapper<>() {
                private final ResultSetLayout layout = new ResultSetLayout();
                private PropInfo[] properties;
                private String[] nestedPaths;
                private WeakIdentityConcurrentMap<Boolean> delivered; // null until a layout can read a handle

                @Override
                public T apply(final ResultSet rs, final List<String> columnLabelList) throws SQLException {
                    N.checkArgNotNull(rs, cs.rs);
                    N.checkArgNotNull(columnLabelList, cs.columnLabelList);

                    if (!layout.isBoundTo(rs, columnLabelList) && !layout.bindIfSameLayout(rs, columnLabelList)) {
                        bind(rs, columnLabelList);
                    }

                    // A constructor, column read or setter can map another result set through this mapper.
                    // Keep both parts of this row's layout even if that nested call rebinds the cache.
                    final PropInfo[] props = properties;
                    final String[] paths = nestedPaths;
                    final BatchProjection.Row id = BatchProjection.beginRow(entityInfo, props, paths, rs, delivered);
                    final Object result = entityInfo.createBeanResult();
                    try {
                        for (int i = 0; i < props.length; i++) {
                            final PropInfo property = props[i];
                            if (property != null) {
                                final Object value = property.dbType.get(rs, i + 1);
                                if (paths == null || paths[i] == null) {
                                    setBeanProperty(result, property, i, value, null, id);
                                } else {
                                    // Nested properties can own result handles but never contribute to a parent's ID.
                                    setBeanProperty(result, entityInfo, paths[i], property, i, value, null, id != null && id.tracksNestedHandles() ? id : null);
                                }
                            }
                        }
                        final T row = entityInfo.finishBeanResult(result);
                        if (id != null) {
                            id.finish(row);
                        }
                        return row;
                    } catch (final Throwable failure) { // NOSONAR - record partial-row handles before unwinding
                        if (id != null) {
                            id.abort(failure);
                        }
                        throw failure;
                    }
                }

                private void bind(final ResultSet rs, final List<String> columnLabelList) {
                    final Map<String, String> columnToPropNameMap = JdbcUtil.getColumnToPropNameMap(targetClass);
                    final String[] original = columnLabelList.toArray(N.EMPTY_STRING_ARRAY);
                    final String[] labels = filter == null ? original : new String[original.length];

                    if (filter != null || !ignoreUnmatchedColumns) {
                        for (int i = 0; i < original.length; i++) {
                            final String label = original[i];
                            if (label == null) {
                                if (!ignoreUnmatchedColumns && (filter == null || filter.test(null))) {
                                    throw new IllegalArgumentException("Column label at index " + i + " cannot be null in columnLabelList: " + columnLabelList);
                                }
                            } else if (filter != null && filter.test(label)) {
                                labels[i] = converter.apply(label);
                            }
                        }
                    }

                    final List<String> activeLabels = Arrays.asList(labels);
                    final PropInfo[] props = new PropInfo[labels.length];
                    String[] paths = null;
                    for (int i = 0; i < labels.length; i++) {
                        final String label = labels[i];
                        if (label == null) {
                            continue;
                        }

                        props[i] = directProperty(entityInfo, columnToPropNameMap, label);
                        if (props[i] != null) {
                            continue;
                        }

                        String path = JdbcUtil.checkPrefix(entityInfo, label, prefixes, activeLabels);
                        PropInfo nested = JdbcUtil.getSubPropInfo(targetClass, path);
                        if (nested == null) {
                            path = mappedPropertyName(columnToPropNameMap, path);
                            if (Strings.isNotEmpty(path)) {
                                nested = JdbcUtil.getSubPropInfo(targetClass, path);
                            }
                        }

                        if (nested == null) {
                            if (!ignoreUnmatchedColumns) {
                                throw new IllegalArgumentException(
                                        "No property in class: " + ClassUtil.getCanonicalClassName(targetClass) + " mapping to column: " + label);
                            }
                            continue;
                        }

                        // PropInfo already carries the JDBC type. Only a nested property also needs a path
                        // to set its value on the enclosing bean. Flat projections retain no extra arrays.
                        if (paths == null) {
                            paths = new String[labels.length];
                        }
                        paths[i] = path;
                        props[i] = nested;
                    }

                    if (BatchProjection.readsHandles(props)) {
                        skipDisplacedHandles(entityInfo, props, paths);
                        if (delivered == null) {
                            delivered = new WeakIdentityConcurrentMap<>();
                        }
                    }
                    properties = props;
                    nestedPaths = paths;
                    layout.bind(rs, columnLabelList, original);
                }
            };
        }

        // The last column of a property wins. A handle or stream read from an earlier one would be reachable from nowhere once
        // the setter ran again (two joined tables with an equally named BLOB column), so do not read that column at all.
        private static void skipDisplacedHandles(final BeanInfo entityInfo, final PropInfo[] properties, final String[] paths) {
            for (int i = 0; i < properties.length - 1; i++) {
                if (properties[i] != null && BatchProjection.holdsHandle(properties[i])) {
                    for (int j = i + 1; j < properties.length; j++) {
                        // A self-join can use the same PropInfo below different paths.
                        if (properties[j] == properties[i] && (paths == null || isSamePath(entityInfo, paths[i], paths[j]))) {
                            properties[i] = null;
                            break;
                        }
                    }
                }
            }
        }

        // A path keeps the spelling of its column label. "part.photo_data" and "PART.photoData" set the same nested property.
        private static boolean isSamePath(final BeanInfo entityInfo, final String first, final String second) {
            if (first == null || second == null || first.equals(second)) {
                return Objects.equals(first, second);
            }
            final String[] names = first.split("\\.");
            final String[] others = second.split("\\.");
            BeanInfo owner = entityInfo;
            for (int i = 0; i < names.length && names.length == others.length; i++) {
                final PropInfo property = owner.getPropInfo(names[i]);
                if (property == null || property != owner.getPropInfo(others[i])) {
                    return false;
                } else if (i == names.length - 1) {
                    return true;
                }
                owner = ParserUtil.getBeanInfo(property.type.isCollection() ? property.type.elementType().javaType() : property.clazz);
            }
            return false;
        }

        // Note: a toMap(Predicate<Object> entryFilter) overload was intentionally not provided here because
        // its signature is ambiguous with toMap(...) for the type Jdbc.BiRowMapper. Use toMap(BiPredicate, ...) below.

        /**
         * Creates a {@code BiRowMapper} that converts a row to a {@code Map}, including only the
         * entries that satisfy the given key-value filter. This method allows both filtering
         * based on column names and values, and customizing the map implementation.
         *
         * <p>Values are read with {@link JdbcUtil#getColumnValue(ResultSet, int)}. Free JDBC arrays and SQLXML
         * handles in the returned map after use. A direct call frees a handle that {@code entryFilter} rejects once
         * the row is complete, unless a retained entry holds the same handle, so do not keep a rejected value.
         * Built-in eager collectors defer that check until all rows are read, so a handle that another returned row
         * holds stays valid, and release the completed rows when a later row fails.
         * A map supplied empty follows the rules of {@link #TO_MAP} for repeated labels and failed reads.
         * A map that already holds entries keeps them, and the values put into it, with its supplier.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Creates a TreeMap excluding internal columns and null values.
         * BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(
         *     (key, value) -> key != null && !key.startsWith("_") && value != null,
         *     (size) -> new TreeMap<>()
         * );
         * }</pre>
         *
         * @param entryFilter a bi-predicate that receives the column name ({@code null} for a column without a label) as the first
         *                    argument and the column value as the second argument; only entries for which this predicate returns
         *                    {@code true} are included
         * @param mapSupplier a function that provides a new map instance, given the column count
         * @return a {@code BiRowMapper} that produces a filtered {@code Map}
         * @throws IllegalArgumentException if {@code entryFilter} or {@code mapSupplier} is {@code null}
         */
        static BiRowMapper<Map<String, Object>> toMap(final BiPredicate<String, Object> entryFilter,
                final IntFunction<? extends Map<String, Object>> mapSupplier) throws IllegalArgumentException {
            N.checkArgNotNull(entryFilter, cs.entryFilter);
            N.checkArgNotNull(mapSupplier, cs.mapSupplier);

            // The supplied map can already hold borrowed values, so an eager collector decides ownership per row.
            return (SuppliedMapRowMapper) (rs, columnLabels, collection) -> {
                N.checkArgNotNull(rs, cs.rs);
                N.checkArgNotNull(columnLabels, cs.columnLabels);

                final int columnCount = columnLabels.size();
                return fillFilteredMapRow(rs, null, mapSupplier.apply(columnCount), columnCount, null, columnLabels, entryFilter, collection, collection);
            };
        }

        // This mapper owns every value it reads, or that a built-in extractor read into values, so a handle the
        // filter rejects is reachable from nowhere else once the row is complete: free it unless a retained entry
        // holds the same handle. Displaced and partially read handles follow TO_MAP. A pre-populated map keeps its
        // values with its supplier. Keys come from keys, or from labels when keys is null; a null filter accepts all.
        // An eager collector passes its cleanup scope: rejected and displaced handles are then only freed once every
        // row has been read, and only if no delivered row holds them.
        private static Map<String, Object> fillFilteredMapRow(final ResultSet rs, final Object[] values, final Map<String, Object> row, final int count,
                final String[] keys, final List<String> labels, final BiPredicate<String, Object> entryFilter, final JdbcUtil.ResultCleanup collection,
                final JdbcUtil.ResultCleanup initialCleanup) throws SQLException {
            // Default to false so that if row.isEmpty() itself throws, any pre-existing entries in a caller map stay protected.
            boolean owned = false;
            JdbcUtil.ResultCleanup cleanup = initialCleanup;
            Object pending = null;
            try {
                owned = row.isEmpty();
                // JdbcUtil supplies an ArrayList, so avoid a per-row iterator there. Indexing a linked list is quadratic.
                final Iterator<String> iter = keys != null || labels instanceof RandomAccess ? null : labels.iterator();
                if (!owned && cleanup != null) {
                    // Register the map before the first getter can fail, as with toMap(Function, IntFunction).
                    cleanup.borrowRow(row);
                }
                for (int i = 0; i < count; i++) {
                    final String key = keys != null ? keys[i] : iter == null ? labels.get(i) : iter.next();
                    pending = values == null ? JdbcUtil.getColumnValue(rs, i + 1) : values[i];
                    Object dropped = pending;
                    if (entryFilter == null || entryFilter.test(key, pending)) {
                        final Object old = row.put(key, pending);
                        final Object oldHandle = unwrapHolders(old);
                        final Object pendingHandle = unwrapHolders(pending);
                        dropped = owned && oldHandle != pendingHandle ? oldHandle : null;
                        if (!owned && oldHandle != null && oldHandle != pendingHandle && JdbcUtil.isResultHandle(oldHandle)) {
                            // An overwritten supplier value is no longer visible in the map, but still belongs to the supplier.
                            cleanup = rowCleanup(cleanup, row, owned);
                            cleanup.borrowHandle(oldHandle);
                        }
                    }
                    pending = null;
                    final Object droppedHandle = unwrapHolders(dropped);
                    if (droppedHandle != null && JdbcUtil.isResultHandle(droppedHandle)) {
                        cleanup = rowCleanup(cleanup, row, owned);
                        cleanup.discard(droppedHandle);
                    }
                }
            } catch (final Throwable failure) { // NOSONAR - also covers a filter or map rejecting the pending value
                final JdbcUtil.ResultCleanup release = cleanup == null ? new JdbcUtil.ResultCleanup(failure) : cleanup;
                if (!owned) {
                    // Values already in the supplied map stay with the supplier, as with toMap(Function, IntFunction).
                    release.borrowRow(row);
                }
                if (values != null) {
                    // Extracted values not yet visited belong to this row too.
                    for (final Object value : values) {
                        final Object handle = unwrapHolders(value);
                        if (JdbcUtil.isResultHandle(handle)) {
                            release.discard(handle);
                        }
                    }
                }
                JdbcUtil.releaseUndeliveredRow(row, pending, failure, release);
                throw failure;
            }
            if (collection == null && cleanup != null) {
                cleanup.finishRead(row, null, ResultShape.CELLS, null);
            }
            return row;
        }

        // A standalone row frees its discarded handles itself. If one of those frees fails, the cleanup also frees
        // the discarded handles the row retains, so protect a pre-populated map before any handle is discarded.
        private static JdbcUtil.ResultCleanup rowCleanup(final JdbcUtil.ResultCleanup cleanup, final Map<String, Object> row, final boolean owned) {
            if (cleanup != null) {
                return cleanup;
            }
            final JdbcUtil.ResultCleanup created = new JdbcUtil.ResultCleanup(null);
            if (!owned) {
                created.borrowRow(row);
            }
            return created;
        }

        /**
         * Creates a stateful {@code BiRowMapper} that converts a row to a {@code Map} using a custom
         * {@code RowExtractor} and then filters the results. This method is useful when you need
         * custom value extraction logic (via {@code RowExtractor}) combined with filtering.
         *
         * <p>
         * <b>Warning:</b> The returned mapper is stateful: it reuses an internal array for the extracted values. Do not share it
         * between threads or use it in parallel streams. It can be reused with another {@code ResultSet}, but a stateful
         * {@code rowExtractor} (such as one from {@link RowExtractor#forType(Class)}) keeps its own reuse rules.
         * </p>
         *
         * <p>With an extractor from {@link RowExtractor#forType(Class)}, built-in column readers follow the JDBC handle
         * ownership rules of {@link #toMap(BiPredicate, IntFunction)}, including for a rejected entry and for an
         * extraction that fails, while columns read by custom {@link com.landawn.abacus.type.Type} implementations stay
         * with those types. {@link RowExtractor#builder()} applies the same rules per getter, protecting handles
         * lent by custom getters. Values supplied by any other extractor stay with that extractor.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Extract using custom RowExtractor and filter out null values
         * RowExtractor extractor = RowExtractor.forType(User.class);
         * BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(
         *     extractor,
         *     (key, value) -> value != null,
         *     IntFunctions.ofLinkedHashMap()
         * );
         * }</pre>
         *
         * @param rowExtractor the custom extractor to get values from the {@code ResultSet} row
         * @param entryFilter a bi-predicate that receives the column name ({@code null} for a column without a label) as the first
         *                    argument and the column value as the second argument; only entries for which this predicate returns
         *                    {@code true} are included
         * @param mapSupplier a function that provides a new map instance, given the column count
         * @return a new stateful {@code BiRowMapper}.
         * @throws IllegalArgumentException if {@code rowExtractor}, {@code entryFilter}, or {@code mapSupplier} is {@code null}
         */
        @SequentialOnly
        @Stateful
        static BiRowMapper<Map<String, Object>> toMap(final RowExtractor rowExtractor, final BiPredicate<String, Object> entryFilter,
                final IntFunction<? extends Map<String, Object>> mapSupplier) throws IllegalArgumentException {
            N.checkArgNotNull(rowExtractor, cs.rowExtractor);
            N.checkArgNotNull(entryFilter, cs.entryFilter);
            N.checkArgNotNull(mapSupplier, cs.mapSupplier);

            return extractedMap(rowExtractor, entryFilter, null, mapSupplier);
        }

        /**
         * Creates a stateful {@code BiRowMapper} that converts a row to a {@code Map}, applying a
         * conversion function to each column name to generate the map keys.
         *
         * <p>
         * <b>Warning:</b> The returned mapper is stateful: it caches the converted key names. Do not share it between threads
         * or use it in parallel streams.
         * It can be reused with another {@code ResultSet} or label list (see the {@link Jdbc} class documentation).
         * A failed name conversion is retried on the next call.
         * </p>
         * <p>Repeated keys follow the last-value and JDBC handle ownership rules of {@link #TO_MAP}.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Converts "FIRST_NAME" to "firstName" for map keys.
         * BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(
         *     (Function<String, String>) Strings::toCamelCase
         * );
         * }</pre>
         *
         * @param columnNameConverter a function to transform column names into map keys; it is called with {@code null} for a
         *        column without a label, so it must accept {@code null}. Unlike {@link #to(Class, Predicate, Function, boolean)},
         *        a {@code null} return value does not exclude the column and is inserted into the map as a {@code null} key.
         * @return a new stateful {@code BiRowMapper}.
         * @throws IllegalArgumentException if {@code columnNameConverter} is {@code null}
         */
        @SequentialOnly
        @Stateful
        static BiRowMapper<Map<String, Object>> toMap(final Function<? super String, String> columnNameConverter) throws IllegalArgumentException {
            final SuppliedMapRowMapper mapper = mapMapper(columnNameConverter, IntFunctions.ofMap());
            // Every supplied map starts empty, so all its values were read by this mapper.
            return (OwnedRowMapper<Map<String, Object>>) mapper::read;
        }

        /**
         * Creates a stateful {@code BiRowMapper} that converts a row to a custom {@code Map}, applying a
         * conversion function to each column name to generate the map keys. This method is useful for
         * transforming column names (e.g., from SNAKE_CASE to camelCase) while using a custom map type.
         *
         * <p>
         * <b>Warning:</b> The returned mapper is stateful: it caches the converted key names. Do not share it between threads
         * or use it in parallel streams.
         * It can be reused with another {@code ResultSet} or label list (see the {@link Jdbc} class documentation).
         * A failed name conversion is retried on the next call.
         * </p>
         *
         * <p>A supplied map that is empty follows the JDBC handle ownership rules of {@link #TO_MAP}: a direct call
         * releases handles discarded by duplicate keys or a failed read, and a built-in eager collector defers the
         * duplicate-key check until all rows are read and releases completed rows when a later row fails. A map that
         * already holds entries stays with the supplier: the mapper never frees a value it overwrites, and a collector
         * does not release that row's values, even when another row shares the same handle. Only a value the map
         * rejects, which it never holds, is freed. Once collection
         * completes, query methods treat these rows as custom mapper results. A later failure, such as closing
         * the query, does not release them.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Converts "FIRST_NAME" to "firstName", using a LinkedHashMap
         * BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(
         *     (Function<String, String>) Strings::toCamelCase,
         *     IntFunctions.ofLinkedHashMap()
         * );
         * }</pre>
         *
         * @param columnNameConverter a function to transform column names into map keys; it is called with {@code null} for a
         *        column without a label, so it must accept {@code null}. Unlike {@link #to(Class, Predicate, Function, boolean)},
         *        a {@code null} return value does not exclude the column and is passed to the map as a {@code null} key (which
         *        will fail if {@code mapSupplier} produces a map that rejects {@code null} keys).
         * @param mapSupplier a function that provides a new map instance, given the column count
         * @return a new stateful {@code BiRowMapper}.
         * @throws IllegalArgumentException if {@code columnNameConverter} or {@code mapSupplier} is {@code null}
         */
        @SequentialOnly
        @Stateful
        static BiRowMapper<Map<String, Object>> toMap(final Function<? super String, String> columnNameConverter,
                final IntFunction<? extends Map<String, Object>> mapSupplier) throws IllegalArgumentException {
            // A user-supplied map may already contain borrowed values. Only an eager collector
            // decides ownership, per row, from whether the supplied map was empty.
            return mapMapper(columnNameConverter, mapSupplier);
        }

        private static SuppliedMapRowMapper mapMapper(final Function<? super String, String> columnNameConverter,
                final IntFunction<? extends Map<String, Object>> mapSupplier) {
            N.checkArgNotNull(columnNameConverter, cs.columnNameConverter);
            N.checkArgNotNull(mapSupplier, cs.mapSupplier);

            return new SuppliedMapRowMapper() {
                private final ResultSetLayout layout = new ResultSetLayout();
                private String[] keyNames = null;

                @Override
                public Map<String, Object> read(final ResultSet rs, final List<String> columnLabels, final JdbcUtil.ResultCleanup collection)
                        throws SQLException {
                    N.checkArgNotNull(rs, cs.rs);
                    N.checkArgNotNull(columnLabels, cs.columnLabels);

                    if (!layout.isBoundTo(rs, columnLabels) && !layout.bindIfSameLayout(rs, columnLabels)) {
                        final String[] snapshot = columnLabels.toArray(N.EMPTY_STRING_ARRAY);
                        keyNames = convertLabels(snapshot, columnNameConverter);
                        layout.bind(rs, columnLabels, snapshot);
                    }

                    final String[] keys = keyNames;
                    return fillSuppliedMapRow(rs, mapSupplier.apply(keys.length), keys, null, collection);
                }
            };
        }

        private static Map<String, Object> fillSuppliedMapRow(final ResultSet rs, final Map<String, Object> row, final String[] keys,
                final ColumnGetter<?>[] getters, final JdbcUtil.ResultCleanup collection) throws SQLException {
            if (row.isEmpty()) {
                return fillMapRow(rs, row, keys.length, keys, null, null, getters, collection);
            }

            // A pre-populated map and its values belong to its supplier. Register it before a getter can fail,
            // and protect overwritten handles that will no longer be visible when the collector scans the rows.
            JdbcUtil.ResultCleanup cleanup = collection;
            if (cleanup != null) {
                cleanup.borrowRow(row);
            }
            Object pending = null;
            try {
                for (int i = 0; i < keys.length; i++) {
                    pending = getters == null ? JdbcUtil.getColumnValue(rs, i + 1) : getters[i].get(rs, i + 1);
                    cleanup = protectBorrowed(cleanup, getters == null ? null : getters[i], pending);
                    final Object previous = row.put(keys[i], pending);
                    pending = null;
                    final Object previousHandle = unwrapHolders(previous);
                    if (previousHandle != null && JdbcUtil.isResultHandle(previousHandle)) {
                        cleanup = rowCleanup(cleanup, row, false);
                        cleanup.borrowHandle(previousHandle);
                    }
                }
            } catch (final Throwable failure) { // NOSONAR - a map can reject a value the getter already read
                // The supplier keeps the map and every value put into it, but a value the map rejected
                // is reachable from nowhere else. Free it unless the supplier holds that same handle.
                final JdbcUtil.ResultCleanup release = cleanup == null ? new JdbcUtil.ResultCleanup(failure) : cleanup;
                release.borrowRow(row);
                JdbcUtil.releaseUndeliveredRow(row, pending, failure, release);
                throw failure;
            }
            return row;
        }

        /**
         * Creates a stateful {@code BiRowMapper} that converts a row to a {@code Map} using a custom {@code RowExtractor}.
         * This method is useful when you need custom value extraction logic for all columns, producing a HashMap
         * with original column names as keys.
         *
         * <p>
         * <b>Warning:</b> The returned mapper is stateful: it reuses an internal array for the extracted values. Do not share it
         * between threads or use it in parallel streams. It can be reused with another {@code ResultSet}, but a stateful
         * {@code rowExtractor} (such as one from {@link RowExtractor#forType(Class)}) keeps its own reuse rules.
         * </p>
         *
         * <p>With an extractor from {@link RowExtractor#forType(Class)}, built-in column readers follow the JDBC handle
         * ownership rules of {@link #TO_MAP}, while columns read by custom {@link com.landawn.abacus.type.Type}
         * implementations stay with those types. {@link RowExtractor#builder()} applies the same rules per getter,
         * protecting handles lent by custom getters. Values supplied by any other extractor stay with that extractor.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Use a custom RowExtractor for specialized value extraction
         * RowExtractor extractor = RowExtractor.forType(User.class);
         * BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(extractor);
         * }</pre>
         *
         * @param rowExtractor the custom extractor to get values from the {@code ResultSet} row
         * @return a new stateful {@code BiRowMapper}.
         * @throws IllegalArgumentException if {@code rowExtractor} is {@code null}
         */
        @SequentialOnly
        @Stateful
        static BiRowMapper<Map<String, Object>> toMap(final RowExtractor rowExtractor) throws IllegalArgumentException {
            N.checkArgNotNull(rowExtractor, cs.rowExtractor);

            final ExtractedMapRows mapper = new ExtractedMapRows(rowExtractor, (name, value) -> true, null, N::newHashMap);
            // Every map starts empty; preserve per-column mixed ownership when custom Types may supply borrowed handles.
            if (mapper.mixedValues) {
                return (MixedBiReader<Map<String, Object>>) mapper::read;
            }
            return mapper.ownedValues ? (OwnedRowMapper<Map<String, Object>>) mapper::read : mapper::apply;
        }

        private static String[] convertLabels(final String[] labels, final Function<? super String, String> converter) {
            final String[] keys = new String[labels.length];
            int index = 0;
            for (final String label : labels) {
                keys[index++] = converter.apply(label);
            }
            return keys;
        }

        /**
         * Creates a stateful {@code BiRowMapper} that converts a row to a custom {@code Map} using a
         * {@code RowExtractor} and applying a conversion to the column names for keys. This is the most
         * flexible toMap variant, combining custom value extraction, key name transformation, and custom map type.
         *
         * <p>
         * <b>Warning:</b> The returned mapper is stateful: it caches the converted key names and reuses an internal array.
         * Do not share it between threads or use it in parallel streams.
         * It can be reused with another {@code ResultSet} or label list (see the {@link Jdbc} class documentation).
         * A stateful {@code rowExtractor} (such as one from {@link RowExtractor#forType(Class)}) keeps its own reuse rules.
         * A failed name conversion is retried on the next call.
         * </p>
         *
         * <p>With an extractor from {@link RowExtractor#forType(Class)}, built-in column readers follow the JDBC handle
         * ownership rules of {@link #TO_MAP} for a map supplied empty (also when converted keys collide), while columns
         * read by custom {@link com.landawn.abacus.type.Type} implementations stay with those types. An extractor from
         * {@link RowExtractor#builder()} applies the same rules per getter, protecting handles lent by custom getters.
         * A map that already holds entries keeps them, and the values put into it, with its
         * supplier. Values supplied by any other extractor stay with that extractor.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Combine custom extractor, name conversion, and TreeMap
         * RowExtractor extractor = RowExtractor.forType(User.class);
         * BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(
         *     extractor,
         *     (Function<String, String>) Strings::toCamelCase,
         *     (size) -> new TreeMap<>()
         * );
         * }</pre>
         *
         * @param rowExtractor the custom extractor to get values from the row
         * @param columnNameConverter a function to transform column names into map keys; it is called with {@code null} for a
         *        column without a label, so it must accept {@code null}. Unlike {@link #to(Class, Predicate, Function, boolean)},
         *        a {@code null} return value does not exclude the column and is passed to the map as a {@code null} key (which
         *        will fail if {@code mapSupplier} produces a map that rejects {@code null} keys).
         * @param mapSupplier a function that provides a new map instance, given the column count
         * @return a new stateful {@code BiRowMapper}.
         * @throws IllegalArgumentException if {@code rowExtractor}, {@code columnNameConverter}, or {@code mapSupplier} is {@code null}
         */
        @SequentialOnly
        @Stateful
        static BiRowMapper<Map<String, Object>> toMap(final RowExtractor rowExtractor, final Function<? super String, String> columnNameConverter,
                final IntFunction<? extends Map<String, Object>> mapSupplier) throws IllegalArgumentException {
            N.checkArgNotNull(rowExtractor, cs.rowExtractor);
            N.checkArgNotNull(columnNameConverter, cs.columnNameConverter);
            N.checkArgNotNull(mapSupplier, cs.mapSupplier);

            return extractedMap(rowExtractor, null, columnNameConverter, mapSupplier);
        }

        // Only the converter variant caches keys. Filtering must still see the current labels
        // and values on every row, including a null label accepted by the caller.
        private static BiRowMapper<Map<String, Object>> extractedMap(final RowExtractor rowExtractor, final BiPredicate<String, Object> entryFilter,
                final Function<? super String, String> converter, final IntFunction<? extends Map<String, Object>> mapSupplier) {
            final ExtractedMapRows mapper = new ExtractedMapRows(rowExtractor, entryFilter, converter, mapSupplier);

            // Only values read by a built-in extractor take part in a collector's handle cleanup.
            if (mapper.mixedValues) {
                return (MixedSuppliedMapRowMapper) mapper::read;
            }
            return mapper.ownedValues ? mapper : mapper::apply;
        }

        /**
         * Creates a {@code BiRowMapper} that maps all columns of a row to an {@code Object[]}.
         * The specified {@code columnGetterForAll} is used to extract the value from each column.
         * Free returned JDBC arrays, LOBs and SQLXML after use and close returned result sets.
         * Only handles transferred to the mapper are released on failed reads, extraction or query close.
         * See {@link RowMapper#toArray(ColumnGetter)} for how a getter declares ownership.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiRowMapper<Object[]> arrayMapper = BiRowMapper.toArray(ColumnGetter.GET_OBJECT);
         * // When applied to a row: Object[] rowData = arrayMapper.apply(rs, columnLabels);
         * }</pre>
         *
         * @param columnGetterForAll the {@code ColumnGetter} used for every column
         * @return a {@code BiRowMapper} that produces an {@code Object[]}
         * @throws IllegalArgumentException if {@code columnGetterForAll} is {@code null}
         */
        @Beta
        static BiRowMapper<Object[]> toArray(final ColumnGetter<?> columnGetterForAll) throws IllegalArgumentException {
            N.checkArgNotNull(columnGetterForAll, cs.columnGetterForAll);

            // The array is created here, so with a built-in getter the query owns the whole row until delivery (like TO_ARRAY).
            return ownedBiRowIf(columnGetterForAll instanceof OwnedColumnGetter, (rs, columnLabels, collection) -> {
                N.checkArgNotNull(rs, cs.rs);
                N.checkArgNotNull(columnLabels, cs.columnLabels);

                final Object[] result = new Object[columnLabels.size()];
                RowMapper.readOwnedColumns(rs, null, columnGetterForAll, result, collection);
                return result;
            });
        }

        /**
         * Creates a {@code BiRowMapper} that maps all columns of a row to a {@code List<Object>}.
         * The specified {@code columnGetterForAll} is used to extract the value from each column.
         * Handle ownership follows {@link #toCollection(ColumnGetter, IntFunction)}. Whether a query also releases a completed
         * row it cannot deliver depends on the getter, as for {@link #toArray(ColumnGetter)}.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiRowMapper<List<Object>> listMapper = BiRowMapper.toList(ColumnGetter.GET_OBJECT);
         * // When applied to a row: List<Object> rowData = listMapper.apply(rs, columnLabels);
         * }</pre>
         *
         * @param columnGetterForAll the {@code ColumnGetter} used for every column
         * @return a {@code BiRowMapper} that produces a {@code List<Object>}
         * @throws IllegalArgumentException if {@code columnGetterForAll} is {@code null}
         */
        @Beta
        static BiRowMapper<List<Object>> toList(final ColumnGetter<?> columnGetterForAll) throws IllegalArgumentException {
            N.checkArgNotNull(columnGetterForAll, cs.columnGetterForAll);

            // Not toCollection(...): the list is created here, so with a built-in getter the query owns the whole row until
            // delivery (like TO_LIST).
            return ownedBiRowIf(columnGetterForAll instanceof OwnedColumnGetter, (rs, columnLabels, collection) -> {
                N.checkArgNotNull(rs, cs.rs);
                N.checkArgNotNull(columnLabels, cs.columnLabels);

                final int columnCount = columnLabels.size();
                final List<Object> result = new ArrayList<>(columnCount);
                RowMapper.addOwnedColumns(rs, null, columnGetterForAll, columnCount, result, collection);
                return result;
            });
        }

        /**
         * Creates a {@code BiRowMapper} that maps all columns of a row to a {@code Collection}.
         *
         * <p>Free returned JDBC arrays, LOBs and SQLXML after use and close returned result sets.
         * If a read fails, the mapper releases handles transferred to it (see {@link RowMapper#toArray(ColumnGetter)}).
         * It also frees an owned handle the collection declines to add (for example a set holding an equal but
         * distinct handle), unless the collection holds that same handle. With {@link BiResultExtractor#toList(BiRowMapper)}, this check includes all returned
         * rows. A supplied collection that is not empty keeps its values with its supplier.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Create a mapper that maps each row to an ArrayList
         * BiRowMapper<ArrayList<Object>> mapper = BiRowMapper.toCollection(
         *     ColumnGetter.GET_OBJECT,
         *     size -> new ArrayList<>(size)
         * );
         * }</pre>
         *
         * @param <C> collection type
         * @param columnGetterForAll the {@code ColumnGetter} used for every column
         * @param supplier takes the column count and returns a new mutable collection accepting the getter's values
         * @return a {@code BiRowMapper} that produces a {@code Collection}
         * @throws IllegalArgumentException if {@code columnGetterForAll} or {@code supplier} is {@code null}
         */
        @Beta
        static <C extends Collection<?>> BiRowMapper<C> toCollection(final ColumnGetter<?> columnGetterForAll, final IntFunction<? extends C> supplier)
                throws IllegalArgumentException {
            N.checkArgNotNull(columnGetterForAll, cs.columnGetterForAll);
            N.checkArgNotNull(supplier, cs.supplier);

            return (CollectingRowMapper<C>) (rs, columnLabels, collection) -> {
                N.checkArgNotNull(rs, cs.rs);
                N.checkArgNotNull(columnLabels, cs.columnLabels);

                final int columnCount = columnLabels.size();
                final C result = supplier.apply(columnCount);
                RowMapper.addOwnedColumns(rs, null, columnGetterForAll, columnCount, writableColumns(result), collection);
                return result;
            };
        }

        /**
         * Creates a stateful {@code BiRowMapper} that maps a row to a reusable {@code DisposableObjArray}.
         * This is an optimization to reduce garbage collection by reusing the same array for each row.
         *
         * <p>
         * <b>Warning:</b> The returned mapper is highly stateful. The returned {@code DisposableObjArray}
         * is a view of the current row. A failed label or column read clears the reusable buffer.
         * You must process or copy its contents before the next row is mapped. Do not share this mapper
         * between threads or use it in parallel streams. It can be reused with another {@code ResultSet}
         * (including a driver-reused {@code ResultSet} object): the internal array is resized whenever
         * {@code columnLabels.size()} changes.
         * </p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiRowMapper<DisposableObjArray> mapper = BiRowMapper.toDisposableObjArray();
         * // Process immediately: DisposableObjArray data = mapper.apply(rs, columnLabels);
         * // WARNING: Do not store 'data' reference, process it immediately
         * }</pre>
         *
         * @return a stateful {@code BiRowMapper} for high-performance, single-threaded row processing
         */
        @Beta
        @SequentialOnly
        @Stateful
        static BiRowMapper<DisposableObjArray> toDisposableObjArray() {
            return (SkippableBiRowMapper<DisposableObjArray>) new DisposableRows(null)::read;
        }

        /**
         * Creates a stateful {@code BiRowMapper} that maps a row to a reusable {@code DisposableObjArray},
         * using type information from an entity class to perform type conversions for each column.
         *
         * <p>
         * <b>Warning:</b> The returned mapper is highly stateful. The returned {@code DisposableObjArray}
         * is a view of the current row. A failed label or column read clears the reusable buffer.
         * You must process or copy its contents before the next row is mapped. Do not share this mapper
         * between threads or use it in parallel streams.
         * It can be reused with another {@code ResultSet} or label list (see the {@link Jdbc} class documentation).
         * </p>
         *
         * <p>Columns that cannot be matched to a property of {@code entityClass} are not skipped; they are
         * extracted with the default {@code Object} reader (via {@code JdbcUtil.getColumnValue}) and placed
         * into the output array at their original column index.</p>
         *
         * <p>{@code entityClass} is only checked for {@code null} here; its bean metadata is resolved when the
         * returned mapper is first applied, so a class that is not a bean class makes that first
         * {@code apply} call throw an {@link IllegalArgumentException}.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiRowMapper<DisposableObjArray> mapper = BiRowMapper.toDisposableObjArray(User.class);
         * // Type conversions based on User class properties
         * // WARNING: Process result immediately, do not store
         * }</pre>
         *
         * @param entityClass the class used to infer the data type for each column based on matching property names
         * @return a stateful {@code BiRowMapper} for high-performance, type-aware, single-threaded row processing
         * @throws IllegalArgumentException if {@code entityClass} is {@code null}
         */
        @Beta
        @SequentialOnly
        @Stateful
        static BiRowMapper<DisposableObjArray> toDisposableObjArray(final Class<?> entityClass) throws IllegalArgumentException {
            N.checkArgNotNull(entityClass, cs.entityClass);

            return (SkippableBiRowMapper<DisposableObjArray>) new DisposableRows(entityClass)::read;
        }

        /**
         * Creates a new {@code BiRowMapperBuilder} with a default column getter of {@link ColumnGetter#GET_OBJECT}.
         * This builder provides a fluent API for constructing complex {@code BiRowMapper} instances.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiRowMapper<User> mapper = BiRowMapper.builder()
         *     .getString("first_name")
         *     .getInt("user_age")
         *     .to(User.class);
         * }</pre>
         *
         * @return a new {@code BiRowMapperBuilder}
         */
        static BiRowMapperBuilder builder() {
            return builder(ColumnGetter.GET_OBJECT);
        }

        /**
         * Creates a new {@code BiRowMapperBuilder} with the specified default column getter. This default
         * will be used for any column whose type is not explicitly configured by name in the builder.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Default to String, but override "user_age" to be an Integer.
         * BiRowMapper<User> mapper = BiRowMapper.builder(ColumnGetter.GET_STRING)
         *     .getInt("user_age")
         *     .to(User.class);
         * }</pre>
         *
         * @param defaultColumnGetter the default {@code ColumnGetter} to use for unconfigured columns; must not be null
         * @return a new {@code BiRowMapperBuilder}
         * @throws IllegalArgumentException if {@code defaultColumnGetter} is {@code null}
         */
        static BiRowMapperBuilder builder(final ColumnGetter<?> defaultColumnGetter) throws IllegalArgumentException {
            return new BiRowMapperBuilder(defaultColumnGetter);
        }

        /**
         * A fluent builder for creating customized, stateful {@code BiRowMapper} instances.
         * This builder allows specifying different {@code ColumnGetter}s for specific column names
         * and provides a terminal method to create a mapper for a target class.
         *
         * <p>
         * <b>Warning:</b> All mappers created by this builder are stateful: do not share them between threads or use them in
         * parallel streams. They can be reused with another {@code ResultSet} or label list (see the {@link Jdbc} class
         * documentation).
         * </p>
         *
         * <p>Calling a terminal {@code to(...)} operation snapshots the configured getters. Later changes
         * to this builder affect only mappers built afterward.</p>
         *
         * <p>A mapper matches the configured names with the column labels on the first row of each result set with new labels:
         * exactly, or else ignoring case (see {@link #get(String, ColumnGetter)}). Its {@code apply} method throws an
         * {@link IllegalArgumentException} if a configured name matches no result column.</p>
         *
         * <p>A bean target matches each column label only to a property of the bean class itself (by property name or
         * declared column name). Unlike {@link BiRowMapper#to(Class)}, a dot-qualified label such as {@code "user.id"} is
         * not resolved to a nested property, so it counts as an unmatched column.</p>
         *
         * <p>The primitive getters ({@code getBoolean}, {@code getByte}, {@code getShort}, {@code getInt}, {@code getLong},
         * {@code getFloat}, {@code getDouble}) read through the matching {@code ResultSet.getXxx} method, so SQL {@code NULL}
         * becomes {@code false}/{@code 0} even for a wrapper-typed property. To keep {@code null}, leave the column
         * unconfigured in a builder from {@link BiRowMapper#builder()}, or use {@link #getObject(String, Class)} with the
         * wrapper class.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * BiRowMapper<User> userMapper = BiRowMapper.builder()
         * .getString("first_name")
         * .getInt("user_age")
         * .to(User.class);   // Assumes User has properties 'firstName' and 'userAge'
         * }</pre>
         *
         */
        @SequentialOnly
        class BiRowMapperBuilder {
            /**
             * The getter applied to columns for which no specific getter has been configured.
             */
            private final ColumnGetter<?> defaultColumnGetter;
            /**
             * Configured getters keyed by column name.
             */
            private final Map<String, ColumnGetter<?>> columnGetterMap;

            /**
             * Constructs a new {@code BiRowMapperBuilder} with a specified default column getter.
             * This getter will be applied to any column name for which a specific getter has not been configured.
             *
             * @param defaultColumnGetter the default {@code ColumnGetter} to use; must not be null
             * @throws IllegalArgumentException if {@code defaultColumnGetter} is {@code null}
             */
            BiRowMapperBuilder(final ColumnGetter<?> defaultColumnGetter) throws IllegalArgumentException {
                N.checkArgNotNull(defaultColumnGetter, cs.defaultColumnGetter);

                this.defaultColumnGetter = defaultColumnGetter;

                columnGetterMap = new LinkedHashMap<>(9);
            }

            /**
             * Configures the mapper to retrieve a {@code boolean} value from the specified column.
             *
             * @param columnName the name of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnName} is {@code null}
             */
            public BiRowMapperBuilder getBoolean(final String columnName) throws IllegalArgumentException {
                return get(columnName, ColumnGetter.GET_BOOLEAN);
            }

            /**
             * Configures the mapper to retrieve a {@code byte} value from the specified column.
             *
             * @param columnName the name of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnName} is {@code null}
             */
            public BiRowMapperBuilder getByte(final String columnName) throws IllegalArgumentException {
                return get(columnName, ColumnGetter.GET_BYTE);
            }

            /**
             * Configures the mapper to retrieve a {@code short} value from the specified column.
             *
             * @param columnName the name of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnName} is {@code null}
             */
            public BiRowMapperBuilder getShort(final String columnName) throws IllegalArgumentException {
                return get(columnName, ColumnGetter.GET_SHORT);
            }

            /**
             * Configures the mapper to retrieve an {@code int} value from the specified column.
             *
             * @param columnName the name of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnName} is {@code null}
             */
            public BiRowMapperBuilder getInt(final String columnName) throws IllegalArgumentException {
                return get(columnName, ColumnGetter.GET_INT);
            }

            /**
             * Configures the mapper to retrieve a {@code long} value from the specified column.
             *
             * @param columnName the name of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnName} is {@code null}
             */
            public BiRowMapperBuilder getLong(final String columnName) throws IllegalArgumentException {
                return get(columnName, ColumnGetter.GET_LONG);
            }

            /**
             * Configures the mapper to retrieve a {@code float} value from the specified column.
             *
             * @param columnName the name of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnName} is {@code null}
             */
            public BiRowMapperBuilder getFloat(final String columnName) throws IllegalArgumentException {
                return get(columnName, ColumnGetter.GET_FLOAT);
            }

            /**
             * Configures the mapper to retrieve a {@code double} value from the specified column.
             *
             * @param columnName the name of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnName} is {@code null}
             */
            public BiRowMapperBuilder getDouble(final String columnName) throws IllegalArgumentException {
                return get(columnName, ColumnGetter.GET_DOUBLE);
            }

            /**
             * Configures the mapper to retrieve a {@code BigDecimal} value from the specified column.
             *
             * @param columnName the name of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnName} is {@code null}
             */
            public BiRowMapperBuilder getBigDecimal(final String columnName) throws IllegalArgumentException {
                return get(columnName, ColumnGetter.GET_BIG_DECIMAL);
            }

            /**
             * Configures the mapper to retrieve a {@code String} value from the specified column.
             *
             * @param columnName the name of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnName} is {@code null}
             */
            public BiRowMapperBuilder getString(final String columnName) throws IllegalArgumentException {
                return get(columnName, ColumnGetter.GET_STRING);
            }

            /**
             * Configures the mapper to retrieve a {@code java.sql.Date} value from the specified column.
             *
             * @param columnName the name of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnName} is {@code null}
             */
            public BiRowMapperBuilder getDate(final String columnName) throws IllegalArgumentException {
                return get(columnName, ColumnGetter.GET_DATE);
            }

            /**
             * Configures the mapper to retrieve a {@code java.sql.Time} value from the specified column.
             *
             * @param columnName the name of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnName} is {@code null}
             */
            public BiRowMapperBuilder getTime(final String columnName) throws IllegalArgumentException {
                return get(columnName, ColumnGetter.GET_TIME);
            }

            /**
             * Configures the mapper to retrieve a {@code java.sql.Timestamp} value from the specified column.
             *
             * @param columnName the name of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnName} is {@code null}
             */
            public BiRowMapperBuilder getTimestamp(final String columnName) throws IllegalArgumentException {
                return get(columnName, ColumnGetter.GET_TIMESTAMP);
            }

            /**
             * Configures the mapper to retrieve an {@code Object} value from the specified column name.
             *
             * <p>
             * This is a deprecated alias for {@code get(columnName, ColumnGetter.GET_OBJECT)}.
             * </p>
             *
             * @param columnName the name of the column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnName} is {@code null}
             * @deprecated A builder created by {@link BiRowMapper#builder()} already uses {@link ColumnGetter#GET_OBJECT}
             *             for any column without a specific getter. To override a different default getter (see
             *             {@link BiRowMapper#builder(ColumnGetter)}), use {@code get(columnName, ColumnGetter.GET_OBJECT)}.
             */
            @Deprecated
            public BiRowMapperBuilder getObject(final String columnName) throws IllegalArgumentException {
                return get(columnName, ColumnGetter.GET_OBJECT);
            }

            /**
             * Configures the mapper to retrieve an object of a specific type from the specified column.
             * A suitable {@code ColumnGetter} for the given type will be resolved via {@link ColumnGetter#forType(Class)}.
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * BiRowMapper<User> mapper = BiRowMapper.builder()
             *     .getObject("created_date", LocalDate.class)
             *     .getObject("balance", BigDecimal.class)
             *     .to(User.class);
             * }</pre>
             *
             * @param columnName the name of the column
             * @param type the target class type to convert the column value to
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnName} is {@code null}, or {@code type} is {@code null}
             */
            public BiRowMapperBuilder getObject(final String columnName, final Class<?> type) throws IllegalArgumentException {
                N.checkArgNotNull(columnName, cs.columnName);
                N.checkArgNotNull(type, cs.type);

                return get(columnName, ColumnGetter.forType(type));
            }

            /**
             * Configures the mapper to use a custom {@code ColumnGetter} for the specified column name.
             *
             * <p>A result column label uses the getter configured for exactly that label. A label matching no configured
             * name exactly uses the getter of a name equal to it ignoring case, as {@link String#equalsIgnoreCase(String)}
             * compares (independently of the default locale); among several such names (such as
             * {@code "id"} and {@code "ID"}), the one configured last applies. Configuring the same name again replaces its
             * getter and counts as configuring it last. Names differing only in case thus each keep their getter, for
             * result sets whose labels differ only in case. The {@code getXxx(String)} methods of this builder delegate
             * here.</p>
             *
             * @param columnName the name of the column
             * @param columnGetter the custom {@code ColumnGetter} to use for this column
             * @return this builder instance for method chaining
             * @throws IllegalArgumentException if {@code columnName} is {@code null} or {@code columnGetter} is {@code null}
             */
            public BiRowMapperBuilder get(final String columnName, final ColumnGetter<?> columnGetter) throws IllegalArgumentException {
                N.checkArgNotNull(columnName, cs.columnName);
                N.checkArgNotNull(columnGetter, cs.columnGetter);

                // The map is in insertion order and initColumnGetter lets the last of the names equal ignoring case win.
                // Removing first moves a re-configured name to the end.
                columnGetterMap.remove(columnName);
                columnGetterMap.put(columnName, columnGetter);

                return this;
            }

            /**
             * Resolves the {@code ColumnGetter} to use for each column of the {@code ResultSet}, based on the
             * configured column getters and this builder's default getter. A configured column name is matched
             * against the result column labels case-insensitively when no exact-case match is found; columns
             * without a configured getter use the default getter.
             *
             * @param columnLabels the column label snapshot of the {@code ResultSet}
             * @param configuredColumnGetters the snapshot of column getters configured on this builder, keyed by column name
             * @param defaultColumnGetter the getter to use when no configured name matches
             * @return an array with one resolved {@code ColumnGetter} per result column
             * @throws IllegalArgumentException if a configured column name is not found among the result column labels
             */
            private static ColumnGetter<?>[] initColumnGetter(final String[] columnLabels, final Map<String, ColumnGetter<?>> configuredColumnGetters,
                    final ColumnGetter<?> defaultColumnGetter) throws IllegalArgumentException {
                final int rsColumnCount = columnLabels.length;
                final ColumnGetter<?>[] rsColumnGetters = new ColumnGetter<?>[rsColumnCount];

                if (configuredColumnGetters.isEmpty()) {
                    N.fill(rsColumnGetters, defaultColumnGetter);
                    return rsColumnGetters;
                }

                // A single override needs neither a case-insensitive lookup tree nor a set of unmatched names.
                if (configuredColumnGetters.size() == 1) {
                    final Map.Entry<String, ColumnGetter<?>> entry = configuredColumnGetters.entrySet().iterator().next();
                    boolean matched = false;
                    int i = 0;
                    for (final String label : columnLabels) {
                        final boolean matches = entry.getKey().equalsIgnoreCase(label);
                        matched |= matches;
                        rsColumnGetters[i++] = matches ? entry.getValue() : defaultColumnGetter;
                    }

                    if (!matched) {
                        throw new IllegalArgumentException("ColumnGetters for " + configuredColumnGetters.keySet() + " are not found in ResultSet columns: "
                                + Arrays.toString(columnLabels));
                    }

                    return rsColumnGetters;
                }

                // Drivers may report labels in a different case than the builder was configured with, so fall back from an
                // exact match to one ignoring case. Copying in configuration order lets the last of several equal names win.
                // CASE_INSENSITIVE_ORDER compares like String.equalsIgnoreCase. Lower-casing the names instead would tell some
                // of them apart: a Greek capital sigma lower-cases differently at the end of a word.
                final Map<String, ColumnGetter<?>> caseInsensitiveColumnGetterMap = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                caseInsensitiveColumnGetterMap.putAll(configuredColumnGetters);

                // Remove matched names from the few configured ones, rather than collect the labels of every column.
                final Set<String> unmatchedConfiguredNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
                unmatchedConfiguredNames.addAll(configuredColumnGetters.keySet());
                int index = 0;
                for (final String columnLabel : columnLabels) {
                    if (columnLabel == null) {
                        rsColumnGetters[index++] = defaultColumnGetter;
                        continue;
                    }

                    ColumnGetter<?> columnGetter = configuredColumnGetters.get(columnLabel);

                    if (columnGetter == null) {
                        columnGetter = caseInsensitiveColumnGetterMap.get(columnLabel);
                    }

                    rsColumnGetters[index++] = columnGetter == null ? defaultColumnGetter : columnGetter;

                    if (columnGetter != null && !unmatchedConfiguredNames.isEmpty()) {
                        unmatchedConfiguredNames.remove(columnLabel);
                    }
                }

                if (!unmatchedConfiguredNames.isEmpty()) {
                    // In configuration order, every spelling of a name no label equals ignoring case.
                    final List<String> unmatchedColumnNames = new ArrayList<>();

                    for (final String configuredColumnName : configuredColumnGetters.keySet()) {
                        if (unmatchedConfiguredNames.contains(configuredColumnName)) {
                            unmatchedColumnNames.add(configuredColumnName);
                        }
                    }

                    throw new IllegalArgumentException(
                            "ColumnGetters for " + unmatchedColumnNames + " are not found in ResultSet columns: " + Arrays.toString(columnLabels));
                }

                return rsColumnGetters;
            }

            /**
             * Builds and returns a stateful {@code BiRowMapper} that maps each row to an instance of the specified {@code targetClass}.
             * It uses the configured column getters for specific columns and the default getter for others.
             *
             * <p>
             * <b>Warning:</b> The returned mapper is stateful: do not share it between threads or use it in parallel streams.
             * It can be reused with another {@code ResultSet} or label list (see the {@link Jdbc} class documentation).
             * </p>
             *
             * <p>The configured getters are snapshotted when this method is called. A column whose resolved getter is
             * {@link ColumnGetter#GET_OBJECT} (the default of {@link BiRowMapper#builder()}, or configured explicitly) is
             * instead read with the getter for the array component type (reference-array targets), the matched
             * property's type (bean targets) or {@code targetClass} (single-column scalar targets); any other getter is
             * used as is. In particular, for a scalar {@code Object.class} target or an {@code Object}-typed bean property,
             * {@link ColumnGetter#forType(Type)} resolves to {@link ColumnGetter#GET_OBJECT}
             * ({@link JdbcUtil#getColumnValue(ResultSet, int)}), which materializes {@code Blob}/{@code Clob} values and
             * normalizes database-specific temporals, unlike {@link BiRowMapper#to(Class)} which returns the raw
             * {@code ResultSet.getObject} value. For a scalar
             * target a custom getter must supply the requested type (boxed for a primitive target).
             * {@code List} and {@code Map} targets use the resolved getters unchanged. For a reference-array
             * target, a getter used as is must return instances of the component type: {@code getInt("id")} with
             * {@code String[].class}, for example, makes {@code apply} throw {@link ArrayStoreException}.</p>
             *
             * <p>With the default getter and no column overrides, scalar, reference-array, list and map
             * rows follow the handle ownership rules of {@link BiRowMapper#to(Class)}. With mixed getters, only
             * handles from getters transferring ownership are released on failure. Maps release a displaced
             * handle unless the row retains it. List extraction checks all returned rows for that handle and
             * releases undelivered rows on extraction failure. Free returned JDBC arrays, LOBs and SQLXML after
             * use and close returned result sets.</p>
             *
             * <p>Note: when {@code targetClass} is a bean class, the returned mapper's {@code apply} method throws
             * an {@link IllegalArgumentException} whenever initialization finds a result column that cannot be mapped to
             * any property; use {@link #to(Class, boolean)} with {@code true} to ignore unmatched columns.</p>
             *
             * @param <T> target type
             * @param targetClass the class to map rows to
             * @return a new stateful {@code BiRowMapper<T>}
             * @throws IllegalArgumentException if {@code targetClass} is {@code null} or a bean target has conflicting or invalid property metadata
             */
            @SequentialOnly
            @Stateful
            public <T> BiRowMapper<T> to(final Class<? extends T> targetClass) throws IllegalArgumentException {
                return to(targetClass, false);
            }

            /**
             * Builds and returns a stateful {@code BiRowMapper} that maps each row to an instance of the specified {@code targetClass},
             * with an option to ignore columns that don't match any property.
             *
             * <p>
             * <b>Warning:</b> The returned mapper is stateful: do not share it between threads or use it in parallel streams.
             * It can be reused with another {@code ResultSet} or label list (see the {@link Jdbc} class documentation).
             * </p>
             *
             * <p>Getters are resolved as in {@link #to(Class)}. A custom getter for a scalar must return a value
             * compatible with the target type, boxed for a primitive target.</p>
             *
             * <p>Note: when {@code targetClass} is a bean class and {@code ignoreUnmatchedColumns} is
             * {@code false}, the returned mapper's {@code apply} method throws an {@link IllegalArgumentException}
             * whenever initialization finds a result column that cannot be mapped to any property.</p>
             *
             * @param <T> target type
             * @param targetClass the class to map rows to
             * @param ignoreUnmatchedColumns if {@code true}, columns without a corresponding property are silently skipped;
             * if {@code false}, an {@code IllegalArgumentException} is thrown for any unmatched column (for bean target classes)
             * @return a new stateful {@code BiRowMapper<T>}
             * @throws IllegalArgumentException if {@code targetClass} is {@code null} or a bean target has conflicting or invalid property metadata
             */
            @SequentialOnly
            @Stateful
            public <T> BiRowMapper<T> to(final Class<? extends T> targetClass, final boolean ignoreUnmatchedColumns) throws IllegalArgumentException {
                N.checkArgNotNull(targetClass, cs.targetClass);

                // Capture the snapshot alone. An instance method call from a mapper would also retain this mutable builder and later registrations.
                final ColumnGetter<?> defaultGetter = defaultColumnGetter;
                final Map<String, ColumnGetter<?>> configuredColumnGetters = columnGetterMap.isEmpty() ? Map.of() : new LinkedHashMap<>(columnGetterMap);
                final boolean defaultGetters = defaultGetter == ColumnGetter.GET_OBJECT && configuredColumnGetters.isEmpty();
                if (defaultGetters && (Object[].class.isAssignableFrom(targetClass) || List.class.isAssignableFrom(targetClass)
                        || Map.class.isAssignableFrom(targetClass))) {
                    // No getter plan is needed. Reuse the typed mapper's partial-row and duplicate-key cleanup.
                    return BiRowMapper.to(targetClass, ignoreUnmatchedColumns);
                }

                if (Object[].class.isAssignableFrom(targetClass)) {
                    final ColumnGetter<?> componentGetter = ColumnGetter.forType(targetClass.getComponentType());

                    return builderBiRow(defaultGetter, configuredColumnGetters, new OwnedRowMapper<>() {
                        private final ResultSetLayout layout = new ResultSetLayout();
                        private ColumnGetter<?>[] rsColumnGetters = null;

                        /**
                         * {@inheritDoc}
                         *
                         * @throws IllegalArgumentException if a configured column name is absent from {@code columnLabelList}.
                         * @throws SQLException if reading result-set metadata or a requested column value fails.
                         */
                        @Override
                        public T read(final ResultSet rs, final List<String> columnLabelList, final JdbcUtil.ResultCleanup collection)
                                throws IllegalArgumentException, SQLException {
                            N.checkArgNotNull(rs, cs.rs);
                            N.checkArgNotNull(columnLabelList, cs.columnLabelList);

                            if (!layout.isBoundTo(rs, columnLabelList) && !layout.bindIfSameLayout(rs, columnLabelList)) {
                                final String[] snapshot = columnLabelList.toArray(N.EMPTY_STRING_ARRAY);
                                final ColumnGetter<?>[] columnGetters = initColumnGetter(snapshot, configuredColumnGetters, defaultGetter);

                                for (int i = 0; i < columnGetters.length; i++) {
                                    if (columnGetters[i] == ColumnGetter.GET_OBJECT) {
                                        columnGetters[i] = componentGetter;
                                    }
                                }

                                rsColumnGetters = columnGetters;
                                layout.bind(rs, columnLabelList, snapshot);
                            }

                            final ColumnGetter<?>[] getters = rsColumnGetters;
                            final Object[] a = Array.newInstance(targetClass.getComponentType(), getters.length);
                            RowMapper.readOwnedColumns(rs, getters, null, a, collection);
                            return targetClass.cast(a);
                        }
                    }, false);
                } else if (List.class.isAssignableFrom(targetClass)) {
                    return builderBiRow(defaultGetter, configuredColumnGetters, new OwnedRowMapper<>() {
                        private final ResultSetLayout layout = new ResultSetLayout();
                        private ColumnGetter<?>[] rsColumnGetters = null;

                        /**
                         * {@inheritDoc}
                         *
                         * @throws IllegalArgumentException if a configured column name is absent from {@code columnLabelList}, or the target collection
                         *         has no supported construction path.
                         * @throws RuntimeException if constructing the target collection fails.
                         * @throws SQLException if reading result-set metadata or a requested column value fails.
                         */
                        @Override
                        public T read(final ResultSet rs, final List<String> columnLabelList, final JdbcUtil.ResultCleanup collection)
                                throws IllegalArgumentException, RuntimeException, SQLException {
                            N.checkArgNotNull(rs, cs.rs);
                            N.checkArgNotNull(columnLabelList, cs.columnLabelList);

                            if (!layout.isBoundTo(rs, columnLabelList) && !layout.bindIfSameLayout(rs, columnLabelList)) {
                                final String[] snapshot = columnLabelList.toArray(N.EMPTY_STRING_ARRAY);
                                rsColumnGetters = initColumnGetter(snapshot, configuredColumnGetters, defaultGetter);
                                layout.bind(rs, columnLabelList, snapshot);
                            }

                            final ColumnGetter<?>[] getters = rsColumnGetters;
                            return readListRow(rs, targetClass, getters.length, null, getters, collection);
                        }
                    }, false);
                } else if (Map.class.isAssignableFrom(targetClass)) {
                    return builderBiRow(defaultGetter, configuredColumnGetters, new OwnedRowMapper<>() {
                        private final ResultSetLayout layout = new ResultSetLayout();
                        private ColumnGetter<?>[] rsColumnGetters = null;

                        /**
                         * {@inheritDoc}
                         *
                         * @throws IllegalArgumentException if a configured column name is absent from {@code columnLabelList}, or the target map has no
                         *         supported construction path.
                         * @throws RuntimeException if constructing the target map fails.
                         * @throws SQLException if reading result-set metadata or a requested column value fails.
                         */
                        @Override
                        public T read(final ResultSet rs, final List<String> columnLabelList, final JdbcUtil.ResultCleanup collection)
                                throws IllegalArgumentException, RuntimeException, SQLException {
                            N.checkArgNotNull(rs, cs.rs);
                            N.checkArgNotNull(columnLabelList, cs.columnLabelList);

                            if (!layout.isBoundTo(rs, columnLabelList) && !layout.bindIfSameLayout(rs, columnLabelList)) {
                                final String[] snapshot = columnLabelList.toArray(N.EMPTY_STRING_ARRAY);
                                rsColumnGetters = initColumnGetter(snapshot, configuredColumnGetters, defaultGetter);
                                layout.bind(rs, columnLabelList, snapshot);
                            }

                            final String[] columnLabels = layout.columnLabels;
                            return readMapRow(rs, targetClass, columnLabels, null, rsColumnGetters, columnLabels.length, collection);
                        }
                    }, false);
                } else if (Beans.isBeanClass(targetClass)) { // isBeanClass already covers records
                    return new BeanBiRowMapper<>() {
                        private final ResultSetLayout layout = new ResultSetLayout();
                        private final BeanInfo entityInfo = ParserUtil.getBeanInfo(targetClass);

                        private ColumnGetter<?>[] rsColumnGetters = null;
                        private PropInfo[] propInfos;
                        private WeakIdentityConcurrentMap<Boolean> delivered; // null until a layout can read a handle

                        /**
                         * {@inheritDoc}
                         *
                         * @throws IllegalArgumentException if a configured column name is absent, or a result column has no bean property and unmatched
                         *         columns are not ignored.
                         * @throws SQLException if reading result-set metadata or a requested column value fails.
                         */
                        @Override
                        public T apply(final ResultSet rs, final List<String> columnLabelList) throws IllegalArgumentException, SQLException {
                            N.checkArgNotNull(rs, cs.rs);
                            N.checkArgNotNull(columnLabelList, cs.columnLabelList);

                            if (!layout.isBoundTo(rs, columnLabelList) && !layout.bindIfSameLayout(rs, columnLabelList)) {
                                final String[] snapshot = columnLabelList.toArray(N.EMPTY_STRING_ARRAY);
                                final ColumnGetter<?>[] columnGetters = initColumnGetter(snapshot, configuredColumnGetters, defaultGetter);

                                final PropInfo[] localPropInfos = new PropInfo[snapshot.length];
                                final Map<String, String> columnToPropNameMap = JdbcUtil.getColumnToPropNameMap(targetClass);

                                // Only direct properties are supported by this builder. A null property marks a skipped
                                // column, so the mapper need not retain a second array of the labels already in layout.
                                int index = 0;
                                for (final String label : snapshot) {
                                    final PropInfo property = directProperty(entityInfo, columnToPropNameMap, label);
                                    if (property == null) {
                                        if (!ignoreUnmatchedColumns) {
                                            throw new IllegalArgumentException(
                                                    "No property in class: " + ClassUtil.getCanonicalClassName(targetClass) + " mapping to column: " + label);
                                        }
                                    } else if (columnGetters[index] == ColumnGetter.GET_OBJECT) {
                                        final ColumnGetter<?> getter = ColumnGetter.forType(property.dbType);
                                        // A resolved default JDBC getter still owns its locator. An explicit Type can lend one.
                                        columnGetters[index] = BatchProjection.ownsHandles(property) ? ColumnGetter.owned(getter) : getter;
                                    }
                                    localPropInfos[index++] = property;
                                }

                                if (BatchProjection.readsHandles(localPropInfos)) {
                                    skipDisplacedHandles(entityInfo, localPropInfos, null);
                                    if (delivered == null) {
                                        delivered = new WeakIdentityConcurrentMap<>();
                                    }
                                }
                                propInfos = localPropInfos;
                                rsColumnGetters = columnGetters;
                                layout.bind(rs, columnLabelList, snapshot);
                            }

                            final PropInfo[] properties = propInfos;
                            final ColumnGetter<?>[] getters = rsColumnGetters;
                            final BatchProjection.Row id = BatchProjection.beginRow(entityInfo, properties, null, rs, delivered);
                            final Object result = entityInfo.createBeanResult();
                            try {
                                for (int i = 0; i < properties.length; i++) {
                                    if (properties[i] != null) {
                                        final Object value = getters[i].get(rs, i + 1);
                                        setBeanProperty(result, properties[i], i, value, getters[i], id);
                                    }
                                }

                                final T row = entityInfo.finishBeanResult(result);
                                if (id != null) {
                                    id.finish(row);
                                }
                                return row;
                            } catch (final Throwable failure) { // NOSONAR - record partial-row handles before unwinding
                                if (id != null) {
                                    id.abort(failure);
                                }
                                throw failure;
                            }
                        }
                    };
                } else {
                    final OwnedRowMapper<T> scalar = new OwnedRowMapper<>() {
                        private final ResultSetLayout layout = new ResultSetLayout();
                        private ColumnGetter<?>[] rsColumnGetters = null;

                        /**
                         * {@inheritDoc}
                         *
                         * @throws IllegalArgumentException if {@code columnLabelList} does not contain exactly one column, or a configured column name is
                         *         absent.
                         * @throws SQLException if reading result-set metadata or a requested column value fails.
                         */
                        @Override
                        public T read(final ResultSet rs, final List<String> columnLabelList, final JdbcUtil.ResultCleanup collection)
                                throws IllegalArgumentException, SQLException {
                            N.checkArgNotNull(rs, cs.rs);
                            N.checkArgNotNull(columnLabelList, cs.columnLabelList);

                            if (!layout.isBoundTo(rs, columnLabelList) && !layout.bindIfSameLayout(rs, columnLabelList)) {
                                final String[] snapshot = columnLabelList.toArray(N.EMPTY_STRING_ARRAY);
                                // Both reuse paths check the width. Validate every new layout before resolving the scalar getter.
                                if (snapshot.length != 1) {
                                    throw new IllegalArgumentException("It's not supported to retrieve value from multiple columns: "
                                            + Arrays.toString(snapshot) + " for type: " + targetClass);
                                }

                                final ColumnGetter<?>[] columnGetters = initColumnGetter(snapshot, configuredColumnGetters, defaultGetter);

                                if (columnGetters[0] == ColumnGetter.GET_OBJECT) {
                                    // ColumnGetter.forType(Class) already resolves predefined getters and caches an OwnedColumnGetter.
                                    columnGetters[0] = ColumnGetter.forType(targetClass);
                                }

                                rsColumnGetters = columnGetters;
                                layout.bind(rs, columnLabelList, snapshot);
                            }

                            // A scalar getter supplies T directly. Class.cast would reject boxed values for primitive targets.
                            final ColumnGetter<?> getter = rsColumnGetters[0];
                            @SuppressWarnings("unchecked")
                            final T value = (T) getter.get(rs, 1);
                            if (collection != null) {
                                protectBorrowed(collection, getter, value);
                            }
                            return value;
                        }
                    };
                    // The builder materializes LOBs for Object.class, so keep its scalar getter. A scalar is always one
                    // value, whether its actual getter owns the handle or lends it to the caller.
                    return builderBiRow(defaultGetter, configuredColumnGetters, scalar, true);
                }
            }
        }
    }

    /**
     * A functional interface for consuming a single row of a {@code ResultSet} without returning a value.
     * This is typically used for side effects, such as printing rows or adding them to a collection.
     *
     * <p><b>Note:</b> If you need to access column labels or count within the consumer, consider using
     * {@link BiRowConsumer} for better performance when processing multiple rows, as it avoids
     * repeatedly fetching metadata.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Example: Printing each row's data
     * RowConsumer printer = rs -> {
     *     System.out.println("ID: " + rs.getInt("id") + ", Name: " + rs.getString("name"));
     * };
     * // preparedQuery.forEach(printer);
     * }</pre>
     *
     */
    @FunctionalInterface
    public interface RowConsumer extends Throwables.Consumer<ResultSet, SQLException> {

        /**
         * A {@code RowConsumer} that performs no operation.
         */
        RowConsumer DO_NOTHING = rs -> {
        };

        /**
         * Performs this operation on the given {@code ResultSet}.
         *
         * @param rs the {@code ResultSet} positioned at the current row to be consumed.
         * @throws SQLException if reading a column value of the current row, or the result set metadata needed to locate it, fails.
         */
        @Override
        void accept(ResultSet rs) throws SQLException;

        /**
         * Returns a composed {@code RowConsumer} that performs, in sequence, this
         * operation followed by the {@code after} operation.
         *
         * @param after the operation to perform after this operation.
         * @return a composed {@code RowConsumer} that performs in sequence this operation followed by the {@code after} operation.
         * @throws IllegalArgumentException if {@code after} is {@code null}.
         */
        default RowConsumer andThen(final Throwables.Consumer<? super ResultSet, SQLException> after) throws IllegalArgumentException {
            N.checkArgNotNull(after, cs.after);

            return rs -> {
                accept(rs);
                after.accept(rs);
            };
        }

        /**
         * Converts this {@code RowConsumer} to a {@link BiRowConsumer}, which also accepts a list of column labels.
         * The resulting {@code BiRowConsumer} will ignore the column labels parameter.
         *
         * @return a {@code BiRowConsumer} that delegates to this consumer.
         */
        default BiRowConsumer toBiRowConsumer() {
            return (rs, columnLabels) -> accept(rs);
        }

        /**
         * Creates a stateful {@code RowConsumer} that iterates over all columns in each row and applies the specified action.
         *
         * <p><b>Warning:</b> The returned {@code RowConsumer} is stateful. It reads the column count once per
         * {@code ResultSet} and reuses that count for the remaining rows of that result set, so it must not be shared
         * between threads or used in parallel streams. It can be reused with another {@code ResultSet}.
         * A {@code ResultSet} object that a driver reuses across executions of one {@code Statement} (as sqlite-jdbc does) counts as the
         * same result set; create a new instance per query there (see the {@link Jdbc} class documentation).</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // A consumer that prints the value of each column in a row.
         * RowConsumer consumer = RowConsumer.forEachColumn((rs, columnIndex) -> {
         *     System.out.println("Column " + columnIndex + ": " + rs.getObject(columnIndex));
         * });
         * preparedQuery.forEach(consumer);
         * }</pre>
         *
         * @param consumerForAll the action to be performed for each column. The first parameter is the
         * {@code ResultSet}, and the second is the 1-based column index.
         * @return a new stateful {@code RowConsumer}.
         * @throws IllegalArgumentException if {@code consumerForAll} is {@code null}
         */
        @Beta
        @SequentialOnly
        @Stateful
        static RowConsumer forEachColumn(final Throwables.ObjIntConsumer<? super ResultSet, SQLException> consumerForAll) throws IllegalArgumentException {
            N.checkArgNotNull(consumerForAll, cs.consumerForAll);

            return new RowConsumer() {
                private final ResultSetLayout layout = new ResultSetLayout();

                @Override
                public void accept(final ResultSet rs) throws SQLException {
                    final int count = layout.columnCount(rs);
                    for (int i = 0; i < count; i++) {
                        consumerForAll.accept(rs, i + 1);
                    }
                }
            };
        }

        /**
         * Creates a stateful {@code RowConsumer} that converts each row into a reusable {@code DisposableObjArray}
         * and passes it to the specified consumer. This is an efficient way to process rows without creating
         * a new array for each row.
         *
         * <p><b>Warning:</b> The returned {@code RowConsumer} is stateful and reuses an internal buffer.
         * The provided {@code DisposableObjArray} is only valid within the scope of the consumer's lambda.
         * The buffer's references are cleared after each row is processed, including when reading a column or invoking the consumer fails.
         * Within the callback, copy any values that must be retained after it returns; do not store the reusable view.
         * This consumer must not be shared between threads or used in parallel streams.
         * It can be reused with another {@code ResultSet}; the buffer is re-created when the column count changes.
         * A {@code ResultSet} object that a driver reuses across executions of one {@code Statement} (as sqlite-jdbc does) counts as the
         * same result set; create a new instance per query there (see the {@link Jdbc} class documentation).</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Efficiently process each row without allocating a new array per row.
         * RowConsumer consumer = RowConsumer.forDisposableObjArray(rowValues -> {
         *     // 'rowValues' is a reusable view of the current row's column values; do not store a reference to it.
         *     System.out.println(rowValues);
         * });
         * preparedQuery.forEach(consumer);
         * }</pre>
         *
         * @param consumer the consumer to process the {@code DisposableObjArray} for each row.
         * @return a new stateful {@code RowConsumer}.
         * @throws IllegalArgumentException if {@code consumer} is {@code null}
         */
        @Beta
        @SequentialOnly
        @Stateful
        static RowConsumer forDisposableObjArray(final Consumer<? super DisposableObjArray> consumer) throws IllegalArgumentException {
            N.checkArgNotNull(consumer, cs.consumer);

            return new DisposableRows(null).forEach(consumer);
        }

        /**
         * Creates a stateful {@code RowConsumer} that converts each row into a reusable {@code DisposableObjArray}
         * using type information from a specified entity class, then passes it to the consumer. This allows for
         * more precise type mapping from SQL types to Java types based on the entity's field definitions.
         *
         * <p><b>Warning:</b> The returned {@code RowConsumer} is stateful and reuses an internal buffer.
         * The provided {@code DisposableObjArray} is only valid within the scope of the consumer's lambda.
         * The buffer's references are cleared after each row is processed, including when reading a column or invoking the consumer fails.
         * Within the callback, copy any values that must be retained after it returns; do not store the reusable view.
         * This consumer must not be shared between threads or used in parallel streams.
         * It can be reused with another {@code ResultSet}: the column labels are compared once per {@code ResultSet},
         * and the cached metadata is rebuilt when they differ.
         * A {@code ResultSet} object that a driver reuses across executions of one {@code Statement} (as sqlite-jdbc does) counts as the
         * same result set; create a new instance per query there (see the {@link Jdbc} class documentation).</p>
         *
         * <p>Columns whose label does not match any property of {@code entityClass} are not skipped; they are read
         * with {@link JdbcUtil#getColumnValue(ResultSet, int)} instead of a property type.</p>
         *
         * <p>{@code entityClass} is only checked for {@code null} here; its bean metadata is resolved when the
         * returned consumer processes its first row, so a class that is not a bean class makes that first
         * {@code accept} call throw an {@link IllegalArgumentException}.</p>
         *
         * @param entityClass the class used to infer column types for fetching values from the {@code ResultSet}.
         * @param consumer the consumer to process the typed {@code DisposableObjArray} for each row.
         * @return a new stateful {@code RowConsumer}.
         * @throws IllegalArgumentException if {@code entityClass} or {@code consumer} is {@code null}
         */
        @Beta
        @SequentialOnly
        @Stateful
        static RowConsumer forDisposableObjArray(final Class<?> entityClass, final Consumer<? super DisposableObjArray> consumer)
                throws IllegalArgumentException {
            N.checkArgNotNull(entityClass, cs.entityClass);
            N.checkArgNotNull(consumer, cs.consumer);

            return new DisposableRows(entityClass).forEach(consumer);
        }
    }

    /**
     * A functional interface for consuming a single row of a {@code ResultSet} along with its column labels.
     * This is more efficient than {@link RowConsumer} when column metadata (like names or count) is needed
     * for processing multiple rows, as the metadata is fetched only once.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Example: Processing each row with column names
     * BiRowConsumer consumer = (rs, columnLabels) -> {
     *     System.out.print("Row: ");
     *     for (int i = 0; i < columnLabels.size(); i++) {
     *         System.out.print(columnLabels.get(i) + "=" + rs.getObject(i + 1) + " ");
     *     }
     *     System.out.println();
     * };
     * // preparedQuery.forEach(consumer);
     * }</pre>
     *
     */
    @FunctionalInterface
    public interface BiRowConsumer extends Throwables.BiConsumer<ResultSet, List<String>, SQLException> {

        /**
         * A {@code BiRowConsumer} that performs no operation.
         */
        BiRowConsumer DO_NOTHING = (rs, cls) -> {
        };

        /**
         * Performs this operation on the given {@code ResultSet} and column labels.
         *
         * @param rs the {@code ResultSet} positioned at the current row to be consumed.
         * @param columnLabels the list of column labels from the result set metadata.
         * @throws SQLException if reading a column value of the current row fails.
         */
        @Override
        void accept(ResultSet rs, List<String> columnLabels) throws SQLException;

        /**
         * Returns a composed {@code BiRowConsumer} that performs, in sequence, this
         * operation followed by the {@code after} operation.
         *
         * @param after the operation to perform after this operation.
         * @return a composed {@code BiRowConsumer} that performs in sequence this operation followed by the {@code after} operation.
         * @throws IllegalArgumentException if {@code after} is {@code null}.
         */
        default BiRowConsumer andThen(final Throwables.BiConsumer<? super ResultSet, ? super List<String>, SQLException> after)
                throws IllegalArgumentException {
            N.checkArgNotNull(after, cs.after);

            return (rs, cls) -> {
                accept(rs, cls);
                after.accept(rs, cls);
            };
        }

        /**
         * Creates a {@code BiRowConsumer} that iterates over all columns in each row and applies the specified action.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // A consumer that prints each column's index and value.
         * BiRowConsumer consumer = BiRowConsumer.forEachColumn((rs, columnIndex) -> {
         *     System.out.println("Column index " + columnIndex + ": " + rs.getObject(columnIndex));
         * });
         * preparedQuery.forEach(consumer);
         * }</pre>
         *
         * <p>The number of columns visited is {@code columnLabels.size()}. The returned consumer throws
         * {@link IllegalArgumentException} if it receives a {@code null} result set or label list.</p>
         *
         * @param consumerForAll the action to be performed for each column. The first parameter is the
         * {@code ResultSet}, and the second is the 1-based column index.
         * @return a new {@code BiRowConsumer}.
         * @throws IllegalArgumentException if {@code consumerForAll} is {@code null}
         */
        @Beta
        static BiRowConsumer forEachColumn(final Throwables.ObjIntConsumer<? super ResultSet, SQLException> consumerForAll) throws IllegalArgumentException {
            N.checkArgNotNull(consumerForAll, cs.consumerForAll);

            return (rs, columnLabels) -> {
                N.checkArgNotNull(rs, cs.rs);
                N.checkArgNotNull(columnLabels, cs.columnLabels);

                final int columnCount = columnLabels.size();

                for (int i = 0; i < columnCount; i++) {
                    consumerForAll.accept(rs, i + 1);
                }
            };
        }

        /**
         * Creates a stateful {@code BiRowConsumer} that converts each row into a reusable {@code DisposableObjArray}
         * and passes it, along with column labels, to the specified consumer. This is an efficient way to
         * process rows without creating a new array for each row.
         *
         * <p><b>Warning:</b> The returned {@code BiRowConsumer} is stateful and reuses an internal buffer.
         * The provided {@code DisposableObjArray} is only valid within the scope of the consumer's lambda.
         * The buffer's references are cleared after each row is processed, including when reading a column or invoking the consumer fails.
         * Within the callback, copy any values that must be retained after it returns; do not store the reusable view.
         * This consumer must not be shared between threads or used in parallel streams.
         * It can be reused with another {@code ResultSet} (including a driver-reused {@code ResultSet} object):
         * the buffer is resized whenever {@code columnLabels.size()} changes.</p>
         *
         * @param consumer the consumer to process the column labels and {@code DisposableObjArray} for each row.
         * @return a new stateful {@code BiRowConsumer}.
         * @throws IllegalArgumentException if {@code consumer} is {@code null}
         */
        @Beta
        @SequentialOnly
        @Stateful
        static BiRowConsumer forDisposableObjArray(final BiConsumer<? super List<String>, ? super DisposableObjArray> consumer)
                throws IllegalArgumentException {
            N.checkArgNotNull(consumer, cs.consumer);

            return new DisposableRows(null).forEach(consumer);
        }

        /**
         * Creates a stateful {@code BiRowConsumer} that converts each row into a reusable {@code DisposableObjArray}
         * using type information from a specified entity class. This allows for more precise type mapping from
         * SQL types to Java types.
         *
         * <p><b>Warning:</b> The returned {@code BiRowConsumer} is stateful and reuses an internal buffer.
         * The provided {@code DisposableObjArray} is only valid within the scope of the consumer's lambda.
         * The buffer's references are cleared after each row is processed, including when reading a column or invoking the consumer fails.
         * Within the callback, copy any values that must be retained after it returns; do not store the reusable view.
         * This consumer must not be shared between threads or used in parallel streams.
         * It can be reused with another {@code ResultSet} or label list (see the {@link Jdbc} class documentation).</p>
         *
         * <p>Columns whose label does not match any property of {@code entityClass} are not skipped; they are read
         * with {@link JdbcUtil#getColumnValue(ResultSet, int)} instead of a property type.</p>
         *
         * <p>{@code entityClass} is only checked for {@code null} here; its bean metadata is resolved when the
         * returned consumer processes its first row, so a class that is not a bean class makes that first
         * {@code accept} call throw an {@link IllegalArgumentException}.</p>
         *
         * @param entityClass the class used to infer column types for fetching values from the {@code ResultSet}.
         * @param consumer the consumer to process the column labels and typed {@code DisposableObjArray} for each row.
         * @return a new stateful {@code BiRowConsumer}.
         * @throws IllegalArgumentException if {@code entityClass} or {@code consumer} is {@code null}
         */
        @Beta
        @SequentialOnly
        @Stateful
        static BiRowConsumer forDisposableObjArray(final Class<?> entityClass, final BiConsumer<? super List<String>, ? super DisposableObjArray> consumer)
                throws IllegalArgumentException {
            N.checkArgNotNull(entityClass, cs.entityClass);
            N.checkArgNotNull(consumer, cs.consumer);

            return new DisposableRows(entityClass).forEach(consumer);
        }
    }

    /**
     * A functional interface that represents a predicate (boolean-valued function) of one {@code ResultSet} argument.
     * Use this to filter rows <b>after</b> they have been fetched from the database.
     *
     * <p>Unlike {@link BiRowFilter}, this interface does not receive the complete column-label list as a separate
     * argument. Columns may still be read by either 1-based index or label through the ordinary
     * {@code ResultSet.getXxx(...)} methods. Use {@link BiRowFilter} when the filtering logic needs to inspect or
     * dynamically resolve the available labels.</p>
     *
     * <p><b>Performance note:</b> It is generally more efficient to filter data on the database side using SQL {@code WHERE} clauses.
     * Use {@code RowFilter} only when the filtering logic cannot be expressed in SQL (e.g., regex matching, custom business rules).
     * The {@code test} implementation should execute quickly to avoid holding database connections longer than necessary.</p>
     *
     * <p>Supports logical composition via {@link #and(Throwables.Predicate)}, {@link #or(Throwables.Predicate)},
     * and {@link #negate()}, following the same pattern as {@link java.util.function.Predicate}.</p>
     *
     * <p><b>Usage example:</b></p>
     * <pre>{@code
     * // Filter rows where the first column value is greater than 100
     * RowFilter filter = rs -> rs.getInt(1) > 100;
     *
     * // Compose filters
     * RowFilter composed = filter.and(rs -> rs.getString(2) != null)
     *                            .negate();
     *
     * // Use in query
     * List<MyEntity> list = preparedQuery.list(composed, rowMapper);
     * }</pre>
     *
     * @see BiRowFilter
     * @see RowMapper
     * @see RowConsumer
     */
    @FunctionalInterface
    public interface RowFilter extends Throwables.Predicate<ResultSet, SQLException> {

        /**
         * A {@code RowFilter} that unconditionally includes every row. Equivalent to {@code rs -> true}.
         */
        RowFilter ALWAYS_TRUE = rs -> true;

        /**
         * A {@code RowFilter} that unconditionally excludes every row. Equivalent to {@code rs -> false}.
         */
        RowFilter ALWAYS_FALSE = rs -> false;

        /**
         * Evaluates this filter on the given {@code ResultSet}, which is positioned at the current row.
         *
         * <p>This method should execute quickly to avoid holding database connections longer than necessary.</p>
         *
         * @param rs the {@code ResultSet} positioned at the current row. Must not be {@code null}.
         * @return {@code true} if the current row should be included in the result; {@code false} to skip it.
         * @throws SQLException if reading a JDBC column needed to evaluate the row predicate fails.
         */
        @Override
        boolean test(final ResultSet rs) throws SQLException;

        /**
         * Returns a filter that represents the logical negation of this filter.
         * A row included by this filter will be excluded by the returned filter, and vice versa.
         *
         * @return a new {@code RowFilter} that is the logical negation of this filter.
         */
        @Override
        default RowFilter negate() {
            return rs -> !test(rs);
        }

        /**
         * Returns a composed filter that represents a short-circuiting logical AND of this filter and another.
         * The {@code other} predicate is not evaluated if this filter returns {@code false}.
         *
         * @param other a predicate that will be logically-ANDed with this filter. Must not be {@code null}.
         * @return a new composed {@code RowFilter} that returns {@code true} only if both this filter and {@code other} return {@code true}.
         * @throws IllegalArgumentException if {@code other} is {@code null}.
         */
        default RowFilter and(final Throwables.Predicate<? super ResultSet, SQLException> other) throws IllegalArgumentException {
            N.checkArgNotNull(other, cs.other);

            return rs -> test(rs) && other.test(rs);
        }

        /**
         * Returns a composed filter that represents a short-circuiting logical OR of this filter and another.
         * The {@code other} predicate is not evaluated if this filter returns {@code true}.
         *
         * @param other a predicate that will be logically-ORed with this filter. Must not be {@code null}.
         * @return a new composed {@code RowFilter} that returns {@code true} if either this filter or {@code other} returns {@code true}.
         * @throws IllegalArgumentException if {@code other} is {@code null}.
         */
        default RowFilter or(final Throwables.Predicate<? super ResultSet, SQLException> other) throws IllegalArgumentException {
            N.checkArgNotNull(other, cs.other);

            return rs -> test(rs) || other.test(rs);
        }

        /**
         * Converts this {@code RowFilter} to a {@link BiRowFilter} that ignores the column labels parameter.
         * This is useful when a {@code BiRowFilter} is required by an API but your filtering logic does not need column metadata.
         *
         * @return a {@code BiRowFilter} that delegates to this filter's {@link #test(ResultSet)} method.
         */
        default BiRowFilter toBiRowFilter() {
            return (rs, columnLabels) -> test(rs);
        }
    }

    /**
     * A functional interface that represents a predicate (boolean-valued function) of a {@code ResultSet}
     * and its column labels. This is the column-label-aware counterpart of {@link RowFilter}.
     *
     * <p>The column labels list is derived from {@link java.sql.ResultSetMetaData} and is fetched only once per query,
     * then passed to every invocation. This allows filtering logic to reference columns by name without repeatedly
     * querying the metadata, making it more convenient and efficient than {@link RowFilter} when column names are needed.</p>
     *
     * <p><b>Performance note:</b> It is generally more efficient to filter data on the database side using SQL {@code WHERE} clauses.
     * Use {@code BiRowFilter} only when the filtering logic cannot be expressed in SQL (e.g., regex matching, custom business rules).
     * The {@code test} implementation should execute quickly to avoid holding database connections longer than necessary.</p>
     *
     * <p>Supports logical composition via {@link #and(Throwables.BiPredicate)}, {@link #or(Throwables.BiPredicate)},
     * and {@link #negate()}, following the same pattern as {@link java.util.function.Predicate}.</p>
     *
     * <p><b>Usage example:</b></p>
     * <pre>{@code
     * // Filter rows where the "status" column equals "ACTIVE"
     * BiRowFilter filter = (rs, columnLabels) -> {
     *     int idx = columnLabels.indexOf("status");
     *     return idx >= 0 && "ACTIVE".equals(rs.getString(idx + 1));
     * };
     *
     * // Compose filters
     * BiRowFilter composed = filter.and((rs, cls) -> rs.getInt(1) > 0);
     *
     * // Use in query
     * List<MyEntity> list = preparedQuery.list(composed, biRowMapper);
     * }</pre>
     *
     * <p>To convert a {@link RowFilter} to a {@code BiRowFilter}, use {@link RowFilter#toBiRowFilter()}.</p>
     *
     * @see RowFilter
     * @see BiRowMapper
     * @see BiRowConsumer
     */
    @FunctionalInterface
    public interface BiRowFilter extends Throwables.BiPredicate<ResultSet, List<String>, SQLException> {

        /**
         * A {@code BiRowFilter} that unconditionally includes every row. Equivalent to {@code (rs, columnLabels) -> true}.
         */
        BiRowFilter ALWAYS_TRUE = (rs, columnLabels) -> true;

        /**
         * A {@code BiRowFilter} that unconditionally excludes every row. Equivalent to {@code (rs, columnLabels) -> false}.
         */
        BiRowFilter ALWAYS_FALSE = (rs, columnLabels) -> false;

        /**
         * Evaluates this filter on the given {@code ResultSet} and column labels.
         *
         * <p>This method should execute quickly to avoid holding database connections longer than necessary.</p>
         *
         * @param rs the {@code ResultSet} positioned at the current row. Must not be {@code null}.
         * @param columnLabels the list of column labels from the result set metadata, fetched once per query.
         *                     The list is 0-based (i.e., the label at index {@code i} corresponds to column index {@code i + 1} in the {@code ResultSet}).
         *                     Implementations should not modify this list.
         * @return {@code true} if the current row should be included in the result; {@code false} to skip it.
         * @throws SQLException if reading a JDBC column needed to evaluate the row predicate fails.
         */
        @Override
        boolean test(ResultSet rs, List<String> columnLabels) throws SQLException;

        /**
         * Returns a filter that represents the logical negation of this filter.
         * A row included by this filter will be excluded by the returned filter, and vice versa.
         *
         * @return a new {@code BiRowFilter} that is the logical negation of this filter.
         */
        default BiRowFilter negate() {
            return (rs, cls) -> !test(rs, cls);
        }

        /**
         * Returns a composed filter that represents a short-circuiting logical AND of this filter and another.
         * The {@code other} predicate is not evaluated if this filter returns {@code false}.
         *
         * @param other a predicate that will be logically-ANDed with this filter. Must not be {@code null}.
         * @return a new composed {@code BiRowFilter} that returns {@code true} only if both this filter and {@code other} return {@code true}.
         * @throws IllegalArgumentException if {@code other} is {@code null}.
         */
        default BiRowFilter and(final Throwables.BiPredicate<? super ResultSet, ? super List<String>, SQLException> other) throws IllegalArgumentException {
            N.checkArgNotNull(other, cs.other);

            return (rs, cls) -> test(rs, cls) && other.test(rs, cls);
        }

        /**
         * Returns a composed filter that represents a short-circuiting logical OR of this filter and another.
         * The {@code other} predicate is not evaluated if this filter returns {@code true}.
         *
         * @param other a predicate that will be logically-ORed with this filter. Must not be {@code null}.
         * @return a new composed {@code BiRowFilter} that returns {@code true} if either this filter or {@code other} returns {@code true}.
         * @throws IllegalArgumentException if {@code other} is {@code null}.
         */
        default BiRowFilter or(final Throwables.BiPredicate<? super ResultSet, ? super List<String>, SQLException> other) throws IllegalArgumentException {
            N.checkArgNotNull(other, cs.other);

            return (rs, cls) -> test(rs, cls) || other.test(rs, cls);
        }
    }

    /**
     * A functional interface for extracting data from the current row of a {@code ResultSet} into a
     * target {@code Object} array. {@code RowExtractor} populates a caller-provided array, avoiding
     * a separate allocation for each row when that array is reused. It is used for bulk data
     * extraction into a {@link Dataset}.
     *
     * <p>Instances can be created via the factory methods {@link #forType(Class)} or
     * the fluent {@link #builder()} API for fine-grained control over column extraction.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Create an extractor using entity class for type mapping
     * RowExtractor extractor = RowExtractor.forType(User.class);
     * Dataset dataset = JdbcUtil.extractData(rs, extractor);
     *
     * // Create a custom extractor via builder
     * RowExtractor customExtractor = RowExtractor.builder()
     *     .getInt(1)
     *     .getString(2)
     *     .getTimestamp(3)
     *     .build();
     * }</pre>
     *
     * @see RowMapper
     * @see BiRowMapper
     * @see Dataset
     */
    @FunctionalInterface
    public interface RowExtractor extends Throwables.BiConsumer<ResultSet, Object[], SQLException> {

        /**
         * Extracts data from the current row of the {@code ResultSet} and populates the {@code outputRow} array.
         * The implementation is responsible for mapping columns to array indices; typically position {@code i}
         * in {@code outputRow} (0-based) corresponds to column index {@code i + 1} in {@code rs}.
         *
         * <p>The {@code outputRow} must be at least as long as the number of columns the implementation
         * intends to write; an implementation may throw {@link IllegalArgumentException} if the array is
         * too short. The implementation must not advance the cursor (e.g., by calling {@code rs.next()}).</p>
         *
         * <p>On failure, extractors from {@link #forType(Class)} and {@link #builder()} release undelivered JDBC
         * handles they own, including a value rejected by the array. They leave unwritten slots and handles lent
         * by custom readers alone. On success the recipient is responsible for the transferred handles.</p>
         *
         * @param rs the {@code ResultSet} positioned at a valid row; must not be {@code null}
         * @param outputRow the array to be populated with data from the current row; must not be {@code null}
         * @throws IllegalArgumentException if a built-in extractor receives a {@code null} result set or a {@code null} or undersized output array,
         *         or a builder-configured column index exceeds the result set's column count
         * @throws SQLException if reading the current row's column values, or the result set metadata needed to map them, fails.
         */
        @Override
        void accept(final ResultSet rs, final Object[] outputRow) throws IllegalArgumentException, SQLException;

        /**
         * Creates a stateful {@code RowExtractor} that maps {@code ResultSet} columns to an {@code Object} array
         * based on the properties of the given entity class.
         *
         * <p><b>Warning:</b> The returned extractor is stateful. It initializes its internal type mapping
         * for the {@code ResultSet} it is applied to, so it must not be shared between threads or used in parallel
         * streams.
         * It can be reused with another {@code ResultSet}: the column labels are compared once per {@code ResultSet},
         * and the cached metadata is rebuilt when they differ.
         * A {@code ResultSet} object that a driver reuses across executions of one {@code Statement} (as sqlite-jdbc does) counts as the
         * same result set; create a new instance per query there (see the {@link Jdbc} class documentation).</p>
         *
         * @param entityClassForFetch the entity class whose properties guide the type mapping.
         * @return a new stateful {@code RowExtractor}.
         * @throws IllegalArgumentException if {@code entityClassForFetch} is {@code null}, is not a bean class with getter/setter methods,
         *         or has conflicting aliases or invalid property metadata.
         */
        @SequentialOnly
        @Stateful
        static RowExtractor forType(final Class<?> entityClassForFetch) throws IllegalArgumentException {
            return forType(entityClassForFetch, null, null);
        }

        /**
         * Creates a stateful {@code RowExtractor} based on an entity class, with custom mapping from
         * column-label prefixes to bean property names. This is useful for handling flattened one-to-one relationships.
         *
         * <p><b>Warning:</b> The returned extractor is stateful and must not be shared between threads or used in
         * parallel streams.
         * It can be reused with another {@code ResultSet}: the column labels are compared once per {@code ResultSet},
         * and the cached metadata is rebuilt when they differ.
         * A {@code ResultSet} object that a driver reuses across executions of one {@code Statement} (as sqlite-jdbc does) counts as the
         * same result set; create a new instance per query there (see the {@link Jdbc} class documentation).</p>
         *
         * @param entityClassForFetch the entity class for type mapping.
         * @param prefixAndPropNameMap a map where keys are the column-label prefix preceding a {@code .}; values are the corresponding bean property name (the segment after the column's {@code .} is appended to it).
         * @return a new stateful {@code RowExtractor}.
         * @throws IllegalArgumentException if {@code entityClassForFetch} is {@code null}, is not a bean class with getter/setter methods,
         *         or has conflicting aliases or invalid property metadata.
         */
        @SequentialOnly
        @Stateful
        static RowExtractor forType(final Class<?> entityClassForFetch, final Map<String, String> prefixAndPropNameMap) throws IllegalArgumentException {
            return forType(entityClassForFetch, null, prefixAndPropNameMap);
        }

        /**
         * Creates a {@code RowExtractor} based on an entity class, using a predefined list of column labels.
         * This can be more efficient than discovering labels from {@code ResultSetMetaData}.
         *
         * <p>The factory snapshots the supplied labels. For a non-empty snapshot, it resolves the column types
         * eagerly and returns a stateless (thread-safe) extractor that uses that mapping for every {@code ResultSet}.
         * When {@code columnLabels} is {@code null} or empty, the returned extractor is stateful (must not be shared
         * between threads or used in parallel streams) and discovers labels from each {@code ResultSet}, as by
         * {@link #forType(Class)}.</p>
         *
         * @param entityClassForFetch the entity class for type mapping.
         * @param columnLabels the explicit list of column labels to use for mapping; if {@code null} or empty, the labels are
         *        discovered from each {@code ResultSet}.
         * @return a new {@code RowExtractor} (stateless when {@code columnLabels} is non-empty; stateful otherwise).
         * @throws IllegalArgumentException if {@code entityClassForFetch} is {@code null}, is not a bean class with getter/setter methods,
         *         or has conflicting aliases or invalid property metadata.
         */
        @SequentialOnly
        @Stateful
        static RowExtractor forType(final Class<?> entityClassForFetch, final List<String> columnLabels) throws IllegalArgumentException {
            return forType(entityClassForFetch, columnLabels, null);
        }

        /**
         * Creates a {@code RowExtractor} with comprehensive customization options, including an entity class
         * for type mapping, an explicit list of column labels, and a prefix map for complex mappings.
         *
         * <p>When non-empty {@code columnLabels} are supplied, the column-type mapping is resolved eagerly and the
         * returned extractor is stateless (thread-safe) and applies to every {@code ResultSet}. Otherwise
         * ({@code columnLabels} is {@code null} or empty), the returned extractor is stateful and caches metadata
         * for the {@code ResultSet} it is applied to, so it must not be shared between threads or used in parallel
         * streams; it can be reused with another {@code ResultSet} (labels are read once per {@code ResultSet} and
         * rebuilt when they differ), while a {@code ResultSet} object that a driver reuses across executions of one
         * {@code Statement} (as sqlite-jdbc does) counts as the same result set (see the {@link Jdbc} class documentation).</p>
         *
         * <p>The returned extractor writes column values into positions {@code 0..columnCount-1} of the
         * {@code outputRow} passed to {@code accept}, so that array must be at least as long as the number of
         * mapped columns. A {@code null} result set or a {@code null} or undersized output array is rejected with
         * {@link IllegalArgumentException} before any values are written. If reading a column fails or the array's runtime
         * component type rejects a value, the extractor releases the owned JDBC handles fetched for this row, including
         * the rejected value. Handles lent by custom types remain with their owners.</p>
         *
         * <p>A column that matches a property is read with that property's type; a column that matches no property (or has
         * no label: a {@code null} label) is not rejected but read with {@link JdbcUtil#getColumnValue(ResultSet, int)}.</p>
         *
         * <p>The factory snapshots the supplied labels once. If the snapshot is non-empty, the factory resolves
         * the prefix mappings immediately. Otherwise the extractor uses a copy of the prefix map when reading
         * result-set metadata. A {@link SortedMap} retains its comparator, so case-insensitive prefix lookups
         * still work when the driver changes an alias's case.</p>
         *
         * @param entityClassForFetch the entity class for type mapping.
         * @param columnLabels an optional list of column labels to use for mapping. If {@code null} or empty, they are discovered from the {@code ResultSet}.
         * @param prefixAndPropNameMap an optional map where keys are the column-label prefix preceding a {@code .}; values are the corresponding bean property name (the segment after the column's {@code .} is appended to it).
         * @return a new {@code RowExtractor} (stateless when {@code columnLabels} is non-empty; stateful otherwise).
         * @throws IllegalArgumentException if {@code entityClassForFetch} is {@code null}, is not a bean class with getter/setter methods,
         *         or has conflicting aliases or invalid property metadata.
         */
        @SequentialOnly
        @Stateful
        static RowExtractor forType(final Class<?> entityClassForFetch, final List<String> columnLabels, final Map<String, String> prefixAndPropNameMap)
                throws IllegalArgumentException {
            final BeanInfo entityInfo = requireEntityInfo(entityClassForFetch);
            // A live list can change between the prefix-map decision and type resolution. Use one
            // snapshot for both, preserving null labels that select the default column reader.
            final List<String> labels = columnLabels == null ? List.of() : Arrays.asList(columnLabels.toArray(N.EMPTY_STRING_ARRAY));
            final Map<String, String> configuredPrefixes = N.isEmpty(prefixAndPropNameMap) ? null
                    : (labels.isEmpty() ? copyPrefixes(prefixAndPropNameMap) : prefixAndPropNameMap);

            return rowExtractorForType(entityClassForFetch, entityInfo, labels, configuredPrefixes);
        }

        /**
         * Creates a {@link RowExtractorBuilder} with a default behavior of retrieving all column values
         * as {@code Object} instances using {@link ColumnGetter#GET_OBJECT}.
         *
         * @return a new {@code RowExtractorBuilder}.
         */
        static RowExtractorBuilder builder() {
            return builder(ColumnGetter.GET_OBJECT);
        }

        /**
         * Creates a {@link RowExtractorBuilder} with a specified default {@code ColumnGetter}. This provides
         * a fluent API to construct a custom {@code RowExtractor}.
         *
         * @param defaultColumnGetter the default {@code ColumnGetter} to use for unconfigured columns; must not be {@code null}.
         * @return a new {@code RowExtractorBuilder}.
         * @throws IllegalArgumentException if {@code defaultColumnGetter} is {@code null}.
         */
        static RowExtractorBuilder builder(final ColumnGetter<?> defaultColumnGetter) throws IllegalArgumentException {
            return new RowExtractorBuilder(defaultColumnGetter);
        }

        /**
         * A builder for creating customized {@link RowExtractor} instances. This allows for specifying
         * different {@link ColumnGetter}s for individual columns, providing fine-grained control over
         * how data is extracted from a {@code ResultSet}.
         *
         * <p>
         * <b>Warning:</b> All {@code RowExtractor} instances created by this builder are stateful,
         * as they cache metadata (like column count and getter configurations) for the {@code ResultSet} they are
         * applied to, so they must not be shared between threads or used in parallel streams. They can be reused with
         * other result sets: the column count is re-read once per {@code ResultSet}.
         * A {@code ResultSet} object that a driver reuses across executions of one {@code Statement} (as sqlite-jdbc does) counts as the
         * same result set; create a new instance per query there (see the {@link Jdbc} class documentation).
         * </p>
         *
         * <p>{@link #build()} snapshots the configured getters, so later builder changes do not alter an
         * extractor that has already been built.</p>
         *
         * <p>The primitive getters ({@code getBoolean}, {@code getByte}, {@code getShort}, {@code getInt}, {@code getLong},
         * {@code getFloat}, {@code getDouble}) read through the matching {@code ResultSet.getXxx} method, so SQL {@code NULL}
         * is extracted as {@code false}/{@code 0}. To keep {@code null}, leave the column unconfigured in a builder from
         * {@link RowExtractor#builder()}, or use {@link #getObject(int, Class)} with the wrapper class.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * RowExtractor extractor = RowExtractor.builder()
         *     .getInt(1)        // Column 1 as int
         *     .getString(2)     // Column 2 as String
         *     .getTimestamp(3)  // Column 3 as Timestamp
         *     .build();
         * }</pre>
         *
         * @see RowExtractor#builder()
         * @see RowExtractor#builder(ColumnGetter)
         */
        @SequentialOnly
        class RowExtractorBuilder {
            /**
             * Configured getters keyed by 1-based column index; index {@code 0} holds the default getter applied
             * to columns without a specific configuration.
             */
            private final Map<Integer, ColumnGetter<?>> columnGetterMap;

            /**
             * Constructs a new {@code RowExtractorBuilder} with a specified default column getter.
             * This getter will be applied to any column index for which a specific getter has not been configured.
             *
             * @param defaultColumnGetter the default {@code ColumnGetter} to use; must not be null
             * @throws IllegalArgumentException if {@code defaultColumnGetter} is {@code null}
             */
            RowExtractorBuilder(final ColumnGetter<?> defaultColumnGetter) throws IllegalArgumentException {
                N.checkArgNotNull(defaultColumnGetter, cs.defaultColumnGetter);

                columnGetterMap = new HashMap<>(9);
                columnGetterMap.put(0, defaultColumnGetter);
            }

            /**
             * Configures the extractor to get a {@code boolean} value from the specified column.
             *
             * @param columnIndex the 1-based index of the column.
             * @return this builder instance for fluent chaining.
             * @throws IllegalArgumentException if {@code columnIndex} is not positive.
             */
            public RowExtractorBuilder getBoolean(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_BOOLEAN);
            }

            /**
             * Configures the extractor to get a {@code byte} value from the specified column.
             *
             * @param columnIndex the 1-based index of the column.
             * @return this builder instance for fluent chaining.
             * @throws IllegalArgumentException if {@code columnIndex} is not positive.
             */
            public RowExtractorBuilder getByte(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_BYTE);
            }

            /**
             * Configures the extractor to get a {@code short} value from the specified column.
             *
             * @param columnIndex the 1-based index of the column.
             * @return this builder instance for fluent chaining.
             * @throws IllegalArgumentException if {@code columnIndex} is not positive.
             */
            public RowExtractorBuilder getShort(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_SHORT);
            }

            /**
             * Configures the extractor to get an {@code int} value from the specified column.
             *
             * @param columnIndex the 1-based index of the column.
             * @return this builder instance for fluent chaining.
             * @throws IllegalArgumentException if {@code columnIndex} is not positive.
             */
            public RowExtractorBuilder getInt(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_INT);
            }

            /**
             * Configures the extractor to get a {@code long} value from the specified column.
             *
             * @param columnIndex the 1-based index of the column.
             * @return this builder instance for fluent chaining.
             * @throws IllegalArgumentException if {@code columnIndex} is not positive.
             */
            public RowExtractorBuilder getLong(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_LONG);
            }

            /**
             * Configures the extractor to get a {@code float} value from the specified column.
             *
             * @param columnIndex the 1-based index of the column.
             * @return this builder instance for fluent chaining.
             * @throws IllegalArgumentException if {@code columnIndex} is not positive.
             */
            public RowExtractorBuilder getFloat(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_FLOAT);
            }

            /**
             * Configures the extractor to get a {@code double} value from the specified column.
             *
             * @param columnIndex the 1-based index of the column.
             * @return this builder instance for fluent chaining.
             * @throws IllegalArgumentException if {@code columnIndex} is not positive.
             */
            public RowExtractorBuilder getDouble(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_DOUBLE);
            }

            /**
             * Configures the extractor to get a {@code BigDecimal} value from the specified column.
             *
             * @param columnIndex the 1-based index of the column.
             * @return this builder instance for fluent chaining.
             * @throws IllegalArgumentException if {@code columnIndex} is not positive.
             */
            public RowExtractorBuilder getBigDecimal(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_BIG_DECIMAL);
            }

            /**
             * Configures the extractor to get a {@code String} value from the specified column.
             *
             * @param columnIndex the 1-based index of the column.
             * @return this builder instance for fluent chaining.
             * @throws IllegalArgumentException if {@code columnIndex} is not positive.
             */
            public RowExtractorBuilder getString(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_STRING);
            }

            /**
             * Configures the extractor to get a {@code java.sql.Date} value from the specified column.
             *
             * @param columnIndex the 1-based index of the column.
             * @return this builder instance for fluent chaining.
             * @throws IllegalArgumentException if {@code columnIndex} is not positive.
             */
            public RowExtractorBuilder getDate(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_DATE);
            }

            /**
             * Configures the extractor to get a {@code java.sql.Time} value from the specified column.
             *
             * @param columnIndex the 1-based index of the column.
             * @return this builder instance for fluent chaining.
             * @throws IllegalArgumentException if {@code columnIndex} is not positive.
             */
            public RowExtractorBuilder getTime(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_TIME);
            }

            /**
             * Configures the extractor to get a {@code java.sql.Timestamp} value from the specified column.
             *
             * @param columnIndex the 1-based index of the column.
             * @return this builder instance for fluent chaining.
             * @throws IllegalArgumentException if {@code columnIndex} is not positive.
             */
            public RowExtractorBuilder getTimestamp(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_TIMESTAMP);
            }

            /**
             * Configures the extractor to get an {@code Object} value from the specified column.
             *
             * <p>
             * This is a deprecated alias for {@code get(columnIndex, ColumnGetter.GET_OBJECT)}.
             * </p>
             *
             * @param columnIndex the 1-based index of the column.
             * @return this builder instance for fluent chaining.
             * @throws IllegalArgumentException if {@code columnIndex} is not positive.
             * @deprecated A builder created by {@link RowExtractor#builder()} already uses {@link ColumnGetter#GET_OBJECT} for any column
             *             without a specific {@code ColumnGetter}. To override a different default getter (see
             *             {@link RowExtractor#builder(ColumnGetter)}), use {@code get(columnIndex, ColumnGetter.GET_OBJECT)}.
             */
            @Deprecated
            public RowExtractorBuilder getObject(final int columnIndex) throws IllegalArgumentException {
                return get(columnIndex, ColumnGetter.GET_OBJECT);
            }

            /**
             * Configures the extractor to get an {@code Object} of a specific type from the specified column.
             * A suitable {@code ColumnGetter} for the given type will be resolved via {@link ColumnGetter#forType(Class)}.
             *
             * @param columnIndex the 1-based index of the column.
             * @param type the class type to which the column value should be converted.
             * @return this builder instance for fluent chaining.
             * @throws IllegalArgumentException if {@code columnIndex} is not positive, or {@code type} is {@code null}.
             */
            public RowExtractorBuilder getObject(final int columnIndex, final Class<?> type) throws IllegalArgumentException {
                N.checkArgPositive(columnIndex, cs.columnIndex);
                N.checkArgNotNull(type, cs.type);

                return get(columnIndex, ColumnGetter.forType(type));
            }

            /**
             * Configures the extractor to use a custom {@code ColumnGetter} for the specified column.
             * This is the underlying method that all other {@code getXxx} configuration methods delegate to.
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * // Apply a custom transformation to column 2 (uppercase its String value).
             * RowExtractor extractor = RowExtractor.builder()
             *     .getInt(1)
             *     .get(2, (rs, columnIndex) -> {
             *         String text = rs.getString(columnIndex);
             *         return text == null ? null : text.toUpperCase(Locale.ROOT);
             *     })
             *     .build();
             * }</pre>
             *
             * @param columnIndex the 1-based index of the column.
             * @param columnGetter the custom {@code ColumnGetter} to use for this column.
             * @return this builder instance for fluent chaining.
             * @throws IllegalArgumentException if {@code columnIndex} is not positive or {@code columnGetter} is {@code null}.
             */
            public RowExtractorBuilder get(final int columnIndex, final ColumnGetter<?> columnGetter) throws IllegalArgumentException {
                N.checkArgPositive(columnIndex, cs.columnIndex);
                N.checkArgNotNull(columnGetter, cs.columnGetter);

                columnGetterMap.put(columnIndex, columnGetter);
                return this;
            }

            /**
             * Builds a stateful {@code RowExtractor} that fills a supplied output array with the mapped row values.
             *
             * <p>The extractor initializes its internal column getter cache once per {@code ResultSet} (rebuilding it only
             * when the column count changes), based on the column count read from {@code ResultSetMetaData}. Position {@code i} in the output array
             * (0-based) is populated using the {@code ColumnGetter} configured for column {@code i + 1}
             * (or the default getter if none was configured).</p>
             *
             * <p><b>Warning:</b> The returned {@code RowExtractor} is stateful. It must not be shared between threads or
             * used in parallel streams.</p>
             *
             * <p>Note: the returned extractor's {@code accept} method throws an {@link IllegalArgumentException}
             * if the supplied result set or output array is {@code null}, the output array is shorter than the result set's column count,
             * or a configured column index exceeds that count. SQL errors occur when {@code accept} reads
             * the metadata or column values, rather than when this builder method is called.</p>
             *
             * <p>Predefined getters, {@link ColumnGetter#forType(Class)} and {@link ColumnGetter#owned(ColumnGetter)}
             * transfer handle ownership. If a read or array store fails, the extractor releases undelivered handles
             * from those getters. Built-in dataset and map readers also release owned handles they discard.
             * Handles lent by custom getters stay with their owner, even when another column reads the same handle.</p>
             *
             * @return a new stateful {@code RowExtractor}
             */
            @SequentialOnly
            @Stateful
            public RowExtractor build() {
                return new BuiltRowExtractor(new HashMap<>(columnGetterMap));
            }
        }
    }

    /**
     * A functional interface for extracting a typed value from a specified column of a {@code ResultSet}.
     * This provides a type-safe and reusable way to retrieve column data.
     *
     * <p>Pre-defined getters are provided for all common JDBC types (e.g., {@link #GET_BOOLEAN},
     * {@link #GET_INT}, {@link #GET_STRING}, etc.). Custom getters can be created using lambda expressions
     * or the {@link #forType(Class)} / {@link #forType(Type)} factory methods.</p>
     *
     * <p>The primitive getters, such as {@link #GET_INT} and {@link #GET_BOOLEAN}, return the JDBC
     * default value ({@code 0} or {@code false}) for SQL {@code NULL}. To preserve {@code null}, use a
     * wrapper-type getter such as {@code ColumnGetter.forType(Integer.class)}.</p>
     *
     * <p><b>Naming note:</b> the value-fetching method is {@link #get(ResultSet, int)} (this interface's
     * single abstract method); the static {@code forType(...)} methods are <i>factories</i> that
     * <b>return</b> a {@code ColumnGetter}, they do not fetch a value.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Using a predefined getter
     * ColumnGetter<Integer> intGetter = ColumnGetter.GET_INT;
     * Integer value = intGetter.get(rs, 1);
     *
     * // Using a type-based factory method
     * ColumnGetter<LocalDate> dateGetter = ColumnGetter.forType(LocalDate.class);
     *
     * // Custom lambda getter
     * ColumnGetter<String> upperCaseGetter = (rs, idx) -> {
     *     String text = rs.getString(idx);
     *     return text == null ? null : text.toUpperCase(Locale.ROOT);
     * };
     * }</pre>
     *
     * @param <V> extracted value type
     * @see RowMapper
     * @see BiRowMapper
     * @see RowExtractor.RowExtractorBuilder
     */
    @FunctionalInterface
    public interface ColumnGetter<V> {

        /**
         * Predefined getter for {@code boolean} values.
         */
        ColumnGetter<Boolean> GET_BOOLEAN = (OwnedColumnGetter<Boolean>) ResultSet::getBoolean;

        /**
         * Predefined getter for {@code byte} values.
         */
        ColumnGetter<Byte> GET_BYTE = (OwnedColumnGetter<Byte>) ResultSet::getByte;

        /**
         * Predefined getter for {@code short} values.
         */
        ColumnGetter<Short> GET_SHORT = (OwnedColumnGetter<Short>) ResultSet::getShort;

        /**
         * Predefined getter for {@code int} values.
         */
        ColumnGetter<Integer> GET_INT = (OwnedColumnGetter<Integer>) ResultSet::getInt;

        /**
         * Predefined getter for {@code long} values.
         */
        ColumnGetter<Long> GET_LONG = (OwnedColumnGetter<Long>) ResultSet::getLong;

        /**
         * Predefined getter for {@code float} values.
         */
        ColumnGetter<Float> GET_FLOAT = (OwnedColumnGetter<Float>) ResultSet::getFloat;

        /**
         * Predefined getter for {@code double} values.
         */
        ColumnGetter<Double> GET_DOUBLE = (OwnedColumnGetter<Double>) ResultSet::getDouble;

        /**
         * Predefined getter for {@code BigDecimal} values.
         */
        ColumnGetter<BigDecimal> GET_BIG_DECIMAL = (OwnedColumnGetter<BigDecimal>) ResultSet::getBigDecimal;

        /**
         * Predefined getter for {@code String} values.
         */
        ColumnGetter<String> GET_STRING = (OwnedColumnGetter<String>) ResultSet::getString;

        /**
         * Predefined getter for {@code java.sql.Date} values.
         */
        ColumnGetter<Date> GET_DATE = (OwnedColumnGetter<Date>) ResultSet::getDate;

        /**
         * Predefined getter for {@code java.sql.Time} values.
         */
        ColumnGetter<Time> GET_TIME = (OwnedColumnGetter<Time>) ResultSet::getTime;

        /**
         * Predefined getter for {@code java.sql.Timestamp} values.
         */
        ColumnGetter<Timestamp> GET_TIMESTAMP = (OwnedColumnGetter<Timestamp>) ResultSet::getTimestamp;

        /**
         * Predefined getter for {@code byte[]} values.
         */
        ColumnGetter<byte[]> GET_BYTES = (OwnedColumnGetter<byte[]>) ResultSet::getBytes;

        /**
         * Predefined getter for {@code InputStream} values. Consume and close the stream while the
         * current row is available, before another column is read or the cursor advances. This getter
         * does not materialize the stream, so it should not be returned from a materializing query.
         */
        ColumnGetter<InputStream> GET_BINARY_STREAM = (OwnedColumnGetter<InputStream>) ResultSet::getBinaryStream;

        /**
         * Predefined getter for {@code Reader} values. Consume and close the reader while the current
         * row is available, before another column is read or the cursor advances. This getter does not
         * materialize the reader, so it should not be returned from a materializing query.
         */
        ColumnGetter<Reader> GET_CHARACTER_STREAM = (OwnedColumnGetter<Reader>) ResultSet::getCharacterStream;

        /**
         * Predefined getter for {@code Blob} values. The {@code Blob} is returned as the driver's locator, not
         * materialized; free it after use. {@link #GET_OBJECT} reads the same column as {@code byte[]} instead.
         */
        ColumnGetter<Blob> GET_BLOB = (OwnedColumnGetter<Blob>) ResultSet::getBlob;

        /**
         * Predefined getter for {@code Clob} values. The {@code Clob} is returned as the driver's locator, not
         * materialized; free it after use. {@link #GET_OBJECT} reads the same column as {@code String} instead.
         */
        ColumnGetter<Clob> GET_CLOB = (OwnedColumnGetter<Clob>) ResultSet::getClob;

        /**
         * Predefined getter for {@code Object} values, read by {@link JdbcUtil#getColumnValue(ResultSet, int)}: unlike
         * {@link #GET_BLOB} and {@link #GET_CLOB}, it materializes a {@code Blob} as {@code byte[]} and a {@code Clob} as
         * {@code String}, and it converts database-specific date/time values to standard Java types.
         */
        @SuppressWarnings("rawtypes")
        ColumnGetter GET_OBJECT = (OwnedColumnGetter<Object>) JdbcUtil::getColumnValue;

        /**
         * Marks a getter as transferring its JDBC handles to the mapper. Use this only for newly read handles
         * the mapper may release after materializing a property or if the result cannot be delivered.
         * Other custom getters retain ownership of their handles. The mapper owns any streams it opens
         * on those handles until it delivers them to the caller.
         *
         * @param <V> the column value type
         * @param getter the getter that transfers ownership
         * @return a getter with the same reads and explicit handle ownership
         * @throws IllegalArgumentException if {@code getter} is {@code null}
         */
        static <V> ColumnGetter<V> owned(final ColumnGetter<V> getter) throws IllegalArgumentException {
            N.checkArgNotNull(getter, cs.getter);

            return getter instanceof OwnedColumnGetter ? getter : (OwnedColumnGetter<V>) getter::get;
        }

        /**
         * Extracts (gets) a value from the specified column of the given {@code ResultSet}.
         *
         * <p>This is the single abstract method of this functional interface &mdash; the actual
         * value-fetching operation. (By contrast, the static {@link #forType(Class)} / {@link #forType(Type)}
         * methods are factories that <i>return</i> a {@code ColumnGetter}.)</p>
         *
         * @param rs the {@code ResultSet} to extract from.
         * @param columnIndex the 1-based index of the column.
         * @return the extracted value of type {@code V}.
         * @throws IllegalArgumentException if {@link #GET_OBJECT} receives a {@code null} result set.
         * @throws NullPointerException if a predefined getter that directly delegates to {@link ResultSet} receives a {@code null} result set.
         * @throws SQLException if reading the value of column {@code columnIndex} in the current row fails, e.g. the index is invalid or the value cannot be converted.
         */
        V get(ResultSet rs, int columnIndex) throws IllegalArgumentException, NullPointerException, SQLException;

        /**
         * Returns a cached (or newly created) {@code ColumnGetter} for the specified class type.
         * It leverages Abacus-common's {@code Type} system to determine the appropriate extraction method.
         *
         * <p>This is a <i>factory</i> that returns a getter; call {@link #get(ResultSet, int)} on the
         * returned instance to actually fetch a value.</p>
         *
         * <p>Like the predefined getters, this getter transfers ownership of the handles it reads to the mapper.
         * The query releases undelivered handles even if other columns in the row use custom getters.
         * See {@link RowMapper#toArray(ColumnGetter)} for details.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * ColumnGetter<LocalDate> getter = ColumnGetter.forType(LocalDate.class);
         * // Extract the value from the 3rd column (1-based) of the current row.
         * LocalDate value = getter.get(resultSet, 3); // throws SQLException
         * }</pre>
         *
         * @param <T> target type
         * @param cls the class for which to get a {@code ColumnGetter}. Must not be {@code null}.
         * @return a {@code ColumnGetter} for the specified type.
         * @throws IllegalArgumentException if {@code cls} is {@code null}.
         */
        static <T> ColumnGetter<T> forType(final Class<? extends T> cls) throws IllegalArgumentException {
            N.checkArgNotNull(cls, cs.cls);

            final Type<? extends T> type = N.typeOf(cls);
            final ColumnGetter<?> standard = STANDARD_GETTERS.get(type);

            // Like ColumnOne.get(Class) versus get(Type): a class-based getter reads values the query owns until delivery,
            // while an explicit Type may lend a handle. Hence a separate pool of marked getters.
            @SuppressWarnings("unchecked")
            final ColumnGetter<T> getter = (ColumnGetter<T>) (standard != null ? standard
                    : cachedReader(CLASS_COLUMN_GETTER_POOL, type, t -> (OwnedColumnGetter<Object>) t::get));
            return getter;
        }

        /**
         * Returns a cached (or newly created) {@code ColumnGetter} for the specified Abacus-common {@code Type}.
         * Repeated calls with the same {@code Type} instance share a getter while it is in use.
         * Distinct instances can define different JDBC conversions even when they compare equal.
         * Common types map to the predefined getters (for example {@code int} to {@link #GET_INT}, {@code String} to
         * {@link #GET_STRING} and {@code Object} to {@link #GET_OBJECT}); other types read the value through
         * {@code Type.get(ResultSet, int)}.
         *
         * <p>This is a <i>factory</i> that returns a getter; call {@link #get(ResultSet, int)} on the
         * returned instance to actually fetch a value.</p>
         *
         * <p>Unless {@code type} maps to a predefined getter, an explicit handler may return a borrowed JDBC handle, so
         * the returned getter is treated like a custom getter (see {@link RowMapper#toArray(ColumnGetter)}). Use
         * {@link #forType(Class)} for a getter whose values the query releases when it cannot deliver them.</p>
         *
         * @param <T> target type
         * @param type the {@code Type} for which to get a {@code ColumnGetter}.
         * @return a {@code ColumnGetter} for the specified type.
         * @throws IllegalArgumentException if {@code type} is {@code null}.
         */
        static <T> ColumnGetter<T> forType(final Type<? extends T> type) throws IllegalArgumentException {
            N.checkArgNotNull(type, cs.type);

            final ColumnGetter<?> standard = STANDARD_GETTERS.get(type);

            // Both tables are keyed by Type identity. Their getters produce the value of this exact Type.
            @SuppressWarnings("unchecked")
            final ColumnGetter<T> getter = (ColumnGetter<T>) (standard != null ? standard : cachedReader(COLUMN_GETTER_POOL, type, t -> t::get));
            return getter;
        }
    }

    /**
     * A utility class containing helpers and constants for column-specific operations.
     * This class organizes predefined {@link RowMapper} and {@link BiParametersSetter} instances
     * that target specific columns, primarily the first column ({@link ColumnOne}).
     *
     * <p>This is especially useful for queries that return a single column, such as
     * {@code SELECT count(*) FROM ...} or {@code SELECT name FROM ... WHERE id = ?}.</p>
     *
     * @see ColumnOne
     */
    public static final class Columns {
        /**
         * Private constructor to prevent instantiation of this utility class.
         */
        private Columns() {
            // utility class - prevent instantiation
        }

        /**
         * Provides predefined {@link RowMapper} and {@link BiParametersSetter} instances for
         * the first column of a {@code ResultSet} or the first parameter of an {@link AbstractQuery}.
         *
         * <p>This class is the primary entry point for single-column result extraction. It contains:</p>
         * <ul>
         *   <li>{@code GET_*} constants: {@link RowMapper} instances for extracting typed values from column 1
         *       (e.g., {@link #GET_INT}, {@link #GET_STRING}, {@link #GET_DATE}).</li>
         *   <li>{@code SET_*} constants: {@link BiParametersSetter} instances for binding typed values to parameter 1
         *       (e.g., {@link #SET_INT}, {@link #SET_STRING}, {@link #SET_DATE}).</li>
         *   <li>Factory methods: {@link #get(Class)}, {@link #set(Class)}, {@link #readJson(Class)}, {@link #readXml(Class)}
         *       for dynamic type-based mappers and setters.</li>
         * </ul>
         *
         * <p>The primitive-valued mappers, such as {@link #GET_INT}, {@link #GET_LONG} and {@link #GET_BOOLEAN}, return the
         * JDBC default value ({@code 0} or {@code false}) for SQL {@code NULL}; for example, a {@code NULL} {@code MAX(...)}
         * is read as {@code 0}. To preserve {@code null}, use a wrapper-type mapper such as {@code ColumnOne.get(Integer.class)}.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Extract a single integer value (e.g., count, max, sum)
         * com.landawn.abacus.util.u.Optional<Integer> count = countQuery.findOnlyOne(ColumnOne.GET_INT);
         *
         * // Extract a single string value
         * com.landawn.abacus.util.u.Optional<String> name = nameQuery.findOnlyOne(ColumnOne.GET_STRING);
         *
         * // Use a type-based mapper for custom types
         * RowMapper<LocalDate> mapper = ColumnOne.get(LocalDate.class);
         *
         * // Set a single parameter by type (settParameters accepts a setter over the query itself)
         * updateQuery.settParameters(userId, ColumnOne.SET_INT);
         * }</pre>
         *
         * @see ColumnGetter
         * @see RowMapper
         * @see BiParametersSetter
         */
        public static final class ColumnOne {
            /**
             * A {@code RowMapper} for getting a {@code boolean} value from the first column.
             */
            public static final RowMapper<Boolean> GET_BOOLEAN = rs -> rs.getBoolean(1);

            /**
             * A {@code RowMapper} for getting a {@code byte} value from the first column.
             */
            public static final RowMapper<Byte> GET_BYTE = rs -> rs.getByte(1);

            /**
             * A {@code RowMapper} for getting a {@code short} value from the first column.
             */
            public static final RowMapper<Short> GET_SHORT = rs -> rs.getShort(1);

            /**
             * A {@code RowMapper} for getting an {@code int} value from the first column.
             */
            public static final RowMapper<Integer> GET_INT = rs -> rs.getInt(1);

            /**
             * A {@code RowMapper} for getting a {@code long} value from the first column.
             */
            public static final RowMapper<Long> GET_LONG = rs -> rs.getLong(1);

            /**
             * A {@code RowMapper} for getting a {@code float} value from the first column.
             */
            public static final RowMapper<Float> GET_FLOAT = rs -> rs.getFloat(1);

            /**
             * A {@code RowMapper} for getting a {@code double} value from the first column.
             */
            public static final RowMapper<Double> GET_DOUBLE = rs -> rs.getDouble(1);

            /**
             * A {@code RowMapper} for getting a {@code BigDecimal} value from the first column.
             */
            public static final RowMapper<BigDecimal> GET_BIG_DECIMAL = rs -> rs.getBigDecimal(1);

            /**
             * A {@code RowMapper} for getting a {@code String} value from the first column.
             */
            public static final RowMapper<String> GET_STRING = rs -> rs.getString(1);

            /**
             * A {@code RowMapper} for getting a {@code java.sql.Date} value from the first column.
             */
            public static final RowMapper<Date> GET_DATE = rs -> rs.getDate(1);

            /**
             * A {@code RowMapper} for getting a {@code java.sql.Time} value from the first column.
             */
            public static final RowMapper<Time> GET_TIME = rs -> rs.getTime(1);

            /**
             * A {@code RowMapper} for getting a {@code java.sql.Timestamp} value from the first column.
             */
            public static final RowMapper<Timestamp> GET_TIMESTAMP = rs -> rs.getTimestamp(1);

            /**
             * A {@code RowMapper} for getting a {@code byte[]} value from the first column.
             */
            public static final RowMapper<byte[]> GET_BYTES = rs -> rs.getBytes(1);

            /**
             * A {@code RowMapper} for getting an {@code InputStream} from the first column.
             * Consume and close the stream while the current row remains available, before another
             * column is read or the cursor advances. Do not use it to return streams from materializing
             * methods such as {@code list} or {@code findFirst}, which close the result set.
             */
            public static final RowMapper<InputStream> GET_BINARY_STREAM = rs -> rs.getBinaryStream(1);

            /**
             * A {@code RowMapper} for getting a {@code Reader} from the first column.
             * Consume and close the reader while the current row remains available, before another
             * column is read or the cursor advances. Do not use it to return readers from materializing
             * methods such as {@code list} or {@code findFirst}, which close the result set.
             */
            public static final RowMapper<Reader> GET_CHARACTER_STREAM = rs -> rs.getCharacterStream(1);

            /**
             * A {@code RowMapper} for getting a {@code Blob} from the first column.
             * Free the returned {@code Blob} after use. Lists built by {@link ResultExtractor#toList(RowMapper)}, including
             * those of {@code listAllResultSets(RowMapper)} and the {@code CallableQuery} methods that return OUT parameters
             * with a {@code RowMapper}, release handles read by this mapper in rows that a failed read or close does not deliver.
             * So do the query methods {@code list}, {@code findFirst}, {@code findOnlyOne} and {@code stream} that take a {@code RowMapper}.
             */
            public static final RowMapper<Blob> GET_BLOB = (OwnedColumnReader<Blob>) rs -> rs.getBlob(1);

            /**
             * A {@code RowMapper} for getting a {@code Clob} from the first column.
             * Free the returned {@code Clob} after use. Handle ownership follows {@link #GET_BLOB}.
             */
            public static final RowMapper<Clob> GET_CLOB = (OwnedColumnReader<Clob>) rs -> rs.getClob(1);

            /**
             * A {@code RowMapper} for getting a value from the first column as a generic {@code Object},
             * read by {@link JdbcUtil#getColumnValue(ResultSet, int)}: a {@code Blob} is materialized as
             * {@code byte[]}, a {@code Clob} as {@code String}, and database-specific date/time values
             * (e.g., Oracle's {@code TIMESTAMP}) are converted to standard Java types; other values, such as
             * a {@code String}, {@code Number} or {@code Timestamp}, are returned as the driver reads them.
             * Free a returned {@code java.sql.Array} or {@code SQLXML} and close a returned {@code ResultSet}
             * after use. Handle ownership follows {@link #GET_BLOB}.
             */
            public static final RowMapper<Object> GET_OBJECT = (OwnedColumnReader<Object>) rs -> JdbcUtil.getColumnValue(rs, 1);

            /**
             * A {@code BiParametersSetter} for setting a {@code boolean} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, Boolean> SET_BOOLEAN = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setBoolean(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code byte} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, Byte> SET_BYTE = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setByte(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code short} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, Short> SET_SHORT = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setShort(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting an {@code int} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, Integer> SET_INT = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setInt(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code long} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, Long> SET_LONG = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setLong(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code float} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, Float> SET_FLOAT = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setFloat(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code double} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, Double> SET_DOUBLE = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setDouble(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code BigDecimal} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, BigDecimal> SET_BIG_DECIMAL = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setBigDecimal(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code String} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, String> SET_STRING = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setString(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code java.sql.Date} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, Date> SET_DATE = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setDate(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code java.sql.Time} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, Time> SET_TIME = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setTime(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code java.sql.Timestamp} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, Timestamp> SET_TIMESTAMP = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setTimestamp(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code java.util.Date} as a SQL DATE for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, java.util.Date> SET_JU_DATE = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setDate(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code java.util.Date} as a SQL TIME for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, java.util.Date> SET_JU_TIME = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setTime(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code java.util.Date} as a SQL TIMESTAMP for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, java.util.Date> SET_JU_TIMESTAMP = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setTimestamp(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code byte[]} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, byte[]> SET_BYTES = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setBytes(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting an {@code InputStream} for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, InputStream> SET_BINARY_STREAM = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setBinaryStream(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code Reader} for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, Reader> SET_CHARACTER_STREAM = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setCharacterStream(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code Blob} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, Blob> SET_BLOB = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setBlob(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting a {@code Clob} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, Clob> SET_CLOB = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setClob(1, x);
            };

            /**
             * A {@code BiParametersSetter} for setting an {@code Object} value for the first parameter.
             * It throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.
             */
            @SuppressWarnings("rawtypes")
            public static final BiParametersSetter<AbstractQuery, Object> SET_OBJECT = (preparedQuery, x) -> {
                N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                preparedQuery.setObject(1, x);
            };

            /**
             * Private constructor to prevent instantiation of this utility class.
             */
            private ColumnOne() {
                // utility class - prevent instantiation
            }

            /**
             * Read-only fast-path map from standard Abacus-common {@code Type} instances (keyed by identity) to the
             * matching predefined {@code GET_*} mappers. Excludes numeric/boolean wrapper types (which must preserve
             * SQL {@code NULL}) and {@code Object.class} (where {@link #get(Class)} returns raw {@code ResultSet.getObject(1)}
             * rather than {@link #GET_OBJECT}).
             */
            private static final Map<Type<?>, RowMapper<?>> STANDARD_MAPPERS = new IdentityHashMap<>(12);

            static {
                STANDARD_MAPPERS.put(N.typeOf(boolean.class), GET_BOOLEAN);
                STANDARD_MAPPERS.put(N.typeOf(byte.class), GET_BYTE);
                STANDARD_MAPPERS.put(N.typeOf(short.class), GET_SHORT);
                STANDARD_MAPPERS.put(N.typeOf(int.class), GET_INT);
                STANDARD_MAPPERS.put(N.typeOf(long.class), GET_LONG);
                STANDARD_MAPPERS.put(N.typeOf(float.class), GET_FLOAT);
                STANDARD_MAPPERS.put(N.typeOf(double.class), GET_DOUBLE);
                STANDARD_MAPPERS.put(N.typeOf(BigDecimal.class), GET_BIG_DECIMAL);
                STANDARD_MAPPERS.put(N.typeOf(String.class), GET_STRING);
                STANDARD_MAPPERS.put(N.typeOf(java.sql.Date.class), GET_DATE);
                STANDARD_MAPPERS.put(N.typeOf(java.sql.Time.class), GET_TIME);
                STANDARD_MAPPERS.put(N.typeOf(java.sql.Timestamp.class), GET_TIMESTAMP);
            }

            /**
             * Cache of shared {@code RowMapper} instances keyed by target type, used by {@code ColumnOne.get(Type)}
             * to reuse mappers for repeated lookups of the same type.
             */
            private static final WeakIdentityConcurrentMap<WeakReference<RowMapper<?>>> rowMapperPool = new WeakIdentityConcurrentMap<>();

            // The same Type can be resolved from a Class or supplied explicitly. Only the former transfers ownership.
            private static final WeakIdentityConcurrentMap<WeakReference<RowMapper<?>>> classMapperPool = new WeakIdentityConcurrentMap<>();

            /**
             * Returns the pre-defined {@link #GET_OBJECT} mapper cast to the caller's inferred type.
             * The runtime value is produced by {@link JdbcUtil#getColumnValue(ResultSet, int)},
             * including its driver-specific normalization; the generic type parameter {@code T} is unchecked.
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * RowMapper<Object> mapper = ColumnOne.getObject();
             * // The same shared GET_OBJECT instance is returned (cast to the inferred type).
             * boolean same = (mapper == ColumnOne.GET_OBJECT); // true
             * // Reads the first column of the current row as Object.
             * Object value = mapper.apply(resultSet); // returns e.g. "Alice"; throws SQLException
             * }</pre>
             *
             * @param <T> the inferred target type; unchecked at runtime
             * @return a {@code RowMapper} that extracts an {@code Object} from the first column
             */
            @SuppressWarnings("unchecked")
            public static <T> RowMapper<T> getObject() {
                return (RowMapper<T>) GET_OBJECT;
            }

            /**
             * Gets a {@code RowMapper} that extracts a value of the specified type from the first column.
             * Repeated calls for the same type share the mapper while it is in use. An unused mapper
             * may be garbage-collected and recreated on the next call.
             *
             * <p>The value is read by the abacus-common {@code Type} of {@code firstColumnType}. In particular,
             * {@code get(Object.class)} returns the driver's raw {@code ResultSet.getObject(1)} value (e.g. an
             * unmaterialized {@code Blob}/{@code Clob}), unlike {@link #getObject()} / {@link #GET_OBJECT}, which
             * normalize the value through {@link JdbcUtil#getColumnValue(ResultSet, int)}.</p>
             *
             * <p>As with {@link #GET_BLOB}, queries and list extractors release undelivered handles on failure.
             * Free returned JDBC arrays, LOBs and SQLXML after use and close returned result sets.</p>
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * // Returns a mapper that gets a String from column 1.
             * RowMapper<String> stringMapper = ColumnOne.get(String.class);
             * // Returns a mapper that gets an Integer from column 1.
             * RowMapper<Integer> intMapper = ColumnOne.get(Integer.class);
             * }</pre>
             *
             * @param <T> target type
             * @param firstColumnType the class of the value in the first column, must not be {@code null}
             * @return a {@code RowMapper} for the specified type.
             * @throws IllegalArgumentException if {@code firstColumnType} is {@code null}
             */
            public static <T> RowMapper<T> get(final Class<? extends T> firstColumnType) throws IllegalArgumentException {
                N.checkArgNotNull(firstColumnType, cs.firstColumnType);

                final Type<?> type = N.typeOf(firstColumnType);
                final RowMapper<?> standard = STANDARD_MAPPERS.get(type);
                @SuppressWarnings("unchecked")
                final RowMapper<T> mapper = (RowMapper<T>) (standard != null ? standard
                        : cachedReader(classMapperPool, type, t -> (OwnedColumnReader<Object>) rs -> t.get(rs, 1)));
                return mapper;
            }

            /**
             * Gets a {@code RowMapper} that extracts a value of the specified Abacus-common {@code Type}
             * from the first column.
             *
             * <p>Repeated calls with the same {@code Type} instance share a mapper while it is in use.
             * Distinct instances can define different JDBC conversions even when they compare equal.
             * Common primitive and reference JDBC types (for example {@code int} to {@link #GET_INT},
             * {@code String} to {@link #GET_STRING}) map directly to the predefined constants; wrapper types
             * and {@code Object} read through {@code Type.get(ResultSet, int)}.</p>
             *
             * <p>An explicit handler may return a borrowed JDBC handle. As with
             * {@link AbstractQuery#queryForSingleValue(Type)}, the handler remains responsible for it until delivery,
             * including when a later read or close fails. Use {@link #get(Class)} for automatic failure cleanup.</p>
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * Type<Integer> type = Type.of(Integer.class);
             * RowMapper<Integer> mapper = Jdbc.Columns.ColumnOne.get(type);
             * Integer value = mapper.apply(resultSet);
             * }</pre>
             *
             * @param <T> target type
             * @param type the {@code Type} of the value in the first column; must not be {@code null}
             * @return a {@code RowMapper} for the specified type
             * @throws IllegalArgumentException if {@code type} is {@code null}
             */
            public static <T> RowMapper<T> get(final Type<? extends T> type) throws IllegalArgumentException {
                N.checkArgNotNull(type, cs.type);

                final RowMapper<?> standard = STANDARD_MAPPERS.get(type);

                // Like queryForSingleValue(Type), an explicit handler may supply a borrowed handle.
                @SuppressWarnings("unchecked")
                final RowMapper<T> mapper = (RowMapper<T>) (standard != null ? standard : cachedReader(rowMapperPool, type, t -> rs -> t.get(rs, 1)));
                return mapper;
            }

            /**
             * Creates a {@code RowMapper} that reads a JSON string from the first column and deserializes it
             * into an object of the specified target type.
             *
             * <p>Deserialization happens when the returned mapper is applied, not when this method is called:
             * the mapper propagates a {@code ParsingException} if the first column's text is not valid JSON for
             * {@code targetType}, and an {@code UncheckedIOException} if a delegated value reader reports an
             * I/O failure while materializing a value. A SQL {@code NULL} column yields the default value of
             * {@code targetType}: {@code null}, except {@code 0}/{@code false} for a primitive type and an empty
             * instance for an optional or holder type. An empty string yields an empty array, collection, map or
             * character sequence for such a target type, and the default value otherwise.</p>
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * // Assumes column 1 contains a JSON string like '{"id":1, "name":"John"}'
             * RowMapper<User> userMapper = ColumnOne.readJson(User.class);
             * User user = preparedQuery.findFirst(userMapper).get();
             * }</pre>
             *
             * @param <T> target type
             * @param targetType the class to deserialize the JSON string into.
             * @return a {@code RowMapper} that performs JSON deserialization.
             * @throws IllegalArgumentException if {@code targetType} is {@code null}
             */
            public static <T> RowMapper<T> readJson(final Class<? extends T> targetType) throws IllegalArgumentException {
                N.checkArgNotNull(targetType, cs.targetType);

                return rs -> N.fromJson(rs.getString(1), targetType);
            }

            /**
             * Creates a {@code RowMapper} that reads an XML string from the first column and deserializes it
             * into an object of the specified target type.
             *
             * <p>Deserialization happens when the returned mapper is applied, not when this method is called:
             * the mapper propagates a {@code ParsingException} if the first column's text is not valid XML for
             * {@code targetType}, and an {@code UncheckedIOException} if a delegated value reader reports an
             * I/O failure while materializing a value. A SQL {@code NULL} or empty column yields the default value
             * of {@code targetType}: {@code null}, except {@code 0}/{@code false} for a primitive type and an empty
             * instance for an optional or holder type.</p>
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * // Assumes column 1 contains an XML string like '<user><id>1</id><name>John</name></user>'
             * RowMapper<User> userMapper = ColumnOne.readXml(User.class);
             * User user = preparedQuery.findFirst(userMapper).get();
             * }</pre>
             *
             * @param <T> target type
             * @param targetType the class to deserialize the XML string into.
             * @return a {@code RowMapper} that performs XML deserialization.
             * @throws IllegalArgumentException if {@code targetType} is {@code null}
             */
            public static <T> RowMapper<T> readXml(final Class<? extends T> targetType) throws IllegalArgumentException {
                N.checkArgNotNull(targetType, cs.targetType);

                return rs -> N.fromXml(rs.getString(1), targetType);
            }

            /**
             * Creates a {@code BiParametersSetter} for setting a value of the specified type as the first parameter
             * of an {@link AbstractQuery}.
             *
             * <p>The returned setter throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.</p>
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * BiParametersSetter<AbstractQuery, String> setter = ColumnOne.set(String.class);
             * // Binds "Bob" to the first parameter of the prepared query.
             * setter.accept(preparedQuery, "Bob"); // throws SQLException
             *
             * // Works for any type backed by an Abacus-common Type.
             * BiParametersSetter<AbstractQuery, Integer> intSetter = ColumnOne.set(Integer.class);
             * }</pre>
             *
             * @param <T> parameter type
             * @param type the class of the parameter, must not be {@code null}
             * @return a {@code BiParametersSetter} for the specified type.
             * @throws IllegalArgumentException if {@code type} is {@code null}
             */
            @SuppressWarnings("rawtypes")
            public static <T> BiParametersSetter<AbstractQuery, T> set(final Class<T> type) throws IllegalArgumentException {
                N.checkArgNotNull(type, cs.type);

                return set(N.typeOf(type));
            }

            /**
             * Creates a {@code BiParametersSetter} for setting a value of the specified Abacus-common {@code Type}
             * as the first parameter of an {@link AbstractQuery}.
             *
             * <p>The returned setter throws an {@link IllegalArgumentException} if the query passed to it is {@code null}.</p>
             *
             * <p><b>Usage Examples:</b></p>
             * <pre>{@code
             * Type<LocalDate> type = Type.of(LocalDate.class);
             * BiParametersSetter<AbstractQuery, LocalDate> setter = ColumnOne.set(type);
             * }</pre>
             *
             * @param <T> parameter type
             * @param type the {@code Type} of the parameter, must not be {@code null}
             * @return a {@code BiParametersSetter} for the specified type.
             * @throws IllegalArgumentException if {@code type} is {@code null}
             */
            @SuppressWarnings({ "rawtypes", "unchecked" })
            public static <T> BiParametersSetter<AbstractQuery, T> set(final Type<T> type) throws IllegalArgumentException {
                N.checkArgNotNull(type, cs.type);

                return (preparedQuery, x) -> {
                    N.checkArgNotNull(preparedQuery, cs.preparedQuery);
                    preparedQuery.setObject(1, x, type);
                };
            }

        }
    }

    /**
     * Immutable descriptor of a JDBC {@code OUT} parameter for a stored procedure or function call.
     * It records how the parameter is addressed and the SQL metadata used to register and retrieve it.
     *
     * <p>An {@code OutParam} does not register itself with a {@link CallableStatement}.
     * {@link CallableQuery#registerOutParameter(int, int)} and its overloads register the parameter and
     * create the corresponding descriptor automatically. Construct descriptors directly when calling
     * {@link JdbcUtil#getOutParameters(CallableStatement, List)} for a statement whose output parameters
     * were registered through the JDBC API.</p>
     *
     * <p><b>Addressing:</b> a positive {@link #parameterIndex()} identifies an index-based parameter;
     * otherwise {@link #parameterName()} identifies a name-based parameter. JDBC indexes are 1-based.
     * Exactly one form should identify a usable descriptor. The canonical constructor intentionally
     * performs no validation, so prefer {@link #of(int, int)} or {@link #of(String, int)} for descriptors
     * that do not require a scale or database-specific type name.</p>
     *
     * <p><b>SQL metadata:</b> {@link #sqlType()} is a JDBC SQL type code, including vendor-specific codes,
     * and must match the type
     * used during registration. {@link #scale()} corresponds to the scale-bearing
     * {@code registerOutParameter} overloads for numeric values. {@link #typeName()} corresponds to the
     * type-name overloads used for user-defined or database-specific SQL types.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OutParam count = OutParam.of(2, Types.INTEGER);
     * stmt.registerOutParameter(count.parameterIndex(), count.sqlType());
     *
     * OutParam status = OutParam.of(3, Types.VARCHAR);
     * stmt.registerOutParameter(status.parameterIndex(), status.sqlType());
     *
     * boolean hasResultSet = stmt.execute();
     * // Consume all results before reading output parameters.
     * while (true) {
     *     if (hasResultSet) {
     *         ResultSet rs = stmt.getResultSet();
     *         while (rs.next()) {
     *             // read to the end (not needed by this example); getMoreResults() closes it
     *         }
     *     } else if (stmt.getUpdateCount() == -1) {
     *         break;
     *     }
     *     hasResultSet = stmt.getMoreResults();
     * }
     *
     * OutParamResult values = JdbcUtil.getOutParameters(stmt, List.of(count, status));
     * Integer rowCount = values.getOutParamValue(2);
     * String resultStatus = values.getOutParamValue(3);
     *
     * // Name-based descriptor, for a statement whose parameters are all addressed by name
     * // (JDBC does not allow mixing parameter names and indexes in one statement):
     * OutParam namedStatus = OutParam.of("status", Types.VARCHAR);
     * // ... namedStmt.registerOutParameter(namedStatus.parameterName(), namedStatus.sqlType());
     * // ... JdbcUtil.getOutParameters(namedStmt, List.of(namedStatus)).getOutParamValue("status");
     *
     * // Descriptor matching registerOutParameter(4, Types.DECIMAL, 2)
     * OutParam amount = new OutParam(4, null, Types.DECIMAL, null, 2);
     * }</pre>
     *
     * @param parameterIndex the 1-based parameter index for index-based access; non-positive for name-based access
     *        ({@code -1} in the descriptors created by {@link #of(String, int)} and {@link CallableQuery})
     * @param parameterName the parameter name for name-based access; normally {@code null} for index-based access
     * @param sqlType the JDBC SQL type code, normally a constant from {@link Types}
     * @param typeName the database-specific SQL type name, or {@code null} when the type-name overload was not used
     * @param scale the numeric scale supplied during registration; {@code -1} in the descriptors created by
     *        {@link #of(int, int)}, {@link #of(String, int)} and {@link CallableQuery} when no scale was supplied
     * @see CallableStatement#registerOutParameter(int, int)
     * @see CallableStatement#registerOutParameter(String, int)
     * @see OutParamResult
     */
    public record OutParam(int parameterIndex, String parameterName, int sqlType, String typeName, int scale) {

        // What CallableQuery.registerOutParameter records for a name-based parameter and for a registration without a scale.
        // The factories use the same values, so that a descriptor equals the one recorded for the same registration.
        private static final int NO_INDEX = -1;
        private static final int NO_SCALE = -1;

        /**
         * Creates an output-parameter descriptor without validating the addressing or SQL metadata.
         * Prefer {@link #of(int, int)} or {@link #of(String, int)} for simple index- or name-based descriptors.
         *
         * @param parameterIndex the 1-based parameter index, or a non-positive value for name-based access
         * @param parameterName the parameter name for name-based access, or {@code null} for index-based access
         * @param sqlType the JDBC SQL type code
         * @param typeName the database-specific SQL type name, or {@code null} if it was not supplied
         * @param scale the registered numeric scale, or {@code -1} if it was not supplied
         */
        public OutParam {
        }

        /**
         * Creates a validated index-based output-parameter descriptor with no type name and no scale ({@code -1}).
         * It equals the descriptor {@link CallableQuery#registerOutParameter(int, int)} records for the same
         * index and SQL type.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * OutParam idOut = OutParam.of(1, Types.INTEGER);
         * int index = idOut.parameterIndex();  // 1
         * int type = idOut.sqlType();          // Types.INTEGER
         * String name = idOut.parameterName(); // null
         * int scale = idOut.scale();           // -1: no scale
         *
         * // parameterIndex is 1-based and must be greater than 0.
         * OutParam bad = OutParam.of(0, Types.INTEGER); // throws IllegalArgumentException
         * }</pre>
         *
         * @param parameterIndex the 1-based parameter index; must be greater than zero
         * @param sqlType the JDBC SQL type code, normally a constant from {@link Types}
         * @return a new index-based descriptor
         * @throws IllegalArgumentException if {@code parameterIndex} is not positive
         * @see CallableStatement#registerOutParameter(int, int)
         */
        public static OutParam of(int parameterIndex, int sqlType) throws IllegalArgumentException {
            N.checkArgument(parameterIndex > 0, "'parameterIndex' must be greater than 0 (1-based), but was: %s", parameterIndex);
            return new OutParam(parameterIndex, null, sqlType, null, NO_SCALE);
        }

        /**
         * Creates a validated name-based output-parameter descriptor with no index ({@code -1}), no type name and
         * no scale ({@code -1}). It equals the descriptor {@link CallableQuery#registerOutParameter(String, int)}
         * records for the same name and SQL type.
         * Named parameters require support from the JDBC driver and stored procedure.
         *
         * <p><b>Usage Example:</b></p>
         * <pre>{@code
         * OutParam status = OutParam.of("status", Types.VARCHAR);
         * String name = status.parameterName(); // "status"
         * int index = status.parameterIndex();  // -1: name-based access
         * }</pre>
         *
         * @param parameterName the parameter name; must not be {@code null} or empty
         * @param sqlType the JDBC SQL type code, normally a constant from {@link Types}
         * @return a new name-based descriptor
         * @throws IllegalArgumentException if {@code parameterName} is {@code null} or empty
         * @see CallableStatement#registerOutParameter(String, int)
         */
        public static OutParam of(String parameterName, int sqlType) throws IllegalArgumentException {
            N.checkArgNotEmpty(parameterName, cs.parameterName);

            return new OutParam(NO_INDEX, parameterName, sqlType, null, NO_SCALE);
        }
    }

    /**
     * A container for the values of output parameters produced by a stored procedure
     * execution. Values can be retrieved by their 1-based parameter index or by parameter name,
     * depending on how the underlying {@link OutParam} was registered.
     *
     * <p>This type is not directly instantiable by callers; instances are produced by
     * {@link CallableQuery#executeAndGetOutParameters()} and related methods, or by
     * {@link JdbcUtil#getOutParameters(CallableStatement, List)}.</p>
     *
     * <p>The result owns no statement or cursor. The caller must release any returned
     * {@link java.sql.Array} or {@link java.sql.SQLXML} handle with {@code free()} after use.
     * This includes handles in the cells of a cursor returned as a {@link Dataset}.
     * Retrieving the same output again returns the same handle.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // After executing a stored procedure with output parameters
     * OutParamResult result = callableQuery.executeAndGetOutParameters();
     *
     * // If registered by index
     * Integer id = result.getOutParamValue(1);
     *
     * // For a separate call using named parameters
     * OutParamResult namedResult = namedCall.executeAndGetOutParameters();
     * String name = namedResult.getOutParamValue("result_name");
     * }</pre>
     *
     * @see OutParam
     */
    @EqualsAndHashCode
    @ToString
    public static final class OutParamResult {
        /**
         * The unmodifiable output parameter definitions; a defensive copy of the list passed to the constructor.
         */
        private final List<OutParam> outParams;
        /**
         * The unmodifiable retrieved output parameter values, keyed by parameter index or name.
         */
        private final Map<Object, Object> outParamValues;

        /**
         * Constructs an {@code OutParamResult} with the specified output parameters and their values.
         *
         * @param outParams the list of {@code OutParam} definitions.
         * @param outParamValues a map of output parameter values, keyed by index or name.
         */
        OutParamResult(final List<OutParam> outParams, final Map<Object, Object> outParamValues) {
            this(N.isEmpty(outParams) ? ImmutableList.empty() : ImmutableList.wrap(new ArrayList<>(outParams)),
                    N.isEmpty(outParamValues) ? ImmutableMap.empty() : ImmutableMap.wrap(new LinkedHashMap<>(outParamValues)));
        }

        private OutParamResult(final ImmutableList<OutParam> outParams, final ImmutableMap<Object, Object> outParamValues) {
            this.outParams = outParams;
            this.outParamValues = outParamValues;
        }

        /** Takes ownership of both private snapshots assembled by JdbcUtil. Neither collection may be modified afterwards. */
        static OutParamResult fromSnapshot(final List<OutParam> definitions, final Map<Object, Object> values) {
            return new OutParamResult(ImmutableList.wrap(definitions), ImmutableMap.wrap(values));
        }

        /**
         * Retrieves the value of an output parameter by its 1-based index. A parameter registered by name cannot be
         * retrieved by index.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * OutParamResult result = callableQuery.executeAndGetOutParameters();
         * Integer id = result.getOutParamValue(1);   // returns the value registered at index 1 (or null for SQL NULL)
         * Object none = result.getOutParamValue(99); // returns null (no value at index 99)
         * }</pre>
         *
         * @param <T> the expected JDBC value type. The caller chooses a compatible type and no conversion is performed.
         * @param parameterIndex the 1-based index of the parameter.
         * @return the parameter value, cast to type {@code T}. May be {@code null}.
         */
        public <T> T getOutParamValue(final int parameterIndex) {
            return outParamValue(parameterIndex);
        }

        /**
         * Retrieves the value of an output parameter by its name. The name must equal the name the parameter was
         * registered with (case-sensitive); a parameter registered by index cannot be retrieved by name.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * OutParamResult result = callableQuery.executeAndGetOutParameters();
         * String name = result.getOutParamValue("result_name"); // returns the value registered under "result_name"
         * Object none = result.getOutParamValue("unknown");     // returns null (no such name)
         * }</pre>
         *
         * @param <T> the expected JDBC value type. The caller chooses a compatible type and no conversion is performed.
         * @param parameterName the name of the parameter.
         * @return the parameter value, cast to type {@code T}. May be {@code null}.
         */
        public <T> T getOutParamValue(final String parameterName) {
            return outParamValue(parameterName);
        }

        // Indexed and named getters infer T from the caller. Neither accepts a runtime type token.
        @SuppressWarnings("unchecked")
        private <T> T outParamValue(final Object key) {
            return (T) outParamValues.get(key);
        }

        /**
         * Returns a map containing all output parameter values. The keys of the map are
         * either the parameter index ({@code Integer}) or name ({@code String}).
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * OutParamResult result = callableQuery.executeAndGetOutParameters();
         * Map<Object, Object> all = result.getOutParamValues();
         * Object byIndex = all.get(1);             // value keyed by 1-based index
         * Object byName = all.get("result_name");  // value keyed by parameter name
         * }</pre>
         *
         * @return an unmodifiable snapshot of the map of all output parameter values.
         */
        public Map<Object, Object> getOutParamValues() {
            return outParamValues;
        }

        /**
         * Returns the list of {@link OutParam} definitions that were used to register the output parameters.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * OutParamResult result = callableQuery.executeAndGetOutParameters();
         * List<OutParam> defs = result.getOutParams();
         * int size = defs.size();                           // number of registered out-parameters
         * int firstIndex = defs.get(0).parameterIndex(); // 1-based index of the first out-param
         * }</pre>
         *
         * @return an unmodifiable snapshot of the definitions in registration order, including repeated
         *         registrations. Changes made while reading the outputs or afterwards do not alter the snapshot.
         */
        public List<OutParam> getOutParams() {
            return outParams;
        }
    }

    /**
     * A handler interface for intercepting method invocations on DAO proxies, similar to an Aspect-Oriented
     * Programming (AOP) interceptor. It allows for executing custom logic before and after a DAO method is called.
     *
     * <p>Both {@link #beforeInvoke} and {@link #afterInvoke} have empty default implementations, so
     * implementations only need to override the hooks they care about.</p>
     *
     * <p>Implementations should be thread-safe if the same handler instance is registered against
     * multiple DAO proxies or invoked concurrently.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Handler<UserDao> loggingHandler = new Handler<>() {
     *     public void beforeInvoke(UserDao proxy, Object[] args,
     *             Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
     *         System.out.println("Calling method: " + methodSignature._1.getName());
     *     }
     *     public void afterInvoke(Object result, UserDao proxy, Object[] args,
     *             Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
     *         System.out.println("Method returned: " + result);
     *     }
     * };
     * }</pre>
     *
     * @param <P> DAO proxy type
     * @see HandlerFactory
     */
    @Beta
    public interface Handler<P> {
        /**
         * This method is invoked before the actual DAO method is called. It can be used for
         * logging, argument validation, or security checks. It is not suited to starting a transaction:
         * {@link #afterInvoke} is not told whether the DAO method failed, so it cannot choose between
         * commit and rollback.
         *
         * @param proxy the proxy instance on which the method was invoked.
         * @param args the arguments passed to the method.
         * @param methodSignature a tuple containing the {@code Method} object, a list of parameter types, and the return type.
         */
        @SuppressWarnings("unused")
        default void beforeInvoke(final P proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            // empty action.
        }

        /**
         * This method is invoked after the DAO method completes, whether successfully or with an exception.
         * Handlers are invoked in the reverse order of their {@link #beforeInvoke} calls; if this
         * handler's {@code beforeInvoke} did not complete normally (because it threw, or an earlier handler's
         * {@code beforeInvoke} threw) then {@code afterInvoke} is not invoked for it. If any {@code beforeInvoke}
         * throws, the DAO method itself is not invoked. It can be used for inspecting results, logging, or resource cleanup.
         * The DAO identifies the original stream, query, JDBC handles and procedure outputs before
         * calling handlers. If a handler fails, the DAO releases undelivered resources it created,
         * even if a handler replaced an argument or a cell in a generated query result. A handle
         * identical to an input bound by the generated query remains caller-owned.
         * The handler remains responsible for any replacement it introduces. On success, a handler that removes
         * a live handle from the result must arrange for its release.
         *
         * <p>Exceptions thrown from this method are logged and attached as suppressed exceptions to any primary
         * failure from the DAO method itself, except a {@code VirtualMachineError}, which propagates with that failure
         * attached to it as suppressed; if the DAO method completed normally, the first such exception is propagated to
         * the caller (a later {@code VirtualMachineError} instead, with the first one suppressed). An undeclared
         * {@code InterruptedException} that ends up suppressed re-sets the thread's interrupt flag.</p>
         *
         * @param result the value returned by the method. Will be {@code null} if the method's return type is
         *               {@code void}, if the method threw an exception (in which case the throwable is not
         *               surfaced here), or if the method was not invoked because a {@code beforeInvoke} call threw.
         * @param proxy the proxy instance on which the method was invoked.
         * @param args the arguments passed to the method.
         * @param methodSignature a tuple containing the {@code Method} object, a list of parameter types, and the return type.
         */
        @SuppressWarnings("unused")
        default void afterInvoke(final Object result, final P proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            // empty action.
        }
    }

    /**
     * A factory for creating and managing {@link Handler} instances. It provides a central registry
     * for handlers and supports integration with the Spring Framework's application context.
     *
     * <p>Handlers can be registered manually via {@link #register(Handler)} or retrieved from
     * the Spring application context if available. The factory also provides convenience methods
     * to create handlers from lambda expressions.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Create a handler with before/after actions
     * Handler<UserDao> handler = HandlerFactory.create(
     *     (proxy, args, sig) -> System.out.println("Before: " + sig._1.getName()),
     *     (result, proxy, args, sig) -> System.out.println("After: " + result)
     * );
     *
     * // Register and retrieve a handler by class
     * HandlerFactory.register(myHandler);
     * Handler<?> h = HandlerFactory.get(MyHandler.class);
     * }</pre>
     *
     * @see Handler
     */
    public static final class HandlerFactory {

        /**
         * Shared no-op {@code Handler} instance; performs no action before or after a DAO method invocation.
         */
        @SuppressWarnings("rawtypes")
        static final Handler EMPTY = new Handler() {
            // Do nothing.
        };

        private static final String EMPTY_HANDLER_INTERFACE_QUALIFIER = ClassUtil.getCanonicalClassName(Handler.class);
        private static final String EMPTY_HANDLER_CLASS_QUALIFIER = ClassUtil.getClassName(EMPTY.getClass());

        /**
         * Registry of explicitly registered {@code Handler} instances keyed by qualifier (canonical class name).
         */
        private static final Map<String, Handler<?>> handlerPool = new ConcurrentHashMap<>();
        /**
         * The Spring application context ({@link SpringApplicationContext}) used to look up handlers as beans, or {@code null}
         * when Spring is not available on the classpath. Declared as {@code Object}: a field of a type that implements Spring
         * interfaces would make reflection over this class ({@code getDeclaredFields()}) fail without Spring.
         */
        private static final Object springAppContext;

        static {
            handlerPool.put(EMPTY_HANDLER_INTERFACE_QUALIFIER, EMPTY);
            handlerPool.put(EMPTY_HANDLER_CLASS_QUALIFIER, EMPTY);

            SpringApplicationContext tmp = null;

            try {
                tmp = new SpringApplicationContext();
            } catch (final Exception | LinkageError e) {
                JdbcFailures.restoreInterruptIfInterrupted(e);
                // ignore.
            }

            springAppContext = tmp;
        }

        /**
         * Registers a handler under its canonical class name, or {@link Class#getName()} for a
         * class without a canonical name. An existing registration returns {@code false}
         * without invoking the constructor. Otherwise the class must have an accessible no-argument
         * constructor. Concurrent callers may construct more than one instance, but registration is atomic.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * boolean registered = HandlerFactory.register(MyHandler.class); // returns true if newly registered
         * boolean again = HandlerFactory.register(MyHandler.class);      // returns false (already registered)
         *
         * HandlerFactory.register((Class<? extends Handler<?>>) null); // throws IllegalArgumentException
         * }</pre>
         *
         * @param handlerClass the handler class to instantiate and register.
         * @return {@code true} if the handler was registered successfully, {@code false} if a handler with the same qualifier already exists.
         * @throws IllegalArgumentException if {@code handlerClass} is {@code null}, or construction is needed and the class
         *         is abstract or lacks a required constructor.
         * @throws RuntimeException if reflective construction is inaccessible or the constructor fails.
         */
        public static boolean register(final Class<? extends Handler<?>> handlerClass) throws IllegalArgumentException, RuntimeException {
            N.checkArgNotNull(handlerClass, cs.handlerClass);

            final String qualifier = ClassUtil.getCanonicalClassName(handlerClass);
            // A constructor can itself register a handler. Construct outside the registry lock and
            // let register's putIfAbsent resolve any registration made after this check.
            return !handlerPool.containsKey(qualifier) && register(qualifier, N.newInstance(handlerClass));
        }

        /**
         * Registers a handler instance. The handler is registered using its canonical class name as the qualifier, or its
         * {@link Class#getName()} when the class has no canonical name (for example an anonymous class).
         *
         * <p>Because the qualifier is derived from the class, all handlers returned by the same factory method
         * (for example {@link #create(Throwables.TriConsumer, Throwables.QuadConsumer)}) share one qualifier: only the
         * first of them is registered by this method, and later ones return {@code false}. Use
         * {@link #register(String, Handler)} when an explicit, stable qualifier is required.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Handler<MyDao> handler = new MyHandler();
         * boolean registered = HandlerFactory.register(handler);    // returns true if newly registered
         * boolean again = HandlerFactory.register(new MyHandler()); // returns false (same qualifier already present)
         *
         * HandlerFactory.register((Handler<?>) null); // throws IllegalArgumentException
         * }</pre>
         *
         * @param handler the handler instance to register.
         * @return {@code true} if the handler was registered successfully, {@code false} if a handler with the same qualifier already exists.
         * @throws IllegalArgumentException if {@code handler} is {@code null}.
         */
        public static boolean register(final Handler<?> handler) throws IllegalArgumentException {
            N.checkArgNotNull(handler, cs.handler);

            return register(ClassUtil.getCanonicalClassName(handler.getClass()), handler);
        }

        /**
         * Registers a handler instance with a specific qualifier string.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Handler<MyDao> handler = new MyHandler();
         * boolean registered = HandlerFactory.register("myHandler", handler);    // returns true if newly registered
         * boolean again = HandlerFactory.register("myHandler", new MyHandler()); // returns false (qualifier already present)
         *
         * HandlerFactory.register("", handler); // throws IllegalArgumentException (empty qualifier)
         * }</pre>
         *
         * @param qualifier the unique identifier for the handler.
         * @param handler the handler instance to register.
         * @return {@code true} if the handler was registered successfully, {@code false} if a handler with the same qualifier already exists.
         * @throws IllegalArgumentException if {@code qualifier} is {@code null} or empty, or {@code handler} is {@code null}.
         */
        public static boolean register(final String qualifier, final Handler<?> handler) throws IllegalArgumentException {
            N.checkArgNotEmpty(qualifier, cs.qualifier);
            N.checkArgNotNull(handler, cs.handler);

            return handlerPool.putIfAbsent(qualifier, handler) == null;
        }

        /**
         * Unregisters a previously registered handler by its qualifier.
         *
         * <p>Built-in empty handler registrations cannot be removed and return {@code false}.
         * Spring-managed beans that were not explicitly registered are unaffected.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * HandlerFactory.register("myHandler", new MyHandler());
         * boolean removed = HandlerFactory.unregister("myHandler"); // returns true
         * boolean again = HandlerFactory.unregister("myHandler");   // returns false
         *
         * HandlerFactory.unregister(""); // throws IllegalArgumentException (empty qualifier)
         * }</pre>
         *
         * @param qualifier the unique identifier of the handler to unregister.
         * @return {@code true} if a registered handler for {@code qualifier} was removed, {@code false} if no removable handler was registered under {@code qualifier}.
         * @throws IllegalArgumentException if {@code qualifier} is {@code null} or empty.
         */
        public static boolean unregister(final String qualifier) throws IllegalArgumentException {
            N.checkArgNotEmpty(qualifier, cs.qualifier);

            // WHY: Built-in no-op handler entries are permanent defaults used by DAO proxy resolution
            // (e.g., an @Handler whose impl names Jdbc.Handler.class itself); refusing removal preserves them.
            if (EMPTY_HANDLER_INTERFACE_QUALIFIER.equals(qualifier) || EMPTY_HANDLER_CLASS_QUALIFIER.equals(qualifier)) {
                return false;
            }

            return handlerPool.remove(qualifier) != null;
        }

        /**
         * Unregisters a previously registered handler by its class, using the class's canonical name (or
         * {@link Class#getName()} when it has no canonical name) as the qualifier.
         *
         * <p>Built-in empty handler registrations (such as {@link Handler}{@code .class}) cannot be removed and
         * return {@code false}. Spring-managed beans that were not explicitly registered are unaffected.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * HandlerFactory.register(new MyHandler());
         * boolean removed = HandlerFactory.unregister(MyHandler.class); // returns true
         * boolean again = HandlerFactory.unregister(MyHandler.class);   // returns false
         *
         * HandlerFactory.unregister((Class<? extends Handler<?>>) null); // throws IllegalArgumentException
         * }</pre>
         *
         * @param handlerClass the class of the handler to unregister.
         * @return {@code true} if a registered handler for {@code handlerClass} was removed, {@code false} if no removable handler was registered for it.
         * @throws IllegalArgumentException if {@code handlerClass} is {@code null}.
         */
        public static boolean unregister(final Class<? extends Handler<?>> handlerClass) throws IllegalArgumentException {
            N.checkArgNotNull(handlerClass, cs.handlerClass);

            return unregister(ClassUtil.getCanonicalClassName(handlerClass));
        }

        /**
         * Retrieves a handler by its qualifier. It first checks the internal registry, and if not found,
         * it attempts to retrieve it from the Spring application context if available.
         *
         * <p>Spring-resolved handlers retain their Spring scope and lifecycle and are not stored in the
         * process-wide registry. An explicitly registered handler takes precedence, including when
         * registration races with the Spring lookup.</p>
         *
         * <p>A failed Spring lookup counts as "not found". If it failed for any other reason than a missing bean, such as a
         * bean that cannot be created, a warning with the cause is logged.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * HandlerFactory.register("myHandler", new MyHandler());
         * Handler<?> h = HandlerFactory.get("myHandler");          // returns the registered handler
         * Handler<?> none = HandlerFactory.get("no.such.Handler"); // returns null (not registered, no Spring bean)
         *
         * HandlerFactory.get(""); // throws IllegalArgumentException (empty qualifier)
         * }</pre>
         *
         * @param qualifier the unique identifier for the handler.
         * @return the handler instance, or {@code null} if not found.
         * @throws IllegalArgumentException if {@code qualifier} is {@code null} or empty.
         */
        public static Handler<?> get(final String qualifier) throws IllegalArgumentException { //NOSONAR
            N.checkArgNotEmpty(qualifier, cs.qualifier);

            return get(qualifier, null);
        }

        private static Handler<?> get(final String qualifier, final Throwable typeLookupFailure) {
            Handler<?> result = handlerPool.get(qualifier);

            if (result != null || springAppContext == null || !((SpringApplicationContext) springAppContext).hasApplicationContext()) {
                return result;
            }

            Throwable failure = typeLookupFailure;

            try {
                final Object bean = ((SpringApplicationContext) springAppContext).getBean(qualifier);

                if (bean instanceof Handler) {
                    // Spring owns the bean's scope and destruction. Caching it here would retain
                    // a stopped application's beans and reuse them after context replacement.
                    result = (Handler<?>) bean;
                }
            } catch (final Exception | LinkageError e) {
                JdbcFailures.restoreInterruptIfInterrupted(e);
                // Spring lookup is optional; the registry is rechecked below in case registration raced with it.
                if (failure == null && !SpringApplicationContext.isNoSuchBean(e)) {
                    failure = e;
                }
            }

            // A registration may have won while Spring lookup was in progress, including while a
            // failing lookup was unwinding through the catch block.
            final Handler<?> registeredHandler = handlerPool.get(qualifier);
            if (registeredHandler != null) {
                return registeredHandler;
            }

            if (result == null && failure != null) {
                // The caller now treats the handler as absent. getOrCreate(Class) even registers an instance that Spring
                // has not injected, so do not hide that a bean definition exists but cannot be used.
                final Throwable cause = failure;
                JdbcUtil.logSafely(() -> JdbcUtil.logger.warn(cause, "Failed to look up handler {} in the Spring application context", qualifier));
            }
            return result;
        }

        /**
         * Retrieves a handler by its class. It first checks the internal registry using the class's
         * canonical name as the qualifier. If not found, it attempts to retrieve it from the Spring
         * application context.
         *
         * <p>Spring-resolved handlers retain their Spring scope and lifecycle and are not stored in the
         * process-wide registry. An explicitly registered handler takes precedence, including when
         * registration races with the Spring lookup.</p>
         *
         * <p>A failed lookup by type falls back to the bean named like the class. If neither supplies a handler and a lookup failed
         * for any other reason than a missing bean, such as several beans of the type or a bean that cannot be created, a
         * warning with the cause is logged and the handler counts as "not found".</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * HandlerFactory.register(new MyHandler());
         * Handler<?> h = HandlerFactory.get(MyHandler.class);              // returns the registered handler
         * Handler<?> none = HandlerFactory.get(UnregisteredHandler.class); // returns null (not registered, no Spring bean)
         *
         * HandlerFactory.get((Class<? extends Handler<?>>) null); // throws IllegalArgumentException
         * }</pre>
         *
         * @param handlerClass the class of the handler to retrieve.
         * @return the handler instance, or {@code null} if not found.
         * @throws IllegalArgumentException if {@code handlerClass} is {@code null}.
         */
        public static Handler<?> get(final Class<? extends Handler<?>> handlerClass) throws IllegalArgumentException { //NOSONAR
            N.checkArgNotNull(handlerClass, cs.handlerClass);

            final String qualifier = ClassUtil.getCanonicalClassName(handlerClass);

            Handler<?> result = handlerPool.get(qualifier);

            if (result != null || springAppContext == null || !((SpringApplicationContext) springAppContext).hasApplicationContext()) {
                return result;
            }

            Throwable failure = null;

            try {
                result = ((SpringApplicationContext) springAppContext).getBean(handlerClass);
            } catch (final Exception | LinkageError e) {
                JdbcFailures.restoreInterruptIfInterrupted(e);
                // Fall back to lookup by qualifier, which reports this failure if it finds no handler either.
                failure = SpringApplicationContext.isNoSuchBean(e) ? null : e;
            }

            if (result == null) {
                // Rechecks the registry before and after looking for a bean of that name.
                return get(qualifier, failure);
            }

            // Recheck after Spring lookup for the same race covered by get(String).
            final Handler<?> registeredHandler = handlerPool.get(qualifier);
            return registeredHandler == null ? result : registeredHandler;
        }

        /**
         * Retrieves a handler by its class. If the handler is not found in the registry or Spring context,
         * a new instance is created, registered, and returned.
         *
         * <p>Spring-resolved handlers retain their configured scope; in particular, a prototype bean can
         * produce a distinct handler on each call without adding it to the registry.</p>
         *
         * <p>If Spring has a bean definition for the handler but cannot supply the bean, {@link #get(Class)} logs a warning, and
         * the new instance created here has none of its injected dependencies.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Handler<?> h = HandlerFactory.getOrCreate(MyHandler.class);    // creates, registers and returns a new instance
         * Handler<?> same = HandlerFactory.getOrCreate(MyHandler.class); // returns the same registered instance (h == same)
         *
         * HandlerFactory.getOrCreate((Class<? extends Handler<?>>) null); // throws IllegalArgumentException
         * }</pre>
         *
         * <p>Concurrent calls may construct more than one instance. Registration is atomic. If another
         * caller registers a handler for this qualifier first and it is still registered at insertion,
         * this method returns that handler. A later {@link #unregister(Class)} can remove it.</p>
         *
         * @param handlerClass the class of the handler to retrieve or create.
         * @return the existing, Spring-resolved or newly registered handler instance
         * @throws IllegalArgumentException if {@code handlerClass} is {@code null}, or if construction is needed and the class
         *         is abstract or lacks a required constructor.
         * @throws RuntimeException if construction is needed and reflective access or the constructor fails.
         */
        public static Handler<?> getOrCreate(final Class<? extends Handler<?>> handlerClass) throws IllegalArgumentException, RuntimeException { //NOSONAR
            final Handler<?> existing = get(handlerClass);
            if (existing != null) {
                return existing;
            }

            final Handler<?> candidate = N.newInstance(handlerClass);
            // Use the winner from the atomic insertion. A separate lookup could race with unregister()
            // and return a candidate that never entered the registry.
            final Handler<?> registered = handlerPool.putIfAbsent(ClassUtil.getCanonicalClassName(handlerClass), candidate);
            return registered == null ? candidate : registered;
        }

        /**
         * Creates a {@code Handler} with a custom action to be executed before method invocation.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Handler<UserDao> handler = HandlerFactory.createForBeforeInvoke(
         *     (proxy, args, sig) -> System.out.println("Before: " + sig._1.getName()));
         * // The handler's beforeInvoke runs the action; afterInvoke is a no-op.
         * handler.beforeInvoke(daoProxy, args, sig); // prints "Before: ..."
         *
         * HandlerFactory.createForBeforeInvoke((Throwables.TriConsumer<Object, Object[],
         *         Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, RuntimeException>) null); // throws IllegalArgumentException
         * }</pre>
         *
         * @param <T> proxy type
         * @param beforeInvokeAction the action to perform before the method is called.
         * @return a new {@code Handler} instance.
         * @throws IllegalArgumentException if {@code beforeInvokeAction} is {@code null}.
         */
        public static <T> Handler<T> createForBeforeInvoke(
                final Throwables.TriConsumer<? super T, Object[], Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, ? extends RuntimeException> beforeInvokeAction)
                throws IllegalArgumentException {
            N.checkArgNotNull(beforeInvokeAction, cs.beforeInvokeAction);

            return new Handler<>() {
                /**
                 * {@inheritDoc}
                 *
                 * @throws RuntimeException if the configured invocation action throws an exception.
                 */
                @Override
                public void beforeInvoke(final T targetObject, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature)
                        throws RuntimeException {
                    beforeInvokeAction.accept(targetObject, args, methodSignature);
                }
            };
        }

        /**
         * Creates a {@code Handler} with a custom action to be executed after method invocation.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Handler<UserDao> handler = HandlerFactory.createForAfterInvoke(
         *     (result, proxy, args, sig) -> System.out.println("After: " + result));
         * // The handler's afterInvoke runs the action; beforeInvoke is a no-op.
         * handler.afterInvoke(returnValue, daoProxy, args, sig); // prints "After: ..."
         *
         * HandlerFactory.createForAfterInvoke((Throwables.QuadConsumer<Object, Object, Object[],
         *         Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, RuntimeException>) null); // throws IllegalArgumentException
         * }</pre>
         *
         * @param <T> proxy type
         * @param afterInvokeAction the action to perform after the method completes (whether normally or with an exception).
         * @return a new {@code Handler} instance.
         * @throws IllegalArgumentException if {@code afterInvokeAction} is {@code null}.
         */
        public static <T> Handler<T> createForAfterInvoke(
                final Throwables.QuadConsumer<Object, ? super T, Object[], Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, ? extends RuntimeException> afterInvokeAction)
                throws IllegalArgumentException {
            N.checkArgNotNull(afterInvokeAction, cs.afterInvokeAction);

            return new Handler<>() {
                /**
                 * {@inheritDoc}
                 *
                 * @throws RuntimeException if the configured invocation action throws an exception.
                 */
                @Override
                public void afterInvoke(final Object result, final T targetObject, final Object[] args,
                        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) throws RuntimeException {

                    afterInvokeAction.accept(result, targetObject, args, methodSignature);
                }
            };
        }

        /**
         * Creates a {@code Handler} with custom actions to be executed both before and after method invocation.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Handler<UserDao> handler = HandlerFactory.create(
         *     (proxy, args, sig) -> System.out.println("Before: " + sig._1.getName()),
         *     (result, proxy, args, sig) -> System.out.println("After: " + result));
         * handler.beforeInvoke(daoProxy, args, sig);             // prints "Before: ..."
         * handler.afterInvoke(returnValue, daoProxy, args, sig); // prints "After: ..."
         *
         * // Both actions are required; passing null for either throws.
         * HandlerFactory.create((proxy, args, sig) -> {}, null); // throws IllegalArgumentException
         * }</pre>
         *
         * @param <T> proxy type
         * @param beforeInvokeAction the action to perform before the method is called.
         * @param afterInvokeAction the action to perform after the method completes (whether normally or with an exception).
         * @return a new {@code Handler} instance.
         * @throws IllegalArgumentException if {@code beforeInvokeAction} or {@code afterInvokeAction} is {@code null}.
         */
        public static <T> Handler<T> create(
                final Throwables.TriConsumer<? super T, Object[], Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, ? extends RuntimeException> beforeInvokeAction,
                final Throwables.QuadConsumer<Object, ? super T, Object[], Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, ? extends RuntimeException> afterInvokeAction)
                throws IllegalArgumentException {
            N.checkArgNotNull(beforeInvokeAction, cs.beforeInvokeAction);
            N.checkArgNotNull(afterInvokeAction, cs.afterInvokeAction);

            return new Handler<>() {
                /**
                 * {@inheritDoc}
                 *
                 * @throws RuntimeException if the configured invocation action throws an exception.
                 */
                @Override
                public void beforeInvoke(final T targetObject, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature)
                        throws RuntimeException {
                    beforeInvokeAction.accept(targetObject, args, methodSignature);
                }

                /**
                 * {@inheritDoc}
                 *
                 * @throws RuntimeException if the configured invocation action throws an exception.
                 */
                @Override
                public void afterInvoke(final Object result, final T targetObject, final Object[] args,
                        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) throws RuntimeException {

                    afterInvokeAction.accept(result, targetObject, args, methodSignature);
                }
            };
        }

        /**
         * Private constructor to prevent instantiation of this utility class.
         */
        private HandlerFactory() {
            // utility class - prevent instantiation.
        }
    }

    /**
     * An interface for caching the results of DAO method calls. Implementations can provide
     * various caching strategies (e.g., in-memory, distributed) to improve application performance.
     *
     * <p>The default cache key format is {@code fullMethodName#tableName#daoId#serializedParameters}.
     * For overloaded methods, {@code fullMethodName} includes the declared parameter types so that two overloads
     * can cache different results for the same serialized arguments.
     * {@code daoId} identifies the DAO proxy that made the call, and with it the DAO interface and the
     * {@code DataSource} the proxy was created with: a cache shared by several DAOs, such as the thread-local cache
     * of {@link JdbcUtil#openDaoCacheScope()} or one cache passed to several {@code createDao} calls, never returns a
     * result read through another DAO or {@code DataSource}. The segment between the first and the second {@code '#'}
     * is always the <i>encoded</i> table name; the built-in caches invalidate by it, so a write through any DAO sharing
     * the cache invalidates the entries of that table for all of them. The encoding keeps a {@code '#'} in a (delimited)
     * table name from splitting the key: every {@code '%'} is replaced by {@code "%25"}, then every {@code '#'} by
     * {@code "%23"}; a name with neither character is unchanged. A custom implementation that compares this segment
     * with a table name (in the keys passed to {@code put}/{@code get}/{@code update}, including the {@code #tableName#}
     * keys of {@link #update(String, Object, Object, Object[], Tuple3) update}) must encode that name the same way,
     * or decode the segment by replacing {@code "%23"} by {@code '#'}, then {@code "%25"} by {@code '%'}.
     * Arguments are serialized with Kryo when available,
     * otherwise with JSON. Treat the rest of the key as opaque; its DAO identity is assigned per proxy, and its
     * argument encoding can depend on the runtime classpath.</p>
     *
     * <p>The proxy gives custom cache callbacks a shallow copy of the argument array when there are
     * parameters. Replacing an array entry cannot change the values used by the query or a later
     * callback. Referenced objects can still be shared with the caller. Treat the arguments and
     * their contents as read-only.</p>
     *
     * <p>Two built-in implementations are provided:</p>
     * <ul>
     *   <li>{@link DefaultDaoCache} - uses a {@link KeyedObjectPool} with TTL and idle time-based eviction.</li>
     *   <li>Map-backed caches created via {@link #createByMap()}, {@link #createByMap(int)} or {@link #createByMap(Map)} - use a
     *       simple {@code Map} (defaulting to {@code ConcurrentHashMap}) without a size limit or automatic eviction.</li>
     * </ul>
     *
     * @see DefaultDaoCache
     * @see #createByMap()
     * @see #createByMap(Map)
     */
    public interface DaoCache {

        /**
         * Creates a {@code DaoCache} with a specified capacity and eviction delay, backed by a {@link DefaultDaoCache}
         * which uses a {@link KeyedObjectPool} for in-memory caching with TTL and idle time-based eviction.
         *
         * <p>The caller owns the returned cache. Its pool registers a JVM shutdown hook and, when {@code evictDelay} is
         * positive, runs a periodic eviction task; the hook closes the pool when the JVM exits, and {@link DefaultDaoCache#close()}
         * releases both earlier, once nothing uses the cache any more. A DAO proxy created with a cache stays registered in
         * the bounded DAO proxy pool (see {@link JdbcUtil#createDao(Class, javax.sql.DataSource)}) and keeps that cache:
         * closing the cache does not unregister the proxy, and its methods that read or invalidate the cache then fail
         * with {@link IllegalStateException}. Create such a cache and its DAOs once, for as long as the application uses
         * them, not per request or unit of work (each new cache instance registers another proxy):</p>
         * <pre>{@code
         * // At application startup:
         * Jdbc.DefaultDaoCache userCache = new Jdbc.DefaultDaoCache(1000, 3000);
         * UserDao userDao = JdbcUtil.createDao(UserDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(userCache).build());
         *
         * // At application shutdown (or when the application is undeployed), after the last use of userDao:
         * userCache.close();
         * }</pre>
         *
         * <p>{@code DaoCache} itself declares no {@code close()}: to close a cache before the JVM exits, hold it as a
         * {@link DefaultDaoCache}, which is {@link AutoCloseable}, as above.</p>
         *
         * @param capacity the maximum number of entries in the cache.
         * @param evictDelay the interval in milliseconds for the eviction scheduler to run; {@code 0} disables periodic eviction.
         * @return a new {@code DaoCache} instance.
         * @throws IllegalArgumentException if {@code capacity} or {@code evictDelay} is negative.
         * @throws IllegalStateException if JVM shutdown has begun and the backing pool cannot register its shutdown hook.
         */
        static DaoCache create(final int capacity, final long evictDelay) throws IllegalArgumentException, IllegalStateException {
            return new DefaultDaoCache(capacity, evictDelay);
        }

        /**
         * Creates a {@code DaoCache} backed by a {@code java.util.concurrent.ConcurrentHashMap}. This cache has no size
         * limit and does not perform automatic eviction: an entry stays until a write invalidates its table or
         * {@link #clear()} is called.
         *
         * @return a new {@code DaoCache} instance backed by a {@code ConcurrentHashMap}.
         */
        static DaoCache createByMap() {
            return new DaoCacheByMap();
        }

        /**
         * Creates a {@code DaoCache} backed by the provided {@code Map}. This allows for using custom
         * map implementations (e.g., {@code ConcurrentHashMap}) for caching.
         *
         * <p>The map is used directly, not copied: entries it already holds are served as cached results, and the
         * cache adds, removes and clears entries in it. Like {@link #createByMap()}, the cache does not evict entries.</p>
         *
         * <p>The provided map must be thread-safe (e.g., {@code ConcurrentHashMap}) if the DAO is
         * accessed concurrently, because the framework reads, writes, and invalidates entries from
         * whatever threads invoke the DAO methods.</p>
         *
         * @param map the map to use for caching.
         * @return a new {@code DaoCache} instance backed by the provided map.
         * @throws IllegalArgumentException if {@code map} is {@code null}.
         */
        static DaoCache createByMap(Map<String, Object> map) throws IllegalArgumentException {
            N.checkArgNotNull(map, cs.map);

            return new DaoCacheByMap(map);
        }

        /**
         * Creates a {@code DaoCache} backed by a {@code java.util.concurrent.ConcurrentHashMap} created with the
         * given initial capacity. The capacity only sizes the map: like {@link #createByMap()}, this cache has no size
         * limit and does not perform automatic eviction.
         *
         * @param capacity the initial capacity of the backing map.
         * @return a new {@code DaoCache} instance backed by a {@code ConcurrentHashMap}.
         * @throws IllegalArgumentException if {@code capacity} is negative.
         */
        static DaoCache createByMap(final int capacity) throws IllegalArgumentException {
            return new DaoCacheByMap(capacity);
        }

        /**
         * Retrieves a cached result. The implementation can use the provided parameters to customize
         * the cache key generation if needed.
         *
         * <p><b>Implementation Note:</b> This method MUST NOT modify the input arguments. A return value of
         * {@code null} is treated as a cache miss by the framework, so implementations should not store
         * {@code null} results.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * DaoCache cache = DaoCache.create(1000, 3000);
         * // defaultCacheKey format: fullMethodName#tableName#daoId#serializedParameters
         * Object hit = cache.get("com.example.UserDao.findById#users#UserDao@1#[1]", daoProxy, args, sig);
         * if (hit == null) {
         *     // cache miss: execute the query and populate the cache via put(...)
         * }
         * }</pre>
         *
         * @param defaultCacheKey the default cache key (fullMethodName#tableName#daoId#serializedParameters).
         * @param daoProxy the DAO proxy instance on which the method was called.
         * @param args the arguments used for the read. These can include shallow snapshots of collection
         *        and array parameters, including {@code @BindList} values, to keep cache keys and binding consistent.
         * @param methodSignature a tuple containing method metadata.
         * @return the cached result, or {@code null} if not found.
         */
        Object get(String defaultCacheKey, Object daoProxy, Object[] args, Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature);

        /**
         * Caches a result with default time-to-live (TTL) settings.
         *
         * <p><b>Implementation Note:</b> This method MUST NOT modify the input arguments. A {@code null} {@code result}
         * is typically rejected (and not cached), since {@code null} is indistinguishable from a cache miss in
         * {@link #get(String, Object, Object[], Tuple3)}.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * DaoCache cache = DaoCache.create(1000, 3000);
         * String key = "com.example.UserDao.findById#users#UserDao@1#[1]";
         * // Use the same key and invocation details for both operations.
         * boolean cached = cache.put(key, user, daoProxy, args, sig);
         * Object value = cache.get(key, daoProxy, args, sig);
         * }</pre>
         *
         * @param defaultCacheKey the default cache key.
         * @param result the method result to cache.
         * @param daoProxy the DAO proxy instance.
         * @param args the read arguments used for the cache lookup, including any captured selections.
         * @param methodSignature a tuple containing method metadata.
         * @return {@code true} if the result was cached successfully.
         */
        boolean put(String defaultCacheKey, Object result, Object daoProxy, Object[] args, Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature);

        /**
         * Caches a result with custom time-to-live (TTL) and idle time settings.
         *
         * <p><b>Implementation Note:</b> This method MUST NOT modify the input arguments. A {@code null} {@code result}
         * is typically rejected (and not cached). Whether {@code liveTime}/{@code maxIdleTime} are honored depends on
         * the implementation; map-backed caches created via {@link #createByMap()}, {@link #createByMap(int)} or
         * {@link #createByMap(Map)} ignore them, while {@link DefaultDaoCache} requires both to be positive.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * DaoCache cache = DaoCache.create(1000, 3000);
         * String key = "com.example.UserDao.findById#users#UserDao@1#[1]";
         * // Keep the result for at most 60 seconds and evict it after 10 seconds of inactivity.
         * boolean cached = cache.put(key, user, 60_000L, 10_000L, daoProxy, args, sig);
         * }</pre>
         *
         * @param defaultCacheKey the default cache key.
         * @param result the method result to cache.
         * @param liveTime the maximum time in milliseconds the entry should live in the cache.
         * @param maxIdleTime the maximum time in milliseconds the entry can remain idle before being evicted.
         * @param daoProxy the DAO proxy instance.
         * @param args the read arguments used for the cache lookup, including any captured selections.
         * @param methodSignature a tuple containing method metadata.
         * @return {@code true} if the result was cached successfully.
         */
        boolean put(String defaultCacheKey, Object result, final long liveTime, final long maxIdleTime, Object daoProxy, Object[] args,
                Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature);

        /**
         * Updates the cache after a data modification operation (e.g., insert, update, delete). This method
         * is responsible for invalidating or clearing cache entries that may be affected by the operation.
         *
         * <p><b>Implementation Note:</b> This method MUST NOT modify the input arguments. Typical implementations
         * invalidate every entry whose key references the affected table (parsed from {@code defaultCacheKey}), or
         * clear the whole cache when the table name cannot be determined.</p>
         *
         * <p>The DAO calls this hook for an enabled {@link com.landawn.abacus.jdbc.annotation.RefreshCache}
         * method and for writes covered by {@link JdbcUtil#openDaoCacheScope(DaoCache)}. Each distinct cache
         * bound on the thread receives one call per invalidation, including enclosing scopes. The hook also runs
         * if the method throws, in which case {@code result} is {@code null}.</p>
         *
         * <p>A built-in join delete can produce separate invalidations for the source table, the referenced
         * table and junction tables mapped to that target. Each call identifies the affected table in the
         * encoded key. The DAO proxy and method signature still identify the operation on the source DAO.</p>
         *
         * <p>Custom caches receive the full default key, or {@code fullMethodName#tableName#daoId#} if the arguments
         * cannot be serialized. Built-in caches need only the encoded table segment, so a write that updates only
         * built-in caches uses {@code #tableName#} and skips argument serialization.</p>
         *
         * <p>The following cases also require invalidation of the table in {@code defaultCacheKey}.</p>
         * <ul>
         *   <li>After a transaction commits or its commit outcome is uncertain, a custom cache receives the write's
         *       key, result and arguments. Built-in caches receive one update per table with the key {@code #tableName#},
         *       a {@code null} result and {@code null} arguments. A write joining a transaction owned by {@code JdbcUtil}
         *       may defer invalidation until this point. See {@link com.landawn.abacus.jdbc.annotation.RefreshCache}
         *       for propagation, immediate invalidation and failure handling.</li>
         *   <li>After a <i>read</i> stored its result while an invalidation of its table ran (see
         *       {@link com.landawn.abacus.jdbc.annotation.CacheResult}), to remove the result again: with the read's key,
         *       arguments and method signature and a {@code null} result for a custom cache, with the key {@code #tableName#} for
         *       a built-in one. An implementation that tells writes by their method signature receives that of a read
         *       here.</li>
         * </ul>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * DaoCache cache = DaoCache.create(1000, 3000);
         * cache.put("com.example.UserDao.findById#users#UserDao@1#[1]", user, daoProxy, args, sig);
         * // After updating the "users" table, invalidate the cached entries for that table.
         * cache.update("com.example.UserDao.update#users#UserDao@1#[1]", 1, daoProxy, args, sig);
         * Object hit = cache.get("com.example.UserDao.findById#users#UserDao@1#[1]", daoProxy, args, sig); // returns null
         * }</pre>
         *
         * @param defaultCacheKey the default cache key from the modification method.
         * @param result the result of the modification operation (e.g., number of rows affected); {@code null} if the method
         *        returns {@code void} or threw.
         * @param daoProxy the DAO proxy instance.
         * @param args the arguments passed to the modification method. For writes, custom caches receive the original
         *        argument references, including a batch collection of the declared type. The collection
         *        may have changed since the DAO captured its rows for execution. When undoing a concurrent
         *        read's cache insertion, this method receives the arguments used to store it.
         * @param methodSignature a tuple containing method metadata.
         */
        void update(String defaultCacheKey, Object result, Object daoProxy, Object[] args, Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature);

        /**
         * Removes all entries from this cache.
         *
         * <p>The default implementation is a no-op so custom cache implementations that do not
         * support bulk invalidation remain source-compatible. Implementations that own mutable
         * storage should override this method.</p>
         */
        default void clear() {
            // No bulk-invalidation operation is required of custom caches.
        }

    }

    /**
     * The default implementation of {@link DaoCache}, using a {@link KeyedObjectPool} for in-memory caching
     * with support for time-to-live (TTL) and idle time-based eviction.
     *
     * <p>When {@link #update(String, Object, Object, Object[], Tuple3)} is called after a data modification
     * (insert, update, delete), this cache invalidates all entries associated with the affected table. If the
     * table name cannot be determined from the cache key, the entire cache is cleared.</p>
     *
     * <p>When the cache is full, storing a new entry first evicts a portion of the least recently accessed entries.
     * A {@code null} result is never stored. The cache is thread-safe.</p>
     *
     * <p>The pool registers a JVM shutdown hook and, for a positive eviction delay, a periodic eviction task. Call
     * {@link #close()} to release them once the cache and the DAOs created with it are no longer used; afterwards
     * every operation that reaches the pool throws {@link IllegalStateException}.</p>
     *
     * @see DaoCache#create(int, long)
     */
    public static final class DefaultDaoCache implements DaoCache, AutoCloseable {
        /**
         * The backing pool storing cached results by cache key, enforcing the capacity limit and
         * TTL/idle-time eviction configured when each entry is stored.
         */
        private final KeyedObjectPool<String, PoolableAdapter<Object>> pool;

        /**
         * Creates a {@code DefaultDaoCache} with a specified capacity and eviction delay.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Holds up to 1000 entries; the eviction thread runs every 3 seconds.
         * Jdbc.DefaultDaoCache cache = new Jdbc.DefaultDaoCache(1000, 3000);
         * boolean cached = cache.put(key, result, daoProxy, args, sig);  // returns true (non-null result cached)
         * Object hit = cache.get(key, daoProxy, args, sig);              // returns the cached result
         * boolean rejected = cache.put(key2, null, daoProxy, args, sig); // returns false (null result not cached)
         * }</pre>
         *
         * @param capacity the maximum number of entries the cache can hold.
         * @param evictDelay the interval in milliseconds for the background eviction thread; {@code 0} disables periodic eviction
         *        (an expired entry is still never returned, and is removed when it is next read).
         * @throws IllegalArgumentException if {@code capacity} or {@code evictDelay} is negative.
         * @throws IllegalStateException if JVM shutdown has begun and the backing pool cannot register its shutdown hook.
         */
        public DefaultDaoCache(final int capacity, final long evictDelay) throws IllegalArgumentException, IllegalStateException {
            pool = PoolFactory.createKeyedObjectPool(capacity, evictDelay);
        }

        /**
         * Retrieves a previously cached result from the backing {@link KeyedObjectPool}.
         * The {@code daoProxy}, {@code args}, and {@code methodSignature} arguments are unused by this
         * implementation; only {@code defaultCacheKey} is consulted.
         *
         * @param defaultCacheKey the cache key (fullMethodName#tableName#daoId#serializedParameters).
         * @param daoProxy the DAO proxy instance (unused).
         * @param args the method arguments (unused).
         * @param methodSignature a tuple containing method metadata (unused).
         * @return the cached result, or {@code null} if no live entry exists for the key (a miss, or the entry expired/was evicted).
         * @throws IllegalArgumentException if {@code defaultCacheKey} is {@code null}.
         * @throws IllegalStateException if the backing pool has been closed.
         */
        @Override
        @SuppressWarnings("unused")
        public Object get(final String defaultCacheKey, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) throws IllegalArgumentException, IllegalStateException {
            N.checkArgNotNull(defaultCacheKey, cs.defaultCacheKey);

            final PoolableAdapter<Object> w = pool.get(defaultCacheKey);

            return w == null ? null : w.value();
        }

        /**
         * Caches a result using the framework default TTL ({@code JdbcUtil.DEFAULT_CACHE_LIVE_TIME}) and
         * default max idle time ({@code JdbcUtil.DEFAULT_CACHE_MAX_IDLE_TIME}).
         *
         * <p>A {@code null} {@code result} is intentionally not cached and {@code false} is returned, so that a cached
         * value can never be confused with a miss in {@link #get(String, Object, Object[], Tuple3)}. The
         * {@code daoProxy}, {@code args}, and {@code methodSignature} arguments are unused.</p>
         *
         * @param defaultCacheKey the cache key; must not be {@code null}.
         * @param result the method result to cache; if {@code null}, nothing is cached.
         * @param daoProxy the DAO proxy instance (unused).
         * @param args the method arguments (unused).
         * @param methodSignature a tuple containing method metadata (unused).
         * @return {@code true} if the (non-null) result was stored; {@code false} if {@code result} was {@code null}
         *         or the backing pool rejected the entry.
         * @throws IllegalArgumentException if {@code defaultCacheKey} is {@code null}.
         * @throws IllegalStateException if {@code result} is non-null and the backing pool has been closed.
         */
        @Override
        @SuppressWarnings("unused")
        public boolean put(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) throws IllegalArgumentException, IllegalStateException {
            N.checkArgNotNull(defaultCacheKey, cs.defaultCacheKey);

            // Reject null result to match DaoCacheByMap.put — otherwise a cached null is
            // indistinguishable from a miss (the sentinel-free contract of get()) and the
            // entry silently poisons cache capacity without ever being useful.
            if (result == null) {
                return false;
            }

            return pool.put(defaultCacheKey, Poolable.wrap(result, JdbcUtil.DEFAULT_CACHE_LIVE_TIME, JdbcUtil.DEFAULT_CACHE_MAX_IDLE_TIME));
        }

        /**
         * Caches a result with the given time-to-live and max idle time, honored by the backing {@link KeyedObjectPool}.
         *
         * <p>A {@code null} {@code result} is intentionally not cached and {@code false} is returned. The
         * {@code daoProxy}, {@code args}, and {@code methodSignature} arguments are unused.</p>
         *
         * @param defaultCacheKey the cache key; must not be {@code null}.
         * @param result the method result to cache; if {@code null}, nothing is cached.
         * @param liveTime the maximum time in milliseconds the entry should live in the cache.
         * @param maxIdleTime the maximum time in milliseconds the entry can remain idle before being evicted.
         * @param daoProxy the DAO proxy instance (unused).
         * @param args the method arguments (unused).
         * @param methodSignature a tuple containing method metadata (unused).
         * @return {@code true} if the (non-null) result was stored; {@code false} if {@code result} was {@code null}
         *         or the backing pool rejected the entry.
         * @throws IllegalArgumentException if {@code defaultCacheKey} is {@code null}, or {@code liveTime} or {@code maxIdleTime} is not positive.
         * @throws IllegalStateException if {@code result} is non-null and the backing pool has been closed.
         */
        @Override
        public boolean put(String defaultCacheKey, Object result, long liveTime, long maxIdleTime, Object daoProxy, Object[] args,
                Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) throws IllegalArgumentException, IllegalStateException {
            N.checkArgNotNull(defaultCacheKey, cs.defaultCacheKey);
            N.checkArgPositive(liveTime, cs.liveTime);
            N.checkArgPositive(maxIdleTime, cs.maxIdleTime);

            if (result == null) {
                return false;
            }

            return pool.put(defaultCacheKey, Poolable.wrap(result, liveTime, maxIdleTime));
        }

        /**
         * Updates the cache after a data modification. If the table name can be determined from the cache key,
         * it removes all cache entries whose key references that table (matched case-insensitively).
         * Otherwise, it clears the entire cache.
         * No action is taken for a built-in non-batch update or delete that reports zero affected rows (an
         * {@code int}/{@code long} result of {@code 0}), nor for a built-in batch method ({@code batchInsert}, {@code batchSave},
         * {@code batchUpsert}, {@code batchUpdate}, {@code batchDelete}, {@code batchDeleteByIds}) whose entities or IDs
         * collection argument (the first argument, or the second after {@code namedInsertSql} on named-SQL batch overloads)
         * is {@code null} or empty, which runs no SQL; any other {@code 0} of a built-in batch
         * method still invalidates, as its count leaves out the statements a driver
         * reports as {@link java.sql.Statement#SUCCESS_NO_INFO}. The {@code daoProxy} argument is unused, and {@code args} is
         * read only to recognize such an empty batch.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Jdbc.DefaultDaoCache cache = new Jdbc.DefaultDaoCache(1000, 3000);
         * // Cache key format: fullMethodName#tableName#daoId#serializedParameters
         * cache.put("com.example.UserDao.findById#users#UserDao@1#[1]", user, daoProxy, args, sig);
         * // An update against the "users" table invalidates all entries for that table.
         * cache.update("com.example.UserDao.update#users#UserDao@1#[1]", 1, daoProxy, args, sig);
         * Object hit = cache.get("com.example.UserDao.findById#users#UserDao@1#[1]", daoProxy, args, sig); // returns null (evicted)
         * }</pre>
         *
         * @param defaultCacheKey the cache key from the modification method (used to extract the affected table name).
         * @param result the result of the modification operation; a zero row count for a built-in non-batch update or delete is treated as a no-op.
         * @param daoProxy the DAO proxy instance (unused).
         * @param args the method arguments; for a built-in batch method, a {@code null} or empty collection argument marks a
         *        call that ran no SQL and is treated as a no-op. May be {@code null}.
         * @param methodSignature a tuple containing method metadata; its method and return type decide the zero-row-count short-circuit.
         * @throws IllegalArgumentException if {@code defaultCacheKey} or {@code methodSignature} is {@code null}, or the return type
         *         in {@code methodSignature} is {@code null} for a built-in update method.
         * @throws ClassCastException if a built-in numeric non-batch update or delete method supplies a non-null result that is not a {@code Number}.
         * @throws IllegalStateException if invalidation is required and the backing pool has been closed.
         */
        @Override
        @SuppressWarnings("unused")
        public void update(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature)
                throws IllegalArgumentException, ClassCastException, IllegalStateException {
            N.checkArgNotNull(defaultCacheKey, cs.defaultCacheKey);
            N.checkArgNotNull(methodSignature, cs.methodSignature);

            if (isBuiltInUpdateOfNoRow(result, args, methodSignature)) {
                return;
            }

            final String updatedTableName = Strings.substringBetween(defaultCacheKey, JdbcUtil.CACHE_KEY_SEPARATOR);

            if (Strings.isEmpty(updatedTableName)) {
                pool.clear();
            } else {
                // keySet() is a snapshot, so removal does not require a second collection of matching keys.
                for (final String key : pool.keySet()) {
                    if (cacheKeyMatchesTable(key, updatedTableName)) {
                        pool.remove(key);
                    }
                }
            }
        }

        /**
         * Removes every entry from the backing pool.
         *
         * @throws IllegalStateException if the backing pool has been closed.
         */
        @Override
        public void clear() throws IllegalStateException {
            pool.clear();
        }

        /**
         * Closes the backing pool: cancels its eviction task, removes its JVM shutdown hook and drops all entries.
         * Idempotent. Afterwards the cache fails with {@link IllegalStateException} exactly as it does once the pool has
         * been closed during JVM shutdown (e.g., {@code get} and {@code clear} always throw).
         *
         * <p>The JVM shutdown hook closes the pool when the JVM exits; call this method to release the pool's
         * background resources earlier, once the cache is no longer in use. Clearing entries alone does not release
         * them. A DAO proxy created with this cache remains registered after it is closed, and its methods that read
         * or invalidate the cache then fail with {@link IllegalStateException}; see {@link DaoCache#create(int, long)}.</p>
         */
        @Override
        public void close() {
            pool.close();
        }
    }

    /**
     * A simple implementation of {@link DaoCache} backed by a {@code Map} (defaults to
     * {@code ConcurrentHashMap}). Unlike {@link DefaultDaoCache}, this implementation does not
     * support automatic eviction or TTL-based expiration. Entries remain in the cache until explicitly
     * invalidated by a data modification operation or manual clearing.
     *
     * <p>This is suitable for lightweight caching scenarios or testing where time-based eviction is not required.</p>
     *
     * <p>Equality is identity, like {@link DefaultDaoCache}. Value equality over the mutable backing map would make two
     * distinct caches with equal contents equal, make {@code hashCode()} walk every entry and change with each write, and
     * make {@code toString()}, also that of a {@link JdbcUtil.DaoCreationOptions} holding the cache, print every cached
     * result.</p>
     *
     * @see DaoCache#createByMap()
     * @see DaoCache#createByMap(Map)
     */
    static final class DaoCacheByMap implements DaoCache {
        /**
         * The backing map used to store cached results.
         */
        private final Map<String, Object> cache;

        /**
         * Creates a {@code DaoCacheByMap} with a new {@code ConcurrentHashMap}.
         */
        DaoCacheByMap() {
            this(new ConcurrentHashMap<>());
        }

        /**
         * Creates a {@code DaoCacheByMap} with a {@code ConcurrentHashMap} of a specified initial capacity.
         *
         * @param capacity the initial capacity for the backing {@code ConcurrentHashMap}.
         * @throws IllegalArgumentException if {@code capacity} is negative.
         */
        DaoCacheByMap(final int capacity) throws IllegalArgumentException {
            this(new ConcurrentHashMap<>(capacity));
        }

        /**
         * Creates a {@code DaoCacheByMap} backed by a provided map instance.
         *
         * @param cache the map to be used for caching.
         * @throws IllegalArgumentException if {@code cache} is {@code null}.
         */
        DaoCacheByMap(final Map<String, Object> cache) throws IllegalArgumentException {
            N.checkArgNotNull(cache, cs.cache);

            this.cache = cache;
        }

        /**
         * Returns the backing map.
         *
         * @return the map that stores the cached results
         */
        Map<String, Object> cache() {
            return cache;
        }

        /**
         * Returns a description of this cache that names its size but none of its entries.
         *
         * @return a short description of this cache
         */
        @Override
        public String toString() {
            return "DaoCacheByMap[size=" + cache.size() + "]";
        }

        /**
         * Retrieves a previously cached result from the backing map. The {@code daoProxy}, {@code args},
         * and {@code methodSignature} arguments are unused by this implementation.
         *
         * @return the cached result, or {@code null} if the key is not present.
         * @throws IllegalArgumentException if {@code defaultCacheKey} is {@code null}.
         */
        @Override
        @SuppressWarnings("unused")
        public Object get(final String defaultCacheKey, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) throws IllegalArgumentException {
            N.checkArgNotNull(defaultCacheKey, cs.defaultCacheKey);

            return cache.get(defaultCacheKey);
        }

        /**
         * Stores a non-null result in the backing map.
         *
         * @throws IllegalArgumentException if {@code defaultCacheKey} is {@code null}.
         * @throws UnsupportedOperationException if {@code result} is non-null and the backing map does not support insertion.
         */
        @Override
        @SuppressWarnings("unused")
        public boolean put(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) throws IllegalArgumentException, UnsupportedOperationException {
            N.checkArgNotNull(defaultCacheKey, cs.defaultCacheKey);

            if (result == null) {
                return false;
            }

            cache.put(defaultCacheKey, result);

            return true;
        }

        /**
         * Stores the result in the cache. The {@code liveTime} and {@code maxIdleTime} parameters
         * are ignored because this implementation does not support TTL-based eviction.
         *
         * @throws IllegalArgumentException if {@code defaultCacheKey} is {@code null}.
         * @throws UnsupportedOperationException if {@code result} is non-null and the backing map does not support insertion.
         */
        @Override
        public boolean put(String defaultCacheKey, Object result, long liveTime, long maxIdleTime, Object daoProxy, Object[] args,
                Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) throws IllegalArgumentException, UnsupportedOperationException {
            return put(defaultCacheKey, result, daoProxy, args, methodSignature);
        }

        /**
         * Updates the cache after a data modification. If the table name can be determined from the cache key,
         * it removes all cache entries whose key references that table (matched case-insensitively).
         * Otherwise, it clears the entire cache.
         * No action is taken for a built-in non-batch update or delete that reports zero affected rows (an
         * {@code int}/{@code long} result of {@code 0}), nor for a built-in batch method ({@code batchInsert}, {@code batchSave},
         * {@code batchUpsert}, {@code batchUpdate}, {@code batchDelete}, {@code batchDeleteByIds}) whose entities or IDs
         * collection argument (the first argument, or the second after {@code namedInsertSql} on named-SQL batch overloads)
         * is {@code null} or empty, which runs no SQL; any other {@code 0} of a built-in batch method still invalidates, as its count
         * leaves out the statements a driver reports as {@link java.sql.Statement#SUCCESS_NO_INFO}.
         *
         * @throws IllegalArgumentException if {@code defaultCacheKey} or {@code methodSignature} is {@code null}, or the return type
         *         in {@code methodSignature} is {@code null} for a built-in update method.
         * @throws ClassCastException if a built-in numeric non-batch update or delete method supplies a non-null result that is not a {@code Number}.
         * @throws UnsupportedOperationException if invalidation is required and the backing map does not support removal.
         */
        @Override
        @SuppressWarnings("unused")
        public void update(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature)
                throws IllegalArgumentException, ClassCastException, UnsupportedOperationException {
            N.checkArgNotNull(defaultCacheKey, cs.defaultCacheKey);
            N.checkArgNotNull(methodSignature, cs.methodSignature);

            if (isBuiltInUpdateOfNoRow(result, args, methodSignature)) {
                return;
            }

            final String updatedTableName = Strings.substringBetween(defaultCacheKey, JdbcUtil.CACHE_KEY_SEPARATOR);

            if (Strings.isEmpty(updatedTableName)) {
                cache.clear();
            } else {
                cache.keySet().removeIf(key -> cacheKeyMatchesTable(key, updatedTableName));
            }
        }

        /**
         * Removes every entry from the backing map.
         *
         * @throws UnsupportedOperationException if the backing map does not support clearing.
         */
        @Override
        public void clear() throws UnsupportedOperationException {
            cache.clear();
        }

    }

    /**
     * Checks whether a built-in DAO cache may skip the invalidation for a write: a built-in non-batch update or delete method
     * (one whose count comes from {@code executeUpdate}) with an {@code int}/{@code long} return type that reports zero affected
     * rows, or a built-in batch method called with a {@code null} or empty collection, which runs no SQL.
     *
     * @param result the write's result
     * @param args the write's arguments, or {@code null} if unknown (then a batch method is never skipped)
     * @param methodSignature the write's method signature
     * @return {@code true} if the write changed no row and the invalidation can be skipped
     * @throws IllegalArgumentException if the return type in {@code methodSignature} is {@code null} for a built-in update method
     * @throws ClassCastException if a built-in numeric non-batch update or delete method supplies a non-null result that is not a {@code Number}
     */
    static boolean isBuiltInUpdateOfNoRow(final Object result, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature)
            throws IllegalArgumentException, ClassCastException {
        final Method method = methodSignature._1;

        if (!JdbcUtil.BUILT_IN_DAO_UPDATE_METHODS.contains(method)) {
            return false;
        }

        N.checkArgNotNull(methodSignature._3, "methodSignature must specify the return type of a built-in update method");

        // The count of a batch method is no proof that no row changed: it leaves out statements reported as
        // Statement.SUCCESS_NO_INFO (by Oracle before 12c, all of them). Only a null or empty collection of entities or IDs is
        // known to run no SQL. Without args (an invalidation after a commit, standing for every write of the transaction),
        // never skip.
        if (method.getName().startsWith("batch")) {
            // The collection follows the SQL of a named-SQL overload. Go by the declared type: a null SQL argument is no empty batch.
            final int collectionIndex = method.getParameterTypes()[0] == String.class ? 1 : 0;

            if (args == null || collectionIndex >= args.length) {
                return false;
            }

            final Object batch = args[collectionIndex];

            return batch == null || (batch instanceof final Collection<?> c && c.isEmpty());
        }

        return (methodSignature._3.equals(int.class) || methodSignature._3.equals(long.class)) && result != null && ((Number) result).longValue() == 0;
    }

    /**
     * Checks whether the given DAO cache key references the specified table.
     *
     * @param defaultCacheKey the cache key to inspect; the table name embedded in it, if any, is compared
     * @param tableName the table name to match
     * @return {@code true} if the cache key contains a table name equal to {@code tableName} (ignoring case), {@code false} otherwise
     */
    private static boolean cacheKeyMatchesTable(final String defaultCacheKey, final String tableName) {
        // Called once per cached key on every invalidation: compare the segment in place instead of allocating it
        // (same result as substringBetween(key, separator).equalsIgnoreCase(tableName)).
        if (defaultCacheKey == null) {
            return false;
        }

        final String separator = JdbcUtil.CACHE_KEY_SEPARATOR;
        final int firstSeparatorIndex = defaultCacheKey.indexOf(separator);

        if (firstSeparatorIndex < 0) {
            return false;
        }

        final int tableNameIndex = firstSeparatorIndex + separator.length();
        final int secondSeparatorIndex = defaultCacheKey.indexOf(separator, tableNameIndex);
        final int tableNameLength = secondSeparatorIndex - tableNameIndex;

        return secondSeparatorIndex >= 0 && tableNameLength > 0 && tableNameLength == tableName.length()
                && defaultCacheKey.regionMatches(true, tableNameIndex, tableName, 0, tableNameLength);
    }
}
