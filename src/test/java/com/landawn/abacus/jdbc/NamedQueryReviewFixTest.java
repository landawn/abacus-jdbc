package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.ImmutableList;

/**
 * Regression tests pinning NamedQuery contracts verified during code review:
 * constructor statement cleanup, close-on-unknown-parameter, repeated-name fan-out,
 * negative stream length rejection, and tolerant Map-based binding.
 */
public class NamedQueryReviewFixTest extends TestBase {

    public static class PlanBeanA {
        private int id;
        private String name;

        public PlanBeanA() {
        }

        PlanBeanA(final int id, final String name) {
            this.id = id;
            this.name = name;
        }

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    // Same placeholder names, other property types: a plan of the wrong class would bind with the wrong setter (or fail).
    public static class PlanBeanB {
        private String name;
        private String id;

        public PlanBeanB() {
        }

        PlanBeanB(final String id, final String name) {
            this.id = id;
            this.name = name;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public String getId() {
            return id;
        }

        public void setId(final String id) {
            this.id = id;
        }
    }

    private static Object cachedBeanPlan(final NamedQuery query) throws Exception {
        final java.lang.reflect.Field field = NamedQuery.class.getDeclaredField("cachedBeanParameterPlan");
        field.setAccessible(true);
        return field.get(query);
    }

    // The bean plan is cached as one record (a hit allocated a new one), per last bean class: switching A, B, A re-resolves and
    // binds each class's own properties, also through addBatchParameters(Iterator); close drops it (no class-loader pinning).
    @Test
    void beanParameterPlanIsReusedPerClassAndDroppedOnClose() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("INSERT INTO t (id, name) VALUES (:id, :name)"));

        query.setParameters(new PlanBeanA(1, "a1"));
        verify(stmt).setInt(1, 1);
        verify(stmt).setString(2, "a1");
        final Object planA = cachedBeanPlan(query);

        query.setParameters(new PlanBeanA(2, "a2"));
        verify(stmt).setInt(1, 2);
        assertSame(planA, cachedBeanPlan(query));

        query.setParameters(new PlanBeanB("b-1", "b1"));
        verify(stmt).setString(1, "b-1");
        verify(stmt).setString(2, "b1");
        final Object planB = cachedBeanPlan(query);
        assertFalse(planA == planB);

        query.addBatchParameters(Arrays.asList(new PlanBeanA(3, "a3"), new PlanBeanA(4, "a4")).iterator());
        verify(stmt).setInt(1, 3);
        verify(stmt).setInt(1, 4);
        verify(stmt).setString(2, "a4");

        query.addBatchParameters(Arrays.asList(new PlanBeanB("b-2", "b2")).iterator());
        verify(stmt).setString(1, "b-2");

        query.setParameters(new PlanBeanA(5, "a5"));
        verify(stmt).setInt(1, 5);
        verify(stmt).setString(2, "a5");
        final Object planA2 = cachedBeanPlan(query);
        assertSame(planA2, cachedBeanPlan(query));

        query.close();
        assertEquals(null, cachedBeanPlan(query));
        verify(stmt).close();
    }

    // Regression: binding does not check for a closed query, so a bean bound after close() re-cached its plan and the kept
    // closed query pinned the bean class again (closeStatement() had already run, so nothing dropped it).
    @Test
    void beanBoundAfterCloseIsNotCachedOnTheClosedQuery() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("INSERT INTO t (id, name) VALUES (:id, :name)"));

        query.close();

        // The mock statement accepts binding after close, as some drivers do; a closing driver would fail the bind instead.
        query.setParameters(new PlanBeanA(1, "a1"));
        verify(stmt).setInt(1, 1);
        assertEquals(null, cachedBeanPlan(query));

        // A second bind of the same class resolves again rather than finding a cached plan.
        query.setParameters(new PlanBeanA(2, "a2"));
        verify(stmt).setInt(1, 2);
        assertEquals(null, cachedBeanPlan(query));

        // An open query still caches.
        final NamedQuery open = new NamedQuery(mock(PreparedStatement.class), ParsedSql.parse("INSERT INTO t (id, name) VALUES (:id, :name)"));
        open.setParameters(new PlanBeanA(3, "a3"));
        assertTrue(cachedBeanPlan(open) != null);
        open.close();
    }

    @Test
    void constructorClosesStatementWhenParameterMetadataIsInconsistent() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ParsedSql parsedSql = mock(ParsedSql.class);
        when(parsedSql.namedParameters()).thenReturn(ImmutableList.of("a", "b"));
        when(parsedSql.parameterCount()).thenReturn(1);
        when(parsedSql.originalSql()).thenReturn("SELECT * FROM t WHERE x = :a");

        assertThrows(IllegalArgumentException.class, () -> new NamedQuery(stmt, parsedSql));
        verify(stmt).close();
    }

    @Test
    void constructorRejectsNullParameterNamesEvenWhenCountIsZeroAndSuppressesCloseFailure() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Error closeFailure = new AssertionError("close failed");
        doThrow(closeFailure).when(stmt).close();

        final ParsedSql parsedSql = mock(ParsedSql.class);
        when(parsedSql.namedParameters()).thenReturn(null);
        when(parsedSql.parameterCount()).thenReturn(0);
        when(parsedSql.originalSql()).thenReturn("SELECT 1");

        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> new NamedQuery(stmt, parsedSql));
        verify(stmt).close();
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(closeFailure, thrown.getSuppressed()[0]);
    }

    @Test
    void constructorRejectsNullElementInParameterNamesAndClosesStatement() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ParsedSql parsedSql = mock(ParsedSql.class);
        when(parsedSql.namedParameters()).thenReturn(ImmutableList.wrap(Arrays.asList("a", null)));
        when(parsedSql.parameterCount()).thenReturn(2);
        when(parsedSql.originalSql()).thenReturn("SELECT * FROM t WHERE x = :a AND y = :b");

        assertThrows(IllegalArgumentException.class, () -> new NamedQuery(stmt, parsedSql));
        verify(stmt).close();
    }

    @Test
    void unknownParameterNameClosesQueryOnLinearLookupPath() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE x = :a AND y = :b"));

        assertThrows(IllegalArgumentException.class, () -> query.setString("nope", "v"));
        assertTrue(query.isClosed);
        verify(stmt).close();
    }

    @Test
    void unknownParameterNameClosesQueryOnMapLookupPath() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE a = :a AND b = :b AND c = :c AND d = :d AND e = :e"));

        assertThrows(IllegalArgumentException.class, () -> query.setInt("nope", 1));
        assertTrue(query.isClosed);
        verify(stmt).close();
    }

    @Test
    void repeatedParameterNameBindsEveryOccurrence() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE x = :v OR y = :v"));

        query.setInt("v", 42);

        verify(stmt).setInt(1, 42);
        verify(stmt).setInt(2, 42);
        assertFalse(query.isClosed);
    }

    @Test
    void negativeStreamLengthIsRejectedWithIllegalArgumentException() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE x = :v"));

        assertThrows(IllegalArgumentException.class, () -> query.setBinaryStream("v", new ByteArrayInputStream(new byte[] { 1 }), -1));
        assertTrue(query.isClosed);
    }

    @Test
    void setParametersFromMapIgnoresKeysThatAreNotParameters() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE x = :a AND y = :b"));

        final Map<String, Object> params = new HashMap<>();
        params.put("a", "alpha");
        params.put("unknownKey", "ignored");

        query.setParameters(params);

        verify(stmt).setString(1, "alpha");
        verifyNoMoreInteractions(stmt);
        assertFalse(query.isClosed);
    }

    @Test
    void setParametersFromMapReadsEachDistinctNameOnceAcrossRepeatedPlaceholders() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE x = :v OR y = :v OR z = :v"));
        final AtomicInteger getCount = new AtomicInteger();

        final Map<String, Object> params = new HashMap<>() {
            @Override
            public Object get(final Object key) {
                if ("v".equals(key)) {
                    getCount.incrementAndGet();
                }

                return super.get(key);
            }
        };
        params.put("v", "once");

        query.setParameters(params);

        assertEquals(1, getCount.get());
        verify(stmt).setString(1, "once");
        verify(stmt).setString(2, "once");
        verify(stmt).setString(3, "once");
    }

    @Test
    void setNullByNameUsesMappedPositionsAndRequestedSqlType() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE x = :v OR y = :v"));

        query.setNull("v", Types.INTEGER);

        verify(stmt).setNull(1, Types.INTEGER);
        verify(stmt).setNull(2, Types.INTEGER);
    }

    @Test
    void selectiveBeanBindingRejectsListedNameThatIsNotASqlParameter() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE x = :name"));

        final Bean bean = new Bean();
        bean.setName("n");

        assertThrows(IllegalArgumentException.class, () -> query.setParameters(bean, List.of("age")));
        assertTrue(query.isClosed);
        verify(stmt).close();
    }

    @Test
    void selectiveBeanBindingRejectsNullParameterNameAndClosesQuery() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE x = :name"));

        final Bean bean = new Bean();
        bean.setName("n");

        assertThrows(IllegalArgumentException.class, () -> query.setParameters(bean, Arrays.asList((String) null)));
        assertTrue(query.isClosed);
        verify(stmt).close();
    }

    // Regression: setParameters(entity, names) resolved the bean metadata before its cleanup block, so an entity class with
    // invalid property metadata threw without closing the query.
    @Test
    void selectiveBeanBindingClosesQueryWhenBeanMetadataIsInvalid() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE x = :name"));

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> query.setParameters(new AbstractQueryStreamTest.BlankPaddedColumnBean(), List.of("name")));

        assertTrue(failure.getMessage().contains("whitespace"));
        assertTrue(query.isClosed);
        verify(stmt).close();
    }

    @Test
    void genericRecordWithObjectErasedStreamPropertyBuffersRepeatedPlaceholder() throws Exception {
        final byte[] expected = "repeated-stream-payload".getBytes(StandardCharsets.UTF_8);

        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:named_query_generic_stream;DB_CLOSE_DELAY=-1");
             Statement ddl = conn.createStatement()) {
            ddl.execute("CREATE TABLE stream_pair (id INT PRIMARY KEY, first_blob BLOB, second_blob BLOB)");

            try (NamedQuery q1 = JdbcUtil.prepareNamedQuery(conn, "INSERT INTO stream_pair (id, first_blob, second_blob) VALUES (1, :data, :data)")) {
                final GenericBox<InputStream> box1 = new GenericBox<>(new ByteArrayInputStream(expected));
                q1.setParameters(box1).insert();
            }

            try (NamedQuery q2 = JdbcUtil.prepareNamedQuery(conn, "INSERT INTO stream_pair (id, first_blob, second_blob) VALUES (2, :data, :data)")) {
                final GenericBox<InputStream> box2 = new GenericBox<>(new ByteArrayInputStream(expected));
                q2.setParameters(box2, List.of("data")).insert();
            }

            try (ResultSet rs = ddl.executeQuery("SELECT id, first_blob, second_blob FROM stream_pair ORDER BY id")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertArrayEquals(expected, rs.getBytes(2));
                assertArrayEquals(expected, rs.getBytes(3));

                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
                assertArrayEquals(expected, rs.getBytes(2));
                assertArrayEquals(expected, rs.getBytes(3));
            }
        }
    }

    @Test
    void emptyBatchParametersAreANoOp() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("INSERT INTO t (x) VALUES (:v)"));

        query.addBatchParameters(List.of());

        verify(stmt, never()).addBatch();
        assertFalse(query.isClosed);
    }

    public record GenericBox<T>(T data) {
    }

    public static class Bean {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }
}
