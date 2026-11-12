# Whole-tree review 2026-11-09 (base `fa063980`, tag `review-1109-base`)

Fresh line-by-line review of every class under `src/main/java` (bugs, Javadoc accuracy, performance, memory), split
into 36 disjoint scopes, each reviewed in its own worktree: JdbcUtil x5, AbstractQuery x4, DaoImpl x5 (`createDao`'s
~6,000-line body owned by line range), Jdbc x3, DataTransferUtil x2, JdbcCodeGenerationUtil x2, NamedQuery x2,
CallableQuery, ResultSetProxy and 11 groups of the smaller files (dao interfaces, DaoUtil/JoinInfo, transactions,
Spring/utilities, annotations). `SqlExecutor.java` (commented-out archive) was skipped. Every scope reports that its
range was read end to end.

## Fixed

| Area | Severity | Defect -> outcome | Test (fails without the fix) |
| --- | --- | --- | --- |
| `DataTransferUtil.copy(PreparedStatement, PreparedStatement, ...)` (all copy/copyFrom/copyTable paths) | LOW-MED | A parameter setter throwing an undeclared checked exception skipped `clearFailedBatch`: rows already queued on the caller's insert statement were inserted by its next `executeBatch()`. Catch widened to `Throwable` (precise rethrow). | `DataTransferBatchFailureIntegrationTest#copyBindingThatThrowsAnUndeclaredCheckedExceptionDiscardsQueuedRows` |
| `DataTransferUtil.clearFailedBatch` | LOW | An undeclared checked exception from `clearBatch()` replaced the primary failure; now suppressed on it (interrupt flag re-set). | `#undeclaredCheckedCleanupFailureIsSuppressedOnTheCopyFailure` |
| `DataTransferUtil` import loops (`importDatasetRows`, `importData(Iterator, ...)`, `importCsv(Reader, ...)`) | LOW | Same as the copy path, for a setter, filter or iterator. | `#undeclaredCheckedCallbackFailureDiscardsQueuedRows` (4 cases) |
| `JdbcUtil.hasDelimitedIdentifierPart` (`tableExists`, `getColumnNames`) | LOW | Scanned the untrimmed name while `splitQualifiedSqlIdentifier` trims outer control characters: `"\u0001\"MixedCase\""` ran an unquoted, case-folding probe. | `JdbcUtilIdentifierMetadataIntegrationTest$UnquotedIdentifiers#delimitedNamesAfterAnOuterControlCharacterNeverRunAnUnquotedProbe` |
| `JoinInfo.assignJoinPropEntities` (`setJoinPropEntities`, batch `loadJoinEntities`) | LOW | Source entities with an equal join key shared one grouped `List`: clearing one entity's join collection emptied the others'. Later entities now get their own copy. | `JoinInfoTest#testSetJoinPropEntities_EqualSourceKeys_GetSeparateCollections` |
| `JdbcCodeGenerationUtil.isGenericTypeArgumentStart` | LOW | `new @Ann Type<A, B>()`, `new <A, B>Gen()`, `new Outer<A, B>.Inner<C, D>()` in an additional-body field initializer were split at the comma -> IAE for valid Java (checked with javac 25). | `JdbcCodeGenerationFieldParsingTest#parseAdditionalFieldDeclaration_keepsTypeArgumentsOfInstanceCreations` (7 of 9 cases) |
| `JdbcCodeGenerationUtil.generateEntityClass` | LOW | A `null` converted field name with an immutable `excludedFields` (`List.of`) threw NPE instead of the documented IAE. | `JdbcCodeGenerationEntityTest#testGenerateEntityClass_NullConvertedFieldNameWithImmutableExcludedFieldsIsRejected` |

Javadoc: `InsertOps`/`UncheckedInsertOps`/`CrudInsertOps`/`UncheckedCrudInsertOps` (8 sites: the non-update DAO SQL gate
of `batchInsert`/`batchSave(namedInsertSql, ...)` applies also to a `null`/empty collection); `NamedQuery.setTimestamp(String,
ZonedDateTime|OffsetDateTime|Instant)` (JDK 25 throws, JDK 21 overflows; "JDK 23" was unverified).

Performance / memory: no change met the bar (each candidate was per-call metadata work or not a clear win).

## Reported, not fixed (owner decisions)

- `AbstractQuery.queryThenApply/queryThenAccept(Class, ...)`, `query(Class)`: a non-bean class is rejected without closing
  the query, so `JdbcUtil.prepareQuery(ds, sql).queryThenApply(String.class, f)` leaks the statement and connection.
  Documented on purpose; `list(Class)`/`stream(Class)` close.
- `NamedQuery.addBatchParameters(Iterator)`: a `null` row (single-placeholder SQL only) clears bindings, so later bean rows
  lose a pre-bound reserved `:now`/`:sysTime`/`:sysDate` and bind SQL `NULL`, against the "bean rows retain pre-bound
  values" doc. Contrived (SQL whose only parameter is a pre-bound reserved name).
- `JdbcCodeGenerationUtil.resolveKeyColumnNames`: columns `id` and `ID` -> "Ambiguous key column" even for the exact name
  (matches the documented case-insensitive contract).
- `DaoImpl` `REQUIRES_NEW` wrapper calls `proxy.dataSource()` a second time instead of the local (unstable routes only).
- `DaoImpl.copyHeldValue`: a container held by an `Optional`/`Nullable` of unresolved type is JSON-copied without element
  types (held `HashSet<MyEnum>` -> `HashSet<String>`), unlike a root container.
- Undeclared-checked family, driver/LOB-only triggers: `JdbcUtil.materializeBlob/Clob`, `freeBlob/Clob`,
  `writeBlobToFile/ClobToFile`, `getSearchPathSchemas` (skips the savepoint rollback on an `Error`), `AbstractQuery.addBatch()`
  and statement-property setters, `DataTransferUtil.exportCsv(ResultSet, Collection, Writer)`.
- `JdbcUtil.executeQuery(PreparedStatement)`: the fresh result set is not closed if the `finally` log/clear step throws
  an `Error` (released with the statement). Two reviewers.
- `JdbcUtil.isTableNotExistsException` message fallback matches any "not found"/"does not exist" text.
- `JdbcUtil.MethodValue.computeValue` catches only `NoSuchMethodException` (a `LinkageError` from a JPA provider propagates).
- `TransactionContext`: a driver reporting `TRANSACTION_NONE` but accepting levels gets `setTransactionIsolation(0)`.
- `JoinEntityReadOps`: in a transaction, parallel join loads run every remaining task after one fails (same first exception).
- Doc gaps: five `AbstractQuery.setObject(..., sqlType|SQLType|Type)` close the query before IAE without saying so (as do ~110
  other `@throws IAE` in the file); multi-name `loadJoinEntities*` `@throws IAE` omit null/empty names; parallel
  `@throws UncheckedInterruptedException` omits a task's own `InterruptedException`; `UnresolvedTransaction` NPE for null
  `tables`; `SpringApplicationContext` two bridge beans; `DaoImpl` remembered non-routed join-DAO misses are not logged.
- Minor: `DefaultDaoCache`/`DaoCacheByMap` clear the whole cache for a table name containing `#`; generated entity source has a
  blank line after `package` only with a jakarta import; `iterateAllResultSets` close on a closed statement logs a WARN.

Previously reported items (11-02 SUMMARY "Reported, not fixed") were re-seen without new evidence and not repeated.

## Verification

- Full suite on the merged tree (`mvn -o -Djacoco.skip=true clean test`, JDK 25): **7,787 tests, 0 failures, 0 errors,
  52 skipped** (the MySQL-only class).
- `mvn -o javadoc:javadoc` (`doclint=all`): generated, 0 warnings, 0 errors.
- The 15 changed files in the checkout are byte-identical to the tested merge tree; `git diff --check` is clean.
- Each behaviour fix was checked fail-before by its reviewer (fix reverted -> its new test fails).
