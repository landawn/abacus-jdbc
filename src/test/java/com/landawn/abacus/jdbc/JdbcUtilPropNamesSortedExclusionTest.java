package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;

/**
 * {@code JdbcUtil.get{Insert,Select,Update}PropNames} with a {@link java.util.SortedSet} of excluded names: the set's
 * comparator decides the match (as in {@code QueryUtil}) also for an entity that declares a {@link JoinedBy} property,
 * whose exclusion used to be merged into a plain hash set, so a case-insensitive exclusion stopped matching.
 */
public class JdbcUtilPropNamesSortedExclusionTest extends TestBase {

    private static Set<String> caseInsensitive(final String... names) {
        final TreeSet<String> set = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        set.addAll(List.of(names));
        return set;
    }

    @Test
    public void caseInsensitiveExclusionMatchesOnEntityWithoutJoinedBy() {
        // Control: no @JoinedBy property, the caller's set reaches QueryUtil as it is.
        final Collection<String> names = JdbcUtil.getSelectPropNames(PlainAccount.class, caseInsensitive("EMAIL"));

        assertFalse(names.contains("email"), names.toString());
        assertTrue(names.contains("name"), names.toString());
    }

    @Test
    public void caseInsensitiveExclusionMatchesOnEntityWithJoinedBy() {
        final Set<String> excluded = caseInsensitive("EMAIL");

        final Collection<String> select = JdbcUtil.getSelectPropNames(JoinedAccount.class, excluded);
        final Collection<String> insert = JdbcUtil.getInsertPropNames(JoinedAccount.class, excluded);
        final Collection<String> update = JdbcUtil.getUpdatePropNames(JoinedAccount.class, excluded);

        for (final Collection<String> names : List.of(select, insert, update)) {
            assertFalse(names.contains("email"), names.toString());
            assertFalse(names.contains("orders"), names.toString());
            assertTrue(names.contains("name"), names.toString());
        }

        // The caller's set is not modified.
        assertEquals(1, excluded.size());
    }

    @Test
    public void caseInsensitiveExclusionOfSubEntityPathsOnEntityWithJoinedBy() {
        final Collection<String> names = JdbcUtil.getSelectPropNames(JoinedAccount.class, true, caseInsensitive("ADDRESS"));

        assertTrue(names.stream().noneMatch(name -> name.startsWith("address")), names.toString());
        assertFalse(names.contains("orders"), names.toString());
        assertTrue(names.contains("email"), names.toString());
    }

    // The caller's comparator must not apply to the @JoinedBy names: a case-insensitive set excluding an unrelated property
    // removed the persistent STATUS property because the entity also declares a "status" relationship.
    @Test
    public void caseInsensitiveExclusionDoesNotApplyToJoinedByNames() {
        final Set<String> excluded = caseInsensitive("EMAIL");

        final Collection<String> select = JdbcUtil.getSelectPropNames(CaseClashAccount.class, excluded);
        final Collection<String> nestedSelect = JdbcUtil.getSelectPropNames(CaseClashAccount.class, true, excluded);
        final Collection<String> insert = JdbcUtil.getInsertPropNames(CaseClashAccount.class, excluded);
        final Collection<String> update = JdbcUtil.getUpdatePropNames(CaseClashAccount.class, excluded);

        for (final Collection<String> names : List.of(select, nestedSelect, insert, update)) {
            assertTrue(names.contains("STATUS"), names.toString());
            assertTrue(names.contains("name"), names.toString());
            assertFalse(names.contains("email"), names.toString());
            assertFalse(names.contains("status"), names.toString());
            assertTrue(names.stream().noneMatch(name -> name.startsWith("manager")), names.toString());
        }

        assertEquals(1, excluded.size());
    }

    @Test
    public void caseInsensitiveExclusionStillMatchesPersistentPropertyOfJoinedByEntity() {
        // The caller's own rule still applies to persistent properties: "status" excludes STATUS case-insensitively.
        final Set<String> excluded = caseInsensitive("status");

        for (final Collection<String> names : List.of(JdbcUtil.getSelectPropNames(CaseClashAccount.class, excluded),
                JdbcUtil.getSelectPropNames(CaseClashAccount.class, true, excluded), JdbcUtil.getInsertPropNames(CaseClashAccount.class, excluded),
                JdbcUtil.getUpdatePropNames(CaseClashAccount.class, excluded))) {
            assertFalse(names.contains("STATUS"), names.toString());
            assertFalse(names.contains("status"), names.toString());
            assertTrue(names.contains("email"), names.toString());
        }

        // A sub-entity path is excluded by a case-insensitive spelling of its parent.
        final Collection<String> nested = JdbcUtil.getSelectPropNames(CaseClashAccount.class, true, caseInsensitive("HOME"));
        assertTrue(nested.stream().noneMatch(name -> name.startsWith("home")), nested.toString());
        assertTrue(nested.contains("STATUS"), nested.toString());
    }

    @Test
    public void exactExclusionOnEntityWithCaseClashingJoinedBy() {
        final Set<String> excluded = new HashSet<>(Set.of("email"));

        for (final Collection<String> names : List.of(JdbcUtil.getSelectPropNames(CaseClashAccount.class, excluded),
                JdbcUtil.getSelectPropNames(CaseClashAccount.class, true, excluded), JdbcUtil.getInsertPropNames(CaseClashAccount.class, excluded),
                JdbcUtil.getUpdatePropNames(CaseClashAccount.class, excluded), JdbcUtil.getSelectPropNames(CaseClashAccount.class))) {
            assertTrue(names.contains("STATUS"), names.toString());
            assertFalse(names.contains("status"), names.toString());
            assertTrue(names.stream().noneMatch(name -> name.startsWith("manager")), names.toString());
        }

        final Collection<String> nested = JdbcUtil.getSelectPropNames(CaseClashAccount.class, true, excluded);
        assertTrue(nested.contains("home.street"), nested.toString());
        assertFalse(nested.contains("email"), nested.toString());
    }

    public static class CaseClashAccount {
        @Id
        public long id;
        public String name;
        public String email;
        public String STATUS;
        public SortedExclusionAddress home;

        @JoinedBy("id=SortedExclusionOrder.accountId")
        public List<SortedExclusionOrder> status;

        @JoinedBy("id=SortedExclusionAddress.street")
        public SortedExclusionAddress manager;
    }

    public static class PlainAccount {
        @Id
        private long id;
        private String name;
        private String email;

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

        public String getEmail() {
            return email;
        }

        public void setEmail(final String email) {
            this.email = email;
        }
    }

    public static class JoinedAccount {
        @Id
        private long id;
        private String name;
        private String email;
        private SortedExclusionAddress address;

        @JoinedBy("id=SortedExclusionOrder.accountId")
        private List<SortedExclusionOrder> orders;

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

        public String getEmail() {
            return email;
        }

        public void setEmail(final String email) {
            this.email = email;
        }

        public SortedExclusionAddress getAddress() {
            return address;
        }

        public void setAddress(final SortedExclusionAddress address) {
            this.address = address;
        }

        public List<SortedExclusionOrder> getOrders() {
            return orders;
        }

        public void setOrders(final List<SortedExclusionOrder> orders) {
            this.orders = orders;
        }
    }

    public static class SortedExclusionAddress {
        private String street;
        private String city;

        public String getStreet() {
            return street;
        }

        public void setStreet(final String street) {
            this.street = street;
        }

        public String getCity() {
            return city;
        }

        public void setCity(final String city) {
            this.city = city;
        }
    }

    public static class SortedExclusionOrder {
        @Id
        private long id;
        private long accountId;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public long getAccountId() {
            return accountId;
        }

        public void setAccountId(final long accountId) {
            this.accountId = accountId;
        }
    }
}
