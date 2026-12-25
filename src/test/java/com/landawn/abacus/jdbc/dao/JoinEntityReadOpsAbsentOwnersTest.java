package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.Executor;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.util.N;

/** Which owners and properties a conditional load of a collection passes on to the actual join load. */
@SuppressWarnings("deprecation")
class JoinEntityReadOpsAbsentOwnersTest extends TestBase {

    interface CheckedDao extends Dao<Owner, CheckedDao>, JoinEntityHelper<Owner, CheckedDao> {
    }

    interface UncheckedOwnerDao extends UncheckedDao<Owner, UncheckedOwnerDao>, UncheckedJoinEntityHelper<Owner, UncheckedOwnerDao> {
    }

    public static final class Owner {
        private Long id;
        @JoinedBy("id=ownerId")
        private List<Item> items;
        @JoinedBy("id=ownerId")
        private List<Note> notes;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<Item> getItems() {
            return items;
        }

        public void setItems(final List<Item> items) {
            this.items = items;
        }

        public List<Note> getNotes() {
            return notes;
        }

        public void setNotes(final List<Note> notes) {
            this.notes = notes;
        }
    }

    public static final class Item {
        private Long ownerId;

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }
    }

    public static final class Note {
        private Long ownerId;

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }
    }

    private record Load(List<Owner> owners, String name) {
    }

    private final List<Load> loads = new ArrayList<>();

    private JoinEntityHelper<Owner, ?> dao(final boolean unchecked) throws Exception {
        final JoinEntityHelper<Owner, ?> dao = unchecked ? mock(UncheckedOwnerDao.class, CALLS_REAL_METHODS) : mock(CheckedDao.class, CALLS_REAL_METHODS);
        doReturn(Owner.class).when(dao).targetEntityClass();
        doReturn(unchecked ? UncheckedOwnerDao.class : CheckedDao.class).when(dao).targetDaoInterface();
        doReturn("owner").when(dao).targetTableName();
        doAnswer(invocation -> {
            loads.add(new Load(List.copyOf(invocation.<Collection<Owner>> getArgument(0)), invocation.getArgument(1)));
            return null;
        }).when(dao).loadJoinEntities(any(Collection.class), any(String.class), eq(null));
        return dao;
    }

    /** One owner per character: 'L' has its items loaded, '-' has not. */
    private static List<Owner> owners(final String pattern) {
        final List<Owner> owners = new ArrayList<>();
        for (int i = 0; i < pattern.length(); i++) {
            final Owner owner = new Owner();
            owner.setId(i + 1L);
            owner.setItems(pattern.charAt(i) == 'L' ? List.of() : null);
            owner.setNotes(List.of());
            owners.add(owner);
        }
        return owners;
    }

    @ParameterizedTest
    @CsvSource({ "-, 1", "---, 1 2 3", "--L, 1 2", "L--, 2 3", "-L-L-, 1 3 5", "LL-, 3", "-LL, 1", "L, ''", "LLL, ''" })
    void loadsOnlyTheOwnersWithoutTheAssociationInEncounterOrder(final String pattern, final String expectedIds) throws Exception {
        for (final boolean unchecked : new boolean[] { false, true }) {
            loads.clear();
            final List<Owner> owners = owners(pattern);

            dao(unchecked).loadJoinEntitiesIfAbsent(unchecked ? new LinkedHashSet<>(owners) : owners, "items");

            final String loaded = loads.isEmpty() ? "" : String.join(" ", N.map(loads.getFirst().owners(), it -> String.valueOf(it.getId())));
            assertEquals(expectedIds, loaded);
            assertEquals(expectedIds.isEmpty() ? 0 : 1, loads.size());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aCollectionThatIsNotAListLoadsOnlyTheMissingPropertiesOfEachOwner(final boolean unchecked) throws Exception {
        final JoinEntityHelper<Owner, ?> dao = dao(unchecked);
        final List<Owner> owners = owners("L-L-");
        owners.get(0).setNotes(null);

        for (final Executor executor : new Executor[] { null, Runnable::run }) {
            loads.clear();
            if (executor == null) {
                dao.loadJoinEntitiesIfAbsent(new LinkedHashSet<>(owners), List.of("items", "notes", "items"));
            } else {
                dao.loadJoinEntitiesIfAbsent(new LinkedHashSet<>(owners), List.of("items", "notes", "items"), executor);
            }

            assertEquals(List.of("items", "notes"), N.map(loads, Load::name));
            assertEquals(List.of(owners.get(1), owners.get(3)), loads.get(0).owners());
            assertSame(owners.get(0), loads.get(1).owners().getFirst());
        }

        // A loaded property needs no valid key; a missing one does, on any owner, before anything is loaded.
        loads.clear();
        owners.get(2).setId(null);
        dao.loadJoinEntitiesIfAbsent(new LinkedHashSet<>(owners), List.of("items", "notes"));
        assertEquals(2, loads.size());

        loads.clear();
        owners.get(3).setId(null);
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(new LinkedHashSet<>(owners), List.of("notes", "items")));
        assertEquals(List.of(), loads);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void missingPropertiesUseTheOwnerClassWhenTheDaoOmitsItsEntityType(final boolean unchecked) throws Exception {
        final JoinEntityHelper<Owner, ?> dao = dao(unchecked);
        doReturn(null).when(dao).targetEntityClass();
        final Owner owner = owners("-").getFirst();

        dao.loadJoinEntitiesIfAbsent(owner, List.of("items", "notes"));
        verify(dao).loadJoinEntities(owner, "items", null);

        dao.loadJoinEntitiesIfAbsent(List.of(owner), List.of("items", "notes"), Runnable::run);
        assertEquals(List.of(new Load(List.of(owner), "items")), loads);

        owner.setId(null);
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(owner, List.of("items")));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(owner), List.of("items")));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void joinDiscoveryUsesTheOwnerClassWhenTheDaoOmitsItsEntityType(final boolean unchecked) throws Exception {
        final JoinEntityHelper<Owner, ?> dao = dao(unchecked);
        doReturn(null).when(dao).targetEntityClass();
        final List<Owner> owners = owners("-L");
        final Owner owner = owners.getFirst();

        dao.loadJoinEntitiesIfAbsent(owner, Item.class);
        dao.loadAllJoinEntitiesIfAbsent(owner);
        dao.loadAllJoinEntitiesIfAbsent(owner, Runnable::run);
        verify(dao, times(3)).loadJoinEntities(owner, "items", null);

        dao.loadJoinEntitiesIfAbsent(owners, Item.class);
        dao.loadAllJoinEntitiesIfAbsent(owners);
        dao.loadAllJoinEntitiesIfAbsent(owners, Runnable::run);
        final Load expected = new Load(List.of(owner), "items");
        assertEquals(List.of(expected, expected, expected), loads);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void noPropertyNamesStillRejectsANullOwner(final boolean unchecked) throws Exception {
        final JoinEntityHelper<Owner, ?> dao = dao(unchecked);
        final List<Owner> withNull = Arrays.asList(new Owner(), null);
        final Executor executor = Runnable::run;

        for (final Collection<String> none : Arrays.<Collection<String>> asList(null, List.of())) {
            assertThrows(IllegalArgumentException.class, () -> JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(dao, withNull, none));
            assertEquals(List.of(), JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(dao, List.of(new Owner()), none));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(withNull, none));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(withNull, none, executor));
            dao.loadJoinEntitiesIfAbsent(List.of(new Owner()), none);
            dao.loadJoinEntitiesIfAbsent((Collection<Owner>) null, none, executor);
        }

        assertEquals(List.of(), loads);
    }
}
