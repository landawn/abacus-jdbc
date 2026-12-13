package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.sql.SQLException;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.dao.JoinNullElementAndNullKeyIntegrationTest.JnkAddrUser;
import com.landawn.abacus.jdbc.dao.JoinNullElementAndNullKeyIntegrationTest.JnkAddrUserDao;
import com.landawn.abacus.jdbc.dao.JoinNullElementAndNullKeyIntegrationTest.JnkAddress;
import com.landawn.abacus.jdbc.dao.JoinNullElementAndNullKeyIntegrationTest.JnkOrder;
import com.landawn.abacus.jdbc.dao.JoinNullElementAndNullKeyIntegrationTest.UncheckedJnkAddrUserDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.stream.Stream;
import com.landawn.abacus.util.u.Optional;

/** Source reads are stubbed so a test can observe the same parent even after a join fails. */
class JoinReadValidationTest extends TestBase {

    private static final List<Class<?>> BOTH = List.of(JnkOrder.class, JnkAddress.class);
    private static final Condition CONDITION = Filters.eq("id", 1L);

    @SuppressWarnings("deprecation")
    private static CrudJoinEntityReadOps<JnkAddrUser, Long, ?> dao(final boolean unchecked) {
        final CrudJoinEntityReadOps<JnkAddrUser, Long, ?> dao = unchecked ? mock(UncheckedJnkAddrUserDao.class, CALLS_REAL_METHODS)
                : mock(JnkAddrUserDao.class, CALLS_REAL_METHODS);
        doReturn(unchecked ? UncheckedJnkAddrUserDao.class : JnkAddrUserDao.class).when(dao).targetDaoInterface();
        doReturn(JnkAddrUser.class).when(dao).targetEntityClass();
        doReturn("jnk_addr_user").when(dao).targetTableName();
        return dao;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void validateEveryClassBeforePopulatingOneParent(final boolean unchecked) throws SQLException {
        final var dao = dao(unchecked);
        final JnkAddrUser parent = new JnkAddrUser(1L, null);
        final var reads = DaoUtil.getCrudReadOps(dao);
        doReturn(parent).when(reads).getOrNull(1L, (Collection<String>) null);
        doReturn(Optional.of(parent)).when(reads).findFirst(null, CONDITION);
        doReturn(Optional.of(parent)).when(reads).findOnlyOne(null, CONDITION);

        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.get(1L, null, BOTH)).getMessage().contains("addressId"));
        assertThrows(IllegalArgumentException.class, () -> dao.findFirst(null, BOTH, CONDITION));
        assertThrows(IllegalArgumentException.class, () -> dao.findOnlyOne(null, BOTH, CONDITION));
        assertThrows(IllegalArgumentException.class, () -> dao.getOrNull(1L, null, List.of(JnkOrder.class, String.class)));
        verify(dao, never()).loadJoinEntities(parent, JnkOrder.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void validateMaterializedRowsBeforeLoadingTheFirstBatch(final boolean unchecked) throws SQLException {
        final var dao = dao(unchecked);
        final var reads = DaoUtil.getCrudReadOps(dao);
        final List<Long> ids = List.of(1L, 2L);
        final List<JnkAddrUser> parents = List.of(new JnkAddrUser(1L, 5L), new JnkAddrUser(2L, null));
        doReturn(parents).when(reads).batchGet(ids, null, 1);
        doReturn(parents).when(reads).list((Collection<String>) null, CONDITION);

        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(ids, null, BOTH, 1));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(ids, null, JnkAddress.class, 1));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(ids, null, true, 1));
        assertThrows(IllegalArgumentException.class, () -> dao.list(null, BOTH, CONDITION));
        verify(dao, never()).loadJoinEntities(ArgumentMatchers.<Collection<JnkAddrUser>> any(), ArgumentMatchers.<Class<?>> any());
        verify(dao, never()).loadAllJoinEntities(ArgumentMatchers.<Collection<JnkAddrUser>> any());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void validateTheCurrentStreamBatchBeforeTheFirstClass(final boolean unchecked) throws SQLException {
        final var dao = dao(unchecked);
        final JnkAddrUser parent = new JnkAddrUser(1L, null);
        doReturn(Stream.of(parent)).when(DaoUtil.getReadOps(dao)).stream((Collection<String>) null, CONDITION);

        try (Stream<JnkAddrUser> stream = dao.stream(null, BOTH, CONDITION)) {
            assertThrows(IllegalArgumentException.class, stream::toList);
        }
        verify(dao, never()).loadJoinEntities(List.of(parent), JnkOrder.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    @SuppressWarnings("unchecked")
    void duplicateNamesFromAnIdentitySetAreLoadedAndDeletedOnce(final boolean unchecked) throws SQLException {
        final var dao = dao(unchecked);
        final JnkAddrUser parent = new JnkAddrUser(1L, 5L);
        final Set<String> names = Collections.newSetFromMap(new IdentityHashMap<>());
        names.add("orders");
        names.add(new String("orders"));
        assertEquals(2, names.size());

        dao.loadJoinEntities(parent, names);
        verify(dao, times(1)).loadJoinEntities(parent, "orders");

        final JoinEntityDeleteOps<JnkAddrUser, ?> deletes = (JoinEntityDeleteOps<JnkAddrUser, ?>) dao;
        doReturn(2).when(deletes).deleteJoinEntities(parent, "orders");
        assertEquals(2, deletes.deleteJoinEntities(parent, names));
        verify(deletes, times(1)).deleteJoinEntities(parent, "orders");
    }
}
