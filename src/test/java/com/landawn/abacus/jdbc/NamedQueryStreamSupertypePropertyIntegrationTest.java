package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

/**
 * A bean property declared as a supertype of a stream other than {@code Object} ({@code Closeable}) or as a type variable:
 * its {@code InputStream}/{@code Reader} value is bound as a stream, so a repeated named parameter gets the whole content
 * at every occurrence (it was passed to {@code setObject} once per occurrence, the same stream each time).
 */
@Tag("integration")
class NamedQueryStreamSupertypePropertyIntegrationTest extends TestBase {

    public static class CloseablePayloadBean {
        private Closeable payload;

        public Closeable getPayload() {
            return payload;
        }

        public void setPayload(final Closeable payload) {
            this.payload = payload;
        }
    }

    public static class GenericPayloadBean<T> {
        private T payload;

        public T getPayload() {
            return payload;
        }

        public void setPayload(final T payload) {
            this.payload = payload;
        }
    }

    private static Object beanOf(final boolean generic, final Closeable payload) {
        if (generic) {
            final GenericPayloadBean<Closeable> bean = new GenericPayloadBean<>();
            bean.setPayload(payload);
            return bean;
        }

        final CloseablePayloadBean bean = new CloseablePayloadBean();
        bean.setPayload(payload);
        return bean;
    }

    @ParameterizedTest(name = "generic property: {0}")
    @ValueSource(booleans = { false, true })
    void repeatedBinaryStreamOfAStreamSupertypePropertyIsReplayed(final boolean generic) throws Exception {
        final byte[] expected = { 1, 2, 3 };

        for (final boolean selectedNames : new boolean[] { false, true }) {
            final Object bean = beanOf(generic, new ByteArrayInputStream(expected));

            try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:stream_supertype_bytes");
                 NamedQuery query = JdbcUtil.prepareNamedQuery(connection, "select :payload, :payload")) {
                if (selectedNames) {
                    query.setParameters(bean, List.of("payload"));
                } else {
                    query.setParameters(bean);
                }

                query.query((Jdbc.ResultExtractor<Void>) result -> {
                    assertTrue(result.next());
                    assertArrayEquals(expected, result.getBytes(1));
                    assertArrayEquals(expected, result.getBytes(2));
                    assertFalse(result.next());
                    return null;
                });
            }
        }
    }

    @ParameterizedTest(name = "generic property: {0}")
    @ValueSource(booleans = { false, true })
    void repeatedReaderOfAStreamSupertypePropertyIsReplayed(final boolean generic) throws Exception {
        for (final boolean selectedNames : new boolean[] { false, true }) {
            final Object bean = beanOf(generic, new StringReader("abc"));

            try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:stream_supertype_readers");
                 NamedQuery query = JdbcUtil.prepareNamedQuery(connection, "select :payload, :payload")) {
                if (selectedNames) {
                    query.setParameters(bean, List.of("payload"));
                } else {
                    query.setParameters(bean);
                }

                query.query((Jdbc.ResultExtractor<Void>) result -> {
                    assertTrue(result.next());
                    assertEquals("abc", result.getString(1));
                    assertEquals("abc", result.getString(2));
                    assertFalse(result.next());
                    return null;
                });
            }
        }
    }

    // The direct named-SQL execution of JdbcUtil shares the rule (and its replay of a repeated stream).
    @ParameterizedTest(name = "generic property: {0}")
    @ValueSource(booleans = { false, true })
    void jdbcUtilNamedSqlBindsAStreamSupertypePropertyAsAStream(final boolean generic) throws Exception {
        final byte[] expected = { 4, 5, 6 };

        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:stream_supertype_jdbcutil")) {
            JdbcUtil.executeUpdate(connection, "create table payloads (id int primary key, a varbinary(16), b varbinary(16))");
            assertEquals(1, JdbcUtil.executeUpdate(connection, "insert into payloads (id, a, b) values (1, :payload, :payload)",
                    beanOf(generic, new ByteArrayInputStream(expected))));

            try (NamedQuery query = JdbcUtil.prepareNamedQuery(connection, "select a, b from payloads where id = :id")) {
                query.setInt("id", 1).query((Jdbc.ResultExtractor<Void>) result -> {
                    assertTrue(result.next());
                    assertArrayEquals(expected, result.getBytes(1));
                    assertArrayEquals(expected, result.getBytes(2));
                    return null;
                });
            }
        }
    }
}
