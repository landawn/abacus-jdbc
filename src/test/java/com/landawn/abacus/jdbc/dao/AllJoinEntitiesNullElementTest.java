package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doReturn;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Executor;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;

/**
 * The {@code loadAllJoinEntities}/{@code loadAllJoinEntitiesIfAbsent}/{@code deleteAllJoinEntities} collection overloads
 * reject a {@code null} element also for an entity class without a {@code @JoinedBy} property, which has no join whose
 * load or delete would reject it.
 */
public class AllJoinEntitiesNullElementTest extends TestBase {

    interface PlainJoinDao extends Dao<PlainEntity, PlainJoinDao>, JoinEntityHelper<PlainEntity, PlainJoinDao> {
    }

    interface PlainUncheckedJoinDao extends UncheckedDao<PlainEntity, PlainUncheckedJoinDao>, UncheckedJoinEntityHelper<PlainEntity, PlainUncheckedJoinDao> {
    }

    // No @JoinedBy property.
    public static final class PlainEntity {
        private long id;
        private String name;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    private static final Executor DIRECT = Runnable::run;

    private static PlainJoinDao checkedDao() {
        final PlainJoinDao dao = Mockito.mock(PlainJoinDao.class, Mockito.CALLS_REAL_METHODS);
        doReturn(PlainJoinDao.class).when(dao).targetDaoInterface();
        doReturn(PlainEntity.class).when(dao).targetEntityClass();
        doReturn("plain_entity").when(dao).targetTableName();
        doReturn(DIRECT).when(dao).executor();
        return dao;
    }

    private static PlainUncheckedJoinDao uncheckedDao() {
        final PlainUncheckedJoinDao dao = Mockito.mock(PlainUncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        doReturn(PlainUncheckedJoinDao.class).when(dao).targetDaoInterface();
        doReturn(PlainEntity.class).when(dao).targetEntityClass();
        doReturn("plain_entity").when(dao).targetTableName();
        doReturn(DIRECT).when(dao).executor();
        return dao;
    }

    private static List<PlainEntity> withNullElement() {
        return Arrays.asList(new PlainEntity(), null);
    }

    private static List<PlainEntity> withNullFirstElement() {
        return Arrays.asList(null, new PlainEntity());
    }

    @Test
    public void testChecked_LoadAllJoinEntities_NullElement() {
        final PlainJoinDao dao = checkedDao();

        for (final Collection<PlainEntity> entities : List.of(withNullElement(), withNullFirstElement())) {
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities, false));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities, true));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities, DIRECT));
        }
    }

    @Test
    public void testChecked_LoadAllJoinEntitiesIfAbsent_NullElement() {
        final PlainJoinDao dao = checkedDao();

        for (final Collection<PlainEntity> entities : List.of(withNullElement(), withNullFirstElement())) {
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities, false));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities, true));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities, DIRECT));
        }
    }

    @Test
    public void testChecked_DeleteAllJoinEntities_NullElement() {
        final PlainJoinDao dao = checkedDao();

        for (final Collection<PlainEntity> entities : List.of(withNullElement(), withNullFirstElement())) {
            assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities));
            assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities, false));
            assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities, true));
            assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities, DIRECT));
        }
    }

    @Test
    public void testChecked_ValidOrNoEntities_NoJoinProperty() throws Exception {
        final PlainJoinDao dao = checkedDao();
        final List<PlainEntity> entities = List.of(new PlainEntity(), new PlainEntity());

        // Nothing to load or delete: no statement runs (the mock has no data source).
        dao.loadAllJoinEntities(entities);
        dao.loadAllJoinEntities(entities, true);
        dao.loadAllJoinEntities(entities, DIRECT);
        dao.loadAllJoinEntitiesIfAbsent(entities);
        dao.loadAllJoinEntitiesIfAbsent(entities, true);
        dao.loadAllJoinEntitiesIfAbsent(entities, DIRECT);
        assertEquals(0, dao.deleteAllJoinEntities(entities));
        assertEquals(0, dao.deleteAllJoinEntities(entities, true));
        assertEquals(0, dao.deleteAllJoinEntities(entities, DIRECT));

        for (final Collection<PlainEntity> none : Arrays.<Collection<PlainEntity>> asList(null, new ArrayList<>())) {
            dao.loadAllJoinEntities(none);
            dao.loadAllJoinEntities(none, DIRECT);
            dao.loadAllJoinEntitiesIfAbsent(none);
            dao.loadAllJoinEntitiesIfAbsent(none, DIRECT);
            assertEquals(0, dao.deleteAllJoinEntities(none));
            assertEquals(0, dao.deleteAllJoinEntities(none, DIRECT));
        }
    }

    @Test
    public void testChecked_NullExecutorRejectedFirst() {
        final PlainJoinDao dao = checkedDao();
        final List<PlainEntity> entities = List.of(new PlainEntity());

        assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities, (Executor) null));
        assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities, (Executor) null));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities, (Executor) null));
    }

    @Test
    public void testUnchecked_LoadAllJoinEntities_NullElement() {
        final PlainUncheckedJoinDao dao = uncheckedDao();

        for (final Collection<PlainEntity> entities : List.of(withNullElement(), withNullFirstElement())) {
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities, false));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities, true));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities, DIRECT));
        }
    }

    @Test
    public void testUnchecked_LoadAllJoinEntitiesIfAbsent_NullElement() {
        final PlainUncheckedJoinDao dao = uncheckedDao();

        for (final Collection<PlainEntity> entities : List.of(withNullElement(), withNullFirstElement())) {
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities, false));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities, true));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities, DIRECT));
        }
    }

    @Test
    public void testUnchecked_DeleteAllJoinEntities_NullElement() {
        final PlainUncheckedJoinDao dao = uncheckedDao();

        for (final Collection<PlainEntity> entities : List.of(withNullElement(), withNullFirstElement())) {
            assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities));
            assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities, false));
            assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities, true));
            assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities, DIRECT));
        }
    }

    @Test
    public void testUnchecked_ValidOrNoEntities_NoJoinProperty() {
        final PlainUncheckedJoinDao dao = uncheckedDao();
        final List<PlainEntity> entities = List.of(new PlainEntity(), new PlainEntity());

        assertDoesNotThrow(() -> dao.loadAllJoinEntities(entities));
        assertDoesNotThrow(() -> dao.loadAllJoinEntities(entities, true));
        assertDoesNotThrow(() -> dao.loadAllJoinEntities(entities, DIRECT));
        assertDoesNotThrow(() -> dao.loadAllJoinEntitiesIfAbsent(entities));
        assertDoesNotThrow(() -> dao.loadAllJoinEntitiesIfAbsent(entities, true));
        assertDoesNotThrow(() -> dao.loadAllJoinEntitiesIfAbsent(entities, DIRECT));
        assertEquals(0, dao.deleteAllJoinEntities(entities));
        assertEquals(0, dao.deleteAllJoinEntities(entities, true));
        assertEquals(0, dao.deleteAllJoinEntities(entities, DIRECT));

        for (final Collection<PlainEntity> none : Arrays.<Collection<PlainEntity>> asList(null, new ArrayList<>())) {
            assertDoesNotThrow(() -> dao.loadAllJoinEntities(none));
            assertDoesNotThrow(() -> dao.loadAllJoinEntities(none, DIRECT));
            assertDoesNotThrow(() -> dao.loadAllJoinEntitiesIfAbsent(none));
            assertDoesNotThrow(() -> dao.loadAllJoinEntitiesIfAbsent(none, DIRECT));
            assertEquals(0, dao.deleteAllJoinEntities(none));
            assertEquals(0, dao.deleteAllJoinEntities(none, DIRECT));
        }
    }

    @Test
    public void testUnchecked_NullExecutorRejectedFirst() {
        final PlainUncheckedJoinDao dao = uncheckedDao();
        final List<PlainEntity> entities = List.of(new PlainEntity());

        assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities, (Executor) null));
        assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities, (Executor) null));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities, (Executor) null));
    }
}
