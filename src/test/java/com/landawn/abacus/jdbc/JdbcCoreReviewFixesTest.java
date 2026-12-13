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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.sql.CallableStatement;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;

import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.jdbc.Jdbc.BiResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.BiRowConsumer;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.Columns.ColumnOne;
import com.landawn.abacus.jdbc.Jdbc.DaoCache;
import com.landawn.abacus.jdbc.Jdbc.Handler;
import com.landawn.abacus.jdbc.Jdbc.HandlerFactory;
import com.landawn.abacus.jdbc.Jdbc.ResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.RowExtractor;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.jdbc.Jdbc.UnwrappedParameter;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Fn;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.IntFunctions;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Suppliers;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.u;

@Tag("base-test")
class JdbcCoreReviewFixesTest {

    @SuppressWarnings("unused")
    private Optional<String> jdkOptionalString;
    @SuppressWarnings("unused")
    private u.Optional<String> abacusOptionalString;
    @SuppressWarnings("unused")
    private u.Nullable<String> nullableString;
    @SuppressWarnings("unused")
    private Holder<String> holderString;
    @SuppressWarnings("unused")
    private Optional<Object> jdkOptionalObject;
    @SuppressWarnings("unused")
    private Optional<LocalDate> jdkOptionalLocalDate;
    @SuppressWarnings("unused")
    private Holder<u.Nullable<u.Optional<Object>>> nestedObjectHolder;

    public static class ChildBean {
        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static class ParentBean {
        private ChildBean child;

        public ChildBean getChild() {
            return child;
        }

        public void setChild(final ChildBean child) {
            this.child = child;
        }
    }

    public static final class UnregisterableHandler implements Handler<Object> {
    }

    public static final class SpringInterruptedByClassHandler implements Handler<Object> {
    }

    public static final class SpringInterruptedByQualifierHandler implements Handler<Object> {
    }

    private Type<Object> fieldType(final String fieldName) throws ReflectiveOperationException {
        return Type.of(getClass().getDeclaredField(fieldName).getGenericType());
    }

    @Test
    void unwrapBuiltInHolderMatchesOnlyDeclaredWrapperAndUpgradesStreams() throws Exception {
        final Type<Object> jdkOptType = fieldType("jdkOptionalString");
        final Type<Object> abacusOptType = fieldType("abacusOptionalString");
        final Type<Object> nullableType = fieldType("nullableString");
        final Type<Object> holderType = fieldType("holderString");

        // Matching holders unwrap cleanly to StringType.
        final UnwrappedParameter unwrappedJdk = Jdbc.unwrapBuiltInHolder(Optional.of("a"), jdkOptType);
        assertEquals("a", unwrappedJdk.value());
        assertSame(N.typeOf(String.class), unwrappedJdk.type());

        final UnwrappedParameter unwrappedAbacus = Jdbc.unwrapBuiltInHolder(u.Optional.of("b"), abacusOptType);
        assertEquals("b", unwrappedAbacus.value());
        assertSame(N.typeOf(String.class), unwrappedAbacus.type());

        final UnwrappedParameter unwrappedNullable = Jdbc.unwrapBuiltInHolder(u.Nullable.of("c"), nullableType);
        assertEquals("c", unwrappedNullable.value());
        assertSame(N.typeOf(String.class), unwrappedNullable.type());

        final UnwrappedParameter unwrappedHolder = Jdbc.unwrapBuiltInHolder(Holder.of("d"), holderType);
        assertEquals("d", unwrappedHolder.value());
        assertSame(N.typeOf(String.class), unwrappedHolder.type());

        // Mismatched holders must NOT unwrap and must fail with the declared Type's ClassCastException.
        final PreparedStatement ps = mock(PreparedStatement.class);
        assertSame(abacusOptType, Jdbc.unwrapBuiltInHolder(Optional.of("wrong"), abacusOptType).type());
        assertThrows(ClassCastException.class, () -> Jdbc.setTypedParameter(ps, 1, abacusOptType, Optional.of("wrong")));
        assertThrows(ClassCastException.class, () -> Jdbc.setTypedParameter(ps, 1, jdkOptType, u.Optional.of("wrong")));
        assertThrows(ClassCastException.class, () -> Jdbc.setTypedParameter(ps, 1, nullableType, Holder.of("wrong")));
        assertThrows(ClassCastException.class, () -> Jdbc.setTypedParameter(ps, 1, holderType, Optional.of("wrong")));
        assertThrows(ClassCastException.class, () -> Jdbc.setTypedParameter(ps, 1, jdkOptType, "plain-string"));
        verifyNoInteractions(ps);

        // Nested built-in holders containing InputStream or Reader upgrade ObjectType to stream/reader binding types.
        final InputStream binary = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        final Object nestedBinary = Holder.of(u.Nullable.of(u.Optional.of(binary)));
        final UnwrappedParameter unwrappedStream = Jdbc.unwrapBuiltInHolder(nestedBinary, fieldType("nestedObjectHolder"));
        assertSame(binary, unwrappedStream.value());
        assertSame(N.typeOf(InputStream.class), unwrappedStream.type());
        Jdbc.setTypedParameter(ps, 1, fieldType("nestedObjectHolder"), nestedBinary);
        verify(ps).setBinaryStream(1, binary);

        final Reader text = new StringReader("hello");
        final UnwrappedParameter unwrappedReader = Jdbc.unwrapBuiltInHolder(Optional.of(text), fieldType("jdkOptionalObject"));
        assertSame(text, unwrappedReader.value());
        assertSame(N.typeOf(Reader.class), unwrappedReader.type());
        Jdbc.setTypedParameter(ps, 2, fieldType("jdkOptionalObject"), Optional.of(text));
        verify(ps).setCharacterStream(2, text);
    }

    @Test
    void inSqlDateRangeAndLocalDateTypeRejectOutOfRangeDates() throws Exception {
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(2026, 6, 15)));
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(1970, 1, 1)));
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(-200_000_000, 1, 1)));
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(-289_999_999, 1, 1)));
        // Representable BCE & CE dates beyond the ±290_000_000 fast-path threshold must be accepted.
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(-290_000_000, 1, 1)));
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(-292_269_053, 1, 1)));
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(289_999_999, 12, 31)));
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(290_000_000, 1, 1)));
        assertTrue(Jdbc.inSqlDateRange(LocalDate.of(292_278_994, 1, 1)));
        // Overflowing BCE & CE boundary dates must be rejected.
        assertFalse(Jdbc.inSqlDateRange(LocalDate.of(-292_269_054, 1, 1)));
        assertFalse(Jdbc.inSqlDateRange(LocalDate.of(-293_000_001, 1, 1)));
        assertFalse(Jdbc.inSqlDateRange(LocalDate.of(292_278_995, 1, 1)));
        assertFalse(Jdbc.inSqlDateRange(LocalDate.of(293_000_001, 1, 1)));
        assertFalse(Jdbc.inSqlDateRange(LocalDate.MAX));
        assertFalse(Jdbc.inSqlDateRange(LocalDate.MIN));

        final PreparedStatement ps = mock(PreparedStatement.class);
        final CallableStatement cs = mock(CallableStatement.class);
        final Type<LocalDate> localDateType = Type.of(LocalDate.class);

        final IllegalArgumentException maxError = assertThrows(IllegalArgumentException.class,
                () -> Jdbc.setTypedParameter(ps, 1, localDateType, LocalDate.MAX));
        assertTrue(maxError.getMessage().contains("LocalDate is outside the range of java.sql.Date"), maxError.getMessage());

        final IllegalArgumentException minError = assertThrows(IllegalArgumentException.class,
                () -> Jdbc.setTypedParameter(cs, "d", localDateType, LocalDate.MIN));
        assertTrue(minError.getMessage().contains("LocalDate is outside the range of java.sql.Date"), minError.getMessage());

        final IllegalArgumentException wrappedError = assertThrows(IllegalArgumentException.class,
                () -> Jdbc.setTypedParameter(ps, 1, fieldType("jdkOptionalLocalDate"), Optional.of(LocalDate.MAX)));
        assertTrue(wrappedError.getMessage().contains("LocalDate is outside the range of java.sql.Date"), wrappedError.getMessage());

        verifyNoInteractions(ps, cs);

        final LocalDate ordinary = LocalDate.of(2026, 6, 15);
        Jdbc.setTypedParameter(ps, 1, localDateType, ordinary);
        verify(ps).setObject(1, ordinary);

        final LocalDate extremeRepresentableBce = LocalDate.of(-290_000_000, 1, 1);
        Jdbc.setTypedParameter(ps, 2, localDateType, extremeRepresentableBce);
        verify(ps).setObject(2, extremeRepresentableBce);
    }

    @Test
    void biRowMappersAndConsumersDetectChangedLabelsOnSameResultSetObject() throws SQLException {
        final List<String> firstLabels = List.of("id");
        final List<String> secondLabels = List.of("name", "id");

        // BiRowMapper.to(Object[], filter, converter)
        final ResultSet rsArr = mock(ResultSet.class);
        when(rsArr.getObject(1)).thenReturn(1L, "n2");
        when(rsArr.getObject(2)).thenReturn(2L);
        final BiRowMapper<Object[]> arrMapper = BiRowMapper.to(Object[].class, l -> true, l -> l);
        assertArrayEquals(new Object[] { 1L }, arrMapper.apply(rsArr, firstLabels));
        assertArrayEquals(new Object[] { "n2", 2L }, arrMapper.apply(rsArr, secondLabels));

        // BiRowMapper.to(List, filter, converter)
        final ResultSet rsList = mock(ResultSet.class);
        when(rsList.getObject(1)).thenReturn(1L, "n2");
        when(rsList.getObject(2)).thenReturn(2L);
        @SuppressWarnings("rawtypes")
        final BiRowMapper<List> listMapper = BiRowMapper.to(List.class, l -> true, l -> l);
        assertEquals(List.of(1L), listMapper.apply(rsList, firstLabels));
        assertEquals(List.of("n2", 2L), listMapper.apply(rsList, secondLabels));

        // BiRowMapper.to(LinkedHashMap) including mutated same-List size change
        final ResultSet rsMap = mock(ResultSet.class);
        when(rsMap.getObject(1)).thenReturn(1L, 10L);
        when(rsMap.getObject(2)).thenReturn("n2");
        final List<String> mutableLabels = new ArrayList<>(List.of("id"));
        @SuppressWarnings("rawtypes")
        final BiRowMapper<LinkedHashMap> mapMapper = BiRowMapper.to(LinkedHashMap.class);
        assertEquals(Map.of("id", 1L), mapMapper.apply(rsMap, mutableLabels));
        mutableLabels.add("name");
        assertEquals(Map.of("id", 10L, "name", "n2"), mapMapper.apply(rsMap, mutableLabels));

        // BiRowMapper.toMap(converter, mapSupplier)
        final ResultSet rsToMap = mock(ResultSet.class);
        when(rsToMap.getObject(1)).thenReturn(1L, "n2");
        when(rsToMap.getObject(2)).thenReturn(2L);
        final BiRowMapper<Map<String, Object>> upperMapMapper = BiRowMapper.toMap(l -> l.toUpperCase(Locale.ROOT), IntFunctions.ofLinkedHashMap());
        assertEquals(Map.of("ID", 1L), upperMapMapper.apply(rsToMap, firstLabels));
        assertEquals(Map.of("NAME", "n2", "ID", 2L), upperMapMapper.apply(rsToMap, secondLabels));

        // BiRowMapper.to(Bean)
        final ResultSet rsBean = mock(ResultSet.class);
        when(rsBean.getObject(1)).thenReturn(1L, "alice");
        when(rsBean.getString(1)).thenReturn("alice");
        when(rsBean.getObject(2)).thenReturn(2L);
        final BiRowMapper<ChildBean> beanMapper = BiRowMapper.to(ChildBean.class);
        final ChildBean firstBean = beanMapper.apply(rsBean, firstLabels);
        assertEquals(1L, firstBean.getId());
        assertNull(firstBean.getName());
        final ChildBean secondBean = beanMapper.apply(rsBean, secondLabels);
        assertEquals(2L, secondBean.getId());
        assertEquals("alice", secondBean.getName());

        // Count-only and typed BiRowMapper.toDisposableObjArray / BiRowConsumer.forDisposableObjArray
        final ResultSet rsDisposable = mock(ResultSet.class);
        when(rsDisposable.getObject(1)).thenReturn(1L, "n2", 10L, "n3");
        when(rsDisposable.getObject(2)).thenReturn(2L, 30L);

        final BiRowMapper<com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray> disposableMapper = BiRowMapper.toDisposableObjArray();
        assertArrayEquals(new Object[] { 1L }, disposableMapper.apply(rsDisposable, firstLabels).copy());
        assertArrayEquals(new Object[] { "n2", 2L }, disposableMapper.apply(rsDisposable, secondLabels).copy());

        final List<Object[]> consumed = new ArrayList<>();
        final BiRowConsumer disposableConsumer = BiRowConsumer.forDisposableObjArray((labels, arr) -> consumed.add(arr.copy()));
        disposableConsumer.accept(rsDisposable, firstLabels);
        disposableConsumer.accept(rsDisposable, secondLabels);
        assertArrayEquals(new Object[] { 10L }, consumed.get(0));
        assertArrayEquals(new Object[] { "n3", 30L }, consumed.get(1));

        final ResultSet rsTypedDisposable = mock(ResultSet.class);
        when(rsTypedDisposable.getObject(1)).thenReturn("7", "8");
        when(rsTypedDisposable.getString(1)).thenReturn("bob", "carol");
        when(rsTypedDisposable.getObject(2)).thenReturn("9", "11");
        final BiRowMapper<com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray> typedDisposableMapper = BiRowMapper
                .toDisposableObjArray(ChildBean.class);
        assertArrayEquals(new Object[] { 7L }, typedDisposableMapper.apply(rsTypedDisposable, firstLabels).copy());
        assertArrayEquals(new Object[] { "bob", 9L }, typedDisposableMapper.apply(rsTypedDisposable, secondLabels).copy());

        final List<Object[]> typedConsumed = new ArrayList<>();
        final BiRowConsumer typedDisposableConsumer = BiRowConsumer.forDisposableObjArray(ChildBean.class, (labels, arr) -> typedConsumed.add(arr.copy()));
        typedDisposableConsumer.accept(rsTypedDisposable, firstLabels);
        typedDisposableConsumer.accept(rsTypedDisposable, secondLabels);
        assertArrayEquals(new Object[] { 8L }, typedConsumed.get(0));
        assertArrayEquals(new Object[] { "carol", 11L }, typedConsumed.get(1));

        // BiRowMapperBuilder.to(LinkedHashMap) detects new labels on same ResultSet
        final ResultSet rsBuilder = mock(ResultSet.class);
        when(rsBuilder.getObject(1)).thenReturn(1L, "bob");
        when(rsBuilder.getObject(2)).thenReturn(2L);
        @SuppressWarnings("rawtypes")
        final BiRowMapper<LinkedHashMap> builderMapper = BiRowMapper.builder().to(LinkedHashMap.class);
        assertEquals(Map.of("id", 1L), builderMapper.apply(rsBuilder, firstLabels));
        assertEquals(Map.of("name", "bob", "id", 2L), builderMapper.apply(rsBuilder, secondLabels));
    }

    @Test
    void biRowMapperNullLabelIncludedWithoutCustomConverterAndExcludedWhenCustomConverterReturnsNull() throws SQLException {
        final List<String> labels = Arrays.asList(null, "name");

        for (final java.util.function.Function<String, String> noOpConverter : Arrays.<java.util.function.Function<String, String>> asList(null,
                Fn.identity())) {
            final ResultSet rs = mock(ResultSet.class);
            when(rs.getObject(1)).thenReturn("first");
            when(rs.getObject(2)).thenReturn("second");

            // Custom filter forces stateful branch; no custom converter preserves accepted null label.
            final Object[] arrayRow = BiRowMapper.to(Object[].class, label -> true, noOpConverter).apply(rs, labels);
            assertArrayEquals(new Object[] { "first", "second" }, arrayRow);

            @SuppressWarnings("rawtypes")
            final List listRow = BiRowMapper.to(List.class, label -> true, noOpConverter).apply(rs, labels);
            assertEquals(List.of("first", "second"), listRow);

            @SuppressWarnings("rawtypes")
            final LinkedHashMap mapRow = BiRowMapper.to(LinkedHashMap.class, label -> true, noOpConverter).apply(rs, labels);
            assertEquals(2, mapRow.size());
            assertTrue(mapRow.containsKey(null));
            assertEquals("first", mapRow.get(null));
            assertEquals("second", mapRow.get("name"));
        }

        // Custom converter returning null still excludes the column.
        final ResultSet rsCustom = mock(ResultSet.class);
        when(rsCustom.getObject(1)).thenReturn("first");
        when(rsCustom.getObject(2)).thenReturn("second");

        final java.util.function.Function<String, String> dropNullConverter = label -> label == null ? null : label.toUpperCase(Locale.ROOT);
        assertArrayEquals(new Object[] { null, "second" }, BiRowMapper.to(Object[].class, label -> true, dropNullConverter).apply(rsCustom, labels));
        assertEquals(List.of("second"), BiRowMapper.to(List.class, label -> true, dropNullConverter).apply(rsCustom, labels));
        assertEquals(Map.of("NAME", "second"), BiRowMapper.to(LinkedHashMap.class, label -> true, dropNullConverter).apply(rsCustom, labels));

        // Custom converter mapping null label to a non-null key includes it under that key.
        final java.util.function.Function<String, String> renameNullConverter = label -> label == null ? "unnamed" : label;
        final Map<String, Object> expectedRenamed = new LinkedHashMap<>();
        expectedRenamed.put("unnamed", "first");
        expectedRenamed.put("name", "second");
        assertEquals(expectedRenamed, BiRowMapper.to(LinkedHashMap.class, label -> true, renameNullConverter).apply(rsCustom, labels));
    }

    @Test
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void handlerFactoryUnregisterCreateWidenedExceptionsAndInterruptRestoration() {
        final String qualifier = getClass().getName() + ".unreg." + System.nanoTime();
        final Handler<Object> custom = new Handler<>() {
        };

        assertTrue(HandlerFactory.register(qualifier, custom));
        assertSame(custom, HandlerFactory.get(qualifier));
        assertTrue(HandlerFactory.unregister(qualifier));
        assertFalse(HandlerFactory.unregister(qualifier));
        assertNull(HandlerFactory.get(qualifier));

        assertTrue(HandlerFactory.register(UnregisterableHandler.class));
        assertTrue(HandlerFactory.get(UnregisterableHandler.class) instanceof UnregisterableHandler);
        assertTrue(HandlerFactory.unregister(UnregisterableHandler.class));
        assertFalse(HandlerFactory.unregister(UnregisterableHandler.class));
        assertNull(HandlerFactory.get(UnregisterableHandler.class));

        assertThrows(IllegalArgumentException.class, () -> HandlerFactory.unregister((String) null));
        assertThrows(IllegalArgumentException.class, () -> HandlerFactory.unregister(""));
        assertThrows(IllegalArgumentException.class, () -> HandlerFactory.unregister((Class<? extends Handler<?>>) null));

        // Built-in EMPTY registrations cannot be removed.
        final String emptyInterfaceKey = ClassUtil.getCanonicalClassName(Handler.class);
        final String emptyImplKey = ClassUtil.getClassName(HandlerFactory.EMPTY.getClass());
        assertFalse(HandlerFactory.unregister(emptyInterfaceKey));
        assertFalse(HandlerFactory.unregister(emptyImplKey));
        assertFalse(HandlerFactory.unregister((Class) Handler.class));
        assertSame(HandlerFactory.EMPTY, HandlerFactory.get(emptyInterfaceKey));
        assertSame(HandlerFactory.EMPTY, HandlerFactory.get(emptyImplKey));

        // HandlerFactory.create accepts actions with distinct RuntimeException subclasses.
        final Throwables.TriConsumer<Object, Object[], Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, IllegalStateException> before = (p, a, s) -> {
            throw new IllegalStateException("before");
        };
        final Throwables.QuadConsumer<Object, Object, Object[], Tuple3<Method, ImmutableList<Class<?>>, Class<?>>, IllegalArgumentException> after = (r, p, a,
                s) -> {
            throw new IllegalArgumentException("after");
        };
        final Handler<Object> combined = HandlerFactory.create(before, after);
        assertThrows(IllegalStateException.class, () -> combined.beforeInvoke(new Object(), new Object[0], null));
        assertThrows(IllegalArgumentException.class, () -> combined.afterInvoke(null, new Object(), new Object[0], null));

        // Interrupt status is restored when optional Spring bean lookup throws an interruption.
        final ApplicationContext ctx = mock(ApplicationContext.class);
        final String interruptedQualifier = getClass().getName() + ".interrupted." + System.nanoTime();
        when(ctx.getBean(interruptedQualifier)).thenThrow(new UncheckedInterruptedException(new InterruptedException("by-qualifier")));
        when(ctx.getBean(SpringInterruptedByClassHandler.class)).thenThrow(new UncheckedInterruptedException(new InterruptedException("by-class")));
        when(ctx.getBean(SpringInterruptedByQualifierHandler.class)).thenReturn(null);
        when(ctx.getBean(SpringInterruptedByQualifierHandler.class.getCanonicalName()))
                .thenThrow(new UncheckedInterruptedException(new InterruptedException("by-fallback-qualifier")));

        new SpringApplicationContext().setApplicationContext(ctx);
        try {
            assertNull(HandlerFactory.get(interruptedQualifier));
            assertTrue(Thread.interrupted(), "HandlerFactory.get(String) should restore interrupt flag");

            assertNull(HandlerFactory.get(SpringInterruptedByClassHandler.class));
            assertTrue(Thread.interrupted(), "HandlerFactory.get(Class) should restore interrupt flag from class lookup");

            assertNull(HandlerFactory.get(SpringInterruptedByQualifierHandler.class));
            assertTrue(Thread.interrupted(), "HandlerFactory.get(Class) should restore interrupt flag from qualifier fallback");
        } finally {
            Thread.interrupted();
            new SpringApplicationContext().setApplicationContext(null);
        }
    }

    @Test
    void resultExtractorSnapshotsPrefixMapValidatesNullRsBeforeSupplierAndWidensToDatasetAndThen() throws SQLException {
        // ResultExtractor.toDataset(Class, Map) snapshots prefix map eagerly (preserving SortedMap comparator).
        final Map<String, String> prefixes = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        prefixes.put("c", "child");
        final ResultExtractor<Dataset> datasetExtractor = ResultExtractor.toDataset(ParentBean.class, prefixes);
        prefixes.clear();

        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(meta.getColumnLabel(1)).thenReturn("C.id");
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn("42");

        final Dataset ds = datasetExtractor.apply(rs);
        assertEquals(1, ds.size());
        assertEquals(Long.valueOf(42L), ds.get(0, 0));

        // RowExtractor.forType(Class, nonEmptyLabels, Map) resolves eagerly and ignores later mutations.
        final List<String> labels = new ArrayList<>(List.of("C.id"));
        final Map<String, String> rowPrefixes = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        rowPrefixes.put("c", "child");
        final RowExtractor eagerExtractor = RowExtractor.forType(ParentBean.class, labels, rowPrefixes);
        labels.set(0, "unknown");
        rowPrefixes.clear();
        final ResultSet rowRs = mock(ResultSet.class);
        when(rowRs.getObject(1)).thenReturn("99");
        final Object[] rowOut = new Object[1];
        eagerExtractor.accept(rowRs, rowOut);
        assertEquals(99L, rowOut[0]);

        // ResultExtractor.toDatasetAndThen accepts a widened Function<? super Dataset, ? extends R, SQLException>.
        final Throwables.Function<Object, String, SQLException> widenedAfter = obj -> obj instanceof Dataset ? "ok" : "other";
        final ResultExtractor<CharSequence> transformed = ResultExtractor.toDatasetAndThen(widenedAfter);
        assertEquals("ok", transformed.apply(null));

        // Null ResultSet is rejected BEFORE invoking supplier.get() on ResultExtractor and BiResultExtractor factories.
        final AtomicInteger supplierCalls = new AtomicInteger();
        final java.util.function.Supplier<Map<String, String>> countingMap = () -> {
            supplierCalls.incrementAndGet();
            return new HashMap<>();
        };
        final java.util.function.Supplier<Map<String, List<String>>> countingGroupMap = () -> {
            supplierCalls.incrementAndGet();
            return new HashMap<>();
        };
        final java.util.function.Supplier<com.landawn.abacus.util.ListMultimap<String, String>> countingMultimap = () -> {
            supplierCalls.incrementAndGet();
            return Suppliers.<String, String> ofListMultimap().get();
        };

        assertThrows(IllegalArgumentException.class, () -> ResultExtractor.toMap(r -> "k", r -> "v", Fn.replacingMerger(), countingMap).apply(null));
        assertThrows(IllegalArgumentException.class, () -> ResultExtractor.toMultimap(r -> "k", r -> "v", countingMultimap).apply(null));
        assertThrows(IllegalArgumentException.class, () -> ResultExtractor.groupTo(r -> "k", r -> "v", countingGroupMap).apply(null));
        assertThrows(IllegalArgumentException.class, () -> ResultExtractor.groupTo(r -> "k", r -> "v", Collectors.toList(), countingGroupMap).apply(null));
        assertThrows(IllegalArgumentException.class, () -> ResultExtractor.toList(r -> "v").apply(null));
        assertThrows(IllegalArgumentException.class, () -> ResultExtractor.toList(r -> true, r -> "v").apply(null));
        assertThrows(IllegalArgumentException.class, () -> ResultExtractor.toList(ChildBean.class).apply(null));

        final List<String> colLabels = List.of("id");
        assertThrows(IllegalArgumentException.class,
                () -> BiResultExtractor.toMap((r, l) -> "k", (r, l) -> "v", Fn.replacingMerger(), countingMap).apply(null, colLabels));
        assertThrows(IllegalArgumentException.class, () -> BiResultExtractor.toMultimap((r, l) -> "k", (r, l) -> "v", countingMultimap).apply(null, colLabels));
        assertThrows(IllegalArgumentException.class, () -> BiResultExtractor.groupTo((r, l) -> "k", (r, l) -> "v", countingGroupMap).apply(null, colLabels));
        assertThrows(IllegalArgumentException.class,
                () -> BiResultExtractor.groupTo((r, l) -> "k", (r, l) -> "v", Collectors.toList(), countingGroupMap).apply(null, colLabels));
        assertThrows(IllegalArgumentException.class, () -> BiResultExtractor.toList((r, l) -> "v").apply(null, colLabels));
        assertThrows(IllegalArgumentException.class, () -> BiResultExtractor.toList((r, l) -> true, (r, l) -> "v").apply(null, colLabels));
        assertThrows(IllegalArgumentException.class, () -> BiResultExtractor.toList(ChildBean.class).apply(null, colLabels));

        assertEquals(0, supplierCalls.get(), "Supplier must not be invoked when ResultSet is null");
    }

    @Test
    void columnOneStandardMappersFastPathExcludesWrappersAndObject() throws SQLException {
        assertSame(ColumnOne.GET_BOOLEAN, ColumnOne.get(boolean.class));
        assertSame(ColumnOne.GET_BYTE, ColumnOne.get(byte.class));
        assertSame(ColumnOne.GET_SHORT, ColumnOne.get(short.class));
        assertSame(ColumnOne.GET_INT, ColumnOne.get(int.class));
        assertSame(ColumnOne.GET_LONG, ColumnOne.get(long.class));
        assertSame(ColumnOne.GET_FLOAT, ColumnOne.get(float.class));
        assertSame(ColumnOne.GET_DOUBLE, ColumnOne.get(double.class));
        assertSame(ColumnOne.GET_BIG_DECIMAL, ColumnOne.get(BigDecimal.class));
        assertSame(ColumnOne.GET_STRING, ColumnOne.get(String.class));
        assertSame(ColumnOne.GET_DATE, ColumnOne.get(Date.class));
        assertSame(ColumnOne.GET_TIME, ColumnOne.get(Time.class));
        assertSame(ColumnOne.GET_TIMESTAMP, ColumnOne.get(Timestamp.class));

        assertNotSame(ColumnOne.GET_INT, ColumnOne.get(Integer.class));
        assertNotSame(ColumnOne.GET_BOOLEAN, ColumnOne.get(Boolean.class));
        assertNotSame(ColumnOne.GET_OBJECT, ColumnOne.get(Object.class));

        final ResultSet rs = mock(ResultSet.class);
        when(rs.getInt(1)).thenReturn(0);
        when(rs.getObject(1)).thenReturn(null);
        final RowMapper<Integer> wrapperInt = ColumnOne.get(Integer.class);
        final RowMapper<Integer> primitiveInt = ColumnOne.get(int.class);
        assertNull(wrapperInt.apply(rs));
        assertEquals(0, primitiveInt.apply(rs));
    }

    @Test
    void daoCacheByMapInvalidatesByKeySetWithoutTouchingOtherTables() throws NoSuchMethodException {
        final Map<String, Object> backing = new HashMap<>();
        final DaoCache cache = DaoCache.createByMap(backing);
        final Method dummyMethod = Object.class.getMethod("toString");
        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> sig = Tuple.of(dummyMethod, ImmutableList.empty(), String.class);

        assertTrue(cache.put("Dao.find#users#d1#[1]", "u1", null, null, sig));
        assertTrue(cache.put("Dao.find#USERS#d2#[2]", "u2", null, null, sig));
        assertTrue(cache.put("Dao.find#orders#d1#[1]", "o1", null, null, sig));

        cache.update("Dao.update#users#d1#[1]", 1, null, null, sig);

        assertNull(cache.get("Dao.find#users#d1#[1]", null, null, sig));
        assertNull(cache.get("Dao.find#USERS#d2#[2]", null, null, sig));
        assertEquals("o1", cache.get("Dao.find#orders#d1#[1]", null, null, sig));
        assertEquals(1, backing.size());
    }
}
