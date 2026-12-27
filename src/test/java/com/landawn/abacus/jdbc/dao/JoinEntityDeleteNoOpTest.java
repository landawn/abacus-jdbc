package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("2025")
@SuppressWarnings("deprecation")
class JoinEntityDeleteNoOpTest {
    static class Owner {
    }

    interface Checked extends Dao<Owner, Checked>, JoinEntityHelper<Owner, Checked> {
    }

    interface Unchecked extends UncheckedDao<Owner, Unchecked>, UncheckedJoinEntityHelper<Owner, Unchecked> {
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void emptyParallelDeletesSkipExecutorLookupAndStillValidateArguments(final boolean unchecked) throws SQLException {
        final JoinEntityHelper<Owner, ?> dao = unchecked ? mock(Unchecked.class, CALLS_REAL_METHODS) : mock(Checked.class, CALLS_REAL_METHODS);
        doThrow(new RejectedExecutionException()).when(dao).executor();
        final Owner owner = new Owner();
        final List<Owner> owners = List.of(owner);
        final List<Owner> empty = List.of();

        assertEquals(0, dao.deleteJoinEntities(owner, null, true));
        assertEquals(0, dao.deleteJoinEntities(owner, List.of(), true));
        assertEquals(0, dao.deleteJoinEntities(owners, null, true));
        assertEquals(0, dao.deleteJoinEntities(owners, List.of(), true));
        assertEquals(0, dao.deleteAllJoinEntities((Collection<Owner>) null, true));
        assertEquals(0, dao.deleteAllJoinEntities(empty, true));

        assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities((Owner) null, List.of(), true));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(Arrays.asList(owner, null), List.of(), true));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(empty, List.of(""), true));
        verify(dao, never()).executor();

        assertThrows(RejectedExecutionException.class, () -> dao.deleteAllJoinEntities(owners, true));
    }
}
