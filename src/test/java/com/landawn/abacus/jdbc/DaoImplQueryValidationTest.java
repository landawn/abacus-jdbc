package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.GregorianCalendar;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.sql.DataSource;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.RecordDao;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.BindList;
import com.landawn.abacus.jdbc.annotation.Cache;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.annotation.FetchColumnByEntityClass;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.MappedByKey;
import com.landawn.abacus.jdbc.annotation.MergedById;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;
import com.landawn.abacus.jdbc.annotation.OutParameter;
import com.landawn.abacus.jdbc.annotation.PerfLog;
import com.landawn.abacus.jdbc.annotation.PrefixFieldMapping;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.SqlFragmentList;
import com.landawn.abacus.jdbc.annotation.SqlLogEnabled;
import com.landawn.abacus.jdbc.annotation.SqlScript;
import com.landawn.abacus.jdbc.annotation.SqlSource;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.jdbc.dao.JoinEntityHelper;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SqlMapper;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Seid;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.u.Nullable;
import com.landawn.abacus.util.u.Optional;

public class DaoImplQueryValidationTest extends TestBase {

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

    // The counterpart of the Positional*Dao rejections: bound once as a single value, a Map needs no parameter names.
    @Test
    void createDao_positionalSqlWithMapAsSingleParameter_isAccepted() {
        final DataSource dataSource = mock(DataSource.class);
        assertDoesNotThrow(() -> JdbcUtil.createDao(PositionalSingleValueMapDao.class, dataSource));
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

    /** Re-declares the three public methods of {@code Object} a proxy answers itself, as an interface may do to document them. */
    interface DescribedDao {
        @Override
        String toString();

        @Override
        int hashCode();

        @Override
        boolean equals(Object other);
    }

    interface ObjectMethodsCheckedDao extends CrudDao<Record, Long, ObjectMethodsCheckedDao>, DescribedDao {
    }

    interface ObjectMethodsUncheckedDao extends UncheckedCrudDao<Record, Long, ObjectMethodsUncheckedDao>, DescribedDao {
        @Override
        String toString();
    }

    @ParameterizedTest
    @ValueSource(classes = { ObjectMethodsCheckedDao.class, ObjectMethodsUncheckedDao.class })
    void createDao_interfaceRedeclaringObjectMethods_isCreatedAndTheProxyAnswersThem(final Class<? extends DaoBase> daoType) {
        final DataSource source = mock(DataSource.class);
        final Object dao = JdbcUtil.createDao(daoType, source);
        final DescribedDao described = (DescribedDao) dao;

        assertTrue(described.toString().startsWith(daoType.getSimpleName() + "Proxy@"), described::toString);
        assertEquals(System.identityHashCode(dao), described.hashCode());
        assertTrue(described.equals(dao));
        assertFalse(described.equals(JdbcUtil.createDao(daoType, mock(DataSource.class))));
        assertFalse(described.equals(null));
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
                Arguments.of(BlankScriptDao.class, IllegalArgumentException.class, "BlankScriptDao.lookup in Dao class"),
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
                // A sole unannotated bean, Map, EntityId or record supplies values by name, which positional SQL does not have.
                Arguments.of(PositionalBeanDao.class, UnsupportedOperationException.class, "requires @Query with named parameters"),
                Arguments.of(PositionalMapDao.class, UnsupportedOperationException.class, "requires @Query with named parameters"),
                Arguments.of(PositionalEntityIdDao.class, UnsupportedOperationException.class, "requires @Query with named parameters"),
                Arguments.of(PositionalRecordDao.class, UnsupportedOperationException.class, "requires @Query with named parameters"),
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
                Arguments.of(MissingCacheConstructorDao.class, IllegalArgumentException.class, "must declare a constructor (int capacity, long evictDelay)"),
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

    // A Dataset method applies an entry naming a property of the entity class (see DaoImplAnnotatedResultTest).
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

    interface PositionalBeanDao extends CrudDao<Record, Long, PositionalBeanDao> {
        @Query("SELECT id FROM validation_record WHERE id = ?")
        Long read(Record probe) throws SQLException;
    }

    interface PositionalMapDao extends CrudDao<Record, Long, PositionalMapDao> {
        @Query("SELECT id FROM validation_record WHERE id = ?")
        Long read(Map<String, Object> probe) throws SQLException;
    }

    interface PositionalEntityIdDao extends CrudDao<Record, Long, PositionalEntityIdDao> {
        @Query("SELECT id FROM validation_record WHERE id = ?")
        Long read(EntityId id) throws SQLException;
    }

    record PositionalKey(long id) {
    }

    interface PositionalRecordDao extends CrudDao<Record, Long, PositionalRecordDao> {
        @Query("SELECT id FROM validation_record WHERE id = ?")
        Long read(PositionalKey key) throws SQLException;
    }

    interface PositionalSingleValueMapDao extends CrudDao<Record, Long, PositionalSingleValueMapDao> {
        @Query(value = "SELECT id FROM validation_record WHERE name = ?", collectionAsSingleParameter = true)
        Long read(Map<String, Object> value) throws SQLException;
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

    interface BlankScriptDao extends CrudDao<Record, Long, BlankScriptDao> {
        @SqlScript
        String lookup = " ";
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

    public static final class NoCapacityConstructorCache implements Jdbc.DaoCache {
        public NoCapacityConstructorCache(final String unused) {
        }

        @Override
        public Object get(final String defaultCacheKey, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return null;
        }

        @Override
        public boolean put(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return false;
        }

        @Override
        public boolean put(final String defaultCacheKey, final Object result, final long liveTime, final long maxIdleTime, final Object daoProxy,
                final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return false;
        }

        @Override
        public void update(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
        }
    }

    @Cache(impl = NoCapacityConstructorCache.class)
    @CacheResult(enabled = true)
    interface MissingCacheConstructorDao extends UncheckedNonUpdateDao<Record, MissingCacheConstructorDao> {
        default String findName() {
            return "never-created";
        }
    }

    // ---- Paginate argument validation order ----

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

    @Nested
    class PaginateSelectionOrderTests extends DaoImplAnnotatedQueryTestSupport {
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
    }

    @Nested
    class PaginateOverloadArgumentOrderTests {
        private static final String NULL_CONDITION = "Condition for \"paginate\" cannot be null";

        private java.sql.Connection keepAlive;
        private RecordDao dao;

        @BeforeEach
        void openDatabase() throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:paginate_order_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            keepAlive = source.getConnection();
            try (var statement = keepAlive.createStatement()) {
                statement.execute("CREATE TABLE coverage_record (id BIGINT PRIMARY KEY, name VARCHAR(32), score INT)");
                statement.execute("INSERT INTO coverage_record (id) VALUES (1), (2), (3)");
            }
            dao = JdbcUtil.createDao(RecordDao.class, source);
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            try (var statement = keepAlive.createStatement()) {
                statement.execute("DROP ALL OBJECTS");
            } finally {
                keepAlive.close();
            }
        }

        private List<Executable> everyOverload(final Condition cond, final int pageSize, final Jdbc.BiParametersSetter<PreparedQuery, ?> setter,
                final boolean nullExtractor) {
            @SuppressWarnings({ "unchecked", "rawtypes" })
            final Jdbc.BiParametersSetter<PreparedQuery, Object> any = (Jdbc.BiParametersSetter) setter;
            @SuppressWarnings({ "unchecked", "rawtypes" })
            final Jdbc.BiParametersSetter<PreparedQuery, Dataset> pages = (Jdbc.BiParametersSetter) setter;
            final Jdbc.ResultExtractor<Object> extractor = nullExtractor ? null : rs -> null;
            final Jdbc.BiResultExtractor<Object> biExtractor = nullExtractor ? null : (rs, labels) -> null;
            final List<String> names = List.of("id");
            return List.of(() -> dao.paginate(cond, pageSize, pages), () -> dao.paginate(cond, pageSize, any, extractor),
                    () -> dao.paginate(cond, pageSize, any, biExtractor), () -> dao.paginate(names, cond, pageSize, pages),
                    () -> dao.paginate(names, cond, pageSize, any, extractor), () -> dao.paginate(names, cond, pageSize, any, biExtractor));
        }

        @Test
        void aNullConditionIsReportedBeforeTheOtherPageArguments() {
            for (final Executable call : everyOverload(null, 0, null, true)) {
                assertEquals(NULL_CONDITION, assertThrows(IllegalArgumentException.class, call).getMessage());
            }
            for (final Executable call : everyOverload(null, 2, (q, previous) -> {
            }, false)) {
                assertEquals(NULL_CONDITION, assertThrows(IllegalArgumentException.class, call).getMessage());
            }
        }

        @Test
        void theRemainingArgumentsAreStillCheckedBeforeTheOrderOfTheCondition() {
            final Condition unordered = Filters.eq("id", 1L);
            for (final Executable call : everyOverload(unordered, 0, (q, previous) -> {
            }, false)) {
                assertTrue(assertThrows(IllegalArgumentException.class, call).getMessage().contains("pageSize"));
            }
            for (final Executable call : everyOverload(unordered, 2, (q, previous) -> {
            }, false)) {
                assertTrue(assertThrows(IllegalArgumentException.class, call).getMessage().contains("must have \"orderBy\""));
            }
        }
    }

    // ---- Stream projection validation with deferred dialect ----

    @Table("projection_node")
    public static class ProjectionNode {
        @Id
        private Long id;
        private String name;
        private ProjectionNode parent;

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

        public ProjectionNode getParent() {
            return parent;
        }

        public void setParent(final ProjectionNode parent) {
            this.parent = parent;
        }
    }

    public interface ProjectionNodeDao extends CrudDao<ProjectionNode, Long, ProjectionNodeDao> {
    }

    @Nested
    class StreamProjectionValidationTests {
        private java.sql.Connection keepAlive;
        private DataSource source;
        private ProjectionNodeDao dao;

        @BeforeEach
        void openDatabase() throws SQLException {
            final JdbcDataSource h2 = new JdbcDataSource();
            h2.setURL("jdbc:h2:mem:stream_projection_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            keepAlive = h2.getConnection();
            try (var statement = keepAlive.createStatement()) {
                statement.execute("CREATE TABLE projection_node (id BIGINT PRIMARY KEY, name VARCHAR(32))");
                statement.execute("INSERT INTO projection_node (id, name) VALUES (1, 'a'), (2, 'b')");
            }
            source = spy(h2);
            dao = JdbcUtil.createDao(ProjectionNodeDao.class, source);
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            try (var statement = keepAlive.createStatement()) {
                statement.execute("DROP ALL OBJECTS");
            } finally {
                keepAlive.close();
            }
        }

        @Test
        void aRejectedProjectionFailsWhenADeferredStreamIsCreated() throws SQLException {
            final List<String> projection = List.of("id", "parent");
            assertThrows(IllegalArgumentException.class, () -> dao.stream(projection, Filters.expr("id > 0")));
            for (final Condition deferred : List.of(Filters.expr("id > 0 -- note\n AND id < 9"),
                    Filters.and(Filters.eq("name", "a"), Filters.expr("id > 0 /* x */")))) {
                final var failure = assertThrows(IllegalArgumentException.class, () -> dao.stream(projection, deferred));
                assertTrue(failure.getMessage().contains("parent"), failure.getMessage());
                assertThrows(IllegalArgumentException.class, () -> dao.stream(projection, deferred, rs -> rs.getLong(1)));
            }
            verify(source, times(0)).getConnection();
        }

        @Test
        void aValidProjectionStillDefersTheConditionUntilTheFirstRead() throws SQLException {
            final Condition deferred = Filters.expr("id > 0 -- note\n AND id < 2");
            try (var rows = dao.stream(List.of("id", "name"), deferred)) {
                verify(source, times(0)).getConnection();
                final List<ProjectionNode> nodes = rows.toList();
                assertEquals(1, nodes.size());
                assertEquals("a", nodes.get(0).getName());
            }
            try (var ids = dao.stream(List.of("name"), deferred, rs -> rs.getString(1))) {
                assertEquals(List.of("a"), ids.toList());
            }
        }
    }

    // ---- Internal createQueryFunctionByMethod dispatch coverage ----

    interface DispatchBag extends Collection<String> {
    }

    public static class DispatchEntity {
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

    interface DispatchProbe {
        String scalarQuery(int id);

        Optional<Long> optionalUpdate();

        Nullable<Long> nullableUpdate();

        Tuple2<List<List<String>>, Jdbc.OutParamResult> listAllRowFilter(Jdbc.RowFilter filter, Jdbc.RowMapper<String> mapper);

        Tuple2<List<List<String>>, Jdbc.OutParamResult> listAllRow(Jdbc.RowMapper<String> mapper);

        Tuple2<List<List<String>>, Jdbc.OutParamResult> listAllBiFilter(Jdbc.BiRowFilter filter, Jdbc.BiRowMapper<String> mapper);

        Tuple2<List<List<String>>, Jdbc.OutParamResult> listAllBi(Jdbc.BiRowMapper<String> mapper);

        Tuple2<List<List<String>>, Jdbc.OutParamResult> listAllBadLast(String name);

        List<List<String>> listAllRowsFilter(Jdbc.RowFilter filter, Jdbc.RowMapper<String> mapper);

        List<List<String>> listAllRows(Jdbc.RowMapper<String> mapper);

        List<List<String>> listAllRowsBiFilter(Jdbc.BiRowFilter filter, Jdbc.BiRowMapper<String> mapper);

        List<List<String>> listAllRowsBi(Jdbc.BiRowMapper<String> mapper);

        List<List<String>> listAllRowsBad(String name);

        Tuple2<String, Jdbc.OutParamResult> queryAllBadTuple();

        Tuple2<List<Dataset>, Jdbc.OutParamResult> queryAllExtractor(Jdbc.ResultExtractor<Dataset> extractor);

        Tuple2<List<Dataset>, Jdbc.OutParamResult> queryAllBiExtractor(Jdbc.BiResultExtractor<Dataset> extractor);

        Tuple2<List<Dataset>, Jdbc.OutParamResult> queryAllBadExtractor(String name);

        List<Dataset> queryAllListExtractor(Jdbc.ResultExtractor<Dataset> extractor);

        List<Dataset> queryAllListBiExtractor(Jdbc.BiResultExtractor<Dataset> extractor);

        List<Dataset> queryAllListBad(String name);

        com.landawn.abacus.util.stream.Stream<Dataset> streamAllExtractor(Jdbc.ResultExtractor<Dataset> extractor);

        com.landawn.abacus.util.stream.Stream<Dataset> streamAllBiExtractor(Jdbc.BiResultExtractor<Dataset> extractor);

        com.landawn.abacus.util.stream.Stream<Dataset> streamAllBad(String name);

        Tuple2<List<String>, Jdbc.OutParamResult> listOutFilter(Jdbc.RowFilter filter, Jdbc.RowMapper<String> mapper);

        Tuple2<List<String>, Jdbc.OutParamResult> listOut(Jdbc.RowMapper<String> mapper);

        Tuple2<List<String>, Jdbc.OutParamResult> listOutBiFilter(Jdbc.BiRowFilter filter, Jdbc.BiRowMapper<String> mapper);

        Tuple2<List<String>, Jdbc.OutParamResult> listOutBi(Jdbc.BiRowMapper<String> mapper);

        Tuple2<Dataset, Jdbc.OutParamResult> queryOut(Jdbc.ResultExtractor<Dataset> extractor);

        Tuple2<Dataset, Jdbc.OutParamResult> queryOutBi(Jdbc.BiResultExtractor<Dataset> extractor);

        Tuple2<List<String>, Jdbc.OutParamResult> listOutBad(String name);

        Tuple2<?, Jdbc.OutParamResult> listOutWild();

        @MappedByKey("id")
        List<String> rowsWithKey(Jdbc.RowMapper<String> mapper);

        List<String> rowsBadOp(Jdbc.RowMapper<String> mapper);

        List<String> rowsFilterBadOp(Jdbc.RowFilter filter, Jdbc.RowMapper<String> mapper);

        Dataset rowsFilterDatasetBadOp(Jdbc.RowFilter filter, Jdbc.RowMapper<String> mapper);

        List<String> rowsFilter(Jdbc.RowFilter filter, Jdbc.RowMapper<String> mapper);

        List<String> rows(Jdbc.RowMapper<String> mapper);

        List<String> listValuedRow(Jdbc.RowMapper<List<String>> mapper);

        List<List<String>> listValuedRows(Jdbc.RowMapper<List<String>> mapper);

        List<? extends Number> wildcardRows(Jdbc.BiRowMapper<Long> mapper);

        List<Number> wildcardMapper(Jdbc.BiRowMapper<? extends Number> mapper);

        @SuppressWarnings("rawtypes")
        List rawRows(Jdbc.RowMapper<String> mapper);

        @SuppressWarnings("rawtypes")
        List<String> mappedRows(Jdbc.RowMapper mapper);

        Optional<String> findOnlyOneFilter(Jdbc.RowFilter filter, Jdbc.RowMapper<String> mapper);

        Optional<String> findOnlyOneMapped(Jdbc.RowMapper<String> mapper);

        Optional<String> findFirstFilter(Jdbc.RowFilter filter, Jdbc.RowMapper<String> mapper);

        Optional<String> findFirstMapped(Jdbc.RowMapper<String> mapper);

        com.landawn.abacus.util.stream.Stream<String> streamFilter(Jdbc.RowFilter filter, Jdbc.RowMapper<String> mapper);

        com.landawn.abacus.util.stream.Stream<String> streamMapped(Jdbc.RowMapper<String> mapper);

        Nullable<String> nullableMapper(Jdbc.RowMapper<String> mapper);

        String onlyOneFilter(Jdbc.RowFilter filter, Jdbc.RowMapper<String> mapper);

        String onlyOneMapped(Jdbc.RowMapper<String> mapper);

        String firstFilter(Jdbc.RowFilter filter, Jdbc.RowMapper<String> mapper);

        String firstMapped(Jdbc.RowMapper<String> mapper);

        List<String> biRowsFilter(Jdbc.BiRowFilter filter, Jdbc.BiRowMapper<String> mapper);

        List<String> biRows(Jdbc.BiRowMapper<String> mapper);

        Optional<String> biFindOnlyOneFilter(Jdbc.BiRowFilter filter, Jdbc.BiRowMapper<String> mapper);

        Optional<String> biFindOnlyOne(Jdbc.BiRowMapper<String> mapper);

        Optional<String> biFindFirstFilter(Jdbc.BiRowFilter filter, Jdbc.BiRowMapper<String> mapper);

        Optional<String> biFindFirst(Jdbc.BiRowMapper<String> mapper);

        com.landawn.abacus.util.stream.Stream<String> biStreamFilter(Jdbc.BiRowFilter filter, Jdbc.BiRowMapper<String> mapper);

        com.landawn.abacus.util.stream.Stream<String> biStream(Jdbc.BiRowMapper<String> mapper);

        Nullable<String> biNullable(Jdbc.BiRowMapper<String> mapper);

        String biOnlyOneFilter(Jdbc.BiRowFilter filter, Jdbc.BiRowMapper<String> mapper);

        String biOnlyOne(Jdbc.BiRowMapper<String> mapper);

        String biFirstFilter(Jdbc.BiRowFilter filter, Jdbc.BiRowMapper<String> mapper);

        String biFirst(Jdbc.BiRowMapper<String> mapper);

        String extractorBadOp(Jdbc.ResultExtractor<String> extractor);

        String extractorMismatch(Jdbc.ResultExtractor<List<String>> extractor);

        String biExtractor(Jdbc.BiResultExtractor<String> extractor);

        @MappedByKey("missing")
        Map<Long, DispatchEntity> mappedMissing();

        String mergedBad();

        boolean notExistsActive();

        Optional<String> queryForUniqueValue();

        Optional<String> queryForSingleValue();

        @SuppressWarnings("rawtypes")
        List rawList();
    }

    record Dispatch(String name, QueryOperation operation, boolean procedure, boolean hasMapper, boolean hasFilter, String mappedByKey,
            List<String> mergedByIds, Map<String, String> prefix, Class<? extends Throwable> errorType, String messagePart, String expectedCall) {

        static Dispatch error(final String name, final QueryOperation operation, final boolean procedure, final boolean hasMapper, final boolean hasFilter,
                final Class<? extends Throwable> errorType, final String messagePart) {
            return new Dispatch(name, operation, procedure, hasMapper, hasFilter, "", List.of(), Map.of(), errorType, messagePart, null);
        }

        static Dispatch error(final String name, final QueryOperation operation, final boolean procedure, final boolean hasMapper, final boolean hasFilter,
                final String mappedByKey, final List<String> mergedByIds, final Map<String, String> prefix, final Class<? extends Throwable> errorType,
                final String messagePart) {
            return new Dispatch(name, operation, procedure, hasMapper, hasFilter, mappedByKey, mergedByIds, prefix, errorType, messagePart, null);
        }

        static Dispatch call(final String name, final QueryOperation operation, final boolean procedure, final boolean hasMapper, final boolean hasFilter,
                final String expectedCall) {
            return new Dispatch(name, operation, procedure, hasMapper, hasFilter, "", List.of(), Map.of(), null, null, expectedCall);
        }

        Class<?>[] parameterTypes() throws NoSuchMethodException {
            for (final Method method : DispatchProbe.class.getDeclaredMethods()) {
                if (method.getName().equals(name)) {
                    return method.getParameterTypes();
                }
            }
            throw new NoSuchMethodException(name);
        }

        @Override
        public String toString() {
            return name;
        }
    }

    @Nested
    class QueryDispatchCoverageTests {
        private static final Method FACTORY = factory();

        @ParameterizedTest(name = "{0}")
        @MethodSource("dispatches")
        void createQueryFunctionByMethod_coversDispatchThePublicApiRejects(final Dispatch dispatch) throws Throwable {
            final Method method = DispatchProbe.class.getDeclaredMethod(dispatch.name(), dispatch.parameterTypes());
            final Throwable failure = invokeFactory(method, dispatch);

            if (dispatch.errorType() != null) {
                assertTrue(dispatch.errorType().isInstance(failure), () -> dispatch.name() + " threw " + failure);
                if (dispatch.messagePart() != null && failure != null) {
                    assertTrue(failure.getMessage() != null && failure.getMessage().contains(dispatch.messagePart()), failure::getMessage);
                }
                return;
            }

            if (failure != null) {
                throw failure;
            }
        }

        @Test
        void toDeclaredCollectionType_returnsTheCollectionWhenItIsNotAnImmutableWrapper() throws Exception {
            final Method method = DaoImpl.class.getDeclaredMethod("toDeclaredCollectionType", Collection.class, Class.class);
            method.setAccessible(true);
            final ArrayList<String> values = new ArrayList<>(List.of("a"));

            assertSame(values, method.invoke(null, values, DispatchBag.class));
        }

        private static Throwable invokeFactory(final Method method, final Dispatch dispatch) throws Throwable {
            try {
                final Object function = FACTORY.invoke(null, DispatchEntity.class, method, Map.of(), dispatch.mappedByKey(), dispatch.mergedByIds(),
                        dispatch.prefix(), false, dispatch.hasMapper(), dispatch.hasFilter(), dispatch.operation(), dispatch.procedure(),
                        DispatchProbe.class.getName() + "." + method.getName());
                if (dispatch.errorType() != null) {
                    return null;
                }
                @SuppressWarnings("unchecked")
                final Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException> queryFunction = (Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException>) function;
                final List<String> calls = new ArrayList<>();
                final CallableQuery query = mock(CallableQuery.class, withSettings().defaultAnswer(invocation -> {
                    final Method invoked = invocation.getMethod();
                    if (invoked.getDeclaringClass() == Object.class) {
                        return Answers.RETURNS_DEFAULTS.answer(invocation);
                    }
                    calls.add(invoked.getName());
                    final Class<?> returnType = invoked.getReturnType();
                    if (com.landawn.abacus.util.stream.Stream.class.isAssignableFrom(returnType)) {
                        return com.landawn.abacus.util.stream.Stream.empty();
                    }
                    if (returnType == Optional.class) {
                        return Optional.empty();
                    }
                    if (returnType == boolean.class) {
                        return false;
                    }
                    if (returnType == int.class) {
                        return 0;
                    }
                    if (returnType == long.class) {
                        return 0L;
                    }
                    return null;
                }));

                final Object result = queryFunction.apply(query, arguments(method));
                if (method.getReturnType() == String.class && dispatch.hasMapper()) {
                    assertNull(result);
                }

                if (dispatch.expectedCall() != null) {
                    assertTrue(calls.contains(dispatch.expectedCall()), () -> method.getName() + " called " + calls);
                }
                return null;
            } catch (final InvocationTargetException wrapping) {
                return wrapping.getCause();
            }
        }

        private static Object[] arguments(final Method method) {
            final Class<?>[] types = method.getParameterTypes();
            final Object[] args = new Object[types.length];
            for (int i = 0; i < types.length; i++) {
                final Class<?> type = types[i];
                if (Jdbc.RowFilter.class.isAssignableFrom(type)) {
                    args[i] = (Jdbc.RowFilter) resultSet -> true;
                } else if (Jdbc.BiRowFilter.class.isAssignableFrom(type)) {
                    args[i] = (Jdbc.BiRowFilter) (resultSet, labels) -> true;
                } else if (Jdbc.RowMapper.class.isAssignableFrom(type)) {
                    args[i] = (Jdbc.RowMapper<Object>) resultSet -> null;
                } else if (Jdbc.BiRowMapper.class.isAssignableFrom(type)) {
                    args[i] = (Jdbc.BiRowMapper<Object>) (resultSet, labels) -> null;
                } else if (Jdbc.ResultExtractor.class.isAssignableFrom(type)) {
                    args[i] = (Jdbc.ResultExtractor<Object>) resultSet -> null;
                } else if (Jdbc.BiResultExtractor.class.isAssignableFrom(type)) {
                    args[i] = (Jdbc.BiResultExtractor<Object>) (resultSet, labels) -> null;
                } else if (type == int.class) {
                    args[i] = 1;
                }
            }
            return args;
        }

        private static Method factory() {
            try {
                final Method method = DaoImpl.class.getDeclaredMethod("createQueryFunctionByMethod", Class.class, Method.class, Map.class, String.class,
                        List.class, Map.class, boolean.class, boolean.class, boolean.class, QueryOperation.class, boolean.class, String.class);
                method.setAccessible(true);
                return method;
            } catch (final NoSuchMethodException e) {
                throw new IllegalStateException(e);
            }
        }

        static Stream<Dispatch> dispatches() {
            final Class<UnsupportedOperationException> unsupported = UnsupportedOperationException.class;
            final Class<IllegalArgumentException> illegal = IllegalArgumentException.class;
            return Stream.of(Dispatch.error("scalarQuery", QueryOperation.query, false, false, false, unsupported, "not supported"),
                    Dispatch.error("optionalUpdate", QueryOperation.update, false, false, false, unsupported, "not supported"),
                    Dispatch.error("nullableUpdate", QueryOperation.update, false, false, false, unsupported, "not supported"),
                    Dispatch.call("listAllRowFilter", QueryOperation.listAll, true, true, true, "listAllResultSetsAndGetOutParameters"),
                    Dispatch.call("listAllRow", QueryOperation.listAll, true, true, false, "listAllResultSetsAndGetOutParameters"),
                    Dispatch.call("listAllBiFilter", QueryOperation.listAll, true, true, true, "listAllResultSetsAndGetOutParameters"),
                    Dispatch.call("listAllBi", QueryOperation.listAll, true, true, false, "listAllResultSetsAndGetOutParameters"),
                    Dispatch.error("listAllBadLast", QueryOperation.listAll, true, true, false, unsupported, "last parameter type"),
                    Dispatch.call("listAllRowsFilter", QueryOperation.listAll, true, true, true, "listAllResultSets"),
                    Dispatch.call("listAllRows", QueryOperation.listAll, true, true, false, "listAllResultSets"),
                    Dispatch.call("listAllRowsBiFilter", QueryOperation.listAll, true, true, true, "listAllResultSets"),
                    Dispatch.call("listAllRowsBi", QueryOperation.listAll, true, true, false, "listAllResultSets"),
                    Dispatch.error("listAllRowsBad", QueryOperation.listAll, true, true, false, unsupported, "last parameter type"),
                    Dispatch.error("queryAllBadTuple", QueryOperation.queryAll, true, false, false, unsupported, "not supported"),
                    Dispatch.call("queryAllExtractor", QueryOperation.queryAll, true, true, false, "queryAllResultSetsAndGetOutParameters"),
                    Dispatch.call("queryAllBiExtractor", QueryOperation.queryAll, true, true, false, "queryAllResultSetsAndGetOutParameters"),
                    Dispatch.error("queryAllBadExtractor", QueryOperation.queryAll, true, true, false, unsupported, "last parameter type"),
                    Dispatch.call("queryAllListExtractor", QueryOperation.queryAll, true, true, false, "queryAllResultSets"),
                    Dispatch.call("queryAllListBiExtractor", QueryOperation.queryAll, true, true, false, "queryAllResultSets"),
                    Dispatch.error("queryAllListBad", QueryOperation.queryAll, true, true, false, unsupported, "last parameter type"),
                    Dispatch.call("streamAllExtractor", QueryOperation.streamAll, true, true, false, "streamAllResultSets"),
                    Dispatch.call("streamAllBiExtractor", QueryOperation.streamAll, true, true, false, "streamAllResultSets"),
                    Dispatch.error("streamAllBad", QueryOperation.streamAll, true, true, false, unsupported, "last parameter type"),
                    Dispatch.call("listOutFilter", QueryOperation.list, true, true, true, "listAndGetOutParameters"),
                    Dispatch.call("listOut", QueryOperation.list, true, true, false, "listAndGetOutParameters"),
                    Dispatch.call("listOutBiFilter", QueryOperation.list, true, true, true, "listAndGetOutParameters"),
                    Dispatch.call("listOutBi", QueryOperation.list, true, true, false, "listAndGetOutParameters"),
                    Dispatch.call("queryOut", QueryOperation.query, true, true, false, "queryAndGetOutParameters"),
                    Dispatch.call("queryOutBi", QueryOperation.query, true, true, false, "queryAndGetOutParameters"),
                    Dispatch.error("listOutBad", QueryOperation.list, true, true, false, unsupported, "last parameter type"),
                    Dispatch.error("listOutWild", QueryOperation.list, true, false, false, unsupported, "not supported"),
                    Dispatch.error("rowsWithKey", QueryOperation.list, false, true, false, "id", List.of(), Map.of(), unsupported, "not supported"),
                    Dispatch.error("rowsBadOp", QueryOperation.update, false, true, false, unsupported, "not supported"),
                    Dispatch.error("rowsFilterBadOp", QueryOperation.queryAll, false, true, true, unsupported, "not supported by queryOperation: queryAll"),
                    Dispatch.error("rowsFilterDatasetBadOp", QueryOperation.query, false, true, true, unsupported, "RowFilter"),
                    Dispatch.call("rowsFilter", QueryOperation.list, false, true, true, "list"),
                    Dispatch.call("rows", QueryOperation.list, false, true, false, "list"),
                    Dispatch.call("listValuedRow", QueryOperation.DEFAULT, false, true, false, "findFirst"),
                    Dispatch.call("listValuedRows", QueryOperation.DEFAULT, false, true, false, "list"),
                    Dispatch.call("wildcardRows", QueryOperation.DEFAULT, false, true, false, "list"),
                    Dispatch.call("wildcardMapper", QueryOperation.DEFAULT, false, true, false, "list"),
                    Dispatch.call("rawRows", QueryOperation.DEFAULT, false, true, false, "list"),
                    Dispatch.call("mappedRows", QueryOperation.DEFAULT, false, true, false, "list"),
                    Dispatch.call("findOnlyOneFilter", QueryOperation.findOnlyOne, false, true, true, "stream"),
                    Dispatch.call("findOnlyOneMapped", QueryOperation.findOnlyOne, false, true, false, "findOnlyOne"),
                    Dispatch.call("findFirstFilter", QueryOperation.findFirst, false, true, true, "stream"),
                    Dispatch.call("findFirstMapped", QueryOperation.findFirst, false, true, false, "findFirst"),
                    Dispatch.call("streamFilter", QueryOperation.stream, false, true, true, "stream"),
                    Dispatch.call("streamMapped", QueryOperation.stream, false, true, false, "stream"),
                    Dispatch.error("nullableMapper", QueryOperation.DEFAULT, false, true, false, unsupported, "can't be"),
                    Dispatch.call("onlyOneFilter", QueryOperation.findOnlyOne, false, true, true, "stream"),
                    Dispatch.call("onlyOneMapped", QueryOperation.findOnlyOne, false, true, false, "findOnlyOne"),
                    Dispatch.call("firstFilter", QueryOperation.findFirst, false, true, true, "stream"),
                    Dispatch.call("firstMapped", QueryOperation.findFirst, false, true, false, "findFirst"),
                    Dispatch.call("biRowsFilter", QueryOperation.list, false, true, true, "list"),
                    Dispatch.call("biRows", QueryOperation.list, false, true, false, "list"),
                    Dispatch.call("biFindOnlyOneFilter", QueryOperation.findOnlyOne, false, true, true, "stream"),
                    Dispatch.call("biFindOnlyOne", QueryOperation.findOnlyOne, false, true, false, "findOnlyOne"),
                    Dispatch.call("biFindFirstFilter", QueryOperation.findFirst, false, true, true, "stream"),
                    Dispatch.call("biFindFirst", QueryOperation.findFirst, false, true, false, "findFirst"),
                    Dispatch.call("biStreamFilter", QueryOperation.stream, false, true, true, "stream"),
                    Dispatch.call("biStream", QueryOperation.stream, false, true, false, "stream"),
                    Dispatch.error("biNullable", QueryOperation.DEFAULT, false, true, false, unsupported, "can't be"),
                    Dispatch.call("biOnlyOneFilter", QueryOperation.findOnlyOne, false, true, true, "stream"),
                    Dispatch.call("biOnlyOne", QueryOperation.findOnlyOne, false, true, false, "findOnlyOne"),
                    Dispatch.call("biFirstFilter", QueryOperation.findFirst, false, true, true, "stream"),
                    Dispatch.call("biFirst", QueryOperation.findFirst, false, true, false, "findFirst"),
                    Dispatch.error("extractorBadOp", QueryOperation.findFirst, false, true, false, unsupported, "not supported"),
                    Dispatch.error("extractorMismatch", QueryOperation.query, false, true, false, unsupported, "not assignable"),
                    Dispatch.call("biExtractor", QueryOperation.query, false, true, false, "query"),
                    Dispatch.error("mappedMissing", QueryOperation.DEFAULT, false, false, false, "missing", List.of(), Map.of(), illegal, "No property found"),
                    Dispatch.error("mergedBad", QueryOperation.DEFAULT, false, false, false, "", List.of("id"), Map.of(), unsupported, "MergedById"),
                    Dispatch.call("notExistsActive", QueryOperation.DEFAULT, false, false, false, "notExists"),
                    Dispatch.call("queryForUniqueValue", QueryOperation.queryForUnique, false, false, false, "queryForUniqueNonNull"),
                    Dispatch.call("queryForSingleValue", QueryOperation.queryForSingle, false, false, false, "queryForSingleNonNull"),
                    Dispatch.error("rawList", QueryOperation.list, false, false, false, unsupported, "can't be resolved"));
        }
    }

    // ---- Comprehensive annotation, fragment, @Bind, @NonDBOperation, @Transactional, and ID validation ----

    public static class ValAddress {
        private String city;

        public String getCity() {
            return city;
        }

        public void setCity(final String city) {
            this.city = city;
        }
    }

    @Table("val_item")
    public static class ValidationItem {
        @Id
        private Long id;
        private String name;
        private String code;
        private ValAddress address;
        private ValAddress billing;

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

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public ValAddress getAddress() {
            return address;
        }

        public void setAddress(final ValAddress address) {
            this.address = address;
        }

        public ValAddress getBilling() {
            return billing;
        }

        public void setBilling(final ValAddress billing) {
            this.billing = billing;
        }
    }

    @Table("val_comp")
    public static class CompositeValEntity {
        @Id
        private Long tenantId;
        @Id
        private Long itemId;
        private String val;

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getItemId() {
            return itemId;
        }

        public void setItemId(final Long itemId) {
            this.itemId = itemId;
        }

        public String getVal() {
            return val;
        }

        public void setVal(final String val) {
            this.val = val;
        }
    }

    public enum ValPlainEnum {
        A, B
    }

    @Table("val_enum_item")
    public static class ValEnumStatusItem {
        @Id
        private Long id;
        private ValPlainEnum status;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public ValPlainEnum getStatus() {
            return status;
        }

        public void setStatus(final ValPlainEnum status) {
            this.status = status;
        }
    }

    public static class NonBeanCustomEntityId implements EntityId {
        @Override
        public String entityName() {
            return "val_comp";
        }

        @Override
        public <T> T get(final String propName) {
            return null;
        }

        @Override
        public int getInt(final String propName) {
            return 0;
        }

        @Override
        public long getLong(final String propName) {
            return 0;
        }

        @Override
        public <T> T get(final String propName, final Class<? extends T> targetType) {
            return null;
        }

        @Override
        public boolean containsKey(final String propName) {
            return false;
        }

        @Override
        public Set<String> keySet() {
            return Set.of();
        }

        @Override
        public Set<Map.Entry<String, Object>> entrySet() {
            return Set.of();
        }

        @Override
        public int size() {
            return 0;
        }

        @Override
        public boolean isEmpty() {
            return true;
        }
    }

    public static class BeanShapedCustomEntityId extends NonBeanCustomEntityId {
        private Long tenantId;
        private Long itemId;

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getItemId() {
            return itemId;
        }

        public void setItemId(final Long itemId) {
            this.itemId = itemId;
        }
    }

    public static final class ValNoopHandler implements Jdbc.Handler<Object> {
    }

    public static final class IncompatibleStringHandler implements Jdbc.Handler<String> {
    }

    interface BlankPrefixIntDao extends Dao<ValidationItem, BlankPrefixIntDao> {
        @PrefixFieldMapping(" ")
        @Query("SELECT COUNT(*) FROM val_item")
        int countAll() throws SQLException;
    }

    interface CommaOnlyPrefixDao extends Dao<ValidationItem, CommaOnlyPrefixDao> {
        @PrefixFieldMapping(",,,")
        @Query("SELECT * FROM val_item")
        List<ValidationItem> listAll() throws SQLException;
    }

    interface EmptyPrefixKeyDao extends Dao<ValidationItem, EmptyPrefixKeyDao> {
        @PrefixFieldMapping("=address")
        @Query("SELECT * FROM val_item")
        List<ValidationItem> listAll() throws SQLException;
    }

    interface DottedPrefixKeyDao extends Dao<ValidationItem, DottedPrefixKeyDao> {
        @PrefixFieldMapping("a.b=address")
        @Query("SELECT * FROM val_item")
        List<ValidationItem> listAll() throws SQLException;
    }

    interface DuplicatePrefixKeyDao extends Dao<ValidationItem, DuplicatePrefixKeyDao> {
        @PrefixFieldMapping("a=address, a=billing")
        @Query("SELECT * FROM val_item")
        List<ValidationItem> listAll() throws SQLException;
    }

    interface DuplicateOverwrittenBadPrefixDao extends Dao<ValidationItem, DuplicateOverwrittenBadPrefixDao> {
        @PrefixFieldMapping("a=nonExistent, a=address")
        @Query("SELECT * FROM val_item")
        List<ValidationItem> listAll() throws SQLException;
    }

    interface EmptyStringPrefixDao extends Dao<ValidationItem, EmptyStringPrefixDao> {
        @PrefixFieldMapping("")
        @Query("SELECT COUNT(*) FROM val_item")
        int countAll() throws SQLException;
    }

    interface InsertWithExistsOpDao extends Dao<ValidationItem, InsertWithExistsOpDao> {
        @Query(value = "INSERT INTO val_item (name) VALUES (:name)", op = QueryOperation.exists)
        boolean add(@Bind("name") String name) throws SQLException;
    }

    interface InsertWithListOpDao extends Dao<ValidationItem, InsertWithListOpDao> {
        @Query(value = "INSERT INTO val_item (name) VALUES (:name)", op = QueryOperation.list)
        List<Long> add(@Bind("name") String name) throws SQLException;
    }

    interface InsertWithFindFirstOpDao extends Dao<ValidationItem, InsertWithFindFirstOpDao> {
        @Query(value = "INSERT INTO val_item (name) VALUES (:name)", op = QueryOperation.findFirst)
        Long add(@Bind("name") String name) throws SQLException;
    }

    interface InsertWithStreamOpDao extends Dao<ValidationItem, InsertWithStreamOpDao> {
        @Query(value = "INSERT INTO val_item (name) VALUES (:name)", op = QueryOperation.stream)
        com.landawn.abacus.util.stream.Stream<Long> add(@Bind("name") String name);
    }

    interface DefaultMultiBlankQueryDao extends Dao<ValidationItem, DefaultMultiBlankQueryDao> {
        @Query(value = { "", "  " })
        default int noop() {
            return 1;
        }
    }

    interface DefaultMultiMissingIdsDao extends Dao<ValidationItem, DefaultMultiMissingIdsDao> {
        @Query(id = { "missing1", "missing2" })
        default int noop() {
            return 1;
        }
    }

    interface AbstractMultiBlankQueryDao extends Dao<ValidationItem, AbstractMultiBlankQueryDao> {
        @Query(value = { "", "" })
        int noop() throws SQLException;
    }

    interface AbstractMultiValueWithIdDao extends Dao<ValidationItem, AbstractMultiValueWithIdDao> {
        @Query(value = { "SELECT 1", "SELECT 2" }, id = "existingId")
        int noop() throws SQLException;
    }

    interface DefaultEmptyVarargsQueryDao extends Dao<ValidationItem, DefaultEmptyVarargsQueryDao> {
        @Query("")
        default String[] echo(final String... sqls) {
            return sqls;
        }
    }

    interface BatchBlankBindProcedureDao extends Dao<ValidationItem, BatchBlankBindProcedureDao> {
        @Query(value = "{call p(?)}", procedure = true, batch = true, op = QueryOperation.update)
        int run(@Bind(" ") List<String> rows) throws SQLException;
    }

    interface BatchBlankBindFragmentDao extends Dao<ValidationItem, BatchBlankBindFragmentDao> {
        @Query(value = "UPDATE val_item SET {setClause}", batch = true, fragmentsContainNamedParameters = true)
        int run(@SqlFragment("setClause") String setClause, @Bind(" ") List<ValidationItem> rows) throws SQLException;
    }

    interface BatchBindOnBatchSizeDao extends Dao<ValidationItem, BatchBindOnBatchSizeDao> {
        @Query(value = "UPDATE val_item SET name = :name", batch = true)
        int run(List<ValidationItem> rows, @Bind("name") int batchSize) throws SQLException;
    }

    interface NonBatchBlankBindDao extends Dao<ValidationItem, NonBatchBlankBindDao> {
        @Query("SELECT COUNT(*) FROM val_item WHERE name = :name")
        int countByName(@Bind("   ") String name) throws SQLException;
    }

    interface NonBeanCustomEntityIdDao extends CrudDao<CompositeValEntity, NonBeanCustomEntityId, NonBeanCustomEntityIdDao> {
    }

    interface BeanShapedCustomEntityIdDao extends CrudDao<CompositeValEntity, BeanShapedCustomEntityId, BeanShapedCustomEntityIdDao> {
    }

    public interface CompositeSeidDao extends CrudDao<CompositeValEntity, Seid, CompositeSeidDao> {
    }

    public interface InvalidSysTimeBindDao extends CrudDao<ValidationItem, Long, InvalidSysTimeBindDao> {
        @Query(value = "SELECT name FROM val_item WHERE id > 0 AND :now IS NOT NULL", injectCurrentTimeParameters = true)
        List<String> findAt(@Bind("now") Timestamp now) throws SQLException;
    }

    public interface ValidExplicitSysTimeBindDao extends UncheckedCrudDao<ValidationItem, Long, ValidExplicitSysTimeBindDao> {
        @Query(value = "SELECT name FROM val_item WHERE :now IS NOT NULL ORDER BY id", injectCurrentTimeParameters = false)
        List<String> findAt(@Bind("now") Timestamp now);
    }

    public interface GenericStreamBase<S> {
        @Transactional
        default S openInvalidTransactionalStream() {
            return null;
        }
    }

    public interface InvalidGenericTransactionalStreamDao extends UncheckedCrudDao<ValidationItem, Long, InvalidGenericTransactionalStreamDao>,
            GenericStreamBase<com.landawn.abacus.util.stream.Stream<ValidationItem>> {
    }

    public interface NotADaoBase {
        String ping();
    }

    @SuppressWarnings("rawtypes")
    public interface InvalidReadOnlyWithDeleteJoinHelper extends ReadOnlyDao<ValidationItem, InvalidReadOnlyWithDeleteJoinHelper>, JoinEntityHelper {
    }

    public interface NullSqlScriptFieldDao extends UncheckedCrudDao<ValidationItem, Long, NullSqlScriptFieldDao> {
        @SqlScript
        String FIND_SQL = null;
    }

    public interface NullHandlerFieldDao extends UncheckedCrudDao<ValidationItem, Long, NullHandlerFieldDao> {
        Jdbc.Handler<NullHandlerFieldDao> NULL_HANDLER = null;
    }

    public interface MultipleFragmentAnnotationsDao extends UncheckedCrudDao<ValidationItem, Long, MultipleFragmentAnnotationsDao> {
        @Query("SELECT name FROM {tbl} WHERE id IN ({ids})")
        List<String> invalid(@BindList("ids") @SqlFragment("{tbl}") List<Long> ids);
    }

    public interface EmptyFragmentPlaceholderDao extends UncheckedCrudDao<ValidationItem, Long, EmptyFragmentPlaceholderDao> {
        @Query("SELECT name FROM val_item")
        List<String> invalid(@SqlFragment("{ }") String clause);
    }

    public interface BlankFragmentPlaceholderDao extends UncheckedCrudDao<ValidationItem, Long, BlankFragmentPlaceholderDao> {
        @Query("SELECT name FROM val_item")
        List<String> invalid(@SqlFragment(" ") String clause);
    }

    public interface EmptyBracesFragmentPlaceholderDao extends UncheckedCrudDao<ValidationItem, Long, EmptyBracesFragmentPlaceholderDao> {
        @Query("SELECT name FROM val_item")
        List<String> invalid(@SqlFragment("{}") String clause);
    }

    public interface BlankFragmentListPlaceholderDao extends UncheckedCrudDao<ValidationItem, Long, BlankFragmentListPlaceholderDao> {
        @Query("SELECT name FROM val_item")
        List<String> invalid(@SqlFragmentList("\t ") List<String> columns);
    }

    public interface EmptyBracesFragmentListPlaceholderDao extends UncheckedCrudDao<ValidationItem, Long, EmptyBracesFragmentListPlaceholderDao> {
        @Query("SELECT name FROM val_item")
        List<String> invalid(@SqlFragmentList("{}") List<String> columns);
    }

    public interface BlankBracesFragmentListPlaceholderDao extends UncheckedCrudDao<ValidationItem, Long, BlankBracesFragmentListPlaceholderDao> {
        @Query("SELECT name FROM val_item")
        List<String> invalid(@SqlFragmentList("{ }") String[] columns);
    }

    public interface BlankBindListPlaceholderDao extends UncheckedCrudDao<ValidationItem, Long, BlankBindListPlaceholderDao> {
        @Query("SELECT name FROM val_item")
        List<String> invalid(@BindList(" ") List<Long> ids);
    }

    public interface EmptyBracesBindListPlaceholderDao extends UncheckedCrudDao<ValidationItem, Long, EmptyBracesBindListPlaceholderDao> {
        @Query("SELECT name FROM val_item")
        List<String> invalid(@BindList("{}") List<Long> ids);
    }

    public interface BlankBracesBindListPlaceholderDao extends UncheckedCrudDao<ValidationItem, Long, BlankBracesBindListPlaceholderDao> {
        @Query("SELECT name FROM val_item")
        List<String> invalid(@BindList("{  }") long[] ids);
    }

    public interface FragmentAndFragmentListDao extends UncheckedCrudDao<ValidationItem, Long, FragmentAndFragmentListDao> {
        @Query("SELECT {cols} FROM val_item")
        List<String> invalid(@SqlFragment("{cols}") @SqlFragmentList("{cols}") List<String> columns);
    }

    public interface FragmentListAndBindListDao extends UncheckedCrudDao<ValidationItem, Long, FragmentListAndBindListDao> {
        @Query("SELECT name FROM val_item WHERE id IN ({ids})")
        List<String> invalid(@SqlFragmentList("{ids}") @BindList("{ids}") List<Long> ids);
    }

    public interface ValidFragmentPlaceholdersDao extends UncheckedCrudDao<ValidationItem, Long, ValidFragmentPlaceholdersDao> {
        @Query("SELECT {cols} FROM {tbl} WHERE id IN ({ids}) ORDER BY id")
        List<String> names(@SqlFragmentList("cols") List<String> columns, @SqlFragment("{tbl}") String table, @BindList("ids") List<Long> ids);
    }

    public interface ExplicitCachedRefreshDao extends NonUpdateCrudDao<ValidationItem, Long, ExplicitCachedRefreshDao> {
        @Override
        @CacheResult(enabled = true)
        default boolean refresh(final ValidationItem entity) throws SQLException {
            return NonUpdateCrudDao.super.refresh(entity);
        }
    }

    public interface ExplicitCachedBatchRefreshDao extends NonUpdateCrudDao<ValidationItem, Long, ExplicitCachedBatchRefreshDao> {
        @Override
        @CacheResult(enabled = true)
        default int batchRefresh(final Collection<? extends ValidationItem> entities) throws SQLException {
            return NonUpdateCrudDao.super.batchRefresh(entities);
        }
    }

    public interface DefaultMappedByKeyDao extends CrudDao<ValidationItem, Long, DefaultMappedByKeyDao> {
        @MappedByKey("id")
        default Map<Long, ValidationItem> read() {
            return Map.of();
        }
    }

    public interface DefaultMergedByIdDao extends CrudDao<ValidationItem, Long, DefaultMergedByIdDao> {
        @MergedById("id")
        default List<ValidationItem> read() {
            return List.of();
        }
    }

    public interface EmptyDefaultPrefixDao extends CrudDao<ValidationItem, Long, EmptyDefaultPrefixDao> {
        @PrefixFieldMapping("")
        default List<ValidationItem> read() {
            return List.of();
        }
    }

    public interface EmptyBuiltInPrefixDao extends CrudDao<ValidationItem, Long, EmptyBuiltInPrefixDao> {
        @Override
        @PrefixFieldMapping("")
        List<ValidationItem> list(Condition cond) throws SQLException;
    }

    public interface EmptyQueryPrefixDao extends CrudDao<ValidationItem, Long, EmptyQueryPrefixDao> {
        @Query("SELECT id, name, code FROM val_item WHERE 1 = 0")
        @PrefixFieldMapping("")
        List<ValidationItem> read() throws SQLException;
    }

    public interface DefaultPrefixMappingDao extends CrudDao<ValidationItem, Long, DefaultPrefixMappingDao> {
        @PrefixFieldMapping("c=code")
        default List<ValidationItem> read() {
            return List.of();
        }
    }

    public interface DefaultFetchColumnDao extends CrudDao<ValidationItem, Long, DefaultFetchColumnDao> {
        @FetchColumnByEntityClass
        default Dataset read() {
            return null;
        }
    }

    public interface AbstractBuiltInMappedByKeyDao extends CrudDao<ValidationItem, Long, AbstractBuiltInMappedByKeyDao> {
        @Override
        @MappedByKey("id")
        List<ValidationItem> list(Condition cond) throws SQLException;
    }

    public interface AbstractBuiltInMergedByIdDao extends CrudDao<ValidationItem, Long, AbstractBuiltInMergedByIdDao> {
        @Override
        @MergedById("id")
        List<ValidationItem> list(Condition cond) throws SQLException;
    }

    public interface AbstractBuiltInPrefixMappingDao extends CrudDao<ValidationItem, Long, AbstractBuiltInPrefixMappingDao> {
        @Override
        @PrefixFieldMapping("c=code")
        List<ValidationItem> list(Condition cond) throws SQLException;
    }

    public interface AbstractReDeclaredDefaultBuiltInPrefixDao extends CrudDao<ValidationItem, Long, AbstractReDeclaredDefaultBuiltInPrefixDao> {
        @Override
        @PrefixFieldMapping("c=code")
        Optional<ValidationItem> get(Long id) throws SQLException;
    }

    public interface FetchColumnBuiltInExtractorDao extends CrudDao<ValEnumStatusItem, Long, FetchColumnBuiltInExtractorDao> {
        @SuppressWarnings("rawtypes")
        @Override
        @FetchColumnByEntityClass(true)
        Dataset query(Condition cond, Jdbc.ResultExtractor resultExtractor) throws SQLException;
    }

    public interface FetchColumnReDeclaredCheckedDao extends CrudDao<ValEnumStatusItem, Long, FetchColumnReDeclaredCheckedDao> {
        @Override
        @FetchColumnByEntityClass(false)
        Dataset query(Condition cond) throws SQLException;

        @Override
        @FetchColumnByEntityClass(true)
        Dataset query(Collection<String> selectPropNames, Condition cond) throws SQLException;
    }

    @DaoConfig(fetchColumnByEntityClassForDatasetQuery = false)
    public interface FetchColumnReDeclaredUncheckedDao extends UncheckedCrudDao<ValEnumStatusItem, Long, FetchColumnReDeclaredUncheckedDao> {
        @Override
        @FetchColumnByEntityClass(true)
        Dataset query(Condition cond);

        @Override
        @FetchColumnByEntityClass(false)
        Dataset query(Collection<String> selectPropNames, Condition cond);
    }

    public interface WriteMappedByKeyDao extends CrudDao<ValidationItem, Long, WriteMappedByKeyDao> {
        @Query("UPDATE val_item SET name = :name WHERE id = :id")
        @MappedByKey("id")
        int modify(@Bind("name") String name, @Bind("id") long id) throws SQLException;
    }

    public interface WriteMergedByIdDao extends CrudDao<ValidationItem, Long, WriteMergedByIdDao> {
        @Query("UPDATE val_item SET name = :name WHERE id = :id")
        @MergedById("id")
        int modify(@Bind("name") String name, @Bind("id") long id) throws SQLException;
    }

    public interface WritePrefixMappingDao extends CrudDao<ValidationItem, Long, WritePrefixMappingDao> {
        @Query("INSERT INTO val_item (name) VALUES (:name)")
        @PrefixFieldMapping("c=code")
        ValidationItem add(@Bind("name") String name) throws SQLException;
    }

    public interface BlankBindNamedSqlDao extends CrudDao<ValidationItem, Long, BlankBindNamedSqlDao> {
        @Query("SELECT name FROM val_item WHERE code = :code")
        String find(@Bind("  ") String code) throws SQLException;
    }

    public interface BlankBindProcedureSqlDao extends CrudDao<ValidationItem, Long, BlankBindProcedureSqlDao> {
        @Query(value = "{call sp_named(?)}", procedure = true)
        int run(@Bind("  ") String label) throws SQLException;
    }

    public interface IncompatibleHandlerDao extends CrudDao<ValidationItem, Long, IncompatibleHandlerDao> {
        @Handler(impl = IncompatibleStringHandler.class)
        @Query("SELECT COUNT(*) FROM val_item")
        long countAll() throws SQLException;
    }

    public interface NonDbWithCacheResultDao extends ReadOnlyCrudDao<ValidationItem, Long, NonDbWithCacheResultDao> {
        @NonDBOperation
        @CacheResult(enabled = true)
        default String label() {
            return "x";
        }
    }

    public interface NonDbWithRefreshCacheDao extends NonUpdateCrudDao<ValidationItem, Long, NonDbWithRefreshCacheDao> {
        @NonDBOperation
        @RefreshCache(enabled = true)
        default void touch() {
        }
    }

    public interface NonDbWithHandlerDao extends CrudDao<ValidationItem, Long, NonDbWithHandlerDao> {
        @NonDBOperation
        @Handler(impl = ValNoopHandler.class)
        default String label() {
            return "x";
        }
    }

    public interface NonDbWithSqlLogDao extends CrudDao<ValidationItem, Long, NonDbWithSqlLogDao> {
        @NonDBOperation
        @SqlLogEnabled
        default String label() {
            return "x";
        }
    }

    public interface NonDbWithPerfLogDao extends CrudDao<ValidationItem, Long, NonDbWithPerfLogDao> {
        @NonDBOperation
        @PerfLog
        default String label() {
            return "x";
        }
    }

    @CacheResult(enabled = true, filter = { "get", "label" })
    @SqlLogEnabled(filter = ".*")
    @PerfLog(filter = ".*")
    @Handler(impl = ValNoopHandler.class, filter = ".*")
    public interface NonDbWithTypeFiltersAndDisabledCacheDao extends ReadOnlyCrudDao<ValidationItem, Long, NonDbWithTypeFiltersAndDisabledCacheDao> {
        @NonDBOperation
        @CacheResult(enabled = false)
        default String label() {
            return "x";
        }
    }

    public interface TxNoneRequiredDao extends CrudDao<ValidationItem, Long, TxNoneRequiredDao> {
        @Transactional(propagation = Propagation.REQUIRED, isolationLevel = IsolationLevel.NONE)
        default void run() {
        }
    }

    public interface TxNoneMandatoryDao extends CrudDao<ValidationItem, Long, TxNoneMandatoryDao> {
        @Transactional(propagation = Propagation.MANDATORY, isolationLevel = IsolationLevel.NONE)
        default void run() {
        }
    }

    public interface TxNoneRequiresNewDao extends CrudDao<ValidationItem, Long, TxNoneRequiresNewDao> {
        @Transactional(propagation = Propagation.REQUIRES_NEW, isolationLevel = IsolationLevel.NONE)
        default void run() {
        }
    }

    public interface TxNoneIgnoredPropagationsDao extends CrudDao<ValidationItem, Long, TxNoneIgnoredPropagationsDao> {
        @Transactional(propagation = Propagation.SUPPORTS, isolationLevel = IsolationLevel.NONE)
        default void runSupports() {
        }

        @Transactional(propagation = Propagation.NOT_SUPPORTED, isolationLevel = IsolationLevel.NONE)
        default void runNotSupported() {
        }

        @Transactional(propagation = Propagation.NEVER, isolationLevel = IsolationLevel.NONE)
        default void runNever() {
        }
    }

    private static DataSource mockValidationMetaDataSource() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("H2");
        when(meta.getDatabaseProductVersion()).thenReturn("2.2");
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(conn.prepareStatement(anyString(), anyInt())).thenReturn(ps);
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(ps);
        return ds;
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void prefixFieldMappingRejectsBlankCommaEmptyDottedAndDuplicatePrefixes() throws SQLException {
        final DataSource ds = mockValidationMetaDataSource();
        for (final Class<? extends DaoBase<?, ?>> daoType : List.of(BlankPrefixIntDao.class, CommaOnlyPrefixDao.class, EmptyPrefixKeyDao.class,
                DottedPrefixKeyDao.class, DuplicatePrefixKeyDao.class, DuplicateOverwrittenBadPrefixDao.class)) {
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao((Class) daoType, ds), daoType.getSimpleName());
        }
        JdbcUtil.createDao(EmptyStringPrefixDao.class, ds);
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void insertRejectsQueryOnlyOperations() throws SQLException {
        final DataSource ds = mockValidationMetaDataSource();
        for (final Class<? extends DaoBase<?, ?>> daoType : List.of(InsertWithExistsOpDao.class, InsertWithListOpDao.class, InsertWithFindFirstOpDao.class,
                InsertWithStreamOpDao.class)) {
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao((Class) daoType, ds), daoType.getSimpleName());
        }
    }

    @Test
    void queryMultiplicityCheckedBeforeBlankFilteringAndIdResolution() throws SQLException {
        final DataSource ds = mockValidationMetaDataSource();
        final SqlMapper mapper = new SqlMapper();
        mapper.add("existingId", "SELECT 1");

        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(DefaultMultiBlankQueryDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(DefaultMultiMissingIdsDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(AbstractMultiBlankQueryDao.class, ds));
        assertThrows(UnsupportedOperationException.class,
                () -> JdbcUtil.createDao(AbstractMultiValueWithIdDao.class, ds, JdbcUtil.DaoCreationOptions.builder().sqlMapper(mapper).build()));

        final DefaultEmptyVarargsQueryDao echoDao = JdbcUtil.createDao(DefaultEmptyVarargsQueryDao.class, ds);
        final String[] passed = echoDao.echo("SELECT 1");
        assertEquals(1, passed.length);
        assertEquals("SELECT 1", passed[0]);
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void bindRejectedOnBatchAndBlankBindReportsNonBlank() throws SQLException {
        final DataSource ds = mockValidationMetaDataSource();
        for (final Class<? extends DaoBase<?, ?>> daoType : List.of(BatchBlankBindProcedureDao.class, BatchBlankBindFragmentDao.class,
                BatchBindOnBatchSizeDao.class)) {
            final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao((Class) daoType, ds),
                    daoType.getSimpleName());
            assertTrue(ex.getMessage().contains("@Bind is not supported on batch method"), ex.getMessage());
        }

        final UnsupportedOperationException blankEx = assertThrows(UnsupportedOperationException.class,
                () -> JdbcUtil.createDao(NonBatchBlankBindDao.class, ds));
        assertTrue(blankEx.getMessage().contains("non-blank name"), blankEx.getMessage());
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void customEntityIdSubtypesRejectedForCompositeIds() throws SQLException {
        final DataSource ds = mockValidationMetaDataSource();
        for (final Class<? extends DaoBase<?, ?>> daoType : List.of(NonBeanCustomEntityIdDao.class, BeanShapedCustomEntityIdDao.class)) {
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao((Class) daoType, ds),
                    daoType.getSimpleName());
            assertTrue(ex.getMessage().contains("Custom EntityId subtype"), ex.getMessage());
        }
    }

    @Test
    void queryInfoNormalizesTrailingSemicolonWithWhitespaceAndNullOperation() {
        final DaoImpl.QueryInfo info = new DaoImpl.QueryInfo("SELECT 1 ;  \t\n", null, -1, -1, false, 100, null, false, false, true, false, false, false);
        assertEquals("SELECT 1", info.sql);
        assertEquals(QueryOperation.DEFAULT, info.queryOperation);
    }

    @Test
    void queryInfo_fragmentsContainNamedParametersWithPositionalSql_mentionsPositionalParameters() {
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new DaoImpl.QueryInfo("SELECT * FROM val_item WHERE id = ?",
                null, -1, -1, false, 0, QueryOperation.DEFAULT, false, false, true, false, false, true));
        assertTrue(ex.getMessage().contains("uses positional parameters"), ex.getMessage());
    }

    @Test
    void explicitCacheResultOnRefreshOrBatchRefresh_rejectedAtCreation() throws SQLException {
        final DataSource ds = mockValidationMetaDataSource();
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ExplicitCachedRefreshDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ExplicitCachedBatchRefreshDao.class, ds));
    }

    @Test
    void nonDBOperation_rejectsDirectlyDeclaredDbAnnotations() throws SQLException {
        final DataSource ds = mockValidationMetaDataSource();

        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NonDbWithCacheResultDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NonDbWithRefreshCacheDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NonDbWithHandlerDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NonDbWithSqlLogDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NonDbWithPerfLogDao.class, ds));
        assertDoesNotThrow(() -> JdbcUtil.createDao(NonDbWithTypeFiltersAndDisabledCacheDao.class, ds));
    }

    @Test
    void transactionalIsolationNone_rejectedForScopedPropagationsAndAllowedForNonScoped() throws SQLException {
        final DataSource ds = mockValidationMetaDataSource();

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(TxNoneRequiredDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(TxNoneMandatoryDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(TxNoneRequiresNewDao.class, ds));
        assertDoesNotThrow(() -> JdbcUtil.createDao(TxNoneIgnoredPropagationsDao.class, ds));
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void createDaoRejectsInvalidInterfacesFieldsAndFragments() throws SQLException {
        final DataSource ds = mockValidationMetaDataSource();
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> DaoImpl.createDao((Class) NotADaoBase.class, null, ds, null, null, null, null));
        assertTrue(ex.getMessage().contains("DaoBase"));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidGenericTransactionalStreamDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(InvalidReadOnlyWithDeleteJoinHelper.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(NullSqlScriptFieldDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(NullHandlerFieldDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(MultipleFragmentAnnotationsDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(EmptyFragmentPlaceholderDao.class, ds));
    }

    @Nested
    @Tag("integration")
    class ValidationIntegrationTests {
        private JdbcDataSource h2;
        private Connection keeper;

        @BeforeEach
        void setUp() throws SQLException {
            h2 = new JdbcDataSource();
            h2.setURL("jdbc:h2:mem:val_int_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            keeper = h2.getConnection();
            try (Statement st = keeper.createStatement()) {
                st.execute("CREATE TABLE val_item (id BIGINT PRIMARY KEY, name VARCHAR(64), code VARCHAR(64))");
                st.execute("CREATE TABLE val_enum_item (id BIGINT PRIMARY KEY, status VARCHAR(16))");
                st.execute("CREATE TABLE val_comp (tenant_id BIGINT, item_id BIGINT, val VARCHAR(64), PRIMARY KEY (tenant_id, item_id))");
            }
        }

        @AfterEach
        void tearDown() throws SQLException {
            if (keeper != null) {
                try (Statement st = keeper.createStatement()) {
                    st.execute("SHUTDOWN");
                } finally {
                    keeper.close();
                }
            }
        }

        @Test
        void autoSetSysTimeParamRejectsExplicitBindOnlyWhenEnabled() {
            final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
                    () -> JdbcUtil.createDao(InvalidSysTimeBindDao.class, h2));
            assertTrue(ex.getMessage().contains("injectCurrentTimeParameters"));

            final ValidExplicitSysTimeBindDao validDao = JdbcUtil.createDao(ValidExplicitSysTimeBindDao.class, h2);
            final ValidationItem item = new ValidationItem();
            item.setId(1L);
            item.setName("Alice");
            validDao.insert(item);
            assertEquals(List.of("Alice"), validDao.findAt(new Timestamp(System.currentTimeMillis())));
        }

        @Test
        @SuppressWarnings({ "rawtypes", "unchecked" })
        void createDaoRejectsBlankFragmentPlaceholdersAndCombinedFragmentAnnotations() throws SQLException {
            final Map<Class<?>, String> emptyPlaceholders = new LinkedHashMap<>();
            emptyPlaceholders.put(EmptyFragmentPlaceholderDao.class, "SqlFragment");
            emptyPlaceholders.put(BlankFragmentPlaceholderDao.class, "SqlFragment");
            emptyPlaceholders.put(EmptyBracesFragmentPlaceholderDao.class, "SqlFragment");
            emptyPlaceholders.put(BlankFragmentListPlaceholderDao.class, "SqlFragmentList");
            emptyPlaceholders.put(EmptyBracesFragmentListPlaceholderDao.class, "SqlFragmentList");
            emptyPlaceholders.put(BlankBracesFragmentListPlaceholderDao.class, "SqlFragmentList");
            emptyPlaceholders.put(BlankBindListPlaceholderDao.class, "BindList");
            emptyPlaceholders.put(EmptyBracesBindListPlaceholderDao.class, "BindList");
            emptyPlaceholders.put(BlankBracesBindListPlaceholderDao.class, "BindList");

            for (final Map.Entry<Class<?>, String> entry : emptyPlaceholders.entrySet()) {
                final UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao((Class) entry.getKey(), h2),
                        entry.getKey().getSimpleName());
                assertTrue(e.getMessage().startsWith("Empty placeholder name in @" + entry.getValue() + " on parameter[0] in method: "),
                        entry.getKey().getSimpleName() + ": " + e.getMessage());
            }

            final Map<Class<?>, String> combined = new LinkedHashMap<>();
            combined.put(MultipleFragmentAnnotationsDao.class, "(@BindList, @SqlFragment)");
            combined.put(FragmentAndFragmentListDao.class, "(@SqlFragment, @SqlFragmentList)");
            combined.put(FragmentListAndBindListDao.class, "(@SqlFragmentList, @BindList)");

            for (final Map.Entry<Class<?>, String> entry : combined.entrySet()) {
                final UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao((Class) entry.getKey(), h2),
                        entry.getKey().getSimpleName());
                assertTrue(
                        e.getMessage().startsWith("Multiple SQL fragment annotations " + entry.getValue() + " cannot be combined on parameter[0] in method: "),
                        entry.getKey().getSimpleName() + ": " + e.getMessage());
            }

            try (Statement st = keeper.createStatement()) {
                st.execute("INSERT INTO val_item (id, name, code) VALUES (7, 'Fragment', 'F')");
            }
            assertEquals(List.of("Fragment"), JdbcUtil.createDao(ValidFragmentPlaceholdersDao.class, h2).names(List.of("name"), "val_item", List.of(7L, 8L)));
        }

        @Test
        void resultMappingAnnotations_rejectedOnDefaultMethodsBuiltInReDeclarationsAndNonQueryStatements() throws SQLException {
            final DataSource ds = mockValidationMetaDataSource();

            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(DefaultMappedByKeyDao.class, ds));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(DefaultMergedByIdDao.class, ds));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(DefaultPrefixMappingDao.class, ds));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(EmptyDefaultPrefixDao.class, ds));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(EmptyBuiltInPrefixDao.class, ds));
            assertTrue(JdbcUtil.createDao(EmptyQueryPrefixDao.class, h2).read().isEmpty());
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(DefaultFetchColumnDao.class, ds));

            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(AbstractBuiltInMappedByKeyDao.class, ds));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(AbstractBuiltInMergedByIdDao.class, ds));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(AbstractBuiltInPrefixMappingDao.class, ds));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(AbstractReDeclaredDefaultBuiltInPrefixDao.class, ds));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(FetchColumnBuiltInExtractorDao.class, ds));

            try (Statement st = keeper.createStatement()) {
                st.execute("INSERT INTO val_enum_item (id, status) VALUES (1, 'A')");
            }
            final FetchColumnReDeclaredCheckedDao checkedDao = JdbcUtil.createDao(FetchColumnReDeclaredCheckedDao.class, h2);
            final Dataset checkedAll = checkedDao.query(Filters.alwaysTrue());
            assertTrue("status".equalsIgnoreCase(checkedAll.getColumnName(1)), checkedAll.getColumnName(1));
            assertInstanceOf(String.class, checkedAll.get(0, 1));
            assertEquals("A", checkedAll.get(0, 1));
            final Dataset checkedSelected = checkedDao.query(List.of("id", "status"), Filters.alwaysTrue());
            assertEquals(ValPlainEnum.A, checkedSelected.get(0, 1));

            final FetchColumnReDeclaredUncheckedDao uncheckedDao = JdbcUtil.createDao(FetchColumnReDeclaredUncheckedDao.class, h2);
            final Dataset uncheckedAll = uncheckedDao.query(Filters.alwaysTrue());
            assertEquals(ValPlainEnum.A, uncheckedAll.get(0, 1));
            final Dataset uncheckedSelected = uncheckedDao.query(List.of("id", "status"), Filters.alwaysTrue());
            assertInstanceOf(String.class, uncheckedSelected.get(0, 1));
            assertEquals("A", uncheckedSelected.get(0, 1));

            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(WriteMappedByKeyDao.class, ds));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(WriteMergedByIdDao.class, ds));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(WritePrefixMappingDao.class, ds));
        }

        @Test
        void validateIdClass_acceptsSeidForCompositeIdEntity() throws SQLException {
            final CompositeSeidDao dao = JdbcUtil.createDao(CompositeSeidDao.class, h2);

            final CompositeValEntity entity = new CompositeValEntity();
            entity.setTenantId(1L);
            entity.setItemId(2L);
            entity.setVal("v1");
            final Seid insertedId = dao.insert(entity);
            assertEquals(1L, insertedId.<Long> get("tenantId"));
            assertEquals(2L, insertedId.<Long> get("itemId"));

            final Seid lookupId = Seid.of("val_comp").set("tenantId", 1L).set("itemId", 2L);
            final Optional<CompositeValEntity> fetched = dao.get(lookupId);
            assertTrue(fetched.isPresent());
            assertEquals("v1", fetched.get().getVal());

            entity.setVal("v2");
            assertEquals(1, dao.update(entity));
            assertEquals("v2", dao.get(lookupId).get().getVal());

            assertEquals(1, dao.deleteById(lookupId));
            assertFalse(dao.get(lookupId).isPresent());
        }

        @Test
        @SuppressWarnings({ "rawtypes", "unchecked" })
        void bareBindWithDashParametersAndBlankBindAndIncompatibleHandlerValidation(@TempDir final Path tempDir) throws Exception {
            final DataSource metaDs = mockValidationMetaDataSource();
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(BlankBindNamedSqlDao.class, metaDs));
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(BlankBindProcedureSqlDao.class, metaDs));

            final IllegalArgumentException handlerEx = assertThrows(IllegalArgumentException.class,
                    () -> JdbcUtil.createDao(IncompatibleHandlerDao.class, metaDs));
            assertTrue(handlerEx.getMessage().contains("java.lang.String"), handlerEx.getMessage());

            final Path pkgDir = tempDir.resolve("com/landawn/abacus/jdbc");
            Files.createDirectories(pkgDir);
            final Path successSrc = pkgDir.resolve("BareBindSuccessDao.java");
            Files.writeString(successSrc, """
                    package com.landawn.abacus.jdbc;
                    import java.sql.SQLException;
                    import com.landawn.abacus.jdbc.annotation.Bind;
                    import com.landawn.abacus.jdbc.annotation.Query;
                    import com.landawn.abacus.jdbc.dao.CrudDao;
                    public interface BareBindSuccessDao extends CrudDao<DaoImplQueryValidationTest.ValidationItem, Long, BareBindSuccessDao> {
                        @Query("SELECT name FROM val_item WHERE id = :itemId AND code = :itemCode")
                        String findNameByBareBind(@Bind long itemId, @Bind String itemCode) throws SQLException;

                        @Query(value = "{call sp_named(?)}", procedure = true)
                        int callProcByBareBind(@Bind String paramLabel) throws SQLException;
                    }
                    """);
            final Path reservedSrc = pkgDir.resolve("BareBindReservedNowDao.java");
            Files.writeString(reservedSrc, """
                    package com.landawn.abacus.jdbc;
                    import java.sql.SQLException;
                    import com.landawn.abacus.jdbc.annotation.Bind;
                    import com.landawn.abacus.jdbc.annotation.Query;
                    import com.landawn.abacus.jdbc.dao.CrudDao;
                    public interface BareBindReservedNowDao extends CrudDao<DaoImplQueryValidationTest.ValidationItem, Long, BareBindReservedNowDao> {
                        @Query(value = "SELECT name FROM val_item WHERE code = :now", injectCurrentTimeParameters = true)
                        String badReservedNow(@Bind String now) throws SQLException;
                    }
                    """);

            final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            assertNotNull(compiler, "JDK JavaCompiler required for -parameters test");
            final DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
            try (StandardJavaFileManager fm = compiler.getStandardFileManager(diagnostics, null, null)) {
                final List<String> options = List.of("-parameters", "-proc:none", "-classpath", System.getProperty("java.class.path"), "-d",
                        tempDir.toString());
                final boolean compiled = compiler
                        .getTask(null, fm, diagnostics, options, null, fm.getJavaFileObjects(successSrc.toFile(), reservedSrc.toFile()))
                        .call();
                assertTrue(compiled, () -> diagnostics.getDiagnostics().stream().map(Object::toString).collect(Collectors.joining("\n")));
            }

            try (URLClassLoader loader = new URLClassLoader(new URL[] { tempDir.toUri().toURL() }, DaoImplQueryValidationTest.class.getClassLoader())) {
                final Class successDaoClass = loader.loadClass("com.landawn.abacus.jdbc.BareBindSuccessDao");
                final Method findMethod = successDaoClass.getMethod("findNameByBareBind", long.class, String.class);
                assertTrue(findMethod.getParameters()[0].isNamePresent(), "Compiled class must preserve -parameters metadata");

                try (Statement st = keeper.createStatement()) {
                    st.execute("INSERT INTO val_item (id, name, code) VALUES (1, 'bare-ok', 'B1')");
                }
                final Object h2Dao = JdbcUtil.createDao(successDaoClass, h2);
                assertEquals("bare-ok", findMethod.invoke(h2Dao, 1L, "B1"));

                final DataSource procDs = mock(DataSource.class);
                final Connection procConn = mock(Connection.class);
                final CallableStatement procCs = mock(CallableStatement.class);
                when(procDs.getConnection()).thenReturn(procConn);
                when(procConn.prepareCall(anyString())).thenReturn(procCs);
                when(procCs.getConnection()).thenReturn(procConn);
                when(procCs.executeUpdate()).thenReturn(1);

                final Object procDao = JdbcUtil.createDao(successDaoClass, procDs);
                final Method procMethod = successDaoClass.getMethod("callProcByBareBind", String.class);
                assertEquals(1, procMethod.invoke(procDao, "hello"));
                verify(procCs).setString("paramLabel", "hello");
                verify(procCs).executeUpdate();

                final Class reservedDaoClass = loader.loadClass("com.landawn.abacus.jdbc.BareBindReservedNowDao");
                assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(reservedDaoClass, metaDs));
            }
        }

        // ---- Query resolution, block labels, validation, callbacks, overrides, SQL literal scanning & dialect syntax ----

        @Table("comp_rec_item")
        public static class CompositeRecEntity {
            @Id
            private long tenantId;
            @Id
            private long itemId;
            private String name;

            public long getTenantId() {
                return tenantId;
            }

            public void setTenantId(final long tenantId) {
                this.tenantId = tenantId;
            }

            public long getItemId() {
                return itemId;
            }

            public void setItemId(final long itemId) {
                this.itemId = itemId;
            }

            public String getName() {
                return name;
            }

            public void setName(final String name) {
                this.name = name;
            }
        }

        public record CompositeRecId(long tenantId, long itemId) {
        }

        public interface CompositeRecIdDao extends com.landawn.abacus.jdbc.dao.CrudDao<CompositeRecEntity, CompositeRecId, CompositeRecIdDao> {
        }

        public interface InvalidCompositeStringIdDao extends com.landawn.abacus.jdbc.dao.CrudDao<CompositeRecEntity, String, InvalidCompositeStringIdDao> {
        }

        public interface WhitespaceSqlScriptIdDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, WhitespaceSqlScriptIdDao> {
            @com.landawn.abacus.jdbc.annotation.SqlScript(id = "bad id")
            String BAD_SQL = "SELECT 1";
        }

        public interface ThreeDuplicateBindDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, ThreeDuplicateBindDao> {
            @Query("SELECT name FROM val_item WHERE id = :id")
            String dup(@Bind("id") long a, @Bind("id") long b, @Bind("id") long c) throws SQLException;
        }

        public interface ReservedSysTimeBindDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, ReservedSysTimeBindDao> {
            @Query(value = "SELECT name FROM val_item WHERE code = :sysTime", injectCurrentTimeParameters = true)
            String bad(@Bind("sysTime") String t) throws SQLException;
        }

        public interface ReservedSysDateBindDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, ReservedSysDateBindDao> {
            @Query(value = "SELECT name FROM val_item WHERE code = :sysDate", injectCurrentTimeParameters = true)
            String bad(@Bind("sysDate") String d) throws SQLException;
        }

        public interface TwoMissingBindNamesDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, TwoMissingBindNamesDao> {
            @Query("SELECT name FROM val_item WHERE id = :id")
            String bad(@Bind("missing1") long a, @Bind("missing2") long b) throws SQLException;
        }

        public interface ThreeDuplicateFragmentDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, ThreeDuplicateFragmentDao> {
            @Query("SELECT {col} FROM val_item")
            String bad(@SqlFragment("col") String a, @SqlFragment("col") String b, @SqlFragment("col") String c) throws SQLException;
        }

        public interface PartialMissingFragmentDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, PartialMissingFragmentDao> {
            @Query("SELECT {present} FROM val_item")
            String bad(@SqlFragment("present") String a, @SqlFragment("absent") String b) throws SQLException;
        }

        public interface BindListOnPositionalProcedureDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, BindListOnPositionalProcedureDao> {
            @Query(value = "{call sp_in({ids})}", procedure = true)
            int bad(@BindList("ids") List<Long> ids) throws SQLException;
        }

        public interface UnclosedBraceFragmentDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, UnclosedBraceFragmentDao> {
            @Query("SELECT {{open} FROM val_item")
            String ok(@SqlFragment("{open") String col) throws SQLException;
        }

        public interface DeprecatedParamAnnotationDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, DeprecatedParamAnnotationDao> {
            @Query("SELECT name FROM val_item WHERE id = ?")
            String find(@Deprecated long id) throws SQLException;
        }

        public interface RowMapperOpFindOnlyOneDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, RowMapperOpFindOnlyOneDao> {
            @Query(value = "SELECT name FROM val_item", op = QueryOperation.findOnlyOne)
            String bad(Jdbc.RowMapper<String> m) throws SQLException;
        }

        public interface RowMapperOpStreamDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, RowMapperOpStreamDao> {
            @Query(value = "SELECT name FROM val_item", op = QueryOperation.stream)
            com.landawn.abacus.util.stream.Stream<String> bad(Jdbc.RowMapper<String> m) throws SQLException;
        }

        public interface RowMapperOpListAllDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, RowMapperOpListAllDao> {
            @Query(value = "{call sp()}", procedure = true, op = QueryOperation.listAll)
            List<List<String>> bad(Jdbc.RowMapper<String> m) throws SQLException;
        }

        public interface RowMapperOpUpdateDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, RowMapperOpUpdateDao> {
            @Query(value = "SELECT name FROM val_item", op = QueryOperation.update)
            int bad(Jdbc.RowMapper<String> m) throws SQLException;
        }

        public interface ExtractorOpQueryDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, ExtractorOpQueryDao> {
            @Query(value = "SELECT name FROM val_item", op = QueryOperation.query)
            String bad(Jdbc.ResultExtractor<String> e) throws SQLException;
        }

        public interface ExtractorOpQueryAllDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, ExtractorOpQueryAllDao> {
            @Query(value = "{call sp()}", procedure = true, op = QueryOperation.queryAll)
            List<String> bad(Jdbc.ResultExtractor<String> e) throws SQLException;
        }

        public interface ExtractorOpStreamAllDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, ExtractorOpStreamAllDao> {
            @Query(value = "{call sp()}", procedure = true, op = QueryOperation.streamAll)
            com.landawn.abacus.util.stream.Stream<String> bad(Jdbc.ResultExtractor<String> e) throws SQLException;
        }

        public interface ExtractorOpListDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, ExtractorOpListDao> {
            @Query(value = "SELECT name FROM val_item", op = QueryOperation.list)
            List<String> bad(Jdbc.ResultExtractor<String> e) throws SQLException;
        }

        public interface CustomPaginateOverloadsDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, CustomPaginateOverloadsDao> {
            default String paginate(final String a, final String b) {
                return a + b;
            }

            default String paginate(final String a, final String b, final String c, final String d, final String e, final String f) {
                return a;
            }

            default String paginate(final com.landawn.abacus.query.condition.Condition c, final int size,
                    final Jdbc.BiParametersSetter<PreparedQuery, Object> s, final String extra) {
                return extra;
            }

            default String paginate(final String notCond, final int size, final String notSetter) {
                return notCond;
            }

            default String queryForCustomSingle(final int id) {
                return "c:" + id;
            }
        }

        public interface NonSelectQueryOnlyOpDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, NonSelectQueryOnlyOpDao> {
            @Query(value = "UPDATE val_item SET name = 'x'", op = QueryOperation.exists)
            boolean bad() throws SQLException;
        }

        public interface GenericSameDeclaringCollisionBase<T>
                extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, GenericSameDeclaringCollisionDao> {
            String collide(T value);

            default String collide(final String value) {
                return "s:" + value;
            }
        }

        public interface GenericSameDeclaringCollisionDao extends GenericSameDeclaringCollisionBase<String> {
            @Override
            default String collide(final String value) {
                return "d:" + value;
            }
        }

        public interface CovariantSiblingA {
            CharSequence siblingValue() throws SQLException;
        }

        public interface CovariantSiblingB {
            String siblingValue() throws SQLException;
        }

        public interface CovariantSiblingDao
                extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, CovariantSiblingDao>, CovariantSiblingA, CovariantSiblingB {
            @Override
            @Query("SELECT name FROM val_item WHERE id = 1")
            String siblingValue() throws SQLException;
        }

        public interface PlainRoutedValDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, PlainRoutedValDao> {
            java.util.concurrent.atomic.AtomicReference<DataSource> ROUTE = new java.util.concurrent.atomic.AtomicReference<>();

            @Override
            default DataSource dataSource() {
                return ROUTE.get();
            }
        }

        public interface CloseVmErrorQueryDao extends com.landawn.abacus.jdbc.dao.CrudDao<ValidationItem, Long, CloseVmErrorQueryDao> {
            @Query("SELECT name FROM val_item WHERE id = ?")
            String findById(long id) throws SQLException;
        }

        @SuppressWarnings("unused")
        interface ResolveQuerySamples {
            @Query(id = { "validId", "bad-id" })
            void mixedBadId();

            @Query("")
            void emptySql();

            @Query(id = "emptyMapped")
            void emptyMapped();

            @Query(id = "timeoutOnly")
            void timeoutOnly();

            @Query(id = "fetchAndBatchOnly")
            void fetchAndBatchOnly();

            @Query("<<;")
            void blockJustOpener();

            @Query("<<123>> BEGIN NULL; END;")
            void blockDigitLabel();

            @Query("<<lbl;")
            void blockLabelNoClose();

            @Query("<<lbl BEGIN NULL; END;")
            void blockLabelWrongClose();

            @Query("<<lbl>>;")
            void blockLabelNoBody();

            @Query("<<\"quoted\">> BEGIN NULL; END;")
            void blockQuotedLabel();

            @Query("<<_under>> BEGIN NULL; END;")
            void blockUnderscoreLabel();

            @Query("<<lbl>> BEGIN NULL; END;")
            void blockPlainLabel();
        }

        @Test
        void resolveQuery_andValidation_andOverrides_andDslPolicyAndRawSetHelpers() throws Exception {
            final DataSource metaDs = h2;
            // resolveQuery edge cases (L707, L710, L714, L724, L729, L734, L813, L837)
            assertThrows(IllegalArgumentException.class,
                    () -> DaoImpl.resolveQuery(ResolveQuerySamples.class.getMethod("mixedBadId").getAnnotation(Query.class), null));
            assertThrows(IllegalArgumentException.class,
                    () -> DaoImpl.resolveQuery(ResolveQuerySamples.class.getMethod("emptySql").getAnnotation(Query.class), null));

            final SqlMapper mapper = new SqlMapper();
            mapper.add("emptyMapped", com.landawn.abacus.query.ParsedSql.parse(";"));
            assertThrows(IllegalArgumentException.class,
                    () -> DaoImpl.resolveQuery(ResolveQuerySamples.class.getMethod("emptyMapped").getAnnotation(Query.class), mapper));

            mapper.add("timeoutOnly", com.landawn.abacus.query.ParsedSql.parse("SELECT 1"), Map.of(SqlMapper.TIMEOUT, "15"));
            assertNotNull(DaoImpl.resolveQuery(ResolveQuerySamples.class.getMethod("timeoutOnly").getAnnotation(Query.class), mapper));

            mapper.add("fetchAndBatchOnly", com.landawn.abacus.query.ParsedSql.parse("SELECT 1"),
                    Map.of(SqlMapper.FETCH_SIZE, "50", SqlMapper.BATCH_SIZE, "100"));
            assertNotNull(DaoImpl.resolveQuery(ResolveQuerySamples.class.getMethod("fetchAndBatchOnly").getAnnotation(Query.class), mapper));

            for (final String name : List.of("blockJustOpener", "blockDigitLabel", "blockLabelNoClose", "blockLabelWrongClose", "blockLabelNoBody",
                    "blockQuotedLabel", "blockUnderscoreLabel", "blockPlainLabel")) {
                assertNotNull(DaoImpl.resolveQuery(ResolveQuerySamples.class.getMethod(name).getAnnotation(Query.class), null));
            }

            // isQueryOnlyOperation (L2704)
            final Method isQueryOnly = DaoImpl.class.getDeclaredMethod("isQueryOnlyOperation", QueryOperation.class);
            isQueryOnly.setAccessible(true);
            for (final QueryOperation op : QueryOperation.values()) {
                final boolean expected = op == QueryOperation.exists || op == QueryOperation.findFirst || op == QueryOperation.findOnlyOne
                        || op == QueryOperation.list || op == QueryOperation.query || op == QueryOperation.stream || op == QueryOperation.queryForSingle
                        || op == QueryOperation.queryForUnique;
                assertEquals(expected, isQueryOnly.invoke(null, op));
            }
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NonSelectQueryOnlyOpDao.class, metaDs));

            // Composite record ID valid, String invalid (L8770)
            assertDoesNotThrow(() -> JdbcUtil.createDao(CompositeRecIdDao.class, metaDs));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(InvalidCompositeStringIdDao.class, metaDs));

            // @SqlScript with whitespace id (L9922) and Dsl with NAMED_SQL policy (L9809)
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(WhitespaceSqlScriptIdDao.class, metaDs));
            assertThrows(IllegalArgumentException.class,
                    () -> DaoImpl.createDao(CompositeRecIdDao.class, null, metaDs, com.landawn.abacus.query.Dsl.NSC, null, null, null));

            // Duplicate @Bind (3x), reserved @Bind("sysTime"/"sysDate"), missing @Bind (2x) (L3712, L3750, L8513)
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ThreeDuplicateBindDao.class, metaDs));
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ReservedSysTimeBindDao.class, metaDs));
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ReservedSysDateBindDao.class, metaDs));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(TwoMissingBindNamesDao.class, metaDs));

            // Direct blank-name guard in validateNamedParameterBindings (L3707-3708)
            final Class<?> queryInfoClass = Class.forName("com.landawn.abacus.jdbc.DaoImpl$QueryInfo");
            final Method validateNamed = DaoImpl.class.getDeclaredMethod("validateNamedParameterBindings", queryInfoClass, String[].class, String.class);
            validateNamed.setAccessible(true);
            assertInstanceOf(UnsupportedOperationException.class,
                    assertThrows(InvocationTargetException.class, () -> validateNamed.invoke(null, null, new String[] { "   " }, "m")).getCause());

            // Fragments & callbacks & @Deprecated param annotation (L8430, L8546, L8551, L8598, L8620, L8648, L8703)
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(ThreeDuplicateFragmentDao.class, metaDs));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PartialMissingFragmentDao.class, metaDs));
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(BindListOnPositionalProcedureDao.class, metaDs));
            assertDoesNotThrow(() -> JdbcUtil.createDao(UnclosedBraceFragmentDao.class, metaDs));
            assertDoesNotThrow(() -> JdbcUtil.createDao(DeprecatedParamAnnotationDao.class, metaDs));

            for (final Class<? extends com.landawn.abacus.jdbc.dao.DaoBase> cls : List.of(RowMapperOpFindOnlyOneDao.class, RowMapperOpStreamDao.class,
                    RowMapperOpListAllDao.class, RowMapperOpUpdateDao.class, ExtractorOpQueryDao.class, ExtractorOpQueryAllDao.class,
                    ExtractorOpStreamAllDao.class, ExtractorOpListDao.class)) {
                assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(cls, metaDs));
            }

            // Custom paginate overloads (L7750-7761), queryForCustomSingle (L4920), generic collision & covariant siblings (L8934, L8953)
            final CustomPaginateOverloadsDao pagDao = JdbcUtil.createDao(CustomPaginateOverloadsDao.class, metaDs);
            assertEquals("ab", pagDao.paginate("a", "b"));
            assertEquals("a", pagDao.paginate("a", "b", "c", "d", "e", "f"));
            assertEquals("ex", pagDao.paginate(null, 10, null, "ex"));
            assertEquals("nc", pagDao.paginate("nc", 10, "ns"));
            assertEquals("c:5", pagDao.queryForCustomSingle(5));
            assertDoesNotThrow(() -> JdbcUtil.createDao(GenericSameDeclaringCollisionDao.class, metaDs));
            assertDoesNotThrow(() -> JdbcUtil.createDao(CovariantSiblingDao.class, metaDs));

            // isMoreSpecificOverride direct check for same declaring class, covariant return & JoinEntityHelper (L8934, L8953, L8964-8965)
            final Method isMoreSpecific = DaoImpl.class.getDeclaredMethod("isMoreSpecificOverride", Method.class, Method.class);
            isMoreSpecific.setAccessible(true);
            assertTrue((Boolean) isMoreSpecific.invoke(null, GenericSameDeclaringCollisionBase.class.getMethod("collide", String.class),
                    GenericSameDeclaringCollisionBase.class.getMethod("collide", Object.class)));
            assertFalse((Boolean) isMoreSpecific.invoke(null, CovariantSiblingA.class.getMethod("siblingValue"),
                    CovariantSiblingB.class.getMethod("siblingValue")));
            assertTrue((Boolean) isMoreSpecific.invoke(null, CovariantSiblingB.class.getMethod("siblingValue"),
                    CovariantSiblingA.class.getMethod("siblingValue")));

            // collectDaoTypeBindings empty (L8793)
            final Method collectBindings = DaoImpl.class.getDeclaredMethod("collectDaoTypeBindings", java.lang.reflect.Type.class);
            collectBindings.setAccessible(true);
            assertEquals(Map.of(), collectBindings.invoke(null, CovariantSiblingA.class));

            // assignmentOperatorIndex, isDelimitedIdentifier, isRawSetExpression (L7910, L7929-7930, L8055)
            final Method assignIdx = DaoImpl.class.getDeclaredMethod("assignmentOperatorIndex", String.class);
            assignIdx.setAccessible(true);
            assertTrue((Integer) assignIdx.invoke(null, "\"a\"\"b\" = 1") > 0);
            assertTrue((Integer) assignIdx.invoke(null, "[a]]b] = 1") > 0);
            assertEquals(-1, assignIdx.invoke(null, "\"a\""));

            final Method isDelimited = DaoImpl.class.getDeclaredMethod("isDelimitedIdentifier", String.class);
            isDelimited.setAccessible(true);
            assertFalse((Boolean) isDelimited.invoke(null, ""));
            assertTrue((Boolean) isDelimited.invoke(null, "\"a\""));
            assertTrue((Boolean) isDelimited.invoke(null, "`a`"));
            assertTrue((Boolean) isDelimited.invoke(null, "[a]"));
            assertFalse((Boolean) isDelimited.invoke(null, "\"a"));
            assertFalse((Boolean) isDelimited.invoke(null, "`a"));
            assertFalse((Boolean) isDelimited.invoke(null, "[a"));

            assertFalse(DaoImpl.isRawSetExpression("'a\\=1"));
            assertTrue(DaoImpl.isRawSetExpression("`a\\` = 1"));
            assertTrue(DaoImpl.isRawSetExpression("x = 'a\\'b'"));
            assertFalse(DaoImpl.isRawSetExpression("'a\\' = x"));

            // isPaginationSignature direct branch check (L7750-7761)
            final Method isPagSig = DaoImpl.class.getDeclaredMethod("isPaginationSignature", Class[].class);
            isPagSig.setAccessible(true);
            assertFalse((Boolean) isPagSig.invoke(null, (Object) new Class<?>[] { com.landawn.abacus.query.condition.Condition.class, int.class }));
            assertFalse((Boolean) isPagSig.invoke(null, (Object) new Class<?>[] { Collection.class, com.landawn.abacus.query.condition.Condition.class,
                    int.class, Jdbc.BiParametersSetter.class, Jdbc.ResultExtractor.class, String.class }));
            assertFalse((Boolean) isPagSig.invoke(null,
                    (Object) new Class<?>[] { com.landawn.abacus.query.condition.Condition.class, int.class, Jdbc.BiParametersSetter.class, String.class }));
            assertFalse((Boolean) isPagSig.invoke(null, (Object) new Class<?>[] { String.class, int.class, Jdbc.BiParametersSetter.class }));
            assertFalse((Boolean) isPagSig.invoke(null,
                    (Object) new Class<?>[] { com.landawn.abacus.query.condition.Condition.class, long.class, Jdbc.BiParametersSetter.class }));
            assertFalse(
                    (Boolean) isPagSig.invoke(null, (Object) new Class<?>[] { com.landawn.abacus.query.condition.Condition.class, int.class, String.class }));
            assertTrue((Boolean) isPagSig.invoke(null, (Object) new Class<?>[] { Collection.class, com.landawn.abacus.query.condition.Condition.class,
                    int.class, Jdbc.BiParametersSetter.class, Jdbc.BiResultExtractor.class }));

            // forwardedMethodName for large-result preparation methods (L5693, L5698-5699)
            final Method forwardedName = DaoImpl.class.getDeclaredMethod("forwardedMethodName", String.class);
            forwardedName.setAccessible(true);
            assertEquals("prepareQuery", forwardedName.invoke(null, "prepareQueryForLargeResult"));
            assertEquals("prepareNamedQuery", forwardedName.invoke(null, "prepareNamedQueryForLargeResult"));
        }

        @Test
        void prepareQueryCloseVmError_andSqlLiteralSyntaxScanningBranches() throws Exception {
            // prepareQuery close() throwing VirtualMachineError overrides SQLException (L4591)
            final DataSource vmDs = mock(DataSource.class);
            final Connection vmConn = mock(Connection.class);
            final PreparedStatement vmPs = mock(PreparedStatement.class);
            when(vmDs.getConnection()).thenReturn(vmConn);
            when(vmConn.prepareStatement(anyString())).thenReturn(vmPs);
            when(vmPs.getConnection()).thenReturn(vmConn);
            Mockito.doThrow(new SQLException("bind-fail")).when(vmPs).setLong(anyInt(), ArgumentMatchers.anyLong());
            Mockito.doThrow(new OutOfMemoryError("close-oom")).when(vmPs).close();

            final CloseVmErrorQueryDao vmDao = JdbcUtil.createDao(CloseVmErrorQueryDao.class, vmDs);
            final OutOfMemoryError oom = assertThrows(OutOfMemoryError.class, () -> vmDao.findById(1L));
            assertEquals("close-oom", oom.getMessage());

            // withLiteralSyntax, StatementExpressions.columns (HashSet >= 2), null/empty args, routed DAO & HSQLDB detectedSyntax (L4667, 4750, 4910-5102)
            try (Statement st = keeper.createStatement()) {
                st.executeUpdate("DELETE FROM val_item");
                st.execute("INSERT INTO val_item (id, name, code) VALUES (1, 'alpha', 'A1'), (2, 'beta', 'B2')");
            }

            final JdbcDataSource hsql = new JdbcDataSource();
            hsql.setURL("jdbc:h2:mem:lit_syntax_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            try (Connection hc = hsql.getConnection();
                 Statement hs = hc.createStatement()) {
                hs.execute("CREATE TABLE val_item (id BIGINT PRIMARY KEY, name VARCHAR(64), code VARCHAR(64))");
                hs.execute("INSERT INTO val_item (id, name, code) VALUES (1, 'h1', 'C1')");
            }

            PlainRoutedValDao.ROUTE.set(hsql);
            try {
                final PlainRoutedValDao routed = JdbcUtil.createDao(PlainRoutedValDao.class, hsql);
                // Unordered HashSet with >= 2 columns (L4750)
                final Set<String> hashCols = new java.util.HashSet<>(List.of("name", "code"));
                assertEquals(1, routed.list(hashCols, com.landawn.abacus.query.Filters.eq("id", 1L)).size());
                // getOrNull(id) and getOrNull(id, selectPropNames) (L4924)
                assertNotNull(routed.getOrNull(1L));
                assertNotNull(routed.getOrNull(1L, List.of("name")));
                // Null/empty args early-return in withLiteralSyntax (L4941, L4946)
                assertThrows(IllegalArgumentException.class, () -> routed.queryForString("name", (com.landawn.abacus.query.condition.Condition) null));
                assertThrows(IllegalArgumentException.class, () -> routed.queryForString("   ", com.landawn.abacus.query.Filters.eq("id", 1L)));
                assertThrows(IllegalArgumentException.class, () -> routed.update((Map<String, Object>) null, com.landawn.abacus.query.Filters.eq("id", 1L)));
                assertThrows(IllegalArgumentException.class, () -> routed.update(Map.of(), com.landawn.abacus.query.Filters.eq("id", 1L)));
                assertThrows(IllegalArgumentException.class,
                        () -> routed.update(new ValidationItem(), List.of(), com.landawn.abacus.query.Filters.eq("id", 1L)));
                // First call detects syntax on routed DAO; second call sees detectedSyntax != null (L4667, L4910, L4950)
                assertEquals(1, routed.count(com.landawn.abacus.query.Filters.expr("id > 0 // ORDER BY id")));
                assertEquals(1, routed.count(com.landawn.abacus.query.Filters.expr("id > 0 // ORDER BY id")));
            } finally {
                PlainRoutedValDao.ROUTE.set(null);
            }

            // HSQLDB database: detectedSyntax cached hit inside stripTrailingRowClauses (L5058-5059, L5086-5088, L5102)
            final org.hsqldb.jdbc.JDBCDataSource hsqldb = new org.hsqldb.jdbc.JDBCDataSource();
            hsqldb.setUrl("jdbc:hsqldb:mem:hsql_strip_" + UUID.randomUUID());
            hsqldb.setUser("SA");
            hsqldb.setPassword("");
            try (Connection c = hsqldb.getConnection();
                 Statement st = c.createStatement()) {
                st.execute("CREATE TABLE val_item (id BIGINT PRIMARY KEY, name VARCHAR(64), code VARCHAR(64))");
                st.execute("INSERT INTO val_item (id, name, code) VALUES (1, 'v1', 'K1')");
                final CloseVmErrorQueryDao hsqlDao = JdbcUtil.createDao(CloseVmErrorQueryDao.class, hsqldb);
                // First call triggers metadata detection for HSQLDB
                assertEquals(1, hsqlDao.count(com.landawn.abacus.query.Filters.expr("id > 0 -- note\r\n")));
                // Second call with '//' sees HSQLDB detectedSyntax already cached
                assertEquals(1, hsqlDao.count(com.landawn.abacus.query.Filters.expr("id > 0 AND name <> '//' ORDER BY id")));
            }

            // Direct tests for RowSyntax.of, handleLimit, mayNeedLiteralScan, stripTrailingRowClauses, scanRowClauses (L4637, 4793-4794, 4873-4898, 5058-5436)
            final Class<?> rowSyntaxClass = Class.forName("com.landawn.abacus.jdbc.DaoImpl$RowSyntax");
            final Class<?> dialectSourceClass = Class.forName("com.landawn.abacus.jdbc.DaoImpl$DialectSource");
            final Class<?> literalContextClass = DaoSqlLiterals.LiteralContext.class;
            final Object configuredSrc = Enum.valueOf(dialectSourceClass.asSubclass(Enum.class), "CONFIGURED");
            final Object metadataSrc = Enum.valueOf(dialectSourceClass.asSubclass(Enum.class), "METADATA");
            final Object predicateCtx = DaoSqlLiterals.LiteralContext.PREDICATE;
            final Object columnCtx = DaoSqlLiterals.LiteralContext.COLUMN;

            final Method rowSyntaxOf = rowSyntaxClass.getDeclaredMethod("of", com.landawn.abacus.query.SqlDialect.ProductInfo.class, dialectSourceClass);
            rowSyntaxOf.setAccessible(true);
            final Object sqliteSyntax = rowSyntaxOf.invoke(null, new com.landawn.abacus.query.SqlDialect.ProductInfo("SQLite", "3"), configuredSrc);
            final Object mssqlSyntax = rowSyntaxOf.invoke(null, new com.landawn.abacus.query.SqlDialect.ProductInfo("Microsoft SQL Server", "16"),
                    configuredSrc);
            final Object sybaseSyntax = rowSyntaxOf.invoke(null, new com.landawn.abacus.query.SqlDialect.ProductInfo("Sybase", "16"), configuredSrc);
            final Object mysqlSyntax = rowSyntaxOf.invoke(null, new com.landawn.abacus.query.SqlDialect.ProductInfo("MySQL", "8"), configuredSrc);
            final Object oracleSyntax = rowSyntaxOf.invoke(null, new com.landawn.abacus.query.SqlDialect.ProductInfo("Oracle", "21"), configuredSrc);
            final Object snowflakeSyntax = rowSyntaxOf.invoke(null, new com.landawn.abacus.query.SqlDialect.ProductInfo("Snowflake", "8"), configuredSrc);
            final Object hsqldbSyntax = rowSyntaxOf.invoke(null, new com.landawn.abacus.query.SqlDialect.ProductInfo("HSQL Database Engine", "2"),
                    configuredSrc);
            final Object pgSyntax = rowSyntaxOf.invoke(null, new com.landawn.abacus.query.SqlDialect.ProductInfo("PostgreSQL", "16"), configuredSrc);
            final Object h2Syntax = rowSyntaxOf.invoke(null, new com.landawn.abacus.query.SqlDialect.ProductInfo("H2", "2"), metadataSrc);
            assertNotNull(mssqlSyntax);
            assertNotNull(sybaseSyntax);

            // mayNeedLiteralScan (L4873, L4895, L4898)
            final Method mayNeedScan = DaoImpl.class.getDeclaredMethod("mayNeedLiteralScan", String.class, rowSyntaxClass, boolean.class);
            mayNeedScan.setAccessible(true);
            assertTrue((Boolean) mayNeedScan.invoke(null, "name = Q'[abc]'", oracleSyntax, false));
            assertTrue((Boolean) mayNeedScan.invoke(null, "name = Q'[abc]'", null, false));
            assertFalse((Boolean) mayNeedScan.invoke(null, "name = Q'[abc]'", mysqlSyntax, false));
            assertTrue((Boolean) mayNeedScan.invoke(null, "id > 0 // note", snowflakeSyntax, false));
            assertFalse((Boolean) mayNeedScan.invoke(null, "id > 0", snowflakeSyntax, false));
            assertTrue((Boolean) mayNeedScan.invoke(null, "id > 0 -- note\r", hsqldbSyntax, false));
            assertTrue((Boolean) mayNeedScan.invoke(null, "id > 0 -- note\r\n", mysqlSyntax, false));
            assertFalse((Boolean) mayNeedScan.invoke(null, "id > 0 -- note\n", mysqlSyntax, false));

            // handleLimit (L4793-4794)
            final Method handleLimit = DaoImpl.class.getDeclaredMethod("handleLimit", com.landawn.abacus.query.condition.Condition.class, int.class,
                    boolean.class);
            handleLimit.setAccessible(true);
            final var critWithOrder = com.landawn.abacus.query.condition.Criteria.builder()
                    .where(com.landawn.abacus.query.Filters.expr("id > 0 ORDER BY id"))
                    .orderBy("name")
                    .build();
            assertNotNull(handleLimit.invoke(null, critWithOrder, 5, true));
            assertNotNull(handleLimit.invoke(null, com.landawn.abacus.query.Filters.expr("id > 0 ORDER BY id LIMIT 5"), 1, true));

            // stripTrailingRowClauses with proxy == null (L5058-5059)
            final Method strip1 = DaoImpl.class.getDeclaredMethod("stripTrailingRowClauses", com.landawn.abacus.query.condition.SqlExpression.class);
            strip1.setAccessible(true);
            final var slashExpr = com.landawn.abacus.query.Filters.expr("id > 0 // ORDER BY id");
            assertSame(slashExpr, strip1.invoke(null, slashExpr));

            // resolveRowSyntax with cached != null and detectedSyntax == null (L5086-5088, L5102)
            final Method resolveSyntax = DaoImpl.class.getDeclaredMethod("resolveRowSyntax", com.landawn.abacus.jdbc.dao.DaoBase.class,
                    com.landawn.abacus.util.Holder.class, java.util.concurrent.atomic.AtomicReference.class);
            resolveSyntax.setAccessible(true);
            final var cachedRef = new java.util.concurrent.atomic.AtomicReference<>(h2Syntax);
            assertSame(h2Syntax, resolveSyntax.invoke(null, null, null, cachedRef));
            final CloseVmErrorQueryDao h2Dao = JdbcUtil.createDao(CloseVmErrorQueryDao.class, h2);
            assertNotNull(resolveSyntax.invoke(null, h2Dao, null, null));

            // scanRowClauses comprehensive lexer branches (L5161-5436)
            final Method scan6 = DaoImpl.class.getDeclaredMethod("scanRowClauses", String.class, rowSyntaxClass, com.landawn.abacus.jdbc.dao.DaoBase.class,
                    com.landawn.abacus.util.Holder.class, java.util.concurrent.atomic.AtomicReference.class, literalContextClass);
            scan6.setAccessible(true);
            final Object standardSyntax = rowSyntaxClass.getDeclaredField("STANDARD").get(null);

            // Embedded CR, MySQL # vs #{, column comment vs subtraction (L5161-5168)
            assertNotNull(scan6.invoke(null, "id > 0 -- note\r AND id < 5", standardSyntax, h2Dao, null, null, predicateCtx));
            assertNotNull(scan6.invoke(null, "id > 0 -- note\r\n AND id < 5", mysqlSyntax, null, null, null, predicateCtx));
            assertNotNull(scan6.invoke(null, "id > 0 -- note\n AND id < 5", mysqlSyntax, null, null, null, predicateCtx));
            assertNotNull(scan6.invoke(null, "id = #{id}", standardSyntax, h2Dao, null, null, predicateCtx));
            // H2 has no '#' comment, but the dialect-less builder would drop "# note": the literal is rejected, not truncated.
            assertInstanceOf(IllegalArgumentException.class,
                    assertThrows(InvocationTargetException.class, () -> scan6.invoke(null, "id > 0 # note", standardSyntax, h2Dao, null, null, predicateCtx))
                            .getCause());
            assertNotNull(scan6.invoke(null, "id > 0 # note", mysqlSyntax, null, null, null, predicateCtx));
            assertNotNull(scan6.invoke(null, "a - b", h2Syntax, null, null, null, columnCtx));
            assertThrows(InvocationTargetException.class, () -> scan6.invoke(null, "a -- note", h2Syntax, null, null, null, columnCtx));

            // Executable MySQL comment & optimizer hint with inner opener (L5180, L5185)
            assertThrows(InvocationTargetException.class, () -> scan6.invoke(null, "/*!50000 id > 0 */", mysqlSyntax, null, null, null, predicateCtx));
            assertNotNull(scan6.invoke(null, "/*!50000 id > 0 */", h2Syntax, null, null, null, predicateCtx));
            assertThrows(InvocationTargetException.class, () -> scan6.invoke(null, "/*+ /* hint */ id > 0", oracleSyntax, null, null, null, predicateCtx));
            assertThrows(InvocationTargetException.class, () -> scan6.invoke(null, "/*+ /* hint */ id > 0", mysqlSyntax, null, null, null, predicateCtx));
            assertNotNull(scan6.invoke(null, "/*+ /* hint */ */ id > 0", pgSyntax, null, null, null, predicateCtx));

            // HSQLDB charset prefix with escaped quote, SQLite parameter, unresolvedDao triggers (L5226, L5231-5232, L5243)
            assertNotNull(scan6.invoke(null, "_utf8'a\\' = 'x'", hsqldbSyntax, null, null, null, predicateCtx));
            assertNotNull(scan6.invoke(null, "id = $param AND code = :c", sqliteSyntax, null, null, null, predicateCtx));
            assertNotNull(scan6.invoke(null, "id = $a(b)", standardSyntax, h2Dao, null, null, predicateCtx));

            // Brackets, unterminated / escaped quotes, H2 adjacent strings, Postgres unterminated E' (L5267-5302)
            assertNotNull(scan6.invoke(null, "a[1] = 1 AND b ] c", pgSyntax, null, null, null, predicateCtx));
            assertNotNull(scan6.invoke(null, "id = 'abc\\", standardSyntax, h2Dao, null, null, predicateCtx));
            assertNotNull(scan6.invoke(null, "id = \"abc\\def\"", standardSyntax, h2Dao, null, null, predicateCtx));
            assertThrows(InvocationTargetException.class, () -> scan6.invoke(null, "id = 'a' -- note\n 'b'", standardSyntax, h2Dao, null, null, predicateCtx));
            assertNotNull(scan6.invoke(null, "id = E'a\\'\n'unterminated", pgSyntax, null, null, null, predicateCtx));

            // Hash params, colons, FETCH FIRST/NEXT/OTHER, LIMIT expressions & functions, repeated ORDER BY (L5327-5436)
            for (final String sql : List.of("id = #{id}", "id = #", "id = #a", "id::int = 1", "id:", "id = :_id", "id = :1", "id > 0 FETCH NEXT 5 ROWS ONLY",
                    "id > 0 FETCH FIRST 5 ROWS ONLY", "id > 0 FETCH OTHER", "id > 0 LIMIT [1]", "id > 0 LIMIT (1)", "id > 0 LIMIT @n", "id > 0 LIMIT -1",
                    "id > 0 LIMIT +1", "id > 0 LIMIT NULL", "id > 0 LIMIT fn(1)", "id > 0 LIMIT s.fn(1)", "id > 0 LIMIT \"fn\"(1)", "id > 0 LIMIT fn + 1",
                    "id > 0 ORDER BY id ORDER BY name")) {
                assertNotNull(scan6.invoke(null, sql, pgSyntax, null, null, null, predicateCtx), sql);
            }
        }
    }
}
