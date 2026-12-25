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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.UndeclaredThrowableException;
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
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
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
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.parser.ParserFactory;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Binary;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;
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

    @Test
    void featureDetectionDoesNotTreatArbitraryDriverFailuresAsUnsupportedOperations() {
        assertFalse(JdbcFailures.isFeatureNotSupported(new IllegalStateException("unsupported")));
        assertFalse(JdbcFailures.isFeatureNotSupported(new SQLException("syntax error", "42000")));
        assertTrue(JdbcFailures.isFeatureNotSupported(new SQLException("optional feature", "0A001")));
    }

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

    private static final AtomicBoolean NULL_TCCL_PROBE_INITIALIZED = new AtomicBoolean();

    public static final class NullTcclNonDriverProbe {
        static {
            NULL_TCCL_PROBE_INITIALIZED.set(true);
        }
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

        // Another test may have resolved a concrete stream type in the shared registry. Both
        // the concrete and fallback types must bind as JDBC streams and support replay.
        final InputStream binary = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        final Object nestedBinary = Holder.of(u.Nullable.of(u.Optional.of(binary)));
        final UnwrappedParameter unwrappedStream = Jdbc.unwrapBuiltInHolder(nestedBinary, fieldType("nestedObjectHolder"));
        assertSame(binary, unwrappedStream.value());
        assertTrue(JdbcUtil.usesBuiltInStreamBinding(binary, unwrappedStream.type()));
        Jdbc.setTypedParameter(ps, 1, fieldType("nestedObjectHolder"), nestedBinary);
        verify(ps).setBinaryStream(1, binary);

        final Reader text = new StringReader("hello");
        final UnwrappedParameter unwrappedReader = Jdbc.unwrapBuiltInHolder(Optional.of(text), fieldType("jdkOptionalObject"));
        assertSame(text, unwrappedReader.value());
        assertTrue(JdbcUtil.usesBuiltInStreamBinding(text, unwrappedReader.type()));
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

        // Out-of-range LocalDate values bypass LocalDateType's lossy java.sql.Date fallback and call setObject directly.
        Jdbc.setTypedParameter(ps, 1, localDateType, LocalDate.MAX);
        verify(ps).setObject(1, LocalDate.MAX);

        Jdbc.setTypedParameter(cs, "d", localDateType, LocalDate.MIN);
        verify(cs).setObject("d", LocalDate.MIN);

        Jdbc.setTypedParameter(ps, 3, fieldType("jdkOptionalLocalDate"), Optional.of(LocalDate.MAX));
        verify(ps).setObject(3, LocalDate.MAX);

        // When the driver rejects an extreme LocalDate in setObject, propagate the SQLException instead of retrying setDate.
        final SQLException psDriverFailure = new SQLException("unsupported LocalDate");
        doThrow(psDriverFailure).when(ps).setObject(4, LocalDate.MAX);
        assertSame(psDriverFailure, assertThrows(SQLException.class, () -> Jdbc.setTypedParameter(ps, 4, localDateType, LocalDate.MAX)));

        final SQLException csDriverFailure = new SQLException("unsupported LocalDate by name");
        doThrow(csDriverFailure).when(cs).setObject("dFail", LocalDate.MIN);
        assertSame(csDriverFailure, assertThrows(SQLException.class, () -> Jdbc.setTypedParameter(cs, "dFail", localDateType, LocalDate.MIN)));

        verify(ps, never()).setDate(anyInt(), any(Date.class));
        verify(cs, never()).setDate(anyString(), any(Date.class));

        final LocalDate ordinary = LocalDate.of(2026, 6, 15);
        Jdbc.setTypedParameter(ps, 5, localDateType, ordinary);
        verify(ps).setObject(5, ordinary);

        final LocalDate extremeRepresentableBce = LocalDate.of(-290_000_000, 1, 1);
        Jdbc.setTypedParameter(ps, 2, localDateType, extremeRepresentableBce);
        verify(ps).setObject(2, extremeRepresentableBce);
    }

    @Test
    void setTypedParameterAndUnwrapBuiltInHolderHandleNullType() throws Exception {
        final UnwrappedParameter unwrappedNonNull = Jdbc.unwrapBuiltInHolder("raw", null);
        assertEquals("raw", unwrappedNonNull.value());
        assertNull(unwrappedNonNull.type());

        final UnwrappedParameter unwrappedNull = Jdbc.unwrapBuiltInHolder(null, null);
        assertNull(unwrappedNull.value());
        assertNull(unwrappedNull.type());

        final Optional<String> opt = Optional.of("wrapped");
        final UnwrappedParameter unwrappedOpt = Jdbc.unwrapBuiltInHolder(opt, null);
        assertSame(opt, unwrappedOpt.value());
        assertNull(unwrappedOpt.type());

        assertFalse(Jdbc.needsHolderUnwrap("raw", null));
        assertFalse(Jdbc.needsHolderUnwrap(null, null));
        assertFalse(Jdbc.needsHolderUnwrap("raw", N.typeOf(String.class)));
        assertTrue(Jdbc.needsHolderUnwrap(opt, fieldType("jdkOptionalString")));
        assertTrue(Jdbc.needsHolderUnwrap(new ByteArrayInputStream(new byte[0]), N.typeOf(Object.class)));
        assertTrue(Jdbc.needsHolderUnwrap(new StringReader("x"), N.typeOf(Object.class)));

        final PreparedStatement ps = mock(PreparedStatement.class);
        Jdbc.setTypedParameter(ps, 1, (Type<Object>) null, "value");
        Jdbc.setTypedParameter(ps, 2, (Type<Object>) null, null);
        Jdbc.setUnwrappedTypedParameter(ps, 3, null, "direct");
        verify(ps).setObject(1, "value");
        verify(ps).setObject(2, null);
        verify(ps).setObject(3, "direct");

        final CallableStatement cs = mock(CallableStatement.class);
        Jdbc.setTypedParameter(cs, "p1", (Type<Object>) null, "value");
        Jdbc.setTypedParameter(cs, "p2", (Type<Object>) null, null);
        Jdbc.setUnwrappedTypedParameter(cs, "p3", null, "direct");
        verify(cs).setObject("p1", "value");
        verify(cs).setObject("p2", null);
        verify(cs).setObject("p3", "direct");
    }

    @Test
    void eagerStatelessRowExtractorForTypeValidatesArguments() throws SQLException {
        final RowExtractor extractor = RowExtractor.forType(ParentBean.class, List.of("c.id", "c.name"), Map.of("c", "child"));

        assertThrows(IllegalArgumentException.class, () -> extractor.accept(null, new Object[2]));

        final ResultSet rs = mock(ResultSet.class);
        assertThrows(IllegalArgumentException.class, () -> extractor.accept(rs, null));
        final IllegalArgumentException undersized = assertThrows(IllegalArgumentException.class, () -> extractor.accept(rs, new Object[1]));
        assertTrue(undersized.getMessage().contains("output array length"), undersized.getMessage());
        verifyNoInteractions(rs);

        when(rs.getObject(1)).thenReturn("12");
        when(rs.getString(2)).thenReturn("alice");
        final Object[] row = new Object[] { null, null, "keep" };
        extractor.accept(rs, row);
        assertArrayEquals(new Object[] { 12L, "alice", "keep" }, row);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void explicitRowExtractorUsesTheLabelsReadWhenTheViewChangesWidth(final boolean grow) throws SQLException {
        final List<String> current = grow ? List.of("id", "name") : List.of("id");
        final List<String> labels = new AbstractList<>() {
            private boolean iterating;

            @Override
            public int size() {
                return iterating ? current.size() : (grow ? 1 : 2);
            }

            @Override
            public Iterator<String> iterator() {
                // The view changes between reporting its width and supplying the first label.
                iterating = true;
                return current.iterator();
            }

            @Override
            public String get(final int index) {
                return current.get(index);
            }
        };

        final RowExtractor extractor = RowExtractor.forType(ChildBean.class, labels);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn("42");
        when(rs.getString(2)).thenReturn("alice");
        final Object[] row = new Object[current.size()];
        extractor.accept(rs, row);

        assertArrayEquals(grow ? new Object[] { 42L, "alice" } : new Object[] { 42L }, row);
        verify(rs, never()).getMetaData();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void emptyRowExtractorSnapshotUsesMetadataAndCopiesPrefixes(final boolean initiallyNonempty) throws SQLException {
        final List<String> labels = new AbstractList<>() {
            private boolean nonempty = initiallyNonempty;

            @Override
            public int size() {
                // A live view can lose its last label before the factory reads it.
                final int previousSize = nonempty ? 1 : 0;
                nonempty = false;
                return previousSize;
            }

            @Override
            public String get(final int index) {
                throw new IndexOutOfBoundsException(index);
            }
        };
        final Map<String, String> prefixes = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        prefixes.put("c", "child");
        final RowExtractor extractor = RowExtractor.forType(ParentBean.class, labels, prefixes);
        prefixes.clear();

        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("C.id");
        when(rs.getObject(1)).thenReturn("42");
        final Object[] row = new Object[1];
        extractor.accept(rs, row);

        assertEquals(42L, row[0]);
        verify(rs).getMetaData();
    }

    @Test
    void restoreInterruptIfInterruptedHandlesWrapperChainsDepthLimitCyclesAndNonInterrupts() {
        try {
            Thread.interrupted();

            // Direct InterruptedException and UncheckedInterruptedException
            JdbcFailures.restoreInterruptIfInterrupted(new InterruptedException("direct"));
            assertTrue(Thread.interrupted());

            JdbcFailures.restoreInterruptIfInterrupted(new UncheckedInterruptedException(new InterruptedException("unchecked")));
            assertTrue(Thread.interrupted());

            // Single InvocationTargetException and UndeclaredThrowableException
            JdbcFailures.restoreInterruptIfInterrupted(new InvocationTargetException(new InterruptedException("ite")));
            assertTrue(Thread.interrupted());

            JdbcFailures.restoreInterruptIfInterrupted(new UndeclaredThrowableException(new InterruptedException("ute")));
            assertTrue(Thread.interrupted());

            // Nested alternating InvocationTargetException / UndeclaredThrowableException chains
            final Throwable nestedChecked = new UndeclaredThrowableException(
                    new InvocationTargetException(new UndeclaredThrowableException(new InterruptedException("nested"))));
            JdbcFailures.restoreInterruptIfInterrupted(nestedChecked);
            assertTrue(Thread.interrupted());

            final Throwable nestedUnchecked = new InvocationTargetException(
                    new UndeclaredThrowableException(new UncheckedInterruptedException(new InterruptedException("nested-unchecked"))));
            JdbcFailures.restoreInterruptIfInterrupted(nestedUnchecked);
            assertTrue(Thread.interrupted());

            // Depth limit: 15 wrappers deep still finds the interruption at depth 15; 16 wrappers stops at the depth cap.
            Throwable depth15 = new InterruptedException("depth-15");
            for (int i = 0; i < 15; i++) {
                depth15 = new InvocationTargetException(depth15);
            }
            JdbcFailures.restoreInterruptIfInterrupted(depth15);
            assertTrue(Thread.interrupted());

            Throwable depth16 = new InterruptedException("depth-16");
            for (int i = 0; i < 16; i++) {
                depth16 = new InvocationTargetException(depth16);
            }
            JdbcFailures.restoreInterruptIfInterrupted(depth16);
            assertFalse(Thread.interrupted());

            // Cyclic InvocationTargetException target must terminate cleanly without hanging.
            final InvocationTargetException cyclic = new InvocationTargetException(null) {
                private static final long serialVersionUID = 1L;

                @Override
                public Throwable getTargetException() {
                    return this;
                }
            };
            JdbcFailures.restoreInterruptIfInterrupted(cyclic);
            assertFalse(Thread.interrupted());

            // Null failure and null targets leave interrupt flag false.
            JdbcFailures.restoreInterruptIfInterrupted(null);
            JdbcFailures.restoreInterruptIfInterrupted(new InvocationTargetException(null));
            JdbcFailures.restoreInterruptIfInterrupted(new UndeclaredThrowableException(null));
            assertFalse(Thread.interrupted());

            // Non-interrupted wrappers leave interrupt flag false.
            JdbcFailures.restoreInterruptIfInterrupted(new InvocationTargetException(new SQLException("sql")));
            JdbcFailures.restoreInterruptIfInterrupted(new UndeclaredThrowableException(new IllegalStateException("other")));
            JdbcFailures.restoreInterruptIfInterrupted(new RuntimeException(new InterruptedException("not-unwrapped")));
            assertFalse(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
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

    public record FloatingPointBindings(Double score, Float rating) {
    }

    @Test
    void jsonConditionKeysPreserveMembershipRowsAndSkipUnsupportedOperandsQuietly() {
        try (MockedStatic<ParserFactory> pf = mockStatic(ParserFactory.class, CALLS_REAL_METHODS)) {
            pf.when(ParserFactory::isKryoParserAvailable).thenReturn(false);
            final var logger = mock(com.landawn.abacus.logging.Logger.class);
            final java.util.function.Function<Object, String> key = arg -> JdbcUtil.createCacheKey("items", "ItemDao.find", "dao1", new Object[] { arg },
                    logger);
            final List<String> props = List.of("a", "b");
            final String rows = key.apply(Filters.in(props, List.of(List.of(1, 2), List.of(3, 4))));
            assertNotNull(rows);
            assertNotEquals(rows, key.apply(Filters.in(props, List.of(List.of(1L, 2), List.of(3, 4)))));
            assertNotNull(key.apply(Filters.notIn(props, List.of(List.of(1, 2)))));
            assertNull(key.apply(Filters.in(props, List.of(List.of(1, List.of(2, 3))))));
            for (final Operator op : List.of(Operator.IN, Operator.NOT_IN)) {
                final String ids = key.apply(new Binary("id", op, List.of(1, 2)));
                assertNotNull(ids);
                assertNotEquals(ids, key.apply(new Binary("id", op, List.of(1L, 2))));
                assertNotEquals(ids, key.apply(new Binary("id", op, List.of(1, 3))));
                assertNull(key.apply(new Binary("id", op, List.of(List.of(1, 2)))));
            }
            assertNull(key.apply(Filters.eq("id", EntityId.of("id", 1))));
            for (final Number value : List.of(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Float.NaN, Float.POSITIVE_INFINITY,
                    Float.NEGATIVE_INFINITY)) {
                assertNull(key.apply(Filters.eq("score", value)));
                assertNull(key.apply(Filters.in("score", List.of(1, value))));
                final Object typed = DaoUtil.TypedParameter.of(value,
                        ParserUtil.getBeanInfo(FloatingPointBindings.class).getPropInfo(value instanceof Double ? "score" : "rating"));
                assertInstanceOf(DaoUtil.TypedParameter.class, typed);
                assertNull(key.apply(Filters.eq("score", typed)));
            }
            verifyNoInteractions(logger);
        }
    }

    @Test
    void createCacheKeyInJsonModeSnapshotsEntityIdsConditionsMapsArraysAndHolders() {
        try (MockedStatic<ParserFactory> pf = mockStatic(ParserFactory.class, CALLS_REAL_METHODS)) {
            pf.when(ParserFactory::isKryoParserAvailable).thenReturn(false);

            final java.util.function.Function<Object, String> jsonKey = arg -> JdbcUtil.createCacheKey("items", "ItemDao.find", "dao1", new Object[] { arg },
                    JdbcUtil.logger);

            // (a) EntityId with distinct entityName values (and unnamed EntityId) holding Condition and TypedParameter.
            final String userCondKey = jsonKey.apply(EntityId.of("User", "k", Filters.eq("a", 1)));
            final String orderCondKey = jsonKey.apply(EntityId.of("Order", "k", Filters.eq("a", 1)));
            final String unnamedCondKey = jsonKey.apply(EntityId.of("k", Filters.eq("a", 1)));
            final String userOtherCondKey = jsonKey.apply(EntityId.of("User", "k", Filters.eq("a", 2)));
            assertNotNull(userCondKey);
            assertNotNull(orderCondKey);
            assertNotNull(unnamedCondKey);
            assertNotNull(userOtherCondKey);
            assertNotEquals(userCondKey, orderCondKey);
            assertNotEquals(userCondKey, unnamedCondKey);
            assertNotEquals(orderCondKey, unnamedCondKey);
            assertNotEquals(userCondKey, userOtherCondKey);
            assertEquals(userCondKey, jsonKey.apply(EntityId.of("User", "k", Filters.eq("a", 1))));
            assertEquals(unnamedCondKey, jsonKey.apply(EntityId.of("k", Filters.eq("a", 1))));

            final Object typedLong1 = DaoUtil.TypedParameter.of(1L, ParserUtil.getBeanInfo(ChildBean.class).getPropInfo("id"));
            final Object typedLong2 = DaoUtil.TypedParameter.of(2L, ParserUtil.getBeanInfo(ChildBean.class).getPropInfo("id"));
            final Object typedStr1 = DaoUtil.TypedParameter.of("1", ParserUtil.getBeanInfo(ChildBean.class).getPropInfo("name"));
            assertInstanceOf(DaoUtil.TypedParameter.class, typedLong1);
            assertInstanceOf(DaoUtil.TypedParameter.class, typedLong2);
            assertInstanceOf(DaoUtil.TypedParameter.class, typedStr1);

            final String userTypedKey = jsonKey.apply(EntityId.of("User", "k", typedLong1));
            final String orderTypedKey = jsonKey.apply(EntityId.of("Order", "k", typedLong1));
            final String unnamedTypedKey = jsonKey.apply(EntityId.of("k", typedLong1));
            final String userTypedDiffValKey = jsonKey.apply(EntityId.of("User", "k", typedLong2));
            final String userTypedDiffTypeKey = jsonKey.apply(EntityId.of("User", "k", typedStr1));
            assertNotNull(userTypedKey);
            assertNotNull(orderTypedKey);
            assertNotNull(unnamedTypedKey);
            assertNotNull(userTypedDiffValKey);
            assertNotNull(userTypedDiffTypeKey);
            assertNotEquals(userTypedKey, orderTypedKey);
            assertNotEquals(userTypedKey, unnamedTypedKey);
            assertNotEquals(orderTypedKey, unnamedTypedKey);
            assertNotEquals(userTypedKey, userTypedDiffValKey);
            assertNotEquals(userTypedKey, userTypedDiffTypeKey);
            assertEquals(userTypedKey, jsonKey.apply(EntityId.of("User", "k", typedLong1)));

            // (b) Map with distinct Condition keys having identical toString(): eq("id", 1) vs eq("id", 1L).
            final Condition eqInt = Filters.eq("id", 1);
            final Condition eqLong = Filters.eq("id", 1L);
            assertEquals(eqInt.toString(), eqLong.toString());
            assertNotEquals(eqInt, eqLong);

            final Map<Object, Object> mapA = new LinkedHashMap<>();
            mapA.put(eqInt, "int-entry");
            mapA.put(eqLong, "long-entry");
            final Map<Object, Object> mapB = new LinkedHashMap<>();
            mapB.put(eqInt, "int-entry-modified");
            mapB.put(eqLong, "long-entry");
            final String mapAKey = jsonKey.apply(mapA);
            final String mapBKey = jsonKey.apply(mapB);
            assertNotNull(mapAKey);
            assertNotNull(mapBKey);
            assertNotEquals(mapAKey, mapBKey, "normalized Map entry pairs must not overwrite distinct Condition keys with equal toString()");
            assertEquals(mapAKey, jsonKey.apply(mapA));

            final String intOnlyKey = jsonKey.apply(Map.of(eqInt, "v"));
            final String longOnlyKey = jsonKey.apply(Map.of(eqLong, "v"));
            assertNotNull(intOnlyKey);
            assertNotNull(longOnlyKey);
            assertNotEquals(intOnlyKey, longOnlyKey);

            // (c) Snapshot typed arrays without storing normalized values back into the source array.
            final Condition[] condArr1 = new Condition[] { Filters.eq("a", 1), Filters.eq("b", 2) };
            final Condition[] condArr2 = new Condition[] { Filters.eq("a", 1), Filters.eq("b", 3) };
            final Condition[] condArrNullFirst = new Condition[] { null, Filters.eq("b", 2) };
            final Object[] objArrSame = new Object[] { Filters.eq("a", 1), Filters.eq("b", 2) };
            final String condArr1Key = jsonKey.apply(condArr1);
            final String condArr2Key = jsonKey.apply(condArr2);
            final String condArrNullFirstKey = jsonKey.apply(condArrNullFirst);
            final String objArrSameKey = jsonKey.apply(objArrSame);
            assertNotNull(condArr1Key);
            assertNotNull(condArr2Key);
            assertNotNull(condArrNullFirstKey);
            assertNotNull(objArrSameKey);
            assertNotEquals(condArr1Key, condArr2Key);
            assertNotEquals(condArr1Key, condArrNullFirstKey);
            assertNotEquals(condArr1Key, objArrSameKey);
            assertEquals(condArr1Key, jsonKey.apply(new Condition[] { Filters.eq("a", 1), Filters.eq("b", 2) }));

            // (d) u.Optional and u.Nullable (and java.util.Optional) holding Condition.
            final String uOpt1Key = jsonKey.apply(u.Optional.of(Filters.eq("a", 1)));
            final String uOpt2Key = jsonKey.apply(u.Optional.of(Filters.eq("a", 2)));
            final String uOptEmptyKey = jsonKey.apply(u.Optional.empty());
            final String nullable1Key = jsonKey.apply(u.Nullable.of(Filters.eq("a", 1)));
            final String nullable2Key = jsonKey.apply(u.Nullable.of(Filters.eq("a", 2)));
            final String nullablePresentNullKey = jsonKey.apply(u.Nullable.of(null));
            final String nullableEmptyKey = jsonKey.apply(u.Nullable.empty());
            final String jdkOpt1Key = jsonKey.apply(Optional.of(Filters.eq("a", 1)));
            assertNotNull(uOpt1Key);
            assertNotNull(uOpt2Key);
            assertNotNull(uOptEmptyKey);
            assertNotNull(nullable1Key);
            assertNotNull(nullable2Key);
            assertNotNull(nullablePresentNullKey);
            assertNotNull(nullableEmptyKey);
            assertNotNull(jdkOpt1Key);
            assertNotEquals(uOpt1Key, uOpt2Key);
            assertNotEquals(uOpt1Key, uOptEmptyKey);
            assertNotEquals(nullable1Key, nullable2Key);
            assertNotEquals(nullable1Key, nullablePresentNullKey);
            assertNotEquals(nullablePresentNullKey, nullableEmptyKey);
            assertNotEquals(uOpt1Key, nullable1Key);
            assertNotEquals(uOpt1Key, jdkOpt1Key);
            assertEquals(uOpt1Key, jsonKey.apply(u.Optional.of(Filters.eq("a", 1))));
            assertEquals(nullable1Key, jsonKey.apply(u.Nullable.of(Filters.eq("a", 1))));

            // (e) A snapshot must retain earlier values when a later element needs normalization.
            final String listAKey = jsonKey.apply(List.of("keep0", 42, Filters.eq("a", 1)));
            final String listBKey = jsonKey.apply(List.of("diff0", 42, Filters.eq("a", 1)));
            final String listCKey = jsonKey.apply(List.of("keep0", 99, Filters.eq("a", 1)));
            final String listDKey = jsonKey.apply(List.of("keep0", 42, Filters.eq("a", 2)));
            assertNotNull(listAKey);
            assertNotNull(listBKey);
            assertNotNull(listCKey);
            assertNotNull(listDKey);
            assertNotEquals(listAKey, listBKey);
            assertNotEquals(listAKey, listCKey);
            assertNotEquals(listAKey, listDKey);
            assertEquals(listAKey, jsonKey.apply(List.of("keep0", 42, Filters.eq("a", 1))));

            final Map<Object, Object> snapshot1 = new LinkedHashMap<>();
            snapshot1.put("k0", "v0");
            snapshot1.put("k1", 10);
            snapshot1.put("k2", Filters.eq("x", 1));
            final Map<Object, Object> snapshot2 = new LinkedHashMap<>();
            snapshot2.put("k0", "v0-changed");
            snapshot2.put("k1", 10);
            snapshot2.put("k2", Filters.eq("x", 1));
            final Map<Object, Object> snapshot3 = new LinkedHashMap<>();
            snapshot3.put("k0", "v0");
            snapshot3.put("k1", 20);
            snapshot3.put("k2", Filters.eq("x", 1));
            final Map<Object, Object> snapshot4 = new LinkedHashMap<>();
            snapshot4.put("k0", "v0");
            snapshot4.put("k1", 10);
            snapshot4.put("k2", Filters.eq("x", 2));
            final String snapshotKey1 = jsonKey.apply(snapshot1);
            final String snapshotKey2 = jsonKey.apply(snapshot2);
            final String snapshotKey3 = jsonKey.apply(snapshot3);
            final String snapshotKey4 = jsonKey.apply(snapshot4);
            assertNotNull(snapshotKey1);
            assertNotNull(snapshotKey2);
            assertNotNull(snapshotKey3);
            assertNotNull(snapshotKey4);
            assertNotEquals(snapshotKey1, snapshotKey2);
            assertNotEquals(snapshotKey1, snapshotKey3);
            assertNotEquals(snapshotKey1, snapshotKey4);
            assertEquals(snapshotKey1, jsonKey.apply(snapshot1));

            final String entityKey1 = jsonKey.apply(EntityId.of("User", "k0", "v0", "k1", Filters.eq("x", 1)));
            final String entityKey2 = jsonKey.apply(EntityId.of("User", "k0", "v0-diff", "k1", Filters.eq("x", 1)));
            final String entityKeyOrder = jsonKey.apply(EntityId.of("Order", "k0", "v0", "k1", Filters.eq("x", 1)));
            assertNotNull(entityKey1);
            assertNotNull(entityKey2);
            assertNotNull(entityKeyOrder);
            assertNotEquals(entityKey1, entityKey2);
            assertNotEquals(entityKey1, entityKeyOrder);
        }
    }

    @Test
    void loadDriverClassWithoutInitHandlesNullContextClassLoaderAndBootstrapFallback() {
        final String probeName = JdbcCoreReviewFixesTest.class.getName() + "$NullTcclNonDriverProbe";
        assertFalse(NULL_TCCL_PROBE_INITIALIZED.get());

        // Exercise private 1-arg loadDriverClassWithoutInit via createConnection when TCCL is null.
        final Thread current = Thread.currentThread();
        final ClassLoader originalTccl = current.getContextClassLoader();
        try {
            current.setContextClassLoader(null);
            final ClassCastException cce = assertThrows(ClassCastException.class, () -> JdbcUtil.createConnection(probeName, "jdbc:h2:mem:ignored", "sa", ""));
            assertTrue(cce.getMessage().contains("NullTcclNonDriverProbe"), cce.getMessage());
            assertFalse(NULL_TCCL_PROBE_INITIALIZED.get(), "non-Driver probe must not be initialized when TCCL is null");

            final IllegalArgumentException missingViaTccl = assertThrows(IllegalArgumentException.class,
                    () -> JdbcUtil.createConnection("com.example.nonexistent.MissingDriver", "jdbc:h2:mem:ignored", "sa", ""));
            assertInstanceOf(ClassNotFoundException.class, missingViaTccl.getCause());
        } finally {
            current.setContextClassLoader(originalTccl);
        }

        // Exercise package-private 3-arg helper directly: (null, non-null fallback).
        final Class<?> loadedViaFallback = JdbcUtil.loadDriverClassWithoutInit(probeName, null, JdbcUtil.class.getClassLoader());
        assertEquals(probeName, loadedViaFallback.getName());
        assertFalse(NULL_TCCL_PROBE_INITIALIZED.get(), "loadDriverClassWithoutInit must not run <clinit>");

        // Exercise (null, null) bootstrap class loader path.
        assertSame(String.class, JdbcUtil.loadDriverClassWithoutInit("java.lang.String", null, null));
        final IllegalArgumentException missingBootstrap = assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.loadDriverClassWithoutInit("com.example.nonexistent.BootstrapMissingDriver", null, null));
        assertInstanceOf(ClassNotFoundException.class, missingBootstrap.getCause());

        // Exercise non-null contextLoader miss falling back to fallbackLoader.
        final ClassLoader bootstrapOnlyLoader = new ClassLoader(null) {
        };
        assertSame(loadedViaFallback, JdbcUtil.loadDriverClassWithoutInit(probeName, bootstrapOnlyLoader, JdbcUtil.class.getClassLoader()));
        assertFalse(NULL_TCCL_PROBE_INITIALIZED.get());

        final IllegalArgumentException missingBoth = assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.loadDriverClassWithoutInit("com.example.nonexistent.MissingInBoth", bootstrapOnlyLoader, JdbcUtil.class.getClassLoader()));
        assertInstanceOf(ClassNotFoundException.class, missingBoth.getCause());
    }

    @Test
    void getColumnLabelsReturnsEmptyListWhenMetaDataIsNull() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getMetaData()).thenReturn(null);

        final List<String> labels = JdbcUtil.getColumnLabels(rs);
        assertNotNull(labels);
        assertTrue(labels.isEmpty());
        verify(rs).getMetaData();
        assertEquals(0, JdbcUtil.getColumnCount(rs));
        assertEquals(-1, JdbcUtil.getColumnIndex(rs, "id"));
        assertTrue(assertThrows(SQLException.class, () -> JdbcUtil.extractResultSetToDataset(rs, 0, 1, null, null, false)).getMessage().contains("metadata"));
        verify(rs, never()).next();
    }

    @Test
    void columnProbeWithoutMetadataFailsAndClosesBothResources() throws SQLException {
        final java.sql.Connection conn = mock(java.sql.Connection.class);
        final java.sql.DatabaseMetaData db = mock(java.sql.DatabaseMetaData.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        when(conn.getMetaData()).thenReturn(db);
        when(db.getDatabaseProductName()).thenReturn("H2");
        when(db.getIdentifierQuoteString()).thenReturn("\"");
        when(db.getColumns(any(), any(), any(), any())).thenReturn(mock(ResultSet.class));
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(stmt.executeQuery()).thenReturn(rs);
        assertTrue(assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(conn, "items")).getMessage().contains("metadata"));
        verify(rs).close();
        verify(stmt).close();
    }
}
