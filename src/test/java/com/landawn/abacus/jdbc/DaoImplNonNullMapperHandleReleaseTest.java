package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.u.Optional;

/**
 * {@code queryForSingleNonNull/queryForUniqueNonNull(..., RowMapper)} own the handle a built-in mapper reads until they
 * return it, as {@code findFirst/findOnlyOne(RowMapper)} do: a handle that cannot be delivered is freed.
 */
class DaoImplNonNullMapperHandleReleaseTest extends TestBase {

    private static final long ID = 5L;

    private final ResultSet rows = mock(ResultSet.class);
    private final Blob blob = mock(Blob.class);
    private DocumentDao dao;

    @BeforeEach
    void createDao() throws SQLException {
        final DataSource source = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final PreparedStatement statement = mock(PreparedStatement.class);
        final DatabaseMetaData database = mock(DatabaseMetaData.class);
        when(database.getDatabaseProductName()).thenReturn("H2");
        when(database.getDatabaseProductVersion()).thenReturn("2");
        when(source.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(database);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.getConnection()).thenReturn(connection);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.getBlob(1)).thenReturn(blob);
        dao = JdbcUtil.createDao(DocumentDao.class, source);
    }

    private Optional<Blob> read(final boolean unique, final boolean byId) throws SQLException {
        final Jdbc.RowMapper<Blob> mapper = Jdbc.Columns.ColumnOne.GET_BLOB;

        if (byId) {
            return unique ? dao.queryForUniqueNonNull("content", ID, mapper) : dao.queryForSingleNonNull("content", ID, mapper);
        }

        return unique ? dao.queryForUniqueNonNull("content", Filters.eq("id", ID), mapper) : dao.queryForSingleNonNull("content", Filters.eq("id", ID), mapper);
    }

    @ParameterizedTest(name = "byId = {0}")
    @ValueSource(booleans = { false, true })
    void duplicateRow_freesTheHandleOfTheFirstRow(final boolean byId) throws SQLException {
        when(rows.next()).thenReturn(true, true, false);

        assertThrows(DuplicateResultException.class, () -> read(true, byId));
        verify(blob).free();
    }

    @ParameterizedTest(name = "unique = {0}, byId = {1}")
    @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    void failedClose_freesTheUndeliveredHandle(final boolean unique, final boolean byId) throws SQLException {
        final SQLException failure = new SQLException("close failed");
        when(rows.next()).thenReturn(true, false);
        doThrow(failure).when(rows).close();

        assertSame(failure, assertThrows(SQLException.class, () -> read(unique, byId)));
        verify(blob).free();
    }

    @ParameterizedTest(name = "unique = {0}, byId = {1}")
    @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    void deliveredHandle_belongsToTheCaller(final boolean unique, final boolean byId) throws SQLException {
        when(rows.next()).thenReturn(true, false);

        assertSame(blob, read(unique, byId).orElseThrow());
        verify(blob, never()).free();
    }

    @ParameterizedTest(name = "unique = {0}, byId = {1}")
    @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    void nullMappedValue_isRejected(final boolean unique, final boolean byId) throws SQLException {
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(null);

        assertThrows(NullPointerException.class, () -> read(unique, byId));
        verify(rows).close();
    }

    public interface DocumentDao extends CrudDao<Document, Long, DocumentDao> {
    }

    public static class Document {
        @Id
        private Long id;
        private byte[] content;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public byte[] getContent() {
            return content;
        }

        public void setContent(final byte[] content) {
            this.content = content;
        }
    }
}
