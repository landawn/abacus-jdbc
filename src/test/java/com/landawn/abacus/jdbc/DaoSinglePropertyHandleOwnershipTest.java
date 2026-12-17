package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.jdbc.dao.UncheckedReadOnlyDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.type.AbstractType;

class DaoSinglePropertyHandleOwnershipTest extends DaoImplAnnotatedQueryTestSupport {
    private static final Condition ALL = Filters.gt("id", 0);

    public record Row(@Id long id, Blob payload, Clob body, Array items, @Type(clazz = BorrowedBlobType.class) Blob borrowed) {
    }

    public interface Checked extends ReadOnlyDao<Row, Checked> {
    }

    public interface Unchecked extends UncheckedReadOnlyDao<Row, Unchecked> {
    }

    @Test
    void laterRowFailureReleasesTheUndeliveredBlob() throws SQLException {
        final Checked dao = create(Checked.class);
        final Blob blob = mock(Blob.class);
        final SQLException failure = new SQLException("second row");
        when(rows.next()).thenReturn(true).thenThrow(failure);
        when(rows.getBlob(1)).thenReturn(blob);

        assertSame(failure, assertThrows(SQLException.class, () -> dao.list("payload", ALL)));
        verify(blob).free();
    }

    @Test
    void uncheckedListReleasesTheClobWhenClosingFails() throws SQLException {
        final Unchecked dao = create(Unchecked.class);
        final Clob clob = mock(Clob.class);
        final SQLException failure = new SQLException("close");
        when(rows.next()).thenReturn(true, false);
        when(rows.getClob(1)).thenReturn(clob);
        doThrow(failure).when(rows).close();

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.list("body", ALL)).getCause());
        verify(clob).free();
    }

    @Test
    void deferredStreamCloseFailureReleasesThePendingArray() throws SQLException {
        final Checked dao = create(Checked.class);
        final Array array = mock(Array.class);
        // A normal cursor close exception is logged. A driver linkage error prevents delivery.
        final LinkageError failure = new LinkageError("close");
        when(rows.next()).thenReturn(true, false);
        doThrow(failure).when(rows).close();

        try (var stream = dao.<Array> stream("items", ALL)) {
            when(rows.getArray(1)).thenAnswer(invocation -> {
                stream.close();
                return array;
            });
            assertSame(failure, assertThrows(LinkageError.class, stream::toList));
        }
        verify(array).free();
    }

    @Test
    void successfulListHandsTheArrayToTheCaller() throws SQLException {
        final Checked dao = create(Checked.class);
        final Array array = mock(Array.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getArray(1)).thenReturn(array);

        assertSame(array, dao.<Array> list("items", ALL).get(0));
        verify(array, never()).free();
    }

    @Test
    void streamLeavesDeliveredHandlesWithTheCaller() throws SQLException {
        final Checked dao = create(Checked.class);
        final Blob blob = mock(Blob.class);
        when(rows.next()).thenReturn(true).thenThrow(new SQLException("second row"));
        when(rows.getBlob(1)).thenReturn(blob);

        try (var stream = dao.<Blob> stream("payload", ALL)) {
            final var delivered = new ArrayList<Blob>();
            assertThrows(UncheckedSQLException.class, () -> stream.forEach(delivered::add));
            assertSame(blob, delivered.get(0));
        }
        verify(blob, never()).free();
    }

    @Test
    void customPropertyHandlerRetainsItsBorrowedBlobOnFailure() throws SQLException {
        final Checked dao = create(Checked.class);
        final Blob blob = mock(Blob.class);
        final SQLException failure = new SQLException("second row");
        when(rows.next()).thenReturn(true).thenThrow(failure);
        when(rows.getBlob("borrowed")).thenReturn(blob);

        assertSame(failure, assertThrows(SQLException.class, () -> dao.list("borrowed", ALL)));
        verify(rows).getBlob("borrowed");
        verify(blob, never()).free();
    }

    public static final class BorrowedBlobType extends AbstractType<Blob> {
        public BorrowedBlobType() {
            super("DaoSinglePropertyBorrowedBlob");
        }

        @Override
        public Class<Blob> javaType() {
            return Blob.class;
        }

        @Override
        public Blob get(final ResultSet rs, final int columnIndex) throws SQLException {
            return rs.getBlob("borrowed");
        }

        @Override
        public String stringOf(final Blob value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Blob valueOf(final String value) {
            throw new UnsupportedOperationException();
        }
    }
}
