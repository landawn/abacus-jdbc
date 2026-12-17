# Whole-tree review 2026-12-15 (base `a0217a9c`, tag `review-1215-base`)

Fresh line-by-line review and fix round of every class under `src/main/java` (bugs, inconsistencies, performance,
memory, dead code), split into 40 disjoint scopes, each reviewed and fixed in its own git worktree: JdbcUtil x5,
DaoImpl x5, AbstractQuery x4, Jdbc x3, JdbcCodeGenerationUtil x3, DataTransferUtil x2, CallableQuery x2, then
NamedQuery, ResultSetProxy, DaoUtil, the join/transaction/lock/Spring/SQL-literal groups, the DAO interfaces (4 scopes),
the annotations and the remaining small files. Every scope reports that its range was read end to end. The scopes were
3-way merged, an integration pass applied the cross-scope follow-ups and the findings of a `/code-review` of the merged
fixes, and the result was verified as one tree. User-facing changes are in `CHANGES.md` under `## 4.10.1`.

## Fixed

| Area | Severity | Defect -> outcome | Test (fails without the fix) |
| --- | --- | --- | --- |
| `AbstractQuery` `list`/`findFirst`/`findOnlyOne`/`stream(RowMapper)` | MED | Handles read by `ColumnOne.GET_BLOB/GET_CLOB/GET_OBJECT` leaked when a later row, duplicate row or close failed (only `ResultExtractor.toList` released them). | `AbstractQueryColumnOneHandleOwnershipTest` |
| `Jdbc.ColumnOne.get(Class/Type)` | MED | Mappers were not `OwnedColumnMapper`, so list extractors / OUT methods / query methods never released their handles. | `JdbcColumnOneTypeMapperOwnershipTest` |
| `Jdbc.BiRowMapper.toMap(BiPredicate, IntFunction)`, `toMap(RowExtractor...)`, getter-based mappers | MED/LOW | Rejected, displaced and partially read handles were dropped without `free()`. Also `RowMapper.toArray/toList/toCollection(ColumnGetter)` (integration). | `JdbcBiRowMapperFilteredMapHandleTest`, `JdbcGetterRowHandleReleaseTest`, `JdbcRowMapperGetterForAllHandleReleaseTest` |
| `JdbcCodeGenerationUtil.checkFieldNamedJavaObscuresNoPackage` | MED | `java` field + array field + builder + body overriding equals/hashCode/toString generated uncompilable source. | `JdbcCodeGenerationBuilderJavaFieldTest` |
| `JdbcWorkerFactory` lock scheduler (`DBLock`) | MED (memory) | Always grew to 8 threads for one lock and never shrank; now one per open lock, at most 8, shrinks after bursts. | `JdbcWorkerFactoryLockSchedulerTest`, `JdbcWorkerFactoryLockSchedulerShrinkTest` |
| `DaoImpl.typedUpdateProps` | LOW (breaking) | Map/propName `update` wrote `@Transient`/`@JoinedBy` keys to a column; now IAE like `update(entity, propNames)`. Interface Javadoc updated. | `DaoImplMapUpdateWriteTargetTest`, `DaoImplPropNamesUnmappedPropertyTest` |
| `DaoImpl.copyHeldValue` (JSON cache) | LOW-MED | Container held by `Optional`/`Nullable` lost its class on a hit. | `DaoImplJsonHeldContainerCopyTest` |
| `DaoSqlLiterals.stringChain` (HSQLDB) | LOW-MED | Rewrite made an invalid `'...' UESCAPE` chain valid with a different value. | `DaoSqlLiteralsUescapeTest` |
| `CallableQuery.queryAndGetOutParameters` | LOW | First result-set close failure was logged and the value returned. | `CallableQueryOutParamFirstResultCloseTest` |
| `TransactionContext` isolation restore | LOW-MED | Restored `TRANSACTION_NONE` via `setTransactionIsolation(0)`. | `TransactionContextNoneIsolationRestoreTest` |
| `RollbackActionLog.IdSnapshot.run` | LOW | Restored mutable ID shared with the snapshot. | `RollbackActionLogRestoredIdCopyTest` |
| `JdbcUtil` driver loading / Oracle classes | LOW | URL-only `createConnection` used abacus-common's loader (then preferred a TCCL copy, fixed in integration); SQL extractor and `oracle.sql.TIMESTAMP` reads failed with linkage/cast errors for a foreign driver copy (also `ResultSetProxy`). | `JdbcUtilDriverClassLoadingTest`, `JdbcUtilUrlDriverCopySelectionTest`, `ResultSetProxyOracleDriverCopyTest` |
| `DaoUtil.executeUpsert`, `JoinEntityDeleteOps.deleteInTransaction` | LOW | DAO with `dataSource() == null` failed with IAE from `beginTransaction(null)`. | `DaoUtilExecuteUpsertTest`, `JoinEntityDeleteOpsNullDataSourceTest` |
| `Jdbc.ResultExtractor.toMergedList` | LOW | Handles of the intermediate dataset leaked when merging failed. | `JdbcMergedListHandleReleaseTest` |
| `Jdbc.DaoCacheByMap` | LOW (breaking) | Record equality/hashCode/toString walked the mutable cache; now identity. | `JdbcDaoCacheByMapIdentityTest` |
| `DataTransferUtil` | LOW | VM error on file-writer close was suppressed; sub-ms `batchInterval` did not pause. | `DataTransferUtilExportFileCloseTest`, `DataTransferUtilSubMillisecondBatchIntervalTest` |
| `JdbcCodeGenerationUtil` | LOW | srcDir directory target -> IAE instead of `UncheckedIOException`; comments around `VALUES` rejected; null connection from a DataSource -> NPE (integration). | `JdbcCodeGenerationSrcDirWriteTest`, `JdbcCodeGenerationInsertConversionCommentTest`, `JdbcCodeGenerationNullConnectionTest` |
| `JdbcUtil` misc | LOW | `prepareNamedQuery(ds, ...)` argument order; spurious WARN closing an unused all-results stream; `E extends Throwable` for the SQL-log/Spring-ignore wrappers. | `JdbcUtilNamedQueryArgumentOrderTest`, `JdbcUtilAllResultSetsClosedStatementTest`, `JdbcUtilThrowableCallbackBoundTest` |
| `SpringTransactionOwners` | LOW | Unsettled-transaction warning never named the failure. | `SpringTransactionOwnersFailureWarningTest` |
| `AbstractQuery.extractResults` | perf | `streamAllResultSets(BiResultExtractor.TO_DATASET)` read metadata twice (cancellation kept, integration). | `AbstractQueryBiDatasetStreamCancellationTest` |
| `JoinInfo` batch SQL | perf | Single-key batch select/delete SQL rebuilt per chunk. | `JoinInfoBatchSqlTemplateTest` |

Cleanup: removed `JdbcUtil.setParameters(PreparedStatement, int, Object[], Type[])`, `DaoUtil.isTextKeyType`, no-op
`JoinInfo.retainDaoJoinInfo/releaseDaoJoinInfo` + `PooledDao.joinBeanInfo/tableName`, dead branches in `DaoImpl`
(`writeTarget`, `validateBindNames`, `parseNamedInsertSql`), narrower visibility (`CallableQuery.getVendorTypeNumber`,
`DataTransferUtil.NULL_CHAR_ARRAY`); new `cs` constants replace string literals. About 120 Javadoc corrections.

## Reported, not fixed (owner decisions)

- `DaoImpl.createQueryFunctionByMethod`: ~300 lines of row-mapper/extractor dispatch are unreachable (the only caller
  passes `false` for both flags); kept on purpose for a planned feature. Ready patch:
  scratchpad `findings/s09-createQueryFunctionByMethod-dead-callback-branches.patch` (+64/-367, 13 reflection tests to edit).
- JSON cache: nested container positions (`List<Map>` holding `LinkedHashMap` rows) still come back as the default class;
  a fix changes type resolution for every container position and 8 pinned tests.
- `Dao` only: raw-SQL `prepareQuery`/`prepareNamedQuery` with generated keys could move to `InsertOps` so
  `NonUpdateDao` can use them.
- `DBLock.tryLock`: normal contention logs a WARN with a stack trace when the timeout runs out.
- `JdbcUtil.skip(null, n <= 0)` returns before the null check (pinned by `JdbcUtilTest`).
- `DaoUtil.checkMissingJoinKeysAndCollectAbsent`: unreachable `entityClass == null` branch (needs coordinated test edits).
- `SpringApplicationContext` is `@Internal` but documented for `@Bean` use.
- Minor: `AbstractQuery/CallableQuery.setObject(..., Type)` do not call `observeBinding` (unreachable from DAOs);
  `executeThen*` callbacks must drain MySQL streaming results themselves (documented, not automated).

## Verification

- Full suite on the merged tree (`mvn -o clean test`, JaCoCo on, JDK 25): **14,984 tests, 0 failures, 0 errors,
  58 skipped** (the MySQL-only class).
- `mvn -o javadoc:javadoc` (doclint=all): BUILD SUCCESS, 0 warnings.
- `node scripts/test-maintenance.mjs --check`: no ownership/discovery problems, duplicate candidates or assertion findings.
- Each behaviour fix was checked fail-before by its reviewer (fix reverted -> new test fails).
- The checkout's changed files equal the verified tree (line endings kept per file).

## Follow-up 2026-12-16: external review of this round (10 issues, all fixed)

| # | Area | Fix | Test (fails without the fix) |
| --- | --- | --- | --- |
| 1, 9 | `JdbcWorkerFactory.LockScheduler` | A cancelled refresh still blocked in JDBC kept counting as done, so the pool shrank under it and starved other locks' refreshes. Tasks are now wrapped (`LockTask`) and counted live until their current run returns; an O(1) live-task counter replaces the per-run scan of all pending tasks. | `JdbcWorkerFactoryLockSchedulerCancelledRunTest` |
| 2, 3 | `Jdbc.BiRowMapper.toMap(BiPredicate, ...)`, `toMap(RowExtractor, ...)` | Join the list collector's cleanup scope (rejected/displaced handles freed only if no delivered row holds them); a pre-populated supplier map is protected on every path. | `JdbcBiRowMapperFilteredMapCollectorHandleTest` |
| 4 | `Jdbc.RowMapper.addOwnedColumns` | A handle declined by `Collection.add` (a `Set` holding an equal one) is freed. | `JdbcRowMapperDeclinedCollectionHandleTest` |
| 5 | `DaoImpl` JSON cache | The held container keeps its class also on the `copyJsonContainerTree` path (null key, date/time values); Javadoc narrowed to that container. | `DaoImplJsonHeldTreeCopiedContainerTest` |
| 6 | `JdbcCodeGenerationUtil` | A user-declared `<Class>Builder` only skips the builder `toString()` check when it declares its own `toString()`. | `JdbcCodeGenerationBuilderClassToStringTest` |
| 7 | `Jdbc.ResultExtractor.toMergedList` | After a successful merge, dataset handles no merged entity holds are freed (walk only when the dataset holds handles). | `JdbcMergedListUnmergedHandleReleaseTest` |
| 8 | `JdbcUtil.createConnection` | A driver visible only to the context class loader is used directly via `Driver.connect` (instance cached per class in a `ClassValue`). | `JdbcUtilForeignDriverConnectionTest` (+ 2 pinned tests in `JdbcUtilConnectionTest` updated) |
| 10 | `DaoUtil.executeUpsert`, `JoinEntityDeleteOps` | With `dataSource() == null`, multi-row `batchUpsert` and multi-property join deletes now fail with `IllegalStateException` before any statement (they promise one transaction); single-row/single-property cases still run. Javadoc of both twins updated. | `DaoUtilExecuteUpsertTest`, `JoinEntityDeleteOpsNullDataSourceTest` (updated) |

Verification: full suite `mvn -o clean test` with JaCoCo: **15,031 tests, 0 failures, 0 errors, 58 skipped**; `javadoc:javadoc`
(doclint=all) 0 warnings; `test-maintenance --check` clean. Fixed in isolated copies of the working tree, merged and copied back
after confirming the working tree had not changed since the snapshot.
