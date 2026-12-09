package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.sql.SQLException;
import java.util.Collection;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.u.Optional;

/**
 * Pins the documented {@code IllegalArgumentException} of the {@code findFirst}/{@code findOnlyOne}/{@code list} and
 * {@code get}/{@code getOrNull} overloads taking source property names: invalid join metadata needed to augment an
 * explicit (non-empty) source selection is rejected before the query runs, so also when no entity matches; without an
 * explicit selection (or without join entities to load) no join metadata is read before the query.
 */
public class JoinEntityReadOpsInvalidJoinMetadataTest extends TestBase {

    interface CheckedDao extends CrudDao<TestEntity, Long, CheckedDao>, CrudJoinEntityHelper<TestEntity, Long, CheckedDao> {
    }

    interface UncheckedDao extends UncheckedCrudDao<TestEntity, Long, UncheckedDao>, UncheckedCrudJoinEntityHelper<TestEntity, Long, UncheckedDao> {
    }

    static final class TestEntity {
    }

    private static final List<String> SELECTION = List.of("name");

    private static MockedStatic<JoinInfo> invalidJoinMetadata(final IllegalArgumentException invalid) {
        final MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class);
        joinInfo.when(
                () -> JoinInfo.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenThrow(invalid);
        joinInfo.when(() -> JoinInfo.getEntityJoinInfo(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenThrow(invalid);
        return joinInfo;
    }

    private static void assertRejected(final IllegalArgumentException invalid, final Executable call) {
        assertSame(invalid, assertThrows(IllegalArgumentException.class, call));
    }

    @Test
    public void testExplicitSelection_InvalidJoinMetadataRejectedBeforeQuery_Checked() throws SQLException {
        final CheckedDao dao = Mockito.mock(CheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final IllegalArgumentException invalid = new IllegalArgumentException("invalid join metadata");
        final List<Class<?>> classes = List.of(String.class);

        try (MockedStatic<JoinInfo> joinInfo = invalidJoinMetadata(invalid)) {
            assertRejected(invalid, () -> dao.findFirst(SELECTION, String.class, cond));
            assertRejected(invalid, () -> dao.findFirst(SELECTION, classes, cond));
            assertRejected(invalid, () -> dao.findFirst(SELECTION, true, cond));
            assertRejected(invalid, () -> dao.findOnlyOne(SELECTION, String.class, cond));
            assertRejected(invalid, () -> dao.findOnlyOne(SELECTION, classes, cond));
            assertRejected(invalid, () -> dao.findOnlyOne(SELECTION, true, cond));
            assertRejected(invalid, () -> dao.list(SELECTION, String.class, cond));
            assertRejected(invalid, () -> dao.list(SELECTION, classes, cond));
            assertRejected(invalid, () -> dao.list(SELECTION, true, cond));
            assertRejected(invalid, () -> dao.get(1L, SELECTION, String.class));
            assertRejected(invalid, () -> dao.get(1L, SELECTION, classes));
            assertRejected(invalid, () -> dao.get(1L, SELECTION, true));
            assertRejected(invalid, () -> dao.getOrNull(1L, SELECTION, String.class));
            assertRejected(invalid, () -> dao.getOrNull(1L, SELECTION, classes));
            assertRejected(invalid, () -> dao.getOrNull(1L, SELECTION, true));
        }

        verify(dao, never()).findFirst(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, never()).findOnlyOne(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, never()).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, never()).getOrNull(ArgumentMatchers.any(), ArgumentMatchers.<Collection<String>> any());
    }

    @Test
    public void testNoExplicitSelectionOrNoJoins_NoJoinMetadataReadBeforeQuery_Checked() throws SQLException {
        final CheckedDao dao = Mockito.mock(CheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final IllegalArgumentException invalid = new IllegalArgumentException("invalid join metadata");

        doReturn(Optional.empty()).when(dao).findFirst(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        doReturn(Optional.empty()).when(dao).findOnlyOne(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        doReturn(List.of()).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        doReturn(null).when(dao).getOrNull(ArgumentMatchers.any(), ArgumentMatchers.<Collection<String>> any());

        try (MockedStatic<JoinInfo> joinInfo = invalidJoinMetadata(invalid)) {
            for (final List<String> selection : java.util.Arrays.<List<String>> asList(null, List.of())) {
                assertFalse(dao.findFirst(selection, String.class, cond).isPresent());
                assertFalse(dao.findOnlyOne(selection, List.of(String.class), cond).isPresent());
                assertEquals(List.of(), dao.list(selection, true, cond));
                assertNull(dao.getOrNull(1L, selection, String.class));
                assertFalse(dao.get(1L, selection, true).isPresent());
            }

            // An explicit selection needs no join metadata when no join entities are loaded.
            assertFalse(dao.findFirst(SELECTION, false, cond).isPresent());
            assertFalse(dao.findOnlyOne(SELECTION, List.<Class<?>> of(), cond).isPresent());
            assertEquals(List.of(), dao.list(SELECTION, false, cond));
            assertNull(dao.getOrNull(1L, SELECTION, List.<Class<?>> of()));
            assertFalse(dao.get(1L, SELECTION, false).isPresent());
        }

        verify(dao, times(3)).findFirst(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, times(3)).findOnlyOne(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, times(3)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, times(6)).getOrNull(ArgumentMatchers.any(), ArgumentMatchers.<Collection<String>> any());
    }

    @Test
    public void testExplicitSelection_InvalidJoinMetadataRejectedBeforeQuery_Unchecked() {
        final UncheckedDao dao = Mockito.mock(UncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final IllegalArgumentException invalid = new IllegalArgumentException("invalid join metadata");
        final List<Class<?>> classes = List.of(String.class);

        try (MockedStatic<JoinInfo> joinInfo = invalidJoinMetadata(invalid)) {
            assertRejected(invalid, () -> dao.findFirst(SELECTION, String.class, cond));
            assertRejected(invalid, () -> dao.findFirst(SELECTION, classes, cond));
            assertRejected(invalid, () -> dao.findFirst(SELECTION, true, cond));
            assertRejected(invalid, () -> dao.findOnlyOne(SELECTION, String.class, cond));
            assertRejected(invalid, () -> dao.findOnlyOne(SELECTION, classes, cond));
            assertRejected(invalid, () -> dao.findOnlyOne(SELECTION, true, cond));
            assertRejected(invalid, () -> dao.list(SELECTION, String.class, cond));
            assertRejected(invalid, () -> dao.list(SELECTION, classes, cond));
            assertRejected(invalid, () -> dao.list(SELECTION, true, cond));
            assertRejected(invalid, () -> dao.get(1L, SELECTION, String.class));
            assertRejected(invalid, () -> dao.get(1L, SELECTION, classes));
            assertRejected(invalid, () -> dao.get(1L, SELECTION, true));
            assertRejected(invalid, () -> dao.getOrNull(1L, SELECTION, String.class));
            assertRejected(invalid, () -> dao.getOrNull(1L, SELECTION, classes));
            assertRejected(invalid, () -> dao.getOrNull(1L, SELECTION, true));
        }

        verify(dao, never()).findFirst(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, never()).findOnlyOne(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, never()).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, never()).getOrNull(ArgumentMatchers.any(), ArgumentMatchers.<Collection<String>> any());
    }

    @Test
    public void testNoExplicitSelectionOrNoJoins_NoJoinMetadataReadBeforeQuery_Unchecked() {
        final UncheckedDao dao = Mockito.mock(UncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final IllegalArgumentException invalid = new IllegalArgumentException("invalid join metadata");

        doReturn(Optional.empty()).when(dao).findFirst(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        doReturn(Optional.empty()).when(dao).findOnlyOne(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        doReturn(List.of()).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        doReturn(null).when(dao).getOrNull(ArgumentMatchers.any(), ArgumentMatchers.<Collection<String>> any());

        try (MockedStatic<JoinInfo> joinInfo = invalidJoinMetadata(invalid)) {
            for (final List<String> selection : java.util.Arrays.<List<String>> asList(null, List.of())) {
                assertFalse(dao.findFirst(selection, String.class, cond).isPresent());
                assertFalse(dao.findOnlyOne(selection, List.of(String.class), cond).isPresent());
                assertEquals(List.of(), dao.list(selection, true, cond));
                assertNull(dao.getOrNull(1L, selection, String.class));
                assertFalse(dao.get(1L, selection, true).isPresent());
            }

            assertFalse(dao.findFirst(SELECTION, false, cond).isPresent());
            assertFalse(dao.findOnlyOne(SELECTION, List.<Class<?>> of(), cond).isPresent());
            assertEquals(List.of(), dao.list(SELECTION, false, cond));
            assertNull(dao.getOrNull(1L, SELECTION, List.<Class<?>> of()));
            assertFalse(dao.get(1L, SELECTION, false).isPresent());
        }

        verify(dao, times(3)).findFirst(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, times(3)).findOnlyOne(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, times(3)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(dao, times(6)).getOrNull(ArgumentMatchers.any(), ArgumentMatchers.<Collection<String>> any());
    }
}
