---
outline: deep
---

# Migrations

Migrations are a way to manage changes to the database schema over time.
Currently, Sqiffy supports three ways of managing schema changes:

1. **Sqiffy migrations** - apply schema changes to the database automatically, without the need to write SQL scripts
2. **File migrations** - apply your own `*.sql` scripts, listed in an index file, with no Liquibase dependency
3. **Liquibase** - Sqiffy can also generate [Liquibase](https://www.liquibase.org/) files

It's fully optional, so if you don't want to manage schema changes in Sqiffy, you can use it only for generating type-safe Kotlin DSL API.
Each migration requires a changelog, which is a list of changes between each version of the schema.
To generate a changelog, you can use the `generateChangeLog` method from the `SqiffyDatabase` instance:

```kotlin
val changeLog = database.generateChangeLog(
  tables = listOf(
    UserDefinition::class, 
    // other table definitions
  )
)
```

To run a migration, you need to create a migrator and apply it to the database:

```kotlin
database.runMigrations(migrator)
```

See the following sections for more details about each migrator.

## Sqiffy migrator

`SqiffyMigrator` applies changes in lexicographic order across all tables, enums and functions.
Each new version must sort after the latest deployed version, even for a newly added table.
Keep deployed labels unchanged. Supply the complete history, including the recorded version.

Use zero-padded numeric components for new histories, for example `1.0.09` followed by `1.0.10`.
`SqiffyMigrator` rejects conflicting numeric and lexicographic order such as `1.0.9` and `1.0.10`.
This check applies only to the migrator that records one version. Liquibase tracks changesets individually.
If `1.0.9` is already deployed, choose a later label such as `1.1.0` for the next migration.

If you already shipped both conflicting labels with `SqiffyMigrator`, stop writers, back up
each database and verify which changes actually ran. Older versions could record `1.0.9`
after applying both labels, or skip `1.0.10` entirely. Reconcile any missing changes before
updating metadata. Test the corrected history on a fresh database and compare its schema
with the deployed one. Once they match, deploy the corrected labels and set the `version` row
in `sqiffy_metadata` to the last verified version in that history. Keep previously deployed
Liquibase and file migration paths unchanged.

You can also adjust table name used to store data about past migrations and run callbacks before and after each version is applied:

```kotlin
val migrator = SqiffyMigrator(
  changeLog = changeLog // required
  metadataTable = SqiffyMetadataTable(name = "sqiffy_metadata") // optional
  versionCallbacks = VersionCallbacks() // optional
      .before(V_1_0_0) { /* do something before applying 1.0.0 changes */ }
      .after(V_1_0_0) { /* do something after applying 1.0.0 changes */ }
      .before(V_1_0_1) { /* do something before applying 1.0.1 changes */ }
      .after(V_1_0_1) { /* do something after applying 1.0.1 changes */ }
)
```

## File migrator

The file migrator applies your own `*.sql` scripts and tracks which ones have already run, without
pulling in Liquibase. Unlike the Sqiffy migrator, it doesn't need a generated changelog - you write
the SQL yourself, which is handy when you want full control over the statements (functions, custom
types, data backfills) or you're moving an existing project off Liquibase.

Instead of scanning a directory (unreliable inside shaded JARs and non-deterministic in order), the
migrator reads an **index file**: a plain-text manifest that lists the scripts in the exact order they
should be applied. Put it on the classpath, e.g. `src/main/resources/database/changelog.index`:

```
# One migration script per line, applied top to bottom.
# Blank lines and lines starting with '#' are ignored.

1.0.0/001-create-users.sql
1.0.0/002-add-email.sql
1.0.0/003-add-counter-function.sql
```

Paths are resolved relative to the index file's own location (so the entries above resolve to
`database/1.0.0/...`). Each listed file is one migration, and a file may contain multiple statements
(on PostgreSQL the whole body runs at once, so dollar-quoted PL/pgSQL functions work as written). Every
script runs in its own transaction and is recorded - with a SHA-256 checksum - in the same
`sqiffy_metadata` table used by the Sqiffy migrator. Re-runs are idempotent: already-applied scripts
are skipped.

To run it, point the migrator at the index file:

```kotlin
database.runMigrations(FileMigrator("database/changelog.index"))
```

The migrator accepts a few optional settings:

```kotlin
val migrator = FileMigrator(
  indexPath = "database/changelog.index",            // required
  checksumPolicy = ChecksumPolicy.FAIL,              // FAIL (default) | WARN | IGNORE on content drift
  liquibaseChangelogTable = null,                    // null = no import (default); set to opt into Liquibase adoption
  metadataTable = SqiffyMetadataTable(),             // optional, shared with SqiffyMigrator
)
```

`checksumPolicy` controls what happens when an already-applied script's content later changes:
`FAIL` aborts the migration (the safe default), `WARN` logs and continues, `IGNORE` stays silent.

### SQLite foreign keys during file migrations

SQLite can delete or update child rows when `DROP TABLE` triggers foreign key actions. Setting
`PRAGMA foreign_keys=OFF` inside a transaction has no effect. `FileMigrator` requires the following
marker on the first line of pending SQLite scripts that drop a table. You can also use it when
updating both sides of a foreign key in the same script.

```sql
-- sqiffy: foreign-keys-off
CREATE TABLE users_new (id INTEGER PRIMARY KEY, name TEXT NOT NULL);
INSERT INTO users_new (id, name) SELECT id, name FROM users;
DROP TABLE users;
ALTER TABLE users_new RENAME TO users;
```

Sqiffy disables foreign keys before opening the transaction, runs the script and checks all
foreign keys before committing the script and checksum together. It restores enforcement on
success and failure. Keep deletes that rely on cascades in a separate, ordinary script.
Recreate any required indexes and triggers in the rebuild script. If a script has already run on some installations,
prepend the marker and a newline or replace an existing first line of exactly `-- sqiffy: no-transaction`.
Sqiffy accepts the old checksum when the rest of the file is unchanged. The two markers cannot
be combined. Let Sqiffy manage the transaction and connection settings. For older scripts with
explicit `BEGIN` and `COMMIT`, keep deployed files intact and use a separate reviewed baseline
for new installations.

### Migrating from Liquibase

If your database is already managed by Liquibase, the file migrator can adopt it when you opt in by
naming the Liquibase tracking table. On the **first** run (when `sqiffy_metadata` holds no file
changesets yet) it reads that table and, for every script whose path matches an already-applied
Liquibase `filename`, records it as applied **without re-executing it**. Scripts Liquibase never saw
are applied normally. After that first run the tracking table is left untouched and ignored.

So a typical Liquibase cutover is:

1. Add a `changelog.index` listing your existing `*.sql` files in order (the `--changeset`/`--liquibase`
   header comments in those files are ignored, so the files don't need to change).
2. Swap `LiquibaseMigrator` for `FileMigrator("database/changelog.index", liquibaseChangelogTable = "databasechangelog")`.
3. Drop the `org.liquibase:liquibase-core` dependency.

The import is **opt-in**: it only runs when `liquibaseChangelogTable` is set (default `null`). Once the
cutover has taken, you can drop the argument again so the migrator stops probing for that table.

::: tip Notes
- PostgreSQL and SQLite execute an entire script in one call, including PL/pgSQL functions or SQLite trigger bodies.
  MySQL splits scripts into individual statements.
- Each script runs inside a transaction by default. For a statement that can't run in one (e.g.
  `CREATE INDEX CONCURRENTLY`), put `-- sqiffy: no-transaction` on its own line in the script and it
  runs in autocommit instead. Such a script isn't atomic, so a mid-script failure leaves partial work:

  ```sql
  -- sqiffy: no-transaction
  CREATE INDEX CONCURRENTLY users_ix_email ON users (email);
  ```
- The migrator does not take a distributed lock, so run migrations once at startup with a single
  instance migrating before the others come up (e.g. a rolling release).
:::

## Liquibase migrator

Liquibase is a popular tool for managing database schema changes.
To enable Liquibase support in Sqiffy, you need to define changelog provider in `@ChangelogDefinition` annotation.
Usually, it's a good idea to put it above the object with versions of your schema:

```kotlin
@ChangelogDefinition(
    projectName = "Project",
    dialect = POSTGRESQL,
    provider = LIQUIBASE
)
object ProjectVersion {
    const val V_1_0_0 = "1.0.0"
    const val V_1_0_1 = "1.0.1"
    const val V_1_0_2 = "1.0.2"
}
```

Because we're generating `*.sql` files for Liquibase, you also need to define your target SQL dialect. 
Changelog files are generated with DSL, during the compilation process, so let's run KSP task to generate them:

```bash
$ gradle kspKotlin
```

To run generated Liquibase files, you can use the `LiquibaseMigrator`:

```kotlin
val migrator = LiquibaseMigrator(
  changelogFile = "/liquibase/changelog-master.xml" // optional
)
```

The `LiquibaseMigrator` implementation uses the `liquibase` library under the hood.
If you'd like to run generated Liquibase files on your own, you can find them in the `build/resources/main/liquibase` directory.