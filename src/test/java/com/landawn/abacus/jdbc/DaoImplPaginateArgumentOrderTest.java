package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.Filters;

/**
 * {@code paginate(selectPropNames, cond, ...)} checks the selected names before the ORDER BY check of the condition, which
 * can open a metadata connection; a blank name was reported only after the condition had been checked (and a condition
 * without ORDER BY was reported instead).
 */
class DaoImplPaginateArgumentOrderTest extends DaoImplAnnotatedQueryTestSupport {

    @Test
    void aBlankSelectedNameIsReportedBeforeTheConditionIsChecked() throws SQLException {
        final PageItemDao dao = create(PageItemDao.class);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> dao.paginate(Arrays.asList("id", " "), Filters.eq("id", 1), 10, (query, previous) -> {
                }));
        assertTrue(failure.getMessage().contains("selectPropNames element"), failure.getMessage());
    }

    @Test
    void aNullSelectedNameIsReportedBeforeTheConditionIsChecked() throws SQLException {
        final PageItemDao dao = create(PageItemDao.class);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> dao.paginate(Arrays.asList("id", null), Filters.eq("id", 1), 10, (query, previous) -> {
                }));
        assertTrue(failure.getMessage().contains("selectPropNames element"), failure.getMessage());
    }

    @Test
    void paginateValidatesAndProjectsTheSameSelectionSnapshot() throws SQLException {
        final PageItemDao dao = create(PageItemDao.class);
        final AbstractList<String> changingSelection = new AbstractList<>() {
            private int iterators;

            @Override
            public String get(final int index) {
                return "id";
            }

            @Override
            public int size() {
                return 1;
            }

            @Override
            public Iterator<String> iterator() {
                return ++iterators == 1 ? List.of("id").iterator() : List.of("id", " ").iterator();
            }
        };

        dao.paginate(changingSelection, Filters.orderBy("id"), 10, (query, previous) -> {
        });
    }

    public interface PageItemDao extends CrudDao<PageItem, Long, PageItemDao> {
    }

    @Table("page_item")
    public static class PageItem {
        @Id
        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }
}
