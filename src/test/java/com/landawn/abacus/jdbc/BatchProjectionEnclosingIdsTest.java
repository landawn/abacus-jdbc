package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.sql.Blob;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.condition.Condition;

/** A projection that needs no IDs of its own must not hide them from the enclosing batch of the same entity. */
@Tag("integration")
public class BatchProjectionEnclosingIdsTest extends TestBase {

    @Table(name = "enclosing_docs")
    public static class Doc {
        @Id
        public String code;
        public Blob content;
    }

    public interface DocDao extends CrudDao<Doc, String, DocDao> {
    }

    public interface DelegatingDao extends CrudDao<Doc, String, DelegatingDao> {
        ThreadLocal<DocDao> DELEGATE = new ThreadLocal<>();

        @Override
        default List<Doc> list(final Collection<String> names, final Condition condition) throws SQLException {
            final Object value = condition.parameters().getFirst();
            final String code = (String) (value instanceof final DaoUtil.TypedParameter typed ? typed.value() : value);
            return DELEGATE.get().batchGet(List.of(code), names, 10);
        }
    }

    // Doc has a Blob, so the delegate's single-batch read opens its own projection to track the handle.
    @Test
    public void batchGetRemovesDuplicatesReadThroughANestedSingleBatchGet() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:enclosing_ids_" + UUID.randomUUID());
        try (var db = ds.getConnection();
             var stmt = db.createStatement()) {
            stmt.execute("CREATE TABLE enclosing_docs (code VARCHAR_IGNORECASE(10) PRIMARY KEY, content BLOB)");
            stmt.execute("INSERT INTO enclosing_docs VALUES ('abc', X'01'), ('def', X'02')");

            DelegatingDao.DELEGATE.set(JdbcUtil.createDao(DocDao.class, ds));
            try {
                final List<Doc> docs = JdbcUtil.createDao(DelegatingDao.class, ds).batchGet(List.of("abc", "ABC", "def"), 1);
                assertEquals(List.of("abc", "def"), docs.stream().map(doc -> doc.code).toList());
            } finally {
                DelegatingDao.DELEGATE.remove();
            }
        }
    }

    @Test
    public void aProjectionWithoutIdsCapturesThoseOfTheNearestProjectionOfTheSameEntity() {
        final var info = ParserUtil.getBeanInfo(Doc.class);
        final PropInfo[] ids = { info.getPropInfo("code") };
        final Doc doc = new Doc();
        try (var handles = new BatchProjection.Handles();
             var alone = new BatchProjection(null, info, new PropInfo[0], handles)) {
            assertNull(BatchProjection.beginRow(info, ids, null));
        }
        try (var handles = new BatchProjection.Handles();
             var outer = new BatchProjection(null, info, ids, handles);
             var middle = new BatchProjection(null, info, new PropInfo[0], handles);
             var inner = new BatchProjection(null, info, new PropInfo[0], handles)) {
            final BatchProjection.Row row = BatchProjection.beginRow(info, ids, null);
            row.read(0, "abc");
            row.finish(doc);
            assertArrayEquals(new Object[] { "abc" }, outer.idOf(doc));
        }
    }
}
