# Change Log

All notable changes to this project will be documented in this file. This change log follows the conventions of [keepachangelog.com](http://keepachangelog.com/).

A note on this project's release history, because the version numbers below do
not mean what they usually mean. Until 0.3.0 there was never a published
versioned release. Every artifact ChronDB ever shipped went to a single rolling
`latest` prerelease, as a `-dev.<sha>` version. `v0.2.2` is a git tag with no
release behind it, and 0.2.1 and 0.2.3 were in-flight version bumps that nobody
could install. The sections for those versions are here because the work is real
and worth reading, not because you could ever have run them.

0.3.0 is the first release of this project you can install by version.

## [0.3.1] - 2026-12-01

### Fixed

- Opening a store finishes. Index population writes one Lucene commit instead
  of one per document, and no longer reopens a `DirectoryReader` per document
  without closing the previous one. That reader leak made the pass quadratic in
  document count: on a store of 21.013 documents it wrote 2.133 Lucene segments
  a minute, grew the index from 98 MB to 332 MB across 58.629 files, and never
  finished, so `open` never returned and the service never bound its port. The
  same store now rebuilds in 1,3 s into 5 files.
- Index population replaces the index rather than updating it document by
  document, so a document deleted from storage no longer stays in the index
  forever.
- `CHRONDB_DB_LOGS=1` turns logging on in the shared library again. The flag
  was read when the namespace loaded, and under GraalVM native-image that is
  when the image is built, so the dylib shipped with the build machine's answer
  baked in and nothing in the caller's environment could change it. The read
  now waits for the first library call. This is what made the failure above so
  expensive to find: the error told the caller to go check the ChronDB log,
  while no value anyone could set would write one.
- A failed `create-lucene-index` closes the `Directory` it opened. Each failed
  open used to leak a file handle, and a caller that retried leaked one per
  attempt.
- A second process on the same index path is now reported as what it is. Lucene
  allows one writer per index, and that failure used to surface as "check that
  the paths are valid and writable", which points at permissions.
- The above-ceiling vacuum warning named `chrondb vacuum <path>`, a command no
  ChronDB CLI has ever had. It now names `git --git-dir=<path> gc --no-prune`,
  which is what the automatic pass does.
- The Rust binding stopped reusing a stale native library. It decided whether to
  download by checking only that a file existed, so raising the `chrondb`
  dependency kept loading whatever was already in `~/.chrondb/lib`. An install
  now records the version and platform it wrote, and a cache that does not match
  the crate is replaced. A `CHRONDB_LIB_DIR` the operator set is left alone, and
  a `-dev` build is always refreshed because the rolling `latest` release moves
  under a fixed label.
- The Rust binding no longer reinstalls the leftovers of an interrupted
  download. The extraction directory is cleared before use, and the archive's
  nested layout is preferred over a file sitting at the extraction root, which
  used to win and be reinstalled under a "Library installed successfully!"
  message. The build script, which handled only the nested layout and copied
  nothing for a flat archive while reporting success, now handles both and fails
  loudly when the library does not land.

### Changed

- `ensure-index-populated` returns `{:status :populated :indexed n}` and
  rebuilds unconditionally. An earlier attempt at this release recorded the
  storage head in a Lucene commit and skipped a pass whose head still matched,
  but opening a store writes to it, so by the next open the head had already
  moved past the marker and the skip never happened once. It cost a
  `SegmentInfos` read on the open path that broke the GraalVM native library
  outright, where the call surfaced as an `Error` rather than an `Exception` and
  took every `open` down with it. A store large enough for the rebuild to hurt
  wants incremental indexing from the git diff, not a marker.
- `docs/operations.md` and `docs/troubleshooting.md` no longer document
  `--command compact` or `--command remove-branch`. No `--command` option has
  ever existed. The compaction guidance also dropped `git gc --aggressive`,
  which prunes unreachable objects and therefore discards history on a ChronDB
  store.

## [0.3.0] - 2026-12-01

The first published versioned release. Everything in the sections below it
shipped only as a rolling prerelease, so a reader coming from an installed
version is reading all of it for the first time.

### Added

- `vacuum` and `vacuum_stats`, which repack a store's loose git objects into a
  packfile and report whether it needs it. Exposed as the `chrondb_vacuum` and
  `chrondb_vacuum_stats` native entry points, as `lib-vacuum` and
  `lib-vacuum-stats` in Clojure, and as `ChronDB::vacuum()` and
  `ChronDB::vacuum_stats()` in the Rust binding. Vacuum deletes nothing, because
  pruning is disarmed on every call, so unreachable objects survive it. The
  round trip is verified against the published library: twenty documents written,
  repacked from 165 loose objects to zero in two packs, and read back identical.
- `chrondb.vacuum.mode` and `chrondb.vacuum.ceiling` repository settings. The
  mode defaults to `off`, so no store repacks itself until an operator asks for
  it. Above the ceiling the automatic path refuses and logs the command to run by
  hand, rather than blocking a store open for minutes.
- `clean-stale-gc-lock`, which removes an orphaned JGit `gc.pid`. Lock cleanup
  matched only `*.lock`, so a `gc.pid` left behind by a killed process blocked
  every later repack for JGit's twelve-hour expiry.
- `export-to-directory`, which materializes a branch's documents as ordinary JSON
  files on disk. ChronDB stores everything in a bare repository, so there was no
  working tree to look at. It takes a branch or an explicit commit, a path prefix
  filter, pretty or raw JSON, an overwrite guard and optional decoding of encoded
  paths back to their original form, and writes a `.chrondb-export.json` manifest
  recording the branch, commit and file count.
- Backup, restore and git-bundle snapshots reachable from the language bindings
  instead of only from the Clojure CLI, through the new `chrondb_export`,
  `chrondb_create_backup`, `chrondb_restore_backup`, `chrondb_export_snapshot`
  and `chrondb_import_snapshot` entry points. They surface as
  `export_to_directory`, `create_backup`, `restore_backup`, `export_snapshot` and
  `import_snapshot` in Rust, UniFFI, Python, Ruby and Node, and `create_backup`
  takes a `format` option including `bundle`.
- Dart and Go bindings, over `dart:ffi` and cgo, with the same surface as the
  other languages: put, get, delete, list by prefix, list by table, history,
  query, SQL execute, remote setup, push, pull, fetch, remote status, plus export
  and backup.
- Swift (SwiftPM) and Kotlin (Gradle) bindings. Kotlin runs on the JVM, calling
  `clojure.java.api` against the ChronDB uberjar, rather than calling a GraalVM
  native image that re-embeds a JVM anyway.
- Swift, Kotlin, Dart and Go download `libchrondb` from GitHub Releases into
  `~/.chrondb/lib` when it is not found locally, as the Rust SDK already did, so
  none of them needs the library installed up front.
- A `docker-compose.yml` at the repository root, plus deployment, security and
  troubleshooting guides and a Lucene indexing reference under `docs/`.
  `docs/protocols.md` was rewritten to cover the REST endpoints, Redis commands
  and SQL features it was missing.

### Changed

- The embedded HTTP server runs on Jetty 12 instead of Jetty 9.4, through ring
  1.15.5, because Jetty 9.4 is out of community support. Clojure moves to 1.12.6
  and JGit to 7.8 in the same pass.
- The Node binding's `napi` and `napi-derive` move to 3, which raises the Node
  ABI floor for the published npm package. `ureq` moves to 3, `libloading` to
  0.9, `dirs` to 7 and `uniffi` to 0.32.
- The native image loads `lucene-analysis-common` 9.12.3 instead of the
  pre-rename `lucene-analyzers-common` 8.11.2 artifact, which was being resolved
  next to `lucene-core` 9.12.3. `SimpleAnalyzer` was coming from an 8.x jar
  compiled against a different core.
- Prerelease packages are versioned from the `VERSION` file with a commit-SHA dev
  suffix instead of the CI run number, so the same commit always produces the
  same version, and the Python wheel converts that to a PEP 440 `.devN`.
- `bindings/rust`, `bindings/uniffi` and `bindings/node` declared `0.2.1` while
  the project was at `0.2.3`, and the npm tarball shipped under that number. All
  three now follow `VERSION`.

### Fixed

- A missing symbol in the native library no longer fails the whole library load.
  The eleven symbols that every published `libchrondb` exports stay mandatory.
  Anything added after them resolves per call and reports itself unavailable with
  the symbol's name. A cached `~/.chrondb/lib/libchrondb.dylib` is never
  refreshed once it exists, so an older one used to take down `put`, `get` and
  `query`, not only the feature it was missing.
- A lock held by a live process is no longer removed for looking stale. The OS
  lock is now the ground truth about whether the owner is still alive, and the
  timeout only decides when nothing holds the file.
- `gc.pruneexpire` is no longer written to the repository config. JGit cannot
  represent the value `never` and throws `ArithmeticException: long overflow` out
  of `GC.getExpireDate`, which broke every caller of a bare `.gc()`, the backup
  archive path included.
- Known CVEs in the dependency tree are gone: Jetty 9.4 to Jetty 12 via ring
  1.15.5 (CVE-2026-2332, request smuggling), Clojure 1.12.6 (CVE-2024-22871),
  JGit 7.8 (CVE-2025-4949), and commons-fileupload 1.5 with commons-io 2.11
  replaced by commons-fileupload2 and commons-io 2.21.
- The GraalVM shared library and native binary build and run again after the
  Jetty, Lucene and JGit upgrades. Opening a repository threw
  `Enumerated values of type ... not available`, because JGit 7 added config
  enums that reflection did not know about, so every enum class in the JGit jar
  is now registered. Initializing Jetty 12's `Server` at build time put a
  `ThreadIdPool` in the image heap and native-image refused to build, so Jetty
  classes initialize at run time. Lucene 9.12's `madvise` lookup through the
  Foreign Function API cannot be compiled by GraalVM 21, so it is substituted out
  and Lucene falls back to the MappedByteBuffer provider.
- The Rust binding installs the macOS aarch64 release again. Those tarballs ship
  `libchrondb.dylib` and the headers flat at the root rather than nested under
  `lib/` and `include/`, so the installer reported
  `Archive did not contain expected directory structure` and left a
  `.tmp-extract-runtime` directory behind on every attempt.
- Export cannot write outside its target directory. A document path decoding to
  `..`, an absolute path or a Windows drive path is rejected, and target-directory
  validation catches a path that is not a directory and a `mkdirs` that fails.
- The Node binding's export and backup methods were defined outside the class
  body, so they did not exist on the object at runtime.
- The release pipeline stopped shipping broken artifacts. The Python wheel was
  published at 0.01MB with no native libraries, the Rust tarball was silently
  dropped, two workflows both published to crates.io, PyPI, RubyGems and npm on
  every push to main with different run numbers so one commit produced duplicate
  versions, the Rust crate published as `-dev.22` because it read a `VERSION`
  file that does not exist under `bindings/rust/`, the Python wheel ignored the
  computed prerelease version and PyPI rejected it as already existing, and
  prerelease assets were named with the full dev version so the Rust binding's
  auto-download hit a 404 instead of `latest`.
- macOS release and binding jobs run again. Every job on the retired `macos-14`
  label was cancelled in about a second with
  `The configuration 'macos-14-arm64-us-default' is not supported`, and the jobs
  depending on them were skipped, so no new `latest` binaries or bindings had
  shipped since 2026-11-15.
- The Dart binding compiles again. `Utf8` moved from `dart:ffi` to the `ffi`
  package in Dart 3 and the import was missing. The auto-download curl calls also
  take a 60 second timeout instead of hanging.
- The Go binding compiles under cgo. The GraalVM isolate handles were declared as
  `typedef void`, which cgo rejects, and they are opaque structs now.

### Breaking

- Prebuilt macOS artifacts require macOS 15 arm64. The published Python wheel is
  tagged `macosx_15_0_arm64`, so pip on macOS 14 no longer matches it, and the
  published dylib will not load there. Nothing pins
  `MACOSX_DEPLOYMENT_TARGET`, so this followed from moving off the retired
  `macos-14` runner.
- The embedded HTTP server is Jetty 12, not Jetty 9.4. Server configuration and
  behavior that depended on the Jetty 9 adapter no longer applies.
- The Kotlin binding no longer calls the native library. It needs a JVM and the
  ChronDB uberjar on the classpath, and `openWithIdleTimeout` is gone, since the
  idle timeout was a GraalVM isolate concept.

## [0.2.2] - 2026-04-01

Tagged, never published as a release.

### Added

- Open a database with a single directory path. `lib_open_path` was added to the
  shared library and every binding takes it: `ChronDB("/tmp/mydb")` in Python and
  Ruby, `new ChronDB(dbPath)` in Node.js, `ChronDB::open_path` in Rust, and the
  single-path constructor in Kotlin and Swift. The index is created inside that
  directory instead of being passed as a second path.
- Run SQL in-process without a server. `lib_execute_sql` surfaces as
  `execute_sql` in Rust and UniFFI and `execute` in Node.js and Ruby, returning a
  typed JSON result: `select` with columns, rows and count, `insert`, `update` and
  `delete` with an affected count, plus `show-tables`, `create-table` and
  `drop-table`.
- A standalone CLI that opens a database directly, with no server process.
  `clojure -M:local ./mydb` starts an interactive shell,
  `clojure -M:local ./mydb "SELECT * FROM users"` runs one statement, and `get`,
  `put` and `delete` work as key/value commands. SELECT prints an ASCII table
  with a row count, and `-b/--branch` picks the branch.
- Ruby and Node.js bindings. Ruby is generated through UniFFI and ships as a gem
  (`ChronDB::Client`, keyword `branch:` arguments), Node.js is built with NAPI-RS
  and ships TypeScript declarations. Both delegate to the Rust SDK, so idle
  timeout, lock cleanup and the shared isolate behave the same in every language.
- An idle timeout for the GraalVM isolate, so a long-running process stops paying
  for an idle database. Rust gets
  `ChronDB::builder(data, index).idle_timeout(Duration)`, Python
  `ChronDB(path, idle_timeout=120)`, Ruby `idle_timeout:`, Node.js
  `{ idleTimeout }` and UniFFI `open_with_idle_timeout`. The isolate is suspended
  after the timeout and reopened transparently on the next call, and
  `ChronDB::open()` keeps the old always-on behavior.
- Remote git operations from embedded use: `setup_remote`, `push`, `pull`, `fetch`
  and `remote_status`, through the Clojure library, the Java entry points, the
  Rust SDK and UniFFI, so Rust, Python, Ruby, Kotlin and Swift callers can
  replicate to a git remote instead of being limited to local storage. Each
  returns a JSON result carrying a status, so a skipped push or a conflict can be
  handled by the caller. The Node.js binding was not included.
- A best-practices guide for the FFI bindings under `docs/bindings/`, covering
  handle lifetime, idle timeout and error handling.

### Changed

- SELECT through the embedded SQL API returns at most 10,000 rows. Larger tables
  used to be read entirely into memory and could exhaust the heap.
- The Python package is a thin wrapper over UniFFI-generated code and loads
  `libchrondb_uniffi` instead of calling `libchrondb` through ctypes.
  `chrondb.ChronDB` keeps its method names and gains `ChronDBError` and
  `DocumentNotFoundError` as exported exception types.
- Passing a separate data path and index path is deprecated in every binding. It
  still works and now warns (`DeprecationWarning` in Python, `@deprecated` on the
  Node.js overload).
- The repository moved from github.com/moclojer/chrondb to
  github.com/avelino/chrondb.
- The version lives in a single root `VERSION` file, read by the Clojure build,
  the Python project and the Ruby gemspec, and checked against the git tag by the
  release workflows.

### Fixed

- A database with an idle timeout could hang forever on shutdown. When the
  isolate was suspended and reopening failed, the Shutdown command was discarded
  and the worker loop never exited, so `drop()` blocked.
- Shutdown could take up to 32 seconds while the reopen backoff slept, long
  enough to blow past a Kubernetes termination grace period. The worker now waits
  with `recv_timeout`.
- A Lucene `write.lock` left behind when the isolate was suspended blocked every
  later reopen.
- A zero or very small idle timeout spun the worker's check loop at full CPU. The
  check interval is clamped between 1 and 30 seconds.
- `idleTimeout: 0` was silently ignored in the Node.js binding because of a
  truthy check, so the isolate stayed resident.
- Remote git operations failed in the native shared library. JGit's `URIish`,
  `RemoteAddCommand`, `PushCommand`, `FetchCommand`, `RefSpec` and
  `RemoteRefUpdate` were not registered for GraalVM reflection, so push, fetch and
  remote setup threw in a native image build.
- The `branch` argument was ignored by the embedded SQL path, so a query asking
  for a branch read from the default one.
- DELETE through the embedded SQL API reported one affected row no matter what
  happened, hiding failures, because the SQL delete handler writes errors to a
  stream instead of raising. It now checks whether the document exists before and
  after and returns an accurate count.
- The Ruby binding raised a missing-constant error on every failure path, because
  it referenced the top-level `::ChronDbError` while UniFFI generates the error
  inside the `Chrondb` module.
- Python and Ruby imports failed because the wrappers used `ChronDB` and
  `ChronDBError` while UniFFI generates `ChronDb` and `ChronDbError`.
- The Ruby gem did not declare its `ffi` runtime dependency, so it failed to load
  after a clean install.
- The Python package shipped the UniFFI shared library in a `lib/` subdirectory,
  where the generated code does not look for it.
- `put` in the local CLI accepted malformed JSON without complaining.
- Prerelease packages were published to crates.io as `0.0.0-dev.N` instead of the
  real version, and non-Python prereleases could ship with a version different
  from Python's because only the Python step rewrote `VERSION`.

### Removed

- The hand-written ctypes Python binding, `chrondb.client` and `chrondb._ffi`,
  with its reference-counted shared-isolate helpers and the explicit `close()`
  method.

### Breaking

- Python: `chrondb.client` and `chrondb._ffi` no longer exist. Code importing
  `from chrondb.client import ChronDB` must use `from chrondb import ChronDB`.
- Python: `ChronDB.close()` was removed. Cleanup happens through the context
  manager or when the object is dropped.
- Python: the package requires `libchrondb_uniffi` next to the generated module
  instead of `libchrondb` loaded via ctypes, so a deployment that shipped the old
  library by hand stops working.

## Earlier history, up to 2026-01-28

The work that built ChronDB, from the first JGit commit in 2019 to the cut of the
rolling `latest` tag. It has no version number because none was ever published
for it.

### Added

- Git-backed document storage. Each document is one JSON file in a per-table
  directory of a git repository, and every write produces a commit. Document IDs
  are encoded so any ID is a legal path (`:` becomes `_COLON_`, `/` becomes
  `_SLASH_`, and so on), and a `table:id` ID is stored at
  `<table>/<table:id>.json`.
- Branch-qualified storage on every operation, which is how a SQL schema name
  maps onto a git branch and gives tenant isolation without a second database.
  The `public` schema maps to `main`.
- Time travel over the history. `get-document-history` returns every commit that
  touched a document with its hash, author, timestamp and message plus the body
  as it was then, `get-document-at-commit` reads one version, and
  `restore-document-version` writes an old version back as a new commit. From
  SQL: `chrondb_history(table, id)`, `chrondb_at(table, id, commit)` and
  `chrondb_diff(table, id, commit1, commit2)`, which reports which fields were
  added, removed or changed between two versions.
- A persistent Lucene full-text index on disk. Fields named `name`,
  `description`, `content`, `text`, `location` or ending in `_fts` get a
  dedicated FTS analyzer, and PostgreSQL `to_tsquery` syntax is accepted and
  translated into a Lucene query. From SQL, written either as
  `WHERE field @@ to_tsquery('term')` or as `FTS_MATCH(field, query)`, and
  combinable with other conditions using AND and OR.
- One AST query planner behind every protocol. `search-query` takes the clauses
  `match-all`, `term`, `wildcard`, `fts`, `range`, `exists`, `missing` and
  `boolean`, plus sort fields and limit and offset, and returns
  `{:ids [...] :total n :limit l :offset o}`. REST, Redis, SQL and the CLI share
  it, so the four protocols return the same rows for the same query, and search
  takes the same parameters everywhere: `q`, `query`,
  `sort=field:asc,other:desc`, `limit`, `offset`, `branch`, and `after` or
  `cursor` for base64 keyset pagination.
- A PostgreSQL wire protocol v3 server on port 5432, so psql and any
  PostgreSQL-compatible client or driver connects to ChronDB directly, including
  the startup and authentication handshake. It prints a NOTICE on connect
  identifying itself as ChronDB, so a session confirms what it is attached to.
  `--disable-sql` turns it off.
- SELECT with WHERE, ORDER BY, LIMIT and GROUP BY, column aliases, `SELECT *`,
  and the aggregates count, `count(*)`, sum, avg, min and max. INNER JOIN and
  LEFT JOIN with `ON table.field = table.field`, where joined columns are
  prefixed by their table so identically named fields from the two sides do not
  overwrite each other. The `IN`, `NOT IN`, `BETWEEN`, `IS NULL` and
  `IS NOT NULL` operators, which the parser used to skip with a warning, so
  ORM-generated queries returned the wrong rows without reporting an error.
- DDL over git-versioned schemas: `CREATE TABLE` with PRIMARY KEY, NOT NULL,
  UNIQUE and DEFAULT column constraints, `DROP TABLE`, `SHOW TABLES`,
  `SHOW SCHEMAS` and `DESCRIBE`, plus `IF NOT EXISTS` and `IF EXISTS`. Table
  definitions are stored as JSON under `_schema/` and versioned like any other
  document, and a table without a declared schema keeps working, with its shape
  inferred from the documents.
- Branch management through the SQL connection: `chrondb_branch_list()`,
  `chrondb_branch_create(name)`, `chrondb_branch_checkout(name)` and
  `chrondb_branch_merge(source, target)`. They had been documented for a while
  without being implemented.
- A Redis protocol server speaking RESP on port 6379, so any Redis client can
  talk to ChronDB: strings (GET, SET, SETEX, SETNX, DEL, EXISTS), hashes (HSET,
  HGET, HMSET, HMGET, HGETALL), lists (LPUSH, RPUSH, LRANGE, LPOP, RPOP, LLEN),
  sets (SADD, SMEMBERS, SISMEMBER, SREM), sorted sets (ZADD, ZRANGE, ZRANK,
  ZSCORE, ZREM), plus PING, ECHO, INFO, COMMAND and SEARCH / FT.SEARCH.
- A REST API on port 3000 for the whole document lifecycle: POST
  `/api/v1/save` and `/api/v1/put`, GET `/api/v1/get/:id`, DELETE
  `/api/v1/delete/:id`, GET `/api/v1/get/:id/history` and `/api/v1/history/:id`,
  GET `/api/v1/export` and `/api/v1/documents` for bulk export, POST
  `/api/v1/documents/import` for bulk import, POST `/api/v1/verify` to check
  repository integrity, and GET `/api/v1/info` with POST `/api/v1/init`.
- Optional JSON Schema validation per namespace, in strict mode (rejects the
  write), warning mode (logs and allows) or disabled. Schemas live in git at
  `_schema/validation/{namespace}.json`, so their own history is versioned, and
  Draft-07, 2019-09 and 2020-12 are supported. Reachable from REST
  (GET, PUT and DELETE `/api/v1/schemas/validation/:namespace`, plus `/history`
  and `/validate`), from Redis (SCHEMA.SET, SCHEMA.GET, SCHEMA.DEL, SCHEMA.LIST,
  SCHEMA.VALIDATE) and from SQL DDL
  (`CREATE VALIDATION SCHEMA FOR <namespace> AS '<json>' MODE strict|warning`,
  `DROP VALIDATION SCHEMA`, `SHOW VALIDATION SCHEMA FOR <namespace>`,
  `SHOW VALIDATION SCHEMAS`).
- Transaction metadata as git notes. Every commit carries a JSON note under
  `refs/notes/chrondb` holding a `tx_id`, the originating protocol, the user,
  semantic flags (`bulk-load`, `migration`, `rollback`) and client metadata.
  REST callers set them per request with the `X-Chrondb-Origin`,
  `X-Chrondb-User`, `X-Chrondb-Flags` and `X-Request-Id` headers, or the matching
  query parameters, so an external request id traces to the commit that served
  it. The note is readable with plain `git notes show`, and a commit whose note
  cannot be attached has its ref update rolled back, so no commit exists without
  one.
- A `chrondb` CLI driving a running instance over REST: init, info, get, put,
  history, tail-history (polls a document's history), delete, export, import,
  verify and search, targeted with `--host`, `--port`, `--scheme`, `--base-url`,
  `--timeout` and `--token`.
- Backup and restore from the CLI and over REST. Full snapshots are tar or tar.gz
  archives with a `manifest.json` recording type, branch and timestamp, taken
  after a `git gc`. Incremental snapshots are `git bundle` files holding only
  new commits and refs, verifiable before being applied. The CLI commands are
  `backup`, `restore`, `export-snapshot` (with `--refs`), `import-snapshot`,
  `schedule` (`--mode full|incremental`, `--interval`, `--output-dir`,
  `--base-commit`, `--retention`), `cancel-schedule` and `list-schedules`, and the
  same operations are POST `/api/v1/backup`, POST `/api/v1/restore` (multipart)
  and POST `/api/v1/export`. The scheduler enforces a retention count by deleting
  the oldest archives.
- Remote git sync. Setting `:remote-url` clones on first start, fetches on
  startup (`:pull-on-start`) and pushes after each write (`:push-enabled`), with
  the notes ref pushed alongside (`:push-notes`). A batch mode groups many writes
  into one push, and `git@` URLs work over SSH with a configurable `:ssh-dir`.
- An EDN configuration file covering git committer name and email, default
  branch, commit signing, the storage data directory, and logging level, output
  and file, with `config.example.edn` documenting the keys.
- Kubernetes-ready endpoints: GET `/healthz` for liveness, `/readyz` for
  readiness and `/startupz` for startup, each returning 503 until the storage,
  index, disk-space and memory checks pass, GET `/health` for the full report, and
  GET `/metrics` in Prometheus text format covering write latency, throughput and
  OCC conflict counts.
- `chrondb server` takes the HTTP, Redis and SQL ports as positional arguments
  and accepts `--disable-rest`, `--disable-redis` and `--disable-sql`, so one
  protocol can run per process.
- ChronDB embeddable from outside the JVM. The core is exposed as a C shared
  library (`libchrondb.dylib`, `libchrondb.so`) built with GraalVM
  `native-image --shared`, with the entry points `chrondb_open`, `chrondb_close`,
  `chrondb_put`, `chrondb_get`, `chrondb_delete`, `chrondb_list_by_prefix`,
  `chrondb_list_by_table`, `chrondb_history`, `chrondb_query`,
  `chrondb_free_string` and `chrondb_last_error`. Documents cross the boundary as
  JSON strings, every call takes a GraalVM isolate thread and a handle from
  `chrondb_open`, and `NULL` as the branch means the default branch.
- A Rust binding. `ChronDB::open(data_path, index_path)` returns a handle with
  `put`, `get`, `delete`, `list_by_prefix`, `list_by_table`, `history`, `query`
  and `last_error`, taking and returning `serde_json::Value` with the branch as
  `Option<&str>`. The handle is `Send` and `Sync` and frees its native resources
  on drop.
- A Python binding for 3.8 and up. `ChronDB(data_path, index_path)` works as a
  context manager and exposes `put`, `get`, `delete`, `list_by_prefix`,
  `list_by_table`, `history` and `query` over plain dicts and lists, raising
  `DocumentNotFoundError` when a document is missing and `ChronDBError`
  otherwise.
- The Rust binding downloads and installs the native library on first use at
  runtime, into `~/.chrondb/lib/`, instead of needing it present at compile time,
  so a binary built on one machine and shipped without the library sets itself up
  on the target.
- Native binaries built with GraalVM for macOS and Linux, and a published Docker
  image. A workflow builds from the project Dockerfile and pushes `latest` to the
  GitHub Container Registry on every push to main, which is how you run ChronDB
  without a GraalVM toolchain. The image exposes 3000, 6379 and 5432.
- Numeric values are indexed as `LongPoint` and `DoublePoint` with matching doc
  values, so `WHERE qty > 100` and `ORDER BY price` compare numerically.

### Changed

- Writes no longer go through a working-tree checkout. The tree is built in
  memory and the branch ref is updated directly, so ChronDB runs against a bare
  repository, leaves no checked-out files on disk, and concurrent writes to
  different branches do not fight over one working copy.
- `chrondb server` runs on durable storage by default: writes go through a
  write-ahead log that replays on startup after a crash, with optimistic
  concurrency control that detects a conflicting version and retries with
  exponential backoff, and a two-phase commit that keeps the git commit and the
  Lucene index from diverging. The index is the near-real-time Lucene index, with
  a configurable refresh interval, batched commits and an LRU query cache with a
  TTL and per-branch invalidation, falling back to the standard index. Code that
  builds `GitStorage` and the standard index directly appears to bypass this.
- Committer identity comes from config (`:git :committer-name`,
  `:git :committer-email`) instead of being hardcoded. GPG signing is turned off
  for the repository and `core.filemode` is set to false, so writes succeed on a
  machine with commit signing enabled globally and histories do not churn on
  permission bits between macOS and Linux.
- Startup removes orphaned git and Lucene lock files left by a previous process
  instead of refusing to start, so a crash or a SIGKILL no longer leaves a
  database that cannot be reopened.
- A background task commits the Lucene writer and refreshes the reader so
  searches see recent writes, and `ensure-index-populated` backfills an empty or
  stale index from the git repository, asynchronously by default, so search works
  after a restart or a fresh clone without a manual reindex.
- Both bindings look for `libchrondb` in `~/.chrondb/lib/` by default, with
  `CHRONDB_LIB_PATH` (full path) and `CHRONDB_LIB_DIR` (directory) checked first
  as explicit overrides. The Python package copies its bundled library there on
  first use, so one copy is shared across every project on the machine instead of
  one per virtualenv.
- ChronDB's internal logs are off by default when it runs as a library, so the
  shared library and the Rust and Python bindings no longer print them into the
  host application. `CHRONDB_DB_LOGS=1` turns INFO logging back on. The server and
  CLI keep their normal logging.
- The Rust binding no longer needs `RUST_MIN_STACK` or `ulimit -s` set by the
  caller. It spawns a dedicated worker thread with a 64MB stack at
  `ChronDB::open` and runs every FFI call on it, because GraalVM native-image with
  Lucene and JGit needs deeper stacks than the roughly 8MB a normal thread gets.
- The license moved from MIT to GPLv3 and then to AGPLv3, so modifications
  deployed as a network service have to be published.

### Fixed

- `INSERT` with quoted values no longer corrupts the row.
  `INSERT INTO user (id, name, email) VALUES ('1', 'John Doe', 'john@example.com')`
  used to store the name split across columns and produce a column literally
  called `,`. A multi-column SELECT no longer leaks the comma separator as a
  column named `,` either, in the result, the column list or GROUP BY.
- GROUP BY is no longer applied to queries that do not ask for it, which had been
  returning grouped and incorrect result sets.
- `count()` and `count(*)` return the right number and the right result shape,
  aggregates over null or missing fields return 0 instead of failing the query,
  aggregates handle numbers stored as strings including negatives and decimals,
  and they keep the type they were given, so a sum over integer columns returns
  118 rather than 118.0.
- Numeric range filters compare as numbers rather than as strings, so
  `WHERE age > 9` no longer drops 10, and `"9"` no longer sorts after `"100"`.
- `LIKE` matches case-insensitively, and operator keywords are matched regardless
  of case, so `where name like 'a%'` behaves the same as the uppercase form.
- A table named `order` no longer breaks parsing. The word is treated as ORDER BY
  only when the next token is `by`.
- An empty `IN ()` matches no documents instead of all of them, `IS NULL` and
  `IS NOT NULL` work on text fields and not only numeric ones, and a missing
  closing parenthesis in `IN`/`NOT IN` or a missing `AND` in `BETWEEN` is
  reported as an error instead of being misparsed.
- SQL functions accept both a bare numeric id and a table-prefixed id such as
  `user:1`, including decimal values.
- Document history survives deletion. Asking for the history of a document
  deleted from HEAD used to come back empty because the path could no longer be
  resolved, and the expected path is now reconstructed as a fallback. History for
  table-prefixed IDs was also coming back empty.
- Remote repository URLs are redacted in log output and stripped from exception
  messages, so a token embedded in an HTTPS `:remote-url` no longer reaches the
  log file or an error report.
- A race in branch lock acquisition could hand two concurrent writers the same
  branch lock. The swap is atomic now.
- `RevWalk` and `Git` handles opened during remote operations and history walks
  were left open, leaking file descriptors over a long-running process.
- Reopening an existing database through the FFI no longer destroys it.
  `chrondb_open` detects an existing bare git repository at the data path and
  opens it, where before it always ran git init and replaced the repository with
  an empty one.
- Opening the same data and index paths more than once in a single process no
  longer fails with git and Lucene file lock conflicts. The Clojure bridge, the
  Rust binding and the Python client each keep one storage and index instance per
  path pair with reference counting, so several handles share it and the
  underlying resources close only when the last one goes away.
- A failed `chrondb_open` reports why, and returns -1 when storage or index
  creation fails. It previously returned nil through the FFI boundary, which left
  C, Rust and Python callers reading an undefined value and treating a failed
  open as success.
- The native library is found in `~/.chrondb/lib/` even when `CHRONDB_LIB_DIR`
  points at an empty or nonexistent directory. The Rust lookup previously trusted
  that variable and never fell back to the directory the auto-download writes to.

### Removed

- POST `/api/v1/import`, which accepted a git bundle upload. Bundle restore is
  POST `/api/v1/restore` and document import is POST
  `/api/v1/documents/import`.
- The monolithic `chrondb.storage.git` namespace, whose contents moved to
  `chrondb.storage.git.core`, `.document`, `.commit`, `.history` and `.path`.
- The Rust crate no longer generates its FFI layer at compile time with bindgen.
  `wrapper.h` and `ffi_stub.rs` are gone and the library is loaded with
  `libloading` at runtime, so `libclang` is no longer needed to build the crate.

### Breaking

- Administrative and automation tasks move to the `chrondb` CLI. `core.clj` went
  from 243 lines of logic to a thin dispatcher.
- POST `/api/v1/import` no longer exists. Clients uploading a git bundle must
  move to POST `/api/v1/restore` (multipart, `--format tar.gz` or `bundle`), and
  clients posting JSON documents to POST `/api/v1/documents/import`.
- `chrondb.storage.protocol/Storage` gained a branch arity on every operation and
  a `get-document-history` member, and `chrondb.index.protocol/Index` gained
  `search-query`. A custom storage or index implementation has to be updated to
  satisfy them.
- `restore-document-version` appends a new commit carrying the old content
  instead of moving the branch back, so the restored version is the newest commit
  and history stays append-only. Code expecting a rewind sees a different ref and
  one extra commit.
- Full-text search conditions are expressed as the AST clause
  `(ast/fts "field" "term")`. Queries written against the previous per-protocol
  FTS engines have to be rewritten.
- The `chrondb.storage.git` namespace was removed. Clojure callers must require
  `chrondb.storage.git.core` and its siblings.
- The Rust crate went from compile-time static linking to runtime dynamic
  loading, and the build no longer links the library.

## 2019

The project starts. `d791b2a` is the initial commit and `88e7d33` brings in JGit,
which is still the storage engine.
