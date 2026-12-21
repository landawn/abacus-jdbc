package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.sql.SQLException;
import java.sql.Types;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.BindList;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.FetchColumnByEntityClass;
import com.landawn.abacus.jdbc.annotation.MappedByKey;
import com.landawn.abacus.jdbc.annotation.MergedById;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;
import com.landawn.abacus.jdbc.annotation.OutParameter;
import com.landawn.abacus.jdbc.annotation.PrefixFieldMapping;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.SqlFragmentList;
import com.landawn.abacus.jdbc.annotation.SqlScript;
import com.landawn.abacus.jdbc.annotation.SqlSource;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateDao;
import com.landawn.abacus.query.SqlMapper;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.u.Nullable;
import com.landawn.abacus.util.u.Optional;

class DaoImplQueryValidationTest extends TestBase {

    @ParameterizedTest(name = "{0}: {2}")
    @MethodSource({ "invalidDeclarations", "invalidCacheDeclarations", "invalidIdDeclarations", "invalidMethodAndFieldDeclarations" })
    void createDao_invalidDeclaration_rejectsBeforePreparingSql(final Class<? extends DaoBase> daoType, final Class<? extends RuntimeException> exceptionType,
            final String message) {
        final DataSource dataSource = mock(DataSource.class);

        final RuntimeException failure = assertThrows(exceptionType, () -> {
            if (NonUpdateCrudDao.class.isAssignableFrom(daoType)) {
                JdbcUtil.createDao(daoType, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            } else {
                JdbcUtil.createDao(daoType, dataSource);
            }
        });

        assertTrue(failure.getMessage().contains(message), failure::getMessage);
        verifyNoInteractions(dataSource);
    }

    interface DynamicBindingsDao extends CrudDao<Record, Long, DynamicBindingsDao> {
        @Query(value = "SELECT id FROM validation_record WHERE {where}", fragmentsContainNamedParameters = true)
        Long read(@SqlFragment("where") String where, @Bind("id") long id) throws SQLException;

        @Query(value = "SELECT id FROM validation_record WHERE id = :id AND {where}", fragmentsContainNamedParameters = true)
        Long readPair(@Bind("id") long id, @SqlFragment("where") String where, @Bind("code") int code) throws SQLException;

        @Query(value = "SELECT id FROM validation_record WHERE {where}", fragmentsContainNamedParameters = true, injectCurrentTimeParameters = true)
        Long readClock(@SqlFragment("where") String where) throws SQLException;
    }

    @Test
    void unboundNameInExpandedSqlIsRejectedBeforeOpeningAConnection() {
        final DataSource dataSource = mock(DataSource.class);
        final DynamicBindingsDao dao = JdbcUtil.createDao(DynamicBindingsDao.class, dataSource);

        final IllegalArgumentException missing = assertThrows(IllegalArgumentException.class, () -> dao.read("id = :id AND code = :other", 1));
        assertTrue(missing.getMessage().contains("other"), missing::getMessage);
        final IllegalArgumentException injected = assertThrows(IllegalArgumentException.class, () -> dao.readClock(":now > :cutoff"));
        assertTrue(injected.getMessage().contains("cutoff"), injected::getMessage);
        verifyNoInteractions(dataSource);
    }

    @Test
    void unusedBindingInExpandedSqlIsRejectedBeforeOpeningAConnection() {
        final DataSource dataSource = mock(DataSource.class);
        final DynamicBindingsDao dao = JdbcUtil.createDao(DynamicBindingsDao.class, dataSource);

        final IllegalArgumentException unused = assertThrows(IllegalArgumentException.class, () -> dao.readPair(1, "id = :id", 3));
        assertTrue(unused.getMessage().contains("code"), unused::getMessage);
        verifyNoInteractions(dataSource);
    }

    @Test
    void positionalMarkersInNamedFragmentsAreRejectedBeforeOpeningAConnection() {
        final DataSource dataSource = mock(DataSource.class);
        final DynamicBindingsDao dao = JdbcUtil.createDao(DynamicBindingsDao.class, dataSource);

        assertThrows(IllegalArgumentException.class, () -> dao.readClock("id = ?"));
        verifyNoInteractions(dataSource);
    }

    @Test
    void createDao_implicitFragmentNameRequiresParameterMetadata() throws ReflectiveOperationException {
        final DataSource source = mock(DataSource.class);
        if (ImplicitFragmentDao.class.getDeclaredMethod("read", String.class).getParameters()[0].isNamePresent()) {
            assertDoesNotThrow(() -> JdbcUtil.createDao(ImplicitFragmentDao.class, source));
        } else {
            final var failure = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ImplicitFragmentDao.class, source));
            assertTrue(failure.getMessage().contains("Empty value in @SqlFragment on parameter[0]"), failure::getMessage);
        }
        verifyNoInteractions(source);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void createDao_duplicateMapperIdAcrossSourcesDoesNotReplaceTheOriginalStatement(final boolean fromFile) {
        final DataSource source = mock(DataSource.class);
        final SqlMapper original = new SqlMapper();
        original.add("lookup", "SELECT 1");
        final SqlMapper external = new SqlMapper();
        external.add("lookup", "SELECT 2");
        final var options = JdbcUtil.DaoCreationOptions.builder().sqlMapper(original).build();

        try (var mappers = Mockito.mockStatic(SqlMapper.class)) {
            mappers.when(() -> SqlMapper.loadFrom("conflict.xml")).thenReturn(external);
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> {
                if (fromFile) {
                    JdbcUtil.createDao(ConflictingSqlSourceDao.class, source, options);
                } else {
                    JdbcUtil.createDao(ConflictingScriptDao.class, source, options);
                }
            });
            assertTrue(failure.getMessage().contains("Duplicated sql keys"), failure::getMessage);
            assertTrue(failure.getMessage().contains("lookup"), failure::getMessage);
        }
        assertEquals("SELECT 1", original.get("lookup").originalSql());
        verifyNoInteractions(source);
    }

    @Test
    void createDao_acceptsAScalarIdWithAccessorsAndAMoreSpecificPropertyType() {
        final DataSource source = mock(DataSource.class);
        final CalendarIdDao dao = JdbcUtil.createDao(CalendarIdDao.class, source);

        assertEquals(DatedRow.class, dao.targetEntityClass());
        verifyNoInteractions(source);
    }

    private static Stream<Arguments> invalidIdDeclarations() {
        return Stream.of(Arguments.of(MapIdDao.class, IllegalArgumentException.class, "can't be a Map"),
                Arguments.of(NoIdDao.class, IllegalArgumentException.class, "at least one field annotated with @Id"),
                Arguments.of(WrongIdTypeDao.class, IllegalArgumentException.class, "is not assignable from the id property type"),
                Arguments.of(SingleBeanIdDao.class, IllegalArgumentException.class, "cannot be EntityId/Map or Entity for single id"),
                Arguments.of(SingleEntityIdDao.class, IllegalArgumentException.class, "cannot be EntityId/Map or Entity for single id"),
                Arguments.of(ScalarCompositeIdDao.class, IllegalArgumentException.class, "To support composite ids"),
                Arguments.of(IncompleteIdDao.class, IllegalArgumentException.class, "has no property: lineNumber"));
    }

    private static Stream<Arguments> invalidMethodAndFieldDeclarations() {
        return Stream.of(Arguments.of(MultipleFragmentDao.class, UnsupportedOperationException.class, "Multiple SQL fragment annotations"),
                Arguments.of(WhitespaceFragmentDao.class, UnsupportedOperationException.class, "Empty placeholder name in @SqlFragment"),
                Arguments.of(EmptyBracesDao.class, UnsupportedOperationException.class, "Empty placeholder name in @BindList"),
                Arguments.of(BlankBracesDao.class, UnsupportedOperationException.class, "Empty placeholder name in @SqlFragmentList"),
                Arguments.of(NullScriptDao.class, IllegalArgumentException.class, "Field annotated with @SqlScript must not be null"),
                Arguments.of(NonStringScriptDao.class, IllegalArgumentException.class, "Field annotated with @SqlScript must be static"),
                Arguments.of(InstanceScriptDao.class, IllegalArgumentException.class, "Field annotated with @SqlScript must be static"),
                Arguments.of(MutableScriptDao.class, IllegalArgumentException.class, "Field annotated with @SqlScript must be static"),
                Arguments.of(SpacedScriptIdDao.class, IllegalArgumentException.class, "contains whitespace"),
                Arguments.of(InstanceHandlerDao.class, IllegalArgumentException.class, "Handler Fields defined in Dao"),
                Arguments.of(MutableHandlerDao.class, IllegalArgumentException.class, "Handler Fields defined in Dao"),
                Arguments.of(NullHandlerDao.class, IllegalArgumentException.class, "Handler field must not be null"),
                Arguments.of(DuplicateHandlerDao.class, IllegalArgumentException.class, "Two Handler fields have the same id"),
                Arguments.of(JoinWithoutMappingDao.class, IllegalArgumentException.class, "must have at least one join entity property"),
                Arguments.of(PrefixScalarDao.class, IllegalArgumentException.class, "QueryOperation for method annotated by @PrefixFieldMapping"),
                Arguments.of(PrefixWithoutColumnMappingDao.class, IllegalArgumentException.class, "requires fetchColumnByEntityClass=true"),
                Arguments.of(InsertWithoutIdDao.class, UnsupportedOperationException.class, "for no id entities only can be: void/Void"),
                Arguments.of(DeleteReturningStringDao.class, UnsupportedOperationException.class, "Unsupported combination of SQL kind"),
                Arguments.of(BothSqlExceptionTypesDao.class, UnsupportedOperationException.class, "Invalid method declaration"),
                Arguments.of(FetchColumnOnUpdateDao.class, IllegalArgumentException.class, "@FetchColumnByEntityClass is only supported on query methods"),
                Arguments.of(MissingMappedKeyDao.class, IllegalArgumentException.class, "Mapped Key name can't be null or empty"),
                Arguments.of(InvalidExplicitUpdateDao.class, UnsupportedOperationException.class, "return type of update/delete operations"),
                Arguments.of(TransactionalLocalDao.class, UnsupportedOperationException.class, "@Transactional is not supported on a @NonDBOperation"));
    }

    private static Stream<Arguments> invalidDeclarations() {
        return Stream.of(Arguments.of(EmptySqlDao.class, IllegalArgumentException.class, "Sql script and id both"),
                Arguments.of(SemicolonOnlyDao.class, IllegalArgumentException.class, "sql"),
                Arguments.of(BothSqlSourcesDao.class, IllegalArgumentException.class, "Sql script and id both"),
                Arguments.of(InvalidSqlIdDao.class, IllegalArgumentException.class, "Invalid query identifiers"),
                Arguments.of(MissingSqlIdDao.class, IllegalArgumentException.class, "No predefined SQL found"),
                Arguments.of(MissingQueryDao.class, UnsupportedOperationException.class, "No SQL annotation found"),
                Arguments.of(InsertOnReadOnlyDao.class, UnsupportedOperationException.class, "Only SELECT queries are supported"),
                Arguments.of(DeleteOnNonUpdateDao.class, UnsupportedOperationException.class, "Only SELECT and INSERT queries are supported"),
                Arguments.of(UnboundScalarDao.class, UnsupportedOperationException.class, "bound with names through annotation @Bind"),
                Arguments.of(PartiallyBoundDao.class, UnsupportedOperationException.class, "parameters[2]: int is not bound"),
                Arguments.of(JavaOptionalIntDao.class, UnsupportedOperationException.class, "Please use the OptionalXXX"),
                Arguments.of(JavaOptionalLongDao.class, UnsupportedOperationException.class, "Please use the OptionalXXX"),
                Arguments.of(JavaOptionalDoubleDao.class, UnsupportedOperationException.class, "Please use the OptionalXXX"),
                Arguments.of(JavaOptionalDao.class, UnsupportedOperationException.class, "Please use the OptionalXXX"),
                // These used to be created and then read the first column as the "stream"/"iterator", failing every call.
                Arguments.of(JdkStreamDao.class, UnsupportedOperationException.class, "Please use com.landawn.abacus.util.stream.Stream"),
                Arguments.of(JdkIntStreamDao.class, UnsupportedOperationException.class, "Please use com.landawn.abacus.util.stream.Stream"),
                Arguments.of(IteratorDao.class, UnsupportedOperationException.class, "Please use com.landawn.abacus.util.stream.Stream"),
                Arguments.of(AbacusIntStreamDao.class, UnsupportedOperationException.class, "Please use com.landawn.abacus.util.stream.Stream"),
                Arguments.of(SeqDao.class, UnsupportedOperationException.class, "Please use com.landawn.abacus.util.stream.Stream"),
                Arguments.of(StreamThrowsUncheckedSqlDao.class, UnsupportedOperationException.class, "lazily evaluated"),
                Arguments.of(StreamThrowsSqlDao.class, UnsupportedOperationException.class, "lazily evaluated"),
                Arguments.of(PositionalBindDao.class, UnsupportedOperationException.class, "@Bind parameters are defined for non-named query"),
                Arguments.of(BoundFragmentDao.class, UnsupportedOperationException.class, "@Bind cannot be combined with @SqlFragment on parameter[0]"),
                Arguments.of(BoundFragmentListDao.class, UnsupportedOperationException.class, "@Bind cannot be combined with @SqlFragmentList on parameter[1]"),
                Arguments.of(BoundProcedureFragmentDao.class, UnsupportedOperationException.class,
                        "@Bind cannot be combined with @SqlFragment on parameter[0]"),
                Arguments.of(BlankDynamicNameDao.class, UnsupportedOperationException.class, "non-blank name"),
                Arguments.of(BlankDynamicNamesDao.class, UnsupportedOperationException.class, "non-blank name"),
                Arguments.of(SingleBindListDao.class, UnsupportedOperationException.class, "collectionAsSingleParameter"),
                Arguments.of(MapperNotLastDao.class, UnsupportedOperationException.class, "RowMapper/ResultExtractor must be the last parameter"),
                Arguments.of(FilterNotLastDao.class, UnsupportedOperationException.class, "RowFilter/BiRowFilter must be the last parameter"),
                Arguments.of(MultipleFiltersDao.class, UnsupportedOperationException.class, "Only one RowFilter/BiRowFilter"),
                Arguments.of(FilterWithoutMapperDao.class, UnsupportedOperationException.class, "not supported without last parameter"),
                Arguments.of(FilterAndExtractorDao.class, UnsupportedOperationException.class, "not supported without last parameter"),
                Arguments.of(FilterAndMapperDao.class, UnsupportedOperationException.class, "is not enabled at present"),
                Arguments.of(MapperWrongOperationDao.class, UnsupportedOperationException.class, "not supported by queryOperation"),
                Arguments.of(ExtractorWrongOperationDao.class, UnsupportedOperationException.class, "not supported by queryOperation"),
                Arguments.of(ArrayFragmentDao.class, UnsupportedOperationException.class, "must be annotated with @SqlFragmentList or @BindList"),
                Arguments.of(ScalarFragmentListDao.class, UnsupportedOperationException.class, "must be Collection/Array"),
                Arguments.of(ScalarBindListDao.class, UnsupportedOperationException.class, "must be Collection/Array"),
                Arguments.of(NamedBindListDao.class, UnsupportedOperationException.class, "not supported for named or callable query"),
                Arguments.of(MissingFragmentDao.class, IllegalArgumentException.class, "are not found in sql annotated"),
                Arguments.of(SingleParameterCountDao.class, UnsupportedOperationException.class, "Don't set 'collectionAsSingleParameter'"),
                Arguments.of(OutWithoutProcedureDao.class, UnsupportedOperationException.class, "only supported by @Query methods with procedure=true"),
                Arguments.of(OutWithoutLocationDao.class, UnsupportedOperationException.class, "One of the attribute: (name, position)"),
                Arguments.of(OutWithBothLocationsDao.class, UnsupportedOperationException.class, "Only one of the attribute: (name, position)"),
                Arguments.of(MultipleResultsWithoutProcedureDao.class, UnsupportedOperationException.class,
                        "only supported by @Query methods with procedure=true"),
                Arguments.of(BatchLongSizeDao.class, UnsupportedOperationException.class, "it only can be int"),
                Arguments.of(BatchScalarWithSizeDao.class, UnsupportedOperationException.class, "the first parameter must be Collection"),
                Arguments.of(SingleBatchBoxedSizeDao.class, UnsupportedOperationException.class, "Don't set 'collectionAsSingleParameter'"),
                Arguments.of(ProcedureEntityArgDao.class, UnsupportedOperationException.class, "cannot supply the parameters of a positional procedure call"),
                Arguments.of(BatchScalarDao.class, UnsupportedOperationException.class, "the first parameter must be Collection"),
                // A batch query bound no parameters: every call failed with an unset parameter (or ignored the batch rows).
                Arguments.of(BatchSelectDao.class, UnsupportedOperationException.class, "Batch execution is only supported for INSERT/UPDATE/DELETE"),
                Arguments.of(BatchProcedureQueryDao.class, UnsupportedOperationException.class, "Batch execution is only supported for INSERT/UPDATE/DELETE"),
                Arguments.of(MappedUnknownKeyDao.class, IllegalArgumentException.class, "No property found by mapped key"),
                Arguments.of(MappedWrongOperationDao.class, IllegalArgumentException.class, "QueryOperation for method annotated by @MappedByKey"),
                Arguments.of(MappedAbstractMapDao.class, IllegalArgumentException.class, "must be a public concrete Map implementation"),
                Arguments.of(MappedWildcardKeyDao.class, IllegalArgumentException.class, "annotated by @MappedByKey must be"),
                Arguments.of(MappedCompositeMergeDao.class, IllegalArgumentException.class, "must be same"),
                Arguments.of(MappedWrongReturnDao.class, IllegalArgumentException.class, "annotated by @MappedByKey must be"),
                Arguments.of(MappedWrongKeyTypeDao.class, IllegalArgumentException.class, "annotated by @MappedByKey must be"),
                Arguments.of(MappedWrongValueTypeDao.class, IllegalArgumentException.class, "annotated by @MappedByKey must be"),
                // A declared wildcard type argument cannot be resolved, so the message asks for concrete type arguments.
                Arguments.of(MappedWildcardValueTypeDao.class, IllegalArgumentException.class,
                        "annotated by @MappedByKey must be: Map<K, V> with concrete (non-wildcard) type arguments, K being Long or a supertype and V being Record or a supertype"),
                Arguments.of(ConflictingMergeKeyDao.class, IllegalArgumentException.class, "must be same"),
                Arguments.of(MergedUnknownKeyDao.class, IllegalArgumentException.class, "No property found by merged id"),
                // The field name of a @PrefixFieldMapping entry must name a property of the class the rows are mapped into:
                // a nested path or a typo was dropped silently by a @MergedById/@MappedByKey method and failed only at the
                // first call of a method mapping each row.
                Arguments.of(PrefixNestedPathRowDao.class, IllegalArgumentException.class,
                        "The field name of the entry: \"c=address.city\" configured by @PrefixFieldMapping on method: "
                                + daoMethod(PrefixNestedPathRowDao.class) + " is not a property of class: " + PREFIX_OWNER
                                + ". It must name a direct property"),
                Arguments.of(PrefixTypoRowDao.class, IllegalArgumentException.class,
                        "The field name of the entry: \"a=adress\" configured by @PrefixFieldMapping on method: " + daoMethod(PrefixTypoRowDao.class)
                                + " is not a property of class: " + PREFIX_OWNER + ". It must name a direct property"),
                // A method mapping each row applies the entries to the properties of the row class only.
                Arguments.of(PrefixNestedLevelRowDao.class, IllegalArgumentException.class,
                        "The field name of the entry: \"c=city\" configured by @PrefixFieldMapping on method: " + daoMethod(PrefixNestedLevelRowDao.class)
                                + " is not a property of class: " + PREFIX_OWNER + ". It must name a direct property"),
                Arguments.of(PrefixTypoOptionalDao.class, IllegalArgumentException.class, "The field name of the entry: \"a=adress\""),
                Arguments.of(PrefixTypoEntityDao.class, IllegalArgumentException.class, "The field name of the entry: \"a=adress\""),
                Arguments.of(PrefixTypoStreamDao.class, IllegalArgumentException.class, "The field name of the entry: \"a=adress\""),
                // The second entry is the invalid one.
                Arguments.of(PrefixSecondEntryTypoDao.class, IllegalArgumentException.class, "The field name of the entry: \"x=adress\""),
                Arguments.of(PrefixNestedPathMergedDao.class, IllegalArgumentException.class,
                        "The field name of the entry: \"c=address.city\" configured by @PrefixFieldMapping on method: "
                                + daoMethod(PrefixNestedPathMergedDao.class) + " is not a property of class: " + PREFIX_OWNER
                                + " (or of a bean nested in it). It must name a direct property"),
                Arguments.of(PrefixTypoMergedDao.class, IllegalArgumentException.class,
                        "The field name of the entry: \"a=adress\" configured by @PrefixFieldMapping on method: " + daoMethod(PrefixTypoMergedDao.class)
                                + " is not a property of class: " + PREFIX_OWNER + " (or of a bean nested in it)"),
                Arguments.of(PrefixNestedPathMappedDao.class, IllegalArgumentException.class,
                        "The field name of the entry: \"c=address.city\" configured by @PrefixFieldMapping on method: "
                                + daoMethod(PrefixNestedPathMappedDao.class) + " is not a property of class: " + PREFIX_OWNER + " (or of a bean nested in it)"),
                Arguments.of(PrefixTypoMappedDao.class, IllegalArgumentException.class, "The field name of the entry: \"a=adress\""),
                Arguments.of(PrefixTypoDatasetDao.class, IllegalArgumentException.class, "The field name of the entry: \"a=adress\""),
                // A Dataset method maps only the leading segment of a label onto a property of the entity class: a nested-level
                // entry was accepted and then ignored (the column read untyped).
                Arguments.of(PrefixNestedLevelDatasetDao.class, IllegalArgumentException.class,
                        "The field name of the entry: \"c=city\" configured by @PrefixFieldMapping on method: " + daoMethod(PrefixNestedLevelDatasetDao.class)
                                + " is not a property of class: " + PREFIX_OWNER + ". It must name a direct property"),
                Arguments.of(MergedWrongOperationDao.class, IllegalArgumentException.class, "QueryOperation for method annotated by @MergedById"),
                Arguments.of(MergedWrongReturnDao.class, IllegalArgumentException.class, "annotated by @MergedById must be"),
                Arguments.of(MergedWildcardReturnDao.class, IllegalArgumentException.class,
                        "annotated by @MergedById must be: Optional/List/Collection/Iterable with a concrete (non-wildcard) element type that is Record or a supertype"),
                Arguments.of(PrefixWildcardReturnDao.class, IllegalArgumentException.class,
                        "annotated by @PrefixFieldMapping must be: Optional/List/Collection/Stream with a concrete (non-wildcard) element type that is Record or a supertype"),
                Arguments.of(PrefixObjectListDao.class, IllegalArgumentException.class,
                        "annotated by @PrefixFieldMapping must be: Optional/List/Collection/Stream with a concrete (non-wildcard) element type that is PrefixOwner or a supertype"),
                Arguments.of(NullableFindFirstDao.class, UnsupportedOperationException.class, "not supported by the specified queryOperation"),
                Arguments.of(StreamWrongOperationDao.class, UnsupportedOperationException.class, "not supported by the specified queryOperation"),
                Arguments.of(DatasetWrongOperationDao.class, UnsupportedOperationException.class, "not supported by the specified queryOperation"),
                Arguments.of(OptionalWrongOperationDao.class, UnsupportedOperationException.class, "not supported by the specified queryOperation"),
                Arguments.of(NullableWrongOperationDao.class, UnsupportedOperationException.class, "not supported by the specified queryOperation"),
                // A u.Optional return with op = list/query/stream is rejected also on a @PrefixFieldMapping method, whose own
                // check accepts these operations and the Optional<Record> shape.
                Arguments.of(PrefixOptionalListDao.class, UnsupportedOperationException.class, "must be sub type of Collection"),
                Arguments.of(PrefixOptionalQueryDao.class, UnsupportedOperationException.class, "not supported by the specified queryOperation"),
                Arguments.of(PrefixOptionalStreamDao.class, UnsupportedOperationException.class, "not supported by the specified queryOperation"),
                Arguments.of(ScalarQueryOperationDao.class, UnsupportedOperationException.class, "not supported by the specified queryOperation"),
                Arguments.of(ProcedureScalarOutputsDao.class, UnsupportedOperationException.class, "not supported by the specified queryOperation"),
                Arguments.of(ProcedureRawTupleDao.class, UnsupportedOperationException.class, "second type argument"),
                Arguments.of(ProcedureListAllRawNestedDao.class, UnsupportedOperationException.class, "not supported by the specified queryOperation"),
                Arguments.of(ProcedureListAllRawListDao.class, UnsupportedOperationException.class, "not supported by the specified queryOperation"),
                Arguments.of(ProcedureQueryAllInvalidTupleListDao.class, UnsupportedOperationException.class, "not supported by the specified queryOperation"),
                Arguments.of(ProcedureQueryAllInvalidListDao.class, UnsupportedOperationException.class, "not supported by the specified queryOperation"),
                Arguments.of(ProcedureStreamAllWrongReturnDao.class, UnsupportedOperationException.class, "not supported by the specified queryOperation"),
                Arguments.of(ProcedureStreamAllWrongElementDao.class, UnsupportedOperationException.class, "not supported by the specified queryOperation"),
                Arguments.of(GenericEntityDao.class, IllegalArgumentException.class, "Failed to resolve entity generic type parameter"),
                Arguments.of(GenericIdDao.class, IllegalArgumentException.class, "Failed to resolve entity/id generic type parameters"),
                Arguments.of(DuplicateSqlScriptDao.class, IllegalArgumentException.class, "Two fields annotated with @SqlScript have the same id"),
                Arguments.of(InvalidSqlScriptIdDao.class, IllegalArgumentException.class, "Query IDs don't match Java identifier specification: [invalid-id]"),
                Arguments.of(JoinWithoutSubEntityDao.class, IllegalArgumentException.class, "has no sub-entity properties"),
                Arguments.of(InvalidCacheCapacityDao.class, UnsupportedOperationException.class, "both must be >= 0"),
                Arguments.of(InvalidEvictionDelayDao.class, UnsupportedOperationException.class, "both must be >= 0"),
                Arguments.of(MultipleSqlWrongLastParameterDao.class, UnsupportedOperationException.class, "int in method:"),
                Arguments.of(DaoImplReviewFixTest.Probe.MissingCacheConstructorDao.class, IllegalArgumentException.class,
                        "must declare a constructor (int capacity, long evictDelay)"),
                Arguments.of(MultipleSqlAbstractDao.class, UnsupportedOperationException.class,
                        "only supported by interface methods with default implementation"),
                Arguments.of(MultipleSqlWithoutVarargsDao.class, UnsupportedOperationException.class, "the type of last parameter must be: String... sqls"));
    }

    private static final String PREFIX_OWNER = PrefixOwner.class.getName().replace('$', '.');

    private static String daoMethod(final Class<?> daoType) {
        return daoType.getName().replace('$', '.') + ".read";
    }

    // The mappings whose field names resolve are accepted: by the property's own name or another spelling the lookup
    // accepts, at a nested level for a method merging the rows, and unchecked when the rows are not mapped into a bean class.
    @ParameterizedTest(name = "{0}")
    @MethodSource("validPrefixFieldMappings")
    void createDao_prefixFieldMappingWithResolvableFieldNames_isAccepted(final Class<? extends DaoBase> daoType) {
        final DataSource dataSource = mock(DataSource.class);
        assertDoesNotThrow(() -> JdbcUtil.createDao(daoType, dataSource));
        verifyNoInteractions(dataSource);
    }

    private static Stream<Arguments> validPrefixFieldMappings() {
        return Stream.of(Arguments.of(PrefixValidRowDao.class), Arguments.of(PrefixValidSpellingRowDao.class), Arguments.of(PrefixValidEntityDao.class),
                Arguments.of(PrefixValidOptionalDao.class), Arguments.of(PrefixValidMergedDao.class), Arguments.of(PrefixNestedLevelMergedDao.class),
                Arguments.of(PrefixNestedLevelMappedDao.class), Arguments.of(PrefixCollectionElementMergedDao.class),
                Arguments.of(PrefixValidDatasetDao.class));
    }

    interface PrefixNestedPathRowDao extends CrudDao<PrefixOwner, Long, PrefixNestedPathRowDao> {
        @Query("SELECT id, name, 'x' AS \"c.name\" FROM prefix_owner")
        @PrefixFieldMapping("c=address.city")
        List<PrefixOwner> read() throws SQLException;
    }

    interface PrefixTypoRowDao extends CrudDao<PrefixOwner, Long, PrefixTypoRowDao> {
        @Query("SELECT id, name, 'x' AS \"a.street\" FROM prefix_owner")
        @PrefixFieldMapping("a=adress")
        List<PrefixOwner> read() throws SQLException;
    }

    interface PrefixNestedLevelRowDao extends CrudDao<PrefixOwner, Long, PrefixNestedLevelRowDao> {
        @Query("SELECT id, name, 'x' AS \"address.c.name\" FROM prefix_owner")
        @PrefixFieldMapping("c=city")
        List<PrefixOwner> read() throws SQLException;
    }

    interface PrefixTypoOptionalDao extends CrudDao<PrefixOwner, Long, PrefixTypoOptionalDao> {
        @Query("SELECT id, name, 'x' AS \"a.street\" FROM prefix_owner")
        @PrefixFieldMapping("a=adress")
        Optional<PrefixOwner> read() throws SQLException;
    }

    interface PrefixTypoEntityDao extends CrudDao<PrefixOwner, Long, PrefixTypoEntityDao> {
        @Query("SELECT id, name, 'x' AS \"a.street\" FROM prefix_owner")
        @PrefixFieldMapping("a=adress")
        PrefixOwner read() throws SQLException;
    }

    interface PrefixTypoStreamDao extends CrudDao<PrefixOwner, Long, PrefixTypoStreamDao> {
        @Query("SELECT id, name, 'x' AS \"a.street\" FROM prefix_owner")
        @PrefixFieldMapping("a=adress")
        com.landawn.abacus.util.stream.Stream<PrefixOwner> read();
    }

    interface PrefixSecondEntryTypoDao extends CrudDao<PrefixOwner, Long, PrefixSecondEntryTypoDao> {
        @Query("SELECT id, name, 'x' AS \"a.street\" FROM prefix_owner")
        @PrefixFieldMapping("a=address, x=adress")
        List<PrefixOwner> read() throws SQLException;
    }

    interface PrefixNestedPathMergedDao extends CrudDao<PrefixOwner, Long, PrefixNestedPathMergedDao> {
        @Query("SELECT id, name, 'x' AS \"c.name\" FROM prefix_owner")
        @PrefixFieldMapping("c=address.city")
        @MergedById("id")
        List<PrefixOwner> read() throws SQLException;
    }

    interface PrefixTypoMergedDao extends CrudDao<PrefixOwner, Long, PrefixTypoMergedDao> {
        @Query("SELECT id, name, 'x' AS \"a.street\" FROM prefix_owner")
        @PrefixFieldMapping("a=adress")
        @MergedById("id")
        Optional<PrefixOwner> read() throws SQLException;
    }

    interface PrefixNestedPathMappedDao extends CrudDao<PrefixOwner, Long, PrefixNestedPathMappedDao> {
        @Query("SELECT id, name, 'x' AS \"c.name\" FROM prefix_owner")
        @PrefixFieldMapping("c=address.city")
        @MappedByKey("id")
        Map<Long, PrefixOwner> read() throws SQLException;
    }

    interface PrefixTypoMappedDao extends CrudDao<PrefixOwner, Long, PrefixTypoMappedDao> {
        @Query("SELECT id, name, 'x' AS \"a.street\" FROM prefix_owner")
        @PrefixFieldMapping("a=adress")
        @MappedByKey("id")
        Map<Long, PrefixOwner> read() throws SQLException;
    }

    interface PrefixTypoDatasetDao extends CrudDao<PrefixOwner, Long, PrefixTypoDatasetDao> {
        @Query("SELECT id, name, 'x' AS \"a.street\" FROM prefix_owner")
        @PrefixFieldMapping("a=adress")
        @FetchColumnByEntityClass
        Dataset read() throws SQLException;
    }

    interface PrefixValidRowDao extends CrudDao<PrefixOwner, Long, PrefixValidRowDao> {
        @Query("SELECT id, name, 'x' AS \"a.street\", 'y' AS \"p.label\" FROM prefix_owner")
        @PrefixFieldMapping("a=address, p=pets")
        List<PrefixOwner> read() throws SQLException;
    }

    // The field name is looked up as leniently as a column label.
    interface PrefixValidSpellingRowDao extends CrudDao<PrefixOwner, Long, PrefixValidSpellingRowDao> {
        @Query("SELECT id, name, 'x' AS \"a.street\" FROM prefix_owner")
        @PrefixFieldMapping("a=ADDRESS")
        List<PrefixOwner> read() throws SQLException;
    }

    interface PrefixValidEntityDao extends CrudDao<PrefixOwner, Long, PrefixValidEntityDao> {
        @Query("SELECT id, name, 'x' AS \"a.street\" FROM prefix_owner")
        @PrefixFieldMapping("a=address")
        PrefixOwner read() throws SQLException;
    }

    interface PrefixValidOptionalDao extends CrudDao<PrefixOwner, Long, PrefixValidOptionalDao> {
        @Query("SELECT id, name, 'x' AS \"a.street\" FROM prefix_owner")
        @PrefixFieldMapping("a=address")
        Optional<PrefixOwner> read() throws SQLException;
    }

    interface PrefixValidMergedDao extends CrudDao<PrefixOwner, Long, PrefixValidMergedDao> {
        @Query("SELECT id, name, 'x' AS \"a.street\" FROM prefix_owner")
        @PrefixFieldMapping("a=address")
        @MergedById("id")
        List<PrefixOwner> read() throws SQLException;
    }

    // The merge applies the entries at every nesting level: "a.c.name" is merged into address.city.name.
    interface PrefixNestedLevelMergedDao extends CrudDao<PrefixOwner, Long, PrefixNestedLevelMergedDao> {
        @Query("SELECT id, name, 'x' AS \"a.c.name\" FROM prefix_owner")
        @PrefixFieldMapping("a=address, c=city")
        @MergedById("id")
        List<PrefixOwner> read() throws SQLException;
    }

    interface PrefixNestedLevelMappedDao extends CrudDao<PrefixOwner, Long, PrefixNestedLevelMappedDao> {
        @Query("SELECT id, name, 'x' AS \"address.c.name\" FROM prefix_owner")
        @PrefixFieldMapping("c=city")
        @MappedByKey("id")
        Map<Long, PrefixOwner> read() throws SQLException;
    }

    // A property of the bean elements of a collection property.
    interface PrefixCollectionElementMergedDao extends CrudDao<PrefixOwner, Long, PrefixCollectionElementMergedDao> {
        @Query("SELECT id, name, 'x' AS \"pets.t.name\" FROM prefix_owner")
        @PrefixFieldMapping("t=toy")
        @MergedById("id")
        List<PrefixOwner> read() throws SQLException;
    }

    interface PrefixNestedLevelDatasetDao extends CrudDao<PrefixOwner, Long, PrefixNestedLevelDatasetDao> {
        @Query("SELECT id, name, 'x' AS \"a.c.name\" FROM prefix_owner")
        @PrefixFieldMapping("a=address, c=city")
        @FetchColumnByEntityClass
        Dataset read() throws SQLException;
    }

    // A Dataset method applies an entry naming a property of the entity class (see DaoImplPrefixFieldMappingDatasetTest).
    interface PrefixValidDatasetDao extends CrudDao<PrefixOwner, Long, PrefixValidDatasetDao> {
        @Query("SELECT id, name, 'x' AS \"a.street\", 'y' AS \"p.label\" FROM prefix_owner")
        @PrefixFieldMapping("a=address, p=pets")
        @FetchColumnByEntityClass
        Dataset read() throws SQLException;
    }

    // Not a concrete bean class: rejected eagerly at DAO creation instead of failing on every call.
    interface PrefixObjectListDao extends CrudDao<PrefixOwner, Long, PrefixObjectListDao> {
        @Query("SELECT id, name FROM prefix_owner")
        @PrefixFieldMapping("u=user")
        List<Object> read() throws SQLException;
    }

    @Table("prefix_owner")
    public static class PrefixOwner {
        @Id
        private Long id;
        private String name;
        private PrefixAddress address;
        private List<PrefixPet> pets;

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

        public PrefixAddress getAddress() {
            return address;
        }

        public void setAddress(final PrefixAddress address) {
            this.address = address;
        }

        public List<PrefixPet> getPets() {
            return pets;
        }

        public void setPets(final List<PrefixPet> pets) {
            this.pets = pets;
        }
    }

    public static class PrefixAddress {
        private String street;
        private PrefixCity city;

        public String getStreet() {
            return street;
        }

        public void setStreet(final String street) {
            this.street = street;
        }

        public PrefixCity getCity() {
            return city;
        }

        public void setCity(final PrefixCity city) {
            this.city = city;
        }
    }

    public static class PrefixCity {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static class PrefixPet {
        private String label;
        private PrefixCity toy;

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }

        public PrefixCity getToy() {
            return toy;
        }

        public void setToy(final PrefixCity toy) {
            this.toy = toy;
        }
    }

    private static Stream<Arguments> invalidCacheDeclarations() {
        return Stream.of(Arguments.of(NegativeCacheLifetimeDao.class, UnsupportedOperationException.class, "maxLiveTimeMillis"),
                Arguments.of(NegativeCacheIdleDao.class, UnsupportedOperationException.class, "maxIdleTimeMillis"),
                Arguments.of(NegativeCacheMinSizeDao.class, UnsupportedOperationException.class, "minSize"),
                Arguments.of(NegativeCacheMaxSizeDao.class, UnsupportedOperationException.class, "maxSize"),
                Arguments.of(ReversedCacheSizeDao.class, UnsupportedOperationException.class, "minSize"),
                Arguments.of(CachedStreamDao.class, UnsupportedOperationException.class, "not cacheable"),
                Arguments.of(TypeCachedMutableDao.class, UnsupportedOperationException.class, "Cache is only supported for Cacheable DAOs"),
                Arguments.of(TypeRefreshedMutableDao.class, UnsupportedOperationException.class, "Cache is only supported for Cacheable DAOs"),
                Arguments.of(CacheConfiguredMutableDao.class, UnsupportedOperationException.class, "Cache is only supported for Cacheable DAOs"),
                Arguments.of(CachedMutableDao.class, UnsupportedOperationException.class, "methods declared in Cacheable DAOs"),
                Arguments.of(RefreshedMutableDao.class, UnsupportedOperationException.class, "methods declared in Cacheable DAOs"),
                Arguments.of(RefreshWithoutCacheDao.class, UnsupportedOperationException.class, "none of them is annotated with @CacheResult"),
                // op = update/largeUpdate on a plain SELECT used to be ignored: the method ran as a query and returned a column value.
                Arguments.of(UpdateOperationOnSelectDao.class, UnsupportedOperationException.class,
                        "The SELECT statement of method: " + UpdateOperationOnSelectDao.class.getName().replace('$', '.')
                                + ".count is not supported by the specified queryOperation: update"),
                Arguments.of(LargeUpdateOperationOnSelectDao.class, UnsupportedOperationException.class,
                        "is not supported by the specified queryOperation: largeUpdate"),
                Arguments.of(UpdateOperationOnReadOnlyCteDao.class, UnsupportedOperationException.class,
                        "is not supported by the specified queryOperation: update"),
                Arguments.of(UpdateOperationOnSelectForUpdateDao.class, UnsupportedOperationException.class,
                        "is not supported by the specified queryOperation: update"),
                // "into" only in a string literal, a comment or a quoted name is no INTO token: still a plain read.
                Arguments.of(UpdateOperationOnSelectMentioningIntoDao.class, UnsupportedOperationException.class,
                        "is not supported by the specified queryOperation: update"));
    }

    // A SELECT that may write data keeps running as a query whatever its declared operation, so it is not rejected:
    // a data-modifying CTE, a DB2/H2 data-change delta table and SELECT ... INTO (SqlParser does not accept the first three as a
    // read). Round 16 review: SqlParser accepts MySQL's trailing INTO (SELECT ... FROM t WHERE ... INTO @v) as a read, so such a
    // method, accepted before the removed SQL scanner, failed DAO creation: an INTO token keeps it running as before.
    @ParameterizedTest(name = "{0}")
    @MethodSource("updateOperationOnSelectsThatMayWrite")
    void createDao_updateOperationOnSelectThatMayWrite_isNotRejected(final Class<? extends DaoBase> daoType) {
        final DataSource dataSource = mock(DataSource.class);
        assertDoesNotThrow(() -> JdbcUtil.createDao(daoType, dataSource));
        verifyNoInteractions(dataSource);
    }

    private static Stream<Arguments> updateOperationOnSelectsThatMayWrite() {
        return Stream.of(Arguments.of(UpdateOperationOnDataModifyingCteDao.class), Arguments.of(UpdateOperationOnDeltaTableDao.class),
                Arguments.of(UpdateOperationOnSelectIntoDao.class), Arguments.of(UpdateOperationOnTrailingSelectIntoDao.class));
    }

    interface UpdateOperationOnSelectDao extends CrudDao<Record, Long, UpdateOperationOnSelectDao> {
        @Query(value = "SELECT COUNT(*) FROM validation_record", op = QueryOperation.update)
        int count() throws SQLException;
    }

    interface LargeUpdateOperationOnSelectDao extends CrudDao<Record, Long, LargeUpdateOperationOnSelectDao> {
        @Query(value = "SELECT COUNT(*) FROM validation_record", op = QueryOperation.largeUpdate)
        long count() throws SQLException;
    }

    interface UpdateOperationOnReadOnlyCteDao extends CrudDao<Record, Long, UpdateOperationOnReadOnlyCteDao> {
        @Query(value = "WITH t AS (SELECT id FROM validation_record) SELECT COUNT(*) FROM t", op = QueryOperation.update)
        int count() throws SQLException;
    }

    interface UpdateOperationOnSelectForUpdateDao extends CrudDao<Record, Long, UpdateOperationOnSelectForUpdateDao> {
        @Query(value = "SELECT id FROM validation_record WHERE id = ? FOR UPDATE", op = QueryOperation.update)
        int lock(long id) throws SQLException;
    }

    interface UpdateOperationOnDataModifyingCteDao extends CrudDao<Record, Long, UpdateOperationOnDataModifyingCteDao> {
        @Query(value = "WITH changed AS (UPDATE validation_record SET name = 'x' RETURNING id) SELECT COUNT(*) FROM changed", op = QueryOperation.update)
        int touch() throws SQLException;
    }

    interface UpdateOperationOnDeltaTableDao extends CrudDao<Record, Long, UpdateOperationOnDeltaTableDao> {
        @Query(value = "SELECT COUNT(*) FROM FINAL TABLE (UPDATE validation_record SET name = 'x')", op = QueryOperation.update)
        int touch() throws SQLException;
    }

    interface UpdateOperationOnSelectIntoDao extends CrudDao<Record, Long, UpdateOperationOnSelectIntoDao> {
        @Query(value = "SELECT id INTO validation_archive FROM validation_record", op = QueryOperation.update)
        int archive() throws SQLException;
    }

    interface UpdateOperationOnSelectMentioningIntoDao extends CrudDao<Record, Long, UpdateOperationOnSelectMentioningIntoDao> {
        @Query(value = "SELECT COUNT(*) /* into */ FROM validation_record WHERE name = 'into' AND \"into\" IS NULL", op = QueryOperation.update)
        int count() throws SQLException;
    }

    interface UpdateOperationOnTrailingSelectIntoDao extends CrudDao<Record, Long, UpdateOperationOnTrailingSelectIntoDao> {
        @Query(value = "SELECT name FROM validation_record WHERE id = 1 INTO @last_name", op = QueryOperation.update)
        int remember() throws SQLException;
    }

    @CacheResult(enabled = true, filter = "get")
    interface TypeCachedMutableDao extends CrudDao<Record, Long, TypeCachedMutableDao> {
    }

    @RefreshCache(filter = "update")
    interface TypeRefreshedMutableDao extends CrudDao<Record, Long, TypeRefreshedMutableDao> {
    }

    @com.landawn.abacus.jdbc.annotation.Cache
    interface CacheConfiguredMutableDao extends CrudDao<Record, Long, CacheConfiguredMutableDao> {
    }

    interface CachedMutableDao extends CrudDao<Record, Long, CachedMutableDao> {
        @CacheResult(enabled = true)
        @Query("SELECT name FROM validation_record WHERE id = ?")
        String findValue(long id) throws SQLException;
    }

    interface RefreshedMutableDao extends CrudDao<Record, Long, RefreshedMutableDao> {
        @RefreshCache
        @Query("UPDATE validation_record SET name = ?")
        int updateValues(String value) throws SQLException;
    }

    interface NegativeCacheLifetimeDao extends NonUpdateCrudDao<Record, Long, NegativeCacheLifetimeDao> {
        @CacheResult(enabled = true, maxLiveTimeMillis = -1)
        default String findValue() {
            return "value";
        }
    }

    interface NegativeCacheIdleDao extends NonUpdateCrudDao<Record, Long, NegativeCacheIdleDao> {
        @CacheResult(enabled = true, maxIdleTimeMillis = -1)
        default String findValue() {
            return "value";
        }
    }

    interface NegativeCacheMinSizeDao extends NonUpdateCrudDao<Record, Long, NegativeCacheMinSizeDao> {
        @CacheResult(enabled = true, minSize = -1)
        default List<String> findValues() {
            return List.of();
        }
    }

    interface NegativeCacheMaxSizeDao extends NonUpdateCrudDao<Record, Long, NegativeCacheMaxSizeDao> {
        @CacheResult(enabled = true, maxSize = -1)
        default List<String> findValues() {
            return List.of();
        }
    }

    interface ReversedCacheSizeDao extends NonUpdateCrudDao<Record, Long, ReversedCacheSizeDao> {
        @CacheResult(enabled = true, minSize = 2, maxSize = 1)
        default List<String> findValues() {
            return List.of();
        }
    }

    interface CachedStreamDao extends NonUpdateCrudDao<Record, Long, CachedStreamDao> {
        @CacheResult(enabled = true)
        default com.landawn.abacus.util.stream.Stream<String> findValues() {
            return com.landawn.abacus.util.stream.Stream.empty();
        }
    }

    interface RefreshWithoutCacheDao extends NonUpdateCrudDao<Record, Long, RefreshWithoutCacheDao> {
        @RefreshCache
        default int updateValue() {
            return 1;
        }
    }

    interface EmptySqlDao extends CrudDao<Record, Long, EmptySqlDao> {
        @Query
        int read() throws SQLException;
    }

    interface SemicolonOnlyDao extends CrudDao<Record, Long, SemicolonOnlyDao> {
        @Query("  ;  ")
        int read() throws SQLException;
    }

    interface BothSqlSourcesDao extends CrudDao<Record, Long, BothSqlSourcesDao> {
        @Query(value = "SELECT 1", id = "read")
        int read() throws SQLException;
    }

    interface InvalidSqlIdDao extends CrudDao<Record, Long, InvalidSqlIdDao> {
        @Query(id = "invalid-id")
        int read() throws SQLException;
    }

    interface MissingSqlIdDao extends CrudDao<Record, Long, MissingSqlIdDao> {
        @Query(id = "missingSql")
        int read() throws SQLException;
    }

    interface MissingQueryDao extends CrudDao<Record, Long, MissingQueryDao> {
        int read() throws SQLException;
    }

    interface JavaOptionalIntDao extends CrudDao<Record, Long, JavaOptionalIntDao> {
        @Query("SELECT id FROM validation_record")
        java.util.OptionalInt read() throws SQLException;
    }

    interface JavaOptionalLongDao extends CrudDao<Record, Long, JavaOptionalLongDao> {
        @Query("SELECT id FROM validation_record")
        java.util.OptionalLong read() throws SQLException;
    }

    interface JavaOptionalDoubleDao extends CrudDao<Record, Long, JavaOptionalDoubleDao> {
        @Query("SELECT id FROM validation_record")
        java.util.OptionalDouble read() throws SQLException;
    }

    interface JavaOptionalDao extends CrudDao<Record, Long, JavaOptionalDao> {
        @Query("SELECT id FROM validation_record")
        java.util.Optional<Long> read() throws SQLException;
    }

    interface JdkStreamDao extends CrudDao<Record, Long, JdkStreamDao> {
        @Query("SELECT id FROM validation_record")
        java.util.stream.Stream<Long> read() throws SQLException;
    }

    interface JdkIntStreamDao extends CrudDao<Record, Long, JdkIntStreamDao> {
        @Query("SELECT id FROM validation_record")
        java.util.stream.IntStream read() throws SQLException;
    }

    interface IteratorDao extends CrudDao<Record, Long, IteratorDao> {
        @Query("SELECT id FROM validation_record")
        java.util.Iterator<Long> read() throws SQLException;
    }

    interface AbacusIntStreamDao extends CrudDao<Record, Long, AbacusIntStreamDao> {
        @Query("SELECT id FROM validation_record")
        com.landawn.abacus.util.stream.IntStream read() throws SQLException;
    }

    interface SeqDao extends CrudDao<Record, Long, SeqDao> {
        @Query("SELECT id FROM validation_record")
        com.landawn.abacus.util.Seq<Long, SQLException> read() throws SQLException;
    }

    interface StreamThrowsUncheckedSqlDao extends CrudDao<Record, Long, StreamThrowsUncheckedSqlDao> {
        @Query("SELECT id FROM validation_record")
        com.landawn.abacus.util.stream.Stream<Long> read() throws UncheckedSQLException;
    }

    interface StreamThrowsSqlDao extends CrudDao<Record, Long, StreamThrowsSqlDao> {
        @Query("SELECT id FROM validation_record")
        com.landawn.abacus.util.stream.Stream<Long> read() throws SQLException;
    }

    interface InsertOnReadOnlyDao extends ReadOnlyDao<Record, InsertOnReadOnlyDao> {
        @Query("INSERT INTO validation_record (id) VALUES (?)")
        void add(long id) throws SQLException;
    }

    interface DeleteOnNonUpdateDao extends UncheckedNonUpdateDao<Record, DeleteOnNonUpdateDao> {
        @Query("DELETE FROM validation_record WHERE id = :id")
        int remove(@Bind("id") long id);
    }

    interface UnboundScalarDao extends CrudDao<Record, Long, UnboundScalarDao> {
        @Query("SELECT id FROM validation_record WHERE id = :id")
        Long read(long id) throws SQLException;
    }

    interface PartiallyBoundDao extends CrudDao<Record, Long, PartiallyBoundDao> {
        // The error must identify the method argument even when a preceding fragment takes no JDBC position.
        @Query("SELECT {column} FROM validation_record WHERE id = :id AND code = :code")
        Long read(@SqlFragment("column") String column, @Bind("id") long id, int code) throws SQLException;
    }

    interface PositionalBindDao extends CrudDao<Record, Long, PositionalBindDao> {
        @Query("SELECT id FROM validation_record WHERE id = ?")
        Long read(@Bind("id") long id) throws SQLException;
    }

    // A fragment supplies SQL text. A second @Bind on it used to be silently ignored when another
    // argument supplied that name or the driver did not need an IN parameter at all.
    interface BoundFragmentDao extends CrudDao<Record, Long, BoundFragmentDao> {
        @Query("SELECT {column} FROM validation_record WHERE id = :id")
        Long read(@Bind("id") @SqlFragment("column") String column, @Bind("id") long id) throws SQLException;
    }

    interface BoundFragmentListDao extends CrudDao<Record, Long, BoundFragmentListDao> {
        @Query("SELECT {columns} FROM validation_record WHERE id = :id")
        Record read(@Bind("id") long id, @SqlFragmentList("columns") @Bind("id") String[] columns) throws SQLException;
    }

    interface BoundProcedureFragmentDao extends CrudDao<Record, Long, BoundProcedureFragmentDao> {
        @Query(value = "call {proc}()", procedure = true)
        void invoke(@SqlFragment("proc") @Bind("p") String proc) throws SQLException;
    }

    interface BlankDynamicNameDao extends CrudDao<Record, Long, BlankDynamicNameDao> {
        @Query(value = "SELECT id FROM validation_record WHERE {condition}", fragmentsContainNamedParameters = true)
        Long read(@SqlFragment("condition") String condition, @Bind("  ") long id) throws SQLException;
    }

    interface BlankDynamicNamesDao extends CrudDao<Record, Long, BlankDynamicNamesDao> {
        @Query(value = "SELECT id FROM validation_record WHERE id = :id AND {condition}", fragmentsContainNamedParameters = true)
        Long read(@Bind("id") long id, @SqlFragment("condition") String condition, @Bind(" \t") int value) throws SQLException;
    }

    interface SingleBindListDao extends CrudDao<Record, Long, SingleBindListDao> {
        @Query(value = "SELECT id FROM validation_record WHERE id IN ({ids})", collectionAsSingleParameter = true)
        List<Long> read(@BindList("ids") List<Long> ids) throws SQLException;
    }

    interface MapperNotLastDao extends CrudDao<Record, Long, MapperNotLastDao> {
        @Query("SELECT id FROM validation_record WHERE id = ?")
        List<Long> read(Jdbc.RowMapper<Long> mapper, long id) throws SQLException;
    }

    interface FilterNotLastDao extends CrudDao<Record, Long, FilterNotLastDao> {
        @Query("SELECT id FROM validation_record WHERE id = ?")
        List<Long> read(Jdbc.RowFilter filter, long id) throws SQLException;
    }

    interface MultipleFiltersDao extends CrudDao<Record, Long, MultipleFiltersDao> {
        @Query("SELECT id FROM validation_record")
        List<Long> read(Jdbc.RowFilter first, Jdbc.RowFilter second) throws SQLException;
    }

    interface FilterWithoutMapperDao extends CrudDao<Record, Long, FilterWithoutMapperDao> {
        @Query("SELECT id FROM validation_record")
        List<Long> read(Jdbc.RowFilter filter) throws SQLException;
    }

    interface FilterAndExtractorDao extends CrudDao<Record, Long, FilterAndExtractorDao> {
        @Query("SELECT id FROM validation_record")
        List<Long> read(Jdbc.BiRowFilter filter, Jdbc.BiResultExtractor<List<Long>> extractor) throws SQLException;
    }

    interface FilterAndMapperDao extends CrudDao<Record, Long, FilterAndMapperDao> {
        @Query(value = "SELECT id FROM validation_record", op = QueryOperation.findFirst)
        List<Long> read(Jdbc.BiRowFilter filter, Jdbc.BiRowMapper<List<Long>> mapper) throws SQLException;
    }

    interface MapperWrongOperationDao extends CrudDao<Record, Long, MapperWrongOperationDao> {
        @Query(value = "SELECT id FROM validation_record", op = QueryOperation.query)
        Dataset read(Jdbc.RowMapper<Long> mapper) throws SQLException;
    }

    interface ExtractorWrongOperationDao extends CrudDao<Record, Long, ExtractorWrongOperationDao> {
        @Query(value = "SELECT id FROM validation_record", op = QueryOperation.list)
        List<Long> read(Jdbc.ResultExtractor<List<Long>> extractor) throws SQLException;
    }

    interface ArrayFragmentDao extends CrudDao<Record, Long, ArrayFragmentDao> {
        @Query("SELECT {columns} FROM validation_record")
        List<Long> read(@SqlFragment("columns") String[] columns) throws SQLException;
    }

    interface ScalarFragmentListDao extends CrudDao<Record, Long, ScalarFragmentListDao> {
        @Query("SELECT {columns} FROM validation_record")
        List<Long> read(@SqlFragmentList("columns") String columns) throws SQLException;
    }

    interface ScalarBindListDao extends CrudDao<Record, Long, ScalarBindListDao> {
        @Query("SELECT id FROM validation_record WHERE id IN ({ids})")
        List<Long> read(@BindList("ids") long ids) throws SQLException;
    }

    interface NamedBindListDao extends CrudDao<Record, Long, NamedBindListDao> {
        @Query("SELECT id FROM validation_record WHERE id > :id AND id IN ({ids})")
        List<Long> read(@Bind("id") long id, @BindList("ids") List<Long> ids) throws SQLException;
    }

    interface MissingFragmentDao extends CrudDao<Record, Long, MissingFragmentDao> {
        @Query("SELECT id FROM validation_record")
        List<Long> read(@SqlFragment("missing") String fragment) throws SQLException;
    }

    interface SingleParameterCountDao extends CrudDao<Record, Long, SingleParameterCountDao> {
        @Query(value = "SELECT id FROM validation_record WHERE id = ? OR id = ?", collectionAsSingleParameter = true)
        List<Long> read(long first, long second) throws SQLException;
    }

    interface OutWithoutProcedureDao extends CrudDao<Record, Long, OutWithoutProcedureDao> {
        @Query("SELECT id FROM validation_record")
        @OutParameter(position = 1, sqlType = Types.BIGINT)
        List<Long> read() throws SQLException;
    }

    interface OutWithoutLocationDao extends CrudDao<Record, Long, OutWithoutLocationDao> {
        @Query(value = "{call read_id(?)}", procedure = true)
        @OutParameter(sqlType = Types.BIGINT)
        int read() throws SQLException;
    }

    interface OutWithBothLocationsDao extends CrudDao<Record, Long, OutWithBothLocationsDao> {
        @Query(value = "{call read_id(?)}", procedure = true)
        @OutParameter(name = "id", position = 1, sqlType = Types.BIGINT)
        int read() throws SQLException;
    }

    interface MultipleResultsWithoutProcedureDao extends CrudDao<Record, Long, MultipleResultsWithoutProcedureDao> {
        @Query(value = "SELECT id FROM validation_record", op = QueryOperation.listAll)
        List<List<Long>> read() throws SQLException;
    }

    interface BatchLongSizeDao extends CrudDao<Record, Long, BatchLongSizeDao> {
        @Query(value = "UPDATE validation_record SET name = ?", batch = true)
        int rename(List<String> names, long size) throws SQLException;
    }

    interface BatchScalarWithSizeDao extends CrudDao<Record, Long, BatchScalarWithSizeDao> {
        @Query(value = "UPDATE validation_record SET name = ?", batch = true)
        int rename(String name, int size) throws SQLException;
    }

    interface SingleBatchBoxedSizeDao extends CrudDao<Record, Long, SingleBatchBoxedSizeDao> {
        @Query(value = "UPDATE validation_record SET name = ?", batch = true, collectionAsSingleParameter = true)
        int rename(List<String> names, Integer size) throws SQLException;
    }

    interface ProcedureEntityArgDao extends CrudDao<Record, Long, ProcedureEntityArgDao> {
        @Query(value = "{call save_record(?)}", procedure = true)
        void saveRecord(Record record) throws SQLException;
    }

    interface BatchScalarDao extends CrudDao<Record, Long, BatchScalarDao> {
        @Query(value = "UPDATE validation_record SET name = ?", batch = true)
        int updateName(String name) throws SQLException;
    }

    interface BatchSelectDao extends CrudDao<Record, Long, BatchSelectDao> {
        @Query(value = "SELECT name FROM validation_record WHERE id = ?", batch = true)
        List<String> namesOf(List<Long> ids) throws SQLException;
    }

    interface BatchProcedureQueryDao extends CrudDao<Record, Long, BatchProcedureQueryDao> {
        @Query(value = "{call find_names(?)}", procedure = true, batch = true, op = QueryOperation.list)
        List<String> namesOf(List<Long> ids) throws SQLException;
    }

    interface MappedUnknownKeyDao extends CrudDao<Record, Long, MappedUnknownKeyDao> {
        @Query("SELECT * FROM validation_record")
        @MappedByKey("missing")
        Map<Long, Record> read() throws SQLException;
    }

    interface MappedWrongOperationDao extends CrudDao<Record, Long, MappedWrongOperationDao> {
        @Query(value = "SELECT * FROM validation_record", op = QueryOperation.findFirst)
        @MappedByKey("id")
        Map<Long, Record> read() throws SQLException;
    }

    interface MappedAbstractMapDao extends CrudDao<Record, Long, MappedAbstractMapDao> {
        @Query("SELECT * FROM validation_record")
        @MappedByKey(value = "id", mapClass = java.util.AbstractMap.class)
        Map<Long, Record> read() throws SQLException;
    }

    interface MappedWildcardKeyDao extends CrudDao<Record, Long, MappedWildcardKeyDao> {
        @Query("SELECT * FROM validation_record")
        @MappedByKey("id")
        Map<? extends Number, Record> read() throws SQLException;
    }

    interface MappedCompositeMergeDao extends CrudDao<Record, Long, MappedCompositeMergeDao> {
        @Query("SELECT * FROM validation_record")
        @MappedByKey("id")
        @MergedById("id, name")
        Map<Long, Record> read() throws SQLException;
    }

    interface MappedWrongReturnDao extends CrudDao<Record, Long, MappedWrongReturnDao> {
        @Query("SELECT * FROM validation_record")
        @MappedByKey("id")
        List<Record> read() throws SQLException;
    }

    interface MappedWrongKeyTypeDao extends CrudDao<Record, Long, MappedWrongKeyTypeDao> {
        @Query("SELECT * FROM validation_record")
        @MappedByKey("id")
        Map<String, Record> read() throws SQLException;
    }

    interface MappedWrongValueTypeDao extends CrudDao<Record, Long, MappedWrongValueTypeDao> {
        @Query("SELECT * FROM validation_record")
        @MappedByKey("id")
        Map<Long, String> read() throws SQLException;
    }

    interface MappedWildcardValueTypeDao extends CrudDao<Record, Long, MappedWildcardValueTypeDao> {
        @Query("SELECT * FROM validation_record")
        @MappedByKey("id")
        Map<Long, ? super Record> read() throws SQLException;
    }

    interface ConflictingMergeKeyDao extends CrudDao<Record, Long, ConflictingMergeKeyDao> {
        @Query("SELECT * FROM validation_record")
        @MappedByKey("id")
        @MergedById("name")
        Map<Long, Record> read() throws SQLException;
    }

    interface MergedUnknownKeyDao extends CrudDao<Record, Long, MergedUnknownKeyDao> {
        @Query("SELECT * FROM validation_record")
        @MergedById("missing")
        List<Record> read() throws SQLException;
    }

    interface MergedWrongOperationDao extends CrudDao<Record, Long, MergedWrongOperationDao> {
        @Query(value = "SELECT * FROM validation_record", op = QueryOperation.query)
        @MergedById("id")
        Dataset read() throws SQLException;
    }

    interface MergedWrongReturnDao extends CrudDao<Record, Long, MergedWrongReturnDao> {
        @Query("SELECT * FROM validation_record")
        @MergedById("id")
        List<String> read() throws SQLException;
    }

    interface MergedWildcardReturnDao extends CrudDao<Record, Long, MergedWildcardReturnDao> {
        @Query("SELECT * FROM validation_record")
        @MergedById("id")
        List<? extends Record> read() throws SQLException;
    }

    interface PrefixWildcardReturnDao extends CrudDao<Record, Long, PrefixWildcardReturnDao> {
        @Query("SELECT * FROM validation_record")
        @PrefixFieldMapping("r=record")
        List<? extends Record> read() throws SQLException;
    }

    interface NullableFindFirstDao extends CrudDao<Record, Long, NullableFindFirstDao> {
        @Query(value = "SELECT id FROM validation_record", op = QueryOperation.findFirst)
        Nullable<Long> read() throws SQLException;
    }

    interface StreamWrongOperationDao extends CrudDao<Record, Long, StreamWrongOperationDao> {
        @Query(value = "SELECT id FROM validation_record", op = QueryOperation.queryForSingle)
        com.landawn.abacus.util.stream.Stream<Long> read();
    }

    interface DatasetWrongOperationDao extends CrudDao<Record, Long, DatasetWrongOperationDao> {
        @Query(value = "SELECT id FROM validation_record", op = QueryOperation.queryForSingle)
        Dataset read() throws SQLException;
    }

    interface OptionalWrongOperationDao extends CrudDao<Record, Long, OptionalWrongOperationDao> {
        @Query(value = "SELECT id FROM validation_record", op = QueryOperation.update)
        Optional<Long> read() throws SQLException;
    }

    interface PrefixOptionalListDao extends CrudDao<Record, Long, PrefixOptionalListDao> {
        @Query(value = "SELECT * FROM validation_record", op = QueryOperation.list)
        @PrefixFieldMapping("n=name")
        Optional<Record> read() throws SQLException;
    }

    interface PrefixOptionalQueryDao extends CrudDao<Record, Long, PrefixOptionalQueryDao> {
        @Query(value = "SELECT * FROM validation_record", op = QueryOperation.query)
        @PrefixFieldMapping("n=name")
        Optional<Record> read() throws SQLException;
    }

    interface PrefixOptionalStreamDao extends CrudDao<Record, Long, PrefixOptionalStreamDao> {
        @Query(value = "SELECT * FROM validation_record", op = QueryOperation.stream)
        @PrefixFieldMapping("n=name")
        Optional<Record> read() throws SQLException;
    }

    interface NullableWrongOperationDao extends CrudDao<Record, Long, NullableWrongOperationDao> {
        @Query(value = "SELECT id FROM validation_record", op = QueryOperation.update)
        Nullable<Long> read() throws SQLException;
    }

    interface ScalarQueryOperationDao extends CrudDao<Record, Long, ScalarQueryOperationDao> {
        @Query(value = "SELECT id FROM validation_record", op = QueryOperation.query)
        Long read() throws SQLException;
    }

    interface ProcedureScalarOutputsDao extends CrudDao<Record, Long, ProcedureScalarOutputsDao> {
        @Query(value = "{call sample(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        int read() throws SQLException;
    }

    interface ProcedureRawTupleDao extends CrudDao<Record, Long, ProcedureRawTupleDao> {
        @Query(value = "{call sample(?)}", procedure = true, op = QueryOperation.query)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        com.landawn.abacus.util.Tuple.Tuple2 read() throws SQLException;
    }

    interface ProcedureListAllRawNestedDao extends CrudDao<Record, Long, ProcedureListAllRawNestedDao> {
        @Query(value = "{call sample()}", procedure = true, op = QueryOperation.listAll)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        com.landawn.abacus.util.Tuple.Tuple2<List<List>, Jdbc.OutParamResult> read() throws SQLException;
    }

    interface ProcedureListAllRawListDao extends CrudDao<Record, Long, ProcedureListAllRawListDao> {
        @Query(value = "{call sample()}", procedure = true, op = QueryOperation.listAll)
        List<List> read() throws SQLException;
    }

    interface ProcedureQueryAllInvalidTupleListDao extends CrudDao<Record, Long, ProcedureQueryAllInvalidTupleListDao> {
        @Query(value = "{call sample()}", procedure = true, op = QueryOperation.queryAll)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> read() throws SQLException;
    }

    interface ProcedureQueryAllInvalidListDao extends CrudDao<Record, Long, ProcedureQueryAllInvalidListDao> {
        @Query(value = "{call sample()}", procedure = true, op = QueryOperation.queryAll)
        List<String> read() throws SQLException;
    }

    interface ProcedureStreamAllWrongReturnDao extends CrudDao<Record, Long, ProcedureStreamAllWrongReturnDao> {
        @Query(value = "{call sample()}", procedure = true, op = QueryOperation.streamAll)
        List<Dataset> read() throws SQLException;
    }

    interface ProcedureStreamAllWrongElementDao extends CrudDao<Record, Long, ProcedureStreamAllWrongElementDao> {
        @Query(value = "{call sample()}", procedure = true, op = QueryOperation.streamAll)
        com.landawn.abacus.util.stream.Stream<String> read();
    }

    interface GenericEntityDao<T> extends com.landawn.abacus.jdbc.dao.Dao<T, GenericEntityDao<T>> {
    }

    interface GenericIdDao<T> extends CrudDao<Record, T, GenericIdDao<T>> {
    }

    public record WithoutId(String name) {
    }

    public record Line(@Id long orderNumber, @Id int lineNumber, String description) {
    }

    public record IncompleteKey(long orderNumber) {
    }

    interface MapIdDao extends CrudDao<Record, Map<String, Long>, MapIdDao> {
    }

    interface NoIdDao extends CrudDao<WithoutId, Long, NoIdDao> {
    }

    interface WrongIdTypeDao extends CrudDao<Record, String, WrongIdTypeDao> {
    }

    public record BeanKeyRow(@Id IncompleteKey key, String label) {
    }

    public record EntityKeyRow(@Id EntityId key, String label) {
    }

    public record DatedRow(@Id GregorianCalendar stamp, String label) {
    }

    interface SingleBeanIdDao extends CrudDao<BeanKeyRow, IncompleteKey, SingleBeanIdDao> {
    }

    interface SingleEntityIdDao extends CrudDao<EntityKeyRow, EntityId, SingleEntityIdDao> {
    }

    interface CalendarIdDao extends CrudDao<DatedRow, Calendar, CalendarIdDao> {
    }

    interface ScalarCompositeIdDao extends CrudDao<Line, Long, ScalarCompositeIdDao> {
    }

    interface IncompleteIdDao extends CrudDao<Line, IncompleteKey, IncompleteIdDao> {
    }

    interface ImplicitFragmentDao extends CrudDao<Record, Long, ImplicitFragmentDao> {
        @Query("SELECT id FROM validation_record WHERE {condition}")
        long read(@SqlFragment String condition) throws SQLException;
    }

    interface MultipleFragmentDao extends CrudDao<Record, Long, MultipleFragmentDao> {
        @Query("SELECT id FROM validation_record WHERE id IN ({ids})")
        List<Long> read(@SqlFragmentList("ids") @BindList("ids") List<Long> ids) throws SQLException;
    }

    interface WhitespaceFragmentDao extends CrudDao<Record, Long, WhitespaceFragmentDao> {
        @Query("SELECT id FROM validation_record WHERE {condition}")
        long read(@SqlFragment(" ") String condition) throws SQLException;
    }

    interface EmptyBracesDao extends CrudDao<Record, Long, EmptyBracesDao> {
        @Query("SELECT id FROM validation_record WHERE id IN ({ids})")
        List<Long> read(@BindList("{}") List<Long> ids) throws SQLException;
    }

    interface BlankBracesDao extends CrudDao<Record, Long, BlankBracesDao> {
        @Query("SELECT {columns} FROM validation_record")
        List<Long> read(@SqlFragmentList("{  }") List<String> columns) throws SQLException;
    }

    interface NullScriptDao extends CrudDao<Record, Long, NullScriptDao> {
        @SqlScript
        String lookup = null;
    }

    interface NonStringScriptDao extends CrudDao<Record, Long, NonStringScriptDao> {
        @SqlScript
        int lookup = 1;
    }

    interface InstanceScriptDao extends CrudDao<Record, Long, InstanceScriptDao> {
        class Scripts {
            @SqlScript
            final String lookup = "SELECT 1";
        }
    }

    interface MutableScriptDao extends CrudDao<Record, Long, MutableScriptDao> {
        class Scripts {
            @SqlScript
            static String lookup = "SELECT 1";
        }
    }

    interface SpacedScriptIdDao extends CrudDao<Record, Long, SpacedScriptIdDao> {
        @SqlScript(id = "find record")
        String lookup = "SELECT 1";
    }

    interface InstanceHandlerDao extends CrudDao<Record, Long, InstanceHandlerDao> {
        class Handlers {
            final Jdbc.Handler<Object> audit = new Jdbc.Handler<>() {
            };
        }
    }

    interface MutableHandlerDao extends CrudDao<Record, Long, MutableHandlerDao> {
        class Handlers {
            static Jdbc.Handler<Object> audit = new Jdbc.Handler<>() {
            };
        }
    }

    interface NullHandlerDao extends CrudDao<Record, Long, NullHandlerDao> {
        Jdbc.Handler<Object> handler = null;
    }

    interface DuplicateHandlerDao extends CrudDao<Record, Long, DuplicateHandlerDao> {
        Jdbc.Handler<Object> audit = new Jdbc.Handler<>() {
        };

        interface LocalHandlers {
            Jdbc.Handler<Object> audit = new Jdbc.Handler<>() {
            };
        }
    }

    interface JoinWithoutMappingDao extends com.landawn.abacus.jdbc.dao.Dao<PrefixOwner, JoinWithoutMappingDao>,
            com.landawn.abacus.jdbc.dao.JoinEntityHelper<PrefixOwner, JoinWithoutMappingDao> {
    }

    interface PrefixScalarDao extends CrudDao<PrefixOwner, Long, PrefixScalarDao> {
        @Query(value = "SELECT name FROM prefix_owner", op = QueryOperation.queryForSingle)
        @PrefixFieldMapping("a=address")
        Optional<String> read() throws SQLException;
    }

    interface PrefixWithoutColumnMappingDao extends CrudDao<PrefixOwner, Long, PrefixWithoutColumnMappingDao> {
        @Query("SELECT id, name FROM prefix_owner")
        @PrefixFieldMapping("a=address")
        @FetchColumnByEntityClass(false)
        Dataset read() throws SQLException;
    }

    interface InsertWithoutIdDao extends com.landawn.abacus.jdbc.dao.Dao<WithoutId, InsertWithoutIdDao> {
        @Query("INSERT INTO validation_record (name) VALUES (?)")
        long insertName(String name) throws SQLException;
    }

    interface DeleteReturningStringDao extends CrudDao<Record, Long, DeleteReturningStringDao> {
        @Query("DELETE FROM validation_record WHERE id = ?")
        String remove(long id) throws SQLException;
    }

    interface BothSqlExceptionTypesDao extends CrudDao<Record, Long, BothSqlExceptionTypesDao> {
        @Query("SELECT id FROM validation_record")
        Long read() throws SQLException, UncheckedSQLException;
    }

    interface FetchColumnOnUpdateDao extends CrudDao<Record, Long, FetchColumnOnUpdateDao> {
        @FetchColumnByEntityClass
        @Query(value = "DELETE FROM validation_record", op = QueryOperation.update)
        Dataset deleteAll() throws SQLException;
    }

    interface MissingMappedKeyDao extends ReadOnlyDao<WithoutId, MissingMappedKeyDao> {
        @MappedByKey
        @Query("SELECT name FROM validation_record")
        Map<String, WithoutId> read() throws SQLException;
    }

    interface InvalidExplicitUpdateDao extends CrudDao<Record, Long, InvalidExplicitUpdateDao> {
        @Query(value = "UPDATE validation_record SET name = 'x'", op = QueryOperation.update)
        String rename() throws SQLException;
    }

    interface TransactionalLocalDao extends CrudDao<Record, Long, TransactionalLocalDao> {
        @Transactional
        @NonDBOperation
        default String label() {
            return "test";
        }
    }

    @SqlSource("conflict.xml")
    interface ConflictingSqlSourceDao extends CrudDao<Record, Long, ConflictingSqlSourceDao> {
    }

    interface ConflictingScriptDao extends CrudDao<Record, Long, ConflictingScriptDao> {
        @SqlScript
        String lookup = "SELECT 2";
    }

    interface DuplicateSqlScriptDao extends CrudDao<Record, Long, DuplicateSqlScriptDao> {
        @SqlScript(id = "duplicate")
        String first = "SELECT 1";
        @SqlScript(id = "duplicate")
        String second = "SELECT 2";
    }

    interface InvalidSqlScriptIdDao extends CrudDao<Record, Long, InvalidSqlScriptIdDao> {
        @SqlScript(id = "invalid-id")
        String invalid = "SELECT 1";
        @SqlScript
        String valid = "SELECT 2";
    }

    interface JoinWithoutSubEntityDao extends com.landawn.abacus.jdbc.dao.Dao<Record, JoinWithoutSubEntityDao>,
            com.landawn.abacus.jdbc.dao.JoinEntityHelper<Record, JoinWithoutSubEntityDao> {
    }

    @com.landawn.abacus.jdbc.annotation.Cache(capacity = -1)
    interface InvalidCacheCapacityDao extends NonUpdateCrudDao<Record, Long, InvalidCacheCapacityDao> {
    }

    @com.landawn.abacus.jdbc.annotation.Cache(evictDelayMillis = -1)
    interface InvalidEvictionDelayDao extends NonUpdateCrudDao<Record, Long, InvalidEvictionDelayDao> {
    }

    interface MultipleSqlWrongLastParameterDao extends CrudDao<Record, Long, MultipleSqlWrongLastParameterDao> {
        @Query({ "SELECT 1", "SELECT 2" })
        default int read(final int index) {
            return index;
        }
    }

    interface MultipleSqlAbstractDao extends CrudDao<Record, Long, MultipleSqlAbstractDao> {
        @Query({ "SELECT 1", "SELECT 2" })
        int read() throws SQLException;
    }

    interface MultipleSqlWithoutVarargsDao extends CrudDao<Record, Long, MultipleSqlWithoutVarargsDao> {
        @Query({ "SELECT 1", "SELECT 2" })
        default int read() {
            return 0;
        }
    }

    @Table("validation_record")
    public static class Record {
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
