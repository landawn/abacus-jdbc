package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.query.condition.Condition;

/** A VirtualMachineError thrown while a failed read's JDBC handles are released is reported, not suppressed on the read's failure. */
@Tag("integration")
class CrudReadOpsHandleReleaseVmErrorTest extends TestBase {
    private static final ThreadLocal<Blob> BLOB = new ThreadLocal<>();
    private static final SQLException READ_FAILURE = new SQLException("read");

    public static class Doc {
        @Id
        public long id;
        public Blob content;

        public Doc() {
        }

        Doc(final long id) {
            this.id = id;
        }
    }

    public interface FailingDao extends CrudDao<Doc, Long, FailingDao> {
        @Override
        default List<Doc> list(final Collection<String> names, final Condition condition) throws SQLException {
            throw failAfterReadingARow();
        }

        @Override
        default Doc getOrNull(final Long id, final Collection<String> names) throws SQLException {
            throw failAfterReadingARow();
        }

        private static SQLException failAfterReadingARow() throws SQLException {
            final ResultSet rs = mock(ResultSet.class);
            when(rs.getLong(1)).thenReturn(1L);
            when(rs.getBlob(anyInt())).thenReturn(BLOB.get());
            Jdbc.BiRowMapper.to(Doc.class).apply(rs, List.of("id", "content"));
            return READ_FAILURE;
        }
    }

    private final Error vmError = new OutOfMemoryError("free");
    private Blob blob;
    private FailingDao dao;

    @BeforeEach
    void setUp() throws SQLException {
        blob = mock(Blob.class);
        doThrow(vmError).when(blob).free();
        BLOB.set(blob);
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:handle_release_vm_error");
        dao = JdbcUtil.createDao(FailingDao.class, ds);
    }

    @AfterEach
    void tearDown() {
        BLOB.remove();
    }

    private void assertVmErrorIsPrimary(final org.junit.jupiter.api.function.Executable read) throws SQLException {
        assertSame(vmError, assertThrows(Throwable.class, read));
        assertArrayEquals(new Throwable[] { READ_FAILURE }, vmError.getSuppressed());
        verify(blob).free();
    }

    @Test
    void batchGet() throws SQLException {
        assertVmErrorIsPrimary(() -> dao.batchGet(List.of(1L)));
    }

    @Test
    void refresh() throws SQLException {
        assertVmErrorIsPrimary(() -> dao.refresh(new Doc(1)));
    }

    @Test
    void batchRefresh() throws SQLException {
        assertVmErrorIsPrimary(() -> dao.batchRefresh(List.of(new Doc(1))));
    }
}
