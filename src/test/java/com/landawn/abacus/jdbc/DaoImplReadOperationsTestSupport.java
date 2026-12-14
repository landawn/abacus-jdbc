package com.landawn.abacus.jdbc;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.params.provider.Arguments;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.u.Optional;

abstract class DaoImplReadOperationsTestSupport extends TestBase {

    static final List<String> COLUMNS = List.of("id", "name", "score");

    static Stream<Arguments> collectionReads() {
        return collectionOperations().flatMap(operation -> Stream.of(DaoStyle.values()).map(style -> Arguments.of(style, operation.name(), operation)));
    }

    private static Stream<ReadOperation> collectionOperations() {
        final Stream<ReadOperation> others = Stream.of(streamRead("stream(rowMapper)", false, (d, c) -> collect(d.stream(c, rs -> rs.getString("name")))),
                streamRead("stream(biRowMapper)", false, (d, c) -> collect(d.stream(c, (rs, labels) -> rs.getString("name")))),
                streamRead("stream(rowFilter,rowMapper)", true, (d, c) -> collect(d.stream(c, rs -> rs.getInt("score") >= 20, rs -> rs.getString("name")))),
                streamRead("stream(biRowFilter,biRowMapper)", true,
                        (d, c) -> collect(d.stream(c, (rs, labels) -> rs.getInt("score") >= 20, (rs, labels) -> rs.getString("name")))),
                streamRead("stream(columns,rowMapper)", false, (d, c) -> collect(d.stream(COLUMNS, c, rs -> rs.getString("name")))),
                streamRead("stream(columns,biRowMapper)", false, (d, c) -> collect(d.stream(COLUMNS, c, (rs, labels) -> rs.getString("name")))),
                streamRead("stream(columns,rowFilter,rowMapper)", true,
                        (d, c) -> collect(d.stream(COLUMNS, c, rs -> rs.getInt("score") >= 20, rs -> rs.getString("name")))),
                streamRead("stream(columns,biRowFilter,biRowMapper)", true,
                        (d, c) -> collect(d.stream(COLUMNS, c, (rs, labels) -> rs.getInt("score") >= 20, (rs, labels) -> rs.getString("name")))),
                read("query(dataset)", false, (d, c) -> d.query(c).getColumn(1)),
                read("query(columns,dataset)", false, (d, c) -> d.query(List.of("name"), c).getColumn(0)));
        return Stream.concat(callbackOperations(), others);
    }

    static Stream<Arguments> callbackReads() {
        return callbackOperations().map(operation -> Arguments.of(operation.name(), operation));
    }

    private static Stream<ReadOperation> callbackOperations() {
        return Stream.of(read("list(rowMapper)", false, (d, c) -> d.list(c, rs -> rs.getString("name"))),
                read("list(biRowMapper)", false, (d, c) -> d.list(c, (rs, labels) -> rs.getString("name"))),
                read("list(rowFilter,rowMapper)", true, (d, c) -> d.list(c, rs -> rs.getInt("score") >= 20, rs -> rs.getString("name"))),
                read("list(biRowFilter,biRowMapper)", true,
                        (d, c) -> d.list(c, (rs, labels) -> rs.getInt("score") >= 20, (rs, labels) -> rs.getString("name"))),
                read("list(columns,rowMapper)", false, (d, c) -> d.list(COLUMNS, c, rs -> rs.getString("name"))),
                read("list(columns,biRowMapper)", false, (d, c) -> d.list(COLUMNS, c, (rs, labels) -> rs.getString("name"))),
                read("list(columns,rowFilter,rowMapper)", true, (d, c) -> d.list(COLUMNS, c, rs -> rs.getInt("score") >= 20, rs -> rs.getString("name"))),
                read("list(columns,biRowFilter,biRowMapper)", true,
                        (d, c) -> d.list(COLUMNS, c, (rs, labels) -> rs.getInt("score") >= 20, (rs, labels) -> rs.getString("name"))),
                read("query(resultExtractor)", false, (d, c) -> d.query(c, DaoImplReadOperationsTestSupport::readNames)),
                read("query(biResultExtractor)", false, (d, c) -> d.query(c, (rs, labels) -> readNames(rs))),
                read("query(columns,resultExtractor)", false, (d, c) -> d.query(COLUMNS, c, DaoImplReadOperationsTestSupport::readNames)),
                read("query(columns,biResultExtractor)", false, (d, c) -> d.query(COLUMNS, c, (rs, labels) -> readNames(rs))),
                read("forEach(rowConsumer)", false, (d, c) -> {
                    final List<String> names = new ArrayList<>();
                    d.forEach(c, rs -> names.add(rs.getString("name")));
                    return names;
                }), read("forEach(biRowConsumer)", false, (d, c) -> {
                    final List<String> names = new ArrayList<>();
                    d.forEach(c, (rs, labels) -> names.add(rs.getString("name")));
                    return names;
                }), read("forEach(rowFilter,rowConsumer)", true, (d, c) -> {
                    final List<String> names = new ArrayList<>();
                    d.forEach(c, rs -> rs.getInt("score") >= 20, rs -> names.add(rs.getString("name")));
                    return names;
                }), read("forEach(biRowFilter,biRowConsumer)", true, (d, c) -> {
                    final List<String> names = new ArrayList<>();
                    d.forEach(c, (rs, labels) -> rs.getInt("score") >= 20, (rs, labels) -> names.add(rs.getString("name")));
                    return names;
                }), read("forEach(columns,rowConsumer)", false, (d, c) -> {
                    final List<String> names = new ArrayList<>();
                    d.forEach(COLUMNS, c, rs -> names.add(rs.getString("name")));
                    return names;
                }), read("forEach(columns,biRowConsumer)", false, (d, c) -> {
                    final List<String> names = new ArrayList<>();
                    d.forEach(COLUMNS, c, (rs, labels) -> names.add(rs.getString("name")));
                    return names;
                }), read("forEach(columns,rowFilter,rowConsumer)", true, (d, c) -> {
                    final List<String> names = new ArrayList<>();
                    d.forEach(COLUMNS, c, rs -> rs.getInt("score") >= 20, rs -> names.add(rs.getString("name")));
                    return names;
                }), read("forEach(columns,biRowFilter,biRowConsumer)", true, (d, c) -> {
                    final List<String> names = new ArrayList<>();
                    d.forEach(COLUMNS, c, (rs, labels) -> rs.getInt("score") >= 20, (rs, labels) -> names.add(rs.getString("name")));
                    return names;
                }));
    }

    static Stream<Arguments> singleReads() {
        return Stream
                .of(single("findFirst(rowMapper)", false, (d, c) -> d.findFirst(c, rs -> rs.getString("name"))),
                        single("findFirst(biRowMapper)", false, (d, c) -> d.findFirst(c, (rs, labels) -> rs.getString("name"))),
                        single("findFirst(columns,rowMapper)", false, (d, c) -> d.findFirst(COLUMNS, c, rs -> rs.getString("name"))),
                        single("findFirst(columns,biRowMapper)", false, (d, c) -> d.findFirst(COLUMNS, c, (rs, labels) -> rs.getString("name"))),
                        single("findOnlyOne(rowMapper)", true, (d, c) -> d.findOnlyOne(c, rs -> rs.getString("name"))),
                        single("findOnlyOne(biRowMapper)", true, (d, c) -> d.findOnlyOne(c, (rs, labels) -> rs.getString("name"))),
                        single("findOnlyOne(columns,rowMapper)", true, (d, c) -> d.findOnlyOne(COLUMNS, c, rs -> rs.getString("name"))),
                        single("findOnlyOne(columns,biRowMapper)", true, (d, c) -> d.findOnlyOne(COLUMNS, c, (rs, labels) -> rs.getString("name"))),
                        single("queryForSingleNonNull(rowMapper)", false, (d, c) -> d.queryForSingleNonNull("name", c, rs -> rs.getString(1))),
                        single("queryForUniqueNonNull(rowMapper)", true, (d, c) -> d.queryForUniqueNonNull("name", c, rs -> rs.getString(1))))
                .flatMap(operation -> Stream.of(DaoStyle.values()).map(style -> Arguments.of(style, operation.name(), operation)));
    }

    private static List<String> readNames(final ResultSet rows) throws SQLException {
        final List<String> names = new ArrayList<>();
        while (rows.next()) {
            names.add(rows.getString("name"));
        }
        return names;
    }

    static Stream<Arguments> paginationForms() {
        return Stream.of(DaoStyle.values()).flatMap(style -> Stream.of(PaginationForm.values()).map(form -> Arguments.of(style, form)));
    }

    static com.landawn.abacus.util.stream.Stream<?> paginate(final CrudDao<Record, Long, ?> dao, final PaginationForm form,
            final Jdbc.BiParametersSetter<PreparedQuery, Object> setter, final Jdbc.ResultExtractor<Object> extractor) {
        final Condition condition = Filters.expr("id > ? ORDER BY id");
        return switch (form) {
            case DATASET -> dao.paginate(condition, 2, (query, page) -> setter.accept(query, page));
            case SELECTED_DATASET -> dao.paginate(COLUMNS, condition, 2, (query, page) -> setter.accept(query, page));
            case EXTRACTOR -> dao.paginate(condition, 2, setter, extractor);
            case BI_EXTRACTOR -> dao.paginate(condition, 2, setter, (rows, labels) -> extractor.apply(rows));
            case SELECTED_EXTRACTOR -> dao.paginate(COLUMNS, condition, 2, setter, extractor);
            case SELECTED_BI_EXTRACTOR -> dao.paginate(COLUMNS, condition, 2, setter, (rows, labels) -> extractor.apply(rows));
        };
    }

    private static List<String> collect(final com.landawn.abacus.util.stream.Stream<String> rows) {
        try (rows) {
            return rows.toList();
        }
    }

    private static ReadOperation read(final String name, final boolean filtered,
            final Throwables.BiFunction<CrudDao<Record, Long, ?>, Condition, List<String>, SQLException> action) {
        return new ReadOperation(name, filtered, false, action);
    }

    private static ReadOperation streamRead(final String name, final boolean filtered,
            final Throwables.BiFunction<CrudDao<Record, Long, ?>, Condition, List<String>, SQLException> action) {
        return new ReadOperation(name, filtered, true, action);
    }

    private static SingleOperation single(final String name, final boolean unique,
            final Throwables.BiFunction<CrudDao<Record, Long, ?>, Condition, Optional<String>, SQLException> action) {
        return new SingleOperation(name, unique, action);
    }

    record ReadOperation(String name, boolean filtered, boolean streaming,
            Throwables.BiFunction<CrudDao<Record, Long, ?>, Condition, List<String>, SQLException> action) {
    }

    record SingleOperation(String name, boolean unique, Throwables.BiFunction<CrudDao<Record, Long, ?>, Condition, Optional<String>, SQLException> action) {
    }

    enum DaoStyle {
        MAPPED, DRIVER_TYPES, UNCHECKED
    }

    enum PaginationForm {
        DATASET, SELECTED_DATASET, EXTRACTOR, BI_EXTRACTOR, SELECTED_EXTRACTOR, SELECTED_BI_EXTRACTOR
    }

    public interface RecordDao extends CrudDao<Record, Long, RecordDao> {
    }

    @DaoConfig(fetchColumnByEntityClassForDatasetQuery = false)
    public interface RawRecordDao extends CrudDao<Record, Long, RawRecordDao> {
    }

    public interface UncheckedRecordDao extends UncheckedCrudDao<Record, Long, UncheckedRecordDao> {
    }

    @Table("coverage_record")
    public static class Record {
        @Id
        private Long id;
        private String name;
        private int score;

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

        public int getScore() {
            return score;
        }

        public void setScore(final int score) {
            this.score = score;
        }
    }
}
