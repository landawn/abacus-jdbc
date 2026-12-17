package com.landawn.abacus.jdbc;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;

/**
 * A direct single-key join renders its default batch SELECT and its batch DELETE once per dialect and only repeats the
 * placeholder per chunk. The result must equal the statement the DSL builds for that chunk size.
 */
public class JoinInfoBatchSqlTemplateTest extends TestBase {

    @Table("tpl_child")
    public static class TplChild {
        private Long ownerId;
        private String label;

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    // A quoted table name containing '?' must not be mistaken for the generated placeholder.
    @Table(name = "\"tpl kids ?\"", alias = "k")
    public static class TplAliasedChild {
        private Long ownerId;

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }
    }

    @Table("tpl_owner")
    public static class TplOwner {
        @Id
        private Long id;
        @JoinedBy("id = ownerId")
        private List<TplChild> children;
        @JoinedBy("id = ownerId")
        private List<TplAliasedChild> aliasedChildren;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<TplChild> getChildren() {
            return children;
        }

        public void setChildren(final List<TplChild> children) {
            this.children = children;
        }

        public List<TplAliasedChild> getAliasedChildren() {
            return aliasedChildren;
        }

        public void setAliasedChildren(final List<TplAliasedChild> aliasedChildren) {
            this.aliasedChildren = aliasedChildren;
        }
    }

    public interface TplOwnerDao extends CrudDao<TplOwner, Long, TplOwnerDao> {
    }

    private static String dslSelectIn(final Class<?> entityClass, final String in) {
        return PSC.selectFrom(entityClass).append(Filters.expr("ownerId")).append(in).build().query();
    }

    private static String dslDeleteIn(final Class<?> entityClass, final String in) {
        return PSC.deleteFrom(entityClass).append(Filters.expr("ownerId")).append(in).build().query();
    }

    @Test
    public void batchSqlEqualsTheStatementBuiltForEachChunkSize() {
        for (final String prop : List.of("children", "aliasedChildren")) {
            final JoinInfo join = new JoinInfo(TplOwner.class, "tpl_owner", prop, false);
            final Class<?> childClass = join.referencedEntityClass;

            assertEquals(dslSelectIn(childClass, " IN (?, ?)"), join.batchSelectSqlPlan(PSC)._1.apply(null, 2));
            assertEquals(dslSelectIn(childClass, " IN (?, ?, ?)"), join.batchSelectSqlPlan(PSC)._1.apply(List.of(), 3));
            assertEquals(dslDeleteIn(childClass, " IN (?, ?)"), join.batchDeleteSqlPlan(PSC)._1.apply(2));
            assertEquals(dslDeleteIn(childClass, " IN (?, ?, ?, ?)"), join.batchDeleteSqlPlan(PSC)._1.apply(4));

            // A one-element chunk keeps the single-owner statements.
            assertEquals(join.selectSqlPlan(PSC)._1.apply(null), join.batchSelectSqlPlan(PSC)._1.apply(null, 1));
            assertEquals(join.deleteSqlPlan(PSC)._1, join.batchDeleteSqlPlan(PSC)._1.apply(1));
        }
    }

    @Test
    public void batchSqlIsNotRebuiltThroughTheDslPerChunk() {
        final Dsl dsl = mock(Dsl.class, delegatesTo(PSC));
        final JoinInfo join = new JoinInfo(TplOwner.class, "tpl_owner", "children", false);
        final var select = join.batchSelectSqlPlan(dsl)._1;
        final var delete = join.batchDeleteSqlPlan(dsl)._1;
        clearInvocations(dsl);

        for (int size = 2; size <= 5; size++) {
            select.apply(null, size);
            delete.apply(size);
        }

        verify(dsl, never()).selectFrom(any(Class.class));
        verify(dsl, never()).deleteFrom(any(Class.class));
    }
}
