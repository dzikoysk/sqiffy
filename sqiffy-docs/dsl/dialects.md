---
outline: deep
---

# Dialects

`Sqiffy.createDatabase` detects the dialect from the JDBC driver prefix. It recognizes the
`tc`, `p6spy` and `otel` wrappers and H2's `MySQL`, `MariaDB` and `PostgreSQL` modes.
H2 compatibility modes can still differ from the database they emulate.

## Upgrading from 1.0.0-alpha.82

Recompile clients after upgrading. The shared `SqiffyDatabase.generateChangeLog(tables)` works on all
databases. If you previously passed an empty function list, omit that argument. For stored functions,
call `generateChangeLog(tables, functions)` on a typed `PostgresDatabase` or `MySqlDatabase`.
This also replaces direct calls to `ChangelogBuilder.generateChangeLogAtRuntime(functions, tables)`.
The `sum()` and `avg()` overloads for `Column<BigDecimal>` now return `BigDecimal?` on all targets.

## PostgreSQL

* Upsert:

```kotlin
val (id, displayName) = 
    postgresDatabase
        .upsert(UserTable)
        .insert {
            it[UserTable.name] = "panda"
            it[UserTable.displayName] = "Panda"
        }
        .update {
            it[UserTable.displayName] = "Giant Panda"
        }
        .execute { it[UserTable.id] to it[UserPanda.displayName] }
        .first()
```

## SQLite

Use the Xerial driver, tested with `org.xerial:sqlite-jdbc` versions `3.53.1.0` and `3.54.1.0`. Supply a persistent path to
`createSQLiteDataSource`. The no-argument helper creates a temporary file for tests.

```kotlin
import com.dzikoysk.sqiffy.dialect.SqliteDatabase
import com.dzikoysk.sqiffy.migrator.SqiffyMigrator
import com.dzikoysk.sqiffy.shared.createSQLiteDataSource
import java.nio.file.Path

val database = SqliteDatabase.createSqliteDatabase(
    dataSource = createSQLiteDataSource(Path.of("app.db"))
)
val changes = database.generateChangeLog(tables = listOf(UserDefinition::class))
database.runMigrations(SqiffyMigrator(changes))
```

KSP warns and excludes stored functions when generating for SQLite. PostgreSQL's `upsert`
and explicit null ordering remain on the PostgreSQL DSL.

### Values and queries

- SQLite uses `INTEGER PRIMARY KEY AUTOINCREMENT` for `SERIAL` and `BIGSERIAL`. A table can have
  one generated key and cannot use a different primary key at the same time.
- `insertOrIgnore` requires explicit values. Supply columns matching a unique constraint or index
  to ignore just that conflict. An empty list ignores any uniqueness conflict on SQLite and PostgreSQL.
  Violations of `NOT NULL`, `CHECK` and foreign keys still fail. Generated-key inserts use `RETURNING`.
- SQLite stores instants as UTC text with nine fractional digits. Use the same format in raw SQL.
  The DSL checks lengths, UUID structure, boolean values and enum membership through generated constraints.
- Sqiffy stores `DECIMAL` and `NUMERIC` as text and registers a numeric collation, validation and arithmetic
  functions on its SQLite connections. Bind decimal values as `BigDecimal` or quoted text. SQL numeric literals
  can lose precision before reaching the column. Values outside a declared precision or scale fail validation.
  Decimal helpers return plain decimal text. Division and averages use DECIMAL128.
  Raw SQLite arithmetic and aggregates still use native numeric conversions.
  External tools and standalone Liquibase connections need the same functions and collation for decimal schemas.
- SQLite's default `LIKE` ignores ASCII case. Unicode case folding depends on the SQLite build.
  Ascending order puts nulls first. Keep write transactions short because SQLite serializes writers.

### Existing databases

`SqiffyMigrator` verifies the recorded schema before upgrading. If the recorded version is missing
from the changelog, both migration and repair stop. Use the complete history for that database.

When rebuilding a table, `SqiffyMigrator` copies rows, restores indexes and triggers, and checks
foreign keys before committing. Both Sqiffy and generated Liquibase migrations check that SQLite
can resolve all views after a rebuild. A view that references a removed column causes a rollback.
Update dependent views before removing columns. Allow room for a second copy of the table and
stop other writers during migration.

Older releases could record a version without applying constraints, defaults or type changes. If verification
reports a mismatch, back up the file and inspect the stored schema and data. For a database managed by
`SqiffyMigrator`, test the following once on a copy with the complete original version history.

```kotlin
import com.dzikoysk.sqiffy.migrator.repairSchema

database.repairSchema(changes)
database.runMigrations(SqiffyMigrator(changes))
```

Repair rebuilds tables at the recorded version from the supplied definitions. Include any custom table
constraints in the definitions before repair. Unexpected columns, duplicate keys and orphaned rows can
stop repair. Resolve those conflicts explicitly. Repair cannot recover precision already lost in old files.

### Optional Liquibase integration

`SqiffyMigrator` and `FileMigrator` work without Liquibase.
For Liquibase, select `Dialect.SQLITE` in `@ChangelogDefinition`. Generated files group each version into
one changeset. A rebuild stops if external triggers, unmanaged indexes or cascading references could
cause data loss. `LiquibaseMigrator` restores the connection's `legacy_alter_table` setting even
after a failed rename. For standalone Liquibase, discard or reset the connection after a failed rebuild.
Keep previously deployed files unchanged and add a reviewed forward migration. Regeneration can
change paths, changeset IDs and checksums.
