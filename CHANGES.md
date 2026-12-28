## 4.10.1
* Reads returning beans with a JDBC handle or a stream in a property (`get`, `getOrNull`, `findFirst`, `findOnlyOne`, `list`, `@Query` methods; also in a nested bean) bypass the DAO result caches, as `batchGet` and `query` do: inside `JdbcUtil.openDaoCacheScope()` they failed while the result was copied, and with `@CacheResult` later callers received the first caller's `Blob`. The `Dataset` of a built-in `query` with an `InputStream`/`Reader` cell or an SQL `Ref` and the streams returned by a row mapper are no longer cached either, nor is a result of a cached `default` method that holds a handle, stream, connection or statement in a collection, array, map (key or value), tuple or `Dataset`, or in such a container inside a bean. Rows whose handle and stream properties are `null` are still cached.
* DAO result caches: a call with an argument of a driver's own subclass of `java.sql.Timestamp`, `Date` or `Time` (such as pgjdbc's `PGTimestamp`) is no longer cached with Kryo keys. Two arguments differing only in nanoseconds or time zone shared a key, so the second call returned the first one's rows. Such a value in a Kryo-copied result is cloned; it lost its nanoseconds and time zone, or the call failed.
* JSON-serialized DAO result caches: a `@MappedByKey` method whose declared key type leaves the element type open (`Map<List<?>, User>`, `Map<List<Object>, User>`, `Map<Map<String, ?>, User>`) returns keys with the element types of the key property on a cache hit, too. `Long` elements came back as `Integer`, so looking up a key of the first result found nothing.
* `DBLock`: when daylight saving time ends in the JVM's time zone, a lease that is being renewed can no longer be taken over by another caller. The lock table stores local wall-clock times, so such a lease looked expired or stale before (or within a minute after) the clock was set back.
* `JdbcUtil.queryByPage` and DAO `paginate` streams with a built-in bean-list or merged-list extractor (`toList(Entity.class)`, `toMergedList(...)`, bean mappers) release the LOB, `Array` and `SQLXML` handles of pages that are counted, stepped over, or still undelivered when the stream or its query closes, as they already did for `Dataset` pages. Handles bound by the caller, lent by a custom getter or delivered with an earlier page stay open. A handle that the driver returns for several pages is released once.
* `Jdbc.ResultExtractor.toMergedList(...)`: a query that cannot deliver the merged list (failed close, failure of a later result set, stream closed before `next()`) releases the JDBC handles in its entities, as for `toList(Class)`. With `streamAllResultSets(...)`, `count()` no longer maps and merges the rows, and closing the stream stops the read. `@MergedById` and `@MappedByKey` methods release the handles of rows the merge drops, and all of them if the merge or the conversion to the return type fails.
* `upsert` and `batchUpsert` (`Dao`, `CrudDao` and the unchecked variants) release the JDBC handles of loaded rows that the returned entities do not hold: those replaced by the entity's values, and all of them when the write or the commit fails, also if `targetEntityClass()` of a delegating DAO returns `null`. If a replaced handle cannot be released after the write has succeeded, this is only logged.
* DAO methods release undelivered JDBC handles in more cases: the entities of a batch read when the commit of a `@Transactional` method fails, the values of a built-in column mapper (such as `ColumnOne.GET_BLOB`) in `findFirst`, `findOnlyOne` and `list` when a handler, the commit or a cache refresh fails, and the beans that a `Set` result declines as duplicates. A driver that does not support the optional `free()` does not make a read fail that drops such a handle.
* Bean mappers no longer leak a JDBC handle when several result columns map to the same property: the last column wins, as before, and the earlier ones are no longer read if the property can hold a handle or stream. This includes nested properties whose labels are spelled differently (`part.photo_data`, `PART.photoData`).
* Joined reads also release child handles that a loader override loaded on an executor if the read fails or a joined stream is closed early. A `stream` override may return a parallel stream.
* Batch join loads (`loadJoinEntities(Collection, ...)`) find the rows of an owner whose `BigDecimal` join key has a custom `@Type` that binds a rounded or otherwise converted value, as a load for a single owner does. Such an owner received an empty association. Only these keys cost extra verification queries.
* Built-in single-result methods with `@DaoConfig(addLimitForSingleQuery = true)` and `paginate` put the row limit before a locking clause (`FOR UPDATE`, `FOR SHARE`, `FOR NO KEY UPDATE`, `FOR KEY SHARE`) that ends a literal `SqlExpression` condition. It was appended after the clause, which H2 rejects as a syntax error. The limit keeps the spelling of the product (`FETCH FIRST n ROWS ONLY` on DB2 and Oracle), and SQL Server is unchanged. A space separates it from a clause written without one (`id = (1)FOR UPDATE`), and a lock before a `UNION` or another set operation no longer attracts the limit of the whole statement.
* `DataTransferUtil` CSV export and copies without a parameter setter free each `java.sql.Array` and `SQLXML` value once it has been written or its batch has executed, also on failure; the driver could keep one per row until the transaction ended. A failure to free one is reported unless the driver does not support `free()`. An export throws a driver failure while reading such a value as the original `SQLException`, no longer as `UncheckedSQLException`.
* `DataTransferUtil` copies without a parameter setter pass a driver's own value object (such as an H2 `INTERVAL` or `ROW` value) to `PreparedStatement.setObject` as it was read, unless a `Type` is registered for its class. It was bound as the JSON of its bean properties, which the target rejected. An application object read from a Java-object column is no longer converted to JSON either; use a parameter setter for that.
* `JdbcCodeGenerationUtil.generate*Sql` and `DataTransferUtil.copy`/`copyTable` accept mixed- and upper-case column names on MySQL/MariaDB with `lower_case_table_names=1`; they were rejected as names whose case would be folded, although the setting applies to table names only. `generateNamedInsertSql`/`generateNamedUpdateSql` accept columns named like a Java keyword (`class`, `package`).
* `JdbcUtil.isInTransaction` called from a Spring completion callback after a commit that failed with a lost connection returns `false` instead of throwing `UncheckedSQLException`; it no longer reads the connection of a completing transaction.
* `CallableQuery.setParameters(Object)` binds the entries of an `EntityId` (it was rejected, or bound by its bean properties). The empty `ResultSet` passed to an extractor when a procedure returns no result set accepts `setFetchSize(...)` and `setFetchDirection(FETCH_FORWARD)`; they threw `SQLException`.
* `ResultSetProxy.getObject(int)` reads the driver's metadata only to interpret a date value, as `getObject(String)` does. A driver that cannot report its metadata or column count failed every indexed read.
* `HandlerFactory.get(...)`/`getOrCreate(...)`: if Spring has a bean for the handler but cannot supply it (it cannot be created, or there are several candidates), a warning with the cause is logged. The result is as before: `null`, or a new instance without injected dependencies.
* `JdbcUtil.createDao` rejects a blank `@SqlScript` field with an `IllegalArgumentException` that names the field and the DAO, as for a `null` one.
* Joined reads (`get`, `getOrNull`, `findFirst`, `findOnlyOne`, `list`, `batchGet` and `stream`) release JDBC handles acquired by built-in mappers when a join fails before delivery. Closing a joined stream early also releases handles in the unread part of its batch. Borrowed handles and handles shared with rows already returned stay with the caller.
* Loading joins into existing entities releases owned handles from unmatched children and incomplete child reads. Each successful assignment transfers its handles to the caller immediately, even if a later batch fails. A load of several properties, sequential or parallel, keeps a handle open if any of them attached it.
* Built-in bean reads (`list`, `findFirst`, `findOnlyOne`, `query` with a bean-list extractor, their multi-result and OUT-parameter variants, and bean generated keys) release JDBC handles and LOB streams if a later column or row, a constructor or setter, the uniqueness check, an OUT parameter or a close fails. `stream` releases those of a bean it cannot complete.
* Failed multi-result reads release a handle shared by bean and scalar results only once, in either order. Bound and borrowed handles stay open. Reusing a built-in bean mapper also preserves handles it delivered earlier, including across direct mapper calls, queries and streams.
* `streamAllResultSets` stops built-in dataset and list readers when the stream closes during a read. Terminal traversal discards the incomplete result and ends normally when cleanup succeeds. A direct iterator `next()` with no result throws `NoSuchElementException`. For these readers, `hasNext()` can materialize one result set. Statement errors reported while closing a cancelled cursor remain visible.
* Built-in bean-list extractors in `streamAllResultSets` release owned JDBC handles when a read fails or a prefetched list is skipped or closed before `next()`. Handles shared with bound inputs, borrowed values or previously delivered results stay open.
* Positional and callable stream setters now reject negative lengths, including for a null stream or reader, and close the query with `IllegalArgumentException`. Use the overload without a length when the size is unknown. The length check on `setObject` applies only to stream and reader values. Negative numeric scales remain valid.
* Callable queries protect array and SQLXML handles shared by built-in results and OUT parameters, including a driver handle reported as SQL `NULL` in another output. A failure partway through a cursor output releases each undelivered handle once. Lazy streams also preserve caller-owned handles bound before execution.
* `DataTransferUtil` accepts trailing statement terminators in source queries for copies as well as CSV exports. A copy using the same physical connection sends the original query unchanged if the driver cannot report its dialect. Quoted text and comments are preserved.
* `JdbcCodeGenerationUtil` rejects mismatched and unmatched delimiters when converting INSERT statements. Quoted identifiers, SQL literals, comments, JDBC escapes and named placeholders retain their meaning.
* Lazy collection parameters capture nested holder values before the iterator advances. Oracle timestamp conversion avoids an unnecessary column class lookup. Parallel join deletes skip executor lookup for empty work after validating the arguments.
* `DBLock` releases an inserted lease when its initial registration check fails and coordinates expired-row cleanup with registration. Direct queue access no longer leaves phantom tasks in the JDBC executor. DAO batching, single-column joins and savepoint rollback allocate fewer temporary objects.
* `DataTransferUtil` imports (`importData` from a `Dataset` or an `Iterator`, `importCsv`) and copies (`copy`/`copyFrom`/`copyTable`) discard the rows already queued on the caller's statement when a parameter setter, filter or iterator throws an undeclared checked exception (Kotlin, sneaky throw); the rows were left queued and inserted by the caller's next `executeBatch()`. An undeclared checked exception from clearing that batch is attached to the primary failure instead of replacing it.
* `JdbcUtil.tableExists` and `getColumnNames` no longer run an unquoted (case-folding) probe for a delimited table name preceded by an outer control character such as U+0001; it could report a differently cased table.
* `JoinInfo.setJoinPropEntities` (and so `loadJoinEntities`): source entities with an equal join key (the same entity listed twice, or `@JoinedBy` on a non-unique column) each receive their own `List`/`Collection`; they shared one list, so clearing one entity's join collection emptied the others'.
* Entity code generation: a field initializer in the additional class body that creates a generic instance with a type annotation (`new @NonNull HashMap<String, Integer>()`), constructor type arguments (`new <String, Integer>Gen()`) or a parameterized qualifier (`new Outer<String, Long>.Inner<String, Integer>()`) is no longer split at the comma of its type arguments (it was rejected with `IllegalArgumentException`). A `null` converted field name is rejected with the documented `IllegalArgumentException` also when `excludedFields` is an immutable collection (it threw `NullPointerException`).
* Javadoc: the non-update DAO SQL gate of `batchInsert`/`batchSave(namedInsertSql, ...)` applies also to a `null` or empty collection.
* Large-result and stream queries of DAOs (`prepareQueryForLargeResult(Condition)`/`prepareNamedQueryForLargeResult(Condition)`, built-in and `@Query` list/stream/paginate methods) and of `JdbcUtil.prepare*ForLargeResult` restore the statement's fetch direction and fetch size when the query closes; a statement cached by the driver or pool was handed back still configured for a large result.
* `CallableQuery`'s inherited single-result methods (`list`, `query`, `queryForXxx`, `findFirst`, `exists`, `forEach`, `count`, ...) on a MySQL Connector/J streaming procedure call returning several results read the remaining results to their end instead of closing the first streamed driver result directly (which corrupted the connection's protocol state). With every driver, a reusable `CallableQuery` (`closeAfterExecution(false)`) reads the remaining results of the call when the first result set of these methods closes, so an error the procedure raises after its first result (such as SQL Server's `RAISERROR`) is thrown by them (it went unreported, and the trailing results stayed on the statement). `CallableQuery.stream(...)` of a MySQL Connector/J streaming call likewise reads the remaining results to their end when the stream closes, instead of closing the first streamed result directly, and throws an error the procedure raises after its first result (as `list`/`query` now do). Closing the multi-result iterator of such a statement (`streamAllResultSets`, `queryAllResultSets`, ...) reads the remaining results also when the statement's `isClosed()` fails (`SQLFeatureNotSupportedException`, `AbstractMethodError`, an undeclared checked exception); they were left unread on the connection, and all but the `SQLFeatureNotSupportedException` (which was only logged) escaped from the close. The OUT-parameter reads that drain the remaining results (`query2ResultSetsAndGetOutParameters`, `query3ResultSetsAndGetOutParameters`, ...) follow the streaming decision of their result iterator and read a MySQL Connector/J streaming statement to its end exactly once (4.10.0 discarded its remaining results and then, when the result iterator closed, asked the exhausted statement for more results a second time). A driver or pool proxy that throws a runtime exception, an `Error` (other than a `VirtualMachineError`) or an undeclared checked exception from the streaming detection (`getFetchSize()`, `getConnection()`, ...) no longer fails `executeAndGetOutParameters()` (it failed after the procedure had executed, before the OUT parameters were read) or the multi-result reads and their cleanup (`streamAllResultSets`, `queryAllResultSets`, `query2ResultSets`, ..., also of the other query classes; they failed as well), and does not fail a single-result read of a `CallableQuery`, which now runs the detection too: the failure is logged and the results count as not streamed. The empty `ResultSet` a `CallableQuery` returns when the call produces none, and its metadata, answer `isWrapperFor(null)` with `false` and `unwrap(null)` with `SQLException` (both threw `NullPointerException`).
* DAO methods declared in a generic intermediate interface (`interface Base<T> { @Query("INSERT ...") void insertOne(T entity); }`) bind their type-variable parameters as the bound type (bean, `Map`, `EntityId`), and resolve type variables in their return types (`List<T>`, `Optional<T>`, `T`, insert ID types), also for the `@MappedByKey`/`@MergedById`/`@PrefixFieldMapping`, `@Transactional` and stream checks; DAO creation failed with `UnsupportedOperationException` for such a parameter or a `List<T>`/`Optional<T>`/`Stream<T>` return type, and with `IllegalArgumentException` for a `@MappedByKey`/`@MergedById` return type, while a method returning a bare `T` was created but returned the first column's value instead of the entity.
* A bean row mapper ignoring unmatched columns no longer fails with `NullPointerException` on a `null` column label while resolving a plural prefix (`account.id` to `accounts`).
* `JdbcUtil.skip` no longer marks every result set as not supporting `absolute()` after one driver's failure (it recorded the library's own result-set wrapper class): it records the driver's result-set class (also behind a connection pool's wrapper that unwraps to it with `ResultSet.unwrap`, such as HikariCP's or c3p0's; a wrapper that cannot be unwrapped, such as DBCP's, is recorded by its own class, except a JDK dynamic proxy, which is not recorded), and only when `absolute()` reports that it is not supported (`SQLFeatureNotSupportedException`, SQLState `0A...`, `HYC00`, `S1C00`); any failure, such as a cancel or a network failure, used to disable it. A failure of `getRow()`/`last()`/`afterLast()` after a successful `absolute()` is thrown as that `SQLException` (it was taken for an `absolute()` failure: the rows were skipped again by iterating, which could skip too many, and the result-set class stopped using `absolute()`).
* `JdbcUtil.createTableIfNotExists`/`dropTableIfExists` on PostgreSQL-compatible databases inside a transaction run the `CREATE`/`DROP` under a savepoint, so a failed statement (such as losing a concurrent-creation race) no longer aborts the caller's transaction. Without a usable savepoint there (`setSavepoint` unsupported or failing), a failed `CREATE` throws `UncheckedSQLException` without the concurrent-creation re-check, and a `DROP` failing as "table not exists" throws instead of returning `false`. A failing savepoint rollback or release or auto-commit check (also an `Error` or undeclared checked exception) never replaces the statement's failure (also for the `tableExists`/`getColumnNames` probes), except a `VirtualMachineError` (such as `OutOfMemoryError` or `StackOverflowError`), which propagates with the statement's failure suppressed. Where that failure is answered instead of thrown (`false` from `tableExists`, a concurrent `CREATE`/`DROP`), an `Error` of the savepoint release other than an `AbstractMethodError` still propagates (as it did from the `tableExists` probe in 4.10.0). An undeclared `InterruptedException` among these failures re-sets the interrupt flag. A database whose product name cannot be read for the `CREATE`/`DROP` (`getMetaData()` failing or returning `null` after the existence check, or `getDatabaseProductName()` failing or returning `null` or a blank name) is treated as PostgreSQL-like. For a `null` or blank product name, the fallback query of `tableExists` and `getColumnNames` (and so the existence check of `createTableIfNotExists`/`dropTableIfExists`) also runs under a savepoint when the connection is in a transaction and one can be set, and is rolled back to it when it fails; it ran without one, so on a PostgreSQL-compatible database a missing table was answered `false` with the caller's transaction aborted. If no savepoint can be set there, a missing table is still answered `false` as before; identified non-PostgreSQL databases (MySQL, Oracle, H2, ...) still use no savepoint. SQL failures whose SQLState class is connection, authorization, catalog, cancellation/shutdown or timeout (`08`, `28`, `3D`, `57`, `HYT`) are no longer read as a missing table by their message, and SQLState `42501` only with "object not found" and without "permission denied" in the message, which changes what `tableExists`/`dropTableIfExists`/`createTableIfNotExists` return or throw for them. An `Error` (other than a `VirtualMachineError`) or undeclared checked exception from the existence re-check after a failed `CREATE` is attached to the `CREATE`'s failure, thrown as `UncheckedSQLException` (it propagated as itself).
* Entity code generation: a class name hiding the leading package of a custom table/column/id annotation or of a field type (`com`), or of an annotation written before or among the modifiers of a top-level field of the additional class body (`@com.acme.Audited private String note;` in a class `com`), or named `java`/`lombok`, is rejected with `IllegalArgumentException` (the code did not compile), except where it qualifies a field type whose next segment is a member type of the class: one the additional class body declares (`private user.Address address;`, also with whitespace, comments or type annotations around the dot, in a class `user` declaring `Address`, also as a `fieldTypeConverter` result; not for a `customFieldMappings` class), the property-name interface (`user.x` with `generatePropNameTable`) or Lombok's builder (`user.userBuilder` with `generateBuilder`); nor is the class name rejected when used in a type annotation's arguments (`List<@A(user.MAX) String>`); the emitted `@Table` name, the primary-key lookup, the entity name given to the field name/type converters and the derived class name use the entity name stripped of surrounding whitespace and control characters, also when they are mixed (a control character between the name and a non-ASCII space such as `U+2003` was kept: in `@Table`, and in the derived class name, which then failed validation or, for a trailing one, was emitted while the primary-key lookup found no table and `@Id` was dropped); primary-key detection skips a `null` result of `getPrimaryKeys` (it failed with `NullPointerException`) and ignores rows without a `COLUMN_NAME`. The `idFields`, `readOnlyFields`, `nonUpdatableFields`, `fieldTypeAnnotationArguments` and `excludedFields` selectors also match a column name ignoring case (`readOnlyFields("created_at")` with H2's `CREATED_AT` marks the `createdAt` field), applying to every column so matched, unless a selector names a field or column exactly. In the additional class body, `1. < 2.` in an initializer is no longer read as type arguments (later declarators such as `, flag = true` were lost), an annotation among the modifiers (`private @Deprecated final int x = 1;`) no longer yields an uncompilable `copy()` assignment, `public native void m() throws IOException;` is no longer read as a field, and `int a @A []` declarators are recognized. A generated field of a `java.lang` type (also one from `customFieldMappings` or returned by a `fieldTypeConverter`) is emitted with its qualified name (`java.lang.String`) when a type declared at the top level of the additional class body, or imported through `classNamesToImport`, has the same simple name: the field silently took that type (`private String status;` next to `class String {}` or `import com.example.String;`), and the `String` constants of the property-name interface did not compile. In a `fieldTypeConverter` result the simple name is qualified wherever it is a type name: type arguments, wildcard bounds, array elements and after an annotation (`List<String>` becomes `List<java.lang.String>`, `List<@A String>` becomes `List<java.lang.@A String>`); names already qualified are kept. An annotation before the field type itself is placed by its `@Target`: `@A String` becomes `java.lang.@A String` when `A` applies to `TYPE_USE` but not to `FIELD` (it cannot precede a qualified name), and `@A java.lang.String` otherwise; several annotations are each placed by their own target. The annotation class is loaded for this by its qualified name, or by its `classNamesToImport` entry for a simple name; for an annotation interface declared at the top level of the additional body (returned as `@A` or `@<ClassName>.A`) the `@Target` written on that declaration is read instead (`@java.lang.annotation.Target`, or `@Target`/`ElementType.X`/`X` with exactly that class or static member listed in `classNamesToImport`). One whose target cannot be determined (not on the class path, imported on demand, from the entity's package, or declared in the additional body with a `@Target` written otherwise or whose names the body or another import may redefine) stays in front of the qualifier, so for a `TYPE_USE`-only one return `java.lang.@A String` from the converter (a result written with an annotation, whitespace or a comment after the `java.lang.` prefix is emitted as returned; the prefix was stripped). Names in a `fieldTypeConverter` result are read as javac reads them as well: an annotation or a shadowed `java.lang` name written with an identifier-ignorable character (`@My\u200BAnno String`, `Str\u200Bing`) is resolved and qualified like the plain spelling. This changes what a converter gets for the simple name of a `java.lang` type (such as `"Process"`) next to a `classNamesToImport` type of that name: 4.10.0 emitted the simple name, which meant the imported type; return the qualified name (`"com.acme.Process"`) to select the imported type. A lower-case class name (`user`) is not rejected as hiding a package when a type annotation stands between the `.` and that segment (`org.acme.@A user.Inner`). `generateEntityClassByQuery` rejects an entity name made only of control characters, or of control characters and whitespace (such as `U+0001`, DEL `U+007F` or the C1 controls `U+0080`-`U+009F`, which are also removed around a name), with `IllegalArgumentException`, as it already rejected a blank one (with `className` set, `@Table(name = "")` was generated).
* `AbstractQuery.callAsync(...)`/`runAsync(...)` without an executor of their own reuse one task wrapper of `JdbcUtil`'s default async executor instead of creating one per call.
* `CallableQuery.stream(...)` of a reusable query (`closeAfterExecution(false)`) reads the results after the first one when the stream closes, also when it is closed before all rows are read, and throws a failure of the statement met while reading them (a failure of the traversal stays primary, with it suppressed); 4.10.0 left them unread on the statement.
* `CrudReadOps.batchGet(ids, selectPropNames[, batchSize])` and the `CrudJoinEntityReadOps` `batchGet` overloads with source property names (and their unchecked twins) reject a `null`, empty or blank property name with `IllegalArgumentException` also for an empty `ids` collection or one holding only unmatchable composite ids; it was reported only when a query ran.
* Custom `@Query` methods with the default operation whose name starts with `findOnlyOne`/`selectOnlyOne`/`queryForUnique` and that return a single result (also a collection read from one row by `findOnlyOne`/`selectOnlyOne` methods) use the unique query's fetch size of 2 (as an explicit `op = findOnlyOne`/`queryForUnique` does); `Stream` and `Dataset` methods, and methods listing rows (a `queryForUnique...` method returning a collection, `@MappedByKey`, `@MergedById`), keep the streaming or large-result fetch size.
* Batch `@Query` methods with `collectionAsSingleParameter = true` on named SQL bind each element by the name of the SQL's only named parameter, at every occurrence, as the non-batch methods now do (see the DAO creation entry). They bound it at index 1: after a leading injected `:now`/`:sysTime`/`:sysDate` the element was overwritten by the time and the parameter stayed unbound (every call failed), and a repeated parameter (`WHERE a = :x OR b = :x`) received it only at its first occurrence. Named SQL with another number of named parameters (besides the injected system-time ones) fails DAO creation with `UnsupportedOperationException` (for `fragmentsContainNamedParameters` with fragment parameters, see below). Positional SQL and procedure calls still bind index 1.
* DAO `update(entity, propNamesToUpdate, cond)` binds an `InputStream`/`Reader` held by an `Object`-typed property as a stream, as the other bean binders now do (it was bound with `setObject`); so do `update(Map<String, Object>, cond)` and `CrudDao.update(Map, id)` (and the unchecked variants) for such a value given for an `Object`-typed property, or one declared with an interface a stream implements (`Closeable`, `AutoCloseable`, `Readable`, or a type variable bounded by one); a property with a custom `@Type` keeps its conversion. JSON-serialized DAO result caches resolve type variables nested in the declared return type of a method of a generic intermediate interface (`List<T>`, `Map<String, T>`): elements of mixed subclasses of the bound type came back as `Map`s; they now come back as instances of the bound type, as in a directly declared `List<Animal>` (properties only a subclass declares are not kept). Elements (also map values or an `Optional` value) sharing one subclass of the bound type keep that subclass, as in 4.10.0, also when the type variable is bound to a parameterized type (`Base<R>` with `R = List<Animal>`). In a nested position (`Map<String, List<T>>`, `Optional<List<T>>`, `List<List<T>>`, `Map<String, Map<String, T>>`), where 4.10.0 returned `Map`s, the elements of each container that share one subclass of a concrete bound class keep that subclass, as those of the result itself do; elements of different subclasses are read as the bound class. Where the type variable is bound to a parameterized collection or map type (`Base<Map<String, Object>>`, `Base<Set<String>>`), elements (also map values or an `Optional`/`Nullable` value) sharing one container class keep that class and its iteration order, as in 4.10.0, and are read with the element, key and value types of the bound type (a `Long` value of a `Map<String, Long>` row came back as an `Integer`), also in a nested position such as `Map<String, List<T>>` (4.10.0 returned `HashMap`s there). Where the bound type is an abstract class or an interface, which the JSON parser cannot construct, elements of mixed subclasses are copied element by element, each as its own class with that class's properties, also in a nested position such as `Map<String, List<T>>` or `Optional<List<T>>`; in 4.10.0 they came back as `Map`s, so reading one as the declared type failed with `ClassCastException`. A bean held by an `Optional`/`Nullable` that is itself an element or map value (`List<Optional<T>>`, `Map<String, Optional<T>>`), and the beans of a nested position declared as a wildcard of the type variable (`Map<String, List<? extends T>>`), come back as beans of their own classes as well (4.10.0: `Map`s). Likewise, beans of different classes that are the elements or map values of a top-level raw, wildcard or `Object`-typed collection or map (`List<Object>`, `Map<String, Object>`), or the values of an `EnumMap`, come back as beans of their own classes instead of `Map`s, as elements sharing one class already did; the other elements keep the JSON defaults. A bean whose class the parser cannot construct still comes back as a `Map`; beans that all have one such class (no no-argument constructor, all-arguments constructor or builder, or an anonymous class), as the elements or map values of a result or the value of an `Optional`/`Nullable`, no longer fail every call of the method ("No all arguments constructor found in class ...") and come back as `Map`s too, or, where a type variable bound to a concrete class is declared, as that class. Beans in other untyped positions below the top-level container, or in an `Object[]`, are unchanged, and so is a directly declared abstract or interface element type (`List<Shape>`).
* Entity code generation: when `classNamesToImport` imports another type with the simple name of a type the generator emits (`ReadOnly`, `NonUpdatable`, `Type`, `JsonXmlConfig`, `JoinedBy`, `NamingPolicy`, `EnumType`, or the selected built-in `Table`/`Column`/`Id`), the built-in import is left out and the generator's own uses are emitted fully qualified (two imports of one simple name did not compile); the additional class body's uses of that simple name mean the requested type. The Lombok annotations (`Builder`, `Data`, `NoArgsConstructor`, `AllArgsConstructor`, `Accessors`) are handled the same way: `generateBuilder(true)` next to a requested `java.util.Locale.Builder` emits `@lombok.Builder` (both imports were emitted, and the source did not compile). A class name hiding the leading package of such a qualified name (`com`) is rejected with `IllegalArgumentException`. Built-in import pruning also sees annotations inside a line or nested in other annotations (`@TypeAlias` no longer keeps the `Type` import; a body-only `NamingPolicy`/`EnumType` keeps its import). New `IllegalArgumentException`s (4.10.0 validated only the column name of a `FieldMapping` and emitted source that did not compile): `new FieldMapping(...)` rejects `void.class` and a type without a canonical name (a local or anonymous class, or an array of one); entity generation rejects a mapping applied to a generated field whose type (for an array, its component type) or an enclosing type is not accessible from the target package.
* `Jdbc.RowExtractor.forType(...)` (and `ResultExtractor.toDataset(entityClass[, prefixMap])`) read a column without a label like an unmatched column; it failed with `IllegalArgumentException` ("'propName' cannot be null"). A strict bean `BiRowMapper` (`ignoreUnmatchedColumns = false`) rejects such a column with `IllegalArgumentException` (with a column-name filter, only if the filter accepts `null`), where 4.10.0's `BiRowMapper.to(beanClass, ...)` skipped it, the mappers with a prefix map threw an `IllegalArgumentException` naming `propName` (also with `ignoreUnmatchedColumns = true`) and those from `BiRowMapper.builder()` threw `NullPointerException`; with `ignoreUnmatchedColumns = true` it is skipped without calling the filter. The `BiRowMapper.builder()` mappers for array, `List` and `Map` targets read such a column with the default getter (a `Map` target under the `null` key), and a bean target with `ignoreUnmatchedColumns = true` skips it; all of them threw `NullPointerException`.
* Performance: `NamedQuery` reuses the parameter plan of the bean class bound last instead of resolving it for every bound bean (a closed query keeps no plan, so it does not hold on to the bean class and its class loader).
* `CrudReadOps.batchRefresh(entities, propNamesToRefresh, batchSize)` (and its unchecked twin) validates the property names against the DAO's entity class also for empty `entities`. `deleteJoinEntities(entities, propNames | joinEntityClass)` deleting several join properties rejects a `null` element, and (also for a single entity, `deleteAllJoinEntities`, and, for several entities, a single join property) a disallowed `null`/default join key, before its transaction scope begins; rejected inside it, the failure marked the caller's transaction rollback-only.
* `SpringApplicationContext` also implements `ApplicationContextAware` and receives its context through it (its setter stays `@Autowired`): in a context without annotation processing (a plain `GenericApplicationContext`, XML without annotation-config) the setter was never called and bean lookups returned `null`. Its setter is an optional injection point (`@Autowired(required = false)`): in a bean factory with annotation processing that is not an `ApplicationContext` (a `DefaultListableBeanFactory` with an `AutowiredAnnotationBeanPostProcessor`), creating or autowiring the bridge bean no longer fails with "No qualifying bean of type ApplicationContext"; it registers no context.
* `JdbcUtil.callOutsideTransaction`/`runOutsideTransaction` roll back a transaction the command began and left open, and throw `IllegalStateException`, also when no transaction was active on entry (the command used to run without the check). `SqlTransaction.callOutsideTransaction`/`runOutsideTransaction` called on a completed or shadowed transaction suspend the transaction currently registered for the data source while the command runs, and register it again afterwards; they also roll back a transaction the command began and left open, and throw `IllegalStateException` (the check ran only for a registered transaction). An undeclared `InterruptedException` from the rollback of a transaction left open, attached as suppressed to that `IllegalStateException`, re-sets the interrupt flag. That rollback runs while Spring participation is still suspended for the data source (`SqlTransaction.callOutsideTransaction`/`runOutsideTransaction` resumed it first), so its rollback actions, such as putting back generated IDs, no longer run with, or commit through, the suspended Spring transaction's connection.
* Queries: `setParametersFrom(...)` rejects an index range that overflows `int` with `IllegalArgumentException` (the index wrapped negative); `count()`/`count(RowFilter)`/`count(BiRowFilter)` throw `ArithmeticException` past `Integer.MAX_VALUE` (the count turned negative); `CallableQuery.registerOutParameter(String, ...)` rejects an empty name with `IllegalArgumentException` and closes the query; `findFirst`/`findFirstOrNull`/`findOnlyOne`/`findOnlyOneOrNull(Class)` reject a bean class with invalid property metadata before the statement runs, also when no row matches, and close the query, also one kept open for reuse (`closeAfterExecution(false)`), which 4.10.0 left open; `query(Class)`, `queryThenApply(Class, func)` and `queryThenAccept(Class, consumer)` close the query when the class is not a bean class, as for a `null` class and as the other `Class`-taking execution methods do (the statement, and a data-source query's connection, stayed open), and reject a bean class with invalid property metadata before the statement runs (it failed only after the statement had run, leaving a query kept open for reuse open); `setParameters(Collection, Class)`/`setParametersFrom(int, Collection, Class)` close the query when the type of the class cannot be resolved; `queryForSingle*`/`queryForUnique*(Class)` close the query when the type cannot be resolved; `addBatchParameters(Collection)` and `addBatchParameters(Collection, Class)` reject a non-empty collection whose `iterator()` returns `null` (they added nothing, as for an empty collection); a driver returning `null` from `getGeneratedKeys()` is read as no generated keys (`insert(...)` and the `RowMapper`/default-extractor forms of `batchInsert`, `updateAndReturnGeneratedKeys` and `batchUpdateAndReturnGeneratedKeys` failed with `NullPointerException`, their `BiRowMapper` overloads with `IllegalArgumentException` "'rs' cannot be null"). A statement setter the driver rejects (`setFetchDirection`, `setFetchSize`, `setMaxFieldSize`, `setMaxRows`, `setQueryTimeout`, and the implicit `FETCH_FORWARD` of `executeQuery()`) is not replayed when the query closes.
* Bean parameter binding (`NamedQuery`, `CallableQuery`, `JdbcUtil` batch and bean-parameter methods): an `InputStream`/`Reader` held by a property without a type handler of its own (declared as `Object`, as another supertype of the stream such as `Closeable`, `AutoCloseable`, `Readable` or `Serializable`, or as a type variable) is bound as a stream with `setBinaryStream`/`setCharacterStream` (it was bound with `setObject`); `NamedQuery.setParameters(Map)` reads each repeated name once.
* Row mapping: `RowMapper`/`BiRowMapper.toDisposableObjArray()` and `toDisposableObjArray(Class)` clear their shared buffer when a row fails part-way; the `(Class)` mappers and `RowConsumer`/`BiRowConsumer.forDisposableObjArray(Class)` read a column without a label with the default reader (they failed with `IllegalArgumentException`, "'propName' cannot be null"); a bean `BiRowMapper` with a column-name filter or converter resolves plural prefixes (`account.` to `accounts`) against the filtered and converted labels; `BiRowMapperBuilder.get(name, ...)` matches a label exactly first, and otherwise uses the getter configured last among the names equal to it ignoring case (map order decided which applied; getters configured for names differing only in case, such as `getInt("id").getString("ID")`, each still read their own column; names and labels are compared as `String.equalsIgnoreCase` does instead of by their lower-cased forms, so a getter configured for a name such as `Σ` or `ΟΔΟΣ` applies to the label `ς`/`οδοσ` and the reverse, where the mapper failed with `IllegalArgumentException` "ColumnGetters for [...] are not found" because Greek sigma has two lower-case forms; a builder without configured getters no longer collects and compares every column label when it binds to a result set); `ResultExtractor.toMergedList(Class, Collection)` rejects a `null` or empty merge-key element; `ResultExtractor`/`BiResultExtractor.groupTo(keyExtractor, valueExtractor, supplier)` no longer adds an empty group, and `groupTo(keyExtractor, valueExtractor, downstream, supplier)` no longer adds a collector container, to the supplied map for a row whose value extractor fails, or whose value the collector's accumulator (or supplier) rejects as the first of its key (4.10.0 left an empty container for that key; the groups of the rows read before it stay in the map, for the collector variant as its unfinished intermediate containers, as now documented); the predefined `BiRowMapper` constants and the mappers and consumers created by the `BiRowMapper`/`BiRowConsumer` factories reject a `null` result set or label list with `IllegalArgumentException` (4.10.0 threw `NullPointerException` for a `null` label list, and for a `null` result set from the bean, scalar and `(Class)` disposable-array mappers and consumers, while the `BiRowMapper.toMap(rowExtractor, ...)` overloads, `BiRowConsumer.forEachColumn` and the mappers reading through a caller's `ColumnGetter` (`BiRowMapper.toArray`/`toList`/`toCollection(columnGetterForAll, ...)`, `BiRowMapper.builder(...)`) passed a `null` result set on to that extractor, consumer or getter (a typed built-in getter such as `GET_STRING` then threw `NullPointerException`); the others already rejected it), as do, instead of `NullPointerException`, the `RowMapper.builder()` mappers `toArray()`, `toList()`, `toCollection(...)` and `to(Function)` for a `null` result set and the setters of `Columns.ColumnOne.set(Class|Type)` and the predefined `ColumnOne.SET_*` setters for a `null` query; `BiRowMapper.to(scalarType)` and `BiRowMapper.builder()...to(scalarType)` check the column count on every call (once bound to a result set, both mappers returned the first column of a later multi-column label list instead of throwing `IllegalArgumentException`); `BiRowMapper.toMap(rowExtractor)` and its filtering overload size their value buffer to each call's label list (it kept the size of the first call for a result-set object, such as one sqlite-jdbc reuses across executions, dropping later columns or throwing `IndexOutOfBoundsException`); the column-label list that `RowMapper.builder()...to(finisher)` passes to its finisher, and `BiRowMapper.toRowMapper()` to its `BiRowMapper`, is unmodifiable: modifying it throws `UnsupportedOperationException` (the list is shared by the rows of one result set).
* `@JoinedBy`: whitespace around the dot of a many-to-many junction reference (`UserRoleLink . userId`) is accepted (the junction class was not found), as is whitespace around the dot of a qualified property in a direct join (`Owner . id = Child . ownerId`, rejected with `IllegalArgumentException`), and a value with a leading, trailing or doubled dot (`.userId`, `userId.`, `Link..userId`) is still rejected, now by the format check of the value. A join key the caller selects under another spelling (`user_id`, `USER_ID`) is no longer selected twice, also when the selection names only some properties of a composite join key (only the missing keys are added), and also, on the joined entity's side as on the source side, under a case variant of its column name that the bean metadata does not resolve (a mixed-case spelling of a column name longer than 128 characters).
* `DBLock`: a lock refresh that fails with an exception while `close()` runs (such as a pool failing the connection request `close()` interrupts) is logged at debug level instead of as a "Failed to refresh DB lock" warning, and a refresh cycle overlapping `close()` no longer logs a false "Removed stale lock from pool" warning; `unlock` stops refreshing the lock before deleting it, the `tryLock` timeout is measured with `System.nanoTime` (wall-clock jumps no longer shorten or stretch it), and refreshing does nothing after `close()`. `tryLock` cleans up an expired lock row by the time after the lock connection was obtained, so a row that expired while waiting for a pooled connection no longer fails that attempt.
* `JdbcUtil.createHikariDataSource` rejects `minIdle > maxPoolSize` (HikariCP silently clamped it) and `createC3p0DataSource` a negative `minPoolSize` or `minPoolSize > maxPoolSize`, with `IllegalArgumentException`.
* `DataTransferUtil`: `exportCsv`/`exportCsvFrom` reject SQL with parameter placeholders (found as abacus-query lexes the SQL, which ends an Oracle q-quoted literal at its first apostrophe: a query such as `SELECT q'[it's ?]' FROM dual`, which 4.10.0 ran, is now rejected; use a regular literal) and a `null` entry in `columnNames` with `IllegalArgumentException`, before a connection is obtained or the statement is prepared or executed (`exportCsvFrom(...).columns(...)` rejects it when called); a result column whose metadata reports neither a label nor a name is exported under an empty header (it was dropped); an abacus `UncheckedIOException` thrown while a row is read, formatted or written is thrown as `java.io.UncheckedIOException`, keeping the failures suppressed on it; a CSV header parser returning `null` fails with `ParsingException`; `importCsv(File, DataSource, ...)`, the deprecated `importCsv(File, Connection, ...)` and `importCsvFrom(file).to(...)` open the file before acquiring a connection or preparing a statement; an `Error` from releasing a connection no longer replaces the transfer's failure; the table copies that generate their SQL (`copyTable(...).to(...)` without columns, and the `copy(Connection|DataSource, ...)` table overloads) throw `UncheckedSQLException`, as documented, when a metadata read fails while the SQL is generated (some of these failures, such as the target connection's identifier case, were thrown as `SQLException`).
* DAO creation: `collectionAsSingleParameter` on named SQL without `@Bind` binds the element by the name of the SQL's only non-system named parameter, at every occurrence (also after a leading injected `:now`), and fails DAO creation with `UnsupportedOperationException` for another number of named parameters (for `fragmentsContainNamedParameters` with fragment parameters, see below); an explicit `@Bind("now"|"sysTime"|"sysDate")` on named SQL with `injectCurrentTimeParameters = true` is rejected with `UnsupportedOperationException` (also for a procedure call with named parameters, where the injected time replaced the argument), as are several fragment annotations (`@SqlFragment`/`@SqlFragmentList`/`@BindList`) on one parameter and a blank placeholder (`{ }`); an interface that is not a `DaoBase`, a `JoinEntityHelper`/`UncheckedJoinEntityHelper` interface that does not extend `Dao`, and a `null` `Jdbc.Handler` field are rejected with `IllegalArgumentException` (a `null` `@SqlScript` field, already rejected with one, is now named in the message).
* DAO operations: `batchSave` rejects a `null` element with `IllegalArgumentException` (where the INSERT had a single parameter, that is one property name, a one-parameter named SQL, or a no-`@Id` entity with one insertable property, a `null` element was inserted as a row of `NULL`); `loadJoinEntities`/`deleteJoinEntities(Collection, String)` reject a `null` element and return for an empty collection before looking up the join DAO; `paginate` checks an `SqlExpression` condition on its literal; a read-only or non-update DAO's `prepareNamedQuery(String)`/`prepareNamedQueryForLargeResult(String)` reject whitespace-only SQL with `IllegalArgumentException`, as a full DAO does and as they already did for `null` or empty SQL (it failed the SQL-kind check with a misleading `UnsupportedOperationException`, "Only SELECT ... queries are supported ..."); DAO cache keys encode a table name containing `#` or `%`, and post-commit cache invalidation deduplicates table names ignoring case; a custom INSERT's destination is matched per identifier part, quoted and unquoted; `getColumns` rows with a `null` `TABLE_SCHEM` are accepted; DAO and `JdbcUtil` stream and large-result queries keep a negative driver fetch size (MySQL's `Integer.MIN_VALUE` row streaming; it was raised to 100 or 1000); `@PerfLog`/`@SqlLogEnabled` settings are restored also when the performance logging, or the debug log of a setting change (by `JdbcUtil.enableSqlLog`/`disableSqlLog`/`setSqlPerfLogThresholdMillis`, which now store the setting first), throws (the thread kept the method's SQL-log setting), and a failure of the `@PerfLog` method performance log no longer replaces the DAO method's own failure (or that of its `@Transactional` cleanup): it is attached as suppressed (a `VirtualMachineError` from the log or a restore still propagates, with the method's failure suppressed); after the method succeeded, an exception or `LinkageError` of that log no longer fails the call. `insert`/`save`/`batchInsert`/`batchSave` with property names reject a name that is no property of the DAO's entity class with `IllegalArgumentException` before any SQL runs, also for empty entities (an empty batch accepted it; otherwise the name reached the database as a column and failed there with `SQLException`, or when the entity was bound; a property declared only by a subclass of the entity class, which an entity of that subclass bound, is rejected too). `CrudDao.batchUpdate(entities[, batchSize])` rejects a `null` element before anything is written (it was rejected only when its chunk was bound, after earlier chunks ran, and accepted for an entity class without updatable properties); likewise `batchUpdate(entities, propNamesToUpdate[, batchSize])` (with only raw SET expressions such as `version = version + 1` and a single-property id, a `null` element was not rejected but bound as `id = NULL`), `batchDelete(entities[, batchSize])` and a composite-id `batchDeleteByIds(ids[, batchSize])` reject a `null` element before any statement runs or their transaction scope begins (earlier chunks were written first, which inside a Spring transaction marked it rollback-only); a `null` single-property id is still bound as `NULL` and deletes no row. JSON-serialized DAO result caches rebuild a container class that implements the `Immutable` marker but is not one of the library's `Immutable*` containers (an application or anonymous immutable list without a no-argument constructor) as the default container of its kind; every call of such a method failed ("No default constructor found ...").
* Join and CRUD default methods: join property names of `loadJoinEntitiesIfAbsent` must be the exact property names (a case or underscore variant is rejected with `IllegalArgumentException`; for an already loaded property it was skipped); duplicate join classes and property names are processed once (a `deleteJoinEntities` whose names collapse to one runs as the single-name delete, without the additional transaction scope of a multi-name delete); `refresh`/`batchRefresh` resolve property names to their canonical names and reject an unknown one, and use the DAO's entity class instead of the entity's runtime class; `batchRefresh` throws `DuplicateResultException` for duplicate rows of one id, as `refresh` does, before refreshing any entity (checked per query batch: a row returned by the queries of two batches, such as ids `abc` and `ABC` under a case-insensitive collation, is no duplicate), where 4.10.0 threw only when a query batch returned more rows than ids, and otherwise merged every such row into the entity and counted it once per row; `batchGet`/`count(ids)` check every element for a single-id entity (`EntityId`s, `Map`s and beans, records included, are rejected; a record registered with `Beans.registerNonBeanClass` is a scalar id) and drop incomplete composite ids of a composite-id entity before chunking; `upsert`/`batchUpsert` exclude properties read-only on the entity class from the merge (they failed with `IllegalArgumentException`) and use the DAO's entity class for the id lookup and the match property names (a property declared only by a subclass is rejected with `IllegalArgumentException`); `Dao.upsert(entity, cond)` of a class without id properties and with nothing to update issues no `UPDATE` (it failed with `IllegalArgumentException` when a row matched). A failure of a parallel join task (`loadJoinEntities`, `loadJoinEntitiesIfAbsent`, `loadAllJoinEntities`, `loadAllJoinEntitiesIfAbsent`, `deleteJoinEntities` and `deleteAllJoinEntities` with an `Executor` or `inParallel`) nested in several wrappers (`ExecutionException`, `InvocationTargetException`, `UndeclaredThrowableException`) around an `SQLException` is rethrown by the checked DAOs as that `SQLException`, as with one wrapper (it was an `UncheckedSQLException`); a runtime exception caused by an `SQLException` under such wrappers is rethrown as that `SQLException` (or `UncheckedSQLException`) instead of as itself, as with one wrapper; and the failures suppressed on every wrapper dropped while unwrapping are kept, each once (only those of the outermost one were). A DAO overriding `targetEntityClass()` is looked up again on every join lookup instead of being cached, and no join-DAO miss is remembered while such a DAO serves the data source: a change of its target was ignored once a match or miss had been cached.
* Entity code generation: new `IllegalArgumentException`s for a Lombok accessor colliding with an `Object` method (`getClass`, `Builder.wait(long)`, `Builder.equals(Object)`), also, as a best effort, for a plain top-level field of the additional class body (non-`static`, with or without an access modifier, on one line or several, and carrying no Lombok annotation that may change its accessor or builder method names; Unicode escapes are read as javac reads them, and so are names (identifier-ignorable characters such as a zero-width space inside a field, method, type name or keyword are ignored, so a builder method spelled `wa\u200Bit` is `wait`; the same holds for generated field names, from `customFieldMappings`, the `fieldNameConverter` or a column label: a name such as `wa\u200Bit` is checked and emitted as `wait`, so it is rejected when it collides with Lombok's `wait(long)`/`getClass()`/`equals(Object)`, is a keyword, or is the field of another column (the generated class did not compile), the `copy()` method and property-name constants use the name of the field that exists, and `idFields`/`excludedFields`/... still match the name as supplied), and type names inside string literals do not count as declarations): a field whose Lombok getter would be `getClass()` (a non-`boolean` field named `Class`, also a `final`, initialized or `boolean[]` one) unless the body declares a method named `getClass` ignoring case that can be called without arguments (no parameter, or a single varargs parameter, a receiver parameter `Type this` not counting; one requiring an argument, such as `getClass(int)` or `getClass(Entity this, int)`, does not stop Lombok from generating the getter, nor does one annotated `@lombok.experimental.Tolerate`, written qualified or as `@Tolerate` with exactly that class in `classNamesToImport`), and with `generateBuilder` a `long wait` or `Object equals` field except an initialized `final` one; a builder field (generated or written in the body) is not checked when the body declares the builder class itself (`static class <ClassName>Builder`) with a method of exactly the field's name, whatever its parameters, that is not annotated with Lombok's `@Tolerate`, or with a field of exactly that name whose type is not the colliding parameter type (`long` for `wait`, `Object` for `equals`; Lombok takes the builder method's parameter type from that field, so `Long wait;` gives `wait(Long)`); a builder class declaring neither, such as an empty one of any form, one with only members of other names, or one declaring `long wait;`/`Object equals;`, still receives Lombok's `wait(long)`/`equals(Object)`; neither field is checked when the builder class is declared more than once, or is not empty and is declared in a form the check does not interpret (annotated, generic, with a superclass or interfaces, with nested types, with a field declaration that cannot be parsed, or not a `static` class), nor a body field `equals` written with the simple type name `Object` when the entity class itself is named `Object`, the body declares another type named `Object` or `classNamesToImport` imports one (a `java.lang.Object` field, generated or written in the body, is still checked); a field carrying a Lombok annotation that may change its accessors (`@Getter`, `@Setter`, `@Accessors`, `@Singular`, `@Builder.Default`, any `lombok.`-qualified one, but not `@NonNull` or the `@ToString`/`@EqualsAndHashCode` `Exclude`/`Include`) is not checked; array dimensions after the name belong to the type (`long wait[]` is accepted), and annotations count wherever lines break. Further new `IllegalArgumentException`s: a `customFieldMappings` type (or array component type) in the unnamed package when `packageName` is set (a named package can't reference it; the entity did not compile), a blank `srcDir`, a `null` or blank `fieldTypeAnnotationArguments` target or `null` value, a column name with surrounding whitespace under the abacus/JPA `@Column`, and a blank column label, or a `null` or blank column name where the label is `null` or empty (a non-empty label is used as is), which is rejected up front (a `null` name failed with `NullPointerException`; a blank one was rejected only as an invalid field name, and was emitted as `@Column(name = " ")` when a `fieldNameConverter` or `customFieldMappings` named its field); `MIN_FUNC`/`MAX_FUNC` return `null` for a `null` property class or blank name (a `null` property class threw `IllegalArgumentException`; an empty name produced `min()`, a blank one `min( )`); `JsonXmlConfig.ignoredFields` drops empty tokens. A built-in annotation written in the additional class body with Unicode escapes keeps its import (it was pruned and the entity did not compile).
* Transactions: a `SqlTransaction` rollback action that puts back a `byte[]` ID compares it by content; Spring transaction owners are looked up by identity (a connection holder or transaction status with its own `equals` could reach another transaction's record) without a global lock, and `SpringTransactionTracker.unresolvedTransactionCount()` counts without allocating snapshots. `SpringApplicationContext` also clears the context injected into a bridge bean when that context closes, so the bean's later `destroy()` no longer unregisters the same context registered again by another bridge. `JdbcUtil.runInTransaction`/`callInTransaction`: a rollback that throws an undeclared checked exception (Kotlin, sneaky throw) after the command failed is attached to the command's failure as suppressed instead of replacing it. A closed query no longer references the transaction it was prepared in, so a query kept after `close()` no longer keeps that transaction reachable.
* `JdbcUtil`: `tableExists`/`getColumnNames` on PostgreSQL-compatible databases inside a transaction roll back to the probe savepoint when reading the schema search path fails with an `Error` or undeclared checked exception (the caller's transaction was left aborted); an undeclared `InterruptedException` from `Blob`/`Clob.free()` after a failed read, from the rollback of a failed `runInTransaction`/`callInTransaction` command, or from closing an extracted result set after the extraction failed (a MySQL streaming result reading its unread rows) that is attached as suppressed re-sets the interrupt flag; `executeBatchUpdate`/`executeLargeBatchUpdate` count a batch whose driver returns `null` from `executeBatch()`/`executeLargeBatch()` as 0 rows (it failed with `NullPointerException`); reading a `Blob`/`Clob` (`blobToString`/`clobToString`/`writeBlobToFile`/`writeClobToFile`, and a LOB column read by `getColumnValue`, row extraction or `ResultSetProxy`) keeps an undeclared checked read failure primary over a failing `free()` (it was replaced).
* `ResultSetProxy.getObject(int|String)`: a `JAVA_OBJECT` column (metadata class `java.lang.Object`) whose first non-null value is an `oracle.sql.TIMESTAMP`, `TIMESTAMPTZ`, `TIMESTAMPLTZ` or `DATE` caches the generic object getter; it cached the timestamp or date getter, so later rows holding other types were forced through `getTimestamp`/`getDate`. `getObject(int)` and `getObject(String)` share the getter cached for a column: a label read adopts the getter `getObject(int)` cached, and fills the index cache once `getObject(int)` has been called.
* `JdbcUtil.skip(ResultSet, ...)` records a driver result-set class that rejects `absolute()` without a strong static reference, so it no longer keeps a child or web-application class loader alive.
* `SqlTransaction.runOutsideTransaction` reports a transaction its command left open as not closed in `SqlTransaction.runOutsideTransaction` (it named `callOutsideTransaction`), and `JdbcUtil.callOutsideTransaction`/`runOutsideTransaction` name their own `JdbcUtil` method instead of the `SqlTransaction` one.
* `CrudDao.batchUpsert(entities, matchPropNames[, batchSize])` (also `UncheckedCrudDao`) rejects a `null`, blank or unknown match property name with `IllegalArgumentException` also for a `null` or empty `entities`, checked against the DAO's entity class; such a call returned an empty list, while a non-empty collection was rejected.
* `loadJoinEntitiesIfAbsent` by property name resolves the name against the DAO's entity class, as the join loads do: a property declared only by a subclass of the entity class is rejected with `IllegalArgumentException` (it was skipped when already set, and failed only when it had to be loaded).
* A custom `@Query(batch = true)` INSERT whose rows are declared through a type variable of a generic DAO super-interface bound to the DAO entity (`Collection<T>`, `Collection<? extends T>`, `<E extends T> Collection<E>`) is recognized as an entity batch by its declaration, as `Collection<User>` is: a batch holding only `null` rows whose generated keys are written back is rejected with `IllegalArgumentException` instead of being inserted as all-`NULL` rows (one-parameter SQL; SQL with several parameters already rejected a `null` row).
* `@Query` methods with `collectionAsSingleParameter` and `fragmentsContainNamedParameters` that take fragment parameters (`@SqlFragment`/`@SqlFragmentList`/`@BindList`) bind the element by the name of the expanded SQL's only non-system named parameter, at every occurrence (4.10.0 bound it at index 1). Expanded SQL with another number of named parameters is rejected with `IllegalArgumentException` before a connection is obtained or a statement prepared, and for a batch method before its transaction scope begins, also for a `null` or empty batch; the fragment mapping and SQL parsing of such a batch method also run before the scope. Without fragment parameters the SQL is checked when the DAO is created (`UnsupportedOperationException`), as without `fragmentsContainNamedParameters`.
* JSON-serialized DAO result caches: an `EnumSet` or `EnumMap` inside a collection, map or array (also one held by an `Optional`/`Nullable` there) is copied as one, as a top-level one is: a nested `EnumSet` (`List<EnumSet<Status>>`) failed every call, and an `EnumMap` where a plain `Map` or `Object` is declared came back as a `HashMap`.
* `JdbcUtil.tableExists`/`getColumnNames` on PostgreSQL-compatible databases in a transaction: an `Error` while releasing the `tableExists` probe savepoint after a successful probe no longer rolls back to the savepoint (`getColumnNames` already released it after its probe; the `Error` still propagates); the search-path query and the savepoint that `createTableIfNotExists`/`dropTableIfExists` now use behave the same, so a successful `CREATE`/`DROP` is never rolled back. A driver without `releaseSavepoint` (`AbstractMethodError`) no longer fails these methods: that error of the release is ignored after a successful statement and when a failed one is answered with `false` (in 4.10.0 it propagated from the `tableExists` probe in both cases, from the `getColumnNames` probe after a successful probe, and from both after reading the PostgreSQL search path).
* `count(Condition)` also drops a trailing `LIMIT`/`OFFSET` whose value is a PostgreSQL positional parameter (`LIMIT $1 OFFSET $2`) from a literal `SqlExpression` condition or its `WHERE`, as it drops `LIMIT ?`; it was kept, so an `OFFSET` skipped the single count row and the count became 0.
* CSV import (`importCsv`, `importCsvFrom(...).to(...)`): an `IOException` thrown without being declared (by a Kotlin or sneaky-throwing parameter setter, or a JDBC call) propagates as itself, as for `importData` and `copy`; it was wrapped in an `UncheckedIOException`, which is now kept for opening, reading or closing the CSV source.
* Entity code generation reads the additional class body as javac does, translating Unicode escapes before recognizing its fields: a string literal delimited by escaped quotes (`\u0022a,b\u0022`) is no longer rejected as a malformed field declaration, a `;` inside such a literal no longer produces a `copy()` assignment to a field that does not exist (the entity did not compile), and with every column excluded such a literal no longer keeps `@AllArgsConstructor` next to `@NoArgsConstructor`, or drops it when `@Builder` needs it.
* Javadoc: `loadJoinEntitiesIfAbsent` requires the exact property name (a case or underscore variant is rejected); the join-loading `findFirst`/`findOnlyOne`/`list`/`get`/`getOrNull` overloads with source property names reject invalid join metadata with `IllegalArgumentException` also when no entity matches (the `includeAllJoinEntities` overloads only when the flag is `true`); a `java.util.Optional` return type with `@PrefixFieldMapping` is rejected with `UnsupportedOperationException`; the entity code generation methods document their blank-`srcDir` and `fieldTypeAnnotationArguments` checks; the cache-key table segment of `Jdbc.DaoCache` is the encoded table name (`%` as `%25`, `#` as `%23`); `queryForSingleValue`/`queryForSingleNonNull`/`queryForUniqueValue`/`queryForUniqueNonNull(Class)` close the query when resolving the target type fails; `callOutsideTransaction`/`runOutsideTransaction` attempt the rollback of a transaction left open and register again only the suspended transactions still open; `CrudReadOps.queryForChar(propName, id)` returns `(char) 0` also for an empty string; the single-id element rule of `batchGet`/`count(ids)` (no `EntityId`, `Map` or bean element, records included; a record registered as a non-bean class is a scalar id); `ReadOps` methods taking `selectPropNames` reject a `null`, empty or blank element with `IllegalArgumentException`; a `@Query` procedural block keeps its trailing semicolon and takes positional parameters only; `@PrefixFieldMapping` maps a prefix to a single property name, not to a dotted path (a nested path such as `billing.address` was documented but never worked) and states which return types DAO creation checks; `upsert(entity, matchPropNames)` resolves the names against the DAO's entity class; `batchSave` with a batch size, property names or named SQL, and `loadJoinEntities(Collection, String[, Collection])`, validate their arguments also for empty entities; the table copies document the `IllegalArgumentException` for a source table without columns; the column-name filter of `BiRowMapper.to(...)` and the entry filter of `BiRowMapper.toMap(...)` receive `null` for a column without a label (a bean target with `ignoreUnmatchedColumns = true` skips such a column without calling the filter); `prepareQueryForLargeResult`/`prepareNamedQueryForLargeResult` (of `JdbcUtil` and the DAOs) keep a negative fetch size and restore the fetch settings on close; `@Transactional(isolationLevel = NONE)` with `REQUIRED`, `MANDATORY` or `REQUIRES_NEW` is rejected when the DAO is created; the lazy `stream(...)`/`paginate(...)` reads of an unchecked DAO report a Spring connection-acquisition failure caused by an `SQLException` as `UncheckedSQLException` (checked DAOs let `CannotGetJdbcConnectionException` through); `prepareQuery`/`prepareNamedQuery(selectPropNames, cond)` and their `ForLargeResult` variants reject a `null`, empty or blank property name and select all properties for a `null` or empty selection; `exportCsv` throws `java.io.UncheckedIOException` also when formatting a column value fails with abacus-common's `UncheckedIOException`; `BiRowMapper.to(Class...)` returns a stateless mapper for a single-column scalar target, and for an array or `List` target without filter or converter; the `<TD>` type parameter of the read-only join helper interfaces is the DAO interface self-type; for row-mapped results, `@PrefixFieldMapping` is ignored for a prefix that itself names a property of the entity (ignoring case and underscores), while `@MergedById`/`@MappedByKey` methods apply the explicit mapping first; the reserved system-time `@Bind` rejection applies to named SQL (a procedure call with positional parameters is not checked); the column-name converters of `BiRowMapper.to(...)` for array, `List` and `Map` targets and of `BiRowMapper.toMap(...)` receive `null` for a column without a label; `Dao.upsert(entity, cond)` without an updatable property runs no `UPDATE` and returns the loaded record holding the merged values; `batchSave(namedInsertSql, ...)` names what is still validated for empty entities; the insert/save property-name rules name the DAO's entity class; `createTableIfNotExists`/`dropTableIfExists` and `tableExists` document the `Error`s of their savepoint handling, and the table-not-found check its exact SQLState `42501` rule; `@PrefixFieldMapping` states which `u.Optional` methods apply the mapping; a `@Query` stored-program definition (`CREATE ... END;`) loses its trailing semicolon like other SQL (end it with `;;` to keep one); the join load/delete methods reject a `null` element of `entities` before any statement runs and require the exact property name of the DAO's entity class.
* An `Error` thrown by the SQL log handler or SQL extractor after a statement ran no longer replaces the statement's own failure (it is attached as suppressed), and no longer skips clearing the statement's parameters or batch. Likewise, an `Error` from clearing the statement's parameters after a failed `executeQuery`/`executeUpdate`/`execute` is attached to the statement's failure as suppressed (it replaced it). After a successful execution such an `Error` still propagates: the SQL log handler's first, with an `Error` of the parameter or batch clearing, which now runs after it, attached as suppressed, and a query's result set is closed when such a cleanup failure propagates (it stayed open).
* DAO result caches without Kryo key a `Condition` argument holding a `byte[]` value of an `Object`-typed property by the array content: every call made a new key, missed the cache and added an entry (a `byte[]`-typed property, such as a `byte[]` id in `batchGet`/`count(ids)`, was already keyed by content).
* `@Transactional(propagation = REQUIRES_NEW)` reads the DAO's `dataSource()` once per call: a DAO whose `dataSource()` routes between data sources could suspend the transaction of one data source and begin the new transaction on another.
* The `BiRowFilter`/`BiRowMapper`/`BiRowConsumer` reads of a query (`findFirst` with a row filter, `list`, `count`, `anyMatch`/`allMatch`/`noneMatch`, `forEach`), the generated-key extractors, `CallableQuery.listAndGetOutParameters(BiRowMapper)`/`listAndGetOutParameters(BiRowFilter, BiRowMapper)` and `JdbcUtil.stream(ResultSet, BiRowFilter, BiRowMapper)` read the column labels when the first row is read: on an empty result, a failing `getMetaData()` no longer fails the call. `JdbcUtil.stream(ResultSet, BiRowMapper)` no longer skips a row when reading the column labels fails and the element is requested again.
* Performance: `exportCsv` reuses a column's formatting type while consecutive values have the same class, `copyTable`/`copy` read the source table's metadata once instead of twice, and `addBatchParameters(Iterator)` of single values reuses the type of the previous value of the same class.
* `addBatchParameters(Collection|Iterator, Class)` closes the query (releasing a data-source query's connection) when resolving the element type fails, such as for a malformed custom type handler; the failure stays primary and a close failure is attached as suppressed. The query stayed open.
* `AbstractQuery`: `addBatch()`, `setFetchDirection`/`setFetchDirectionToForward`, `setFetchSize`, `setMaxFieldSize`, `setMaxRows`, `setLargeMaxRows` and `setQueryTimeout` close the query (releasing a data-source query's connection) also when they fail with an undeclared checked exception (a Kotlin or sneaky-throwing driver or batch action), as for an `SQLException`; the query stayed open. A query kept open for reuse (`closeAfterExecution(false)`) whose statement was closed meanwhile (`closeOnCompletion()`, a closed connection) no longer fails its multi-result reads (`query2ResultSets`, `listAllResultSets`, `streamAllResultSets`, ...) after a successful read: the remaining results of a closed statement are not drained (the driver's "statement closed" error was thrown). A statement kept open (`closeAfterExecution(false)`) after a multi-result read (`query2ResultSets`, `listAllResultSets`, `streamAllResultSets`, ...) is no longer advanced again with `getMoreResults()` once its MySQL Connector/J streamed results have been read to their end. An undeclared `InterruptedException` attached as suppressed while a query cleans up after a failure (closing the multi-result iterator, draining a statement kept for reuse, a close handler) re-sets the interrupt flag, as does one thrown by a close handler and suppressed onto another handler's failure or onto a failed statement cleanup in `close()`, one logged after `Future.cancel` of an async query, and one from the statement close after a failed preparation.
* `@Query` SQL that is a procedural block keeps its trailing semicolon: SQL whose first keyword (after whitespace and comments) is `BEGIN` or `DECLARE` and that ends with `END;` or `END label;`, also after a leading Oracle block label (`<<outer>> BEGIN ... END outer;`) (of a doubled `END;;` one semicolon is removed), inline or resolved from a `SqlMapper`/`@SqlScript` id (also for the `String...` SQL of a default method). The semicolon was removed, so Oracle rejected an anonymous PL/SQL block (PLS-00103). Other SQL is unchanged: inline SQL loses one trailing semicolon (also a PostgreSQL `BEGIN;`), or all of them when it has named parameters, and SQL resolved by id loses all of them. Parameters in a block must be positional (`?`): named parameters are not recognized there.
* `JdbcUtil.runIgnoringSpringTransaction`/`callIgnoringSpringTransaction` re-enable Spring transaction participation also when the logger (or an appender) fails while the toggle is logged; the thread stayed with Spring participation disabled. Likewise `callOutsideTransaction`/`runOutsideTransaction` (of `JdbcUtil` and `SqlTransaction`) and a transaction begun from a Spring completion callback no longer leave Spring participation suspended for the data source on the thread when the logger fails while the suspension is logged: it was stored before it was logged, and nothing resumed it.
* `insert(namedInsertSql, entity)`, `save(namedInsertSql, entity)`, `batchInsert(namedInsertSql, ...)` and `batchSave(namedInsertSql, ...)` reject a whitespace-only `namedInsertSql` with `IllegalArgumentException`, the batch methods also for a `null` or empty collection. On a non-update DAO it failed with a misleading `UnsupportedOperationException`; on other DAOs an empty batch returned normally.
* Javadoc: `@PrefixFieldMapping` with a `u.Optional` return and `op = list`/`query`/`stream` is rejected at DAO creation; a procedural block keeps its final `;` on every database; close failures of result-set wrappers during extraction; an `Error` from releasing the probe savepoint after an answered failure in `tableExists`/`createTableIfNotExists`/`dropTableIfExists`; the stateless mapper of `BiRowMapper.to(entityClass, prefixAndPropNameMap)` with an empty map.
* `JoinEntityReadOps.stream(sourceSelectPropNames, joinEntityClasses, cond)` copies the join entity classes when called; changing or clearing the collection before the lazy stream was consumed changed which join entities were loaded.
* A failed rollback no longer replaces the failure of a DAO operation that opens its own transaction scope when the rollback throws a checked exception without declaring it (Kotlin, a sneaky throw by the driver or a wrapper, such as an `InterruptedException`): `deleteJoinEntities(entity|entities, joinEntityClass)` and `deleteJoinEntities(entity|entities, joinEntityPropNames)`, `Dao.upsert(entity, cond)`, `CrudDao.upsert(entity, cond)` and `CrudDao.batchUpsert(...)` (with their unchecked variants) throw the operation's own failure with the rollback failure suppressed, and re-set the thread's interrupt flag for a suppressed `InterruptedException`. That exception escaped the cleanup, discarded the operation's failure and lost the interrupt request; only a rollback `RuntimeException`/`Error` was suppressed. The built-in operations that run in a transaction scope of their own (`batchInsert`, `batchSave`, `batchUpdate`, `batchDelete`/`batchDeleteByIds`, `deleteJoinEntities(entities, joinEntityPropName)` for more than one entity), batch `@Query` methods and `@Transactional` DAO methods behave the same way (the undeclared exception escaped them as well). A rollback failure with no operation failure still propagates as itself.
* `ResultSetProxy.getObject(int)` reads from the wrapped result set when the driver returns `null` metadata, materializing and freeing a `Blob`/`Clob` as `byte[]`/`String` as `getObject(String)` does and converting an Oracle `TIMESTAMP`/`TIMESTAMPTZ`/`TIMESTAMPLTZ`/`DATE` value to a `Timestamp`; it threw `NullPointerException`. With `null` metadata, `getObject(String)` also converts an Oracle `DATE` value to a `Timestamp` (it threw `NullPointerException`). Both convert such a value also on a later row of a column whose earlier values had another type (such as text).
* `loadAllJoinEntities`, `loadAllJoinEntitiesIfAbsent`, `deleteAllJoinEntities`, and `loadJoinEntities`/`deleteJoinEntities` of several property names, taking a collection and an `Executor` (or `inParallel`), reject a `null` element on the calling thread before any task is submitted: every task rejected it on its own (the exception carried one suppressed duplicate per further join property), and an executor refusing a task replaced the `IllegalArgumentException` with its `RejectedExecutionException`.
* `loadJoinEntities`/`loadJoinEntitiesIfAbsent` with a partial `joinSelectPropNames` select the referenced join-key properties also when the join entities of a single source entity are loaded through a direct (one-to-one/one-to-many) join (one entity, a one-element collection, or the only entity `loadJoinEntitiesIfAbsent` still has to load). They were added only for several source entities and for many-to-many joins, so e.g. `order.userId` was `null` or set depending on the number of parents. A key the selection already names, also by its column name, is not selected twice; `JoinInfo.selectSqlPlan` builds its SELECT likewise. The join loads taking `joinSelectPropNames` reject a `null`, empty or blank name in it with `IllegalArgumentException` also when nothing is loaded (no entities, or a `loadJoinEntitiesIfAbsent` whose property is already set); it was rejected only once a join query was built.
* Parallel join loads and deletes rethrow an `Error` thrown by a task as itself also when an earlier task had failed with an exception, or when the executor rejected a later task; the `Error` ended up suppressed under that exception (e.g. an `SQLException`) or under the `RejectedExecutionException`. A `VirtualMachineError` (such as `OutOfMemoryError` or `StackOverflowError`) a later task threw is rethrown in place of an ordinary `Error` an earlier task threw. The other failures stay attached to it as suppressed exceptions: the failure collected first (with the failures suppressed on it) and each later failure.
* `insert`/`save`/`batchInsert`/`batchSave`/`update`/`batchUpdate` with property names build and bind the statement with the properties the names resolve to (ignoring case and underscores, or by column name): a spelling such as `"FIRSTNAME"` for `firstName` failed in the database with an unknown column, a `@Column`-mapped property named by another spelling was written to the naming-policy column of that spelling instead of its own, and with `@DaoConfig(callGenerateIdForInsertIfIdNotSet = true)` an ID property named `"ID"` did not call `generateId()`.
* `@PrefixFieldMapping`: an entry whose field name is no property of the class the rows are mapped into (a misspelled name, or a nested path such as `bill=billing.address`, which the 4.10.0 Javadoc gave as an example) fails DAO creation with `IllegalArgumentException`; it was ignored, so a `@MergedById`/`@MappedByKey` method returned its entities without the nested object and a row-mapping method failed at its first call. For `@MergedById`/`@MappedByKey` methods, whose merge applies the entries at every nesting level, the field name may also name a property of a nested bean; a `Dataset` method applies them to the entity class's own properties only.
* An insert of an entity with an explicit array ID (`byte[]`) no longer replaces the entity's array with the copy the driver returns as the generated key, nor registers an ID snapshot in a transaction.
* An undeclared `InterruptedException` thrown while a transaction is rolled back or its connection is reset after another failure (a failed commit, a failed isolation change, an earlier cleanup failure), also by the rollback or auto-commit restore of `JdbcUtil.executeBatchUpdate`/`executeLargeBatchUpdate(Connection, ...)` after a failed batch or commit, re-sets the thread's interrupt flag when it is attached to that failure as a suppressed exception. Inside a transaction on the DAO's data source, where their tasks run on the calling thread, the parallel join loads (`Executor`/`inParallel` overloads of `loadJoinEntities`, `loadJoinEntitiesIfAbsent`, `loadAllJoinEntities`, `loadAllJoinEntitiesIfAbsent`) re-set it as well when a task fails with an undeclared `InterruptedException` that is wrapped in an `UncheckedInterruptedException` or suppressed on another failure (it was treated as coming from another thread).
* Entity code generation, continued: a generated class may have the simple name of `EnumType`, `NamingPolicy`, `ReadOnly`, `NonUpdatable`, `Type` or `JsonXmlConfig` also when the generator emits that type (`jsonXmlConfig.enumerated` in a class `EnumType`, `readOnlyFields` in a class `ReadOnly`), or the simple name of the selected `Table`, `Column` or `Id` annotation: its own use is emitted fully qualified without the import (the class name was rejected for colliding with the import); a use of that simple name in the additional class body, or a `classNamesToImport` entry for it, is still rejected as a collision. A member type the additional class body declares with the simple name of a built-in field annotation (`Id`, `Column`, `ReadOnly`, `NonUpdatable`, `Type`; e.g. a nested composite-key class `Id` or an `enum Type`) no longer breaks the generated fields: their annotations are emitted fully qualified and the import is left out (`@Id` did not compile, and next to a nested `@interface ReadOnly` a read-only field silently carried that annotation instead of abacus's). In the additional class body, the type arguments of a method reference (`Gen::<String, Integer>of`) and of an array constructor reference (`Map<?, ?>[]::new`) in an initializer are no longer read as comparisons (the field declaration was rejected with `IllegalArgumentException`). New `IllegalArgumentException`: a generated field, or a top-level field of the additional class body, named `java` when the `equals`/`hashCode`/`toString` Lombok generates refer to the package `java` for a `float`, `double` or array field (a generated one not named with a leading `$`, or a plain non-`static` body field without a Lombok annotation; a method the body declares itself, an `equals` callable with one argument or a `hashCode`/`toString` callable without arguments not annotated `@Tolerate`, keeps Lombok from generating that method); the entity did not compile. Otherwise the name is accepted. Also rejected: a type named `java` declared at the top level of the additional class body (`static class java { }`), which obscures that package in the whole class body (the methods Lombok generates carry `@java.lang.SuppressWarnings`; the entity did not compile). When every column is excluded, a constant of the additional class body whose string or character literal contains `@`, `{` or `}` (`"admin@example.com"`) no longer keeps `@AllArgsConstructor` next to `@NoArgsConstructor` (the entity did not compile). The generated class name is checked, emitted and used for the file name as javac reads it: identifier-ignorable characters such as a zero-width space are dropped, so such a spelling of `java`, `Data` or `String` is rejected like the plain name (the file name did not match the class javac saw); requested imports are compared the same way, also where they decide which `java.util` types are imported for the additional class body's fields (a requested `com.landawn.abacus.util.u.Opt\u200Bional` next to an `Optional<String>` field no longer adds `import java.util.Optional;`, which did not compile; 4.10.0 had this too), which `java.lang` types they shadow, and whether they shadow `Object` or import Lombok's `Tolerate`. Built-in import pruning reads names as javac does: a use spelled with an identifier-ignorable character (`@Read\u200BOnly`, `Naming\u200BPolicy`) keeps its import (it was removed and the entity did not compile).
* Javadoc, continued: `DataTransferUtil.copy(..., columnNames[, batchSize])` document the `IllegalArgumentException` for a source table without columns when `columnNames` is `null` or empty; the `CallableQuery` class documentation and `executeQuery()` describe the reading of the remaining results when the first result set of a reusable query, or of a MySQL Connector/J streaming call, closes; `NamedQuery` `setObject(String, Object, SQLType[, int])`, `setObject(String, T, Type)`, `setParameters(Map)`, `setParameters(T, TriParametersSetter)` and `addBatchParameters(Iterator)` state that an invalid argument closes the query; the bean-binding methods of `NamedQuery`/`CallableQuery` describe the stream binding of `Object`-typed properties; `batchInsert(namedInsertSql, ...)` does not parse the SQL parameters for empty entities; `batchUpsert` entities must not share a match key (also one the database considers equal); an interrupted parallel join load or delete still completes (a delete commits its deletes) before `UncheckedInterruptedException` is thrown; `groupTo(..., downstream, supplier)` states what a failing extractor leaves in the supplied map; `@PrefixFieldMapping` rows are mapped into the declared element type, which must be a bean class.
* KRYO DAO result caches can copy results that contain an `ImmutableList`, `ImmutableSet` or `ImmutableMap` created by abacus-common 8.3.7. That version keeps small wrappers in internal containers that Kryo cannot create.
* With abacus-common 8.3.7, `@JoinedBy` properties can use a container class that fixes its element type (`class OrderList extends ArrayList<Order>`); they were rejected as "not an entity type". CSV export no longer repeats a failed write, which could duplicate output the destination had partly taken. A handler class in `@Type(clazz = ...)` whose type name belongs to another type is rejected with `IllegalArgumentException`.
* Built and tested against abacus-common 8.3.7 and abacus-query 4.10.1 (still `provided` dependencies; 4.10.0 was built against abacus-common 8.3.3 and abacus-query 4.9.8). With abacus-common 8.3.5 or later on the class path, behaviour of abacus-common that shows through this library changes: reading a column into a `Short` wrapper (`queryForSingleValue(Short.class)`, `list(Short.class)`, `ColumnGetter.forType(Short.class)`, `Short` bean properties, DAO methods returning `Short`) converts the driver's `getObject` value as the `Integer`/`Long`/`Byte` wrappers do: a fraction is truncated instead of rounded by the driver, an out-of-range number throws `ArithmeticException` and a non-integer value (`BOOLEAN`, `' 12 '`, `'1.9'`) throws `NumberFormatException` instead of the driver's `SQLException` or conversion; primitive `short` targets (`queryForShort()`, `short` properties) are unchanged. `Jdbc.ResultExtractor.toMergedList(...)` and DAO methods annotated with `@MergedById`/`@MappedByKey` de-duplicate nested entities whose id column is selected under its `@Column` name (`"emps.emp_id"`), as for the property name; such rows used to give one nested entry per joined row. A nested `Set` of beans filled from dotted column labels (`list(Class)`, `BiRowMapper.to(...)`) holds each element under the hash of its populated state, so `contains`/`remove` find elements with value-based `equals`/`hashCode`. A record declaring accessor-like methods besides its components (`getFullName()`, `isActive()`) can be read (`list`/`findFirst`/`stream`/`BiRowMapper.to`) and copied by a JSON DAO result cache; it failed with `UnsupportedOperationException` ("No all arguments constructor found"). A selected column named after such a method is ignored.
* `CrudDao.batchUpsert` (all overloads, and the unchecked variants) updates a row whose match key the database considers equal to an entity's but Java does not (a `BigDecimal` of another scale, a `CHAR(n)` value the database pads, a case-insensitive collation), as `upsert` does. Such an entity was paired with no loaded row and inserted again, adding a duplicate row (or failing on a unique constraint), after which an `upsert` of that key failed with `DuplicateResultException`. Entities left unpaired are looked up one at a time, as by `upsert`: first those whose key likely matches a loaded row's key (differing only in case, accents, character width, trailing spaces, scale or timestamp offset); then, for match keys the database can compare loosely (text, temporal and enum keys bound by name; not enums bound by ordinal or code, `@Type(enumerated = EnumType.ORDINAL/CODE)`), the remaining ones are checked with one `exists` query per group of up to `batchSize` of them (split on a hit), so a batch with inserts can cost one more query, and other keys only while a loaded row is still unpaired. Each distinct key is looked up once (entities sharing it reuse the result), an entity whose single key is `null` is not looked up, and a batch whose entities all pair by Java equality runs no extra lookup, except a re-read of loaded rows whose keys look alike. An entity paired this way keeps the stored match value, as one paired by Java equality does (as `upsert(entity, matchPropNames)` now does too), and a lookup finding several rows throws `DuplicateResultException`, as `upsert` does. Keys that the database considers equal and that differ only in case, trailing spaces or scale count as the same key, and a row returned by the lookups of two batches (`batchSize`) no longer fails the call with `IllegalStateException` ("Duplicate key").
* `loadJoinEntities`/`deleteJoinEntities` of several property names and `loadAllJoinEntities`/`deleteAllJoinEntities`, taking an `Executor` (or `inParallel`), reject a disallowed `null`/default join key on the calling thread before any task is submitted. It was rejected only in the task of the join property using it, so outside a transaction the delete tasks of the other properties had already deleted, and committed, their rows (a load had filled in the other joins), and an executor refusing a task replaced the `IllegalArgumentException`.
* A `VirtualMachineError` (such as `StackOverflowError` or `OutOfMemoryError`) thrown by the rollback after a failed operation propagates, with the operation's failure attached to it as suppressed (unless that failure is one itself); it was attached to the operation's failure. This covers `JdbcUtil.runInTransaction`/`callInTransaction`, a batch of several parameter sets of `executeBatchUpdate`/`executeLargeBatchUpdate(DataSource, ...)`, and the transaction scopes of `deleteJoinEntities(entity|entities, joinEntityClass | joinEntityPropNames)`, `deleteAllJoinEntities`, `Dao.upsert(entity, cond)`, `CrudDao.upsert(entity, cond)` and `CrudDao.batchUpsert(...)` (and the unchecked variants). Likewise, one thrown by a handler's `Jdbc.Handler.afterInvoke`, by the cache update after a `@RefreshCache` write (a custom `Jdbc.DaoCache.update`), or while a failed insert puts back the IDs it generated propagates with the DAO method's failure attached as suppressed; of several failing `afterInvoke` calls or cache updates, a `VirtualMachineError` propagates over the earlier failures, and an undeclared `InterruptedException` from an `afterInvoke` or a cache update that ends up suppressed re-sets the thread's interrupt flag.
* `JdbcUtil.runWithSqlLogDisabled`/`callWithSqlLogDisabled`/`runIgnoringSpringTransaction`/`callIgnoringSpringTransaction`: a logger (or appender) failing while the setting is restored after the action failed no longer replaces the action's failure; it is attached to it as suppressed (the setting is restored either way).
* The join-loading `findFirst`/`findOnlyOne`/`list`/`stream` overloads and `CrudJoinEntityReadOps.get`/`getOrNull` taking `sourceSelectPropNames` (and the unchecked twins) reject a `null`, empty or blank name in it before any query runs, with an `IllegalArgumentException` naming `sourceSelectPropNames`, as `batchGet` does; the main select rejected it with a message of its own.
* `CrudReadOps.batchGet` (and the `CrudJoinEntityReadOps` `batchGet` overloads, with the unchecked twins) returns a row once when ids the database matches to it (such as `"abc"` and `"ABC"` under a case-insensitive collation) fall into different query batches, provided the id properties are selected; it was returned once per batch. `count(ids)` counts such a row once per query batch of `JdbcUtil.DEFAULT_BATCH_SIZE` ids (now documented).
* JSON-serialized DAO result caches: a type variable bound to a parameterized bean class or to a parameterized interface the JSON parser has no type for (`Base<Box<String>>`, an abstract `Base<ABox<String>>`, `Base<Comparable<?>>`, `Base<HasValue<String>>`) follows the rules of one bound to the class itself: elements sharing a subclass keep it and a result declared as the type variable keeps its runtime class, as in 4.10.0, and an array of an abstract class or interface is read as an `Object[]`, as in 4.10.0. A type variable bound to another parameterized type the parser reads itself (`Map.Entry<String, Long>`, `Pair<String, Long>`) is read with its type arguments; 4.10.0 read such elements as their raw class, so a `Long` value came back as an `Integer`. A method whose declared return type is a parameterized abstract bean class or an interface the parser has no type for (`Comparable<Long> get()`, `ABox<String> get()`) no longer fails every call ("Unsupported class: java.lang.Comparable", "No all arguments constructor found in class ..."): the result is copied as its runtime class. A library `ImmutableCollection` of a class the parser cannot construct, such as the one `N.slice(Collection, int, int)` returns for a collection that is not a `List`, is copied as an `ImmutableList` when it is the result (declared as `Collection` or `ImmutableCollection`) or is held by an `Optional`/`Nullable` of an unresolved type, and as the JSON default list among the elements of an untyped `List<Object>`; every call of such a method failed ("No default constructor found in class: com.landawn.abacus.util.Iterables.Slice").
* Javadoc, continued: `refresh`/`batchRefresh` reload the (non-join) properties of the DAO's entity class and reject a name unknown to it; `update(Map, cond)`/`update(Map, id)` bind an `InputStream`/`Reader` as a stream for a property without a type handler of its own (`Object`, `Closeable`, `AutoCloseable`, `Readable`, or a type variable bounded by one), while a custom `@Type` keeps its conversion; the `UncheckedInterruptedException` of the parallel join loads and deletes (thrown once every task finished, unless a task awaited before failed or threw an `Error`); the early returns of the join loads taking `joinSelectPropNames`; `JdbcUtil.executeQuery`/`executeBatch` state which cleanup failures are logged and which are attached; the Connection-based `DataTransferUtil.copy` table overloads document the product-metadata lookup when the copy runs.
* DAOs whose interface overrides `dataSource()` to route between data sources resolve it once per operation and run the whole operation on that data source: the transaction and statements of a `@Transactional` method (every propagation; see the `REQUIRES_NEW` entry), multi-row batch writes with their ID generation, `upsert`/`batchUpsert` (the transaction check, the lookups and the writes), every query batch of `batchGet`/`count(ids)`/`batchRefresh`, every page of `paginate`, the statements of `update(Map, cond)`/`update(entity, propNames, cond)`/`batchUpdate(entities, propNames, ...)`, join reads, loads and deletes (the parent query, every join query and worker task, and the transaction of a multi-property delete), the cache key of a cached method, and the dialect metadata lookup; `dao.dataSource()` called inside such an operation returns that data source. A lazy `stream(...)` (also a join `stream`) uses the data source pinned when it was created, such as inside a `@Transactional` method, and otherwise the one resolved when traversal starts. In 4.10.0 each step called `dataSource()` again, so a routing DAO could begin a transaction on one database and read or write another.
* `JdbcUtil.createDao(...)` no longer opens a connection to read the database product when it creates a DAO (it did so only for a debug log, and failed with `UncheckedSQLException` while the database was unreachable; `UncheckedSQLException` is removed from its `throws` clause): connection failures surface on first use, so call `getDBProductInfo(DataSource)` to check connectivity at startup. The product is read once per DAO, on first use, and only when the DAO has no configured dialect and a literal condition needs dialect-specific parsing (see below).
* DAO methods taking a `Condition`, property-name projections and raw SET expressions read SQL literals (`Filters.expr(...)` anywhere in the condition tree, subqueries included) with the database's syntax: the DAO's configured dialect, or otherwise the connection's database product, looked up once per DAO. Comments the SQL builder cannot render are replaced by a space (MySQL `#`, H2 and Snowflake `//` (ending only at a line feed on Snowflake), nested or mixed CR/LF comments), dialect-specific string literals (MySQL backslash escapes, PostgreSQL `E'...'`, Oracle `q'[...]'`, dollar quotes, SQLite) are rewritten to standard quoting, MySQL `a --1` is read as `a - -1`, and a literal's own trailing `ORDER BY`/`LIMIT`/`OFFSET`/`FETCH` is recognized by its position: `findFirst`/`findOnlyOne`/`exists`/`queryForXxx` add their row limit after a literal `ORDER BY` (also on databases that need an `ORDER BY` for a limit), and a literal starting with `ORDER BY` is no longer rendered as `WHERE ORDER BY ...`. A comment in a column expression (`selectPropNames`, the property name of `queryForXxx`, a raw assignment), an unclosed block comment, a MySQL/MariaDB executable comment, or literal text left unbalanced by the rewrite is rejected with `IllegalArgumentException`; 4.10.0 passed these literals to the database unchanged.
* DAO result caches (`@CacheResult` and `JdbcUtil.openDaoCacheScope()`): a call with an argument that is or holds an `InputStream`, `Reader`, `ResultSet`, `Statement`, `Connection`, `Blob`, `Clob`, `Array` or `SQLXML` is not cached, nor is a result that is, or wraps in an `Optional`, a stream, iterator, `Seq` or query (methods returning a query are not cached at all). A result holding a live JDBC handle (`Blob`, `Clob`, `Array`, `SQLXML`, `Ref`, `ResultSet`) is not cached either, also in a procedure's OUT parameters (returned alone or as the last element of a tuple), in a cursor output, or in the rows or dataset of a `@Query` result, where a column read as a collection, map, array, dataset or holder also bypasses the cache, so each call receives its own handles. Without Kryo the cache key holds each argument's runtime type (`1` and `1L` no longer share an entry), the full `Timestamp` precision and the enum constant, and an argument JSON cannot key faithfully (a bean with non-scalar or JSON-customized properties, another non-scalar object, NaN/Infinity, a custom `Condition` class) bypasses the cache instead of being keyed by its `toString()`; with Kryo the key holds the `Timestamp` nanoseconds, and an argument with fields Kryo skips (`transient`) bypasses the cache. Overloaded methods of one interface get distinct keys (the key includes the parameter types, as a custom `Jdbc.DaoCache` sees), and a key that cannot be built because an argument's class fails to link or its conversion throws an undeclared checked exception skips caching instead of failing the call.
* DAO cache annotations: an explicit `@CacheResult(enabled = true)` on a write method or on `refresh`/`batchRefresh`, and a zero `maxLiveTimeMillis`/`maxIdleTimeMillis` with the built-in cache, fail DAO creation with `UnsupportedOperationException` (the time limits failed only when a result was stored); type-level `@CacheResult` filters no longer apply to write and refresh methods (a broad filter such as `".*"` on a DAO with insert methods failed DAO creation), and type-level `@RefreshCache` filters no longer apply to read-only `@Query` methods whose names match them. A method with both an enabled `@RefreshCache` and `@CacheResult` always runs and is never served from the cache. `refresh`/`batchRefresh`, `upsert`/`batchUpsert` and the built-in reads that load join entities (also their parent lookup) bypass the DAO cache and cache scopes: a cached entity is no longer refreshed or filled with associations in place, and an upsert no longer decides between insert and update from cached rows.
* DAO cache invalidation: a write invalidates the caches of every enclosing `openDaoCacheScope()` scope, not only the innermost one; `deleteJoinEntities`/`deleteAllJoinEntities` also invalidate the cached results of the referenced and junction tables (the `Executor`/`inParallel` variants once every submitted delete has finished, also when one failed); invalidation deferred to a Spring commit tracks the transaction's connection holder by identity, so an equal but distinct holder no longer releases or keeps it.
* Kryo-serialized DAO result caches copy values carrying abacus-common's `Immutable` marker (only an allowlist of deeply immutable values is shared; 4.10.0 shared every `Immutable` value), and keep the shape of JDK factory collections (`List.of`, `Stream.toList`, `Set.of`, `Map.of`, singletons, `subList` views), hash, tree and concurrent maps, records (rebuilt through the canonical constructor) and `BiMap` inverses, with their `null` elements, shared references and self-references; a cycle through an immutable factory collection or a record constructor fails with `UnsupportedOperationException`. JSON-serialized caches keep the column types of a `Dataset` held in a collection, map, array or `Optional` (a `BIGINT` column stays `Long`), as they did for a top-level `Dataset`.
* `@Handler`: a handler whose `Jdbc.Handler<P>` type argument (for a handler field, its declared type) is not implemented by the DAO interface fails DAO creation with `IllegalArgumentException` (it failed with `ClassCastException` in `beforeInvoke`/`afterInvoke` at the first call). `@Handler.impl()` accepts any `Jdbc.Handler<?>` class, `EmptyHandler` implements `Jdbc.Handler<DaoBase<?, ?>>`, `Jdbc.HandlerFactory.create(...)` no longer has an exception type parameter, and the new `HandlerFactory.unregister(qualifier)`/`unregister(handlerClass)` remove a registered handler (not the built-in empty handler). `HandlerFactory.register(handlerClass)` returns `false` without constructing the class when a handler is already registered under its name (it created an instance first, and rejected an abstract class with `IllegalArgumentException`).
* A `Stream`, `Iterator`, `Seq` or query a DAO method produced is closed when the call fails afterwards (a failing commit, `Jdbc.Handler.afterInvoke` or performance log); it leaked. A logger failing while a DAO method applies or restores its `@SqlLogEnabled`/`@PerfLog` setting no longer fails the method.
* Custom `@Query` return types: a procedure call with the default operation returning `Jdbc.OutParamResult` runs `executeAndGetOutParameters()` (it was read as a single value); `listAll`/`queryAll` procedure methods may return any `Collection`; an INSERT, batch INSERT, UPDATE/DELETE or procedure method may return `Void` and returns `null` (4.10.0 rejected `Void` at DAO creation, or ran a procedure call as a query); a custom entity INSERT declared to return a primitive returns `0` when no key is generated and the entity's ID is `null` (it threw `NullPointerException`).
* `@OutParameter` gains `scale` (for `DECIMAL`/`NUMERIC`) and `typeName` (for `STRUCT`/`ARRAY`/`REF`), registered with the matching `registerOutParameter` overload. DAO creation rejects with `UnsupportedOperationException` an `@OutParameter` with a blank name or with both a name and a position, named and positional OUT parameters on one method, `scale < -1`, a blank `typeName`, or both `scale` and `typeName`, and, for a procedure call, two parameters bound to one name or a blank `@Bind` name.
* `@SqlFragment`/`@SqlFragmentList`/`@BindList` placeholders are substituted in one pass over the template, so text supplied for one placeholder is no longer replaced again when it looks like another (the result depended on the parameter order). With `fragmentsContainNamedParameters`, a `@Bind` name missing from the expanded SQL, or a named parameter of it without a binding, is rejected with `IllegalArgumentException` before a connection is obtained. `@Bind` with a fragment annotation on one parameter, and `@BindList` with `collectionAsSingleParameter = true`, fail DAO creation with `UnsupportedOperationException`; a blank `@Bind` name is rejected, and a `@Bind` without a value takes the parameter's name when the code is compiled with `-parameters` (it was rejected).
* DAO creation, further checks: `@MappedByKey`/`@MergedById`/`@PrefixFieldMapping` (and `@FetchColumnByEntityClass`, except on a re-declared `query(Condition)`/`query(Collection, Condition)`) on a default or built-in method, or on an INSERT/UPDATE/DELETE `@Query`, are rejected with `IllegalArgumentException` (they were ignored); a `@MappedByKey` map class must be public with a public no-argument constructor; `@PrefixFieldMapping` accepts a bean subtype or supertype of the entity and rejects `Nullable`, a `Map` without `@MappedByKey`, an abstract element type and single-row methods returning a list; a `@NonDBOperation` method declaring an enabled `@CacheResult`/`@RefreshCache`, `@Handler`, `@SqlLogEnabled` or `@PerfLog` fails with `UnsupportedOperationException` (only `@Transactional` was rejected); `@Transactional(isolationLevel = NONE)` with `REQUIRED`, `MANDATORY` or `REQUIRES_NEW` fails with `IllegalArgumentException`; `@Transactional` with a propagation other than `SUPPORTS`/`MANDATORY` also rejects a method declared to return a query, and a live query or lazy stream returned through a broader declared type (`Object`, `Optional`) is closed and rejected with `UnsupportedOperationException` at the call. Newly accepted: a positional `@Query` whose single parameter is a bean or `Map` with `collectionAsSingleParameter = true`, or a `Calendar`/`AtomicBoolean`; a `Seid` composite ID type and `Calendar`/`AtomicBoolean` single ID types of a `CrudDao`.
* A DAO interface re-declaring a built-in method (to narrow its return type or add `@CacheResult`, `@Handler`, `@Transactional`, ...) runs the built-in implementation with the re-declaration's annotations; DAO creation failed with `UnsupportedOperationException` ("No SQL annotation found ..."). Bridge methods and shadowed super-interface methods share one invoker, so handlers and caches run once (a bridge default method ran them twice), and `prepareQuery`/`prepareNamedQuery` overloads with `@Query` or other parameter types keep their own SQL instead of being taken over by the built-in ones.
* `paginate(...)`: each page's query is closed after the page is read, also when the parameter setter disables automatic closing, and a page returned as an empty array ends the stream. The condition is checked for `null` first, then the page size, parameter setter and result extractor are validated before the condition's outer `ORDER BY` is checked (4.10.0 reported a missing `ORDER BY` before an invalid page size, setter or extractor).
* Fetch settings the library chooses are hints: the fetch size of 1 or 2 of single-row DAO reads (`exists`, `count`, `findFirst`, `findOnlyOne`, `queryForXxx`, `get`, ...) and of custom `@Query` first/unique reads, the page size of `paginate` and `JdbcUtil.queryByPage`, and the implicit `FETCH_FORWARD` of query reads are skipped when the driver does not support them (`SQLFeatureNotSupportedException`, SQLState `0A...`/`HYC00`/`S1C00`, `UnsupportedOperationException`, `AbstractMethodError`) instead of failing the call; a fetch size is capped at the statement's `maxRows`, and a negative (MySQL streaming) fetch size is kept. The implicit `FETCH_FORWARD` is set once per query and not when the statement already fetches forward, and `JdbcUtil.executeQuery(Connection|DataSource, sql, ...)` no longer sets it. A query that changed both restores the statement's max rows before its fetch size when it closes, so a driver rejecting a fetch size above the max rows no longer leaves the fetch size unrestored.
* DAO `count(Condition)` reads the count as a `long` and throws `ArithmeticException` (now declared) when it exceeds the `int` range, and also drops a trailing `ORDER BY`/`LIMIT` of a literal wrapped in a single-operand `and`/`or`/`where` (`count(Filters.and(Filters.expr(...)))`). New `CrudReadOps.count(ids, batchSize)` (and the unchecked twin) counts in batches of the given size.
* `update(Map, cond)` and `CrudDao.update(Map, id)` (and the unchecked variants) reject a `null` or blank key, resolve a key to its property ignoring case and underscores or by column name, write a key naming no property as a raw column expression, and reject two keys writing the same column, with `IllegalArgumentException` before a statement is prepared; keys were used as given. The property-name lists of `insert`/`save`/`batchInsert`/`batchSave`/`update`/`batchUpdate` reject a `@Transient` or `@JoinedBy` property and two entries writing the same column (also a property and a raw `col = ...`), also for empty entities, and a raw SET expression with a blank side (`"a ="`) is no longer taken as raw.
* DAO methods selecting properties by name (the `selectPropNames` of `list`/`stream`/`findFirst`/`findOnlyOne`/`query`/`forEach`/`paginate`/`prepareQuery`/`getOrNull`, the property of `queryForXxx(propName, ...)`, `joinSelectPropNames`) select a property also when it is named by its column name or another case or underscore spelling, reading its mapped column under the requested label; such a name was converted by the naming policy (`OWNERCODE` became the column `ownercode`) and could fail or be ambiguous in a join. `list`/`stream(singleSelectPropName, cond)` read a column given by its column name with the type of the property it maps to (it was the raw JDBC value).
* `insert(namedInsertSql, entity)` and `batchInsert`/`batchSave(namedInsertSql, ...)` reject SQL with positional `?` parameters with `IllegalArgumentException` before generating IDs, the batch methods also for empty entities.
* Generated keys of DAO inserts: when the driver returns several generated columns, a single ID is read from the column whose label maps to the ID (column 1 was always read; a lone generic label such as `GENERATED_KEY`, or missing metadata, still uses column 1), and nothing is assigned when only non-ID or several unrecognized columns come back; composite IDs take only their ID components (labels matched ignoring case), and a partial composite key no longer resets the entity's other ID properties (such as a tenant ID) to their defaults. A batch-insert chunk whose returned keys are all default keeps its positions instead of being dropped, and a custom `@Query` batch INSERT whose keys are written back rejects a batch mixing entities with other or `null` rows with `IllegalArgumentException`.
* `CrudReadOps.batchRefresh(...)` (all overloads, and the unchecked twin) refreshes an entity whose ID the database matches to a row stored with another value (case or trailing spaces under the collation, `BigDecimal` scale, timestamp precision, an enum bound by name), as `refresh` does; such an entity was left unrefreshed, and several rows the database matches to one ID throw `DuplicateResultException`. Pairs that Java equality cannot confirm are verified with extra queries (one per group of missed IDs, or per ID), only for ID types the database can compare loosely: text, temporal, decimal, binary and custom types, and enums bound by name (the default), since a case-insensitive column can equate two constant names; integers, `UUID`, `LocalDate` and enums bound by ordinal or code (`@Type(enumerated = EnumType.ORDINAL/CODE)`) run none. `refresh(entity, propNamesToRefresh)` no longer selects the ID columns it does not refresh. The match property names of `upsert`/`batchUpsert` and the property names of `refresh`/`batchRefresh` must name mapped columns (a `@Transient`, `@NotColumn` or join property is rejected with `IllegalArgumentException` before any query), may be column names, and several spellings of one property are used once.
* `upsert(entity, matchPropNames)` and `CrudDao.upsert(entity)` keep the stored values of the match properties when they update a row the database matched under another spelling (they wrote the entity's spelling); `upsert(entity, Condition)` still merges every property. `upsert` and `batchUpsert` throw `DuplicateResultException` (now declared by `batchUpsert`) when their UPDATE changes more than one row, rolling back their transaction scope; `batchUpsert` also when its batch update by ID reports more updated rows than the rows it updates (a stored ID that is not unique; this cannot be detected where the driver reports no update counts). `batchUpsert` throws `IllegalStateException` when its lookup returns rows no entity matches (match columns the database does not treat as unique) and `DuplicateResultException` when one match key selects several rows (it updated only the row equal in Java), and issues one UPDATE for a row several entities match, merging them in order (it issued one per entity).
* `batchGet`/`count(ids)` bind the components of an ID bean or record with that class's property types, as `getOrNull` does (they used the entity's types), and accept `Calendar`/`AtomicBoolean` IDs of a property of that type (they were rejected as beans); they, `batchRefresh` and `batchUpsert` compare IDs and match keys held as `StringBuilder`, `StringBuffer` or `Atomic*` by content.
* Batch join loads of several source entities (`loadJoinEntities`, `loadJoinEntitiesIfAbsent`, `loadAllJoinEntities`, the join `find`/`list`/`get`/`batchGet` methods) match the rows to their owners as the database does: an owner whose join key the database matches under another value (case-insensitive collation, timestamp precision or offset, decimal scale, an enum bound by name) receives its rows (its association was left empty; only `byte[]` keys were compared by content). For such key types a load can run extra queries (a re-read per affected owner, or grouped `exists` checks) when some owners stayed unmatched; integer, `UUID`, `LocalDate` and enum ordinal/code keys run none. Many-to-many loads of several entities select each junction pair once (`SELECT DISTINCT`), so a target linked twice is returned once per owner, as a single-entity load already did.
* `JoinInfo.setJoinPropEntities` matches `BigDecimal` join keys by numeric value and `StringBuilder`/`StringBuffer`/atomic keys by content (also in composite keys), gives an owner with a `null` key part an empty association under `allowNullOrDefaultJoinKeys` (it received the entities of a `null`-key group), and fills join properties declared as abacus `ImmutableList`/`ImmutableSet`/`ImmutableCollection`/`ImmutableMap` with immutable containers (also on DAO loads). A `@JoinedBy` property of a raw `Map` or `Collection` type is rejected with `IllegalArgumentException` (`IndexOutOfBoundsException`/`NullPointerException`). Join SQL keeps quoted table and column names containing SQL keywords, `?`, dots or a trailing backslash intact, and a dialect suffix after the batch many-to-many `DELETE` predicate (the SQL could be malformed).
* Join loads check every requested property, class and parent for a disallowed `null`/default join key before loading anything, also in the sequential overloads loading several properties or classes, `loadJoinEntitiesIfAbsent` of several names, and the join `find`/`list`/`get`/`batchGet` methods with several join classes or more parents than one batch (the joins loaded earlier were already set on the parents); a stream checks one batch at a time. The join loads and deletes taking a collection of entities and of property names reject a `null` entity also when the names are empty. Inside a transaction, `Executor`/`inParallel` join loads stop at the first failing property, as the deletes do. Parallel join loads and deletes wait for a task the executor cancelled or ran before throwing, and report its failure, and unwrap a `CompletionException` like an `ExecutionException`. A checked DAO's join loads and deletes report a failure preparing a statement of an unchecked join-entity DAO as `SQLException` (it was `UncheckedSQLException`). The join `stream(...)` overloads also copy the source property names when called.
* Binding one `InputStream`/`Reader` instance to several parameters of one statement or batch row (positional `setParameters`/`setParametersFrom` and their batch rows, `NamedQuery`/`CallableQuery` map, bean and `EntityId` binding, also under different names, `@BindList` expansions and DAO `Condition` parameters, the `JdbcUtil` statement methods, `BiParametersSetter.forArray/forList`, `DataTransferUtil.importData` from a `Dataset`) buffers it once in memory and gives each position its own copy; 4.10.0 passed the same, already consumed stream to every position (only `setObjectForIndices` and a repeated named parameter were buffered). A single use is passed to the driver as before. An `InputStream`/`Reader` held by an `Optional`/`Nullable`/`Holder`, or bound as an `Object`, is bound as a stream.
* `NamedQuery.setParameters(Object)`/`addBatchParameters`, `CallableQuery.setParameters(Object)` and the `JdbcUtil` named-parameter methods bind a `Map` or `EntityId` by key even when its class also looks like a bean (it failed with "No property found"), and require every name to be a key (`containsKey`; an absent key whose `get` returned a value was accepted). `NamedQuery.addBatchParameters` of beans whose SQL reads no bean property rejects a later row of another class with `ClassCastException`. `CallableQuery.setParameters(Map)` rejects a `null`, blank or non-`String` key with `IllegalArgumentException` and closes the query; `registerOutParameter(String, ...)` also rejects a blank name, and the `SQLType` overloads close the query when `getVendorTypeNumber()` fails. `setObject(String, null, sqlType[, scale])` of `NamedQuery`/`CallableQuery` binds `setNull` with the SQL type. `setLong(..., BigInteger)` closes the query only when the value does not fit in a `long` (a driver failure closed it too).
* Queries: `setTimestamp(...)` from `java.util.Date`, `LocalDateTime`, `ZonedDateTime`, `OffsetDateTime` or `Instant`, `setTimestampForIndices(java.util.Date, ...)` and `setDate(..., LocalDate)` of `PreparedQuery`/`NamedQuery`/`CallableQuery` reject a value outside the range of `java.sql.Timestamp`/`java.sql.Date` with `IllegalArgumentException` on every JDK and close the query (on JDK 21 a wrong timestamp was bound, and `setDate(LocalDate)` wrapped on every JDK). `setObject` and the bulk, bean, DAO and `DataTransferUtil` binders reject an `Instant`, `OffsetDateTime`, `ZonedDateTime`, `java.util.Date`, `Calendar` or `XMLGregorianCalendar` outside the `Timestamp` range the same way, and bind an out-of-range `LocalDateTime`/`LocalDate` with JDBC 4.2 `setObject` only, without the lossy `Timestamp`/`Date` retry.
* `foreach(Class, consumer)` rejects a non-bean class, or a bean class with invalid property metadata, before the statement runs, also for an empty result, and closes the query (it failed only when a row was read). The `BiRowMapper` overloads of `insert`, `batchInsert`, `updateAndReturnGeneratedKeys` and `batchUpdateAndReturnGeneratedKeys` read the generated keys when the driver returns no or unsupported key metadata (an empty label list; a missing label falls back to the column name), where they threw.
* `CallableQuery`'s multi-result reads (`queryAllResultSets`, `listAllResultSets`, `query2ResultSets`/`query3ResultSets`, `streamAllResultSets`, and their `...AndGetOutParameters` variants) request `FETCH_FORWARD` as its single-result reads do, and continue past a result the driver reports as a result set but returns as `null`, instead of stopping there (the later results were lost); `executeAndGetOutParameters()` no longer advances a call that produced no result. `AbstractQuery.execute()` of a query that closes after execution, and `JdbcUtil.execute(DataSource|Connection, sql, ...)`, read the remaining results of a MySQL Connector/J streaming statement to their end before closing it, and throw an error the statement raises in a later result; the streamed result was closed directly, which left the connection unusable.
* Query streams (`stream(...)`, `streamAllResultSets(...)` and the extractor streams): an iterator taken from a closed stream reports no rows and no longer executes the query (with `closeAfterExecution(false)` it ran the statement after the close and left its cursor open). Closing a stream from one of its own callbacks stops further callbacks at once, discards a prefetched row, and closes the JDBC resources when the running driver call returns.
* `JdbcUtil.queryByPage(...)` closes each page's query before emitting the page, also when the parameter setter disables automatic closing (the statement and connection leaked), no longer retains the previous page, and ends iteration when the stream is closed or a page is empty or fails, also for an iterator obtained earlier (it could restart at the first page or re-run a failed one); a page returned as an empty array ends the stream (it never ended). The setter and extractor parameters accept `? super R`/`? extends R`.
* Multi-result reads fall back from `getMoreResults(KEEP_CURRENT_RESULT)` also when the driver reports it unsupported with SQLState `0A...`/`HYC00`/`S1C00`, `UnsupportedOperationException` or `AbstractMethodError`, and reading a statement's remaining results retries a failed result lookup once and goes on, reporting the first failure, instead of leaving the rest unread. `JdbcUtil.streamAllResultSets(Statement, ...)` accepts `ResultExtractor<? extends R>`/`BiResultExtractor<? extends R>`, and a failure reading the remaining results on close is attached to an extractor failure as suppressed.
* `JdbcUtil.getOutParameters` (and so the `...AndGetOutParameters` methods of `CallableQuery`) reads an OUT parameter defined twice only once, with its last definition (a cursor or LOB read twice could fail), reads `Types.NUMERIC` as `BigDecimal`, and closes or frees the cursors, LOBs, arrays and `SQLXML` values already read when a later read fails, as well as a LOB or cursor the driver reports as SQL `NULL`.
* The default executor of `JdbcUtil` (`callAsync`/`runAsync` without an executor, DAO async methods) starts threads on demand and runs up to max(128, 16 × CPU cores) tasks concurrently before queuing (4.10.0 ran at most max(64, 8 × cores) and kept that many threads forever); idle threads exit after 180 seconds. Its daemon threads (`abacus-async-jdbc-N`) use the library's class loader as their context class loader and do not inherit the submitter's `InheritableThreadLocal` values, and its shutdown hook (waiting up to `abacus.asyncExecutor.shutdownHookTimeoutMillis`, default 120000) is registered only while threads exist.
* `JdbcUtil.getDBProductInfo(DataSource)` and `tableExists(DataSource, String)` inside a `JdbcUtil` transaction on that data source use the transaction's connection instead of borrowing a second one (which could block on a single-connection pool, and did not see the transaction's temporary tables).
* `JdbcUtil.createHikariDataSource`/`createC3p0DataSource` close the pool they started when a later step fails (a C3P0 setter, an `Error`), and a logger failing while the creation is logged no longer fails the call or leaks the pool. `JdbcUtil.createConnection(driverClassName, ...)` loads the driver class through the thread's context class loader (then the library's) without initializing it there; `createConnection` no longer registers a second instance of a driver that registered itself, keeps no static reference to the driver class, and rejects a class that is not a `java.sql.Driver` with `ClassCastException` before connecting (now declared by `createConnection(Class, ...)`).
* `JdbcUtil.skip` also falls back to `next()` when `getRow()`/`isAfterLast()`/`absolute()` throw `UnsupportedOperationException` or `AbstractMethodError`, treats a result set whose `getType()` fails, with whatever exception, as forward-only, and, when a failed `absolute()` moved the cursor past the target or the end, repositions it and returns the number of rows actually skipped (it could exceed the request). Column metadata helpers tolerate partial driver support: `getColumnCount`/`getColumnLabels`/`getColumnIndex(ResultSet, ...)` answer 0, an empty list or -1 when `getMetaData()` returns `null` (`NullPointerException`); `getColumnIndex` returns -1 for a `null` label without reading metadata; `getColumnLabel`/`getColumnLabels`/`getColumnIndex` fall back to the column name, or skip it, when the driver reports the label or name accessor unsupported; `extractData` and the `getColumnNames` probe throw `SQLException` for missing metadata. Date normalization of raw result sets (`getColumnValue`, `getAllColumnValues`, `extractData`, `stream(rs, column)`) recognizes a column class name padded with whitespace and keeps the value when there is no metadata; `getAllColumnValues(rs, columnIndex)` rejects a non-positive index with `IllegalArgumentException` and normalizes dates like `extractData` (only on Oracle, decided once per call; it converted every value on every database). The Oracle check reads only the database product name: a driver failing `getDatabaseProductVersion()` no longer fails it, nor turns the conversion on for another database.
* `JdbcUtil.executeBatchUpdate`/`executeLargeBatchUpdate` no longer log a warning when the rollback or the auto-commit restore fails after a failed batch (the failure is still attached as suppressed). `getColumnNames`/`tableExists` find an HSQLDB table or schema whose name contains a backslash (and no `_`/`%`). `UNKNOWN` and `_ROWID_` are treated as reserved identifiers, like `USER`/`ROWNUM`: a column or table of that name is rejected with `IllegalArgumentException` where the library would emit it unquoted (table copies, code generation; H2 read it as `NULL` or as its row id), and `tableExists`/`getColumnNames` check it through metadata only. DAO ID extractors and accessors (`setIdExtractorForDao`) and the property paths of dotted column labels are cached without strong static references, so a redeployed application's class loader is no longer retained (unmatched labels are no longer cached); an accessor built while the extractor is replaced is not cached.
* `JdbcUtil.tableExists`/`getColumnNames` (and the existence checks of `createTableIfNotExists`/`dropTableIfExists`) no longer try upper- and lower-case variants of an undelimited name on a database that supports mixed-case identifiers (MySQL with `lower_case_table_names=0`, H2 with `DATABASE_TO_UPPER=FALSE`): `Users` no longer reports, or returns the columns of, a table `users`. On H2 a catalog spelled in another case, and a quoted name under case-insensitive identifiers, resolve as H2 resolves them; an empty current catalog no longer restricts the lookup to tables without a catalog, a `getSchema()` throwing `UnsupportedOperationException` counts as an unknown schema, and fewer metadata queries are made.
* `JdbcUtil.tableExists`/`createTableIfNotExists`/`dropTableIfExists` read a failure as "table not found" by its message only when the message names a missing table, view, relation, object or schema (`no such table`, `table ... does not exist`, `object not found`, ...): a message about a missing column, index, database or connection, any message containing "permission denied", and a `SQLNonTransientConnectionException`, `SQLTransientConnectionException`, `SQLInvalidAuthorizationSpecException`, `SQLTimeoutException` or `SQLRecoverableException` are thrown as `UncheckedSQLException`. 4.10.0 answered `false` for any message containing "not exist" or "not found", so a failed probe of an existing table could make `createTableIfNotExists` run its `CREATE`. In particular, SQL Server's `DROP` error 3701 ("... because it does not exist or you do not have permission") is thrown by `dropTableIfExists` instead of being taken for a concurrent drop (`false`). Derby's SQLStates `42X05`/`42Y55` (missing table) and `42Y07` and PostgreSQL's `3F000` (missing schema) are recognized by SQLState.
* A logger or appender failing while the library logs no longer changes the outcome: success and debug logs (table creation and drop, `beginTransaction`, the `[SQL]`/`[SQL-PERF]` logs including their level checks, data transfers, code generation, pool creation, DAO calls) ignore an exception or `LinkageError` of the logger, and a registered SQL log handler still runs; a cleanup or failure diagnostic (`closeQuietly(...)`, `getDBProductInfo(Connection)`, `createConnection`, parameter clearing, `skip`'s fallback, a failed `CREATE`/`DROP`) no longer skips closing the remaining resources or replaces the failure being reported: an `Error` of the appender is attached to that failure, or thrown once the cleanup is done. In 4.10.0 such a failure could fail a successful `CREATE TABLE`, or fail `beginTransaction` after the connection was acquired, leaving it unreleased.
* Transactions: a logger or appender failing while a `SqlTransaction` logs its start, scope changes, commit, rollback, actions or connection cleanup no longer stops that work: an exception of the logger is ignored, and an `Error` is thrown once the commit or rollback, the commit/rollback actions and the connection reset and release have run (an `OutOfMemoryError` or `StackOverflowError` with the transaction's own failure suppressed; another `Error` is attached to that failure). In 4.10.0 a failure while logging "Committing transaction" left the transaction unregistered with its connection never released. `DBLock` likewise releases its locks before such an `Error` propagates. The INFO messages "Committing transaction", "Rolling back transaction" and "Finishing transaction scope" and three DEBUG messages are no longer written.
* `SqlTransaction.commit()`/`rollback()`/`rollbackIfNotCommitted()`/`close()` and `callOutsideTransaction`/`runOutsideTransaction` (of `SqlTransaction` and `JdbcUtil`) propagate a `VirtualMachineError` thrown by the automatic rollback after a failed commit, a commit or rollback action, the exit of a leaked scope or the connection cleanup, with the original failure suppressed on it (it was suppressed under that failure). A failure resuming Spring participation after `callOutsideTransaction` no longer skips the check for a transaction left open or the re-registration of the suspended transaction.
* `SqlTransaction`: a callback (driver, logger, rollback action) that begins, commits or ends a scope of the same transaction while it is opening or closing a scope gets `IllegalStateException` ("cannot change scopes during another scope change") instead of corrupting the scope stack, such as by committing the outer transaction during a nested rollback. When a nested `beginTransaction(ds, isolationLevel)` cannot set the isolation level, or a nested commit cannot restore the enclosing one, and reinstating the previous level fails as well, the transaction is marked rollback-only and its generated IDs are put back (it stayed active with an unknown isolation level). A nested scope's `commit()` participating in a Spring transaction throws `IllegalStateException` once that Spring transaction has completed or entered its completion callbacks, as the outermost commit did (it reported success). Transactions are registered per thread, so one never completed on an ended thread is no longer retained with its connection; once a Spring transaction completes, scopes left open in it are dropped from the thread, so they no longer hide a resumed outer participating transaction, nor are they joined (and failed) by queries in `afterCommit`/`afterCompletion` callbacks.
* Generated-ID rollback restoration copies mutable ID values (arrays, `Date`/`Timestamp`, `Calendar`, `StringBuilder`/`StringBuffer`, atomic numbers) when it captures them: an ID part the application changed in place after the insert is left alone, and otherwise the value held before the insert is restored (the mutated object was restored). With `SpringTransactionTracker` registered, IDs generated inside a `PROPAGATION_NESTED` scope are put back after Spring has rolled back the savepoint, not before and not when that rollback fails, also when the transaction manager disables synchronization; a completed nested scope no longer limits a later rollback's restoration, even while its savepoint object is referenced.
* Spring: a data source that is an `InfrastructureProxy` wrapping a `TransactionAwareDataSourceProxy` is resolved to the proxy's target, so work through it joins the Spring transaction bound there, and work meant to run outside it (`callOutsideTransaction`, `runIgnoringSpringTransaction`, DAO `REQUIRES_NEW`) no longer receives the transaction's connection; a cycle of such proxies throws `IllegalStateException` (it looped). A local `SqlTransaction` begun on a connection that Spring only synchronizes (`SUPPORTS`, or a transaction on another data source) shields it: work that callbacks start during its setup and completion, and statements through another data-source wrapper of the same Spring holder, use a connection of their own, and `callOutsideTransaction`/`runOutsideTransaction` also bypass the Spring transaction for other data-source keys bound to the same holder. With `SpringTransactionTracker`, rollback actions and post-commit cache invalidations follow the transaction that owns the data source's connection, also while another transaction manager's transaction runs inside it (they followed the innermost one); a post-commit action failing with an undeclared checked exception no longer skips the other `afterCommit` callbacks, and an `Error` of a JPA provider's `setRollbackOnly` propagates as itself (it was wrapped in `IllegalStateException`). `SpringApplicationContext`: destroying one of several bridge beans of one context no longer removes that context from handler lookups, and a bridge moved to another context releases the previous one.
* Where the library swallows, logs or suppresses a failure (cleanup, logging, commit and rollback actions, connection abort, `DBLock`), an `UncheckedInterruptedException`, or an `InterruptedException` wrapped in `InvocationTargetException`/`UndeclaredThrowableException`, re-sets the thread's interrupt flag, as a direct `InterruptedException` already did. `JdbcUtil.writeBlobToFile`/`writeClobToFile`, the metadata reads of `tableExists`/`getColumnNames` and code generation report the original failure when the driver's stream, cursor or connection rethrows it on close (it was replaced by `IllegalArgumentException` "Self-suppression not permitted").
* `DBLock` (`JdbcUtil.createDBLock`): the lock table is created with `DATETIME2` on SQL Server (whose `TIMESTAMP` is a row version, which failed the `CREATE`), `DATETIME` on SAP ASE and `DATETIME(3)` on MySQL/MariaDB, and with `host_name VARCHAR(255)`; a host name longer than 64 characters is stored as a 64-character prefix with a hash, so it fits tables created by earlier versions (every `INSERT` failed). `tryLock` throws `IllegalStateException` as soon as the lock is closed during its retries (waiting callers wake up), returns `null` without an attempt for an interrupted thread and stops retrying on a driver `InterruptedException`, no longer hands out a lease that expired or was reclaimed before it could be returned (the row is deleted and the attempt retried), deletes its committed row before an `Error` that follows the `INSERT` propagates (when it cannot hand out an inserted row because of an exception and deleting that row fails with an `Error`, the `Error` is thrown with the exception suppressed, and no further attempt is made), and serializes concurrent attempts of one instance on one target; a refresh no longer renews a lock released while it waited for a connection. `close()` releases every held row also when stopping the refresh task or logging throws an `Error`, which is rethrown afterwards (the rows stayed held until they expired). An unreferenced, unclosed `DBLock` can be garbage collected (its refresh stops and its rows expire), and its JVM shutdown hook is registered only while refresh threads exist.
* `DataTransferUtil`: the parameter setter of an import or copy receives a query that borrows the target statement, so its automatic close on an invalid argument (such as `setParametersFrom(1, (Object[]) null)`) no longer closes that statement, which may be the caller's own. `copy(..., selectSql, ...)` rejects SQL with parameter placeholders, `copy(selectStmt, insertStmt, ...)` one statement passed as both, `exportCsv(..., File)`/`exportCsvFrom(...).to(File)` a directory, and `exportCsv`/`exportCsvFrom` a blank `selectSql`, with `IllegalArgumentException` before connecting. A `null` `getMetaData()` fails `exportCsv(ResultSet, ...)`, the default copy setter and `newResultSetParameterSetter(columnGetter)` with `SQLException` (`NullPointerException`), and `newResultSetParameterSetter` reads the column count of every new result set (it kept the first one's). The source query of `exportCsv`/`copy`/`copyTable` no longer fails on a driver that does not support `setFetchDirection` or `setFetchSize`; the default fetch size never lowers a larger one set on the statement and is capped at its `maxRows`, and the new `copyTable(...)` builder methods `fetchSize(int)` and `batchInterval(Duration)` set them explicitly. A `copy` between connections whose Spring `ConnectionProxy` targets form a cycle throws `IllegalStateException` (it looped).
* Row mapping: stateful `BiRowMapper`/`BiRowConsumer` callbacks (`to(Class...)`, `to(...)` with a filter or converter, `toMap(...)`, `toDisposableObjArray(Class)`, `forDisposableObjArray(Class, ...)`, `BiRowMapper.builder()...to(...)`) recheck their column layout when called with another label list, or one of another size, for the same `ResultSet` object (a statement re-executed on a driver that reuses its result set, such as sqlite-jdbc, kept the first layout); `BiRowMapper.to(...)`/`builder()...to(...)` for an abacus `ImmutableList`/`ImmutableSet`/`ImmutableCollection`/`ImmutableMap` target (also sorted or navigable) return that type (an `ArrayList`/`HashMap` was returned, failing with `ClassCastException`); `ColumnGetter.forType(Type)` and `Columns.ColumnOne.get(Type)` cache by `Type` instance and hold the getter weakly (a custom `Type` equal to a built-in one got the built-in getter, and every `Type` stayed cached); prefix maps given to `RowExtractor.forType`, `ResultExtractor.toDataset` and `BiRowMapper.to` keep a `SortedMap`'s comparator; the `ResultExtractor`/`BiResultExtractor` factories (`toMap`, `toMultimap`, `groupTo`, `toList`) reject a `null` result set with `IllegalArgumentException` (`NullPointerException`), and `ResultExtractor.toList(Class)` reads the column labels only when there is a row. `BiParametersSetter.forArray/forList(fieldNameList, entityClass)` return a stateless, thread-safe setter that rejects a `null` or unknown property name when it is created (it failed on first use) and binds a stream or reader of an `Object` property as a stream.
* `JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql` reads the statement with the database's syntax: string literals use its escape rules (a backslash escapes only on MySQL/MariaDB, in Snowflake strings and in `E'...'` strings, also in a continuation of one on the next line, so `'C:\'` is accepted elsewhere; every backslash escaped in 4.10.0); `//` starts a line comment on H2 and Snowflake (a trailing `// note` commented out the appended `WHERE`, so the UPDATE could change every row); line comments end only at a line feed on MySQL/MariaDB, SQLite, CockroachDB and Snowflake, and on HSQLDB at the next carriage return when one follows, and keep their original line break; CockroachDB nests block comments; Oracle `q'[...]'` literals, `#{name, jdbcType=...}` placeholders, SQLite parameters, and DuckDB/Snowflake arrays and brace literals (`{'x': 1, 'y': 2}`, DuckDB `MAP {...}`) stay one value (they were split, rejecting the statement with a column/value count mismatch); dollar quotes apply only on PostgreSQL, CockroachDB, DuckDB and unknown databases (only `$$` on H2 and Snowflake; `$tag$` was a quote everywhere). A value made only of a comment, and a SQLite table or column name with a non-ASCII space, are rejected with `IllegalArgumentException`, and a `null`, blank or non-`INSERT INTO` statement is rejected before a connection is used. New overloads `convertInsertSqlToUpdateSql(Connection, String[, String])`.
* SQL and entity code generation: the key-based `generateUpdateSql`/`generateNamedUpdateSql` put a line break before the closing parenthesis when `whereClause` ends in a line comment (the generated SQL did not parse), and match the key column exactly first (a key named like one of two columns differing only in case was rejected as ambiguous); the generators throw `UncheckedSQLException` when the driver returns no result set or no metadata (`NullPointerException`/`IllegalArgumentException`); `generateEntityClassByQuery` rejects a blank query before connecting; entity generation falls back to other metadata when the driver does not support `getColumnLabel`, `getColumnClassName`, `getColumnTypeName`/`getColumnType` or `Connection.getCatalog` (the call failed). Automatic `@Id` detection matches the primary key against the physical column and the originating table, schema and catalog the driver reports, so an aliased key column (`id AS user_id`) gets `@Id`, while a constant or another table's column named like the key no longer does.
* Entity code generation, continued: new `IllegalArgumentException`s for an additional-body field with the name of a generated field, a body member type `x` with `generatePropNameTable`, and a custom table/column/id annotation in the unnamed package when generating into a package, or whose outermost type has the generated class's name (the entity did not compile); `packageName` is checked, emitted and used for the source directory as javac reads it (a part that is a keyword once identifier-ignorable characters are removed is rejected); `@AllArgsConstructor` is left out whenever no field contributes a constructor argument, also when the body declares methods, nested types, or annotated, package-private or multi-line constants, or when all generated fields start with `$`; `copy()` and the automatic `java.util` imports cover package-private, annotated and multi-line top-level body fields (only single-line `private`/`protected`/`public` ones were recognized), and no `java.util` import is added for a name the class or its body declares; blank `classNamesToImport` entries are ignored (`import  ;` was emitted), duplicates are imported once, and pruning unused built-in imports no longer deletes a matching `import` line inside a text block or comment of the body. A `classNamesToImport` entry ending in a line comment (`java.util.List // legacy`) gets its semicolon on the next line, and one ending in an unclosed block comment (`java.util.List /* legacy`) has the comment closed before the semicolon; the comment swallowed the `;` (a block comment also the rest of the generated file), so the entity did not compile. Entries are compared as javac reads them, ignoring comments (`java.util./* legacy */Date` and `java.util.Date` are imported once, with the first spelling). A `static` import of an accessible member type with the generated class's name (`static java.util.Map.Entry` for a class `Entry`) is rejected with `IllegalArgumentException` (the entity did not compile); a static method or field of that name (`static java.util.Map.entry` for a class `entry`) is accepted. Field and column selectors (`idFields`, `excludedFields`, ...) given as a collection with a comparator of its own (a case-insensitive `TreeSet`) name a field or column by `String.equals`, as other collections do (an `excludedFields` `TreeSet` holding `fullName`, the field of `full_name`, also excluded a column `FULLNAME`). In the additional class body, a comparison in an initializer such as `first = Integer.MIN_VALUE < 2, second = true` is no longer read as type arguments (the declarators after it were lost from `copy()`, as for `1. < 2.`), and a method reference on a parameterized enclosing type (`size = Outer<String, Long>.Inner::size, other`) is no longer split at the comma of its type arguments. The entity and SQL generators capture their configuration (selectors, imports, class body, exclusions, key columns) before they call JDBC or a converter, so a converter or driver callback that changes it affects only later calls.
* JDBC handles of undelivered results: the built-in readers free the `java.sql.Array` and `SQLXML` handles they have read, and a `Blob`/`Clob` a single-value read returns directly, when a read, a duplicate check, the cursor or a close fails before the result is returned; 4.10.0 left them unfreed. This covers `queryForSingleValue`/`queryForSingleNonNull`/`queryForUniqueValue`/`queryForUniqueNonNull(Class)`, `findFirst`/`findOnlyOne` with the built-in mappers, `query()`, `list`, `stream` and the multi-result reads (`queryAllResultSets`, `listAllResultSets`, `query2ResultSets`/`query3ResultSets`, `streamAllResultSets`) with the built-in extractors and mappers (`ResultExtractor`/`BiResultExtractor.TO_DATASET` and `toList(Class)`, `RowExtractor.forType`, `BiRowMapper.TO_ARRAY`/`TO_LIST`/`TO_MAP`/`TO_LINKED_HASH_MAP`, `BiRowMapper.to(Class...)`, `toMap(Function)` and the `BiRowMapper.builder()` mappers with default getters), `ResultExtractor.toList(RowMapper)`/`toList(RowFilter, RowMapper)` with `ColumnOne.GET_OBJECT`, `GET_BLOB` or `GET_CLOB` (also through `listAllResultSets(RowMapper)` and the `CallableQuery` `list...AndGetOutParameters(RowMapper)` methods), `JdbcUtil.extractData`/`streamAllResultSets` (and `JdbcUtil.stream(ResultSet, ...)` for a handle a map row discards), the `CallableQuery` methods returning OUT parameters (also the results read before a failing OUT read; a handle shared by a result and an OUT value is freed once) and `@Query` DAO methods, which also free them when a cache inspection fails or a `Jdbc.Handler.afterInvoke` rejects the result (even one that replaced an argument or a cell). The handles are freed before the statement and connection are closed; only when that close itself fails are they freed after it. In map rows, a handle displaced by a repeated label is freed unless a returned row still holds it (the eager collectors decide once every row is read), as is a row a `Set` rejects; `BiRowMapper.toMap(Function, IntFunction)` in the built-in eager list and collection reads follows these rules for an initially empty supplied map (a handle shared with another row is not freed, and a failed later row releases the handles of completed rows) and never frees the values of a pre-populated map. Handles from user-written mappers, extractors and explicit `Type` handlers, the contents of a value the driver returns as one column, and a handle the driver returns that is the very input a generated DAO query bound stay with their owner. Such an echoed `Blob`/`Clob` locator read as `byte[]`/`String` is no longer freed.
* A `VirtualMachineError` (such as `OutOfMemoryError` or `StackOverflowError`) thrown while cleaning up after another failure propagates, with that failure suppressed on it; it was suppressed on that failure. This applies wherever this section describes a cleanup failure as attached to, or suppressed on, another failure, and covers closing a query (its statement, the restore of its statement settings, its close handlers, the remaining ones of which still run), reading or closing a statement's remaining results, the cursor of a query stream or multi-result iterator, `JdbcUtil.close(...)`/`closeQuietly(...)` (which still close every resource), releasing a connection, closing the statement after its parameters failed to bind or a batch row failed to be added (`JdbcUtil.executeQuery`/`executeUpdate`/`execute`/`executeBatchUpdate`/`executeLargeBatchUpdate`), the SQL log handler and the parameter or batch clearing after a failed execution, freeing a `Blob`/`Clob` after a failed read, the `DataTransferUtil` cleanup (closing the CSV reader, flushing the export writer, clearing the batch, releasing connections), `DBLock`'s statement, connection and row cleanup, `SqlTransaction` rollback actions, generated-ID restoration and isolation-level and connection reset, releasing the Spring binding after a failed `beginTransaction`, and the logger of the `LinkageError` path that marks a Spring transaction rollback-only. Of several, the first `VirtualMachineError` propagates. Ordinary cleanup failures stay suppressed on the original failure.
* Spring: an `Error` thrown by a rollback action of a Spring-managed transaction (such as putting back the IDs a DAO insert generated) when the transaction completes rolled back or with an unknown outcome, at a rollback to a savepoint, or at the rollback of a `PROPAGATION_NESTED` scope is no longer only logged: once the remaining actions have run, it is thrown from the synchronization's `afterCompletion` (which Spring logs; also for an action run at a savepoint rollback, so that it cannot prevent the database savepoint rollback), or, with synchronization disabled (`SYNCHRONIZATION_NEVER`), from the nested scope's `afterRollback` notification after the savepoint rollback. When several actions throw an `Error` (on these paths, and among the commit actions and the rollback actions run when a participating scope marks the transaction rollback-only), a `VirtualMachineError` is thrown with the others suppressed, otherwise the first `Error` (4.10.0 reported the first `Error` on the latter two paths and only logged every one on the others). `JdbcUtil.getConnection(DataSource)` releases the Spring connection request it made when watching the transaction's completion fails with an `Error` (such as an application synchronization's `getOrder()` failing while Spring sorts the synchronizations); the connection holder stayed requested.
* DAO methods capture their collection arguments before calling back into the DAO or the application: a routing `dataSource()`, an overridden `targetEntityClass()`, the join executor lookup, a DAO cache or the dialect lookup that changes the caller's collection no longer changes what the method validates, reads, writes or counts. This covers the rows of the built-in batch writes and of batch `@Query` methods with their `@SqlFragmentList` arrays (generated IDs go to the captured rows in their order, also when the caller's list is reordered meanwhile, such as on commit), the ids and selected properties of `batchGet`/`count(ids)`, the entities and match property names of `upsert`/`batchUpsert`, the update map of `update(Map, ...)`, the selected property names of the reads, and the owners, property names, join classes and columns of the join reads, loads and deletes (a property selection found empty when it is copied loads nothing, and a delete then returns 0 without beginning a transaction). `CrudReadOps`/`UncheckedCrudReadOps` `refresh(entity, propNamesToRefresh)` and the `batchRefresh` overloads taking property names copy `propNamesToRefresh` and the entities before calling `targetEntityClass()`: a callback changing the caller's collections no longer changes which properties and entities are refreshed and counted (also which names are validated for empty entities), nor causes `ConcurrentModificationException`. The copies are shallow: keep the entities, their keys and the values of an update map stable during the call. A custom `Jdbc.DaoCache` receives a shallow copy of the argument array, so replacing an entry no longer changes the arguments the query or a later callback uses.
* `JdbcUtil.executeBatchUpdate`/`executeLargeBatchUpdate` (and the batch statement preparation behind them) take the rows once, before validating them: a row list that changes during validation, preparation or execution no longer changes which rows are validated and bound, or (for named SQL) whether several rows run in one transaction; for SQL without placeholders only the number of rows is used (the rows are not read). In the `JdbcUtil` statement methods, a single `Object[]` or collection holding fewer values than the SQL's several placeholders is rejected with a message stating its element count ("SQL requires 3 parameter(s), but only 2 specified"); it was counted as one value.
* `DataTransferUtil`: the column types of a `Dataset` import (`importData(dataset, ..., columnTypeMap)`, `importFrom(dataset).columnTypes(...)`) are matched to the dataset's column names exactly and case-sensitively, whatever the map's own key comparison: a case-insensitive map no longer applies the type given for `id` to a separate `ID` column, a key equal to a column name applies also in an `IdentityHashMap` (its type was ignored), and a map holding two keys with the same name is rejected with `IllegalArgumentException` (both were ignored), before a statement is prepared. A column selected several times is read once per row, binding the value and type of its first position. The imports, copies and `exportCsv`/`exportCsvFrom` capture the column selection, column types, filter, setter and batch settings before reading the dataset's metadata, opening a file or obtaining a connection or statement, and reject a column selection whose size changes while it is copied with `IllegalArgumentException`; an export's columns no longer change, or fall back to all columns, when the selection is changed while the query runs.
* DAO result caches copy the OUT parameters of procedure methods (a `Jdbc.OutParamResult` returned alone, with result rows in a tuple, or in an `Optional`): each value keeps its type and mutable values (`byte[]`, `Timestamp`, `java.sql.Date`/`Time`) are copied, a result holding only immutable values is shared, and the rows returned with them keep their declared row types (4.10.0 copied these results like any other object). JSON-serialized caches copy `@MappedByKey`/`@MergedById` results as the DAO's entity class, with the type of its key property for the keys of a map, also when the method declares a supertype (`Map<Number, Base>`, `List<Base>`).
* Javadoc, continued: `exists()`/`notExists()` only check whether the query returns a row (`SELECT COUNT(*) ...` always exists); the handle ownership of query, `CallableQuery` and `@Query` results; a single-result `stream(...)` runs its query when traversal begins and must be closed also after its iterator is exhausted; `JdbcUtil.prepareQuery(DataSource, ...)` and the other data-source overloads borrow the connection of the thread's transaction and release a connection they obtained when the query closes; `Jdbc.DaoCache` callbacks get the captured arguments; the selections and settings that `DataTransferUtil`, the code generators and the DAOs capture, and which inputs must stay stable during a call.
* New API: `AbstractQuery.clearParameters()`/`clearBatch()` (`@Beta`; `CallableQuery.clearParameters()` also forgets the registered OUT parameters); `NamedQuery`/`CallableQuery` `setDate`/`setTime`/`setTimestamp(String, value, Calendar)`; `JdbcUtil.callInTransaction`/`runInTransaction` overloads taking an `IsolationLevel`; `JdbcUtil.clearSqlLogHandler()`; `JdbcUtil.clearIdExtractorForDao(Class)`. Widened generics (source compatible): the callbacks of `callInTransaction`/`runInTransaction`/`callOutsideTransaction`/`runOutsideTransaction`, the generated-key mappers of `updateAndReturnGeneratedKeys`/`batchUpdateAndReturnGeneratedKeys`, and `ResultExtractor.toDatasetAndThen`.
* `JdbcUtil.createConnection(url, user, password)` looks up the driver through abacus-jdbc's class loader first, then the thread context loader. This supports deployments with abacus-common in a parent loader. `createConnection(driverClassName, url, user, password)` tries the context loader first, so it can select a web application's own copy even when a shared copy exists. All overloads call `Driver.connect` directly when the selected driver class is invisible to abacus-jdbc's loader.
* SQL logging: the default SQL extractor falls back to `Statement.toString()` when the Oracle driver's classes cannot be linked from abacus-jdbc's class loader; a `NoClassDefFoundError` used to escape logging after the statement had already succeeded.
* `JdbcUtil.getColumnValue`, the row mappers and `ResultSetProxy`-backed reads read an `oracle.sql.TIMESTAMP` of an Oracle driver copy abacus-jdbc cannot cast to `oracle.sql.Datum` through `getTimestamp` instead of failing with `ClassCastException`.
* `JdbcUtil.prepareNamedQuery(DataSource, String, int[] | String[] | stmtCreator)` reports a `null` or empty SQL before an invalid key-column array or statement creator, as the `Connection` and `ParsedSql` overloads do.
* Closing a never-traversed `JdbcUtil.streamAllResultSets(...)` stream after its statement was closed no longer logs a spurious "Failed to close unconsumed ResultSet" warning.
* DAO `update(Map, Condition)`, `update(Map, id)` and `update(propName, value, ...)` reject a key naming a `@Transient` or `@JoinedBy` property with `IllegalArgumentException` before any statement runs, as `update(entity, propNamesToUpdate)` does; the UPDATE used to fail in the database (aborting an enclosing PostgreSQL transaction) or write an identically named unmapped column. The Javadoc of these overloads and of the `propNamesToInsert`/`propNamesToSave`/`propNamesToUpdate` overloads now states the rule.
* The JSON DAO cache copies a collection or map held by a root `Optional` or `Nullable` using the same rules as a direct result. For example, a `LinkedHashMap` retains insertion order and a `LinkedHashSet` declared as `Collection` stays a set. `PriorityQueue` and `PriorityBlockingQueue` retain their comparator. For custom sorted sets, sorted maps and priority queues, the copy can use a standard tree or priority queue with the original comparator when the declared type allows it.
* Query methods taking a `RowMapper` (`list`, `findFirst`, `findOnlyOne`, `stream`, `listThenApply/Accept`), list extractors and `CallableQuery` OUT-parameter reads release undelivered JDBC handles from `ColumnOne.GET_BLOB`, `GET_CLOB`, `GET_OBJECT` and `ColumnOne.get(Class)` on failure. The caller frees delivered arrays, LOBs and SQLXML and closes delivered result sets. With `ColumnOne.get(Type)`, the explicit handler retains responsibility until delivery, as in `queryForSingleValue(Type)` and `queryForUniqueValue(Type)`. DAO `list`/`stream(singleSelectPropName, cond)` (also on unchecked DAOs) likewise release the undelivered `Blob`, `Clob`, `java.sql.Array` or `SQLXML` handles of a property without its own type handler when a later row, the cursor or the close fails before delivery (4.10.0 left them unfreed); a property with a `@Type` handler keeps its handles with that handler.
* Array, collection and map mappers built from `ColumnGetter`s release JDBC handles in incomplete rows. In eager list reads they also release completed rows on extraction failure. Handles displaced by repeated labels, declined by a collection or rejected by a built-in map filter are released only if no returned row retains them. Standalone calls check the current row. Pre-populated containers and their values remain with the supplier. These rules also cover `BiRowMapper.toMap(BiPredicate, IntFunction)` and `toMap(RowExtractor, ...)` with `RowExtractor.forType`. Nested map extractions keep their own cleanup scope.
* `Jdbc.ResultExtractor.toMergedList(...)` frees the JDBC array, SQLXML and LOB handles it read when merging fails (for example, when the id column is missing), and after a successful merge frees those no merged entity holds (rows repeating an entity id with distinct handles). The same rules apply to handles wrapped in JDK or Abacus `Optional`, `Nullable` or `Holder`. Cleanup skips unrelated computed getters.
* `streamAllResultSets(BiResultExtractor.TO_DATASET)` reads each result set's column metadata once instead of twice; closing the stream from a metadata call still stops it with `NoSuchElementException`.
* `CallableQuery.queryAndGetOutParameters(...)` reports a failure to close the consumed first result set, as `listAndGetOutParameters` and `query(ResultExtractor)` do; it was logged and the extracted value returned as if the call had succeeded. A result owned by the query (`TO_DATASET`, `ResultExtractor.toList(ColumnOne.GET_BLOB)`, ...) is released before the query closes.
* Map-backed `DaoCache` (`DaoCache.createByMap(...)`) uses identity equality: two caches with equal contents are no longer equal, `hashCode()` no longer walks the cache, and `toString()` (also of `DaoCreationOptions`) no longer prints every cached result.
* With `generateBuilder`, `JdbcCodeGenerationUtil.generateEntityClass*` rejects a field named `java` when Lombok's builder would print an array using `java.util.Arrays`, even if the entity overrides `equals`, `hashCode` and `toString`. This includes annotated builder fields and initialized final arrays with `@Builder.Default`. The check recognizes a builder's own `toString` callable without arguments, including a varargs method, on annotated builders and builders extending a class or implementing interfaces.
* `JdbcCodeGenerationUtil.generateEntityClass*`: when `EntityCodeConfig.srcDir` resolves the target `.java` path to an existing directory, generation throws `UncheckedIOException`, as documented for write failures, instead of `IllegalArgumentException`; failures creating the package directories are logged like other write failures.
* `JdbcCodeGenerationUtil` generators taking a `DataSource` reject a data source that returns a `null` connection with `IllegalArgumentException` instead of `NullPointerException`.
* `JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql` accepts comments between the column list, `VALUES` and the value list, and after the value list or its semicolon (dropped); MySQL/MariaDB executable comments there are still rejected.
* `DataTransferUtil` CSV export to a `File`: a `VirtualMachineError` thrown while closing the file writer takes precedence over the export failure (it was suppressed on it), as documented for the class.
* `DataTransferUtil` builders: `batchInterval(Duration)` with a positive delay shorter than one millisecond pauses 1 ms between batches instead of not pausing at all.
* A DAO whose `dataSource()` returns `null` (custom or delegating implementation): a single-row `upsert` and single-property join deletes run without a transaction instead of failing with `IllegalArgumentException: 'ds' cannot be null`; `batchUpsert` of more than one entity and join deletes over more than one property (`deleteJoinEntities`/`deleteAllJoinEntities`, including the `Executor`/parallel overloads), which are documented to run in one transaction, fail with `IllegalStateException` before any statement runs.
* Batch join loads and deletes over a single-column join key no longer rebuild their SQL for every chunk.
* Transactions no longer pass `Connection.TRANSACTION_NONE` to `setTransactionIsolation` when restoring a connection that reported it (and still does): such drivers no longer log a reset failure per transaction, fail a nested scope's commit, or make a transaction rollback-only after rejecting a nested isolation level.
* A rollback that puts back a mutable generated-ID value (`byte[]`, arrays, `AtomicLong`, `Date`, ...) gives the entity its own copy, so editing the restored ID in place no longer changes the ID that a later rollback of the enclosing transaction restores.
* `DBLock`: the shared lock-refresh pool no longer keeps 8 threads alive for a single open lock; it runs one thread per concurrently open lock (at most 8) and shrinks again after a burst of locks closes. A lock whose refresh is cancelled while blocked in a JDBC call keeps its worker until the call returns, so other locks' refreshes are not starved (which could let an active lock expire). A failed worker start removes the rejected refresh and releases its reservation. Cancelling queued refreshes uses the scheduler's indexed removal.
* Spring: the warning about a transaction left without a confirmed settlement also names the commit or rollback failure Spring reported (Spring reports the unknown outcome first, so it said only "unknown outcome").
* HSQLDB: a string literal needing backslash escaping that is followed by a `UESCAPE` clause is left for the database to reject; the DAO's literal rewrite turned it into a valid `U&` literal whose value depended on that escape character.
* `JdbcUtil.run/callWithSqlLogDisabled` and `run/callIgnoringSpringTransaction` accept callbacks throwing any `Throwable` (`E extends Throwable`), like the transaction wrappers (binary compatible).
* Removed the unused `@Internal` `DaoUtil.isTextKeyType(Class)`.
* Javadoc: `executeThenApply`/`executeThenAccept` (`AbstractQuery`, `CallableQuery`) state that, unlike `execute()`, automatic closing does not read results the callback left unread (with MySQL Connector/J streaming, read every result before returning); the parallel `loadJoinEntities`/`loadAllJoinEntities`/`loadJoinEntitiesIfAbsent`/`loadAllJoinEntitiesIfAbsent` overloads document that a join task failing with an `InterruptedException` is reported as `UncheckedInterruptedException`; the `ReadOps.paginate` `pageSize` wording on streaming fetch sizes.
* SQL-based CSV exports (`DataTransferUtil.exportCsv(DataSource|Connection, sql, ...)`, `exportCsvFrom(...)`) preserve optimizer hints (`/*+ ... */`), MySQL executable comments (`/*! ... */`) and quoted text. Trailing statement terminators are removed even before comments containing dollar signs, using the connected database's quote, comment, whitespace and array rules, so H2 array subscripts, standard SQL literals ending in a backslash, Unicode-space identifiers and HSQLDB nonbreaking spaces cannot change the query. Metadata failures and blank product names follow the documented exceptions; the H2 product-name alias is recognized.
* JSON `@CacheResult`: a method declaring `Queue`, `Deque`, `BlockingQueue` or `ConcurrentNavigableMap` that returns a container the JSON parser cannot construct (`Collections.asLifoQueue(...)`, `ArrayBlockingQueue`, `ArrayDeque.reversed()`, `ConcurrentSkipListMap.descendingMap()`) no longer fails every call; the cached copy is a `LinkedList`, `LinkedBlockingDeque` or `ConcurrentSkipListMap`.
* `DBLock.tryLock`: a very long `liveTime` (for example `Long.MAX_VALUE`) no longer writes an expiry beyond year 9999 that most databases reject, which made the lock impossible to acquire; the stored expiry is capped at 9999-12-31. A retry wait that uses up the timeout is now followed by one last attempt instead of returning `null` without retrying.
* Spring: a `PROPAGATION_NESTED` scope whose commit fails before its savepoint is released (Spring then reports a rollback that did not roll back to the savepoint) no longer resets the generated IDs of its inserts; they follow the enclosing transaction's outcome.
* A custom `@Query` INSERT of the DAO entity into its own table returning `u.Optional<ID>` returns the entity's id when the driver returns no generated key (for example an explicitly set id), as an `ID` or `List<ID>` return does; it was empty. It stays empty when the statement inserted no row (for example an `INSERT ... SELECT` matching nothing).
* On a DAO whose `dataSource()` returns `null`, multi-row `batchInsert`/`batchSave`/`batchUpdate`/`batchDelete`/`batchDeleteByIds`, `deleteJoinEntities` of several entities and custom batch `@Query` methods with more than one row throw `IllegalStateException` before any statement runs, as `batchUpsert` does; they threw an unrelated `IllegalArgumentException`. A `@Transactional` method whose propagation is not `SUPPORTS` also throws `IllegalStateException` before its body runs when `dataSource()` returns `null`.
* Named `@Query` procedures with `injectCurrentTimeParameters = true` reject positional inputs that would overwrite a `:now`, `:sysTime` or `:sysDate` marker. The DAO checks fixed layouts at creation and checks expanded SQL and actual argument or batch row widths before preparing the statement. Mutable collection/array inputs and batch rows are snapshotted once for validation and binding, so a callback cannot grow a row into a time position after the check; binding uses a private copy, leaving the handler-visible argument unchanged. Registered OUT parameters may follow a time marker.
* `CrudReadOps.batchGet(ids, selectPropNames, batchSize)` and its unchecked variant give `list` a mutable copy of the selection per batch. Only `list(Collection, Condition)` reports the selection forwarded by its handlers. Cross-batch matching captures mapped IDs before application edits, including collection and map contents. The mapper converts stream and reader inputs once and honors raw JSON field annotations. Omitted or unverified IDs no longer cause lost rows. Cyclic ID containers are treated as unverifiable. Delegates targeting or returning the same entity class bypass both caches during capture, including rows returned through supertypes, optionals, map keys or values, either tuple element and nested procedure results. Built-in reads can reuse cached projections that exclude handle columns. The completed batch result remains cacheable.
* Multi-batch reads preserve JDBC locators moved to other direct properties or wrapped by the mapper in optionals, nullable values, holders, single-element collections or arrays. They close discarded LOB streams and cursors returned through `AutoCloseable` or `java.sql.Wrapper`. Bean mappers release owned temporary locators when materializing numbers, collections, binary data or text, including on conversion failure. Borrowed locators remain with the supplying getter.
* Stored-procedure batches with `collectionAsSingleParameter = true` preserve the runtime type of each element so registered JDBC types for collections receive the original values. Otherwise, a procedure batch can mix scalar, collection and reference-array rows. Each row supplies the same positions regardless of the batch size.
* `JdbcUtil.getInsertPropNames/getSelectPropNames/getUpdatePropNames`: a `SortedSet` of excluded names (for example case-insensitive) is matched by its comparator also for entities with `@JoinedBy` properties; the `@JoinedBy` names themselves are matched by exact spelling, so a `status` relationship never excludes a persistent `STATUS` property.
* Single-value reads (`queryForSingleValue/UniqueValue/...NonNull(Class)`, `findFirst`/`findOnlyOne` with `ColumnOne` mappers) free an undeliverable JDBC handle before closing the statement and releasing a DataSource connection when closing the result set fails, not afterwards.
* Getter-based row mappers release undelivered JDBC handles from predefined getters, `ColumnGetter.forType(Class)` and getters marked with `ColumnGetter.owned(...)`. Handles lent by other custom getters remain with their owner even when a later column, cursor advance, duplicate check or close fails. The row mapper adapters preserve these rules, including mixed scalar adapters; the `BiRowMapper` builder follows the ownership of the getter selected for the actual scalar label (also after a resolved `GET_OBJECT`), protects borrowed scalar containers without traversing them, and uses the non-mixed path for all-owned array, list and map configurations.
* `CallableQuery` results that mix owned values and borrowed handles register the borrowed identities before OUT-parameter cleanup, including `MixedRows` nested in multiple-result and tuple results, so a later failure does not free a JDBC array still lent to a row.
* `BiRowMapper.toMap(Function, IntFunction)` and `RowMapper.builder().toMap(IntFunction)` with a pre-populated map free a JDBC handle the map rejects (its `put` throws); the map's own values are still never freed.
* `paginate(selectPropNames, cond, ...)` rejects a `null` or blank selected name before checking the condition (which may open a connection), and validates and projects the same selection snapshot.
* JSON-cached `Queue` results preserve `Collections.asLifoQueue` LIFO order after later additions and the runtime type check of a typed `Collections.checkedQueue`; an entity INSERT returning `Optional<ID>` stays empty when the driver reports zero updated rows even if it supplied a generated-key row.
* `update(entity, propNamesToUpdate)` (and batch variants) rejects a raw assignment to a delimited column (`"\"Code\" = 1"`) that repeats another target with the identical delimited name, also when the delimited name contains `=` (double-quote, backtick and bracket quoting).
* `JdbcCodeGenerationUtil`: a table named `data` (or a class name `Data`, `Builder`, `Accessors`, `NoArgsConstructor`, `AllArgsConstructor`) generates an entity with the Lombok annotation fully qualified (`@lombok.Data`) instead of being rejected; requesting that import, or using the bare annotation in `additionalClassBodySource`, still collides, also when the generator does not emit that annotation itself (for example `@Builder` with `generateBuilder(false)`). A qualified member annotation declared by the generated class, such as `@Builder.Marker`, remains valid. A custom `tableAnnotationClass` whose `@Target` is `TYPE_USE` (without `TYPE`) is accepted. The `java`-field rejection message names `java.util.Arrays.toString(...)` when the body declares `equals`/`hashCode`.
* Javadoc: about 350 corrections across all classes (accurate `@throws`, null handling, LOB-handle ownership, `Timestamp` overflow, `upsert` overwriting with primitive defaults, `executeThen*`/OUT-parameter examples that closed or skipped intermediate result sets, broken `JoinInfo` examples).
* `setParameters`, `settParameters` and `setParametersFrom` of a query prepared in a `JdbcUtil` transaction reject a call from another thread with `IllegalStateException` before they check an argument, bind a value or run a parameter setter, and leave the query open. Such a call was accepted, or rejected only when it reached a repeated stream or reader, so the owner thread could execute its query with the other thread's values; through a parameter setter or `NamedQuery.setParameters(...)` it also closed the query. Setters of a single value (`setInt`, `setObject`, ...) still do not check the thread. After a completed transaction with `closeAfterExecution(false)`, a call rejected because a repeated stream or reader needs buffering leaves the query open as well, even when a setter wraps the rejection in a checked exception. The cycle check reads each cause only once on an acyclic chain.
* Kryo-serialized DAO result caches: a method returning an `EnumMap`, a `keySet()`/`values()`/`entrySet()` view of a common JDK map (`HashMap`, `LinkedHashMap`, `TreeMap` and its sub-map and descending views, `ConcurrentHashMap`, `ConcurrentSkipListMap`, `EnumMap`, `Map.of`), a `Map.entry(..)`, a `reversed()` view of a random-access list such as `ArrayList`, `List.of` or `CopyOnWriteArrayList` or a `Collections.synchronized*` wrapper no longer fails with a `KryoException` inside a cache scope or with `@CacheResult`.
* Kryo-serialized DAO result caches keep the comparator of a `ConcurrentSkipListSet` or `PriorityBlockingQueue`; the cached copy was in natural order, could drop elements, or failed for elements that are not `Comparable`. An `ImmutableEntry` can be cached.
* DAO `queryForSingleNonNull`/`queryForUniqueNonNull(..., RowMapper)` free a LOB or other JDBC handle read by a built-in mapper when a second row or a failed close prevents its delivery. The `DuplicateResultException` message of `queryForUniqueNonNull(..., RowMapper)` is now worded like that of the other unique-result methods.
* `batchGet` no longer returns a row twice when a `list` override delegates to a single-batch `batchGet` of an entity with a LOB, array or XML property. A `VirtualMachineError` thrown while `batchGet`/`refresh`/`batchRefresh` release JDBC handles after a failure is thrown instead of being attached to that failure.
* Spring: a savepoint-rollback callback that throws no longer delays, or without transaction synchronization loses, the restoration of generated IDs by a later participating rollback.
* `JdbcUtil.skip` (and offsets / `Stream.skip`) no longer logs a warning with a stack trace for a forward-only result whose driver cannot report the row position, such as a MySQL Connector/J streaming result.
* Entity code generation accepts an additional field whose initializer uses a `final` type pattern with several type arguments (`o instanceof final Map<?, ?> m`). A `fieldTypeConverter` can name a nested type declared or inherited by a member of the additional body. The generator checks the entire qualified name, including members after a parameterized type and names starting with the generated class name.
* `Jdbc.RowExtractor.forType(...)` frees the owned JDBC handles fetched for an incomplete row when an application calls `accept(...)` directly. This includes a handle rejected by the output array's runtime component type. Handles lent by custom readers remain with their owners.
* SQLite: a quoted alias ending in a backslash after a named parameter is kept as an alias.
* Performance: `DataTransferUtil.importCsv` with the default CSV parser reads fields without building a String per record (about half the parsing time, less garbage); `Jdbc.RowExtractor.forType(...)` no longer searches plain value columns for JDBC handles on every row; JSON cache copies of rows holding date/time values are about three times as fast.
* Removed the unused constants `n`, `parameterNames`, `propsToUpdate` and `selectPropName` of the `@Internal` class `cs`.
* Generated-key reads (`insert`, `batchInsert`, `updateAndReturnGeneratedKeys`, ...) and `JdbcUtil.executeQuery` free the JDBC handles read by the built-in mappers when a later read or a close fails before the result is returned. Handles read by a custom mapper stay with that mapper.
* Row streams: a direct `count()` (and advancing the row iterator) no longer fetches LOB, array or other JDBC handles for rows it only counts, when the rows are read by a built-in mapper. This includes mappers created by `RowMapper.builder()`/`BiRowMapper.builder()`, so their custom column getters may not run for those rows. Custom row mappers and filters still run.
* On multi-result streams, a direct `count()` drains built-in lists of beans or disposable rows without mapping the rows. Row filters still run. The stream frees each JDBC handle it owns in discarded results once. If a later result reuses a handle already delivered to the caller, the caller keeps it even when that result fails. Custom extractors remain responsible for their handles.
* `JdbcCodeGenerationUtil`: on a PostgreSQL-compatible or unidentified database, generating SQL or an entity class from a table name in an open transaction sets a savepoint first, so a missing table no longer aborts the caller's transaction (`generateEntityClassByQuery` runs the supplied query without one). Excluded and key column collections whose size differs from the number of names read are rejected with `IllegalArgumentException`.
* JSON DAO result caches keep the class of custom `java.util.Date`, `java.sql.Date` and `java.sql.Time` subclasses in collections, arrays, map values, optionals and map keys declared as dates; they were read back as the standard type. Bean properties and `Dataset` values still are, so a bean property declared as such a subclass fails the call. Empty lists, sets and maps from `Collections`, including sorted and navigable sets and maps, use the same default containers whether or not `java.base/java.util` is open.
* When a stored row has a null ID component, `batchUpsert` uses the original match values in the `WHERE` clause even if a callback changed the loaded row. It excludes match and ID columns from `SET` and skips the update if no writable columns remain.
* `loadJoinEntitiesIfAbsent` and `loadAllJoinEntitiesIfAbsent` use the runtime class of the owner (the first owner for a collection) when the DAO does not report its entity class. Matching composite join keys given as a typed array (such as `StringBuilder[]`) no longer throws `ArrayStoreException`.
* `ResultSetProxy.getObject(String)` and `getObject(int)` share what they learned about a column of mixed types, also across aliases, so switching from label to index no longer converts a later non-date value to a date. Table lookups report a driver that returns no database metadata as `SQLException` instead of `NullPointerException`.
* A DAO created without a configured SQL dialect rejects, with `IllegalArgumentException`, a raw literal (`Filters.expr(...)`) in which `#` is SQL text on the connected database (PostgreSQL `flags # 1`, Oracle `serial#`, a `# note` on H2) but its SQL builder would read a MySQL comment. The rest of the line was silently dropped: `delete(Filters.expr("score = id # 1 AND id = 5"))` ran `DELETE ... WHERE score = id`. Delimit a name that contains `#`, or create the DAO with a `SqlDialect` for a PostgreSQL operator. `#>`, `#>>`, `#-`, `##`, `?#`, `#{...}`, a `#temp` name in a table position (`FROM #temp`, but not `WHERE #temp.id = 1`), quoted text and raw subqueries are unchanged, and MySQL/MariaDB still remove a `#` comment.
* `count(Condition)` of a DAO without a configured SQL dialect no longer fails on its first call ("Unbalanced SQL expression ...") for a literal with an outer `ORDER BY`/`LIMIT`/`OFFSET`/`FETCH` and a non-comment `#` inside parentheses (PostgreSQL `#>>`, a SQL Server `#temp` table).
* DAO result caches no longer need `--add-opens java.base/java.util=ALL-UNNAMED` for `java.util.UUID`. Without that option a `CacheSerialization.KRYO` copy of a result holding a `UUID` failed every call, and a call with a `UUID` argument was never cached and logged a warning each time. An application's own Kryo registration of `UUID` is kept.
* `CacheSerialization.JSON`: a sorted set, sorted map or priority queue in natural order held by an `Optional`/`Nullable` of unresolved type keeps the class of its elements and keys. Beans failed with `ClassCastException`, and `Long` keys came back as `String`s in another order.
* `query(Condition)` whose `Dataset` holds JDBC handles bypasses the DAO result caches, as `@Query` methods returning a `Dataset` do: it failed inside `JdbcUtil.openDaoCacheScope()`, and with `@CacheResult` later callers received the first caller's handle.
* `Blob`, `Clob`, `Array` and `SQLXML` handles read by the built-in `query`, `queryForSingleValue`, `queryForUniqueValue`, `queryForSingleNonNull` and `queryForUniqueNonNull` DAO methods are freed when a handler or the commit fails before the result is returned, except a handle the caller bound to the condition (a driver may return the same one) and one lent by the custom type handler of a property. Such a borrowed handle in a `Dataset` of a `@Query` method is no longer freed either.
* `query(Collection, Condition)` naming a column that is mapped to no property of the entity class bypasses the DAO result caches when the column holds a JDBC handle: inside `JdbcUtil.openDaoCacheScope()` the read failed while the result was copied.
* `list`, `findFirst`, `findOnlyOne` and `query` DAO methods check the type of the callback before they prepare the query. When a handler's `beforeInvoke` had replaced it with an object of another type, the statement and its connection stayed open.
* Loading join entities no longer fails with a "column not found" error when the joined entity class itself declares a `Map`-valued `@JoinedBy` property. A DAO with a join helper is accepted when such a property is the only association of its entity (it was rejected with "has no sub-entity properties").
* `loadJoinEntities(entity, property, ...)` and `deleteJoinEntities(entity, property)` reject a `null` or default join key before the data source is chosen and the statement prepared, as the collection overloads do. `loadAllJoinEntities(entities, true)` and `loadAllJoinEntitiesIfAbsent(entities, true)` return for `null` or empty `entities` without requesting the DAO's executor. A load or delete of one join property reads the join key of each owner once, for the check, the statement and the assignment of the rows, also if the owner is listed more than once: with a key computed by its getter, a delete could remove the rows of another owner than the checked one. An operation on several join properties reads and checks the key again for each of them.
* A DAO interface may re-declare `toString()`, `hashCode()` and `equals(Object)`; DAO creation failed with `UnsupportedOperationException`. The `DuplicateResultException` of a `void` or `@MergedById` `@Query` method names the DAO interface as well as the method.
* `NamedQuery.addBatchParameters(Collection|Iterator, Class)` binds each element to every occurrence of the first named parameter. With a repeated name (`VALUES (:v, :v)`) only the first position was bound, so the batch failed or silently reused a value bound to the later positions before.
* `CallableQuery.executeAndGetOutParameters()` works on H2, which serves a registered OUT parameter from the call's result set (`{? = call ABS(?)}`): it is read before the results are discarded instead of failing with "No data is available". The order is unchanged for other databases.
* **Changed:** `Jdbc.OutParam.of(...)` uses `-1` instead of `0` for "no scale" and for the index of a name-based parameter, as `CallableQuery.registerOutParameter` records them, so a descriptor from `of(...)` equals the matching element of `OutParamResult.getOutParams()`.
* `JdbcUtil.queryByPage` and DAO `paginate` streams: a direct `count()` frees the `Array`/`SQLXML` handles of the pages it passes over, each once the next page has been read (the parameter setter can still bind them), and a handle bound by the parameter setter is no longer freed when the driver returns it in a page that is never delivered.
* Closing a query restores the statement's original fetch size also when the statement came with a row limit below it (H2 rejected the reset, so a pooled statement kept the query's fetch size). An `Error` thrown during that reset is no longer hidden by an `SQLException` of the other attempt. `AbstractQuery.onClose` rejected inside a parameter setter because the transaction has just completed leaves a reusable query open.
* Spring integration: a savepoint that an enclosing transaction creates while a transaction of another tracked manager runs inside it belongs to the enclosing one. Rolling back to it restored the generated IDs of the wrong transaction's inserts. This also holds if the enclosing transaction runs without transaction synchronization, after savepoints that Spring did not report, because no synchronization was active when they were created, and for one that a `beforeBegin` listener creates while a nested scope of the inner transaction begins.
* `JdbcUtil.asyncExecutor`: a task submitted at the moment an idle worker times out is no longer queued behind a long-running task while the pool can still grow, nor at the maximum pool size, where the place of the retiring worker stayed empty and the task waited for a busy one. This also holds if the pool is shut down in between. Idle workers left over from a burst retire after the keep-alive time even while tasks keep arriving, and ended workers are not held by an idle pool.
* `DBLock.tryLock` logs a target held by another owner at debug level without a stack trace; it was a warning on every timed-out call. Other failures, including violations of not-null, foreign-key and check constraints, are still warned. Databases that report every violation with SQLState 23000 (MySQL, MariaDB, SQL Server, Oracle) are told apart by the vendor code.
* `JdbcCodeGenerationUtil`: a field type nested in a lower-case member type of the additional class body is also accepted when the member type inherits it from a base named through an on-demand import or a qualified name such as `System.Logger`. Nested block comments are recognized on DuckDB, Db2, Derby and Vertica, also when DAO conditions and data transfers are scanned.
* `DataTransferUtil.importCsvFrom(File)...to(...)` validates the target before it touches the file, as the positional `importCsv(File, ...)` overloads do.

## 4.10.0
* `NonUpdateDao.batchSave(namedInsertSql, ...)` (and the unchecked/CRUD variants) reject non-`SELECT`/`INSERT` SQL also for an empty collection, as `batchInsert` already did. Previously an empty batch returned normally.
* `CallableQuery.listAndGetOutParameters` follows the MySQL Connector/J streaming protocol of `queryAndGetOutParameters`: a procedure returning several streamed result sets no longer fails, and the remaining results are read and released also after a mapping failure.
* A close handler (or the cleanup after a failed argument check) that throws an undeclared checked exception no longer skips older close handlers, such as the one releasing a data-source query's connection, and no longer replaces the primary failure.
* `@MappedByKey`/`@MergedById` accept a property backed only by a public field.
* Class-loader retention: the KRYO DAO-cache copy layouts are cached by class-loader relation instead of a plain `ClassValue`; the per-thread SQL-log settings hold no value while they are at their defaults; `DBLock`'s refresh and shutdown-hook threads no longer inherit the creating thread's context class loader, inheritable thread-locals or (before JDK 24) access control context (they are now named `DBLock-refresh-N`/`DBLock-shutdown-hook`); the built-in DAO update-method set no longer depends on a class-path scan, which came out empty (or failed `JdbcUtil` initialization) for a child-loaded abacus-jdbc.
* Fixes: a stateful row mapper no longer applies a stale layout to a `null` result set; a leading control character no longer hides an explicitly delimited identifier; selecting the javax annotations in entity code generation no longer rewrites requested `jakarta.persistence` imports that share the `Table`/`Column`/`Id` prefix.
* Performance: `CrudDao.batchUpsert` computes each match key once; DAO cache invalidation matches table names without allocating; the ID fallback of a named-SQL `insert` is read lazily.
* Javadoc: Spring `CannotGetJdbcConnectionException` paths in `ReadOps`/`CrudReadOps`, batch-get element rules, invalid bean-class exceptions, null array/collection element binding, the non-update DAO SQL gate, and several examples.
* Cleanup after an undeclared checked exception (thrown by a Kotlin or sneaky-throwing parameter setter, custom `Type`, getter, iterator, stream/reader, extractor or executor): statement preparation and batch updates in `JdbcUtil`, parameter binding, `configureStatement(...)`, multi-result and OUT-parameter reads and async submission in `AbstractQuery`, `NamedQuery` and `CallableQuery` close the query (releasing a data-source query's connection) and keep that exception primary. This also covers `setLong(int|String, BigInteger)`, `JdbcUtil.close(...)` (every resource is closed before such an exception is thrown, as the cause of an `IllegalStateException`), the statement close after a failed preparation, the commit, rollback, auto-commit restore and batch clearing of batch updates (a failed commit skipped the rollback and left the caller's connection in manual-commit mode), the close of a streamed Connector/J result after extraction, the drain of a statement kept open after a multi-result read, `extractData` with a failing `RowFilter`/`RowExtractor`, `NamedQuery`/`CallableQuery.setParameters(entity, names)` whose name collection fails to copy, and `addBatchParameters(Collection, ...)` whose custom collection fails in `isEmpty()`/`iterator()`. The query used to stay open, or a cleanup failure (a Connector/J streaming drain, a failing close handler or rollback) replaced it. `Future.cancel` of an async query no longer throws such an exception from a close handler.
* `JdbcUtil.closeQuietly(ResultSet, Statement, Connection)` (and the two-resource overloads) closes every resource before rethrowing an `Error` from an earlier close; the statement and connection used to leak. `JdbcUtil.getAllColumnValues(ResultSet, String)` rejects a `null` or empty label with `IllegalArgumentException`. `JdbcUtil.tableExists` (and the concurrent-drop path of `dropTableIfExists`) recognize SQLite's "no such table" error. `closeQuietly(ResultSet, boolean, boolean)` keeps an `Error` thrown while locating the statement or connection primary over one from closing them. A driver's sneaky-thrown `Throwable` that is neither an `Exception` nor an `Error` is logged by the `closeQuietly` overloads like other close failures; it skipped the remaining closes. An `Error` from closing an extracted ordinary result set no longer replaces the extractor's failure.
* `CallableQuery.setParameters(entity, names)` and `NamedQuery.setParameters(Object)` with a single placeholder close the query when the bean class has invalid property metadata.
* DAO result caches: a built-in `batchUpdate`/`batchDelete`/`batchDeleteByIds` that returns 0 still invalidates (a driver reporting `SUCCESS_NO_INFO` made it 0 although rows changed), unless it was called with a `null` or empty collection, which runs no SQL. JSON cache copies serve enum results, and root collections/maps of classes the JSON parser cannot construct (`List.of`, `Stream.toList()`, `Arrays.asList`, unmodifiable views, `Set.of`, `Map.of`), rebuilt as the default container of their kind when the return type accepts it, also when held by an `Optional`/`Nullable` of an unresolved value type; an `EnumSet` (also a declared one, and one held by an `Optional`/`Nullable`) is cloned. Every call of such a method used to fail.
* A custom `@Query` INSERT without `INTO` (MySQL/MariaDB, SQL Server: `INSERT users (...) VALUES ...`, also after `LOW_PRIORITY`/`IGNORE` or `TOP (n)`) is resolved to its destination table, so an insert of the DAO entity into its own table writes the generated key back to the entity again, as in 4.9.3; since 4.9.4 the destination was unidentified and the key was dropped as another table's. An INTO-less insert into another table now follows the other-table key rules of `INSERT INTO`. The `INTO` of SQL Server's `OUTPUT ... INTO` clause, or of a statement after `;`, does not decide the destination, and a MySQL table named `top` is not taken for SQL Server's `TOP (n)`, also before an `OUTPUT` clause. A SQL Server table variable (`INSERT @tv ...`) is read as `@tv`, not `@`.
* `AbstractQuery.listAllResultSets(Class)` and `CallableQuery.listAllResultSetsAndGetOutParameters(Class)` reject a bean class with invalid property metadata before the statement runs, as `list(Class)` does; it failed only once a result set was read (after a procedure's writes were committed), and never without one.
* Custom `@Query` methods may return a raw `Collection` with `op = list`/`listAll`, and a `SequencedSet` (served as a `LinkedHashSet`).
* Parallel (`Executor`/`inParallel`) join loads and deletes rethrow an `Error` thrown by a task as itself, with later task failures suppressed, as the sequential overloads do; it was wrapped in a `RuntimeException`. Later task failures are also kept when the first failed task threw an `InvocationTargetException` or `UndeclaredThrowableException` around an `Error` or a runtime exception; unwrapping it dropped them.
* `DBLock`: a failed `unlock` no longer keeps refreshing the released lock (the target stayed locked for other hosts until `close()`); the lease of an acquired lock starts once its connection is obtained.
* Entity code generation: block comments in the additional class body are ignored; a table name with surrounding whitespace is emitted stripped in `@Table`; a custom annotation class must be an annotation interface, and only its elements count as required members (a lambda constant no longer does). Comments no longer keep `@AllArgsConstructor` next to `@NoArgsConstructor` when every column is excluded (two no-argument constructors did not compile); code after the end of a multi-line block comment, or after the end of the statement of a multi-line text block, is recognized; `\r` line endings are honored; the field name/type converters receive the entity name without surrounding whitespace, as `@Table` does.
* Memory/performance: column labels a row mapper finds no property for are no longer retained in a static per-class cache; `Dataset` extraction adopts its column lists instead of copying every cell.
* Undeclared checked exceptions, continued: `AbstractQuery.close()` always runs its close handlers (releasing a data-source query's connection) when a statement-property reset, `CallableQuery`'s `clearParameters()` or an overriding `closeStatement()` throws one; a reset failure is logged and the remaining resets run. A row mapper/filter or driver execution of a `stream(...)`/`streamAllResultSets(...)` stream that throws one closes the query (when auto-closing) and stays primary over a failing close handler, also when the stream is consumed through its iterator. A `SqlTransaction` rollback action (such as a Kotlin ID setter putting back a generated ID) that throws one no longer skips the remaining actions and the connection cleanup; it is logged, or attached to the rollback's failure. `JdbcUtil`'s parameter and batch clearing, SQL log handler and SQL extractor also contain a sneaky `Throwable` that is neither an `Exception` nor an `Error`. An ID getter/setter failure while a DAO insert records or puts back generated IDs is attached to the insert's failure instead of replacing it.
* An `InterruptedException` thrown without being declared and then logged, suppressed or wrapped (by the SQL log handler or extractor, parameter/batch clearing, a JDBC close, a statement-property reset, a commit or rollback action, or `Connection.abort`) re-sets the thread's interrupt flag. Unchecked DAO statement preparation (`UncheckedDao.prepareQuery`/`prepareNamedQuery`/...) restores it again for an `InterruptedException` thrown on the calling thread (lost during 4.10.0 development); parallel join loads and deletes still leave it alone for one a task failed with.
* An `Error` from releasing the connection (outside Spring) no longer replaces the failure of a `JdbcUtil` `DataSource` operation: `executeQuery`, `executeUpdate`, `execute`, single-set `executeBatchUpdate`/`executeLargeBatchUpdate`, `tableExists`, `getDBProductInfo` and a failed `prepareQuery`/`prepareNamedQuery`/`prepareCallableQuery`; nor does a close `Error` of the OUT-parameter result set read by `getOutParameters`. It is attached as suppressed. Likewise, an `Error` from closing the statement no longer replaces the failure of `executeQuery`/`executeUpdate`/`execute(Connection, ...)`, the `getColumnNames` probe or `executeBatchUpdate`/`executeLargeBatchUpdate` (including commit, rollback and auto-commit restore). `getColumnNames` and `tableExists` roll back to their probe savepoint (PostgreSQL-compatible databases, in a transaction) also when the probe fails with a runtime exception, `Error` or undeclared checked exception. After a failed rollback, a `SqlTransaction` attempts the abort, the release and the detach from Spring each in turn, the first failure propagating with the later ones suppressed.
* `JdbcUtil.getColumnValue(ResultSet, String)` and `getColumnValue(ResultSet, String, Class)` reject a `null` or empty label with `IllegalArgumentException`, as `getAllColumnValues(ResultSet, String)` does.
* Argument validation before early returns: `batchInsert`/`batchSave` with property names reject a `null` or blank name with `IllegalArgumentException` also for empty entities (as `insert`/`save` with property names do); `loadJoinEntities`, `loadJoinEntitiesIfAbsent` and `deleteJoinEntities` taking several property names, and the single-name `loadJoinEntitiesIfAbsent(Collection, String[, Collection])`, check the names also when `entities` is `null` or empty.
* JSON-serialized DAO result caches: an enum constant with a body held by an `Optional`/`Nullable` of an unresolved type is served as it is (it failed for an enum the library's class loader cannot see), and an untyped container mixing constants of one enum with and without a body reads them back as constants instead of strings; an `EnumMap` is copied as an `EnumMap` with deep-copied values (every call failed), and a public JDK container class without a no-argument constructor (`ConcurrentHashMap.newKeySet()`) is rebuilt as the default container of its kind.
* Generated-key table detection for INTO-less custom `@Query` INSERTs: a later INSERT of a SQL Server batch without `;` no longer supplies the target (`INSERT users (a) EXEC p INSERT INTO audit ...`), and `INSERT top (a) (SELECT 1) UNION (SELECT 2)` targets `top`.
* Entity code generation: a declaration after a text block's statement on the text block's closing line is recognized also when that statement ends outside the brace depth the line begins at (`"""}; private List<String> tags;`, or an anonymous class/lambda body closed on the line), so it gets its `java.util` import and `copy()` assignment; `@AllArgsConstructor` is dropped next to `@NoArgsConstructor` (every column excluded) also for constants initialized by text blocks; outer control characters of the entity name are removed in `@Table` and the converters' name, as for the class name.
* Javadoc: the `SpringTransactionTracker` requirement of scope-opening DAO batch, upsert and join-delete methods; H2 committing on a nested isolation change; `DBLock` hosts sharing a time zone; JSON cache copies; `Optional` scalars of SQL `NULL`; value types of single-property `list`/`stream`/`foreach`; the `SpringTransactionTracker` must be registered before the Spring transaction begins; `SUCCESS_NO_INFO` in `batchDelete`/`batchDeleteByIds` counts; `Error`s rethrown by every `closeQuietly` overload; `batchGet`/`count(ids)` of a single-id entity match all-`null` ids with `IS NULL` (only composite ids are rejected); comments in the additional class body of entity code generation; and others.

## 4.9.4
* `NamedQuery.setParameters(Object)` and bean batch rows resolve a single nested placeholder through its leaf property even when the root bean has a registered single-value `Type`. Direct/mapped properties retain precedence; unmatched names still bind the whole value. Compatibility: callers relying on a resolvable nested path being ignored must use `setObject` explicitly to bind the whole object.
* `CrudDao.upsert`/`batchUpsert` update a matched row whose key component holds `NULL`, retaining the original match criteria so other rows with the same nullable ID are not overwritten. Updates exclude ID columns, including generated identities; complete IDs retain their property-specific binding types. Previously the lookup matched `IS NULL`, but the by-id UPDATE bound `= NULL` and changed no row.
* Custom `@Query` INSERTs select generated-key columns from the resolved destination, including SQL fragments and qualified names. Inserts into the DAO's table request its IDs by name even with scalar arguments. For another table with a single-column primary key, JDBC metadata must report that key as auto-incremented/generated, or identify a unique identity column (otherwise a unique generated column) to return instead. A supplied business PK no longer shadows a separately generated identity. Defaults alone do not prove generation; unknown/ambiguous generation metadata for a known PK, and composite PKs, fail before execution. Compatibility: a plain supplied PK is no longer returned as a generated key; use explicit generated-key columns when automatic selection is unsuitable. Without identifiable primary-key metadata, only a single generated result column is accepted. Ambiguous fallback results fail after execution (a singleton may already be autocommitted; multi-row batches roll back). Other-table keys are extracted independently of the DAO's ID type and custom extractor, and converted to the declared scalar, optional, or batch element type. Entity arguments used for another table keep their original IDs.
* Cross-table generated-key metadata uses the table identifiers resolved by primary-key metadata, so valid case-insensitive INSERTs work when their table-name spelling differs from the stored name. Exact filtering still distinguishes quoted tables and escapes metadata wildcards. `getPrimaryKeys` receives literal schema names; only `getColumns` receives escaped patterns. A non-conforming null primary-key metadata result uses the same unambiguous driver-key fallback as empty or unsupported metadata.
* Entity code generation preserves explicitly requested default `Table`/`Column`/`Id` imports when custom annotations are emitted fully qualified. An annotation used only in additional source, such as `@Id`, must be listed in `classNamesToImport` or fully qualified. An emitted built-in annotation takes precedence over a competing default import; explicitly requesting two conflicting imports with custom annotations is unsupported.
* Document the existing lenient no-ID merge in `Dao.upsert`/`UncheckedDao.upsert`, qualify strict upsert validation to non-ID properties, and document Spring acquisition exceptions in base DAO, CRUD insert/delete/upsert, and update/join-read interfaces. Add public-query regression coverage for JDBC value objects bound by the specialized types supplied by `abacus-common` 8.3.1.
* `@CacheResult` is never applied to a write method, including a custom `@Query` executed as an update: an identical second call skipped the SQL and returned the first call's result. Explicit SELECTs remain cacheable even when their method names start with `execute` or `update`. Use `@RefreshCache` on writes.
* A date/time value read by column label is converted using the metadata of the column the driver resolved for that label, not an earlier column whose name equals the label. If `findColumn` is unavailable, the conversion fallback searches all labels before names, preserving that precedence for ambiguous aliases. The public `getColumnIndex` methods retain their documented search order.
* `@MappedByKey`/`@MergedById` map rows into the DAO entity class when the declared value/element type is a supertype of it, so an abstract supertype no longer fails every call; the returned entity instances still satisfy the declared type.
* Javadoc corrections: `@CacheResult` on writes, `JdbcUtil` batch validation/`extractData`/`beginTransaction`, `NamedQuery` temporal range and repeated-name contracts, async cancellation cleanup, `@NonDBOperation`/`@Transactional`, `DBLock` propagation, `TransactionContext`/`SqlTransaction` completion rules, and `CrudInsertOps` batch-insert exceptions.
* Unreleased policy change: remove the Spring SQL completion guard introduced during 4.9.4 development. SQL is delegated to JDBC without rejecting it based on Spring's completion phase, with or without `SpringTransactionTracker`; participating `SqlTransaction` scopes and their associated queries retain their lifecycle checks. Database work in completion callbacks must use an independent transaction such as Spring `PROPAGATION_REQUIRES_NEW` or DAO `REQUIRES_NEW`, as Spring documents for both [afterCommit](https://docs.spring.io/spring-framework/docs/7.0.9/javadoc-api/org/springframework/transaction/support/TransactionSynchronization.html#afterCommit()) and [afterCompletion](https://docs.spring.io/spring-framework/docs/7.0.9/javadoc-api/org/springframework/transaction/support/TransactionSynchronization.html#afterCompletion(int)). SQL on the completing transaction has no safety or cache-consistency guarantee: callback writes may commit during cleanup, remain pending, or be discarded, and immediate invalidation cannot prevent another thread from caching old rows before a later commit.
* Move unresolved-cache warning logging outside the pending-map monitor.
* Breaking: require `SpringTransactionTracker` before opening `SqlTransaction` scopes on Spring-owned transactions (including DAO methods that open participating scopes). Scope-free query creation and ordinary SQL do not require tracking. Scopes follow their recorded owner's lifetime, eliminating false `COMMITTED` results from late synchronization registration and confusion with another manager's completion.
* Preserve the original Spring connection holder when closing a query while its transaction is suspended or unbound, including `REQUIRES_NEW` and `NOT_SUPPORTED`.
* Publish the tracker's fallback completion report before application callbacks, including equal-priority callbacks installed by the manager. A failing `beforeCommit` synchronization can skip execution-listener notifications; participating scopes must still reject completion after Spring rolled back.
* Unreleased policy change: remove Spring ownership inspection from query construction, including DataTransfer parameter-binding adapters. `callAsync`/`runAsync` no longer reject scope-free Spring queries based on connection ownership. Async submission does not propagate Spring transactions or guarantee connection lifetime or exclusive use; transactional async work must start its transaction and create its query inside the worker task, on a connection owned by that task. Queries associated with an explicit `SqlTransaction`, including participating Spring scopes, retain their async rejection and lifecycle checks.
* Breaking: every `JdbcUtil.beginTransaction` call returns its own `SqlTransaction`, a handle for the scope it opened (a nested call used to return the enclosing call's object; nested scopes still share one transaction, connection and `id()`). `SqlTransaction.equals`/`hashCode` are identity-based, and `isolationLevel()` reports the scope's own level. A scope's `rollbackIfNotCommitted()`/`close()` is a no-op once that scope has completed, and on any further call; a second `commit()` of a nested scope throws `IllegalStateException` instead of ending the enclosing scope. A scope that completes while a scope opened inside it is still open (no `commit()` or cleanup call, e.g. no `finally` block) exits that scope and marks the transaction rollback-only: an outermost `commit()` then rolls back and throws `RollbackOnlyException`, a nested one throws `IllegalStateException`, and so does a later `commit()` of the exited scope (scopes must complete innermost first: e.g. committing two scopes of one try-with-resources block in their opening order now rolls back and throws). Previously such a scope left the transaction registered on the thread, `ACTIVE` (a nested `commit()` without its cleanup call, followed by a failure of the enclosing scope) or `MARKED_ROLLBACK`, holding its connection: later work on that thread and data source joined it and was never committed
* Breaking: the outermost `SqlTransaction.commit()` of a transaction that a nested scope marked rollback-only rolls back and throws the new `RollbackOnlyException` (an `IllegalStateException`), and so do `JdbcUtil.callInTransaction`/`runInTransaction` and `@Transactional(REQUIRED/MANDATORY)` DAO methods whose code caught a nested failure and went on; they used to return normally, so the caller could take rolled-back work for committed. If that rollback fails, its failure is thrown instead, with the reason attached as a suppressed exception (a failure of the connection cleanup after a successful rollback carries the `RollbackOnlyException`)
* Breaking: the rollback of a `SqlTransaction` that participates in a Spring-managed transaction fails with `IllegalStateException` (status `FAILED_ROLLBACK`) when its rollback-only mark does not reach the transaction that decides the outcome: no connection holder is bound to the data source any more (its transaction was suspended or has completed), or a JPA transaction owning the connection refuses the mark or can no longer be identified. Such a rollback was only logged and reported as done (`ROLLED_BACK`) while Spring could still commit the work, and, without Spring's transaction synchronization, put the generated IDs of that work back; as when the mark throws, they are now left to the Spring transaction's outcome. Without synchronization, the rollback of a nested participating scope (or one never completed) no longer puts the generated IDs back right away either: the outermost scope puts them back once it has marked the Spring transaction rollback-only, and keeps them if that mark fails, as Spring may then commit the rows
* Breaking: for-update-only transactions are removed, with `JdbcUtil.beginTransaction(DataSource, IsolationLevel, boolean isForUpdateOnly)`: every statement prepared from a data source joins the transaction of the current thread, a plain `SELECT` included. Deciding by the SQL text which statements joined could not see what a query depends on or does: a read of session state (`LAST_INSERT_ID()`, `SCOPE_IDENTITY()`, `currval`/`lastval`, temporary tables, session variables) ran on another pooled connection and returned wrong data, lock functions escaped the transaction (`pg_advisory_xact_lock` released at once, `GET_LOCK`/`pg_advisory_lock` went back to the pool still held), a read of rows the transaction had written waited on its own locks on databases that lock for reads (with SQL Server's default lock timeout, forever), and reads missed the transaction's own writes and isolation level. A read that must not join says so with `callOutsideTransaction`/`runOutsideTransaction`. `executeBatchUpdate`/`executeLargeBatchUpdate(DataSource, ...)` run a plain read on the transaction's connection too. A `@Query` `SELECT` declared with `op = update`/`largeUpdate` is rejected at DAO creation whenever `SqlParser` classifies it as a read (the removed SQL scanner was consulted as well)
* Breaking: `JdbcUtil.executeBatchUpdate`/`executeLargeBatchUpdate(DataSource, ...)` with more than one parameter set run in a nested scope of the transaction already active on the thread, as DAO batch operations do: a failed batch marks that transaction rollback-only (its outermost `commit()` then rolls back and throws `RollbackOnlyException`). They used to run on the transaction's connection without a scope, so a caller that caught a batch failure committed the rows of the statements that had run. A parameter set that lacks a value for one of the SQL's parameters (too few positional values, or no property or entry for a named one) is rejected before the scope begins, without marking anything; a value that fails when it is bound (rejected by the driver or by its type, or a getter that throws) fails in the scope, as a failing statement does. A single parameter set runs as a single statement does, without a scope
* Breaking: `SqlTransaction.commit()` of a scope that ended without a commit, rolled back (by `rollbackIfNotCommitted()`, `close()` or `rollback()`) or whose commit failed (`RollbackOnlyException`, a failed database commit), throws `IllegalStateException`. It used to return normally, as if the scope's work had been committed. A repeated `commit()` after a successful one throws `IllegalStateException` too, as in Spring: `commit()` may be called only once per scope (it was ignored, and for a nested scope returned normally also after the transaction had rolled the scope's work back). So does the deprecated `rollback()` of a scope that has completed (committed, rolled back, or exited by an enclosing scope; it was logged and ignored); `rollbackIfNotCommitted()` and `close()` stay no-ops on a completed scope. The deprecated `rollback()` of a nested scope exits the scope as `rollbackIfNotCommitted()` does, also when the enclosing isolation level can't be restored (its `SQLException` is logged, the transaction marked rollback-only): it threw and left the scope open, the transaction `ACTIVE` after an explicit rollback
* Breaking: a transaction marked rollback-only accepts new scopes, as a Spring-managed transaction does: `beginTransaction`, `callInTransaction`/`runInTransaction`, `@Transactional(REQUIRED/MANDATORY)` DAO methods and the DAO and `JdbcUtil` batch operations called after a caught failure run, and their work is rolled back with the transaction, whose outermost `commit()` throws `RollbackOnlyException`. They used to throw `IllegalStateException` before running, while plain statements on the data source kept running in the transaction
* Breaking: inside a transaction, `upsert` and `batchUpsert` run their lookup and their writes in one transaction scope (a nested scope of the transaction active on the thread, or one participating in a Spring-managed transaction that owns the data source's connection), so a failure marks the transaction rollback-only; outside one, `batchUpsert` of more than one entity runs them in a transaction of its own, as other DAO batch operations do, while `upsert` (and `batchUpsert` of one entity) runs them as separate statements, as any single write (a transaction of its own would fail on a connection that a JTA transaction manages, which this library does not detect). The lookup used to run before and apart from the writes, on a connection of its own (or be served by a DAO result cache), and `batchUpsert` wrote in a transaction only when both inserts and updates were needed or either set was large. A concurrent upsert of the same key is still not kept out: a unique constraint makes one of them fail
* Breaking: DAO creation rejects `@Transactional` declared on a `@NonDBOperation` method, where it had no effect (one it would inherit is ignored); a method that overrides a `@Transactional` method inherits its annotation, as in Spring (it ran without a transaction), also an override of a method of a generic super-interface (`save(String)` for `save(T)` of `Base<T>`)
* Work run outside a Spring-managed transaction (`callOutsideTransaction`/`runOutsideTransaction`, `runIgnoringSpringTransaction`/`callIgnoringSpringTransaction`, DAO `@Transactional(REQUIRES_NEW)` and `NOT_SUPPORTED`) and the lock-table changes of a `DBLock` take their connection from the target data source of a Spring `TransactionAwareDataSourceProxy`. Through the proxy they got the connection of the Spring transaction: a `REQUIRES_NEW` commit also committed the Spring transaction's earlier work, which its rollback then could not undo, work meant to commit on its own (an audit record) was rolled back with the Spring transaction, and a `DBLock` switched that connection to auto-commit, committing the Spring transaction's work
* A `LinkageError` thrown while `JdbcUtil` acquires a connection through Spring (by the data source or its JDBC driver, such as a native library or a driver class that fails to load) propagates, and so does one thrown while `JdbcUtil` reads the connection Spring bound and its auto-commit mode (by the driver, or by the connection handle of an ORM transaction manager: `isInTransaction` answered `false`, and a transaction begun then committed the Spring transaction's connection with its earlier work). It used to turn this library's Spring support off for the rest of the JVM's life, and the connection was taken from the data source directly: from then on, on every thread and for every data source, `JdbcUtil` and DAO work in a Spring-managed transaction ran and committed on connections of its own, a transaction begun through a `TransactionAwareDataSourceProxy` committed the Spring transaction's connection with its earlier work, and work meant to run outside the Spring transaction (including `DBLock`'s lock-table changes) ran in it. Whether Spring is used is decided once, when `JdbcUtil` is initialized; a partial Spring installation counts as absent, now with a warning. A `DataTransferUtil` copy propagates such an error from a Spring connection proxy obtaining its target connection too, instead of no longer recognizing two proxies of one connection for the rest of the JVM's life (which could let MySQL/MariaDB stream the source rows on the connection the inserts use)
* `SqlTransaction.runOutsideTransaction`/`callOutsideTransaction` suspend this library's use of Spring-managed transactions for the transaction's data source while the command runs, whether or not the transaction participates in one, as `JdbcUtil.runOutsideTransaction`/`callOutsideTransaction` do. While Spring's transaction synchronization was active (a `SUPPORTS` scope, or a Spring transaction on another data source), Spring had bound the transaction's own connection to the thread, so work meant to commit on its own ran in the transaction and rolled back with it. They no longer hold a monitor while the command runs, which pinned a virtual thread to its carrier (JDK 21 to 23)
* An `Error` thrown while a `SqlTransaction` puts back the generated IDs of rolled-back inserts propagates from the call that completed the scope, once the transaction is rolled back (or marked rollback-only) and its connection released, also one thrown by an action that Spring's transaction synchronization runs when a participating rollback marks the Spring transaction rollback-only; it used to be logged only
* Work run outside a transaction (`JdbcUtil` and `SqlTransaction` `callOutsideTransaction`/`runOutsideTransaction`, DAO `@Transactional(REQUIRES_NEW)` and `NOT_SUPPORTED`) suspends this library's use of Spring-managed transactions for that data source only, and only for the Spring transaction bound when it began: work on another data source inside it used to ignore that data source's Spring transaction as well, and work in a Spring transaction begun inside it (a `REQUIRES_NEW` scope) ignored that transaction, both running and committing on a connection of their own, whatever the transaction's outcome. `runIgnoringSpringTransaction` still applies to every data source
* A `SqlTransaction` that participates in a Spring-managed transaction no longer takes the work of a Spring scope begun inside it: while Spring binds another transaction to the data source (`REQUIRES_NEW`) or none (`NOT_SUPPORTED`), operations and `beginTransaction` calls on it follow Spring's binding (a transaction begun there is one of its own), and the participating transaction is joined again once Spring resumes its transaction. Work in a `REQUIRES_NEW` scope used to run on the suspended transaction's connection and roll back with it
* A Spring-managed transaction whose completion has started is no longer participated in: a transaction begun in its `afterCompletion` callbacks, or in its `afterCommit` callbacks once this library has taken a connection of the transaction or begun a scope in it while it was the innermost Spring transaction on the thread (not one this library used only inside another transaction manager's transaction begun in it, whose suspended synchronizations no Spring API reaches, nor one whose work all went through other code, such as JPA: begin it with `PROPAGATION_REQUIRES_NEW` there), is one of its own, on a connection of its own (as `PROPAGATION_REQUIRES_NEW`, which Spring advises there, would begin it). A participating scope's work there was committed by Spring's cleanup (restoring auto-commit), also when the scope rolled back. Spring tells the completion of the innermost transaction on the thread only: in the completion callbacks of a transaction that another transaction manager began inside the transaction owning the data source, that one counts as completing too
* After a failed rollback, a `SqlTransaction` aborts its connection (`Connection.abort`) before releasing it (released also when the abort throws, such as the `AbstractMethodError` of a driver written before JDBC 4.1): it went back to the pool with the transaction's work pending, which a pool that restores auto-commit committed. A connection Spring bound to the thread for synchronization (in a `SUPPORTS` scope, or while a Spring transaction runs on another data source) is taken from Spring's connection holder and closed as well, so that later work in the Spring scope gets a new connection instead of the aborted one. A `SqlTransaction` also releases its connection the way it acquired it: completed inside `runIgnoringSpringTransaction` (or begun in one), it closed a connection Spring had bound to the thread for synchronization (in a `SUPPORTS` scope, or while a Spring transaction runs on another data source), which Spring still used
* A participating `SqlTransaction` completed while Spring runs another transaction on its data source (`REQUIRES_NEW`) or none (`NOT_SUPPORTED`) marks the transaction it participates in rollback-only (that of a `DataSourceTransactionManager` or `JdbcTransactionManager`; a JPA transaction can't be reached while suspended, so the rollback fails with `IllegalStateException`), and leaves its connection to it. It marked the transaction Spring bound then (or failed), so the one it participated in committed the work rolled back, and released its connection through `DataSourceUtils`, which closed the connection of the suspended transaction, whose commit then failed
* DAO result caches, and the cache of an `openDaoCacheScope`, are kept out of transactions on the DAO's data source (a `JdbcUtil` transaction, or a Spring-managed one that owns its connection): results read there are neither stored nor served, and a write there invalidates the cache once the transaction has committed (a built-in cache once per transaction and table; also when its commit failed or Spring reports an unknown outcome, as the transaction may have committed): only then for a write that joins a `JdbcUtil` transaction of its own (a built-in method, its `default` overloads included, or a `@Query` method; a `RuntimeException` from a custom cache's `update` is then logged instead of thrown from the write), right away too for any other: one in a Spring-managed transaction, or one that may commit on its own (a `default` method of the application, or a `REQUIRES_NEW`/`NOT_SUPPORTED`/`NEVER` one). An `Error` from such an invalidation after a Spring commit is thrown from `afterCompletion`, where Spring logs it, once the `afterCommit` callbacks of the other synchronizations have run. The transaction checks use the data source of a DAO whose interface overrides `dataSource()`. While a Spring-managed transaction that wrote a table runs, results of that table read outside it are neither served from nor stored in these caches, as long as the transaction's connection holder records its completion (`DataSourceTransactionManager`, `JdbcTransactionManager`), whatever transaction's synchronizations Spring runs meanwhile. With a `SpringTransactionTracker` registered with its transaction manager, the transaction manager reports the completion instead (JPA transactions included). For a JPA transaction without one, the commit is observed through the transaction synchronization of the innermost Spring transaction on the thread only: with synchronization disabled, the second invalidation runs right away too, and for a write to the data source of an enclosing transaction while another transaction manager's transaction runs inside it, at that inner commit, or not at all if that one rolls back; a result read outside the transaction before the enclosing commit may then stay cached until it expires. A read stores its result only if no invalidation of its table ran since it began (also one by a write the method made itself; the table name is compared ignoring case, as the built-in caches do): one that fetched the rows before a write and stored them after the write's invalidation kept the old rows cached until they expired. Uncommitted results used to be cached for other threads (also after a rollback), cached results missed the transaction's own writes, and results cached again before the commit outlived it
* The parallel join loads and deletes (the `Executor` and `inParallel` overloads of `loadJoinEntities`, `loadJoinEntitiesIfAbsent`, `loadAllJoinEntities`, `deleteJoinEntities` and `deleteAllJoinEntities`) run their tasks on the calling thread inside a transaction on the DAO's data source (the deletes as the sequential overload does, in one scope stopping at the first failure): on other threads they ran outside the transaction, each on a connection of its own, so a load missed its uncommitted rows, a delete committed on its own, and a task could wait on the transaction's locks. The overloads of `loadJoinEntities`, `loadJoinEntitiesIfAbsent` and `deleteJoinEntities` for several property names, sequential and parallel, check every name before any join of them is loaded or deleted: an invalid name failed once the names before it had been loaded or deleted, in its own task for the parallel ones (deletes committed outside a transaction), and, for a sequential delete in a transaction, in the scope the deletes ran in, which then marked the transaction rollback-only
* A query prepared from a data source in a `JdbcUtil` transaction (on the transaction's connection) runs only on the transaction's thread and until the transaction completes: `callAsync`/`runAsync` reject it (and close it, unless `closeAfterExecution(false)` is set), and running it on another thread, or after the transaction has released its connection, throws `IllegalStateException` (in the latter case closing the query, unless `closeAfterExecution(false)` is set); `callAsync`/`runAsync` reject it before they validate their arguments. A query prepared in a `JdbcUtil` transaction that participates in a Spring-managed one runs until the completion of that Spring transaction starts (see the `FAILED_COMMIT` entry for what is detected). A stream it returned may be consumed by a parallel stream's worker threads before the transaction completes; it must not be handed to another thread
* Generated IDs: an insert in a transaction takes its snapshot of the entities' IDs right before it first writes one, so an insert that writes none (its entities carry their IDs, and the database returns no keys or returns those IDs, as H2, PostgreSQL and Oracle do: an ID an entity already holds is not written again) takes none, and a rollback puts back only the IDs that still hold the value the insert wrote (an ID the application set since is kept). With a Spring older than 6.2, which reports no savepoints, a participating rollback leaves the IDs to the Spring transaction's outcome instead of putting back those of every insert on the data source, also inside a `PROPAGATION_NESTED` scope. The savepoint marks of the rollback actions are purged when only marks are added, too
* The outermost `commit()` of a `SqlTransaction` participating in a Spring-managed transaction that has completed meanwhile, or runs its `afterCommit` or `afterCompletion` callbacks (the scope was left open past its commit or rollback), throws `IllegalStateException`, with the status `FAILED_COMMIT`: it returned normally, with the status `COMMITTED`, although Spring had decided the outcome of the work without it, and may have rolled it back. Its rollback fails with `IllegalStateException` in those callbacks too (status `FAILED_ROLLBACK`), as it does once the Spring transaction has completed: it marked the transaction, which could no longer change its outcome, and reported `ROLLED_BACK`, also after Spring had committed the work. Participating scopes require a `SpringTransactionTracker` registered before their owner began. They follow the actual owner, including disabled synchronization and callbacks registered late.
* `SqlTransaction.callOutsideTransaction`/`runOutsideTransaction` roll back a transaction the command began and left open (as `rollbackIfNotCommitted()` of its outermost scope) before they throw their `IllegalStateException`, and register the transaction they ran the command outside again: the transaction left open stayed registered in its place, so later work on the data source meant for that transaction joined it, and it kept its connection on the thread. The exception is thrown also when the command completed the transaction it runs outside (the transaction left open went unnoticed)
* A failed ID generation (`generateId()`, or the ID setter) of a DAO insert in a transaction no longer makes a later rollback put back an ID the application sets after the failure (e.g. to retry the insert); nor does a setter of a key the database generated that fails after assigning it (a custom setter, through `@AccessFieldByMethod`, or the setter of a later entity of a batch, after those of the earlier ones). An entity whose ID can't be read after such a failure (its getter throws too; the failure is attached to the setter's as suppressed) is left alone by the rollback, keeping the ID the insert assigned (the rollback can't tell whether the application has set another one since); the other entities of the batch are handled as above (the first such getter failure used to make the rollback put back the IDs of every entity of the insert, also those the application had set since)
* A DAO method that overrides a `@NonDBOperation` method of a super-interface (such as a `default` override of `dataSource()`) is a non-DB operation too, annotated or not, as an override inherits `@Transactional`: the type-level handlers, logging and caching whose filters matched it applied to it
* `JdbcUtil.executeBatchUpdate`/`executeLargeBatchUpdate` check every parameter set against the SQL's parameters (enough positional values; a property or entry for every named parameter) before any of them is bound, and the `DataSource` overloads before they acquire a connection: a set that couldn't satisfy them failed only when it was bound, once the batches before it had run, in the caller's transaction on a connection whose auto-commit was off. The message names the index of the set
* New `SpringTransactionTracker`, a Spring `TransactionExecutionListener` (Spring 6.1+) to register first with every transaction manager on a data source: `SpringTransactionTracker.register(transactionManagers...)` puts a single tracker before the existing listeners, and a `SpringTransactionTracker.Registrar` bean (a `BeanPostProcessor`, declared with a `static` bean method) does so for every transaction manager of a Spring application context. Registering it with only some of them is unsupported: a later transaction of a transaction manager without it, on a connection holder bound to the data source before a tracked transaction, is taken for the completed tracked one. It reports to this library when each transaction they begin commits or rolls back, each report to the record of the transaction it is about (made when the transaction began; a later transaction with the same connection holder gets a record of its own), so the library follows the transaction that owns a data source's connection whatever synchronizations Spring runs meanwhile: a `SqlTransaction` participating in a Spring transaction, the queries prepared in it, `beginTransaction` and `isInTransaction` recognize the completion of that transaction also from inside another transaction manager's transaction begun in it, in a synchronization registered late in its completion callbacks, after a JPA transaction's callbacks, and once Spring has ended the transaction's execution without a report. The record stays through Spring's cleanup: work begun from a connection hook there, also inside another transaction begun there, runs apart from the completed transaction. A write in a tracked Spring transaction keeps the DAO result caches out of its table until the transaction manager reports a clean commit or rollback, JPA transactions included; the block covers the table name for the caches of every data source in the process, and the other names sharing its hashed slot (an empty table name blocks every table). A failed or unreported completion keeps them out until `SpringTransactionTracker.confirmSettled(id)`, or `confirmSettled(ids)` for the IDs of a verified snapshot (and no other), acknowledges an externally verified settlement: neither the clearing of the connection holder, `EntityManager.isOpen()` nor garbage collection proves that pending work can no longer commit, and a single failed commit can leave pending work on a connection bound before the transaction with auto-commit already disabled, which Spring's cleanup neither resets nor releases. Confirmation does not recover database work, and must not be called merely because an entity manager closed or the cleanup returned; without it or a clean report, caching stays disabled indefinitely. A successful rollback reported after a failed commit releases the block automatically: `JdbcTransactionManager` rolls back after a commit failure it translates (such as a deadlock or a serialization failure), and so does any transaction manager with `setRollbackOnCommitFailure(true)`, while a `DataSourceTransactionManager` with its default settings reports every failed commit as an unknown outcome. Records are kept from a transaction's first cache-affecting write, as metadata only (no connections, entity managers, transaction statuses or exceptions): `unresolvedTransactions()` lists them with their ID, transaction name, tables, begin time, the time they were first seen unresolved and a compact description of the failure, `unresolvedTransactionCount()` supports monitoring, and a warning identifies each. No JPA wrapper or main-code spring-orm dependency is required.
* Breaking: the `Transaction` interface is removed. `SqlTransaction`, which `JdbcUtil.beginTransaction` already returned and which was its only implementation, is the transaction type, and `Transaction.Status` is now `SqlTransaction.Status`, with the same constants. No API accepted a `Transaction`, and a variable of that type could not be used in try-with-resources (the interface was not `AutoCloseable`): declare `SqlTransaction` instead. The status is a nested enum rather than a top-level `TransactionStatus`, which would clash with Spring's `TransactionStatus`
* `JdbcUtil.getAllColumnValues(ResultSet, String)` and `JdbcUtil.stream(ResultSet, String)` read the column that `ResultSet.getObject(label)` reads (`findColumn`, then labels before names): an earlier column whose name equals the label no longer shadows the labeled column (`SELECT b AS x, a AS b` returned column `x` for `"b"`). The public `getColumnIndex` search order is unchanged.
* `JdbcUtil.executeQuery`/`executeUpdate`/`execute` (`DataSource` and `Connection` overloads) reject blank or malformed SQL and parameters that cannot fill it with `IllegalArgumentException` before acquiring a connection or preparing a statement, as documented; a failing data source or closed connection used to be reported instead.
* `AbstractQuery.stream(Class)`/`list(Class)`/`list(Class, int)`, `CallableQuery.listAndGetOutParameters(Class)` and `NamedQuery.setParameters(entity, names)` close the query when the bean class has invalid property metadata (for example a blank-padded `@Column` name), as for any other invalid argument; the statement (and a data-source query's connection) stayed open.
* `JdbcUtil` binds a bean whose class has a registered single-value `Type` by property when the SQL's only named placeholder is a nested property path (`:address.street`), as `NamedQuery` does, in single statements and batches; it bound the whole bean through its `Type`.
* `upsert(entity, matchPropNames)` rejects a nested property path among the match properties with `IllegalArgumentException` before querying; it was rendered into the SQL as a qualified column and failed in the database.
* Entity code generation removes a requested `javax.persistence` `Table`/`Column`/`Id` import that competes with a selected Abacus or Jakarta annotation, as it already did for the other combinations; the generated source did not compile ("reference to Table is ambiguous").
* `NamedQuery.addBatchParameters`: an `Object[]` row after a record or other immutable-bean row is rejected with `ClassCastException`, like a map row; it was bound silently by component order.
* `CrudReadOps.batchGet`/`count(Collection)`/`batchRefresh` and the composite-ID `refresh` bind ID values with the ID property's type, as `getOrNull`/`exists` do: an ID with a custom `@Type` (such as an enum stored as its ordinal) failed to convert or matched no row.
* The upsert family binds its match and ID values with the property types: the lookups of `upsert(entity)`/`upsert(entity, matchPropNames)` (`Dao`, `UncheckedDao`, `CrudDao`, `UncheckedCrudDao`), the ID predicate of the update in `Dao`/`UncheckedDao.upsert(entity, cond)`, and in `batchUpsert` the single- and multi-property matching and the update of a row whose ID is `NULL`. An ID or match property with a custom `@Type` failed with a conversion error, or on a lenient database (MySQL) could compare with another value and update another row. A `null` match value still renders `IS NULL`.
* `CrudDao.update(entity, propNamesToUpdate)` and `batchUpdate(entities, propNamesToUpdate[, batchSize])` work when an ID property is among the names: the builder renames the repeated WHERE parameter (`id = :id_2`), which no property matched, so every such call failed.
* `Dao.upsert(entity, cond)`/`UncheckedDao.upsert(entity, cond)` with `@Id` properties no longer assign the ID columns (an identity column could never be updated) and, when an ID component is `NULL`, update the matched row through the lookup condition instead of `IS NULL`, which overwrote every row sharing the `NULL` ID (as `CrudDao.upsert` already does).
* `NonUpdateCrudDao`/`UncheckedNonUpdateCrudDao` `insert(namedInsertSql, entity)` and `batchInsert(namedInsertSql, ...)` reject SQL other than `SELECT`/`INSERT` with `UnsupportedOperationException`, like the other raw-SQL methods of a non-update DAO; they executed an `UPDATE` or `DELETE`.
* DAO creation no longer fails with `NullPointerException` for a CRUD entity whose ID property is a public field without a getter, and no longer rejects the `@SqlScript` and `Handler` fields of a nested interface the DAO also extends as duplicates.
* Custom `@Query` INSERTs recognize the DAO's own table under another case spelling on databases that match identifiers case-insensitively but store them as written (SQL Server, SQLite), keeping the entity ID write-back; a `null` `getColumns` result fails with `SQLException` before writing.
* JSON-serialized DAO result caches rebuild an untyped container element whose runtime class the parser cannot construct (the private class of `Collections.emptyList()`, an anonymous class) as the default container; such a result failed the DAO call after the query succeeded.
* `JoinInfo` many-to-many select and delete plans render the canonical property names when `@JoinedBy` names a property in another spelling (such as `ROLEID` for `roleId`), instead of columns that do not exist.
* `JdbcCodeGenerationUtil.generateSelectSql`/`generateInsertSql`/`generateNamedInsertSql`/`generateUpdateSql`/`generateNamedUpdateSql` also match excluded column names as given: camelCase conversion is not idempotent (`posXY` becomes `posXy`), so a column excluded by its camelCase name was kept.
* The `IllegalStateException` of `SqlTransaction.callOutsideTransaction` for a transaction the command left open states whether its rollback succeeded, with rollback failures attached as suppressed exceptions; it always said "has been rolled back".
* Javadoc corrections across `JdbcUtil`, `AbstractQuery`, `CallableQuery`, `NamedQuery`, `Jdbc`, `DataTransferUtil`, `SqlTransaction`, `SqlLogConfig`, the DAO interfaces (Spring connection-acquisition exceptions, composite-ID argument rules, `batchGet` ordering) and the annotations (`@Bind`, `@Cache`, `@MergedById`, `@Query` examples).

## 4.9.3
* Breaking: generated SQL no longer quotes identifiers. `JdbcCodeGenerationUtil.generate*Sql`, `DataTransferUtil` copies, `JdbcUtil.dropTableIfExists` and `JdbcUtil.createDBLock` emit only simple, undelimited table and column names; a name that would need quoting (explicitly delimited, containing other characters, a common reserved word such as `order` or `user`, or a metadata name whose letter case the database would fold) is rejected with `IllegalArgumentException`, where 4.9.2 quoted delimited and non-simple names
* `JdbcUtil.tableExists` and `JdbcUtil.getColumnNames` look such names up through JDBC metadata only, without their fallback query. `getColumnNames` decides whether to run its fallback query with the same rule and the same probe name as `tableExists` (behaviourally equivalent while identifier quoting is disabled); on a database that aborts the transaction on a failed statement (PostgreSQL), a table-not-found probe without a savepoint inside a transaction propagates from `tableExists` too, instead of answering `false` on an aborted transaction
* `JdbcUtil.tableExists`, `getColumnNames` and `createTableIfNotExists` (and the `DBLock` table setup) look an unqualified table name up only in the connection's current schema and catalog, not in every schema; when the current schema is unknown on a database with schemas, only the fallback query (the database's own name resolution) decides. A delimited or quote-dependent name, which that query can't check, is also looked up in the other schemas of the search path, in order (PostgreSQL-compatible databases and H2). The `getColumnNames` fallback query runs under a savepoint on PostgreSQL-compatible databases inside a transaction, so a missing table no longer aborts the caller's transaction
* Repeated named stream/reader parameters are buffered and bound with independent copies
* `Jdbc.DefaultDaoCache` implements `AutoCloseable` and its `close()` is public: it releases the pool's eviction task and JVM shutdown hook. `Jdbc.DaoCache` itself declares no `close()`. Closing a cache does not unregister the DAOs created with it; their cached methods then fail
* `@CacheResult(cacheNestedResults = false)` caches only the outer result of a method, without the inherited type-level caching of the DAO calls it makes
* `JoinInfo` builds join SQL plans per dialect on first use and keeps metadata looked up outside registered DAOs in a bounded cache; `getEntityJoinInfo`, `getPropJoinInfo` and `getJoinEntityPropNamesByType` no longer declare `IllegalStateException`, and DAO creation still fails for a join whose plans cannot be built
* `JdbcCodeGenerationUtil.generateEntityClassByQuery` uses prepared-statement metadata without executing the query when the driver reports the type of every column before execution
* The DAO interfaces, `JdbcUtil`, `DataTransferUtil` and `JdbcCodeGenerationUtil` no longer declare Spring's unchecked `CannotGetJdbcConnectionException` in their `throws` clauses (their `@throws` documentation is unchanged; source and binary compatible). Reading the DAO interfaces' methods loaded that class, so without spring-jdbc on the class path (Spring is a `provided` dependency) `JdbcUtil` failed to initialize with `NoClassDefFoundError` and DAOs could not be created; a client calling `JdbcUtil`, `DataTransferUtil` or `JdbcCodeGenerationUtil` methods did not compile without spring-jdbc ("cannot access CannotGetJdbcConnectionException"), and reflection over these classes (`getDeclaredMethods()`, as frameworks, mocking libraries and native-image analysis do) failed with `NoClassDefFoundError`. No class other than the Spring adapters names a Spring type in a member's signature any more (`Jdbc.HandlerFactory`'s field for the Spring application context included)
* Inside a Spring-managed transaction that owns the data source's connection, `JdbcUtil.beginTransaction`, `callInTransaction`/`runInTransaction`, `executeBatchUpdate`/`executeLargeBatchUpdate(DataSource, ...)`, `@Transactional(REQUIRED/MANDATORY)` DAO methods and the built-in multi-statement DAO operations participate in it instead of committing Spring's connection: the connection's auto-commit mode and isolation level are left alone (a requested isolation level is ignored), the outermost commit leaves the commit to Spring, and a rollback or failure marks the Spring transaction rollback-only (Spring then rolls back; committing it throws `UnexpectedRollbackException`, or, with `JpaTransactionManager`, the JPA commit failure). The mark reaches the connection holder, the JPA `EntityTransaction` of the `JpaTransactionManager` that exposes the data source's JDBC connection (matched by its entity manager factory's data source, or else by the entity manager the connection's handle keeps, so another manager's JPA transaction is left alone; a programmatic `TransactionTemplate` JPA transaction used to commit the rolled-back work). An enclosing declarative (`@Transactional`) transaction of another transaction manager is no longer marked as well. Where neither mark would reach the transaction (a transaction manager that exposes its connection through a handle of its own while no JPA transaction owning it can be identified), `beginTransaction` throws `IllegalStateException` before any work runs. A transaction manager with transaction synchronization disabled is participated in too (a JdbcUtil scope used to commit its connection, including the enclosing transaction's earlier work). Owned means begun by `DataSourceTransactionManager`/`JdbcTransactionManager` for that data source, or by a JPA/Hibernate transaction manager that exposes its JDBC connection, also behind a `TransactionAwareDataSourceProxy`; a connection Spring bound only for synchronization (a non-transactional scope such as `SUPPORTS`, or a transaction on another data source) still gets a transaction of its own. JTA transactions are not detected
* `JdbcUtil.isInTransaction` (and so `@Transactional(MANDATORY/NEVER)`) applies the same ownership rule, no longer acquires a connection, and rejects a `null` data source
* DAO inserts that write generated IDs back onto entities put the previous IDs back if the enclosing `JdbcUtil` or Spring transaction rolls back. A Spring rollback is observed through Spring's transaction synchronization: with synchronization disabled, the IDs of a successful insert are kept. It is observed for the innermost Spring transaction on the thread: an insert on the data source of an enclosing transaction while another transaction manager's transaction runs inside it follows the inner transaction's outcome (an inner rollback puts the IDs back even if the enclosing transaction commits the rows; an inner commit keeps them even if the enclosing transaction rolls back); a rollback to a savepoint (`PROPAGATION_NESTED`, or a programmatic savepoint) puts back the IDs of the inserts since that savepoint only, also on a repeated rollback to a programmatic savepoint (Spring 6.2+ reports savepoints to its synchronizations, before performing the rollback and without reporting its failure; with an older Spring those IDs are kept although the rows are gone). A rollback of a `JdbcUtil` scope that participates in the Spring transaction puts them back right away, once the Spring transaction is marked rollback-only; if the JPA provider fails to mark its transaction, they follow the Spring transaction's outcome instead
* A failed DAO `insert`/`batchInsert` puts back the IDs it generated in the application (`@DaoConfig(callGenerateIdForInsertIfIdNotSet / callGenerateIdForInsertWithSqlIfIdNotSet)`) when nothing was inserted: before its statement executed, or when its own transaction rolled back (e.g. a later chunk failed). Previously the entities kept the IDs of rows that were never inserted (a single `insert` also when the entity's ID setter failed after storing the generated ID, or a part of a composite ID). A single statement that has executed keeps its IDs, as its row may already be committed; so does a batch, built-in or a `@Query(batch = true)` INSERT of entities, whose commit went through before its connection cleanup failed (database-generated IDs are then assigned as well)
* DAO batch operations (`batchSave`, `batchInsert`, `batchUpdate`, `batchDelete`, `batchDeleteByIds`, `@Query(batch = true)`) and `executeBatchUpdate`/`executeLargeBatchUpdate(DataSource, ...)` run in a transaction whenever they have more than one element, also when all of them fit in one batch. `executeBatchUpdate`/`executeLargeBatchUpdate(DataSource, ...)` with a plain read under a for-update-only transaction run on a separate connection for every batch size instead of joining it. `batchInsert` and an entity `@Query(batch = true)` INSERT reject a `null` element with `IllegalArgumentException` before anything runs (it used to fail with `NullPointerException` inside a transaction, or insert an all-null row)
* `batchInsert` returns the entities' IDs when the driver returns a different number of generated keys; composite bean/record IDs with a single unlabeled generated key (such as MySQL's `GENERATED_KEY`) return the full ID instead of failing with `ClassCastException`
* The cleanup of a nested `SqlTransaction` scope always exits, even when the driver rejects restoring the isolation level (PostgreSQL): the transaction is marked rollback-only instead of leaking its connection; a `RuntimeException` or `Error` from the driver propagates after the scope has been exited (an `SQLException` is logged). A participating rollback whose rollback-only mark fails ends in `FAILED_ROLLBACK` and leaves the in-memory changes (generated IDs) to the Spring transaction's outcome instead of undoing them; a JPA owner is marked only when every identified JPA transaction accepts the mark. A query run through `callAsync`/`runAsync` no longer releases a Spring-bound connection from another thread, and a query closed inside `runIgnoringSpringTransaction` on the thread that prepared it in a Spring transaction leaves Spring's connection to the transaction
* For-update-only transactions: SQL with several `;`-separated statements uses the transaction unless every statement is a plain read, and locking reads (`FOR UPDATE`, `FOR NO KEY UPDATE`, `FOR SHARE`, `FOR KEY SHARE`, `LOCK IN SHARE MODE`, DB2 `USE AND KEEP ... LOCKS`, SQL Server `WITH (UPDLOCK|XLOCK|HOLDLOCK|...)`) use it, so their locks last until it ends. On MySQL/MariaDB, a CTE `UPDATE`/`DELETE` whose `#` comment contains the word "select" now joins the transaction
* DAO creation now rejects, instead of failing on every call: `java.util.stream` / `Iterator` / `Seq` / non-`Stream` abacus stream return types, `@Query(batch = true)` on a query, a procedure returning `Tuple2` with a single-result operation, and a custom INSERT return type narrower than the entity's id type when the method may insert the DAO entity (a custom INSERT into another table keeps any return type and returns that table's key converted to it, on CRUD DAOs too). A custom `SELECT` method returning `void` executes the statement and reads and discards its rows (so a `SELECT ... FOR UPDATE` locks every row)
* DAO creation also rejects a `Map` ID type, a composite ID class that lacks one of the entity's ID properties, an interface that combines `ReadOnlyDao` with `Dao` or `NonUpdateDao` (or `NonUpdateDao` with `Dao`), and a `Seq`/`Iterator` return of a `@Transactional` method wherever a `Stream` return is already rejected. Custom `@Query` SELECT methods may return `Iterable`/`SequencedCollection` (served as a `List`) and `ImmutableCollection` (an `ImmutableList`); a custom INSERT of a composite-ID DAO may return `Seid`
* `Dao.update(entity, propNamesToUpdate, cond)` accepts raw `col = expr` SET expressions (as `CrudDao.update` does) and rejects an unknown property with `IllegalArgumentException`
* `CrudDao.update(entity, propNamesToUpdate)` and `batchUpdate(entities, propNamesToUpdate[, batchSize])` reject unknown property names up front; `update(Map, id)` and `update(Map, Condition)` bind IDs and values with the properties' declared types (e.g. an enum stored as its ordinal); `count(Condition)` also drops an outer `ORDER BY`/`LIMIT`/`OFFSET`/`FETCH` at the end of a literal (`Filters.expr`) condition, unless the literal has its own `GROUP BY` or set operation
* Property names to update are read as a raw SET expression (e.g. `"score = score + 5"`) only when they have an `=` outside quotes, parentheses and brackets, as abacus-query 4.9.5 renders them; an element such as `notes['a=b']` is rejected as an unknown property instead of being left unbound and shifting the condition values
* JSON cache copies keep the milliseconds and runtime class of `java.util.Date` values, and copy `Timestamp`, `Calendar` and `java.time` values exactly (nanos, zone, offset) as results, inside optional wrappers, as collection/array elements and as map keys or values; bean properties and `Dataset` values keep the JSON parser's precision
* DAO result-cache keys include the DAO's identity, so a cache shared by several DAOs (an `openDaoCacheScope` cache, or one `DaoCreationOptions.cache`) no longer returns results read through another DAO interface or data source; invalidation by table is unchanged. The process-wide DAO proxy pool is bounded to 4,096 proxies (least recently used evicted with a second chance); evicted proxies keep working. With several type-level `@CacheResult`/`@RefreshCache` annotations, a method uses the first one whose filter matches it
* Dataset extraction (`extractData`, `ResultExtractor.TO_DATASET`, `query()`, `queryByPage`, `streamAllResultSets`, result-set OUT parameters) renames duplicate column labels (`ID_2`, `ID_3`, ...) and names unlabeled columns `column<N>` instead of throwing `IllegalArgumentException`
* Stateful row mappers, consumers and extractors from the `Jdbc` factories and builders re-initialize for a `ResultSet` with a different column layout (checked once per result set), so they can be cached and reused; `BiRowMapper.builder()...to(recordClass)` converts values to the record component types
* Named-parameter bean binding supports nested property paths such as `:address.street` (a null intermediate binds SQL NULL) and reads each repeated name once; `NamedQuery.setLong(String, BigInteger)` closes the query on a binding failure like its siblings
* `AbstractQuery.insert`/`batchInsert` with a custom key extractor return a bean/record key that declares no ID property instead of treating it as a default ID; `JdbcUtil.getOutParameters` rejects an `OutParam` with neither a positive index nor a name
* `CrudReadOps.batchGet`/`count(ids)` match a composite id given as an `EntityId`, a `Map` or an ID bean/record on every declared ID property, as `getOrNull`/`deleteById` do: an id lacking a component, or with a `null` one, matches no row instead of every row agreeing on its present components or, for a `null` component (rendered `IS NULL` before), every row holding `NULL` in a nullable key column (`refresh` no longer fails with `DuplicateResultException` on such a column). `batchGet`/`count(ids)` validate every composite id before de-duplicating (an invalid id could be dropped as a duplicate of a valid one, so its rejection depended on the order) and de-duplicate composite ids by their declared ID properties (two `EntityId`s/`Map`s differing only in keys beyond them, or beans differing in non-ID properties, are one id: they no longer return or count the same row twice across chunk boundaries) and content-equal array ids (e.g. `byte[]`) given in a `Set` or inside `Map` ids; parallel join loads/deletes wait for all tasks when the caller is interrupted
* `JoinInfo.setJoinPropEntities(Collection, Collection)` ignores joined rows whose single-column join key is null
* Table names that can't be rendered without quoting (`JdbcCodeGenerationUtil` DataSource overloads, `DataTransferUtil` table copies) and malformed qualified names (`JdbcUtil.tableExists(DataSource, ...)`) are rejected before a connection is acquired; `JdbcCodeGenerationUtil.generateEntityClass*` validates its configuration before database access; `createTableIfNotExists` rejects a blank DDL
* `DataTransferUtil`: the `importData(dataset, columnNames, ...)` overloads import all columns for an empty `columnNames`, as `importFrom(dataset).columns(emptyList)` does; a copy whose source and target are the same connection, also behind distinct Spring connection proxies (`TransactionAwareDataSourceProxy`), no longer enables MySQL/MariaDB streaming; a `null` or blank `selectSql`/`insertSql` is rejected before a connection is acquired; statements and result sets opened internally are closed as by try-with-resources, so a close failure propagates
* `DBLock` keeps refreshing its locks after an `Error` in a refresh cycle; `SpringApplicationContext` keeps every registered context, so closing a child context falls back to its still-running parent instead of clearing the holder
* `JdbcCodeGenerationUtil.generateEntityClass*` skips primary-key detection when the entity name is not an existing table (fixes "Table not found" on SQLite), and derives a column's Java type from its SQL type when the driver reports `java.lang.Object` (SQLite with no rows or a NULL value)
* The `CannotGetJdbcConnectionException` documentation of the unchecked DAO interfaces states which operations translate a Spring connection-acquisition failure into `UncheckedSQLException`
* An empty serial `Blob`/`Clob` (e.g. from `CachedRowSet`) reads as an empty value; `JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql` treats a MySQL `#{name}` placeholder as a parameter, not a comment
* Improvements and bug fixes
* A participating `SqlTransaction` rolled back inside a Spring `PROPAGATION_NESTED` scope puts back right away only the IDs of the inserts since the newest open savepoint (the nested scope, which can only roll back); the enclosing transaction's earlier inserts keep their IDs until its outcome is known (kept if it handles the nested `UnexpectedRollbackException` and commits, put back when it completes rolled back). Previously every insert of the data source lost its ID at once although the enclosing rows could still commit. The savepoint marks of the rollback-action log hold their savepoint weakly and are purged once it is garbage collected (Spring reports no savepoint release), and a driver whose `Connection.setSavepoint` returns `null` no longer fails Spring's nested-transaction begin with an `IllegalArgumentException` from the synchronization
* Application-generated IDs of a single-statement insert (`insert`, a batch of one) are no longer put back when clearing the statement's parameters or batch, or the SQL log handler, throws an `Error` after the row was inserted (and committed under auto-commit): the execution mark is set inside `JdbcUtil.executeUpdate`/`executeBatch` right after the statement executed, before any cleanup
* Custom `@Query(batch = true)` INSERT of DAO entities: whether a batch holds entities is decided by the declared element type (a wildcard bound such as `Collection<? extends Entity>` included) or its first non-null row (was: its first row), so a batch with a leading `null` row, or an all-null entity batch, is rejected with `IllegalArgumentException` before anything runs instead of inserting all-null rows and leaving the entities' generated IDs unassigned; null rows of non-entity batches are unchanged, and a `null` or empty batch collection still executes nothing. A batch element type bound to an interface the entity class does not implement (e.g. `Collection<? extends Serializable>`) no longer disables the generated-key retrieval of a `void` batch INSERT: a subclass of a non-final entity class may implement it, and such an entity now receives its generated ID (a `Map` parameter or `Map`/`Collection` element type stays a non-entity argument and requests no keys). `CrudDao.batchInsert(entities, batchSize)` reuses its validation pass instead of reading every entity's ID a second time
* `batchGet(ids)`/`count(ids)` of a composite-id DAO reject a batch mixing `EntityId`s with `Map` or id-bean elements with an `IllegalArgumentException` whichever kind comes first (a `Map`/bean following an `EntityId` used to fail with a `ClassCastException`); the messages for a null or empty `EntityId` element name the element of `ids`
* H2: `JdbcUtil.tableExists`/`getColumnNames` find a delimited table in a search-path schema whose name contains a non-ASCII or control character; H2 reports such a name as `U&"..."` with `\XXXX` escapes, which the search-path parser could not read

## 4.9.2
* Naming convention improvements
* Improvements and bug fixes

## 4.9.1
* Naming convention improvements
* Improvements and bug fixes

## 4.9.0
* Naming convention improvements
* Improvements and bug fixes

## 4.8.6
* Naming convention improvements
* Improvements and bug fixes

## 4.8.5
* Naming convention improvements
* Improvements and bug fixes

## 4.8.4
* Naming convention improvements
* Improvements and bug fixes

## 4.8.3
* Naming convention improvements
* Improvements and bug fixes

## 4.8.2
* Naming convention improvements
* Improvements and bug fixes

## 4.8.1

* Prefer `callAsync`/`runAsync`; retain `callAsync`/`runAsync` as deprecated compatibility aliases.
* Prefer `setSqlPerfLogThresholdMillis`/`getSqlPerfLogThresholdMillis`; retain `sqlPerfLogThresholdMillis` as deprecated compatibility aliases.
* Prefer `openDaoCacheScope()` with try-with-resources; deprecate the manual thread-local DAO-cache lifecycle pair.
* Improve Javadocs and unit tests; fix transaction, query lifecycle, DAO validation, and SQL conversion edge cases.

## 4.8.0
* Naming convention improvements
* Improvements and bug fixes

## 4.7.7
* Naming convention improvements
* Improvements and bug fixes

## 4.7.6
* Naming convention improvements
* Improvements and bug fixes

## 4.7.3
* Naming convention improvements
* Improvements and bug fixes

## 4.7.2
* Change <groupId>com.landawn</groupId> to <groupId>com.landawn.abacus</groupId>
* Naming convention improvements
* Improvements and bug fixes

## 4.7.1
* Naming convention improvements
* Improvements and bug fixes

## 4.7.0
* Naming convention improvements
* Improvements and bug fixes

## 4.6.9
* Naming convention improvements
* Improvements and bug fixes

## 4.6.8
* Naming convention improvements
* Improvements and bug fixes

## 4.6.7
* Naming convention improvements
* Improvements and bug fixes

## 4.6.6
* Naming convention improvements
* Improvements and bug fixes

## 4.6.5
* Naming convention improvements
* Improvements and bug fixes

## 4.6.4
* Naming convention improvements
* Improvements and bug fixes

## 4.6.3
* Naming convention improvements
* Improvements and bug fixes

## 4.6.2
* Naming convention improvements
* Improvements and bug fixes

## 4.6.1
* Naming convention improvements
* Improvements and bug fixes

## 4.6.0
* Naming convention improvements
* Improvements and bug fixes

## 4.3.1
* Naming convention improvements
* Improvements and bug fixes

## 4.3.0
* Naming convention improvements
* Improvements and bug fixes

## 4.2.1
* Naming convention improvements
* Improvements and bug fixes

## 4.2.0
* Naming convention improvements
* Improvements and bug fixes

## 4.1.2
* Improvements and bug fixes

## 4.1.1
* Improvements and bug fixes

## 4.1.0
* Improvements and bug fixes

## 4.0.9

* Improve `JdbcCodeGenerationUtil`.

## 4.0.8

* Improve javadoc and add unit tests

## 4.0.7

* Improve javadoc and add unit tests

## 4.0.6

* Improve javadoc and add unit tests

## 4.0.5

* Improve javadoc and add unit tests

## 4.0.4

* Improve javadoc and add unit tests

## 4.0.3

* Improve javadoc and add unit tests

## 4.0.2

* Improve javadoc and add unit tests

## 4.0.1

* Improve javadoc and add unit tests

## 4.0.0

* Improve javadoc and add unit tests

## 3.26.8

* Improve javadoc and add unit tests

## 3.26.7

* Improve javadoc and add unit tests

## 3.26.6

* Improve javadoc and add unit tests

## 3.26.5

* Improve javadoc and add unit tests

## 3.26.3

* Improve javadoc and add unit tests

## 3.26.2

* Improve javadoc and add unit tests

## 3.25.11

* Improve javadoc and add unit tests

## 3.25.1

* Improve javadoc and add unit tests

### 3.25.0
* Replace `@Select/Update/Delete/Insert` with `@Query`.
* Improvements and bug fix.

### 3.10.12

* Improvements and bug fix.

### 3.10.11

* Improvements and bug fix.

### 3.10.10

* Improvements and bug fix.

### 3.10.9

* Improvements and bug fix.

### 3.10.8

* Improvements and bug fix.

### 3.10.7

* Improvements and bug fix.

### 3.10.6

* Improvements and bug fix.

### 3.10.5

* Improvements and bug fix.

### 3.10.4

* Improvements and bug fix.

### 3.10.3

* Improvements and bug fix.

### 3.10.2

* Improvements and bug fix.

### 3.10.1

* Improvements and bug fix.

### 3.10.0

* Improvements and bug fix.

### 3.9.8

* Improvements and bug fix.

### 3.9.7

* Improvements and bug fix.

### 3.9.6

* Refactor `JdbcUtils.exportCsv(...)`.
* Improvements and bug fix.

### 3.9.5

* Refactor `JdbcUtils.exportCsv(...)`.
* Improvements and bug fix.

### 3.9.4

* Improvements and bug fix.

### 3.9.3

* Improvements and bug fix.

### 3.9.2

* Rollback changes in `3.9.0`

### 3.9.0

* Refactory `JdbcUtil`.
* Add `JdbcContext`.
* Improvements and bug fix.

### 3.8.11

* Support `DaoCache`
* Improvements and bug fix.

### 3.8.10

* Support `DaoCache`
* Improvements and bug fix.

### 3.8.9

* Improvements and bug fix.

### 3.8.8

* Improvements and bug fix.

### 3.8.7

* Improvements and bug fix.

### 3.8.6

* Refactoring: `Dao.queryForSingleValue/queryForUniqueValue`.
* Improvements and bug fix.

### 3.8.5

* Improvements and bug fix.

### 3.8.4

* Improvements and bug fix.

### 3.8.3

* Upgrade dependence: `abacus-common:5.6.3`.
* Remove : `JdbcUtil.streamAllResultSets`.
* Rename `JdbcUtil.extractAllResultSets` to `JdbcUtil.streamAllResultSets`.
* Refactoring: `AbstractQuery.streamAllResultSets` and `CallableQuery.queryAllResultsetsAndGetOutParameters`.
* Improvements and bug fix.

### 3.8.2

* Upgrade dependence: `abacus-common:5.6.0`
* Improvements and bug fix.

### 3.8.1

* Improvements and bug fix.

### 3.8.0

* Improve JavaDoc.
* Improvements and bug fix.

### 3.7.13

* Improve JavaDoc.
* Improvements and bug fix.

### 3.7.12

* Improve JavaDoc.
* Improvements and bug fix.

### 3.7.11

* Improvements and bug fix.

### 3.7.10

* Improvements and bug fix.

### 3.7.9

* Improvements and bug fix.

### 3.7.8

* Improvements and bug fix.

### 3.7.7

* Improvements and bug fix.

### 3.7.6

* Improvements and bug fix.

### 3.7.5

* Improvements and bug fix.

### 3.7.4

* Improvements and bug fix.

### 3.7.3

* Improvements and bug fix.

### 3.7.2

* Improvements and bug fix.

### 3.7.1

* Improvements and bug fix.

### 3.7.0

* Improvements and bug fix.

### 3.6.6

* Improvements and bug fix.

### 3.6.5

* Improvements and bug fix.

### 3.6.4

* Improvements and bug fix.

### 3.6.3

* Improvements and bug fix.

### 3.6.2

* Improvements and bug fix.

### 3.6.1

* Improvements and bug fix.

### 3.6.0

* Improvements and bug fix.

### 3.5.22

* Improvements and bug fix.

### 3.5.21

* Improvements and bug fix.

### 3.5.20

* Improvements and bug fix.

### 3.5.19

* Improvements and bug fix.

### 3.5.18

* Improvements and bug fix.

### 3.5.17

* Improvements and bug fix.

### 3.5.16

* Improvements and bug fix.

### 3.5.15

* Improvements and bug fix.

### 3.5.14

* Improvements and bug fix.

### 3.5.13

* Improvements and bug fix.

### 3.5.12

* Improvements and bug fix.

### 3.5.11

* Improvements and bug fix.

### 3.5.10

* Improvements and bug fix.

### 3.5.9

* Improvements and bug fix.

### 3.5.8

* Improvements and bug fix.

### 3.5.7

* Improvements and bug fix.

### 3.5.6

* Improvements and bug fix.

### 3.5.5

* Improvements and bug fix.

### 3.5.4

* Improvements and bug fix.

### 3.5.3

* Improvements and bug fix.

### 3.5.2

* Improvements and bug fix.

### 3.5.1

* Improvements and bug fix.

### 3.5.0

* Improvements and bug fix.

### 3.3.26

* Improvements and bug fix.


### 3.3.25

* Improvements and bug fix.


### 3.3.24

* Improvements and bug fix.


### 3.3.23

* Improvements and bug fix.


### 3.3.22

* Improvements and bug fix.


### 3.3.21

* Improvements and bug fix.


### 3.3.20

* Improvements and bug fix.


### 3.3.19

* Improvements and bug fix.


### 3.3.18

* Improvements and bug fix.


### 3.3.17

* Improvements and bug fix.


### 3.3.16

* Improvements and bug fix.


### 3.3.15

* Improvements and bug fix.


### 3.3.14

* Improvements and bug fix.


### 3.3.13

* Improvements and bug fix.


### 3.3.12

* Add `AbstractQuery.queryThenApply/queryThenAccept/listThenApply`.
* Improvements and bug fix.


### 3.3.11

* Improvements and bug fix.


### 3.3.10

* Improvements and bug fix.


### 3.3.9

* Improvements and bug fix.


### 3.3.8

* Improvements and bug fix.


### 3.3.7

* Improvements and bug fix.


### 3.3.6

* Improvements and bug fix.


### 3.3.5

* Improvements and bug fix.


### 3.3.4

* Improvements and bug fix.


### 3.3.3

* Improvements and bug fix.


### 3.3.2

* Improvements and bug fix.


### 3.3.1

* Improvements and bug fix.


### 3.3.0

* Improvements By SonarLint


### 3.2.23

* Improvements and bug fix.


### 3.2.22

* Improvements and bug fix.


### 3.2.21

* Improvements and bug fix.


### 3.2.20

* Improvements and bug fix.


### 3.2.19

* Improvements and bug fix.


### 3.2.18

* Improvements and bug fix.


### 3.2.17

* Improvements and bug fix.


### 3.2.16

* Improvements and bug fix.


### 3.2.15

* Improvements and bug fix.


### 3.2.14

* Improvements and bug fix.


### 3.2.13

* Improvements and bug fix.


### 3.2.12

* Improvements and bug fix.


### 3.2.11

* Improvements and bug fix.


### 3.2.10

* Improvements and bug fix.


### 3.2.9

* Add `PrefixFieldMapping`.
* Improvements and bug fix.


### 3.2.8

* Improvements and bug fix.


### 3.2.7

* Improvements and bug fix.


### 3.2.6

* Improvements and bug fix.


### 3.2.5

* Improvements and bug fix.


### 3.2.4

* Improvements and bug fix.


### 3.2.3

* Improvements and bug fix.


### 3.2.2

* Improvements and bug fix.


### 3.2.1

* Improvements and bug fix.


### 3.2.0

* Improvements and bug fix.


### 3.1.9

* Improvements and bug fix.


### 3.1.8

* Improvements and bug fix.


### 3.1.7

* Improvements and bug fix.


### 3.1.6

* Improvements and bug fix.


### 3.1.5

* Improvements and bug fix.


### 3.1

* Improvements and bug fix.


### 2.9

* Improvements and bug fix.


### 2.8.13

* Improvements and bug fix.


### 2.8.12

* Improvements and bug fix.


### 2.8.11

* Improvements and bug fix.


### 2.8.10

* Improvements and bug fix.


### 2.8.9

* Improvements and bug fix.


### 2.8.8

* Support `BindList`.
* Improvements and bug fix.


### 2.8.7

* Support `Record`.
* Improvements and bug fix.


### 2.8.6

* Support `Record`.
* Improvements and bug fix.


### 2.8.5

* Improvements and bug fix.


### 2.8.4

* Improvements and bug fix.


### 2.8.3

* Create `abacus-cache`. 
* Create `abacus-query`.
* Improvements and bug fix.


### 2.8.2

* Improvements and bug fix.


### 2.8.1

* Improvements and bug fix.


### 2.8.0

* Improvements and bug fix.


### 2.7.12

* Improvements and bug fix.


### 2.7.11

* Add `JdbcUtil.generateEntityClass`.

* Improvements and bug fix.


### 2.7.10

* Improvements and bug fix.


### 2.7.9

* Improvements and bug fix.


### 2.7.8

* Improvements and bug fix.


### 2.7.6

* Improvements and bug fix.


### 2.7.5

* Improvements and bug fix.


### 2.7.4

* Improvements and bug fix.


### 2.7.3

* Improvements and bug fix.


### 2.7.2

* Improvements and bug fix.


### 2.7.1

* Refactoring `JdbcUtils` and move `CSVUtil` to project abacus-common.
* Improvements and bug fix.


### 2.7.0

* Improvements and bug fix.


### 2.6.12

* Improvements and bug fix.


### 2.6.11

* Improvements and bug fix.


### 2.6.10

* Improvements and bug fix.


### 2.6.9

* A new release.


### 2.6.8

* Improvements and bug fix.


### 2.6.7

* Improvements and bug fix.


### 2.6.6

* Improvements and bug fix.


### 2.6.5

* Improvements and bug fix.


### 2.6.4

* Improvements and bug fix.


### 2.6.3

* Improvements and bug fix.


### 2.6.2

* Improvements and bug fix.


### 2.6.1

* Improvements and bug fix.


### 2.6.0

* Improvements and bug fix.


### 2.5.12

* Improvements and bug fix.


### 2.5.11

* Improvements and bug fix.


### 2.5.10

* Improvements and bug fix.


### 2.5.9

* Improvements and bug fix.


### 2.5.8

* Improvements and bug fix.


### 2.5.7

* Improvements and bug fix.


### 2.5.6

* Improvements and bug fix.


### 2.5.5

* Improvements and bug fix.


### 2.5.4

* Improvements and bug fix.


### 2.5.3

* Refactoring `SqlBuilder`.
* Improvements and bug fix.


### 2.5.2

* Improvements and bug fix.


### 2.5.1

* Improvements and bug fix.


### 2.5

* Improvements and bug fix.


### 2.4

* Improvements and bug fix.


### 2.3

* Improvements and bug fix.


### 2.2

* Add `CSVUtil`.
* Improvements and bug fix.


### 2.1

* Add `UncheckedDao`.
* Improvements and bug fix.


### 2.0

* Remove `SqlExecutor/Mapper`.
* Remove `DataSource` and the package.
* Improvements and bug fix.


### 1.20.18

* Improvements and bug fix.


### 1.20.17

* Remove `PreparedQuery.listToMap`.
* Improvements and bug fix.


### 1.20.16

* Improvements and bug fix.


### 1.20.15

* Improvements and bug fix.


### 1.20.14

* Improvements and bug fix.


### 1.20.13

* Improvements and bug fix.


### 1.20.12

* Improvements and bug fix.


### 1.20.11

* Improvements and bug fix.


### 1.20.10

* Support `Dao.Define`.
* Improvements and bug fix.


### 1.20.9

* Improvements and bug fix.


### 1.20.8

* Improvements and bug fix.


### 1.20.7

* Improvements and bug fix.


### 1.20.6

* Improvements and bug fix.


### 1.20.5

* Add: `CrudDaoL`.
* Improvements and bug fix.


### 1.20.4

* Refactoring: `CrudDao.get(selectPropNames, ID)` to `CrudDao.get(ID, selectPropNames)`.
* Improvements and bug fix.


### 1.20.3

* Improvements and bug fix.


### 1.20.2

* Improvements and bug fix.


### 1.20.1

* Rename `NamedSQL` to `ParsedSql`.
* Improvements and bug fix.


### 1.20

* Improvements and bug fix.


### 1.10.9

* Rename `asyncApply/Accept` to `callAsync/Run`.
* Support Dao cache.
* Improvements and bug fix.


### 1.10.8

* Improvements and bug fix.


### 1.10.7

* Move `JdbcUtil.FetchDirection` to `com.landawn.abacus.util.FetchDirection`.
* Improvements and bug fix.


### 1.10.6

* Rename `Dao.saveAll` to `Dao.batchSave`.
* Refactoring: change `delete(entity, deleteAllJoinEntities)` to `delete(entity, onDeleteAction)`.
* Improvements and bug fix.


### 1.10.5

* Supports `@Handler`.
* Improvements and bug fix.


### 1.10.4

* Supports `@OutParameter`.
* Improvements and bug fix.


### 1.10.3

* Supports `@PerfLog`.
* Improvements and bug fix.


### 1.10.2

* Supports `Transactional.Propagation`.
* Improvements and bug fix.


### 1.10.1

* Supports `@Sql/@Transactional`.
* Improvements and bug fix.


### 1.10.0

* Add `JdbcUtil.setLogSQL/logSQLPerfAt`.
* Add `PreparedQuery.listToMap`.
* Add `CrudDao.get(id, includeAllJoinEntities)./delete(entity, deleteAllJoinEntities)`.
* Improvements and bug fix.


### 1.10

* Supports `batchInsert/Update/Delete` by annotated SQL in `Dao` interface.
* Improvements and bug fix.


### 1.9.23

* Improvements and bug fix.


### 1.9.22

* Improvements and bug fix.


### 1.9.21

* Improvements and bug fix.


### 1.9.20

* Improvements and bug fix.


### 1.9.19

* Improvements and bug fix.


### 1.9.18

* Improvements and bug fix.


### 1.9.17

* Remove `AsyncMapper`.
* Add `BasicDao/Mapper.loadJoinEntities/loadJoinEntitiesIfAbsent`.
* Improvements and bug fix.


### 1.9.16

* Improvements and bug fix.


### 1.9.15

* Improvements and bug fix.


### 1.9.14

* Improvements and bug fix.


### 1.9.13

* Improvements and bug fix.


### 1.9.12

* Improvements and bug fix.


### 1.9.11

* Improvements and bug fix.


### 1.9.10

* Improvements and bug fix.


### 1.9.9

* Remove parameter `startParameterIndex` from `JdbcUtil.PreparedQuery.setParameters(..., parameters...)`.
* Improvements and bug fix.


### 1.9.8

* Improvements and bug fix.


### 1.9.7

* Improvements and bug fix.


### 1.9.6

* Add `Dao.batchDeleteByIds`.
* Rename `SqlExecutor.w` to `SqlExecutor.create`.
* Improvements and bug fix.


### 1.9.5

* Add `Dao.batchGet`.
* Improvements and bug fix.


### 1.9.4

* Add `Dao.findFirst/list/stream(..., rowMapper)`.
* Improvements and bug fix.


### 1.9.3

* Improvements and bug fix.


### 1.9.2

* Improvements and bug fix.


### 1.9.1

* Third release.


### 1.9.0

* Second release.


### 0.0.1-SNAPSHOT

* First release.
