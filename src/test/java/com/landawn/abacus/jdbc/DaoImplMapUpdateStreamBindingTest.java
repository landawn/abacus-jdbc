package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.query.Filters;

/**
 * {@code update(Map, cond)} and {@code update(Map, id)} bind an {@code InputStream}/{@code Reader} given for an
 * {@code Object}-typed entity property as a stream, as {@code update(entity, ...)} does, instead of passing it to
 * {@code setObject} with the {@code ObjectType} of the property.
 */
class DaoImplMapUpdateStreamBindingTest extends TestBase {

    @Table("mu_payload")
    public static class MuPayload {
        @Id
        private long id;
        private Object payload;
        private Object notes;
        private String label;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public Object getPayload() {
            return payload;
        }

        public void setPayload(final Object payload) {
            this.payload = payload;
        }

        public Object getNotes() {
            return notes;
        }

        public void setNotes(final Object notes) {
            this.notes = notes;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    public interface MuPayloadDao extends CrudDao<MuPayload, Long, MuPayloadDao> {
    }

    public interface UncheckedMuPayloadDao extends UncheckedCrudDao<MuPayload, Long, UncheckedMuPayloadDao> {
    }

    private JdbcDataSource ds;
    private final List<String> setters = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:map_update_stream_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE mu_payload (id BIGINT PRIMARY KEY, payload BLOB, notes CLOB, label VARCHAR(50))");
            st.execute("INSERT INTO mu_payload (id, payload, notes, label) VALUES (1, NULL, NULL, 'old')");
        }
    }

    // WHY: DB_CLOSE_DELAY=-1 keeps the uniquely named in-memory database for the life of the JVM; without the
    // shutdown every test invocation left one behind.
    @AfterEach
    void tearDown() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("SHUTDOWN");
        }
    }

    private static Map<String, Object> streamProps(final byte[] bytes, final String text, final String label) {
        final Map<String, Object> props = new LinkedHashMap<>();
        props.put("payload", new ByteArrayInputStream(bytes));
        props.put("notes", new StringReader(text));
        props.put("label", label);
        return props;
    }

    private void assertBoundAsStreams() {
        assertTrue(setters.contains("setBinaryStream:1"), "InputStream bound as a stream: " + setters);
        assertTrue(setters.contains("setCharacterStream:2"), "Reader bound as a stream: " + setters);
        assertFalse(setters.contains("setObject:1") || setters.contains("setObject:2"), "not bound with setObject: " + setters);
        // A typed (non-Object) property keeps its own type.
        assertTrue(setters.contains("setString:3"), setters.toString());
    }

    private void assertRow(final byte[] bytes, final String text, final String label) throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT payload, notes, label FROM mu_payload WHERE id = 1")) {
            assertTrue(rs.next());
            assertArrayEquals(bytes, rs.getBytes(1));
            assertEquals(text, rs.getString(2));
            assertEquals(label, rs.getString(3));
        }
    }

    @Test
    void updateMapByCondition_bindsStreamsOfObjectTypedPropertiesAsStreams() throws SQLException {
        final MuPayloadDao dao = JdbcUtil.createDao(MuPayloadDao.class, recordingSettersDataSource());

        assertEquals(1, dao.update(streamProps(new byte[] { 1, 2, 3 }, "text-1", "l1"), Filters.eq("id", 1L)));

        assertBoundAsStreams();
        assertRow(new byte[] { 1, 2, 3 }, "text-1", "l1");
    }

    @Test
    void updateMapById_bindsStreamsOfObjectTypedPropertiesAsStreams() throws SQLException {
        final MuPayloadDao dao = JdbcUtil.createDao(MuPayloadDao.class, recordingSettersDataSource());

        assertEquals(1, dao.update(streamProps(new byte[] { 4, 5 }, "text-2", "l2"), 1L));

        assertBoundAsStreams();
        assertRow(new byte[] { 4, 5 }, "text-2", "l2");
    }

    @Test
    void uncheckedUpdateMap_bindsStreamsOfObjectTypedPropertiesAsStreams() throws SQLException {
        final UncheckedMuPayloadDao dao = JdbcUtil.createDao(UncheckedMuPayloadDao.class, recordingSettersDataSource());

        assertEquals(1, dao.update(streamProps(new byte[] { 6 }, "text-3", "l3"), Filters.eq("id", 1L)));
        assertBoundAsStreams();
        assertRow(new byte[] { 6 }, "text-3", "l3");

        setters.clear();
        assertEquals(1, dao.update(streamProps(new byte[] { 7, 8 }, "text-4", "l4"), 1L));
        assertBoundAsStreams();
        assertRow(new byte[] { 7, 8 }, "text-4", "l4");
    }

    // Any other value of an Object-typed property, and null, keep the ObjectType binding of the property.
    @Test
    void updateMap_otherValuesOfObjectTypedPropertyKeepTheObjectBinding() throws SQLException {
        final MuPayloadDao dao = JdbcUtil.createDao(MuPayloadDao.class, recordingSettersDataSource());

        final Map<String, Object> props = new LinkedHashMap<>();
        props.put("payload", new byte[] { 9, 9 });
        props.put("notes", "plain");
        props.put("label", "l5");

        assertEquals(1, dao.update(props, Filters.eq("id", 1L)));
        assertTrue(setters.contains("setObject:1") && setters.contains("setObject:2"), setters.toString());
        assertFalse(setters.contains("setBinaryStream:1") || setters.contains("setCharacterStream:2"), setters.toString());
        assertTrue(setters.contains("setString:3"), setters.toString());
        assertRow(new byte[] { 9, 9 }, "plain", "l5");

        setters.clear();
        props.put("payload", null);
        props.put("notes", null);
        assertEquals(1, dao.update(props, 1L));
        assertFalse(setters.contains("setBinaryStream:1") || setters.contains("setCharacterStream:2"), setters.toString());
        assertRow(null, null, "l5");
    }

    /** Wraps the data source so each indexed {@code PreparedStatement} setter call is recorded as "name:index". */
    private DataSource recordingSettersDataSource() {
        final ClassLoader cl = getClass().getClassLoader();

        return (DataSource) Proxy.newProxyInstance(cl, new Class<?>[] { DataSource.class }, (dsProxy, dsMethod, dsArgs) -> {
            final Object result = invokeUnwrapped(ds, dsMethod, dsArgs);

            if (!(result instanceof final Connection conn)) {
                return result;
            }

            return Proxy.newProxyInstance(cl, new Class<?>[] { Connection.class }, (connProxy, connMethod, connArgs) -> {
                final Object connResult = invokeUnwrapped(conn, connMethod, connArgs);

                if (!(connResult instanceof final PreparedStatement stmt) || !connMethod.getName().equals("prepareStatement")) {
                    return connResult;
                }

                return Proxy.newProxyInstance(cl, new Class<?>[] { PreparedStatement.class }, (stProxy, stMethod, stArgs) -> {
                    if (stMethod.getName().startsWith("set") && stArgs != null && stArgs.length >= 2 && stArgs[0] instanceof Integer) {
                        setters.add(stMethod.getName() + ":" + stArgs[0]);
                    }

                    return invokeUnwrapped(stmt, stMethod, stArgs);
                });
            });
        });
    }

    private static Object invokeUnwrapped(final Object target, final Method method, final Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (final InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
