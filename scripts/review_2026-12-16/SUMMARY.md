# Whole-tree review 2026-12-16 (base = working tree on top of `a0217a9c`, uncommitted)

Fresh line-by-line review of every class under `src/main/java` (110 files, ~131K lines) for bugs and Javadoc accuracy,
split into 40 disjoint scopes (JdbcUtil x5, DaoImpl x5, AbstractQuery x4, Jdbc x3, JdbcCodeGenerationUtil x3,
DataTransferUtil x2, CallableQuery x2, then NamedQuery, ResultSetProxy, DaoUtil, the join/transaction/lock/Spring/SQL-literal
groups, the DAO interfaces (4 scopes), the annotations and the remaining small files). Each scope worked in its own copy
of the tree; the copies were 3-way merged, and an integration pass handled the cross-scope items. Every behaviour fix
has a test that fails without it. User-facing entries: `CHANGES.md` `## 4.10.1` (last 16 bullets).

## Fixed

| Area | Severity | Defect -> outcome | Test |
| --- | --- | --- | --- |
| `DataTransferUtil` CSV export from SQL | MED | Ran `ParsedSql.parameterizedSql()`, which drops comments: optimizer hints and MySQL `/*! */` comments silently lost. Now runs the SQL as written; trailing `;` still stripped. | `DataTransferUtilExportSqlCommentTest`, `DataTransferUtilExportTrailingSemicolonTest` |
| `DaoImpl.jsonRootCopyClass` (JSON cache) | MED | Declared `Queue`/`Deque`/`BlockingQueue`/`ConcurrentNavigableMap` + unconstructible JDK view -> every call failed. Ordered default containers per kind. One pinned `assertThrows` in `DaoCacheJsonOuterContainersTest` updated. | `DaoImplJsonRootQueueCopyClassTest` |
| `DBLock.expiryTimestamp` | MED | `liveTime` like `Long.MAX_VALUE` -> expiry beyond year 9999, rejected by DBs -> lock never acquired. Capped at 9999-12-31 (`DBLockTest` assertion updated). | `DBLockExpiryClampTest` |
| `DBLock.tryLock(..., retryInterval)` | LOW | Last wait used up the timeout and returned `null` without the retry. | `DBLockFinalAttemptTest` |
| `SpringTransactionTracker.afterRollback` | LOW | NESTED commit failing before savepoint release was treated as a savepoint rollback; IDs of rows still in the outer tx were reset. (2 mocks in `SpringTransactionOwnersTest` aligned with real Spring.) | `SpringTransactionTrackerNestedCommitFailureTest` |
| `DaoImpl` custom INSERT `Optional<ID>` | LOW | Empty when the driver returned no key; `ID`/`List<ID>` returned the entity id. | `DaoImplOptionalInsertIdTest` |
| `DaoImpl` null `dataSource()` | LOW | Multi-row batch writes / multi-owner `deleteJoinEntities` / custom batch `@Query` failed with unrelated IAE; now ISE like `batchUpsert`. | `DaoImplNullDataSourceBatchTest` |
| `DaoImpl` named procedure + `injectCurrentTimeParameters` | LOW | Unannotated arguments bound by position collided with `:now`/`:sysTime`/`:sysDate` markers; every call failed. Now rejected at DAO creation (UOE); `Query#procedure()` doc. | `DaoImplProcedureSysTimePositionalInputTest` |
| `DaoImpl.forwardedMethodName` + `CrudReadOps.batchGet` | LOW | `list` override editing the forwarded selection failed (UOE) inside cache scope/@Transactional; a callback changing the caller's `selectPropNames` mid-`batchGet` could drop rows. Snapshot once, fresh editable copy per batch. | `DaoImplForwardedSelectionMutabilityTest`, `CrudReadOpsBatchGetSelectionSnapshotTest` |
| `DaoImpl` paginate / `checkPropNamesToUpdate` | LOW | Selected-name check ran after the condition check (may open a connection); quoted raw assignment target not compared with other targets. | `DaoImplPaginateArgumentOrderTest`, `DaoImplDelimitedUpdateTargetTest` |
| `JdbcUtil.withJoinedByPropertiesExcluded` | LOW | `SortedSet` exclusions lost their comparator for entities with `@JoinedBy`. | `JdbcUtilPropNamesSortedExclusionTest` |
| `AbstractQuery.closeAfterSingleRead` | LOW | Handle freed after the query closed (connection already back in the pool) when `ResultSet.close()` failed. | `AbstractQuerySingleReadCloseFailureReleaseTest` |
| `AbstractQuery` + `Jdbc` getter-based row mappers | LOW | Completed-row handles leaked on duplicate row / failed close in `find*`/`stream`; `toRowMapper()`/`toBiRowMapper()` adapters lost shared cleanup. | `AbstractQueryGetterRowOwnershipTest`, `JdbcRowMapperAdapterHandleReleaseTest` |
| `Jdbc.fillSuppliedMapRow` | LOW | Pre-populated map rejecting a value (`put` throws) leaked the handle. | `JdbcPrePopulatedMapRejectedHandleTest` |
| `Jdbc.collectRows` | LOW (internal) | Negative limit advanced the cursor then threw. | `JdbcRowCollectorNegativeLimitTest` |
| `ResultSetProxy.wrapStreaming` | LOW | Null `rs` reported as `'delegate' cannot be null`. | `ResultSetProxyWrapStreamingArgumentTest` |
| `JdbcCodeGenerationUtil` | LOW | Class named `Data`/`Builder`/... (table `data`) rejected; `@Target(TYPE_USE)` table annotation rejected; misleading `java`-field message. 4 pinned tests updated. | `JdbcCodeGenerationUtilLombokNamedClassTest`, `JdbcCodeGenerationTypeUseTableAnnotationTest`, `JdbcCodeGenerationJavaFieldToStringMessageTest` |

New tests pinning existing behaviour (no fix): `AbstractQueryTimestampOverflowCloseTest`,
`CallableQueryOutParamColumnOneGetOwnershipTest`, `JoinEntityDeleteOpsByTypeNullDataSourceTest` (closes prior test gaps).

About 350 Javadoc corrections, e.g. `@throws` for Timestamp overflow / missing metadata / query-closed state, LOB-handle
ownership notes, `upsert` with primitive defaults, `executeThen*` and OUT-parameter examples that closed or skipped
intermediate result sets (breaks MySQL Connector/J streaming), broken `JoinInfo` examples, `Propagation` rollback-only
semantics, `Handler` stacking, `SqlScript` false claim, `QueryOperation` return-type rules.

Reverted during integration: s09's "only static fields of nested classes count as Handler fields" — it contradicted the
pinned `DaoImplQueryValidationTest` `InstanceHandlerDao` rejection (guard against a holder field left non-static).

## Reported, not fixed (owner decisions / low value)

- Nested handler classes with an instance `Jdbc.Handler` field still make `createDao` throw IAE (see revert above).
- `@Transactional` method on a DAO with `dataSource() == null` still fails with the IAE from `beginTransaction(null)`.
- Quoted vs unquoted spellings of one column (`"Code"` vs `Code`) in update targets are not treated as the same column (DB-dependent).
- `CrudJoinEntityReadOps.batchGet` hands `list` an unmodifiable selection snapshot (looks deliberate).
- KRYO cache cannot copy the JDK queue/deque views fixed for JSON (Kryo needs a no-arg constructor).
- `createConnection(driverClass, ...)` goes through `DriverManager`, which may pick another registered driver accepting the URL (documented).
- `getDBProductInfo` NPE on a driver returning null metadata; `releaseConnection` with a cycle of Spring proxies.
- One-shot `executeQuery` of a multi-result CALL on Connector/J streaming closes the first result (unverified without MySQL).
- Async query tasks queued on the default executor are not awaited by the shutdown hook.
- `DisposableRows` / `toDatasetAndThen` / `BiRowMapper.combine` do not free handles on some failure paths (not promised by docs).
- 4 unused public `cs` constants (`n`, `parameterNames`, `propsToUpdate`, `selectPropName`); `DaoSqlLiterals`/`SqlIdentifierUtil` test-only helpers.
- ~19 raw-SQL `prepare*` defaults read `dataSource()` before checking `sql` (wrong parameter named only when `dataSource()` is null).
- DuckDB block comments treated as non-nesting (unverified); named parameters reject camelCase Java keywords (matches entity generator).
- CSV export writes `java.sql.Date/Time/Timestamp` as ISO-8601 UTC instants (abacus-common format; documented).
- `JdbcUtil.getColumnValue` returns a raw `oracle.sql.DATE` with null metadata while `ResultSetProxy` converts it (comment made accurate).

## Verification

- Baseline before the round: 15,103 tests, 0 failures, 58 skipped.
- Merged + integrated tree, `mvn -o clean test` with JaCoCo, JDK 25: **15,229 tests, 0 failures, 0 errors, 58 skipped**.
- `mvn -o javadoc:javadoc` (doclint=all): 0 warnings. `node scripts/test-maintenance.mjs --check`: no problems.
- Checkout `src/` equals the verified tree (line endings kept per file); 52 modified + 26 new files.

## Follow-up 2026-12-17: external review of this round (12 findings, all fixed)

Each finding was reproduced by a test that failed before its fix (5 agents in isolated copies, then merged).

| # | Area | Fix | Test |
| --- | --- | --- | --- |
| 1 | `CrudReadOps.batchGet` | A row read without an ID (an override of `list` removed it) is never de-duplicated; later batches were dropped. | `CrudReadOpsBatchGetSelectionSnapshotTest` |
| 2 | `DaoImpl` `Optional<ID>` INSERT | Entity-id fallback only when a row was inserted (`AbstractQuery.insert` hook now receives the update count). | `DaoImplOptionalInsertIdTest`, `AbstractQueryExecutionTest` |
| 3 | `JdbcUtil.withJoinedByPropertiesExcluded` | Caller's set passed to `QueryUtil` unchanged; `@JoinedBy` names removed afterwards by exact spelling (a merged comparator set excluded `STATUS` for a `status` relationship). | `JdbcUtilPropNamesSortedExclusionTest` |
| 4 | `DaoImpl` procedure time markers | Checked for batch procedures and single Collection/array inputs too: time markers must follow every other marker (a List input with a later OUT marker is now rejected at creation). | `DaoImplProcedureSysTimePositionalInputTest` |
| 5 | `Jdbc` adapters | `toBiRowMapper()`/`toRowMapper()` keep single-column handle ownership (`ColumnOne.GET_BLOB`, `to(Blob.class)`). | `JdbcRowMapperAdapterHandleReleaseTest` |
| 6 | `DataTransferUtil` export | Terminator before trailing comments removed via abacus-query's tokenizer; `$`-quoted tails left as written. | `DataTransferUtilExportTrailingSemicolonTest` |
| 7 | `Jdbc`/`AbstractQuery` getter rows | Whole-row ownership only when every getter is predefined or `ColumnGetter.forType(Class)` (new `OwnedColumnGetter` marker); custom getters keep their values. `forType(Class)` no longer returns the same instance as `forType(Type)` for non-predefined classes. | `AbstractQueryGetterRowOwnershipTest` |
| 8 | `DaoImpl.checkPropNamesToUpdate` | First `=` outside `"..."`/`` `...` ``/`[...]`. | `DaoImplDelimitedUpdateTargetTest` |
| 9 | `DaoImpl` `@Transactional` | Null `dataSource()` -> `IllegalStateException` before the body for every propagation except SUPPORTS. | `DaoImplNullDataSourceBatchTest` |
| 10 | `JdbcCodeGenerationUtil` | Class named like a Lombok annotation + bare annotation in the body is reported even when that annotation is not emitted. | `JdbcCodeGenerationUtilLombokNamedClassTest` |
| 11 | `CacheSerialization` Javadoc | Root-container defaults per kind documented; stale `asLifoQueue` failure claim removed. | doc |
| 12 | `DBLockExpiryClampTest` | Ages the row, refreshes, asserts the renewed `update_time` and the exact clamped expiry. | test |

Verification: full suite `mvn -o clean test` with JaCoCo: **15,339 tests, 0 failures, 0 errors, 58 skipped**; `javadoc:javadoc`
0 warnings; `test-maintenance --check` clean (one duplicate parameterized method folded). Checkout `src/` equals the verified tree.
