package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doReturn;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Executor;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;

/**
 * The {@code loadJoinEntitiesIfAbsent} name checks resolve the names against the DAO's entity class, or, for a DAO that
 * reports none (a DAO double), against the entities' class. With no entities there is no class to fall back to: the names
 * are then only checked to be non-empty, by the checked and the unchecked helpers alike.
 */
class JoinEntityNullTargetEntityClassTest extends TestBase {

    interface CheckedJoinDao extends Dao<Row, CheckedJoinDao>, JoinEntityHelper<Row, CheckedJoinDao> {
    }

    interface UncheckedJoinDao extends UncheckedDao<Row, UncheckedJoinDao>, UncheckedJoinEntityHelper<Row, UncheckedJoinDao> {
    }

    public static final class Row {
        private Long id;
        private Object children;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Object getChildren() {
            return children;
        }

        public void setChildren(final Object children) {
            this.children = children;
        }
    }

    private static JoinEntityHelper<Row, ?> dao(final boolean unchecked, final Class<Row> targetEntityClass) {
        final JoinEntityHelper<Row, ?> dao = unchecked ? Mockito.mock(UncheckedJoinDao.class, Mockito.CALLS_REAL_METHODS)
                : Mockito.mock(CheckedJoinDao.class, Mockito.CALLS_REAL_METHODS);
        doReturn(targetEntityClass).when(dao).targetEntityClass();
        return dao;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void noEntitiesAndNoTargetEntityClassChecksOnlyThatNamesAreNotEmpty(final boolean unchecked) throws Exception {
        final JoinEntityHelper<Row, ?> dao = dao(unchecked, null);
        final Executor executor = Runnable::run;

        // Nothing to resolve the names against: any non-empty name passes, as there is nothing to load.
        dao.loadJoinEntitiesIfAbsent(List.of(), List.of("children", "unknown"));
        dao.loadJoinEntitiesIfAbsent((Collection<Row>) null, List.of("unknown"));
        dao.loadJoinEntitiesIfAbsent(List.of(), List.of("unknown"), executor);
        dao.loadJoinEntitiesIfAbsent(List.of(), "unknown");
        dao.loadJoinEntitiesIfAbsent((Collection<Row>) null, "unknown", List.of("id"));

        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(), Arrays.asList("children", null)));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(), List.of("")));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(), List.of(""), executor));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(), ""));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent((Collection<Row>) null, (String) null));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void entitiesWithoutTargetEntityClassResolveNamesAgainstTheEntityClass(final boolean unchecked) throws Exception {
        final JoinEntityHelper<Row, ?> dao = dao(unchecked, null);
        final Row loaded = new Row();
        loaded.setChildren(List.of());

        // The property is set on every entity: nothing to load, the name is valid for the entities' class.
        dao.loadJoinEntitiesIfAbsent(List.of(loaded), List.of("children"));
        dao.loadJoinEntitiesIfAbsent(List.of(loaded), "children");

        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(loaded), List.of("unknown")));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(loaded), "unknown"));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void noEntitiesWithTargetEntityClassRejectsUnknownNames(final boolean unchecked) throws Exception {
        final JoinEntityHelper<Row, ?> dao = dao(unchecked, Row.class);

        dao.loadJoinEntitiesIfAbsent(List.of(), List.of("children"));
        dao.loadJoinEntitiesIfAbsent(List.of(), "children");

        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(), List.of("unknown")));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(), "unknown"));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(), List.of("unknown"), Runnable::run));
    }
}
