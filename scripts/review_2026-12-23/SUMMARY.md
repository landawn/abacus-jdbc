# Whole-tree review 2026-12-23 (base = `0c7e35ab`, clean tree)

Fresh line-by-line review of every class under `src/main/java`: bugs, Javadoc, design, performance, memory and
unnecessary code. 30 disjoint scopes, each in its own copy of the tree; the copies were 3-way merged (no conflicts), and an
integration pass handled the cross-scope items. Independent agents then compared the merged tree with the base (transactions,
Spring tracking, DAOs, JdbcUtil/Jdbc, queries/code generation, Javadoc, and the integration changes). Every bug fix has a
test that fails without it. User-facing entries: `CHANGES.md` `## 4.10.1` (last 12 bullets).

Size: 60 main files changed (+3,585 / -5,756 lines); 28 new and 33 edited test classes.

## Fixed

| Area | Severity | Defect -> outcome | Test |
| --- | --- | --- | --- |
| `DaoImpl` Kryo cache (default) | MED | A method returning an `EnumMap`, a map view, `ArrayList.reversed()` or `Collections.synchronized*` failed on every cached call. Also `Map.entry(..)`, `Map.of(k, v).entrySet()` and the views of `TreeMap` views, `EnumMap` and `ConcurrentSkipListMap`. | `DaoImplKryoContainerViewCopyTest` |
| `DaoImpl` Kryo cache (default) | MED | Copies of `ConcurrentSkipListSet`/`PriorityBlockingQueue` silently lost their comparator (`[3,2,1]` came back `[1,2,3]`); `ImmutableEntry` failed on every cached call. Older than this round. | `DaoImplKryoContainerViewCopyTest` |
| `AbstractQuery`, `NamedQuery`, `CallableQuery` | LOW/MED | A binding call rejected on another thread closed the owner thread's query. | `AbstractQueryRejectedBindingTest` |
| `DaoImpl` `queryForSingleNonNull`/`queryForUniqueNonNull(..., RowMapper)` | LOW | JDBC handle leaked on a duplicate row or failed close. | `DaoImplNonNullMapperHandleReleaseTest` |
| `BatchProjection` | LOW | A `list` override delegating to a single-batch `batchGet` returned rows twice (entity with LOB/array/XML property). | `BatchProjectionEnclosingIdsTest` |
| `CrudReadOps` `batchGet`/`refresh`/`batchRefresh` | LOW | A `VirtualMachineError` while freeing handles was suppressed. | `CrudReadOpsHandleReleaseVmErrorTest` |
| `SpringTransactionTracker` | LOW | A throwing `savepointRollback` callback delayed, or without synchronization lost, the ID restoration of a later rollback. | `SpringTransactionTrackerSavepointCallbackFailureTest` |
| `JdbcUtil.skip` | LOW | WARN + stack trace on every skip when the driver reports no row position (MySQL streaming). | `JdbcUtilSkipUnreportedPositionTest` |
| `JdbcCodeGenerationUtil` | LOW | `final` type pattern in an initializer misread; two regressions unreleased so far (builder class with a constructor skipped the collision check; `address.Kind` rejected). | `JdbcCodeGenerationInstanceofPatternTest`, `JdbcCodeGenerationBuilderClassConstructorTest`, `JdbcCodeGenerationNestedMemberTypeTest` |
| `DaoSqlLiterals` | LOW, SQLite only | Quoted alias ending in a backslash after a named parameter. | `DaoSqlLiteralsSqliteParameterAliasTest` |

Defects introduced by this round and fixed before it ended: rollback and connection release skipped when creating the
wrapper exception itself failed (`TransactionContextFailureWrappingErrorTest`); handle lent through its superclass freed
(`JdbcRowExtractorLentHandleTest`).

Second pass over the finished diff: seven fresh reviewers (JdbcUtil group; Jdbc/DaoImpl/BatchProjection; code generation and
CSV; query classes; transactions and Spring; JoinInfo and `dao`; annotations and all changed tests) read every hunk again. No
new production defect; the Kryo view fix was extended (`EnumMap`, `ConcurrentSkipListMap`), a query left open when an
application exception's `getCause()` throws was fixed (`AbstractQueryRejectedBindingTest`), inaccurate Javadoc sentences were corrected
and tests added for uncovered scenarios.

Third pass, same diff, classes regrouped among seven other reviewers who mainly ran old against new classes (fault injection,
random inputs, reverted fixes): the comparator defect above; two defects of this round fixed: the CSV reader kept the previous row while
reading the next record (`DataTransferCsvRowParsingTest`), and a `getCause()` throwing an `Error` still left the query open
(`AbstractQueryRejectedBindingTest`). A check in the Spring close handler that no test covered is now pinned
(`JdbcUtilSpringCloseHandlerTest`).

## Follow-up 2026-12-24: eight external review findings

All eight were reproduced on the reviewed tree and fixed. Findings 1-3 and 6-8 were side effects of this round's own changes
(1 and 2 partly older).

| # | Finding | Fix | Test |
| --- | --- | --- | --- |
| 1 | A `setParameters` call rejected on another thread left the values it had bound until then, and the owner thread, whose query now stays open, executed with them. Without a repeated stream the call was not rejected at all. | `AbstractQuery.checkOwnerThread()` comes first in `setParameters`, `settParameters` and `setParametersFrom` of all query classes. Setters of one value stay unchecked, as documented. | `AbstractQueryRejectedBindingTest` (the owner does not bind again) |
| 2 | `RowExtractor.forType` with fixed labels, called directly, leaked a handle when a later column failed. | One reader for both forms; it also covers a failing column without a property, which leaked before the round, too. | `JdbcRowExtractorLentHandleTest` |
| 3 | A handle lent by an application `Type` of a number or date class was freed. | Only the library's own number and date types skip the handle search. | `JdbcRowExtractorLentHandleTest` |
| 4 | `com.acme.Money` was accepted if `com` declared `acme`, even without `Money`. | The whole qualified name must be declared. | `JdbcCodeGenerationNestedMemberTypeTest` |
| 5 | The Javadoc promised Kryo copies of every random-access `reversed()` view; `CopyOnWriteArrayList` has its own, which fails. | Javadoc corrected. The view shares its list's lock, so a copy is not supported. | `DaoImplKryoContainerViewCopyTest` |
| 6 | `JdbcUtil.skip` failed if `getType()` threw an unexpected exception, asked only to decide about logging. | Every failure except a `VirtualMachineError` means forward-only. | `JdbcUtilSkipUnreportedPositionTest` |
| 7 | `ResultSetProxy.getObject(int)` asked for metadata again right after the driver returned `null`; a failure then lost the value. | One lookup per read. | `ResultSetProxyNullMetadataTest` |
| 8 | A rejection wrapped 16 times or more was not recognized. | Cycle detection instead of a depth limit. | `AbstractQueryRejectedBindingTest` |

## Performance (rough micro-measurements on a loaded machine)

- `importCsv`, default parser: fields parsed in place, about 1600 -> 800 ns and a quarter less allocation per row.
- `RowExtractor.forType`: handle search decided once per column layout; its overhead went from 24-51% to 0-14%.
- JSON cache copies of rows with date/time values: 19-31 ms -> 6-7 ms per 1,000 rows.
- Not measured: `NamedQuery` binding without a per-call class set; small ones in `AbstractQuery`, `CallableQuery` and the DAO helpers.

## Clean-up

Straight-line commit/rollback in `TransactionContext`; duplicated branches and unused package-private helpers removed
(`CallableQuery.PendingState`, `DaoUtil.checkMissingJoinKeys`, 3-argument `BatchProjection` constructor (`@Internal`, never
released), ...); repeated Javadoc condensed. No public API was removed in this round.

## Reported, not fixed (owner decisions / low value)

- `copy`/`copyFrom` send a trailing `;` of the SELECT as written, while CSV export strips it (Oracle/Derby reject it; not run there).
- `HandlerFactory` registers handlers by class name only (two class loaders share one entry).
- `DaoImpl.getOrCreateDao`: about 400 lines of `findFirst`/`findOnlyOne`/`list`/`stream`/`forEach` pairs with and without a selection could be merged.
- Test-only `JdbcUtil.prepareStmt/prepareCall/prepareBatchStmt/prepareBatchCall/bindBatch` (about 130 lines); test-only `complete(List)` wrappers in `JoinTasks`.
- `deferTransactionClose` could be simpler, but tests pin its current behaviour.
- Public `S`, `SF`, `MIN_FUNC`, `MAX_FUNC` of `JdbcCodeGenerationUtil` duplicate `CodeGenerationUtil`.
- Metadata lookup on every custom INSERT into a table other than the entity's.
- `ElasticTaskQueue.offer`: microsecond race that can queue a task instead of starting a thread.
- Spring: a nested scope ended without a listener report, and a failed savepoint release in 7.0.x, keep generated IDs.
- `batchGet` with a primitive ID when both `0` and `NULL` IDs exist.
- `dropTableIfExists` parses the name twice in a dead branch.
- A `StackOverflowError`/`OutOfMemoryError` that hits the transaction completion code itself can leave the connection open, as before
  this round (12-16 of about 285 overflowing stack depths, 9-14 before). A fix needs new state and a retry on close.
- Kryo copies still fail for views of `IdentityHashMap`, `WeakHashMap`, `Hashtable`, `reversed()` of linked collections and
  `CopyOnWriteArrayList`, `Collections.checked*`/`nCopies` (`CacheSerialization#KRYO` lists what is supported).
- If freeing a discarded handle fails at the end of `batchRefresh`, it throws after the entities were merged (as before).
- On another thread, a setter of one value (`setInt`, ...) still changes the owner's query (documented), and an invalid argument
  such as a `null` SQL type closes it.

## Verification

- Baseline before the round: 15,800 tests, 0 failures, 58 skipped (MySQL).
- `mvn -o clean test` with JaCoCo before the second pass: 16,002 tests, 0 failures, 58 skipped.
- Tree after the second pass: 16,014 tests ran, 0 failures.
- Final tree after the third pass (same 572 test classes in four parallel JVMs, JaCoCo agent on, JDK 25): **16,027 tests ran, 0 failures**;
  only the MySQL tests were skipped. The first run had one failure, `JdbcWorkerFactoryTest.workerAndHookDoNotInheritRequestState`: an old race
  in the test (23 of 225 runs fail under load on the original code, too). The test now waits for the worker to become idle (0 of 285);
  its shard was run again in full.
- After the eight follow-up fixes (same setup): **16,144 tests ran, 0 failures**, 52 MySQL tests skipped. 78 of the new test cases fail
  on the tree before these fixes.
- `mvn -o javadoc:javadoc` (doclint=all): 0 warnings. `node scripts/test-maintenance.mjs --check`: no problem that was not there before.
