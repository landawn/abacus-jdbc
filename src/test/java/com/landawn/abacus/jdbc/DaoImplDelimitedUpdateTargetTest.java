package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;

/**
 * A raw assignment whose left-hand side is a delimited identifier ({@code "Code" = 1}) is compared verbatim with the other
 * write targets: it was skipped, so the same column could be assigned twice in one UPDATE. An {@code '='} inside the delimited
 * name ({@code "a=b" = 'x'}) is part of the name, not the assignment.
 */
class DaoImplDelimitedUpdateTargetTest extends DaoImplAnnotatedQueryTestSupport {

    @Test
    void aRepeatedDelimitedRawTargetIsRejected() throws SQLException {
        final CodeItemDao dao = create(CodeItemDao.class);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> dao.update(new CodeItem(1L, "a", "b"), List.of("\"Code\" = 'x'", "\"Code\" = 'y'")));
        assertTrue(failure.getMessage().contains("Duplicate write target"), failure.getMessage());
        verify(connection, never()).prepareStatement(anyString());
    }

    @Test
    void aDelimitedRawTargetMatchingADelimitedMappedColumnIsRejected() throws SQLException {
        final CodeItemDao dao = create(CodeItemDao.class);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> dao.update(new CodeItem(1L, "a", "b"), List.of("code", "\"Code\" = 'x'")));
        assertTrue(failure.getMessage().contains("Duplicate write target"), failure.getMessage());
        verify(connection, never()).prepareStatement(anyString());
    }

    @Test
    void delimitedTargetsThatDifferInCaseOrFromAnUnquotedColumnAreAccepted() throws SQLException {
        final CodeItemDao dao = create(CodeItemDao.class);
        when(statement.executeUpdate()).thenReturn(1);

        // "name" maps to the unquoted column name: "Name" is a different (case-sensitive) identifier on most databases.
        dao.update(new CodeItem(1L, "a", "b"), List.of("\"Code\" = 'x'", "\"code\" = 'y'", "name", "\"Name\" = 'z'"));
        verify(connection).prepareStatement(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = { "\"a=b\"", "`a=b`", "[a=b]", "\"a\"\"=b\"", "[a]]=b]", "`a``=b`" })
    void aRepeatedDelimitedTargetContainingAnEqualsSignIsRejected(final String column) throws SQLException {
        final CodeItemDao dao = create(CodeItemDao.class);
        final UncheckedCodeItemDao unchecked = create(UncheckedCodeItemDao.class);
        final List<String> targets = List.of(column + " = 'x'", column + "= 'y'");
        final CodeItem item = new CodeItem(1L, "a", "b");

        for (final org.junit.jupiter.api.function.Executable call : List.<org.junit.jupiter.api.function.Executable> of(() -> dao.update(item, targets),
                () -> dao.batchUpdate(List.of(item, new CodeItem(2L, "c", "d")), targets), () -> unchecked.update(item, targets),
                () -> unchecked.batchUpdate(List.of(item), targets, 1))) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, call);
            assertTrue(failure.getMessage().contains("Duplicate write target '" + column + "'"), failure.getMessage());
        }
        verify(connection, never()).prepareStatement(anyString());
    }

    @Test
    void delimitedTargetsThatDifferOnlyAfterAnEqualsSignAreAccepted() throws SQLException {
        final CodeItemDao dao = create(CodeItemDao.class);
        when(statement.executeUpdate()).thenReturn(1);

        dao.update(new CodeItem(1L, "a", "b"), List.of("\"a=b\" = 'x'", "\"a=c\" = 'y'", "[a=b] = 'z'"));
        verify(connection).prepareStatement(anyString());
    }

    public interface CodeItemDao extends CrudDao<CodeItem, Long, CodeItemDao> {
    }

    public interface UncheckedCodeItemDao extends UncheckedCrudDao<CodeItem, Long, UncheckedCodeItemDao> {
    }

    @Table("code_item")
    public static class CodeItem {
        @Id
        private Long id;
        @Column("\"Code\"")
        private String code;
        private String name;

        public CodeItem() {
        }

        CodeItem(final Long id, final String code, final String name) {
            this.id = id;
            this.code = code;
            this.name = name;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }
}
