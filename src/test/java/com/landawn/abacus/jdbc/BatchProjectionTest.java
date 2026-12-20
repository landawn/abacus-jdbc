package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.sql.Blob;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Month;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JsonXmlField;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.EntityId;

@Tag("base-test")
class BatchProjectionTest {
    public record Item(@Id byte[] key, @Id int line, String text) {
    }

    interface ItemDao extends CrudDao<Item, EntityId, ItemDao> {
    }

    public record LongItem(@Id Long id) {
    }

    public record PrimitiveLongItem(@Id long id) {
    }

    public static final class JsonRawIdBean {
        @Id
        @JsonXmlField(isJsonRawValue = true)
        public String id;
    }

    public record LibraryIds(@Id @com.fasterxml.jackson.annotation.JsonRawValue String jackson,
            @Id @com.alibaba.fastjson2.annotation.JSONField(jsonDirect = true) String fastjson,
            @Id @com.fasterxml.jackson.annotation.JsonRawValue(false) String plain, @Id @com.alibaba.fastjson2.annotation.JSONField String normal) {
    }

    public record Document(@Id String id, Blob content) {
    }

    public static final class ReadOnlyIdBean {
        @Id
        private final int id = 7;
        private String name;

        public int getId() {
            return id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    private final ItemDao dao = mock(ItemDao.class);
    private final BeanInfo bean = ParserUtil.getBeanInfo(Item.class);
    private final PropInfo key = bean.getPropInfo("key");
    private final PropInfo line = bean.getPropInfo("line");
    private final PropInfo[] ids = { key, line };

    @Test
    void aReentrantLayoutCannotChangeTheOuterRowsIdOrCountANestedId() {
        final BatchProjection scope = new BatchProjection(dao, bean, ids);
        final byte[] bytes = { 1, 2 };
        final Item item = new Item(bytes, 0, "a");
        try (scope) {
            final PropInfo[] reverse = { line, null, key };
            final BatchProjection.Row outer = BatchProjection.beginRow(bean, reverse, null);
            assertNotNull(outer);
            outer.read(0, 0);
            assertNull(BatchProjection.beginRow(bean, new PropInfo[] { key, line }, new String[] { "child.key", null }));
            assertNull(BatchProjection.beginRow(bean, new PropInfo[] { key, key }, null));
            outer.read(2, bytes);
            outer.finish(item);
            bytes[0] = 9;
        }

        assertFalse(BatchProjection.isReading(dao));
        assertArrayEquals(new Object[] { new byte[] { 1, 2 }, 0 }, scope.idOf(item));
        // Records compare by value. An equal replacement was never populated by this mapper.
        assertNull(scope.idOf(new Item(bytes, 0, "a")));
        assertNull(BatchProjection.beginRow(bean, ids, null));
    }

    @Test
    void customGettersUseTheDeclaredIdTypeAndPrimitiveDefault() throws SQLException {
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:projection_getters");
             var stmt = connection.createStatement();
             var scope = new BatchProjection(dao, bean, ids)) {
            // getObject("line") uses the property's JDBC type. A custom getter can return an actual null.
            for (final Jdbc.BiRowMapper<Item> mapper : List.of(Jdbc.BiRowMapper.builder().getString("line").to(Item.class),
                    Jdbc.BiRowMapper.builder().get("line", (rs, i) -> rs.getObject(i)).to(Item.class),
                    Jdbc.BiRowMapper.builder().getObject("line").to(Item.class))) {
                try (var rs = stmt.executeQuery("SELECT X'07', '01' UNION ALL SELECT X'07', NULL")) {
                    for (final int expected : new int[] { 1, 0 }) {
                        assertTrue(rs.next());
                        final Item item = mapper.apply(rs, List.of("key", "line"));
                        assertEquals(expected, item.line());
                        assertArrayEquals(new Object[] { new byte[] { 7 }, expected }, scope.idOf(item));
                    }
                }
            }
            assertNull(scope.idOf(null));
        }
    }

    @Test
    void integerGetterAndAlternateStringSpellingsCaptureTheSameBoxedLong() throws SQLException {
        final BeanInfo info = ParserUtil.getBeanInfo(LongItem.class);
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:projection_long");
             var stmt = connection.createStatement();
             var scope = new BatchProjection(dao, info, new PropInfo[] { info.getPropInfo("id") })) {
            for (final Jdbc.BiRowMapper<LongItem> mapper : List.of(Jdbc.BiRowMapper.builder().getInt("id").to(LongItem.class),
                    Jdbc.BiRowMapper.builder().getString("id").to(LongItem.class), Jdbc.BiRowMapper.to(LongItem.class))) {
                try (var rs = stmt.executeQuery("SELECT '01' UNION ALL SELECT '1'")) {
                    for (int i = 0; i < 2; i++) {
                        assertTrue(rs.next());
                        final LongItem row = mapper.apply(rs, List.of("id"));
                        assertEquals(1L, row.id());
                        assertArrayEquals(new Object[] { 1L }, scope.idOf(row));
                    }
                }
            }
        }

        final BeanInfo primInfo = ParserUtil.getBeanInfo(PrimitiveLongItem.class);
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:projection_prim_long");
             var stmt = connection.createStatement();
             var scope = new BatchProjection(dao, primInfo, new PropInfo[] { primInfo.getPropInfo("id") })) {
            for (final Jdbc.BiRowMapper<PrimitiveLongItem> mapper : List.of(Jdbc.BiRowMapper.builder().getInt("id").to(PrimitiveLongItem.class),
                    Jdbc.BiRowMapper.to(PrimitiveLongItem.class))) {
                try (var rs = stmt.executeQuery("SELECT 1")) {
                    assertTrue(rs.next());
                    final PrimitiveLongItem row = mapper.apply(rs, List.of("id"));
                    assertEquals(1L, row.id());
                    final Object[] captured = scope.idOf(row);
                    assertArrayEquals(new Object[] { 1L }, captured);
                    assertEquals(Long.class, captured[0].getClass());
                }
            }
        }
    }

    @Test
    void repeatedOutOfOrderAndCrossThreadCloseCannotDisplaceAnotherScope() {
        final ItemDao other = mock(ItemDao.class);
        try (var outer = new BatchProjection(dao, bean, ids)) {
            final BatchProjection inner = new BatchProjection(other, bean, ids);
            try (inner) {
                assertThrows(IllegalStateException.class, outer::close);
                CompletableFuture.runAsync(() -> assertThrows(IllegalStateException.class, inner::close)).join();
                assertTrue(BatchProjection.isReading(other));
                assertTrue(BatchProjection.isReading(dao));
            }
            try (var next = new BatchProjection(other, bean, ids)) {
                inner.close();
                assertTrue(BatchProjection.isReading(other));
            }
            assertFalse(BatchProjection.isReading(other));
        }
        assertFalse(BatchProjection.isReading(dao));
    }

    @Test
    void failureRestoresTheOuterScopeAndDoesNotAffectOtherThreads() {
        final ItemDao other = mock(ItemDao.class);
        try (var outer = new BatchProjection(dao, bean, ids)) {
            assertThrows(SQLException.class, () -> {
                try (var inner = new BatchProjection(other, bean, ids)) {
                    assertTrue(BatchProjection.isReading(dao));
                    assertTrue(BatchProjection.isReading(other));
                    assertFalse(CompletableFuture.supplyAsync(() -> BatchProjection.isReading(dao)).join());
                    throw new SQLException("failed mapping");
                }
            });
            assertFalse(BatchProjection.isReading(other));
            assertTrue(BatchProjection.isReading(dao));
        }
        assertFalse(BatchProjection.isReading(dao));
    }

    @Test
    void jsonRawValueIdMatchesSetPropValueInsideAndOutsideScope() throws SQLException {
        final BeanInfo info = ParserUtil.getBeanInfo(JsonRawIdBean.class);
        final Jdbc.BiRowMapper<JsonRawIdBean> mapper = Jdbc.BiRowMapper.builder().get("id", (rs, i) -> Map.of("k", rs.getInt(i))).to(JsonRawIdBean.class);
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:projection_json_raw");
             var stmt = connection.createStatement()) {
            final JsonRawIdBean outside;
            try (var rs = stmt.executeQuery("SELECT 1")) {
                assertTrue(rs.next());
                outside = mapper.apply(rs, List.of("id"));
            }
            assertEquals("{\"k\": 1}", outside.id);

            try (var scope = new BatchProjection(dao, info, new PropInfo[] { info.getPropInfo("id") });
                 var rs = stmt.executeQuery("SELECT 1")) {
                assertTrue(rs.next());
                final JsonRawIdBean inside = mapper.apply(rs, List.of("id"));
                assertEquals(outside.id, inside.id);
                assertArrayEquals(new Object[] { outside.id }, scope.idOf(inside));
            }
        }
    }

    @Test
    void rawJsonAnnotationsHonorTheFieldFlagsForBothOptionalLibraries() throws SQLException {
        final BeanInfo info = ParserUtil.getBeanInfo(LibraryIds.class);
        final List<String> labels = List.of("jackson", "fastjson", "plain", "normal");
        final PropInfo[] fields = labels.stream().map(info::getPropInfo).toArray(PropInfo[]::new);
        final var builder = Jdbc.BiRowMapper.builder();
        for (final String label : labels) {
            builder.get(label, (rs, i) -> Month.MAY);
        }
        final var mapper = builder.to(LibraryIds.class);
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:optional_raw");
             var stmt = connection.createStatement();
             var rs = stmt.executeQuery("SELECT 1,2,3,4 UNION ALL SELECT 1,2,3,4")) {
            assertTrue(rs.next());
            final LibraryIds ordinary = mapper.apply(rs, labels);
            assertEquals(new LibraryIds("\"MAY\"", "\"MAY\"", "MAY", "MAY"), ordinary);
            try (var scope = new BatchProjection(dao, info, fields)) {
                assertTrue(rs.next());
                final LibraryIds tracked = mapper.apply(rs, labels);
                assertEquals(ordinary, tracked);
                assertArrayEquals(new Object[] { ordinary.jackson(), ordinary.fastjson(), ordinary.plain(), ordinary.normal() }, scope.idOf(tracked));
            }
        }
    }

    @Test
    void nestedContainersAreSnapshottedWithoutEditingTheMappedValues() {
        final Map<String, List<Integer>> map = new LinkedHashMap<>();
        map.put("values", new ArrayList<>(List.of(1, 2)));
        final BeanInfo info = ParserUtil.getBeanInfo(ContainerId.class);
        try (var scope = new BatchProjection(dao, info, new PropInfo[] { info.getPropInfo("id") })) {
            final BatchProjection.Row row = BatchProjection.beginRow(info, new PropInfo[] { info.getPropInfo("id") }, null);
            final ContainerId entity = new ContainerId(map);
            row.read(0, map);
            row.finish(entity);
            map.get("values").clear();
            map.clear();
            assertEquals(Map.of("values", List.of(1, 2)), scope.idOf(entity)[0]);
        }
    }

    public record ContainerId(@Id Map<String, List<Integer>> id) {
    }

    @Test
    void discardedRowsReleaseOnlyOwnedHandlesThatNoReturnedRowUses() throws SQLException {
        final Blob shared = mock(Blob.class);
        final Blob discarded = mock(Blob.class);
        final Blob borrowed = mock(Blob.class);
        final Blob unrelated = mock(Blob.class);
        final BeanInfo info = ParserUtil.getBeanInfo(Document.class);
        final List<String> labels = List.of("id", "content");
        final List<Blob> blobs = List.of(shared, discarded, discarded, borrowed, shared, unrelated);
        final var owned = Jdbc.BiRowMapper.builder().get("content", Jdbc.ColumnGetter.owned((rs, i) -> blobs.get(rs.getInt(i)))).to(Document.class);
        final var lent = Jdbc.BiRowMapper.builder().get("content", (rs, i) -> borrowed).to(Document.class);
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:projection_handles");
             var stmt = connection.createStatement();
             var pending = new BatchProjection.Handles()) {
            Document delivered = null;
            for (int i = 0; i < blobs.size(); i++) {
                final BatchProjection projection = new BatchProjection(dao, info, new PropInfo[] { info.getPropInfo("id") });
                final Document document;
                try (projection;
                     var rs = stmt.executeQuery("SELECT 'a', " + i)) {
                    assertTrue(rs.next());
                    document = (i == 3 ? lent : owned).apply(rs, labels);
                }
                if (i < 5) {
                    pending.capture(projection, List.of(document));
                }
                if (i == 4) {
                    delivered = document;
                }
            }
            pending.deliver(List.of(delivered));
        }
        verify(discarded).free();
        verify(shared, never()).free();
        verify(borrowed, never()).free();
        verify(unrelated, never()).free();
    }

    @Test
    void failureReleasesPendingHandlesWithoutTakingOwnershipOfReplacementValues() throws SQLException {
        final BeanInfo info = ParserUtil.getBeanInfo(Document.class);
        final PropInfo[] fields = { info.getPropInfo("id"), info.getPropInfo("content") };
        final Blob replacement = mock(Blob.class);
        final Blob retained = mock(Blob.class);
        final Blob discarded = mock(Blob.class);
        final Blob borrowed = mock(Blob.class);
        final SQLException failure = new SQLException("free failed");
        doThrow(failure).when(discarded).free();
        try (var scope = new BatchProjection(dao, info, new PropInfo[] { fields[0] });
             var pending = new BatchProjection.Handles()) {
            for (final Blob locator : List.of(retained, discarded, borrowed)) {
                final BatchProjection.Row row = BatchProjection.beginRow(info, fields, null);
                final Document document = new Document("a", locator);
                row.read(0, document.id());
                row.read(1, locator, locator == borrowed ? (rs, i) -> borrowed : null);
                row.finish(document);
                pending.capture(scope, List.of(document));
            }
            // A failure to free the duplicate prevents delivery of both replacement records.
            assertSame(failure, assertThrows(SQLException.class, () -> pending.deliver(List.of(new Document("a", retained), new Document("b", replacement)))));
        }
        verify(retained).free();
        verify(discarded).free();
        verify(replacement, never()).free();
        verify(borrowed, never()).free();
    }

    @Test
    void abandoningABatchReleasesCompletedRowsOnce() throws SQLException {
        final BeanInfo info = ParserUtil.getBeanInfo(Document.class);
        final PropInfo[] fields = { info.getPropInfo("id"), info.getPropInfo("content") };
        final Document document = new Document("a", mock(Blob.class));
        try (var scope = new BatchProjection(dao, info, new PropInfo[] { fields[0] });
             var pending = new BatchProjection.Handles()) {
            final BatchProjection.Row row = BatchProjection.beginRow(info, fields, null);
            row.read(0, document.id());
            row.read(1, document.content());
            row.finish(document);
            pending.capture(scope, List.of(document, document));
            // A later list call failed, so no rows are delivered.
        }
        verify(document.content()).free();
    }

    @Test
    void readOnlyIdPropertyStillFailsWithUnsupportedOperationException() throws Exception {
        Beans.registerPropertyAccessor("id", ReadOnlyIdBean.class.getMethod("getId"));
        final BeanInfo info = ParserUtil.getBeanInfo(ReadOnlyIdBean.class);
        final PropInfo idProp = info.getPropInfo("id");
        assertTrue(idProp.isReadOnlyProperty);
        final Jdbc.BiRowMapper<ReadOnlyIdBean> mapper = Jdbc.BiRowMapper.builder().getString("id").to(ReadOnlyIdBean.class);
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:projection_readonly_id");
             var stmt = connection.createStatement();
             var scope = new BatchProjection(dao, info, new PropInfo[] { idProp });
             var rs = stmt.executeQuery("SELECT 'not-a-number'")) {
            assertTrue(rs.next());
            assertThrows(UnsupportedOperationException.class, () -> mapper.apply(rs, List.of("id")));
        }
    }
}
